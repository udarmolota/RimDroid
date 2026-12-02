package com.ludeon.waylith;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.Choreographer;
import android.view.WindowManager;

/**
 * The activity RimWorld 1.7.5013+ expects on Android. From 5013 on, the game's engine (Waylith) no
 * longer opens its window through GLFW but through its own windowing library, whose Android backend
 * talks to an activity of exactly this class name: AndroidHost.Initialize looks the class up, registers
 * the static {@code native*} methods below on it (the engine's side), and calls the instance methods
 * below (our side) from the game's thread. Names and signatures must match the engine's, letter for
 * letter: a missing method fails AndroidHost.Initialize.
 *
 * This class is ours, written to that interface; RimDroid's ClrActivity extends it. The natives exist
 * only once the engine has registered them (ClrActivity starts the game, the game's startup hook calls
 * AndroidHost.Initialize, then {@link #engineReady()} is true); calling one earlier throws
 * UnsatisfiedLinkError, so every caller checks first.
 */
public abstract class WaylithActivity extends Activity {

    // ---- the engine's side (registered by AndroidHost.Initialize) ----
    public static native void nativeCreate(WaylithActivity activity, int declaredOrientation);
    public static native void nativeLifecycle(int lifecycle);          // 0 start, 1 resume, 2 pause, 3 stop
    public static native void nativeDestroy(boolean finishing);
    public static native void nativeSurfaceChanged(android.view.Surface surface, int width, int height);
    public static native void nativeSurfaceDestroyed();
    public static native void nativeFocus(boolean focused);
    public static native void nativeConfiguration(float density, float refreshRate, int displayWidth, int displayHeight,
                                                  boolean night, float fontScale, int accentArgb, boolean animations,
                                                  int doubleTapMillis, int touchSlop, String languages);
    public static native void nativeInsets(int left, int top, int right, int bottom);
    /** action: 0 down, 1 up, 2 move, 3 cancel, 4 hover enter, 5 hover move, 6 hover exit;
     *  toolType: 1 finger, 2 stylus, 3 mouse, 4 eraser; buttons: MotionEvent.BUTTON_* bits. */
    public static native void nativePointer(int action, int id, int toolType, float x, float y, float pressure,
                                            float tilt, float orientation, int buttons, int metaState, long timeMillis);
    public static native void nativeScroll(float x, float y, float horizontal, float vertical, int metaState, long timeMillis);
    public static native void nativeGesture(int kind, int phase, float x, float y, float delta, int fingers, long timeMillis);
    public static native void nativeKey(boolean down, int keyCode, int scanCode, int metaState, int unicodeChar, long timeMillis);
    public static native void nativeTrimMemory(int level);
    public static native void nativeClipboardChanged(boolean own);
    public static native void nativeFrame(long frameTimeNanos);
    public static native void nativeInputPane(int bottom, long durationMillis);
    public static native String nativeImeText();
    public static native long nativeImeSelection();
    public static native long nativeImeComposition();
    public static native float[] nativeImeCursorAnchor();
    public static native void nativeImeCommitText(String text, int newCursorPosition);
    public static native void nativeImeSetSelection(int start, int end);
    public static native void nativeImeSetComposingText(String text, int newCursorPosition, int[] spans);
    public static native void nativeImeSetComposingRegion(int start, int end);
    public static native void nativeImeFinishComposingText();
    public static native void nativeImeDeleteSurroundingText(int before, int after, boolean inCodePoints);
    public static native boolean nativeImeEditorAction(int action);

    private static volatile boolean engineReady;

    /** The engine has registered its natives (AndroidHost.Initialize ran): RimWorld 1.7.5013+. */
    public static boolean engineReady() { return engineReady; }

    /** Called once AndroidHost.Initialize has run (see ClrActivity.onWaylithReady). */
    protected static void markEngineReady() { engineReady = true; }

    protected final Handler uiHandler = new Handler(Looper.getMainLooper());

    // ---- our side (called by the engine, from the game's thread) ----

    /** The game's Main returned. */
    public void finishFromNative() { uiHandler.post(this::finish); }

    public String clipboardText() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        ClipData clip = cm != null ? cm.getPrimaryClip() : null;
        if (clip == null || clip.getItemCount() == 0) return null;
        CharSequence t = clip.getItemAt(0).coerceToText(this);
        return t != null ? t.toString() : null;
    }

    public boolean clipboardHasText() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        return cm != null && cm.hasPrimaryClip() && cm.getPrimaryClipDescription() != null
                && cm.getPrimaryClipDescription().hasMimeType(android.content.ClipDescription.MIMETYPE_TEXT_PLAIN);
    }

    public void setClipboardTexts(String[] texts) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) return;
        if (texts == null || texts.length == 0) {
            if (android.os.Build.VERSION.SDK_INT >= 28) cm.clearPrimaryClip();
            return;
        }
        cm.setPrimaryClip(ClipData.newPlainText("RimWorld", texts[0]));
    }

    public void setKeepScreenOn(boolean on) {
        uiHandler.post(() -> {
            if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        });
    }

    /** The game goes fullscreen or back; RimDroid keeps the system bars hidden anyway. */
    public void setBarsHidden(boolean hidden) {}

    private boolean framesOn;
    private final Choreographer.FrameCallback frameCallback = new Choreographer.FrameCallback() {
        @Override public void doFrame(long frameTimeNanos) {
            if (!framesOn) return;
            if (engineReady) nativeFrame(frameTimeNanos);
            Choreographer.getInstance().postFrameCallback(this);
        }
    };

    /** The engine wants a tick each display frame (vsync), or no longer. */
    public void setFrameCallbacks(boolean on) {
        uiHandler.post(() -> {
            if (on == framesOn) return;
            framesOn = on;
            if (on) Choreographer.getInstance().postFrameCallback(frameCallback);
            else Choreographer.getInstance().removeFrameCallback(frameCallback);
        });
    }

    // Text input: the engine's own IME protocol. RimDroid keeps its own keyboard for now
    // (ClrInput.KeyboardCatcher), so these only report.
    public void startTextInput(int inputType, int imeOptions) {}
    public void stopTextInput() {}
    public void showSoftKeyboard() {}
    public void textInputChanged(boolean restart) {}
    public void cursorAnchorChanged() {}

    /** RimDroid pins landscape (the manifest); the game's wish is not followed. */
    public void setScreenOrientation(int orientation) {}
}
