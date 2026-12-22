package dev.fluxkey.ime.autofill

import android.app.Activity
import android.graphics.Insets
import android.graphics.Rect
import android.graphics.drawable.InsetDrawable
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.inline.InlineContentView
import dev.fluxkey.ime.FieldKind
import dev.fluxkey.ime.FluxPrefs
import dev.fluxkey.ime.InlineAutofill
import dev.fluxkey.ime.KeyboardCanvasView
import dev.fluxkey.ime.KeyboardMode
import dev.fluxkey.ime.view.KeyboardRig
import dev.fluxkey.ime.view.PHONE
import dev.fluxkey.ime.view.TABLET
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit
import org.robolectric.util.ReflectionHelpers

private const val LANDSCAPE = "w891dp-h411dp-land-notnight-420dpi"

/** The strip with the real keyboard below it, laid out as at the bottom of the input window. */
@RunWith(RobolectricTestRunner::class)
class InlineSuggestionStripTest {
    private lateinit var rig: KeyboardRig
    private lateinit var autofill: InlineAutofill
    private lateinit var host: ViewGroup
    private var picked = 0

    private val kv: KeyboardCanvasView get() = rig.view
    private val strip: ViewGroup get() = host.getChildAt(0) as ViewGroup
    private val close: View get() = strip.getChildAt(0)
    private val scroller: HorizontalScrollView get() = strip.getChildAt(1) as HorizontalScrollView
    private val pinnedRow: ViewGroup get() = strip.getChildAt(2) as ViewGroup
    private fun dp(v: Number) = (v.toFloat() * rig.dp).toInt()

    private fun start(qualifiers: String = PHONE, setup: FluxPrefs.() -> Unit = {}) {
        rig = KeyboardRig(qualifiers, setup)
        autofill = InlineAutofill(rig.context, rig.prefs) { picked++ }
        host = autofill.wrap(kv) as ViewGroup
        layOut()
    }

