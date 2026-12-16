package com.rimdroid.input;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.rimdroid.GameActivity;
import com.rimdroid.LauncherPreferences;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Container overlay holding modular {@link ControlElement}s. In PLAY mode it routes
 * multi-touch to the elements and injects SDL events at the shared cursor; in EDIT mode
 * (used by ControlsEditorActivity) it lets you tap-select and drag elements. The layout
 * is JSON-serialized (Gson) to prefs, with a bundled default in assets.
 */
public class InputControlsView extends View {

    private static final String TAG = "RimDroid/Controls";
    public static final String DEFAULT_ASSET = "default_controls.json";

    private final List<ControlElement> elements = new ArrayList<>();
    private final float density;
    private float renderScale = 0.72f;

    // shared cursor (screen px); injected as (cur - gameOffset) * renderScale
    private float curX = -1, curY = -1;
    // Letterbox game rect (screen px): the game occupies a centered sub-rect, so cursor/tap →
    // game coords subtract this offset + scale. gameW<=0 = full-screen fallback (e.g. the editor).
    private int gameLeft = 0, gameTop = 0, gameW = 0, gameH = 0;

    // edit mode
    private boolean editMode = false;
    private ControlElement selected;
    private ControlElement dragging;
    private float lastTouchX, lastTouchY;
    private float editDownX, editDownY;
    private boolean editMoved;
    // Editor touches, as in Zomdroid: a tap on an element (any length) opens its settings panel; a
    // finger that moves past the system touch slop drags it instead. Inside the slop the element
    // stays put, so a tap never nudges it.
    private EditorListener editorListener;
    // Editor grid snapping: while on, a dragged element's CENTER lands on the nearest grid node, so
    // same-size buttons line up. The step is in dp, so the grid is the same physical size on every
    // screen. The element follows the finger smoothly and snaps only when the finger lifts —
    // snapping on every move made it jump from node to node (same fix as ValDroid). Two steps to
    // choose from in the editor: a fine one for exact placement and the original coarse one.
    public static final float GRID_STEP_FINE_DP = 12f;
    public static final float GRID_STEP_COARSE_DP = 24f;
    private float gridStepDp = GRID_STEP_COARSE_DP;
    private boolean snapToGrid = false;
    private final Paint gridPaint = new Paint();

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Paint curFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint curStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Gson GSON = new Gson();

    public interface EditorListener {
        /** el == null means selection cleared (tapped empty space). */
        void onElementSelected(ControlElement el);
    }

    /** null instanceName → use the global controls layout (smoke test / no instance). */
    private String instanceName;

    /** When true, all controls except the TOGGLE_CONTROLS button(s) are hidden + untouchable. */
    private boolean controlsHidden = false;
    /** Light haptic tick on button press, when the user enabled it (per-instance, default off). */
    private boolean hapticEnabled = false;

    public InputControlsView(Context c, float renderScale) {
        this(c, renderScale, null);
    }

    public InputControlsView(Context c, float renderScale, String instanceName) {
        super(c);
        this.instanceName = instanceName;
        this.renderScale = renderScale;
        this.density = getResources().getDisplayMetrics().density;
        curFill.setStyle(Paint.Style.FILL); curFill.setColor(0xFFFFFFFF); curFill.setAlpha(150);
        curStroke.setStyle(Paint.Style.STROKE); curStroke.setStrokeWidth(1.5f * density); curStroke.setColor(0xC0000000);
        setFocusable(false);
        loadFromPrefsOrDefault();
        // Haptic preference: per-instance with a global fallback (matches drag-pan etc.).
        if (instanceName != null) {
            hapticEnabled = new com.rimdroid.InstanceSettings(instanceName).isHapticFeedback();
        } else {
            LauncherPreferences lp = LauncherPreferences.getSingleton();
            hapticEnabled = lp != null && lp.isHapticFeedback();
        }
    }

