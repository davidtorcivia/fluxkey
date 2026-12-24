package dev.fluxkey.ime.keys

import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import dev.fluxkey.ime.FakeEditor
import dev.fluxkey.ime.FluxKeyImeService
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** Two thumbs on the keys of the phone. What the keyboard leaves alone gets to the editor, as from the system. */
internal class RealKeys(private val ime: () -> FluxKeyImeService, private val editor: () -> FakeEditor?) {
    /** What went to the app. */
    val left = ArrayList<KeyEvent>()
    private val downMs = HashMap<String, Long>()
    private var meta = 0

    /** The number of the keyboard, and whether the phone knows its keys. */
    var deviceId = 0

    fun later(ms: Long) = ShadowSystemClock.advanceBy(Duration.ofMillis(ms))
    fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Lets what waits for a time happen at that time. */
    fun pass(ms: Long) = repeat((ms / 10).toInt()) {
        later(10)
        idle()
    }

    fun down(name: String, repeat: Int = 0): Boolean {
        meta = meta or bits(name)
        if (repeat == 0) downMs[name] = SystemClock.uptimeMillis()
        return send(name, KeyEvent.ACTION_DOWN, repeat)
    }

    fun up(name: String): Boolean {
        meta = meta and bits(name).inv()
        return send(name, KeyEvent.ACTION_UP, 0).also { downMs.remove(name) }
    }

    fun press(name: String, ms: Long = 5): Boolean {
        val isOurs = down(name)
        later(ms)
        up(name)
        return isOurs
    }

    /** [name] while [held] is down. */
    fun chord(held: String, name: String, ms: Long = 60) {
        down(held)
        later(ms)
        press(name)
        later(20)
        up(held)
    }

    fun forget() {
        downMs.clear()
        meta = 0
    }

    private fun send(name: String, action: Int, repeat: Int): Boolean {
        val (code, scan) = Keys.codeOf(name)
        val now = SystemClock.uptimeMillis()
        val event = KeyEvent(downMs[name] ?: now, now, action, code, repeat, meta, deviceId, scan, KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD)
        val isOurs = if (action == KeyEvent.ACTION_DOWN) ime().onKeyDown(code, event) else ime().onKeyUp(code, event)
        if (!isOurs) {
            left += event
            editor()?.key(event)
        }
        return isOurs
    }

    private fun bits(name: String) = when (name) {
        Keys.SHIFT -> KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_RIGHT_ON
        "left shift" -> KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        Keys.ALT -> KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON
        Keys.SYM -> KeyEvent.META_SYM_ON
        else -> 0
    }

    // The surface of the keys

    /** Where its touches come in. */
    var door: (MotionEvent) -> Boolean = { ime().onGenericMotionEvent(it) }

    fun swipe(swipe: Swipe) = when (swipe) {
        Swipe.LEFT -> slide(-300f, 0f)
        Swipe.RIGHT -> slide(300f, 0f)
        Swipe.UP -> slide(0f, -260f)
        Swipe.DOWN -> slide(0f, 260f)
    }

    /** A thumb that goes so far in 100 ms, and what comes of it. */
    fun slide(x: Float, y: Float) {
        later(200)
        val start = SystemClock.uptimeMillis()
        for (t in 0..100L step 10) {
            if (t > 0) later(10)
            val action = if (t == 0L) MotionEvent.ACTION_DOWN else if (t == 100L) MotionEvent.ACTION_UP else MotionEvent.ACTION_MOVE
            touch(action, 540f + x * (t / 100f - 0.5f), 375f + y * (t / 100f - 0.5f), start)
        }
        pass(60)
    }

    fun touch(action: Int, x: Float, y: Float, startMs: Long): Boolean {
        val event = MotionEvent.obtain(startMs, SystemClock.uptimeMillis(), action, x, y, 1f, 1f, 0, 1f, 1f, 77, 0)
        event.source = InputDevice.SOURCE_TOUCHPAD
        return door(event).also { event.recycle() }
    }
}

/** The phone has keys of its own, and they were used before. */
internal fun FluxKeyImeService.haveKeys() {
    val device = keys.javaClass.getDeclaredField("device").apply { isAccessible = true }.get(keys)
    device.javaClass.getDeclaredField("isBuiltInProven").apply { isAccessible = true }.set(device, true)
    keys.javaClass.getDeclaredMethod("update").apply { isAccessible = true }.invoke(keys)
}

/** The key that a sign is printed on. */
internal fun keyOf(sign: String): String? = Keys.letters.firstOrNull { "${Keys.signOf(it)}" == sign }?.toString()
