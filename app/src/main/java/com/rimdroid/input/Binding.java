package com.rimdroid.input;

/**
 * A single bindable action that a control element can inject into the game via
 * RimDroid's SDL event injection (see GameActivity.native*). This is the RimDroid
 * equivalent of Zomdroid's GLFWBinding, but targets our SDL layer and is MNK-only
 * (mouse + keyboard); there is no gamepad/joystick injection.
 *
 * Each entry carries everything the InputControlsView needs to inject it:
 *   - MOUSE  : code = SDL button number (1=left, 2=middle, 3=right), injected at the cursor.
 *   - SCROLL : code = wheel delta (+1 = zoom in, -1 = zoom out), injected at the cursor on press.
 *   - KEY    : code = SDL scancode, keycode = SDL keysym; text != null for printable keys
 *              (injected as SDL_TEXTINPUT so RimWorld text fields receive the character).
 */
public enum Binding {
    NONE(Kind.NONE, 0, 0, null, "None"),

    // --- Special UI actions (handled by InputControlsView itself, NOT injected into the game) ---
    // Toggle the visibility of all on-screen controls (the bound button stays visible so you can
    // bring them back). Bind it to the default "V" button.
    TOGGLE_CONTROLS(Kind.SPECIAL, 0, 0, null, "Hide/show controls"),

    // Summon / dismiss the Android on-screen keyboard for typing into game text fields (rename a
    // colonist, name a save). Handled by GameActivity, not injected as a key.
    TOGGLE_KEYBOARD(Kind.SPECIAL, 0, 0, null, "Show/hide keyboard"),

    // --- Mouse buttons (injected at the on-screen cursor) ---
    MOUSE_LEFT(Kind.MOUSE, 1, 0, null, "Left click"),
    MOUSE_MIDDLE(Kind.MOUSE, 2, 0, null, "Middle click"),
    MOUSE_RIGHT(Kind.MOUSE, 3, 0, null, "Right click"),

    // --- Mouse wheel ---
    SCROLL_UP(Kind.SCROLL, 1, 0, null, "Zoom in"),
    SCROLL_DOWN(Kind.SCROLL, -1, 0, null, "Zoom out"),

    // --- Arrow keys (RimWorld camera) ---
    KEY_UP(Kind.KEY, 82, 0x40000052, null, "Arrow Up"),
    KEY_DOWN(Kind.KEY, 81, 0x40000051, null, "Arrow Down"),
    KEY_LEFT(Kind.KEY, 80, 0x40000050, null, "Arrow Left"),
    KEY_RIGHT(Kind.KEY, 79, 0x4000004F, null, "Arrow Right"),

    // --- Common control keys ---
    KEY_SPACE(Kind.KEY, 44, 32, " ", "Space"),
    KEY_ESCAPE(Kind.KEY, 41, 27, null, "Escape"),
    KEY_ENTER(Kind.KEY, 40, 13, null, "Enter"),
    KEY_TAB(Kind.KEY, 43, 9, null, "Tab"),
    KEY_BACKSPACE(Kind.KEY, 42, 8, null, "Backspace"),
    KEY_DELETE(Kind.KEY, 76, 127, null, "Delete"),

    // --- Function keys (scancode SDL_SCANCODE_F1..F12 = 58..69; keycode = scancode | 0x40000000) ---
    KEY_F1(Kind.KEY, 58, 0x4000003A, null, "F1"),
    KEY_F2(Kind.KEY, 59, 0x4000003B, null, "F2"),
    KEY_F3(Kind.KEY, 60, 0x4000003C, null, "F3"),
    KEY_F4(Kind.KEY, 61, 0x4000003D, null, "F4"),
    KEY_F5(Kind.KEY, 62, 0x4000003E, null, "F5"),
    KEY_F6(Kind.KEY, 63, 0x4000003F, null, "F6"),
    KEY_F7(Kind.KEY, 64, 0x40000040, null, "F7"),
    KEY_F8(Kind.KEY, 65, 0x40000041, null, "F8"),
    KEY_F9(Kind.KEY, 66, 0x40000042, null, "F9"),
    KEY_F10(Kind.KEY, 67, 0x40000043, null, "F10"),
    KEY_F11(Kind.KEY, 68, 0x40000044, null, "F11"),
    KEY_F12(Kind.KEY, 69, 0x40000045, null, "F12"),

