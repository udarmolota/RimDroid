package com.rimdroid;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.ScrollView;
import android.widget.TextView;

import com.rimdroid.game.DotnetEngine;
import com.rimdroid.game.GameInstance;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.List;

/**
 * RimWorld 1.7 on .NET (experimental): runs the game's RimWorld.dll on the stock .NET 10 runtime for
 * Android in this own process (":clr"). The SurfaceView is the game's window: our libglfw.so hands
 * its surface to the engine for Vulkan, and touches, keys and the Back button go through it as
 * GLFW events. The log grows in a strip on top and in the instance's dotnet.log, for reports.
 *
 * RimWorld 1.7.5013+ has no GLFW: its engine opens the window through its own Android backend, which
 * talks to this activity as a {@link com.ludeon.waylith.WaylithActivity} (see there). The game's
 * startup hook sets that backend up and calls {@link #onWaylithReady()}; from then on the surface,
 * lifecycle and input go to the engine's natives instead of libglfw.so (the in* methods below pick).
 */
public class ClrActivity extends com.ludeon.waylith.WaylithActivity {
    public static final String EXTRA_INSTANCE = "rimdroid.instance";
    private static final String TAG = "RimDroid/clr";
    private static boolean started;   // one runtime per process

    // ---- RimWorld 1.7.5013+: the engine's own Android backend ----

    private static volatile ClrActivity current;
    /** nativeCreate has been sent: the engine knows this activity. */
    private static volatile boolean waylithCreated;
    private int displayW, displayH, displayHz;   // what the engine is told about the display

    /** From libclrhost (rd_clr_waylith_ready), on the runtime's thread: AndroidHost.Initialize ran. */
    @SuppressWarnings("unused")
    static void onWaylithReady() {
        markEngineReady();
        Log.i(TAG, "Waylith Android backend ready");
        ClrActivity a = current;
        if (a != null) a.ui.post(a::startWaylith);
    }

    /** Introduces this activity to the engine, which then starts the game's Main on its own thread. */
    private void startWaylith() {
        if (waylithCreated || !engineReady()) return;
        android.content.res.Configuration c = getResources().getConfiguration();
        android.view.ViewConfiguration vc = android.view.ViewConfiguration.get(this);
        // Density 1: the game works in its buffer's pixels, as it did with GLFW (the UI scale is
        // RimDroid's, DotnetEngine.defaultUiScale).
        nativeConfiguration(1f, displayHz, displayW, displayH,
                (c.uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES,
                c.fontScale, 0, true, android.view.ViewConfiguration.getDoubleTapTimeout(), vc.getScaledTouchSlop(),
                c.getLocales().toLanguageTags());
        nativeCreate(this, android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        waylithCreated = true;
        nativeLifecycle(0);
        if (resumed) nativeLifecycle(1);
        nativeFocus(hasWindowFocus());
        nativeInsets(0, 0, 0, 0);
        if (surface != null && surface.getHolder().getSurface().isValid() && bufferW > 0)
            nativeSurfaceChanged(surface.getHolder().getSurface(), bufferW, bufferH);
        Log.i(TAG, "Waylith: activity created, display " + displayW + "x" + displayH + " @ " + displayHz + " Hz");
    }

    private boolean resumed;

    @Override protected void onStart() { super.onStart(); if (waylithCreated) nativeLifecycle(0); }
    @Override protected void onStop() { if (waylithCreated) nativeLifecycle(3); super.onStop(); }
    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (waylithCreated) nativeFocus(focus);
    }
    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (waylithCreated) nativeTrimMemory(level);
    }

    // The game's pointer and keys: libglfw.so up to 1.7.5005, the engine's natives from 5013.
    // Positions are the game's buffer pixels.
    private static float wx, wy;          // the pointer, last position sent
    private static int wButtons;          // MotionEvent.BUTTON_* bits held
    private static int wMeta;             // KeyEvent.META_* of the modifier keys held

    static void inTouch(int action, float x, float y) {
        if (!waylithCreated) { glfwTouch(action, x, y); return; }
        wx = x; wy = y;
        nativePointer(wButtons != 0 ? 2 : 5, 0, 3, x, y, wButtons != 0 ? 1f : 0f, 0f, 0f, wButtons, wMeta,
                android.os.SystemClock.uptimeMillis());
    }

    /** button: 0 left, 1 right, 2 middle. */
    static void inMouse(int button, int down, float x, float y) {
        if (button == 0) {
            ClrActivity a = current;
            if (a != null) a.onLeftMouseEvent(down != 0);
        }
        if (!waylithCreated) { glfwMouse(button, down, x, y); return; }
        int bit = button == 0 ? 1 : button == 1 ? 2 : 4;
        wButtons = down != 0 ? wButtons | bit : wButtons & ~bit;
        wx = x; wy = y;
        nativePointer(down != 0 ? 0 : 1, 0, 3, x, y, wButtons != 0 ? 1f : 0f, 0f, 0f, wButtons, wMeta,
                android.os.SystemClock.uptimeMillis());
    }

    static void inScroll(float dx, float dy) {
        if (!waylithCreated) { glfwScroll(dx, dy); return; }
        nativeScroll(wx, wy, dx, dy, wMeta, android.os.SystemClock.uptimeMillis());
    }

    /** A GLFW key code (ClrInput's tables), as before. */
    static void inKey(int glfwKey, int pressed, int codepoint) {
        if (!waylithCreated) { glfwKey(glfwKey, pressed, codepoint); return; }
        int kc = ClrInput.glfwToAndroid(glfwKey);
        if (kc == 0) return;
        int meta = ClrInput.metaOf(kc);
        if (meta != 0) wMeta = pressed != 0 ? wMeta | meta : wMeta & ~meta;
        nativeKey(pressed != 0, kc, 0, wMeta, 0, android.os.SystemClock.uptimeMillis());
    }

    /** One typed character (the soft keyboard, the controls' text keys). */
    static void inChar(int codepoint) {
        if (!waylithCreated) { glfwChar(codepoint); return; }
        long t = android.os.SystemClock.uptimeMillis();
        nativeKey(true, 0, 0, wMeta, codepoint, t);
        nativeKey(false, 0, 0, wMeta, 0, t);
    }

    /** A physical key as Android reports it, straight to the engine; false before 1.7.5013 is up. */
    static boolean inAndroidKey(android.view.KeyEvent e) {
        if (!waylithCreated) return false;
        int a = e.getAction();
        if (a != android.view.KeyEvent.ACTION_DOWN && a != android.view.KeyEvent.ACTION_UP) return false;
        boolean down = a == android.view.KeyEvent.ACTION_DOWN;
        int uc = down ? e.getUnicodeChar(e.getMetaState()) : 0;
        nativeKey(down, e.getKeyCode(), e.getScanCode(), e.getMetaState(), uc, e.getEventTime());
        return true;
    }

    private TextView text;
    private android.view.View logStrip;
    /** Opens the log strip after a long press in the top-left corner (see the surface's touch listener). */
    private final Runnable showLogStrip = () -> { if (logStrip != null) logStrip.setVisibility(android.view.View.VISIBLE); };
    private File logFile;
    private final Handler ui = new Handler(Looper.getMainLooper());

