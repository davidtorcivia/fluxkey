package dev.fluxkey.ime.keys

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Insets
import android.graphics.Rect
import android.graphics.RectF
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.RoundedCorner
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowMetrics
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import dev.fluxkey.ime.FluxThemes
import dev.fluxkey.ime.Palette
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class KeysBarTest {
    /** The window of the keyboard: counts what is asked of it, and hears what is spoken. */
    private class Window(context: Context) : FrameLayout(context) {
        var invalidations = 0
        val events = ArrayList<AccessibilityEvent>()

        override fun onDescendantInvalidated(child: View, target: View) {
            invalidations++
            super.onDescendantInvalidated(child, target)
        }

        @Deprecated("Deprecated in Java")
        override fun invalidateChildInParent(location: IntArray, dirty: android.graphics.Rect) =
            super.invalidateChildInParent(location, dirty).also { invalidations++ }

        override fun requestSendAccessibilityEvent(child: View, event: AccessibilityEvent): Boolean {
            events += event
            return true
        }
    }

    private val done = ArrayList<String>()
    private var onChoice: (Int) -> Unit = {}

    /** What Swipe Up would take back. */
    private var newest: Act? = Act(Act.Kind.CORRECTION, "", "teh", "the", 0L)
    private val taps = object : BarTaps {
        override fun choice(index: Int) {
            done += "choice $index"
            onChoice(index)
        }
        override fun nextWord(word: String) { done += "next $word" }
        override fun takeBack() { done += "back" }
        override fun newest() = newest
        override fun takesBack(act: Act) = act === newest
        override fun result(index: Int) { done += "result $index" }
        override fun fault() { done += "fault" }
        override fun empty(isHeld: Boolean) { done += if (isHeld) "empty held" else "empty" }
    }
    private lateinit var window: Window
    private lateinit var signs: KeysSigns
    private val bar get() = signs.bar
    private var density = 1f
    private var high = 0

    private fun start(size: String = ELITE, reader: Boolean = false, laidOut: Boolean = true) {
        RuntimeEnvironment.setQualifiers(size)
        // Frames take their time.
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        shadowOf(activity.getSystemService(AccessibilityManager::class.java)).apply {
            setEnabled(reader)
            setTouchExplorationEnabled(reader)
        }
        density = activity.resources.displayMetrics.density
        high = activity.resources.displayMetrics.heightPixels
        signs = KeysSigns(activity, FluxThemes.byId(0), taps)
        window = Window(activity)
        window.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        activity.setContentView(window)
        if (laidOut) wait(300)
    }

    /** Returns the heights the app saw meanwhile, each once. */
    private fun wait(ms: Long): List<Int> {
        val seen = arrayListOf(bar.height)
        val until = SystemClock.uptimeMillis() + ms
        while (SystemClock.uptimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(8, TimeUnit.MILLISECONDS)
            draw()
            if (bar.height != seen.last()) seen += bar.height
        }
        return seen
    }

    private fun draw() {
        if (bar.width <= 0 || bar.height <= 0) return
        val picture = Bitmap.createBitmap(bar.width, bar.height, Bitmap.Config.ARGB_8888)
        bar.draw(Canvas(picture))
        picture.recycle()
    }

    private fun dp(value: Float) = (value * density + 0.5f).toInt()
    private fun shown() = bar.line.words.map { it.text }
    private fun found(vararg labels: String) = labels.map { LineResult(it, it) }
    private fun open(typed: String = "", results: List<LineResult> = EMOJI, chosen: Int = 0) = signs.line(LineState(typed, results, chosen))

    private fun touch(action: Int, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        MotionEvent.obtain(now, now, action, x, y, 0).also(bar::dispatchTouchEvent).recycle()
    }

    private fun middleOf(target: Int) = RectF().also { assertTrue("nothing at $target", bar.cellOf(target, it)) }

    private fun tap(target: Int) = middleOf(target).let {
        touch(MotionEvent.ACTION_DOWN, it.centerX(), it.centerY())
        touch(MotionEvent.ACTION_UP, it.centerX(), it.centerY())
    }

    private fun insets(bottom: Int, side: Int = 0, corner: Int = 0, buttons: Int = 0) = WindowInsets.Builder()
        .setInsets(WindowInsets.Type.navigationBars(), Insets.of(side, 0, 0, bottom))
        .setInsets(WindowInsets.Type.captionBar(), Insets.of(0, 0, 0, buttons))
        .setRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT, RoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT, corner, corner, high - corner))
        .build()

    private fun animatorScale(scale: Float) = ValueAnimator::class.java.getMethod("setDurationScale", Float::class.java).invoke(null, scale)

    @After fun animatorsAgain() {
        ShadowChoreographer.setPaused(false)
        animatorScale(1f)
    }

    // ---- Size ----

    @Test fun `a swipe to another app that starts on the bar is no tap on it`() {
        start()
        val y = bar.height - 4f
        touch(MotionEvent.ACTION_DOWN, 200f, y)
        touch(MotionEvent.ACTION_MOVE, 200f, y - 20 * density)
        touch(MotionEvent.ACTION_UP, 200f, y - 20 * density)
        assertEquals(emptyList<String>(), done)
        touch(MotionEvent.ACTION_DOWN, 200f, y)
        touch(MotionEvent.ACTION_UP, 200f, y - 2 * density)
        assertEquals(listOf("empty"), done)
        done.clear()
        bar.dispatchApplyWindowInsets(insets((24 * density).toInt()))
        wait(300)
        signs.choices(listOf("the", "then", "they"))
        wait(300)
        val word = RectF().also { assertTrue(bar.cellOf(1, it)) }
        for ((dx, dy) in listOf(0f to -12f, 0f to -40f, 0f to -200f, 20f to 0f)) {
            touch(MotionEvent.ACTION_DOWN, word.centerX(), bar.height - 4f)
            touch(MotionEvent.ACTION_MOVE, word.centerX() + dx * density, bar.height - 4f + dy * density)
            touch(MotionEvent.ACTION_UP, word.centerX() + dx * density, bar.height - 4f + dy * density)
            assertEquals("$dx $dy", emptyList<String>(), done)
        }
        tap(1)
        assertEquals(1, done.size)
    }

    @Test fun `it is thin at rest and grows for the line and the page`() {
        start()
        assertEquals(dp(24f), bar.height)
        open()
        wait(400)
        assertEquals(dp(112f), bar.height)
        assertTrue(bar.height < high / 4)
        signs.page = View(bar.context)
        signs.isPageOpen = true
        wait(400)
        assertEquals(dp(172f), bar.height)
        assertEquals(bar.height, signs.page!!.height)
        assertEquals(View.VISIBLE, signs.page!!.visibility)
        // The line is still open under the page.
        signs.isPageOpen = false
        wait(400)
        assertEquals(BarForm.OPEN, bar.form)
        assertEquals(View.GONE, signs.page!!.visibility)
        signs.line(null)
        wait(400)
        assertEquals(dp(24f), bar.height)
        assertNull(bar.state)
    }

    @Test fun `the app moves once, at the start of growing and at the end of closing`() {
        start()
        val low = bar.height
        open()
        val seen = wait(48)
        assertEquals(dp(112f), bar.height)
        assertEquals(2, seen.size)
        assertTrue("${bar.edge}", bar.edge < bar.height)
        assertEquals(1, wait(400).size)
        assertEquals(bar.height.toFloat(), bar.edge, 0f)
        signs.line(null)
        assertEquals(listOf(dp(112f)), wait(100))
        assertTrue("${bar.edge}", bar.edge < dp(112f))
        assertEquals(listOf(dp(112f), low), wait(400))
        assertEquals(low.toFloat(), bar.edge, 0f)
    }

    @Test fun `a change of mind goes on from where it is`() {
        start()
        open()
        wait(80)
        val half = bar.edge
        assertTrue("$half", half > dp(30f) && half < dp(112f))
        signs.line(null)
        wait(16)
        assertTrue("${bar.edge}", bar.edge <= half)
        val before = bar.edge
        open()
        assertEquals(1, wait(16).size)
        assertTrue("${bar.edge}", bar.edge >= before)
        assertEquals(1, wait(400).size)
        assertEquals(dp(112f), bar.height)
        // Closed in the same moment it stays as it is.
        signs.line(null)
        wait(400)
        open()
        signs.line(null)
        wait(400)
        assertEquals(dp(24f), bar.height)
    }

    @Test fun `without animations it is there at once`() {
        start()
        animatorScale(0f)
        open()
        assertEquals(dp(112f).toFloat(), bar.edge, 0f)
        assertEquals(2, wait(16).size)
        signs.line(null)
        assertEquals(dp(24f).toFloat(), bar.edge, 0f)
        assertEquals(2, wait(16).size)
    }

    @Test fun `what the system needs below comes on top of it`() {
        start()
        val low = bar.height
        bar.dispatchApplyWindowInsets(insets(60))
        wait(50)
        assertEquals(low + 60, bar.height)
        assertTrue(middleOfWord("word").bottom <= bar.height - 60)
        open()
        wait(400)
        assertTrue("${bar.height}", bar.height <= high / 4)
        assertTrue(bar.targets().all { middleOf(it).bottom <= bar.height - 60 })
    }

    @Test fun `after a turn it asks the screen, which knows more than the window is told`() {
        start()
        val low = bar.height
        var ofScreen = insets(60)
        val screen = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(WindowManager::class.java)) { _, method, _ ->
            check(method.name == "getCurrentWindowMetrics") { method.name }
            WindowMetrics(Rect(0, 0, bar.width, high), ofScreen)
        }
        window.removeView(bar)
        signs.createBar(object : ContextWrapper(window.context) {
            override fun getSystemService(name: String) = if (name == Context.WINDOW_SERVICE) screen else super.getSystemService(name)
        })
        window.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        bar.dispatchApplyWindowInsets(insets(0))
        assertEquals(listOf(low + 60), wait(100).filter { it > 0 }.distinct())
        assertTrue(middleOfWord("word").bottom <= bar.height - 60)
        ofScreen = insets(0, side = 90)
        bar.dispatchApplyWindowInsets(insets(0, side = 90))
        open()
        wait(400)
        assertEquals(dp(112f), bar.height)
        assertTrue(middleOf(KeysBar.RESULT + 8).left >= 90)
    }

    @Test fun `nothing lies under the buttons that the system draws over a keyboard`() {
        start()
        bar.dispatchApplyWindowInsets(insets(dp(24f)))
        wait(50)
        val low = bar.height
        signs.choices(List(12) { "possibility$it" })
        assertTrue(middleOf(0).left < dp(78f))
        bar.dispatchApplyWindowInsets(insets(dp(24f), buttons = dp(48f)))
        wait(50)
        assertEquals("at rest it is as thin as before", low, bar.height)
        assertTrue(bar.targets().all { middleOf(it).left >= dp(78f) && middleOf(it).right <= bar.width - dp(78f) })
        signs.settle()
        open()
        val seen = wait(400)
        assertEquals("$seen", 2, seen.size)
        assertEquals(16, bar.targets().size)
        assertTrue(bar.targets().all { middleOf(it).bottom <= bar.height - dp(48f) })
        signs.page = View(bar.context)
        signs.isPageOpen = true
        wait(400)
        assertEquals(bar.height - dp(48f), signs.page!!.bottom)
        assertEquals(dp(172f), signs.page!!.height)
        signs.isPageOpen = false
        signs.line(null)
        wait(400)
        assertEquals(low, bar.height)
        // Three buttons below the keyboard are higher, and then there are none over it.
        bar.dispatchApplyWindowInsets(insets(dp(48f)))
        signs.choices(List(12) { "possibility$it" })
        wait(50)
        assertTrue(middleOf(0).left < dp(78f))
    }

    private fun middleOfWord(word: String): RectF {
        signs.tookBack(word)
        return middleOf(0)
    }

    @Test fun `nothing lies in a round corner or under a bar at the side`() {
        start()
        open()
        wait(400)
        val before = middleOf(KeysBar.RESULT + 8).left
        bar.dispatchApplyWindowInsets(insets(0, corner = dp(44f)))
        wait(50)
        val cell = middleOf(KeysBar.RESULT + 8)
        assertTrue("$before ${cell.left}", cell.left > before + dp(6f))
        assertEquals(cell.left, bar.width - middleOf(KeysBar.RESULT + 15).right, 1f)
        bar.dispatchApplyWindowInsets(insets(0, side = 90))
        wait(50)
        assertTrue(middleOf(KeysBar.RESULT + 8).left >= 90)
    }

    @Test fun `it works at every size`() {
        for (size in listOf(
            "w320dp-h480dp-port-notnight-mdpi", "w480dp-h432dp-land-notnight-400dpi", "w900dp-h400dp-land-notnight-xhdpi",
            "w700dp-h360dp-land-notnight-xhdpi", "w600dp-h900dp-port-notnight-xhdpi", "w220dp-h220dp-notnight-hdpi",
        )) {
            start(size)
            signs.changed("tomorrow ".repeat(30), "tomorow ".repeat(40))
            wait(200)
            assertEquals(size, listOf(0, 1), bar.targets())
            assertInside(size)
            signs.choices(List(12) { "possibility$it" })
            wait(200)
            assertInside(size)
            open("a long name for a sign that nobody types", EMOJI)
            wait(400)
            assertEquals(size, if (size.startsWith("w220")) 12 else 16, bar.targets().size)
            assertInside(size)
            open("sig", found("Best regards, and see you soon", "→", "on my way", "¯\\_(ツ)_/¯", "🧑‍🚒", "x".repeat(200)), 5)
            wait(50)
            assertTrue(size, bar.targets().contains(KeysBar.RESULT + 5))
            assertInside(size)
        }
        start("w900dp-h400dp-land-notnight-xhdpi")
        open()
        wait(400)
        assertEquals("one row", 1, bar.targets().map { middleOf(it).top }.distinct().size)
        assertTrue(bar.height < high / 4)
    }

    private fun assertInside(what: String) {
        val places = bar.targets().map { RectF(middleOf(it)) }
        for ((i, a) in places.withIndex()) {
            assertTrue("$what $a", a.left >= 0 && a.right <= bar.width + 0.5f && a.top >= 0 && a.bottom <= bar.height + 0.5f)
            for (b in places.drop(i + 1)) assertFalse("$what $a $b", RectF(a).apply { inset(1f, 1f) }.intersect(b))
        }
    }

    @Test fun `it can be used before it was ever laid out, and in no room at all`() {
        start(laidOut = false)
        signs.changed("the", "teh")
        signs.waiting(KeyMark.ALT, true)
        open("a")
        signs.page = View(bar.context)
        signs.isPageOpen = true
        signs.isPageOpen = false
        touch(MotionEvent.ACTION_DOWN, 3f, 3f)
        touch(MotionEvent.ACTION_UP, 3f, 3f)
        bar.draw(Canvas(Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888)))
        for ((w, h) in listOf(0 to 0, 1 to 1, 40 to 10, 1080 to 0)) {
            bar.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            bar.layout(0, 0, w, h)
            bar.draw(Canvas(Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888)))
        }
        signs.finishField()
    }

    @Test fun `a new view shows what the old one did`() {
        start()
        signs.waiting(KeyMark.SHIFT, true)
        signs.changed("the", "teh")
        signs.page = View(bar.context)
        open("fi")
        wait(400)
        val old = bar
        val new = signs.createBar(bar.context)
        assertTrue(new !== old && signs.bar === new)
        assertEquals(BarForm.OPEN, new.form)
        assertEquals("fi", new.state!!.typed)
        assertEquals(KeyMark.SHIFT, new.mark)
        assertEquals(new, signs.page!!.parent)
        assertEquals(listOf("the", "teh"), shown())
        (old.parent as ViewGroup).removeView(old)
        wait(50)
    }

    // ---- What is shown, and how long ----

    @Test fun `one thing at a time, and the most important one`() {
        start()
        signs.nextWord("tomorrow")
        wait(KeysSigns.GUESS_MS + 50)
        assertEquals(listOf("tomorrow"), shown())
        signs.changed("the", "teh")
        assertEquals(listOf("the", "teh"), shown())
        signs.nextWord("end")
        signs.fault("Allow the microphone")
        assertEquals(listOf("Allow the microphone"), shown())
        wait(KeysSigns.CHANGED_MS - 200)
        assertEquals(listOf("Allow the microphone"), shown())
        signs.changed("our", "ouy")
        signs.nextWord("house")
        wait(KeysSigns.FAULT_MS - KeysSigns.CHANGED_MS + 300)
        assertEquals(listOf("our", "ouy"), shown())
        wait(KeysSigns.CHANGED_MS)
        assertEquals(listOf("house"), shown())
        // The guess has no time of its own.
        wait(20_000)
        assertEquals(listOf("house"), shown())
        signs.clear()
        assertTrue(shown().isEmpty())
    }

    @Test fun `the next letter ends all but a changed word and a fault`() {
        start()
        signs.choices(listOf("our", "out"))
        signs.clear()
        assertTrue(shown().isEmpty())
        signs.deleted("this ")
        assertEquals(listOf("this"), shown())
        signs.clear()
        assertTrue(shown().isEmpty())
        signs.changed("the", "teh")
        signs.clear()
        assertEquals(listOf("the", "teh"), shown())
        signs.settle()
        assertTrue(shown().isEmpty())
        signs.fault("Allow the microphone")
        signs.clear()
        assertEquals(listOf("Allow the microphone"), shown())
        wait(KeysSigns.FAULT_MS + 50)
        assertTrue(shown().isEmpty())
    }

    @Test fun `a fast typist sees no guess and no waiting key`() {
        start()
        repeat(6) {
            signs.nextWord("word")
            signs.waiting(KeyMark.SHIFT, false)
            wait(150)
            assertTrue(shown().isEmpty())
            assertNull(bar.mark)
            signs.waiting(null, false)
            signs.clear()
            wait(150)
            assertTrue(shown().isEmpty())
            assertNull(bar.mark)
        }
        signs.waiting(KeyMark.SHIFT, false)
        wait(KeysSigns.MARK_MS + 20)
        assertEquals(KeyMark.SHIFT, bar.mark)
        signs.waiting(KeyMark.SHIFT, true)
        signs.clear()
        wait(10_000)
        assertEquals(KeyMark.SHIFT, bar.mark)
        signs.waiting(null, false)
        assertNull(bar.mark)
    }

    @Test fun `a fault that comes under the line or the page is seen when they are gone`() {
        start()
        signs.page = View(bar.context)
        signs.isPageOpen = true
        signs.fault("Allow the microphone")
        wait(KeysSigns.FAULT_MS + 500)
        signs.isPageOpen = false
        open("a")
        wait(KeysSigns.FAULT_MS + 500)
        assertEquals(BarForm.OPEN, bar.form)
        signs.line(null)
        wait(KeysSigns.FAULT_MS - 500)
        assertEquals(listOf("Allow the microphone"), shown())
        wait(600)
        assertTrue(shown().isEmpty())
    }

    @Test fun `on a low screen the page takes no more than it needs`() {
        start("w640dp-h320dp-land-notnight-xhdpi")
        signs.page = View(bar.context)
        signs.isPageOpen = true
        wait(400)
        assertTrue("${bar.height} of $high", bar.height < high / 2)
        assertEquals(bar.height, signs.page!!.height)
    }

    @Test fun `bar and page have one ground, and everything on it can be read`() {
        for (theme in listOf("+night", "+notnight").flatMap { light ->
            RuntimeEnvironment.setQualifiers(light)
            FluxThemes.ALL.indices.map { FluxThemes.resolve(RuntimeEnvironment.getApplication(), it) }
        }) {
            val colors = BarColors.of(theme)
            assertEquals(theme.name, theme.bgColor, colors.ground)
            for (ground in listOf(colors.ground, colors.chosen)) assertTrue(theme.name, Palette.contrast(colors.text, ground) >= 4.5)
            assertTrue(theme.name, Palette.contrast(colors.quiet, colors.ground) >= 4.5)
            assertTrue(theme.name, colors.chosen != colors.ground)
        }
    }

    @Test fun `the new word can be told from the typed one in every theme`() {
        start()
        for (theme in FluxThemes.ALL) for (isShowing in listOf(false, true)) {
            // The words may also be there when the theme changes.
            signs.startField(FluxThemes.ALL.first { BarColors.of(it).isEven != BarColors.of(theme).isEven }, isPrivate = false, isSameVisit = false)
            if (isShowing) signs.changed("form", "from")
            signs.startField(theme, isPrivate = false, isSameVisit = isShowing)
            if (!isShowing) signs.changed("form", "from")
            wait(400)
            val colors = BarColors.of(theme)
            val wider = middleOf(0).width() > middleOf(1).width() + 0.5f * density
            assertEquals("${theme.name}: bolder", Palette.contrast(colors.text, colors.quiet) < 1.2f, wider)
        }
    }

    @Test fun `arrows are in the middle of their cells, and other signs stand on one line`() {
        start()
        open("arrow", found("a", "→", "←", "↔", "⇒", "↑", "↵", "∞", "≈", "°", "_"))
        wait(400)
        val picture = Bitmap.createBitmap(bar.width, bar.height, Bitmap.Config.ARGB_8888).also { bar.draw(Canvas(it)) }
        val ground = picture.getPixel(bar.width / 2, bar.height - 2)
        fun away(index: Int): Float {
            val cell = middleOf(index)
            val rows = (cell.top.toInt() + 1 until cell.bottom.toInt() - 1).filter { y -> (cell.left.toInt() until cell.right.toInt()).any { picture.getPixel(it, y) != ground } }
            return (rows.first() + rows.last() + 1) / 2f - cell.centerY()
        }
        for (i in 1..8) assertEquals("$i", 0f, away(KeysBar.RESULT + i), 1.5f)
        assertTrue("a degree is up", away(KeysBar.RESULT + 9) < -2 * density)
        assertTrue("and an underscore down", away(KeysBar.RESULT + 10) > 2 * density)
    }

    @Test fun `choices keep their places while the mark goes on`() {
        start()
        signs.choices(listOf("our", "out", "over"))
        assertEquals(0, bar.line.marked)
        signs.choices(listOf("out", "over", "our"))
        assertEquals(listOf("our", "out", "over"), shown())
        assertEquals(1, bar.line.marked)
        signs.choices(listOf("the", "then"))
        assertEquals(listOf("the", "then"), shown())
        assertEquals(0, bar.line.marked)
    }

    @Test fun `a private field shows no text, and a new field forgets the old one`() {
        start(reader = true)
        signs.changed("the", "teh")
        signs.startField(FluxThemes.byId(1), isPrivate = false, isSameVisit = true)
        assertEquals(listOf("the", "teh"), shown())
        signs.startField(FluxThemes.byId(1), isPrivate = true, isSameVisit = false)
        assertTrue(shown().isEmpty())
        window.events.clear()
        signs.changed("the", "teh")
        signs.tookBack("teh")
        signs.deleted("secret")
        signs.choices(listOf("a", "b"))
        signs.nextWord("word")
        wait(500)
        assertTrue(shown().isEmpty())
        assertTrue(spoken().isEmpty())
        open("dot")
        signs.startField(FluxThemes.byId(1), isPrivate = true, isSameVisit = true)
        assertEquals("dot", bar.state!!.typed)
        signs.fault("Allow the microphone")
        assertEquals(listOf("Allow the microphone"), shown())
        signs.startField(FluxThemes.byId(1), isPrivate = false, isSameVisit = false)
        assertTrue(shown().isEmpty())
        assertEquals(BarForm.REST, bar.form)
    }

    @Test fun `who wants no messages still gets the line, the mark and faults`() {
        start()
        signs.isOn = false
        signs.changed("the", "teh")
        signs.nextWord("end")
        wait(400)
        assertTrue(shown().isEmpty())
        signs.waiting(KeyMark.ALT, false)
        wait(400)
        assertEquals(KeyMark.ALT, bar.mark)
        signs.fault("Allow the microphone")
        assertEquals(1, shown().size)
        open()
        assertEquals(BarForm.OPEN, bar.form)
    }

    @Test fun `nothing is drawn again while nothing happens`() {
        start()
        for (say in listOf<() -> Unit>(
            {}, { signs.changed("the", "teh") }, { signs.choices(listOf("a", "b")); signs.choices(listOf("b", "a")) }, { signs.waiting(KeyMark.SHIFT, true) },
            { open("a") }, { open("a", chosen = 3) }, { signs.line(null) }, { signs.page = View(bar.context); signs.isPageOpen = true }, { signs.isPageOpen = false },
        )) {
            say()
            wait(600)
            window.invalidations = 0
            wait(800)
            assertEquals(0, window.invalidations)
            // So that the end of a message does not fall into the next round.
            signs.settle()
        }
        open()
        wait(100)
        assertTrue(window.invalidations > 0)
    }

    // ---- Touch ----

    @Test fun `a tap takes a word`() {
        start()
        signs.changed("the", "teh")
        tap(1)
        assertEquals(listOf("back"), done)
        assertTrue(shown().isEmpty())
        signs.changed("the", "teh")
        tap(0)
        assertEquals("the new word is there already", 1, done.size)
        assertTrue(shown().isEmpty())
        signs.choices(listOf("our", "out", "over"))
        signs.choices(listOf("out", "over", "our"))
        tap(2)
        signs.choices(listOf("out", "over", "our"))
        tap(0)
        signs.deleted("this ")
        tap(0)
        signs.nextWord("day")
        wait(400)
        tap(0)
        signs.fault("Allow the microphone")
        tap(0)
        assertEquals(listOf("back", "choice 1", "back", "next day", "fault"), done)
        assertTrue(shown().isEmpty())
    }

    @Test fun `choices also keep their places when one is tapped`() {
        start()
        val all = listOf("our", "out", "over", "oar")
        var at = 1
        fun say() = signs.choices(all.drop(at) + all.take(at))
        signs.choices(all)
        say()
        onChoice = {
            at = (at + it) % all.size
            say()
        }
        for (i in listOf(3, 0, 2)) {
            tap(i)
            assertEquals(all, shown())
            assertEquals(i, bar.line.marked)
        }
        assertEquals(listOf("choice 2", "choice 1", "choice 2"), done)
        tap(2)
        assertTrue("the present one is what was wanted", shown().isEmpty())
    }

    @Test fun `every result can be tapped, and nothing beside them`() {
        start()
        open()
        wait(400)
        assertEquals(List(16) { KeysBar.RESULT + it }, bar.targets())
        for (target in bar.targets()) tap(target)
        assertEquals(List(16) { "result $it" }, done)
        done.clear()
        touch(MotionEvent.ACTION_DOWN, bar.width / 2f, dp(10f).toFloat())
        touch(MotionEvent.ACTION_UP, bar.width / 2f, dp(10f).toFloat())
        // A finger that goes somewhere else changed its mind.
        val a = middleOf(KeysBar.RESULT)
        touch(MotionEvent.ACTION_DOWN, a.centerX(), a.centerY())
        touch(MotionEvent.ACTION_MOVE, a.centerX() + a.width(), a.centerY())
        touch(MotionEvent.ACTION_UP, a.centerX() + a.width(), a.centerY())
        assertTrue(done.isEmpty())
    }

    @Test fun `a thumb that types takes nothing`() {
        start()
        signs.changed("the", "teh")
        signs.clear()
        tap(1)
        assertTrue(done.isEmpty())
        wait(KeysSigns.KEY_MS + 10)
        tap(1)
        assertEquals(listOf("back"), done)
    }

    // ---- Screen readers ----

    private fun spoken() = window.events.filter { it.eventType == AccessibilityEvent.TYPE_ANNOUNCEMENT }.map { it.text.joinToString("") }
    private fun node(id: Int): AccessibilityNodeInfo = bar.accessibilityNodeProvider!!.createAccessibilityNodeInfo(id)!!
    private fun names(): List<String> {
        val childId = AccessibilityNodeInfo::class.java.getDeclaredMethod("getChildId", Int::class.javaPrimitiveType)
        val host = node(View.NO_ID)
        return (0 until host.childCount).map { node(((childId.invoke(host, it) as Long) shr 32).toInt()).contentDescription.toString() }
    }

    @Test fun `a screen reader hears what is done and can reach every word`() {
        start(reader = true)
        window.events.clear()
        signs.changed("the", "teh")
        assertEquals(listOf("the", "Back to teh"), names())
        signs.tookBack("teh")
        signs.choices(listOf("(", "["))
        assertEquals(listOf("left parenthesis", "left bracket"), names())
        assertTrue(node(0).isSelected && !node(1).isSelected)
        signs.nextWord("day")
        signs.waiting(KeyMark.SHIFT, true)
        assertEquals(listOf("Autocorrected teh to the", "Reverted to teh", "left parenthesis", "Caps lock"), spoken())
        assertTrue(bar.accessibilityNodeProvider!!.performAction(1, AccessibilityNodeInfo.ACTION_CLICK, null))
        assertEquals(listOf("choice 1"), done)
        wait(400)
        assertTrue("a guess is not spoken", spoken().none { "day" in it })
        // It stays longer for someone who has to look for it with a finger.
        signs.changed("our", "ouy")
        wait(KeysSigns.CHANGED_MS + 2000)
        assertEquals(listOf("our", "ouy"), shown())
    }

    @Test fun `nothing typed in a private field is spoken, but a lock is`() {
        start(reader = true)
        signs.startField(FluxThemes.byId(0), isPrivate = true, isSameVisit = false)
        window.events.clear()
        signs.waiting(KeyMark.SHIFT, true)
        assertEquals(listOf("Caps lock"), spoken())
        open("", found("€"))
        open("hu")
        open("hun", emptyList())
        open("5", found("5", "⁵"))
        wait(400)
        assertEquals(3, names().size)
        assertEquals(listOf("Search", "What was typed"), names().take(2))
        val all = window.events.flatMap { it.text + it.contentDescription }.filterNotNull().map { it.toString() }
        assertEquals("Search", spoken()[1])
        assertTrue("$all", all.any { it.startsWith("First result: ") } && "No results" in all)
        assertTrue("$all", all.none { "hu" in it || "5" in it })
        signs.createBar(bar.context)
        assertTrue(bar.isPrivate)
        signs.startField(FluxThemes.byId(0), isPrivate = false, isSameVisit = false)
        assertTrue(!bar.isPrivate)
    }

    @Test fun `a screen reader finds the results of the line`() {
        start(reader = true)
        window.events.clear()
        open("", found("€", "🔥"))
        open("fi", found("🔥", "on my way"))
        open("fi", found("🔥", "on my way"), chosen = 1)
        open("fix", emptyList())
        val spoken = spoken()
        assertEquals("Search, euro", spoken[0])
        assertTrue(spoken[1], spoken[1].startsWith("fi, first result: "))
        assertEquals(listOf("on my way", "fix, no results"), spoken.drop(2))
        open("fi", found("€", "on my way"), chosen = 1)
        wait(400)
        assertEquals(listOf("Searching fi", "euro", "on my way"), names())
        assertTrue(node(KeysBar.RESULT + 1).isSelected)
        window.events.clear()
        val cell = middleOf(KeysBar.RESULT + 1)
        val now = SystemClock.uptimeMillis()
        val hover = MotionEvent.obtain(now, now, MotionEvent.ACTION_HOVER_ENTER, cell.centerX(), cell.centerY(), 0)
        hover.source = InputDevice.SOURCE_TOUCHSCREEN
        bar.dispatchGenericMotionEvent(hover)
        assertEquals("on my way", window.events.single { it.eventType == AccessibilityEvent.TYPE_VIEW_HOVER_ENTER }.contentDescription)
        assertTrue(bar.accessibilityNodeProvider!!.performAction(KeysBar.RESULT, AccessibilityNodeInfo.ACTION_CLICK, null))
        assertEquals(listOf("result 0"), done)
        signs.isPageOpen = true
        assertNull("the page speaks for itself", bar.accessibilityNodeProvider)
    }

    @Test fun `a screen reader finds the way to the keyboard on glass`() {
        start(reader = true)
        val provider = bar.accessibilityNodeProvider!!
        fun click(id: Int) = provider.performAction(id, AccessibilityNodeInfo.ACTION_CLICK, null)
        fun hover(x: Float, y: Float) {
            val now = SystemClock.uptimeMillis()
            val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_HOVER_ENTER, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            bar.dispatchGenericMotionEvent(event)
        }
        assertEquals("Show the keyboard", node(View.NO_ID).contentDescription)
        assertTrue(node(View.NO_ID).isClickable)
        window.events.clear()
        hover(5f, bar.height / 2f)
        assertEquals(1, window.events.count { it.eventType == AccessibilityEvent.TYPE_VIEW_HOVER_ENTER })
        assertTrue(click(View.NO_ID))
        assertEquals(listOf("empty held"), done)
        open()
        wait(400)
        assertNull(node(View.NO_ID).contentDescription)
        assertFalse(node(View.NO_ID).isClickable)
        assertFalse(click(View.NO_ID))
        assertEquals(1, done.size)
    }

    @Test fun `only a word that does something is a button`() {
        start(reader = true)
        fun buttons() = bar.targets().map { node(it) }.onEach {
            assertEquals(it.isClickable, it.className == "android.widget.Button")
            assertEquals(it.isClickable, AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK in it.actionList)
        }.map { it.isClickable }
        signs.changed("the", "teh")
        assertEquals(listOf(false, true), buttons())
        assertFalse(bar.accessibilityNodeProvider!!.performAction(0, AccessibilityNodeInfo.ACTION_CLICK, null))
        assertEquals(listOf("the", "teh"), shown())
        signs.tookBack("teh")
        assertEquals(listOf(false), buttons())
        signs.deleted("this ")
        assertEquals(listOf(true), buttons())
        signs.choices(listOf("our", "out", "over"))
        signs.choices(listOf("out", "over", "our"))
        assertEquals(listOf(true, false, true), buttons())
        signs.nextWord("day")
        signs.settle()
        wait(400)
        assertEquals(listOf(true), buttons())
    }

    @Test fun `every sign has a name`() {
        fun name(sign: String) = KeysBarAccessibility.spokenName(LineResult(sign, sign), "", isPrivate = false)
        for ((sign, name) in listOf(
            "€" to "euro", "→" to "rightwards arrow", "≤" to "less-than or equal to", "µ" to "micro", "Ω" to "ohm", "α" to "alpha", "Σ" to "sum",
            "°C" to "celsius", "¯\\_(ツ)_/¯" to "shrug", "é" to "é", "ß" to "ß", "on my way" to "on my way",
        )) assertEquals(sign, name, name(sign))
        assertEquals("What was typed", KeysBarAccessibility.spokenName(LineResult("µ", "µ"), "µ", isPrivate = true))
    }

    private companion object {
        const val ELITE = "w432dp-h480dp-notnight-400dpi"
        val EMOJI = listOf("😂", "❤️", "🔥", "👍", "😭", "😊", "🙏", "🎉", "😎", "🤔", "👀", "💯", "✨", "🚀", "💀", "🙌").map { LineResult(it, it) }
    }
}
