package com.rimdroid;

import android.content.SharedPreferences;

import com.rimdroid.LauncherPreferences.Renderer;
import com.rimdroid.LauncherPreferences.VulkanDriverOption;

import java.util.List;

/**
 * Per-instance launch settings: renderer, Vulkan driver, debug, interpreter mode. Each instance
 * keeps its own (e.g. one instance on the System driver, another on Turnip; debug only on a test
 * instance). Stored in the shared prefs under an {@code inst:<name>:} prefix.
 *
 * Defaults fall back to the corresponding GLOBAL {@link LauncherPreferences} value, so existing
 * single-instance users keep their current setup on first run after the per-instance migration, and
 * brand-new instances start from the same sane defaults (ZINK_ZFA + System driver + debug off).
 *
 * Render scale and the on-screen controls layout remain GLOBAL (read by GameActivity / the controls
 * editor, which aren't instance-scoped) — by design.
 */
public class InstanceSettings {

    /** The settings read here: the real ones, or empty ones during a safe start (game.SafeStart). */
    private final SharedPreferences p;
    /** Always the real ones: the controls layout and touch feel stay the player's in a safe start. */
    private final SharedPreferences real;
    /** A safe start is on (game.SafeStart): the settings are a new instance's. */
    private final boolean safe;
    private final String pfx;
    private final LauncherPreferences global;

    private final String instanceName;

    /** A safe start of this instance is on: its settings read as a new instance's (game.SafeStart). */
    public static boolean isSafeStart(String instanceName) {
        try {
            return instanceName != null && com.rimdroid.game.SafeStart.isRunning(
                    AppStorage.requireSingleton().getInstanceDir(instanceName));
        } catch (RuntimeException e) {
            return false;
        }
    }

    public InstanceSettings(String instanceName) {
        this.instanceName = instanceName;
        global = LauncherPreferences.requireSingleton();
        real = global.getSharedPrefs();
        safe = isSafeStart(instanceName);
        p = safe ? new MemoryPrefs() : real;
        pfx = "inst:" + instanceName + ":";
    }

    // --- Renderer ---
    public Renderer getRenderer() {
        String def = global.getRenderer().name();
        try { return Renderer.valueOf(p.getString(pfx + "renderer", def)); }
        catch (Exception e) { return Renderer.ZINK_ZFA; }
    }

    public void setRenderer(Renderer r) {
        p.edit().putString(pfx + "renderer", r.name()).apply();
    }

    // --- Vulkan driver (.so file name; "" = System / phone driver) ---
    public String getVulkanDriverSo() {
        return p.getString(pfx + "driver_so", global.getVulkanDriverSo());
    }

    public void setVulkanDriverSo(String soName) {
        p.edit().putString(pfx + "driver_so", soName).apply();
    }

    /** True if this instance has its OWN driver choice stored (vs. inheriting the global default). */
    public boolean hasExplicitDriver() {
        return p.contains(pfx + "driver_so");
    }

    /** Index of the selected driver in {@link LauncherPreferences#VULKAN_DRIVERS} (0 if unknown). */
    public int getVulkanDriverIndex() {
        String so = getVulkanDriverSo();
        List<VulkanDriverOption> drivers = LauncherPreferences.VULKAN_DRIVERS;
        for (int i = 0; i < drivers.size(); i++) {
            if (drivers.get(i).soName.equals(so)) return i;
        }
        return 0;
    }

    // --- Debug ---
    // Debug is a throwaway diagnostic (extra box64 logging), NOT something to inherit: new
    // instances always start with it OFF, regardless of the (now-vestigial) global debug flag.
    // Inheriting global.isDebug() used to turn debug ON for every new instance when the global
    // flag was left enabled from the old global-settings design — which slowed launches.
    public boolean isDebug() {
        return p.getBoolean(pfx + "debug", false);
    }

    public void setDebug(boolean v) {
        p.edit().putBoolean(pfx + "debug", v).apply();
    }