    static native int runClr(String coreclrPath, String assemblyPath, String logFile,
                             String[] keys, String[] values, String[] args);

    // libglfw.so (glfw_android.c)
    static native void glfwSurface(android.view.Surface surface, int width, int height);
    static native void glfwTouch(int action, float x, float y);
    static native void glfwKey(int glfwKey, int pressed, int codepoint);
    static native void glfwScroll(float dx, float dy);
    /** A mouse button: 0 left, 1 right, 2 middle; down 1/0. */
    static native void glfwMouse(int button, int down, float x, float y);
    /** One typed Unicode character. */
    static native void glfwChar(int codepoint);
    static native void glfwClose();
    /** The display the game is told about (size in landscape, refresh rate in Hz). */
    static native void glfwDisplayMode(int width, int height, int refreshHz);
    /** Frames presented so far (counted at vkQueuePresentKHR by the libvulkan.so wrapper). */
    static native long frameCount();
    /**
     * What the game is placing (RimDroidClrHooks, polled each frame): bits 0-1 the mode (0 none, 1 a single
     * building or item with a hover preview, 2 a line/box drag: walls, conduits, floors, zones); for mode 1
     * also bits 2-9 the map cell size in game pixels and bits 10-20 / 21-31 the cell under the pointer.
     */
    static native int placingMode();
    /** Focused editable text control packed by RimDroidClrHooks: bits 0..7 focusSeq, bits 8..15 clickGen, bit 29 LMB held, bit 30 multiline. */
    static native int textFocusState();
    /** Requests RimDroidClrHooks to clear the current game text-field focus on the game thread. */
    static native void requestTextUnfocus();
    /** Where the game last moved the pointer itself (glfwSetCursorPos), in game pixels; false if it didn't. */
    static native boolean glfwTakeCursorWarp(float[] out);

    private static final int TEXT_FOCUS_SEQ_MASK = 0xFF;
    private static final int TEXT_FOCUS_CLICK_SHIFT = 8;
    private static final int TEXT_FOCUS_CLICK_MASK = 0xFF;
    private static final int TEXT_FOCUS_LMB_HELD = 1 << 29;
    private static final int TEXT_FOCUS_MULTILINE = 1 << 30;
    private static final long AUTO_HIDE_DEBOUNCE_MS = 60;
    private static final long OUTSIDE_CLICK_CHECK_MS = 100;

