package dev.fluxkey.ime.keys

import android.hardware.input.InputManager
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import dev.fluxkey.ime.CrashGuard
import dev.fluxkey.ime.FluxKeyImeService
import dev.fluxkey.ime.FluxPrefs
import dev.fluxkey.ime.FluxThemes
import dev.fluxkey.ime.KeyboardCanvasView
import dev.fluxkey.ime.LetterCase
import dev.fluxkey.ime.MicPermissionActivity

/**
 * Typing on real keys, from their events to the bar at the lower edge of the screen. What happens to the text is up to [ime],
 * which does the same as for a finger on the glass.
 */
internal class KeysMode(private val ime: FluxKeyImeService, private val prefs: FluxPrefs) : KeyDeeds, KeyMoment, BarTaps {
    private val main = Handler(Looper.getMainLooper())
    private val timer = KeyTimer { ms, block ->
        // Once more at the end of the queue, so that keys which are there already come first.
        val then = Runnable { guarded(block) }
        val run = Runnable { main.post(then) }
        main.postDelayed(run, ms)
        val stop = {
            main.removeCallbacks(run)
            main.removeCallbacks(then)
        }
        stop
    }
    private val device = KeyDevice()
    private val router = KeyRouter(this, this, timer)
    private val swipes = PadSwipes(this, timer, router::onSwipe, router::onSlide)
    private val pad = PadSource(this, swipes, device::surface)
    private val line = FindLine(ime, prefs)
    private val signs by lazy { KeysSigns(ime, theme(), this) }
    val notices = BarNotices(safeSigns(), { prefs.showGhostHud }, ::offer)

