package com.rimdroid.input;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;

import com.rimdroid.R;

/**
 * A tappable on-screen button bound to a single {@link Binding} (mouse button, scroll,
 * or key). Hold mode (default): injects press on touch-down, release on touch-up.
 * Toggle mode: first tap latches the binding pressed, second tap releases it.
 * Tap-replace mode (mouse): latches the button to replace screen taps and drags.
 * Mouse-button bindings act at the shared cursor (set by {@link MouseStickElement}).
 */
public class ButtonElement extends ControlElement {

    // SQUARE (players asked, 2026-10-02): the circle's footprint with the rectangle's rounded corners.
    public enum Shape { RECT, CIRCLE, SQUARE }

    private static final float RECT_W_DP = 120f, RECT_H_DP = 66f;
    private static final float CIRCLE_D_DP = 92f;   // also the side of SQUARE

    private Shape shape;
    private String text;
    private boolean isToggle;
    private boolean isTapReplace;
    private int stylusCode;
    private boolean stylusHeld = false;
    public static final int STYLUS_ERASER_MASK = 1 << 29;   // synthetic bit for TOOL_TYPE_ERASER
    private Binding binding;
    // Picture shown instead of the label (IconPacks); the label is the fallback when the file is gone.
    private String icon;
    private boolean iconNoTint;

    private int pointerId = -1;
    private boolean toggledOn = false;

    private final Paint fill   = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final RectF rect = new RectF();
    private final RectF iconRect = new RectF();
    // Tints a white-on-transparent icon like the label (made once, not per frame).
    private static final android.graphics.ColorFilter WHITE_TINT =
            new android.graphics.PorterDuffColorFilter(0xFFFFFFFF, android.graphics.PorterDuff.Mode.SRC_IN);

    public ButtonElement(InputControlsView view, ControlElementDescription d) {
        super(view, d);
        this.shape = parseShape(d.shape);
        this.text = d.text != null ? d.text : "";
        this.isToggle = d.isToggle;
        this.isTapReplace = d.isTapReplace;
        this.stylusCode = d.stylusCode;
        this.binding = (d.bindings != null && d.bindings.length > 0)
                ? Binding.fromName(d.bindings[0], Binding.MOUSE_LEFT) : Binding.MOUSE_LEFT;
        this.icon = d.icon;
        this.iconNoTint = d.iconNoTint;
        fill.setStyle(Paint.Style.FILL);
        stroke.setStyle(Paint.Style.STROKE);
        textPaint.setTextAlign(Paint.Align.CENTER);
    }

    /** Layout JSON value → shape; anything unknown (or missing) stays the rectangle it always was. */
    static Shape parseShape(String s) {
        if ("CIRCLE".equalsIgnoreCase(s)) return Shape.CIRCLE;
        if ("SQUARE".equalsIgnoreCase(s)) return Shape.SQUARE;
        return Shape.RECT;
    }

    private float halfW() { return dp((shape == Shape.RECT ? RECT_W_DP : CIRCLE_D_DP) / 2f) * scale; }
    private float halfH() { return dp((shape == Shape.RECT ? RECT_H_DP : CIRCLE_D_DP) / 2f) * scale; }

    // Touch-slop padding around the visible button: a finger landing just outside still counts as a
    // hit, so the overlay claims the touch (instead of it falling through to the map-pan gesture,
    // which made buttons feel hard to press). Affects hit-testing only, not drawing.
    private static final float TOUCH_SLOP_DP = 12f;

    @Override public boolean isPointOver(float x, float y) {
        float cx = centerX(), cy = centerY();
        float slop = dp(TOUCH_SLOP_DP);
        if (shape == Shape.CIRCLE) {
            float r = halfW() + slop; float dx = x - cx, dy = y - cy;
            return dx * dx + dy * dy <= r * r;
        }
        return Math.abs(x - cx) <= halfW() + slop && Math.abs(y - cy) <= halfH() + slop;
    }