    // --- Drag-to-pan (move the camera by dragging the map with a finger). Default OFF (changed
    // 2026-07-23): with it on, a stray drag on the bare map moves the camera when the user meant to
    // tap; opt-in for those who want it. ---
    public boolean isDragPan() {
        return real.getBoolean(pfx + "drag_pan", false);
    }

    public void setDragPan(boolean v) {
        real.edit().putBoolean(pfx + "drag_pan", v).apply();
    }

    // --- Hide the drawn virtual cursor (mouse-stick / touchpad) on direct finger touch. Default OFF
    // so stick users do not lose their cursor after a tap; opt-in for touch-first play. ---
    public boolean isHideCursorOnTouch() {
        return real.getBoolean(pfx + "hide_cursor_on_touch", false);
    }

    public void setHideCursorOnTouch(boolean v) {
        real.edit().putBoolean(pfx + "hide_cursor_on_touch", v).apply();
    }

    // --- Block bare-screen finger and stylus input while keeping mouse/keyboard, gamepad and
    // on-screen controls working. Default OFF. ---
    public boolean isBlockTouchInput() {
        return real.getBoolean(pfx + "block_touch_input", false);
    }

    public void setBlockTouchInput(boolean v) {
        real.edit().putBoolean(pfx + "block_touch_input", v).apply();
    }

    // --- Mirrored (180°-rotated) landscape. Still a FIXED orientation, just the opposite one:
    // a USB-C gamepad cradle holds the phone in one physical pose, which may be the reverse of ours,
    // making the game unplayable for those users. Deliberately NOT sensor-based — free rotation
    // re-exposes the flip-induced resolution drift (each flip fires surfaceChanged and could leave
    // the game stuck in a stretched menu), which is why GameActivity pins a single landscape. ---
    public boolean isReverseLandscape() {
        return real.getBoolean(pfx + "reverse_landscape", false);
    }

    public void setReverseLandscape(boolean v) {
        real.edit().putBoolean(pfx + "reverse_landscape", v).apply();
    }

    // --- A fixed monitor resolution instead of filling the screen, letterboxed with black margins.
    // Asked for by players coming from PC emulators, who wanted 720p specifically. Both modes keep
    // 720 lines (our readability floor) and differ only in shape: 16:9 suits ordinary phones, 4:3
    // suits near-square foldables, where 16:9 would waste a third of the screen. Fewer pixels than
    // any device-relative preset, and the margins give the on-screen buttons somewhere to sit that
    // isn't on top of the map. Overrides the render-scale setting while on. Default OFF. ---
    // The "720" in the names is historical: the black-margin presets render 768 lines since
    // 2026-10-13 (1366x768 and 1024x768, RimWorld's own minimum height). Stored values unchanged.
    public static final int FIXED_NONE = 0, FIXED_720_16_9 = 1, FIXED_720_4_3 = 2;

    public int getFixedResMode() {
        return p.getInt(pfx + "fixed_res", FIXED_NONE);
    }

    public void setFixedResMode(int mode) {
        p.edit().putInt(pfx + "fixed_res", mode).apply();
    }

    // --- Frame-rate cap (0 = uncapped, else 30/60…). RimWorld is CPU-bound under emulation, so
    // capping the render rate evens out the FPS swings AND frees CPU for the simulation → steadier,
    // often higher TPS. Default 0 (uncapped). ---
    // RimWorld 1.7: the phone-sized UI scale is written into the game's Prefs.xml once; after that
    // the player's own choice in the game's options stays.
    public boolean isUiScaleDefaulted() {
        return p.getBoolean(pfx + "ui_scale_defaulted", false);
    }

    public void setUiScaleDefaulted() {
        p.edit().putBoolean(pfx + "ui_scale_defaulted", true).apply();
    }

    public int getFpsCap() {
        return p.getInt(pfx + "fps_cap", 0);
    }

    public void setFpsCap(int fps) {
        p.edit().putInt(pfx + "fps_cap", fps).apply();
    }

