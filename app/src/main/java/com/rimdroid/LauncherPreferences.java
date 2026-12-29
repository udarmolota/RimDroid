package com.rimdroid;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Arrays;
import java.util.List;

public class LauncherPreferences {

    // Must match names used in rimdroid.c / rimdroid_globals.h
    public enum Renderer {
        GL4ES("libGL.so.1"),
        ZINK_ZFA("libGL.so.1"),       // Mesa Zink via ZFA window (GPU, Vulkan)
        ZINK_OSMESA("libGL.so.1"),    // Mesa Zink via OSMesa (unused fallback)
        // MobileGlues: desktop GL 4.0 translated to the phone's own GLES 3.2 driver — hardware
        // rendering with ZERO Vulkan involved. First full RimWorld 1.5 session 2026-08-09 (S25,
        // 62 fps single-thread, see memory gl_translator_smoke). Launch-wise it is the GL4ES/EGL
        // plumbing with libmobileglues.so; GameLauncher maps it there and rimdroid.c never sees
        // this enum name (it receives the GL4ES token).
        MOBILEGLUES("libGL.so.1");

        public final String libName;
        Renderer(String libName) { this.libName = libName; }
    }

    public enum VulkanDriver {
        SYSTEM(null),
        CUSTOM("custom_driver.so"),
        TURNIP_ADRENO("libvulkan_freedreno.so"),
        MALEOON("libvulkan_maleoon.so");

        @Nullable public final String libName;
        VulkanDriver(@Nullable String libName) { this.libName = libName; }
    }

    /** One selectable Vulkan/Turnip driver: the .so file name in the deps dir + a UI label. */
    public static final class VulkanDriverOption {
        public final String soName;   // file in dependencies/android-arm64-v8a/
        public final String label;    // shown in the settings spinner
        public VulkanDriverOption(String soName, String label) {
            this.soName = soName; this.label = label;
        }
        @NonNull @Override public String toString() { return label; }
    }

    // The drivers bundled in assets/bundles/libs.tar.xz (android-arm64-v8a/).
    // The first string (soName) must match the archive member; the second is the
    // UI label shown in the settings spinner.
    // soName "" is the special "System" option: do NOT inject a bundled Turnip ICD,
    // let the phone's own Vulkan driver handle it (experimental; may work on Mali /
    // Dimensity, or with ANGLE enabled in the phone's developer options).
    public static final String SYSTEM_VULKAN_DRIVER_SO = "";

    public static final List<VulkanDriverOption> VULKAN_DRIVERS = Arrays.asList(
        new VulkanDriverOption(SYSTEM_VULKAN_DRIVER_SO,      "System (phone driver) — default"),
        new VulkanDriverOption("libvulkan_freedreno.v25.so", "Turnip Adreno830/840 v25"),
        new VulkanDriverOption("libvulkan_freedreno_8xx.so", "Freedreno 8xx (newer)"),
        new VulkanDriverOption("libvulkan_freedreno_840.so", "Turnip Adreno 830/840"),
        new VulkanDriverOption("libvulkan_freedreno.so",     "Freedreno 7xx/8xx"),
        // Plain Turnip for Adreno 7xx. (The ad07XX "anti-flicker" variant — Turnip with env vars baked in
        // to fight a flicker — was retired 2026-06-28: that "flicker" was RimWorld's missing-mods grey
        // screen, NOT a driver bug, so the special build was dead weight.)
        new VulkanDriverOption("libvulkan.ad07XX_regular.so", "Turnip Adreno 7xx"),
        // Fresh Turnip (Mesa 25 / Vulkan 1.4.350, stevenmx OneUI build). Fixed present/init on Adreno 730
        // (OnePlus 10 Pro) AND present-black on Adreno 725 — the go-to for Adreno black/present issues.
        // Bundled 2026-06-24 (= the custom driver testers were importing; now built-in).
        new VulkanDriverOption("libvulkan_freedreno_7xx_new.so", "Turnip Adreno 7XX_new (v26.2)"),
        // Older Turnip revision (Mesa ~23/24, 2024-03) for legacy Adreno 6xx (e.g. Snapdragon 685
        // = Adreno 610). The newer v25 freedreno builds black-screen on these; this is the build
        // that worked on old Adreno in Zomdroid.
        new VulkanDriverOption("vulkan.ad06XX.so",           "Turnip Adreno 6xx (legacy)"),
        // User-supplied driver imported via App settings → "Import custom Vulkan driver".
        // The .so is stored in the deps dir as custom_driver.so; pick this to use it.
        new VulkanDriverOption(C.deps.CUSTOM_DRIVER_FILENAME, "Custom driver (imported)")
    );

