package dev.fluxkey.ime.view

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Insets
import android.view.View
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import dev.fluxkey.ime.FieldKind
import dev.fluxkey.ime.KeyAction
import dev.fluxkey.ime.KeyboardMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

const val WITH_REAL_KEYS = "w432dp-h480dp-port-notnight-400dpi"

/** Dictation while real keys are in use: the page, and no keys under it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PageOnlyTest {
    private fun rig(qualifiers: String = WITH_REAL_KEYS, hand: Int = 0) = KeyboardRig(qualifiers, { oneHandedMode = hand }).apply {
        view.isPageOnly = true
        layout()
    }

    private var rig = rig()
    private val panel get() = rig.view.voicePanel
    private var bitmap = Bitmap.createBitmap(rig.view.width, rig.view.height, Bitmap.Config.ARGB_8888)

    @After
    fun animationsOn() = animate(1f)

    private fun animate(scale: Float) {
        ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType).invoke(null, scale)
    }

    private fun frames(ms: Int) = repeat(ms / 16) {
        rig.idle(16)
        bitmap.eraseColor(0)
        rig.view.draw(Canvas(bitmap))
    }

    private fun isEmpty() = IntArray(bitmap.width * bitmap.height).also { bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height) }.all { it == 0 }

    /** The first and last row of pixels that are not all of one colour, and the same for columns. */
    private fun ink(): List<Int> {
        val paper = bitmap.getPixel(0, 0)
        val rows = (0 until bitmap.height).filter { y -> (0 until bitmap.width).any { bitmap.getPixel(it, y) != paper } }
        val columns = (0 until bitmap.width).filter { x -> (0 until bitmap.height).any { bitmap.getPixel(x, it) != paper } }
        return listOf(rows.first(), rows.last(), columns.first(), columns.last())
    }

    @Test
    fun itIsLowAndAsWideAsTheScreen() {
        assertEquals(1080, rig.view.width)
        assertEquals(430, rig.view.height)
        rig = rig(hand = 2)
        assertEquals(0f, rig.view.keyLayout.dockLeft)
        assertEquals(1080f, rig.view.keyLayout.dockRight)
        assertFalse(rig.view.keyLayout.isDocked)
        // It leaves more than half of a low screen to the app.
        rig = rig("w891dp-h360dp-land-notnight-420dpi")
        assertTrue(rig.view.height < 180 * rig.dp)
    }

    @Test
    fun whatIsAroundItCanSayHowHighItIs() {
        fun exactly(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
        rig.view.measure(exactly(1080), exactly(300))
        assertEquals(300, rig.view.measuredHeight)
        rig.view.measure(exactly(1080), View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.AT_MOST))
        assertEquals(430, rig.view.measuredHeight)
    }

    @Test
    fun nobodyIsToldWhereTheLettersAre() {
        rig.view.enterLabel = "SEND"
        rig.view.setFieldContext(FieldKind.EMAIL, incognito = true)
        rig.view.applyPrefs()
        rig.view.setMode(KeyboardMode.SYMBOLS_1)
        rig.view.setMode(KeyboardMode.QWERTY)
        rig.layout()
        rig.view.openVoice()
        frames(400)
        rig.view.closeVoice()
        frames(1000)
        assertFalse("layout" in rig.listener.events)
        assertTrue(rig.view.keyLayout.keys.isEmpty())
        rig.view.isPageOnly = false
        rig.layout()
        assertEquals(1, rig.listener.events.count { it == "layout" })
        assertTrue(rig.view.keyLayout.keys.any { it.action == KeyAction.SPACE })
    }

    @Test
    fun theKeysAreAsTheyWereAfterIt() {
        fun keys() = rig.draw()
        val never = KeyboardRig(WITH_REAL_KEYS).draw()
        rig.view.openVoice()
        frames(400)
        rig.view.closeVoice(false)
        frames(48)
        rig.view.isPageOnly = false
        rig.layout()
        assertTrue(keys().sameAs(never))
        // And so is the dictation on them.
        rig.view.openVoice()
        rig.draw()
        assertTrue(panel.cancelRect.top > 60 * rig.dp)
        assertTrue(panel.cancelRect.right < panel.doneRect.left)
    }

    @Test
    fun itComesFromNothingAndGoesThere() {
        var gone = 0
        rig.view.onPageGone = { gone++ }
        frames(32)
        assertTrue(isEmpty())
        for (isKept in listOf(true, false)) {
            gone = 0
            rig.view.openVoice()
            frames(400)
            assertEquals(Color.alpha(bitmap.getPixel(5, 5)), 255)
            panel.text = "See you at the lake"
            frames(1500)
            rig.view.closeVoice(isKept)
            frames(96)
            assertEquals(0, gone)
            assertFalse(isEmpty())
            frames(1200)
            rig.idle(1)
            assertTrue(isEmpty())
            assertEquals(1, gone)
        }
    }

    @Test
    fun whoSpeaksAgainAtOnceKeepsThePage() {
        var gone = 0
        rig.view.onPageGone = { gone++ }
        rig.view.openVoice()
        frames(400)
        rig.view.closeVoice(false)
        frames(64)
        rig.view.openVoice()
        frames(1000)
        assertEquals(0, gone)
        assertTrue(panel.isOpen && !isEmpty())
    }

    @Test
    fun thePageCanTakeOverFromTheKeysInTheMiddle() {
        rig = KeyboardRig(WITH_REAL_KEYS)
        var gone = 0
        rig.view.onPageGone = { gone++ }
        rig.view.openVoice()
        rig.draw()
        panel.text = "See you"
        rig.view.isPageOnly = true
        rig.layout()
        bitmap = Bitmap.createBitmap(rig.view.width, rig.view.height, Bitmap.Config.ARGB_8888)
        frames(1500)
        assertEquals("See you", panel.page.lines().joinToString(" "))
        rig.view.closeVoice()
        frames(1500)
        assertTrue(isEmpty())
        assertEquals(1, gone)
    }

    @Test
    fun withoutAnimationsItIsThereAndGoneAtOnce() {
        animate(0f)
        var gone = 0
        rig.view.onPageGone = { gone++ }
        rig.view.openVoice()
        panel.text = "Hello there"
        frames(16)
        assertFalse(isEmpty())
        rig.view.closeVoice()
        frames(16)
        rig.idle(1)
        assertTrue(isEmpty())
        assertEquals(1, gone)
    }

    @Test
    fun theWritingStaysOnThePage() {
        rig.view.openVoice()
        frames(400)
        val words = "I just got home and the keys are by the door, so come over whenever you want and we will have some dinner in the garden".split(" ")
        for (i in words.indices) {
            panel.level = if (i % 3 == 0) 0.9f else 0.4f
            panel.text = words.take(i + 1).joinToString(" ")
            frames(320)
            val (_, bottom, left, right) = ink()
            assertTrue("$bottom", bottom <= bitmap.height - 3 * rig.dp)
            assertTrue("$left $right", left >= 8 * rig.dp && right <= bitmap.width - 8 * rig.dp)
        }
        frames(1500)
        assertTrue("${ink()}", ink()[0] >= 3 * rig.dp)
        assertEquals(words.takeLast(12), panel.page.lines().joinToString(" ").split(" ").takeLast(12))
        assertEquals(3, panel.javaClass.getDeclaredField("rows").apply { isAccessible = true }.getInt(panel))
        assertTrue(panel.page.lastLine >= 3)
    }

    @Test
    fun itStandsOnTheNavigationBar() {
        val bar = 50
        rig.view.dispatchApplyWindowInsets(
            WindowInsets.Builder().setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, bar)).build(),
        )
        rig.layout()
        assertEquals(430 + bar, rig.view.height)
        bitmap = Bitmap.createBitmap(rig.view.width, rig.view.height, Bitmap.Config.ARGB_8888)
        rig.view.openVoice()
        frames(400)
        panel.text = "gypsy"
        frames(1500)
        assertTrue(ink()[1] < 430)
        assertEquals("the paper goes on under it", bitmap.getPixel(0, 0), bitmap.getPixel(500, 430 + bar - 1))
    }

    @Test
    fun noSizeIsTooSmall() {
        for (width in listOf(1, 40, 130, 1080)) for (height in listOf(1, 20, 60, 200)) {
            rig.view.layout(0, 0, width, height)
            rig.view.openVoice()
            frames(100)
            panel.level = 1f
            panel.text = "Hello there my friend"
            frames(300)
            rig.view.closeVoice()
            frames(300)
        }
    }

    @Test
    fun onlyTheMiddleTakesATouchAndNothingDoesAfterIt() {
        rig.view.openVoice()
        frames(400)
        rig.tap(rig.x(0.05f), rig.view.height - 5f)
        rig.tap(rig.x(0.95f), 5f)
        assertEquals(emptyList<String>(), rig.listener.edits)
        rig.tap(rig.x(0.5f), rig.view.height * 0.5f)
        assertEquals(listOf("voiceDone"), rig.listener.edits)
        rig.view.closeVoice()
        for (i in 0..9) rig.tap(rig.x(0.05f + 0.1f * i), rig.view.height * 0.5f)
        assertEquals(listOf("voiceDone"), rig.listener.edits)
    }

    @Test
    fun aScreenReaderFindsCancelAndDone() {
        fun nodes() = (0..400).mapNotNull { rig.view.accessibilityNodeProvider.createAccessibilityNodeInfo(it) }
        assertEquals(emptyList<AccessibilityNodeInfo>(), nodes())
        rig.view.openVoice()
        assertEquals(listOf("Cancel", "Done"), nodes().map { it.contentDescription.toString() })
    }
}