    // --- Texture compression tier. The box64 GL shim drops top mip level(s) of big mipped 2D
    // textures — no recompression, the game already ships every smaller mip. Measured on a 5-DLC
    // 1.6 colony (peak of simultaneously live textures, ~500 MB unshrunk):
    //   NONE  — every big texture halved. The baseline everyone gets; visually indistinguishable.
    //   LOW   — plus quarter for >=4096 (the transient bake giants): ~349 MB saved with only 6
    //           textures deep-shifted; item/plant atlases stay at half.
    //   ULTRA — quarter from >=2048 too (36 textures, ~398 MB): the last ~50 MB and slightly more
    //           FPS (those atlases are sampled every frame), at the cost of blurry vegetation.
    // Pawn/animal atlases are FBO render targets — never touched at any tier. New pref key: the
    // old "tex_shrink" was a boolean, reading it as an int would throw.
    // RimWorld 1.7: NONE halves textures from 2048 on a side, LOW from 1024, ULTRA from 512. ---
    public static final int TEX_NONE = 0, TEX_LOW = 1, TEX_ULTRA = 2;

    // --- Native engine texture cache (TextureCache): Core/DLC/mod textures encoded to ETC2 once,
    // before launch, and served to Unity by the bridge. Default on. ---
    public boolean isTexCache() {
        return p.getBoolean(pfx + "tex_cache", true);
    }

    public void setTexCache(boolean on) {
        p.edit().putBoolean(pfx + "tex_cache", on).apply();
    }

    /**
     * Low for a new instance: on the native engine it is the difference between loading and the
     * low-memory killer on an 8 GB phone with a big mod list (TECNO, 86 mods, 2026-10-11), and it
     * costs nothing visible. An instance played before the default changed keeps what it had (No),
     * stored the first time it is asked, so it never changes behind the player's back.
     */
    public int getTexTier() {
        if (p.contains(pfx + "tex_tier")) return p.getInt(pfx + "tex_tier", TEX_LOW);
        int tier = hasBeenPlayed() ? TEX_NONE : TEX_LOW;
        setTexTier(tier);
        return tier;
    }

    public void setTexTier(int tier) {
        p.edit().putInt(pfx + "tex_tier", tier).apply();
    }

    // --- Text size, RimWorld 1.7: the game's text in percent (100 / 120 / 130 / 140), windows keep
    // their size. 120 by default: at 100 the text is hard to read on a phone. ---
    public static final int[] TEXT_SCALES = { 100, 120, 130, 140 };

    public int getTextScale() {
        return p.getInt(pfx + "text_scale", 120);
    }

    public void setTextScale(int percent) {
        p.edit().putInt(pfx + "text_scale", percent).apply();
    }

    // --- Haptic feedback: light vibration tick on on-screen button presses. Default OFF. ---
    public boolean isHapticFeedback() {
        return real.getBoolean(pfx + "haptic", global.isHapticFeedback());
    }

    public void setHapticFeedback(boolean v) {
        real.edit().putBoolean(pfx + "haptic", v).apply();
    }

    // --- Compatibility mode: box64 dynarec tuning that dodges the deep "won't launch past the loading
    // dots / black screen" bug on affected devices (Adreno 610/725, weak-Vulkan Mali). Discovered via a
    // tester: sets BOX64_DYNAREC_WEAKBARRIER=2 + BOX64_DYNAREC_X87DOUBLE=1 in GameLauncher (reshapes the
    // FP/barrier codegen so the bad pattern is avoided). Default OFF — devices that already launch keep the
    // safer/faster defaults; turn ON only if the game won't start. (A workaround, not the root fix.)
    public boolean isCompatibilityMode() {
        return p.getBoolean(pfx + "compat_mode", false);
    }

    public void setCompatibilityMode(boolean v) {
        p.edit().putBoolean(pfx + "compat_mode", v).apply();
    }

