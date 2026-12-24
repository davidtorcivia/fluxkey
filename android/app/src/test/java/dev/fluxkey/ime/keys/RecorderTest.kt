package dev.fluxkey.ime.keys

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RecorderTest {
    private val recorder = Recorder("About this phone", 1000) { "device $it" }
    private fun lines() = recorder.text().lines()

    private fun key(code: Int, at: Long, scan: Int = 0, action: Int = KeyEvent.ACTION_DOWN, repeat: Int = 0, meta: Int = 0, device: Int = 3, flags: Int = 0) =
        recorder.key(KeyEvent(at, at, action, code, repeat, meta, device, scan, flags, InputDevice.SOURCE_KEYBOARD), at + 4)

    private fun motion(action: Int, at: Long, x: Float, y: Float, device: Int = 7) =
        MotionEvent.obtain(at, at, action, 1, arrayOf(MotionEvent.PointerProperties().apply { id = 0 }),
            arrayOf(MotionEvent.PointerCoords().apply { this.x = x; this.y = y }), 0, 0, 1f, 1f, device, 0, InputDevice.SOURCE_TOUCHPAD, 0)

    private fun type(sentence: String, from: Long) = sentence.indices.forEach { key(KeyEvent.KEYCODE_A, from + it * 10, 30) }

    @Test fun `each key has its codes, its times and its delay`() {
        key(KeyEvent.KEYCODE_E, 1200, 18)
        key(KeyEvent.KEYCODE_E, 1261, 18, KeyEvent.ACTION_UP, flags = KeyEvent.FLAG_CANCELED)
        key(KeyEvent.KEYCODE_R, 1300, 19, meta = KeyEvent.META_ALT_ON)
        val lines = lines()
        assertTrue("d 200 33 18 0 0x0 4" in lines)
        assertTrue("u 261 33 18 0 0x0 4 cancelled" in lines)
        assertTrue("d 300 46 19 0 0x2 4" in lines)
        assertEquals("one line about each device", 1, lines.count { it == "device 3" })
    }

    @Test fun `the first event of each key is told in full, also of one without a name`() {
        repeat(3) { key(403, 1100L + it, 251) }
        key(KeyEvent.KEYCODE_SYM, 1200, 253)
        val first = lines().filter { it.startsWith("first") }
        assertEquals(2, first.size)
        assertTrue(first[0], "403 scan 251 device 3 source 0x101" in first[0])
        assertTrue(first[1], " 63 scan 253" in first[1])
    }

    @Test fun `a key was held once it was down for long or repeated, whatever it is called`() {
        fun up(code: Int, scan: Int, down: Long, at: Long) = recorder.key(KeyEvent(down, at, KeyEvent.ACTION_UP, code, 0, 0, 3, scan, 0, InputDevice.SOURCE_KEYBOARD), at)
        key(403, 1100, 251)
        up(403, 251, 1100, 1190)
        assertFalse("a short press", recorder.wasHeld(403, 251))
        key(403, 1200, 251)
        up(403, 251, 1200, 1700)
        assertTrue(recorder.wasHeld(403, 251) && recorder.wasHeld(0, 251) && recorder.wasHeld(403, 0))
        key(KeyEvent.KEYCODE_Q, 2000, 16)
        assertFalse(recorder.wasHeld(KeyEvent.KEYCODE_Q, 16))
        key(KeyEvent.KEYCODE_Q, 2400, 16, repeat = 1)
        assertTrue(recorder.wasHeld(KeyEvent.KEYCODE_Q, 16))
        assertFalse(recorder.wasHeld(KeyEvent.KEYCODE_W, 17))
    }

    @Test fun `a held key tells when it repeats, but does not fill the file`() {
        for (i in 0..200) key(KeyEvent.KEYCODE_DEL, 1000L + i * 50, 14, repeat = i)
        assertEquals(3, lines().count { Regex("d \\d.*").matches(it) })
    }

    @Test fun `every sample of a touch is there`() {
        recorder.pad(motion(MotionEvent.ACTION_DOWN, 1500, 10f, 20f))
        recorder.pad(motion(MotionEvent.ACTION_MOVE, 1508, 12.34f, 20f).apply { addBatch(1516, arrayOf(MotionEvent.PointerCoords().apply { x = -3.5f; y = 599f }), 0) })
        recorder.pad(motion(MotionEvent.ACTION_UP, 1530, 14f, 22f))
        assertEquals(listOf("b 500 10 20", "m 508 12.3 20", "m 516 -3.5 599", "e 530 14 22"), lines().filter { Regex("[bme] \\d.*").matches(it) })
        assertEquals(1, lines().count { it.startsWith("first 500 motion device 7 source 0x100008") })
    }

    @Test fun `Enter goes on to the next sentence once something was typed`() {
        key(KeyEvent.KEYCODE_ENTER, 1001, 28)
        assertEquals("nothing typed yet", 0, recorder.step)
        type("abc", 1100)
        key(KeyEvent.KEYCODE_DEL, 1200, 14)
        key(KeyEvent.KEYCODE_SHIFT_LEFT, 1210, 42)
        assertEquals(2, recorder.typed)
        assertFalse(recorder.isTyped)
        type(Recorder.SENTENCES[0], 1300)
        assertTrue(recorder.isTyped)
        key(KeyEvent.KEYCODE_ENTER, 3000, 28)
        assertEquals(1 to 0, recorder.step to recorder.typed)
        assertTrue("sentence 2000 2 " + Recorder.SENTENCES[1] in lines())
    }

    @Test fun `after the last sentence come the other keys, and nothing after them`() {
        repeat(20) {
            key(KeyEvent.KEYCODE_A, 1100L + it, 30)
            key(KeyEvent.KEYCODE_ENTER, 1100L + it, 28)
        }
        assertEquals(20 to null, recorder.step to recorder.sentence)
        assertFalse(recorder.isTyped)
        key(KeyEvent.KEYCODE_A, 2000, 30)
        key(KeyEvent.KEYCODE_ENTER, 2100, 28)
        assertEquals(20, recorder.step)
        assertTrue("d 1000 29 30 0 0x0 4" in lines())
    }

    @Test fun `it stays a small file whatever happens`() {
        repeat(100_000) { recorder.pad(motion(MotionEvent.ACTION_MOVE, 2000L + it, it % 1000f, 300f)) }
        assertTrue("${recorder.text().length}", recorder.text().length < 1_600_000)
    }

    @Test fun `the sentences need every letter, and can be typed without searching`() {
        assertEquals(20, Recorder.SENTENCES.size)
        assertEquals(20, Recorder.SENTENCES.toSet().size)
        val all = Recorder.SENTENCES.joinToString("").lowercase()
        for (c in 'a'..'z') assertTrue("$c", all.count { it == c } >= 2)
        assertTrue(Recorder.SENTENCES.all { s -> s.length < 60 && s.all { it in ' '..'~' } })
    }
}
