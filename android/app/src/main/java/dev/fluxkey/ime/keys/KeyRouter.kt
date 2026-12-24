package dev.fluxkey.ime.keys

import android.view.KeyEvent

/** All times in milliseconds. */
internal object KeyTimes {
    /** Shift, Alt and Sym do something by themselves only if they were down for less. */
    const val TAP = 400L
    const val HOLD_LETTER = 350L

    /** A letter pressed with Sym counts as a command after this, or when it goes up. */
    const val CHORD = 250L

    /** Space opens the microphone if Sym is still down then. */
    const val TALK = 150L

    /** Sym let go sooner after that leaves the microphone open. */
    const val HANDS_FREE = 600L

    /** Sym with keys this close before and after it was hit by accident. */
    const val SLIP = 150L

    /** Sym and a key that go down together are one finger on two keys. */
    const val BRUSH = 50L

    /** The same for Alt before a key. It is often held for the very next one, and does less harm. */
    const val ALT_BRUSH = 30L

    /** Sym and Enter send only if Sym was down for this long, and no other key went down for [SEND_PAUSE]. */
    const val SEND = 100L
    const val SEND_PAUSE = 250L

    /** No finger presses a key again this fast. The contact bounced. */
    const val BOUNCE_AFTER_UP = 15L
    const val BOUNCE_AFTER_DOWN = 40L

    /** A modifier that gave no sign of life for so long was let go unnoticed. */
    const val LOST = 2000L

    /** Backspace deletes whole words after so many repeats, one in each [NEXT_WORD]. */
    const val LETTER_REPEATS = 8
    const val NEXT_WORD = 180L
}

private const val RECENT_SCAN = 580
private const val SYM_SCAN = 253

/** Codes above this are the maker's own. */
private const val LAST_KNOWN_CODE = 340

/**
 * True for a key that goes to the app but ends the word being typed, like an arrow. The service has to finish the
 * word before it lets go of such a key.
 */
internal fun endsWord(key: KeyIn): Boolean {
    if (isRecent(key) || isModifier(key.code)) return false
    if (key.meta and (KeyEvent.META_CTRL_ON or KeyEvent.META_META_ON) != 0) return true
    return when (key.code) {
        KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_FORWARD_DEL, KeyEvent.KEYCODE_INSERT,
        KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.KEYCODE_MOVE_END,
        in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_CENTER,
        in KeyEvent.KEYCODE_DPAD_UP_LEFT..KeyEvent.KEYCODE_DPAD_DOWN_RIGHT,
        in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12,
        -> true
        else -> isAltForApp(key)
    }
}

/** The Recent key says it is Tab. */
private fun isRecent(key: KeyIn) = key.scan == RECENT_SCAN && key.code == KeyEvent.KEYCODE_TAB

private fun isShift(code: Int) = code == KeyEvent.KEYCODE_SHIFT_LEFT || code == KeyEvent.KEYCODE_SHIFT_RIGHT

private fun isCtrl(code: Int) = code == KeyEvent.KEYCODE_CTRL_LEFT || code == KeyEvent.KEYCODE_CTRL_RIGHT

private fun isModifier(code: Int) = isShift(code) || isCtrl(code) ||
    code == KeyEvent.KEYCODE_ALT_LEFT || code == KeyEvent.KEYCODE_ALT_RIGHT ||
    code == KeyEvent.KEYCODE_META_LEFT || code == KeyEvent.KEYCODE_META_RIGHT || code == KeyEvent.KEYCODE_SYM

private fun isEnter(code: Int) = code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER

private fun isSym(key: KeyIn) = key.code == KeyEvent.KEYCODE_SYM ||
    // A keyboard on a cable has no Sym. Where its right Alt writes something, it does that instead.
    !key.isBuiltIn && key.code == KeyEvent.KEYCODE_ALT_RIGHT ||
    key.scan == SYM_SCAN && (key.code == KeyEvent.KEYCODE_UNKNOWN || key.code > LAST_KNOWN_CODE)

private fun isAlt(key: KeyIn) =
    key.code == KeyEvent.KEYCODE_ALT_LEFT || key.code == KeyEvent.KEYCODE_ALT_RIGHT && key.isBuiltIn

