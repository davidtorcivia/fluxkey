package dev.fluxkey.ime.keys

import android.view.KeyEvent

/** A clock that only moves when told to, and what waits for it. */
internal class FakeTimer : KeyTimer {
    private class Task(val dueMs: Long, val block: () -> Unit)

    private val tasks = ArrayList<Task>()
    var nowMs = 1_000_000L
        private set
    val count get() = tasks.size

    override fun after(ms: Long, block: () -> Unit): () -> Unit {
        val task = Task(nowMs + ms, block)
        tasks += task
        return { tasks -= task }
    }

    fun moveTo(timeMs: Long) {
        while (true) {
            val next = tasks.minByOrNull { it.dueMs }?.takeIf { it.dueMs <= timeMs } ?: break
            tasks -= next
            nowMs = maxOf(nowMs, next.dueMs)
            next.block()
        }
        nowMs = maxOf(nowMs, timeMs)
    }

    /** Time passes, but the thread is busy: whatever was due has to wait. */
    fun moveUnnoticed(timeMs: Long) {
        nowMs = timeMs
    }
}

/** A keyboard without a screen. Writes down what it is told to do, and behaves as the real one would. */
internal class FakeKeyboard : KeyDeeds, KeyMoment {
    override var field = KeyFieldKind.TEXT
    override var isWordEmpty = true
    override var isLineOpen = false
    override var isLineEmpty = true
    override var isSpeaking = false
    override var holdLetter = HoldLetter.CAPITAL

    val log = ArrayList<String>()
    var mark: String? = null
        private set
    var text = StringBuilder()
    var typed = StringBuilder()

    private fun write(what: String) {
        log += what
    }

    override fun letter(char: Char, downMs: Long, shift: KeyShift) {
        write("$char" + if (shift == KeyShift.NONE) "" else " $shift")
        text.append(if (shift == KeyShift.NONE) char else char.uppercaseChar())
        isWordEmpty = false
    }

    override fun changeHeldLetter(sign: String?) {
        write("held ${sign ?: "capital"}")
        val last = text.last()
        text.setLength(text.length - 1)
        text.append(sign ?: last.uppercase())
    }

    override fun restoreHeldLetter() = write("not held")

    override fun sign(text: String) {
        write("sign $text")
        this.text.append(text)
    }

    override fun space(downMs: Long) {
        write("space")
        text.append(' ')
        isWordEmpty = true
    }

    override fun backspace(isRepeat: Boolean) = write(if (isRepeat) "back again" else "back")
    override fun deleteWord() {
        write("delete word")
        isWordEmpty = true
    }

    override fun enter(kind: EnterKind) {
        write("enter $kind")
        isWordEmpty = true
    }

    override fun next() = write("next")
    override fun takeBack(undoKey: KeyIn?) = write("take back")
    override fun ctrl(key: KeyIn) = write("ctrl ${key.plain.toChar()}")

    override fun talk(isOn: Boolean) {
        write("talk $isOn")
        isSpeaking = isOn
    }

    override fun dropSpeech() {
        write("drop speech")
        isSpeaking = false
    }

    override fun cursor(chars: Int, lines: Int) = write("cursor $chars $lines")

    override fun line(event: LineEvent) {
        write(if (event is LineEvent.Type) "line ${event.text}" else "line ${event::class.simpleName}")
        when (event) {
            LineEvent.Open -> {
                isLineOpen = true
                typed.setLength(0)
            }
            LineEvent.Close, LineEvent.KeepLetters, is LineEvent.Pick, LineEvent.Take -> isLineOpen = false
            is LineEvent.Type -> typed.append(event.text)
            LineEvent.Delete -> typed.setLength(typed.length - 1)
            LineEvent.Clear -> typed.setLength(0)
            LineEvent.Next -> {}
        }
        isLineEmpty = typed.isEmpty()
    }

    override fun waiting(mark: KeyMark?, isLocked: Boolean) {
        this.mark = mark?.let { if (isLocked) "$it locked" else "$it" }
    }
}

/** The keys of the phone, by a short name. */
internal object Keys {
    const val SHIFT = "shift"
    const val ALT = "alt"
    const val SYM = "sym"
    const val SPACE = " "
    const val BACK = "back"
    const val ENTER = "enter"

    private const val PRINTED = "Q0 W1 E2 R3 T( Y) U_ I- O+ P@ A* S4 D5 F6 G/ H: J# K' L\" Z7 X8 C9 V? B! N, M."
    private val signs = PRINTED.split(' ').associate { it[0].lowercaseChar() to it[1] }
    private val rows = mapOf(16 to "qwertyuiop", 30 to "asdfghjkl", 44 to "zxcvbnm")
    val letters = signs.keys.toList()

    fun signOf(letter: Char) = signs.getValue(letter)
    private fun scanOf(letter: Char) = rows.entries.first { letter in it.value }.let { it.key + it.value.indexOf(letter) }

    private val special = mapOf(
        SHIFT to (KeyEvent.KEYCODE_SHIFT_RIGHT to 54), "left shift" to (KeyEvent.KEYCODE_SHIFT_LEFT to 42),
        ALT to (KeyEvent.KEYCODE_ALT_RIGHT to 100), SYM to (KeyEvent.KEYCODE_SYM to 253),
        SPACE to (KeyEvent.KEYCODE_SPACE to 57), BACK to (KeyEvent.KEYCODE_DEL to 14),
        ENTER to (KeyEvent.KEYCODE_ENTER to 28), "back key" to (KeyEvent.KEYCODE_BACK to 158),
        "recent" to (KeyEvent.KEYCODE_TAB to 580), "tab" to (KeyEvent.KEYCODE_TAB to 15),
        "fn" to (403 to 251), "fn as ctrl" to (KeyEvent.KEYCODE_CTRL_LEFT to 251),
        "left" to (KeyEvent.KEYCODE_DPAD_LEFT to 105), "esc" to (KeyEvent.KEYCODE_ESCAPE to 1),
        "volume" to (KeyEvent.KEYCODE_VOLUME_UP to 115), "red" to (KeyEvent.KEYCODE_UNKNOWN to 249),
        "speech" to (KeyEvent.KEYCODE_DICTATE to 319),
        "home" to (KeyEvent.KEYCODE_HOME to 102),
    )

    /** `KEYCODE_*` and scan code. */
    fun codeOf(name: String): Pair<Int, Int> {
        val letter = name.singleOrNull()?.takeIf { it in signs } ?: return special.getValue(name)
        return KeyEvent.KEYCODE_A + (letter - 'a') to scanOf(letter)
    }

    fun event(name: String, isDown: Boolean, timeMs: Long, repeat: Int = 0, meta: Int = 0, isCancelled: Boolean = false): KeyIn {
        val letter = name.singleOrNull()?.takeIf { it in signs }
        val (code, scan) = codeOf(name)
        val plain = if (letter != null) letter.code else mapOf(SPACE to 32, ENTER to 10, "tab" to 9, "recent" to 9)[name] ?: 0
        return KeyIn(code, scan, isDown, repeat, timeMs, plain, if (letter != null) signOf(letter).code else plain, meta, isCancelled)
    }
}
