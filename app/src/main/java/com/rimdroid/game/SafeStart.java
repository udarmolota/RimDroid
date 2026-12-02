package com.rimdroid.game;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Properties;

/**
 * Safe start (2026-12-03, after Zomdroid's): one launch of an instance with no mods, the game's
 * default options and the launcher's defaults, to tell "this instance is broken by its mods or
 * settings" from "the game does not start on this phone".
 *
 * The game gets its own data folder for that run ({@code -savedatafolder=<instance>/safe-start},
 * emptied first; RimWorld 1.5-1.7 all take it): none of the player's mods, options or saves are even
 * read, and nothing of theirs is written. The launcher's own settings for the instance read as a new
 * instance's while the run is on (InstanceSettings: empty preferences, written nowhere).
 *
 * The outcome is kept on disk, since the game runs in other processes or takes the launcher down:
 * "running" when it starts, "passed" once the game reaches its main menu, "failed" if the game is
 * gone before that. The main menu is when RimWorld writes Config/LastPlayedVersion.txt into an empty
 * data folder: Root.Start loads all play data first and only then initializes the menu
 * (UIRoot_Entry.Init -> VersionUpdateDialogMaker -> LastPlayedVersion), the one caller there is.
 */
public final class SafeStart {
    private static final String TAG = "RimDroid/SafeStart";

    public static final String DIR = "safe-start";
    private static final String STATE_FILE = "safe-start.properties";

    public static final String RUNNING = "running", PASSED = "passed", FAILED = "failed";

    private SafeStart() {}

    /** The game's data folder for the safe run. */
    public static File dataDir(File gameDir) { return new File(gameDir, DIR); }

    private static File stateFile(File gameDir) { return new File(gameDir, STATE_FILE); }

    /** The menu marker: the game writes it once it reaches its main menu. */
    private static File menuMarker(File gameDir) { return new File(dataDir(gameDir), "Config/LastPlayedVersion.txt"); }

    private static Properties read(File gameDir) {
        Properties p = new Properties();
        File f = stateFile(gameDir);
        if (f.isFile()) {
            try (FileInputStream in = new FileInputStream(f)) { p.load(in); } catch (IOException ignored) { }
        }
        return p;
    }

    private static void write(File gameDir, String state) {
        Properties p = new Properties();
        p.setProperty("state", state);
        p.setProperty("time", String.valueOf(System.currentTimeMillis()));
        try (FileOutputStream out = new FileOutputStream(stateFile(gameDir))) {
            p.store(out, "RimDroid safe start");
        } catch (IOException e) {
            Log.w(TAG, "cannot write the safe-start state: " + e);
        }
    }

    /** A safe run of this instance is on (or died without the launcher noticing yet). */
    public static boolean isRunning(File gameDir) {
        return gameDir != null && RUNNING.equals(read(gameDir).getProperty("state"));
    }

    /** Empties the safe data folder and marks the run as started. */
    public static void begin(File gameDir) {
        File dir = dataDir(gameDir);
        deleteTree(dir);
        if (!dir.mkdirs()) Log.w(TAG, "cannot create " + dir);
        write(gameDir, RUNNING);
        Log.i(TAG, "safe start of " + gameDir.getName());
    }

    /** The game's command-line argument for its data folder during a safe run, else null. */
    public static String gameArgument(File gameDir) {
        return isRunning(gameDir) ? "-savedatafolder=" + dataDir(gameDir).getAbsolutePath() : null;
    }

    /**
     * Settles a run: "passed" once the menu marker is there, "failed" when no game process is left.
     * Returns the new state when this call changed it (for the launcher's one-time message), else null.
     */
    public static String settle(Context context, File gameDir) {
        if (!isRunning(gameDir)) return null;
        if (menuMarker(gameDir).isFile()) {
            write(gameDir, PASSED);
            return PASSED;
        }
        if (!com.rimdroid.InstanceShortcuts.isGameRunning(context)) {
            write(gameDir, FAILED);
            return FAILED;
        }
        return null;
    }

    /** For report.txt: "never tried", "running", or "passed 03.12 14:20" / "failed ...". */
    public static String describe(File gameDir) {
        Properties p = read(gameDir);
        String state = p.getProperty("state");
        if (state == null) return "never tried";
        long time = 0;
        try { time = Long.parseLong(p.getProperty("time", "0")); } catch (NumberFormatException ignored) { }
        String when = time > 0 ? " " + new SimpleDateFormat("dd.MM HH:mm", Locale.US).format(new Date(time)) : "";
        return state + when;
    }

    /**
     * The safe run's Config/ModsConfig.xml as the game writes it on a first start (Core and the
     * installed DLC), plus RimDroid's own built-in mod when the engine needs it: the native engine's
     * bridge (list scrolling, DDS textures) patches through it. Only RimDroid's code, never a player's mod.
     */
    public static void writeModsConfig(File gameDir, boolean withBuiltinMod) {
        try {
            org.w3c.dom.Document doc = com.rimdroid.mods.ModList.newConfig(gameDir);
            if (withBuiltinMod) {
                org.w3c.dom.Element active = (org.w3c.dom.Element) doc.getElementsByTagName("activeMods").item(0);
                org.w3c.dom.Element li = doc.createElement("li");
                li.setTextContent(com.rimdroid.BuiltinControllerUiMod.PACKAGE_ID);
                org.w3c.dom.Node core = active.getFirstChild();
                while (core != null && !(core instanceof org.w3c.dom.Element)) core = core.getNextSibling();
                active.insertBefore(li, core != null ? core.getNextSibling() : null);   // right after Core
            }
            File config = new File(dataDir(gameDir), "Config/ModsConfig.xml");
            File parent = config.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("cannot create " + parent);
            javax.xml.transform.Transformer t = javax.xml.transform.TransformerFactory.newInstance().newTransformer();
            t.setOutputProperty(javax.xml.transform.OutputKeys.INDENT, "yes");
            t.transform(new javax.xml.transform.dom.DOMSource(doc), new javax.xml.transform.stream.StreamResult(config));
        } catch (Exception e) {
            Log.w(TAG, "cannot write the safe-start ModsConfig.xml: " + e);
        }
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.isDirectory() ? f.listFiles() : null;
        if (kids != null) for (File k : kids) deleteTree(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
