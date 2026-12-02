package com.rimdroid;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import androidx.core.app.NotificationCompat;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public class InstallerService extends Service {

    private static final String TAG      = "RimDroid/Installer";
    private static final int    NOTIF_ID = 1;
    private static final String CHANNEL  = "rimdroid_install";

    // Task identifiers
    public static final String TASK_INSTALL_INSTANCE = "INSTALL_INSTANCE";
    public static final String TASK_INSTALL_DEPS     = "INSTALL_DEPS";
    /** A newer 1.7 build into an existing instance, with a backup (InstanceUpdater). */
    public static final String TASK_UPDATE_INSTANCE  = "UPDATE_INSTANCE";
    /** The instance back to its backup (InstanceUpdater.restore). */
    public static final String TASK_RESTORE_INSTANCE = "RESTORE_INSTANCE";

    // Intent extras
    public static final String EXTRA_TASK          = "task";
    public static final String EXTRA_ZIP_PATH      = "zip_path";
    public static final String EXTRA_INSTANCE_NAME = "instance_name";
    /** Optional String[]: GOG expansion installers to extract into the new instance after the game. */
    public static final String EXTRA_EXTRA_INSTALLERS = "extra_installers";

    // Broadcasts
    public static final String BROADCAST_PROGRESS = "com.rimdroid.INSTALL_PROGRESS";
    public static final String BROADCAST_DONE     = "com.rimdroid.INSTALL_DONE";
    public static final String BROADCAST_ERROR    = "com.rimdroid.INSTALL_ERROR";
    public static final String EXTRA_MESSAGE      = "message";
    public static final String EXTRA_SUCCESS      = "success";

    // ---- progress for the launcher's main screen (2026-12-01, as Zomdroid shows it) ----

    /** What the installer is doing: the launcher's progress card observes STATE. */
    public static final class TaskState {
        public static final TaskState IDLE = new TaskState(false, null, null, -1);
        public final boolean running;
        public final String title, message;
        /** 0..100, or -1 when unknown (an indeterminate bar). */
        public final int percent;
        TaskState(boolean running, String title, String message, int percent) {
            this.running = running; this.title = title; this.message = message; this.percent = percent;
        }
    }

    public static final androidx.lifecycle.MutableLiveData<TaskState> STATE =
            new androidx.lifecycle.MutableLiveData<>(TaskState.IDLE);

    /** Any thread. A null title/message keeps the current one. */
    public static void postState(String title, String message, int percent) {
        TaskState cur = STATE.getValue();
        STATE.postValue(new TaskState(true,
                title != null ? title : cur != null ? cur.title : null,
                message != null ? message : cur != null ? cur.message : null, percent));
    }

    public static void postIdle() { STATE.postValue(TaskState.IDLE); }

    /** The GPU driver chosen for the instance just installed, for the launcher's one-time dialog. */
    private static volatile GpuDriverAdvisor.Result driverAdvice;

    /** Takes (and clears) the driver advice of the last install; null if none. */
    public static GpuDriverAdvisor.Result takeDriverAdvice() {
        GpuDriverAdvisor.Result r = driverAdvice;
        driverAdvice = null;
        return r;
    }

    private AppStorage storage;
    private LauncherPreferences prefs;
    private final Handler ui = new Handler(Looper.getMainLooper());

    /** Screen-independent completion feedback (works regardless of which screen is open). */
    private void toast(String msg) {
        ui.post(() -> Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_LONG).show());
    }

    @Override
    public void onCreate() {
        super.onCreate();
        storage = AppStorage.requireSingleton();
        prefs   = LauncherPreferences.requireSingleton();
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        String task = intent.getStringExtra(EXTRA_TASK);
        if (task == null) return START_NOT_STICKY;

        startForeground(NOTIF_ID, buildNotification("Installing..."));
        String taskName = intent.getStringExtra(EXTRA_INSTANCE_NAME);
        switch (task) {
            case TASK_INSTALL_INSTANCE: postState(getString(R.string.install_progress_installing, taskName), null, -1); break;
            case TASK_UPDATE_INSTANCE:  postState(getString(R.string.install_progress_updating, taskName), null, -1); break;
            case TASK_RESTORE_INSTANCE: postState(getString(R.string.install_progress_restoring, taskName), null, -1); break;
            default:                    postState(getString(R.string.install_progress_libs), null, -1); break;
        }

        new Thread(() -> {
            try {
                switch (task) {
                    case TASK_INSTALL_INSTANCE: {
                        String zipPath      = intent.getStringExtra(EXTRA_ZIP_PATH);
                        String instanceName = intent.getStringExtra(EXTRA_INSTANCE_NAME);
                        String[] extras     = intent.getStringArrayExtra(EXTRA_EXTRA_INSTALLERS);
                        busy = true;
                        try {
                            installInstance(zipPath, instanceName, extras);
                            // The recommended GPU driver, set here so it does not depend on which
                            // screen is open; the launcher shows the dialog (takeDriverAdvice).
                            try { driverAdvice = GpuDriverAdvisor.applyRecommendedDriver(instanceName); }
                            catch (Throwable t) { Log.w(TAG, "driver advice failed", t); }
                        } finally {
                            deleteCachedCopy(zipPath);
                            busy = false;
                        }
                        break;
                    }
                    case TASK_INSTALL_DEPS:
                        installDepsFromAssets();
                        break;
                    case TASK_UPDATE_INSTANCE: {
                        String zipPath = intent.getStringExtra(EXTRA_ZIP_PATH);
                        String name = intent.getStringExtra(EXTRA_INSTANCE_NAME);
                        busy = true;
                        try {
                            InstanceUpdater.update(name, new File(zipPath), this::broadcastProgress);
                            broadcastDone(true, "Instance '" + name + "' updated to "
                                    + InstanceUpdater.versionOf(storage.getInstanceDir(name)));
                        } finally {
                            deleteCachedCopy(zipPath);
                            busy = false;
                        }
                        break;
                    }
                    case TASK_RESTORE_INSTANCE: {
                        String name = intent.getStringExtra(EXTRA_INSTANCE_NAME);
                        InstanceUpdater.restore(name, this::broadcastProgress);
                        broadcastDone(true, "Instance '" + name + "' is back on "
                                + InstanceUpdater.versionOf(storage.getInstanceDir(name)));
                        break;
                    }
                }
            } catch (Exception e) {
                Log.e(TAG, "Install failed", e);
                broadcastError(e.getMessage());
            } finally {
                postIdle();
                stopForeground(true);
                stopSelf(startId);
            }
        }).start();

        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    /** An instance install is running (its copy of the game zip in the cache is in use). */
    public static volatile boolean busy;

    /**
     * The install screen copies the picked game zip to cache/instance.zip (Android hands out a
     * content link, the extractor needs a file); nothing removed it, so every install left a copy of
     * the whole game behind, 400 MB and more (2026-10-26). Removed once the install ends, either way;
     * a zip anywhere else is the player's and stays.
     */
    private void deleteCachedCopy(String zipPath) {
        if (zipPath == null) return;
        try {
            File zip = new File(zipPath).getCanonicalFile();
            File cache = getCacheDir().getCanonicalFile();
            if (zip.getPath().startsWith(cache.getPath() + File.separator) && zip.delete())
                Log.i(TAG, "removed the cached copy " + zip.getName());
        } catch (IOException e) {
            Log.w(TAG, "cannot remove the cached zip: " + e);
        }
    }

    /** At launcher start: a copy left by an install of an older version (or a killed one). */
    public static void deleteStaleCopy(Context ctx) {
        if (busy) return;
        File stale = new File(ctx.getCacheDir(), "instance.zip");
        if (stale.isFile() && stale.delete()) Log.i(TAG, "removed a leftover cache/instance.zip");
    }

    // =========================================================================
    // INSTALL INSTANCE FROM ZIP
    // =========================================================================

    private void installInstance(String zipPath, String instanceName, String[] extraInstallers)
            throws Exception {
        if (zipPath == null)      throw new Exception("No zip path");
        if (instanceName == null || instanceName.isEmpty()) throw new Exception("No instance name");

        File zipFile = new File(zipPath);
        if (!zipFile.exists()) throw new Exception("Zip not found: " + zipPath);
        // Settings left under this name by a deleted instance (older launchers kept some) must not
        // pass to the new one: it starts from the defaults of its own game version.
        InstanceSettings.delete(instanceName);

        // Make sure the shared deps bundle is present AND at the current revision before setting up the
        // instance (which stamps deps-installed at the end). This guarantees e.g. the x86_64 X11 client
        // libs are laid down for a fresh install even if the user jumps straight to "Add Instance", and
        // re-extracts for updaters whose on-disk deps predate a bundle bump. Idempotent + quick (~24 MB).
        if (!prefs.areDependenciesInstalled()) ensureDepsExtracted();

        File instanceDir = storage.getInstanceDir(instanceName);
        // NEVER overwrite an existing instance — that silently wiped the user's data when a new
        // instance was given a name that already existed (e.g. auto-filled from the zip filename).
        // Require a unique name; the user must delete the old instance first if they really mean to.
        File[] existing = instanceDir.exists() ? instanceDir.listFiles() : null;
        if (existing != null && existing.length > 0) {
            throw new Exception("Instance '" + instanceName + "' already exists — pick another name "
                    + "(or delete it first).");
        }

        // Two input shapes:
        //  (1) GOG DRM-free installer(s): a single .sh, or a .zip bundling the base game + DLC .sh
        //      installers. Extracted by GogInstallerExtractor (strips the data/noarch/game/ prefix,
        //      merges DLC into Data/), yielding RimWorldLinux at the instance root directly.
        //  (2) our normal RimWorld .zip: RimWorldLinux somewhere inside → extract + re-root.
        boolean gog = GogInstallerExtractor.looksLikeGogBundle(zipFile);
        if (gog) {
            broadcastProgress("Extracting GOG installer(s)...");
            GogInstallerExtractor.extract(zipFile, instanceDir,
                    new File(storage.getCachePath()), this::broadcastProgress);
        } else {
            // Validate the archive BEFORE creating any folders (Zomdroid-style): it must contain the
            // RimWorldLinux binary somewhere. Otherwise we'd extract a non-RimWorld archive and leave
            // an orphaned instance folder that the launcher silently hides (fails isInstalled()).
            broadcastProgress("Checking archive...");
            if (!zipContainsEntry(zipFile, C.files.RIMWORLD_BIN) && !zipContainsEntry(zipFile, WAYLITH_MARKER)) {
                throw new Exception("RimWorldLinux not found in the archive — this doesn't look like a "
                        + "RimWorld Linux build (nor a GOG installer). Nothing was installed.");
            }
            instanceDir.mkdirs();
            broadcastProgress("Extracting instance...");
            extractZip(zipFile, instanceDir);
        }

        // Re-root: the game files may sit inside a wrapper folder (e.g. "game/RimWorldLinux") at any
        // depth. Find RimWorldLinux and lift its folder's contents to the instance top, dropping the
        // wrappers, so isInstalled() (which checks the root) passes. If it's somehow missing after
        // extraction, delete the whole instance dir — never leave an orphaned, hidden instance.
        // (GOG extraction already lands RimWorldLinux at the root, so this is a no-op there.)
        // RimWorld 1.7 has no RimWorldLinux: its marker is RimWorld.runtimeconfig.json (Waylith on .NET).
        String marker = findFile(instanceDir, C.files.RIMWORLD_BIN) == null
                && findFile(instanceDir, WAYLITH_MARKER) != null ? WAYLITH_MARKER : C.files.RIMWORLD_BIN;
        File bin = new File(instanceDir, marker);
        if (!bin.exists()) {
            File found = findFile(instanceDir, marker);
            if (found == null) {
                deleteDir(instanceDir);
                throw new Exception("RimWorldLinux not found after extraction — nothing was installed.");
            }
            File gameRoot = found.getParentFile();
            if (gameRoot != null && !gameRoot.equals(instanceDir)) {
                broadcastProgress("Flattening directory structure...");
                reRoot(gameRoot, instanceDir);
            }
            bin = new File(instanceDir, marker);
        }
        if (marker.equals(C.files.RIMWORLD_BIN)) bin.setExecutable(true);

        // Expansion installers handed over with the game (the GOG downloader sends every expansion
        // already on the phone). Their payload is game-relative — Data/<Expansion> — so they go into
        // the instance root now that the game is in place, just as the install screen adds one to an
        // existing instance. A broken one fails the whole install and removes the instance: a
        // half-extracted expansion folder would break the game in ways far harder to trace.
        if (extraInstallers != null) {
            for (String path : extraInstallers) {
                File dlc = new File(path);
                try {
                    if (!dlc.isFile()) throw new IOException("file not found");
                    broadcastProgress("Adding " + dlc.getName() + "...");
                    GogInstallerExtractor.extract(dlc, instanceDir,
                            new File(storage.getCachePath()), this::broadcastProgress);
                } catch (Exception e) {
                    deleteDir(instanceDir);
                    throw new Exception("Could not add " + dlc.getName() + ": " + e.getMessage()
                            + ". Nothing was installed.");
                }
            }
        }

        // Game-fix reference assets must exist before configure (steam-lib normalization reads
        // them from files/gamefix). Idempotent; normally a no-op after first app start.
        RimWorldInstanceSetup.ensureGameFixAssets(getApplicationContext());
        // Written for every 1.6 instance (box64 needs it if the instance is ever switched to it);
        // the message names the engine the instance will actually start on.
        if (RimWorldInstanceSetup.configureDetected(instanceDir))
            broadcastProgress(GpuDriverAdvisor.runsNative(instanceName)
                    ? "Engine: native (the game's own engine for Android, Vulkan)."
                    : "Configured RimWorld 1.6 renderer and texture compression.");

        // The install-time save fix (Assembly-CSharp bspatch) used to run here. Removed entirely
        // 2026-08-28: the save-bug root (box64's broken Android qsort mis-building Mono IMT
        // tables) is fixed at the root in box64/wrappedlibc.c. Rollback lives in git history.

        prefs.setLastInstanceName(instanceName);
        prefs.setDependenciesInstalled(true);

        // Completeness gate: a repack/tarball can contain RimWorldLinux yet be missing the base game
        // content (Data/Core), and RimWorld then dies at startup in ModLister — long after a bare
        // "Installed" would have told the user everything is fine. Warn HERE with the exact missing
        // files so they know it's their game copy, not the app. The instance is left in place (they may
        // want to add the files) but we do NOT claim success. See GameInstance.missingCoreFiles().
        java.util.List<String> missing =
                new com.rimdroid.game.GameInstance(instanceName).missingCoreFiles();
        if (!missing.isEmpty()) {
            broadcastDone(false, "Instance '" + instanceName + "' is INCOMPLETE — this copy of the game "
                    + "is missing: " + String.join(", ", missing) + ". RimWorld can't start without the "
                    + "base game content (Data/Core). Use a complete copy — the in-app Download gives a "
                    + "clean one.");
            return;
        }

        broadcastProgress("Instance installed.");
        broadcastDone(true, "Instance '" + instanceName + "' installed — ready to launch");
    }

    // =========================================================================
    // INSTALL DEPS FROM ASSETS (libs.tar.xz)
    // =========================================================================

    /** TASK_INSTALL_DEPS entry point: extract the bundle, then signal completion to the UI. */
    private void installDepsFromAssets() throws Exception {
        ensureDepsExtracted();
        broadcastDone(true, "Renderer libraries installed");
    }

    /**
     * Extract assets/bundles/libs.tar.xz into the deps dir (renderer libs, x86_64 game + X11 client libs,
     * Vulkan drivers, fmod, …) and stamp the current bundle revision. Overwrites in place, so it also
     * refreshes an older on-disk bundle after a BUNDLE_VERSION bump. No broadcastDone — safe to call as a
     * sub-step of another install task.
     */
    private void ensureDepsExtracted() throws Exception {
        broadcastProgress("Installing renderer libraries from assets...");
        File depsDir = new File(storage.getHomePath(), C.deps.ROOT);
        depsDir.mkdirs();
        try (InputStream in = getAssets().open(C.assets.BUNDLES_LIBS)) {
            File tarFile = new File(storage.getCachePath(), "libs.tar.xz");
            copyStream(in, tarFile);
            extractTarXz(tarFile, depsDir);
            tarFile.delete();
        }
        prefs.setDependenciesInstalled(true);
    }

    private void extractTarXz(File tarXz, File destDir) throws Exception {
        destDir.mkdirs();
        try (InputStream fin = new FileInputStream(tarXz);
             XZCompressorInputStream xzIn = new XZCompressorInputStream(new BufferedInputStream(fin));
             TarArchiveInputStream tarIn = new TarArchiveInputStream(new BufferedInputStream(xzIn, 1024 * 1024))) {
            TarArchiveEntry entry;
            while ((entry = tarIn.getNextEntry()) != null) {
                File out = new File(destDir, entry.getName());
                if (!out.getCanonicalPath().startsWith(destDir.getCanonicalPath()))
                    throw new Exception("Path traversal in archive: " + entry.getName());
                if (entry.isSymbolicLink()) {
                    Files.createSymbolicLink(out.toPath(),
                            java.nio.file.Paths.get(entry.getLinkName()));
                } else if (entry.isDirectory()) {
                    out.mkdirs();
                } else {
                    File parent = out.getParentFile();
                    if (parent != null && !parent.isDirectory()) parent.mkdirs();
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        byte[] buf = new byte[65536];
                        int len;
                        while ((len = tarIn.read(buf)) != -1) fos.write(buf, 0, len);
                    }
                }
            }
        }
    }

    // =========================================================================
    // HELPERS
    // =========================================================================

    private void extractZip(File zipFile, File destDir) throws IOException {
        destDir.mkdirs();
        int total = 0, done = 0;
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(zipFile)) { total = zf.size(); }
        catch (IOException ignored) { }
        long lastPost = 0;
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(zipFile))) {
            ZipEntry entry;
            byte[] buf = new byte[65536];
            while ((entry = zis.getNextEntry()) != null) {
                done++;
                long now = android.os.SystemClock.uptimeMillis();
                if (total > 0 && now - lastPost >= 300) {   // the launcher's bar and the notification
                    lastPost = now;
                    int pct = Math.min(100, done * 100 / total);
                    postState(null, null, pct);
                    updateNotification(pct);
                }
                File out = new File(destDir, entry.getName());
                if (entry.isDirectory()) {
                    out.mkdirs();
                } else {
                    out.getParentFile().mkdirs();
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        int len;
                        while ((len = zis.read(buf)) != -1) fos.write(buf, 0, len);
                    }
                }
                zis.closeEntry();
            }
        }
    }

    /** True if the archive contains an entry whose file name (last path segment) equals {@code fileName}.
     *  Uses ZipFile (reads the central directory directly) so it's instant even for a ~200MB game zip. */
    /** The file that marks a RimWorld 1.7 (Waylith / .NET) build, which has no RimWorldLinux. */
    private static final String WAYLITH_MARKER = "RimWorld.runtimeconfig.json";

    private boolean zipContainsEntry(File zipFile, String fileName) throws IOException {
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(zipFile)) {
            java.util.Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                String n = en.nextElement().getName();
                int slash = n.lastIndexOf('/');
                String base = (slash >= 0) ? n.substring(slash + 1) : n;
                if (base.equals(fileName)) return true;
            }
        }
        return false;
    }

    /**
     * Move every child of {@code gameRoot} up to {@code instanceDir}, then remove the now-empty wrapper
     * folders between them. {@code gameRoot} must be a descendant of {@code instanceDir}. This lifts a
     * nested game ("instance/game/RimWorldLinux*") to the instance root so isInstalled() passes.
     */
    private void reRoot(File gameRoot, File instanceDir) throws IOException {
        // The top wrapper folder can share a name with something inside the game: a zip holding
        // "RimWorld/..." with 1.7's own "RimWorld" executable in it stopped with "Name clash"
        // (2026-10-18). The wrapper goes out of the way under a temporary name first.
        File top = gameRoot;
        while (top.getParentFile() != null && !top.getParentFile().equals(instanceDir)) top = top.getParentFile();
        if (instanceDir.equals(top.getParentFile())) {
            File moved = new File(instanceDir, ".rd_wrapper_" + System.currentTimeMillis());
            if (top.renameTo(moved)) {
                String rest = gameRoot.getPath().substring(top.getPath().length());
                gameRoot = new File(moved.getPath() + rest);
            }
        }
        File[] kids = gameRoot.listFiles();
        if (kids != null) {
            for (File k : kids) {
                File target = new File(instanceDir, k.getName());
                if (target.exists())
                    throw new IOException("Name clash while flattening: " + k.getName());
                if (!k.renameTo(target))
                    throw new IOException("Could not move " + k.getName() + " to the instance root");
            }
        }
        // Delete the wrapper chain from gameRoot up to (but not including) instanceDir.
        File p = gameRoot;
        while (p != null && !p.equals(instanceDir)) {
            File parent = p.getParentFile();
            deleteDir(p);
            p = parent;
        }
    }

    private File findFile(File dir, String name) {
        if (!dir.isDirectory()) return null;
        File[] files = dir.listFiles();
        if (files == null) return null;
        for (File f : files) {
            if (f.isFile() && f.getName().equals(name)) return f;
            if (f.isDirectory()) {
                File found = findFile(f, name);
                if (found != null) return found;
            }
        }
        return null;
    }

    private void deleteDir(File dir) {
        if (dir == null) return;
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) {
            if (f.isDirectory()) deleteDir(f);
            else f.delete();
        }
        dir.delete();
    }

    private void copyStream(InputStream in, File dest) throws IOException {
        dest.getParentFile().mkdirs();
        byte[] buf = new byte[65536];
        try (FileOutputStream out = new FileOutputStream(dest)) {
            int len;
            while ((len = in.read(buf)) != -1) out.write(buf, 0, len);
        }
    }

    // =========================================================================
    // BROADCASTS
    // =========================================================================

    private void broadcastProgress(String msg) {
        Log.d(TAG, msg);
        postState(null, msg, -1);
        Intent i = new Intent(BROADCAST_PROGRESS);
        i.setPackage(getPackageName());   // explicit target so RECEIVER_NOT_EXPORTED receivers get it
        i.putExtra(EXTRA_MESSAGE, msg);
        sendBroadcast(i);
    }

    private void broadcastDone(boolean success, String msg) {
        Log.i(TAG, msg);
        toast("✓ " + msg);   // ✓ — always visible, even on other screens
        Intent i = new Intent(BROADCAST_DONE);
        i.setPackage(getPackageName());
        i.putExtra(EXTRA_SUCCESS, success);
        i.putExtra(EXTRA_MESSAGE, msg);
        sendBroadcast(i);
    }

    private void broadcastError(String msg) {
        Log.e(TAG, "ERROR: " + msg);
        toast("Install failed: " + (msg != null ? msg : "unknown error"));
        Intent i = new Intent(BROADCAST_ERROR);
        i.setPackage(getPackageName());
        i.putExtra(EXTRA_MESSAGE, msg);
        sendBroadcast(i);
    }

    // =========================================================================
    // NOTIFICATION
    // =========================================================================

    private void createNotificationChannel() {
        NotificationChannel ch = new NotificationChannel(
                CHANNEL, "Installation", NotificationManager.IMPORTANCE_LOW);
        getSystemService(NotificationManager.class).createNotificationChannel(ch);
    }

    private void updateNotification(int percent) {
        Notification n = new NotificationCompat.Builder(this, CHANNEL)
                .setContentTitle("RimDroid")
                .setContentText("Installing... " + percent + "%")
                .setSmallIcon(android.R.drawable.ic_popup_sync)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(100, percent, false)
                .build();
        getSystemService(NotificationManager.class).notify(NOTIF_ID, n);
    }

    private Notification buildNotification(String text) {
        return new NotificationCompat.Builder(this, CHANNEL)
                .setContentTitle("RimDroid")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_popup_sync)
                .setOngoing(true)
                .build();
    }

    // =========================================================================
    // STATIC STARTERS
    // =========================================================================

    public static void startInstallInstance(Context ctx, String zipPath, String instanceName) {
        startInstallInstance(ctx, zipPath, instanceName, null);
    }

    /** @param extraInstallers GOG expansion installers to add after the game; null or empty for none. */
    public static void startInstallInstance(Context ctx, String zipPath, String instanceName,
                                            String[] extraInstallers) {
        Intent i = new Intent(ctx, InstallerService.class);
        i.putExtra(EXTRA_TASK, TASK_INSTALL_INSTANCE);
        i.putExtra(EXTRA_ZIP_PATH, zipPath);
        i.putExtra(EXTRA_INSTANCE_NAME, instanceName);
        if (extraInstallers != null && extraInstallers.length > 0)
            i.putExtra(EXTRA_EXTRA_INSTALLERS, extraInstallers);
        ctx.startForegroundService(i);
    }

    public static void startUpdateInstance(Context ctx, String zipPath, String instanceName) {
        Intent i = new Intent(ctx, InstallerService.class);
        i.putExtra(EXTRA_TASK, TASK_UPDATE_INSTANCE);
        i.putExtra(EXTRA_ZIP_PATH, zipPath);
        i.putExtra(EXTRA_INSTANCE_NAME, instanceName);
        ctx.startForegroundService(i);
    }

    public static void startRestoreInstance(Context ctx, String instanceName) {
        Intent i = new Intent(ctx, InstallerService.class);
        i.putExtra(EXTRA_TASK, TASK_RESTORE_INSTANCE);
        i.putExtra(EXTRA_INSTANCE_NAME, instanceName);
        ctx.startForegroundService(i);
    }

    public static void startInstallDeps(Context ctx) {
        Intent i = new Intent(ctx, InstallerService.class);
        i.putExtra(EXTRA_TASK, TASK_INSTALL_DEPS);
        ctx.startForegroundService(i);
    }
}
