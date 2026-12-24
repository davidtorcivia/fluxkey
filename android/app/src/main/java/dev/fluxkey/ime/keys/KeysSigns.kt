package dev.fluxkey.ime.keys

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityManager
import dev.fluxkey.ime.KeySpeech
import dev.fluxkey.ime.KeyboardMode
import dev.fluxkey.ime.KeyboardTheme
import kotlin.math.max

/** What a finger on the bar asks for. */
internal interface BarTaps {
    /** One of the last [Signs.choices], by its place there. Never the first, which is in the text already. */
    fun choice(index: Int)
    fun nextWord(word: String)

    /** The word as it was typed, or the text that was deleted. */
    fun takeBack()

    /** What Swipe Up may take back next. Null if there is nothing. */
    fun newest(): Act?

    /** Whether Swipe Up does take [act] back next. */
    fun takesBack(act: Act): Boolean

    /** One of the results of the line, by its place. */
    fun result(index: Int)
    fun fault()

    /** The place where nothing is said. */
    fun empty(isHeld: Boolean) {}
}

/** Says everything in the bar at the lower edge, one thing at a time. */
internal class KeysSigns(
    context: Context,
    private var theme: KeyboardTheme,
    private val taps: BarTaps,
    private val timer: KeyTimer = mainTimer(),
) : Signs {
    private val manager = context.getSystemService(AccessibilityManager::class.java)

    /** Something said, what a tap on one of its words does, and whether the next key ends it. */
    private class Said(val line: BarLine, val isShort: Boolean = false, val tap: (Int) -> Unit)

    // The first of these that is there is shown.
    private var fault: Said? = null
    private var act: Said? = null
    private var guess: Said? = null
    private var stopFault = {}
    private var stopAct = {}

    /** What the word on the bar offers to take back. */
    private var offered: Act? = null
    private var stopCheck = {}
    private var stopGuess = {}

    /** The choices in the order in which they were first seen. */
    private var choices: List<String> = emptyList()

    private var line: LineState? = null
    private var mark: KeyMark? = null
    private var isMarkLocked = false
    private var isMarkSeen = false
    private var stopMark = {}
    private var keyAt = -KEY_MS

    /** False if the user wants to feel and hear only what the keyboard does. What waits, the line, the page and faults are there anyway. */
    var isOn = true
        set(value) {
            field = value
            if (!value) forget()
        }

    /** What is typed is secret: none of it is shown or spoken. Only the line has to show its letters. */
    private var isPrivate = false
        set(value) {
            field = value
            bar.isPrivate = value
        }

    /** What speech is written on. */
    var page: View? = null
        set(value) {
            field = value
            bar.page = value
        }
    var isPageOpen = false
        set(value) {
            field = value
            shape()
        }

    var bar = newBar(context)
        private set

    /** The system wants another view, for example because the screen was turned. */
    fun createBar(context: Context): KeysBar {
        bar.page = null
        bar = newBar(context)
        bar.page = page
        shape()
        bar.show(mark.takeIf { isMarkSeen }, isMarkLocked)
        refresh()
        return bar
    }

    private fun newBar(context: Context) = KeysBar(context).also {
        it.paint(theme)
        it.isPrivate = isPrivate
        it.onWord = ::tapWord
        it.onResult = taps::result
        it.onKeyboard = { taps.empty(isHeld = true) }
        it.onEmpty = { fromMs, untilMs -> if (fromMs - keyAt >= KEY_MS) taps.empty(isHeld = untilMs - fromMs >= EMPTY_MS) }
    }

    // ---- The field ----

    fun startField(theme: KeyboardTheme, isPrivate: Boolean, isSameVisit: Boolean) {
        applyTheme(theme)
        this.isPrivate = isPrivate
        if (!isSameVisit) finishField() else if (isPrivate) forget()
    }

    fun applyTheme(new: KeyboardTheme) {
        if (new == theme) return
        theme = new
        bar.paint(new)
    }

    fun finishField() {
        forget()
        stopFault()
        fault = null
        refresh()
        waiting(null, false)
        isPageOpen = false
        line(null)
    }

    private fun forget() {
        drop()
        refresh()
    }

    private fun drop() {
        stopAct()
        stopGuess()
        stopCheck()
        act = null
        offered = null
        guess = null
        choices = emptyList()
    }

    // ---- What was done ----

    override fun changed(word: String, typed: String) {
        val isKnown = typed.isNotBlank() && typed != word
        say(if (isKnown) "Autocorrected $typed to $word" else "Autocorrected to $word")
        val words = listOfNotNull(BarWord(word, isFixed = true), if (isKnown) BarWord(typed, isQuiet = true, spoken = "Back to $typed") else null)
        did(BarLine(words), CHANGED_MS) { if (it > 0) taps.takeBack() }
        // The change is noted only after it was shown.
        if (act != null) stopCheck = timer.after(0L) { offered = taps.newest() }
    }

    override fun tookBack(word: String) {
        say("Reverted to $word")
        did(BarLine(listOf(BarWord(word, isFixed = true))), BACK_MS, isShort = true) {}
    }

    /** A swipe up brings [text] back. */
    override fun deleted(text: String) {
        say("Deleted $text")
        did(BarLine(listOf(BarWord(text.trim(), isQuiet = true, isGone = true, spoken = "Bring back $text"))), DELETED_MS, isShort = true) { taps.takeBack() }
    }

    override fun choices(words: List<String>) {
        val present = words.firstOrNull() ?: return
        say(KeySpeech.symbol(present))
        // The words stay where they are, and the mark goes on.
        val order = choices.takeIf { it.size == words.size && it.toSet() == words.toSet() } ?: words
        val line = BarLine(order.map { BarWord(it, spoken = KeySpeech.symbol(it), isFixed = it == present) }, order.indexOf(present))
        did(line, CHOICES_MS, isShort = true) {
            val index = words.indexOf(order[it])
            if (index > 0) taps.choice(index)
        }
        if (act != null) choices = order
    }

    private fun did(line: BarLine, ms: Long, isShort: Boolean = false, tap: (Int) -> Unit) {
        drop()
        if (isOn && !isPrivate && line.words[0].text.isNotBlank()) {
            act = Said(line, isShort, tap)
            stopAct = timer.after(stay(ms), ::settle)
        }
        refresh()
    }

    override fun settle() {
        stopAct()
        stopCheck()
        act = null
        offered = null
        choices = emptyList()
        refresh()
    }

    /** The word that is likely to come next, or null. It waits for a pause, so that it does not flicker in the eye of a fast typist. */
    override fun nextWord(word: String?) {
        stopGuess()
        guess = null
        if (!word.isNullOrBlank() && isOn && !isPrivate) {
            stopGuess = timer.after(GUESS_MS) {
                guess = Said(BarLine(listOf(BarWord(word, isQuiet = true, spoken = "Suggestion: $word")))) { taps.nextWord(word) }
                refresh()
            }
        }
        refresh()
    }

    override fun fault(text: String) {
        bar.announce(text)
        stopFault()
        fault = Said(BarLine(listOf(BarWord(text)))) { taps.fault() }
        timeFault()
        refresh()
    }

    /** Its time runs only while it can be seen, which is not under the line or the page. */
    private fun timeFault() {
        stopFault()
        if (fault != null && bar.form == BarForm.REST) stopFault = timer.after(stay(FAULT_MS), ::dropFault)
    }

    private fun dropFault() {
        stopFault()
        fault = null
        refresh()
    }

    /** The user types on. A changed word stays its time, because the eyes come to it later than the fingers go on. */
    override fun clear() {
        keyAt = SystemClock.uptimeMillis()
        nextWord(null)
        if (act?.isShort == true) settle() else check()
    }

    /** The bar offers only what Swipe Up does. Once the user has gone on too far for that, the words go. */
    fun check() {
        val act = act
        if (act == null || act.isShort || act.line.words.size < 2) return
        val offered = offered ?: taps.newest() ?: return settle()
        this.offered = offered
        stopCheck()
        stopCheck = timer.after(0L) {
            if (!taps.takesBack(offered)) return@after settle()
            val left = offered.timeMs + UndoLedger.MID_WORD_MS + 1 - SystemClock.uptimeMillis()
            if (left > 0) stopCheck = timer.after(left) { if (!taps.takesBack(offered)) settle() }
        }
    }

    private fun refresh() = bar.show((fault ?: act ?: guess)?.line ?: BarWords.EMPTY)

    private fun tapWord(index: Int) {
        // A thumb on the upper row of keys touches the screen as well.
        if (SystemClock.uptimeMillis() - keyAt < KEY_MS) return
        val said = fault ?: act ?: guess ?: return
        if (said === fault) dropFault() else if (said === guess) nextWord(null)
        said.tap(index)
        // Not before, because the choices that come now are the same ones and stay in their places.
        if (said === act) settle()
    }

    // ---- What waits ----

    override fun waiting(mark: KeyMark?, isLocked: Boolean) {
        if (isLocked && mark != null && !(isMarkLocked && mark == this.mark)) {
            // No secret, and in a password it matters most.
            bar.announce(if (mark == KeyMark.SHIFT) "Caps lock" else KeySpeech.mode(KeyboardMode.SYMBOLS_1))
        }
        stopMark()
        this.mark = mark
        isMarkLocked = isLocked
        if (mark == null) isMarkSeen = false
        if (mark == null || isMarkSeen) return bar.show(mark, isLocked)
        stopMark = timer.after(MARK_MS) {
            isMarkSeen = true
            bar.show(this.mark, isMarkLocked)
        }
    }

    // ---- The line and the page ----

    override fun line(state: LineState?) {
        if (state != null) sayLine(line, state)
        line = state
        shape()
    }

    private fun shape() {
        bar.show(line)
        val form = if (isPageOpen) BarForm.PAGE else if (line != null) BarForm.OPEN else BarForm.REST
        if (form == bar.form) return
        bar.form = form
        timeFault()
    }

    private fun sayLine(before: LineState?, state: LineState) {
        val chosen = state.results.getOrNull(state.chosen)?.let { KeysBarAccessibility.spokenName(it, state.typed, isPrivate) }
        when {
            before != null && before.typed == state.typed -> if (chosen != null && before.chosen != state.chosen) bar.announce(chosen)
            state.typed.isEmpty() -> bar.announce(if (chosen == null || isPrivate) "Search" else "Search, $chosen")
            isPrivate -> bar.announce(if (chosen == null) "No results" else "First result: $chosen")
            chosen == null -> bar.announce("${state.typed}, no results")
            else -> bar.announce("${state.typed}, first result: $chosen")
        }
    }

    // ---- Screen readers ----

    private fun say(text: String) {
        if (!isPrivate) bar.announce(text)
    }

    private fun stay(ms: Long): Long {
        val manager = manager?.takeIf { it.isEnabled } ?: return ms
        val wanted = manager.getRecommendedTimeoutMillis(ms.toInt(), AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS).toLong()
        return if (manager.isTouchExplorationEnabled) max(wanted, EXPLORED_MS) else wanted
    }

    companion object {
        const val FAULT_MS = 5000L
        const val CHANGED_MS = 3000L
        const val DELETED_MS = 3000L
        const val BACK_MS = 1600L
        const val CHOICES_MS = 4000L

        /** A sign for something that waits comes only if the next key does not. */
        const val MARK_MS = 300L
        const val GUESS_MS = 300L

        /** For so long after a key a touch is taken for part of typing. */
        const val KEY_MS = 200L
        private const val EMPTY_MS = 500L
        private const val EXPLORED_MS = 8000L

        private fun mainTimer(): KeyTimer {
            val handler = Handler(Looper.getMainLooper())
            return KeyTimer { ms, block ->
                val run = Runnable(block)
                handler.postDelayed(run, ms)
                val stop = { handler.removeCallbacks(run) }
                stop
            }
        }
    }
}