    // In-game overlay, the same global setting as 1.5/1.6 (Settings → Frame rate).
    private ClrInput input;   // on-screen controls, soft and physical keyboard
    private com.rimdroid.input.GamepadHandler gamepad;   // a physical controller, as on 1.6
    private android.widget.FrameLayout rootView;
    private android.view.SurfaceView surface;
    private int bufferW, bufferH;   // the game's window in game pixels (the surface buffer)
    private boolean autoKeyboardEnabled = true;
    private boolean physicalKeyboard;   // connected: the phone's keyboard stays closed (its button still opens it)
    private int lastFocusSeq;
    private int lastClickGen;
    private int lastShownFocusSeq;
    private int pendingShowFocusSeq;
    private boolean pendingShowMultiline;
    private boolean pendingRestartOnly;
    private boolean autoOpenedKeyboard;
    // Modal dialogs (e.g. Main Menu → Options) absorb clicks outside the window without clearing
    // GUIUtility.keyboardControl, leaving an auto-opened keyboard stuck until clicking inside the
    // dialog. Track left clicks while auto-opened: if clickGen does not advance after release,
    // the click missed all text fields → hide the keyboard and unfocus the lingering field.
    private boolean watchingOutsideClick;
    private int clickDownGen;
    private final Runnable outsideClickDismiss = this::runOutsideClickDismiss;
    private final Runnable deferredAutoHide = () -> {
        if ((textFocusState() & TEXT_FOCUS_SEQ_MASK) == 0 && autoOpenedKeyboard) {
            autoOpenedKeyboard = false;
            lastShownFocusSeq = 0;
            watchingOutsideClick = false;
            ui.removeCallbacks(this.outsideClickDismiss);
            if (input != null) input.hideKeyboard();
        }
    };
    private void runOutsideClickDismiss() {
        if (!watchingOutsideClick || !autoOpenedKeyboard) {
            watchingOutsideClick = false;
            return;
        }
        watchingOutsideClick = false;
        int raw = textFocusState();
        int seq = raw & TEXT_FOCUS_SEQ_MASK;
        int curGen = (raw >>> TEXT_FOCUS_CLICK_SHIFT) & TEXT_FOCUS_CLICK_MASK;
        if (seq != 0 && curGen != clickDownGen) return;   // click landed inside an editable text field
        autoOpenedKeyboard = false;
        lastShownFocusSeq = 0;
        pendingShowFocusSeq = 0;
        ui.removeCallbacks(deferredAutoHide);
        if (input != null) input.hideKeyboard();
        if (seq != 0 || lastFocusSeq != 0) {
            requestTextUnfocus();
            lastFocusSeq = 0;
        }
    }
    private TextView fpsText;
    private PerfOverlayView perfView;
    private PerfSampler perfSampler;
    private android.os.HandlerThread perfThread;
    private Handler perfHandler;
    private long fpsLastCount, fpsLastTimeMs;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        current = this;
        // "Count play time on Steam": the session lives in this process, as long as the game does.
        if (savedInstanceState == null) com.rimdroid.steam.SteamPlaytime.startInGame(this, getIntent());
        System.loadLibrary("glfw");
        String instanceName = getIntent().getStringExtra(EXTRA_INSTANCE);
        InstanceSettings settings = instanceName != null ? new InstanceSettings(instanceName) : null;
        dragPan = settings == null || settings.isDragPan();
        autoKeyboardEnabled = settings == null || settings.isAutoKeyboard();
        float refresh = useFastestRefreshRate(settings != null ? settings.getFpsCap() : 0);
        surface = new android.view.SurfaceView(this);
        // The instance's render size (Settings: render scale or a black-margin preset), as on the 1.6
        // native engine: the game draws into a smaller buffer that the compositor scales up; a preset
        // also gets its own shape, centred with black margins.
        android.graphics.Point real = new android.graphics.Point();
        getWindowManager().getDefaultDisplay().getRealSize(real);
        int sw = Math.max(real.x, real.y), sh = Math.min(real.x, real.y);
        int[] renderSize = settings != null ? com.rimdroid.game.NativeEngine.renderSize(this, settings) : null;
        float boxAspect = settings != null ? com.rimdroid.game.NativeEngine.boxAspect(settings) : 0f;
        int boxW = sw, boxH = sh;
        if (boxAspect > 0f) {
            boxW = Math.round(sh * boxAspect);
            if (boxW > sw) { boxW = sw; boxH = Math.round(sw / boxAspect); }
        }
        renderW = renderSize != null ? renderSize[0] : boxW;
        renderH = renderSize != null ? renderSize[1] : boxH;
        if (renderSize != null) surface.getHolder().setFixedSize(renderSize[0], renderSize[1]);
        surface.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> updateInputGeometry());
        surface.getHolder().addCallback(new android.view.SurfaceHolder.Callback() {
            @Override public void surfaceCreated(android.view.SurfaceHolder h) {}
            @Override public void surfaceChanged(android.view.SurfaceHolder h, int format, int w, int hh) {
                // The game's frames come at the display's fastest rate; say so for this surface too.
                if (android.os.Build.VERSION.SDK_INT >= 30 && refresh > 0) {
                    try { h.getSurface().setFrameRate(refresh, android.view.Surface.FRAME_RATE_COMPATIBILITY_DEFAULT); }
                    catch (RuntimeException ignored) {}
                }
                bufferW = w; bufferH = hh;
                updateInputGeometry();
                glfwSurface(h.getSurface(), w, hh);
                if (waylithCreated) nativeSurfaceChanged(h.getSurface(), w, hh);
            }
            @Override public void surfaceDestroyed(android.view.SurfaceHolder h) {
                glfwSurface(null, 0, 0);
                if (waylithCreated) nativeSurfaceDestroyed();
            }
        });
        TouchInput touch = new TouchInput();
        android.view.ScaleGestureDetector pinch = new android.view.ScaleGestureDetector(this, touch);
        surface.setOnTouchListener((v, e) -> {
            // The log strip opens on a 2 s press in the top-left corner: a tap there opened it by
            // accident (the game's resource list sits there), and the open strip covered the corner,
            // so the same tap could never close it (player report, 2026-11-12). A tap on the strip
            // itself closes it.
            int action = e.getActionMasked();
            if (action == android.view.MotionEvent.ACTION_DOWN && logStrip != null && e.getX() < 60 && e.getY() < 60)
                v.postDelayed(showLogStrip, 2000);
            else if (action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_CANCEL
                    || (action == android.view.MotionEvent.ACTION_MOVE && (e.getX() > 120 || e.getY() > 120)))
                v.removeCallbacks(showLogStrip);
            if (touch.onMouse(e)) return true;
            pinch.onTouchEvent(e);
            touch.onTouch(e);
            return true;
        });
        // A mouse that moves with no button down and its wheel come as generic (hover/scroll) events.
        surface.setOnGenericMotionListener((v, e) -> touch.onMouse(e));
        text = new TextView(this);
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextSize(9);
        text.setTextColor(0xFFE0E0E0);
        int pad = (int) (6 * getResources().getDisplayMetrics().density);
        text.setPadding(pad, pad, pad, pad);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0x88000000);
        scroll.addView(text);
        scroll.setFillViewport(true);   // the text fills the strip, so a tap anywhere on it closes it
        text.setOnClickListener(x -> scroll.setVisibility(android.view.View.GONE));
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        rootView = root;
        if (boxAspect > 0f) root.addView(surface, new android.widget.FrameLayout.LayoutParams(boxW, boxH, android.view.Gravity.CENTER));
        else root.addView(surface);
        root.setBackgroundColor(0xFF000000);
        // On-screen controls above the picture (below the log strip and the FPS overlay); touches
        // they do not take fall through to the surface (TouchInput).
        input = new ClrInput(this, root, instanceName);
        input.setKeyboardCallbacks(this::onKeyboardDismissedByUser, () -> {
            if (surface != null) surface.requestFocus();
            applyImmersiveUi();
        });
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (input != null) input.onImeVisibilityChanged(insets.isVisible(android.view.WindowInsets.Type.ime()));
            return v.onApplyWindowInsets(insets);
        });
        // A physical controller drives the on-screen controls' cursor and keys, as on the 1.6 engines
        // (GamepadHandler); 1.7 had no gamepad at all. Sticks and triggers come as generic motion to
        // the focused view only, so the surface takes focus.
        gamepad = new com.rimdroid.input.GamepadHandler(this, input.controls);
        surface.setFocusable(true);
        surface.setFocusableInTouchMode(true);
        surface.requestFocus();
        root.addView(scroll, new android.widget.FrameLayout.LayoutParams(
                (int) (getResources().getDisplayMetrics().widthPixels * 0.45f), android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
        addOverlay(root);
        // A physical mouse: Android's own pointer hidden, the drawn cursor is the only one
        // (TouchInput.mouseTo moves it); it doubled up with the drawn one (Mali tester, 2026-10-16).
        android.view.PointerIcon noPointer =
                android.view.PointerIcon.getSystemIcon(this, android.view.PointerIcon.TYPE_NULL);
        root.setPointerIcon(noPointer);
        surface.setPointerIcon(noPointer);
        input.controls.setPointerIcon(noPointer);
        // A game: the screen stays on while it runs (it went dark mid-menu).
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // The log strip starts hidden (it covered the loading screen for 8 s; dotnet.log and the game's
        // own Logs/Player.log keep everything). A long press on the top-left corner shows it, e.g. on a
        // hang; a tap on it hides it.
        logStrip = scroll;
        scroll.setVisibility(android.view.View.GONE);
        applyImmersiveUi();

        String name = getIntent().getStringExtra(EXTRA_INSTANCE);
        GameInstance gi = name != null ? new GameInstance(name) : null;
        if (gi == null) { finish(); return; }
        logFile = new File(gi.getGamePath(), "dotnet.log");
        text.setText("RimWorld 1.7 on .NET (experimental)\n" + gi.getGamePath() + "\n\n");
        if (started) { tail(); return; }
        started = true;
        new Thread(() -> run(gi), "rd-clr").start();
        tail();
    }

    private void run(GameInstance gi) {
        try {
            System.loadLibrary("clrhost");
            // .NET's Android crypto goes through Java (JNI): its JNI_OnLoad must see the VM, which only
            // happens when Java loads it. Loaded by .NET alone it crashed on the first hash (null JavaVM).
            System.loadLibrary("System.Security.Cryptography.Native.Android");
            DotnetEngine.setGpuBc(getIntent().getIntExtra(DotnetEngine.EXTRA_GPU_BC, -1));
            List<String[]> props = DotnetEngine.propertiesFor(this, gi);
            String[] keys = new String[props.size()], values = new String[props.size()];
            for (int i = 0; i < props.size(); i++) { keys[i] = props.get(i)[0]; values[i] = props.get(i)[1]; }
            String coreclr = new File(getApplicationInfo().nativeLibraryDir, "libcoreclr.so").getAbsolutePath();
            // Canonical game path, like DotnetEngine.propertiesFor (the engine compares paths as strings).
            String gamePath = new File(gi.getGamePath()).getCanonicalPath();
            String assembly = new File(gamePath, "RimWorld.dll").getAbsolutePath();
            // The game keeps its saves and settings where Linux does, under $XDG_CONFIG_HOME
            // (~/.config): the instance folder, as for 1.6 (unity3d/Ludeon Studios/...). Unset, it
            // tried /data/.config.
            android.system.Os.setenv("HOME", gamePath, true);
            android.system.Os.setenv("XDG_CONFIG_HOME", gamePath, true);
            android.system.Os.setenv("XDG_DATA_HOME", gamePath, true);
            android.system.Os.setenv("TMPDIR", getCacheDir().getCanonicalPath(), true);
            // .NET's write-xor-execute maps JIT code twice (memfd + two mappings). Some older vendor
            // kernels refuse that and coreclr_initialize fails with 0x8007054F (report 1958, Xiaomi,
            // Android 13). W^X is a hardening feature the game gains nothing from; startup is a bit
            // faster without it.
            android.system.Os.setenv("DOTNET_EnableWriteXorExecute", "0", true);
            // Harmony's MonoMod drops a native helper into /tmp, which Android does not have
            // (mkstemp: permission denied, every patch failed); librdglibc swaps the helper there.
            File monomodDrop = new File(getCacheDir(), "monomod");
            if (!monomodDrop.isDirectory()) monomodDrop.mkdirs();
            android.system.Os.setenv("MONOMOD_HelperDropPath", monomodDrop.getCanonicalPath(), true);
            // Texture compression tier (Settings → Video), on this engine the smallest texture side
            // that libvulkan.so's shrink takes (see vulkan_wrapper.c): No = only the giants, the
            // 8192 atlas pages and such; Low = the 1024 sprites too; Ultra low = from 512.
            int tier = gi.settings().getTexTier();
            android.system.Os.setenv("RIMDROID_TEX_SHRINK", "1", true);
            // Text size (Settings, 120 % by default; libimgui.so, see imgui_brutal.h): at phone size the
            // game's text was too small to read; windows and boxes keep their size.
            android.system.Os.setenv("RIMDROID_TEXT_SCALE", String.valueOf(gi.settings().getTextScale() / 100f), true);
            android.system.Os.setenv("RIMDROID_TEX_SHRINK_MIN", tier == com.rimdroid.InstanceSettings.TEX_ULTRA ? "512"
                    : tier == com.rimdroid.InstanceSettings.TEX_LOW ? "1024" : "2048", true);
            // GPUs without BC textures: libvulkan.so re-encodes them to ETC2/EAC; DotnetEngine has
            // turned the engine's GPU encoder off for it (propertiesFor, above).
            if (DotnetEngine.bcConversion(gi)) android.system.Os.setenv("RIMDROID_BC_CONVERT", "1", true);
            DotnetEngine.defaultUiScale(gi, gi.settings(), renderW, renderH);
            // The 1.6 built-in mod is no use on 1.7 (see BuiltinControllerUiMod.install): off if on.
            com.rimdroid.BuiltinControllerUiMod.setActive(new File(gamePath), false);
            String safe = com.rimdroid.game.SafeStart.gameArgument(new File(gamePath));   // a safe start's own data folder
            java.util.List<String> gameArgs = new java.util.ArrayList<>();
            if (safe != null) gameArgs.add(safe);
            // The game's own switch (since 1.7.5041, older builds ignore it): textures compressed on
            // the CPU. 5041 split its BC7 compute shader into two passes, opaque blocks and the rest,
            // and on Adreno (610 and 840 both) some blocks of the texture atlases are written by
            // neither: black squares and bits of other sprites, worst in the small mips, so rubble
            // turned into coloured dots when zoomed out. The engine keeps CPU-made textures in a cache
            // folder of their own (tag "bc7f..s"), so the damaged ones are not picked up again.
            // GPUs without BC have the GPU encoder off already (DotnetPatcher.gpuTextureEncoder).
            if (!DotnetEngine.bcConversion(gi)) gameArgs.add("-CpuTextureEncode");
            int code = runClr(coreclr, assembly, logFile.getAbsolutePath(), keys, values,
                    gameArgs.toArray(new String[0]));
            Log.i(TAG, "runClr returned " + code);
            append("\n=== finished: " + code + " ===\n");
        } catch (Throwable t) {
            Log.e(TAG, "start failed", t);
            append("\n=== could not start: " + t + " ===\n");
        }
    }

    private void append(String s) { ui.post(() -> text.append(s)); }

    // Back is Escape, as on a PC: the game's menu (quitting is there), not an instant close.
    @Override public void onBackPressed() { ClrInput.tapKey(ClrInput.ESCAPE); }

    // A physical keyboard (and the soft keyboard's key events): keys and the characters they type.
    @Override public boolean dispatchKeyEvent(android.view.KeyEvent e) {
        if (e.getKeyCode() == android.view.KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == android.view.KeyEvent.ACTION_UP) ClrInput.tapKey(ClrInput.ESCAPE);
            return true;
        }
        // A controller's buttons and D-pad go to the gamepad first: the keyboard path would take its
        // D-pad for arrow keys. Everything else is the keyboard's first, as on 1.6.
        if (gamepad != null && e.isFromSource(android.view.InputDevice.SOURCE_GAMEPAD)
                && (android.view.KeyEvent.isGamepadButton(e.getKeyCode()) || isDpad(e.getKeyCode()))
                && gamepad.onKey(e)) return true;
        if (ClrInput.onKeyEvent(e)) return true;
        if (gamepad != null && gamepad.onKey(e)) return true;
        return super.dispatchKeyEvent(e);
    }

    private static boolean isDpad(int code) {
        return code == android.view.KeyEvent.KEYCODE_DPAD_UP || code == android.view.KeyEvent.KEYCODE_DPAD_DOWN
                || code == android.view.KeyEvent.KEYCODE_DPAD_LEFT || code == android.view.KeyEvent.KEYCODE_DPAD_RIGHT
                || code == android.view.KeyEvent.KEYCODE_DPAD_CENTER;
    }

    // A controller's sticks and triggers (a mouse is the surface's own, TouchInput.onMouse).
    @Override public boolean onGenericMotionEvent(android.view.MotionEvent e) {
        if (gamepad != null && gamepad.onMotion(e)) return true;
        return super.onGenericMotionEvent(e);
    }

    // The on-screen controls hide while a controller is connected and come back when it goes, as on
    // 1.6; only on a change, so the manual hide toggle is left alone.
    private android.hardware.input.InputManager inputManager;
    private boolean lastPadConnected;
    private final android.hardware.input.InputManager.InputDeviceListener padListener =
            new android.hardware.input.InputManager.InputDeviceListener() {
                @Override public void onInputDeviceAdded(int id)   { refreshGamepadControls(); }
                @Override public void onInputDeviceRemoved(int id) { refreshGamepadControls(); }
                @Override public void onInputDeviceChanged(int id) { refreshGamepadControls(); }
            };

    /** A real keyboard with letters. Mice, touchpads and gamepads may call themselves one (as in Zomdroid). */
    private static boolean hasPhysicalKeyboard() {
        for (int id : android.view.InputDevice.getDeviceIds()) {
            android.view.InputDevice d = android.view.InputDevice.getDevice(id);
            if (d == null || d.isVirtual() || !d.supportsSource(android.view.InputDevice.SOURCE_KEYBOARD)
                    || d.getKeyboardType() != android.view.InputDevice.KEYBOARD_TYPE_ALPHABETIC) continue;
            String name = String.valueOf(d.getName()).toLowerCase(java.util.Locale.ROOT);
            if (name.contains("mouse") || name.contains("touch") || name.contains("remote")
                    || name.contains("gamepad") || name.contains("controller")) continue;
            boolean[] keys = d.hasKeys(android.view.KeyEvent.KEYCODE_A, android.view.KeyEvent.KEYCODE_SPACE);
            if (keys[0] && keys[1]) return true;
        }
        return false;
    }

    private void refreshGamepadControls() {
        physicalKeyboard = hasPhysicalKeyboard();
        boolean pad = com.rimdroid.input.GamepadHandler.hasConnectedGamepad();
        if (pad == lastPadConnected) return;
        lastPadConnected = pad;
        if (input != null) input.controls.setControlsHidden(pad);
    }

    private long shown;

    /** Shows what the runtime writes to dotnet.log, twice a second. */
    private void tail() {
        ui.postDelayed(() -> {
            if (isFinishing()) return;
            try (RandomAccessFile f = new RandomAccessFile(logFile, "r")) {
                long len = f.length();
                if (len > shown) {
                    f.seek(shown);
                    byte[] b = new byte[(int) Math.min(len - shown, 256 * 1024)];
                    f.readFully(b);
                    shown += b.length;
                    text.append(new String(b, java.nio.charset.StandardCharsets.UTF_8));
                }
            } catch (Exception ignored) {}
            tail();
        }, 500);
    }

    private int renderW, renderH;   // the size the game renders at (for the UI scale default)

    /**
     * Where the game is on screen and how big its pixels are: the on-screen controls hand the game
     * game pixels, and the touches on the map go through the same scale (TouchInput).
     */
    private void updateInputGeometry() {
        if (input == null || surface == null || surface.getWidth() <= 0 || bufferW <= 0) return;
        input.controls.setRenderScale(bufferW / (float) surface.getWidth());
        input.controls.setGameRect(surface.getLeft(), surface.getTop(), surface.getWidth(), surface.getHeight());
    }

    /**
     * Asks for the display's fastest refresh rate at its current resolution (120 Hz on most recent
     * phones; Android otherwise may keep a game at 60), and tells the game: RimWorld caps its frame
     * rate at the refresh rate it reads from GLFW. Returns that rate, 0 if unknown.
     */
    private float useFastestRefreshRate(int fpsCap) {
        android.view.Display display = getWindowManager().getDefaultDisplay();
        android.view.Display.Mode current = display.getMode();
        android.view.Display.Mode best = current;
        for (android.view.Display.Mode m : display.getSupportedModes())
            if (m.getPhysicalWidth() == current.getPhysicalWidth() && m.getPhysicalHeight() == current.getPhysicalHeight()
                    && m.getRefreshRate() > best.getRefreshRate()) best = m;
        android.view.WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.preferredDisplayModeId = best.getModeId();
        getWindow().setAttributes(lp);
        int w = Math.max(best.getPhysicalWidth(), best.getPhysicalHeight());
        int h = Math.min(best.getPhysicalWidth(), best.getPhysicalHeight());
        // The instance's frame-rate cap (Settings) is the refresh rate the game hears: RimWorld sets its
        // own frame limit to it.
        int hz = Math.round(best.getRefreshRate());
        glfwDisplayMode(w, h, fpsCap > 0 ? Math.min(fpsCap, hz) : hz);
        displayW = w; displayH = h; displayHz = fpsCap > 0 ? Math.min(fpsCap, hz) : hz;
        Log.i(TAG, "display mode " + w + "x" + h + " @ " + best.getRefreshRate() + " Hz (was " + current.getRefreshRate() + ")");
        return best.getRefreshRate();
    }

    private void addOverlay(android.widget.FrameLayout root) {
        LauncherPreferences prefs = LauncherPreferences.getSingleton();
        int hud = prefs != null ? prefs.getHudMode() : LauncherPreferences.HUD_OFF;
        float dp = getResources().getDisplayMetrics().density;
        if (hud == LauncherPreferences.HUD_FPS) {
            // The classic green "FPS: XX", top-left, moved right by its own width like on 1.6.
            fpsText = new TextView(this);
            fpsText.setText("FPS: --");
            fpsText.setTextColor(0xFF00FF66);
            fpsText.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11);
            fpsText.setShadowLayer(4f, 0f, 0f, 0xFF000000);
            int m = Math.round(8 * dp);
            android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT);
            lp.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
            lp.setMargins(m, m, 0, 0);
            root.addView(fpsText, lp);
            fpsText.post(() -> {
                android.widget.FrameLayout.LayoutParams l = (android.widget.FrameLayout.LayoutParams) fpsText.getLayoutParams();
                l.leftMargin = m + fpsText.getWidth();
                fpsText.setLayoutParams(l);
            });
        } else if (hud == LauncherPreferences.HUD_FULL) {
            // The full bar, top-centre; 1.7 draws with Vulkan directly.
            perfView = new PerfOverlayView(this, "VK");
            android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT);
            lp.gravity = android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL;
            lp.setMargins(0, Math.round(4 * dp), 0, 0);
            root.addView(perfView, lp);
            perfSampler = new PerfSampler(this);
            perfThread = new android.os.HandlerThread("PerfOverlay");
            perfThread.start();
            perfHandler = new Handler(perfThread.getLooper());
        }
    }

    private final Runnable fpsTextTick = new Runnable() {
        @Override public void run() {
            if (fpsText == null) return;
            long now = android.os.SystemClock.elapsedRealtime(), count = frameCount();
            if (fpsLastTimeMs != 0 && now > fpsLastTimeMs)
                fpsText.setText("FPS: " + Math.round((count - fpsLastCount) * 1000.0 / (now - fpsLastTimeMs)));
            fpsLastCount = count;
            fpsLastTimeMs = now;
            ui.postDelayed(this, 1000);
        }
    };

    private final Runnable perfTick = new Runnable() {
        @Override public void run() {
            if (perfView == null || perfSampler == null || perfHandler == null) return;
            final PerfSampler.Stats stats = perfSampler.sample(frameCount());
            ui.post(() -> { if (perfView != null) perfView.setStats(stats); });
            perfHandler.postDelayed(this, 1000);
        }
    };

    /**
     * When the game moves the pointer itself (a mod calling glfwSetCursorPos, as on desktop), the drawn
     * cursor follows on the next frame, so the stick and the next tap carry on from there.
     */
    private final float[] cursorWarpPos = new float[2];
    private final android.view.Choreographer.FrameCallback cursorWarp = new android.view.Choreographer.FrameCallback() {
        @Override public void doFrame(long frameTimeNanos) {
            if (input != null && glfwTakeCursorWarp(cursorWarpPos)) input.controls.setCursorFromGame(cursorWarpPos[0], cursorWarpPos[1]);
            pollAutoKeyboard();
            android.view.Choreographer.getInstance().postFrameCallback(this);
        }
    };

    private void applyImmersiveUi() {
        getWindow().getDecorView().setSystemUiVisibility(android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
                | android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    private void onLeftMouseEvent(boolean down) {
        if (down) {
            ui.removeCallbacks(outsideClickDismiss);
            if (autoKeyboardEnabled && autoOpenedKeyboard) {
                int raw = textFocusState();
                clickDownGen = (raw & TEXT_FOCUS_SEQ_MASK) != 0
                        ? ((raw >>> TEXT_FOCUS_CLICK_SHIFT) & TEXT_FOCUS_CLICK_MASK)
                        : lastClickGen;
                watchingOutsideClick = true;
            } else {
                watchingOutsideClick = false;
            }
        } else if (watchingOutsideClick) {
            ui.removeCallbacks(outsideClickDismiss);
            ui.postDelayed(outsideClickDismiss, OUTSIDE_CLICK_CHECK_MS);
        }
    }

    private void onKeyboardDismissedByUser() {
        autoOpenedKeyboard = false;
        lastShownFocusSeq = 0;
        watchingOutsideClick = false;
        ui.removeCallbacks(outsideClickDismiss);
        ui.removeCallbacks(deferredAutoHide);
        pendingShowFocusSeq = 0;
        if (!autoKeyboardEnabled) return;
        if ((textFocusState() & TEXT_FOCUS_SEQ_MASK) != 0 || lastFocusSeq != 0) {
            requestTextUnfocus();
            lastFocusSeq = 0;
        }
    }

    private void pollAutoKeyboard() {
        if (rootView != null && input != null) {
            android.view.WindowInsets wi = rootView.getRootWindowInsets();
            if (wi != null) input.onImeVisibilityChanged(wi.isVisible(android.view.WindowInsets.Type.ime()));
        }
        int raw = textFocusState();
        int seq = raw & TEXT_FOCUS_SEQ_MASK;
        int clickGen = (raw >>> TEXT_FOCUS_CLICK_SHIFT) & TEXT_FOCUS_CLICK_MASK;
        boolean lmb = (raw & TEXT_FOCUS_LMB_HELD) != 0;
        boolean multi = (raw & TEXT_FOCUS_MULTILINE) != 0;
        if (!autoKeyboardEnabled || physicalKeyboard) {
            lastFocusSeq = seq;
            if (seq != 0) lastClickGen = clickGen;
            return;
        }
        if (seq != 0) {
            ui.removeCallbacks(deferredAutoHide);
            lastFocusSeq = seq;
            if (clickGen != lastClickGen) {
                lastClickGen = clickGen;
                watchingOutsideClick = false;
                ui.removeCallbacks(outsideClickDismiss);
                boolean switchingField = lastShownFocusSeq != 0 && lastShownFocusSeq != seq
                        && input != null && input.isKeyboardAccepting();
                if (lmb) {
                    pendingShowFocusSeq = seq;
                    pendingShowMultiline = multi;
                    pendingRestartOnly = switchingField;
                } else if (input != null) {
                    pendingShowFocusSeq = 0;
                    autoOpenedKeyboard = true;
                    lastShownFocusSeq = seq;
                    if (switchingField) input.restartKeyboard(multi);
                    else input.showKeyboard(multi);
                }
            } else if (pendingShowFocusSeq == seq && !lmb) {
                pendingShowFocusSeq = 0;
                if (input != null) {
                    autoOpenedKeyboard = true;
                    lastShownFocusSeq = seq;
                    if (pendingRestartOnly) input.restartKeyboard(pendingShowMultiline);
                    else input.showKeyboard(pendingShowMultiline);
                }
            }
        } else {
            pendingShowFocusSeq = 0;
            if (lastFocusSeq != 0) {
                lastFocusSeq = 0;
                if (autoOpenedKeyboard) {
                    ui.removeCallbacks(deferredAutoHide);
                    ui.postDelayed(deferredAutoHide, AUTO_HIDE_DEBOUNCE_MS);
                }
            }
        }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (waylithCreated) nativeLifecycle(1);
        if (fpsText != null) { fpsLastTimeMs = 0; ui.removeCallbacks(fpsTextTick); ui.postDelayed(fpsTextTick, 1000); }
        if (perfHandler != null) { perfHandler.removeCallbacks(perfTick); perfHandler.post(perfTick); }
        if (gamepad != null) gamepad.start();
        int raw = textFocusState();
        lastFocusSeq = raw & TEXT_FOCUS_SEQ_MASK;
        if (lastFocusSeq != 0) lastClickGen = (raw >>> TEXT_FOCUS_CLICK_SHIFT) & TEXT_FOCUS_CLICK_MASK;
        lastShownFocusSeq = 0;
        pendingShowFocusSeq = 0;
        autoOpenedKeyboard = false;
        watchingOutsideClick = false;
        ui.removeCallbacks(outsideClickDismiss);
        android.view.Choreographer.getInstance().postFrameCallback(cursorWarp);
        if (surface != null) surface.requestFocus();
        applyImmersiveUi();
        inputManager = (android.hardware.input.InputManager) getSystemService(INPUT_SERVICE);
        if (inputManager != null) inputManager.registerInputDeviceListener(padListener, null);
        refreshGamepadControls();
    }

    @Override protected void onPause() {
        resumed = false;
        if (waylithCreated) nativeLifecycle(2);
        super.onPause();
        if (gamepad != null) gamepad.stop();
        android.view.Choreographer.getInstance().removeFrameCallback(cursorWarp);
        ui.removeCallbacks(deferredAutoHide);
        pendingShowFocusSeq = 0;
        lastShownFocusSeq = 0;
        autoOpenedKeyboard = false;
        watchingOutsideClick = false;
        ui.removeCallbacks(outsideClickDismiss);
        if (input != null) input.hideKeyboard();
        if (inputManager != null) inputManager.unregisterInputDeviceListener(padListener);
        if (input != null) input.controls.resetAll();   // nothing stays held while away
        ui.removeCallbacks(fpsTextTick);
        if (perfHandler != null) perfHandler.removeCallbacks(perfTick);
    }

    @Override protected void onDestroy() {
        if (isFinishing()) com.rimdroid.steam.SteamPlaytime.stop();
        if (waylithCreated) nativeDestroy(isFinishing());
        if (current == this) current = null;
        super.onDestroy();
        if (perfThread != null) perfThread.quitSafely();
    }

    /**
     * One finger is the mouse. A tap is a left click; a finger held still is a right click (orders
     * menu). A finger that moves pans the map with the middle button held, as RimWorld does with a
     * mouse, so the map follows the finger one to one (Settings → "Drag the map to pan", on by
     * default; 1.7 had no finger panning at all, 2026-10-22); with that setting off it drags with
     * the left button held (box selection, sliders).
     * Two fingers pinch-zoom: RimWorld zooms with the mouse wheel, so the pinch turns into wheel
     * steps, with the cursor between the fingers; moving both fingers pans the map (middle button held
     * at their midpoint; from the Wishing-Qi fork, 2026-11-19). The left button goes down only once the
     * finger moves or lifts, so a second finger landing first makes a clean pinch with no click.
     * Building (from the same fork, on test): RimWorld places a single building on mouse down and shows
     * its ghost only while the pointer hovers with no button. So while one is selected (placingMode()
     * 1) a moving finger moves the ghost, and a tap on the ghost's cell places it; a tap elsewhere on
     * the map moves the ghost there; a tap on the screen's edges (menus, the gizmo bar) is a plain click.
     * Walls, conduits, floors and zones (placingMode() 2) drag with the left button even when "Drag the
     * map to pan" is on.
     * Touches act where the finger is, but the drawn cursor (the on-screen controls' stick and
     * trackpad) stays where it was, as on the other engines: players who aim with the stick lost the
     * pointer after every tap (1.6 native engine, 2026-10-13).
     */
    /** Settings → "Drag the map to pan" (on by default), as on the 1.6 engines. */
    private boolean dragPan = true;
    /** Two-finger pan on every engine (ClrActivity, GameActivity, NativeGameOverlay). */
    static final boolean TWO_FINGER_PAN = true;
    /**
     * RimWorld's Linux build moves the camera on a middle-button drag by how far the pointer went since
     * the previous frame, the frame the button goes down included (UnityGUIBugsFixer.EnsureFrameMouseDelta).
     * The pointer is still where the previous touch left it, so moving it to the finger and pressing in
     * the same frame made the map jump by that distance (2026-11-19). The pointer goes first, the middle
     * button a few frames later.
     */
    static final long PAN_PRESS_DELAY_MS = 50;

    private final class TouchInput extends android.view.ScaleGestureDetector.SimpleOnScaleGestureListener {
        private static final long LONG_PRESS_MS = 350;   // as on the other engines
        private static final float STEP = 1.12f;   // pinch scale change per wheel step
        private boolean pending, pressed, gesture, rightClicked;
        private int dragButton;   // the button a moving finger holds: 2 middle (pan) or 0 left
        private float downX, downY, scaleAcc = 1f;
        // Two-finger pan: the fingers' midpoint when the second one landed, and its latest position.
        private boolean twoPanning;
        private float twoDownX, twoDownY, focusX, focusY;
        // Building preview: the mode at the finger's landing, whether it is moving the ghost, and where
        // the ghost was left (view pixels, its map cell as placingMode() packs it, -1 for none).
        private int placeMode, previewCell = -1;
        private boolean hovering, hasPreview;
        private float previewX, previewY;
        // Whether the drag's button and the two-finger middle button really went down (they wait
        // PAN_PRESS_DELAY_MS), and where the dragging finger is now.
        private boolean buttonDown, twoDown;
        private float lastX, lastY;
        private final Runnable delayedPress = () -> {
            if (pressed && !buttonDown) { inMouse(dragButton, 1, gx(lastX), gy(lastY)); buttonDown = true; }
        };
        private final Runnable delayedTwoPress = () -> {
            if (twoPanning && !twoDown) { inMouse(2, 1, gx(focusX), gy(focusY)); twoDown = true; }
        };
        private final Runnable longPress = () -> {
            if (!pending || gesture) return;
            pending = false;
            rightClicked = true;
            hasPreview = false; previewCell = -1;
            inMouse(1, 1, gx(downX), gy(downY));
            inMouse(1, 0, gx(downX), gy(downY));
            input.controls.maybeHaptic();
        };

        /** The game's pointer to the finger; the drawn cursor stays. */
        private void pointerTo(float x, float y) { inTouch(2, gx(x), gy(y)); }

        // Touch positions are the surface's view pixels; the game's are its buffer's.
        private float gx(float x) { return surface.getWidth() > 0 && bufferW > 0 ? x * bufferW / surface.getWidth() : x; }
        private float gy(float y) { return surface.getHeight() > 0 && bufferH > 0 ? y * bufferH / surface.getHeight() : y; }

        private void pressLeft() { press(0); }

        private void press(int button) {
            pending = false;
            pressed = true;
            dragButton = button;
            lastX = downX; lastY = downY;
            buttonDown = false;
            pointerTo(downX, downY);
            if (button == 2) {
                ui.postDelayed(delayedPress, PAN_PRESS_DELAY_MS);   // pan: see PAN_PRESS_DELAY_MS
            } else {
                inMouse(button, 1, gx(downX), gy(downY));
                buttonDown = true;
            }
        }

        /** Lets go of the drag's button, if it went down at all. */
        private void release(float x, float y) {
            ui.removeCallbacks(delayedPress);
            if (pressed && buttonDown) inMouse(dragButton, 0, gx(x), gy(y));
            pressed = false;
            buttonDown = false;
        }

        private float dp(float v) { return v * getResources().getDisplayMetrics().density; }

        private void endTwoPan() {
            ui.removeCallbacks(delayedTwoPress);
            if (!twoPanning) return;
            if (twoDown) inMouse(2, 0, gx(focusX), gy(focusY));
            twoPanning = false;
            twoDown = false;
        }

        /** A tap on the screen's edges while placing: the menus and the gizmo bar, not the map. */
        private boolean isEdgeTap(float x, float y) {
            int w = surface.getWidth(), h = surface.getHeight();
            if (w <= 0 || h <= 0) return false;
            return y >= h * 0.72f || x <= w * 0.32f || y <= h * 0.08f;
        }

        /** One map cell in view pixels, from placingMode()'s packed cell size. */
        private float cellViewPx(int raw) {
            int gameCellPx = (raw >>> 2) & 0xFF;
            if (gameCellPx <= 0) return dp(16);
            return surface.getWidth() > 0 && bufferW > 0 ? gameCellPx * (float) surface.getWidth() / bufferW : gameCellPx;
        }

        /** Remembers the ghost's cell; read again a frame later, once the game has seen the pointer move. */
        private void latchPreviewCell() {
            int raw = placingMode();
            if ((raw & 3) == 1) previewCell = raw >>> 10;
            ui.postDelayed(() -> {
                int r = placingMode();
                if (hasPreview && (r & 3) == 1) previewCell = r >>> 10;
            }, 25);
        }

        /**
         * A click at (x, y). With restorePreview, a single building still being placed afterwards (the
         * tap was on the Rotate gizmo, say) gets the pointer back over its ghost, so it stays visible.
         */
        private void click(float x, float y, boolean restorePreview) {
            pending = false;
            final float tx = gx(x), ty = gy(y), px = previewX, py = previewY;
            pointerTo(x, y);
            inMouse(0, 1, tx, ty);
            ui.postDelayed(() -> {
                inMouse(0, 0, tx, ty);
                if (restorePreview && (placingMode() & 3) == 1)
                    ui.postDelayed(() -> { if ((placingMode() & 3) == 1) pointerTo(px, py); }, 35);
            }, 50);
        }

        void onTouch(android.view.MotionEvent e) {
            float x = e.getX(), y = e.getY();
            switch (e.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    gesture = false; pressed = false; rightClicked = false; pending = true; hovering = false;
                    twoPanning = false;
                    placeMode = placingMode() & 3;
                    if (placeMode != 1) { hasPreview = false; previewCell = -1; }
                    downX = x; downY = y;                     // the clicks carry the finger's position
                    // Placing on the map: the ghost jumps to the finger at once.
                    if (placeMode == 1 && !isEdgeTap(x, y)) pointerTo(x, y);
                    ui.postDelayed(longPress, LONG_PRESS_MS);
                    break;
                case android.view.MotionEvent.ACTION_POINTER_DOWN:
                    ui.removeCallbacks(longPress);
                    pending = false;
                    release(x, y);
                    endTwoPan();
                    if (e.getPointerCount() >= 2) {
                        twoDownX = focusX = (e.getX(0) + e.getX(1)) * 0.5f;
                        twoDownY = focusY = (e.getY(0) + e.getY(1)) * 0.5f;
                    }
                    gesture = true;
                    scaleAcc = 1f;
                    break;
                case android.view.MotionEvent.ACTION_MOVE:
                    if (gesture) {
                        // Two fingers: once their midpoint moves, it drags the map with the middle button.
                        if (e.getPointerCount() < 2) break;
                        focusX = (e.getX(0) + e.getX(1)) * 0.5f;
                        focusY = (e.getY(0) + e.getY(1)) * 0.5f;
                        if (TWO_FINGER_PAN && !twoPanning && Math.hypot(focusX - twoDownX, focusY - twoDownY) > dp(6)) {
                            pointerTo(focusX, focusY);
                            twoPanning = true;
                            twoDown = false;
                            ui.postDelayed(delayedTwoPress, PAN_PRESS_DELAY_MS);   // see PAN_PRESS_DELAY_MS
                        } else if (twoPanning) {
                            pointerTo(focusX, focusY);
                        }
                        break;
                    }
                    if (rightClicked) break;
                    if (placeMode == 1) {
                        // A single building: sliding moves its ghost, no button down.
                        if (pending && Math.hypot(x - downX, y - downY) > dp(6)) {
                            ui.removeCallbacks(longPress);
                            pending = false;
                            hovering = true;
                        }
                        if (hovering) {
                            previewX = x; previewY = y; hasPreview = true;
                            pointerTo(x, y);
                        }
                        break;
                    }
                    if (pending && Math.hypot(x - downX, y - downY) > dp(placeMode == 2 ? 6 : 12)) {
                        ui.removeCallbacks(longPress);
                        press(placeMode == 2 ? 0 : (dragPan ? 2 : 0));
                    }
                    if (pressed) { lastX = x; lastY = y; pointerTo(x, y); }
                    break;
                case android.view.MotionEvent.ACTION_POINTER_UP:
                    endTwoPan();
                    break;
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL:
                    ui.removeCallbacks(longPress);
                    if (!gesture && !rightClicked) {
                        if (hovering) {
                            latchPreviewCell();               // the ghost stays where the finger left it
                        } else if (pending && placeMode == 1) {
                            int raw = placingMode();
                            if (isEdgeTap(downX, downY)) {
                                click(downX, downY, hasPreview);
                            } else if (hasPreview && previewCell >= 0 && (raw >>> 10) == previewCell
                                    && Math.hypot(downX - previewX, downY - previewY) <= cellViewPx(raw) * 0.65f) {
                                hasPreview = false; previewCell = -1;
                                click(previewX, previewY, false);   // a tap on the ghost places it
                            } else {
                                pending = false;              // elsewhere on the map: the ghost moves there
                                previewX = downX; previewY = downY; hasPreview = true;
                                pointerTo(downX, downY);
                                latchPreviewCell();
                            }
                        } else if (pending) {
                            pressLeft();                      // a tap
                        }
                        release(x, y);
                    }
                    endTwoPan();
                    pending = false; pressed = false; gesture = false; rightClicked = false;
                    placeMode = 0; hovering = false;
                    break;
            }
        }

        private int mouseButtons;   // MotionEvent.BUTTON_* the game was told are down

        /**
         * A physical mouse: the pointer follows it with no button down, the wheel zooms, and its
         * buttons are the game's buttons as they are, with none of the finger gestures (long press,
         * pinch). Only 1.6 had this; on 1.7 a mouse did nothing (Mali tester, 2026-10-16).
         * Returns false for anything that is not a mouse.
         */
        boolean onMouse(android.view.MotionEvent e) {
            if (!e.isFromSource(android.view.InputDevice.SOURCE_MOUSE)
                    || e.getToolType(0) != android.view.MotionEvent.TOOL_TYPE_MOUSE) return false;
            float x = e.getX(), y = e.getY();
            switch (e.getActionMasked()) {
                case android.view.MotionEvent.ACTION_SCROLL:
                    mouseTo(x, y);
                    float v = e.getAxisValue(android.view.MotionEvent.AXIS_VSCROLL);
                    float h = e.getAxisValue(android.view.MotionEvent.AXIS_HSCROLL);
                    if (v != 0 || h != 0) inScroll(h, v);
                    return true;
                case android.view.MotionEvent.ACTION_HOVER_ENTER:
                case android.view.MotionEvent.ACTION_HOVER_MOVE:
                case android.view.MotionEvent.ACTION_MOVE:
                    mouseTo(x, y);
                    break;
                case android.view.MotionEvent.ACTION_HOVER_EXIT:
                    return true;
            }
            // Buttons from the state, not the action: press and release events differ by device.
            int now = e.getButtonState();
            if (e.getActionMasked() == android.view.MotionEvent.ACTION_UP
                    || e.getActionMasked() == android.view.MotionEvent.ACTION_CANCEL) now = 0;
            mouseButton(now, android.view.MotionEvent.BUTTON_PRIMARY, 0, x, y);
            mouseButton(now, android.view.MotionEvent.BUTTON_SECONDARY, 1, x, y);
            mouseButton(now, android.view.MotionEvent.BUTTON_TERTIARY, 2, x, y);
            return true;
        }

        /**
         * The drawn cursor (the on-screen controls') and the game's pointer to the mouse: one cursor
         * on screen, as on 1.6. The controls work in the root's pixels, the mouse in the surface's;
         * the game's pointer is set last from the surface position, the exact one.
         */
        private void mouseTo(float x, float y) {
            if (input != null) input.controls.moveCursorTo(x + surface.getLeft(), y + surface.getTop());
            pointerTo(x, y);
        }

        private void mouseButton(int now, int mask, int button, float x, float y) {
            boolean down = (now & mask) != 0;
            if (down == ((mouseButtons & mask) != 0)) return;
            mouseButtons = down ? mouseButtons | mask : mouseButtons & ~mask;
            mouseTo(x, y);
            inMouse(button, down ? 1 : 0, gx(x), gy(y));
        }

        @Override public boolean onScale(android.view.ScaleGestureDetector d) {
            if (!gesture) return true;
            scaleAcc *= d.getScaleFactor();
            pointerTo(d.getFocusX(), d.getFocusY());          // zoom where the fingers are
            while (scaleAcc >= STEP) { inScroll(0, 1); scaleAcc /= STEP; }     // spread: zoom in
            while (scaleAcc <= 1f / STEP) { inScroll(0, -1); scaleAcc *= STEP; } // pinch: zoom out
            return true;
        }
    }
}