    private val inputs = ime.getSystemService(InputManager::class.java)
    private val listener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = devicesChanged()
        override fun onInputDeviceRemoved(deviceId: Int) = devicesChanged()
        override fun onInputDeviceChanged(deviceId: Int) = devicesChanged()
    }

    /** Real keys are in use, and the bar takes the place of the keyboard on glass. */
    var isOn = false
        private set

    /** The bar has to be seen, or the glass because the user asked for it. */
    val isWanted: Boolean get() = isOn || device.hasGivenWay
    private val change = Runnable(::update)

    /** What the last word or sign could be as well. */
    private var offered: List<String> = emptyList()
    private var faultText = ""
    private var isUseKnown = false
    private var isSurfaceKnown = false
    private var askedMs = 0L

    /** The key pressed last belongs to the phone and not to another keyboard. */
    private var isOwnKey = true
    private var keyMs = 0L
    private var isClosed = false

    /** When the key for speech went down. */
    private var talkMs = 0L
    private var door: View? = null
    private var giveBack: (() -> Unit)? = null

    init {
        line.onChange = { sayLine() }
        inputs?.registerInputDeviceListener(listener, main)
        device.symKey = prefs.symKey
        isOn = device.isInUse
        if (isOn) line.prepare()
    }

    fun close() {
        isClosed = true
        inputs?.unregisterInputDeviceListener(listener)
        main.removeCallbacksAndMessages(null)
        openDoor(null)
        takeBackKey(false)
    }

    // ---- What comes in ----

    /** False if the app should have the key. */
    fun onKey(event: KeyEvent): Boolean {
        try {
            val key = device.read(event)
            isOwnKey = key.isBuiltIn
            keyMs = key.timeMs
            noteUse(key)
            if (key.code == KeyEvent.KEYCODE_DICTATE) return onTalkKey(key)
            if (!isOn && !device.isInUse && isNoneOfGlass(event)) return false
            swipes.onKey(key)
            if (router.onKey(key)) return true
            if (key.isDown && endsWord(key)) ime.endWordForApp()
            // The last words are still being written.
            if (key.code == KeyEvent.KEYCODE_BACK && key.isDown && isOn && ime.isDictating) {
                dropSpeech()
                return true
            }
        } catch (e: Exception) {
            failed(e)
        }
        return false
    }

    /** Back closes the glass, and what an app types is for the app. */
    private fun isNoneOfGlass(event: KeyEvent) = event.keyCode == KeyEvent.KEYCODE_BACK ||
        event.deviceId == KeyCharacterMap.VIRTUAL_KEYBOARD && event.scanCode == 0

    /** Both doors lead here. False if the app should have it, to scroll. */
    fun onMotion(event: MotionEvent): Boolean {
        if (!isOn) return false
        var isOurs = false
        guarded { isOurs = pad.onMotion(event) }
        if (pad.isSeen && !isSurfaceKnown) {
            isSurfaceKnown = true
            if (!prefs.keySurfaceSeen) prefs.keySurfaceSeen = true
        }
        return isOurs
    }

    /** Whether Back goes on to the app, though the bar is there. Before Android 17 the system may have asked us and nobody else. */
    fun leavesBack(event: KeyEvent): Boolean = event.keyCode == KeyEvent.KEYCODE_BACK && isOn && device.isBuiltInThere &&
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN || event.scanCode != 0)

    /** Holding it is speaking, and so is a tap until the next. */
    private fun onTalkKey(key: KeyIn): Boolean {
        if (field == KeyFieldKind.NONE) return false
        if (key.isDown && key.repeat == 0) {
            talkMs = if (isSpeaking) 0L else key.timeMs
            talk(!isSpeaking)
        } else if (!key.isDown && talkMs != 0L && key.timeMs - talkMs >= KeyTimes.HANDS_FREE) {
            if (isSpeaking) talk(false)
        }
        return true
    }

    private fun noteUse(key: KeyIn) {
        if (device.isInUse != isOn) main.post(change)
        if (isUseKnown || !device.isInUse || key.code !in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) return
        isUseKnown = true
        if (!prefs.realKeysUsed) prefs.realKeysUsed = true
    }

    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            failed(e)
        }
    }

    private fun failed(e: Exception) {
        CrashGuard.onKeyFailed(ime.applicationContext, e)
        runCatching { ime.endWordForApp() }
    }

    // ---- Glass or keys ----

    private fun devicesChanged() {
        device.devicesChanged()
        update()
    }

    /** The bar or the glass comes in. The word being typed stays open. */
    private fun update() {
        if (isClosed || device.isInUse == isOn) return
        isOn = !isOn
        if (isOn) line.prepare() else guarded { leave() }
        ime.onKeysChanged()
        updateBack()
    }

    private fun leave() {
        shutLine()
        signs.finishField()
        openDoor(null)
    }

    /** The cursor is elsewhere. */
    fun checkOffer() {
        if (isOn) signs.check()
    }

    /** Before the next letter the glass is there again. */
    private fun useGlass() {
        device.giveWay()
        update()
    }

    // ---- The field ----

    /** @param isSameVisit the user is still in the field. */
    fun startField(isSameVisit: Boolean) {
        if (!isSameVisit) forget()
        holdLetter = prefs.holdLetter
        device.symKey = prefs.symKey
        swipes.reach = prefs.keySwipePercent / 100f
        if (!isOn) return
        signs.isOn = prefs.showGhostHud
        signs.startField(theme(), ime.isPasswordField, isSameVisit)
        updateBack()
    }

    private fun forget() {
        router.forget()
        swipes.forget()
        shutLine()
    }

    fun finishField() {
        if (isClosed) return
        forget()
        if (isOn) signs.finishField()
        // The next field of a form follows at once.
        main.post {
            if (isClosed || ime.currentInputStarted) return@post
            device.fieldClosed()
            update()
        }
    }

    /** The bar is gone. Another keyboard has to say again that it is wanted, so a tap on the field brings the glass. */
    fun onHidden() {
        shutLine()
        if (isOn) signs.finishField()
        if (device.isBuiltInThere) return
        device.fieldClosed()
        main.post(change)
    }

    override val field: KeyFieldKind get() = ime.keyField
    override val isWordEmpty: Boolean get() = !ime.isWordOpen
    override val isLineOpen: Boolean get() = line.isOpen
    override val isLineEmpty: Boolean get() = line.isEmpty
    override val isSpeaking: Boolean get() = ime.isListening
    override var holdLetter = prefs.holdLetter
        private set

    // ---- The bar ----

    val bar: KeysBar get() = signs.bar

    /** What speech is written on. */
    val page: KeyboardCanvasView?
        get() = signs.page as KeyboardCanvasView?

    fun createBar(): KeysBar {
        if (signs.page == null) signs.page = KeyboardCanvasView(ime, prefs, ime).also {
            it.isPageOnly = true
            it.onPageGone = ::pageGone
        }
        val bar = signs.createBar(ime)
        applyTheme()
        return bar
    }

    /** The bar is on the screen. Some phones send what a thumb does on the keys only to the window. */
    fun onShown() {
        if (isOn) openDoor(ime.window?.window?.decorView)
        updateBack()
    }

    private fun openDoor(view: View?) {
        if (door === view) return
        door?.run {
            setOnGenericMotionListener(null)
            isFocusable = false
        }
        door = view?.apply {
            isFocusableInTouchMode = true
            requestFocus()
            setOnGenericMotionListener { _, event -> onMotion(event) }
        }
    }

    fun applyTheme() {
        if (!isOn) return
        signs.applyTheme(theme())
        page?.applyPrefs()
    }

    private fun theme() = FluxThemes.resolve(ime, prefs.themeId)

    /** From Android 17 on, Back is the app's while the bar rests. For another keyboard it closes the bar, as it does the glass. */
    private fun updateBack() {
        takeBackKey(isOn && !isClosed && (line.isOpen || ime.isDictating))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN) return
        val isResting = isOn && device.isBuiltInThere && !line.isOpen && !ime.isDictating
        ime.setBackDisposition(
            if (isResting) InputMethodService.BACK_DISPOSITION_ADJUST_NOTHING else InputMethodService.BACK_DISPOSITION_DEFAULT
        )
    }

    /** With gestures, Back would hide the bar without a word to us, though it is about the line or the speech. */
    private fun takeBackKey(isWanted: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || isWanted == (giveBack != null)) return
        giveBack?.invoke()
        giveBack = null
        if (!isWanted) return
        val dispatcher = ime.window?.window?.onBackInvokedDispatcher ?: return
        val onBack = OnBackInvokedCallback { guarded { if (line.isOpen) shutLine() else dropSpeech() } }
        dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, onBack)
        giveBack = { dispatcher.unregisterOnBackInvokedCallback(onBack) }
    }

    /** A sign that fails must not cost the letter that it is about. */
    private inline fun say(block: (Signs) -> Unit) {
        if (!isOn) return
        try {
            block(signs)
        } catch (e: Exception) {
            CrashGuard.onKeyFailed(ime.applicationContext, e)
        }
    }

    private fun safeSigns(): Signs = object : Signs {
        override fun changed(word: String, typed: String) = say { it.changed(word, typed) }
        override fun tookBack(word: String) = say { it.tookBack(word) }
        override fun deleted(text: String) = say { it.deleted(text) }
        override fun choices(words: List<String>) = say { it.choices(words) }
        override fun nextWord(word: String?) = say { it.nextWord(word) }
        override fun waiting(mark: KeyMark?, isLocked: Boolean) = say { it.waiting(mark, isLocked) }
        override fun line(state: LineState?) = say { it.line(state) }
        override fun settle() = say { it.settle() }
        override fun clear() = say { it.clear() }
        override fun fault(text: String) {
            faultText = text
            pageGone()
            say { it.fault(text) }
        }
    }

    private fun offer(words: List<String>) {
        offered = words
        say { it.choices(words) }
    }

    /** The first letter can come before the bar, or without it. */
    private fun show() {
        if (!device.isInUse || ime.isInputViewShown) return
        val now = SystemClock.uptimeMillis()
        if (now - askedMs < ASK_AGAIN_MS) return
        askedMs = now
        main.post { ime.requestShowSelf(0) }
    }

    // ---- What keys do ----

    /** The user goes on writing. */
    private fun write() {
        show()
        ime.endSpeech()
        say { it.clear() }
    }

    /** Another keyboard may be a scanner. */
    private fun isScanned(text: String) = !isOwnKey && ime.typeScanned(text, keyMs)

    override fun letter(char: Char, downMs: Long, shift: KeyShift) {
        if (isScanned(if (shift == KeyShift.NONE) "$char" else char.uppercase())) return
        write()
        val ownCase = if (shift == KeyShift.NONE) null else LetterCase.SHIFT
        ime.typeKey(char, downMs, ownCase, isShiftHeld = shift == KeyShift.HELD, isOwnKey)
    }

    override fun changeHeldLetter(sign: String?) = ime.changeHeldLetter(sign)
    override fun restoreHeldLetter() = ime.restoreHeldLetter()

    override fun sign(text: String) {
        if (isScanned(text)) return
        write()
        ime.onSymbolTap(text)
    }

    override fun space(downMs: Long) {
        if (isScanned(" ")) return
        write()
        ime.onSpaceTap(downMs)
    }

    override fun backspace(isRepeat: Boolean) {
        write()
        ime.onBackspaceTap()
    }

    override fun deleteWord() {
        write()
        ime.onSwipeLeftDeleteWord()
    }

    override fun enter(kind: EnterKind) {
        write()
        ime.onEnterKey(kind)
    }

    override fun next() {
        // Nobody could see what becomes of it.
        if (field == KeyFieldKind.PASSWORD) return
        ime.endSpeech()
        val siblings = ime.changeSign()
        if (siblings != null) offer(siblings) else ime.onSwipeDownCycle()
    }

    override fun takeBack(undoKey: KeyIn?) {
        ime.endSpeech()
        when {
            undoKey == null -> ime.onSwipeUpUndoOrLearn(null)
            !ime.takeBackNewest() -> ime.pressCtrl(undoKey)
        }
    }

    override fun ctrl(key: KeyIn) {
        ime.endSpeech()
        ime.pressCtrl(key)
    }

    override fun cursor(chars: Int, lines: Int) = ime.moveCursor(chars, lines)

    override fun waiting(mark: KeyMark?, isLocked: Boolean) = say { it.waiting(mark, isLocked) }

    // ---- Speech ----

    override fun talk(isOn: Boolean) {
        if (isOn) {
            show()
            ime.onVoiceKey()
        } else {
            ime.onVoiceDone()
        }
    }

    override fun dropSpeech() = ime.onVoiceCancel()

    fun openPage() {
        say {
            signs.isPageOpen = true
            page?.openVoice()
        }
        updateBack()
    }

    /** What was written leaves the page first, but not if nobody sees it. */
    fun closePage(isKept: Boolean) {
        say {
            page?.closeVoice(isKept)
            if (page?.isShown != true) signs.isPageOpen = false else main.postDelayed(leaving, PAGE_GONE_MS)
        }
        updateBack()
    }

    /** The user is somewhere else already. */
    fun leavePage() {
        page?.voicePanel?.leaveNow()
        pageGone()
    }

    private val leaving = Runnable(::pageGone)

    private fun pageGone() {
        main.removeCallbacks(leaving)
        if (!ime.isDictating) say { signs.isPageOpen = false }
    }

    // ---- The line ----

    override fun line(event: LineEvent) {
        if (!line.isOpen) {
            if (event is LineEvent.Open && device.hasGivenWay && device.isBuiltInThere && isOwnKey) {
                device.comeBack()
                update()
            }
            // Without the bar nobody could see it.
            if (!device.isInUse) return
            show()
            line.isPrivate = ime.isIncognitoField
            line.isSecret = ime.isPasswordField
        }
        if (event is LineEvent.Type) say { it.clear() }
        val text = line.on(event)
        if (text != null) insert(text)
        sayLine()
    }

    private fun shutLine() {
        if (!line.isOpen) return
        line.on(LineEvent.Close)
        sayLine()
    }

    private fun sayLine() {
        say { it.line(line.state) }
        updateBack()
    }

    private fun insert(text: String) {
        when (line.gift) {
            LineGift.LETTERS -> type(text)
            LineGift.EMOJI -> {
                write()
                ime.onEmojiSelected(text)
            }
            LineGift.SNIPPET -> {
                write()
                ime.insertSnippet(text)
            }
            LineGift.SIGN -> {
                write()
                if (text == "\t" && field == KeyFieldKind.KEYS) ime.pressTab() else ime.onSymbolTap(text)
            }
        }
    }

    /** As if it had been typed into the text. */
    private fun type(text: String) {
        // The engine takes keys that come at once for slips.
        var downMs = SystemClock.uptimeMillis() - (text.length - 1) * LETTER_MS
        for (code in text.codePoints()) {
            val lower = Character.toLowerCase(code)
            when {
                code == ' '.code -> space(downMs)
                Character.isLetter(code) && Character.isBmpCodePoint(code) ->
                    letter(lower.toChar(), downMs, if (code == lower) KeyShift.NONE else KeyShift.NEXT_ONLY)
                else -> sign(String(Character.toChars(code)))
            }
            downMs += LETTER_MS
        }
    }

    // ---- What a finger on the bar does ----

    override fun choice(index: Int) {
        val word = offered.getOrNull(index) ?: return
        val siblings = ime.changeSign(word)
        if (siblings != null) offer(siblings) else ime.choose(word)
    }

    override fun nextWord(word: String) = ime.insertNextWord()
    override fun takeBack() = takeBack(undoKey = null)
    override fun newest() = ime.newestAct
    override fun takesBack(act: Act) = ime.takesBack(act)
    override fun result(index: Int) = line(LineEvent.Pick(index))

    override fun fault() {
        if (faultText == MicPermissionActivity.ALLOW) MicPermissionActivity.ask(ime)
    }

    override fun empty(isHeld: Boolean) {
        if (isHeld || !device.isBuiltInThere) useGlass()
    }

    private companion object {
        const val ASK_AGAIN_MS = 1000L
        const val LETTER_MS = 150L

        /** It has always gone by then, whatever the drawing does. */
        const val PAGE_GONE_MS = 4000L
    }
}