    // --- Engine: how the game runs (Settings → Engine).
    //   ENGINE_BOX64       the Linux player and the game's C# both under box64 (x86 Mono);
    //   ENGINE_BOX64_MONO  the Linux player under box64, the C# on our native ARM64 Mono
    //                      (com.rimdroid.game.NativeMono, box64 wrappedlibmonobdwgc.c);
    //   ENGINE_NATIVE      Unity's own ARM64 Android player, the C# on ARM64 Mono through il2mono
    //                      (com.rimdroid.game.NativeEngine; only in APKs built with that module).
    // The last two are RimWorld 1.6 only (NativeEngine.isRimWorld16: 1.5 has the same data folder).
    public static final int ENGINE_BOX64 = 0, ENGINE_BOX64_MONO = 1, ENGINE_NATIVE = 2;

    /**
     * The chosen engine. An instance from before the choice existed keeps what it ran with: its two
     * old switches ("native_mono", default on, and "native_engine"). A new one starts on the native
     * engine when the APK carries it, box64 + native Mono otherwise. The decision is stored the first
     * time, so it does not change behind the player's back; LauncherFragment tells a player whose
     * instance stayed on box64 that the native engine exists (engine notice).
     */
    public int getEngine() {
        // A safe start runs on a new instance's engine, not the one a played instance keeps for its
        // player (the 1.6 one ran on box64 + native Mono there, 2026-12-02).
        if (safe) return com.rimdroid.game.NativeEngine.isAvailable() && isRimWorld16() ? ENGINE_NATIVE : ENGINE_BOX64_MONO;
        if (p.contains(pfx + "engine")) {
            int stored = p.getInt(pfx + "engine", ENGINE_BOX64_MONO);
            // Full emulation is no longer offered where native Mono runs (RimWorld 1.6, 2026-10-26):
            // such an instance moves to box64 + native Mono. RimWorld 1.5 keeps it, its only engine.
            if (stored == ENGINE_BOX64 && nativeMonoPossible()) { setEngine(ENGINE_BOX64_MONO); return ENGINE_BOX64_MONO; }
            return stored;
        }
        int engine;
        if (p.getBoolean(pfx + "native_engine", false)) engine = ENGINE_NATIVE;
        else if (p.contains(pfx + "native_mono") || hasBeenPlayed())
            engine = p.getBoolean(pfx + "native_mono", true) || nativeMonoPossible() ? ENGINE_BOX64_MONO : ENGINE_BOX64;
        else engine = com.rimdroid.game.NativeEngine.isAvailable() && isRimWorld16() ? ENGINE_NATIVE : ENGINE_BOX64_MONO;
        setEngine(engine);
        return engine;
    }

    public void setEngine(int engine) {
        p.edit().putInt(pfx + "engine", engine).apply();
    }

    /** Native ARM64 Mono can run this instance (RimWorld 1.6 on the X11 path, the runtime present). */
    private boolean nativeMonoPossible() {
        return com.rimdroid.game.NativeMono.isSupported(new com.rimdroid.game.GameInstance(instanceName));
    }

    /** Whether the instance holds RimWorld 1.6 (or cannot tell): the native engine is 1.6 only. */
    private boolean isRimWorld16() {
        AppStorage st = AppStorage.getSingleton();
        return st == null || com.rimdroid.game.NativeEngine.isRimWorld16(st.getInstanceDir(instanceName));
    }

    /** Whether the instance was launched before: each launch leaves its log in the instance folder. */
    private boolean hasBeenPlayed() {
        AppStorage st = AppStorage.getSingleton();
        if (st == null) return true;   // cannot tell: keep the old default rather than switch engines
        java.io.File dir = st.getInstanceDir(instanceName);
        return new java.io.File(dir, "rimdroid.log").exists() || new java.io.File(dir, "box64.log").exists()
                || new java.io.File(dir, "native_engine").exists();
    }

    public boolean isNativeMono() {
        return getEngine() == ENGINE_BOX64_MONO;
    }

