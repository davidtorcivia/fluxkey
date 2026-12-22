package dev.fluxkey.ime

import android.app.Application
import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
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
            in 'A'..'Z' -> {
                if (kv.shiftMode == ShiftMode.LOWER) ime.onShiftTap()
                letter(c.lowercaseChar())
            }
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

    /** Everything the HUD pill shows right now. */
    private fun hud(): String = listOf("primary", "alt").joinToString(" | ") { name ->
        GhostHud::class.java.getDeclaredField(name).apply { isAccessible = true }.get(kv.hud) as String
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

    // --- Capitals inside words

    private fun learnedWords(): List<String> {
        ime.onFinishInputView(true); settle()
        return engine.brainInspector().learned.map { it.word }
    }

    @Test fun `shift inside a word capitalizes one letter and turns off`() {
        open(text = "my ")
        type("i")
        ime.onShiftTap()
        assertEquals(ShiftMode.ONE_SHOT, kv.shiftMode)
        type("p")
        assertEquals("my iP|", ed.toString())
        assertEquals(ShiftMode.LOWER, kv.shiftMode)
        type("hone ")
        assertEquals("my iPhone |", ed.toString())
        type("and McDonald sent two PDFs from eBay on macOS,thanks O'Brien ")
        assertEquals("my iPhone and McDonald sent two PDFs from eBay on macOS, thanks O'Brien |", ed.toString())
    }

    @Test fun `caps lock inside a word lasts until it is turned off`() {
        open(text = "a ")
        type("ab")
        ime.onShiftTap(); ime.onShiftDoubleTap()
        type("cd")
        assertEquals(ShiftMode.CAPS_LOCK, kv.shiftMode)
        assertEquals("a abCD|", ed.toString())
        ime.onShiftTap()
        type("ef ")
        assertEquals("a abCDef |", ed.toString())
        ime.onShiftTap(); ime.onShiftDoubleTap()
        type("teh wrold dont ")
        assertEquals("a abCDef THE WORLD DON'T |", ed.toString())
    }

    @Test fun `a word with inner capitals comes back in lower case typing`() {
        open(text = "at ")
        type("McDonald ")
        assertEquals("a use counts once the word survived", emptyList<String>(), engine.brainInspector().learned)
        type("and PDFs ")
        assertEquals(setOf("McDonald", "PDFs"), learnedWords().toSet())
        open(text = "at ")
        type("mcdonald and pdfs ")
        assertEquals("at McDonald and PDFs |", ed.toString())
        type("MCDONALD ")
        assertEquals("at McDonald and PDFs MCDONALD |", ed.toString())
    }

    @Test fun `automatic capital does not spoil a known word`() {
        open()
        type("iPhone ")
        assertEquals("iPhone |", ed.toString())
        open()
        type("iphone ")
        assertEquals("iPhone |", ed.toString())
        open()
        type("McDonald ")
        assertEquals("McDonald |", ed.toString())
        // Shift pressed by hand stays.
        open(text = "my ")
        type("IPhone ")
        assertEquals("my IPhone |", ed.toString())
    }

    @Test fun `backspace over a capital forgets it`() {
        open(text = "my ")
        type("iP")
        ime.onBackspaceTap()
        assertEquals("my i|", ed.toString())
        assertEquals(ShiftMode.LOWER, kv.shiftMode)
        type("p")
        assertEquals("my ip|", ed.toString())
        repeat(2) { ime.onBackspaceTap() }
        type("PDFx")
        ime.onBackspaceTap()
        type("s ")
        assertEquals("my PDFs |", ed.toString())
        // The word is no longer composing now.
        repeat(3) { ime.onBackspaceTap() }
        assertEquals("my PD|", ed.toString())
        type("Fs ")
        assertEquals("my PDFs |", ed.toString())
    }

    @Test fun `going back into a word keeps its capitals`() {
        open()
        report { ed.set("my McDon| x") }
        later(1000)
        type("ald")
        assertEquals("my McDonald| x", ed.toString())
        type(",")
        assertEquals("my McDonald, |x", ed.toString())

        open()
        report { ed.set("two PDF|") }
        later(1000)
        type("s ")
        assertEquals("two PDFs |", ed.toString())

        // Letters put inside a word take the case of the shift key too.
        open()
        report { ed.set("my i|hone") }
        later(1000)
        type("P")
        assertEquals("my iP|hone", ed.toString())
        assertEquals(ShiftMode.LOWER, kv.shiftMode)

        open()
        report { type("mcd") }
        later(1000)
        report(400) { ed.ic.setSelection(2, 2) }
        type("X")
        type("y")
        assertEquals("McXy|d", ed.toString())
    }

    @Test fun `digits and apostrophes do not shift the capitals`() {
        open(text = "a ")
        type("iPhone15Pro ")
        assertEquals("a iPhone15Pro |", ed.toString())
        type("rock'N'Roll ")
        assertEquals("a iPhone15Pro rock'N'Roll |", ed.toString())
        type("wi-Fi ")
        assertEquals("a iPhone15Pro rock'N'Roll wi-Fi |", ed.toString())
    }

    @Test fun `swipes with inner capitals`() {
        open(text = "the ")
        type("wOrlf ")
        assertEquals("the wOrlf |", ed.toString())
        ime.onSwipeDownCycle()
        val cycled = ed.toString()
        assertTrue(cycled, cycled != "the wOrlf |" && cycled.startsWith("the w"))
        ime.onSwipeUpUndoOrLearn(null)
        assertEquals("the wOrlf |", ed.toString())
        assertEquals("Learned \"wOrlf\" | saved to brain", hud())

        open(text = "the ")
        type("eBay ")
        ime.onSwipeLeftDeleteWord()
        assertEquals("the |", ed.toString())
        ime.onSwipeUpUndoOrLearn(null)
        assertEquals("the eBay |", ed.toString())
        type("gR")
        ime.onSwipeLeftDeleteWord()
        ime.onSwipeUpUndoOrLearn(null)
        assertEquals("the eBay gR|", ed.toString())
        type("u")
        ime.onSwipeUpUndoOrLearn(null)
        assertEquals("the eBay gRu |", ed.toString())
        assertTrue("gRu" in learnedWords())
    }

    @Test fun `undoing a correction restores the typed case`() {
        for ((typed, corrected) in listOf("Qork" to "Work", "QORK" to "WORK", "qork" to "work")) {
            open(text = "my ")
            type("$typed ")
            assertEquals("my $corrected |", ed.toString())
            ime.onSwipeUpUndoOrLearn(null)
            assertEquals("my $typed |", ed.toString())
            engine.forgetWord(typed)
            engine.removeAntiCorrection(typed, corrected)
        }
    }

    @Test fun `private and literal fields take capitals but learn nothing`() {
        for (type in listOf(
            TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            TEXT or NO_SUGGESTIONS,
        )) {
            open(type)
            repeat(2) { type("pAss4wOrD zOrbLe ") }
            assertEquals("pAss4wOrD zOrbLe pAss4wOrD zOrbLe |", ed.toString())
            ime.onShiftDoubleTap()
            type("ab")
            ime.onShiftTap()
            type("c")
            assertEquals("pAss4wOrD zOrbLe pAss4wOrD zOrbLe ABc|", ed.toString())
        }
        ed = FakeEditor(app, "")
        val info = field(TEXT, options = android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        ime.onCreateInputMethodInterface().startInput(ed.ic, info)
        ime.onStartInputView(info, false)
        settle(); later(1000)
        repeat(3) { type("my zOrbLe ") }
        assertEquals("My zOrbLe my zOrbLe my zOrbLe |", ed.toString())
        type("gRuu")
        ime.onSwipeUpUndoOrLearn(null)
        open()
        assertEquals(emptyList<String>(), learnedWords())
    }

    // --- What is learned from use

    private fun uses(word: String): Int {
        ime.onFinishInputView(true); settle()
        return engine.brainInspector().learned.firstOrNull { it.word == word }?.count ?: 0
    }

    private fun typeIn(text: String, keys: String, type: Int = TEXT): String {
        open(type, text)
        type(keys)
        return ed.toString()
    }

    @Test fun `capitals from the field or a sentence start are not learned`() {
        repeat(2) { assertEquals("MEET TADHG NOW |", typeIn("", "meet tadhg now ", TEXT or CAP_CHARACTERS)) }
        repeat(2) { assertEquals("The Kubectl Output |", typeIn("", "the kubectl output ", TEXT or CAP_WORDS)) }
        repeat(2) { assertEquals("Ok. Grafana is down |", typeIn("Ok. ", "grafana is down ", TEXT or CAP_SENTENCES)) }
        assertEquals(setOf("tadhg", "kubectl", "grafana"), learnedWords().toSet())
        assertEquals("ask Tadhg now |", typeIn("ask ", "Tadhg now "))
        assertEquals("the grafana is up |", typeIn("the ", "grafana is up "))
        assertEquals("run kubectl now |", typeIn("run ", "kubectl now "))
        // Shift turned off by hand in a field of capitals.
        open(TEXT or CAP_CHARACTERS, "THE ")
        type("ansib")
        ime.onShiftTap()
        type("le is ")
        assertTrue(ed.toString(), ed.toString().startsWith("THE ANSIBle "))
        assertFalse("ANSIBle" in learnedWords())
    }

    @Test fun `caps lock turned off late can be corrected`() {
        open(text = "the ")
        ime.onShiftTap(); ime.onShiftDoubleTap()
        type("kube")
        ime.onShiftTap()
        type("rnetes is ")
        assertEquals("the KUBErnetes is |", ed.toString())
        repeat(2) { assertEquals("the Kubernetes is |", typeIn("the ", "Kubernetes is ")) }
        assertEquals("the Kubernetes is |", typeIn("the ", "kubernetes is "))

        repeat(2) { typeIn("not ", "suRe now ") }
        assertEquals("not suRe |", typeIn("not ", "sure "))
        ime.onSwipeLeftDeleteWord()
        type("sure now ")
        assertEquals("not sure now |", ed.toString())
        assertEquals("not sure now |", typeIn("not ", "sure now "))
    }

    @Test fun `a name is not doubted while it stays in the text`() {
        repeat(3) { typeIn("ask ", "Tadhg now ") }
        val before = uses("Tadhg")
        repeat(3) {
            open()
            type("tadhg ")
            ime.onBackspaceTap()
            type(",are you there ")
            assertEquals("Tadhg, are you there |", ed.toString())
        }
        assertEquals(before + 3, uses("Tadhg"))
        repeat(3) {
            open()
            type("tadhg 12")
            ime.onSwipeLeftDeleteWord()
            type("called me ")
            assertEquals("Tadhg called me |", ed.toString())
        }
        assertEquals(before + 6, uses("Tadhg"))
        repeat(3) {
            open()
            type("tadhg cakl")
            ime.onSwipeLeftDeleteWord()
            type("called ")
            assertEquals("Tadhg called |", ed.toString())
        }
        assertEquals(before + 9, uses("Tadhg"))
        repeat(3) {
            open(text = "|\nsee you soon")
            type("tadhg ")
            later(1000)
            report(400) { ed.ic.setSelection(ed.buffer.length, ed.buffer.length) }
            type(" maybe later ")
        }
        assertEquals(before + 9, uses("Tadhg"))
        // Really replaced.
        open()
        type("tadhg ")
        ime.onSwipeLeftDeleteWord()
        type("maybe ")
        assertEquals((before + 9) / 2, uses("Tadhg"))
    }

    @Test fun `contractions start a clause after a verb and after a comma`() {
        for ((typed, shown) in listOf(
            "if he was id know " to "so if he was I'd know |",
            "if you have ill be happy " to "so if you have I'll be happy |",
            "whatever it was,ill deal with it " to "so whatever it was, I'll deal with it |",
            "if he was,id know " to "so if he was, I'd know |",
            "yes we were,its fine " to "so yes we were, it's fine |",
            "yes we have,its fine " to "so yes we have, it's fine |",
            "she was ill last week " to "so she was ill last week |",
            "the dog has its own bed " to "so the dog has its own bed |",
        )) {
            assertEquals(shown, typeIn("so ", typed))
        }
        // The comma is only in the text, or comes and goes.
        assertEquals("he was, I'll |", typeIn("he was, ", "ill "))
        open(text = "he ")
        type("was,")
        repeat(2) { ime.onBackspaceTap() }
        type(" ill ")
        assertEquals("he was ill |", ed.toString())
        open(text = "he ")
        type("was,")
        ime.onSwipeLeftDeleteWord()
        ime.onSwipeUpUndoOrLearn(null)
        type("ill ")
        assertEquals("he was, I'll |", ed.toString())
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
        open(TEXT or NO_SUGGESTIONS or CAP_WORDS)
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

    @Test fun `message boxes without suggestions are corrected`() {
        for (type in listOf(
            TEXT or NO_SUGGESTIONS or CAP_SENTENCES,
            TEXT or NO_SUGGESTIONS or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            TEXT or NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE,
        )) {
            open(type)
            type("teh wolrd ")
            assertEquals("The world |", ed.toString())
        }
    }

    @Test fun `web fields and search boxes without suggestions are corrected`() {
        val web = TEXT or NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
        for (type in listOf(
            web,
            web or InputType.TYPE_TEXT_FLAG_MULTI_LINE or CAP_SENTENCES,
            TEXT or NO_SUGGESTIONS or InputType.TYPE_TEXT_FLAG_AUTO_COMPLETE,
        )) {
            open(type)
            type("teh wolrd dont work  see you tomorow ")
            assertEquals("The world don't work. See you tomorrow |", ed.toString())
        }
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

    @Test fun `the HUD never shows what is typed in a password field`() {
        for (type in listOf(
            TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        )) {
            open(type)
            kv.clearGhostHud()
            fun check(expected: String, gesture: () -> Unit) {
                gesture()
                assertEquals(expected, hud())
                kv.clearGhostHud()
            }
            check(" | ") { type("hunter zyxxy ") }
            check(" | ") { ime.onSwipeDownCycle() }
            check("Deleted | Up undo") { ime.onSwipeLeftDeleteWord() }
            check("Deleted | Up undo (2)") { ime.onSwipeLeftDeleteWord() }
            check("Restored | 1 left") { ime.onSwipeUpUndoOrLearn(null) }
            check("Restored | ") { ime.onSwipeUpUndoOrLearn(null) }
            check(" | ") { ime.onSwipeUpUndoOrLearn(null) }
            assertEquals("hunter zyxxy |", ed.toString())
            check(" | ") { type("ab.") }
            check(" | ") { ime.onSwipeDownCycle() }
            assertEquals("hunter zyxxy ab.|", ed.toString())
            check(" | ") { ime.onBackspaceTap() }
            check(" | ") { type("teh  \n") }
        }
        open()
        type("hunter ")
        ime.onSwipeLeftDeleteWord()
        assertTrue(hud(), hud().startsWith("Deleted \"Hunter\""))
    }

    @Test fun `only masked fields hide the key names`() {
        open(TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        assertTrue(kv.isPasswordField)
        open(TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        assertFalse(kv.isPasswordField)
        ime.onStartInput(field(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD), false)
        assertTrue(kv.isPasswordField)
    }

    @Test fun `screen readers hear what an autocorrection replaced`() {
        val spoken = ArrayList<String>()
        val manager = app.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        shadowOf(manager).setEnabled(true)
        object : FrameLayout(app) {
            override fun requestSendAccessibilityEvent(child: View, event: AccessibilityEvent): Boolean {
                if (event.eventType == AccessibilityEvent.TYPE_ANNOUNCEMENT) spoken += event.text.joinToString("")
                return true
            }
        }.addView(kv)
        open()
        type("hello teh ")
        // This correction has alternatives, so the pill has no room for the typed word.
        assertTrue(hud(), hud().startsWith("the | Down "))
        assertEquals(listOf("Autocorrected teh to the"), spoken)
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

    @Test fun `imported snippets work in a running keyboard`() {
        open()
        type("hello ")
        val backup = NativeEngine().use { it.setSnippet("@@", "me@example.com"); it.setSnippet("omw", "on my way"); it.saveBrain() }
        FluxPrefs(app).putSnippet("OMW", "mine")
        assertEquals(BrainImport.IMPORTED, BrainStore.get(app).importFrom(backup.inputStream()))
        settle()
        open()
        type("@@ omw ")
        assertEquals("me@example.com mine |", ed.toString())
        ime.onFinishInputView(true); settle()
        val saved = NativeEngine().use { it.loadBrain(brainFile.readBytes()); it.snippets() }
        assertEquals(mapOf("@@" to "me@example.com", "omw" to "mine"), saved)
    }
}
