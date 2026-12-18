package com.lanremote.app.proto

/**
 * Standardized USB HID Usage Page 0x07 <-> Android KeyEvent.KEYCODE_* mapping
 * matching crates/rc-proto/src/keycode.rs.
 */
object KeyCodeMap {
    object Hid {
        const val KEY_A = 0x04
        const val KEY_C = 0x06
        const val KEY_D = 0x07
        const val KEY_V = 0x19
        const val KEY_X = 0x1B
        const val KEY_Z = 0x1D
        const val KEY_1 = 0x1E
        const val KEY_9 = 0x26
        const val KEY_0 = 0x27
        const val ENTER = 0x28
        const val ESCAPE = 0x29
        const val BACKSPACE = 0x2A
        const val TAB = 0x2B
        const val SPACE = 0x2C
        const val MINUS = 0x2D
        const val EQUAL = 0x2E
        const val BRACKET_LEFT = 0x2F
        const val BRACKET_RIGHT = 0x30
        const val BACKSLASH = 0x31
        const val SEMICOLON = 0x33
        const val QUOTE = 0x34
        const val BACKQUOTE = 0x35
        const val COMMA = 0x36
        const val PERIOD = 0x37
        const val SLASH = 0x38
        const val CAPS_LOCK = 0x39
        const val F1 = 0x3A
        const val F12 = 0x45
        const val HOME = 0x4A
        const val PAGE_UP = 0x4B
        const val DELETE = 0x4C
        const val END = 0x4D
        const val PAGE_DOWN = 0x4E
        const val ARROW_RIGHT = 0x4F
        const val ARROW_LEFT = 0x50
        const val ARROW_DOWN = 0x51
        const val ARROW_UP = 0x52
        const val CONTROL_LEFT = 0xE0
        const val SHIFT_LEFT = 0xE1
        const val ALT_LEFT = 0xE2
        const val META_LEFT = 0xE3
        const val CONTROL_RIGHT = 0xE4
        const val SHIFT_RIGHT = 0xE5
        const val ALT_RIGHT = 0xE6
        const val META_RIGHT = 0xE7
    }

    fun hidToAndroidKeyCode(hidCode: Int): Int? = when (hidCode) {
        in Hid.KEY_A..Hid.KEY_Z -> 29 + (hidCode - Hid.KEY_A)
        Hid.KEY_0 -> 7
        in Hid.KEY_1..Hid.KEY_9 -> 8 + (hidCode - Hid.KEY_1)
        Hid.ENTER -> 66
        Hid.ESCAPE -> 111
        Hid.BACKSPACE -> 67
        Hid.TAB -> 61
        Hid.SPACE -> 62
        Hid.MINUS -> 69
        Hid.EQUAL -> 70
        Hid.BRACKET_LEFT -> 71
        Hid.BRACKET_RIGHT -> 72
        Hid.BACKSLASH -> 73
        Hid.SEMICOLON -> 74
        Hid.QUOTE -> 75
        Hid.BACKQUOTE -> 68
        Hid.COMMA -> 55
        Hid.PERIOD -> 56
        Hid.SLASH -> 76
        Hid.CAPS_LOCK -> 115
        in Hid.F1..Hid.F12 -> 131 + (hidCode - Hid.F1)
        Hid.HOME -> 122
        Hid.PAGE_UP -> 92
        Hid.DELETE -> 112
        Hid.END -> 123
        Hid.PAGE_DOWN -> 93
        Hid.ARROW_RIGHT -> 22
        Hid.ARROW_LEFT -> 21
        Hid.ARROW_DOWN -> 20
        Hid.ARROW_UP -> 19
        Hid.CONTROL_LEFT -> 113
        Hid.SHIFT_LEFT -> 59
        Hid.ALT_LEFT -> 57
        Hid.META_LEFT -> 117
        Hid.CONTROL_RIGHT -> 114
        Hid.SHIFT_RIGHT -> 60
        Hid.ALT_RIGHT -> 58
        Hid.META_RIGHT -> 118
        else -> null
    }

    fun androidKeyCodeToHid(androidKeyCode: Int): Int? = when (androidKeyCode) {
        in 29..54 -> Hid.KEY_A + (androidKeyCode - 29)
        7 -> Hid.KEY_0
        in 8..16 -> Hid.KEY_1 + (androidKeyCode - 8)
        66 -> Hid.ENTER
        111 -> Hid.ESCAPE
        67 -> Hid.BACKSPACE
        61 -> Hid.TAB
        62 -> Hid.SPACE
        69 -> Hid.MINUS
        70 -> Hid.EQUAL
        71 -> Hid.BRACKET_LEFT
        72 -> Hid.BRACKET_RIGHT
        73 -> Hid.BACKSLASH
        74 -> Hid.SEMICOLON
        75 -> Hid.QUOTE
        68 -> Hid.BACKQUOTE
        55 -> Hid.COMMA
        56 -> Hid.PERIOD
        76 -> Hid.SLASH
        115 -> Hid.CAPS_LOCK
        in 131..142 -> Hid.F1 + (androidKeyCode - 131)
        122 -> Hid.HOME
        92 -> Hid.PAGE_UP
        112 -> Hid.DELETE
        123 -> Hid.END
        93 -> Hid.PAGE_DOWN
        22 -> Hid.ARROW_RIGHT
        21 -> Hid.ARROW_LEFT
        20 -> Hid.ARROW_DOWN
        19 -> Hid.ARROW_UP
        113 -> Hid.CONTROL_LEFT
        59 -> Hid.SHIFT_LEFT
        57 -> Hid.ALT_LEFT
        117 -> Hid.META_LEFT
        114 -> Hid.CONTROL_RIGHT
        60 -> Hid.SHIFT_RIGHT
        58 -> Hid.ALT_RIGHT
        118 -> Hid.META_RIGHT
        else -> null
    }

    fun charToHid(ch: Char): Int? {
        val lower = ch.lowercaseChar()
        return when (lower) {
            in 'a'..'z' -> Hid.KEY_A + (lower - 'a')
            in '1'..'9' -> Hid.KEY_1 + (lower - '1')
            '0' -> Hid.KEY_0
            ' ' -> Hid.SPACE
            '\t' -> Hid.TAB
            '\n', '\r' -> Hid.ENTER
            '-', '_' -> Hid.MINUS
            '=', '+' -> Hid.EQUAL
            '[', '{' -> Hid.BRACKET_LEFT
            ']', '}' -> Hid.BRACKET_RIGHT
            '\\', '|' -> Hid.BACKSLASH
            ';', ':' -> Hid.SEMICOLON
            '\'', '"' -> Hid.QUOTE
            '`', '~' -> Hid.BACKQUOTE
            ',', '<' -> Hid.COMMA
            '.', '>' -> Hid.PERIOD
            '/', '?' -> Hid.SLASH
            else -> null
        }
    }
}
