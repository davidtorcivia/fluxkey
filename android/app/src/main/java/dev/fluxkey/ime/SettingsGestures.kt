package dev.fluxkey.ime

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.util.TypedValue
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sign
import kotlin.math.sin

internal enum class Motion { SWIPE, HOLD, HOLD_AND_SLIDE, TWO_FINGERS }

/** One thing fingers can do on the keyboard, and what it does to [before]. `|` marks the cursor. */
internal class Gesture(
    val name: String,
    val effect: String,
    val motion: Motion,
    val before: String,
    val after: String,
    /** Direction of the slide, each -1, 0 or 1. */
    val dx: Int = 0,
    val dy: Int = 0,
    /** Key the finger lands on. */
    val at: (KeySpec) -> Boolean,
) {
    companion object {
        private fun letter(c: Char): (KeySpec) -> Boolean = { it.action == KeyAction.LETTER && it.label[0] == c }
        private fun action(a: KeyAction): (KeySpec) -> Boolean = { it.action == a }

        /** Those the current layout has the keys for, and that a phone with keys of its own still needs. */
        fun all(flickNumbers: Boolean, threeRows: Boolean, hasKeys: Boolean = false) = listOf(
            Gesture("Swipe left", "Delete a word", Motion.SWIPE, "see you soon|", "see you |", dx = -1, at = letter('j')),
            Gesture("Swipe right", "Correct and add a space", Motion.SWIPE, "see you tomorow|", "see you tomorrow |", dx = 1, at = letter('f')),
            Gesture("Swipe down", "Try the next correction", Motion.SWIPE, "it was out |", "it was our |", dy = 1, at = letter('g')),
            Gesture("Swipe up", "Undo, and learn the word", Motion.SWIPE, "ask join |", "ask jorn |", dy = -1, at = letter('b')),
            Gesture(
                if (flickNumbers) "Swipe up on the top row" else "Hold a top row key", "Type its number",
                if (flickNumbers) Motion.SWIPE else Motion.HOLD, "room |", "room 5|", dy = if (flickNumbers) -1 else 0, at = letter('t'),
            ),
            Gesture("Hold space, then slide", "Move the cursor", Motion.HOLD_AND_SLIDE, "good morning all|", "good |morning all", dx = -1, at = action(KeyAction.SPACE)),
            Gesture("Slide two fingers", "Move the cursor", Motion.TWO_FINGERS, "good morning all|", "good |morning all", dx = -1, at = letter('h')),
            Gesture("Hold period, then slide", "Pick punctuation", Motion.HOLD_AND_SLIDE, "are you there|", "are you there?|", dx = -1, at = action(KeyAction.DOT)),
            Gesture("Hold 123", "Symbols until you let go", Motion.HOLD, "100|", "100|", at = action(KeyAction.MODE_SYMBOLS_1)),
            Gesture("Hold shift", "Caps lock", Motion.HOLD, "well |", "well DONE|", at = action(KeyAction.SHIFT)),
            Gesture("Hold return", "One hand", Motion.HOLD, "good morning|", "good morning|", at = action(KeyAction.ENTER)),
        ).filter { gesture -> !(threeRows && NOT_IN_THREE_ROWS.any(gesture.at)) && !(hasKeys && ON_REAL_KEYS.any(gesture.at)) }

        private val NOT_IN_THREE_ROWS = listOf(KeyAction.SPACE, KeyAction.SHIFT, KeyAction.DOT).map { KeySpec("", "", it, 1f) }
        private val ON_REAL_KEYS = listOf(KeyAction.MODE_SYMBOLS_1, KeyAction.SHIFT, KeyAction.ENTER).map { KeySpec("", "", it, 1f) }

        /** What the phone's own keys do. Swipes on them mean what they mean on glass. */
        val WITH_KEYS = listOf(
            "Sym" to "Find signs and emoji",
            "Hold Sym and Space" to "Speak",
            "Alt and Backspace" to "Delete a word",
            "Hold the empty bar" to "Keyboard on the screen",
        )
    }
}