    // Default = the phone's own Vulkan driver: works on any GPU (Adreno=Qualcomm driver,
    // Mali/MediaTek=Mali driver). The bundled Turnip "freedreno" base hangs on the newest
    // Adreno (a8xx), so it's no longer the default; advanced users can pick a Turnip variant.
    public static final String DEFAULT_VULKAN_DRIVER_SO = SYSTEM_VULKAN_DRIVER_SO;

    private final SharedPreferences prefs;
    private static LauncherPreferences singleton;

    private LauncherPreferences(Context applicationContext) {
        prefs = applicationContext.getSharedPreferences(C.shprefs.NAME, Context.MODE_PRIVATE);
    }

    public static void init(Context applicationContext) {
        singleton = new LauncherPreferences(applicationContext);
    }

    @Nullable
    public static LauncherPreferences getSingleton() { return singleton; }

    @NonNull
    public static LauncherPreferences requireSingleton() {
        if (singleton == null) throw new RuntimeException("LauncherPreferences is not initialized");
        return singleton;
    }

    public SharedPreferences getSharedPrefs() { return prefs; }

    // --- Dependencies ---

    /** True only if the deps bundle has been extracted AND at the current bundle revision — so a bundle
     *  change (BUNDLE_VERSION bump) makes this false again and the launcher re-extracts to pick up new
     *  libs. Both conditions matter: the boolean covers "ever installed"; the version covers "up to date". */
    public boolean areDependenciesInstalled() {
        return prefs.getBoolean(C.shprefs.keys.ARE_DEPENDENCIES_INSTALLED, false)
                && prefs.getInt(C.shprefs.keys.DEPENDENCIES_BUNDLE_VERSION, 0) >= C.deps.BUNDLE_VERSION;
    }

    public void setDependenciesInstalled(boolean value) {
        prefs.edit()
                .putBoolean(C.shprefs.keys.ARE_DEPENDENCIES_INSTALLED, value)
                .putInt(C.shprefs.keys.DEPENDENCIES_BUNDLE_VERSION, value ? C.deps.BUNDLE_VERSION : 0)
                .apply();
    }

    // --- Audio (experimental) ---
    // Default OFF. FMOD's output under box64 is currently garbled noise (broken Vorbis decode), so
    // we don't preload the libasound→AAudio shim → FMOD finds no audio device → clean SILENCE
    // (better than screech). Flip on only to resume audio bring-up/diagnostics; all the audio code
    // (shim, dump, sine test) stays in the build and works the moment this is enabled.
    public boolean isAudioEnabled() {
        return prefs.getBoolean("audio_enabled", false);
    }

    public void setAudioEnabled(boolean value) {
        prefs.edit().putBoolean("audio_enabled", value).apply();
    }

    // --- Renderer ---

    public Renderer getRenderer() {
        String name = prefs.getString("renderer", Renderer.ZINK_ZFA.name());
        try { return Renderer.valueOf(name); } catch (Exception e) { return Renderer.ZINK_ZFA; }
    }

    public void setRenderer(Renderer renderer) {
        prefs.edit().putString("renderer", renderer.name()).apply();
    }

    // --- Vulkan driver ---

    public VulkanDriver getVulkanDriver() {
        String name = prefs.getString("vulkan_driver", VulkanDriver.SYSTEM.name());
        try { return VulkanDriver.valueOf(name); } catch (Exception e) { return VulkanDriver.SYSTEM; }
    }

