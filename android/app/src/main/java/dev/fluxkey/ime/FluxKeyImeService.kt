package dev.fluxkey.ime

import android.annotation.TargetApi
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.view.inputmethod.InputConnection
import dev.fluxkey.ime.keys.Act
import dev.fluxkey.ime.keys.EnterKind
import dev.fluxkey.ime.keys.Found
import dev.fluxkey.ime.keys.KeyFieldKind
import dev.fluxkey.ime.keys.KeyIn
import dev.fluxkey.ime.keys.KeysMode
import dev.fluxkey.ime.keys.Siblings
import dev.fluxkey.ime.keys.UndoLedger
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * FluxKey InputMethodService:
 * - Zero-IPC continuous typing fast path + API 31+ single-IPC surrounding text snapshots
 * - The language model works on its own thread, and Space waits a few milliseconds for it at most (see [LanguageModel])
 * - Editor-truth Double Space Period (timerless, NBSP-aware, immune to delayed onUpdateSelection)
 * - Exact IME insets (`onComputeInsets` + non-fullscreen) so host apps slide bottom inputs cleanly
 * - Instant down-touch haptics + Swipe Up over the last 10 changes ([UndoLedger]) + 12-slot backtracking lattice
 */
class FluxKeyImeService : InputMethodService(), KeyboardListener {

    private lateinit var prefs: FluxPrefs
    private lateinit var haptics: HapticsEngine
    private lateinit var clipboardMonitor: SmartClipboardMonitor
    private val icBridge = InputConnectionBridge()
    private val engine = NativeEngine()
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var keyboardView: KeyboardCanvasView? = null
    private var autofill: InlineAutofill? = null
    private val filledText = FilledText()
    private var activeRawWord = StringBuilder()
    private var midWordRawEdit = false
    private var assetsLoaded = false
    private lateinit var brainStore: BrainStore
    private lateinit var brain: BrainStore.Session
    private lateinit var model: LanguageModel
    private var nextWordWanted: Boolean? = null
    private var isKeyboardOpen = false

    /** The system has asked for something to show. */
    private var hasView = false
    private var lastConfig = Configuration()

    /** Typing on real keys. */
    internal lateinit var keys: KeysMode
    private val pill = PillNotices({ keyboardView }, { icBridge.isPasswordField })

    /** Where the user reads what the keyboard did. */
    internal var notices: Notices = pill

    /** What to record with. The tests have another one. */
    internal var microphone: () -> Microphone = { DeviceMicrophone(this) }
    private val voice = VoiceInput({ microphone() }, VoiceEvents())
    /** Null unless the user is dictating. */
    private var dictation: DictatedText? = null

