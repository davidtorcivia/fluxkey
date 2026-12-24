package dev.fluxkey.ime

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Insets
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.TextView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowLooper
import java.time.Duration
import java.util.concurrent.TimeUnit

/** What the settings show of the keyboard, and how they get from one crop to the next. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CloseUpTest {
    private val app = RuntimeEnvironment.getApplication()
    private val prefs = FluxPrefs(app)
    private var controller: ActivityController<SettingsActivity>? = null
    private val a get() = controller!!.get()
    private val dp get() = a.resources.displayMetrics.density

    @Before fun setUp() {
        needEngine()
        BrainStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        installKeyboard(enabled = true, current = true)
    }

    @After fun tearDown() {
        finish()
        ShadowChoreographer.setPaused(false)
    }

    private fun finish() {
        controller?.pause()?.stop()?.destroy()
        controller = null
    }

    private fun start(screen: String = PHONE, font: Float = 1f) {
        finish()
        RuntimeEnvironment.setQualifiers(screen)
        RuntimeEnvironment.setFontScale(font)
        controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        layOut()
        a.settle()
    }

    /** A layout pass with a status bar and a gesture bar. */
    private fun layOut() {
        val dm = a.resources.displayMetrics
        a.window.decorView.run {
            dispatchApplyWindowInsets(
                WindowInsets.Builder()
                    .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, (STATUS * dm.density).toInt(), 0, 0))
                    .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, (24 * dm.density).toInt()))
                    .build(),
            )
            measure(MeasureSpec.makeMeasureSpec(dm.widthPixels, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(dm.heightPixels, MeasureSpec.EXACTLY))
            layout(0, 0, dm.widthPixels, dm.heightPixels)
        }
    }

    private fun after(ms: Long) = ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS)

    /** Opens the row called [name] and stays at the start of the move: from now on frames take their time. */
    private fun touch(name: String) {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        generateSequence(a.find(name)!!) { it.parent as? View }.first { it.isClickable }.performClick()
        layOut()
    }

    private fun shows(name: String) {
        a.tap(name)
        layOut()
        after(1000)
        layOut()
    }

    private fun camera() = a.preview.run { listOf(scaleX, translationX, translationY) }

    private fun assertAt(expected: List<Float>) = camera().forEachIndexed { i, v -> assertEquals(expected[i], v, 0.5f) }

    /** Where the ink of every letter in the picture is on the screen. */
    private fun inks(): Map<String, RectF> = a.stage.run {
        val p = preview
        val ground = minOf(destination().ground, height.toFloat())
        val seen = RectF(0f, destination().sky, paneWidth.toFloat(), ground)
        keys.filter { it.action != KeyAction.SPACE }.associate { key ->
            val r = ink(key)
            key.label + key.action to RectF(
                r.left * p.scaleX + p.translationX, r.top * p.scaleY + p.translationY,
                r.right * p.scaleX + p.translationX, r.bottom * p.scaleY + p.translationY,
            )
        }.filterValues { it.intersect(seen) }
    }

    // ---- Composition ----

    @Test fun `the clock and the way back stand on clear ground on every screen`() {
        for ((screen, font) in listOf(PHONE to 1f, SMALL to 1.3f, TABLET to 1f)) for (hand in listOf(0, 2)) {
            prefs.oneHandedMode = hand
            start(screen, font)
            for (name in listOf("Typing", "Gestures", "Shortcuts", "Your words", "Language model", "Backup")) {
                shows(name)
                val back = a.find("Back")!!
                val at = IntArray(2).also(back::getLocationInWindow)
                val clear = listOf(
                    RectF(0f, 0f, a.stage.width.toFloat(), STATUS * dp),
                    RectF(at[0].toFloat(), at[1].toFloat(), at[0] + back.width + 4 * dp, at[1] + back.height + 4 * dp),
                )
                assertEquals((STATUS * dp).toInt(), a.stage.insetTop)
                val inks = inks()
                assertTrue("$name on $screen shows nothing", inks.isNotEmpty())
                for ((key, ink) in inks) for (c in clear) {
                    assertFalse("$name on $screen, hand $hand: $key at $ink is under $c", RectF.intersects(ink, c))
                }
                a.tap("Back")
                after(1000)
            }
        }
    }

    @Test fun `nothing slides under the clock or the way back, however far a page is scrolled`() {
        haveKeys()
        var covered = 0
        for (screen in listOf(PHONE, ELITE, LAND)) {
            start(screen)
            for (name in SCREENS + "Voice typing") {
                shows(name)
                val back = a.find("Back")!!
                val at = IntArray(2).also(back::getLocationInWindow)[1]
                assertTrue(at >= STATUS * dp)
                val page = a.shownViews().filterIsInstance<PageScroll>().single()
                val header = a.shownViews().filterIsInstance<SettingsShell>().single().slot
                for (y in listOf(0, 30, 60, 90, 150, 100_000)) {
                    page.scrollTo(0, (y * dp).toInt())
                    after(400)
                    assertEquals("$name on $screen at $y", at, IntArray(2).also(back::getLocationInWindow)[1])
                    val seen = Rect()
                    for (v in a.shownViews()) if (v is TextView && page.isAbove(v) && v.getGlobalVisibleRect(seen)) {
                        assertTrue("$name on $screen at $y: ${v.text} is at ${seen.top}", seen.top >= at + back.height)
                    }
                    // Nor does the picture that goes with it.
                    if (a.stage.scroll >= 24 * dp) {
                        val strip = Bitmap.createBitmap(a.stage.width, at + back.height, Bitmap.Config.ARGB_8888).also { a.stage.draw(Canvas(it)) }
                        val colors = IntArray(strip.width * strip.height).also { strip.getPixels(it, 0, strip.width, 0, 0, strip.width, strip.height) }.distinct()
                        assertEquals("$name on $screen at $y", 1, colors.size)
                        covered++
                    }
                    // Its name is always there, and never twice.
                    val inHeader = header.getChildAt(0).let { it as? TextView ?: (it as? ViewGroup)?.getChildAt(0) ?: it }.alpha
                    val onPage = a.shownViews().filterIsInstance<TextView>().firstOrNull { page.isAbove(it) && it.text.toString() == name }
                    val height = if (onPage?.getGlobalVisibleRect(seen) == true) seen.height() else 0
                    if (height == 0) assertEquals("$name on $screen at $y", 1f, inHeader, 0f)
                    if (onPage != null && height == onPage.height) assertEquals("$name on $screen at $y", 0f, inHeader, 0f)
                    if (onPage != null) assertEquals("$name on $screen at $y", if (inHeader == 0f) 1 else 2, a.shownText().lines().count { it == name })
                }
                a.tap("Back")
                after(1000)
            }
        }
        assertTrue("$covered", covered > 5)
    }

    private fun View.isAbove(v: View) = generateSequence(v) { it.parent as? View }.any { it === this }

    @Test fun `a thumb next to the way back scrolls the page and presses nothing under it`() {
        start(ELITE)
        shows("Typing")
        val page = a.shownViews().filterIsInstance<PageScroll>().single()
        val y = STATUS * dp + 32 * dp
        fun move(action: Int, y: Float) {
            val now = SystemClock.uptimeMillis()
            MotionEvent.obtain(now, now, action, 300 * dp, y, 0).also(a::dispatchTouchEvent).recycle()
            after(16)
        }
        move(MotionEvent.ACTION_DOWN, y)
        for (i in 1..5) move(MotionEvent.ACTION_MOVE, y - i * 10 * dp)
        move(MotionEvent.ACTION_UP, y - 50 * dp)
        assertTrue("${page.scrollY}", page.scrollY > 20 * dp)
        page.scrollTo(0, 100_000)
        after(400)
        val before = listOf(prefs.showGhostHud, prefs.nextWordGhost, prefs.clipboardGhost, prefs.doubleSpacePeriod, prefs.quickFlickNumbers)
        for (up in 0..60 step 10) {
            move(MotionEvent.ACTION_DOWN, y + (up - 30) * dp)
            move(MotionEvent.ACTION_UP, y + (up - 30) * dp)
        }
        after(400)
        assertEquals(before, listOf(prefs.showGhostHud, prefs.nextWordGhost, prefs.clipboardGhost, prefs.doubleSpacePeriod, prefs.quickFlickNumbers))
        assertEquals("Typing", a.title.toString())
    }

    @Test fun `every screen shows another part of the keyboard`() {
        haveKeys()
        start()
        val crops = HashMap<List<Int>, String>()
        crops[camera().map { it.toInt() }] = "main"
        for (name in listOf("Theme", "Size and layout", "Keys", "Typing", "Gestures", "Shortcuts", "Your words", "Language model", "Backup")) {
            shows(name)
            assertEquals(null, crops.put(camera().map { it.toInt() }, name))
            a.tap("Back")
            after(1000)
        }
    }

    @Test fun `no name of a theme touches the letter behind it, whichever is in use`() {
        for ((screen, font) in listOf(PHONE to 1f, SMALL to 1f, SMALL to 1.3f, SMALL to 2f, PHONE to 1.3f, PHONE to 2f, TABLET to 1.3f, LAND to 1f) +
            listOf(320, 334, 348).map { "w${it}dp-h640dp-port-notnight-xhdpi" to 1f } + ("w320dp-h640dp-port-notnight-xhdpi" to 2f)) {
            start(screen, font)
            shows("Theme")
            val bands = a.shownViews().filterIsInstance<ThemeBands>().single()
            val room = bands.room(bands.width)
            assertTrue("$screen at $font: the letter is only ${room.width() / bands.width} wide", room.width() > bands.width * 0.45f)
            val key = a.stage.letter('g')
            val ink = a.stage.ink(key)
            val scale = room.width() / ink.width()
            val top = room.top - a.stage.insetTop - ThemeBands.TOP * dp
            val points = a.stage.outline(key).approximate(0.05f)
            val names = FluxThemes.SHOWN.map { theme ->
                ((0 until bands.childCount).map(bands::getChildAt).first { it.contentDescription == themeLabel(theme) } as ThemeBands.Band).name
            }
            for (name in names) {
                val seen = Rect()
                if (!name.getGlobalVisibleRect(seen)) continue // Further down the page.
                val at = IntArray(2).also(name::getLocationInWindow)
                assertEquals("$screen: a name is cut off", at[0], seen.left)
                assertEquals("$screen: a name is cut off", name.width * name.scaleX, seen.width().toFloat(), 2f)
            }
            for (id in FluxThemes.SHOWN) {
                var y = 0f
                for ((theme, name) in FluxThemes.SHOWN.zip(names)) {
                    val open = if (theme == id) 1f else 0f
                    val middle = y + name.middle(open)
                    val box = RectF(0f, middle - name.halfHeight(open), name.right(open) + 4 * dp, middle + name.halfHeight(open))
                    for (p in 0 until points.size / 3) {
                        val px = (points[p * 3 + 1] - ink.left) * scale + room.left
                        val py = (points[p * 3 + 2] - ink.top) * scale + top
                        assertFalse("$screen at $font, theme $id: the letter runs through ${themeLabel(theme)}", box.contains(px, py))
                    }
                    y += (if (theme == id) ThemeBands.TALL else ThemeBands.LOW) * dp
                }
                assertEquals(bands.height.toFloat(), y, 2f)
            }
        }
    }

    // ---- Moves ----

    @Test fun `a move only changes scale and place`() {
        start()
        var drawings = 0
        val probe = object : View(a) {
            override fun onDraw(canvas: android.graphics.Canvas) { drawings++ }
        }
        (a.preview as ViewGroup).addView(probe)
        layOut()
        val before = camera()
        touch("Typing")
        after(32)
        // While the clock is held, Robolectric draws no frames for Android 16, and nothing would ever be clean.
        a.preview.keyboard.run { draw(Canvas(Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888))) }
        assertFalse(a.preview.keyboard.isDirty)
        val drawn = drawings
        val size = a.preview.width to a.preview.height
        val seen = HashSet<List<Float>>()
        repeat(12) {
            after(32)
            seen += camera()
            assertFalse("the keyboard is laid out again", a.preview.isLayoutRequested || a.stage.isLayoutRequested)
            assertFalse("the keyboard is drawn again", a.preview.keyboard.isDirty)
            assertEquals(View.LAYER_TYPE_NONE, a.preview.layerType)
        }
        assertEquals(drawn, drawings)
        assertEquals(size, a.preview.width to a.preview.height)
        assertTrue("only ${seen.size} pictures", seen.size > 8)
        after(200)
        assertFalse(a.stage.isMoving)
        assertNotEquals(before, camera())
    }

    @Test fun `the way of the camera allocates nothing`() {
        val threads = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
        val allocated = Class.forName("com.sun.management.ThreadMXBean").getMethod("getThreadAllocatedBytes", Long::class.java)
        fun bytes() = allocated.invoke(threads, Thread.currentThread().threadId()) as Long
        val c = Camera()
        c.plan(Frame(20f, 300f, 100f, 400f), Frame(35f, 60f, 180f, 500f), 1080f, 2400f, clears = true)
        repeat(1000) { c.travel(it / 1000f) }
        bytes()
        val measuring = -bytes() + bytes()
        val before = bytes()
        for (i in 0 until 10_000) c.travel(i / 10_000f)
        assertTrue(bytes() - before <= measuring + 4096)
    }

    @Test fun `the camera starts and ends exactly on its frames and never jumps`() {
        val from = Frame(20f, 300f, 100f, 400f, 10f)
        for (to in listOf(Frame(35f, 60f, 180f, 500f), Frame(1f, 200f, 120f, Float.MAX_VALUE), Frame(40f, 300f, 100f, 400f), Frame(20f, 301f, 100f, 400f))) {
            val c = Camera()
            c.plan(from, to, 1080f, 2400f, clears = true)
            c.travel(0f)
            assertEquals(from.scale, c.scale, 0.01f)
            assertEquals(from.x, c.x, 0.01f)
            assertEquals(from.ground, c.ground, 0.01f)
            var last = c.scale
            for (i in 1..200) {
                c.travel(i / 200f)
                assertTrue(c.scale.isFinite() && c.x.isFinite() && c.y.isFinite())
                assertTrue("from $last to ${c.scale}", c.scale / last in 0.8f..1.25f)
                last = c.scale
            }
            assertEquals(to.scale, c.scale, 0f)
            assertEquals(to.x, c.x, 0f)
            assertEquals(to.y, c.y, 0f)
        }
    }

    @Test fun `Back during a move turns around from where the camera is`() {
        start()
        val home = camera()
        touch("Typing")
        after(200)
        assertTrue(a.stage.isMoving)
        val halfway = camera()
        assertNotEquals(home, halfway)
        a.back()
        layOut()
        assertAt(halfway)
        assertEquals("FluxKey", a.title.toString())
        // Nor does it fade anything then.
        ShadowChoreographer.setPaused(false)
        layOut()
        after(1000)
        layOut()
        assertAt(home)
        assertEquals(1f, a.find("Theme")!!.let { v -> generateSequence(v) { it.parent as? View }.minOf { it.alpha } }, 0f)
        a.tap("Theme")
        assertEquals("Theme", a.title.toString())
    }

    @Test fun `hurried taps open one screen and leave nothing behind`() {
        start()
        val home = camera()
        val typing = a.find("Typing")!!
        val row = generateSequence(typing) { it.parent as? View }.first { it.isClickable }
        // The second tap of a double tap reaches the page that is leaving, which takes no touches.
        touch("Typing")
        val page = generateSequence(row) { it.parent as? View }.filterIsInstance<PageScroll>().first()
        assertFalse(page.takesTouches)
        after(100)
        a.back(); layOut(); after(60)
        a.back(); layOut(); after(60)
        touch("Gestures"); after(60)
        a.back(); layOut(); after(1000)
        a.settle()
        layOut()
        assertAt(home)
        assertEquals("only the page on screen is left", 1, (page.parent as ViewGroup).childCount)
        assertTrue(page.takesTouches)
        assertFalse(a.isFinishing)
    }

    @Test fun `every screen survives a restart and a turn of the phone`() {
        haveKeys()
        for ((before, then) in listOf(PHONE to PHONE, PHONE to LAND, LAND to PHONE)) for (name in SCREENS) {
            start(before)
            shows(name)
            RuntimeEnvironment.setQualifiers(then)
            val state = Bundle()
            controller!!.pause().stop().saveInstanceState(state).destroy()
            controller = Robolectric.buildActivity(SettingsActivity::class.java).setup(state)
            layOut()
            a.settle()
            assertEquals(name, a.title.toString())
            a.tap("Back")
            assertEquals("FluxKey", a.title.toString())
        }
    }

    @Test fun `a page that leaves stays where it is`() {
        for ((from, to) in listOf(null to "Gestures", null to "Size and layout", "Gestures" to null, "Size and layout" to null, null to "Theme")) {
            start()
            after(100)
            if (from != null) shows(from)
            val leaving = a.shownViews().filterIsInstance<PageScroll>().single()
            fun place() = IntArray(2).also(leaving::getLocationInWindow).toList() + leaving.width + leaving.height
            val at = place()
            ShadowChoreographer.setPaused(true)
            ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
            if (to != null) touch(to) else a.back()
            var frames = 0
            layOut()
            while (leaving.isAttachedToWindow && frames < 30) {
                assertEquals("$from to $to", at, place())
                frames++
                after(16)
                layOut()
            }
            assertTrue("$from to $to: gone after $frames frames", frames in 3..20)
            ShadowChoreographer.setPaused(false)
        }
    }

    @Test fun `two rows let go of at once open one screen`() {
        start()
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val rows = listOf("Theme", "Typing").map { name -> generateSequence(a.find(name)!!) { it.parent as? View }.first { it.isClickable } }
        for (row in rows) row.performClick()
        layOut()
        after(1000)
        assertEquals("Theme", a.title.toString())
        a.back()
        assertEquals("FluxKey", a.title.toString())
    }

    @Test fun `the second half of a double tap does not go back`() {
        start(LAND)
        touch("Theme")
        after(80)
        layOut()
        val back = a.find("Back")!!
        val at = IntArray(2).also(back::getLocationInWindow)
        fun tapBack() {
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val now = SystemClock.uptimeMillis()
                val e = MotionEvent.obtain(now, now, action, at[0] + back.width / 2f, at[1] + back.height / 2f, 0)
                a.window.decorView.dispatchTouchEvent(e)
                e.recycle()
                after(20)
            }
        }
        tapBack()
        after(1000)
        layOut()
        assertEquals("Theme", a.title.toString())
        tapBack()
        after(1000)
        assertEquals("FluxKey", a.title.toString())
    }

    @Test fun `the way back is read first`() {
        haveKeys()
        for (screen in listOf(PHONE, LAND)) {
            start(screen)
            for (name in SCREENS) {
                shows(name)
                val shell = generateSequence(a.find("Back")!!) { it.parent as? View }.filterIsInstance<SettingsShell>().first()
                val order = ArrayList<View>().also(shell::addChildrenForAccessibility)
                assertEquals("$name on $screen", "Back", order.first().contentDescription)
                a.tap("Back")
                after(1000)
            }
        }
    }

    @Test fun `a restart in the middle of a move ends on the new screen`() {
        start()
        touch("Shortcuts")
        after(150)
        assertTrue(a.stage.isMoving)
        val state = Bundle()
        controller!!.pause().stop().saveInstanceState(state).destroy()
        ShadowChoreographer.setPaused(false)
        controller = Robolectric.buildActivity(SettingsActivity::class.java).setup(state)
        layOut()
        a.settle()
        after(1000)
        layOut()
        val at = camera()
        assertEquals("Shortcuts", a.title.toString())
        assertFalse(a.stage.isMoving)
        a.tap("Back")
        after(1000)
        shows("Shortcuts")
        assertAt(at)
    }

    @Test fun `without animations the camera is there at once`() {
        val scale = ValueAnimator::class.java.getMethod("setDurationScale", Float::class.java)
        try {
            scale.invoke(null, 0f)
            start()
            val home = camera()
            touch("Backup")
            assertFalse(a.stage.isMoving)
            assertEquals(1f, a.shownViews().filterIsInstance<PageScroll>().single().alpha, 0f)
            a.back()
            layOut()
            assertAt(home)
        } finally {
            scale.invoke(null, 1f)
        }
    }

    // ---- Lettering ----

    @Test fun `the bundled face is loaded once, from the app`() {
        val keys = Lettering.keys(app)
        assertSame(keys, Lettering.keys(app))
        val paint = Paint().apply { textSize = 100f }
        fun width(face: Typeface) = paint.apply { typeface = face }.measureText("gjkqR&")
        assertNotEquals(width(Typeface.create("sans-serif-medium", Typeface.NORMAL)), width(keys), 0.5f)
        assertEquals(width(Typeface.createFromAsset(app.assets, "fonts/schibsted_keys.ttf")), width(keys), 0f)
        for (f in listOf("schibsted_keys.ttf", "schibsted_text.ttf", "OFL.txt")) app.assets.open("fonts/$f").use { assertTrue(it.read() >= 0) }
    }

    @Test fun `every legend has a shape, in every layout and case`() {
        val view = KeyboardCanvasView(app, prefs, SilentKeyboard)
        fun lay() {
            view.measure(MeasureSpec.makeMeasureSpec(1080, MeasureSpec.EXACTLY), 0)
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        }
        val legends = HashSet<String>()
        for (kind in FieldKind.entries) for (three in listOf(false, true)) for (mode in KeyboardMode.entries) {
            prefs.minimal3Row = three
            view.applyPrefs()
            view.setFieldContext(kind, false)
            view.setMode(mode)
            lay()
            for (k in view.keyLayout.keys) {
                legends += k.label
                legends += k.hint
                if (k.action == KeyAction.LETTER) legends += k.label.uppercase()
            }
        }
        for (icon in listOf("", " ", "⇧", "⌫")) legends -= icon
        assertTrue(legends.toString(), legends.size > 90)
        for (face in listOf(Lettering.keys(app), Lettering.text(app))) {
            val paint = Paint().apply { typeface = face; textSize = 200f }
            for (legend in legends) for (c in legend) {
                val s = c.toString()
                assertTrue("$s has no glyph", paint.hasGlyph(s))
                val box = RectF()
                Path().also { paint.getTextPath(s, 0, 1, 0f, 0f, it) }.computeBounds(box, true)
                assertTrue("$s is drawn as nothing", box.width() > 0 && box.height() > 0)
                assertTrue("$s is $box", box.width() < 260 && box.height() < 260)
            }
        }
    }

    // ---- Colours ----

    @Test fun `black is black, and its keys can still be told apart`() {
        val black = FluxThemes.ALL.first { it.bgColor == 0xFF000000.toInt() }
        for (c in listOf(black.bgColor, black.keyBgColor, black.specialKeyBgColor)) assertEquals(0xFF000000.toInt(), c)
        assertTrue(Palette.contrast(black.keyEdgeColor, black.bgColor) > 1.5f)
    }

    @Test fun `what is printed on the keys is readable in every theme`() {
        for (id in FluxThemes.ALL.indices) for (light in listOf("+notnight", "+night")) {
            RuntimeEnvironment.setQualifiers(light)
            val t = FluxThemes.resolve(app, id)
            for (ground in listOf(t.keyBgColor, t.specialKeyBgColor, t.keyPressedBgColor)) {
                val c = Palette.contrast(t.keyTextColor, ground)
                assertTrue("${t.name}: $c", c >= 4.5f)
            }
            assertTrue("${t.name}: number hints", Palette.contrast(t.hintTextColor, t.keyBgColor) >= 4.5f)
        }
    }

    private companion object {
        val SCREENS = listOf("Theme", "Size and layout", "Keys", "Typing", "Gestures", "Shortcuts", "Your words", "Language model", "Backup")
        const val PHONE = "w411dp-h914dp-port-notnight-xhdpi"
        const val SMALL = "w360dp-h740dp-port-notnight-xhdpi"
        const val TABLET = "w800dp-h1280dp-port-notnight-xhdpi"
        const val LAND = "w914dp-h411dp-land-notnight-xhdpi"
        const val ELITE = "w432dp-h480dp-port-notnight-400dpi"
        const val STATUS = 28
    }
}
