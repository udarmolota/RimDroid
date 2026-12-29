package com.rimdroid;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import androidx.navigation.NavController;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.rimdroid.game.GameInstance;
import com.rimdroid.game.GameInstanceManager;
import com.rimdroid.mods.ModList;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Installs downloaded mods (updates, "Install missing") into their instance, whatever launcher screen
 * is open. It used to be the download screen's job: leaving that screen left the mods downloaded but
 * not installed (2026-12-29; the idea of the queue is Zomdroid's ModUpdateInstaller).
 *
 * The queue is on disk, as the launcher may be closed before the install. It runs only while the
 * launcher is in front and no game is alive (the game reads those folders): {@link #run} is called
 * when a download ends and whenever the launcher comes to the front. A job leaves the queue when its
 * install is over; one that was cut short is tried once more. The zips stay in Downloads either way.
 */
public final class PendingModInstalls {
    private static final String TAG = "RimDroid/ModInstalls";
    private static final String PREFS = "rimdroid_pending_mod_installs", KEY = "jobs";
    /** The game is still alive: look again after this long. */
    private static final long RETRY_MS = 3000;
    private static final int MAX_TRIES = 2;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Runnable RUN = PendingModInstalls::runNow;
    /** Main thread only. */
    private static boolean installing, toldToWait;

    private PendingModInstalls() {}

    /** Mods are being installed right now: not the moment to start the game. Main thread. */
    public static boolean isInstalling() { return installing; }

    /** Adds a finished download's mods to the queue; any thread. */
    static synchronized void enqueue(Context context, SteamDownloadState.ModInstall job) {
        try {
            JSONObject o = new JSONObject();
            o.put("instance", job.instance);
            JSONArray zips = new JSONArray();
            for (File zip : job.zips.values()) zips.put(zip.getAbsolutePath());
            o.put("zips", zips);
            o.put("left", new JSONArray(job.notInstalled()));
            o.put("packages", new JSONArray(job.packageIds));
            JSONArray jobs = load(context);
            jobs.put(o);
            save(context, jobs);
        } catch (JSONException e) {
            Log.w(TAG, "cannot queue the mods: " + e);
        }
    }

    /** Starts what is queued after {@code delayMs}. */
    public static void run(long delayMs) {
        MAIN.removeCallbacks(RUN);
        MAIN.postDelayed(RUN, delayMs);
    }

    private static void runNow() {
        LauncherActivity act = LauncherActivity.inFront();
        if (act == null || installing) return;   // coming to the front, or the install's end, asks again
        Context app = act.getApplicationContext();
        JSONObject job = first(app);
        if (job == null) { toldToWait = false; return; }
        if (InstanceShortcuts.isGameRunning(app)) {
            if (!toldToWait) Toast.makeText(app, R.string.mods_update_after_game, Toast.LENGTH_LONG).show();
            toldToWait = true;
            run(RETRY_MS);
            return;
        }
        toldToWait = false;
        if (job.optInt("tries") >= MAX_TRIES) {
            Log.w(TAG, "giving up on " + job);
            removeFirst(app);
            run(0);
            return;
        }

        String name = job.optString("instance");
        GameInstance gi = GameInstanceManager.requireSingleton().getByName(name);
        List<Uri> zips = new ArrayList<>();
        for (String path : strings(job.optJSONArray("zips")))
            if (new File(path).isFile()) zips.add(Uri.fromFile(new File(path)));
        StringBuilder note = new StringBuilder();
        List<String> left = strings(job.optJSONArray("left"));
        if (!left.isEmpty()) {
            note.append(act.getString(R.string.mods_install_missing_manual));
            for (String line : left) note.append("\n• ").append(line);
        }

        if (gi == null || zips.isEmpty()) {
            // Nothing to install: the instance is gone, or every item needs a manual download.
            removeFirst(app);
            String message = gi == null ? act.getString(R.string.mods_install_missing_no_instance, name) : note.toString();
            if (!message.isEmpty()) {
                backToMods(act);
                new MaterialAlertDialogBuilder(act)
                        .setTitle(R.string.mods_install_missing)
                        .setMessage(message)
                        .setPositiveButton(android.R.string.ok, null)
                        .show();
            }
            run(0);
            return;
        }

        countTry(app);
        installing = true;
        List<String> packages = strings(job.optJSONArray("packages"));
        ContentInstaller.install(act, zips, gi, false, new ContentInstaller.Extras() {
            @Override public String afterInstall() { return switchOn(app, gi, packages); }
            @Override public void beforeReport() {
                installing = false;
                removeFirst(app);
                LauncherActivity front = LauncherActivity.inFront();
                if (front != null) backToMods(front);
                run(0);   // the next one, if any
            }
            @Override public String note() { return note.toString(); }
        });
    }

    /** From the download screen, back to the Mods screen the player started from; other screens stay. */
    private static void backToMods(Activity act) {
        NavController nav = ContentInstaller.launcherNav(act);
        try {
            if (nav != null && nav.getCurrentDestination() != null
                    && nav.getCurrentDestination().getId() == R.id.download_fragment)
                nav.popBackStack(R.id.mods_fragment, false);
        } catch (RuntimeException ignored) { /* the report still shows */ }
    }

    /**
     * Switch on the asked-for mods that are installed now, at the end of the load order: the mods
     * that need them are already on, and Sort puts them in place. Runs on the install's worker thread.
     */
    private static String switchOn(Context ctx, GameInstance gi, List<String> packageIds) {
        if (packageIds.isEmpty()) return null;
        File dir = new File(gi.getGamePath());
        List<String> order = ModList.activeOrder(dir);
        if (order == null) return null;   // no ModsConfig.xml until the game's first start
        Map<String, ModList.Mod> installed = ModList.byId(ModList.installed(dir));
        StringBuilder list = new StringBuilder();
        for (String id : packageIds) {
            ModList.Mod m = installed.get(id);
            if (m == null || order.contains(id)) continue;
            order.add(id);
            list.append("\n• ").append(m.name);
        }
        if (list.length() == 0) return null;
        if (!ModList.writeOrder(dir, order)) return ctx.getString(R.string.mods_switch_failed);
        return ctx.getString(R.string.mods_install_missing_enabled, list.toString());
    }

    // ---- the queue on disk ----

    private static JSONArray load(Context context) {
        try { return new JSONArray(prefs(context).getString(KEY, "[]")); }
        catch (JSONException e) { return new JSONArray(); }
    }

    private static void save(Context context, JSONArray jobs) {
        prefs(context).edit().putString(KEY, jobs.toString()).commit();
    }

    private static synchronized JSONObject first(Context context) { return load(context).optJSONObject(0); }

    private static synchronized void removeFirst(Context context) {
        JSONArray jobs = load(context);
        jobs.remove(0);
        save(context, jobs);
    }

    private static synchronized void countTry(Context context) {
        JSONArray jobs = load(context);
        JSONObject job = jobs.optJSONObject(0);
        if (job == null) return;
        try { job.put("tries", job.optInt("tries") + 1); } catch (JSONException ignored) { }
        save(context, jobs);
    }

    private static List<String> strings(JSONArray a) {
        List<String> out = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) out.add(a.optString(i));
        return out;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
