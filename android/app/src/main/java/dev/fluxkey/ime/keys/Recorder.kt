package dev.fluxkey.ime.keys

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * What the keys and their surface report while the user types [SENTENCES] on the Keys page, as lines of text. Key codes
 * are as good as text, so nothing outside that page may ever come in here.
 *
 * Times are milliseconds since [start].
 */
internal class Recorder(about: String, private val start: Long, private val describe: (Int) -> String = ::describeDevice) {
    private val out = StringBuilder(about).append(LEGEND)
    private val devices = HashSet<Int>()
    private val keys = HashSet<Long>()
    private val held = HashSet<Long>()
    private val pads = HashSet<Long>()

    /** Which sentence is being typed. After the last one every key is held once. */
    var step = 0
        private set

    /** How far it has been typed. Which letters it were does not matter here. */
    var typed = 0
        private set

    val sentence: String? get() = SENTENCES.getOrNull(step)

    /** Also counts while the phone sleeps, which the times of events do not. */
    private var usedAt = SystemClock.elapsedRealtime()

    /** Nothing is left to type of the present sentence. */
    val isTyped: Boolean get() = sentence.let { it != null && typed >= it.length }

    init {
        tellStep(start)
    }

    fun key(e: KeyEvent, now: Long) {
        usedAt = SystemClock.elapsedRealtime()
        val isDown = e.action == KeyEvent.ACTION_DOWN
        tellDevice(e.deviceId)
        val key = e.keyCode.toLong() shl 32 or e.scanCode.toLong()
        if (e.repeatCount > 0 || !isDown && e.eventTime - e.downTime >= HELD_MS) held.add(key)
        if (keys.add(key)) {
            line("first", e.eventTime).append(' ').append(KeyEvent.keyCodeToString(e.keyCode)).append(' ').append(e.keyCode)
                .append(" scan ").append(e.scanCode).append(" device ").append(e.deviceId)
                .append(" source ").append(hex(e.source)).append(" flags ").append(hex(e.flags))
                .append(" plain ").append(e.getUnicodeChar(0)).append(" shift ").append(e.getUnicodeChar(KeyEvent.META_SHIFT_ON))
                .append(" alt ").append(e.getUnicodeChar(KeyEvent.META_ALT_ON))
        }
        // The first repeats tell the delay and the rate.
        if (e.repeatCount <= 2 && hasRoom()) {
            line(if (isDown) "d" else "u", e.eventTime)
                .append(' ').append(e.keyCode).append(' ').append(e.scanCode).append(' ').append(e.repeatCount)
                .append(' ').append(hex(e.metaState)).append(' ').append(now - e.eventTime)
            if (e.isCanceled) out.append(" cancelled")
        }
        if (isDown && e.repeatCount == 0) advance(e)
    }

    private fun advance(e: KeyEvent) {
        when (e.keyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> if (typed > 0 && sentence != null) {
                step++
                typed = 0
                tellStep(e.eventTime)
            }
            KeyEvent.KEYCODE_DEL -> typed = maxOf(0, typed - 1)
            else -> if (e.getUnicodeChar(0) >= ' '.code || e.keyCode == KeyEvent.KEYCODE_SPACE) typed++
        }
    }

