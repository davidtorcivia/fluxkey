package dev.fluxkey.ime.keys

import android.view.InputDevice
import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PadSourceTest {
    private val board = FakeKeyboard()
    private val timer = FakeTimer()
    private val done = ArrayList<Swipe>()
    private val swipes = PadSwipes(board, timer, { swipe, _ -> done += swipe }, { _, _ -> })
    private var pad: InputDevice? = null
    private val devices = HashMap<Int, InputDevice>()
    private val source = PadSource(board, swipes, { pad }, devices::get)

    private fun motion(
        action: Int, x: Float, y: Float, ms: Long, from: Int = InputDevice.SOURCE_TOUCHPAD, deviceId: Int = 77,
    ): MotionEvent = MotionEvent.obtain(1_000_000, 1_000_000 + ms, action, x, y, 1f, 1f, 0, 1f, 1f, deviceId, 0).also { it.source = from }

    private fun send(action: Int, x: Float, y: Float, ms: Long): Boolean {
        timer.moveTo(1_000_000 + ms)
        return source.onMotion(motion(action, x, y, ms))
    }

    /** Down, moves and up over [ms]. */
    private fun flick(x1: Float, y1: Float, x2: Float, y2: Float, from: Long = 0, ms: Long = 120, doors: Int = 1) {
        for (t in 0..ms step 10) {
            val action = if (t == 0L) MotionEvent.ACTION_DOWN else if (t == ms) MotionEvent.ACTION_UP else MotionEvent.ACTION_MOVE
            repeat(doors) { assertTrue(send(action, x1 + (x2 - x1) * t / ms, y1 + (y2 - y1) * t / ms, from + t)) }
        }
        timer.moveTo(1_000_000 + from + ms + 100)
    }

    @Test
    fun `a flick on the keys`() {
        assertFalse(source.isSeen)
        flick(700f, 300f, 400f, 300f)
        assertEquals(listOf(Swipe.LEFT), done)
        assertTrue(source.isSeen)
    }

    @Test
    fun `the size comes from the device`() {
        // 210 of 1440 is 158 of 1080, 210 of 300 is 525 of 750.
        pad = inputDevice(6, "touchPad", InputDevice.SOURCE_TOUCHPAD, width = 1440f, height = 300f)
        flick(400f, 100f, 610f, 100f)
        assertEquals(emptyList<Swipe>(), done)
        flick(400f, 280f, 400f, 180f, from = 1000)
        assertEquals(listOf(Swipe.UP), done)
        flick(400f, 100f, 700f, 100f, from = 2000)
        assertEquals(listOf(Swipe.UP, Swipe.RIGHT), done)
    }

    @Test
    fun `two doors count once`() {
        flick(700f, 300f, 400f, 300f, doors = 2)
        flick(700f, 300f, 400f, 300f, from = 1000, doors = 2)
        assertEquals(listOf(Swipe.LEFT, Swipe.LEFT), done)
    }

    @Test
    fun `the second door may bring everything later and at once`() {
        flick(700f, 300f, 400f, 300f)
        assertTrue(source.onMotion(motion(MotionEvent.ACTION_DOWN, 700f, 300f, 0)))
        val late = motion(MotionEvent.ACTION_MOVE, 675f, 300f, 10)
        for (t in 20..110L step 10) late.addBatch(1_000_000 + t, 700f - 2.5f * t, 300f, 1f, 1f, 0)
        assertTrue(source.onMotion(late))
        assertTrue(source.onMotion(motion(MotionEvent.ACTION_UP, 400f, 300f, 120)))
        timer.moveTo(1_001_000)
        assertEquals(listOf(Swipe.LEFT), done)
    }

    @Test
    fun `samples in between are read`() {
        // Seen without them, the thumb jumps, and that is no swipe.
        send(MotionEvent.ACTION_DOWN, 700f, 300f, 0)
        val move = motion(MotionEvent.ACTION_MOVE, 676f, 300f, 2)
        for (t in 4..28L step 2) move.addBatch(1_000_000 + t, 700f - 12 * t, 300f, 1f, 1f, 0)
        timer.moveTo(1_000_028)
        source.onMotion(move)
        send(MotionEvent.ACTION_UP, 360f, 300f, 29)
        timer.moveTo(1_000_200)
        assertEquals(listOf(Swipe.LEFT), done)
    }

    @Test
    fun `a move can begin a touch`() {
        for (t in 0..120L step 10) assertTrue(send(MotionEvent.ACTION_MOVE, 700f - 2.5f * t, 300f, t))
        timer.moveTo(1_000_300)
        assertEquals(listOf(Swipe.LEFT), done)
    }

    @Test
    fun `without a field the app scrolls`() {
        for ((from, field) in listOf(0L to KeyFieldKind.NONE, 1000L to KeyFieldKind.KEYS)) {
            board.field = field
            assertFalse(send(MotionEvent.ACTION_DOWN, 700f, 300f, from))
            // A touch belongs to whoever got its beginning.
            board.field = KeyFieldKind.TEXT
            assertFalse(send(MotionEvent.ACTION_MOVE, 500f, 300f, from + 50))
            assertFalse(send(MotionEvent.ACTION_UP, 400f, 300f, from + 100))
            timer.moveTo(1_000_300 + from)
        }
        assertTrue(done.isEmpty())
        assertTrue("but we know that the keys can feel", source.isSeen)
    }

    @Test
    fun `other devices are not ours`() {
        for (other in listOf(InputDevice.SOURCE_MOUSE, InputDevice.SOURCE_JOYSTICK, InputDevice.SOURCE_TOUCHSCREEN)) {
            assertFalse(source.onMotion(motion(MotionEvent.ACTION_MOVE, 1f, 1f, 0, from = other)))
        }
        assertFalse(source.isSeen)
    }

    @Test
    fun `the device is known by its name, and an outside touchpad is not ours`() {
        devices[6] = inputDevice(6, "touchPad", InputDevice.SOURCE_KEYBOARD, width = 1079f, height = 748.75f)
        devices[8] = inputDevice(8, "Magic", InputDevice.SOURCE_TOUCHPAD, isExternal = true)
        assertFalse(source.onMotion(motion(MotionEvent.ACTION_DOWN, 1f, 1f, 0, deviceId = 8)))
        assertTrue(source.onMotion(motion(MotionEvent.ACTION_DOWN, 1f, 1f, 0, from = InputDevice.SOURCE_KEYBOARD, deviceId = 6)))
    }

    @Test
    fun `more fingers are for the phone`() {
        send(MotionEvent.ACTION_DOWN, 700f, 300f, 0)
        send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 700f, 300f, 10)
        for (t in 20..110L step 10) send(MotionEvent.ACTION_MOVE, 700f - 2.5f * t, 300f, t)
        send(MotionEvent.ACTION_UP, 400f, 300f, 120)
        timer.moveTo(1_000_300)
        assertTrue(done.isEmpty())
        flick(700f, 300f, 400f, 300f, from = 1000)
        assertEquals(listOf(Swipe.LEFT), done)
    }
}