/** Draws fingers over the keyboard preview. */
internal class GestureOverlay(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 3.5f * density
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density
    }
    private val path = Path()
    private val part = Path()
    private val measure = PathMeasure()
    private val ring = RectF()

    private var motion: Motion? = null
    private var measures = false
    private var x = 0f
    private var y = 0f
    private var dx = 0f
    private var dy = 0f

    /** Where a second finger lands. */
    private var x2 = 0f
    private var y2 = 0f
    private var elapsed = 0L
    private var animator: ValueAnimator? = null

    private var color = 0
    private var cap = 0
    private var specialCap = 0

    /** Where the key being held is now: holding it may move it. */
    private var held: () -> RectF? = { null }

    /** What is printed on a key the fingers may pass over, and where. */
    private class Print(val key: KeySpec, val ink: RectF)

    /** A letter goes out just as an arrow would run into it, and not before. */
    private val prints = ArrayList<Print>()

    fun paint(p: Palette) {
        color = p.text
        cap = p.theme.keyBgColor
        specialCap = p.theme.specialKeyBgColor
        edge.color = p.theme.keyEdgeColor
        invalidate()
    }

    /** Where fingers land, and how far they go. */
    class Track(val x: Float, val y: Float, val dx: Float = 0f, val dy: Float = 0f, val x2: Float = 0f, val y2: Float = 0f)

    private fun follow(track: Track, keys: List<KeySpec>, ink: (KeySpec) -> RectF) {
        x = track.x
        y = track.y
        dx = track.dx
        dy = track.dy
        x2 = track.x2
        y2 = track.y2
        prints.clear()
        if (motion == Motion.HOLD) return
        for (k in keys) {
            val r = ink(k)
            if (near(r, x, y) || motion == Motion.TWO_FINGERS && near(r, x2, y2)) prints.add(Print(k, r))
        }
    }

    private fun near(r: RectF, x: Float, y: Float): Boolean {
        val room = (FINGER + 2) * density
        return r.intersects(minOf(x, x + dx) - room, minOf(y, y + dy) - room, maxOf(x, x + dx) + room, maxOf(y, y + dy) + room)
    }

    /** Whether the finger that landed at ([x], [y]), or its arrow so far, is on [r]. */
    private fun covers(r: RectF, x: Float, y: Float, s: Float): Boolean {
        val finger = ((if (measures) MARK else FINGER) + 1.5f) * density
        if (r.intersects(x - finger, y - finger, x + finger, y + finger)) return true
        // The round end of the line, and air before the next letter.
        val end = if (s > 0f) 5f * density else 0f
        val tipX = x + dx * s + dx.sign * end
        val tipY = y + dy * s + dy.sign * end
        val shaft = 3.5f * density
        if (r.intersects(minOf(x, tipX) - shaft, minOf(y, tipY) - shaft, maxOf(x, tipX) + shaft, maxOf(y, tipY) + shaft)) return true
        val head = 13f * density
        return s > 0f && if (dy == 0f) r.intersects(minOf(tipX, tipX - dx.sign * head), y - head, maxOf(tipX, tipX - dx.sign * head), y + head)
        else r.intersects(x - head, minOf(tipY, tipY - dy.sign * head), x + head, maxOf(tipY, tipY - dy.sign * head))
    }

    /** A thumb that has just come down at ([x], [y]). */
    fun rest(x: Float, y: Float, keys: List<KeySpec>, ink: (KeySpec) -> RectF) {
        animator?.cancel()
        motion = Motion.SWIPE
        measures = false
        elapsed = 0
        follow(Track(x, y), keys, ink)
        invalidate()
    }

    /**
     * Shows [motion] along [track]. [onStep] is called with how far the slide has come, 0 to 1, from the
     * moment the gesture takes effect; it ends at 1 even without animation. [keys] are those it is played
     * on, [ink] is what is printed on each, and [held] is the key under the finger for as long as it stays there.
     */
    fun play(
        motion: Motion, track: Track, keys: List<KeySpec>, ink: (KeySpec) -> RectF, held: () -> RectF?, onStep: (Float) -> Unit,
    ) {
        this.held = held
        animator?.cancel()
        this.motion = motion
        measures = false
        follow(track, keys, ink)
        val total = holdMs() + SLIDE_MS
        if (!Kit.motionAllowed) {
            elapsed = total
            onStep(1f)
            invalidate()
            return
        }
        elapsed = 0
        animator = ValueAnimator.ofFloat(0f, total.toFloat()).apply {
            // The finger moves once the camera is there.
            startDelay = KeyStage.HOP_MS
            duration = total
            interpolator = LinearInterpolator()
            addUpdateListener {
                elapsed = (it.animatedValue as Float).toLong()
                if (elapsed >= holdMs()) onStep(slide())
                invalidate()
            }
            start()
        }
        invalidate()
    }

    /** A line as long as the finger has to travel. */
    fun showDistance(track: Track, keys: List<KeySpec>, ink: (KeySpec) -> RectF) {
        animator?.cancel()
        motion = Motion.SWIPE
        measures = true
        follow(track, keys, ink)
        elapsed = SLIDE_MS
        invalidate()
    }

    fun clear() {
        animator?.cancel()
        motion = null
        prints.clear()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }

    private fun holdMs() = if (motion == Motion.HOLD || motion == Motion.HOLD_AND_SLIDE) HOLD_MS else 0L

    private fun slide(): Float {
        val t = ((elapsed - holdMs()) / SLIDE_MS.toFloat()).coerceIn(0f, 1f)
        return KeyStage.EASE.getInterpolation(t)
    }

    override fun onDraw(canvas: Canvas) {
        if (motion == null) return
        val corner = KeyboardRenderer.CORNER_DP * density
        val slid = slide()
        for (i in prints.indices) prints[i].run {
            if (!covers(ink, x, y, slid) && !(motion == Motion.TWO_FINGERS && covers(ink, x2, y2, slid))) return@run
            fill.color = if (key.action == KeyAction.LETTER || key.action == KeyAction.DOT) cap else specialCap
            if (key.action != KeyAction.SPACE) {
                val room = density / 2
                canvas.drawRect(ink.left - room, ink.top - room, ink.right + room, ink.bottom + room, fill)
                return@run
            }
            canvas.drawRoundRect(key.rect, corner, corner, fill)
            if (edge.color != 0) {
                ring.set(key.rect)
                ring.inset(density / 2, density / 2)
                canvas.drawRoundRect(ring, corner - density / 2, corner - density / 2, edge)
            }
        }
        when (motion) {
            Motion.HOLD -> drawHeld(canvas, corner)
            Motion.TWO_FINGERS -> {
                drawFinger(canvas, x, y)
                drawFinger(canvas, x2, y2)
            }
            else -> drawFinger(canvas, x, y)
        }
    }

    /** A hold is about its key: the frame around it closes while the finger stays down. */
    private fun drawHeld(canvas: Canvas, corner: Float) {
        val rect = held() ?: return
        fill.color = color.withAlpha(0.12f)
        canvas.drawRoundRect(rect, corner, corner, fill)
        ring.set(rect)
        ring.inset(line.strokeWidth / 2, line.strokeWidth / 2)
        path.rewind()
        path.addRoundRect(ring, corner, corner, Path.Direction.CW)
        line.color = color
        val held = (elapsed / HOLD_MS.toFloat()).coerceAtMost(1f)
        if (held >= 1f) {
            canvas.drawPath(path, line)
            return
        }
        measure.setPath(path, true)
        part.rewind()
        if (measure.getSegment(0f, measure.length * held, part, true)) canvas.drawPath(part, line)
    }

    private fun drawFinger(canvas: Canvas, x: Float, y: Float) {
        val s = slide()
        val size = (if (measures) MARK else FINGER) * density
        fill.color = color
        canvas.drawCircle(x, y, size, fill)
        line.color = color
        if (holdMs() > 0) {
            ring.set(x - size, y - size, x + size, y + size)
            canvas.drawArc(ring, -90f, 360f * (elapsed / HOLD_MS.toFloat()).coerceAtMost(1f), false, line)
        }
        val length = hypot(dx, dy) * s
        if (length <= size) return
        val angle = atan2(dy, dx)
        val tipX = x + cos(angle) * length
        val tipY = y + sin(angle) * length
        // Grows out of the finger.
        val head = (9 * density).coerceAtMost(length - size)
        path.rewind()
        path.moveTo(x, y)
        path.lineTo(tipX, tipY)
        path.moveTo(tipX - cos(angle - HEAD) * head, tipY - sin(angle - HEAD) * head)
        path.lineTo(tipX, tipY)
        path.lineTo(tipX - cos(angle + HEAD) * head, tipY - sin(angle + HEAD) * head)
        canvas.drawPath(path, line)
    }

    private companion object {
        const val HOLD_MS = 420L
        const val SLIDE_MS = 420L
        const val FINGER = 12.5f
        /** Where a measured swipe starts. */
        const val MARK = 5f
        const val HEAD = 0.72f
    }
}