    @Override public boolean handleTouch(MotionEvent e) {
        int action = e.getActionMasked();
        int idx = e.getActionIndex();
        int pid = e.getPointerId(idx);
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                if (pointerId < 0 && isPointOver(e.getX(idx), e.getY(idx))) {
                    pointerId = pid;
                    view.maybeHaptic();   // light tick on press, only if the user enabled haptics
                    if (isTapReplace && binding.kind == Binding.Kind.MOUSE) {
                        view.toggleTapMouseButton(this);
                    } else if (isToggle) {
                        toggledOn = !toggledOn;
                        view.inject(binding, toggledOn);
                    } else {
                        view.inject(binding, true);
                    }
                    view.invalidate();
                    return true;
                }
                return false;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_CANCEL: {
                boolean cancel = (action == MotionEvent.ACTION_CANCEL);
                if (cancel || pid == pointerId) {
                    if (!isToggle && !(isTapReplace && binding.kind == Binding.Kind.MOUSE)) view.inject(binding, false);
                    pointerId = -1;
                    view.invalidate();
                    return !cancel;
                }
                return false;
            }
        }
        return false;
    }

    @Override public void reset() {
        if (pointerId >= 0 && !isToggle && !(isTapReplace && binding.kind == Binding.Kind.MOUSE)) view.inject(binding, false);
        if (isToggle && toggledOn) { view.inject(binding, false); toggledOn = false; }
        if (isTapReplace && toggledOn) { toggledOn = false; }
        if (stylusHeld) {
            if (!isToggle && !(isTapReplace && binding.kind == Binding.Kind.MOUSE) && binding.kind != Binding.Kind.MOUSE)
                view.inject(binding, false);
            stylusHeld = false;
        }
        pointerId = -1;
    }

    /** Clear a stale HOLD press but keep an intentional toggle latch (it should survive across taps). */
    @Override public void clearStalePointer() {
        if (pointerId >= 0 && !isToggle && !(isTapReplace && binding.kind == Binding.Kind.MOUSE)) view.inject(binding, false);
        pointerId = -1;
    }

    @Override public void draw(Canvas c) {
        float cx = centerX(), cy = centerY(), hw = halfW(), hh = halfH();
        boolean active = (pointerId >= 0) || stylusHeld || ((isToggle || isTapReplace) && toggledOn);
        int baseA = alpha;
        fill.setColor(0x00FFFFFF | ((active ? Math.min(255, baseA + 60) : (int)(baseA * 0.35f)) << 24));
        stroke.setColor(0x00FFFFFF | (Math.min(255, baseA + 40) << 24));
        stroke.setStrokeWidth(dp(2));
        if (highlighted) { stroke.setColor(0xFF33C0FF); stroke.setStrokeWidth(dp(3)); }

        if (shape == Shape.CIRCLE) {
            c.drawCircle(cx, cy, hw, fill);
            c.drawCircle(cx, cy, hw, stroke);
        } else {
            rect.set(cx - hw, cy - hh, cx + hw, cy + hh);
            float r = dp(10) * scale;
            c.drawRoundRect(rect, r, r, fill);
            c.drawRoundRect(rect, r, r, stroke);
        }
        android.graphics.Bitmap iconBmp = IconPacks.loadButtonIcon(icon);
        if (iconBmp != null) {
            // Fit the picture into ~60 % of the button, keeping its proportions.
            float box = Math.min(hw, hh) * 1.2f;
            float bw = iconBmp.getWidth(), bh = iconBmp.getHeight();
            float k = box / Math.max(bw, bh);
            iconRect.set(cx - bw * k / 2f, cy - bh * k / 2f, cx + bw * k / 2f, cy + bh * k / 2f);
            int a = Math.min(255, baseA + 75);
            iconPaint.setAlpha(a);
            // A white picture tinted like the label; a colour pack keeps its own colours.
            iconPaint.setColorFilter(iconNoTint ? null : WHITE_TINT);
            c.drawBitmap(iconBmp, null, iconRect, iconPaint);
        } else if (!text.isEmpty()) {
            textPaint.setColor(0x00FFFFFF | (Math.min(255, baseA + 75) << 24));
            float ts = Math.min(hh, hw) * 0.7f;
            textPaint.setTextSize(ts);
            // Shrink to fit the button width so multi-char labels (e.g. "RBC") stay inside.
            float maxW = (shape == Shape.CIRCLE ? hw * 1.4f : hw * 1.7f);
            float tw = textPaint.measureText(text);
            if (tw > maxW && tw > 0) { ts *= maxW / tw; textPaint.setTextSize(ts); }
            float ty = cy - (textPaint.descent() + textPaint.ascent()) / 2f;
            c.drawText(text, cx, ty, textPaint);
        }
    }

    @Override public ControlElementDescription describe() {
        ControlElementDescription d = new ControlElementDescription();
        d.type = "BUTTON";
        d.shape = shape.name();
        d.text = text;
        d.isToggle = isToggle;
        d.isTapReplace = isTapReplace;
        d.stylusCode = stylusCode;
        d.bindings = new String[]{ binding.name() };
        d.icon = icon;
        d.iconNoTint = iconNoTint;
        return baseDescribe(d);
    }

    @Override public String editorLabel() { return "Button: " + (text.isEmpty() ? binding.label : text); }

    // --- editor setters ---
    public Binding getBinding() { return binding; }
    public void setBinding(Binding b) { reset(); this.binding = b; }
    public boolean isToggle() { return isToggle; }
    public boolean isToggledOn() { return toggledOn; }
    public void setToggledOn(boolean on) { this.toggledOn = on; }
    public void setToggle(boolean t) { reset(); this.isToggle = t; }
    public boolean isTapReplace() { return isTapReplace; }
    public void setTapReplace(boolean r) { reset(); this.isTapReplace = r; }
    public int getStylusCode() { return stylusCode; }
    public void setStylusCode(int code) { reset(); this.stylusCode = code; }

    /** True while this mouse button should replace screen taps and drags. */
    public boolean isMouseReplaceActive() {
        if (binding.kind != Binding.Kind.MOUSE) return false;
        if (stylusCode != 0 && (stylusHeld || ((isToggle || isTapReplace) && toggledOn))) return true;
        return isTapReplace && toggledOn;
    }

    /** Handles stylus button press/release across hold, toggle, and tap-replace modes. */
    public void onStylusButton(boolean down) {
        if (down == stylusHeld) return;
        stylusHeld = down;
        if (down) {
            view.maybeHaptic();
            if (isTapReplace && binding.kind == Binding.Kind.MOUSE) {
                view.toggleTapMouseButton(this);
            } else if (isToggle) {
                toggledOn = !toggledOn;
                if (binding.kind != Binding.Kind.MOUSE) view.inject(binding, toggledOn);
            } else {
                if (binding.kind != Binding.Kind.MOUSE) view.inject(binding, true);
            }
        } else {
            if (!isToggle && !(isTapReplace && binding.kind == Binding.Kind.MOUSE)) {
                if (binding.kind != Binding.Kind.MOUSE) view.inject(binding, false);
            }
        }
        view.invalidate();
    }

    /** Human-readable label for a recorded stylus mask (<0) or KeyEvent code (>0). */
    public static String stylusCodeLabel(Context ctx, int code) {
        if (code == 0) return ctx.getString(R.string.editor_stylus_none);
        if (code < 0) {
            int mask = -code;
            if (mask == MotionEvent.BUTTON_STYLUS_PRIMARY) return ctx.getString(R.string.editor_stylus_primary);
            if (mask == MotionEvent.BUTTON_STYLUS_SECONDARY) return ctx.getString(R.string.editor_stylus_secondary);
            if (mask == STYLUS_ERASER_MASK) return ctx.getString(R.string.editor_stylus_eraser);
            if (mask == MotionEvent.BUTTON_SECONDARY) return ctx.getString(R.string.editor_stylus_right);
            if (mask == MotionEvent.BUTTON_TERTIARY) return ctx.getString(R.string.editor_stylus_middle);
            return ctx.getString(R.string.editor_stylus_mask, Integer.toHexString(mask));
        }
        String s = android.view.KeyEvent.keyCodeToString(code);
        return s.startsWith("KEYCODE_") ? s.substring(8) : s;
    }
    public String getText() { return text; }
    public void setText(String t) { this.text = t != null ? t : ""; }
    public Shape getShape() { return shape; }
    public void setShape(Shape s) { this.shape = s; }
    /** The icon's file name in IconPacks.iconsDir(), or null when the button shows its label. */
    public String getIcon() { return icon; }
    public void setIcon(String fileName, boolean noTint) {
        this.icon = (fileName == null || fileName.isEmpty()) ? null : fileName;
        this.iconNoTint = this.icon != null && noTint;
    }
}
