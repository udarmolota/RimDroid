package com.rimdroid;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.os.Build;

import com.rimdroid.game.GameInstance;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * report.txt, the first file of a bug report zip (2026-12-02, after Zomdroid's): one page with the
 * device, the instance and its settings, a "Diagnosis:" block and the last three exits, so a report
 * can be read at a glance without opening every log.
 *
 * The diagnosis only points. Every rule is a failure once worked out by hand from a report; the logs
 * themselves are still in the zip, and "nothing known found" means nothing known, not nothing wrong.
 */
public final class ReportSummary {
    /** Only the end of each log is read: failures are at the end, and logs can be huge. */
    private static final int TAIL_BYTES = 2 * 1024 * 1024;

    /** SHA-256 of the release signing certificate (projects_keys/udarmolota_release.p12). */
    private static final String RELEASE_CERT_SHA256 =
            "F85A437A5090FB84B9EB2A4CBFF5ABC07E4D3BA2D5C4BE0259636F3A624ED2C6";

    private ReportSummary() {}

    private static final class Rule {
        final Pattern pattern;
        final String finding;
        Rule(String regex, String finding) { pattern = Pattern.compile(regex); this.finding = finding; }
    }

    /** Signatures in the logs and what each means. Add a rule whenever a report is worked out by hand. */
    private static final Rule[] LOG_RULES = {
            new Rule("No windowing backend could start",
                    "This RimWorld 1.7 build needs a newer RimDroid (it opens its window through the engine's own Android backend)."),
            new Rule("VK_ERROR_DEVICE_LOST|DEVICE LOST|DeviceLost",
                    "The Vulkan driver crashed (device lost): try another driver or renderer in the instance settings."),
            new Rule("OutOfMemoryException|OutOfMemoryError|Out of memory",
                    "The game ran out of memory: fewer texture-heavy mods, texture compression Low or Ultra low."),
            new Rule("ReflectionTypeLoadException|Could not load file or assembly|TypeLoadException|MissingMethodException",
                    "A mod's code does not fit this game version (assembly load / missing method): check the mod versions."),
            new Rule("HarmonyLib[^\\n]*Exception|Harmony[^\\n]*[Pp]atch[^\\n]*(failed|error)|Exception from patch",
                    "A mod's Harmony patch failed: the mod named next to it in Player.log is the first suspect."),
            new Rule("XML error|Error in Xml|XmlException",
                    "A mod has broken XML (defs or patches): Player.log names the file."),
            new Rule("Could not find think node",
                    "The save was made with another mod list (\"Could not find think node\"): usually harmless."),
    };

    /** The whole report.txt. Never throws: a part that fails says so and the rest goes on. */
    public static String build(Context ctx, GameInstance gi) {
        StringBuilder sb = new StringBuilder(2048);
        sb.append("=== RimDroid Bug Report ===\n");
        File gamePath = gi != null ? new File(gi.getGamePath()) : null;
        List<ApplicationExitInfo> exits = exits(ctx);
        try {
            sb.append(diagnosis(gi, gamePath, exits));
        } catch (Throwable t) {
            sb.append("Diagnosis: failed (").append(t).append(")\n");
        }
        sb.append("Device   : ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("Android  : ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("RimDroid : ").append(BuildConfig.VERSION_NAME).append(" (").append(BuildConfig.VERSION_CODE)
                .append(BuildConfig.DEBUG ? ", debug build" : "").append("), build ")
                .append(BuildConfig.GIT_COMMIT).append(' ').append(BuildConfig.BUILD_DAY).append('\n');
        sb.append("Installed: ").append(installedDay(ctx)).append('\n');
        sb.append("Signed   : ").append(signature(ctx)).append('\n');
        if (gi != null) {
            try { sb.append(instanceLines(gi, gamePath)); }
            catch (Throwable t) { sb.append("Instance : ").append(gi.getName()).append(" (settings unreadable: ").append(t).append(")\n"); }
        } else {
            sb.append("Instance : (none)\n");
        }
        sb.append("RAM      : ").append(ram(ctx)).append('\n');
        if (gamePath != null) sb.append("Safe start: ").append(com.rimdroid.game.SafeStart.describe(gamePath)).append('\n');
        sb.append("Last exits:\n");
        if (exits.isEmpty()) sb.append("           (none recorded)\n");
        SimpleDateFormat fmt = new SimpleDateFormat("dd.MM HH:mm:ss", Locale.US);
        for (int i = 0; i < Math.min(3, exits.size()); i++) {
            ApplicationExitInfo e = exits.get(i);
            sb.append("           ").append(fmt.format(new Date(e.getTimestamp()))).append(' ')
              .append(e.getProcessName()).append(": ").append(exitLine(e))
              .append(e.getRss() > 0 ? ", rss " + e.getRss() / 1024 + " MB" : "").append('\n');
        }
        sb.append("===========================\n");
        return sb.toString();
    }

    // ---- instance ----

    private static String instanceLines(GameInstance gi, File gamePath) {
        InstanceSettings s = gi.settings();
        StringBuilder sb = new StringBuilder();
        String version = InstanceUpdater.versionOf(gamePath);
        boolean waylith = com.rimdroid.game.DotnetEngine.isWaylith(gi);
        sb.append("Instance : ").append(gi.getName()).append(" (")
          .append(version.isEmpty() ? "version unknown" : version)
          .append(gi.isComplete() ? "" : ", INCOMPLETE game files").append(")\n");
        String engine;
        if (waylith) engine = ".NET (RimWorld 1.7)";
        else switch (s.getEngine()) {
            case InstanceSettings.ENGINE_NATIVE: engine = "native engine"; break;
            case InstanceSettings.ENGINE_BOX64_MONO: engine = "box64 + native ARM64 Mono"; break;
            default: engine = "box64"; break;
        }
        sb.append("Engine   : ").append(engine);
        if (!waylith && s.getEngine() != InstanceSettings.ENGINE_NATIVE) {
            String so = s.getVulkanDriverSo();
            sb.append(", renderer ").append(s.getRenderer().name())
              .append(", driver ").append(so == null || so.isEmpty() ? "system" : so);
            if (s.isCompatibilityMode()) sb.append(", compatibility mode ON");
        }
        sb.append('\n');
        int tier = s.getTexTier();
        sb.append("Video    : render scale ").append(s.getRenderScalePercent()).append(" %")
          .append(s.getFixedResMode() != InstanceSettings.FIXED_NONE ? " (black margins)" : "")
          .append(", textures ").append(tier == InstanceSettings.TEX_ULTRA ? "Ultra low"
                  : tier == InstanceSettings.TEX_LOW ? "Low" : "No compression")
          .append(", FPS cap ").append(s.getFpsCap() > 0 ? String.valueOf(s.getFpsCap()) : "off");
        if (waylith) sb.append(", text ").append(s.getTextScale()).append(" %");
        sb.append('\n');
        String env = s.getEnvVars();
        if (env != null && !env.trim().isEmpty()) sb.append("Env vars : ").append(env.trim()).append('\n');
        List<String> active = com.rimdroid.mods.ModList.activeOrder(gamePath);
        if (active == null) {
            sb.append("Mods     : no ModsConfig.xml yet (the game was never started)\n");
        } else {
            List<String> mods = new ArrayList<>();
            for (String id : active) if (!id.startsWith("ludeon.rimworld")) mods.add(id);
            sb.append("Mods     : ").append(mods.size()).append(" active");
            List<String> dlc = new ArrayList<>();
            for (String id : active) if (id.startsWith("ludeon.rimworld.")) dlc.add(id.substring("ludeon.rimworld.".length()));
            sb.append(dlc.isEmpty() ? ", no DLC" : ", DLC " + String.join(", ", dlc)).append('\n');
            int shown = Math.min(20, mods.size());
            for (int i = 0; i < shown; i++) sb.append("           ").append(mods.get(i)).append('\n');
            if (mods.size() > shown) sb.append("           ... and ").append(mods.size() - shown).append(" more (ModsConfig.xml)\n");
        }
        return sb.toString();
    }

    // ---- diagnosis ----

    private static String diagnosis(GameInstance gi, File gamePath, List<ApplicationExitInfo> exits) {
        Set<String> findings = new LinkedHashSet<>();
        if (!exits.isEmpty()) {
            ApplicationExitInfo last = exits.get(0);
            switch (last.getReason()) {
                case ApplicationExitInfo.REASON_LOW_MEMORY:
                    findings.add("Android closed the app for memory at the last exit (low-memory kill): close other apps,"
                            + " set texture compression to Low or Ultra low, fewer texture-heavy mods.");
                    break;
                case ApplicationExitInfo.REASON_CRASH_NATIVE:
                    findings.add("The last exit was a native crash (" + exitLine(last) + "): the game logs stop without an error.");
                    break;
                case ApplicationExitInfo.REASON_ANR:
                    findings.add("The game hung and Android closed it (ANR): the stuck thread's stack is in exit_info.txt.");
                    break;
                case ApplicationExitInfo.REASON_CRASH:
                    findings.add("The last exit was a Java crash in the launcher: the stack is in logcat.txt / crash log.");
                    break;
                default:
                    break;
            }
            // Memory kills of the game a few exits back, not only the last one: a player who kept retrying
            // ends on some other exit (a swipe, an abort), and the kills during loading are the cause
            // (Vehicle Framework + 50 mods on 8 GB, 2026-12-03: five kills in half an hour, then a SIGABRT).
            int kills = 0;
            for (ApplicationExitInfo e : exits)
                if (e.getReason() == ApplicationExitInfo.REASON_LOW_MEMORY && isGameExit(e)) kills++;
            if (kills >= 2 && last.getReason() != ApplicationExitInfo.REASON_LOW_MEMORY)
                findings.add("Android closed the game for memory " + kills + " times in the last " + exits.size()
                        + " exits (often while loading mods): close other apps, set texture compression to Ultra low,"
                        + " fewer texture-heavy mods.");
            else if (kills >= 2)
                findings.add("It was not the first memory kill: " + kills + " in the last " + exits.size() + " exits.");
        }
        if (gi != null && gamePath != null) {
            // An active DLC missing from the game folder: the world loads grey, with nothing on it.
            List<String> active = com.rimdroid.mods.ModList.activeOrder(gamePath);
            if (active != null) for (String id : active) {
                if (!id.startsWith("ludeon.rimworld.")) continue;
                String name = id.substring("ludeon.rimworld.".length());
                String folder = Character.toUpperCase(name.charAt(0)) + name.substring(1);
                if (!new File(gamePath, "Data/" + folder).isDirectory())
                    findings.add("DLC " + folder + " is active but not in the game folder (Data/" + folder
                            + "): add it to the instance or turn it off, or the world loads grey.");
            }
            String text = logText(gi, gamePath);
            for (Rule rule : LOG_RULES) if (rule.pattern.matcher(text).find()) findings.add(rule.finding);
        }
        if (findings.isEmpty()) return "Diagnosis: nothing known found\n";
        StringBuilder sb = new StringBuilder("Diagnosis:\n");
        for (String f : findings) sb.append("  - ").append(f).append('\n');
        return sb.toString();
    }

    /** The end of the logs of the latest run, every engine's. */
    private static String logText(GameInstance gi, File gamePath) {
        File user = gi.getUserDataDir();
        File[] logs = {
                new File(user, "Player.log"),                       // box64 / native engine
                new File(new File(user, "Logs"), "Player.log"),     // RimWorld 1.7
                new File(gamePath, "dotnet.log"),
                new File(gamePath, "rimdroid.log"),
                new File(gamePath, com.rimdroid.game.NativeLog.FILE),
        };
        StringBuilder sb = new StringBuilder();
        for (File f : logs) {
            if (!f.isFile()) continue;
            try { sb.append(tail(f)).append('\n'); } catch (IOException ignored) { }
        }
        return sb.toString();
    }

    private static String tail(File file) throws IOException {
        try (RandomAccessFile f = new RandomAccessFile(file, "r")) {
            long len = f.length(), start = Math.max(0, len - TAIL_BYTES);
            byte[] buf = new byte[(int) (len - start)];
            f.seek(start);
            f.readFully(buf);
            return new String(buf, StandardCharsets.UTF_8);
        }
    }

    // ---- system ----

    private static List<ApplicationExitInfo> exits(Context ctx) {
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            return am.getHistoricalProcessExitReasons(ctx.getPackageName(), 0, 12);   // 3 shown, 12 for the memory-kill count
        } catch (Throwable t) {
            return new ArrayList<>();
        }
    }

    /** The game's process: the 1.7 (:clr) or native (:unity) one, or the main one when it was big (box64 runs
     *  the game in the launcher's process). A launcher idling in the background is killed for memory all the time. */
    private static boolean isGameExit(ApplicationExitInfo e) {
        String p = e.getProcessName();
        return p != null && (p.endsWith(":clr") || p.endsWith(":unity") || e.getRss() > 500 * 1024);
    }

    private static String exitLine(ApplicationExitInfo e) {
        switch (e.getReason()) {
            case ApplicationExitInfo.REASON_EXIT_SELF: return "exit " + e.getStatus() + " (normal)";
            case ApplicationExitInfo.REASON_LOW_MEMORY: return "LOW MEMORY kill";
            case ApplicationExitInfo.REASON_ANR: return "ANR (hang)";
            case ApplicationExitInfo.REASON_CRASH: return "Java crash";
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return "native crash" + signal(e.getStatus());
            case ApplicationExitInfo.REASON_SIGNALED: return "killed by signal" + signal(e.getStatus());
            case ApplicationExitInfo.REASON_USER_REQUESTED: return "closed by the user (swipe / force stop)";
            case ApplicationExitInfo.REASON_USER_STOPPED: return "stopped by the user";
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE: return "killed for excessive resource use";
            case ApplicationExitInfo.REASON_FREEZER: return "killed while frozen in the background";
            case ApplicationExitInfo.REASON_DEPENDENCY_DIED: return "a process it depended on died";
            case ApplicationExitInfo.REASON_PACKAGE_UPDATED: return "the app was updated";
            case ApplicationExitInfo.REASON_PERMISSION_CHANGE: return "a permission was changed";
            default: return "reason " + e.getReason();
        }
    }

    private static String signal(int status) {
        switch (status) {
            case 3: return " SIGQUIT (3)";
            case 6: return " SIGABRT (6)";
            case 7: return " SIGBUS (7)";
            case 9: return " SIGKILL (9)";
            case 11: return " SIGSEGV (11)";
            default: return status != 0 ? " (" + status + ")" : "";
        }
    }

    private static String ram(Context ctx) {
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            return String.format(Locale.US, "%.1f GB total, %.1f GB available%s",
                    mi.totalMem / 1073741824.0, mi.availMem / 1073741824.0, mi.lowMemory ? " (LOW now)" : "");
        } catch (Throwable t) {
            return "unknown";
        }
    }

    /** Day this APK was installed or last updated on the phone (Android keeps it per package). */
    private static String installedDay(Context ctx) {
        try {
            long t = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).lastUpdateTime;
            return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(t));
        } catch (Throwable t) {
            return "unknown";
        }
    }

    /**
     * True when the installed APK is not signed with the release key: a copy repacked by someone else.
     * Debug builds and local release builds (Android Studio's debug key) never count.
     */
    public static boolean isRepacked(Context ctx) {
        return !BuildConfig.DEBUG && signature(ctx).startsWith("other key");
    }

    /** "release key", "debug key" (Android Studio), or "other key (first 8 hex)": a repacked copy. */
    private static String signature(Context ctx) {
        try {
            android.content.pm.PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(),
                    android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES);
            android.content.pm.Signature[] sigs = pi.signingInfo.getApkContentsSigners();
            if (sigs == null || sigs.length == 0) return "unknown";
            byte[] cert = sigs[0].toByteArray();
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(cert);
            StringBuilder hex = new StringBuilder();
            for (byte b : d) hex.append(String.format(Locale.US, "%02X", b));
            if (RELEASE_CERT_SHA256.contentEquals(hex)) return "release key";
            java.security.cert.X509Certificate x = (java.security.cert.X509Certificate)
                    java.security.cert.CertificateFactory.getInstance("X.509")
                            .generateCertificate(new java.io.ByteArrayInputStream(cert));
            if (x.getSubjectX500Principal().getName().contains("CN=Android Debug")) return "debug key";
            return "other key (" + hex.substring(0, 8) + ")";
        } catch (Throwable t) {
            return "unknown";
        }
    }
}
