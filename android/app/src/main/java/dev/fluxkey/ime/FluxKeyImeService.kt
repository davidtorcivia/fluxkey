package dev.fluxkey.ime

import android.annotation.TargetApi
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.view.inputmethod.InputConnection
import java.util.concurrent.Executors

/**
 * FluxKey InputMethodService:
 * - Zero-IPC continuous typing fast path + API 31+ single-IPC surrounding text snapshots
 * - The language model works on its own thread, and Space waits a few milliseconds for it at most (see [LanguageModel])
 * - Editor-truth Double Space Period (timerless, NBSP-aware, immune to delayed onUpdateSelection)
 * - Exact IME insets (`onComputeInsets` + non-fullscreen) so host apps slide bottom inputs cleanly
 * - Instant down-touch haptics + 10-word Swipe-Up undo stack + 12-slot backtracking lattice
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

    // 10-word multi-word undo stack for Swipe Left / hold-delete!
    private val deletedWordStack = ArrayDeque<Deleted>(10)

    /** Something that Swipe Up brings back. */
    private class Deleted(
        val text: String,
        /** Only for a whole dictation: the selected text it had taken the place of, and which is there again. */
        val replaced: String? = null,
        /** Only for a whole dictation: where the cursor was without it, see [InputConnectionBridge.readPlace]. */
        val place: String? = null,
    )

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
            val wasAutocorrected: Boolean,
            val trailing: String,
            /** What the word before was and is, if this commit changed it and that has not been undone. */
            val retroOld: String? = null,
            val retroNew: String? = null,
            /** The word before was joined to this one. */
            val merged: Boolean = false,
        ) : LastAction()
        data class Punctuation(
            var currentPunct: String,
            var cycleIdx: Int,
            val isFromDoubleSpace: Boolean,
            /** The word before it, if there is something about it to undo. */
            val priorCorrected: CommittedWord? = null,
            /** If the keyboard put a space after it by itself: the text up to there, see [InputConnectionBridge.readPlace]. */
            var ownSpace: String? = null,
            /** The user has pressed Space since. */
            var spaceSwallowed: Boolean = false,
        ) : LastAction()
        /** The user typed a space in a literal field. */
        data object LiteralSpace : LastAction()
        /** The keyboard put a space after this closing bracket, quote or percent sign by itself. */
        data class OwnSpace(val place: String) : LastAction()
        /** The keyboard took back the space after a period. The text ends with [now] and a space, and would have been [split]. */
        data class JoinedWord(val now: String, val split: String) : LastAction()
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
    // Whether the keyboard itself turned the one-shot shift on.
    private var shiftIsAuto: Boolean = true

    companion object {
        private const val MAX_UNDO_WORDS = 10
        private val SENTENCE_ENDS = setOf(".", "!", "?")
        private val PUNCT_CYCLE = listOf(".", ",", "?", "!", "...", ":", ";", "-")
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
        prefs = FluxPrefs(this, forKeyboard = true)
        haptics = HapticsEngine(this).apply { enabled = prefs.hapticsEnabled }
        clipboardMonitor = SmartClipboardMonitor(this, onCopied = { mainHandler.post(::onCopied) }) { prefs.clipboardGhost }.apply { start() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) autofill = InlineAutofill(this, prefs, ::onAutofillPicked)
        model = LanguageModel(applicationContext, prefs, engine, onChecked = ::sayWhatIsOff)
        brainStore = BrainStore.get(this)
        brain = brainStore.openSession(engine)
        brainStore.attachLive(brain) { loadBrainAsync() }
        loadEngineAssetsAsync()
    }

    override fun onDestroy() {
        endDictationNow()
        voice.close()
        clipboardMonitor.stop()
        autofill?.onKeyboardHidden()
        mainHandler.removeCallbacksAndMessages(null)
        // Saved right here: a job queued behind a model load could run too late.
        engine.flushPendingObs()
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
        val view = KeyboardCanvasView(this, prefs, this)
        keyboardView = view
        // The phone was turned meanwhile.
        if (dictation != null) {
            view.openVoice()
            view.voicePanel.text = spoken
            view.voicePanel.isFinishing = voice.state == VoiceInput.State.FINISHING
        }
        return view
    }

    override fun setInputView(view: View) =
        super.setInputView((view as? KeyboardCanvasView)?.let { autofill?.wrap(it) } ?: view)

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
        deletedWordStack.clear()
        engine.clearWord()
        engine.discardPendingObs()
        lastAction = LastAction.None
        knownAtCleanWordBoundary = false
        contextEpoch++
        if (currentHudAction !is HudAction.PasteClipboard) {
            currentHudAction = HudAction.None
            keyboardView?.clearGhostHud()
        }
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        val kv = keyboardView ?: return
        if (kv.visibility == View.VISIBLE && kv.height > 0) {
            ((kv.parent as? InlineSuggestionHost) ?: kv).getLocationInWindow(tmpLoc)
            outInsets.contentTopInsets = tmpLoc[1]
            outInsets.visibleTopInsets = tmpLoc[1]
            outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_VISIBLE
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        engine.setLandscape(newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE)
        // Live-sync Auto Dark/Light, Material You Monet palette, and foldable/tablet split layout!
        keyboardView?.applyPrefs()
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        withInternalEdit { currentInputConnection?.finishComposingText() }
        startField(attribute, sameVisit = restarting)
        keepDictating(restarting)
        if (!restarting) autofill?.onFieldChanged()
        filledText.onInputStarted(attribute, icBridge.isPasswordField, restarting, lastTrackedCursor, currentInputConnection)
        engine.flushPendingObs()
        engine.setAppPackage(icBridge.currentPackage)
        engine.setIncognito(icBridge.isIncognitoField)
        engine.clearWord()
        activeRawWord.clear()
        midWordRawEdit = false
        isInFrontOfWord = false
        currentHudAction = HudAction.None
        suppressDoubleSpaceOnce = false
        knownAtCleanWordBoundary = false
        lastTrackedCursor = attribute?.initialSelStart ?: -1

        val ctx = icBridge.readContextBeforeCursor(currentInputConnection, 96)
        forgetLastAction(restarting, ctx)
        setContext(ctx)
        contextEpoch++

        val wantMode = when (icBridge.fieldKind) {
            FieldKind.NUMBER, FieldKind.PHONE -> KeyboardMode.NUMPAD
            else -> KeyboardMode.QWERTY
        }
        keyboardView?.let { kv ->
            kv.setActiveAppPackage(icBridge.currentPackage)
            kv.setFieldContext(icBridge.fieldKind, icBridge.isIncognitoField, icBridge.isTextMasked)
            kv.enterLabel = icBridge.actionLabel
            if (kv.mode == KeyboardMode.NUMPAD || wantMode == KeyboardMode.NUMPAD) {
                kv.setMode(wantMode)
            }
            setAutoShiftFromText(ctx)
        }
    }

    /**
     * Some apps start the input anew after each change, in the same field. If a dictation has just been written there or
     * taken back, the user can still undo that.
     */
    private fun forgetLastAction(restarting: Boolean, before: String) {
        if (!restarting || !isDictationJustGone(before)) deletedWordStack.clear()
        if (!restarting || lastAction !is LastAction.Dictation || !isEchoOfLastAction(before)) lastAction = LastAction.None
    }

    private fun startField(info: EditorInfo?, sameVisit: Boolean) {
        icBridge.onStartInput(info, prefs.correctEverywhere, sameVisit, currentInputConnection, prefs::wantsCorrections)
        if (icBridge.recheckLearnedProse(currentInputConnection)) rememberField(null)
        updateNextWordWanted()
        keyboardView?.hasVoiceKey = mayDictate
        keyboardView?.canDictate = mayDictate && SpeechEngine.provider(applicationContext) != null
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
        startField(info, sameVisit = true)
        haptics.enabled = prefs.hapticsEnabled
        autofill?.applyTheme()

        engine.flushPendingObs()
        engine.setAppPackage(icBridge.currentPackage)
        engine.setIncognito(icBridge.isIncognitoField)
        engine.setLandscape(resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
        engine.setOneHandedMode(prefs.oneHandedMode)
        syncSnippetsToEngine()
        model.onKeyboardShown()
        if (brain.needsLoad) loadBrainAsync()

        val ctx = icBridge.readContextBeforeCursor(currentInputConnection, 96)
        setContext(ctx)
        contextEpoch++

        activeRawWord.clear()
        midWordRawEdit = false
        forgetLastAction(restarting, ctx)
        engine.clearWord()
        currentHudAction = HudAction.None
        suppressDoubleSpaceOnce = false
        knownAtCleanWordBoundary = false
        lastTrackedCursor = info?.initialSelStart ?: -1

        val wantMode = when (icBridge.fieldKind) {
            FieldKind.NUMBER, FieldKind.PHONE -> KeyboardMode.NUMPAD
            else -> KeyboardMode.QWERTY
        }
        keyboardView?.apply {
            applyPrefs()
            setActiveAppPackage(icBridge.currentPackage)
            setFieldContext(icBridge.fieldKind, icBridge.isIncognitoField, icBridge.isTextMasked)
            enterLabel = icBridge.actionLabel
            if (!restarting || mode == KeyboardMode.NUMPAD || wantMode == KeyboardMode.NUMPAD) {
                setMode(wantMode)
            }
            setAutoShiftFromText(ctx)
            if (prefs.debugXray) updateXrayGaussians(engine.debugGaussians())
        }

        isKeyboardOpen = true
        offerPaste()
        sayWhatIsOff()
    }

    /** A chip for an OTP or text that was copied in the last 60 seconds. */
    private fun offerPaste() {
        if (!prefs.clipboardGhost || icBridge.isIncognitoField) return
        val chip = clipboardMonitor.getFreshChip() ?: return
        currentHudAction = HudAction.PasteClipboard(chip.pasteText)
        keyboardView?.showGhostHud(chip.displayLabel, if (chip.isOtp) "OTP" else "tap to paste", null, 5000L)
    }

    /** Something was copied, maybe from the message above the field. */
    private fun onCopied() {
        val hud = keyboardView?.hud ?: return
        if (!isKeyboardOpen || activeRawWord.isNotEmpty()) return
        // A correction that can still be undone comes first.
        if (!hud.isVisible || currentHudAction is HudAction.PasteClipboard) offerPaste()
    }

    /** Once per crash. The guard may stop the model only after the keyboard has opened. */
    private fun sayWhatIsOff() {
        if (!isKeyboardOpen) return
        val notice = CrashGuard.notice(applicationContext) ?: return
        currentHudAction = HudAction.None
        keyboardView?.showGhostHud(notice, "", null, 6000L)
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
            else -> !(mayBeOurEdit && deletedWordStack.isNotEmpty())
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

        if (cursorMovedExternally || composingBroken) {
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
            if (!selectionRangeActive && activeRawWord.isEmpty() && isDictationJustGone(before)) {
                lastTrackedCursor = newSelStart
                return
            }

            withInternalEdit { currentInputConnection?.finishComposingText() }
            activeRawWord.clear()
            midWordRawEdit = false
            isInFrontOfWord = false
            deletedWordStack.clear()
            engine.clearWord()
            engine.discardPendingObs()
            lastAction = LastAction.None
            if (currentHudAction !is HudAction.PasteClipboard) {
                if (currentHudAction != HudAction.None) keyboardView?.clearGhostHud()
                currentHudAction = HudAction.None
            }
            suppressDoubleSpaceOnce = true
            knownAtCleanWordBoundary = false
            contextEpoch++
            setContext(before)
            syncLastActionFromText(before, showHud = false)
            setAutoShiftFromText(before)
        }
        lastTrackedCursor = newSelStart
    }

    /** True if the last thing to happen was that a dictation was taken back. */
    private fun isDictationJustGone(before: String): Boolean =
        deletedWordStack.lastOrNull()?.place?.let { icBridge.isPlace(before, it) } == true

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
        if (wasDictating) keyboardView?.voicePanel?.leaveNow()
        withInternalEdit { currentInputConnection?.finishComposingText() }
        activeRawWord.clear()
        midWordRawEdit = false
        deletedWordStack.clear()
        engine.clearWord()
        engine.flushPendingObs()
        lastAction = LastAction.None
        currentHudAction = HudAction.None
        suppressDoubleSpaceOnce = false
        knownAtCleanWordBoundary = false
        super.onFinishInput()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        if (finishingInput) endDictationNow() else onHiddenWhileDictating()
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
        engine.flushPendingObs()
        runCatching { ioExecutor.execute { brain.save() } }
        AutoBackup.onTypingEnded(this)
        model.onKeyboardHidden()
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
        val ic = currentInputConnection ?: return
        val kv = keyboardView ?: return
        if (lastAction is LastAction.Dictation) separateFromDictation(ic)
        // Two capitalized words can be a name.
        if (lastAction == LastAction.LiteralSpace && kv.shiftMode == ShiftMode.LOWER) startCorrectingProse(ic)
        val mark = currentMark()
        lastAction = LastAction.None
        deletedWordStack.clear()
        suppressDoubleSpaceOnce = false
        contextEpoch++

        if (currentHudAction is HudAction.PasteClipboard || currentHudAction is HudAction.InsertNextWord) kv.clearGhostHud()
        currentHudAction = HudAction.None

        if (icBridge.isRawField) {
            knownAtCleanWordBoundary = false
            val ch = if (kv.shiftMode != ShiftMode.LOWER) fallbackChar.uppercaseChar() else fallbackChar
            withInternalEdit { ic.commitText(ch.toString(), 1) }
            consumeOneShotShift(kv)
            return
        }

        var letterCase = when {
            kv.shiftMode == ShiftMode.LOWER -> LetterCase.LOWER
            icBridge.capsEveryLetter || (kv.shiftMode == ShiftMode.ONE_SHOT && shiftIsAuto) -> LetterCase.AUTO
            else -> LetterCase.SHIFT
        }
        consumeOneShotShift(kv)
        if (activeRawWord.isEmpty()) {
            isWordLiteral = false
            composingStart = -1
            mark?.isAutoCapital = letterCase == LetterCase.AUTO
        }

        // Zero-IPC continuous typing fast path: right after a Space/commit, skip all surrounding-text
        // reads! Otherwise use ONE single API 31+ `getSurroundingSnapshot` call (1 IPC instead of 4!).
        if (activeRawWord.isEmpty() && !midWordRawEdit && !knownAtCleanWordBoundary) {
            val snap = icBridge.getSurroundingSnapshot(ic, 96, 1)
            isInFrontOfWord = snap?.after?.firstOrNull()?.let { it.isLetter() || it == '\'' } == true
            val isBehindWord = snap?.before?.lastOrNull()?.let { it.isLetterOrDigit() || it == '\'' } == true
            if (isInFrontOfWord && isBehindWord ||
                snap != null && (filledText.isContinuedAfter(snap.before) || continuesAddress(snap.before))
            ) {
                midWordRawEdit = true
                engine.discardPendingObs()
            } else if (snap != null) {
                val reattached = withInternalEdit { icBridge.pullTrailingWordPrefixFromSnapshot(ic, snap) }
                if (reattached != null) {
                    val (prefix, precedingContext) = reattached
                    continueWord(prefix, precedingContext, timestampMs)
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
        val typedChar = if (letterCase == LetterCase.LOWER) fallbackChar else fallbackChar.uppercaseChar()

        if (midWordRawEdit) {
            withInternalEdit { ic.commitText(typedChar.toString(), 1) }
            return
        }

        val (raw, _) = engine.pushTap(normX, normY, timestampMs, touchMajor, touchMinor, orientation, letterCase)
        if (raw.isEmpty()) {
            // The engine is unusable. Keep the keyboard typing.
            activeRawWord.clear()
            withInternalEdit {
                ic.finishComposingText()
                ic.commitText(typedChar.toString(), 1)
            }
            return
        }
        showTypedWord(ic, mark, raw)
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
        // Seeding tells the engine's own part the same, but not the model.
        setContext(precedingContext)
        engine.seedPrefix(prefix, precedingContext, nowMs)
        activeRawWord.setLength(0)
        activeRawWord.append(prefix)
        isWordLiteral = false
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
        refreshAutoShift()
        keyboardView?.showGhostHud("Autocorrect off here", "", null, 1800L)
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
            deletedWordStack.clear()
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
                deletedWordStack.clear()
                suppressDoubleSpaceOnce = false
                knownAtCleanWordBoundary = true
                lastAction = LastAction.None
                currentHudAction = HudAction.None
                contextEpoch++
                rereadContext()
                setAutoShiftKnown(false)
                keyboardView?.showGhostHud("${snippetHit.first} -> ${snippetHit.second.quotedShort()}", "", null, 1400L)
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
                deletedWordStack.clear()
                lastAction = LastAction.Punctuation(".", 0, isFromDoubleSpace = true, ownSpace = icBridge.readPlace(ic))
                currentHudAction = HudAction.CycleCandidate
                contextEpoch++
                setAutoShiftKnown(true)
                keyboardView?.showGhostHud(". ", "Down , ? !  |  Up undo", null, 1300L)
                returnToQwertyIfInSymbols()
                return
            }
        }

        withInternalEdit { ic.commitText(" ", 1) }
        noteTextBefore(" ")
        deletedWordStack.clear()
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

    private fun commitCurrentWord(appendSpace: Boolean, trailing: String, nowMs: Long): LastAction.CommittedWord? {
        val ic = currentInputConnection ?: return null
        // The switch in the settings can change while the keyboard is open.
        updateNextWordWanted()
        if (isWordLiteral || isInFrontOfWord && trailing.isEmpty()) {
            commitAsTyped(ic, appendSpace)
            return null
        }
        val composing = activeRawWord.toString()
        val res = engine.commitWord(nowMs)
        activeRawWord.clear()
        deletedWordStack.clear()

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
                icBridge.commitWordAndChangePrev(ic, composing, res.committed, appendSpace, res.retroOld, res.retroNew)
            }
            if (changed) {
                appliedRetroOld = res.retroOld
                appliedRetroNew = res.retroNew
            }
        } else {
            withInternalEdit { icBridge.commitWord(ic, res.committed, appendSpace) }
        }
        if (res.retroOld != null && appliedRetroOld == null) {
            // The word is not there as the engine knows it. Tell it what is.
            engine.revertRetroactive(res.retroOld, byUser = false)
            rereadContext()
        }

        if (res.autocorrected || appliedRetroNew != null) {
            icBridge.reverts.corrected()
            haptics.autocorrect()
        }

        val committedAction = LastAction.CommittedWord(
            currentWord = res.committed,
            rawLiteral = res.raw,
            wasAutocorrected = res.autocorrected,
            trailing = trailing,
            retroOld = appliedRetroOld,
            retroNew = appliedRetroNew,
            merged = res.merged,
        )
        lastAction = if (res.snippet) LastAction.None else committedAction

        val alts = res.candidates.drop(1).take(2).joinToString(" / ") { it.word }
        val spokenCorrection = "Autocorrected ${res.raw} to ${res.committed}"
        val showedAutocorrectHud = when {
            appliedRetroOld != null && appliedRetroNew != null -> {
                currentHudAction = HudAction.Undo
                val spoken = "Changed $appliedRetroOld to $appliedRetroNew"
                keyboardView?.showGhostHud(
                    "$appliedRetroOld -> $appliedRetroNew",
                    "Up undo",
                    null,
                    1800L,
                    announcement = if (res.autocorrected) "$spoken. $spokenCorrection" else spoken,
                )
                true
            }
            res.autocorrected -> {
                currentHudAction = HudAction.CycleCandidate
                keyboardView?.showGhostHud(
                    res.committed,
                    if (alts.isNotEmpty()) "Down $alts" else "Up learn ${res.raw}",
                    null,
                    1600L,
                    announcement = spokenCorrection,
                )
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
        return if (res.snippet) null else committedAction
    }

    /** Ends the word being typed without a correction, and nothing is learned from it. */
    private fun commitAsTyped(ic: InputConnection, appendSpace: Boolean) {
        val word = activeRawWord.toString()
        activeRawWord.clear()
        deletedWordStack.clear()
        engine.clearWord()
        engine.discardPendingObs()
        withInternalEdit {
            ic.finishComposingText()
            if (appendSpace) ic.commitText(" ", 1)
        }
        rereadContext()
        val mark = markSpacing.takeIf { isWordLiteral && it?.use == MarkUse.IN_WORD }
        lastAction = if (mark != null && appendSpace) {
            LastAction.JoinedWord(mark.textFor(MarkUse.IN_WORD) + word, mark.textFor(MarkUse.PUNCTUATION) + mark.shownAfterSpace(word))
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
        deletedWordStack.clear()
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
                    priorCorrected = priorCommitted?.takeIf {
                        it.wasAutocorrected || it.retroNew != null || it.currentWord != it.rawLiteral
                    },
                    ownSpace = ownSpace,
                )
                currentHudAction = if (priorCommitted?.retroNew != null) HudAction.Undo else HudAction.CycleCandidate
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
            lastAction = LastAction.None
            currentHudAction = HudAction.None
            knownAtCleanWordBoundary = false
            if (isSmiley) {
                mark!!.signs += text
                mark.place = icBridge.readPlace(ic)
            }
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
        deletedWordStack.clear()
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
            onCharDeleted(updatedBefore)
            syncLastActionFromText(updatedBefore, showHud = true)
            setAutoShiftFromText(updatedBefore)
        } else {
            engine.discardPendingObs()
            refreshAutoShift()
        }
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
        val isChangeThere = slot.retroNew != null && icBridge.endsWithWord(before, "${slot.retroNew} ${slot.word}$trailing")
        lastAction = LastAction.CommittedWord(
            currentWord = slot.word,
            rawLiteral = slot.raw,
            wasAutocorrected = slot.autocorrected,
            trailing = trailing,
            retroOld = slot.retroOld.takeIf { isChangeThere },
            retroNew = slot.retroNew.takeIf { isChangeThere },
        )
        if (showHud && slot.alts.isNotEmpty()) {
            currentHudAction = HudAction.CycleCandidate
            keyboardView?.showGhostHud(slot.word, "Down ${slot.alts.take(2).joinToString(" / ")}", null, 1500L)
        }
    }

    private fun syncLastActionFromLattice(ic: InputConnection?, showHud: Boolean) {
        if (activeRawWord.isNotEmpty() || icBridge.isRawField) return
        val slot = engine.peekLastSlot() ?: return
        val length = slot.word.length + (slot.retroNew?.length ?: 0) + 4
        val before = ic?.getTextBeforeCursor(length, 0)?.toString() ?: return
        syncLastActionFromText(before, showHud)
    }

    /** For HUD messages that quote the field's text. Passwords must not become readable on the keyboard. */
    private fun hudText(verb: String, text: String) = if (icBridge.isPasswordField) verb else "$verb \"${text.quotedShort()}\""

    private fun pushUndoWord(text: String) = pushUndo(Deleted(text))

    private fun pushUndo(deleted: Deleted) {
        if (deletedWordStack.size >= MAX_UNDO_WORDS) {
            deletedWordStack.removeFirst()
        }
        deletedWordStack.addLast(deleted)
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
            pushUndoWord(wiped)
            syncLastActionFromLattice(ic, showHud = false)
            keyboardView?.showGhostHud(hudText("Cleared", wiped), "Up undo (${deletedWordStack.size})", null, 1400L)
            return
        }

        val (deleted, remainingBefore) = withInternalEdit { icBridge.deleteLastWordWithContext(ic) }
        if (deleted.isNotEmpty()) {
            if (deleted.any { it.isLetterOrDigit() }) engine.onWordDeleted(deleted.trim())
            if (filledText.isActive) noteFilledBefore(remainingBefore) else setContext(remainingBefore)
            pushUndoWord(deleted)
            // Slow editors report the new position after the echo window; it must not look like a jump.
            if (lastTrackedCursor >= deleted.length) lastTrackedCursor -= deleted.length
            syncLastActionFromText(remainingBefore, showHud = false)
            val savedAlts = (lastAction as? LastAction.CommittedWord)?.let {
                engine.peekLastSlot()?.alts?.take(2)?.joinToString(" / ")
            }
            val depthNote = when {
                !savedAlts.isNullOrEmpty() -> "Up undo  |  Down $savedAlts"
                deletedWordStack.size > 1 -> "Up undo (${deletedWordStack.size})"
                else -> "Up undo"
            }
            keyboardView?.showGhostHud(hudText("Deleted", deleted.trim()), depthNote, null, 1500L)
            setAutoShiftFromText(remainingBefore)
        } else {
            refreshAutoShift()
        }
    }

    override fun onSwipeDownCycle() {
        val ic = currentInputConnection ?: return
        suppressDoubleSpaceOnce = false

        if (activeRawWord.isNotEmpty()) {
            commitCurrentWord(appendSpace = true, trailing = " ", nowMs = SystemClock.uptimeMillis())
        }
        markSpacing = null

        if (lastAction == LastAction.None) {
            syncLastActionFromLattice(ic, showHud = false)
        }

        when (val act = lastAction) {
            is LastAction.CommittedWord -> {
                val swapped = engine.cycleNext() ?: return
                val (oldW, newW) = swapped
                val ok = withInternalEdit { icBridge.replaceLastCommittedWord(ic, oldW, newW, act.trailing) }
                if (ok) {
                    haptics.tap()
                    act.currentWord = newW
                    knownAtCleanWordBoundary = act.trailing == " "
                    deletedWordStack.clear()
                    currentHudAction = HudAction.CycleCandidate
                    val up = if (act.retroNew != null) "undo ${act.retroOld} -> ${act.retroNew}" else "learn"
                    keyboardView?.showGhostHud(newW, "Down next  |  Up $up", null, 1500L)
                }
            }
            is LastAction.Punctuation -> {
                val nextIdx = (act.cycleIdx + 1) % PUNCT_CYCLE.size
                val nextPunct = PUNCT_CYCLE[nextIdx]
                val ok = withInternalEdit { icBridge.replaceTrailingPunctuation(ic, act.currentPunct, nextPunct) }
                if (ok) {
                    haptics.tap()
                    rereadContext()
                    val endsSentence = nextPunct in SENTENCE_ENDS
                    if (endsSentence && !icBridge.isRawField) engine.resetSentence()
                    act.currentPunct = nextPunct
                    if (act.ownSpace != null) act.ownSpace = icBridge.readPlace(ic)
                    act.cycleIdx = nextIdx
                    setAutoShiftKnown(endsSentence)
                    currentHudAction = HudAction.CycleCandidate
                    if (!icBridge.isPasswordField) keyboardView?.showGhostHud(nextPunct, "Down cycle", null, 1200L)
                }
            }
            else -> {}
        }
    }

    override fun onSwipeUpUndoOrLearn(topRowDigit: String?) {
        val ic = currentInputConnection ?: return
        suppressDoubleSpaceOnce = false
        val mark = currentMark()?.takeIf { it.use == MarkUse.IN_WORD && activeRawWord.isNotEmpty() }
        if (mark != null) {
            // The period did end a sentence.
            mark.isSettled = true
            val word = mark.shownAfterSpace(activeRawWord.toString())
            respace(ic, mark, MarkUse.PUNCTUATION, word)
            activeRawWord.setLength(0)
            activeRawWord.append(word)
            haptics.learnOrUndo()
            return
        }
        markSpacing = null

        // 1. Mid-word Swipe Up -> commit literal word and learn it!
        if (activeRawWord.isNotEmpty()) {
            val literal = activeRawWord.toString()
            activeRawWord.clear()
            if (literal.length >= 2) {
                if (icBridge.isIncognitoField) {
                    keyboardView?.showGhostHud(hudText("Committed", literal), "", null, 1400L)
                } else {
                    engine.learnWord(literal)
                    keyboardView?.showGhostHud(hudText("Learned", literal), "", null, 1600L)
                }
            }
            // Only now, as the engine knows which capitals of the word are automatic.
            engine.clearWord()
            withInternalEdit { icBridge.commitWord(ic, literal, appendSpace = true) }
            rereadContext()
            haptics.learnOrUndo()
            knownAtCleanWordBoundary = true
            setAutoShiftKnown(false)
            lastAction = LastAction.None
            return
        }

        // 2. Multi-word Undo Stack: restore up to 10 consecutive deleted words!
        if (deletedWordStack.isNotEmpty()) {
            val deleted = deletedWordStack.removeLast()
            val restored = deleted.text
            if (deleted.replaced != null) {
                bringBackDictation(ic, restored, deleted.replaced)
                return
            }
            withInternalEdit { ic.commitText(restored, 1) }
            knownAtCleanWordBoundary = restored.endsWith(' ')
            if (restored.any { it.isLetterOrDigit() } && !filledText.isActive && !icBridge.isRawField) {
                engine.onWordRestored(restored.trim())
                syncLastActionFromLattice(ic, showHud = false)
            }
            if (filledText.isActive) noteFilledBefore(restored) else rereadContext()
            haptics.learnOrUndo()
            val rem = if (deletedWordStack.isNotEmpty()) "${deletedWordStack.size} left" else ""
            keyboardView?.showGhostHud(hudText("Restored", restored.trim()), rem, null, 1400L)
            if (restored.isBlank()) refreshAutoShift() else setAutoShiftFromText(restored)
            return
        }

        // 3. Revert autocorrect / retroactive fix / double-space period & learn!
        when (val act = lastAction) {
            is LastAction.CommittedWord -> {
                if (act.retroNew != null) {
                    lastAction = undoChangeOfPrev(ic, act, act.trailing) ?: LastAction.None
                    return
                }

                // If the last word was NOT autocorrected AND user flicked straight up on Q..P, insert the digit!
                if (!act.wasAutocorrected && topRowDigit != null) {
                    onSymbolTap(topRowDigit)
                    return
                }

                val res = engine.revertAndLearn()
                if (res != null) {
                    val (oldW, learned) = res
                    if (oldW != learned) {
                        withInternalEdit { icBridge.replaceLastCommittedWord(ic, oldW, learned, act.trailing) }
                    }
                    haptics.learnOrUndo()
                    if (icBridge.isIncognitoField) {
                        keyboardView?.showGhostHud("Reverted -> \"$learned\"", "", null, 1400L)
                    } else {
                        keyboardView?.showGhostHud("Learned \"$learned\"", "saved to brain", null, 1700L)
                    }
                    lastAction = LastAction.None
                    currentHudAction = HudAction.None
                    contextEpoch++
                    if (act.wasAutocorrected) noteReverted()
                }
                return
            }
            is LastAction.Punctuation -> {
                val prior = act.priorCorrected
                if (prior?.retroNew != null) {
                    val trail = if (act.ownSpace != null) "${act.currentPunct} " else act.currentPunct
                    val left = undoChangeOfPrev(ic, prior, trail)
                    lastAction = act.copy(priorCorrected = left, ownSpace = act.ownSpace?.let { icBridge.readPlace(ic) })
                    return
                }
                // A flicked digit wins over an undo that would only change capitals.
                if (prior != null && (prior.wasAutocorrected || topRowDigit == null)) {
                    val res = engine.revertAndLearn()
                    if (res != null) {
                        val (oldW, learned) = res
                        val currentTrail = if (!icBridge.isRawField) "${act.currentPunct} " else act.currentPunct
                        withInternalEdit { icBridge.replaceLastCommittedWord(ic, oldW, learned, currentTrail) }
                        haptics.learnOrUndo()
                        if (icBridge.isIncognitoField) {
                            keyboardView?.showGhostHud("Reverted -> \"$learned\"", "", null, 1400L)
                        } else {
                            keyboardView?.showGhostHud("Learned \"$learned\"", "saved to brain", null, 1600L)
                        }
                        lastAction = LastAction.None
                        if (prior.wasAutocorrected) noteReverted()
                    }
                    return
                }
                if (act.isFromDoubleSpace && act.currentPunct == "." &&
                    withInternalEdit { icBridge.revertDoubleSpacePeriod(ic) }
                ) {
                    haptics.learnOrUndo()
                    suppressDoubleSpaceOnce = true
                    knownAtCleanWordBoundary = true
                    lastAction = LastAction.None
                    val before = icBridge.readContextBeforeCursor(ic, 96)
                    setContext(before)
                    syncLastActionFromText(before, showHud = false)
                    setAutoShiftKnown(false)
                    keyboardView?.showGhostHud("Reverted period", "", null, 1200L)
                    return
                }
            }
            is LastAction.JoinedWord -> {
                if (withInternalEdit { icBridge.replaceLastCommittedWord(ic, act.now, act.split) }) {
                    haptics.learnOrUndo()
                    rereadContext()
                    contextEpoch++
                }
                lastAction = LastAction.None
                return
            }
            is LastAction.Dictation -> if (topRowDigit == null && takeBackDictation(ic, act)) {
                haptics.learnOrUndo()
                return
            }
            else -> {}
        }

        // 4. Quick-Flick Number on Q..P when no undo/learn action was active!
        if (topRowDigit != null) {
            onSymbolTap(topRowDigit)
        }
    }

    /**
     * Swipe Up after the commit of [act] changed the word before it, which goes first. [trailing] is what stands
     * between [act] and the cursor. Returns what the next Swipe Up can still undo.
     */
    private fun undoChangeOfPrev(ic: InputConnection, act: LastAction.CommittedWord, trailing: String): LastAction.CommittedWord? {
        val old = act.retroOld ?: return null
        val new = act.retroNew ?: return null
        currentHudAction = HudAction.None
        if (!withInternalEdit { icBridge.changePrevWord(ic, new, old, act.currentWord, trailing) }) {
            keyboardView?.clearGhostHud()
            return null
        }
        engine.revertRetroactive(old, byUser = true)
        contextEpoch++
        haptics.learnOrUndo()
        val left = if (act.wasAutocorrected) act.copy(retroOld = null, retroNew = null) else null
        keyboardView?.showGhostHud("Reverted -> $old", if (left != null) "Up learn ${act.rawLiteral}" else "", null, 1400L)
        noteReverted()
        return left.takeIf { !icBridge.isRawField }
    }

    override fun onEnterTap() {
        val ic = currentInputConnection ?: return
        suppressDoubleSpaceOnce = false
        midWordRawEdit = false
        deletedWordStack.clear()
        contextEpoch++
        if (activeRawWord.isNotEmpty()) {
            commitCurrentWord(appendSpace = false, trailing = "", nowMs = SystemClock.uptimeMillis())
        }
        if (icBridge.isLearnedProse && icBridge.readContextBeforeCursor(ic, 8).trimEnd(' ').endsWith(';')) stopCorrectingCode(ic)
        withInternalEdit { icBridge.performEnterOrAction(ic) }
        engine.resetSentence()
        lastAction = LastAction.None
        currentHudAction = HudAction.None
        knownAtCleanWordBoundary = false
        contextEpoch++
        // The editor may not have processed the key event yet, so don't read the text back.
        setAutoShift(icBridge.capFlags != 0)
    }

    override fun onShiftTap() {
        val kv = keyboardView ?: return
        val next = when (kv.shiftMode) {
            ShiftMode.LOWER -> ShiftMode.ONE_SHOT
            ShiftMode.ONE_SHOT, ShiftMode.CAPS_LOCK -> ShiftMode.LOWER
        }
        shiftIsAuto = false
        kv.setShift(next)
    }

    override fun onShiftDoubleTap() {
        haptics.learnOrUndo()
        keyboardView?.setShift(ShiftMode.CAPS_LOCK)
    }

    override fun onCursorScrub(deltaChars: Int) {
        haptics.cursorTick()
        if (activeRawWord.isNotEmpty()) {
            withInternalEdit { currentInputConnection?.finishComposingText() }
            activeRawWord.clear()
            engine.clearWord()
        }
        midWordRawEdit = false
        isInFrontOfWord = false
        deletedWordStack.clear()
        suppressDoubleSpaceOnce = true
        knownAtCleanWordBoundary = false
        engine.discardPendingObs()
        withInternalEdit { icBridge.moveCursorBy(currentInputConnection, deltaChars) }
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
        deletedWordStack.clear()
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
                deletedWordStack.clear()
                currentHudAction = HudAction.None
                contextEpoch++
                keyboardView?.clearGhostHud()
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
                deletedWordStack.clear()
                currentHudAction = HudAction.None
                contextEpoch++
                keyboardView?.clearGhostHud()
                offerNextWord()
                setAutoShiftKnown(false)
            }
            HudAction.CycleCandidate -> onSwipeDownCycle()
            HudAction.Undo -> onSwipeUpUndoOrLearn(null)
            HudAction.None -> {}
        }
    }

    // ---- Dictation ----

    /** Not in password fields, and not after a row of crashes. */
    private val mayDictate get() = !icBridge.isPasswordField && !CrashGuard.basic

    override fun onVoiceKey() {
        val ic = currentInputConnection ?: return
        val kv = keyboardView ?: return
        if (!mayDictate || dictation != null) return
        haptics.learnOrUndo()
        val create = SpeechEngine.provider(applicationContext)
        if (create == null) {
            SettingsActivity.showVoice(this)
            return
        }
        if (!MicPermissionActivity.isAllowed(this)) {
            if (!MicPermissionActivity.ask(this)) kv.showGhostHud(MicPermissionActivity.ALLOW, "", null, 2400L, always = true)
            return
        }
        val userShift = if (shiftIsAuto || activeRawWord.isNotEmpty()) null else kv.shiftMode
        endWordAsTyped()
        currentHudAction = HudAction.None
        kv.clearGhostHud()
        dictation = DictatedText(
            icBridge,
            ic,
            startsSentence = { before -> userShift?.let { it != ShiftMode.LOWER } ?: icBridge.shouldAutoCapitalizeFromText(before) },
            isLowerWord = engine::isUsuallyLowerCase,
        )
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
        // Not announced: the microphone would hear it. The buzz says it.
        kv.openVoice()
        voice.start(create)
        CrashGuard.onKeyboardUsed(applicationContext)
    }

    override fun onVoiceDone() = voice.finish()

    override fun onVoiceCancel() {
        voice.stop()
        val dictated = closeDictation(isKept = false) ?: return
        val ic = currentInputConnection ?: return
        val text = dictated.shown
        if (withInternalEdit { dictated.remove(ic) } && text.isNotEmpty()) offerDictationBack(ic, text, "")
        onDictationEnded(ic, LastAction.None)
    }

    /** Where the keys were, the text can be read in every field: also in those that get it only when it is final. */
    private fun show(spoken: String) {
        this.spoken = dictation?.written(spoken)?.trim() ?: return
        keyboardView?.voicePanel?.text = this.spoken
    }

    private inner class VoiceEvents : VoiceInput.Listener {
        override fun onVoiceState(state: VoiceInput.State) {
            keyboardView?.voicePanel?.isFinishing = state == VoiceInput.State.FINISHING
        }

        override fun onVoiceLevel(level: Float) {
            keyboardView?.voicePanel?.level = level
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
            }.let { keyboardView?.showGhostHud(it, "", null, 2400L, always = true) }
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
        val last = if (isDone && text.isNotEmpty()) LastAction.Dictation(dictated.shown, dictated.replaced) else LastAction.None
        onDictationEnded(ic, last)
    }

    /** Something else has happened to the field. What is written stays, and what is still to come has no place to go. */
    private fun dropDictation() {
        if (dictation == null) return
        voice.stop()
        closeDictation()
        keyboardView?.voicePanel?.leaveNow()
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
        keyboardView?.closeVoice(isKept)
        return dictated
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
        deletedWordStack.clear()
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

    /**
     * Swipe Up right after a dictation. Backspace is for its last letters. Returns false if the text is not there any more
     * as it was.
     */
    private fun takeBackDictation(ic: InputConnection, dictated: LastAction.Dictation): Boolean {
        if (!withInternalEdit { icBridge.replaceBeforeCursor(ic, dictated.text, dictated.replaced, "") }) return false
        offerDictationBack(ic, dictated.text, dictated.replaced)
        onDictationEnded(ic, LastAction.None)
        return true
    }

    private fun offerDictationBack(ic: InputConnection, text: String, replaced: String) {
        pushUndo(Deleted(text, replaced, icBridge.readPlace(ic)))
        keyboardView?.showGhostHud("Deleted", "Up undo", null, 1500L, always = true)
    }

    /** Swipe Up after that. */
    private fun bringBackDictation(ic: InputConnection, text: String, replaced: String) {
        val isReplaced = withInternalEdit {
            (replaced.isNotEmpty() && icBridge.replaceBeforeCursor(ic, replaced, text, "")).also { if (!it) ic.commitText(text, 1) }
        }
        knownAtCleanWordBoundary = false
        haptics.learnOrUndo()
        keyboardView?.showGhostHud(hudText("Restored", text.trim()), "", null, 1400L)
        onDictationEnded(ic, LastAction.Dictation(text, if (isReplaced) replaced else ""))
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
        val kv = keyboardView ?: return
        if (kv.shiftMode == ShiftMode.CAPS_LOCK) return
        shiftIsAuto = true
        kv.setShift(if (autoCap) ShiftMode.ONE_SHOT else ShiftMode.LOWER)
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
        if (keyboardView?.shiftMode == ShiftMode.CAPS_LOCK) return
        if (lastAction is LastAction.Dictation) return setAutoShiftFromText(icBridge.readContextBeforeCursor(currentInputConnection, 96))
        setAutoShift(icBridge.shouldAutoCapitalize(currentInputConnection))
    }

    /** A one-shot shift ends with the letter it was used for, except in all-caps fields. */
    private fun consumeOneShotShift(kv: KeyboardCanvasView) {
        if (kv.shiftMode == ShiftMode.ONE_SHOT && !icBridge.capsEveryLetter) kv.setShift(ShiftMode.LOWER)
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
        if (epoch != contextEpoch || activeRawWord.isNotEmpty() || keyboardView?.mode != KeyboardMode.QWERTY ||
            currentHudAction != HudAction.None
        ) return
        currentHudAction = HudAction.InsertNextWord(word)
        keyboardView?.showGhostHud("-> $word", "tap", null, 2400L)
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
