package dev.fluxkey.ime

import android.graphics.Canvas
import android.graphics.Paint
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * The line the words are written from. It lies ahead of the pen and is as long as there is room for more. What is heard enters at
 * its far end and runs along it to the pen, which takes about as long as it takes to understand it: strokes that are no letters
 * yet, but stand on the line and lean like them, with their weight on the way down.
 *
 * At the end of a line of text it runs round the bend and lies down under what is written, from the right to the left.
 */
internal class VoiceLine {
    private var heard = 0f

    // What was heard, stroke by stroke, the last one still growing: where each begins, how wide and how high it is. In heights
    // of a small letter, measured along everything that has gone by.
    private val starts = FloatArray(STROKES)
    private val widths = FloatArray(STROKES)
    private val heights = FloatArray(STROKES)
    private var last = 0
    private var gone = 0f
    private var random = 1
    private var calm = 0f

    /** While the final text is awaited, a single wave goes along the line. From 0 to 1, or less if there is none. */
    private var waits = -1f

    /** How loud it is, as the line shows it. It follows quickly and falls slowly. */
    val loudness: Float get() = heard

    private val x = FloatArray(POINTS)
    private val y = FloatArray(POINTS)
    private val half = FloatArray(POINTS)
    private val corners = FloatArray(POINTS * 8)
    private val colors = IntArray(POINTS * 4)
    private var colored = 0
    private val triangles = ShortArray((POINTS - 1) * 18).also {
        var i = 0
        for (p in 0 until POINTS - 1) for (band in 0..2) {
            val a = p * 4 + band
            for (corner in intArrayOf(a, a + 1, a + 4, a + 4, a + 1, a + 5)) it[i++] = corner.toShort()
        }
    }

    /** The colours of the corners go through it unchanged. */
    private val plain = Paint().apply { color = -1 }
    private val round = Paint(Paint.ANTI_ALIAS_FLAG)

    fun clear() {
        heard = 0f
        calm = 0f
        gone = 0f
        starts.fill(-1f)
        widths.fill(1f)
        heights.fill(0f)
        waits = -1f
    }

    fun move(seconds: Float, level: Float, isWaiting: Boolean) {
        val loud = smooth((level - 0.06f) / 0.8f)
        heard += (loud - heard) * (1f - exp(-seconds / if (loud > heard) 0.035f else 0.16f))
        gone += seconds * SPEED
        // A stroke still grows with the voice on its way up. Then it is what it is.
        if (gone - starts[last] < 0.62f * widths[last]) heights[last] = max(heights[last], height())
        while (gone >= starts[last] + widths[last]) begin(starts[last] + widths[last])
        if (starts[last] > 4000f) {
            gone -= 4000f
            for (i in starts.indices) starts[i] -= 4000f
        }
        calm = (calm + seconds * 0.9f) % TURN
        waits = if (isWaiting) (waits + seconds / 1.5f).let { if (it > 1f) it - 1f else max(it, 0f) } else -1f
    }

    private fun height() = if (heard < 0.04f) 0f else (0.12f + 0.88f * heard) * tallness

    /** How high this stroke gets if it is loud. */
    private var tallness = 1f

    private fun begin(at: Float) {
        val before = heights[last]
        last = (last + 1) and (STROKES - 1)
        starts[last] = at
        // Three alike would be a pattern.
        val accent = chance()
        tallness = if (accent > 0.86f && heard > 0.5f && before < 1f) 1.45f + 0.35f * chance() else 0.72f + 0.42f * chance()
        heights[last] = height()
        widths[last] = if (heard < 0.04f) 0.25f else (0.78f + 0.62f * chance()) * (0.75f + 0.25f * tallness)
    }

    private fun chance(): Float {
        random = random xor (random shl 13)
        random = random xor (random ushr 17)
        random = random xor (random shl 5)
        return (random ushr 8) / 16777216f
    }

    /** Where the line lies, all in pixels. Reused from frame to frame. */
    class Pose {
        /** The end at the pen, and the other one. */
        var left = 0f
        var right = 0f
        var level = 0f
        var thick = 1f
        var color = 0

        /** The height of a small letter, by which everything here is measured. */
        var tall = 1f
        var density = 1f

        /** How much of the voice there is to see. */
        var play = 1f

        /** On its way to the next line, from 0 to 1. [first] is where that line begins and [below] by how much it is lower. */
        var turn = 0f
        var first = 0f
        var below = 0f

        /** How far the bend may reach out beyond [right]. */
        var bulge = 0f

        /** Where the end at the pen was drawn. */
        var penX = 0f
        var penY = 0f
    }

    fun draw(canvas: Canvas, pose: Pose) {
        val length = if (pose.turn == 0f) lay(pose) else layBend(pose)
        val pen = if (pose.turn == 0f) 0 else POINTS - 1
        pose.penX = x[pen]
        pose.penY = y[pen]
        if (length < 0.5f * pose.density) return
        weigh(pose, length)
        soften(pose.color)
        canvas.drawVertices(
            Canvas.VertexMode.TRIANGLES, POINTS * 8, corners, 0, null, 0, colors, 0, triangles, 0, (POINTS - 1) * 18, plain,
        )
        round.color = pose.color
        canvas.drawCircle(x[0], y[0], half[0], round)
        canvas.drawCircle(x[POINTS - 1], y[POINTS - 1], half[POINTS - 1], round)
    }

    private fun lay(pose: Pose): Float {
        val length = pose.right - pose.left
        for (i in 0 until POINTS) {
            x[i] = pose.left + length * i / (POINTS - 1)
            y[i] = pose.level
        }
        return length
    }