private fun isCharacter(key: KeyIn) = key.plain > ' '.code && !isWritingCode(key.code) && key.code != KeyEvent.KEYCODE_TAB

/** On a full keyboard Alt and a letter without a sign can be a shortcut. */
private fun isAltForApp(key: KeyIn) =
    !key.isBuiltIn && isCharacter(key) && key.alt == 0 && key.meta and KeyEvent.META_ALT_LEFT_ON != 0

/** A character that a full keyboard has for its right Alt, like the @ of a German one. */
private fun isAltGr(key: KeyIn) =
    !key.isBuiltIn && isCharacter(key) && key.alt > ' '.code && key.meta and KeyEvent.META_ALT_RIGHT_ON != 0

private fun isWritingCode(code: Int) =
    code == KeyEvent.KEYCODE_SPACE || code == KeyEvent.KEYCODE_DEL || isEnter(code)

private fun isWriting(key: KeyIn) = isWritingCode(key.code) || isCharacter(key)

/** What tells one key from another. Settings of the phone can change the code while a key is down. */
internal val KeyIn.id: Int get() = if (scan != 0) scan else -code

/**
 * Decides what each key means and answers whether it was ours.
 *
 * Letters are written when they go down. The only ones that wait are those pressed while Sym is down: until then
 * nobody knows whether Sym is held for a command or was tapped to search.
 */
