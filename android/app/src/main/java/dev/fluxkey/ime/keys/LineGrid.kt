package dev.fluxkey.ime.keys

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import dev.fluxkey.ime.centeredBaseline
import java.text.BreakIterator
import kotlin.math.ceil
import kotlin.math.min

/** What finds signs, emoji and snippets: the typed letters in one row, and under it what they found. */
internal class LineGrid(private val density: Float, titleFace: Typeface, textFace: Typeface) {
    private val title = barType(titleFace).also { it.textSize = TYPED_TEXT * density }
    private val type = barType(textFace)

    /** Emoji are drawn with the font of the system, as on the glass keyboard. */
    private val picture = barType(Typeface.DEFAULT)
    private val caret = Paint()
    private val marker = Marker(density)
    private val box = RectF()
    private val ink = Rect()
    private var textColor = 0
    private var quietColor = 0

    var state: LineState? = null
        private set
    private var width = 0f
    private var side = 0f
    private var height = 0f

    private class Cell(val index: Int, val label: String, val isSign: Boolean, val type: Paint, val size: Float, val rect: RectF)

    private val cells = ArrayList<Cell>(MOST)

    fun paint(colors: BarColors) {
        marker.paint(colors)
        textColor = colors.text
        quietColor = colors.quiet
        caret.color = colors.text
    }

    /** All of it is [width] by [height], and nothing is nearer to the sides than [side]. */
    fun place(width: Float, height: Float, side: Float) {
        if (width == this.width && height == this.height && side == this.side) return
        this.width = width
        this.height = height
        this.side = side
        lay()
        mark(0L, false)
    }

    fun show(new: LineState?, now: Long, moves: Boolean) {
        if (new == state) return
        val isSame = new != null && new.results == state?.results
        state = new
        if (!isSame || cells.none { it.index == new.chosen }) {
            lay()
            mark(now, false)
        } else {
            mark(now, moves)
        }
    }

    private fun mark(now: Long, moves: Boolean) {
        val cell = cells.firstOrNull { it.index == state?.chosen } ?: return marker.hide()
        box.set(cell.rect)
        box.inset(INSET * density, INSET * 0.5f * density)
        marker.go(box, now, moves)
    }

    private fun lay() {
        cells.clear()
        val state = state ?: return
        if (width <= 2 * side || state.results.isEmpty()) return
        var start = 0
        do {
            start += cells.size
            cells.clear()
            fill(state.results, start)
            // The chosen one is always seen, also if long ones before it take all the room.
        } while (cells.isNotEmpty() && state.chosen >= start + cells.size && start + cells.size < state.results.size)
    }

    private fun fill(results: List<LineResult>, start: Int) {
        val columns = columns(width, side, density)
        val rows = MOST / columns.coerceAtLeast(8)
        val wide = (width - 2 * side) / columns
        val top = TYPED * density
        val tall = (height - top - LAST * density) / rows
        var row = 0
        var column = 0
        for (i in start until results.size) {
            val label = results[i].label
            val count = pictures(label)
            // Signs and emoji are looked at, and words are read.
            val isSign = count == 1 || count <= 3 && label.none(Char::isLetterOrDigit)
            var size = (if (isSign) SIGN else TEXT) * density
            val paint = if (isSign && label.any { it.isSurrogate() || it == '\uFE0F' || it == '\u200D' }) picture else type
            paint.textSize = size
            val need = paint.measureText(label) + (if (isSign) 0f else 2 * PAD * density)
            var span = if (count == 1) 1 else ceil(need / wide).toInt().coerceIn(1, min(columns, MOST_COLUMNS))
            // An old font draws one emoji as two.
            if (count == 1 && need > wide) size *= wide / need
            // A long one also makes do with what is left of a row.
            if (column + span > columns && columns - column >= 2 && !isSign) span = columns - column
            if (column + span > columns) {
                row++
                column = 0
            }
            if (row >= rows) return
            val left = side + column * wide
            val room = span * wide - (if (isSign) 0f else PAD * density)
            cells.add(Cell(i, if (count == 1) label else paint.fit(label, room), isSign, paint, size, RectF(left, top + row * tall, left + span * wide, top + (row + 1) * tall)))
            column += span
        }
    }