    public void setVulkanDriver(VulkanDriver driver) {
        prefs.edit().putString("vulkan_driver", driver.name()).apply();
    }

    /** Selected driver .so file name (used by the ZINK_ZFA path). */
    public String getVulkanDriverSo() {
        return prefs.getString("vulkan_driver_so", DEFAULT_VULKAN_DRIVER_SO);
    }

    public void setVulkanDriverSo(String soName) {
        prefs.edit().putString("vulkan_driver_so", soName).apply();
    }

    /** Index of the currently selected driver in {@link #VULKAN_DRIVERS} (0 if unknown). */
    public int getVulkanDriverIndex() {
        String so = getVulkanDriverSo();
        for (int i = 0; i < VULKAN_DRIVERS.size(); i++) {
            if (VULKAN_DRIVERS.get(i).soName.equals(so)) return i;
        }
        return 0;
    }

    // --- Render scale (UI size / GPU load) ---
    // RimWorld scales its UI with resolution: rendering at a LOWER fraction of the
    // native surface makes the on-screen UI BIGGER and is lighter on the GPU.
    // RimWorld's UI has a ~1280x768 minimum — below that the layout overflows (the
    // colony START button falls off the bottom). The minimum USABLE scale therefore
    // depends on the screen: a 1080p panel floors at ~67% (720/1080), a 1440p panel
    // can go down to ~50% (720/1440). A fixed percentage floor would force a high-res
    // "potato" to render needlessly many pixels (→ 5 FPS), so the real floor is
    // computed per device by minRenderScalePercent(); the stored value is only clamped
    // to a sane absolute range. Default 72.
    public static final int RENDER_SCALE_ABS_MIN = 25;

    public int getRenderScalePercent() {
        int v = prefs.getInt("render_scale_pct", 72);
        return Math.max(RENDER_SCALE_ABS_MIN, Math.min(100, v));
    }

    public void setRenderScalePercent(int pct) {
        prefs.edit().putInt("render_scale_pct",
                Math.max(RENDER_SCALE_ABS_MIN, Math.min(100, pct))).apply();
    }

    public float getRenderScale() { return getRenderScalePercent() / 100f; }

    /**
     * Lowest render-scale percent that still yields a &gt;=1280x768 internal resolution
     * for the given physical surface, so high-res phones can scale further down than
     * low-res ones. 768 lines, not 720: RimWorld's windows are laid out for 768 (its own
     * minimum, 1024x768); the Needs tab of a colonist with 8+ needs is 520 lines tall on top of
     * 230 lines of bottom bar, inspect pane and tab row, and lost its top 30 at 720 (player
     * screenshot, 2026-10-13). Pass landscape dimensions (the larger value as width). Clamped to
     * [RENDER_SCALE_ABS_MIN, 100].
     */
    public static int minRenderScalePercent(int surfaceW, int surfaceH) {
        if (surfaceW <= 0 || surfaceH <= 0) return 72;   // safe fallback (1080p floor)
        double need = Math.max(1280.0 / surfaceW, 768.0 / surfaceH);
        int pct = (int) Math.ceil(need * 100.0);
        return Math.max(RENDER_SCALE_ABS_MIN, Math.min(100, pct));
    }

    /**
     * The render scale actually applied for a given physical surface: the stored value
     * raised to the per-device floor (so RimWorld's UI never drops below 1280x768).
     * Used by both the game and the controls editor so the two always agree.
     */
    public float getEffectiveRenderScale(int surfaceW, int surfaceH) {
        int eff = Math.max(getRenderScalePercent(), minRenderScalePercent(surfaceW, surfaceH));
        return Math.min(100, eff) / 100f;
    }

    // --- On-screen controls layout (JSON, see com.rimdroid.input) ---

    @Nullable
    public String getControlsJson() {
        return prefs.getString("input_controls", null);
    }

    public void setControlsJson(String json) {
        prefs.edit().putString("input_controls", json).apply();
    }

