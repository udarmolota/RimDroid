package com.rimdroid;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Smart RimWorld mod importer. Takes any .zip and finds each mod root by its
 * {@code About/About.xml} marker, then extracts that root (stripping any wrapping
 * folders, e.g. a zip that double-wraps as {@code Wrapper/RealMod/About/About.xml})
 * into the instance's {@code Mods} folder. Supports multiple mods in one zip, and zips inside the
 * zip: players pack the mods they downloaded one by one, each its own .zip, into one archive and got
 * "No RimWorld mod found" (2026-10-18). Each inner zip is installed like a zip of its own (one level).
 */
public final class ModImporter {

    private static final String MARKER = "about/about.xml"; // matched case-insensitively

    public static final class Result {
        public final List<String> imported = new ArrayList<>();
        public final List<String> errors = new ArrayList<>();
        /** Left as they were: the new version is not for this game, the installed one is. "Name (1.7)". */
        public final List<String> kept = new ArrayList<>();
        /** Installed, though not made for this game's version. "Name (1.7)". */
        public final List<String> otherVersion = new ArrayList<>();
        public boolean ok() { return errors.isEmpty() && !imported.isEmpty(); }
    }

    private ModImporter() {}

    /**
     * @param zipFile      local .zip file
     * @param modsDir      destination Mods folder (created if missing)
     * @param fallbackName name to use if a mod sits at the zip root (no wrapping folder)
     */
    public static Result importZip(File zipFile, File modsDir, String fallbackName) {
        return importZip(zipFile, modsDir, fallbackName, 0);
    }

    /** As above; {@code archiveTime}: when the player's archive was last changed (ms), 0 when unknown. */
    public static Result importZip(File zipFile, File modsDir, String fallbackName, long archiveTime) {
        return importZip(zipFile, modsDir, fallbackName, archiveTime, true);
    }