internal class KeyRouter(
    private val deeds: KeyDeeds,
    private val moment: KeyMoment,
    private val timer: KeyTimer,
) {
    /** What is known of one key, down or not. */
    private class Press {
        var isDown = false
        var isOurs = false
        var downMs = NEVER
        var upMs = NEVER

        /** What Backspace does while it repeats. */
        var repeats = Repeats.NOTHING
    }

    private enum class Repeats { NOTHING, TEXT, LINE }

    private enum class Sticky { NONE, NEXT, WORD }

    private class Modifier(var bit: Int) {
        private val keys = ArrayList<Int>(2)
        var sticky = Sticky.NONE
        private var stickyBefore = Sticky.NONE
        var downMs = NEVER
            private set
        private var seenMs = NEVER
        private var isBitTold = false

        /** It did something while it was down, so letting it go means nothing. */
        var isUsed = false

        /** A character was written with it, so Backspace is there to correct that. */
        var hasWritten = false

        /** It was only brushed, or it is an AltGr. Then it does nothing until it is up. */
        var isSlip = false

        val isDown get() = keys.isNotEmpty()
        val isHeld get() = isDown && !isSlip

        operator fun contains(id: Int) = id in keys

        fun down(key: KeyIn) {
            if (!isDown) {
                downMs = key.timeMs
                isUsed = false
                hasWritten = false
                isSlip = false
                stickyBefore = sticky
            }
            if (key.id !in keys) keys += key.id
            isBitTold = key.meta and bit != 0
            seenMs = key.timeMs
        }

        fun up(id: Int) {
            keys.remove(id)
        }

        /** The key only bounced and is still down. */
        fun downAgain(id: Int) {
            if (id in keys) return
            keys += id
            sticky = stickyBefore
        }

        fun seen(timeMs: Long) {
            seenMs = timeMs
        }

        /** Asks [key] whether this one is still down. */
        fun isLost(key: KeyIn): Boolean {
            if (!isDown) return false
            if (isBitTold && key.meta and bit != 0) seenMs = key.timeMs
            // Space sits on the fingerprint sensor, which knows nothing of the other keys.
            if (isBitTold && key.code != KeyEvent.KEYCODE_SPACE) return key.meta and bit == 0
            return key.timeMs - seenMs > KeyTimes.LOST
        }

        fun letGo() = keys.clear()
    }

    /** A key pressed while Sym is down. */
    private class Waiting(val key: KeyIn, val press: Press, val shift: KeyShift, val isAlt: Boolean) {
        val dueMs = key.timeMs + if (key.code == KeyEvent.KEYCODE_SPACE) KeyTimes.TALK else KeyTimes.CHORD
    }

    private val presses = HashMap<Int, Press>()
    private val shift = Modifier(KeyEvent.META_SHIFT_ON)
    private val alt = Modifier(KeyEvent.META_ALT_ON)
    private val ctrl = Modifier(KeyEvent.META_CTRL_ON)
    private val sym = Modifier(KeyEvent.META_SYM_ON)
    private val modifiers = arrayOf(shift, alt, ctrl, sym)

    private val waiting = ArrayDeque<Waiting>()
    private var isSymAfterKey = false
    private var wasSpeakingAtSym = false
    private var wasLineOpenAtSym = false
    private var lastChord = 0

    /** When the present press of Sym opened the microphone. */
    private var talkMs = NEVER

    /** Sym was tapped right after a key. A key right after it would make that a slip. */
    private var tapDueMs = NEVER

    private var heldId = 0
    private var heldSign: String? = null
    private var holdDueMs = NEVER

    /** The letter that was changed because its key was held, and when. Its up can be on the way since before that. */
    private var changedId = 0
    private var changedMs = NEVER

    /** When the last key went down that wrote something, and the last one of any use. */
    private var lastWrittenMs = NEVER
    private var isAfterSpace = false
    private var lastKeyMs = NEVER
    private var lastWordMs = NEVER

    /** The cursor was moved in the empty line. The next key is for the text again. */
    private var isLineUsedToMove = false

    private var shownMark: KeyMark? = null
    private var isShownLocked = false

    private var stopTimer: (() -> Unit)? = null
    private var timerDueMs = NEVER

    /** True if the key was ours. An up is answered as its down was. */
    fun onKey(key: KeyIn): Boolean {
        if (moment.field == KeyFieldKind.NONE) forget()
        settle(key.timeMs)
        checkChanged(key)
        val isOurs = when {
            !key.isDown -> up(key)
            key.repeat > 0 -> repeat(key)
            else -> down(key)
        }
        showWaiting()
        setTimer(key.timeMs)
        return isOurs
    }

    fun onSwipe(swipe: Swipe, timeMs: Long) {
        settle(timeMs)
        dropHold()
        if (tapDueMs != NEVER) tap()
        if (sym.isDown) sym.isUsed = true
        val field = moment.field
        if (field != KeyFieldKind.NONE && !moment.isSpeaking) {
            useSticky(isWordEnd = swipe == Swipe.RIGHT)
            if (isInLine()) {
                deeds.line(
                    when (swipe) {
                        Swipe.LEFT -> LineEvent.Clear
                        Swipe.RIGHT -> LineEvent.Take
                        Swipe.UP -> LineEvent.KeepLetters
                        Swipe.DOWN -> LineEvent.Next
                    }
                )
            } else if (field != KeyFieldKind.KEYS) {
                when (swipe) {
                    Swipe.LEFT -> deeds.deleteWord()
                    Swipe.RIGHT -> deeds.space(timeMs)
                    Swipe.UP -> deeds.takeBack()
                    Swipe.DOWN -> deeds.next()
                }
            }
        }
        showWaiting()
        setTimer(timeMs)
    }

    /** A thumb slides over the keys while the line is open and empty. */
    fun onSlide(chars: Int, lines: Int) {
        if (!moment.isLineOpen || !moment.isLineEmpty) return
        isLineUsedToMove = true
        deeds.cursor(chars, lines)
    }

    /** The focus changed. Keys that are down keep their answer, but do nothing any more. */
    fun forget() {
        for (press in presses.values) press.repeats = Repeats.NOTHING
        for (modifier in modifiers) {
            modifier.letGo()
            modifier.sticky = Sticky.NONE
        }
        waiting.clear()
        dropHold()
        changedMs = NEVER
        tapDueMs = NEVER
        talkMs = NEVER
        lastWrittenMs = NEVER
        lastKeyMs = NEVER
        isLineUsedToMove = false
        setTimer(0)
        showWaiting()
    }

    // --- Down, repeat, up

    private fun down(key: KeyIn): Boolean {
        val press = presses.getOrPut(key.id) { Press() }
        val field = moment.field
        val isBounce = field != KeyFieldKind.NONE && isBounce(key, press)
        press.isDown = true
        if (isBounce) {
            press.isOurs = true
            bounced(key)
            return true
        }
        press.downMs = key.timeMs
        press.repeats = Repeats.NOTHING
        // If something goes wrong now, the app gets the key.
        press.isOurs = false
        dropHold()
        if (field != KeyFieldKind.NONE) press.isOurs = pressed(key, press, field)
        return press.isOurs
    }

    private fun isBounce(key: KeyIn, press: Press): Boolean {
        if (!key.isBuiltIn || !isWriting(key) && !isShift(key.code) && !isAlt(key) && !isSym(key)) return false
        return key.timeMs - press.downMs < KeyTimes.BOUNCE_AFTER_DOWN ||
            !press.isDown && key.timeMs - press.upMs < KeyTimes.BOUNCE_AFTER_UP
    }

    /** The key never went up. For a letter that changes nothing. */
    private fun bounced(key: KeyIn) {
        when {
            isShift(key.code) -> shift.downAgain(key.id)
            isAlt(key) -> alt.downAgain(key.id)
            isSym(key) && !sym.isDown -> {
                sym.downAgain(key.id)
                sym.isUsed = true
            }
        }
    }

    private fun repeat(key: KeyIn): Boolean {
        val press = presses.getOrPut(key.id) { Press() }
        if (!press.isDown) {
            // It went down in another field.
            press.isDown = true
            press.isOurs = when {
                isSym(key) -> moment.field != KeyFieldKind.NONE
                isShift(key.code) || isAlt(key) || isWriting(key) -> key.isBuiltIn && ownsKeys(moment.field)
                else -> false
            }
            press.repeats = Repeats.NOTHING
            return press.isOurs
        }
        for (modifier in modifiers) if (key.id in modifier) modifier.seen(key.timeMs)
        if (key.code == KeyEvent.KEYCODE_DEL) repeatBackspace(key, press)
        return press.isOurs
    }

    private fun up(key: KeyIn): Boolean {
        val press = presses[key.id]
        // It went down before we were there.
        if (press == null || !press.isDown) return false
        press.isDown = false
        press.upMs = key.timeMs
        if (key.id == heldId) dropHold()
        when (key.id) {
            in shift -> letGo(shift, key)
            in alt -> letGo(alt, key)
            in ctrl -> ctrl.up(key.id)
            in sym -> symUp(key)
            else -> {
                if (isWriting(key)) findLost(key)
                val chord = waiting.firstOrNull { it.press === press }
                // The up of Space is not certain to come, so it says nothing.
                if (chord != null && key.code != KeyEvent.KEYCODE_SPACE) {
                    waiting.remove(chord)
                    if (!key.isCancelled) command(chord.key, key.timeMs)
                }
            }
        }
        return press.isOurs
    }

    private fun pressed(key: KeyIn, press: Press, field: KeyFieldKind): Boolean {
        when {
            isRecent(key) -> return false
            isShift(key.code) -> return modifierDown(shift, key, field)
            isSym(key) -> {
                symDown(key)
                return true
            }
            isAlt(key) -> return modifierDown(alt, key, field)
            isCtrl(key.code) -> {
                ctrl.down(key)
                return false
            }
            key.code == KeyEvent.KEYCODE_BACK -> return back()
        }
        if (endsWord(key)) return forApp()
        if (!isWriting(key)) return false

        findLost(key)
        // Sym was hit between two letters.
        tapDueMs = NEVER
        if (ctrl.isDown) {
            // The phone made another key Ctrl, but the letter does not say so. The app would take it for text.
            forApp()
            deeds.ctrl(key)
            return true
        }
        val howShift = shiftFor(key)
        if (key.isBuiltIn && alt.isDown && key.timeMs - alt.downMs < KeyTimes.ALT_BRUSH) alt.isSlip = true
        val isAltGr = isAltGr(key)
        val isAlt = isAltGr || isAltFor(key)
        shift.isUsed = shift.isUsed || key.code != KeyEvent.KEYCODE_SPACE
        alt.isUsed = true
        useSticky(isWordEnd = key.code == KeyEvent.KEYCODE_SPACE || isEnter(key.code))

        val sinceMs = key.timeMs - lastKeyMs
        lastKeyMs = key.timeMs
        if (sym.isHeld) {
            sym.isSlip = isAltGr || isSymSlip(key, sinceMs)
            if (!sym.isSlip) {
                waiting += Waiting(key, press, howShift, isAlt)
                return true
            }
            if (waiting.isNotEmpty()) {
                // A key that goes to the app could overtake what is written first.
                writeWaiting()
                return write(key, press = null, howShift, isAlt)
            }
        }
        return write(key, press, howShift, isAlt)
    }

    /** Whether Sym was not meant when [key] went down, [sinceMs] after the key before it. */
    private fun isSymSlip(key: KeyIn, sinceMs: Long): Boolean {
        val heldMs = key.timeMs - sym.downMs
        if (key.isBuiltIn && heldMs < KeyTimes.BRUSH) return true
        // What was sent cannot be taken back.
        if (isEnter(key.code)) return heldMs < KeyTimes.SEND || sinceMs < KeyTimes.SEND_PAUSE
        val firstMs = waiting.firstOrNull()?.key?.timeMs ?: key.timeMs
        return isCharacter(key) && isSymAfterKey && firstMs - sym.downMs < KeyTimes.SLIP
    }

    /** Terminals get their keys as they are. */
    private fun ownsKeys(field: KeyFieldKind) =
        field != KeyFieldKind.NONE && (field != KeyFieldKind.KEYS || moment.isLineOpen)

    private fun back(): Boolean {
        tapDueMs = NEVER
        isLineUsedToMove = false
        when {
            moment.isLineOpen -> deeds.line(LineEvent.Close)
            moment.isSpeaking -> deeds.dropSpeech()
            else -> return false
        }
        return true
    }

    /** Ends whatever is going on, because the next key is the app's. */
    private fun forApp(): Boolean {
        tapDueMs = NEVER
        writeWaiting()
        for (modifier in modifiers) modifier.isUsed = true
        useSticky(isWordEnd = true)
        isLineUsedToMove = false
        if (moment.isLineOpen) deeds.line(LineEvent.Close)
        if (moment.isSpeaking) deeds.talk(false)
        return false
    }

    // --- Shift and Alt

    private fun modifierDown(modifier: Modifier, key: KeyIn, field: KeyFieldKind): Boolean {
        modifier.down(key)
        if (sym.isDown) modifier.isUsed = true
        // After a space it comes early for the next key, and so does Shift after anything.
        if (modifier === alt) alt.isSlip = isBrushed(key) && !isAfterSpace
        // Apps select text with a real Shift and the arrows.
        return key.isBuiltIn && (field != KeyFieldKind.KEYS || moment.isLineOpen)
    }

    private fun letGo(modifier: Modifier, key: KeyIn) {
        modifier.up(key.id)
        if (modifier.isDown || modifier.isUsed || modifier.isSlip || key.isCancelled) return
        if (key.timeMs - modifier.downMs >= KeyTimes.TAP || moment.isSpeaking || !ownsKeys(moment.field)) return
        modifier.sticky = when (modifier.sticky) {
            Sticky.NONE -> Sticky.NEXT
            Sticky.NEXT -> Sticky.WORD
            Sticky.WORD -> Sticky.NONE
        }
        when {
            modifier === shift -> alt.sticky = Sticky.NONE
            shift.sticky == Sticky.NEXT -> shift.sticky = Sticky.NONE
        }
    }

    private fun useSticky(isWordEnd: Boolean) {
        if (isWordEnd || shift.sticky == Sticky.NEXT) shift.sticky = Sticky.NONE
        if (isWordEnd || alt.sticky == Sticky.NEXT) alt.sticky = Sticky.NONE
    }

    private fun shiftFor(key: KeyIn) = when {
        shift.isDown || !key.isBuiltIn && key.meta and KeyEvent.META_SHIFT_ON != 0 -> KeyShift.HELD
        shift.sticky == Sticky.NEXT -> KeyShift.NEXT_ONLY
        shift.sticky == Sticky.WORD || !key.isBuiltIn && key.meta and KeyEvent.META_CAPS_LOCK_ON != 0 -> KeyShift.WHOLE_WORD
        else -> KeyShift.NONE
    }

    /** For Backspace a waiting Alt is not enough: a word is more than a letter. */
    private fun isAltFor(key: KeyIn) = alt.isHeld || alt.sticky != Sticky.NONE && key.code != KeyEvent.KEYCODE_DEL ||
        !key.isBuiltIn && key.meta and KeyEvent.META_ALT_LEFT_ON != 0

    private fun findLost(key: KeyIn) {
        for (modifier in modifiers) {
            if (!modifier.isLost(key)) continue
            modifier.letGo()
            if (modifier !== sym) continue
            talkMs = NEVER
            writeWaiting()
        }
    }

    private fun showWaiting() {
        val by = if (alt.sticky != Sticky.NONE) alt else shift
        val mark = if (by.sticky == Sticky.NONE) null else if (by === alt) KeyMark.ALT else KeyMark.SHIFT
        val isLocked = by.sticky == Sticky.WORD
        if (mark == shownMark && isLocked == isShownLocked) return
        shownMark = mark
        isShownLocked = isLocked
        deeds.waiting(mark, isLocked)
    }

    // --- Sym

    private fun symDown(key: KeyIn) {
        // Its last up got lost.
        if (sym.isDown) writeWaiting()
        sym.letGo()
        if (tapDueMs != NEVER) tap()
        sym.bit = if (key.code == KeyEvent.KEYCODE_ALT_RIGHT) KeyEvent.META_ALT_RIGHT_ON else KeyEvent.META_SYM_ON
        sym.down(key)
        shift.isUsed = true
        alt.isUsed = true
        isSymAfterKey = key.timeMs - lastWrittenMs < KeyTimes.SLIP
        sym.isSlip = isBrushed(key)
        wasSpeakingAtSym = moment.isSpeaking
        wasLineOpenAtSym = moment.isLineOpen
        lastChord = 0
        talkMs = NEVER
    }

    /** [modifier] went down together with the last key that wrote something. */
    private fun isBrushed(modifier: KeyIn) = modifier.isBuiltIn && modifier.timeMs - lastWrittenMs < KeyTimes.BRUSH

    private fun symUp(key: KeyIn) {
        sym.up(key.id)
        val isTap = !sym.isUsed && !sym.isSlip && !key.isCancelled && key.timeMs - sym.downMs < KeyTimes.TAP
        val first = waiting.firstOrNull()?.key
        when {
            talkMs != NEVER -> {
                if (key.timeMs - talkMs >= KeyTimes.HANDS_FREE && moment.isSpeaking) deeds.talk(false)
                talkMs = NEVER
            }
            first == null -> when {
                !isTap -> {}
                isSymAfterKey && key.timeMs - sym.downMs < KeyTimes.SLIP -> tapDueMs = sym.downMs + KeyTimes.SLIP
                else -> tap()
            }
            key.isCancelled || isSymAfterKey && first.timeMs - sym.downMs < KeyTimes.SLIP -> {}
            // Nobody searches for these. The fingers only left in the wrong order.
            isEnter(first.code) || first.code == KeyEvent.KEYCODE_DEL -> command(waiting.removeFirst().key, key.timeMs)
            // Sym was brushed on the way to Space.
            first.code == KeyEvent.KEYCODE_SPACE -> {}
            isTap -> tap()
            // Held too long for a tap. After "select all" a letter would replace everything.
            !sym.isUsed || lastChord == KeyEvent.KEYCODE_A && moment.field != KeyFieldKind.KEYS -> commandWaiting(key.timeMs)
        }
        writeWaiting()
    }

    private fun tap() {
        tapDueMs = NEVER
        useSticky(isWordEnd = true)
        when {
            // What it was meant for can be over by now.
            wasSpeakingAtSym -> if (moment.isSpeaking) deeds.talk(false)
            moment.isSpeaking || wasLineOpenAtSym != moment.isLineOpen -> {}
            wasLineOpenAtSym -> deeds.line(LineEvent.KeepLetters)
            else -> deeds.line(LineEvent.Open)
        }
        isLineUsedToMove = false
    }

    private fun writeWaiting() {
        while (true) {
            val next = waiting.removeFirstOrNull() ?: return
            write(next.key, press = null, next.shift, next.isAlt)
        }
    }

    private fun commandWaiting(timeMs: Long) {
        while (waiting.isNotEmpty() && isCharacter(waiting.first().key)) command(waiting.removeFirst().key, timeMs)
    }

    /** Sym and [key]. */
    private fun command(key: KeyIn, timeMs: Long) {
        sym.isUsed = true
        lastChord = key.code
        if (moment.isSpeaking) return
        if (isInLine()) {
            when {
                key.code == KeyEvent.KEYCODE_Z -> deeds.line(LineEvent.KeepLetters)
                key.code == KeyEvent.KEYCODE_N -> deeds.line(LineEvent.Next)
                key.code == KeyEvent.KEYCODE_DEL -> deeds.line(LineEvent.Clear)
                key.code == KeyEvent.KEYCODE_SPACE -> {
                    deeds.line(LineEvent.Close)
                    startTalk(timeMs)
                }
            }
            return
        }
        val isRaw = moment.field == KeyFieldKind.KEYS
        when {
            key.code == KeyEvent.KEYCODE_SPACE -> startTalk(timeMs)
            isEnter(key.code) -> deeds.enter(EnterKind.SEND)
            isRaw -> deeds.ctrl(key)
            key.code == KeyEvent.KEYCODE_DEL -> deeds.deleteWord()
            key.code == KeyEvent.KEYCODE_Z -> deeds.takeBack(undoKey = key)
            key.code == KeyEvent.KEYCODE_N -> deeds.next()
            else -> deeds.ctrl(key)
        }
    }

    private fun startTalk(timeMs: Long) {
        useSticky(isWordEnd = true)
        talkMs = timeMs
        deeds.talk(true)
    }

    // --- Writing

    /** The line, if it takes letters now. */
    private fun isInLine(): Boolean {
        if (!moment.isLineOpen) return false
        if (!isLineUsedToMove || !moment.isLineEmpty) return true
        isLineUsedToMove = false
        deeds.line(LineEvent.Close)
        return false
    }

    /** [press] is null if the key went down some time ago. Then it cannot go to the app any more. */
    private fun write(key: KeyIn, press: Press?, howShift: KeyShift, isAlt: Boolean): Boolean {
        lastWrittenMs = key.timeMs
        isAfterSpace = key.code == KeyEvent.KEYCODE_SPACE
        val isInLine = isInLine()
        val isRaw = moment.field == KeyFieldKind.KEYS && press != null
        when {
            key.code == KeyEvent.KEYCODE_DEL -> when {
                isInLine && moment.isLineEmpty -> deeds.line(LineEvent.Close)
                isInLine -> {
                    press?.repeats = Repeats.LINE
                    deeds.line(LineEvent.Delete)
                }
                moment.isSpeaking -> deeds.dropSpeech()
                isRaw -> return false
                isAlt && !alt.hasWritten -> deeds.deleteWord()
                else -> {
                    press?.repeats = Repeats.TEXT
                    deeds.backspace(isRepeat = false)
                }
            }
            isEnter(key.code) -> {
                val isNewLine = howShift == KeyShift.HELD || howShift == KeyShift.NEXT_ONLY
                when {
                    isInLine -> if (!isNewLine) deeds.line(LineEvent.Take)
                    moment.isSpeaking -> if (!isNewLine) deeds.talk(false)
                    isRaw -> return false
                    else -> deeds.enter(if (isNewLine) EnterKind.NEW_LINE else EnterKind.USUAL)
                }
            }
            key.code == KeyEvent.KEYCODE_SPACE -> when {
                isInLine -> deeds.line(LineEvent.Take)
                moment.isSpeaking -> deeds.talk(false)
                isRaw -> return false
                else -> deeds.space(key.timeMs)
            }
            else -> return writeCharacter(key, press, howShift, isAlt, isInLine, isRaw)
        }
        return true
    }

    private fun writeCharacter(
        key: KeyIn, press: Press?, howShift: KeyShift, isAlt: Boolean, isInLine: Boolean, isRaw: Boolean,
    ): Boolean {
        val isNumber = moment.field == KeyFieldKind.NUMBER && key.isBuiltIn && !isInLine
        val isSign = (isAlt || isNumber) && key.alt > ' '.code
        val char = if (isSign) key.alt else key.plain
        if (isInLine) {
            deeds.line(LineEvent.Type(string(if (howShift == KeyShift.NONE) char else Character.toUpperCase(char))))
            return true
        }
        val wasSpeaking = moment.isSpeaking
        if (wasSpeaking) {
            deeds.talk(false)
        } else if (isRaw) {
            return false
        }
        // With AltGr a key has a second letter.
        if (isAlt && alt.isHeld) alt.hasWritten = true
        if (isSign && !isAltGr(key) || !Character.isLetter(char) || char > Char.MAX_VALUE.code) {
            deeds.sign(string(char))
            return true
        }
        val isFirst = moment.isWordEmpty
        deeds.letter(Character.toLowerCase(char).toChar(), key.timeMs, howShift)
        if (press != null && !wasSpeaking && key.isBuiltIn && moment.field == KeyFieldKind.TEXT) hold(key, howShift, isFirst)
        return true
    }

    private fun string(char: Int) =
        if (char <= Char.MAX_VALUE.code) char.toChar().toString() else String(Character.toChars(char))

    private fun repeatBackspace(key: KeyIn, press: Press) {
        when (press.repeats) {
            Repeats.NOTHING -> {}
            Repeats.LINE -> if (moment.isLineOpen && !moment.isLineEmpty) deeds.line(LineEvent.Delete)
            Repeats.TEXT -> when {
                moment.isLineOpen || moment.isSpeaking -> press.repeats = Repeats.NOTHING
                key.repeat <= KeyTimes.LETTER_REPEATS -> deeds.backspace(isRepeat = true)
                key.timeMs - lastWordMs >= KeyTimes.NEXT_WORD -> {
                    lastWordMs = key.timeMs
                    deeds.deleteWord()
                }
            }
        }
    }

    private fun hold(key: KeyIn, howShift: KeyShift, isFirst: Boolean) {
        val sign = when (moment.holdLetter) {
            HoldLetter.CAPITAL -> if (isFirst && howShift == KeyShift.NONE) null else return
            HoldLetter.SIGN -> if (key.alt > ' '.code) string(key.alt) else return
            HoldLetter.NOTHING -> return
        }
        heldId = key.id
        heldSign = sign
        holdDueMs = key.timeMs + KeyTimes.HOLD_LETTER
    }

    private fun checkChanged(key: KeyIn) {
        if (changedMs == NEVER || key.repeat > 0 || !key.isDown && key.id != changedId) return
        if (key.timeMs < changedMs) deeds.restoreHeldLetter()
        changedMs = NEVER
    }

    private fun dropHold() {
        holdDueMs = NEVER
        heldId = 0
    }

    // --- What happens without a key

    private fun nextDueMs(): Long {
        var due = NEVER
        if (holdDueMs != NEVER) due = holdDueMs
        if (tapDueMs != NEVER && (due == NEVER || tapDueMs < due)) due = tapDueMs
        for (chord in waiting) if (due == NEVER || chord.dueMs < due) due = chord.dueMs
        return due
    }

    /** Does all that was due until [timeMs], in its order. */
    private fun settle(timeMs: Long) {
        while (true) {
            val due = nextDueMs()
            if (due == NEVER || due > timeMs) return
            when (due) {
                holdDueMs -> {
                    changedId = heldId
                    dropHold()
                    if (!moment.isLineOpen && !moment.isSpeaking) {
                        changedMs = due
                        deeds.changeHeldLetter(heldSign)
                    }
                }
                tapDueMs -> tap()
                else -> {
                    val chord = waiting.first { it.dueMs == due }
                    waiting.remove(chord)
                    command(chord.key, due)
                }
            }
        }
    }

    private fun setTimer(nowMs: Long) {
        val due = nextDueMs()
        if (due == timerDueMs) return
        stopTimer?.invoke()
        stopTimer = null
        timerDueMs = due
        if (due == NEVER) return
        stopTimer = timer.after(maxOf(due - nowMs, 0)) {
            stopTimer = null
            timerDueMs = NEVER
            settle(due)
            showWaiting()
            setTimer(due)
        }
    }

    private companion object {
        /** Far in the past, but not so far that a difference overflows. */
        const val NEVER = Long.MIN_VALUE / 2
    }
}