    public void clearControlsJson() {
        prefs.edit().remove("input_controls").apply();
    }

    // --- Theme mode (System / Light / Dark) ---
    // Stores an AppCompatDelegate.MODE_NIGHT_* constant; applied in RimDroidApplication.onCreate.

    public int getThemeMode() {
        return prefs.getInt("theme_mode",
                androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM);
    }

    public void setThemeMode(int mode) {
        prefs.edit().putInt("theme_mode", mode).apply();
    }

    // --- ETC2 texture cache (MobileGlues) ---
    // App-wide, not per instance: the cache file is content-addressed and shared by every
    // instance (RIMDROID_CACHE_DIR/etc2cache.bin, written by box64's rd_etc2cache.c). Default ON —
    // it is what brings a MobileGlues launch level with Zink from the second start on.

    public boolean isEtc2Cache() {
        return prefs.getBoolean("etc2_cache", true);
    }

    public void setEtc2Cache(boolean on) {
        prefs.edit().putBoolean("etc2_cache", on).apply();
    }

    // --- Last instance ---

    public String getLastInstanceName() {
        return prefs.getString("last_instance", "");
    }

    public void setLastInstanceName(String name) {
        prefs.edit().putString("last_instance", name).apply();
    }

    // --- In-game overlay — global. Off by default. Ported from ValDroid. ---
    // FPS  = the classic green "FPS: XX" counter, top-left.
    // FULL = the performance bar (PerfOverlayView): API, GPU, CPU, RAM, power, heat, FPS + graph.
    public static final int HUD_OFF = 0, HUD_FPS = 1, HUD_FULL = 2;

    /** Falls back to the old boolean "show_fps", so a counter that was on stays on. */
    public int getHudMode() {
        if (prefs.contains("hud_mode")) return prefs.getInt("hud_mode", HUD_OFF);
        return prefs.getBoolean("show_fps", false) ? HUD_FPS : HUD_OFF;
    }

    public void setHudMode(int mode) {
        prefs.edit().putInt("hud_mode", mode).apply();
    }

    // --- Debug ---

    public boolean isDebug() {
        return prefs.getBoolean("debug_mode", false);
    }

    // --- Daily update check (GitHub latest release vs installed version) ---
    // The last day (yyyyMMdd) we ATTEMPTED a check — recorded even on failure, so a phone with no
    // internet still only tries once per day. And the latest tag GitHub reported, so the drawer can
    // badge the GitHub icon; the badge auto-clears once the installed version matches it.

    public String getUpdateCheckDay() { return prefs.getString("update_check_day", ""); }
    public void setUpdateCheckDay(String day) { prefs.edit().putString("update_check_day", day).apply(); }

    public String getLatestSeenTag() { return prefs.getString("update_latest_tag", ""); }
    public void setLatestSeenTag(String tag) {
        prefs.edit().putString("update_latest_tag", tag == null ? "" : tag).apply();
    }

    /** The release the "new version" window was last shown for (LauncherActivity.maybeShowUpdateDialog). */
    public String getUpdateDialogTag() { return prefs.getString("update_dialog_tag", ""); }
    public void setUpdateDialogTag(String tag) {
        prefs.edit().putString("update_dialog_tag", tag == null ? "" : tag).apply();
    }

    // --- "What's new" dialog ---
    // The version it was last shown for, so it comes up once per version (LauncherFragment).

    public String getReleaseNotesShownFor() { return prefs.getString("release_notes_shown_for", ""); }
    public void setReleaseNotesShownFor(String version) {
        prefs.edit().putString("release_notes_shown_for", version).apply();
    }

    // --- Custom env vars (advanced) ---

    @Nullable
    public String getEnvVars() {
        return prefs.getString("env_vars", null);
    }

    // --- Haptic feedback (global default; per-instance override in InstanceSettings). Default OFF. ---

    public boolean isHapticFeedback() {
        return prefs.getBoolean("haptic", false);
    }

    public void setHapticFeedback(boolean v) {
        prefs.edit().putBoolean("haptic", v).apply();
    }
}
