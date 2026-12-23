package dev.fluxkey.ime

import android.Manifest
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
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
        try {
            NativeEngine().close()
        } catch (e: LinkageError) {
            assumeNoException("libfluxkey is not built for this machine", e)
        }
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
        ime.onVoiceKey()
        goOn(live)
    }

    private fun goOn(live: String) {
        speech.live = live
        mic.speak(200)
        await("the sound") { mic.isWaiting && (speech.samples > 0 || !isListening) }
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
        mic = FakeMicrophone()
        say(live)
        done(final)
    }

    /** It is let go of with the next bit of sound. */
    private fun isMicrophoneOff() {
        mic.silence(100)
        await("the microphone") { !mic.isOn }
    }

    private val isListening get() = kv.voicePanel.isOpen

    // --- What the field gets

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
        ime.onBackspaceTap(false)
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

    @Test fun `one backspace takes the whole dictation`() {
        open("one two")
        dictate("Three four five.")
        report(300)
        ime.onBackspaceTap(false)
        assertEquals("one two|", ed.toString())
        ime.onBackspaceTap(false)
        assertEquals("one tw|", ed.toString())
    }

    @Test fun `a late report of a long text does not end that`() {
        open("one two")
        val text = "this is a long sentence that goes on and on, past what one key could ever have written."
        report(400) { dictate(text) }
        ime.onBackspaceTap(false)
        assertEquals("one two|", ed.toString())
    }

    @Test fun `backspace later takes one letter`() {
        open("")
        dictate("Three four.")
        ime.onSpaceTap(SystemClock.uptimeMillis())
        ime.onBackspaceTap(false)
        assertEquals("Three four.|", ed.toString())
        ime.onBackspaceTap(false)
        assertEquals("Three four|", ed.toString())

        open("")
        dictate("Three four.")
        ime.onBackspaceTap(true)
        assertEquals("Three four|", ed.toString())

        // The app has changed it meanwhile.
        open("")
        dictate("Three four.")
        ed.set("Three four!|")
        ime.onBackspaceTap(false)
        assertEquals("Three four|", ed.toString())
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