    /** What [dictation] says so far, for a view that comes later. */
    private var spoken = ""
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = onHiddenWhileDictating()
    }

    private var internalEditDepth = 0
    private var lastInternalEditMs = 0L
    private var lastTrackedCursor = -1
    private var contextEpoch = 0L
    private val tmpLoc = IntArray(2)

    private val ledger = UndoLedger()

    /** The text up to the cursor after the last deletion or Swipe Up, and the [contextEpoch] for which that counts. */
    private var ownPlace = ""
    private var ownPlaceEpoch = -1L

    /** Swipe Down right after a Swipe Up puts it back: the [contextEpoch] for which that counts. */
    private var undoneEpoch = -1L

    /** The same for each Swipe Up that only taught or ended a word, and how much the [ledger] had undone before it. */
    private val putWordsBack = ArrayList<Pair<Int, (InputConnection) -> Boolean>>()

    /** The [contextEpoch] when the keys left the screen or the field was opened without them. Below 0 once they are there. */
    private var hiddenEpoch = -1L

    /** A word that the user kept, and whether its capitals are theirs. It is learned once the next one is finished. */
    private var keptWord: Pair<String, Boolean>? = null

    /** The keyboard itself gave the word being typed its capital. */
    private var isCapitalAuto = false

    /** The letter typed last, and how things stood before it. */
    private class LastLetter(
        val char: Char,
        val push: (LetterCase) -> String,
        val action: LastAction,
        val mark: MarkSpacing?,
        val autoShift: ShiftMode?,
    ) {
        var case = LetterCase.LOWER
        val written: String get() = if (case == LetterCase.LOWER) char.toString() else char.uppercase()

        /** The [contextEpoch] for which it is the last thing that happened. */
        var epoch = -1L
    }
    private var lastLetter: LastLetter? = null

    /** Puts back the letter that was changed because its key was held, and the [contextEpoch] for which that counts. */
    private var restoreLetter: ((InputConnection) -> Unit)? = null
    private var changedEpoch = -1L

    /** How many letters of the word being typed came from another keyboard, one after the other faster than anybody types. */
    private var scannedLetters = 0
    private var scannedMs = 0L

    /** The last characters from another keyboard that came like that, whatever they are. */
    private val scan = StringBuilder()

    /** The sign typed last if it has siblings, and the [contextEpoch] for which it is the last thing that happened. */
    private var lastSign = ""
    private var signEpoch = -1L

    /** Enter went to the app as a key, and until the next letter nobody knows whether the text has it already. */
    private var hasSentEnter = false

    private sealed class HudAction {
        data object None : HudAction()
        data object CycleCandidate : HudAction()
        data object Undo : HudAction()
        data class PasteClipboard(val text: String) : HudAction()
        data class InsertNextWord(val word: String) : HudAction()
    }
    private var currentHudAction: HudAction = HudAction.None

    private sealed class LastAction {
        data object None : LastAction()
        data class CommittedWord(
            var currentWord: String,
            val rawLiteral: String,
            val trailing: String,
            /** This commit changed the word before. */
            val changedBefore: Boolean = false,
            /** The word before was joined to this one, or one of them got a letter of the other. */
            val merged: Boolean = false,
            /** It is as it was typed. */
            var isAsTyped: Boolean = false,
            /** The user swiped down until it was so. */
            var isChosen: Boolean = false,
        ) : LastAction()
        data class Punctuation(
            var currentPunct: String,
            var cycleIdx: Int,
            val isFromDoubleSpace: Boolean,
            /** If the keyboard put a space after it by itself: the text up to there, see [InputConnectionBridge.readPlace]. */
            var ownSpace: String? = null,
            /** The user has pressed Space since. */
            var spaceSwallowed: Boolean = false,
            /** The word that it ended. */
            val word: CommittedWord? = null,
        ) : LastAction()
        /** The user typed a space in a literal field. */
        data object LiteralSpace : LastAction()
        /** The keyboard put a space after this closing bracket, quote or percent sign by itself. */
        data class OwnSpace(val place: String) : LastAction()
        /** The keyboard took back the space after a period. The text ends with [now] and a space. */
        data class JoinedWord(val now: String) : LastAction()
        /** The text ends with the dictated [text], which took the place of the selected text [replaced]. */
        data class Dictation(val text: String, val replaced: String) : LastAction()
    }

    private var lastAction: LastAction = LastAction.None
    // Editor-truth Double Space guard: suppressed ONLY right after reverting `. ` or an external cursor move.
    private var suppressDoubleSpaceOnce: Boolean = false
    /** The last mark with a space from the keyboard after it. Only [currentMark] knows if it still counts. */
    private var markSpacing: MarkSpacing? = null
    /** The word being typed stays as it is: it belongs to an address, an abbreviation or a smiley. */
    private var isWordLiteral = false
    /** The word being typed began right in front of a letter. */
    private var isInFrontOfWord = false
    /** Where the word being typed begins, if the app has told. */
    private var composingStart = -1
    // True right after committing a trailing space so Tap #1 of the next word skips all read IPCs!
    private var knownAtCleanWordBoundary: Boolean = false
    private var hasUserSnippets: Boolean = false
    /** The view only shows it. */
    private var shift = ShiftMode.ONE_SHOT
    // Whether the keyboard itself turned the one-shot shift on.
    private var shiftIsAuto: Boolean = true

    companion object {
        private const val CONTEXT = 96

        /** So long are two words that one sign can change. */
        private const val CHANGED = 40

        /** So much text is the same only in one place. */
        private const val ANCHOR = 32

        /** A barcode scanner types like a keyboard, only faster than any hand, and what it types is no misspelt word. */
        private const val SCANNER_MS = 25L
        private const val SCANNED_WORD = 3

        /** From this character on it cannot have been anything else. */
        private const val SCANNED = 5
        private val SENTENCE_ENDS = setOf(".", "!", "?")
        private val NO_WORD = Regex("[^\\p{L}\\p{N}']+")
        private val PUNCT_CYCLE = listOf(".", ",", "?", "!", "...", ":", ";", "-")

        /** What changes when the user opens a physical keyboard, or only wakes its light. */
        private const val KEYBOARD_CHANGES =
            ActivityInfo.CONFIG_KEYBOARD or ActivityInfo.CONFIG_KEYBOARD_HIDDEN or ActivityInfo.CONFIG_NAVIGATION
    }

    private inline fun <T> withInternalEdit(block: () -> T): T {
        internalEditDepth++
        lastInternalEditMs = SystemClock.uptimeMillis()
        return try {
            block()
        } finally {
            lastInternalEditMs = SystemClock.uptimeMillis()
            internalEditDepth = (internalEditDepth - 1).coerceAtLeast(0)
            filledText.onOwnEdit(currentInputConnection)
        }
    }

    override fun onCreate() {
        super.onCreate()
        CrashGuard.onKeyboardCreated(applicationContext)
        lastConfig = Configuration(resources.configuration)
        prefs = FluxPrefs(this, forKeyboard = true)
        haptics = HapticsEngine(this).apply { enabled = prefs.hapticsEnabled }
        clipboardMonitor = SmartClipboardMonitor(this, onCopied = { mainHandler.post(::onCopied) }) { prefs.clipboardGhost }.apply { start() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) autofill = InlineAutofill(this, prefs, ::onAutofillPicked)
        model = LanguageModel(applicationContext, prefs, engine, onChecked = ::sayWhatIsOff)
        keys = KeysMode(this, prefs)
        if (keys.isOn) notices = keys.notices
        brainStore = BrainStore.get(this)
        brain = brainStore.openSession(engine)
        brainStore.attachLive(brain) { loadBrainAsync() }
        loadEngineAssetsAsync()
    }

    override fun onDestroy() {
        endDictationNow()
        voice.close()
        keys.close()
        clipboardMonitor.stop()
        autofill?.onKeyboardHidden()
        mainHandler.removeCallbacksAndMessages(null)
        // Saved right here: a job queued behind a model load could run too late.
        learnLastWords()
        brain.save()
        brainStore.detachLive(brain)
        ioExecutor.shutdown()
        // This still ends the input, which calls the engine. Once closing has begun, such a call would wait for a load.
        super.onDestroy()
        model.close()
        CrashGuard.onKeyboardDestroyed(applicationContext)
    }

    /**
     * Android 14 to 17 send nothing but UI_HIDDEN and BACKGROUND. UI_HIDDEN can come each time the keyboard closes. That
     * is too often to load the model again, and most of it is file pages that the system can drop by itself.
     */
    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level == TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_BACKGROUND) {
            model.free()
            voice.free()
        }
    }

    override fun onCreateInputView(): View {
        CrashGuard.onKeyboardOpening(applicationContext)
        hasView = true
        if (keys.isOn) return keys.createBar()
        val view = KeyboardCanvasView(this, prefs, this)
        keyboardView = view
        view.setShift(shift)
        // The phone was turned meanwhile.
        if (dictation != null) {
            view.openVoice()
            showVoiceSoFar()
        }
        return view
    }

    private fun showVoiceSoFar() {
        val panel = voicePage?.voicePanel ?: return
        panel.text = spoken
        panel.isFinishing = voice.state == VoiceInput.State.FINISHING
    }

    override fun setInputView(view: View) =
        super.setInputView(autofill?.wrap(view) ?: view)

    @TargetApi(Build.VERSION_CODES.R)
    override fun onCreateInlineSuggestionsRequest(uiExtras: Bundle): InlineSuggestionsRequest? =
        autofill?.createRequest(uiExtras)

    @TargetApi(Build.VERSION_CODES.R)
    override fun onInlineSuggestionsResponse(response: InlineSuggestionsResponse): Boolean {
        autofill?.onResponse(response)
        return autofill != null
    }

    /** The password manager is about to replace the text, here and maybe in other fields. */
    private fun onAutofillPicked() {
        haptics.tap()
        filledText.onPicked(currentInputConnection)
        forgetWord()
    }

    private fun onAutofillArrived(cursor: Int) {
        forgetWord()
        suppressDoubleSpaceOnce = true
        lastTrackedCursor = cursor
        setContext("")
        refreshAutoShift()
    }

    private fun forgetWord() {
        dropDictation()
        withInternalEdit { currentInputConnection?.finishComposingText() }
        // The next report is not an echo of our own edit.
        lastInternalEditMs = 0L
        activeRawWord.clear()
        midWordRawEdit = false
        forgetActs()
        engine.clearWord()
        engine.discardPendingObs()
        lastAction = LastAction.None
        knownAtCleanWordBoundary = false
        contextEpoch++
        if (currentHudAction !is HudAction.PasteClipboard) {
            currentHudAction = HudAction.None
            notices.clear()
        }
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        val view = (if (keys.isOn) keys.bar else keyboardView) ?: return
        if (view.visibility == View.VISIBLE && view.height > 0) {
            ((view.parent as? InlineSuggestionHost) ?: view).getLocationInWindow(tmpLoc)
            outInsets.contentTopInsets = tmpLoc[1]
            outInsets.visibleTopInsets = tmpLoc[1]
            outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_VISIBLE
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        val changes = newConfig.diff(lastConfig)
        lastConfig = Configuration(newConfig)
        if (changes != 0 && changes and KEYBOARD_CHANGES.inv() == 0) {
            // The system would make a new view and start the input again, in the middle of a word, whatever method.xml says.
            checkIsWanted()
            return
        }
        super.onConfigurationChanged(newConfig)
        engine.setLandscape(newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE)
        // Live-sync Auto Dark/Light, Material You Monet palette, and foldable/tablet split layout!
        keyboardView?.applyPrefs()
        keys.applyTheme()
    }

    private var showFlags = 0

    /** The system leaves the keyboard on glass out while there is a physical one, but the bar belongs to it. */
    override fun onEvaluateInputViewShown(): Boolean = super.onEvaluateInputViewShown() || keys.isWanted

    override fun onShowInputRequested(flags: Int, configChange: Boolean): Boolean {
        showFlags = flags
        return super.onShowInputRequested(flags, configChange) || keys.isWanted
    }

    /** With a physical keyboard, the user may not want the one on the screen. The system asks that only when it starts over. */
    private fun checkIsWanted() {
        if (!isShowInputRequested) return
        if (onShowInputRequested(showFlags, true)) updateInputViewShown() else requestHideSelf(0)
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        withInternalEdit { currentInputConnection?.finishComposingText() }
        activeRawWord.clear()
        setUpField(attribute, restarting, isShown = false)
        hiddenEpoch = contextEpoch
    }

    /**
     * Everything that depends on the field. A physical key can come before the keyboard [isShown], or without it, so the
     * field has to be ready after the first of both calls. What was typed in between stays as it is.
     */
    private fun setUpField(info: EditorInfo?, restarting: Boolean, isShown: Boolean) {
        val before = icBridge.readContextBeforeCursor(currentInputConnection, CONTEXT)
        val isTypedOn = isShown && !restarting && hiddenEpoch in 0 until contextEpoch
        hiddenEpoch = -1L
        hasSentEnter = false
        val goesOn = isShown && activeRawWord.isNotEmpty() && before.endsWith(activeRawWord) ||
            isTypedOn && activeRawWord.isEmpty() && (isEchoOfLastAction(before) || isOwnPlace(before))
        // Some apps start the input anew after each change.
        val isOwn = restarting && !icBridge.isPasswordField && isOwnPlace(before)
        startField(info, sameVisit = isShown || restarting)
        keys.startField(isSameVisit = isShown || restarting)
        val isSamePlace = isOwn && !icBridge.isPasswordField
        if (!isShown) {
            keepDictating(restarting)
            if (!restarting) autofill?.onFieldChanged()
            filledText.onInputStarted(info, icBridge.isPasswordField, restarting, lastTrackedCursor, currentInputConnection)
        }
        if (!goesOn && !isSamePlace) learnLastWords()
        engine.setAppPackage(icBridge.currentPackage)
        engine.setIncognito(icBridge.isIncognitoField)
        engine.setLandscape(resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
        engine.setOneHandedMode(prefs.oneHandedMode)
        syncSnippetsToEngine()
        if (brain.needsLoad) loadBrainAsync()

        if (!goesOn) {
            currentHudAction = HudAction.None
            engine.clearWord()
            activeRawWord.clear()
            midWordRawEdit = false
            isInFrontOfWord = false
            suppressDoubleSpaceOnce = false
            knownAtCleanWordBoundary = false
            lastTrackedCursor = info?.initialSelStart ?: -1
            if (!isSamePlace) forgetLastAction(restarting || isTypedOn, before)
            setContext(before)
            contextEpoch++
            if (restarting) keepLastKey(before)
            if (isSamePlace) {
                if (undoneEpoch == ownPlaceEpoch) undoneEpoch = contextEpoch
                ownPlaceEpoch = contextEpoch
            }
        }

        setUpView(isShown, startsOver = isShown && !restarting)
        if (!goesOn) setAutoShiftFromText(before)
    }

    /** @param startsOver the letters are there again, whatever keys were seen last. */
    private fun setUpView(isShown: Boolean, startsOver: Boolean) {
        val mode = when (icBridge.fieldKind) {
            FieldKind.NUMBER, FieldKind.PHONE -> KeyboardMode.NUMPAD
            else -> KeyboardMode.QWERTY
        }
        val kv = keyboardView ?: return
        if (isShown) kv.applyPrefs()
        kv.setActiveAppPackage(icBridge.currentPackage)
        kv.setFieldContext(icBridge.fieldKind, icBridge.isIncognitoField, icBridge.isTextMasked)
        kv.enterLabel = icBridge.actionLabel
        if (startsOver || kv.mode == KeyboardMode.NUMPAD || mode == KeyboardMode.NUMPAD) kv.setMode(mode)
    }

    /** In the same field, the user can still undo it. */
    private fun forgetLastAction(isSameField: Boolean, before: String) {
        // The app has sent the text.
        if (before.isEmpty() && !isOwnPlace(before)) ledger.onNewLine()
        if (!isSameField || icBridge.isPasswordField) forgetActs() else forgetActsUnlessNear(before)
        if (!isSameField || lastAction !is LastAction.Dictation || !isEchoOfLastAction(before)) lastAction = LastAction.None
    }

    private fun startField(info: EditorInfo?, sameVisit: Boolean) {
        icBridge.onStartInput(info, prefs.correctEverywhere, sameVisit, currentInputConnection, prefs::wantsCorrections)
        if (icBridge.recheckLearnedProse(currentInputConnection)) rememberField(null)
        updateNextWordWanted()
        setUpVoice()
    }

    private fun setUpVoice() {
        val view = voicePage ?: return
        view.hasVoiceKey = mayDictate
        view.canDictate = mayDictate && SpeechEngine.provider(applicationContext) != null
    }

    private fun mayShowNextWord() =
        prefs.nextWordGhost && prefs.showGhostHud && !icBridge.isRawField && !icBridge.isIncognitoField

    /** Keeps the model from working for a chip that would not be shown. */
    private fun updateNextWordWanted() {
        val wanted = mayShowNextWord()
        if (wanted != nextWordWanted) engine.setNextWordWanted(wanted)
        nextWordWanted = wanted
    }

    /** Never for private fields: they have no key. */
    private fun rememberField(wantsCorrections: Boolean?) {
        icBridge.fieldKey?.let { prefs.rememberField(it, wantsCorrections) }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        CrashGuard.onKeyboardShown(applicationContext)
        AutoBackup.onTyping()
        haptics.enabled = prefs.hapticsEnabled
        autofill?.applyTheme()
        setUpField(info, restarting, isShown = true)
        model.onKeyboardShown()
        if (prefs.debugXray) keyboardView?.updateXrayGaussians(engine.debugGaussians())
        isKeyboardOpen = true
        keys.onShown()
        offerPaste()
        sayWhatIsOff()
    }

    /** A chip for an OTP or text that was copied in the last 60 seconds. */
    private fun offerPaste() {
        if (!prefs.clipboardGhost || icBridge.isIncognitoField || keys.isOn) return
        val chip = clipboardMonitor.getFreshChip() ?: return
        currentHudAction = HudAction.PasteClipboard(chip.pasteText)
        notices.offerPaste(chip.displayLabel, chip.isOtp)
    }

    /** Something was copied, maybe from the message above the field. */
    private fun onCopied() {
        if (!isKeyboardOpen || activeRawWord.isNotEmpty()) return
        // A correction that can still be undone comes first.
        if (!notices.isShowing || currentHudAction is HudAction.PasteClipboard) offerPaste()
    }

    /** Once per crash. The guard may stop the model only after the keyboard has opened. */
    private fun sayWhatIsOff() {
        if (!isKeyboardOpen) return
        val notice = CrashGuard.notice(applicationContext) ?: return
        currentHudAction = HudAction.None
        notices.message(notice, 6000L)
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        val composingLost = activeRawWord.isNotEmpty() && candidatesStart < 0
        if (filledText.hasArrived(currentInputConnection, newSelStart, composingLost)) {
            onAutofillArrived(newSelStart)
            return
        }
        val now = SystemClock.uptimeMillis()

        val mayBeOurEdit = internalEditDepth > 0 || (now - lastInternalEditMs) < 240L
        dictation?.let { dictated ->
            val ic = currentInputConnection
            if (mayBeOurEdit || ic != null && dictated.isThere(ic)) {
                // Within the time of an echo as well: that is how an app answers which changes the text by itself. The
                // report can also be older than the composing text. Then this does no harm.
                if (candidatesStart < 0) dictated.composingLost = true
                lastTrackedCursor = newSelStart
                return
            }
            // The user has moved on, or the app has sent the text.
            dropDictation()
        }
        val fieldClearedToStart = newSelStart == 0 && newSelEnd == 0 && oldSelStart > 0 && when {
            // The app emptied the field (Send) while a word was composing. Read it to be sure that this is
            // not the late echo of an earlier edit.
            activeRawWord.isNotEmpty() ->
                candidatesStart < 0 && icBridge.readContextBeforeCursor(currentInputConnection, 1).isEmpty()
            // Swipe Left deleted the first word: keep it on the undo stack.
            else -> !(mayBeOurEdit && ownPlaceEpoch == contextEpoch && ownPlace.isEmpty())
        }
        // The app changed the word under the keyboard's hands, for example its capitals. A late report of an older edit has
        // another place.
        val wordTakenOver = composingLost && newSelStart == newSelEnd && composingStart >= 0 &&
            newSelStart == composingStart + activeRawWord.length &&
            icBridge.readContextBeforeCursor(currentInputConnection, activeRawWord.length).equals(activeRawWord.toString(), true)
        if (activeRawWord.isEmpty()) composingStart = -1 else if (candidatesStart >= 0) composingStart = candidatesStart
        if (!fieldClearedToStart && !wordTakenOver && mayBeOurEdit) {
            lastTrackedCursor = newSelStart
            return
        }

        val composingIntact = activeRawWord.isNotEmpty() &&
            candidatesStart >= 0 &&
            newSelStart == newSelEnd &&
            // Anywhere else in the word, the next letter has to go to the cursor, not to the end.
            newSelEnd == candidatesEnd
        if (composingIntact) {
            lastTrackedCursor = newSelStart
            return
        }

        val selectionRangeActive = newSelStart != newSelEnd
        val cursorMovedExternally = newSelStart != lastTrackedCursor || selectionRangeActive
        val composingBroken = activeRawWord.isNotEmpty() && !composingIntact

        if (cursorMovedExternally || composingBroken || fieldClearedToStart) {
            hasSentEnter = false
            val snap = icBridge.getSurroundingSnapshot(currentInputConnection, 96, 1)
            val before = snap?.before ?: ""
            val afterWordChar = snap?.after?.firstOrNull()?.let { it.isLetter() || it == '\'' } == true
            val cursorDelta = newSelStart - lastTrackedCursor

            // Guard against delayed selection echoes from WebViews/Chrome/Compose arriving >240ms after
            // our own Space/word/punctuation commit: require plausible forward delta and no word right after!
            if (!selectionRangeActive &&
                !fieldClearedToStart &&
                activeRawWord.isEmpty() &&
                !composingBroken &&
                // In front of a word, only the exact place tells our own space from a tap.
                (!afterWordChar || ownSpace() != null) &&
                (lastTrackedCursor < 0 || cursorDelta in -4..32 || lastAction is LastAction.Dictation && cursorDelta > 0) &&
                isEchoOfLastAction(before)
            ) {
                lastTrackedCursor = newSelStart
                return
            }
            if (!selectionRangeActive && activeRawWord.isEmpty() && isOwnPlace(before)) {
                lastTrackedCursor = newSelStart
                return
            }

            withInternalEdit { currentInputConnection?.finishComposingText() }
            activeRawWord.clear()
            midWordRawEdit = false
            isInFrontOfWord = false
            // The app has sent the text.
            if (fieldClearedToStart) ledger.onNewLine()
            forgetActsUnlessNear(before)
            // The user is done with it. If the cursor is still behind it, this is only a late report.
            if (keptWord?.let { isBehindWord(before, it.first) } == false) learnKeptWord()
            engine.clearWord()
            engine.discardPendingObs()
            lastAction = LastAction.None
            if (currentHudAction !is HudAction.PasteClipboard) {
                if (currentHudAction != HudAction.None) notices.clear() else keys.checkOffer()
                currentHudAction = HudAction.None
            }
            suppressDoubleSpaceOnce = true
            knownAtCleanWordBoundary = false
            contextEpoch++
            keepLastKey(before)
            setContext(before)
            syncLastActionFromText(before, showHud = false)
            setAutoShiftFromText(before)
        }
        lastTrackedCursor = newSelStart
    }

    /**
     * The app reports late what was typed, or starts anew after each change, and [contextEpoch] has just gone on for that. If
     * [before] still ends with the last letter or sign, nothing has come after it.
     */
    private fun keepLastKey(before: String) {
        val isLast = { epoch: Long, text: String -> epoch == contextEpoch - 1 && before.endsWith(text, ignoreCase = true) }
        lastLetter?.let { if (isLast(it.epoch, it.char.toString())) it.epoch = contextEpoch }
        if (isLast(signEpoch, lastSign)) signEpoch = contextEpoch
    }

    /** After a move that may only be the late report of what was typed. The change is still there in [before]. */
    private fun forgetActsUnlessNear(before: String) {
        if (!ledger.isNear(before, isWhole = before.length < CONTEXT)) forgetActs()
    }

    private fun forgetActs() {
        ledger.clear()
        putWordsBack.clear()
        learnKeptWord()
    }

    /** Nothing has happened since a deletion or a Swipe Up, and the text up to the cursor is as it was then. */
    private fun isOwnPlace(before: String) = ownPlaceEpoch == contextEpoch && icBridge.isPlace(before, ownPlace)

    private fun rememberPlace(before: String) {
        ownPlace = before.takeLast(UndoLedger.PLACE)
        ownPlaceEpoch = contextEpoch
    }

    private fun isEchoOfLastAction(before: String): Boolean {
        if (before.isEmpty()) return false
        ownSpace()?.let { return icBridge.isPlace(before, it) }
        currentMark()?.place?.let { return icBridge.isPlace(before, it) }
        return when (val act = lastAction) {
            is LastAction.CommittedWord ->
                icBridge.endsWithSpaceAware(before, act.currentWord + act.trailing)
            is LastAction.Punctuation ->
                icBridge.endsWithSpaceAware(before, "${act.currentPunct} ") ||
                    icBridge.endsWithSpaceAware(before, act.currentPunct)
            LastAction.LiteralSpace -> icBridge.endsWithSpaceAware(before, " ")
            is LastAction.JoinedWord -> icBridge.endsWithSpaceAware(before, "${act.now} ")
            is LastAction.Dictation -> icBridge.endsWithSpaceAware(before, act.text.takeLast(before.length))
            else -> false
        }
    }

    override fun onFinishInput() {
        val wasDictating = dictation != null
        endDictationNow()
        // Whoever types next is in another field, and does not look for a button of the page.
        if (wasDictating) leaveVoice()
        keys.finishField()
        withInternalEdit { currentInputConnection?.finishComposingText() }
        activeRawWord.clear()
        midWordRawEdit = false
        forgetActs()
        engine.clearWord()
        learnLastWords()
        lastAction = LastAction.None
        currentHudAction = HudAction.None
        suppressDoubleSpaceOnce = false
        knownAtCleanWordBoundary = false
        super.onFinishInput()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        if (finishingInput) {
            endDictationNow()
        } else {
            onHiddenWhileDictating()
            keys.onHidden()
        }
        isKeyboardOpen = false
        if (activeRawWord.isNotEmpty()) {
            withInternalEdit { currentInputConnection?.finishComposingText() }
            activeRawWord.clear()
            engine.clearWord()
        }
        midWordRawEdit = false
        knownAtCleanWordBoundary = false
        if (finishingInput) autofill?.onFieldChanged() else autofill?.onKeyboardHidden()
        // The last word has survived once the keyboard closes: learn it before saving.
        learnLastWords()
        runCatching { ioExecutor.execute { brain.save() } }
        AutoBackup.onTypingEnded(this)
        model.onKeyboardHidden()
        hiddenEpoch = contextEpoch
        super.onFinishInputView(finishingInput)
        // That has ended the composing text. The app may not say so before the final text is there.
        if (!finishingInput) dictation?.composingLost = true
    }

    override fun onModeChanged(newMode: KeyboardMode) {
        // Keep active composing word alive across QWERTY <-> Symbols so mid-word apostrophes (`don't`)
        // never break composing! Only flush composing when opening the Emoji picker.
        if (newMode == KeyboardMode.EMOJI && activeRawWord.isNotEmpty()) {
            withInternalEdit { currentInputConnection?.finishComposingText() }
            activeRawWord.clear()
            engine.clearWord()
            rereadContext()
        }
        if (newMode == KeyboardMode.EMOJI) {
            midWordRawEdit = false
            // What comes next still needs a space.
            if (lastAction !is LastAction.Dictation) lastAction = LastAction.None
            currentHudAction = HudAction.None
            knownAtCleanWordBoundary = false
        }
        // The next sign can be on another page than the mark before it.
        val mark = currentMark()?.takeIf { newMode != KeyboardMode.EMOJI }
        contextEpoch++
        mark?.epoch = contextEpoch
        if (newMode == KeyboardMode.QWERTY && activeRawWord.isEmpty() && !knownAtCleanWordBoundary) {
            refreshAutoShift()
        }
    }

    override fun onOneHandedModeChanged(mode: Int) {
        engine.setOneHandedMode(mode)
        autofill?.onDockChanged()
    }

    /** Instant tactile click the exact millisecond glass meets finger (~2 ms vs ~65 ms on ACTION_UP)! */
    override fun onKeyTouchDown() {
        haptics.tap()
    }

    override fun onLetterTap(
        normX: Float,
        normY: Float,
        timestampMs: Long,
        touchMajor: Float,
        touchMinor: Float,
        orientation: Float,
        fallbackChar: Char,
    ) {
        typeLetter(fallbackChar, timestampMs) { case ->
            engine.pushTap(normX, normY, timestampMs, touchMajor, touchMinor, orientation, case).first
        }
    }

    /**
     * A letter from any source. If it is not one of a to z, the engine does not get it, and the word stays as it is typed.
     *
     * @param char in lower case.
     * @param ownCase the case it was typed in, if the source knows. Otherwise the shift key decides, which may have turned
     * itself on.
     * @param isByHand a scanner that calls itself a keyboard cannot have sent it.
     * @param push gives the letter to the engine and returns the word so far. Not every letter gets there.
     */
    internal fun typeLetter(
        char: Char, timeMs: Long, ownCase: LetterCase? = null, isByHand: Boolean = true, push: (LetterCase) -> String,
    ) {
        val ic = currentInputConnection ?: return
        scannedLetters = when {
            isByHand -> 0
            activeRawWord.isEmpty() -> 1
            // [typeScanned] has just seen this one.
            scannedLetters > 0 && scan.length > 1 -> scannedLetters + 1
            else -> 0
        }
        if (dictation != null) endDictationNow()
        val letter = LastLetter(char, push, lastAction, currentMark(), shift.takeIf { shiftIsAuto })
        letter.case = writeLetter(ic, char, timeMs, ownCase, push)
        lastLetter = letter.also { it.epoch = contextEpoch }
    }

    /** The letter that was just written becomes a capital, or [sign] instead of it. Not if anything has happened since. */
    internal fun changeHeldLetter(sign: String? = null) {
        val ic = currentInputConnection ?: return
        val letter = lastLetter?.takeIf { it.epoch == contextEpoch } ?: return
        lastLetter = null
        val mark = currentMark()
        contextEpoch++
        val open = activeRawWord.toString()
        if (sign != null) {
            val before = icBridge.readContextBeforeCursor(ic, CONTEXT)
            restoreLetter = { restoreText(it, before, open) }
        } else if (open.isEmpty()) {
            restoreLetter = { icBridge.replaceBeforeCursor(it, letter.char.uppercase(), letter.written, "") }
        } else {
            val wasCapitalAuto = isCapitalAuto
            restoreLetter = {
                engine.popTap()
                showTypedWord(it, currentMark(), letter.push(letter.case))
                isCapitalAuto = wasCapitalAuto
            }
        }
        if (open.isEmpty()) {
            val new = if (sign == null) letter.char.uppercase() else ""
            if (!withInternalEdit { icBridge.replaceBeforeCursor(ic, letter.char.toString(), new, "") }) return
        } else {
            val (rest, _) = engine.popTap()
            if (sign == null && open.length == 1) isCapitalAuto = false
            showTypedWord(ic, mark, if (sign == null) letter.push(LetterCase.SHIFT) else rest)
        }
        haptics.tap()
        changedEpoch = contextEpoch
        if (sign == null) return
        if (activeRawWord.isEmpty()) {
            // As if there had been no letter.
            lastAction = letter.action
            markSpacing = letter.mark?.also { it.epoch = contextEpoch }
            letter.autoShift?.let(::setShift)
        }
        onSymbolTap(sign)
        changedEpoch = contextEpoch
    }

    /** Takes [changeHeldLetter] back. Not if anything has happened since. */
    internal fun restoreHeldLetter() {
        val ic = currentInputConnection ?: return
        val restore = restoreLetter?.takeIf { changedEpoch == contextEpoch } ?: return
        restoreLetter = null
        withInternalEdit { restore(ic) }
    }

    /** The text before the cursor is [before] again, which ended with the word being typed, [open]. */
    private fun restoreText(ic: InputConnection, before: String, open: String) {
        val now = icBridge.readContextBeforeCursor(ic, CONTEXT)
        val settled = before.dropLast(open.length)
        // Both are the end of the text and can begin in different places. What is the least that has changed?
        val isWhole = before.length < CONTEXT && now.length < CONTEXT
        val (from, changed) = (0..minOf(settled.length, CHANGED)).mapNotNull { cut ->
            val same = settled.dropLast(cut)
            val end = when {
                isWhole -> if (now.startsWith(same)) same.length else return@mapNotNull null
                same.length < ANCHOR -> return@mapNotNull null
                else -> now.lastIndexOf(same.takeLast(ANCHOR)).takeIf { it >= 0 }?.plus(ANCHOR) ?: return@mapNotNull null
            }
            same.length to now.substring(end)
        }.minByOrNull { (from, changed) -> changed.length - from } ?: return
        if (!icBridge.replaceBeforeCursor(ic, changed, settled.substring(from), open)) return
        contextEpoch++
        lastAction = LastAction.None
        currentHudAction = HudAction.None
        markSpacing = null
        if (open.isNotEmpty()) continueWord(open, before.dropLast(open.length), SystemClock.uptimeMillis())
        knownAtCleanWordBoundary = false
        setAutoShiftKnown(false)
    }

    /** Returns the case that it was written in. */
    private fun writeLetter(
        ic: InputConnection, char: Char, timeMs: Long, ownCase: LetterCase?, push: (LetterCase) -> String,
    ): LetterCase {
        var letterCase = ownCase ?: when {
            shift == ShiftMode.LOWER -> LetterCase.LOWER
            icBridge.capsEveryLetter || shift == ShiftMode.ONE_SHOT && shiftIsAuto -> LetterCase.AUTO
            else -> LetterCase.SHIFT
        }
        if (lastAction is LastAction.Dictation) separateFromDictation(ic)
        // Two capitalized words can be a name.
        if (lastAction == LastAction.LiteralSpace && letterCase == LetterCase.LOWER) startCorrectingProse(ic)
        val mark = currentMark()
        lastAction = LastAction.None
        suppressDoubleSpaceOnce = false
        contextEpoch++

        if (currentHudAction is HudAction.PasteClipboard || currentHudAction is HudAction.InsertNextWord) notices.clear()
        currentHudAction = HudAction.None

        consumeOneShotShift()
        if (icBridge.isRawField) {
            knownAtCleanWordBoundary = false
            withInternalEdit { ic.commitText((if (letterCase == LetterCase.LOWER) char else char.uppercaseChar()).toString(), 1) }
            return letterCase
        }
        if (char !in 'a'..'z') {
            if (activeRawWord.isNotEmpty()) commitAsTyped(ic, appendSpace = false)
            markSpacing = null
            midWordRawEdit = true
        }
        if (activeRawWord.isEmpty()) {
            isWordLiteral = false
            composingStart = -1
            mark?.isAutoCapital = letterCase == LetterCase.AUTO
        }

        // Zero-IPC continuous typing fast path: right after a Space/commit, skip all surrounding-text
        // reads! Otherwise use ONE single API 31+ `getSurroundingSnapshot` call (1 IPC instead of 4!).
        if (activeRawWord.isEmpty() && !midWordRawEdit && !knownAtCleanWordBoundary) {
            var snap = icBridge.getSurroundingSnapshot(ic, 96, 1)
            // The app has not come to the Enter yet. What stands there is the line before.
            if (hasSentEnter && snap?.before?.lastOrNull()?.isLetterOrDigit() == true) snap = null
            hasSentEnter = false
            isInFrontOfWord = snap?.after?.firstOrNull()?.let { it.isLetter() || it == '\'' } == true
            val isBehindWord = snap?.before?.lastOrNull()?.let { it.isLetterOrDigit() || it == '\'' } == true
            if (isInFrontOfWord && isBehindWord ||
                snap != null && (filledText.isContinuedAfter(snap.before) || continuesAddress(snap.before) ||
                    icBridge.endsWithForeignWord(snap.before) || isBehindWord && icBridge.endsWithMarkedWord(ic, snap.before))
            ) {
                midWordRawEdit = true
                engine.discardPendingObs()
            } else if (isBehindWord && snap!!.before.takeLastWhile { it.isLetterOrDigit() || it == '\'' }.any { it.isDigit() }) {
                // `2nd`, `10mg`: only as typed.
                midWordRawEdit = true
                engine.discardPendingObs()
                if (letterCase == LetterCase.AUTO && !icBridge.capsEveryLetter) letterCase = LetterCase.LOWER
            } else if (snap != null) {
                val reattached = withInternalEdit { icBridge.pullTrailingWordPrefixFromSnapshot(ic, snap) }
                if (reattached != null) {
                    val (prefix, precedingContext) = reattached
                    continueWord(prefix, precedingContext, timeMs)
                    // Left over from where the cursor was before.
                    if (letterCase == LetterCase.AUTO && !icBridge.capsEveryLetter) letterCase = LetterCase.LOWER
                } else if (!filledText.isActive) {
                    // An earlier line is not part of the sentence. On a new line the engine knows more than this.
                    val line = snap.before.substringAfterLast('\n')
                    if (line.isNotBlank()) setContext(line)
                }
            }
        }

        knownAtCleanWordBoundary = false
        val typedChar = if (letterCase == LetterCase.LOWER) char else char.uppercaseChar()

        if (midWordRawEdit) {
            withInternalEdit { ic.commitText(typedChar.toString(), 1) }
            return letterCase
        }

        if (activeRawWord.isEmpty()) isCapitalAuto = letterCase == LetterCase.AUTO
        val raw = push(letterCase)
        if (raw.isEmpty()) {
            // The engine is unusable. Keep the keyboard typing.
            activeRawWord.clear()
            withInternalEdit {
                ic.finishComposingText()
                ic.commitText(typedChar.toString(), 1)
            }
            return letterCase
        }
        showTypedWord(ic, mark, raw)
        return letterCase
    }

    /** [mark] is from before this key, see [currentMark]. */
    private fun showTypedWord(ic: InputConnection, mark: MarkSpacing?, raw: String) {
        val shown = when {
            mark == null || !respace(ic, mark, mark.useWith(raw), raw) -> raw
            else -> mark.shown(raw, mark.use)
        }
        activeRawWord.setLength(0)
        activeRawWord.append(shown)
        withInternalEdit { icBridge.setComposing(ic, shown) }
    }

    /**
     * Changes the spaces around [mark] if it turns out to be something else. The word being typed becomes [raw]. Returns
     * false if the text is not what the keyboard thinks.
     */
    private fun respace(ic: InputConnection, mark: MarkSpacing, use: MarkUse, raw: String): Boolean {
        mark.epoch = contextEpoch
        if (use != mark.use) {
            val done = withInternalEdit {
                icBridge.replaceBeforeCursor(ic, mark.textFor(mark.use) + activeRawWord, mark.textFor(use), mark.shown(raw, use))
            }
            if (!done) {
                markSpacing = null
                isWordLiteral = false
                return false
            }
            mark.use = use
        }
        isWordLiteral = use != MarkUse.PUNCTUATION
        return true
    }

    /** The mark right before what is being typed, if the space after it is still only the keyboard's idea. */
    private fun currentMark(): MarkSpacing? = markSpacing?.takeIf { it.epoch == contextEpoch }

    /** The next letter goes to [prefix], which was in the text already and is composing now. */
    private fun continueWord(prefix: String, precedingContext: String, nowMs: Long) {
        // What the keyboard did to that word is over: the user is changing it.
        noteChangedBehind(precedingContext, isWhole = precedingContext.length + prefix.length < CONTEXT)
        // Seeding tells the engine's own part the same, but not the model.
        setContext(precedingContext)
        engine.seedPrefix(prefix, precedingContext, nowMs)
        activeRawWord.setLength(0)
        activeRawWord.append(prefix)
        isWordLiteral = false
        isCapitalAuto = false
    }

    /** Turns correction on in a literal field once the user is clearly writing a sentence, and remembers that. */
    private fun startCorrectingProse(ic: InputConnection) {
        // A field that a password manager fills is for a login, even if there is a space in it.
        if (filledText.isActive) return
        val before = icBridge.switchToProse(ic) ?: return
        engine.clearWord()
        engine.discardPendingObs()
        setContext(before.takeLast(96))
        rememberField(true)
    }

    /** The user took a correction back. In a field that was only guessed to be prose, too many of those end it. */
    private fun noteReverted() {
        if (!icBridge.reverts.reverted() || !icBridge.isLearnedProse) return
        rememberField(false)
        icBridge.switchToLiteral()
        // From here on, letters go in as they are.
        if (activeRawWord.isNotEmpty()) endWordAsTyped()
        refreshAutoShift()
        notices.message("Autocorrect off here", 1800L)
    }

    /**
     * For a field that was only guessed to be prose: the user is about to type something that belongs to program code.
     * The word before it stays as it is.
     */
    private fun stopCorrectingCode(ic: InputConnection) {
        withInternalEdit { ic.finishComposingText() }
        activeRawWord.clear()
        engine.clearWord()
        engine.discardPendingObs()
        rememberField(null)
        icBridge.forgetProse()
        refreshAutoShift()
    }

    /** Where the cursor stood after a space that the keyboard added by itself, if that was the last thing to happen. */
    private fun ownSpace(): String? = when (val act = lastAction) {
        is LastAction.Punctuation -> act.ownSpace
        is LastAction.OwnSpace -> act.place
        else -> null
    }

    /**
     * Many people press Space after a punctuation mark out of habit, but the keyboard has already put one there.
     * Returns true if this press is that one. The press after it counts again.
     */
    private fun swallowHabitSpace(ic: InputConnection): Boolean {
        val place = ownSpace() ?: return false
        val act = lastAction as? LastAction.Punctuation
        if (act?.spaceSwallowed == true) return false
        // The mark itself stays the last action, for Swipe Down and Swipe Up.
        if (act != null) act.spaceSwallowed = true else lastAction = LastAction.None
        // [lastAction] says what the user did last. The app may have changed the text or moved the cursor all the same.
        return icBridge.isAtPlace(ic, place)
    }

    /** True for a "." that follows a period and a space or two. It would make ".." or ". .". */
    private fun isSecondPeriod(ic: InputConnection): Boolean {
        if (activeRawWord.isNotEmpty() || icBridge.isRawField) return false
        val act = lastAction as? LastAction.Punctuation
        val place = act?.ownSpace
        if (act != null && place != null && act.currentPunct == "." && (act.isFromDoubleSpace || act.spaceSwallowed) &&
            icBridge.isAtPlace(ic, place)
        ) {
            // This period counts as typed by hand now, so one more makes "..".
            ledger.changeSentenceEnd(null)
            lastAction = act.copy(isFromDoubleSpace = false, spaceSwallowed = false)
            return true
        }
        if (lastAction != LastAction.None) return false
        val snap = icBridge.getSurroundingSnapshot(ic, 3, 0)
        if (snap?.hasSelection == false && icBridge.endsWithSpaceAware(snap.before, ".  ")) {
            lastAction = LastAction.Punctuation(".", 0, isFromDoubleSpace = false)
            return true
        }
        return false
    }

    override fun onSpaceTap(timestampMs: Long) {
        handleCommitSpaceOrDoubleSpace(timestampMs)
    }

    override fun onSwipeRightSpace(timestampMs: Long) {
        handleCommitSpaceOrDoubleSpace(timestampMs)
    }

    private fun handleCommitSpaceOrDoubleSpace(timestampMs: Long) {
        val ic = currentInputConnection ?: return

        if (swallowHabitSpace(ic)) {
            markSpacing = null
            suppressDoubleSpaceOnce = false
            returnToQwertyIfInSymbols()
            return
        }

        currentMark()?.let {
            // "to do:[ ]" and "at 5 p.m.- yes": no smiley and no range.
            if (activeRawWord.isEmpty() && (it.signs == "[" || it.mark == '.' && it.signs == "-")) respace(ic, it, MarkUse.PUNCTUATION, "")
            if (activeRawWord.isEmpty()) isWordLiteral = false
        }

        if (midWordRawEdit) {
            midWordRawEdit = false
            withInternalEdit { ic.commitText(" ", 1) }
            suppressDoubleSpaceOnce = false
            // Still may have letters right after cursor (`hel |lo`), so re-check on next tap!
            knownAtCleanWordBoundary = false
            lastAction = LastAction.None
            contextEpoch++
            setAutoShiftKnown(false)
            returnToQwertyIfInSymbols()
            return
        }

        if (activeRawWord.isNotEmpty()) {
            commitCurrentWord(appendSpace = true, trailing = " ", nowMs = timestampMs)
            suppressDoubleSpaceOnce = false
            knownAtCleanWordBoundary = true
            returnToQwertyIfInSymbols()
            return
        }

        if (hasUserSnippets && !knownAtCleanWordBoundary && !icBridge.isPasswordField) {
            val snippetHit = withInternalEdit {
                icBridge.tryExpandTrailingSnippet(ic) { if (filledText.startsToken(it)) null else engine.expandSnippet(it) }
            }
            if (snippetHit != null) {
                haptics.autocorrect()
                suppressDoubleSpaceOnce = false
                knownAtCleanWordBoundary = true
                lastAction = LastAction.None
                currentHudAction = HudAction.None
                contextEpoch++
                rereadContext()
                setAutoShiftKnown(false)
                val canTakeBack = noteSnippet(ic, snippetHit.first, snippetHit.second, " ", " ")
                notices.expanded(snippetHit.first, snippetHit.second, canTakeBack)
                returnToQwertyIfInSymbols()
                return
            }
        }

        // Rock-solid Editor-Truth Double-Space Period (no timer, NBSP-aware, immune to delayed
        // `onUpdateSelection` callbacks or backtracking deletions!): converts any single trailing
        // space after a word/digit/closing-quote into ". " unless just reverted or cursor-jumped.
        if (prefs.doubleSpacePeriod && !suppressDoubleSpaceOnce) {
            val applied = withInternalEdit { icBridge.tryApplyDoubleSpacePeriod(ic) }
            if (applied) {
                haptics.autocorrect()
                noteTextBefore(".")
                engine.resetSentence()
                suppressDoubleSpaceOnce = false
                knownAtCleanWordBoundary = true
                val before = icBridge.readContextBeforeCursor(ic, UndoLedger.PLACE + 2)
                ledger.addChange(Act.Kind.SENTENCE_END, before, " ", ". ", "", SystemClock.uptimeMillis())
                lastAction = LastAction.Punctuation(".", 0, isFromDoubleSpace = true, ownSpace = before.takeLast(UndoLedger.PLACE))
                currentHudAction = HudAction.CycleCandidate
                contextEpoch++
                setAutoShiftKnown(true)
                notices.endedSentence()
                returnToQwertyIfInSymbols()
                return
            }
        }

        withInternalEdit { ic.commitText(" ", 1) }
        noteTextBefore(" ")
        suppressDoubleSpaceOnce = false
        knownAtCleanWordBoundary = true
        lastAction = if (icBridge.isLiteralField) LastAction.LiteralSpace else LastAction.None
        contextEpoch++
        // The space may complete a sentence end (`at 10.`) or start a word in a title-case field.
        refreshAutoShift()
        returnToQwertyIfInSymbols()
    }

    private fun returnToQwertyIfInSymbols() {
        val kv = keyboardView ?: return
        if (!kv.isMomentarySymbols && (kv.mode == KeyboardMode.SYMBOLS_1 || kv.mode == KeyboardMode.SYMBOLS_2)) {
            kv.setMode(KeyboardMode.QWERTY)
        }
    }

    private fun commitCurrentWord(
        appendSpace: Boolean,
        trailing: String,
        nowMs: Long,
        isEnter: Boolean = false,
    ): LastAction.CommittedWord? {
        val ic = currentInputConnection ?: return null
        // The switch in the settings can change while the keyboard is open.
        updateNextWordWanted()
        val isScanned = scannedLetters == activeRawWord.length && maxOf(scannedLetters, scan.length) >= SCANNED_WORD
        if (isScanned && isCapitalAuto) {
            val word = activeRawWord.toString()
            val scanned = if (icBridge.capsEveryLetter) word.lowercase() else word.replaceFirstChar { it.lowercase() }
            activeRawWord.setLength(0)
            activeRawWord.append(scanned)
            withInternalEdit { icBridge.setComposing(ic, scanned) }
        }
        if (isWordLiteral || isScanned || isInFrontOfWord && trailing.isEmpty()) {
            commitAsTyped(ic, appendSpace)
            return null
        }
        val composing = activeRawWord.toString()
        // The word before stands. From now on nothing changes it.
        learnKeptWord()
        val res = engine.commitWord(nowMs, isEnter)
        activeRawWord.clear()

        if (res.committed.isEmpty()) {
            withInternalEdit {
                // Without this the space would replace the word that is still composing.
                ic.finishComposingText()
                if (appendSpace) ic.commitText(" ", 1)
            }
            return null
        }

        var appliedRetroOld: String? = null
        var appliedRetroNew: String? = null
        if (res.merged && res.mergedOld.isNotEmpty()) {
            val merged = withInternalEdit {
                icBridge.commitMergeWithPrev(ic, composing, res.mergedOld, res.committed, appendSpace)
            }
            if (!merged) {
                commitUnmerged(ic, res, appendSpace)
                return null
            }
        } else if (res.retroOld != null && res.retroNew != null && !filledText.startsToken(res.retroOld)) {
            val changed = withInternalEdit {
                val alone = if (res.movedSpace) res.raw else res.committed
                icBridge.commitWordAndChangePrev(ic, composing, res.committed, appendSpace, res.retroOld, res.retroNew, alone)
            }
            if (changed) {
                appliedRetroOld = res.retroOld
                appliedRetroNew = res.retroNew
            }
        } else {
            withInternalEdit { icBridge.commitWord(ic, if (res.movedSpace) res.raw else res.committed, appendSpace) }
        }
        val word = if (res.movedSpace && appliedRetroNew == null) res.raw else res.committed
        val isCorrected = res.autocorrected && word == res.committed
        if (res.retroOld != null && appliedRetroOld == null) {
            // The word is not there as the engine knows it. Tell it what is.
            engine.revertRetroactive(res.retroOld, byUser = false)
            rereadContext()
        }

        val isChanged = !res.snippet && (res.merged || appliedRetroNew != null || word != composing)
        val end = if (appendSpace) " " else ""
        if (isCorrected || appliedRetroNew != null) {
            icBridge.reverts.corrected()
            haptics.autocorrect()
        }

        val committedAction = LastAction.CommittedWord(
            currentWord = word,
            rawLiteral = res.raw,
            trailing = trailing,
            changedBefore = appliedRetroNew != null,
            merged = res.merged || res.movedSpace,
            isAsTyped = !isChanged,
        )
        lastAction = if (res.snippet) LastAction.None else committedAction

        val showedAutocorrectHud = when {
            appliedRetroOld != null && appliedRetroNew != null -> {
                currentHudAction = HudAction.Undo
                if (res.movedSpace) {
                    notices.changedBefore("$appliedRetroOld ${res.raw}", "$appliedRetroNew $word", null, word)
                } else {
                    notices.changedBefore(appliedRetroOld, appliedRetroNew, res.raw.takeIf { isCorrected }, word)
                }
                true
            }
            res.snippet -> {
                val canTakeBack = noteSnippet(ic, composing, word, end, trailing)
                if (canTakeBack) currentHudAction = HudAction.Undo
                notices.expanded(composing, word, canTakeBack)
                true
            }
            isCorrected -> {
                currentHudAction = HudAction.CycleCandidate
                val typed = if (res.merged) "${res.mergedOld} $composing" else res.raw
                notices.corrected(typed, res.committed, res.candidates.drop(1).map { it.word })
                true
            }
            else -> false
        }

        contextEpoch++
        if (appendSpace && !showedAutocorrectHud) offerNextWord()

        keyboardView?.let { kv ->
            if (prefs.debugXray) kv.updateXrayGaussians(engine.debugGaussians())
        }
        if (appendSpace) {
            knownAtCleanWordBoundary = true
            setAutoShiftKnown(false) // Zero-IPC deterministic auto-shift!
        } else {
            knownAtCleanWordBoundary = false
        }
        // Reading the text takes time that nobody should wait for.
        if (isChanged && !noteCorrection(ic, res, composing, appliedRetroOld, appliedRetroNew, end, trailing)) notices.settle()
        return if (res.snippet) null else committedAction
    }

    /** For Swipe Up. False if [typed] cannot come back for the snippet [text], because the app has changed that. */
    private fun noteSnippet(ic: InputConnection, typed: String, text: String, end: String, own: String): Boolean {
        val before = icBridge.readContextBeforeCursor(ic, UndoLedger.PLACE + text.length + end.length)
        return ledger.addChange(Act.Kind.SNIPPET, before, typed, text, end, SystemClock.uptimeMillis(), own)
    }

    /**
     * For Swipe Up. The word typed as [typed] was finished and has [end] behind it, and soon [own]. The word [old] before it
     * may have become [new]. False if the app has changed the text, so that nothing can come back.
     */
    private fun noteCorrection(
        ic: InputConnection,
        res: CommitResult,
        typed: String,
        old: String?,
        new: String?,
        end: String,
        own: String,
    ): Boolean {
        val now = SystemClock.uptimeMillis()
        val tail = (if (new != null) "$new " else "") + res.committed + end
        val before = icBridge.readContextBeforeCursor(ic, UndoLedger.PLACE + tail.length)
        val place = before.dropLast(tail.length)
        return when {
            !icBridge.endsWithSpaceAware(before, tail) -> false
            res.merged -> {
                val pair = engine.peekLastSlot()?.raw?.takeIf { it.startsWith("${res.mergedOld} ") } ?: "${res.mergedOld} $typed"
                // The second word can have been corrected as well.
                val second = pair.substring(res.mergedOld.length + 1)
                if (second != typed) {
                    ledger.add(Act(Act.Kind.CORRECTION, "$place${res.mergedOld} ".takeLast(UndoLedger.PLACE), typed, second, now, own))
                }
                ledger.addChange(Act.Kind.CORRECTION, before, pair, res.committed, end, now, own)
            }
            old == null || new == null -> ledger.addChange(Act.Kind.CORRECTION, before, typed, res.committed, end, now, own)
            res.movedSpace -> ledger.addChange(Act.Kind.MOVED_SPACE, before, "$old $typed", "$new ${res.committed}", end, now, own)
            else -> {
                // Swipe Up takes the word before first, so when it gets to this one the other is [old] again.
                if (typed != res.committed) {
                    val committed = before.takeLast(res.committed.length + end.length).dropLast(end.length)
                    ledger.add(Act(Act.Kind.CORRECTION, "$place$old ".takeLast(UndoLedger.PLACE), typed, committed, now, own))
                }
                val behind = " ${res.committed}"
                ledger.addChange(Act.Kind.WORD_BEFORE, before, old, new, "$behind$end", now, "$behind$own")
            }
        }
    }

    /** Ends the word being typed without a correction, and nothing is learned from it. */
    private fun commitAsTyped(ic: InputConnection, appendSpace: Boolean) {
        val word = activeRawWord.toString()
        activeRawWord.clear()
        learnKeptWord()
        engine.clearWord()
        engine.discardPendingObs()
        withInternalEdit {
            ic.finishComposingText()
            if (appendSpace) ic.commitText(" ", 1)
        }
        rereadContext()
        val mark = markSpacing.takeIf { isWordLiteral && it?.use == MarkUse.IN_WORD }
        lastAction = if (mark != null && appendSpace) {
            val now = mark.textFor(MarkUse.IN_WORD) + word
            val split = mark.textFor(MarkUse.PUNCTUATION) + mark.shownAfterSpace(word)
            val before = icBridge.readContextBeforeCursor(ic, UndoLedger.PLACE + now.length + 1)
            if (ledger.addChange(Act.Kind.JOIN, before, split, now, " ", SystemClock.uptimeMillis())) notices.settle()
            LastAction.JoinedWord(now)
        } else {
            LastAction.None
        }
        markSpacing = null
        currentHudAction = HudAction.None
        contextEpoch++
        knownAtCleanWordBoundary = appendSpace
        if (appendSpace) setAutoShiftKnown(false)
    }

    /**
     * The engine merged this word into the previous one, but something it did not see (a number, a paste)
     * stands between them. Commits the word alone and tells the engine what the text really is.
     */
    private fun commitUnmerged(ic: InputConnection, res: CommitResult, appendSpace: Boolean) {
        val pair = res.candidates.firstOrNull { it.word.startsWith("${res.mergedOld} ", ignoreCase = true) }
        val word = pair?.word?.substring(res.mergedOld.length + 1) ?: res.raw
        withInternalEdit { icBridge.commitWord(ic, word, appendSpace) }
        engine.discardPendingObs()
        setContext(icBridge.readContextBeforeCursor(ic, 96))
        lastAction = LastAction.None
        currentHudAction = HudAction.None
        contextEpoch++
        knownAtCleanWordBoundary = appendSpace
        if (appendSpace) setAutoShiftKnown(false)
    }

    override fun onSymbolTap(text: String) {
        val ic = currentInputConnection ?: return
        if (lastAction is LastAction.Dictation) separateFromDictation(ic, text)
        val mark = currentMark()
        val afterOwnSpace = ownSpace() != null && (lastAction as? LastAction.Punctuation)?.spaceSwallowed != true
        suppressDoubleSpaceOnce = false
        contextEpoch++

        val nowMs = SystemClock.uptimeMillis()

        if (text == "." && isSecondPeriod(ic)) {
            returnToQwertyIfInSymbols()
            return
        }
        if (text in CODE_MARKS && icBridge.isLearnedProse) stopCorrectingCode(ic)

        // First-class mid-word apostrophe (`don` + `'` + `t` -> `don't`, `David` + `'` + `s` -> `David's`):
        // never splits composing or mangles the trailing letter into a separate word!
        if (text == "'" && !icBridge.isRawField && !midWordRawEdit) {
            if (activeRawWord.isEmpty() && !knownAtCleanWordBoundary && !filledText.isActive) {
                val reattached = withInternalEdit { icBridge.pullTrailingWordPrefixIntoComposing(ic) }
                if (reattached != null) {
                    val (prefix, precedingContext) = reattached
                    continueWord(prefix, precedingContext, nowMs)
                }
            }
            if (activeRawWord.isNotEmpty() && !activeRawWord.endsWith('\'')) {
                knownAtCleanWordBoundary = false
                val (raw, _) = engine.pushApostrophe()
                // "example.com's"
                mark?.settleJoined()
                showTypedWord(ic, mark, raw)
                lastAction = LastAction.None
                currentHudAction = HudAction.None
                returnToQwertyIfInSymbols()
                return
            }
        }

        val wasMidWordEdit = midWordRawEdit
        midWordRawEdit = false
        val prevWasDigit = activeRawWord.isEmpty() && !knownAtCleanWordBoundary && icBridge.isPrecededByDigit(ic)
        val isSentenceEnd = text in SENTENCE_ENDS
        val isClausePunct = text in setOf(".", ",", "!", "?", ";", ":")
        val isSmiley = mark != null && (isPartOfSmiley(ic, mark, text) || isAfterInitials(ic, mark, text))
        if (mark != null && !isWordLiteral && activeRawWord.isNotEmpty()) {
            // The word may show only now that it is one: "p.m." and "john.smith@".
            val word = activeRawWord.toString()
            if (respace(ic, mark, mark.useWith(word + text), word) && isWordLiteral) {
                activeRawWord.setLength(0)
                activeRawWord.append(mark.shown(word, mark.use))
            }
        }
        val isSmartSpaceSymbol = !isSmiley && (isClausePunct || text in setOf(")", "]", "}", "%", "\""))

        val keepsWord = activeRawWord.isNotEmpty() && !isSmartSpaceSymbol
        if (!isSmiley) markSpacing = null
        val typedWord = activeRawWord.toString()
        val priorCommitted = if (activeRawWord.isNotEmpty()) {
            if (isSmartSpaceSymbol) {
                val trailStr = if (isClausePunct && !icBridge.isRawField) "$text " else text
                commitCurrentWord(appendSpace = false, trailing = trailStr, nowMs = nowMs)
            } else {
                withInternalEdit { ic.finishComposingText() }
                activeRawWord.clear()
                engine.clearWord()
                engine.discardPendingObs()
                null
            }
        } else {
            null
        }

        noteTextBefore(text)
        if (isSmartSpaceSymbol) {
            val spaces = withInternalEdit {
                icBridge.commitSmartPunctuation(ic, text, autoSpaceAfter = !icBridge.isRawField, afterOwnSpace)
            }
            val ownSpace = if (spaces.addedAfter) icBridge.readPlace(ic) else null
            if (isClausePunct) {
                val idx = PUNCT_CYCLE.indexOf(text).coerceAtLeast(0)
                lastAction = LastAction.Punctuation(
                    currentPunct = text,
                    cycleIdx = idx,
                    isFromDoubleSpace = false,
                    ownSpace = ownSpace,
                    word = priorCommitted,
                )
                currentHudAction = if (priorCommitted?.changedBefore == true) HudAction.Undo else HudAction.CycleCandidate
                val endsSentence = isSentenceEnd && spaces.addedAfter && !endsWithInitials(spaces.before + text)
                if (endsSentence) {
                    engine.resetSentence()
                }
                knownAtCleanWordBoundary = !wasMidWordEdit && spaces.addedAfter
                setAutoShiftKnown(endsSentence) // Zero-IPC!
                if (spaces.addedAfter) watchMark(text, spaces, typedWord, priorCommitted)
            } else {
                lastAction = ownSpace?.let(LastAction::OwnSpace) ?: LastAction.None
                currentHudAction = HudAction.None
                knownAtCleanWordBoundary = false
                setAutoShiftKnown(false)
            }
        } else {
            withInternalEdit { ic.commitText(text, 1) }
            if (keepsWord || isSmiley) rereadContext()
            // "3pm" at the start of a sentence.
            if (shift == ShiftMode.ONE_SHOT && shiftIsAuto && text.last().isDigit()) setAutoShiftKnown(false)
            lastAction = LastAction.None
            currentHudAction = HudAction.None
            knownAtCleanWordBoundary = false
            if (isSmiley) {
                mark!!.signs += text
                mark.place = icBridge.readPlace(ic)
            }
        }

        // Two of them would make a period.
        if (text == "\u00A0") suppressDoubleSpaceOnce = true
        if (Siblings.next(text) != null) {
            lastSign = text
            signEpoch = contextEpoch
        }

        val shouldReturnToLetters = when {
            text in setOf("'", "\"", "(", "[", "{", "?", "!", ";", "@", "#") -> true
            text in setOf(",", "-", ".", ":") && !prevWasDigit -> true
            else -> false
        }
        if (shouldReturnToLetters) {
            returnToQwertyIfInSymbols()
        }
    }

    /**
     * True if [text] is or may become a part of the smiley that [mark] began. It then follows as it is, but if the mark
     * was only punctuation after all, its spaces come back.
     */
    private fun isPartOfSmiley(ic: InputConnection, mark: MarkSpacing, text: String): Boolean {
        if (mark.mark == '.' || activeRawWord.isNotEmpty() || text in PUNCT_CYCLE && text != "-") return false
        val use = mark.useWith(text)
        return respace(ic, mark, use, "") && (use != MarkUse.PUNCTUATION || MarkSpacing.isNose(mark.signs + text))
    }

    /** "9 a.m.-5 p.m.", "a.m./p.m." and "the U.S.'s": the space after the last period goes. */
    private fun isAfterInitials(ic: InputConnection, mark: MarkSpacing, text: String): Boolean =
        activeRawWord.isEmpty() && mark.signs.isEmpty() && text in setOf("-", "/", "'") && mark.endsInitials &&
            respace(ic, mark, MarkUse.IN_WORD, "")

    /** The keyboard has put a space after [text]. What is typed next may show that it does not belong there. */
    private fun watchMark(text: String, spaces: PunctSpaces, typedWord: String, committed: LastAction.CommittedWord?) {
        val token = spaces.before.takeLastWhile { !it.isWhitespace() && it != '\u00A0' }
        // Addresses and abbreviations are no words, so there the correction of the word before goes as well.
        val word = committed?.takeIf { !it.merged && !spaces.tookBefore && token.endsWith(it.currentWord) }?.currentWord.orEmpty()
        val typed = if (word.isEmpty()) "" else typedWord
        markSpacing = MarkSpacing(text.first(), token.dropLast(word.length) + typed, word, typed, spaces.tookBefore)
            .takeIf { text == "." || text == ":" || text == ";" }
            ?.also { it.epoch = contextEpoch }
    }

    override fun onBackspaceTap(fromRepeat: Boolean) {
        if (fromRepeat) haptics.tap()
        val ic = currentInputConnection ?: return
        val mark = currentMark()
        suppressDoubleSpaceOnce = false
        knownAtCleanWordBoundary = false
        midWordRawEdit = false
        lastAction = LastAction.None
        currentHudAction = HudAction.None
        contextEpoch++

        if (activeRawWord.isNotEmpty()) {
            val (raw, _) = engine.popTap()
            // "example.com" loses its last letter, and not more.
            mark?.settleJoined()
            showTypedWord(ic, mark, raw)
            if (activeRawWord.isEmpty() && mark?.use == MarkUse.IN_WORD) markSpacing = null
            if (activeRawWord.isEmpty()) {
                val before = icBridge.readContextBeforeCursor(ic, 96)
                syncLastActionFromText(before, showHud = true)
                setAutoShiftFromText(before)
            }
            return
        }

        // Single-IPC Backspace: deletes 1 grapheme & returns updated preceding text in ONE round-trip!
        val updatedBefore = withInternalEdit { icBridge.deleteSingleCharAndReadBefore(ic) }
        if (updatedBefore != null) {
            // The next sign or letter decides again: "note:(", Backspace, "yes".
            if (mark != null && mark.signs.isNotEmpty()) {
                mark.signs = mark.signs.dropLast(1)
                mark.epoch = contextEpoch
            }
            // What was read has lost its end, an emoji at most.
            noteChangedBehind(updatedBefore, isWhole = updatedBefore.length < CONTEXT - 24)
            onCharDeleted(updatedBefore)
            syncLastActionFromText(updatedBefore, showHud = true)
            setAutoShiftFromText(updatedBefore)
        } else {
            engine.discardPendingObs()
            refreshAutoShift()
        }
    }

    /** The user has changed the text behind [before] by hand. */
    private fun noteChangedBehind(before: String, isWhole: Boolean) {
        ledger.prune(before, isWhole)
        dropKeptWord(before)
    }

    /** The word that is only kept is no longer what [before] ends with. */
    private fun dropKeptWord(before: String) {
        val word = keptWord?.first ?: return
        if (!isBehindWord(before, word)) keptWord = null
    }

    private fun isBehindWord(before: String, word: String) = icBridge.endsWithWord(before.trimEnd { !it.isLetterOrDigit() }, word)

    /** Whether the user, and not the keyboard, chose the capitals of [word]. */
    private fun hasOwnCapitals(word: String, isFirstAuto: Boolean) = when {
        icBridge.capsEveryLetter -> false
        // `NZXT`: the others were typed with Shift.
        isFirstAuto -> word.length > 1 && word.drop(1).none { it.isLowerCase() }
        else -> true
    }

    /** The user is done here, so what stands is right. */
    private fun learnLastWords() {
        learnKeptWord()
        engine.flushPendingObs()
    }

    private fun learnKeptWord() {
        val (word, isByHand) = keptWord ?: return
        keptWord = null
        engine.learnLate(word, rejected = "", isByHand)
    }

    /**
     * Re-link `lastAction` to the matching saved `LatticeSlot` in Rust using an already-read `before`
     * string (ZERO extra Binder IPCs!) so Swipe Down immediately cycles saved autocorrect options!
     */
    private fun syncLastActionFromText(before: String, showHud: Boolean) {
        // Raw fields have nothing to cycle or learn, even if a word matches one typed elsewhere.
        if (activeRawWord.isNotEmpty() || icBridge.isRawField || filledText.isActive) return
        val slot = engine.peekLastSlot() ?: return
        val (trailing, matchLen) = when {
            icBridge.endsWithSpaceAware(before, "${slot.word} ") -> " " to (slot.word.length + 1)
            icBridge.endsWithSpaceAware(before, slot.word) -> "" to slot.word.length
            else -> return
        }
        val boundaryIdx = before.length - matchLen
        if (boundaryIdx > 0 && before[boundaryIdx - 1].isLetterOrDigit()) return
        val changedBefore = slot.retroNew != null && icBridge.endsWithWord(before, "${slot.retroNew} ${slot.word}$trailing")
        val isAsTyped = !changedBefore && slot.word == slot.raw
        lastAction = LastAction.CommittedWord(slot.word, slot.raw, trailing, changedBefore, isAsTyped = isAsTyped)
        if (!isAsTyped) {
            val word = before.substring(boundaryIdx, boundaryIdx + slot.word.length)
            noteOldCorrection(slot, before.take(boundaryIdx), word, changedBefore, trailing)
        }
        if (showHud && slot.alts.isNotEmpty()) {
            currentHudAction = HudAction.CycleCandidate
            notices.choices(slot.word, slot.alts)
        }
    }

    private fun syncLastActionFromLattice(ic: InputConnection?, showHud: Boolean) {
        if (activeRawWord.isNotEmpty() || icBridge.isRawField) return
        val slot = engine.peekLastSlot() ?: return
        val length = slot.word.length + (slot.retroNew?.length ?: 0) + 4
        val before = ic?.getTextBeforeCursor(length, 0)?.toString() ?: return
        syncLastActionFromText(before, showHud)
    }

    /** The user is back at a corrected word, so Swipe Up can take that back. [word] stands behind [before]. */
    private fun noteOldCorrection(slot: LastSlotInfo, before: String, word: String, changedBefore: Boolean, own: String) {
        val old = slot.retroOld.takeIf { changedBefore }
        val new = slot.retroNew
        val place = if (old != null && new != null) before.dropLast(new.length + 1) else before
        if (slot.word != slot.raw) {
            val placeThen = if (old != null) "$place$old " else place
            ledger.addIfUnknown(Act(Act.Kind.CORRECTION, placeThen.takeLast(UndoLedger.PLACE), slot.raw, word, 0L, own))
        }
        if (old != null && new != null) {
            ledger.addIfUnknown(Act(Act.Kind.WORD_BEFORE, place.takeLast(UndoLedger.PLACE), old, new, 0L, " $word$own"))
        }
    }

    override fun onSwipeLeftDeleteWord() {
        haptics.deleteWord()
        val ic = currentInputConnection ?: return
        suppressDoubleSpaceOnce = false
        knownAtCleanWordBoundary = false
        midWordRawEdit = false
        lastAction = LastAction.None
        currentHudAction = HudAction.None
        contextEpoch++

        if (activeRawWord.isNotEmpty()) {
            val wiped = activeRawWord.toString()
            activeRawWord.clear()
            engine.clearWord()
            withInternalEdit { ic.setComposingText("", 1) }
            syncLastActionFromLattice(ic, showHud = false)
            val before = icBridge.readContextBeforeCursor(ic, CONTEXT)
            noteDeleted(wiped, before, wasOpen = true)
            setAutoShiftFromText(before)
            notices.deleted(wiped, ledger.deletions, isOpenWord = true, others = emptyList())
            return
        }

        val (deleted, remainingBefore, hasLeftSpace) = withInternalEdit { icBridge.deleteLastWordWithContext(ic) }
        if (deleted.isNotEmpty()) {
            if (deleted.any { it.isLetterOrDigit() }) engine.onWordDeleted(deleted.trim())
            if (filledText.isActive) noteFilledBefore(remainingBefore) else setContext(remainingBefore)
            // Slow editors report the new position after the echo window; it must not look like a jump.
            if (lastTrackedCursor >= deleted.length) lastTrackedCursor -= deleted.length
            syncLastActionFromText(remainingBefore, showHud = false)
            // A long word leaves too little of what was read.
            val isShort = remainingBefore.length <= UndoLedger.PLACE && remainingBefore.length + deleted.length >= CONTEXT
            noteDeleted(deleted, if (isShort) icBridge.readContextBeforeCursor(ic, CONTEXT) else remainingBefore, hasLeftSpace = hasLeftSpace)
            val others = if (lastAction is LastAction.CommittedWord) engine.peekLastSlot()?.alts.orEmpty() else emptyList()
            notices.deleted(deleted.trim(), ledger.deletions, isOpenWord = false, others)
            setAutoShiftFromText(remainingBefore)
        } else {
            refreshAutoShift()
        }
    }

    private fun noteDeleted(text: String, before: String, wasOpen: Boolean = false, hasLeftSpace: Boolean = false) {
        // Older changes in [text] come back with it, and then they can be taken back.
        dropKeptWord(before)
        ledger.addDeletion(text, before, SystemClock.uptimeMillis(), wasOpen, hasLeftSpace)
        rememberPlace(before)
    }

    override fun onSwipeDownCycle() {
        val ic = currentInputConnection ?: return
        if (putBack(ic)) return
        cycle(ic, wanted = null)
    }

    /** The last word becomes [word], which it could be as well. The same for a mark. */
    internal fun choose(word: String) {
        if (activeRawWord.isEmpty()) cycle(currentInputConnection ?: return, word)
    }

    /** To the next one, or on to the one that is [wanted]. */
    private fun cycle(ic: InputConnection, wanted: String?) {
        suppressDoubleSpaceOnce = false

        if (activeRawWord.isNotEmpty()) {
            withInternalEdit { icBridge.takeSpaceBehind(ic) }
            commitCurrentWord(appendSpace = true, trailing = " ", nowMs = SystemClock.uptimeMillis())
        }
        markSpacing = null

        if (lastAction == LastAction.None) {
            syncLastActionFromLattice(ic, showHud = false)
        }

        when (val act = lastAction) {
            is LastAction.CommittedWord -> {
                val swapped = engine.cycleNext() ?: return
                val oldW = swapped.first
                var newW = swapped.second
                while (wanted != null && newW != wanted && newW != oldW) newW = engine.cycleNext()?.second ?: break
                val ok = withInternalEdit { icBridge.replaceLastCommittedWord(ic, oldW, newW, act.trailing) }
                if (ok) {
                    haptics.tap()
                    act.currentWord = newW
                    knownAtCleanWordBoundary = act.trailing == " "
                    val typed = engine.peekLastSlot()?.raw ?: act.rawLiteral
                    val before = icBridge.readContextBeforeCursor(ic, UndoLedger.PLACE + newW.length + act.trailing.length)
                    ledger.chose(typed, oldW, newW, before, act.trailing, act.changedBefore, SystemClock.uptimeMillis())
                    act.isAsTyped = !act.changedBefore && newW == typed
                    act.isChosen = act.isAsTyped
                    currentHudAction = HudAction.CycleCandidate
                    val changed = ledger.newest?.takeIf { act.changedBefore && it.kind == Act.Kind.WORD_BEFORE }
                    notices.chose(newW, changed?.old, changed?.new, engine.peekLastSlot()?.alts.orEmpty())
                }
            }
            is LastAction.Punctuation -> {
                val nextIdx = PUNCT_CYCLE.indexOf(wanted).takeIf { it >= 0 } ?: ((act.cycleIdx + 1) % PUNCT_CYCLE.size)
                val nextPunct = PUNCT_CYCLE[nextIdx]
                val ok = withInternalEdit { icBridge.replaceTrailingPunctuation(ic, act.currentPunct, nextPunct) }
                if (ok) {
                    haptics.tap()
                    rereadContext()
                    val endsSentence = nextPunct in SENTENCE_ENDS
                    if (endsSentence && !icBridge.isRawField) engine.resetSentence()
                    act.currentPunct = nextPunct
                    if (act.isFromDoubleSpace) {
                        ledger.changeSentenceEnd("$nextPunct ")
                    } else {
                        ledger.changeOwnMark(PUNCT_CYCLE[act.cycleIdx], nextPunct)
                    }
                    if (act.ownSpace != null) act.ownSpace = icBridge.readPlace(ic)
                    act.cycleIdx = nextIdx
                    setAutoShiftKnown(endsSentence)
                    currentHudAction = HudAction.CycleCandidate
                    notices.choseMark(nextPunct, PUNCT_CYCLE.indices.drop(1).map { PUNCT_CYCLE[(nextIdx + it) % PUNCT_CYCLE.size] })
                }
            }
            else -> {}
        }
    }

    override fun onSwipeUpUndoOrLearn(topRowDigit: String?) {
        val ic = currentInputConnection ?: return
        if (takeBackNewest(ic, isDigit = topRowDigit != null)) return
        if (activeRawWord.isNotEmpty()) {
            keepWord(ic)
        } else if (topRowDigit != null) {
            onSymbolTap(topRowDigit)
        } else {
            teachLastWord(ic)
        }
    }

    /** False if there is nothing that the keyboard or a swipe did. */
    internal fun takeBackNewest(): Boolean = currentInputConnection?.let { takeBackNewest(it, isDigit = false) } ?: false

    private fun takeBackNewest(ic: InputConnection, isDigit: Boolean): Boolean {
        suppressDoubleSpaceOnce = false
        val mark = currentMark()?.takeIf { it.use == MarkUse.IN_WORD && activeRawWord.isNotEmpty() }
        if (mark != null) {
            // The period did end a sentence.
            mark.isSettled = true
            val joined = activeRawWord.toString()
            val word = mark.shownAfterSpace(joined)
            val isDone = respace(ic, mark, MarkUse.PUNCTUATION, word)
            activeRawWord.setLength(0)
            activeRawWord.append(word)
            haptics.learnOrUndo()
            if (isDone) {
                canPutBack(ic) {
                    mark.isSettled = false
                    if (!respace(it, mark, MarkUse.IN_WORD, word)) return@canPutBack false
                    activeRawWord.setLength(0)
                    activeRawWord.append(joined)
                    markSpacing = mark
                    true
                }
                mark.epoch = contextEpoch
            }
            return true
        }
        markSpacing = null
        return takeBack(ic, isDigit)
    }

    /** The word being typed stays as it is, and it is learned once the next one is finished. */
    private fun keepWord(ic: InputConnection) {
        val word = activeRawWord.toString()
        activeRawWord.clear()
        if (word.length >= 2) {
            val isLearned = !icBridge.isIncognitoField
            if (isLearned) {
                learnKeptWord()
                keptWord = word to hasOwnCapitals(word, isCapitalAuto)
            }
            notices.kept(word, isLearned)
        }
        engine.clearWord()
        val tookSpace = withInternalEdit { icBridge.takeSpaceBehind(ic).also { icBridge.commitWord(ic, word, appendSpace = true) } }
        rereadContext()
        haptics.learnOrUndo()
        knownAtCleanWordBoundary = true
        setAutoShiftKnown(false)
        lastAction = LastAction.None
        val wasCapitalAuto = isCapitalAuto
        canPutBack(ic) { reopenWord(it, word, wasCapitalAuto, tookSpace) }
    }

    private fun reopenWord(ic: InputConnection, word: String, wasCapitalAuto: Boolean, tookSpace: Boolean): Boolean {
        val isDone = withInternalEdit {
            icBridge.replaceBeforeCursor(ic, "$word ", "", "").also {
                // The cursor stays in front of it.
                if (it && tookSpace) ic.commitText(" ", 0)
                if (it) ic.setComposingText(word, 1)
            }
        }
        if (!isDone) return false
        if (lastTrackedCursor > 0) lastTrackedCursor--
        keptWord = null
        continueWord(word, icBridge.readContextBeforeCursor(ic, CONTEXT).dropLast(word.length), SystemClock.uptimeMillis())
        isCapitalAuto = wasCapitalAuto
        lastAction = LastAction.None
        currentHudAction = HudAction.None
        knownAtCleanWordBoundary = false
        notices.clear()
        return true
    }

    private fun forgetUndone() {
        ledger.forgetUndone()
        putWordsBack.clear()
    }

    /** Swipe Up has only taught or ended a word, and until something else happens [putBack] is what Swipe Down does. */
    private fun canPutBack(ic: InputConnection, putBack: (InputConnection) -> Boolean) {
        if (undoneEpoch != contextEpoch) forgetUndone()
        contextEpoch++
        putWordsBack += ledger.undoneCount to putBack
        undoneEpoch = contextEpoch
        rememberPlace(icBridge.readPlace(ic))
    }

    /** The last word, if it stands as it was typed. */
    private fun lastTypedWord(): LastAction.CommittedWord? = when (val last = lastAction) {
        is LastAction.CommittedWord -> last
        is LastAction.Punctuation -> last.word
        else -> null
    }?.takeIf { it.isAsTyped }

    /** The user has just swiped back to that word, or it is unknown: then making sure of it comes before older changes. */
    private fun wantsLastWordTaught(): Boolean {
        val last = lastTypedWord() ?: return false
        val word = last.currentWord
        val isKnown = word.length < 2 || word.startsWith("I'") || engine.isUsuallyLowerCase(word)
        return !icBridge.isIncognitoField && (last.isChosen || !isKnown)
    }

    /** There was nothing to correct about the last word, but it can be made sure that this stays so. */
    private fun teachLastWord(ic: InputConnection): Boolean {
        val word = lastTypedWord() ?: return false
        val last = lastAction
        var learned: String? = null
        val lesson = learning { learned = engine.revertAndLearn()?.second }
        haptics.learnOrUndo()
        notices.tookBack(learned ?: return false, isLearned = !icBridge.isIncognitoField)
        lastAction = if (last is LastAction.Punctuation) last.copy(word = null) else LastAction.None
        currentHudAction = HudAction.None
        canPutBack(ic) {
            lesson?.let(engine::takeBackLearning)
            lastAction = last
            currentHudAction = HudAction.CycleCandidate
            notices.chose(word.currentWord, null, null, emptyList())
            true
        }
        return true
    }

    /** The number of what the engine learns in [teach], or null. */
    private inline fun learning(teach: () -> Unit): Long? {
        val before = engine.newestLesson()
        teach()
        return engine.newestLesson().takeIf { it > before }
    }

    internal val newestAct: Act? get() = ledger.newest

    /** Whether Swipe Up takes back [act], as [takeBack] decides it. No letter waits for the text to be read. */
    internal fun takesBack(act: Act): Boolean {
        if (act !== ledger.newest) return false
        val now = SystemClock.uptimeMillis()
        if (activeRawWord.isNotEmpty()) {
            return currentMark()?.use != MarkUse.IN_WORD && !act.isCaseOnly && !ledger.isTooLateMidWord(act, now)
        }
        val reach = ledger.reach(act)
        val before = icBridge.readContextBeforeCursor(currentInputConnection, reach)
        val found = ledger.look(before, isWhole = before.length < reach, open = "", now) ?: return false
        return found.wordsSince <= 0 || found.isMidWord || !wantsLastWordTaught()
    }

    /** Takes back the newest thing that the keyboard or a swipe did. What was typed since stays. False if there is nothing. */
    private fun takeBack(ic: InputConnection, isDigit: Boolean): Boolean {
        val act = ledger.newest ?: return false
        val open = activeRawWord.toString()
        // Where a digit was flicked, only what has just been changed comes first, and neither capitals nor a dictation.
        if (isDigit && (open.isNotEmpty() || act.isCaseOnly || act.kind == Act.Kind.SPEECH)) return false
        val reach = ledger.reach(act)
        val snap = icBridge.getSurroundingSnapshot(ic, reach, 0) ?: return false
        if (snap.hasSelection) return false
        val now = SystemClock.uptimeMillis()
        val found = ledger.look(snap.before, isWhole = snap.before.length < reach, open, now) ?: return false
        if (isDigit && !found.isRightBehind) return false
        // `so I zyl`: that is about the unusual word.
        if (found.isMidWord && act.isCaseOnly) return false
        // `zylla`, Swipe Left, `zylka`: that one is meant.
        if (act.kind == Act.Kind.DELETION && isTypedAnew(act.old.trim(), open)) return false
        if (found.wordsSince > 0 && !found.isMidWord && wantsLastWordTaught() && teachLastWord(ic)) return true

        val length = act.new.length + found.later.length
        val since = if (found.isRightBehind) 0 else found.later.length - act.own.length
        if (since > 0 && icBridge.isMarkedByApp(ic, length, since)) return false
        val left = snap.before.dropLast(length) + act.old
        val settled = found.later.dropLast(open.length)
        // The first half of a word was deleted by accident, and the user went on with the other one.
        val isInWord = act.kind == Act.Kind.DELETION && open.isNotEmpty() && settled.isEmpty()
        val half = if (isInWord) act.old.takeLastWhile { it.isLetter() || it == '\'' } else ""
        // Or it was only what is left of another word, or they typed another one in its place, and mean that one.
        if (half.isNotEmpty() && !act.wasOpen) return false
        if (half.isNotEmpty() && !engine.isUsuallyLowerCase(half + open)) return false
        val word = half + open
        val end = if (half.isEmpty()) ledger.follow(act, left, settled + open).dropLast(open.length) else ""
        val old = act.old.dropLast(half.length) + end
        if (!withInternalEdit { icBridge.replaceBeforeCursor(ic, act.new + found.later, old, word) }) return false
        val before = left.dropLast(half.length) + end
        if (lastTrackedCursor >= 0) lastTrackedCursor += old.length + word.length - length
        if (undoneEpoch != contextEpoch) forgetUndone()
        ledger.takeBack(found, open, now, act.old + end + open)
        contextEpoch++
        currentHudAction = HudAction.None
        haptics.learnOrUndo()
        if (half.isNotEmpty()) continueWord(word, before, now)
        afterTakingBack(ic, act, found, settled, before)
        rememberPlace(before + word)
        // Not if this was one time too many, which ended the word.
        if (activeRawWord.contentEquals(word)) undoneEpoch = contextEpoch
        return true
    }

    /** [open] takes the place of [deleted], which was misspelt. */
    private fun isTypedAnew(deleted: String, open: String): Boolean {
        if (open.length < 3 || deleted.any { it.isWhitespace() }) return false
        if (deleted.commonPrefixWith(open, ignoreCase = true).length >= 2) return true
        return abs(deleted.length - open.length) <= 1 && deleted.zip(open).count { (a, b) -> !a.equals(b, ignoreCase = true) } <= 1
    }

    /** [settled] stands behind [act], and [before] is all the text up to the word being typed. */
    private fun afterTakingBack(ic: InputConnection, act: Act, found: Found, settled: String, before: String) {
        val isOpen = activeRawWord.isNotEmpty()
        val undone = ledger.newestUndone
        when (act.kind) {
            Act.Kind.CORRECTION, Act.Kind.MOVED_SPACE -> {
                undone?.lesson = learning { undoInEngine(act, found, settled, before) }
                if (found.wordsSince <= 0) lastAction = LastAction.None
                val isLearned = !icBridge.isIncognitoField && act.kind == Act.Kind.CORRECTION && !isLateI(act, found)
                notices.tookBack(act.old, isLearned)
                if (!act.isCaseOnly) noteReverted()
            }
            Act.Kind.WORD_BEFORE -> {
                undone?.lesson = learning {
                    if (found.wordsSince == 0 && !act.wasPutBack) {
                        engine.revertRetroactive(act.old, byUser = true)
                    } else {
                        undoInEngine(act, found, settled, before)
                    }
                }
                when (val last = lastAction) {
                    is LastAction.CommittedWord -> lastAction = last.copy(changedBefore = false, isAsTyped = false)
                    is LastAction.Punctuation -> if (last.ownSpace != null) last.ownSpace = icBridge.readPlace(ic)
                    else -> {}
                }
                val next = ledger.newest?.takeIf { it.kind == Act.Kind.CORRECTION && it.place.endsWith("${act.old} ") }
                notices.tookBackBefore(act.old, next?.old)
                noteReverted()
            }
            Act.Kind.DELETION -> {
                val word = act.old.trim()
                val hasLetters = word.any { it.isLetterOrDigit() }
                when {
                    isOpen || found.later.isNotBlank() -> setContext(before)
                    filledText.isActive -> noteFilledBefore(act.old)
                    else -> {
                        if (hasLetters && !icBridge.isRawField) {
                            engine.onWordRestored(word)
                            syncLastActionFromLattice(ic, showHud = false)
                        }
                        setContext(before.takeLast(CONTEXT))
                    }
                }
                if (!isOpen) {
                    knownAtCleanWordBoundary = before.endsWith(' ')
                    setAutoShiftFromText(before)
                }
                notices.restored(word, ledger.deletions)
            }
            Act.Kind.SENTENCE_END -> {
                setContext(before.takeLast(CONTEXT))
                if (!isOpen && found.later.isEmpty()) {
                    suppressDoubleSpaceOnce = true
                    knownAtCleanWordBoundary = true
                    lastAction = LastAction.None
                    syncLastActionFromText(before, showHud = false)
                }
                if (!isOpen) setAutoShiftFromText(before)
                notices.tookBackSentenceEnd()
            }
            Act.Kind.JOIN -> {
                setContext(before.takeLast(CONTEXT))
                if (found.wordsSince <= 0) lastAction = LastAction.None
            }
            Act.Kind.SNIPPET -> {
                setContext(before.takeLast(CONTEXT))
                if (!isOpen && found.later.isEmpty()) {
                    lastAction = LastAction.None
                    knownAtCleanWordBoundary = false
                    setAutoShiftFromText(before)
                }
                if (act.old.isBlank()) notices.settle() else notices.tookBack(act.old, isLearned = false)
            }
            Act.Kind.SPEECH, Act.Kind.SPEECH_GONE -> {
                val isBack = act.kind == Act.Kind.SPEECH_GONE
                if (isBack) notices.restored(act.old.trim(), 0) else notices.deletedSpeech(act.new)
                if (isOpen) {
                    setContext(before)
                } else if (found.later.isEmpty()) {
                    knownAtCleanWordBoundary = false
                    onDictationEnded(ic, if (isBack) LastAction.Dictation(act.old, act.new) else LastAction.None)
                } else {
                    onDictationEnded(ic, LastAction.None)
                }
            }
        }
    }

    /** `I` belongs to English. Whoever takes it back only later meant something else, or this one place. */
    private fun isLateI(act: Act, found: Found) =
        act.isCaseOnly && act.old.substringBefore('\'') == "i" && (found.wordsSince > 0 || activeRawWord.isNotEmpty())

    /** The engine learns that [act] was wrong and goes by the text as it is now. */
    private fun undoInEngine(act: Act, found: Found, settled: String, before: String) {
        val isLateI = isLateI(act, found)
        if (!act.wasPutBack) {
            val slot = engine.peekLastSlot().takeIf { activeRawWord.isEmpty() }
            val isLast = slot != null && slot.word.equals(act.new, ignoreCase = true) && slot.raw.equals(act.old, ignoreCase = true)
            if (isLast && engine.revertAndLearn() != null) return
            var undone: Pair<String, String>? = null
            val lesson = learning { undone = if (isLateI) null else engine.takeBackPrevious() }
            undone?.let { (now, then) ->
                if (hasSameWords(now, act.new + settled) && hasSameWords(then, act.old + settled)) return
                // That was something else.
                lesson?.let(engine::takeBackLearning)
            }
        }
        if (found.wordsSince <= 0) engine.discardPendingObs()
        setContext(before)
        when {
            isLateI -> {}
            act.kind == Act.Kind.WORD_BEFORE || ' ' in act.old -> engine.rejectLate(act.old, act.new)
            else -> engine.learnLate(
                act.old, act.new, hasOwnCapitals(act.old, icBridge.shouldAutoCapitalizeFromText(act.place)),
            )
        }
    }

    private fun hasSameWords(one: String, other: String): Boolean {
        fun words(text: String) = text.lowercase().split(NO_WORD).filter { it.isNotEmpty() }
        return words(one) == words(other)
    }

    /** Swipe Down right after Swipe Up. */
    private fun putBack(ic: InputConnection): Boolean {
        if (undoneEpoch != contextEpoch) return false
        if (putWordsBack.lastOrNull()?.first == ledger.undoneCount) {
            contextEpoch++
            haptics.tap()
            if (!putWordsBack.removeAt(putWordsBack.lastIndex).second(ic)) return false
            undoneEpoch = contextEpoch
            return true
        }
        val undone = ledger.newestUndone ?: return false
        val act = undone.act
        val open = undone.open
        val later = undone.was.drop(act.new.length)
        val since = later.length - act.own.length
        if (since > 0 && icBridge.isMarkedByApp(ic, undone.now.length, since)) return true
        if (!withInternalEdit { icBridge.replaceBeforeCursor(ic, undone.now, undone.was.dropLast(open.length), open) }) return false
        if (lastTrackedCursor >= 0) lastTrackedCursor += undone.was.length - undone.now.length
        undone.lesson?.let(engine::takeBackLearning)
        ledger.putBack(SystemClock.uptimeMillis())
        contextEpoch++
        haptics.tap()
        val text = icBridge.readContextBeforeCursor(ic, CONTEXT)
        val before = text.dropLast(open.length)
        lastAction = LastAction.None
        currentHudAction = HudAction.None
        when (act.kind) {
            Act.Kind.CORRECTION -> notices.corrected(act.old, act.new, emptyList())
            Act.Kind.WORD_BEFORE, Act.Kind.MOVED_SPACE -> notices.changedBefore(act.old, act.new, null, "")
            Act.Kind.DELETION -> {
                val word = act.old.trim()
                if (open.isEmpty() && later.isBlank() && !icBridge.isRawField && !filledText.isActive) engine.onWordDeleted(word)
                notices.deleted(word, ledger.deletions, isOpenWord = false, others = emptyList())
            }
            Act.Kind.SENTENCE_END -> notices.endedSentence()
            Act.Kind.JOIN -> {}
            Act.Kind.SPEECH -> {
                if (later.isEmpty()) lastAction = LastAction.Dictation(act.new, act.old)
                notices.restored(act.new.trim(), 0)
            }
            Act.Kind.SPEECH_GONE -> notices.deletedSpeech(act.old)
            Act.Kind.SNIPPET -> if (act.old.isBlank()) notices.settle() else notices.expanded(act.old, act.new, canTakeBack = true)
        }
        if (open != activeRawWord.toString()) {
            // It had become one word with what came back.
            continueWord(open, before, SystemClock.uptimeMillis())
        } else {
            setContext(before)
        }
        if (open.isEmpty()) {
            knownAtCleanWordBoundary = text.endsWith(' ')
            setAutoShiftFromText(text)
        }
        rememberPlace(text)
        undoneEpoch = contextEpoch
        return true
    }

    override fun onEnterTap() = endLine(isKey = false, icBridge::performEnterOrAction)

    internal fun onEnterKey(kind: EnterKind) = endLine(isKey = true) {
        when (kind) {
            EnterKind.USUAL -> icBridge.performEnterOrAction(it)
            EnterKind.NEW_LINE -> icBridge.startLine(it)
            EnterKind.SEND -> icBridge.send(it)
        }
    }

    /** @param end returns true if it was the action of the field and not a new line. */
    private fun endLine(isKey: Boolean, end: (InputConnection) -> Boolean) {
        val ic = currentInputConnection ?: return
        suppressDoubleSpaceOnce = false
        midWordRawEdit = false
        contextEpoch++
        if (activeRawWord.isNotEmpty()) {
            commitCurrentWord(appendSpace = false, trailing = "", nowMs = SystemClock.uptimeMillis(), isEnter = isKey)
        }
        if (icBridge.isLearnedProse && icBridge.readContextBeforeCursor(ic, 8).trimEnd(' ').endsWith(';')) stopCorrectingCode(ic)
        val isDone = withInternalEdit { end(ic) }
        hasSentEnter = !isDone
        if (isDone) forgetActs() else ledger.onNewLine()
        learnKeptWord()
        engine.resetSentence()
        lastAction = LastAction.None
        currentHudAction = HudAction.None
        knownAtCleanWordBoundary = false
        contextEpoch++
        // The editor may not have processed the key event yet, so don't read the text back.
        setAutoShift(icBridge.capFlags != 0)
    }

    override fun onShiftTap() {
        shiftIsAuto = false
        setShift(if (shift == ShiftMode.LOWER) ShiftMode.ONE_SHOT else ShiftMode.LOWER)
    }

    override fun onShiftDoubleTap() {
        haptics.learnOrUndo()
        setShift(ShiftMode.CAPS_LOCK)
    }

    private fun setShift(mode: ShiftMode) {
        shift = mode
        keyboardView?.setShift(mode)
    }

    override fun onCursorScrub(deltaChars: Int) = moveCursor(deltaChars, 0)

    internal fun moveCursor(chars: Int, lines: Int) {
        haptics.cursorTick()
        if (activeRawWord.isNotEmpty()) {
            withInternalEdit { currentInputConnection?.finishComposingText() }
            activeRawWord.clear()
            engine.clearWord()
        }
        midWordRawEdit = false
        isInFrontOfWord = false
        forgetActs()
        suppressDoubleSpaceOnce = true
        knownAtCleanWordBoundary = false
        engine.discardPendingObs()
        withInternalEdit {
            icBridge.moveCursorBy(currentInputConnection, chars)
            icBridge.moveCursorByLines(currentInputConnection, lines)
        }
        lastAction = LastAction.None
        currentHudAction = HudAction.None
        val scrubEpoch = ++contextEpoch
        mainHandler.postDelayed({
            if (scrubEpoch == contextEpoch && activeRawWord.isEmpty()) {
                val before = icBridge.readContextBeforeCursor(currentInputConnection, 96)
                setContext(before)
                syncLastActionFromText(before, showHud = false)
                setAutoShiftFromText(before)
            }
        }, 70L)
    }

    override fun onEmojiSelected(emoji: String) {
        haptics.tap()
        val ic = currentInputConnection ?: return
        if (lastAction is LastAction.Dictation) separateFromDictation(ic)
        midWordRawEdit = false
        suppressDoubleSpaceOnce = false
        knownAtCleanWordBoundary = false
        if (activeRawWord.isNotEmpty()) {
            commitCurrentWord(appendSpace = true, trailing = " ", nowMs = SystemClock.uptimeMillis())
        }
        withInternalEdit { ic.commitText(emoji, 1) }
        noteTextBefore(emoji)
        lastAction = LastAction.None
        currentHudAction = HudAction.None
        contextEpoch++
    }

    override fun onHudEmojiTap(emoji: String) {
        haptics.tap()
        withInternalEdit { currentInputConnection?.commitText("$emoji ", 1) }
        noteTextBefore(emoji)
        knownAtCleanWordBoundary = true
    }

    override fun onHudPillTap() {
        val ic = currentInputConnection ?: return
        when (val act = currentHudAction) {
            is HudAction.PasteClipboard -> {
                haptics.learnOrUndo()
                clipboardMonitor.markConsumed()
                withInternalEdit { ic.commitText(act.text, 1) }
                rereadContext()
                lastAction = LastAction.None
                suppressDoubleSpaceOnce = false
                knownAtCleanWordBoundary = false
                currentHudAction = HudAction.None
                contextEpoch++
                notices.clear()
                refreshAutoShift()
            }
            is HudAction.InsertNextWord -> {
                haptics.autocorrect()
                withInternalEdit { ic.commitText("${act.word} ", 1) }
                val before = icBridge.readContextBeforeCursor(ic, 96)
                setContext(before)
                lastAction = LastAction.None
                suppressDoubleSpaceOnce = false
                knownAtCleanWordBoundary = true
                currentHudAction = HudAction.None
                contextEpoch++
                notices.clear()
                offerNextWord()
                setAutoShiftKnown(false)
            }
            HudAction.CycleCandidate -> onSwipeDownCycle()
            HudAction.Undo -> onSwipeUpUndoOrLearn(null)
            HudAction.None -> {}
        }
    }

    // ---- Dictation ----

    /** What the words are written on for the user. */
    private val voicePage: KeyboardCanvasView? get() = if (keys.isOn) keys.page else keyboardView

    /** Not in password fields, and not after a row of crashes. */
    private val mayDictate get() = !icBridge.isPasswordField && !CrashGuard.basic

    override fun onVoiceKey() {
        val ic = currentInputConnection ?: return
        if (!mayDictate || dictation != null) return
        haptics.learnOrUndo()
        val create = SpeechEngine.provider(applicationContext)
        if (create == null) {
            SettingsActivity.showVoice(this)
            return
        }
        if (!MicPermissionActivity.isAllowed(this)) {
            if (!MicPermissionActivity.ask(this)) notices.message(MicPermissionActivity.ALLOW, 2400L, isNeeded = true)
            return
        }
        val userShift = if (shiftIsAuto || activeRawWord.isNotEmpty()) null else shift
        endWordAsTyped()
        currentHudAction = HudAction.None
        notices.clear()
        dictation = DictatedText(
            icBridge,
            ic,
            startsSentence = { before -> userShift?.let { it != ShiftMode.LOWER } ?: icBridge.shouldAutoCapitalizeFromText(before) },
            isLowerWord = engine::isUsuallyLowerCase,
        )
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
        // Not announced: the microphone would hear it. The buzz says it.
        if (keys.isOn) keys.openPage() else keyboardView?.openVoice()
        voice.start(create)
        CrashGuard.onKeyboardUsed(applicationContext)
    }

    override fun onVoiceDone() = voice.finish()

    override fun onVoiceCancel() {
        voice.stop()
        val dictated = closeDictation(isKept = false) ?: return
        val ic = currentInputConnection ?: return
        val text = dictated.shown
        if (withInternalEdit { dictated.remove(ic) } && text.isNotEmpty()) noteSpeech(ic, Act.Kind.SPEECH_GONE, text, "")
        onDictationEnded(ic, LastAction.None)
        rememberPlace(icBridge.readPlace(ic))
    }

    /** Where the keys were, the text can be read in every field: also in those that get it only when it is final. */
    private fun show(spoken: String) {
        this.spoken = dictation?.written(spoken)?.trim() ?: return
        voicePage?.voicePanel?.text = this.spoken
    }

    private inner class VoiceEvents : VoiceInput.Listener {
        override fun onVoiceState(state: VoiceInput.State) {
            voicePage?.voicePanel?.isFinishing = state == VoiceInput.State.FINISHING
        }

        override fun onVoiceLevel(level: Float) {
            voicePage?.voicePanel?.level = level
        }

        override fun onVoiceText(text: String) {
            show(text)
            val ic = currentInputConnection
            if (ic == null || dictation?.let { withInternalEdit { it.show(ic, text) } } == false) {
                dropDictation()
                onDictationEnded(ic ?: return, LastAction.None)
            }
        }

        override fun onVoiceEnd(text: String, problem: VoiceInput.Problem?) {
            haptics.tap()
            commitDictation(text)
            when (problem) {
                VoiceInput.Problem.MICROPHONE_IN_USE -> "The microphone is in use"
                VoiceInput.Problem.NOTHING_HEARD -> "Didn't catch that"
                VoiceInput.Problem.TOO_LONG -> "Stopped after 3 minutes"
                VoiceInput.Problem.ENGINE_FAILED -> "Voice typing stopped working"
                null -> return
            }.let { notices.message(it, 2400L, isNeeded = true) }
        }
    }

    /**
     * The keyboard closes, or the screen does. If the user has finished, the final text is only a moment away. The field
     * still takes it, until the input ends as well.
     */
    private fun onHiddenWhileDictating() {
        if (voice.state != VoiceInput.State.FINISHING) endDictationNow()
    }

    /** What is written so far stays. */
    private fun endDictationNow() {
        if (dictation != null) commitDictation(voice.stop())
    }

    private fun commitDictation(text: String) {
        if (text.isNotEmpty()) show(text)
        val dictated = closeDictation() ?: return
        val ic = currentInputConnection ?: return
        val isDone = withInternalEdit { dictated.commit(ic, text).also { if (!it) ic.finishComposingText() } }
        val isWritten = isDone && text.isNotEmpty()
        if (isWritten) noteSpeech(ic, Act.Kind.SPEECH, dictated.replaced, dictated.shown)
        onDictationEnded(ic, if (isWritten) LastAction.Dictation(dictated.shown, dictated.replaced) else LastAction.None)
    }

    /** Something else has happened to the field. What is written stays, and what is still to come has no place to go. */
    private fun dropDictation() {
        if (dictation == null) return
        voice.stop()
        closeDictation()
        leaveVoice()
        withInternalEdit { currentInputConnection?.finishComposingText() }
    }

    /** Some apps start the input anew after each change, in the same field. */
    private fun keepDictating(restarting: Boolean) {
        val dictated = dictation ?: return
        val ic = currentInputConnection
        if (restarting && !icBridge.isPasswordField && ic != null && dictated.isThere(ic)) dictated.composingLost = true else dropDictation()
    }

    private fun closeDictation(isKept: Boolean = true): DictatedText? {
        val dictated = dictation ?: return null
        dictation = null
        spoken = ""
        unregisterReceiver(screenOff)
        if (keys.isOn) keys.closePage(isKept) else keyboardView?.closeVoice(isKept)
        return dictated
    }

    private fun leaveVoice() {
        if (keys.isOn) keys.leavePage() else keyboardView?.voicePanel?.leaveNow()
    }

    /** What was dictated is neither corrected nor learned, but it is what the next word follows. */
    private fun onDictationEnded(ic: InputConnection, last: LastAction) {
        lastAction = last
        contextEpoch++
        rereadContext()
        setAutoShiftFromText(icBridge.readContextBeforeCursor(ic, 96))
    }

    /** The word being typed stays as it is, and what the keyboard knew about the text before is over. */
    private fun endWordAsTyped() {
        if (activeRawWord.isNotEmpty()) {
            withInternalEdit { currentInputConnection?.finishComposingText() }
            activeRawWord.clear()
            engine.clearWord()
        }
        midWordRawEdit = false
        isWordLiteral = false
        markSpacing = null
        lastAction = LastAction.None
        suppressDoubleSpaceOnce = false
        knownAtCleanWordBoundary = false
        contextEpoch++
    }

    /** The user goes on typing right behind the dictated text, with a letter, an emoji or the sign [sign]. */
    private fun separateFromDictation(ic: InputConnection, sign: String? = null) {
        // An opening quote can be a while back.
        val before = icBridge.readContextBeforeCursor(ic, 512)
        if (icBridge.isRawField || !needsSpaceAfter(before) || sign != null && !beginsWord(sign, before)) return
        withInternalEdit { ic.commitText(" ", 1) }
        noteTextBefore(" ")
        knownAtCleanWordBoundary = true
    }

    /** Whether [sign] belongs to what follows and not to the text [before]. */
    private fun beginsWord(sign: String, before: String): Boolean = when (sign) {
        "(", "[", "{", "$", "€", "£", "¥" -> true
        "\"" -> !before.last().isDigit() && !icBridge.isQuoteOpen(before.substringAfterLast('\n'))
        // A number goes on.
        else -> sign.singleOrNull()?.isDigit() == true && !before.last().isDigit()
    }

    private fun noteSpeech(ic: InputConnection, kind: Act.Kind, old: String, new: String) {
        ledger.addChange(kind, icBridge.readContextBeforeCursor(ic, UndoLedger.PLACE + new.length), old, new, "", SystemClock.uptimeMillis())
        if (kind == Act.Kind.SPEECH_GONE) notices.deletedSpeech(old)
    }

    // ---- Real keys ----

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        keys.onKey(event) || !keys.leavesBack(event) && super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        keys.onKey(event) || !keys.leavesBack(event) && super.onKeyUp(keyCode, event)

    /** Text of another app that comes as a key. */
    override fun onKeyMultiple(keyCode: Int, count: Int, event: KeyEvent): Boolean {
        endWordForApp()
        return super.onKeyMultiple(keyCode, count, event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean = keys.onMotion(event) || super.onGenericMotionEvent(event)

    /** Real keys were taken up or put away. The word being typed and the dictation go on. */
    internal fun onKeysChanged() {
        val old = keyboardView
        keyboardView = null
        notices.clear()
        notices = if (keys.isOn) keys.notices else pill
        currentHudAction = HudAction.None
        // Nobody sees it on the keys, and there it has another meaning.
        if (shift == ShiftMode.CAPS_LOCK) {
            shift = ShiftMode.LOWER
            refreshAutoShift()
        }
        old?.voicePanel?.leaveNow()
        if (hasView) {
            setInputView(onCreateInputView())
            keys.startField(isSameVisit = true)
            setUpView(isShown = true, startsOver = true)
            setUpVoice()
            if (keys.isOn) {
                if (dictation != null) {
                    keys.openPage()
                    showVoiceSoFar()
                }
                keys.onShown()
            }
        }
        checkIsWanted()
        updateInputViewShown()
    }

    internal val keyField: KeyFieldKind
        get() {
            val ic = currentInputConnection
            // Without a text field there is still a way to send keys.
            if (!currentInputStarted || ic == null || ic === currentInputBinding?.connection) return KeyFieldKind.NONE
            return when {
                icBridge.wantsKeys -> KeyFieldKind.KEYS
                icBridge.fieldKind == FieldKind.NUMBER || icBridge.fieldKind == FieldKind.PHONE -> KeyFieldKind.NUMBER
                icBridge.isPasswordField -> KeyFieldKind.PASSWORD
                else -> KeyFieldKind.TEXT
            }
        }
    internal val isPasswordField: Boolean get() = icBridge.isPasswordField
    internal val isIncognitoField: Boolean get() = icBridge.isIncognitoField
    internal val isWordOpen: Boolean get() = activeRawWord.isNotEmpty() || midWordRawEdit
    internal val isDictating: Boolean get() = dictation != null
    internal val isListening: Boolean get() = isDictating && voice.state != VoiceInput.State.FINISHING

    internal fun endSpeech() = endDictationNow()

    /** @param isOwnKey it is one of the phone. */
    internal fun typeKey(char: Char, downMs: Long, ownCase: LetterCase?, isShiftHeld: Boolean, isOwnKey: Boolean) =
        typeLetter(char, downMs, ownCase, isByHand = isOwnKey) { engine.pushPress(char, downMs, it, isShiftHeld).first }

    /** Writes [char] just so, and returns true, if it comes from a scanner that calls itself a keyboard. */
    internal fun typeScanned(char: String, timeMs: Long): Boolean {
        val ic = currentInputConnection ?: return false
        if (timeMs - scannedMs >= SCANNER_MS) scan.setLength(0)
        scannedMs = timeMs
        val first = scan.toString()
        if (scan.length <= SCANNED) scan.append(char)
        if (scan.length < SCANNED) return false
        if (scan.length == SCANNED) {
            if (activeRawWord.isNotEmpty()) commitAsTyped(ic, appendSpace = false)
            withInternalEdit { icBridge.writeLiterally(ic, first) }
            notices.settle()
        }
        contextEpoch++
        lastAction = LastAction.None
        currentHudAction = HudAction.None
        markSpacing = null
        midWordRawEdit = false
        knownAtCleanWordBoundary = false
        suppressDoubleSpaceOnce = true
        withInternalEdit { ic.commitText(char, 1) }
        setAutoShiftKnown(false)
        return true
    }

    /** The app is about to change the text or to move the cursor, and what it reports then is news. */
    internal fun endWordForApp() {
        endSpeech()
        endWordAsTyped()
        engine.discardPendingObs()
        lastInternalEditMs = 0L
    }

    /** Copying and the like is what Ctrl does with these keys in most apps, but not in all. The others are the app's. */
    internal fun pressCtrl(key: KeyIn) {
        val ic = currentInputConnection ?: return
        endWordForApp()
        val action = when (key.code) {
            KeyEvent.KEYCODE_C -> android.R.id.copy
            KeyEvent.KEYCODE_X -> android.R.id.cut
            KeyEvent.KEYCODE_V -> android.R.id.paste
            KeyEvent.KEYCODE_A -> android.R.id.selectAll
            else -> 0
        }
        if (action != 0 && !icBridge.wantsKeys && ic.performContextMenuAction(action)) return
        val shift = key.meta and (KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON or KeyEvent.META_SHIFT_RIGHT_ON)
        icBridge.sendKey(ic, key.code, InputConnectionBridge.CTRL or shift)
    }

    internal fun pressTab() {
        icBridge.sendKey(currentInputConnection ?: return, KeyEvent.KEYCODE_TAB, 0)
    }

    /**
     * The sign typed last becomes [wanted], or its next sibling. Returns all that it can be, the present one first, or null
     * if no such sign was the last thing typed.
     */
    internal fun changeSign(wanted: String? = null): List<String>? {
        val ic = currentInputConnection ?: return null
        if (signEpoch != contextEpoch) return null
        val new = wanted ?: Siblings.next(lastSign) ?: return null
        val end = if (ownSpace() != null) " " else ""
        if (!withInternalEdit { icBridge.replaceBeforeCursor(ic, lastSign + end, new + end, "") }) return null
        haptics.tap()
        if (lastAction is LastAction.OwnSpace) lastAction = LastAction.OwnSpace(icBridge.readPlace(ic))
        rereadContext()
        markSpacing = null
        lastSign = new
        signEpoch = ++contextEpoch
        return Siblings.of(new)
    }

    /** All of [text] comes at once, and one Swipe Up takes it back. */
    internal fun insertSnippet(text: String) {
        val ic = currentInputConnection ?: return
        if (lastAction is LastAction.Dictation) separateFromDictation(ic)
        if (activeRawWord.isNotEmpty()) {
            commitCurrentWord(appendSpace = true, trailing = " ", nowMs = SystemClock.uptimeMillis())
        }
        val replaced = ic.getSelectedText(0)?.toString().orEmpty()
        withInternalEdit { ic.commitText(text, 1) }
        noteSpeech(ic, Act.Kind.SNIPPET, replaced, text)
        notices.settle()
        midWordRawEdit = false
        suppressDoubleSpaceOnce = false
        knownAtCleanWordBoundary = false
        currentHudAction = HudAction.None
        onDictationEnded(ic, LastAction.None)
    }

    internal fun insertNextWord() {
        if (currentHudAction is HudAction.InsertNextWord) onHudPillTap()
    }

    override fun onFanTick() {
        haptics.cursorTick()
    }

    override fun onSearchDelete() {
        haptics.deleteWord()
    }

    override fun onSearchUndo() {
        haptics.learnOrUndo()
    }

    override fun onLetterLayoutChanged(chars: String, rects: FloatArray) {
        engine.setLayout(chars, rects)
    }

    private fun setAutoShift(autoCap: Boolean) {
        if (shift == ShiftMode.CAPS_LOCK) return
        shiftIsAuto = true
        setShift(if (autoCap) ShiftMode.ONE_SHOT else ShiftMode.LOWER)
    }

    /** For callers that know whether a sentence just ended. Other caps rules have to look at the text. */
    private fun setAutoShiftKnown(sentenceEnded: Boolean) {
        if (icBridge.hasPlainSentenceCaps) setAutoShift(sentenceEnded) else refreshAutoShift()
    }

    private fun setAutoShiftFromText(before: String) {
        // The next letter brings a space.
        val next = if (lastAction is LastAction.Dictation && needsSpaceAfter(before)) "$before " else before
        setAutoShift(icBridge.shouldAutoCapitalizeFromText(next))
    }

    private fun refreshAutoShift() {
        if (shift == ShiftMode.CAPS_LOCK) return
        if (lastAction is LastAction.Dictation) return setAutoShiftFromText(icBridge.readContextBeforeCursor(currentInputConnection, 96))
        setAutoShift(icBridge.shouldAutoCapitalize(currentInputConnection))
    }

    /** A one-shot shift ends with the letter it was used for, except in all-caps fields. */
    private fun consumeOneShotShift() {
        if (shift == ShiftMode.ONE_SHOT && !icBridge.capsEveryLetter) setShift(ShiftMode.LOWER)
    }

    /** Filled text and what raw fields hold is not context for the user's next word, and the model must not read it. */
    private fun setContext(before: String) =
        engine.setContextText(if (filledText.isActive || icBridge.isRawField) "" else before)

    /** A character was deleted and [before] is left. */
    private fun onCharDeleted(before: String) {
        if (icBridge.isRawField) {
            engine.discardPendingObs()
        } else if (filledText.isActive) {
            // Enough for the engine to see that its last word is being taken back.
            val last = before.trimEnd().takeLastWhile { !it.isWhitespace() }
            engine.onCharDeleted(if (filledText.startsToken(last)) "" else last)
            setContext("")
        } else {
            engine.onCharDeleted(before)
            setContext(before)
        }
    }

    /** The text before the cursor changed in a way the engine did not see. */
    private fun rereadContext() {
        // With filled text in it, the engine keeps to what it has seen of the user's own.
        if (!filledText.isActive) setContext(icBridge.readContextBeforeCursor(currentInputConnection, 96))
    }

    /** The user typed [text], which is not a word. */
    private fun noteTextBefore(text: String) {
        if (!icBridge.isRawField) engine.noteTextBefore(text, typed = true)
    }

    /** All that a correction needs to know of [text], some of which was filled in: whether it ends with a letter. */
    private fun noteFilledBefore(text: String) {
        if (icBridge.isRawField) return
        val end = text.trimEnd(' ', '\u00A0', '\t')
        val last = if (end.isEmpty()) "" else end.substring(end.offsetByCodePoints(end.length, -1))
        engine.noteTextBefore(last, typed = false)
    }

    private fun offerNextWord() {
        if (!mayShowNextWord()) return
        val epoch = contextEpoch
        model.nextWord { showNextWord(it, epoch) }
    }

    /** [epoch] is the [contextEpoch] for which [word] was predicted. */
    private fun showNextWord(word: String, epoch: Long) {
        if (epoch != contextEpoch || activeRawWord.isNotEmpty() || currentHudAction != HudAction.None ||
            keyboardView?.let { it.mode != KeyboardMode.QWERTY } == true
        ) return
        currentHudAction = HudAction.InsertNextWord(word)
        notices.offerNextWord(word)
    }

    private fun loadEngineAssetsAsync() {
        if (assetsLoaded) return
        assetsLoaded = true
        ioExecutor.execute {
            // Zero-copy mmap directly from uncompressed APK AssetFileDescriptors (0 JVM ByteArray / JNI copy!),
            // with automatic InputStream fallback if an OEM repackages assets compressed.
            val lexLoaded = runCatching {
                assets.openFd("lexicon.flx").use { afd ->
                    engine.loadLexiconFd(afd.parcelFileDescriptor.fd, afd.startOffset, afd.length) > 0
                }
            }.getOrDefault(false)
            if (!lexLoaded) {
                runCatching { assets.open("lexicon.flx").use { engine.loadLexicon(it.readBytes()) } }
            }

            val ngLoaded = runCatching {
                assets.openFd("ngram.fln").use { afd ->
                    engine.loadNgramFd(afd.parcelFileDescriptor.fd, afd.startOffset, afd.length)
                }
            }.getOrDefault(false)
            if (!ngLoaded) {
                runCatching { assets.open("ngram.fln").use { engine.loadNgram(it.readBytes()) } }
            }
            loadBrainIfNeeded()
            mainHandler.post { CrashGuard.onKeyboardLoaded(applicationContext) }
        }
    }

    private fun loadBrainAsync() {
        runCatching { ioExecutor.execute { loadBrainIfNeeded() } }
    }

    /** Runs on [ioExecutor]. An earlier queued job may already have done the work. */
    private fun loadBrainIfNeeded() {
        // Without them nothing is saved over them either.
        if (CrashGuard.basic || !brain.needsLoad) return
        brain.load()
        // The file has its own copy of the snippets, which can be older than the one in the settings.
        syncSnippetsToEngine()
    }

    private fun syncSnippetsToEngine() {
        val map = prefs.getSnippets()
        hasUserSnippets = map.isNotEmpty()
        engine.clearSnippets()
        for ((trig, exp) in map) {
            engine.setSnippet(trig, exp)
        }
    }
}
