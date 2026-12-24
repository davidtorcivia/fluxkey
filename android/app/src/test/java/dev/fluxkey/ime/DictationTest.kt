package dev.fluxkey.ime

import android.Manifest
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch

/** Dictates into the real service. Like [FluxKeyImeServiceTest] it needs `libfluxkey` for the host. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
open class DictationTest {
    /** The kind of [FakeEditor] to dictate into. */
    protected open val queued get() = false
    private val app: Application = RuntimeEnvironment.getApplication()
    private lateinit var controller: ServiceController<FluxKeyImeService>
    private lateinit var ime: FluxKeyImeService
    private lateinit var kv: KeyboardCanvasView
    private lateinit var ed: FakeEditor
    private var mic = FakeMicrophone()
    private val speech = FakeSpeechEngine()
    private val blocked = CountDownLatch(1)
    private var destroyed = false

    @Before fun setUp() {
        needEngine()
        BrainStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        SpeechEngine.provider = { { speech } }
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        controller = Robolectric.buildService(FluxKeyImeService::class.java).create()
        ime = controller.get()
        ime.microphone = { mic }
        createView()
        val executor = FluxKeyImeService::class.java.getDeclaredField("ioExecutor").apply { isAccessible = true }.get(ime)
        (executor as java.util.concurrent.ExecutorService).submit {}.get()
        shadowOf(Looper.getMainLooper()).idle()
        if (engine.stats().lexiconWords < 1000) {
            val assets = File(System.getProperty("fluxkey.assets") ?: "src/main/assets")
            assertTrue(engine.loadLexicon(File(assets, "lexicon.flx").readBytes()) > 0)
            assertTrue(engine.loadNgram(File(assets, "ngram.fln").readBytes()))
        }
    }

    @After fun tearDown() {
        blocked.countDown()
        if (::controller.isInitialized && !destroyed) controller.destroy()
        mic.isOn = false
        SpeechEngine.provider = VoiceModel::engine
    }

    private val engine: NativeEngine
        get() = FluxKeyImeService::class.java.getDeclaredField("engine").apply { isAccessible = true }.get(ime) as NativeEngine

    private fun createView() {
        kv = ime.onCreateInputView() as KeyboardCanvasView
        kv.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.AT_MOST),
        )
        kv.layout(0, 0, kv.measuredWidth, kv.measuredHeight)
    }

    private fun open(text: String = "", type: Int = TEXT or CAP_SENTENCES, pkg: String = "com.example.app", id: Int = 1) {
        ed = FakeEditor(app, text, queued)
        start(field(type, pkg).apply { fieldId = id }, restarting = false)
        ime.onStartInputView(ime.currentInputEditorInfo, false)
        later(1000)
    }

    private fun start(info: EditorInfo, restarting: Boolean) {
        info.initialSelStart = ed.selStart
        info.initialSelEnd = ed.selEnd
        val input = ime.onCreateInputMethodInterface()
        if (restarting) input.restartInput(ed.ic, info) else input.startInput(ed.ic, info)
    }

    private fun later(ms: Long) = ShadowSystemClock.advanceBy(Duration.ofMillis(ms))

    private fun letter(c: Char) {
        later(120)
        ime.onLetterTap(0.5f, 0.5f, SystemClock.uptimeMillis(), 60f, 50f, 0f, c)
        later(5)
    }

    /** Tells the keyboard where the cursor is [delay] ms after [edit]. */
    private fun report(delay: Long, edit: () -> Unit = {}) {
        val (s, e) = ed.selStart to ed.selEnd
        edit()
        later(delay)
        ime.onUpdateSelection(s, e, ed.selStart, ed.selEnd, ed.composingStart, ed.composingEnd)
    }

    private fun hud(): String = listOf("primary", "alt").joinToString(" | ") { name ->
        GhostHud::class.java.getDeclaredField(name).apply { isAccessible = true }.get(kv.hud) as String
    }

    /** Holds the emoji key and speaks until [live] is there. */
    private fun say(live: String) {
        // What the last dictation still does must not count for this one: its thread turns its microphone off.
        await("the last dictation") { speech.samples == 0 }
        mic = FakeMicrophone()
        ime.onVoiceKey()
        goOn(live)
    }

    private fun goOn(live: String) {
        speech.live = live
        mic.speak(200)
        await("the sound") { !isListening || mic.isWaiting && speech.samples > 0 }
        // One more piece, so that there was a push after the change.
        val before = speech.samples
        mic.speak(200)
        await("the engine") { speech.samples >= before + 3200 || !isListening }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun done(final: String) {
        speech.final = final
        ime.onVoiceDone()
        mic.silence(300)
        await("the end") { !isListening }
    }

    /** From hold to final text. */
    private fun dictate(final: String, live: String = final.lowercase()) {
        say(live)
        done(final)
    }

    /** It is let go of with the next bit of sound. */
    private fun isMicrophoneOff() {
        mic.silence(100)
        await("the microphone") { !mic.isOn }
    }

    /** The app changes the text by itself, which ends the composing text, and says so at once. */
    private fun change(old: String, new: String) {
        val (s, e) = ed.selStart to ed.selEnd
        val at = ed.buffer.indexOf(old)
        ed.buffer.replace(at, at + old.length, new)
        BaseInputConnection.removeComposingSpans(ed.buffer)
        later(20)
        ime.onUpdateSelection(s, e, ed.selStart, ed.selEnd, -1, -1)
    }

    private fun restart() {
        start(field(TEXT or CAP_SENTENCES).apply { fieldId = 1 }, restarting = true)
        ime.onStartInputView(ime.currentInputEditorInfo, true)
    }

    private val isListening get() = kv.voicePanel.isOpen

    // --- What the field gets

    @Test fun `the words can be read where the keys were`() {
        open("well |")
        say("Hello there")
        assertEquals("as they are in the field", "hello there", kv.voicePanel.text)
        createView()
        assertEquals("the phone is turned", "hello there", kv.voicePanel.text)
        done("Hello there, London.")
        assertEquals("hello there, London.", kv.voicePanel.text)

        // The field gets nothing before the end.
        open("$ ", type = InputType.TYPE_NULL, pkg = "com.termux")
        mic = FakeMicrophone()
        say("Git status")
        assertEquals("$ |", ed.toString())
        assertTrue(kv.voicePanel.text.equals("git status", ignoreCase = true))
        ime.onVoiceCancel()
    }

    @Test fun `live text is composing and then it is final`() {
        open("well |")
        say("hello")
        assertEquals("well hello|", ed.toString())
        assertEquals(5 to 10, ed.composingStart to ed.composingEnd)
        goOn("hello there")
        assertEquals("well hello there|", ed.toString())
        done("Hello there, London.")
        assertEquals("well hello there, London.|", ed.toString())
        assertEquals(-1, ed.composingStart)
        assertFalse(kv.keepScreenOn)
    }

    @Test fun `spaces and capitals`() {
        for ((field, said, result) in listOf(
            Triple("", "Hello there.", "Hello there.|"),
            Triple("", "hello there.", "Hello there.|"),
            Triple("I think", "We're late.", "I think we're late.|"),
            Triple("Yes.", "We're late.", "Yes. We're late.|"),
            Triple("Yes. ", "we're late.", "Yes. We're late.|"),
            Triple("one\n", "Two.", "one\nTwo.|"),
            Triple("ask ", "Mike about it.", "ask Mike about it.|"),
            Triple("so ", "I'm here.", "so I'm here.|"),
            Triple("so ", "I am here.", "so I am here.|"),
            Triple("in ", "Tadhg's car", "in Tadhg's car|"),
            Triple("the ", "USB port", "the USB port|"),
            Triple("he said (", "Not me.", "he said (not me.|"),
            Triple("he said \"", "Not me.", "he said \"not me.|"),
            Triple("a \"word\"", "Is here.", "a \"word\" is here.|"),
            Triple("we saw| the end", "A dog.", "we saw a dog| the end"),
            Triple("we saw |the end", "A dog.", "we saw a dog |the end"),
            Triple("Really|!", "He did.", "Really he did|!"),
            Triple("first\n|\nlast", "Middle.", "first\nMiddle.|\nlast"),
            Triple("so", "It goes...", "so it goes|"),
        )) {
            open(field)
            dictate(said)
            assertEquals("$field + $said", result, ed.toString())
        }
        open("", type = TEXT)
        dictate("Plain words.")
        assertEquals("Plain words.|", ed.toString())
        open("dr|", type = TEXT or CAP_WORDS)
        dictate("John o'neill smith")
        assertEquals("dr John O'neill Smith|", ed.toString())
        open("", type = TEXT or CAP_CHARACTERS)
        dictate("ab one")
        assertEquals("AB ONE|", ed.toString())
    }

    @Test fun `the user's own shift comes first`() {
        open("the ")
        ime.onShiftTap()
        dictate("office is closed.")
        assertEquals("the Office is closed.|", ed.toString())
    }

    @Test fun `the word being typed stays as it is`() {
        open("")
        "teh".forEach(::letter)
        val typed = ed.toString().removeSuffix("|")
        dictate("Hello.")
        assertEquals("$typed hello.|", ed.toString())
        assertEquals(emptyList<String>(), engine.brainInspector().learned.map { it.word })
    }

    @Test fun `typing goes on behind it`() {
        open("")
        dictate("Is it you?")
        assertEquals(ShiftMode.ONE_SHOT, kv.shiftMode)
        letter('i')
        assertEquals("Is it you? ", ed.toString().take(11))
        assertEquals(13, ed.toString().length)

        open("")
        dictate("Is it you")
        assertEquals(ShiftMode.LOWER, kv.shiftMode)
        ime.onSymbolTap(".")
        assertEquals("Is it you.", ed.toString().take(10))
    }

    @Test fun `what else begins a word behind it`() {
        for ((said, sign, result) in listOf(
            Triple("Call me at", "5", "Call me at 5|"),
            Triple("It ends at 5", "0", "It ends at 50|"),
            Triple("See you", "(", "See you (|"),
            Triple("He said", "\"", "He said \"|"),
            Triple("It costs", "$", "It costs $|"),
            Triple("Ask Tom", "'", "Ask Tom'|"),
            Triple("Well", "-", "Well-|"),
        )) {
            open("")
            dictate(said)
            ime.onSymbolTap(sign)
            assertEquals(result, ed.toString())
        }
        open("he said \"")
        dictate("Not me")
        ime.onSymbolTap("\"")
        assertEquals("he said \"not me\"|", ed.toString())

        open("")
        dictate("See you.")
        kv.setMode(KeyboardMode.EMOJI)
        ime.onEmojiSelected("X")
        ime.onEmojiSelected("X")
        assertEquals("See you. XX|", ed.toString())

        // Nothing was picked.
        open("")
        dictate("See you.")
        kv.setMode(KeyboardMode.EMOJI)
        kv.setMode(KeyboardMode.QWERTY)
        assertEquals(ShiftMode.ONE_SHOT, kv.shiftMode)
        letter('i')
        assertEquals("See you. ", ed.toString().take(9))
    }

    @Test fun `typing goes on although the app starts the input anew`() {
        open("")
        dictate("Is it you?")
        restart()
        assertEquals(ShiftMode.ONE_SHOT, kv.shiftMode)
        letter('i')
        assertEquals("Is it you? ", ed.toString().take(11))

        // With another text it is over.
        open("")
        dictate("Is it you")
        ed.set("Is it your|")
        restart()
        letter('s')
        assertEquals("Is it your", ed.toString().take(10))
        assertEquals(12, ed.toString().length)
    }

    @Test fun `nothing of it is learned`() {
        open("")
        repeat(4) { dictate("Ask Zorblax Quendit.") }
        ime.onFinishInputView(true)
        assertEquals(emptyList<String>(), engine.brainInspector().learned.map { it.word })
    }

    @Test fun `a selection stays until the final text`() {
        open("a |red| car")
        say("blue")
        assertEquals("a |red| car", ed.toString())
        ime.onVoiceCancel()
        assertEquals("a |red| car", ed.toString())
        dictate("Blue.")
        assertEquals("a blue| car", ed.toString())
        ime.onSwipeUpUndoOrLearn(null)
        assertEquals("a red| car", ed.toString())
    }

    @Test fun `another selection is not overwritten`() {
        open("a |red| car")
        say("blue")
        report(300) { ed.set("a |red car|") }
        assertFalse(isListening)
        assertEquals("a |red car|", ed.toString())
        // Without a report from the app.
        open("a |red| car")
        say("blue")
        ed.set("a |red car|")
        done("Blue.")
        assertEquals("a |red car|", ed.toString())
    }

    @Test fun `a terminal gets only the final text and no line break`() {
        open("$ ", type = InputType.TYPE_NULL, pkg = "com.termux")
        say("list\nfiles")
        assertEquals("$ |", ed.toString())
        done("ls\n-l\n")
        assertEquals("$ ls -l|", ed.toString().replace("Ls", "ls"))
    }

    // --- Taking it back

    @Test fun `cancel leaves the field as it was`() {
        open("one| two")
        say("hello there")
        assertEquals("one hello there| two", ed.toString())
        ime.onVoiceCancel()
        assertEquals("one| two", ed.toString())
        assertFalse(isListening)
        assertEquals("Deleted | Up undo", hud())
        ime.onSwipeUpUndoOrLearn(null)
        assertEquals("one hello there| two", ed.toString())
        assertEquals(emptyList<String>(), engine.brainInspector().learned.map { it.word })
    }

    @Test fun `swipe up takes the whole dictation and brings it back`() {
        open("one two")
        dictate("Three four five.")
        report(300)
        ime.onSwipeUpUndoOrLearn("5")
        assertEquals("the digit comes first", "one two three four five.", ed.toString().take(24))
        open("one two")
        dictate("Three four five.")
        report(300)
        ime.onSwipeUpUndoOrLearn(null)
        assertEquals("one two|", ed.toString())
        assertEquals("Deleted | Up undo", hud())
        ime.onSwipeUpUndoOrLearn(null)
        assertEquals("one two three four five.|", ed.toString())
        assertEquals(emptyList<String>(), engine.brainInspector().learned.map { it.word })
    }

    @Test fun `backspace mends the end and nothing else is lost`() {
        open("Dear Anna.")
        dictate("The trip was so grand.")
        repeat(3) {
            later(150)
            ime.onBackspaceTap(false)
        }
        assertEquals("Dear Anna. The trip was so gra|", ed.toString())
        "ss".forEach(::letter)
        assertTrue("the word goes on: $ed", Regex("Dear Anna\\. The trip was so gra\\p{L}{2}\\|").matches(ed.toString()))
    }

    @Test fun `it comes back in an app that reports late or starts the input anew`() {
        for (answer in listOf<(() -> Unit) -> Unit>(
            { report(20, it) },
            { report(400, it) },
            { it(); restart() },
        )) {
            open("one two")
            dictate("Three four five six seven.")
            report(20)
            answer { ime.onSwipeUpUndoOrLearn(null) }
            assertEquals("one two|", ed.toString())
            ime.onSwipeUpUndoOrLearn(null)
            assertEquals("one two three four five six seven.|", ed.toString())
            // As if it had not been away.
            ime.onSwipeUpUndoOrLearn(null)
            assertEquals("one two|", ed.toString())
            ime.onSwipeUpUndoOrLearn(null)
            letter('i')
            assertEquals("one two three four five six seven. ", ed.toString().take(35))

            open("one two")
            say("three four five")
            answer { ime.onVoiceCancel() }
            ime.onSwipeUpUndoOrLearn(null)
            assertEquals("one two three four five|", ed.toString())
        }
        // The report of the live text comes after Cancel.
        open("one two")
        say("three four five")
        ime.onVoiceCancel()
        later(200)
        ime.onUpdateSelection(7, 7, 23, 23, 7, 23)
        later(100)
        ime.onUpdateSelection(23, 23, 7, 7, -1, -1)
        ime.onSwipeUpUndoOrLearn(null)
        assertEquals("one two three four five|", ed.toString())
    }

    @Test fun `it does not come back in another place`() {
        open("one two")
        dictate("Three.")
        ime.onSwipeUpUndoOrLearn(null)
        report(400) { ed.ic.setSelection(3, 3) }
        ime.onSwipeUpUndoOrLearn(null)
        assertEquals("one| two", ed.toString())
    }

    @Test fun `it comes back in the place of the selection`() {
        open("I like |cats| a lot")
        dictate("Dogs.")
        assertEquals("I like dogs| a lot", ed.toString())
        repeat(2) {
            ime.onSwipeUpUndoOrLearn(null)
            assertEquals("I like cats| a lot", ed.toString())
            ime.onSwipeUpUndoOrLearn(null)
            assertEquals("I like dogs| a lot", ed.toString())
        }
    }

    @Test fun `a late report of a long text does not end that`() {
        open("one two")
        val text = "this is a long sentence that goes on and on, past what one key could ever have written."
        report(400) { dictate(text) }
        ime.onSwipeUpUndoOrLearn(null)
        assertEquals("one two|", ed.toString())
    }

    @Test fun `letters typed since stay when it goes and comes`() {
        open("one two ")
        dictate("Three four.")
        val said = ed.toString().removeSuffix("|")
        letter('i')
        val both = ed.toString()
        assertTrue(both, both.startsWith(said) && both.length > said.length + 1)
        ime.onSwipeUpUndoOrLearn(null)
        assertEquals("one two " + both.removePrefix(said).trimStart(), ed.toString())
        ime.onSwipeDownCycle()
        assertEquals(both, ed.toString())
    }

    @Test fun `what was thrown away comes back as words of its own`() {
        for ((text, letters, want) in listOf(
            Triple("", "so", "Hello there Gg|"), Triple("", "so ", "Hello there Gg |"), Triple("I say ", "so ", "I say hello there gg |"),
        )) {
            open(text)
            say("Hello there")
            ime.onVoiceCancel()
            for (c in letters) if (c == ' ') ime.onSpaceTap(SystemClock.uptimeMillis()) else letter(c)
            val without = ed.toString()
            ime.onSwipeUpUndoOrLearn(null)
            assertEquals(want, ed.toString())
            ime.onSwipeDownCycle()
            assertEquals(without, ed.toString())
        }
    }

    @Test fun `what was thrown away does not come back once the text is sent`() {
        for (sent in listOf({ report(500) { ed.set("|") } }, { ed.set("|"); restart() })) {
            open("")
            say("Hello there")
            report(500) { ime.onVoiceCancel() }
            letter('s')
            ime.onSpaceTap(SystemClock.uptimeMillis())
            later(1000)
            sent()
            ime.onSwipeUpUndoOrLearn(null)
            assertEquals("|", ed.toString())
        }
        // Nothing was sent here.
        for (again in listOf({}, { restart() })) {
            open("")
            say("Hello there")
            report(500) { ime.onVoiceCancel() }
            again()
            ime.onSwipeUpUndoOrLearn(null)
            assertEquals("Hello there|", ed.toString())
        }
    }

    @Test fun `later it is ordinary text`() {
        open("")
        dictate("Three four.")
        ime.onSpaceTap(SystemClock.uptimeMillis())
        ime.onBackspaceTap(false)
        assertEquals("Three four.|", ed.toString())
        ime.onBackspaceTap(false)
        assertEquals("Three four|", ed.toString())
        ime.onSwipeUpUndoOrLearn(null)
        assertEquals("Three four|", ed.toString())

        // The app has changed it meanwhile.
        open("")
        dictate("Three four.")
        ed.set("Three four!|")
        ime.onSwipeUpUndoOrLearn(null)
        assertEquals("Three four!|", ed.toString())
    }

    // --- When something else happens

    @Test fun `the user moves the cursor`() {
        open("one two")
        say("three")
        report(400) { ed.ic.setSelection(3, 3) }
        assertFalse(isListening)
        assertEquals("one| two three", ed.toString())
        isMicrophoneOff()
    }

    @Test fun `the message is sent while it listens`() {
        open("")
        say("hello")
        report(5) { ed.set("|") }
        goOn("hello there")
        assertEquals("|", ed.toString())
        assertFalse(isListening)
    }

    @Test fun `the app ends the composing text or changes it`() {
        for ((old, new) in listOf("hello" to "hello", "hello" to "HELLO")) {
            open("so ")
            say("hello there")
            change(old, new)
            goOn("hello there my friend")
            assertEquals("so hello there my friend|", ed.toString())
            assertTrue(isListening)
            change("my", "My")
            done("Hello there, my friend.")
            assertEquals("so hello there, my friend.|", ed.toString())
        }
        // Something else than capitals and signs is not written over.
        open("so ")
        say("hello there")
        change(" hello", " well, hello")
        goOn("hello there my friend")
        assertFalse(isListening)
        assertTrue(ed.toString(), ed.toString().endsWith("well, hello there|"))
    }

    @Test fun `a tap on Done that comes too late does not send`() {
        open("")
        say("meet me at")
        kv.voicePanel.place()
        val x = kv.voicePanel.doneRect.left + kv.voicePanel.doneRect.width() * 0.8f
        val y = kv.voicePanel.doneRect.centerY()
        fun tap() {
            val t = SystemClock.uptimeMillis()
            kv.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0))
            later(60)
            kv.dispatchTouchEvent(MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, x, y, 0))
        }
        speech.final = "Meet me at"
        mic.silence(9000)
        await("the end") { !isListening }
        later(80)
        tap()
        assertEquals(emptyList<Int>(), ed.keys)
        later(500)
        tap()
        assertEquals(listOf(KeyEvent.KEYCODE_ENTER), ed.keys)
    }

    @Test fun `another field gets nothing`() {
        open("")
        say("hello")
        val old = ed
        open("other", id = 2)
        assertFalse(isListening)
        isMicrophoneOff()
        assertEquals("Hello|", old.toString())
        assertEquals("other|", ed.toString())
    }

    @Test fun `an app that starts the input anew each time`() {
        open("so ")
        say("hello")
        start(field(TEXT or CAP_SENTENCES).apply { fieldId = 1 }, restarting = true)
        assertTrue(isListening)
        goOn("hello there")
        assertEquals("so hello there|", ed.toString())
        start(field(TEXT or CAP_SENTENCES).apply { fieldId = 1 }, restarting = true)
        done("Hello there.")
        assertEquals("so hello there.|", ed.toString())
        assertEquals(-1, ed.composingStart)
    }

    @Test fun `a field that turns into a password field`() {
        open("")
        say("hello")
        start(field(TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply { fieldId = 1 }, restarting = true)
        assertFalse(isListening)
        assertFalse(kv.canDictate)
    }

    @Test fun `the keyboard is hidden`() {
        open("")
        say("hello there")
        ime.onFinishInputView(false)
        assertEquals("Hello there|", ed.toString())
        assertEquals(-1, ed.composingStart)
        assertFalse(isListening)
        isMicrophoneOff()
    }

    /** Says something that has no live text yet, and presses Done. */
    private fun finishSlowly() {
        open("")
        say("")
        speech.final = "Yes."
        speech.onFinish = { blocked.await() }
        ime.onVoiceDone()
        mic.silence(300)
        await("the last call") { speech.calls.last() == "finish" }
    }

    @Test fun `back closes the glass and keeps the words`() {
        open("so ", type = TEXT)
        say("hello there")
        val there = ed.toString()
        assertEquals("so hello there|", there)
        // From the system, and from a key of the phone.
        for ((device, scan) in listOf(-1 to 0, 1 to 158)) for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val event = KeyEvent(0, SystemClock.uptimeMillis(), action, KeyEvent.KEYCODE_BACK, 0, 0, device, scan, KeyEvent.FLAG_FROM_SYSTEM)
            assertFalse("the system closes the keyboard", ime.keys.onKey(event))
        }
        assertEquals(there, ed.toString())
        ime.onFinishInputView(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("so hello there", ed.toString().replace("|", "").trimEnd())
        isMicrophoneOff()
    }

    @Test fun `the keyboard is hidden right after Done`() {
        finishSlowly()
        ime.onFinishInputView(false)
        blocked.countDown()
        await("the end") { !isListening }
        assertEquals("Yes.|", ed.toString())
        isMicrophoneOff()
    }

    @Test fun `the live text is not written twice if the keyboard is hidden right after Done`() {
        for (isReported in listOf(false, true)) for (isShownAgain in listOf(false, true)) {
            open("so ")
            say("hello")
            val gate = CountDownLatch(1)
            speech.final = "Hello."
            speech.onFinish = { gate.await() }
            ime.onVoiceDone()
            mic.silence(300)
            await("the last call") { speech.calls.last() == "finish" }
            // The app may take its time to say that the text is not composing any more.
            if (isReported) report(5) { ime.onFinishInputView(false) } else ime.onFinishInputView(false)
            if (isShownAgain) ime.onStartInputView(ime.currentInputEditorInfo, true)
            gate.countDown()
            await("the end") { !isListening }
            assertEquals("so hello.|", ed.toString())
        }
    }

    @Test fun `the field is left right after Done`() {
        finishSlowly()
        val old = ed
        ime.onFinishInputView(false)
        open("other", id = 2)
        assertFalse(isListening)
        blocked.countDown()
        later(100)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("|", old.toString())
        assertEquals("other|", ed.toString())
    }

    @Test fun `the screen goes off`() {
        open("")
        say("hello there")
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        await("the end") { !isListening }
        isMicrophoneOff()
        assertEquals("Hello there|", ed.toString())
    }

    @Test fun `the service is destroyed`() {
        open("")
        say("hello")
        controller.destroy()
        destroyed = true
        isMicrophoneOff()
        await("the engine") { speech.calls.last() == "close" }
        assertEquals("Hello|", ed.toString())
    }

    @Test fun `the phone is turned`() {
        open("")
        say("hello")
        createView()
        assertTrue(isListening)
        done("Hello.")
        assertEquals("Hello.|", ed.toString())
    }

    @Test fun `memory gets low`() {
        open("")
        dictate("Hello.")
        ime.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        await("the close") { speech.calls.last() == "close" }
    }

    @Test fun `messages`() {
        open("")
        ime.onVoiceKey()
        mic.zeros(1700)
        await("the end") { !isListening }
        assertEquals("The microphone is in use | ", hud())
        mic = FakeMicrophone()
        ime.onVoiceKey()
        mic.speak(200)
        done("")
        assertEquals("Didn't catch that | ", hud())
        assertEquals("|", ed.toString())
        dictate("Hello.")
        assertEquals("nothing to say", " | ", hud())
    }

    @Test fun `messages without the strip lie over the keys, which still work`() {
        FluxPrefs(app).showGhostHud = false
        createView()
        open("")
        ime.onVoiceKey()
        mic.zeros(1700)
        await("the end") { !isListening }
        assertEquals("The microphone is in use | ", hud())
        assertTrue(kv.hud.isVisible)
        draw()
        later(600)
        tap(kv.hud.rect.centerX(), kv.hud.rect.bottom - 1)
        assertEquals("a letter", 2, ed.toString().length)
        mic = FakeMicrophone()
        say("hello")
        ime.onVoiceCancel()
        assertEquals("Deleted | Up undo", hud())
    }

    @Test fun `an engine that fails says so`() {
        open("")
        speech.onOpen = { error("damaged") }
        ime.onVoiceKey()
        mic.speak(500)
        await("the end") { !isListening }
        assertEquals("Voice typing stopped working | ", hud())
        speech.onOpen = {}
        mic = FakeMicrophone()
        say("hello")
        speech.onPush = { error("fault") }
        mic.speak(200)
        await("the end") { !isListening }
        assertEquals("Hello|", ed.toString())
        assertEquals("Voice typing stopped working | ", hud())
    }

    @Test fun `it says that three minutes are the most`() {
        open("")
        speech.final = "Hello."
        say("hello")
        // With new words all the time and moments of quiet between them, or it would end earlier.
        for (i in 1..40) {
            if (!isListening) break
            repeat(5) {
                mic.speak(700)
                mic.silence(300)
            }
            // Or the new words could come at the start of that sound, too long before the next ones.
            await("the sound") { !isListening || mic.isWaiting }
            goOn("hello $i")
            await("the new words") { !isListening || kv.voicePanel.text.equals("hello $i", ignoreCase = true) }
        }
        await("the end", 60) { !isListening }
        assertEquals("Hello.|", ed.toString())
        assertEquals("Stopped after 3 minutes | ", hud())
    }

    // --- Its buttons and the keys below them

    private fun draw() = kv.draw(Canvas(Bitmap.createBitmap(kv.width, kv.height, Bitmap.Config.ARGB_8888)))

    private fun tap(x: Float, y: Float) {
        val at = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            MotionEvent.obtain(at, SystemClock.uptimeMillis(), action, x, y, 0).let {
                kv.dispatchTouchEvent(it)
                it.recycle()
            }
            later(40)
        }
    }

    @Test fun `a tap on Done that comes too late does not send the message`() {
        for (share in listOf(0.3f, 0.8f)) for (itself in listOf(true, false)) {
            open("")
            mic = FakeMicrophone()
            say("see you")
            draw()
            val done = kv.voicePanel.doneRect
            val x = done.left + share * done.width()
            speech.final = "See you."
            if (itself) mic.silence(3200) else {
                tap(x, done.centerY())
                mic.silence(300)
            }
            await("the end") { !isListening }
            later(200)
            tap(x, done.centerY())
            assertEquals("See you.|", ed.toString())
            assertEquals(emptyList<Int>(), ed.keys)
            later(400)
            tap(x, done.centerY())
            assertTrue("then the keys are back", ed.keys.isNotEmpty() || ed.toString() != "See you.|")
        }
    }

    private fun frames(ms: Int) = repeat(ms / 16) {
        later(16)
        draw()
    }

    @Test fun `the keys are back when the keyboard is shown again`() {
        for (hide in listOf<() -> Unit>({}, { app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF)) })) {
            open("")
            say("hello there")
            frames(1000)
            hide()
            ime.onFinishInputView(false)
            later(3000)
            ime.onStartInputView(ime.currentInputEditorInfo, true)
            frames(600)
            assertFalse(kv.voicePanel.isOpen || kv.voicePanel.isLeaving)
        }
    }

    @Test fun `who has moved the cursor can type there at once`() {
        open("one two")
        say("hello there")
        frames(1000)
        report(300) { ed.ic.setSelection(3, 3) }
        assertFalse(isListening)
        frames(100)
        for (c in "thy") kv.keyLayout.keys.first { it.label.equals("$c", true) }.rect.let { tap(it.centerX(), it.centerY()) }
        assertTrue(ed.toString(), ed.toString().startsWith("onethy|"))
    }

    @Test fun `who has tapped into another field can type there at once`() {
        open("")
        say("hello there")
        frames(1000)
        val old = ed
        ed = FakeEditor(app, "", queued)
        start(field(TEXT or CAP_SENTENCES).apply { fieldId = 2 }, restarting = false)
        ime.onStartInputView(ime.currentInputEditorInfo, false)
        assertFalse(isListening)
        frames(200)
        for (c in "hi") kv.keyLayout.keys.first { it.label.equals("$c", true) }.rect.let { tap(it.centerX(), it.centerY()) }
        assertEquals("Hi|", ed.toString())
        assertEquals("Hello there|", old.toString())
    }

    @Test fun `an engine that throws leaves what there is and a keyboard that works`() {
        open("")
        say("hello")
        speech.onPush = { error("fault") }
        mic.speak(200)
        await("the end") { !isListening }
        assertEquals("Hello|", ed.toString())
        speech.onPush = {}
        dictate("And again.")
        assertEquals("Hello and again.|", ed.toString())
    }

    @Test fun `a second start while the last text is on its way`() {
        open("")
        say("hello")
        speech.final = "Hello."
        speech.onFinish = { blocked.await() }
        ime.onVoiceDone()
        mic.silence(300)
        await("the last call") { speech.calls.last() == "finish" }
        assertTrue(kv.voicePanel.isFinishing)
        ime.onVoiceKey()
        assertEquals(1, mic.starts)
        blocked.countDown()
        await("the end") { !isListening }
        assertEquals("Hello.|", ed.toString())
    }

    // --- Where it is to be had

    @Test fun `without an engine the key leads to where it is to be had`() {
        SpeechEngine.provider = { null }
        open("some text")
        assertFalse(kv.canDictate)
        assertTrue(kv.hasVoiceKey)
        ime.onVoiceKey()
        assertFalse(isListening)
        assertEquals("some text|", ed.toString())
        assertEquals(0, mic.starts)
        val page = shadowOf(app).nextStartedActivity
        assertEquals(SettingsActivity::class.java.name, page.component!!.className)
        assertEquals("dev.fluxkey.ime.VOICE", page.action)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun `not in password fields`() {
        for (variation in listOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        )) {
            open("", type = TEXT or variation)
            assertFalse(kv.canDictate || kv.hasVoiceKey)
            ime.onVoiceKey()
            assertFalse(isListening)
            assertEquals(0, mic.starts)
        }
        open("")
        assertTrue(kv.canDictate)
    }

    @Test fun `without the permission it asks and does not listen`() {
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        open("some text")
        "ab".forEach(::letter)
        val before = ed.toString()
        ime.onVoiceKey()
        assertFalse(isListening)
        assertEquals(0, mic.starts)
        assertEquals(before, ed.toString())
        assertEquals(MicPermissionActivity::class.java.name, shadowOf(app).nextStartedActivity.component!!.className)
    }
}