/** The name of the screen until a gesture plays, then the text it is played on, with its cursor. */
internal class SampleLine(kit: Kit, private val title: String) : View(kit.context) {
    private val size = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, Kit.TITLE, resources.displayMetrics)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Lettering.keys(context)
        letterSpacing = -0.02f
    }
    private val caretWidth = kit.dp(3f)

    /** Size at which the longest line this will show fits. */
    private var sampleSize = 0f
    private var longest = ""

    /** `|` marks the cursor. */
    var sample = ""
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    init {
        contentDescription = title
        isAccessibilityHeading = true
        kit.painted {
            paint.color = it.text
            invalidate()
        }
    }

    /** All samples are set in one size, so nothing jumps from one to the next. */
    fun fitTo(samples: List<String>) {
        paint.textSize = size
        longest = samples.maxByOrNull { paint.measureText(it) }.orEmpty()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        paint.textSize = size
        sampleSize = size * ((w - 3 * caretWidth) / paint.measureText(longest).coerceAtLeast(1f)).coerceAtMost(1f)
    }

    override fun onDraw(canvas: Canvas) {
        val cut = sample.indexOf('|')
        val text = if (cut < 0) title else sample.removeRange(cut, cut + 1)
        paint.textSize = if (cut < 0) size * (width / paint.apply { textSize = size }.measureText(title)).coerceAtMost(1f) else sampleSize
        val y = paint.centeredBaseline(height / 2f)
        if (cut < 0) {
            canvas.drawText(text, 0f, y, paint)
            return
        }
        // A caret of this size needs room of its own between two letters.
        val room = caretWidth * 0.7f
        val x = paint.measureText(text, 0, cut)
        val caret = x + if (cut == 0) 0f else room
        canvas.drawText(text, 0, cut, 0f, y, paint)
        canvas.drawRect(caret, y + paint.ascent() * 0.9f, caret + caretWidth, y + paint.descent() * 0.9f, paint)
        canvas.drawText(text, cut, text.length, caret + caretWidth + room, y, paint)
    }
}
