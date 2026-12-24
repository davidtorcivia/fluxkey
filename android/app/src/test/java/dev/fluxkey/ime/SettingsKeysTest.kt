package dev.fluxkey.ime

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.hardware.input.InputManager
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.widget.SeekBar
import dev.fluxkey.ime.keys.HoldLetter
import dev.fluxkey.ime.keys.Recorder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowInputManager
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/** The page for real keys, on a phone with a nearly square screen. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = ELITE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsKeysTest {
    private val app = RuntimeEnvironment.getApplication()
    private val prefs = FluxPrefs(app)
    private var controller: ActivityController<SettingsActivity>? = null
    private val a get() = controller!!.get()
    private val picture get() = a.shownViews().filterIsInstance<KeysPicture>().single()

    @Before fun setUp() {
        needEngine()
        BrainStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        installKeyboard(enabled = true, current = true)
        plugIn(3, "keys", isExternal = false, type = InputDevice.KEYBOARD_TYPE_ALPHABETIC)
        prefs.realKeysUsed = true
        Recorder.current = null
    }

    @After fun tearDown() {
        finish()
        ShadowInputManager.reset()
        Recorder.current = null
        ValueAnimator::class.java.getMethod("setDurationScale", Float::class.java).invoke(null, 1f)
    }

    private fun finish() {
        controller?.pause()?.stop()?.destroy()
        controller = null
    }

    private fun start(vararg path: String) {
        controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        a.settle()
        path.forEach(a::tap)
        after(1000)
    }

    private fun restart() {
        val state = Bundle()
        controller!!.pause().stop().saveInstanceState(state).destroy()
        controller = Robolectric.buildActivity(SettingsActivity::class.java).setup(state)
        a.settle()
    }

    private fun after(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    private fun key(code: Int, scan: Int = 0, action: Int = KeyEvent.ACTION_DOWN): Boolean {
        val now = SystemClock.uptimeMillis()
        return a.dispatchKeyEvent(KeyEvent(now, now, action, code, 0, 0, 0, scan))
    }

    private fun press(code: Int, scan: Int = 0, ms: Long = 0) {
        val down = SystemClock.uptimeMillis()
        key(code, scan)
        SystemClock.sleep(ms)
        a.dispatchKeyEvent(KeyEvent(down, down + ms, KeyEvent.ACTION_UP, code, 0, 0, 0, scan))
        a.settle()
    }

    private fun type(n: Int) = repeat(n) { press(KeyEvent.KEYCODE_J, 36) }

    private fun touch(action: Int, x: Float, y: Float, source: Int = InputDevice.SOURCE_TOUCHPAD): Boolean {
        val now = SystemClock.uptimeMillis()
        val handled = a.dispatchGenericMotionEvent(MotionEvent.obtain(now, now, action, x, y, 0).apply { this.source = source })
        a.settle()
        return handled
    }

    private fun draw(): Bitmap = picture.run { Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { draw(Canvas(it)) } }

    private fun colorOf(label: String) = picture.run {
        val rect = keys.first { it.label == label }.rect
        draw().getPixel(rect.left.toInt() + 12, rect.centerY().toInt())
    }

    private fun file() = java.io.File(app.noBackupFilesDir, "keys.txt")

    /** `InputDevice.Builder` is there, but not for apps. */
    private fun plugIn(id: Int, name: String, isExternal: Boolean, type: Int, width: Float = 0f) {
        val builder = Class.forName("android.view.InputDevice\$Builder")
        val b = builder.getConstructor().newInstance()
        fun set(setter: String, vararg v: Any) = builder.methods.first { it.name == setter && it.parameterCount == v.size }.invoke(b, *v)
        val source = if (width > 0) InputDevice.SOURCE_TOUCHPAD else InputDevice.SOURCE_KEYBOARD
        set("setId", id)
        set("setName", name)
        set("setSources", source)
        set("setExternal", isExternal)
        set("setKeyboardType", type)
        set("setKeyCharacterMap", KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD))
        if (width > 0) set("addMotionRange", MotionEvent.AXIS_X, source, 0f, width, 0f, 0f, 0f)
        val device = builder.getMethod("build").invoke(b) as InputDevice
        shadowOf(app.getSystemService(Context.INPUT_SERVICE) as InputManager).addInputDevice(device)
    }

    private fun unplug() = shadowOf(app.getSystemService(Context.INPUT_SERVICE) as InputManager).removeInputDevice(3)

    // ---- The way there ----

    @Test fun `the page is only offered to who has real keys`() {
        unplug()
        prefs.realKeysUsed = false
        start()
        assertNull(a.find("Keys"))
        prefs.realKeysUsed = true
        finish()
        start("Keys")
        assertEquals("Keys", a.title.toString())
        a.tap("Back")
        assertEquals("FluxKey", a.title.toString())
        assertTrue("the picture went with the page", a.shownViews().none { it is KeysPicture })
    }

    @Test fun `a keyboard with letters is enough, built in or not`() {
        unplug()
        prefs.realKeysUsed = false
        assertFalse(hasRealKeys(prefs))
        plugIn(4, "gpio-keys", isExternal = false, type = InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC)
        assertFalse("volume keys are no keyboard", hasRealKeys(prefs))
        plugIn(5, "keys", isExternal = false, type = InputDevice.KEYBOARD_TYPE_ALPHABETIC)
        assertTrue(hasRealKeys(prefs))
    }

    @Test fun `the picture lies at the lower edge, and nothing is lost under it`() {
        for (window in listOf(ELITE, "w480dp-h432dp-land-xhdpi", "w411dp-h914dp-port-xhdpi", "w914dp-h411dp-land-xhdpi", "w800dp-h1280dp-xhdpi")) {
            RuntimeEnvironment.setQualifiers(window)
            prefs.keySurfaceSeen = true
            start("Keys")
            val at = IntArray(2).also(picture::getLocationInWindow)
            assertEquals(window, a.window.decorView.height, at[1] + picture.height)
            val page = a.shownViews().filterIsInstance<PageScroll>().last()
            page.scrollTo(0, 100_000)
            after(50)
            val last = IntArray(2).also(a.find("Record 20 sentences")!!::getLocationInWindow)[1] + a.find("Record 20 sentences")!!.height
            assertTrue("$window: $last under ${at[1]}", last <= at[1] || at[0] + picture.width <= IntArray(2).also(page::getLocationInWindow)[0] + 1)
            finish()
        }
    }

    @Test fun `a keyboard with a cable is not shown as one it is not, and offers what it can`() {
        unplug()
        plugIn(9, "Desk", isExternal = true, type = InputDevice.KEYBOARD_TYPE_ALPHABETIC)
        prefs.keySurfaceSeen = true
        start("Keys")
        assertTrue("a picture of other keys", a.shownViews().none { it is KeysPicture })
        for (name in listOf("Hold a letter", "Swipe length", "Record 20 sentences")) assertNull(name, a.find(name))
        assertTrue(a.shownText(), "Right Alt" in a.shownText())
        press(KeyEvent.KEYCODE_B, 48)
        a.tap("Sym key")
        press(403, 251)
        assertEquals(251, prefs.symKey)
        assertTrue(a.shownText(), "Fn" in a.shownText() && "Right Alt" !in a.shownText())
    }

    @Test fun `the ways to speak and to find signs are those of the keys that are there`() {
        start("Voice typing")
        assertTrue("Hold Sym and Space, and speak." in a.shownText())
        finish()
        start("Gestures")
        val rows = a.shownText().lines()
        assertEquals(listOf("Sym", "Find signs and emoji", "Hold Sym and Space", "Speak", "Alt and Backspace", "Delete a word", "Hold the empty bar", "Keyboard on the screen"),
            rows.dropWhile { it != "Sym" }.take(8))
        for (name in listOf("Hold 123", "Hold shift", "Hold return")) assertNull(name, a.find(name))
        assertNotNull(a.find("Swipe up"))
        a.tap("Swipe down")
        finish()
        unplug()
        for (isPluggedIn in listOf(false, true)) {
            if (isPluggedIn) plugIn(9, "Desk", isExternal = true, type = InputDevice.KEYBOARD_TYPE_ALPHABETIC)
            start("Voice typing")
            assertTrue("Hold the emoji key and speak." in a.shownText())
            finish()
            start("Gestures")
            assertNull(a.find("Sym"))
            for (name in listOf("Hold 123", "Hold shift", "Hold return")) assertNotNull(name, a.find(name))
            finish()
        }
    }

    @Test fun `it comes along when the themes were open before`() {
        start("Theme")
        a.tap("Back")
        after(1000)
        a.tap("Keys")
        after(1000)
        assertEquals(0f, (picture.parent as View).translationY, 0f)
        assertNotNull(a.stage.onMoved)
        a.tap("Back")
        after(1000)
        assertNull(a.stage.onMoved)
    }

    // ---- The settings ----

    @Test fun `it starts with capitals, Sym and the usual swipe`() {
        assertEquals(HoldLetter.CAPITAL, prefs.holdLetter)
        assertEquals(0, prefs.symKey)
        assertEquals(100, prefs.keySwipePercent)
        prefs.keySwipePercent = 1000
        assertEquals(180, prefs.keySwipePercent)
        app.getSharedPreferences("fluxkey_prefs", 0).edit().putInt("hold_letter", 9).commit()
        assertEquals(HoldLetter.CAPITAL, prefs.holdLetter)
    }

    @Test fun `holding a letter is chosen on three keys`() {
        start("Keys")
        assertTrue("Capital" in a.shownText())
        for ((name, what) in listOf("Printed sign" to HoldLetter.SIGN, "Nothing" to HoldLetter.NOTHING, "Capital" to HoldLetter.CAPITAL)) {
            a.tap(name)
            assertEquals(what, prefs.holdLetter)
            assertTrue(name in a.shownText())
        }
    }

    @Test fun `the Sym key is the next one pressed`() {
        start("Keys")
        a.tap("Sym key")
        assertTrue("Press it" in a.shownText())
        press(403, 251)
        assertEquals(403 to 251, prefs.symKeyCode to prefs.symKeyScan)
        assertEquals(251, prefs.symKey)
        assertTrue("Fn" in a.shownText())
        assertFalse("Press it" in a.shownText())
        press(KeyEvent.KEYCODE_SYM, 253)
        assertEquals("only while it is asked for", 251, prefs.symKey)
        a.tap("Sym key")
        press(KeyEvent.KEYCODE_CTRL_LEFT)
        assertEquals("a key without a scan code", -KeyEvent.KEYCODE_CTRL_LEFT, prefs.symKey)
        assertEquals("Left ctrl", keyName("KEYCODE_CTRL_LEFT"))
        assertEquals("Key 403", keyName("403"))
    }

    @Test fun `a key that is needed cannot become Sym`() {
        start("Keys")
        a.tap("Sym key")
        val needed = listOf(
            KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_5, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_TAB,
            KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT, KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_DPAD_DOWN,
        )
        for (code in needed) {
            press(code)
            assertEquals(KeyEvent.keyCodeToString(code), 0, prefs.symKeyCode)
        }
        @Suppress("DEPRECATION") a.onBackPressed()
        assertEquals("Back only ends the question", "Keys", a.title.toString())
        assertFalse("Press it" in a.shownText())
        press(403, 251)
        assertEquals(0, prefs.symKeyCode)
    }

    @Test fun `how long a swipe is can be set once a thumb was felt`() {
        start("Keys")
        assertNull(a.find("Swipe length"))
        assertFalse("a mouse is no thumb on the keys", touch(MotionEvent.ACTION_HOVER_MOVE, 5f, 5f, InputDevice.SOURCE_MOUSE))
        assertNull(a.find("Swipe length"))
        assertTrue(touch(MotionEvent.ACTION_DOWN, 300f, 300f))
        val bar = a.find("Swipe length") as SeekBar
        assertTrue(prefs.keySurfaceSeen)
        val args = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 0f) }
        assertTrue(bar.performAccessibilityAction(AccessibilityAction.ACTION_SET_PROGRESS.id, args))
        assertEquals(60, prefs.keySwipePercent)
        assertTrue("Short" in a.shownText())
    }

    @Test fun `the usual swipe is in the middle, and one that was longer stays until the slider is moved`() {
        prefs.keySurfaceSeen = true
        start("Keys")
        fun bar() = a.find("Swipe length") as SeekBar
        assertEquals(bar().max, bar().progress * 2)
        assertTrue("Medium" in a.shownText())
        finish()
        prefs.keySwipePercent = 170
        start("Keys")
        assertEquals(170, prefs.keySwipePercent)
        assertEquals(bar().max, bar().progress)
        assertTrue("Long" in a.shownText())
        bar().performAccessibilityAction(AccessibilityAction.ACTION_SET_PROGRESS.id, Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 60f) })
        assertEquals(120, prefs.keySwipePercent)
        assertTrue("Long" in a.shownText())
    }

    // ---- The picture ----

    @Test fun `a key lights up while it is down, whatever the phone calls it`() {
        start("Keys")
        val dark = colorOf("E")
        key(KeyEvent.KEYCODE_UNKNOWN, 18)
        assertTrue(colorOf("E") != dark)
        assertEquals(dark, colorOf("R"))
        after(2000)
        assertTrue("as long as it is held", colorOf("E") != dark)
        key(KeyEvent.KEYCODE_UNKNOWN, 18, KeyEvent.ACTION_UP)
        after(1000)
        assertEquals(dark, colorOf("E"))
    }

    @Test fun `nothing stays lit when the window loses the focus`() {
        start("Keys")
        val dark = colorOf("E")
        key(KeyEvent.KEYCODE_E, 18)
        a.onWindowFocusChanged(false)
        assertEquals(dark, colorOf("E"))
    }

    @Test fun `the thumb leaves a trail that goes away`() {
        prefs.keySurfaceSeen = true
        start("Keys")
        val before = draw()
        touch(MotionEvent.ACTION_DOWN, 200f, 300f)
        repeat(10) {
            SystemClock.sleep(8)
            touch(MotionEvent.ACTION_MOVE, 220f + it * 30, 300f)
        }
        assertFalse(before.sameAs(draw()))
        touch(MotionEvent.ACTION_UP, 500f, 300f)
        after(1000)
        assertTrue(before.sameAs(draw()))
    }

    @Test fun `every key of the row is as wide as the next, and none is twice there`() {
        val keys = HardKey.all()
        assertEquals(keys.size, keys.map { it.scan }.toSet().size)
        for (row in 0..3) assertEquals((0..9).toList(), keys.filter { it.row == row }.flatMap { k -> (k.column until k.column + k.span).toList() }.sorted())
    }

    @Test fun `the signs on the keys are those that Alt writes`() {
        start("Keys")
        assertEquals("0123()_-+@*456/:#'\"789?!,.", picture.keys.filter { it.isLetter }.joinToString("", transform = picture::signOf))
        assertEquals("", picture.signOf(picture.find(KeyEvent.KEYCODE_SPACE, 57)!!))
    }

    @Test fun `trying keys leaves the page where it is`() {
        start("Keys")
        assertTrue(key(KeyEvent.KEYCODE_SPACE, 57))
        assertTrue(key(KeyEvent.KEYCODE_Q, 16))
        assertFalse(key(KeyEvent.KEYCODE_VOLUME_UP))
        assertEquals("Keys", a.title.toString())
    }

    // ---- Recording ----

    @Test fun `nothing is recorded unless the user started it`() {
        start("Keys")
        type(5)
        assertNull(Recorder.current)
        assertFalse(file().exists())
        a.tap("Record 20 sentences")
        assertNotNull(Recorder.current)
        assertTrue(Recorder.SENTENCES[0] in a.shownText() && "1 of 20" in a.shownText())
        val recorder = Recorder.current!!
        @Suppress("DEPRECATION") a.onBackPressed()
        assertNull(Recorder.current)
        assertEquals("Keys", a.title.toString())
        val length = recorder.text().length
        type(5)
        assertEquals(length, recorder.text().length)
        a.settle()
        assertFalse("not a single sentence: nothing worth keeping", file().exists())
        assertNotNull(a.find("Record 20 sentences"))
    }

    @Test fun `all sentences, the other keys, and a file at the end`() {
        start("Keys", "Record 20 sentences")
        for (i in 1..20) {
            assertTrue("$i of 20" in a.shownText())
            assertNull(a.find("Done"))
            type(2)
            touch(MotionEvent.ACTION_DOWN, 100f, 100f)
            press(KeyEvent.KEYCODE_ENTER, 28)
        }
        val sym = picture.find(KeyEvent.KEYCODE_SYM, 253)!!
        assertTrue("Hold each outlined key for a second." in a.shownText())
        assertTrue(picture.asked(sym))
        press(KeyEvent.KEYCODE_SYM, 253)
        assertTrue("a short press is not what is missing", picture.asked(sym))
        press(KeyEvent.KEYCODE_SYM, 253, ms = 600)
        assertFalse(picture.asked(sym))
        assertFalse("nobody has to press Home", picture.asked(picture.find(KeyEvent.KEYCODE_HOME, 102)!!))
        assertFalse("That is all." in a.shownText())
        for (key in picture.keys.filter(picture.asked)) press(key.code, key.scan, ms = 600)
        assertTrue("That is all." in a.shownText())
        assertNotNull(a.find("Done"))
        a.tap("Done")
        assertNull(Recorder.current)
        val text = file().readText()
        assertEquals(21, text.lines().count { it.startsWith("sentence ") })
        assertEquals(20, text.lines().count { Regex("b \\d.*").matches(it) })
        assertTrue(" 63 scan 253" in text)
        assertNotNull(a.find("Save recording"))
        assertNull(a.find("Record 20 sentences"))
    }

    @Test fun `it is written where the user wants it`() {
        Recorder.save(app, "what the keys said\n")
        start("Keys", "Save recording")
        val asked = shadowOf(a).nextStartedActivityForResult
        assertEquals("fluxkey-keys.txt", asked.intent.getStringExtra(android.content.Intent.EXTRA_TITLE))
        val uri = Uri.parse("content://files/keys")
        val out = ByteArrayOutputStream()
        shadowOf(app.contentResolver).registerOutputStream(uri, out)
        a.picked(asked.requestCode, uri)
        assertEquals("what the keys said\n", out.toString())
        assertNotNull(a.find("Recording saved"))
    }

    @Test fun `deleting it can be undone until the message is gone`() {
        Recorder.save(app, "x")
        start("Keys", "Delete recording")
        assertNotNull(a.find("Record 20 sentences"))
        a.tap("Undo")
        assertNotNull(a.find("Save recording"))
        after(20_000)
        assertTrue(file().exists())
        a.tap("Delete recording")
        after(20_000)
        assertFalse(file().exists())
    }

    @Test fun `a new recording is not deleted with the old one`() {
        Recorder.save(app, "old")
        start("Keys", "Delete recording")
        a.tap("Record 20 sentences")
        assertNull("the message is gone", a.find("Undo"))
        assertFalse(file().exists())
        type(3)
        press(KeyEvent.KEYCODE_ENTER, 28)
        @Suppress("DEPRECATION") a.onBackPressed()
        a.settle()
        after(20_000)
        assertTrue(file().exists())
        assertFalse("old" == file().readText())
        assertNotNull(a.find("Save recording"))
    }

    @Test fun `a recording that was left ends by itself`() {
        for (isReopened in listOf(true, false)) {
            start("Keys", "Record 20 sentences")
            type(3)
            press(KeyEvent.KEYCODE_ENTER, 28)
            val recorder = Recorder.current!!
            if (isReopened) controller!!.pause().stop().destroy() else a.onWindowFocusChanged(false)
            after(2 * 60_000)
            if (isReopened) start("Keys") else a.onWindowFocusChanged(true)
            assertTrue("back soon: it goes on", Recorder.current === recorder)
            if (isReopened) controller!!.pause().stop().destroy() else a.onWindowFocusChanged(false)
            after(24 * 3600_000L)
            if (isReopened) start("Keys") else a.onWindowFocusChanged(true)
            a.settle()
            assertNull(Recorder.current)
            val length = recorder.text().length
            type(2)
            assertEquals(length, recorder.text().length)
            assertFalse("2 of 20" in a.shownText())
            if (isReopened) assertTrue("what was done is kept", file().exists())
            finish()
            file().delete()
        }
    }

    /** The first key after a pause turns the light under the keys on, and that is another configuration. */
    @Test fun `it goes on after a restart of the activity`() {
        start("Keys", "Record 20 sentences")
        type(3)
        press(KeyEvent.KEYCODE_ENTER, 28)
        type(4)
        restart()
        assertEquals("Keys", a.title.toString())
        assertTrue("2 of 20" in a.shownText())
        assertEquals(4, Recorder.current!!.typed)
        type(1)
        assertEquals(5, Recorder.current!!.typed)
    }

    @Test fun `leaving for good ends it, and what is done is kept`() {
        start("Keys", "Record 20 sentences")
        type(3)
        press(KeyEvent.KEYCODE_ENTER, 28)
        a.finish()
        controller!!.pause()
        a.settle()
        assertNull(Recorder.current)
        assertTrue(file().exists())
    }

    @Test fun `the file says what the phone has, but not whose keyboard it is`() {
        plugIn(5, "touchPad", isExternal = false, type = InputDevice.KEYBOARD_TYPE_NONE, width = 1079f)
        plugIn(6, "Desk of someone", isExternal = true, type = InputDevice.KEYBOARD_TYPE_ALPHABETIC)
        val about = Recorder.about(app)
        assertTrue(about, "device 5 touchPad" in about && "range 5 AXIS_X source 0x100008 from 0.0 to 1079.0" in about)
        assertTrue(about, "device 6 external" in about && "someone" !in about)
    }

    @Test fun `the page works in any window and theme, also while recording`() {
        for (window in listOf("w320dp-h470dp-mdpi", "w411dp-h180dp-xhdpi", "w120dp-h700dp-xhdpi", "w60dp-h60dp-xhdpi", "w432dp-h480dp-land-xhdpi")) for (scale in listOf(1f, 0f)) {
            RuntimeEnvironment.setQualifiers(window)
            ValueAnimator::class.java.getMethod("setDurationScale", Float::class.java).invoke(null, scale)
            prefs.themeId = (prefs.themeId + 1) % FluxThemes.ALL.size
            start("Keys")
            press(KeyEvent.KEYCODE_P, 25)
            touch(MotionEvent.ACTION_DOWN, 1f, 1f)
            a.tap("Record 20 sentences")
            type(1)
            draw()
            finish()
            Recorder.current = null
        }
    }
}

private const val ELITE = "w432dp-h480dp-port-notnight-xhdpi"
