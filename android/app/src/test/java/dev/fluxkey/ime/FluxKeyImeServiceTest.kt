package dev.fluxkey.ime

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.View
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.lang.reflect.Proxy
import java.time.Duration

/**
 * Types into the real service with the real engine. Needs `libfluxkey` built for the host:
 * `cargo build --release -p fluxkey-ffi` and `-Djava.library.path=<core>/target/release`. Skipped otherwise.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
class FluxKeyImeServiceTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private lateinit var controller: ServiceController<FluxKeyImeService>
    private lateinit var ime: FluxKeyImeService
    private lateinit var kv: KeyboardCanvasView
    private lateinit var ed: FakeEditor
    private var destroyed = false
    private val keyCenters = HashMap<Char, Pair<Float, Float>>()
    private val brainFile get() = File(app.filesDir, "brain.flb")

    @Before fun setUp() {
        try {
            NativeEngine().close()
        } catch (e: LinkageError) {
            assumeNoException("libfluxkey is not built for this machine", e)
        }
        // The process-wide store outlives a test, its directory does not.
        BrainStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        startService()
    }

    @After fun tearDown() {
        if (::controller.isInitialized && !destroyed) stopService()
    }

    private fun stopService() {
        controller.destroy()
        destroyed = true
    }

    private fun startService() {
        destroyed = false
        controller = Robolectric.buildService(FluxKeyImeService::class.java).create()
        ime = controller.get()
        kv = ime.onCreateInputView() as KeyboardCanvasView
        layOut(kv)
        // The same view again, to learn where its keys are.
        val recorder = Proxy.newProxyInstance(
            KeyboardListener::class.java.classLoader, arrayOf(KeyboardListener::class.java),
        ) { _, method, args ->
            if (method.name == "onLetterLayoutChanged") {
                val rects = args[1] as FloatArray
                (args[0] as String).forEachIndexed { i, c -> keyCenters[c.lowercaseChar()] = rects[i * 4] to rects[i * 4 + 1] }
            }
            null
        } as KeyboardListener
        layOut(KeyboardCanvasView(app, FluxPrefs(app), recorder))
        settle()
        if (engine.stats().lexiconWords < 1000) {
            // Not every way of running unit tests packages the app's assets.
            val assets = File(System.getProperty("fluxkey.assets") ?: "src/main/assets")
            assertTrue(engine.loadLexicon(File(assets, "lexicon.flx").readBytes()) > 0)
            assertTrue(engine.loadNgram(File(assets, "ngram.fln").readBytes()))
        }
    }

    private val engine: NativeEngine
        get() = FluxKeyImeService::class.java.getDeclaredField("engine").apply { isAccessible = true }.get(ime) as NativeEngine

    private fun layOut(view: View) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.AT_MOST),
        )
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
    }

    /** Waits for the service's background thread. */
    private fun settle() {
        val f = FluxKeyImeService::class.java.getDeclaredField("ioExecutor").apply { isAccessible = true }
        runCatching { (f.get(ime) as java.util.concurrent.ExecutorService).submit {}.get() }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun open(type: Int = TEXT, text: String = "") {
        ed = FakeEditor(app, text)
        val info = field(type).apply {
            initialSelStart = ed.selStart
            initialSelEnd = ed.selEnd
        }
        ime.onCreateInputMethodInterface().startInput(ed.ic, info)
        ime.onStartInputView(info, false)
        settle()
        later(1000)
    }

    private fun later(ms: Long) = ShadowSystemClock.advanceBy(Duration.ofMillis(ms))

    private fun letter(c: Char) {
        val (x, y) = keyCenters.getValue(c)
        later(120)
        ime.onLetterTap(x, y, SystemClock.uptimeMillis(), 60f, 50f, 0f, c)
        later(5)
    }

    private fun type(s: String) {
        for (c in s) when (c) {
            ' ' -> { later(120); ime.onSpaceTap(SystemClock.uptimeMillis()) }
            '\n' -> ime.onEnterTap()
            in 'a'..'z' -> letter(c)
            else -> ime.onSymbolTap(c.toString())
        }
    }

    /** Runs [edit] and reports the resulting selection to the keyboard [delay] ms later. */
    private fun report(delay: Long = 5, edit: () -> Unit) {
        val (s, e) = ed.selStart to ed.selEnd
        edit()
        later(delay)
        ime.onUpdateSelection(s, e, ed.selStart, ed.selEnd, ed.composingStart, ed.composingEnd)
    }

    // --- Normal typing

    @Test fun `types and corrects`() {
        open()
        type("hello teh wolrd ")
        assertEquals("Hello the world |", ed.toString())
    }

    @Test fun `sentence caps after punctuation, numbers and enter`() {
        open()
        assertEquals(ShiftMode.ONE_SHOT, kv.shiftMode)
        type("hello. ")
        assertEquals(ShiftMode.ONE_SHOT, kv.shiftMode)
        open(text = "at 10")
        type(". ")
        assertEquals("at 10. |", ed.toString())
        assertEquals(ShiftMode.ONE_SHOT, kv.shiftMode)
    }

    // --- Literal mode

    @Test fun `literal field gets exactly the typed letters`() {
        open(TEXT or NO_SUGGESTIONS)
        assertEquals(ShiftMode.LOWER, kv.shiftMode)
        type("teh wolrd.foo  x")
        assertEquals("teh wolrd.foo  x|", ed.toString())
        assertEquals(-1, ed.composingStart)
    }

    @Test fun `nothing typed in a literal field is learned`() {
        open()
        type("hello world ")
        ime.onFinishInputView(true); settle()
        val before = NativeEngine().use { it.loadBrain(brainFile.readBytes()); it.brainInspector() }

        open(TEXT or NO_SUGGESTIONS, "hello world ")
        type("zorbl qux ")
        // Swiping up learns the last word elsewhere, swiping down cycles and records a rejection.
        ime.onSwipeUpUndoOrLearn(null)
        ime.onSwipeDownCycle()
        ime.onSwipeLeftDeleteWord()
        ime.onSwipeLeftDeleteWord()
        ime.onSwipeDownCycle()
        ime.onSwipeUpUndoOrLearn(null)
        open()
        ime.onFinishInputView(true); settle()
        val after = NativeEngine().use { it.loadBrain(brainFile.readBytes()); it.brainInspector() }
        assertEquals(before, after)
    }

    @Test fun `preference turns correction back on`() {
        FluxPrefs(app).correctEverywhere = true
        open(TEXT or NO_SUGGESTIONS)
        type("teh ")
        assertEquals("The |", ed.toString())
    }

    @Test fun `caps flags in literal fields`() {
        open(TEXT or NO_SUGGESTIONS or CAP_SENTENCES)
        type("ab. cd")
        assertEquals("Ab. Cd|", ed.toString())
        open(TEXT or NO_SUGGESTIONS or CAP_CHARACTERS)
        type("ab c")
        assertEquals("AB C|", ed.toString())
        // Shift still turns it off by hand.
        ime.onShiftTap()
        type("de")
        assertEquals("AB Cde|", ed.toString())
    }

    @Test fun `caps flags in corrected fields`() {
        open(TEXT or CAP_WORDS)
        type("hello world ")
        assertEquals("Hello World |", ed.toString())
        open(TEXT or CAP_CHARACTERS)
        type("hello world ")
        assertEquals("HELLO WORLD |", ed.toString())
        open(TEXT or CAP_CHARACTERS, "I")
        type("t ")
        assertEquals("IT |", ed.toString())
    }

    @Test fun `snippets do not touch passwords`() {
        FluxPrefs(app).putSnippet("@@", "me@example.com")
        open(TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, "my ")
        type("@@ x")
        assertEquals("my @@ x|", ed.toString())
        open(TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        type("@@ ")
        assertEquals("me@example.com |", ed.toString())
    }

    // --- Cursor reports

    @Test fun `letter goes to the cursor inside the composing word`() {
        open()
        report { type("helo") }
        later(1000)
        report(400) { ed.ic.setSelection(3, 3) }
        type("l")
        assertEquals("Hell|o", ed.toString())
    }

    @Test fun `deleting the only word can be undone`() {
        open()
        report { type("hello ") }
        later(1000)
        report { ime.onSwipeLeftDeleteWord() }
        assertEquals("|", ed.toString())
        ime.onSwipeUpUndoOrLearn(null)
        assertEquals("Hello |", ed.toString())
    }

    @Test fun `undo survives an editor that reports late`() {
        open()
        report { type("hello world ") }
        later(1000)
        report(400) { ime.onSwipeLeftDeleteWord() }
        ime.onSwipeUpUndoOrLearn(null)
        assertEquals("Hello world |", ed.toString())
    }

    @Test fun `undo survives two quick deletes that are reported together`() {
        open()
        report { type("one two ") }
        later(1000)
        repeat(2) { ime.onSwipeLeftDeleteWord() }
        ime.onUpdateSelection(8, 8, 4, 4, -1, -1)
        ime.onUpdateSelection(4, 4, 0, 0, -1, -1)
        repeat(2) { ime.onSwipeUpUndoOrLearn(null) }
        assertEquals("One two |", ed.toString())
    }

    @Test fun `several deleted words come back in order`() {
        open()
        report { type("one two three ") }
        later(1000)
        repeat(3) { report { ime.onSwipeLeftDeleteWord() } }
        assertEquals("|", ed.toString())
        repeat(3) { report { ime.onSwipeUpUndoOrLearn(null) } }
        assertEquals("One two three |", ed.toString())
    }

    @Test fun `text sent mid-word does not come back`() {
        open()
        report { type("hello") }
        report { ed.set("") }
        type("a")
        assertEquals("a|", ed.toString().lowercase())
    }

    @Test fun `a late report of an older edit does not break the word`() {
        open()
        report { type("hello ") }
        later(1000)
        ime.onSwipeLeftDeleteWord()
        type("wor")
        ime.onUpdateSelection(6, 6, 0, 0, -1, -1)
        type("ld ")
        assertEquals("world |", ed.toString().lowercase())
    }

    @Test fun `comma inside a sentence`() {
        open(text = "hello| world")
        type(",")
        assertEquals("hello, |world", ed.toString())
        type("big ")
        assertEquals("hello, big |world", ed.toString())
    }

    @Test fun `a word is not merged across text the engine did not see`() {
        open()
        type("some thing ")
        assertEquals("Something |", ed.toString())
        open()
        type("some 5 thing ")
        assertEquals("Some 5 thing |", ed.toString())
    }

    // --- Engine and brain lifetime

    @Test fun `keyboard still types if the engine is gone`() {
        open()
        type("he")
        engine.close()
        type("llo you")
        assertEquals("hello you|", ed.toString().lowercase())
    }

    @Test fun `closing mid-word keeps the typed letters`() {
        open()
        type("hel")
        engine.close()
        type(" ")
        assertEquals("Hel |", ed.toString())
    }

    @Test fun `brain survives a restart and a damaged file`() {
        open()
        type("zorbl")
        ime.onSwipeUpUndoOrLearn(null)
        stopService()
        fun learned() = NativeEngine().use { e ->
            assertTrue(e.loadBrain(brainFile.readBytes()))
            e.brainInspector().learned.map { it.word.lowercase() }
        }
        assertTrue("zorbl" in learned())

        startService()
        open()
        type("quuxy")
        ime.onSwipeUpUndoOrLearn(null)
        stopService()
        assertTrue("quuxy" in learned())

        // Damaged while the app was not running: the .bak from before `quuxy` is used.
        brainFile.writeBytes(brainFile.readBytes().let { it.copyOf(it.size / 2) })
        BrainStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        startService()
        open()
        ime.onFinishInputView(true); settle()
        assertTrue("zorbl" in learned())
        assertFalse("quuxy" in learned())
        assertTrue(File(app.filesDir, "brain.flb.corrupt").exists())
    }

    @Test fun `import reaches a running keyboard`() {
        open()
        val backup = NativeEngine().use { it.learnWord("Flibber"); it.saveBrain() }
        type("hello ")
        assertEquals(BrainImport.IMPORTED, BrainStore.get(app).importFrom(backup.inputStream()))
        settle()
        type("flibber ")
        ime.onFinishInputView(true); settle()
        val words = NativeEngine().use { it.loadBrain(brainFile.readBytes()); it.brainInspector().learned.map { w -> w.word } }
        assertEquals(listOf("Flibber"), words)
        assertEquals(BrainImport.NOT_A_BRAIN, BrainStore.get(app).importFrom(backup.copyOf(backup.size - 9).inputStream()))
        assertTrue(brainFile.exists())
    }
}