    /** Light haptic tick on a control press, only when the user enabled it (default off).
     *  Uses the Vibrator service directly rather than View.performHapticFeedback, because the latter
     *  is silently ignored when the system-wide "touch vibration" setting is OFF (common default on
     *  tablets, e.g. Legion Y700) and modern Android offers no flag to override that global setting.
     *  A direct one-shot vibration fires regardless (needs the VIBRATE permission). */
    public void maybeHaptic() {
        if (!hapticEnabled) return;
        try {
            android.os.Vibrator vib;
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                android.os.VibratorManager vm =
                        (android.os.VibratorManager) getContext().getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                vib = (vm != null) ? vm.getDefaultVibrator() : null;
            } else {
                vib = (android.os.Vibrator) getContext().getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (vib == null || !vib.hasVibrator()) {
                // No motor (or none exposed) — fall back to the view-level feedback, best effort.
                performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY,
                        android.view.HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
                return;
            }
            // Short, light tick. EFFECT_TICK is the subtlest predefined effect (API 29+).
            vib.vibrate(android.os.VibrationEffect.createPredefined(android.os.VibrationEffect.EFFECT_TICK));
        } catch (Throwable t) {
            // Never let a haptic glitch crash input handling.
            try {
                performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY,
                        android.view.HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
            } catch (Throwable ignored) { }
        }
    }

    /** Flip the hide-all-controls state (bound to the default "V" button). */
    public void toggleControlsHidden() {
        controlsHidden = !controlsHidden;
        resetAll();          // release any held inputs from buttons we're about to hide
        invalidate();
    }

    /** Set the hide-all-controls state directly (used to auto-hide when a physical gamepad
     *  connects, and restore when it disconnects). No-op if already in that state. */
    public void setControlsHidden(boolean hidden) {
        if (controlsHidden == hidden) return;
        controlsHidden = hidden;
        resetAll();
        invalidate();
    }

    /** The TOGGLE_CONTROLS button stays visible/touchable even while everything else is hidden. */
    private boolean isControlsToggle(ControlElement el) {
        return el instanceof ButtonElement && ((ButtonElement) el).getBinding() == Binding.TOGGLE_CONTROLS;
    }

