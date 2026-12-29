package com.rimdroid.input;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;

/**
 * A touchpad, as on a laptop (from Zomdroid / DwarfDroid, 2026-12-01): a finger dragged across the
 * rectangle moves the shared cursor by its own movement (times the sensitivity), and a tap that
 * did not move clicks the left button at the cursor (unless turned off). Bigger than the mouse-stick, and the cursor
 * does not move by itself while the finger rests. No label on it: a plain pad, as on a laptop.
 */
public class TouchpadElement extends ControlElement {

    private static final float BASE_W_DP = 190f, BASE_H_DP = 125f;   // at scale 1
    private static final float CORNER_DP = 16f;
    private static final float MIN_SENS = 0.25f, MAX_SENS = 8.0f;

    private float sensitivity;
    private boolean noOutline, fullScreen, tapDisabled;
    private int pointerId = -1;
    private float lastX, lastY, downX, downY;
    private boolean moved;

    private final RectF rect = new RectF();
    private final Paint fill   = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);

    public TouchpadElement(InputControlsView view, ControlElementDescription d) {
        super(view, d);
        sensitivity = clamp(d.sensitivity, MIN_SENS, MAX_SENS);
        noOutline = d.noOutline;
        fullScreen = d.fullScreen;
        tapDisabled = d.tapDisabled;
        fill.setStyle(Paint.Style.FILL);
        stroke.setStyle(Paint.Style.STROKE);
    }

    private void updateRect() {
        float hw = dp(BASE_W_DP) * scale / 2f, hh = dp(BASE_H_DP) * scale / 2f;
        rect.set(centerX() - hw, centerY() - hh, centerX() + hw, centerY() + hh);
    }

    @Override public boolean isPointOver(float x, float y) {
        if (catchesWholeScreen()) return true;
        updateRect();
        return rect.contains(x, y);
    }

    /** Full screen and in the game: InputControlsView offers it a touch only after every other control. */
    public boolean catchesWholeScreen() { return fullScreen && !view.isEditMode(); }

    @Override public boolean handleTouch(MotionEvent e) {
        int action = e.getActionMasked();
        int idx = e.getActionIndex();
        int pid = e.getPointerId(idx);
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                // As the mouse-stick: a stale pointer (its UP swallowed by a menu) is re-claimed.
                if (isPointOver(e.getX(idx), e.getY(idx))
                        && (pointerId < 0 || e.findPointerIndex(pointerId) < 0)) {
                    pointerId = pid;
                    lastX = downX = e.getX(idx); lastY = downY = e.getY(idx);
                    moved = false;
                    view.invalidate();
                    return true;
                }
                return false;
            case MotionEvent.ACTION_MOVE: {
                if (pointerId < 0) return false;
                int i = e.findPointerIndex(pointerId);
                if (i < 0) return true;
                float x = e.getX(i), y = e.getY(i);
                float dx = (x - lastX) * sensitivity, dy = (y - lastY) * sensitivity;
                lastX = x; lastY = y;
                if (dx != 0f || dy != 0f) view.moveCursorBy(dx, dy);
                // A tap is a finger that did not move, however long it stayed (the system touch slop).
                if (!moved && Math.hypot(x - downX, y - downY)
                        > android.view.ViewConfiguration.get(view.getContext()).getScaledTouchSlop()) moved = true;
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_CANCEL: {
                boolean cancel = action == MotionEvent.ACTION_CANCEL;
                if (cancel || pid == pointerId) {
                    if (!cancel && !moved && !tapDisabled) view.tapCursor(Binding.MOUSE_LEFT);
                    pointerId = -1;
                    view.invalidate();
                    return !cancel;
                }
                return false;
            }
        }
        return false;
    }

    @Override public void reset() { pointerId = -1; }

    @Override public void draw(Canvas c) {
        if (catchesWholeScreen()) return;   // the whole screen is the pad: nothing to draw over the game
        updateRect();
        float r = dp(CORNER_DP) * scale;
        fill.setColor(0x00FFFFFF | ((int) (alpha * (pointerId >= 0 ? 0.45f : 0.25f)) << 24));
        stroke.setColor(0x00FFFFFF | (Math.min(255, alpha + 30) << 24));
        stroke.setStrokeWidth(dp(2));
        if (highlighted) { stroke.setColor(0xFF33C0FF); stroke.setStrokeWidth(dp(3)); }
        c.drawRoundRect(rect, r, r, fill);
        if (!noOutline || highlighted) c.drawRoundRect(rect, r, r, stroke);
    }

    @Override public ControlElementDescription describe() {
        ControlElementDescription d = new ControlElementDescription();
        d.type = "TOUCHPAD";
        d.sensitivity = sensitivity;
        d.noOutline = noOutline;
        d.fullScreen = fullScreen;
        d.tapDisabled = tapDisabled;
        d.bindings = new String[0];
        return baseDescribe(d);
    }

    @Override public String editorLabel() { return "Touchpad (cursor)"; }

    public boolean isNoOutline() { return noOutline; }
    public void setNoOutline(boolean v) { noOutline = v; view.invalidate(); }
    public boolean isFullScreen() { return fullScreen; }
    public void setFullScreen(boolean v) { fullScreen = v; }
    public boolean isTapDisabled() { return tapDisabled; }
    public void setTapDisabled(boolean v) { tapDisabled = v; }

    public float getSensitivity() { return sensitivity; }
    public void setSensitivity(float s) { sensitivity = clamp(s, MIN_SENS, MAX_SENS); }
}
