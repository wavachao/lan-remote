//! Standardized USB HID Usage Page 0x07 key code mapping between
//! Web `KeyboardEvent.code`, Windows Virtual Keys (`VK_*`), and Android `KEYCODE_*`.

pub mod hid {
    pub const KEY_A: u32 = 0x04;
    pub const KEY_Z: u32 = 0x1D;
    pub const KEY_1: u32 = 0x1E;
    pub const KEY_9: u32 = 0x26;
    pub const KEY_0: u32 = 0x27;
    pub const ENTER: u32 = 0x28;
    pub const ESCAPE: u32 = 0x29;
    pub const BACKSPACE: u32 = 0x2A;
    pub const TAB: u32 = 0x2B;
    pub const SPACE: u32 = 0x2C;
    pub const MINUS: u32 = 0x2D;
    pub const EQUAL: u32 = 0x2E;
    pub const BRACKET_LEFT: u32 = 0x2F;
    pub const BRACKET_RIGHT: u32 = 0x30;
    pub const BACKSLASH: u32 = 0x31;
    pub const SEMICOLON: u32 = 0x33;
    pub const QUOTE: u32 = 0x34;
    pub const BACKQUOTE: u32 = 0x35;
    pub const COMMA: u32 = 0x36;
    pub const PERIOD: u32 = 0x37;
    pub const SLASH: u32 = 0x38;
    pub const CAPS_LOCK: u32 = 0x39;
    pub const F1: u32 = 0x3A;
    pub const F12: u32 = 0x45;
    pub const HOME: u32 = 0x4A;
    pub const PAGE_UP: u32 = 0x4B;
    pub const DELETE: u32 = 0x4C;
    pub const END: u32 = 0x4D;
    pub const PAGE_DOWN: u32 = 0x4E;
    pub const ARROW_RIGHT: u32 = 0x4F;
    pub const ARROW_LEFT: u32 = 0x50;
    pub const ARROW_DOWN: u32 = 0x51;
    pub const ARROW_UP: u32 = 0x52;
    pub const CONTROL_LEFT: u32 = 0xE0;
    pub const SHIFT_LEFT: u32 = 0xE1;
    pub const ALT_LEFT: u32 = 0xE2;
    pub const META_LEFT: u32 = 0xE3;
    pub const CONTROL_RIGHT: u32 = 0xE4;
    pub const SHIFT_RIGHT: u32 = 0xE5;
    pub const ALT_RIGHT: u32 = 0xE6;
    pub const META_RIGHT: u32 = 0xE7;
}

/// Convert a standard HID key code to a Windows Virtual-Key code (`VK_*`).
pub fn hid_to_win_vk(hid_code: u32) -> Option<u16> {
    match hid_code {
        hid::KEY_A..=hid::KEY_Z => Some((0x41 + (hid_code - hid::KEY_A)) as u16),
        hid::KEY_1..=hid::KEY_9 => Some((0x31 + (hid_code - hid::KEY_1)) as u16),
        hid::KEY_0 => Some(0x30),
        hid::ENTER => Some(0x0D),
        hid::ESCAPE => Some(0x1B),
        hid::BACKSPACE => Some(0x08),
        hid::TAB => Some(0x09),
        hid::SPACE => Some(0x20),
        hid::MINUS => Some(0xBD),
        hid::EQUAL => Some(0xBB),
        hid::BRACKET_LEFT => Some(0xDB),
        hid::BRACKET_RIGHT => Some(0xDD),
        hid::BACKSLASH => Some(0xDC),
        hid::SEMICOLON => Some(0xBA),
        hid::QUOTE => Some(0xDE),
        hid::BACKQUOTE => Some(0xC0),
        hid::COMMA => Some(0xBC),
        hid::PERIOD => Some(0xBE),
        hid::SLASH => Some(0xBF),
        hid::CAPS_LOCK => Some(0x14),
        hid::F1..=hid::F12 => Some((0x70 + (hid_code - hid::F1)) as u16),
        hid::HOME => Some(0x24),
        hid::PAGE_UP => Some(0x21),
        hid::DELETE => Some(0x2E),
        hid::END => Some(0x23),
        hid::PAGE_DOWN => Some(0x22),
        hid::ARROW_RIGHT => Some(0x27),
        hid::ARROW_LEFT => Some(0x25),
        hid::ARROW_DOWN => Some(0x28),
        hid::ARROW_UP => Some(0x26),
        hid::CONTROL_LEFT => Some(0xA2),
        hid::SHIFT_LEFT => Some(0xA0),
        hid::ALT_LEFT => Some(0xA4),
        hid::META_LEFT => Some(0x5B),
        hid::CONTROL_RIGHT => Some(0xA3),
        hid::SHIFT_RIGHT => Some(0xA1),
        hid::ALT_RIGHT => Some(0xA5),
        hid::META_RIGHT => Some(0x5C),
        _ => None,
    }
}

