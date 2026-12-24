package dev.fluxkey.ime.keys

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.text.InputType
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.window.OnBackInvokedCallback
import androidx.autofill.inline.Renderer
import dev.fluxkey.ime.CAP_SENTENCES
import dev.fluxkey.ime.CrashGuard
import dev.fluxkey.ime.FakeEditor
import dev.fluxkey.ime.FluxKeyImeService
import dev.fluxkey.ime.FluxPrefs
import dev.fluxkey.ime.HapticsEngine
import dev.fluxkey.ime.InlineSuggestionHost
import dev.fluxkey.ime.KeyboardCanvasView
import dev.fluxkey.ime.NO_SUGGESTIONS
import dev.fluxkey.ime.ServiceRig
import dev.fluxkey.ime.TEXT
import dev.fluxkey.ime.autofill.RemoteChip
import dev.fluxkey.ime.autofill.chipViews
import dev.fluxkey.ime.autofill.response
import dev.fluxkey.ime.field
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture

/** Real keys from their events to the bar, in the real service. */
class KeysModeTest : ServiceRig() {
    private val keys = RealKeys({ ime }, { ed.takeIf { ime.currentInputStarted } })
    private val bar get() = ime.keys.bar
    private val lines = TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE

    override fun startService(hasView: Boolean) {
        super.startService(hasView)
        keys.forget()
        keys.left.clear()
    }

    private fun haveKeys() {
        ime.haveKeys()
        layOut(bar)
    }

    private fun <T : Any> part(name: String): T {
        @Suppress("UNCHECKED_CAST")
        return ime.keys.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(ime.keys) as T
    }

    /** What the bar says. */
    private fun said() = bar.line.words.map { it.text }

    /** Another keyboard has this number. */
    private fun attach(id: Int) {
        val other = inputDevice(id, "Cable", InputDevice.SOURCE_KEYBOARD, isExternal = true, isAlphabetic = true)
        val device: KeyDevice = part("device")
        val find: (Int) -> InputDevice? = { if (it == id) other else null }
        KeyDevice::class.java.getDeclaredField("find").apply { isAccessible = true }.set(device, find)
        val ids: () -> IntArray = { intArrayOf(id) }
        KeyDevice::class.java.getDeclaredField("ids").apply { isAccessible = true }.set(device, ids)
        device.devicesChanged()
        keys.deviceId = id
    }

    override fun letter(c: Char) = tap(c.toString())
    override fun space() = tap(Keys.SPACE)
    private fun tap(key: String) {
        keys.later(130)
        keys.press(key)
    }

    private fun sym(key: String) {
        keys.later(300)
        keys.chord(Keys.SYM, key)
        keys.idle()
    }

    private fun sym() {
        keys.later(300)
        keys.press(Keys.SYM, 60)
        keys.idle()
    }

    /** From the line, by its name. */
    private fun find(name: String) {
        sym()
        assertTrue(ime.keys.isLineOpen)
        type(name)
        space()
        assertFalse(ime.keys.isLineOpen)
    }

    /** What the finger felt last, by how long it is on a phone without anything better. 0 if nothing. */
    private fun felt(steps: () -> Unit): Long {
        val field = HapticsEngine::class.java.getDeclaredField("vibrator").apply { isAccessible = true }
        val vibrator = field.get(FluxKeyImeService::class.java.getDeclaredField("haptics").apply { isAccessible = true }.get(ime)) as Vibrator
        vibrator.vibrate(VibrationEffect.createOneShot(1, 1))
        steps()
        return shadowOf(vibrator).milliseconds.let { if (it == 1L) 0 else it }
    }

    // ---- The first key

    @Test fun `the first key comes before everything else and is not lost`() {
        stopService()
        startService(hasView = false)
        ed = FakeEditor(app)
        val info = field(TEXT or CAP_SENTENCES, id = 7).apply { initialSelStart = 0; initialSelEnd = 0 }
        ime.onCreateInputMethodInterface().startInput(ed.ic, info)
        assertFalse(ime.keys.isOn)
        type("te")
        assertEquals("Te|", ed.toString())
        settle()
        assertTrue(ime.keys.isOn)
        assertTrue(FluxPrefs(app).realKeysUsed)
        assertTrue(ime.onCreateInputView() is KeysBar)
        ime.onStartInputView(info, false)
        settle()
        type("h ")
        assertEquals("The |", ed.toString())
        keys.swipe(Swipe.UP)
        assertEquals("Teh |", ed.toString())
    }

    @Test fun `the bar is asked for with the first key, and once`() {
        val asked = ArrayList<String>()
        val ops = Class.forName("com.android.internal.inputmethod.IInputMethodPrivilegedOperations")
        val proxy = Proxy.newProxyInstance(ops.classLoader, arrayOf(ops)) { _, method, args ->
            asked += method.name
            args?.filterIsInstance<CompletableFuture<Any?>>()?.forEach { it.complete(null) }
            null
        }
        val privileged = ReflectionHelpers.getField<Any>(ime, "mPrivOps")
        ReflectionHelpers.callInstanceMethod<Any>(privileged, "set", ReflectionHelpers.ClassParameter(ops, proxy))
        haveKeys()
        open()
        for (c in "hel") {
            letter(c)
            keys.idle()
        }
        assertEquals(1, asked.count { it.startsWith("showMySoftInput") })
    }