    // --- Letters (scancode SDL_SCANCODE_A..Z = 4..29; keycode = lowercase ASCII) ---
    KEY_A(Kind.KEY, 4, 97, "a", "A"),
    KEY_B(Kind.KEY, 5, 98, "b", "B"),
    KEY_C(Kind.KEY, 6, 99, "c", "C"),
    KEY_D(Kind.KEY, 7, 100, "d", "D"),
    KEY_E(Kind.KEY, 8, 101, "e", "E"),
    KEY_F(Kind.KEY, 9, 102, "f", "F"),
    KEY_G(Kind.KEY, 10, 103, "g", "G"),
    KEY_H(Kind.KEY, 11, 104, "h", "H"),
    KEY_I(Kind.KEY, 12, 105, "i", "I"),
    KEY_J(Kind.KEY, 13, 106, "j", "J"),
    KEY_K(Kind.KEY, 14, 107, "k", "K"),
    KEY_L(Kind.KEY, 15, 108, "l", "L"),
    KEY_M(Kind.KEY, 16, 109, "m", "M"),
    KEY_N(Kind.KEY, 17, 110, "n", "N"),
    KEY_O(Kind.KEY, 18, 111, "o", "O"),
    KEY_P(Kind.KEY, 19, 112, "p", "P"),
    KEY_Q(Kind.KEY, 20, 113, "q", "Q"),
    KEY_R(Kind.KEY, 21, 114, "r", "R"),
    KEY_S(Kind.KEY, 22, 115, "s", "S"),
    KEY_T(Kind.KEY, 23, 116, "t", "T"),
    KEY_U(Kind.KEY, 24, 117, "u", "U"),
    KEY_V(Kind.KEY, 25, 118, "v", "V"),
    KEY_W(Kind.KEY, 26, 119, "w", "W"),
    KEY_X(Kind.KEY, 27, 120, "x", "X"),
    KEY_Y(Kind.KEY, 28, 121, "y", "Y"),
    KEY_Z(Kind.KEY, 29, 122, "z", "Z"),

    // --- Digits (scancode SDL_SCANCODE_1..9 = 30..38, 0 = 39; keycode = ASCII) ---
    KEY_1(Kind.KEY, 30, 49, "1", "1"),
    KEY_2(Kind.KEY, 31, 50, "2", "2"),
    KEY_3(Kind.KEY, 32, 51, "3", "3"),
    KEY_4(Kind.KEY, 33, 52, "4", "4"),
    KEY_5(Kind.KEY, 34, 53, "5", "5"),
    KEY_6(Kind.KEY, 35, 54, "6", "6"),
    KEY_7(Kind.KEY, 36, 55, "7", "7"),
    KEY_8(Kind.KEY, 37, 56, "8", "8"),
    KEY_9(Kind.KEY, 38, 57, "9", "9"),
    KEY_0(Kind.KEY, 39, 48, "0", "0"),

    // --- Punctuation: RimWorld colonist cycling (, = previous, . = next) ---
    // SDL_SCANCODE_COMMA=54, PERIOD=55; keysym = ASCII.
    KEY_COMMA(Kind.KEY, 54, 44, ",", "Comma (prev colonist)"),
    KEY_PERIOD(Kind.KEY, 55, 46, ".", "Period (next colonist)"),

    // --- Modifiers: held while clicking (Shift = queue orders / multi-select in RimWorld) ---
    // SDL_SCANCODE_LSHIFT=225, SDLK_LSHIFT=225|0x40000000. No text (modifier).
    KEY_LSHIFT(Kind.KEY, 225, 0x400000E1, null, "Left Shift"),
    // SDL_SCANCODE_LCTRL=224, LALT=226 (player request, 2026-11-22: mods bind Alt-clicks).
    KEY_LCTRL(Kind.KEY, 224, 0x400000E0, null, "Left Ctrl"),
    KEY_LALT(Kind.KEY, 226, 0x400000E2, null, "Left Alt"),
    // Right-hand modifiers (SDL_SCANCODE_RCTRL/RSHIFT/RALT = 228..230).
    KEY_RCTRL(Kind.KEY, 228, 0x400000E4, null, "Right Ctrl"),
    KEY_RSHIFT(Kind.KEY, 229, 0x400000E5, null, "Right Shift"),
    KEY_RALT(Kind.KEY, 230, 0x400000E6, null, "Right Alt"),

