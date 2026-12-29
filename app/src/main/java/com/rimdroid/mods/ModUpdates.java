package com.rimdroid.mods;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Whether an installed Workshop mod has a newer version on Steam (2026-12-03, the mods screen's
 * update buttons).
 *
 * The mod's Workshop ID: our marker, else About/PublishedFileId.txt (RimWorld writes it when the
 * author uploads, so most Workshop mods carry it even when installed by hand), else the "_NUMBER" our
 * downloads put at the end of the folder name.
 *
 * Its version: every Steam update gets a new content manifest. ModImporter leaves a marker
 * ({@link #MARKER}) in each mod it installs: the manifest when the zip came from our Workshop download
 * (its comment says "rimdroid workshop=ID manifest=M"), and how old the files are always. One
 * GetPublishedFileDetails request answers for every mod. A different manifest means an update; without
 * one, a Steam update newer than the files (the archive's date in the marker, else About.xml's) does.
 */
public final class ModUpdates {
    private static final String TAG = "RimDroid/ModUpdates";
    /** Left in each installed mod's folder by ModImporter. */
    public static final String MARKER = ".rimdroid_workshop";
    private static final Pattern TAG_IN_ZIP = Pattern.compile("rimdroid workshop=(\\d+) manifest=(\\d+)");
    private static final Pattern ID_IN_FOLDER = Pattern.compile("_(\\d{6,})$");

    public enum Status { CURRENT, UPDATE, UNKNOWN }

    private ModUpdates() {}

    /**
     * Writes the marker into a freshly installed mod folder; {@code zipComment} may be null.
     * {@code archiveTime}: the archive's own date (ms), 0 when unknown. It dates a mod whose version the
     * archive does not say: an old zip installed after a Steam update used to look up to date.
     */
    public static void writeMarker(File modDir, String zipComment, long archiveTime) {
        Properties p = new Properties();
        if (zipComment != null) {
            Matcher m = TAG_IN_ZIP.matcher(zipComment);
            if (m.find()) { p.setProperty("id", m.group(1)); p.setProperty("manifest", m.group(2)); }
        }
        long now = System.currentTimeMillis();
        boolean old = !p.containsKey("manifest") && archiveTime > 0 && archiveTime < now;
        p.setProperty("installed", String.valueOf(old ? archiveTime : now));
        store(modDir, p);
    }

    /**
     * The version in this zip was not installed over the mod, being for another game version: not offered
     * again until Steam has a newer one or the instance's game changes.
     */
    public static void markSkipped(File modDir, String zipComment, String gameVersion) {
        Matcher m = zipComment != null ? TAG_IN_ZIP.matcher(zipComment) : null;
        if (m == null || !m.find()) return;
        // The marker is about to become new: it must not make the mod's files look new as well.
        long installed = installedAt(modDir);
        Properties p = marker(modDir);
        p.setProperty("installed", String.valueOf(installed));
        p.setProperty("skipped", m.group(2));
        p.setProperty("skippedFor", gameVersion);
        store(modDir, p);
    }

    private static void store(File modDir, Properties p) {
        try (FileOutputStream out = new FileOutputStream(new File(modDir, MARKER))) {
            p.store(out, "RimDroid: the Workshop version this mod was installed from");
        } catch (IOException e) {
            Log.w(TAG, "cannot write " + MARKER + " in " + modDir + ": " + e);
        }
    }

    /** True when the mod was installed again after {@code time}: an older check's answer is void. */
    public static boolean installedSince(File modDir, long time) {
        return new File(modDir, MARKER).lastModified() > time;
    }

    private static Properties marker(File modDir) {
        Properties p = new Properties();
        File f = new File(modDir, MARKER);
        if (f.isFile()) try (FileInputStream in = new FileInputStream(f)) { p.load(in); } catch (IOException ignored) { }
        return p;
    }

    /** The mod's Workshop ID, or 0 when it has none we can find. */
    public static long workshopId(File modDir) {
        String id = marker(modDir).getProperty("id");
        if (id == null) {
            File pf = new File(modDir, "About/PublishedFileId.txt");
            if (pf.isFile()) {
                try { id = new String(Files.readAllBytes(pf.toPath()), StandardCharsets.UTF_8).trim(); }
                catch (IOException ignored) { }
            }
        }
        if (id == null || !id.matches("\\d{6,}")) {
            Matcher m = ID_IN_FOLDER.matcher(modDir.getName());
            id = m.find() ? m.group(1) : null;
        }
        try { return id != null ? Long.parseLong(id) : 0; } catch (NumberFormatException e) { return 0; }
    }

    private static long installedAt(File modDir) {
        try {
            String t = marker(modDir).getProperty("installed");
            if (t != null) return Long.parseLong(t);
        } catch (NumberFormatException ignored) { }
        File about = new File(modDir, "About/About.xml");
        return about.isFile() ? about.lastModified() : modDir.lastModified();
    }

    /**
     * Asks Steam about every given mod folder (network: call off the UI thread). Folders without a
     * Workshop ID, or ones Steam does not know, come back UNKNOWN.
     */
    public static Map<File, Status> check(List<File> modDirs) {
        Map<File, Status> out = new HashMap<>();
        Map<Long, List<File>> byId = new HashMap<>();
        for (File d : modDirs) {
            long id = workshopId(d);
            if (id == 0) { out.put(d, Status.UNKNOWN); continue; }
            byId.computeIfAbsent(id, k -> new ArrayList<>()).add(d);
        }
        List<Long> ids = new ArrayList<>(byId.keySet());
        for (int from = 0; from < ids.size(); from += 100) {
            List<Long> chunk = ids.subList(from, Math.min(ids.size(), from + 100));
            Map<Long, long[]> details = details(chunk);   // id -> {manifest, time_updated seconds}
            for (long id : chunk) {
                long[] d = details.get(id);
                for (File dir : byId.get(id)) out.put(dir, d == null ? Status.UNKNOWN : compare(dir, d[0], d[1]));
            }
        }
        return out;
    }

    static Status compare(File modDir, long manifest, long updatedSeconds) {
        Properties p = marker(modDir);
        if (manifest != 0 && Long.toUnsignedString(manifest).equals(p.getProperty("skipped"))
                && ModList.gameVersion(modDir.getAbsoluteFile().getParentFile().getParentFile()).equals(p.getProperty("skippedFor")))
            return Status.CURRENT;
        String mine = p.getProperty("manifest");
        if (mine != null && manifest != 0) {
            try { return Long.parseUnsignedLong(mine) == manifest ? Status.CURRENT : Status.UPDATE; }
            catch (NumberFormatException ignored) { }
        }
        if (updatedSeconds <= 0) return Status.UNKNOWN;
        // A minute of slack: the install of the newest version itself comes a little after Steam's time.
        return updatedSeconds * 1000L > installedAt(modDir) + 60_000L ? Status.UPDATE : Status.CURRENT;
    }

    /** {manifest, time_updated} per Workshop ID from one GetPublishedFileDetails request; missing on failure. */
    private static Map<Long, long[]> details(List<Long> ids) {
        Map<Long, long[]> result = new HashMap<>();
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("https://api.steampowered.com/ISteamRemoteStorage/GetPublishedFileDetails/v1/").openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(20000);
            c.setReadTimeout(30000);
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            StringBuilder body = new StringBuilder("itemcount=" + ids.size());
            for (int i = 0; i < ids.size(); i++) body.append("&publishedfileids%5B").append(i).append("%5D=").append(ids.get(i));
            try (OutputStream os = c.getOutputStream()) { os.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
            int code = c.getResponseCode();
            InputStream in = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
            StringBuilder sb = new StringBuilder();
            if (in != null) try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
            }
            JSONObject resp = new JSONObject(sb.toString()).optJSONObject("response");
            JSONArray arr = resp != null ? resp.optJSONArray("publishedfiledetails") : null;
            for (int i = 0; arr != null && i < arr.length(); i++) {
                JSONObject d = arr.getJSONObject(i);
                if (d.optInt("result", 0) != 1) continue;
                long manifest = 0;
                try { manifest = Long.parseUnsignedLong(d.optString("hcontent_file", "0")); } catch (NumberFormatException ignored) { }
                try {
                    result.put(Long.parseLong(d.optString("publishedfileid", "")), new long[] { manifest, d.optLong("time_updated", 0) });
                } catch (NumberFormatException ignored) { }
            }
        } catch (Exception e) {
            Log.w(TAG, "update check failed: " + e);
        } finally {
            if (c != null) c.disconnect();
        }
        return result;
    }
}