    @Test fun `some phones tell only the window what a thumb does`() {
        haveKeys()
        open(text = "so ")
        type("teh ")
        val window = ime.window!!.window!!.decorView
        assertTrue(window.isFocusableInTouchMode)
        keys.door = window::dispatchGenericMotionEvent
        keys.swipe(Swipe.UP)
        assertEquals("so teh |", ed.toString())
        ime.keys.empty(isHeld = true)
        assertFalse(window.isFocusableInTouchMode)
    }

    @Test fun `without a field all keys are the app's`() {
        haveKeys()
        ed = FakeEditor(app)
        for (key in listOf("a", Keys.SPACE, Keys.SYM, Keys.SHIFT, Keys.BACK)) assertFalse(keys.press(key))
        assertFalse(keys.touch(MotionEvent.ACTION_DOWN, 500f, 300f, SystemClock.uptimeMillis()))
        assertFalse(ime.keys.isLineOpen)
    }

    // ---- The bar and the glass

    @Test fun `the word stays open while the bar and the glass take turns`() {
        open()
        super.letter('h'); super.letter('e')
        assertTrue(ime.onCreateInputView() is KeyboardCanvasView)
        letter('l')
        assertEquals("Hel|", ed.toString())
        settle()
        assertTrue(ime.keys.isOn)
        assertTrue(ime.onEvaluateInputViewShown())
        assertEquals(0 to 3, ed.composingStart to ed.composingEnd)
        type("lo w")
        ime.keys.empty(isHeld = true)
        assertFalse(ime.keys.isOn)
        assertTrue("the glass is wanted", ime.onEvaluateInputViewShown())
        assertTrue(ime.onCreateInputView() is KeyboardCanvasView)
        for (c in "rol") super.letter(c)
        assertEquals("Hello wrol|", ed.toString())
        letter('d')
        settle()
        space()
        assertEquals("Hello world |", ed.toString())
        assertTrue(ime.keys.isOn)
    }

    @Test fun `another keyboard has the bar until the field closes`() {
        attach(5)
        open()
        assertFalse(ime.keys.isOn)
        letter('a')
        settle()
        assertTrue(ime.keys.isOn)
        // A short tap is enough here.
        keys.later(300)
        ime.keys.empty(isHeld = false)
        assertFalse(ime.keys.isOn)
        letter('b')
        settle()
        assertTrue(ime.keys.isOn)
        // The next field of a form keeps it.
        ime.onFinishInputView(true)
        ime.onFinishInput()
        open(id = 2)
        assertTrue(ime.keys.isOn)
        ReflectionHelpers.callInstanceMethod<Any>(InputMethodService::class.java, ime, "doFinishInput")
        settle()
        assertFalse(ime.keys.isOn)
        assertTrue(ime.onCreateInputView() is KeyboardCanvasView)
    }

    @Test fun `a keyboard that is pulled out leaves the glass`() {
        attach(5)
        open()
        type("he")
        settle()
        assertTrue(ime.keys.isOn)
        val none: (Int) -> InputDevice? = { null }
        KeyDevice::class.java.getDeclaredField("find").apply { isAccessible = true }.set(part("device"), none)
        ime.keys.javaClass.getDeclaredMethod("devicesChanged").apply { isAccessible = true }.invoke(ime.keys)
        assertFalse(ime.keys.isOn)
        for (c in "llo") super.letter(c)
        assertEquals("Hello|", ed.toString())
    }

    @Test fun `Sym brings the keys back from the glass`() {
        haveKeys()
        open(text = "so ")
        type("te")
        ime.keys.empty(isHeld = true)
        assertFalse(ime.keys.isOn)
        // Not the ways in which it is hit by accident or held for something else.
        keys.later(300)
        keys.press(Keys.SYM, 600)
        keys.idle()
        assertFalse(ime.keys.isOn)
        sym()
        assertTrue(ime.keys.isOn)
        assertTrue(ime.keys.isLineOpen)
        assertEquals("so te|", ed.toString())
        type("euro ")
        assertEquals("so te€|", ed.toString())
    }

    @Test fun `right Alt of another keyboard does not bring the keys back`() {
        haveKeys()
        attach(5)
        open()
        type("a")
        settle()
        ime.keys.empty(isHeld = true)
        assertFalse(ime.keys.isOn)
        keys.later(300)
        keys.press(Keys.ALT, 60)
        keys.idle()
        assertFalse(ime.keys.isOn)
        assertFalse(ime.keys.isLineOpen)
    }

