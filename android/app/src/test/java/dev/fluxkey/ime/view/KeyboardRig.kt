package dev.fluxkey.ime.view

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import dev.fluxkey.ime.FluxPrefs
import dev.fluxkey.ime.KeyboardCanvasView
import dev.fluxkey.ime.KeyboardListener
import dev.fluxkey.ime.KeyboardMode
import dev.fluxkey.ime.ShiftMode
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowPaint
import java.util.concurrent.TimeUnit

const val PHONE = "w411dp-h891dp-port-notnight-420dpi"
const val TABLET = "w800dp-h1280dp-port-notnight-xhdpi"

/** Records what the keyboard asked the service to do, as short readable strings. */
class RecordingListener : KeyboardListener {
    val events = ArrayList<String>()
    var onShift: () -> Unit = {}

    /** What only the finger notices. */
    val felt = ArrayList<String>()

    /** Everything except the per-touch haptic hook, layout pushes and mode notifications. */
    val edits: List<String> get() = events.filterNot { it == "keyDown" || it == "layout" || it.startsWith("mode ") }

    override fun onLetterTap(
        normX: Float,
        normY: Float,
        timestampMs: Long,
        touchMajor: Float,
        touchMinor: Float,
        orientation: Float,
        fallbackChar: Char,
    ) { events += "letter $fallbackChar" }
    override fun onSymbolTap(text: String) { events += "symbol $text" }
    override fun onSpaceTap(timestampMs: Long) { events += "space" }
    override fun onBackspaceTap(fromRepeat: Boolean) { events += if (fromRepeat) "repeat" else "backspace" }
    override fun onEnterTap() { events += "enter" }
    override fun onShiftTap() { events += "shift"; onShift() }
    override fun onShiftDoubleTap() { events += "caps" }
    override fun onSwipeLeftDeleteWord() { events += "deleteWord" }
    override fun onSwipeRightSpace(timestampMs: Long) { events += "swipeSpace" }
    override fun onSwipeDownCycle() { events += "cycle" }
    override fun onSwipeUpUndoOrLearn(topRowDigit: String?) { events += "undo" }
    override fun onCursorScrub(deltaChars: Int) { events += "scrub $deltaChars" }
    override fun onEmojiSelected(emoji: String) { events += "emoji $emoji" }
    override fun onHudEmojiTap(emoji: String) { events += "hudEmoji $emoji" }
    override fun onHudPillTap() { events += "hudPill" }
    override fun onModeChanged(newMode: KeyboardMode) { events += "mode $newMode" }
    override fun onLetterLayoutChanged(chars: String, rects: FloatArray) { events += "layout" }
    override fun onFanTick() { felt += "tick" }
    override fun onSearchDelete() { felt += "delete" }
    override fun onSearchUndo() { felt += "undo" }
    override fun onKeyTouchDown() { events += "keyDown" }
    override fun onOneHandedModeChanged(mode: Int) { events += "oneHanded $mode" }
    override fun onVoiceKey() { events += "voice" }
    override fun onVoiceDone() { events += "voiceDone" }
    override fun onVoiceCancel() { events += "voiceCancel" }
}

/** A font with every emoji but those in [missing]. Without it the tests have no emoji at all. */
@Implements(Paint::class)
class EmojiFont : ShadowPaint() {
    @Implementation
    fun hasGlyph(text: String): Boolean = text !in missing

    companion object {
        var missing = emptySet<String>()
    }
}

/** Lays out a real [KeyboardCanvasView] and feeds it multi-pointer touch streams on the paused main looper. */
class KeyboardRig(qualifiers: String = PHONE, setup: FluxPrefs.() -> Unit = {}, host: Context? = null) {
    val context: Context
    val prefs: FluxPrefs
    val listener = RecordingListener()
    val view: KeyboardCanvasView

    private val ids = ArrayList<Int>()
    private val xs = HashMap<Int, Float>()
    private val ys = HashMap<Int, Float>()
    private var downTime = 0L

    init {
        RuntimeEnvironment.setQualifiers(qualifiers)
        context = host ?: RuntimeEnvironment.getApplication()
        context.getSharedPreferences("fluxkey_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        prefs = FluxPrefs(context).apply(setup)
        view = KeyboardCanvasView(context, prefs, listener)
        view.setShift(ShiftMode.LOWER)
        layout()
        listener.events.clear()
    }

    val dp: Float get() = context.resources.displayMetrics.density

    fun layout() {
        val dm = context.resources.displayMetrics
        view.measure(
            View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.AT_MOST),
        )
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
    }

    fun draw(): Bitmap {
        val bmp = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bmp))
        return bmp
    }

    fun idle(ms: Long) = ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS)

    fun x(fraction: Float): Float = view.width * fraction

    /** Vertical centre of a row of the default four-row layout. */
    fun row(index: Int): Float {
        val top = 24f * dp
        val usable = view.height - top - 44f * dp - 4f * dp
        return top + usable * floatArrayOf(0.5f, 1.5f, 2.5f, 3.57f)[index] / 4.14f
    }

    val emojiBottomRow: Float get() = view.height - 74f * dp

    fun emojiCell(row: Int, col: Int): Pair<Float, Float> = x((col + 0.5f) / 8f) to (58f + 42f * row + 21f) * dp

    private fun send(action: Int) {
        val props = Array(ids.size) { i ->
            MotionEvent.PointerProperties().apply { id = ids[i]; toolType = MotionEvent.TOOL_TYPE_FINGER }
        }
        val coords = Array(ids.size) { i ->
            MotionEvent.PointerCoords().apply { x = xs.getValue(ids[i]); y = ys.getValue(ids[i]) }
        }
        val e = MotionEvent.obtain(
            downTime, SystemClock.uptimeMillis(), action, ids.size, props, coords, 0, 0, 1f, 1f, 0, 0, 0x1002, 0,
        )
        view.dispatchTouchEvent(e)
        e.recycle()
    }

    private fun indexed(base: Int, index: Int) = base or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)

    fun down(x: Float, y: Float, id: Int = 0) {
        if (ids.isEmpty()) downTime = SystemClock.uptimeMillis()
        val at = ids.count { it < id }
        ids.add(at, id)
        xs[id] = x
        ys[id] = y
        send(if (ids.size == 1) MotionEvent.ACTION_DOWN else indexed(MotionEvent.ACTION_POINTER_DOWN, at))
    }

    fun move(id: Int, x: Float, y: Float = ys.getValue(id)) {
        xs[id] = x
        ys[id] = y
        send(MotionEvent.ACTION_MOVE)
    }

    /** Moves every finger by the same amount in one event, as a two-finger drag does. */
    fun drag(dx: Float) {
        for (id in ids) xs[id] = xs.getValue(id) + dx
        send(MotionEvent.ACTION_MOVE)
    }

    fun up(id: Int = 0) {
        val at = ids.indexOf(id)
        send(if (ids.size == 1) MotionEvent.ACTION_UP else indexed(MotionEvent.ACTION_POINTER_UP, at))
        ids.removeAt(at)
    }

    fun cancel() {
        send(MotionEvent.ACTION_CANCEL)
        ids.clear()
    }

    fun tap(x: Float, y: Float) {
        down(x, y)
        idle(40)
        up()
        idle(40)
    }

    fun swipe(id: Int, dx: Float, dy: Float = 0f, steps: Int = 6) {
        val x0 = xs.getValue(id)
        val y0 = ys.getValue(id)
        for (i in 1..steps) {
            idle(8)
            move(id, x0 + dx * i / steps, y0 + dy * i / steps)
        }
    }
}
