package com.rimdroid;

import android.content.Context;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;

import com.rimdroid.input.InputControlsView;
import com.rimdroid.input.InputSink;

/**
 * Input for RimWorld 1.7 (ClrActivity): the on-screen controls of the other engines, the soft
 * keyboard and a physical keyboard, delivered to the game through our GLFW (glfw_android.c).
 *
 * The controls speak SDL (scancodes in their bindings, buttons 1 left / 2 middle / 3 right); GLFW has
 * its own key codes, so both are translated here. Typed text goes in as Unicode characters — the
 * game's ImGui takes any script, so unlike 1.6 Cyrillic and the rest work too.
 */
final class ClrInput implements InputSink.Backend {
    final InputControlsView controls;
    private final KeyboardCatcher keyboard;
    private Runnable onUserDismissed;
    private Runnable onHiddenRestoreFocus;

    ClrInput(Context context, FrameLayout root, String instanceName) {
        InputSink.setBackend(this);
        controls = new InputControlsView(context, 1f, instanceName);   // the game fills the screen
        root.addView(controls, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        keyboard = new KeyboardCatcher(context);
        root.addView(keyboard, new FrameLayout.LayoutParams(1, 1));   // 1 px, invisible
    }

    /** The game's window size in view pixels (the surface fills the screen). */
    void setSize(int w, int h) { controls.setGameRect(0, 0, w, h); }

    // ---- InputSink.Backend (from the on-screen controls; positions are view pixels) ----

    @Override public void touch(int x, int y) { ClrActivity.inTouch(2, x, y); }

    @Override public void button(int button, boolean down, int x, int y) {
        int b = button == 1 ? 0 : button == 3 ? 1 : button == 2 ? 2 : -1;
        if (b >= 0) ClrActivity.inMouse(b, down ? 1 : 0, x, y);
    }

    @Override public void scroll(int x, int y, int dy) {
        ClrActivity.inTouch(2, x, y);
        ClrActivity.inScroll(0, dy);
    }

    @Override public void key(int sdlScancode, int sdlKeycode, boolean down) {
        int k = fromSdl(sdlScancode);
        if (k > 0) ClrActivity.inKey(k, down ? 1 : 0, 0);
    }

    @Override public void text(String text) { typeText(text); }

    @Override public void toggleKeyboard() { keyboard.toggle(); }

    void setKeyboardCallbacks(Runnable onUserDismissed, Runnable onHiddenRestoreFocus) {
        this.onUserDismissed = onUserDismissed;
        this.onHiddenRestoreFocus = onHiddenRestoreFocus;
    }

    void showKeyboard(boolean multiline) { keyboard.show(multiline); }

    void restartKeyboard(boolean multiline) { keyboard.restart(multiline); }

    void hideKeyboard() { keyboard.hide(false); }

    boolean isKeyboardAccepting() { return keyboard.accepting; }

    void onImeVisibilityChanged(boolean visible) { keyboard.onImeVisibilityChanged(visible); }

    static void typeText(String text) {
        if (text == null) return;
        text.codePoints().forEach(cp -> { if (cp >= 0x20 && cp != 0x7f) ClrActivity.inChar(cp); });
    }

    static void tapKey(int glfwKey) {
        ClrActivity.inKey(glfwKey, 1, 0);
        ClrActivity.inKey(glfwKey, 0, 0);
    }

    // ---- a physical keyboard (ClrActivity.dispatchKeyEvent) and the soft keyboard's key events ----

    /** True if the event was a key the game takes. */
    static boolean onKeyEvent(KeyEvent e) {
        int k = fromAndroid(e.getKeyCode());
        if (k <= 0 || (e.getAction() != KeyEvent.ACTION_DOWN && e.getAction() != KeyEvent.ACTION_UP)) return false;
        if (ClrActivity.inAndroidKey(e)) return true;   // 1.7.5013+: the engine reads Android keys itself
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        if (!down || e.getRepeatCount() == 0) ClrActivity.inKey(k, down ? 1 : 0, 0);
        if (down) {
            int cp = e.getUnicodeChar(e.getMetaState());
            if (cp > 0 && (cp & KeyCharacterMapFlags.COMBINING) == 0) typeText(new String(Character.toChars(cp)));
        }
        return true;
    }

    private static final class KeyCharacterMapFlags {
        static final int COMBINING = android.view.KeyCharacterMap.COMBINING_ACCENT;
    }

    // GLFW key codes (glfw3.h)
    static final int SPACE = 32, ESCAPE = 256, ENTER = 257, TAB = 258, BACKSPACE = 259, INSERT = 260,
            DELETE = 261, RIGHT = 262, LEFT = 263, DOWN = 264, UP = 265, PAGE_UP = 266, PAGE_DOWN = 267,
            HOME = 268, END = 269, CAPS_LOCK = 280, F1 = 290, KP_0 = 320, LEFT_SHIFT = 340,
            LEFT_CONTROL = 341, LEFT_ALT = 342, LEFT_SUPER = 343, RIGHT_SHIFT = 344, RIGHT_CONTROL = 345,
            RIGHT_ALT = 346, RIGHT_SUPER = 347;

    /** SDL scancode (USB HID usage, the controls' Binding.code) → GLFW key; 0 if none. */
    static int fromSdl(int sc) {
        if (sc >= 4 && sc <= 29) return 'A' + (sc - 4);
        if (sc >= 30 && sc <= 38) return '1' + (sc - 30);
        if (sc >= 58 && sc <= 69) return F1 + (sc - 58);
        if (sc >= 89 && sc <= 97) return KP_0 + 1 + (sc - 89);
        switch (sc) {
            case 39: return '0';
            case 40: return ENTER;
            case 41: return ESCAPE;
            case 42: return BACKSPACE;
            case 43: return TAB;
            case 44: return SPACE;
            case 45: return '-';
            case 46: return '=';
            case 47: return '[';
            case 48: return ']';
            case 49: return '\\';
            case 51: return ';';
            case 52: return '\'';
            case 53: return '`';
            case 54: return ',';
            case 55: return '.';
            case 56: return '/';
            case 57: return CAPS_LOCK;
            case 73: return INSERT;
            case 74: return HOME;
            case 75: return PAGE_UP;
            case 76: return DELETE;
            case 77: return END;
            case 78: return PAGE_DOWN;
            case 79: return RIGHT;
            case 80: return LEFT;
            case 81: return DOWN;
            case 82: return UP;
            case 98: return KP_0;
            case 99: return KP_0 + 10;   // GLFW_KEY_KP_DECIMAL 330
            case 84: return KP_0 + 11;   // KP_DIVIDE 331
            case 85: return KP_0 + 12;   // KP_MULTIPLY 332
            case 86: return KP_0 + 13;   // KP_SUBTRACT 333
            case 87: return KP_0 + 14;   // KP_ADD 334
            case 88: return KP_0 + 15;   // KP_ENTER 335
            case 224: return LEFT_CONTROL;
            case 225: return LEFT_SHIFT;
            case 226: return LEFT_ALT;
            case 227: return LEFT_SUPER;
            case 228: return RIGHT_CONTROL;
            case 229: return RIGHT_SHIFT;
            case 230: return RIGHT_ALT;
            case 231: return RIGHT_SUPER;
            default: return 0;
        }
    }

    /** GLFW key → Android key code (the engine's own Android backend, 1.7.5013+); 0 if none. */
    static int glfwToAndroid(int g) {
        if (g >= 'A' && g <= 'Z') return KeyEvent.KEYCODE_A + (g - 'A');
        if (g >= '0' && g <= '9') return KeyEvent.KEYCODE_0 + (g - '0');
        if (g >= F1 && g < F1 + 12) return KeyEvent.KEYCODE_F1 + (g - F1);
        if (g >= KP_0 && g <= KP_0 + 9) return KeyEvent.KEYCODE_NUMPAD_0 + (g - KP_0);
        switch (g - KP_0) {
            case 10: return KeyEvent.KEYCODE_NUMPAD_DOT;
            case 11: return KeyEvent.KEYCODE_NUMPAD_DIVIDE;
            case 12: return KeyEvent.KEYCODE_NUMPAD_MULTIPLY;
            case 13: return KeyEvent.KEYCODE_NUMPAD_SUBTRACT;
            case 14: return KeyEvent.KEYCODE_NUMPAD_ADD;
            case 15: return KeyEvent.KEYCODE_NUMPAD_ENTER;
        }
        switch (g) {
            case SPACE: return KeyEvent.KEYCODE_SPACE;
            case ESCAPE: return KeyEvent.KEYCODE_ESCAPE;
            case ENTER: return KeyEvent.KEYCODE_ENTER;
            case TAB: return KeyEvent.KEYCODE_TAB;
            case BACKSPACE: return KeyEvent.KEYCODE_DEL;
            case DELETE: return KeyEvent.KEYCODE_FORWARD_DEL;
            case INSERT: return KeyEvent.KEYCODE_INSERT;
            case RIGHT: return KeyEvent.KEYCODE_DPAD_RIGHT;
            case LEFT: return KeyEvent.KEYCODE_DPAD_LEFT;
            case DOWN: return KeyEvent.KEYCODE_DPAD_DOWN;
            case UP: return KeyEvent.KEYCODE_DPAD_UP;
            case PAGE_UP: return KeyEvent.KEYCODE_PAGE_UP;
            case PAGE_DOWN: return KeyEvent.KEYCODE_PAGE_DOWN;
            case HOME: return KeyEvent.KEYCODE_MOVE_HOME;
            case END: return KeyEvent.KEYCODE_MOVE_END;
            case CAPS_LOCK: return KeyEvent.KEYCODE_CAPS_LOCK;
            case '-': return KeyEvent.KEYCODE_MINUS;
            case '=': return KeyEvent.KEYCODE_EQUALS;
            case '[': return KeyEvent.KEYCODE_LEFT_BRACKET;
            case ']': return KeyEvent.KEYCODE_RIGHT_BRACKET;
            case '\\': return KeyEvent.KEYCODE_BACKSLASH;
            case ';': return KeyEvent.KEYCODE_SEMICOLON;
            case '\'': return KeyEvent.KEYCODE_APOSTROPHE;
            case '`': return KeyEvent.KEYCODE_GRAVE;
            case ',': return KeyEvent.KEYCODE_COMMA;
            case '.': return KeyEvent.KEYCODE_PERIOD;
            case '/': return KeyEvent.KEYCODE_SLASH;
            case LEFT_SHIFT: return KeyEvent.KEYCODE_SHIFT_LEFT;
            case RIGHT_SHIFT: return KeyEvent.KEYCODE_SHIFT_RIGHT;
            case LEFT_CONTROL: return KeyEvent.KEYCODE_CTRL_LEFT;
            case RIGHT_CONTROL: return KeyEvent.KEYCODE_CTRL_RIGHT;
            case LEFT_ALT: return KeyEvent.KEYCODE_ALT_LEFT;
            case RIGHT_ALT: return KeyEvent.KEYCODE_ALT_RIGHT;
            case LEFT_SUPER: return KeyEvent.KEYCODE_META_LEFT;
            case RIGHT_SUPER: return KeyEvent.KEYCODE_META_RIGHT;
            default: return 0;
        }
    }

    /** The KeyEvent.META_* bits a modifier key sets while held; 0 for other keys. */
    static int metaOf(int androidKey) {
        switch (androidKey) {
            case KeyEvent.KEYCODE_SHIFT_LEFT: return KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
            case KeyEvent.KEYCODE_SHIFT_RIGHT: return KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_RIGHT_ON;
            case KeyEvent.KEYCODE_CTRL_LEFT: return KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON;
            case KeyEvent.KEYCODE_CTRL_RIGHT: return KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_RIGHT_ON;
            case KeyEvent.KEYCODE_ALT_LEFT: return KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
            case KeyEvent.KEYCODE_ALT_RIGHT: return KeyEvent.META_ALT_ON | KeyEvent.META_ALT_RIGHT_ON;
            case KeyEvent.KEYCODE_META_LEFT: return KeyEvent.META_META_ON | KeyEvent.META_META_LEFT_ON;
            case KeyEvent.KEYCODE_META_RIGHT: return KeyEvent.META_META_ON | KeyEvent.META_META_RIGHT_ON;
            default: return 0;
        }
    }

    /** Android key code → GLFW key; 0 if none. */
    static int fromAndroid(int kc) {
        if (kc >= KeyEvent.KEYCODE_A && kc <= KeyEvent.KEYCODE_Z) return 'A' + (kc - KeyEvent.KEYCODE_A);
        if (kc >= KeyEvent.KEYCODE_0 && kc <= KeyEvent.KEYCODE_9) return '0' + (kc - KeyEvent.KEYCODE_0);
        if (kc >= KeyEvent.KEYCODE_F1 && kc <= KeyEvent.KEYCODE_F12) return F1 + (kc - KeyEvent.KEYCODE_F1);
        if (kc >= KeyEvent.KEYCODE_NUMPAD_0 && kc <= KeyEvent.KEYCODE_NUMPAD_9) return KP_0 + (kc - KeyEvent.KEYCODE_NUMPAD_0);
        switch (kc) {
            case KeyEvent.KEYCODE_SPACE: return SPACE;
            case KeyEvent.KEYCODE_ESCAPE: return ESCAPE;
            case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_NUMPAD_ENTER: return ENTER;
            case KeyEvent.KEYCODE_TAB: return TAB;
            case KeyEvent.KEYCODE_DEL: return BACKSPACE;
            case KeyEvent.KEYCODE_FORWARD_DEL: return DELETE;
            case KeyEvent.KEYCODE_INSERT: return INSERT;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return RIGHT;
            case KeyEvent.KEYCODE_DPAD_LEFT: return LEFT;
            case KeyEvent.KEYCODE_DPAD_DOWN: return DOWN;
            case KeyEvent.KEYCODE_DPAD_UP: return UP;
            case KeyEvent.KEYCODE_PAGE_UP: return PAGE_UP;
            case KeyEvent.KEYCODE_PAGE_DOWN: return PAGE_DOWN;
            case KeyEvent.KEYCODE_MOVE_HOME: return HOME;
            case KeyEvent.KEYCODE_MOVE_END: return END;
            case KeyEvent.KEYCODE_CAPS_LOCK: return CAPS_LOCK;
            case KeyEvent.KEYCODE_MINUS: return '-';
            case KeyEvent.KEYCODE_EQUALS: return '=';
            case KeyEvent.KEYCODE_LEFT_BRACKET: return '[';
            case KeyEvent.KEYCODE_RIGHT_BRACKET: return ']';
            case KeyEvent.KEYCODE_BACKSLASH: return '\\';
            case KeyEvent.KEYCODE_SEMICOLON: return ';';
            case KeyEvent.KEYCODE_APOSTROPHE: return '\'';
            case KeyEvent.KEYCODE_GRAVE: return '`';
            case KeyEvent.KEYCODE_COMMA: return ',';
            case KeyEvent.KEYCODE_PERIOD: return '.';
            case KeyEvent.KEYCODE_SLASH: return '/';
            case KeyEvent.KEYCODE_SHIFT_LEFT: return LEFT_SHIFT;
            case KeyEvent.KEYCODE_SHIFT_RIGHT: return RIGHT_SHIFT;
            case KeyEvent.KEYCODE_CTRL_LEFT: return LEFT_CONTROL;
            case KeyEvent.KEYCODE_CTRL_RIGHT: return RIGHT_CONTROL;
            case KeyEvent.KEYCODE_ALT_LEFT: return LEFT_ALT;
            case KeyEvent.KEYCODE_ALT_RIGHT: return RIGHT_ALT;
            case KeyEvent.KEYCODE_META_LEFT: return LEFT_SUPER;
            case KeyEvent.KEYCODE_META_RIGHT: return RIGHT_SUPER;
            default: return 0;
        }
    }

    /**
     * The soft keyboard: an invisible 1-px view that takes its text. Words a keyboard composes
     * (Gboard and most others) are followed as they change: added characters are typed, removed ones
     * are Backspaces, so the game's text field always matches what the keyboard shows.
     */
    private final class KeyboardCatcher extends View {
        boolean accepting;
        private boolean multiline;
        private boolean imeVisible;
        private boolean programmaticHide;

        KeyboardCatcher(Context c) {
            super(c);
            setFocusable(true);
            setFocusableInTouchMode(true);
        }

        void show(boolean multi) {
            InputMethodManager imm = (InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm == null) return;
            programmaticHide = false;
            boolean multiChanged = multiline != multi;
            multiline = multi;
            if (!accepting || multiChanged) {
                accepting = true;
                requestFocus();
                imm.restartInput(this);
            } else {
                requestFocus();
            }
            imm.showSoftInput(this, InputMethodManager.SHOW_FORCED);
        }

        void restart(boolean multi) {
            if (!accepting) {
                show(multi);
                return;
            }
            InputMethodManager imm = (InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm == null) return;
            programmaticHide = false;
            multiline = multi;
            requestFocus();
            imm.restartInput(this);
            if (!imeVisible) imm.showSoftInput(this, InputMethodManager.SHOW_FORCED);
        }

        void hide(boolean byUser) {
            InputMethodManager imm = (InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
            boolean wasAccepting = accepting;
            programmaticHide = !byUser;
            accepting = false;
            if (imm != null) imm.hideSoftInputFromWindow(getWindowToken(), 0);
            clearFocus();
            if (onHiddenRestoreFocus != null) onHiddenRestoreFocus.run();
            if (byUser && (wasAccepting || imeVisible) && onUserDismissed != null) onUserDismissed.run();
        }

        void toggle() {
            if (imeVisible || accepting) hide(true);
            else show(false);
        }

        void onImeVisibilityChanged(boolean visible) {
            boolean was = imeVisible;
            imeVisible = visible;
            if (was && !visible) {
                boolean userClosed = !programmaticHide && accepting;
                programmaticHide = false;
                accepting = false;
                clearFocus();
                if (onHiddenRestoreFocus != null) onHiddenRestoreFocus.run();
                if (userClosed && onUserDismissed != null) onUserDismissed.run();
            } else if (visible) {
                programmaticHide = false;
            }
        }

        @Override public boolean onCheckIsTextEditor() { return accepting; }

        @Override public boolean onKeyDown(int keyCode, KeyEvent event) { return onKeyEvent(event) || super.onKeyDown(keyCode, event); }
        @Override public boolean onKeyUp(int keyCode, KeyEvent event) { return onKeyEvent(event) || super.onKeyUp(keyCode, event); }

        @Override public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
            if (!accepting) return null;
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT | (multiline ? InputType.TYPE_TEXT_FLAG_MULTI_LINE : 0);
            outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                    | (multiline ? EditorInfo.IME_ACTION_NONE : EditorInfo.IME_ACTION_DONE);
            return new BaseInputConnection(this, false) {
                private String composing = "";

                private void backspace(int n) { for (int i = 0; i < n; i++) tapKey(BACKSPACE); }

                /** The keyboard's current word replaces what it composed before: the common prefix stays. */
                private void edit(String text) {
                    int keep = 0;
                    while (keep < composing.length() && keep < text.length() && composing.charAt(keep) == text.charAt(keep)) keep++;
                    backspace(composing.codePointCount(keep, composing.length()));
                    typeText(text.substring(keep));
                }

                @Override public boolean setComposingText(CharSequence text, int newCursorPosition) {
                    String s = text == null ? "" : text.toString();
                    edit(s);
                    composing = s;
                    return true;
                }

                @Override public boolean commitText(CharSequence text, int newCursorPosition) {
                    String s = text == null ? "" : text.toString();
                    if (s.equals("\n")) { edit(""); composing = ""; tapKey(ENTER); return true; }
                    edit(s);
                    composing = "";
                    return true;
                }

                @Override public boolean finishComposingText() { composing = ""; return true; }

                // The dummy editor holds no text, so a delete would remove nothing: send Backspace.
                @Override public boolean deleteSurroundingText(int before, int after) {
                    backspace(before);
                    return true;
                }

                @Override public boolean performEditorAction(int action) {
                    tapKey(ENTER);
                    return true;
                }

                @Override public boolean sendKeyEvent(KeyEvent event) { return onKeyEvent(event); }
            };
        }
    }
}
