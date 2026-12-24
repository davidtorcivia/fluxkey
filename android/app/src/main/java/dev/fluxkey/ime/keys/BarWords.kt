package dev.fluxkey.ime.keys

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import dev.fluxkey.ime.centeredBaseline
import kotlin.math.max
import kotlin.math.min

/** [spoken] is what a screen reader calls it. A word that [isGone] is struck through. A tap on one that is [isFixed] does nothing. */
internal data class BarWord(
    val text: String, val isQuiet: Boolean = false, val isGone: Boolean = false, val spoken: String = text, val isFixed: Boolean = false,
)

/** What the bar says at rest. [marked] is the present one of several, or -1. */
internal data class BarLine(val words: List<BarWord>, val marked: Int = -1)

/** The words of the bar at rest, in its middle. The old ones go while the new ones come. */
internal class BarWords(private val density: Float, strongFace: Typeface, face: Typeface) {
    private val type = barType(face).also { it.textSize = TEXT * density }
    private val strong = barType(strongFace).also { it.textSize = TEXT * density }
    private val strike = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = density }
    private val marker = Marker(density)
    private val box = RectF()
    private var textColor = 0
    private var quietColor = 0
    private var isEven = false

    private var left = 0f
    private var right = 0f
    private var top = 0f
    private var bottom = 0f

    /** Words with their places. Those from [first] on, as many as fit. */
    private inner class Laid(val line: BarLine) {
        var first = 0
        val labels = ArrayList<String>()
        val edges = ArrayList<Float>()

        fun lay() {
            labels.clear()
            edges.clear()
            first = 0
            val room = right - left
            val words = line.words
            if (room <= 0f || words.isEmpty()) return
            if (words.size == 2 && line.marked < 0) layPair(room) else {
                layFrom(0, room)
                if (line.marked >= labels.size) layFrom(line.marked, room)
            }
            var x = (left + right - labels.indices.sumOf { wide(first + it, labels[it]).toDouble() }.toFloat()) * 0.5f
            edges.add(x)
            for (i in labels.indices) {
                x += wide(first + i, labels[i])
                edges.add(x)
            }
        }

        private fun layFrom(start: Int, room: Float) {
            labels.clear()
            first = start
            var used = 0f
            for (i in start until line.words.size) {
                val label = typeOf(i).fit(line.words[i].text, room - 2 * PAD * density)
                used += wide(i, label)
                if (label.isEmpty() || used > room) break
                labels.add(label)
            }
        }

        /** Both are seen, however long they are. */
        private fun layPair(room: Float) {
            val space = room - 4 * PAD * density
            val a = typeOf(0).measureText(line.words[0].text)
            val b = typeOf(1).measureText(line.words[1].text)
            val half = space * 0.5f
            labels.add(typeOf(0).fit(line.words[0].text, if (b < half) space - b else min(a, half)))
            labels.add(typeOf(1).fit(line.words[1].text, if (a < half) space - a else half))
            if (labels.any { it.isEmpty() }) layFrom(0, room)
        }

        private fun wide(word: Int, label: String) = max(typeOf(word).measureText(label) + 2 * PAD * density, NARROWEST * density)

        /** Among several the mark tells. */
        fun typeOf(word: Int) = if (isEven && line.marked < 0 && !line.words[word].isQuiet) strong else type
    }

    private val nothing = Laid(EMPTY)
    private var shown = nothing
    private var cameAt = 0L
    private var leaving = nothing
    private var leftAt = 0L
    private var leftFrom = 0f

    val line: BarLine get() = shown.line

    fun paint(colors: BarColors) {
        marker.paint(colors)
        textColor = colors.text
        quietColor = colors.quiet
        if (isEven == colors.isEven) return
        isEven = colors.isEven
        shown.lay()
        leaving.lay()
        mark(0L, false)
    }

    fun place(left: Float, right: Float, top: Float, bottom: Float) {
        val isOther = left != this.left || right != this.right
        this.top = top
        this.bottom = bottom
        if (isOther) {
            this.left = left
            this.right = right
            shown.lay()
            leaving.lay()
        }
        mark(0L, false)
    }

    fun show(new: BarLine, now: Long, moves: Boolean) {
        val old = shown.line
        if (new == old) return
        val isSame = new.words.map { it.text } == old.words.map { it.text } && new.marked >= 0 && old.marked >= 0
        if (!isSame) {
            leaving = shown
            leftFrom = presence(now)
            leftAt = if (moves) now else 0L
            cameAt = if (moves) now else 0L
        }
        shown = Laid(new).also { it.lay() }
        mark(now, moves && isSame)
    }

    private fun mark(now: Long, moves: Boolean) {
        if (cellOf(line.marked, box)) {
            box.inset(density, (bottom - top - CELL * density) * 0.5f)
            marker.go(box, now, moves)
        } else {
            marker.hide()
        }
    }

    private fun presence(now: Long) = ((now - cameAt).toFloat() / IN_MS).coerceIn(0f, 1f)

    /** The words that can be seen now, by their places in [line]. */
    val seen: IntRange get() = shown.first until shown.first + shown.labels.size

    fun cellOf(index: Int, into: RectF): Boolean {
        val i = index - shown.first
        if (i !in shown.labels.indices) return false
        into.set(shown.edges[i], top, shown.edges[i + 1], bottom)
        return true
    }

    /** The word at [x], also a little beside it. -1 for none. */
    fun at(x: Float): Int = seen.firstOrNull {
        cellOf(it, box)
        val i = it - shown.first
        x >= box.left - (if (i == 0) BESIDE * density else 0f) && x < box.right + (if (i == shown.labels.lastIndex) BESIDE * density else 0f)
    } ?: -1

    /** True while something moves. */
    fun draw(canvas: Canvas, now: Long, alpha: Float): Boolean {
        val gone = if (leaving.labels.isEmpty()) 0f else leftFrom * (1f - (now - leftAt).toFloat() / OUT_MS).coerceIn(0f, 1f)
        if (gone > 0f) drawWords(canvas, leaving, gone * alpha) else leaving = nothing
        val here = if (shown.labels.isEmpty()) 1f else presence(now)
        var isMoving = false
        if (shown.labels.isNotEmpty()) {
            val isThin = here * alpha < 1f
            if (isThin) canvas.saveLayerAlpha(left, top, right, bottom, (here * alpha * 255).toInt())
            isMoving = marker.draw(canvas, now)
            drawWords(canvas, shown, 1f)
            if (isThin) canvas.restore()
        }
        return isMoving || gone > 0f || here < 1f
    }

    private fun drawWords(canvas: Canvas, laid: Laid, alpha: Float) {
        val base = type.centeredBaseline((top + bottom) * 0.5f)
        for ((i, label) in laid.labels.withIndex()) {
            val word = laid.line.words[laid.first + i]
            val type = laid.typeOf(laid.first + i)
            type.textAlign = Paint.Align.CENTER
            val color = (if (word.isQuiet || laid.line.marked >= 0 && laid.first + i != laid.line.marked) quietColor else textColor).thin(alpha)
            type.color = color
            val x = (laid.edges[i] + laid.edges[i + 1]) * 0.5f
            canvas.drawText(label, x, base, type)
            if (word.isGone) {
                strike.color = color
                val half = type.measureText(label) * 0.5f + density
                val y = base - TEXT * 0.27f * density
                canvas.drawLine(x - half, y, x + half, y, strike)
            }
        }
    }

    companion object {
        val EMPTY = BarLine(emptyList())
        const val IN_MS = 140L
        const val OUT_MS = 90L
        private const val TEXT = 14f
        private const val PAD = 9f
        private const val CELL = 19f
        private const val NARROWEST = 28f
        private const val BESIDE = 12f
    }
}