    /** Along the rest of this line, round the bend, and back along the next one. */
    private fun layBend(pose: Pose): Float {
        val rest = max(0f, pose.right - pose.left)
        val radius = 0.5f * pose.below
        val bend = PI.toFloat() * 0.5f * (radius + pose.bulge)
        val whole = pose.right - pose.first
        // The front starts first, and the end is drawn after it.
        val front = rest + (bend + whole) * ease(pose.turn / 0.9f)
        val end = (rest + bend) * ease((pose.turn - 0.06f) / 0.94f)
        for (i in 0 until POINTS) {
            val at = front + (end - front) * i / (POINTS - 1)
            if (at < rest) {
                x[i] = pose.left + at
                y[i] = pose.level
            } else if (at < rest + bend) {
                val angle = PI.toFloat() * (at - rest) / bend
                x[i] = pose.right + pose.bulge * sin(angle)
                y[i] = pose.level + radius * (1f - cos(angle))
            } else {
                x[i] = pose.right - (at - rest - bend)
                y[i] = pose.level + pose.below
            }
        }
        return front - end
    }

    /** Lets the points go up and down, and gives the line its weight. */
    private fun weigh(pose: Pose, length: Float) {
        val dp = pose.density
        val room = smooth(length / (110f * dp))
        val high = pose.play * room * HIGH * pose.tall
        val rest = pose.play * room * 0.075f * pose.tall
        val shade = 0.15f * pose.tall * pose.play * room
        var stroke = last
        var passed = 0
        for (i in POINTS - 1 downTo 0) {
            val at = length * i / (POINTS - 1)
            val far = length - at
            // The pen needs room for the letter it is writing.
            var ends = smooth(at / (2.6f * pose.tall) - 0.5f) * smooth(far / (1.6f * pose.tall))
            // Nothing that leans goes round the bend.
            if (pose.turn > 0f) ends *= smooth((pose.right - x[i]) / (1.6f * pose.tall))
            // The shape goes along as it is.
            val place = gone - far / pose.tall
            while (passed < STROKES - 1 && place < starts[stroke]) {
                stroke = (stroke - 1) and (STROKES - 1)
                passed++
            }
            val loud = heights[stroke] * ends
            val part = ((place - starts[stroke]) / widths[stroke]).coerceIn(0f, 1f)
            // Up with a light hand and in more time than down.
            val angle = if (part < 0.58f) part / 0.58f * 0.5f else 0.5f + (part - 0.58f) / 0.42f * 0.5f
            var up = high * loud * 0.5f * (1f - cos(TURN * angle))
            var weight = if (angle > 0.5f) shade * smooth(1.1f * loud) * max(0f, sin(TURN * (angle - 0.5f))).pow(0.85f) else 0f
            up += rest * (1f - min(1f, loud)) * ends * sin(at / (52f * dp) + calm)
            if (waits >= 0f) {
                val beside = (at - length * (1f - waits) * 1.1f) / (15f * dp)
                val wave = exp(-beside * beside) * ends * pose.play * room
                up += 0.34f * pose.tall * wave
                weight += 0.05f * pose.tall * wave
            }
            x[i] += SLANT * up
            y[i] -= up
            half[i] = 0.5f * (pose.thick + weight)
        }
    }

    /** Four corners for every point: the full colour up to half a pixel from the edge, none half a pixel beyond it. */
    private fun soften(color: Int) {
        for (i in 0 until POINTS) {
            val a = max(i - 1, 0)
            val b = min(i + 1, POINTS - 1)
            var dx = x[b] - x[a]
            var dy = y[b] - y[a]
            val length = hypot(dx, dy)
            if (length < 1e-3f) {
                dx = 1f
                dy = 0f
            } else {
                dx /= length
                dy /= length
            }
            val inner = max(half[i] - 0.5f, 0f)
            val outer = half[i] + 0.5f
            val v = i * 8
            corners[v] = x[i] + dy * outer
            corners[v + 1] = y[i] - dx * outer
            corners[v + 2] = x[i] + dy * inner
            corners[v + 3] = y[i] - dx * inner
            corners[v + 4] = x[i] - dy * inner
            corners[v + 5] = y[i] + dx * inner
            corners[v + 6] = x[i] - dy * outer
            corners[v + 7] = y[i] + dx * outer
        }
        if (color == colored) return
        colored = color
        for (i in colors.indices step 4) {
            colors[i] = color and 0x00FFFFFF
            colors[i + 1] = color
            colors[i + 2] = color
            colors[i + 3] = color and 0x00FFFFFF
        }
    }

    companion object {
        /** The thickness of the line on the space bar, in dp. */
        const val BARE_DP = 2.5f

        private const val POINTS = 480
        private const val TURN = 2f * PI.toFloat()
        private const val STROKES = 256

        // By the height of a small letter: how fast what is heard goes, and how high it is.
        private const val SPEED = 13f
        private const val HIGH = 0.9f

        /** As the letters lean. */
        private const val SLANT = 0.82f

        fun smooth(t: Float): Float = t.coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }

        /** Off gently, and more gently to a stop. */
        fun ease(t: Float): Float {
            val s = t.coerceIn(0f, 1f)
            val back = 1f - s
            return s * s * (3f - 2f * s) * 0.45f + (1f - back * back * back) * 0.55f * smooth(s * 3f)
        }

        /** From [a] to [b], both opaque. */
        fun blend(a: Int, b: Int, t: Float): Int {
            val f = (t.coerceIn(0f, 1f) * 256f).toInt()
            val even = (a and 0xFF00FF) + ((((b and 0xFF00FF) - (a and 0xFF00FF)) * f) shr 8) and 0xFF00FF
            val green = (a and 0x00FF00) + ((((b and 0x00FF00) - (a and 0x00FF00)) * f) shr 8) and 0x00FF00
            return (0xFF shl 24) or even or green
        }
    }
}