/// Convert a browser `KeyboardEvent.code` string to a standard HID key code.
pub fn web_code_to_hid(code: &str) -> Option<u32> {
    if let Some(ch) = code.strip_prefix("Key")
        && ch.len() == 1
    {
        let b = ch.as_bytes()[0];
        if b.is_ascii_uppercase() {
            return Some(hid::KEY_A + u32::from(b - b'A'));
        }
    }
    if let Some(d) = code.strip_prefix("Digit")
        && d.len() == 1
    {
        let b = d.as_bytes()[0];
        if (b'1'..=b'9').contains(&b) {
            return Some(hid::KEY_1 + u32::from(b - b'1'));
        }
        if b == b'0' {
            return Some(hid::KEY_0);
        }
    }
    if let Some(fnum) = code.strip_prefix('F')
        && let Ok(n) = fnum.parse::<u32>()
        && (1..=12).contains(&n)
    {
        return Some(hid::F1 + (n - 1));
    }
    match code {
        "Enter" => Some(hid::ENTER),
        "Escape" => Some(hid::ESCAPE),
        "Backspace" => Some(hid::BACKSPACE),
        "Tab" => Some(hid::TAB),
        "Space" => Some(hid::SPACE),
        "Minus" => Some(hid::MINUS),
        "Equal" => Some(hid::EQUAL),
        "BracketLeft" => Some(hid::BRACKET_LEFT),
        "BracketRight" => Some(hid::BRACKET_RIGHT),
        "Backslash" => Some(hid::BACKSLASH),
        "Semicolon" => Some(hid::SEMICOLON),
        "Quote" => Some(hid::QUOTE),
        "Backquote" => Some(hid::BACKQUOTE),
        "Comma" => Some(hid::COMMA),
        "Period" => Some(hid::PERIOD),
        "Slash" => Some(hid::SLASH),
        "CapsLock" => Some(hid::CAPS_LOCK),
        "Home" => Some(hid::HOME),
        "PageUp" => Some(hid::PAGE_UP),
        "Delete" => Some(hid::DELETE),
        "End" => Some(hid::END),
        "PageDown" => Some(hid::PAGE_DOWN),
        "ArrowRight" => Some(hid::ARROW_RIGHT),
        "ArrowLeft" => Some(hid::ARROW_LEFT),
        "ArrowDown" => Some(hid::ARROW_DOWN),
        "ArrowUp" => Some(hid::ARROW_UP),
        "ControlLeft" => Some(hid::CONTROL_LEFT),
        "ShiftLeft" => Some(hid::SHIFT_LEFT),
        "AltLeft" => Some(hid::ALT_LEFT),
        "MetaLeft" => Some(hid::META_LEFT),
        "ControlRight" => Some(hid::CONTROL_RIGHT),
        "ShiftRight" => Some(hid::SHIFT_RIGHT),
        "AltRight" => Some(hid::ALT_RIGHT),
        "MetaRight" => Some(hid::META_RIGHT),
        _ => None,
    }
}

/// Convert a standard HID key code to an Android `KeyEvent.KEYCODE_*` constant.
pub fn hid_to_android_keycode(hid_code: u32) -> Option<i32> {
    match hid_code {
        hid::KEY_A..=hid::KEY_Z => Some(29 + (hid_code - hid::KEY_A) as i32),
        hid::KEY_0 => Some(7),
        hid::KEY_1..=hid::KEY_9 => Some(8 + (hid_code - hid::KEY_1) as i32),
        hid::ENTER => Some(66),
        hid::ESCAPE => Some(111),
        hid::BACKSPACE => Some(67),
        hid::TAB => Some(61),
        hid::SPACE => Some(62),
        hid::MINUS => Some(69),
        hid::EQUAL => Some(70),
        hid::BRACKET_LEFT => Some(71),
        hid::BRACKET_RIGHT => Some(72),
        hid::BACKSLASH => Some(73),
        hid::SEMICOLON => Some(74),
        hid::QUOTE => Some(75),
        hid::BACKQUOTE => Some(68),
        hid::COMMA => Some(55),
        hid::PERIOD => Some(56),
        hid::SLASH => Some(76),
        hid::CAPS_LOCK => Some(115),
        hid::F1..=hid::F12 => Some(131 + (hid_code - hid::F1) as i32),
        hid::HOME => Some(122),
        hid::PAGE_UP => Some(92),
        hid::DELETE => Some(112),
        hid::END => Some(123),
        hid::PAGE_DOWN => Some(93),
        hid::ARROW_RIGHT => Some(22),
        hid::ARROW_LEFT => Some(21),
        hid::ARROW_DOWN => Some(20),
        hid::ARROW_UP => Some(19),
        hid::CONTROL_LEFT => Some(113),
        hid::SHIFT_LEFT => Some(59),
        hid::ALT_LEFT => Some(57),
        hid::META_LEFT => Some(117),
        hid::CONTROL_RIGHT => Some(114),
        hid::SHIFT_RIGHT => Some(60),
        hid::ALT_RIGHT => Some(58),
        hid::META_RIGHT => Some(118),
        _ => None,
    }
}