    /** How many characters a reader sees in [label]. Four are as good as more. */
    private fun pictures(label: String): Int {
        val breaks = BreakIterator.getCharacterInstance().also { it.setText(label) }
        var count = 0
        while (count < 4 && breaks.next() != BreakIterator.DONE) count++
        return count
    }

    val seen: List<Int> get() = cells.map { it.index }

    fun cellOf(index: Int, into: RectF): Boolean {
        into.set(cells.firstOrNull { it.index == index }?.rect ?: return false)
        return true
    }

    fun typedRow(into: RectF) = into.set(side, 0f, width - side, TYPED * density)

    fun at(x: Float, y: Float): Int = cells.firstOrNull { it.rect.contains(x, y) }?.index ?: -1

    /** From its own upper left corner. True while something moves. */
    fun draw(canvas: Canvas, now: Long): Boolean {
        val state = state ?: return false
        title.color = textColor
        val start = side + START * density
        val middle = (TYPED * 0.5f + 1f) * density
        val room = (width - side - 2 * START * density - start).coerceAtLeast(0f)
        val wide = title.measureText(state.typed)
        val end = start + min(wide, room)
        // The end of what was typed is what matters if it is long.
        canvas.save()
        canvas.clipRect(start - density, 0f, end + density, TYPED * density)
        canvas.drawText(state.typed, end - wide, title.centeredBaseline(middle), title)
        canvas.restore()
        val x = end + (if (state.typed.isEmpty()) 0f else 2f) * density
        canvas.drawRect(x, middle - 9f * density, x + 1.5f * density, middle + 9f * density, caret)

        val isMoving = marker.draw(canvas, now)
        for (cell in cells) {
            val paint = cell.type
            paint.textSize = cell.size
            paint.textAlign = Paint.Align.CENTER
            // Signs are as clear as emoji, which have their own colours.
            paint.color = if (cell.index == state.chosen || cell.isSign) textColor else quietColor
            canvas.drawText(cell.label, cell.rect.centerX(), baseline(cell), paint)
        }
        return isMoving
    }

    /** Arrows and the signs of mathematics have no line to stand on, and fonts put them where they like. */
    private fun baseline(cell: Cell): Float {
        val middle = cell.rect.centerY()
        if (cell.type === picture || !cell.isSign || cell.label[0] !in '\u2190'..'\u22FF') return cell.type.centeredBaseline(middle)
        cell.type.getTextBounds(cell.label, 0, cell.label.length, ink)
        return middle - ink.exactCenterY()
    }

    companion object {
        /** Two rows of eight, or all in one where the screen is wide. */
        const val MOST = 16
        const val ROW_OF = 8
        const val TYPED = 30f
        const val START = 12f
        private const val LAST = 4f
        private const val INSET = 2f
        private const val TYPED_TEXT = 16f
        private const val TEXT = 14f
        private const val SIGN = 23f
        private const val PAD = 9f
        private const val MOST_COLUMNS = 4
        private const val ROW = 39f
        private const val LOWEST_ROW = 31f

        /** One narrow enough for a thumb, one wide enough for a row of sixteen. */
        private const val NARROWEST = 34f
        private const val WIDE = 40f

        fun columns(width: Float, side: Float, density: Float): Int {
            val room = (width - 2 * side) / density
            return if (room / MOST >= WIDE) MOST else (room / NARROWEST).toInt().coerceIn(1, MOST / 2)
        }

        /** What it likes to have, and less if that is more than [most]. */
        fun height(width: Float, side: Float, density: Float, most: Float): Float {
            val rows = if (columns(width, side, density) == MOST) 1 else 2
            val frame = (TYPED + LAST) * density
            return most.coerceIn(frame + rows * LOWEST_ROW * density, frame + rows * ROW * density)
        }
    }
}
