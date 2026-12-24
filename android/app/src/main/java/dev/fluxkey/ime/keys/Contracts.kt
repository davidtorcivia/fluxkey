package dev.fluxkey.ime.keys

/** One event of a real key, as Android delivers it. */
internal data class KeyIn(
    /** `KeyEvent.KEYCODE_*`. The phone's settings can change it, so this is what the user chose. */
    val code: Int,
    /** Tells two keys with the same [code] apart. 0 if unknown. */
    val scan: Int,
    val isDown: Boolean,
    /** Above 0 while a key is held. */
    val repeat: Int,
    /** When it happened, never when it arrived. */
    val timeMs: Long,
    /** The character without Alt, 0 if there is none. Letters are never capitals here, but other keys give their sign for Shift. */
    val plain: Int,
    /** The character printed for Alt, 0 if there is none. With the right Alt of another keyboard: what only that one writes. */
    val alt: Int,
    /** `KeyEvent.META_*`. */
    val meta: Int,
    val isCancelled: Boolean = false,
    /** Built into the phone, not a keyboard on a cable or Bluetooth. */
    val isBuiltIn: Boolean = true,
)

/** Which way a letter became a capital. A Shift that is held is often let go too late. */
internal enum class KeyShift { NONE, NEXT_ONLY, WHOLE_WORD, HELD }

internal enum class EnterKind {
    /** What the app asked for. */
    USUAL,
    NEW_LINE,
    SEND,
}

/** What holding a letter does. */
internal enum class HoldLetter { CAPITAL, SIGN, NOTHING }

internal enum class KeyFieldKind {
    /** Words, corrected or not. */
    TEXT,
    PASSWORD,
    /** The printed digits come without Alt. */
    NUMBER,
    /** A terminal or an app that wants keys, not text. */
    KEYS,
    /** Nothing to write in: every key is the app's. */
    NONE,
}

/** What the keys have to know about the moment. Asked at each key, so it must be cheap. */
internal interface KeyMoment {
    val field: KeyFieldKind
    /** No letter of the present word is there yet. */
    val isWordEmpty: Boolean
    val isLineOpen: Boolean
    val isLineEmpty: Boolean
    val isSpeaking: Boolean
    val holdLetter: HoldLetter
}

/** What keys and swipes do. Everything happens at once and in this order. */
internal interface KeyDeeds {
    /** [char] is never a capital, [shift] says whether it is to be one. */
    fun letter(char: Char, downMs: Long, shift: KeyShift)

    /** The letter that was just written becomes a capital, or [sign] instead of it. */
    fun changeHeldLetter(sign: String? = null)

    /** That key had been let go in time, which nobody knew yet. The letter is what it was. */
    fun restoreHeldLetter()

    fun sign(text: String)
    fun space(downMs: Long)
    fun backspace(isRepeat: Boolean)
    fun deleteWord()
    fun enter(kind: EnterKind)

    /** The next correction, or the sibling of a sign. */
    fun next()

    /**
     * Takes back the newest thing the keyboard or a swipe did, else keeps the word as typed. With [undoKey] the keys for Undo
     * were pressed: if there is nothing of ours to take back, the app gets that key with Ctrl.
     */
    fun takeBack(undoKey: KeyIn? = null)

    /** Ctrl and this key, for text or for the app. */
    fun ctrl(key: KeyIn)

    fun talk(isOn: Boolean)
    fun dropSpeech()
    fun cursor(chars: Int, lines: Int)

    /** Something happened with the line that finds signs, emoji and snippets. */
    fun line(event: LineEvent)

    /** Shift or Alt waits for the next key, or [isLocked]. Null: nothing waits. */
    fun waiting(mark: KeyMark?, isLocked: Boolean = false)
}

internal enum class KeyMark { SHIFT, ALT }

internal sealed interface LineEvent {
    data object Open : LineEvent

    /** Closes it, and nothing is written. */
    data object Close : LineEvent
    data class Type(val text: String) : LineEvent
    data object Delete : LineEvent
    data object Clear : LineEvent
    data object Next : LineEvent
    data object Take : LineEvent

    /** A finger took the result at [index]. */
    data class Pick(val index: Int) : LineEvent

    /** Closes it. What was typed there goes into the text. */
    data object KeepLetters : LineEvent
}

/** What the line shows. */
internal data class LineState(val typed: String, val results: List<LineResult>, val chosen: Int)

/** [label] is what is drawn, [insert] is what is written. */
internal data class LineResult(val label: String, val insert: String)

/** What the keyboard says on the screen while real keys are in use. Never more than one thing. */
internal interface Signs {
    /** The keyboard changed [typed] to [word]. */
    fun changed(word: String, typed: String)
    fun tookBack(word: String)
    fun deleted(text: String)

    /** The present word first. */
    fun choices(words: List<String>)

    /** The word that probably comes next, or null. */
    fun nextWord(word: String?)
    fun waiting(mark: KeyMark?, isLocked: Boolean)
    fun line(state: LineState?)

    /** Something only the user can put right. */
    fun fault(text: String)

    /** What was said last can no longer be taken back, or not next. */
    fun settle()
    fun clear()
}

/** Later on the main thread. Calling the result stops it. */
internal fun interface KeyTimer {
    fun after(ms: Long, block: () -> Unit): () -> Unit
}