    // --- More keyboard keys (2026-12-01): punctuation, navigation, Caps Lock, the numeric keypad.
    // Every engine maps them: GameActivity.xKey (X11), NativeGameOverlay.androidKeyCode (1.6 native),
    // ClrInput.fromSdl (1.7). ---
    KEY_MINUS(Kind.KEY, 45, 45, "-", "Minus  -"),
    KEY_EQUALS(Kind.KEY, 46, 61, "=", "Equals  ="),
    KEY_LEFTBRACKET(Kind.KEY, 47, 91, "[", "Left bracket  ["),
    KEY_RIGHTBRACKET(Kind.KEY, 48, 93, "]", "Right bracket  ]"),
    KEY_BACKSLASH(Kind.KEY, 49, 92, "\\", "Backslash  \\"),
    KEY_SEMICOLON(Kind.KEY, 51, 59, ";", "Semicolon  ;"),
    KEY_APOSTROPHE(Kind.KEY, 52, 39, "'", "Apostrophe  '"),
    KEY_GRAVE(Kind.KEY, 53, 96, "`", "Backquote  `"),
    KEY_SLASH(Kind.KEY, 56, 47, "/", "Slash  /"),
    KEY_CAPSLOCK(Kind.KEY, 57, 0x40000039, null, "Caps Lock"),
    KEY_INSERT(Kind.KEY, 73, 0x40000049, null, "Insert"),
    KEY_HOME(Kind.KEY, 74, 0x4000004A, null, "Home"),
    KEY_PAGEUP(Kind.KEY, 75, 0x4000004B, null, "Page Up"),
    KEY_END(Kind.KEY, 77, 0x4000004D, null, "End"),
    KEY_PAGEDOWN(Kind.KEY, 78, 0x4000004E, null, "Page Down"),
    // Numeric keypad: SDL_SCANCODE_KP_DIVIDE..KP_PERIOD = 84..99; keycode = scancode | 0x40000000.
    KEY_KP_DIVIDE(Kind.KEY, 84, 0x40000054, "/", "Numpad /"),
    KEY_KP_MULTIPLY(Kind.KEY, 85, 0x40000055, "*", "Numpad *"),
    KEY_KP_MINUS(Kind.KEY, 86, 0x40000056, "-", "Numpad -"),
    KEY_KP_PLUS(Kind.KEY, 87, 0x40000057, "+", "Numpad +"),
    KEY_KP_ENTER(Kind.KEY, 88, 0x40000058, null, "Numpad Enter"),
    KEY_KP_1(Kind.KEY, 89, 0x40000059, "1", "Numpad 1"),
    KEY_KP_2(Kind.KEY, 90, 0x4000005A, "2", "Numpad 2"),
    KEY_KP_3(Kind.KEY, 91, 0x4000005B, "3", "Numpad 3"),
    KEY_KP_4(Kind.KEY, 92, 0x4000005C, "4", "Numpad 4"),
    KEY_KP_5(Kind.KEY, 93, 0x4000005D, "5", "Numpad 5"),
    KEY_KP_6(Kind.KEY, 94, 0x4000005E, "6", "Numpad 6"),
    KEY_KP_7(Kind.KEY, 95, 0x4000005F, "7", "Numpad 7"),
    KEY_KP_8(Kind.KEY, 96, 0x40000060, "8", "Numpad 8"),
    KEY_KP_9(Kind.KEY, 97, 0x40000061, "9", "Numpad 9"),
    KEY_KP_0(Kind.KEY, 98, 0x40000062, "0", "Numpad 0"),
    KEY_KP_PERIOD(Kind.KEY, 99, 0x40000063, ".", "Numpad .");

    public enum Kind { NONE, MOUSE, SCROLL, KEY, SPECIAL }

    public final Kind kind;
    public final int code;      // MOUSE: button#, SCROLL: dy, KEY: scancode
    public final int keycode;   // KEY: SDL keysym
    public final String text;   // KEY: printable char for SDL_TEXTINPUT, else null
    public final String label;  // human-readable, shown in the editor

    Binding(Kind kind, int code, int keycode, String text, String label) {
        this.kind = kind;
        this.code = code;
        this.keycode = keycode;
        this.text = text;
        this.label = label;
    }

    @Override public String toString() { return label; }

    public static Binding fromName(String name, Binding fallback) {
        if (name == null) return fallback;
        try { return Binding.valueOf(name); } catch (Exception e) { return fallback; }
    }
}