    fun pad(e: MotionEvent) {
        usedAt = SystemClock.elapsedRealtime()
        tellDevice(e.deviceId)
        val kind = when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> "b"
            MotionEvent.ACTION_MOVE -> "m"
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> "e"
            MotionEvent.ACTION_CANCEL -> "x"
            else -> "a" + e.actionMasked
        }
        if (pads.add(e.deviceId.toLong() shl 32 or e.source.toLong())) {
            line("first", e.eventTime).append(" motion device ").append(e.deviceId).append(" source ").append(hex(e.source))
                .append(" tool ").append(e.getToolType(0)).append(" pressure ").append(e.pressure).append(" size ").append(e.size)
                .append(" touch ").append(e.touchMajor).append(" scroll ").append(e.getAxisValue(MotionEvent.AXIS_HSCROLL))
                .append(' ').append(e.getAxisValue(MotionEvent.AXIS_VSCROLL))
        }
        if (!hasRoom()) return
        for (i in 0 until e.historySize) for (p in 0 until e.pointerCount) {
            sample("m", e.getHistoricalEventTime(i), e.getHistoricalX(p, i), e.getHistoricalY(p, i), e.getPointerId(p))
        }
        for (p in 0 until e.pointerCount) {
            val own = e.actionMasked != MotionEvent.ACTION_POINTER_DOWN && e.actionMasked != MotionEvent.ACTION_POINTER_UP || p == e.actionIndex
            sample(if (own) kind else "m", e.eventTime, e.getX(p), e.getY(p), e.getPointerId(p))
        }
    }

    private fun sample(kind: String, at: Long, x: Float, y: Float, pointer: Int) {
        line(kind, at).append(' ').tenths(x).append(' ').tenths(y)
        if (pointer != 0) out.append(' ').append(pointer)
    }

    /** Something came between the user and the page, or went away again. */
    fun focus(isHere: Boolean, now: Long) {
        line(if (isHere) "back" else "away", now)
    }

    fun text(): String = out.toString() + "\n"

    /** Whether this key was down long enough to tell what the phone makes of that. */
    fun wasHeld(code: Int, scan: Int) = held.any { (it.toInt() == scan && scan != 0) || (it shr 32).toInt() == code }

    private fun tellStep(at: Long) {
        line("sentence", at).append(' ').append(step + 1).append(' ').append(sentence ?: "The other keys")
    }

    private fun tellDevice(id: Int) {
        if (devices.add(id)) out.append('\n').append(describe(id))
    }

    private fun line(kind: String, at: Long) = out.append('\n').append(kind).append(' ').append(at - start)

    private fun hasRoom() = out.length < MOST

    private fun StringBuilder.tenths(v: Float): StringBuilder {
        val n = (abs(v) * 10).roundToInt()
        if (v < 0 && n > 0) append('-')
        append(n / 10)
        if (n % 10 != 0) append('.').append(n % 10)
        return this
    }

    companion object {
        /** The one that is running. It outlives the activity, which the first key after a pause can restart. */
        var current: Recorder? = null

        /** Nobody who comes back after so long knows that it still runs. What was done was saved when the page went away. */
        fun endIfLeft() {
            if (current?.let { SystemClock.elapsedRealtime() - it.usedAt > LEFT_MS } == true) current = null
        }

        private const val LEFT_MS = 5 * 60_000L
        private const val HELD_MS = 500L
        private const val MOST = 1_500_000
        private const val LEGEND = "\n" +
            "d u: key down, up: time, key code, scan code, repeat, modifiers, delay\n" +
            "b m e x: touch begins, moves, ends, is cancelled: time, x, y, pointer if not 0"

        private fun file(app: Context) = File(app.noBackupFilesDir, "keys.txt")

        fun exists(app: Context) = file(app).isFile

        fun save(app: Context, text: String) {
            val new = File(app.noBackupFilesDir, "keys.new")
            runCatching {
                new.writeText(text)
                new.renameTo(file(app))
            }.onFailure { new.delete() }
        }

        fun delete(app: Context) {
            file(app).delete()
        }

        /** False if [uri] could not be written. */
        fun export(app: Context, uri: Uri): Boolean = runCatching {
            // "wt" because plain "w" may leave the tail of a longer file that is being replaced.
            val out = runCatching { app.contentResolver.openOutputStream(uri, "wt") }.getOrNull() ?: app.contentResolver.openOutputStream(uri)!!
            out.use { to -> file(app).inputStream().use { it.copyTo(to) } }
        }.isSuccess

        /** The phone, the app, the screen and everything keys or touches can come from. */
        fun about(app: Context): String {
            val screen = app.resources.displayMetrics
            val config = app.resources.configuration
            val version = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull()
            return "FluxKey $version keys\n${Build.MANUFACTURER} ${Build.MODEL}, ${Build.DISPLAY}, Android ${Build.VERSION.RELEASE}\n" +
                "screen ${screen.widthPixels} ${screen.heightPixels} density ${screen.density}, ${config.screenWidthDp} by ${config.screenHeightDp} dp, " +
                "keyboard ${config.keyboard} ${config.hardKeyboardHidden}\n" +
                InputDevice.getDeviceIds().joinToString("\n", transform = ::describeDevice)
        }

        /** Every letter, most of them often, and the common signs. */
        val SENTENCES = listOf(
            "See you at the station in ten minutes.",
            "Could you bring the big black umbrella?",
            "We just moved the meeting to 3:45 again.",
            "Thanks, that was a really lovely evening!",
            "The quick brown fox jumps over the lazy dog.",
            "I don't think she knows about the party yet.",
            "Please send me the address when you can.",
            "It costs 12 for two, or 7 if you book early.",
            "My phone was on silent, sorry I missed you.",
            "Which of these photos should we print?",
            "He quietly fixed the zip on her jacket.",
            "Dinner is ready, come down before it gets cold!",
            "There is a great little bakery by the bridge.",
            "Room 206 is on the left, next to the lift.",
            "Let's take a walk along the river tomorrow.",
            "How many people are coming on Saturday?",
            "The train was late, so we took a taxi home.",
            "Keep the receipt (it is in the blue box).",
            "I'll be back by 8, save me some cake!",
            "Good luck, and call me when it is over.",
        )
    }
}

private fun hex(v: Int) = "0x" + Integer.toHexString(v)

/** One device and its ranges. An external one can carry the name of its owner, so it goes without. */
private fun describeDevice(id: Int): String {
    val d = InputDevice.getDevice(id) ?: return "device $id unknown"
    val out = StringBuilder("device $id ").append(if (d.isExternal) "external" else d.name)
    out.append(" sources ").append(hex(d.sources)).append(" keyboard ").append(d.keyboardType)
    if (d.isVirtual) out.append(" virtual")
    out.append(" vendor ").append(d.vendorId).append(" product ").append(d.productId)
    for (r in d.motionRanges) {
        out.append("\nrange $id ").append(MotionEvent.axisToString(r.axis)).append(" source ").append(hex(r.source))
            .append(" from ").append(r.min).append(" to ").append(r.max).append(" flat ").append(r.flat).append(" fuzz ").append(r.fuzz)
            .append(" resolution ").append(r.resolution)
    }
    if (d.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC && !d.isVirtual) {
        out.append("\nsigns $id")
        for (code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) {
            val sign = d.keyCharacterMap.get(code, KeyEvent.META_ALT_ON)
            out.append(' ').append('a' + (code - KeyEvent.KEYCODE_A))
            if (sign and KeyCharacterMap.COMBINING_ACCENT == 0 && sign > ' '.code) out.appendCodePoint(sign) else out.append('-')
        }
    }
    return out.toString()
}