    private static Result importZip(File zipFile, File modsDir, String fallbackName, long archiveTime,
                                    boolean openInnerZips) {
        Result r = new Result();
        // A mod is unpacked here first, next to Mods, and takes the old copy's place once it is whole.
        File fresh = new File(modsDir.getAbsoluteFile().getParentFile(), ".rimdroid_mod_new");
        java.util.Set<File> placed = new java.util.HashSet<>();   // folders this zip has filled
        ZipFile zf = null;
        try {
            zf = new ZipFile(zipFile);

            // 1. Find every mod root: the prefix before an "About/About.xml" entry.
            List<String> roots = new ArrayList<>();
            Enumeration<? extends ZipEntry> e = zf.entries();
            while (e.hasMoreElements()) {
                String name = e.nextElement().getName().replace('\\', '/');
                String lower = name.toLowerCase();
                if (lower.endsWith(MARKER)) {
                    String prefix = name.substring(0, lower.length() - MARKER.length()); // keeps original case, ends with '/' or ""
                    if (!roots.contains(prefix)) roots.add(prefix);
                }
            }
            // Zips inside the zip that are not part of a mod found above: a mod may ship its own, like a
            // 1.7 mod's Assets.zip. A mod at the zip root ("" prefix) owns every zip in it; 0.3.0v2 took
            // that Assets.zip for a mod of its own and reported the install as failed (2026-10-19).
            List<String> innerZips = new ArrayList<>();
            if (openInnerZips) {
                Enumeration<? extends ZipEntry> ez = zf.entries();
                while (ez.hasMoreElements()) {
                    ZipEntry ze = ez.nextElement();
                    String name = ze.getName().replace('\\', '/');
                    if (ze.isDirectory() || !name.toLowerCase().endsWith(".zip")) continue;
                    boolean inMod = false;
                    for (String root : roots) if (name.startsWith(root)) inMod = true;
                    if (!inMod) innerZips.add(ze.getName());
                }
            }
            if (roots.isEmpty() && innerZips.isEmpty()) {
                r.errors.add("No RimWorld mod found (missing About/About.xml).");
                return r;
            }

            if (!modsDir.exists() && !modsDir.mkdirs()) {
                r.errors.add("Cannot create Mods folder: " + modsDir);
                return r;
            }

            // 2. Extract each mod root into Mods/<folderName>.
            for (String prefix : roots) {
                String destName = sanitize(lastSegment(prefix));
                if (destName.isEmpty()) destName = sanitize(fallbackName);
                if (destName.isEmpty()) destName = "mod";

                deleteRecursive(fresh);
                if (!fresh.mkdirs()) { r.errors.add("Cannot create " + destName); continue; }
                String destCanon = fresh.getCanonicalPath();

                Enumeration<? extends ZipEntry> e2 = zf.entries();
                while (e2.hasMoreElements()) {
                    ZipEntry ze = e2.nextElement();
                    String name = ze.getName().replace('\\', '/');
                    if (!prefix.isEmpty() && !name.startsWith(prefix)) continue;
                    String rel = prefix.isEmpty() ? name : name.substring(prefix.length());
                    if (rel.isEmpty()) continue;

                    File out = new File(fresh, rel);
                    // zip-slip guard
                    String outCanon = out.getCanonicalPath();
                    if (!outCanon.equals(destCanon) && !outCanon.startsWith(destCanon + File.separator)) continue;

                    if (ze.isDirectory()) {
                        out.mkdirs();
                    } else {
                        File parent = out.getParentFile();
                        if (parent != null) parent.mkdirs();
                        try (InputStream in = zf.getInputStream(ze)) {
                            copy(in, out);
                        }
                    }
                }
                // Which Workshop version this is, and when it came: the mods screen's update check.
                com.rimdroid.mods.ModUpdates.writeMarker(fresh, zf.getComment(), archiveTime);
                com.rimdroid.mods.ModList.Mod mod = modsDir.getName().equals("Mods")
                        ? com.rimdroid.mods.ModList.basics(fresh) : null;   // DLC (Data/) go by their folder name only
                List<File> old = mod == null ? new ArrayList<>() : sameMod(mod, modsDir, placed);
                String game = com.rimdroid.mods.ModList.gameVersion(modsDir.getAbsoluteFile().getParentFile());
                if (mod != null && !mod.supports(game)) {
                    // Combat Extended 17.8 (1.7 only) on 1.6: the game fails to load and switches every mod off.
                    String line = (mod.name.equals(fresh.getName()) ? destName : mod.name)
                            + " (" + String.join(", ", mod.supportedVersions) + ")";
                    boolean works = false;
                    for (File f : old) {
                        com.rimdroid.mods.ModList.Mod m = com.rimdroid.mods.ModList.basics(f);
                        if (m == null || !m.supports(game)) continue;
                        works = true;
                        com.rimdroid.mods.ModUpdates.markSkipped(f, zf.getComment(), game);
                    }
                    if (works) { r.kept.add(line); continue; }
                    r.otherVersion.add(line);
                }
                File destDir = new File(modsDir, destName);
                if (!old.isEmpty() && !old.contains(destDir)) destDir = old.get(0);
                if (!replace(destDir, fresh)) { r.errors.add("Cannot replace " + destDir.getName()); continue; }
                placed.add(destDir);
                // Second copies of this very Workshop item, left by updates before 1.0.0.
                long id = com.rimdroid.mods.ModUpdates.workshopId(destDir);
                for (File copy : old)
                    if (!copy.equals(destDir) && id != 0 && com.rimdroid.mods.ModUpdates.workshopId(copy) == id)
                        deleteRecursive(copy);
                r.imported.add(destDir.getName());
            }

            // 3. Each inner zip: copied out next to the outer one, installed, deleted.
            for (String entryName : innerZips) {
                String base = lastSegment(entryName.replace('\\', '/'));
                String name = base.toLowerCase().endsWith(".zip") ? base.substring(0, base.length() - 4) : base;
                File tmp = new File(zipFile.getParentFile(), "inner_" + sanitize(name) + ".zip");
                try {
                    try (InputStream in = zf.getInputStream(zf.getEntry(entryName))) { copy(in, tmp); }
                    Result inner = importZip(tmp, modsDir, name, archiveTime, false);
                    r.imported.addAll(inner.imported);
                    r.kept.addAll(inner.kept);
                    r.otherVersion.addAll(inner.otherVersion);
                    for (String err : inner.errors) r.errors.add(base + ": " + err);
                } finally {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            }
        } catch (IOException ex) {
            r.errors.add(ex.getMessage() != null ? ex.getMessage() : "I/O error");
        } finally {
            deleteRecursive(fresh);
            if (zf != null) try { zf.close(); } catch (IOException ignored) {}
        }
        return r;
    }

    /**
     * The folders in Mods that hold this mod already, under whatever name: an update must not become a
     * second copy beside the old one. The same packageId, unless both say they are different Workshop
     * items (a fork that kept the original's packageId).
     */
    private static List<File> sameMod(com.rimdroid.mods.ModList.Mod fresh, File modsDir, java.util.Set<File> except) {
        List<File> out = new ArrayList<>();
        File[] folders = modsDir.listFiles();
        if (folders == null) return out;
        long id = com.rimdroid.mods.ModUpdates.workshopId(fresh.folder);
        java.util.Arrays.sort(folders);
        for (File f : folders) {
            com.rimdroid.mods.ModList.Mod m = except.contains(f) ? null : com.rimdroid.mods.ModList.basics(f);
            if (m == null || !m.packageId.equals(fresh.packageId)) continue;
            long other = com.rimdroid.mods.ModUpdates.workshopId(f);
            if (id == 0 || other == 0 || id == other) out.add(f);
        }
        return out;
    }

    /** Puts {@code fresh} in {@code dest}'s place; the old folder comes back when that fails. */
    private static boolean replace(File dest, File fresh) {
        File old = new File(fresh.getParentFile(), ".rimdroid_mod_old");
        deleteRecursive(old);
        boolean had = dest.exists();
        if (had && !dest.renameTo(old)) return false;
        if (fresh.renameTo(dest)) { deleteRecursive(old); return true; }
        //noinspection ResultOfMethodCallIgnored
        if (had) old.renameTo(dest);
        return false;
    }

    private static String lastSegment(String prefix) {
        // prefix ends with '/' (folder) or is ""
        String p = prefix;
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        int slash = p.lastIndexOf('/');
        return slash >= 0 ? p.substring(slash + 1) : p;
    }

    private static String sanitize(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c) || c == ' ' || c == '_' || c == '-' || c == '.'
                    || c == '(' || c == ')') sb.append(c);
        }
        return sb.toString().trim();
    }

    private static void copy(InputStream in, File out) throws IOException {
        try (OutputStream os = new FileOutputStream(out)) {
            byte[] buf = new byte[65536];
            int n;
            // Stop only on EOF (-1). read() may legally return 0 without meaning EOF; the old ">0"
            // check truncated entries (a 132 KB Patches/Audio.xml landed as 0 bytes inside a large
            // pack), silently breaking patch mods.
            while ((n = in.read(buf)) != -1) os.write(buf, 0, n);
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRecursive(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