    public boolean isNativeEngine() {
        return getEngine() == ENGINE_NATIVE;
    }

    // The one-time notice that the native engine exists, for an instance that stayed on box64.
    public boolean isEngineNoticeShown() {
        return p.getBoolean(pfx + "engine_notice", false);
    }

    public void setEngineNoticeShown() {
        p.edit().putBoolean(pfx + "engine_notice", true).apply();
    }

    // --- Native engine, Vulkan compatibility: Unity without secondary command buffers
    // (-vulkan-disable-secondary-commandbuffers). Auto = on for the GPUs known to lose the device on
    // them (NativeEngine.needsVulkanCompat: the Mali-G615); On is the way out for another GPU. ---
    public static final int VK_COMPAT_AUTO = 0, VK_COMPAT_ON = 1, VK_COMPAT_OFF = 2;

    public int getVulkanCompat() {
        return p.getInt(pfx + "vk_compat", VK_COMPAT_AUTO);
    }

    public void setVulkanCompat(int mode) {
        p.edit().putInt(pfx + "vk_compat", mode).apply();
    }

    // --- Extra env vars (KEY=VALUE, space-separated). Per-instance, falls back to the global value. ---
    // Power-user / diagnostic knob applied last in GameLauncher, so it can OVERRIDE the box64 defaults.
    // E.g. "BOX64_DYNAREC_ALIGNED_ATOMICS=1" (Mali/Cortex save-corruption test) or
    // "BOX64_DYNAREC_STRONGMEM=2" (FPS A/B). Lets us test box64 knobs without a rebuild per variant.
    public String getEnvVars() {
        return p.getString(pfx + "env_vars", global.getEnvVars());
    }

    public void setEnvVars(String v) {
        if (v == null || v.trim().isEmpty()) p.edit().remove(pfx + "env_vars").apply();
        else p.edit().putString(pfx + "env_vars", v.trim()).apply();
    }

    // --- Render scale (per-instance; the device floor stays a global static) ---
    public int getRenderScalePercent() {
        int v = p.getInt(pfx + "render_scale_pct", global.getRenderScalePercent());
        return Math.max(LauncherPreferences.RENDER_SCALE_ABS_MIN, Math.min(100, v));
    }

    public void setRenderScalePercent(int pct) {
        p.edit().putInt(pfx + "render_scale_pct",
                Math.max(LauncherPreferences.RENDER_SCALE_ABS_MIN, Math.min(100, pct))).apply();
    }

    /** Stored scale raised to the per-device floor (>=1280x768), as a 0..1 fraction. */
    public float getEffectiveRenderScale(int surfaceW, int surfaceH) {
        int eff = Math.max(getRenderScalePercent(), LauncherPreferences.minRenderScalePercent(surfaceW, surfaceH));
        return Math.min(100, eff) / 100f;
    }

    // --- On-screen controls layout (per-instance JSON) ---
    public String getControlsJson() {
        return real.getString(pfx + "controls", global.getControlsJson());
    }

    public void setControlsJson(String json) {
        real.edit().putString(pfx + "controls", json).apply();
    }

    public void clearControlsJson() {
        real.edit().remove(pfx + "controls").apply();
    }

    /**
     * Remove all stored keys for an instance (call when the instance is deleted, and before one is
     * installed under that name). Every key under its prefix: a fixed list missed the newer ones
     * (engine, texture tier, text and UI scale...), and a new instance with the same name inherited
     * them; a 1.6 instance made where a deleted 1.7 "RimWorld" had been started on box64 + native
     * Mono with the 1.7 instance's settings and got the driver notice meant for box64 (2026-12-02).
     */
    public static void delete(String instanceName) {
        SharedPreferences p = LauncherPreferences.requireSingleton().getSharedPrefs();
        String pfx = "inst:" + instanceName + ":";
        SharedPreferences.Editor e = p.edit();
        for (String key : p.getAll().keySet()) if (key.startsWith(pfx)) e.remove(key);
        e.apply();
    }
}