    public float density() { return density; }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        if (curX < 0) { curX = w / 2f; curY = h / 2f; }
    }

    // ====================== injection (called by elements) =====================

    /** Called by GameActivity with the letterbox game rect (screen px). */
    /** Game pixels per view pixel (the game may render smaller than the screen and be scaled up). */
    public void setRenderScale(float scale) {
        if (scale > 0f) renderScale = scale;
    }

    public void setGameRect(int left, int top, int w, int h) {
        gameLeft = left; gameTop = top; gameW = w; gameH = h;
        if (curX < 0 && w > 0) { curX = left + w / 2f; curY = top + h / 2f; }   // start cursor centred in the game
    }

    private int gx() {
        if (gameW <= 0) return (int) (curX * renderScale);      // full-screen fallback
        int max = Math.max(1, Math.round(gameW * renderScale)) - 1;
        int v = Math.round((curX - gameLeft) * renderScale);
        return v < 0 ? 0 : (v > max ? max : v);
    }
    private int gy() {
        if (gameH <= 0) return (int) (curY * renderScale);
        int max = Math.max(1, Math.round(gameH * renderScale)) - 1;
        int v = Math.round((curY - gameTop) * renderScale);
        return v < 0 ? 0 : (v > max ? max : v);
    }

    // The overlay cursor is for the stick and the touches; a physical mouse on the native engine has the
    // game's own cursor under it, and two cursors at once confuse (tester, 2026-10-12).
    private boolean cursorVisible = true;

    public void setCursorVisible(boolean visible) {
        if (cursorVisible == visible) return;
        cursorVisible = visible;
        invalidate();
    }

    public void moveCursorBy(float dx, float dy) {
        setCursorVisible(true);   // the stick is in use
        // Keep the cursor inside the game rect (so it aligns 1:1 with the on-screen game cursor
        // and never strays into the black letterbox bars). Fall back to the full view if unset.
        float minX = gameW > 0 ? gameLeft : 0;
        float maxX = gameW > 0 ? gameLeft + gameW - 1 : getWidth()  - 1;
        float minY = gameH > 0 ? gameTop  : 0;
        float maxY = gameH > 0 ? gameTop  + gameH - 1 : getHeight() - 1;
        curX = Math.max(minX, Math.min(maxX, curX + dx));
        curY = Math.max(minY, Math.min(maxY, curY + dy));
        InputSink.touch(gx(), gy());
        invalidate();   // repaint the overlay cursor (the gamepad path has no touch to trigger it)
    }

    /** Set the cursor to an ABSOLUTE view position (physical mouse). Same clamp/inject as moveCursorBy. */
    public void moveCursorTo(float x, float y) {
        float minX = gameW > 0 ? gameLeft : 0;
        float maxX = gameW > 0 ? gameLeft + gameW - 1 : getWidth()  - 1;
        float minY = gameH > 0 ? gameTop  : 0;
        float maxY = gameH > 0 ? gameTop  + gameH - 1 : getHeight() - 1;
        curX = Math.max(minX, Math.min(maxX, x));
        curY = Math.max(minY, Math.min(maxY, y));
        InputSink.touch(gx(), gy());
        invalidate();
    }

    /**
     * Put the cursor where the GAME moved its pointer (glfwSetCursorPos, in game pixels): the inverse of
     * gx()/gy(). Nothing is injected, the game already has that position; the stick goes on from here.
     */
    public void setCursorFromGame(float gameX, float gameY) {
        float minX = gameW > 0 ? gameLeft : 0;
        float maxX = gameW > 0 ? gameLeft + gameW - 1 : getWidth()  - 1;
        float minY = gameH > 0 ? gameTop  : 0;
        float maxY = gameH > 0 ? gameTop  + gameH - 1 : getHeight() - 1;
        curX = Math.max(minX, Math.min(maxX, minX + gameX / renderScale));
        curY = Math.max(minY, Math.min(maxY, minY + gameY / renderScale));
        invalidate();
    }

    /** Inject a binding press/release. Mouse buttons act at the cursor. */
    public void inject(Binding b, boolean pressed) {
        if (b == null) return;
        // Special UI actions are handled here, not sent to the game; act once, on press.
        if (b.kind == Binding.Kind.SPECIAL) {
            if (b == Binding.TOGGLE_CONTROLS) {
                // A tap hides/shows the controls (on release now); held EDIT_HOLD_MS it starts
                // moving them right in the game (see startInGameEdit).
                if (pressed) { toggleArmed = true; toggleHoldFired = false; ui.postDelayed(toggleHold, EDIT_HOLD_MS); }
                else {
                    ui.removeCallbacks(toggleHold);
                    // Disarm before toggling: toggleControlsHidden() -> resetAll() releases this same
                    // button again, and that nested release must not toggle a second time (it used to
                    // recurse until StackOverflowError on every short tap).
                    boolean tap = toggleArmed && !toggleHoldFired;
                    toggleArmed = false;
                    if (tap) toggleControlsHidden();
                }
            } else if (pressed && b == Binding.TOGGLE_KEYBOARD) {
                if (getContext() instanceof GameActivity) ((GameActivity) getContext()).toggleSoftKeyboard();
                else InputSink.toggleKeyboard();   // the native engine's overlay
            }
            return;
        }
        switch (b.kind) {
            case MOUSE:  InputSink.button(b.code, pressed, gx(), gy()); break;
            case SCROLL: if (pressed) InputSink.scroll(gx(), gy(), b.code); break;
            case KEY:
                InputSink.key(b.code, b.keycode, pressed);
                if (pressed && b.text != null) InputSink.text(b.text);
                break;
            case NONE: default: break;
        }
    }

    /** Toggle a tap-replace mouse button on/off (mutually exclusive across mouse buttons). */
    public void toggleTapMouseButton(ButtonElement target) {
        boolean next = !target.isToggledOn();
        for (ControlElement el : elements) {
            if (el instanceof ButtonElement) {
                ButtonElement b = (ButtonElement) el;
                if (b.isTapReplace() && b.getBinding().kind == Binding.Kind.MOUSE) {
                    b.setToggledOn(false);
                }
            }
        }
        target.setToggledOn(next);
        invalidate();
    }

    /** Active tap-replace mouse button code (1/2/3), or 0 if none. */
    public int getActiveTapReplaceButton() {
        for (ControlElement el : elements) {
            if (el instanceof ButtonElement) {
                ButtonElement b = (ButtonElement) el;
                if (b.isMouseReplaceActive()) {
                    return b.getBinding().code;
                }
            }
        }
        return 0;
    }

    /** Mouse button code to inject for a bare tap (1 = left by default). */
    public int getTapMouseButton() {
        int code = getActiveTapReplaceButton();
        return code != 0 ? code : 1;
    }

    /** True for touchscreen finger or stylus events (excludes physical mouse and trackpad). */
    public static boolean isTouchOrStylus(MotionEvent e) {
        if (e == null) return false;
        int tool = e.getPointerCount() > 0 ? e.getToolType(0) : MotionEvent.TOOL_TYPE_UNKNOWN;
        if (tool == MotionEvent.TOOL_TYPE_MOUSE) return false;
        return tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER
                || e.isFromSource(android.view.InputDevice.SOURCE_STYLUS)
                || e.isFromSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
    }

    /** Extracts active stylus side-button and eraser bits from a MotionEvent. */
    public static int extractStylusMask(MotionEvent e) {
        if (e == null) return 0;
        int tool = e.getPointerCount() > 0 ? e.getToolType(0) : MotionEvent.TOOL_TYPE_UNKNOWN;
        boolean isStylus = (tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER
                || (e.getSource() & android.view.InputDevice.SOURCE_STYLUS) == android.view.InputDevice.SOURCE_STYLUS);
        int mask = e.getButtonState() & (MotionEvent.BUTTON_STYLUS_PRIMARY | MotionEvent.BUTTON_STYLUS_SECONDARY
                | (isStylus ? (MotionEvent.BUTTON_SECONDARY | MotionEvent.BUTTON_TERTIARY) : 0));
        if (e.getActionMasked() == MotionEvent.ACTION_BUTTON_PRESS) {
            int ab = e.getActionButton();
            if (ab == MotionEvent.BUTTON_STYLUS_PRIMARY || ab == MotionEvent.BUTTON_STYLUS_SECONDARY
                    || (isStylus && (ab == MotionEvent.BUTTON_SECONDARY || ab == MotionEvent.BUTTON_TERTIARY)))
                mask |= ab;
        }
        if (tool == MotionEvent.TOOL_TYPE_ERASER) mask |= ButtonElement.STYLUS_ERASER_MASK;
        return mask;
    }

    /** Routes stylus hover/touch button state changes to bound buttons. */
    public void onStylusMotion(MotionEvent e) {
        if (editMode || e == null) return;
        int tool = e.getPointerCount() > 0 ? e.getToolType(0) : MotionEvent.TOOL_TYPE_UNKNOWN;
        boolean isStylus = (tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER
                || (e.getSource() & android.view.InputDevice.SOURCE_STYLUS) == android.view.InputDevice.SOURCE_STYLUS);
        if (!isStylus && (e.getButtonState() & (MotionEvent.BUTTON_STYLUS_PRIMARY | MotionEvent.BUTTON_STYLUS_SECONDARY)) == 0)
            return;
        int act = e.getActionMasked();
        int mask = (act == MotionEvent.ACTION_HOVER_EXIT || act == MotionEvent.ACTION_CANCEL) ? 0 : extractStylusMask(e);
        if (act == MotionEvent.ACTION_BUTTON_RELEASE) mask &= ~e.getActionButton();
        for (ControlElement el : elements) {
            if (el instanceof ButtonElement) {
                ButtonElement b = (ButtonElement) el;
                int sc = b.getStylusCode();
                if (sc < 0) {
                    int bit = -sc;
                    b.onStylusButton((mask & bit) != 0);
                }
            }
        }
    }

    /** Routes stylus KeyEvent presses (e.g. Bluetooth pens) to bound buttons. */
    public boolean onStylusKey(android.view.KeyEvent e) {
        if (editMode || e == null) return false;
        int code = e.getKeyCode();
        if (code <= 0) return false;
        int act = e.getAction();
        if (act != android.view.KeyEvent.ACTION_DOWN && act != android.view.KeyEvent.ACTION_UP) return false;
        boolean handled = false;
        for (ControlElement el : elements) {
            if (el instanceof ButtonElement) {
                ButtonElement b = (ButtonElement) el;
                if (b.getStylusCode() == code) {
                    if (act == android.view.KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) b.onStylusButton(true);
                    else if (act == android.view.KeyEvent.ACTION_UP) b.onStylusButton(false);
                    handled = true;
                }
            }
        }
        return handled;
    }

    /** Quick press+release of a binding at the cursor (used by mouse-stick tap). */
    public void tapCursor(Binding b) {
        inject(b, true);
        ui.postDelayed(() -> inject(b, false), 50);
    }

    // ============================ touch routing ===============================

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (editMode) { handleEditTouch(e); return true; }

        int a = e.getActionMasked();
        boolean down = (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_POINTER_DOWN);
        // Start of a brand-new gesture (first finger, no other pointers down): no element can still
        // legitimately own a pointer, so clear any stale ownership before routing. Without this, a
        // leftover pointerId (e.g. an UP that never reached the element after a menu opened) makes the
        // element reject the fresh DOWN → the touch falls through to the map-pan gesture. That was the
        // "first, precise tap on the mouse-stick just pans the screen; the second tap works" bug.
        if (a == MotionEvent.ACTION_DOWN) {
            for (ControlElement el : elements) el.clearStalePointer();
        }
        boolean consumed = false;
        // Broadcast; on DOWN the first element to claim the pointer wins. A full-screen touchpad
        // claims everywhere, so on a DOWN it is offered the touch only after every other control.
        for (int pass = 0; pass < 2 && !(down && consumed); pass++) {
            for (ControlElement el : elements) {
                boolean wide = el instanceof TouchpadElement && ((TouchpadElement) el).catchesWholeScreen();
                if (down ? (wide != (pass == 1)) : pass == 1) continue;
                // While hidden, only the toggle button reacts — everything else is non-interactive
                // so taps pass through to the game (pan/zoom) instead of hitting invisible buttons.
                if (controlsHidden && !isControlsToggle(el)) continue;
                if (el.handleTouch(e)) { consumed = true; if (down) break; }
            }
        }
        return consumed; // false -> Activity gets it (pinch-zoom / direct tap)
    }

    /** Release any held inputs (call when leaving the game / pausing). */
    public void resetAll() { for (ControlElement el : elements) el.reset(); }

    // ============================== drawing ===================================

    @Override protected void onDraw(Canvas c) {
        if (editMode && snapToGrid) drawGrid(c);
        for (ControlElement el : elements) {
            // In play mode, when hidden, draw only the toggle button. The editor always shows all.
            if (!editMode && controlsHidden && !isControlsToggle(el)) continue;
            el.draw(c);
        }
        if (!editMode && curX >= 0 && cursorVisible) drawCursor(c);
        if (inGameEdit) drawEditBanner(c);
    }

    private void drawEditBanner(Canvas c) {
        String text = getContext().getString(com.rimdroid.R.string.controls_ingame_edit_hint);
        bannerPaint.setTextSize(14 * density);
        bannerPaint.setTextAlign(android.graphics.Paint.Align.CENTER);
        float w = bannerPaint.measureText(text) + 24 * density, h = 30 * density;
        float cx = getWidth() / 2f, top = 10 * density;
        bannerPaint.setColor(0xCC000000);
        c.drawRoundRect(cx - w / 2, top, cx + w / 2, top + h, 12 * density, 12 * density, bannerPaint);
        bannerPaint.setColor(0xFFFFD040);
        c.drawText(text, cx, top + h / 2 + 5 * density, bannerPaint);
    }

    private void drawGrid(Canvas c) {
        float step = gridStepDp * density;
        gridPaint.setColor(0x33FFFFFF);
        gridPaint.setStrokeWidth(1f);
        for (float x = step; x < getWidth(); x += step) c.drawLine(x, 0, x, getHeight(), gridPaint);
        for (float y = step; y < getHeight(); y += step) c.drawLine(0, y, getWidth(), y, gridPaint);
    }

    private void drawCursor(Canvas c) {
        float s = density, w = 17 * s / 1.5f, h = 25 * s / 1.5f;   // 1.5x smaller cursor
        Path p = new Path();
        p.moveTo(curX, curY);
        p.lineTo(curX + w, curY + h * 0.85f);
        p.lineTo(curX + w * 0.55f, curY + h - w * 0.28f);
        p.lineTo(curX + w * 0.15f, curY + h);
        p.close();
        c.drawPath(p, curStroke);
        c.drawPath(p, curFill);
    }

    // ============================== edit mode =================================

    /** Editor: set every element's opacity to the given alpha (0-255), then redraw.
     *  Used by the "Opacity → all" button so the whole layout can match one element. */
    public void applyAlphaToAll(int alpha) {
        for (ControlElement el : elements) el.setAlpha(alpha);
        invalidate();
    }

    // ---- in-game editing (from XDroid360's pad): hold V to move the controls over the game ----
    //
    // In the game, holding the hide/show button (TOGGLE_CONTROLS, "V") for EDIT_HOLD_MS switches the
    // controls into edit mode right there: every element gets an outline, a finger drags it, and the
    // game gets no touches meanwhile. Holding V again (or leaving the game) ends it and saves the
    // layout. Only moving here; size, opacity and actions stay in the launcher's editor.
    private static final long EDIT_HOLD_MS = 600;
    private boolean inGameEdit, toggleHoldFired, toggleArmed;
    private final Runnable toggleHold = () -> { toggleHoldFired = true; startInGameEdit(); };
    private final Runnable inGameEditHold = this::endInGameEdit;
    private final android.graphics.Paint bannerPaint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);

    public boolean isInGameEdit() { return inGameEdit; }

    private void startInGameEdit() {
        if (editMode) return;
        if (controlsHidden) { controlsHidden = false; }
        setEditMode(true, null);   // no listener: a tap opens no panel here
        inGameEdit = true;
        for (ControlElement el : elements) el.setHighlighted(true);
        maybeHaptic();
        invalidate();
    }

    /** Ends in-game editing and saves the layout; nothing if not editing. */
    public void endInGameEdit() {
        if (!inGameEdit) return;
        ui.removeCallbacks(inGameEditHold);
        inGameEdit = false;
        for (ControlElement el : elements) el.setHighlighted(false);
        setEditMode(false, null);
        saveToPrefs();
        maybeHaptic();
        invalidate();
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility != VISIBLE) endInGameEdit();   // leaving the game keeps what was moved
    }

    public void setEditMode(boolean edit, EditorListener listener) {
        this.editMode = edit;
        this.editorListener = listener;
        if (edit) resetAll();
        else { selected = null; dragging = null; }
        invalidate();
    }

    public boolean isEditMode() { return editMode; }

    /** Grid step in dp, or 0 for no grid (free placement). */
    public void setGrid(float stepDp) {
        snapToGrid = stepDp > 0f;
        if (snapToGrid) gridStepDp = stepDp;
        invalidate();
    }

    /** Finger lifted: land the dragged element's centre on the nearest grid node. Only after a real
     *  drag — a tap-and-hold that opens the settings panel must not nudge the element. */
    private void snapDraggedToGrid() {
        if (!snapToGrid || dragging == null || !editMoved) return;
        float step = gridStepDp * density;
        dragging.setCenterPx(Math.round(dragging.centerX() / step) * step,
                             Math.round(dragging.centerY() / step) * step);
        invalidate();
    }
    public ControlElement getSelected() { return selected; }
    public List<ControlElement> getElements() { return elements; }

    private void handleEditTouch(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                float x = e.getX(), y = e.getY();
                lastTouchX = x; lastTouchY = y;
                editDownX = x; editDownY = y;
                editMoved = false;
                ControlElement hit = pickAt(x, y);
                if (inGameEdit) {
                    // V is not moved here: held again, it ends the editing.
                    if (hit != null && isControlsToggle(hit)) { dragging = null; ui.postDelayed(inGameEditHold, EDIT_HOLD_MS); }
                    else dragging = hit;
                    break;
                }
                if (hit != null) {
                    selectQuiet(hit);   // highlight for dragging — do NOT open the panel yet
                    dragging = hit;
                } else {
                    select(null);       // tap on empty space clears selection + closes the panel
                    dragging = null;
                }
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                if (inGameEdit && dragging == null && Math.hypot(e.getX() - editDownX, e.getY() - editDownY)
                        > android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop())
                    ui.removeCallbacks(inGameEditHold);   // the finger slid off V: not a hold
                if (dragging != null) {
                    if (!editMoved) {
                        float slop = android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop();
                        if (Math.hypot(e.getX() - editDownX, e.getY() - editDownY) <= slop) break;
                        editMoved = true;   // from here it drags, the whole way from the touch-down
                    }
                    dragging.moveCenterPx(e.getX() - lastTouchX, e.getY() - lastTouchY);
                    lastTouchX = e.getX(); lastTouchY = e.getY();
                    invalidate();
                }
                break;
            }
            case MotionEvent.ACTION_UP:
                ui.removeCallbacks(inGameEditHold);
                // A tap that didn't drag opens the settings panel.
                if (dragging != null && !editMoved && selected != null && editorListener != null) {
                    editorListener.onElementSelected(selected);
                }
                snapDraggedToGrid();
                dragging = null;
                break;
            case MotionEvent.ACTION_CANCEL:
                ui.removeCallbacks(inGameEditHold);
                snapDraggedToGrid();
                dragging = null;
                break;
        }
    }

    /** Select + highlight an element WITHOUT opening the editor panel (used on touch-down so
     *  dragging doesn't pop the panel; the panel opens on a tap that didn't drag, see handleEditTouch). */
    private void selectQuiet(ControlElement el) {
        if (selected != null) selected.setHighlighted(false);
        selected = el;
        if (selected != null) selected.setHighlighted(true);
        invalidate();
    }

    private ControlElement pickAt(float x, float y) {
        for (int i = elements.size() - 1; i >= 0; i--) {
            if (elements.get(i).isPointOver(x, y)) return elements.get(i);
        }
        return null;
    }

    private void select(ControlElement el) {
        if (selected != null) selected.setHighlighted(false);
        selected = el;
        if (selected != null) selected.setHighlighted(true);
        if (editorListener != null) editorListener.onElementSelected(el);
        invalidate();
    }

    public void addElement(ControlElementDescription d) {
        ControlElement el = create(d);
        if (el == null) return;
        elements.add(el);
        select(el);
        invalidate();
    }

    public void removeSelected() {
        if (selected == null) return;
        selected.reset();
        elements.remove(selected);
        select(null);
        invalidate();
    }

    // ============================ persistence =================================

    private ControlElement create(ControlElementDescription d) {
        if (d == null || d.type == null) return null;
        switch (d.type) {
            case "BUTTON":      return new ButtonElement(this, d);
            case "MOUSE_STICK": return new MouseStickElement(this, d);
            case "WASD_STICK":  return new WasdStickElement(this, d);
            case "TOUCHPAD":    return new TouchpadElement(this, d);
            case "SCROLL_BAR":  return new ScrollBarElement(this, d);
            default: Log.w(TAG, "unknown element type: " + d.type); return null;
        }
    }

    private void applyDescriptions(List<ControlElementDescription> list) {
        for (ControlElement el : elements) el.reset();
        elements.clear();
        if (list != null) for (ControlElementDescription d : list) {
            ControlElement el = create(d);
            if (el != null) elements.add(el);
        }
        select(null);
        invalidate();
    }

    /** A saved layout (JSON array of descriptions), or null when it does not parse. */
    public static List<ControlElementDescription> parse(String json) {
        try {
            return GSON.fromJson(json, new TypeToken<ArrayList<ControlElementDescription>>(){}.getType());
        } catch (Exception ex) { Log.w(TAG, "parse layout failed: " + ex.getMessage()); return null; }
    }

    public void loadFromPrefsOrDefault() {
        String json = null;
        if (instanceName != null) {
            json = new com.rimdroid.InstanceSettings(instanceName).getControlsJson();
        } else {
            LauncherPreferences lp = LauncherPreferences.getSingleton();
            if (lp != null) json = lp.getControlsJson();
        }
        List<ControlElementDescription> list = (json != null) ? parse(json) : null;
        if (list == null || list.isEmpty()) list = readDefaultAsset();
        applyDescriptions(list);
    }

    public void loadDefault() {
        applyDescriptions(readDefaultAsset());
    }

    private List<ControlElementDescription> readDefaultAsset() {
        try (InputStream is = getContext().getAssets().open(DEFAULT_ASSET)) {
            byte[] buf = new byte[is.available()];
            int n = is.read(buf);
            String json = new String(buf, 0, Math.max(n, 0), StandardCharsets.UTF_8);
            List<ControlElementDescription> list = parse(json);
            if (list != null) return list;
        } catch (Exception ex) { Log.e(TAG, "default asset read failed: " + ex.getMessage()); }
        return new ArrayList<>();
    }

    public String toJson() {
        List<ControlElementDescription> list = new ArrayList<>();
        for (ControlElement el : elements) list.add(el.describe());
        return GSON.toJson(list);
    }

    public void saveToPrefs() {
        if (instanceName != null) {
            new com.rimdroid.InstanceSettings(instanceName).setControlsJson(toJson());
        } else {
            LauncherPreferences lp = LauncherPreferences.getSingleton();
            if (lp != null) lp.setControlsJson(toJson());
        }
    }
}