    /** What comes without a key: from a script, or from a computer that shows the phone. */
    private fun inject(code: Int, deviceId: Int = -1, scan: Int = 0, meta: Int = 0) = listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP).map {
        val now = SystemClock.uptimeMillis()
        val event = KeyEvent(now, now, it, code, 0, meta, deviceId, scan, 0, InputDevice.SOURCE_KEYBOARD)
        if (it == KeyEvent.ACTION_DOWN) ime.onKeyDown(code, event) else ime.onKeyUp(code, event)
    }

    @Test fun `what an app types is the app's while the glass is there`() {
        open(text = "so ")
        for (code in listOf(KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_DEL)) {
            assertEquals(listOf(false, false), inject(code))
        }
        assertFalse(ime.keys.isOn)
        assertEquals("so |", ed.toString())
        haveKeys()
        assertEquals(listOf(true, true), inject(KeyEvent.KEYCODE_A))
        assertEquals("so a|", ed.toString())
    }

    /** Another keyboard types [text], a key every [gap] ms. */
    private fun machine(text: String, gap: Long) {
        for (c in text) {
            keys.later(gap - 1)
            keys.press(if (c == '\n') Keys.ENTER else "$c", 1)
        }
        keys.idle()
    }

    /** The same with signs, which have keys of their own there. */
    private fun scan(text: String, gap: Long) {
        for (c in text) {
            val code = KeyEvent.keyCodeFromString("KEYCODE_" + (mapOf('.' to "PERIOD", ',' to "COMMA", '-' to "MINUS", ' ' to "SPACE", ':' to "SEMICOLON")[c] ?: c.uppercase()))
            val meta = if (c == ':') KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON else 0
            keys.later(gap)
            val now = SystemClock.uptimeMillis()
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                val event = KeyEvent(now, now, action, code, 0, meta, keys.deviceId, 30, KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD)
                if (action == KeyEvent.ACTION_DOWN) assertTrue("$c", ime.onKeyDown(code, event)) else ime.onKeyUp(code, event)
            }
        }
        keys.idle()
    }

    @Test fun `the bar lets go of what Up no longer takes back`() {
        /** Nothing is learned yet. */
        fun begin() {
            startClean()
            haveKeys()
            open(lines, "so ")
        }
        /** Up does what the bar offers, and if it offers nothing the change stays. */
        fun check(typed: String, isOffered: Boolean, back: String) {
            keys.later(50)
            keys.idle()
            val there = ed.toString()
            assertEquals(typed, if (isOffered) 2 else 0, said().size)
            keys.swipe(Swipe.UP)
            assertEquals(typed, back, ed.toString())
            if (!isOffered) assertTrue("$there $back", "the" in back)
        }
        for ((typed, isOffered, back) in listOf(
            Triple("teh so ", true, "so teh so |"),
            Triple("teh so is", true, "so teh so is|"),
            Triple("teh so is ", false, "so the so is |"),
            // A new word that the engine does not know comes first.
            Triple("teh zylka ", false, "so the zylka |"),
            // Up is about the capital, about which nothing was said.
            Triple("teh i ", false, "so the i |"),
            Triple("teh 4 ", true, "so teh 4 |"),
            Triple("teh 4 5 ", false, "so the 4 5 |"),
            Triple("some thing ", true, "so some thing |"),
        )) {
            begin()
            type(typed)
            keys.idle()
            if (typed.startsWith("some")) assertEquals(listOf("something", "some thing"), said())
            check(typed, isOffered, back)
        }
        // In the middle of a word it is the word after two seconds.
        for ((ms, isOffered, back) in listOf(Triple(1500L, true, "so teh i|"), Triple(2100L, false, "so the i |"))) {
            begin()
            type("teh ")
            keys.later(ms - 130)
            letter('i')
            check("teh i after $ms", isOffered, back)
        }
        begin()
        type("teh i")
        keys.later(1500)
        assertEquals(2, said().size)
        keys.later(500)
        check("teh i", false, "so the i |")
        // The cursor is somewhere else.
        begin()
        type("teh ")
        report(500) { ed.set("so t|he ") }
        keys.idle()
        assertEquals(emptyList<String>(), said())
    }

    @Test fun `what a scanner types is no misspelt word`() {
        attach(5)
        for ((typed, there) in listOf("teh wrold " to "teh wrold |", "widgte " to "widgte |", "teh. " to "teh. |")) {
            open(id = typed.length)
            machine(typed.filter { it != '.' }.trim(), gap = 4)
            if ('.' in typed) ime.onSymbolTap(".") else machine(" ", gap = 4)
            assertEquals(there, ed.toString())
        }
        open(lines, id = 2)
        machine("brkt\n", gap = 4)
        assertTrue("$ed", ed.toString().startsWith("brkt"))
        assertEquals(emptyList<Any>(), engine.brainInspector().learned)
        assertEquals(emptyList<Any>(), engine.brainInspector().anti)
        // What is no word comes as it is as well, and from the first character on.
        for ((n, code) in listOf("w1x2y3.a", "abc, def", "teh:wrold-1", "a.b.c.teh", "im,wrold", "i:dont-1").withIndex()) {
            open(TEXT or CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE, id = 40 + n)
            scan(code, gap = 4)
            assertEquals("$code|", ed.toString())
            keys.later(400)
            machine(" teh ", gap = 90)
            assertEquals("$code the |", ed.toString())
        }
        // The next word can come from somewhere else.
        open(id = 7)
        machine("zyx ", gap = 4)
        ime.keys.empty(isHeld = true)
        for (c in "teh") super.letter(c)
        super.space()
        assertEquals("zyx the |", ed.toString())
        // Hands are not that fast, and the phone's own keys have hands on them.
        open(id = 3)
        machine("teh wrold ", gap = 40)
        assertEquals("The world |", ed.toString())
        keys.deviceId = 0
        open(id = 4)
        machine("teh ", gap = 20)
        assertEquals("The |", ed.toString())
        // A word begun on the glass, and one with a slower letter in it.
        keys.deviceId = 5
        open(id = 6)
        machine("te", gap = 4)
        machine("h ", gap = 40)
        assertEquals("The |", ed.toString())
    }

    @Test fun `nothing is built once the keyboard is gone`() {
        attach(5)
        open()
        type("he")
        settle()
        val gone = ime.keys
        assertTrue(gone.isOn)
        // One job is on its way when it goes, and one comes after that.
        ReflectionHelpers.setField(ime, "mInputStarted", false)
        gone.finishField()
        stopService()
        gone.finishField()
        gone.onHidden()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("the glass would have been built", gone.isOn)
    }

    @Test fun `the bar covers no text and grows once`() {
        haveKeys()
        open()
        fun top() = InputMethodService.Insets().also {
            layOut(bar)
            ime.onComputeInsets(it)
            assertEquals(it.contentTopInsets, it.visibleTopInsets)
        }.contentTopInsets
        val density = app.resources.displayMetrics.density
        fun height() = bar.height - top()
        layOut(bar)
        val resting = bar.height
        assertTrue("$resting", resting < 40 * density)
        val heights = LinkedHashSet<Int>()
        sym()
        for (c in "heart") {
            layOut(bar)
            heights += bar.height
            top()
            letter(c)
        }
        assertEquals(1, heights.size)
        assertTrue(heights.first() > resting)
        tap("back key")
        layOut(bar)
        assertEquals(resting, bar.height)
        assertFalse(ime.onEvaluateFullscreenMode())
    }

    @Test fun `passwords are found above the bar`() {
        haveKeys()
        assertNotNull(ime.onCreateInlineSuggestionsRequest(Renderer.getSupportedInlineUiVersionsAsBundle()))
        val view = ime.onCreateInputView()
        ime.setInputView(view)
        val host = view.parent as InlineSuggestionHost
        fun place(): Int {
            host.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.AT_MOST))
            host.layout(0, 300, 1080, 300 + host.measuredHeight)
            val at = IntArray(2)
            host.getLocationInWindow(at)
            assertEquals(at[1], InputMethodService.Insets().also(ime::onComputeInsets).visibleTopInsets)
            return host.height
        }
        open()
        val closed = place()
        assertTrue(ime.onInlineSuggestionsResponse(response(RemoteChip(200))))
        settle()
        assertTrue(place() > closed)
        assertEquals(1, chipViews(host).size)
        ime.onFinishInputView(true)
        assertEquals(0, chipViews(host).size)
    }

    // ---- Signs

    @Test fun `the bar says what was done`() {
        haveKeys()
        open(text = "so ")
        type("teh")
        assertEquals(emptyList<String>(), said())
        assertEquals(CHANGE, felt { space() })
        assertEquals(listOf("the", "teh"), said())
        letter('c')
        assertEquals("the eyes are slower than the fingers", listOf("the", "teh"), said())
        tap(Keys.BACK)
        assertEquals(BACK, felt { keys.swipe(Swipe.UP) })
        assertEquals("so teh |", ed.toString())
        assertEquals(listOf("teh"), said())
        type("dog ")
        assertEquals(DELETION, felt { keys.swipe(Swipe.LEFT) })
        assertEquals("so teh |", ed.toString())
        assertEquals(listOf("dog"), said())
        keys.later(500)
        bar.onWord(0)
        assertEquals("so teh dog |", ed.toString())
        assertEquals(0, felt { type("abc") })
        assertEquals(emptyList<String>(), said())
    }

    @Test fun `the bar offers only what Up does next`() {
        FluxPrefs(app).putSnippet("adr", "1 Main Street")
        FluxPrefs(app).putSnippet("two", "1 Main Street,\nSpringfield")
        haveKeys()
        open()
        type("teh")
        find("adr")
        assertEquals("The 1 Main Street|", ed.toString())
        assertEquals(emptyList<String>(), said())
        keys.swipe(Swipe.UP)
        assertEquals("The |", ed.toString())
        assertEquals(emptyList<String>(), said())
        keys.swipe(Swipe.UP)
        assertEquals("Teh |", ed.toString())
        assertEquals(listOf("Teh"), said())
        // Two spaces.
        type("wrold")
        space(); space()
        assertEquals("Teh world. |", ed.toString())
        assertEquals(emptyList<String>(), said())
        // The period does not end a sentence, and the word before is what was typed.
        open()
        type("dont.")
        assertEquals(listOf("Don't", "Dont"), said())
        type("com ")
        assertEquals("Dont.com |", ed.toString())
        assertEquals(emptyList<String>(), said())

        open(text = "at ")
        type("adr ")
        assertEquals(listOf("1 Main Street", "adr"), said())
        keys.later(500)
        bar.onWord(1)
        assertEquals("at adr |", ed.toString())
        keys.swipe(Swipe.DOWN)
        assertEquals("at 1 Main Street |", ed.toString())
        assertEquals(listOf("1 Main Street", "adr"), said())

        open(lines, "at ")
        type("two ")
        assertEquals(2, said().size)
        // This app makes one line of it, so the trigger could not come back.
        open(text = "at ")
        ed.buffer.filters = arrayOf(android.text.InputFilter { text, from, to, _, _, _ ->
            if ("\n" in text.subSequence(from, to)) text.subSequence(from, to).toString().replace("\n", " ") else null
        })
        type("two ")
        assertEquals("at 1 Main Street, Springfield |", ed.toString())
        assertEquals(1, said().size)
    }

    @Test fun `a key let go in time is no capital, whenever the news comes`() {
        haveKeys()
        FluxPrefs(app).holdLetter = HoldLetter.CAPITAL
        fun late(name: String, action: Int, downMs: Long, ms: Long) {
            val (code, scan) = Keys.codeOf(name)
            val event = KeyEvent(downMs, ms, action, code, 0, 0, 0, scan, 0, InputDevice.SOURCE_KEYBOARD)
            if (action == KeyEvent.ACTION_DOWN) ime.onKeyDown(code, event) else ime.onKeyUp(code, event)
        }
        /** Down, and its up after 80 ms becomes known only much later. */
        fun busy(name: String) {
            keys.later(130)
            val down = SystemClock.uptimeMillis()
            late(name, KeyEvent.ACTION_DOWN, down, down)
            keys.pass(400)
            late(name, KeyEvent.ACTION_UP, down, down + 80)
        }
        open(text = "so ")
        busy("t")
        assertEquals("so t|", ed.toString())
        type("eh ")
        assertEquals("so the |", ed.toString())
        open(id = 2)
        busy("t")
        assertEquals("T|", ed.toString())
        type("eh ")
        assertEquals("The |", ed.toString())
        open(TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, id = 3)
        busy("t")
        assertEquals("t|", ed.toString())

        FluxPrefs(app).holdLetter = HoldLetter.SIGN
        for ((name, held) in listOf("k" to "so don'", "w" to "so don1", "v" to "so don? ")) {
            open(text = "so ", id = 10 + held.length + name[0].code)
            type("don")
            keys.later(130)
            val down = SystemClock.uptimeMillis()
            late(name, KeyEvent.ACTION_DOWN, down, down)
            keys.pass(400)
            assertTrue("$ed", ed.toString().startsWith(held.trimEnd()))
            late(name, KeyEvent.ACTION_UP, down, down + 80)
            assertEquals("so don$name|", ed.toString())
            assertEquals("the word is open", 3 to 7, ed.composingStart to ed.composingEnd)
            type("s")
            assertEquals("so don${name}s|", ed.toString())
        }
        // More text than is read, and words that the sign has changed.
        var id = 100
        for (text in listOf("ha ".repeat(50), "The quick brown fox. ".repeat(9), "a".repeat(95) + " ")) for (word in listOf("", "teh", "yo ucan")) {
            for ((name, sign) in listOf("k" to "'", "v" to "?", "w" to "1")) {
                open(lines, text, id = id++)
                type(word)
                val typed = ed.toString().removeSuffix("|")
                keys.later(130)
                val down = SystemClock.uptimeMillis()
                late(name, KeyEvent.ACTION_DOWN, down, down)
                keys.pass(400)
                assertTrue("$ed", sign in ed.toString().takeLast(4))
                late(name, KeyEvent.ACTION_UP, down, down + 80)
                assertEquals("$typed$name|".lowercase(), ed.toString().lowercase())
            }
        }
    }

    @Test fun `an app that reports late or starts anew does not take the last key away`() {
        haveKeys()
        FluxPrefs(app).holdLetter = HoldLetter.CAPITAL
        val raw = TEXT or NO_SUGGESTIONS
        fun restart(type: Int) {
            val info = field(type).apply { fieldId = 1; initialSelStart = ed.selStart; initialSelEnd = ed.selEnd }
            ime.onCreateInputMethodInterface().restartInput(ed.ic, info)
            ime.onStartInputView(info, true)
        }
        for (isRestart in listOf(true, false)) {
            fun tell(type: Int, was: Int) = if (isRestart) restart(type) else {
                keys.later(250)
                ime.onUpdateSelection(was, was, ed.selStart, ed.selEnd, ed.composingStart, ed.composingEnd)
            }
            open(field(raw, hint = "Username").apply { fieldId = 1 }, "")
            keys.later(130)
            keys.down("a")
            tell(raw, 0)
            keys.pass(400)
            keys.up("a")
            assertEquals("A|", ed.toString())

            open(text = "so ", id = 1)
            ime.onSymbolTap("/")
            tell(TEXT, 3)
            sym("n")
            assertEquals("so ${Siblings.next("/")}|", ed.toString())
        }
    }

    @Test fun `another choice for the last word`() {
        haveKeys()
        open(text = "so ")
        type("teh ")
        sym("n")
        val word = ed.toString().removePrefix("so ").removeSuffix(" |")
        assertEquals(word, said()[bar.line.marked])
        val other = said().first { it != word }
        keys.later(500)
        bar.onWord(said().indexOf(other))
        assertEquals("so $other |", ed.toString())
        assertEquals(other, said()[bar.line.marked])
        keys.swipe(Swipe.DOWN)
        assertTrue(ed.toString() != "so $other |")
    }

    @Test fun `another form of the last sign`() {
        haveKeys()
        open(text = "at 5 ")
        find("euro")
        assertEquals("at 5 €|", ed.toString())
        sym("n")
        val siblings = Siblings.of("€")!!
        assertEquals("at 5 ${siblings[1]}|", ed.toString())
        assertEquals(siblings.toSet(), said().toSet())
        keys.later(500)
        bar.onWord(said().indexOf(siblings[2]))
        assertEquals("at 5 ${siblings[2]}|", ed.toString())
        type("a")
        sym("n")
        assertTrue("$ed", ed.toString().startsWith("at 5 ${siblings[2]}"))
    }

    @Test fun `without signs there is still what is needed`() {
        FluxPrefs(app).showGhostHud = false
        haveKeys()
        open(text = "so ")
        type("teh ")
        assertEquals("so the |", ed.toString())
        assertEquals(emptyList<String>(), said())
        sym()
        assertNotNull(bar.state)
        tap("back key")
        ime.notices.message("No microphone", 2000, isNeeded = true)
        assertEquals(listOf("No microphone"), said())
    }

    @Test fun `a held letter becomes a capital and the finger feels it`() {
        haveKeys()
        FluxPrefs(app).holdLetter = HoldLetter.CAPITAL
        open(text = "so ")
        keys.later(130)
        assertEquals(TICK, felt {
            keys.down("a")
            assertEquals("so a|", ed.toString())
            keys.pass(400)
        })
        assertEquals("so A|", ed.toString())
        keys.up("a")
        type("nna ")
        assertEquals("so Anna |", ed.toString())
        FluxPrefs(app).holdLetter = HoldLetter.SIGN
        open(text = "so ")
        keys.down("w")
        keys.pass(400)
        keys.up("w")
        assertEquals("so 1|", ed.toString())
        FluxPrefs(app).holdLetter = HoldLetter.NOTHING
        open(text = "so ")
        keys.down("w")
        keys.pass(400)
        keys.up("w")
        assertEquals("so w|", ed.toString())
    }

    // ---- The line

    @Test fun `what the line gives goes into the text like any sign`() {
        haveKeys()
        open(text = "so ")
        type("teh")
        find("semicolon")
        assertEquals("so the; |", ed.toString())
        keys.swipe(Swipe.UP)
        assertEquals("so teh; |", ed.toString())
        // Only marks that end a clause correct the word before them.
        type("teh")
        find("euro")
        assertEquals("so teh; teh€|", ed.toString())
        type("teh")
        find("heart")
        assertTrue("$ed", ed.toString().startsWith("so teh; teh€the ") || ed.toString().startsWith("so teh; teh€teh"))

        open(text = "a")
        find("tab")
        assertEquals("a\t|", ed.toString())
        open(text = "10 ")
        type("5")
        sym(); type("nbsp"); space()
        assertEquals("10 5\u00A0|", ed.toString())
        type("k")
        assertEquals("10 5\u00A0k|", ed.toString())
        open()
        find("nbsp")
        find("nbsp")
        assertEquals("two of them are no period", "\u00A0\u00A0|", ed.toString())
        open(text = "10")
        find("nbsp")
        space()
        assertEquals("10\u00A0 |", ed.toString())
    }

    @Test fun `letters kept from the line are one word`() {
        haveKeys()
        open(text = "so ")
        sym()
        type("teh")
        assertEquals("so |", ed.toString())
        sym()
        assertEquals("so teh|", ed.toString())
        assertEquals(3 to 6, ed.composingStart to ed.composingEnd)
        space()
        assertEquals("so the |", ed.toString())
        // Up is another way.
        sym()
        type("wrold")
        keys.swipe(Swipe.UP)
        assertEquals("so the wrold|", ed.toString())
        space()
        assertEquals("so the world |", ed.toString())
    }

    @Test fun `a snippet comes and goes as one`() {
        FluxPrefs(app).putSnippet("adr", "1 Main Street,\nSpringfield")
        haveKeys()
        open(lines, "to ")
        type("teh")
        find("adr")
        assertEquals("to the 1 Main Street,\nSpringfield|", ed.toString())
        keys.swipe(Swipe.UP)
        assertEquals("to the |", ed.toString())
        keys.swipe(Swipe.UP)
        assertEquals("to teh |", ed.toString())
        find("adr")
        type(" ok")
        assertTrue("$ed", ed.toString().endsWith("Springfield ok|"))
    }

    @Test fun `a thumb moves the cursor while the line is empty`() {
        haveKeys()
        open(text = "hello world")
        ed.keys.clear()
        sym()
        keys.slide(-400f, 0f)
        assertTrue("${ed.keys}", ed.keys.isNotEmpty() && ed.keys.all { it == KeyEvent.KEYCODE_DPAD_LEFT } || ed.selEnd < 11)
        assertTrue(ime.keys.isLineOpen)
        type("a")
        assertFalse(ime.keys.isLineOpen)
    }

    // ---- Enter, taking back, Ctrl

    @Test fun `each Enter does its own`() {
        haveKeys()
        fun enter(info: EditorInfo, how: () -> Unit): FakeEditor {
            open(info, "so ")
            type("teh")
            keys.later(300)
            how()
            keys.idle()
            return ed
        }
        val usual = { keys.press(Keys.ENTER); Unit }
        val newLine = { keys.chord(Keys.SHIFT, Keys.ENTER) }
        val send = { keys.chord(Keys.SYM, Keys.ENTER, 150) }
        val action = EditorInfo.IME_ACTION_SEND
        val chat = { field(lines, options = action).apply { fieldId = 1 } }

        enter(chat(), usual).run { assertEquals(listOf(action), actions) }
        enter(chat(), newLine).run {
            assertEquals("so the\n|", toString())
            assertEquals(emptyList<Int>(), actions)
        }
        enter(chat(), send).run { assertEquals(listOf(action), actions) }
        val notes = { field(lines, options = action or EditorInfo.IME_FLAG_NO_ENTER_ACTION).apply { fieldId = 1 } }
        enter(notes(), send).run { assertEquals("the field has one all the same", listOf(action), actions) }
        enter(field(lines, options = EditorInfo.IME_FLAG_NO_ENTER_ACTION), send).run {
            assertEquals(emptyList<Int>(), actions)
            assertTrue(keyEvents.all { it.keyCode == KeyEvent.KEYCODE_ENTER && it.isCtrlPressed })
            assertEquals(2, keyEvents.size)
        }
        // Without lines it is what Enter always does.
        enter(field(TEXT, options = EditorInfo.IME_ACTION_SEARCH), newLine).run {
            assertEquals(listOf(EditorInfo.IME_ACTION_SEARCH), actions)
        }
    }

    @Test fun `taking back is the app's if there is nothing of ours`() {
        haveKeys()
        open(text = "so ")
        type("teh ")
        sym("z")
        assertEquals("so teh |", ed.toString())
        assertEquals(emptyList<KeyEvent>(), ed.keyEvents)
        open(text = "so ")
        sym("z")
        assertEquals(listOf(KeyEvent.KEYCODE_Z, KeyEvent.KEYCODE_Z), ed.keyEvents.map { it.keyCode })
        assertTrue(ed.keyEvents.all { it.isCtrlPressed && it.metaState and KeyEvent.META_SYM_ON == 0 })
        // A swipe means only what is ours.
        keys.swipe(Swipe.UP)
        assertEquals(2, ed.keyEvents.size)
    }

    @Test fun `Sym and a letter is Ctrl`() {
        haveKeys()
        open(text = "one two ")
        type("teh")
        sym("a")
        assertEquals("|one two teh|", ed.toString())
        sym("c")
        assertEquals("one two teh", ed.clip)
        sym("x")
        assertEquals("|", ed.toString())
        sym("v")
        assertEquals("one two teh|", ed.toString())
        // What is typed now fits what is there.
        type(" teh ")
        assertEquals("one two teh the |", ed.toString())
        keys.swipe(Swipe.UP)
        assertEquals("one two teh teh |", ed.toString())
        assertEquals(emptyList<KeyEvent>(), ed.keyEvents)

        sym("b")
        assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), ed.keyEvents.map { it.action })
        for (e in ed.keyEvents) {
            assertEquals(KeyEvent.KEYCODE_B, e.keyCode)
            assertEquals(KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON, e.metaState)
        }
        // Some fields have no menu.
        ed.hasMenu = false
        sym("c")
        assertEquals(KeyEvent.KEYCODE_C, ed.keyEvents.last().keyCode)
    }

    @Test fun `a terminal gets its keys as they are`() {
        haveKeys()
        open(InputType.TYPE_NULL, "$ ", pkg = "com.termux")
        type("ls")
        tap(Keys.SPACE)
        tap(Keys.ENTER)
        assertEquals("$ ls \n|", ed.toString())
        assertEquals(listOf(KeyEvent.KEYCODE_L, KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_ENTER),
            keys.left.filter { it.action == KeyEvent.ACTION_DOWN }.map { it.keyCode })
        sym("c")
        assertEquals(KeyEvent.KEYCODE_C, ed.keyEvents.last().keyCode)
        assertTrue(ed.keyEvents.last().isCtrlPressed)
        find("tab")
        assertEquals(KeyEvent.KEYCODE_TAB, ed.keyEvents.last().keyCode)
        find("pipe")
        assertTrue("$ed", ed.toString().endsWith("|"))
        assertTrue("$ed", "|" in ed.buffer.toString())
    }

    @Test fun `an arrow ends the word before the app gets it`() {
        haveKeys()
        open(text = "so ")
        type("teh")
        report { tap("left") }
        assertEquals("so te|h", ed.toString())
        assertEquals(-1, ed.composingStart)
        type("x")
        assertEquals("so tex|h", ed.toString())
    }

    // ---- Back

    @Test fun `Back closes one thing after the other and then it is the app's`() {
        haveKeys()
        open()
        fun disposition() = InputMethodService::class.java.getDeclaredField("mBackDisposition").apply { isAccessible = true }.getInt(ime)
        val isNew = Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN
        val resting = if (isNew) InputMethodService.BACK_DISPOSITION_ADJUST_NOTHING else InputMethodService.BACK_DISPOSITION_DEFAULT
        assertEquals(resting, disposition())
        sym()
        assertEquals(InputMethodService.BACK_DISPOSITION_DEFAULT, disposition())
        assertTrue(keys.press("back key"))
        assertFalse(ime.keys.isLineOpen)
        assertEquals(resting, disposition())
        keys.later(100)
        assertFalse(keys.press("back key"))
        assertTrue(ime.keys.isOn)
    }

    @Test fun `Back as a gesture is about the line while it is open, and else about the bar`() {
        /** Who wants Back from this window. */
        fun waiting(): List<OnBackInvokedCallback> {
            val dispatcher = ime.window!!.window!!.onBackInvokedDispatcher
            val all = dispatcher.javaClass.getDeclaredField("mCallbacks").apply { isAccessible = true }.get(dispatcher) as List<*>
            return all.map { (it as android.util.Pair<*, *>).first as OnBackInvokedCallback }
        }
        // It is in the manifest, but not in this one.
        ApplicationInfo::class.java.getMethod("setEnableOnBackInvokedCallback", Boolean::class.java).invoke(ime.applicationInfo, true)
        haveKeys()
        open(text = "so ")
        val before = waiting()
        sym()
        type("eu")
        assertEquals(before.size + 1, waiting().size)
        (waiting() - before.toSet()).single().onBackInvoked()
        assertFalse(ime.keys.isLineOpen)
        assertEquals("so |", ed.toString())
        assertTrue(ime.keys.isOn)
        assertEquals(before, waiting())
        sym()
        ime.onFinishInput()
        assertEquals(before, waiting())
        open()
        sym()
        ime.keys.empty(isHeld = true)
        assertEquals(before, waiting())
    }

    @Test fun `keys that come and go do not end the word`() {
        haveKeys()
        open()
        val views = ArrayList<View>()
        type("wor")
        val config = Configuration(ime.resources.configuration)
        ime.onConfigurationChanged(Configuration(config))
        val bar = ime.keys.bar
        for (i in 0..3) {
            val isThere = i % 2 == 0
            config.keyboard = if (isThere) Configuration.KEYBOARD_QWERTY else Configuration.KEYBOARD_NOKEYS
            config.hardKeyboardHidden = if (isThere) Configuration.HARDKEYBOARDHIDDEN_NO else Configuration.HARDKEYBOARDHIDDEN_YES
            config.keyboardHidden = config.hardKeyboardHidden
            config.navigation = if (isThere) Configuration.NAVIGATION_DPAD else Configuration.NAVIGATION_NONAV
            // Nothing was asked of the system, not even to look whether it is about more.
            val tracked = trackedConfiguration()
            ime.onConfigurationChanged(Configuration(config))
            assertEquals(tracked, trackedConfiguration())
            views += ime.keys.bar
            letter("kkkk"[i])
        }
        assertTrue(views.all { it === bar })
        assertEquals("Workkkk|", ed.toString())
        assertEquals("the word is still open", 0 to 7, ed.composingStart to ed.composingEnd)
        config.uiMode = config.uiMode xor Configuration.UI_MODE_NIGHT_MASK
        ime.onConfigurationChanged(Configuration(config))
        assertEquals("that is the system's", config.uiMode, trackedConfiguration()?.uiMode ?: config.uiMode)
    }

    /** What the system's own part of the service was last told. */
    private fun trackedConfiguration(): Configuration? {
        val tracker = InputMethodService::class.java.getDeclaredField("mConfigTracker").apply { isAccessible = true }.get(ime)
        return tracker.javaClass.getDeclaredField("mLastKnownConfig").apply { isAccessible = true }.get(tracker)?.let { Configuration(it as Configuration) }
    }

    // ---- Settings, safe mode and what goes wrong

    @Test fun `the settings are read with each field`() {
        haveKeys()
        FluxPrefs(app).setSymKey(KeyEvent.KEYCODE_CAPS_LOCK, 58)
        FluxPrefs(app).keySwipePercent = 150
        open(text = "so ")
        assertEquals(58, part<KeyDevice>("device").symKey)
        assertEquals(1.5f, part<PadSwipes>("swipes").reach)
        type("teh ")
        // Longer than usual, and still too short.
        keys.slide(-270f, 0f)
        assertEquals("so the |", ed.toString())
        assertTrue(FluxPrefs(app).keySurfaceSeen)
        keys.slide(-500f, 0f)
        assertEquals("so |", ed.toString())
    }

    @Test fun `plain letters in safe mode`() {
        val guard = Class.forName("dev.fluxkey.ime.CrashGuard")
        val guarded = guard.getDeclaredField("INSTANCE").get(null)
        val level = { to: Int ->
            guard.getDeclaredMethod("trip", Context::class.java, Int::class.java).apply { isAccessible = true }.invoke(guarded, app, to)
        }
        FluxPrefs(app).holdLetter = HoldLetter.SIGN
        level(CrashGuard.BASIC)
        try {
            stopService()
            startService()
            assertTrue(CrashGuard.basic)
            haveKeys()
            open(text = "so ")
            type("McDonald it ")
            assertEquals("so McDonald it |", ed.toString())
            sym()
            tap("back key")
            assertEquals("so McDonald it |", ed.toString())
        } finally {
            level(CrashGuard.NORMAL)
        }
    }

    @Test fun `the bar follows the theme and private fields say nothing`() {
        haveKeys()
        open(text = "so ")
        for (theme in listOf(2, 1, 0)) {
            FluxPrefs(app).themeId = theme
            ime.onConfigurationChanged(Configuration(ime.resources.configuration))
        }
        open(TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        type("teh ")
        assertEquals("teh |", ed.toString())
        assertEquals(emptyList<String>(), said())
        sym("n")
        assertEquals("teh |", ed.toString())
        open(field(TEXT, options = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING), "so ")
        repeat(3) { type("zorble ") }
        find("euro")
        ime.onFinishInputView(true)
        settle()
        assertEquals(emptyList<String>(), engine.brainInspector().learned.map { it.word })
        assertNull(LineChoices(FluxPrefs(app)).also { it.read() }.newest)
    }

    @Test fun `the app gets the key if something breaks`() {
        haveKeys()
        open(text = "so ")
        type("te")
        val router: KeyRouter = part("router")
        val moment = KeyRouter::class.java.getDeclaredField("moment").apply { isAccessible = true }
        val real = moment.get(router)
        moment.set(router, Proxy.newProxyInstance(javaClass.classLoader, arrayOf(KeyMoment::class.java)) { _, _, _ -> error("broken") })
        assertFalse(keys.press("h"))
        assertEquals("so teh|", ed.toString())
        assertEquals("the word was finished first", -1, ed.composingStart)
        moment.set(router, real)
        ime.onUpdateSelection(5, 5, 6, 6, -1, -1)
        type(" ok ")
        assertEquals("so teh ok |", ed.toString())
    }

    @Test fun `text from another app ends the word`() {
        haveKeys()
        open(text = "so ")
        type("te")
        assertFalse(ime.onKeyMultiple(KeyEvent.KEYCODE_UNKNOWN, 0, KeyEvent(SystemClock.uptimeMillis(), "x", 0, 0)))
        assertEquals(-1, BaseInputConnection.getComposingSpanStart(ed.buffer))
    }

    private companion object {
        const val TICK = 8L
        const val CHANGE = 12L
        const val DELETION = 18L
        const val BACK = 20L
    }
}