    private fun layOut(target: ViewGroup = host) {
        val dm = rig.context.resources.displayMetrics
        target.measure(
            View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.AT_MOST),
        )
        // Aligned to the bottom, like the window: only the top edge moves when the height changes.
        target.layout(0, dm.heightPixels - target.measuredHeight, dm.widthPixels, dm.heightPixels)
    }

    /** Puts the host into a real window. Only there do posted actions run and views attach. */
    private fun attach() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setContentView(host, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        idle()
        assertTrue(host.isAttachedToWindow)
    }

    private fun idle(ms: Long = 0) = ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS)

    private fun show(vararg chips: RemoteChip) {
        autofill.onResponse(response(*chips))
        idle()
        layOut()
    }

    private fun assertShown(shown: Boolean) = assertEquals(if (shown) View.VISIBLE else View.GONE, strip.visibility)

    /** Where a view is inside the host. */
    private fun box(v: View) = Rect(0, 0, v.width, v.height).also {
        it.offset(v.scrollX, 0) // The framework starts from the scrolled content.
        host.offsetDescendantRectToMyCoords(v, it)
    }

    /** The part of a chip that its surface may paint, inside the host. */
    private fun painted(chip: View): Rect = box(chip).apply {
        val clip = Rect(chip.clipBounds)
        assertFalse("an empty clip means none at all", clip.isEmpty)
        clip.offset(left, top)
        if (!intersect(clip)) setEmpty()
    }

    // --- Geometry

    @Test fun `without suggestions the keyboard is as high as before`() {
        for (q in listOf(PHONE, LANDSCAPE, TABLET)) {
            start(q)
            val alone = KeyboardRig(q).view.height
            assertEquals(alone, host.height)
            assertShown(false)
        }
    }

    @Test fun `the strip grows upwards and the keys stay, in every layout`() {
        val layouts = listOf<Pair<String, FluxPrefs.() -> Unit>>(
            PHONE to {},
            PHONE to { minimal3Row = true },
            PHONE to { keyboardHeightDp = 160; bottomLiftDp = 56 },
            PHONE to { showGhostHud = false },
            PHONE to { oneHandedMode = 1 },
            PHONE to { oneHandedMode = 2 },
            LANDSCAPE to {},
            LANDSCAPE to { oneHandedMode = 2 },
            TABLET to {},
        )
        for ((q, setup) in layouts) {
            start(q, setup)
            val on = IntArray(2)
            fun keysOnScreen(): List<Rect> {
                kv.getLocationInWindow(on)
                return kv.keyLayout.keys.map { k -> Rect().also { r -> k.rect.round(r); r.offset(on[0], on[1]) } }
            }
            val before = keysOnScreen()
            val oldHeight = host.height
            show(RemoteChip(dp(120)), RemoteChip(dp(200)), RemoteChip(dp(40), pinned = true))
            assertShown(true)
            assertEquals(before, keysOnScreen())
            assertEquals(dp(44), host.height - oldHeight)
            assertEquals(Rect(0, 0, host.width, dp(44)), box(strip))
            assertEquals(dp(44), box(kv).top)

            // Everything sits between the dock's edges.
            val dock = kv.keyLayout
            for (v in listOf(close, scroller, pinnedRow) + chipViews(host)) {
                assertTrue("$q $v", box(v).left >= dock.dockLeft.toInt() || v is InlineContentView)
                assertTrue("$q $v", box(v).top >= 0 && box(v).bottom <= dp(44))
            }
            assertTrue(box(pinnedRow).right <= dock.dockRight.toInt() + 1)
            for (chip in chipViews(host)) {
                val p = painted(chip)
                assertTrue("$q $p", p.isEmpty || p.left >= box(close).right && p.right <= dock.dockRight.toInt() + 1)
            }
        }
    }

    @Test fun `switching to one hand moves the strip along`() {
        start()
        show(RemoteChip(dp(100)))
        kv.setOneHandedMode(2)
        autofill.onDockChanged()
        assertTrue(host.isLayoutRequested)
        layOut()
        assertEquals(kv.keyLayout.dockLeft.toInt(), box(close).left)
        kv.setOneHandedMode(0)
        autofill.onDockChanged()
        layOut()
        assertEquals(0, box(close).left)
        assertEquals(host.width, box(pinnedRow).right)
    }

    @Test fun `cutouts and side bars keep the ends free`() {
        start(LANDSCAPE)
        show(RemoteChip(dp(100)), RemoteChip(dp(40), pinned = true))
        val insets = WindowInsets.Builder()
            .setInsets(WindowInsets.Type.displayCutout(), Insets.of(90, 0, 0, 0))
            .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 120, 0))
            .build()
        host.dispatchApplyWindowInsets(insets)
        layOut()
        assertEquals(90, box(close).left)
        assertEquals(host.width - 120, box(pinnedRow).right)
    }

    @Test fun `it stays the same height in every mode and does not cover the messages`() {
        start()
        show(RemoteChip(dp(100)))
        val height = host.height
        for (mode in KeyboardMode.entries) {
            kv.setMode(mode)
            layOut()
            assertEquals(height, host.height)
        }
        kv.setMode(KeyboardMode.QWERTY)
        kv.setFieldContext(FieldKind.TEXT, incognito = false)
        kv.showGhostHud("Paste", "tap to paste", null, 5000)
        rig.draw()
        val pill = Rect().also { kv.hud.rect.round(it) }
        pill.offset(0, box(kv).top)
        assertTrue(pill.top >= box(strip).bottom)
        // And the pill still takes its tap.
        val (x, y) = pill.exactCenterX() to pill.exactCenterY()
        touch(MotionEvent.ACTION_DOWN, x, y)
        touch(MotionEvent.ACTION_UP, x, y)
        assertTrue(rig.listener.events.toString(), "hudPill" in rig.listener.events)
    }

    // --- Scrolling and clipping

    @Test fun `chips are clipped to the row while they scroll`() {
        start()
        val chips = Array(6) { RemoteChip(dp(150)) }
        val pin = RemoteChip(dp(40), pinned = true)
        show(*chips, pin)
        val views = chipViews(scroller)
        assertEquals(6, views.size)
        val range = scroller.getChildAt(0).width - scroller.width
        assertTrue(range > 0)
        for (x in listOf(0, 1, dp(75), dp(150), dp(400), range)) {
            scroller.scrollTo(x, 0)
            val window = box(scroller)
            var seen = 0
            for (v in views) {
                val p = painted(v)
                if (!p.isEmpty) seen++
                assertTrue("$x $p", p.isEmpty || window.contains(p))
                // Nothing that should be visible is lost.
                val expected = box(v)
                if (!expected.intersect(window)) expected.setEmpty()
                assertEquals(expected, p)
            }
            assertTrue(seen in 2..4)
        }
        // The pinned one did not move and ends at the edge.
        val pinned = chipViews(pinnedRow).single()
        assertEquals(box(pinned), painted(pinned))
        assertEquals(host.width - dp(6), box(pinned).right)
    }

    @Test fun `on black keys a chip is outlined like a key`() {
        fun outline(theme: Int): Int {
            start { themeId = theme }
            autofill.createRequest(Bundle())
            show(RemoteChip(300))
            val pill = (chipViews(host).single().background as InsetDrawable).drawable
            val state = ReflectionHelpers.getField<Any>(pill, "mGradientState")
            return ReflectionHelpers.getField(state, "mStrokeWidth")
        }
        assertTrue(outline(theme = 1) >= 1)
        assertTrue(outline(theme = 0) < 1)
    }

    @Test fun `a new set starts with its first suggestion, a late one keeps the place`() {
        start()
        attach()
        val slow = RemoteChip(dp(150), auto = false)
        show(*Array(7) { RemoteChip(dp(150)) }, slow)
        idle(300); layOut()
        scroller.scrollTo(dp(500), 0)
        slow.answer(); idle(); layOut()
        assertEquals(8, chipViews(scroller).size)
        assertEquals(dp(500), scroller.scrollX)
        // Even if the row is still moving.
        scroller.fling(dp(3000))
        show(*Array(5) { RemoteChip(dp(150)) })
        repeat(20) { idle(16); scroller.computeScroll() }
        assertEquals(0, scroller.scrollX)
        assertEquals(box(close).right, painted(chipViews(scroller).first()).left)
    }

    @Test fun `a wide pinned suggestion scrolls with the others`() {
        start()
        show(RemoteChip(dp(100)), RemoteChip(dp(300), pinned = true))
        assertEquals(0, pinnedRow.childCount)
        assertEquals(listOf(dp(100), dp(300)), chipViews(scroller).map { it.width })
    }

    // --- Sizes

    @Test fun `asks for the wrapped width at the strip's height, within the manager's limits`() {
        start()
        val usual = RemoteChip(dp(100))
        val low = RemoteChip(dp(100), spec = RemoteChip.spec(android.util.Size(1, 1), android.util.Size(500, dp(30))))
        val high = RemoteChip(dp(100), spec = RemoteChip.spec(android.util.Size(1, dp(60)), android.util.Size(500, dp(80))))
        show(usual, low, high)
        assertEquals(android.util.Size(-2, dp(40)), usual.asked)
        assertEquals(android.util.Size(-2, dp(30)), low.asked)
        assertEquals(android.util.Size(-2, dp(60)), high.asked)
        for (v in chipViews(host)) assertTrue(painted(v).let { it.top >= 0 && it.bottom <= dp(44) })
    }

    // --- Late, empty, stale and broken responses

    @Test fun `opens only when all views are there`() {
        start()
        val a = RemoteChip(dp(100), auto = false)
        val b = RemoteChip(dp(110), auto = false)
        show(a, b)
        assertShown(false)
        b.answer(); idle()
        assertShown(false)
        a.answer(); idle()
        assertShown(true)
        assertEquals(listOf(dp(100), dp(110)), chipViews(host).map { it.layoutParams.width })
    }

    @Test fun `a slow one is added in its place without touching the others`() {
        start()
        attach()
        val a = RemoteChip(dp(100))
        val slow = RemoteChip(dp(110), auto = false)
        val c = RemoteChip(dp(120))
        show(a, slow, c)
        assertShown(false)
        idle(300)
        assertShown(true)
        val first = chipViews(host)
        assertEquals(2, first.size)
        val moves = ArrayList<String>()
        assertTrue(first.all { it.isAttachedToWindow })
        for (v in first) v.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { moves += "in" }
            override fun onViewDetachedFromWindow(v: View) { moves += "out" }
        })
        slow.answer(); idle()
        assertEquals(listOf(dp(100), dp(110), dp(120)), chipViews(host).map { it.layoutParams.width })
        assertTrue(first.all { it in chipViews(host) })
        assertEquals(emptyList<String>(), moves)
    }

    @Test fun `views of an older response are dropped`() {
        start()
        val old = RemoteChip(dp(100), auto = false)
        show(old)
        show(RemoteChip(dp(130)))
        old.answer(); idle(1000)
        assertEquals(listOf(dp(130)), chipViews(host).map { it.layoutParams.width })

        val older = RemoteChip(dp(140), auto = false)
        show(older)
        // The last ones stay while the new ones are being made, but not forever.
        assertEquals(1, chipViews(host).size)
        idle(300)
        assertEquals(0, chipViews(host).size)
        show()
        older.answer(); idle(1000)
        assertEquals(0, chipViews(host).size)
        assertShown(false)
    }

    @Test fun `after the field changed a late view stays away`() {
        start()
        val late = RemoteChip(dp(100), auto = false)
        show(late)
        autofill.onFieldChanged()
        late.answer(); idle(1000)
        assertEquals(0, chipViews(host).size)
        assertShown(false)
    }

    @Test fun `failed views leave no gap, and no strip if all failed`() {
        start()
        val broken = RemoteChip(dp(100), auto = false)
        show(broken, RemoteChip(dp(110)))
        broken.answer(rendered = false); idle()
        assertEquals(listOf(dp(110)), chipViews(host).map { it.layoutParams.width })
        val broken2 = RemoteChip(dp(100), auto = false)
        show(broken2)
        broken2.answer(rendered = false); idle(1000)
        assertShown(false)
    }

    @Test fun `a suggestion that cannot be used again is skipped`() {
        start()
        val chip = RemoteChip(dp(100))
        show(chip)
        show(chip, RemoteChip(dp(110)))
        assertEquals(listOf(dp(110)), chipViews(host).map { it.layoutParams.width })
    }

    @Test fun `an empty response clears at once and closes the space a moment later`() {
        start()
        show(RemoteChip(dp(100)))
        show()
        assertEquals(0, chipViews(host).size)
        assertShown(true)
        idle(1000)
        assertShown(false)
    }

    @Test fun `the space stays open between two fields with suggestions`() {
        start()
        show(RemoteChip(dp(100)))
        val heights = ArrayList<Int>()
        fun step(ms: Long) { idle(ms); layOut(); heights += host.height }
        show(); step(0)
        autofill.onFieldChanged(); step(0)
        assertEquals(0, chipViews(host).size)
        step(200)
        show(RemoteChip(dp(120))); step(1000)
        assertEquals(1, heights.toSet().size)
        assertEquals(1, chipViews(host).size)
    }

    @Test fun `more suggestions than asked for are cut, pinned ones kept`() {
        start()
        val chips = Array(20) { RemoteChip(dp(50)) }
        show(*chips, RemoteChip(dp(40), pinned = true))
        assertEquals(8, chipViews(scroller).size)
        assertEquals(1, chipViews(pinnedRow).size)
        assertNull(chips[8].asked)
    }

    // --- Closing it

    @Test fun `the close button hides it for this field only`() {
        start()
        show(RemoteChip(dp(100)))
        close.performClick()
        assertShown(false)
        // Typing makes the system send a filtered set for the same field.
        val again = RemoteChip(dp(100))
        show(again)
        assertShown(false)
        assertNull(again.asked)
        autofill.onFieldChanged()
        show(RemoteChip(dp(100)))
        assertShown(true)
    }

    @Test fun `hiding the keyboard closes it without delay`() {
        start()
        show(RemoteChip(dp(100)))
        autofill.onKeyboardHidden()
        assertShown(false)
        assertEquals(0, chipViews(host).size)
    }

    // --- Touch

    private var downAt = 0L
    private fun touch(action: Int, x: Float, y: Float) {
        if (action == MotionEvent.ACTION_DOWN) downAt = SystemClock.uptimeMillis()
        val e = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, x, y, 0)
        host.dispatchTouchEvent(e)
        e.recycle()
    }

    @Test fun `nothing moves while a finger is on the keys`() {
        start()
        attach()
        val key = kv.keyLayout.keys.first { it.label.equals("g", ignoreCase = true) }.rect
        touch(MotionEvent.ACTION_DOWN, key.centerX(), key.centerY())
        val height = host.height
        show(RemoteChip(dp(100)))
        assertEquals(height, host.height)
        touch(MotionEvent.ACTION_UP, key.centerX(), key.centerY())
        assertEquals(listOf("letter g"), rig.listener.edits)
        idle(); layOut()
        assertEquals(height + dp(44), host.height)

        // The same key is now lower inside the window.
        touch(MotionEvent.ACTION_DOWN, key.centerX(), key.centerY() + dp(44))
        show()
        idle(1000); layOut()
        assertEquals(height + dp(44), host.height)
        touch(MotionEvent.ACTION_UP, key.centerX(), key.centerY() + dp(44))
        assertEquals(listOf("letter g", "letter g"), rig.listener.edits)
        idle(); layOut()
        assertEquals(height, host.height)
    }

    @Test fun `a tap in the strip never types`() {
        start()
        show(RemoteChip(dp(60)))
        for (x in listOf(dp(20), dp(50), dp(200), host.width - 5)) {
            touch(MotionEvent.ACTION_DOWN, x.toFloat(), dp(20).toFloat())
            touch(MotionEvent.ACTION_UP, x.toFloat(), dp(20).toFloat())
        }
        assertEquals(emptyList<String>(), rig.listener.events.filter { it != "layout" })
    }

    @Test fun `a drag over the chips scrolls and does not pick`() {
        start()
        show(*Array(6) { RemoteChip(dp(150)) })
        val y = dp(20).toFloat()
        touch(MotionEvent.ACTION_DOWN, dp(300).toFloat(), y)
        for (x in listOf(280, 240, 200, 120)) { idle(16); touch(MotionEvent.ACTION_MOVE, dp(x).toFloat(), y) }
        touch(MotionEvent.ACTION_UP, dp(120).toFloat(), y)
        assertTrue(scroller.scrollX > 0)
        // The end of a drag that stayed short arrives as a tap in this window.
        touch(MotionEvent.ACTION_DOWN, dp(200).toFloat(), y)
        touch(MotionEvent.ACTION_UP, dp(200).toFloat(), y)
        idle(500)
        assertEquals(0, picked)
    }

    @Test fun `a tap reported by the other process counts`() {
        start()
        val chip = RemoteChip(dp(100))
        show(chip)
        chip.tap(); idle()
        assertEquals(1, picked)
    }

    // --- Recreation, looks, screen readers

    @Test fun `the suggestions move to a new input view`() {
        start()
        show(RemoteChip(dp(100)), RemoteChip(dp(40), pinned = true))
        val chips = chipViews(host)
        val old = host
        val fresh = KeyboardCanvasView(rig.context, rig.prefs, rig.listener)
        host = autofill.wrap(fresh) as ViewGroup
        layOut()
        assertEquals(chips, chipViews(host))
        assertEquals(0, chipViews(old).size)
        assertShown(true)
        assertEquals(dp(44) + fresh.height, host.height)
        autofill.onFieldChanged(); idle(1000)
        assertShown(false)
    }

    @Test fun `an empty strip does not move to a new input view`() {
        start()
        attach()
        show(RemoteChip(dp(100)))
        val key = kv.keyLayout.keys.first { it.label.equals("g", ignoreCase = true) }.rect
        val old = host
        touch(MotionEvent.ACTION_DOWN, key.centerX(), key.centerY() + dp(44))
        show()
        idle(1000)
        assertShown(true)
        val fresh = KeyboardCanvasView(rig.context, rig.prefs, rig.listener)
        host = autofill.wrap(fresh) as ViewGroup
        layOut()
        assertShown(false)
        assertEquals(fresh.height, host.height)

        // The end of the old touch must not decide about the new view's strip.
        show(RemoteChip(dp(100)))
        val e = MotionEvent.obtain(0, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        old.dispatchTouchEvent(e)
        e.recycle()
        idle(1000)
        assertShown(true)
    }

    @Test fun `follows the theme`() {
        fun background() = (strip.background as android.graphics.drawable.ColorDrawable).color
        start { themeId = 2 }
        assertEquals(kv.paints.theme.bgColor, background())
        rig.prefs.themeId = 1
        kv.applyPrefs()
        autofill.applyTheme()
        assertEquals(kv.paints.theme.bgColor, background())
    }

    @Test fun `screen readers reach it before the keys`() {
        start()
        show(RemoteChip(dp(100)))
        assertEquals(strip, host.getChildAt(0))
        assertEquals(kv, host.getChildAt(1))
        assertNotNull(strip.accessibilityPaneTitle)
        assertEquals("Hide suggestions", close.contentDescription)
        assertTrue(close.isClickable)
        assertFalse(strip.isClickable)
        // The chips describe themselves; the keyboard adds nothing of its own.
        for (chip in chipViews(host)) {
            assertNull(chip.contentDescription)
            assertFalse(chip.isClickable)
        }
    }
}
