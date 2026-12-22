package dev.fluxkey.ime

/** What a screen reader says for keys, symbols and HUD messages. */
internal object KeySpeech {
    /** Spoken for character keys in password fields, so the speaker does not read the password aloud. */
    const val OBSCURED = "dot"

    private val SYMBOL_NAMES = mapOf(
        "." to "period", "," to "comma", "?" to "question mark", "!" to "exclamation mark",
        "¿" to "inverted question mark", "¡" to "inverted exclamation mark",
        "'" to "apostrophe", "\"" to "quote", "`" to "backtick", ":" to "colon", ";" to "semicolon",
        "@" to "at sign", "#" to "hash", "&" to "ampersand", "%" to "percent", "*" to "asterisk",
        "-" to "hyphen", "—" to "em dash", "_" to "underscore", "+" to "plus", "=" to "equals",
        "/" to "slash", "\\" to "backslash", "|" to "vertical bar", "~" to "tilde", "^" to "caret",
        "(" to "left parenthesis", ")" to "right parenthesis",
        "[" to "left bracket", "]" to "right bracket", "{" to "left brace", "}" to "right brace",
        "<" to "less than", ">" to "greater than", "±" to "plus or minus", "≠" to "not equal",
        "×" to "times", "÷" to "divided by", "√" to "square root", "π" to "pi", "Δ" to "delta",
        "°" to "degree", "§" to "section", "•" to "bullet",
        "$" to "dollar", "€" to "euro", "£" to "pound", "¢" to "cent", "¥" to "yen",
        ".com" to "dot com",
    )

    fun symbol(text: String): String = SYMBOL_NAMES[text] ?: text

    fun key(k: KeySpec, shift: ShiftMode): String = when (k.action) {
        KeyAction.LETTER -> if (shift == ShiftMode.LOWER) k.label else k.label.uppercase()
        KeyAction.SYMBOL, KeyAction.DOT -> symbol(k.label)
        KeyAction.SPACE -> "Space"
        KeyAction.BACKSPACE -> "Delete"
        KeyAction.ENTER -> when (k.label) {
            "SEARCH", "DONE", "SEND", "GO", "NEXT" -> k.label.lowercase().replaceFirstChar { it.uppercase() }
            else -> "Enter"
        }
        KeyAction.SHIFT -> when (shift) {
            ShiftMode.LOWER -> "Shift, off"
            ShiftMode.ONE_SHOT -> "Shift, on"
            ShiftMode.CAPS_LOCK -> "Shift, caps lock"
        }
        KeyAction.MODE_QWERTY -> "Letters"
        KeyAction.MODE_SYMBOLS_1 -> "Symbols"
        KeyAction.MODE_SYMBOLS_2 -> "More symbols"
        KeyAction.MODE_EMOJI -> "Emoji"
    }

    fun mode(mode: KeyboardMode): String = when (mode) {
        KeyboardMode.QWERTY -> "Letters"
        KeyboardMode.SYMBOLS_1 -> "Symbols"
        KeyboardMode.SYMBOLS_2 -> "More symbols"
        KeyboardMode.NUMPAD -> "Number pad"
        KeyboardMode.EMOJI -> "Emoji"
    }

    /**
     * Turns the terse HUD text into a sentence. The pill abbreviates with arrows and swipe hints
     * ("teh -> the", "Up learn teh") that mean nothing when read aloud.
     */
    fun hud(primary: String, alt: String): String {
        val text = primary.trim()
        val learned = alt.substringAfter("Up learn ", "")
        return when {
            alt == "OTP" -> "Paste code $text"
            alt == "tap to paste" -> "Paste $text"
            text.startsWith("-> ") -> "Suggestion: ${text.removePrefix("-> ")}"
            text.startsWith("Reverted -> ") -> "Reverted to ${text.removePrefix("Reverted -> ").unquoted()}"
            " -> " in text -> "Changed ${text.substringBefore(" -> ")} to ${text.substringAfter(" -> ")}"
            learned.isNotEmpty() -> "Autocorrected $learned to $text"
            else -> symbol(text.unquoted())
        }
    }

    /**
     * Whether the HUD message may be spoken without being asked for. Next-word guesses would talk over
     * every typed word, and clipboard text can be a code or a secret; both stay readable by touch.
     */
    fun isHudAnnounced(primary: String, alt: String): Boolean =
        !primary.startsWith("-> ") && alt != "OTP" && alt != "tap to paste"

    private fun String.unquoted() = replace("\"", "")
}
