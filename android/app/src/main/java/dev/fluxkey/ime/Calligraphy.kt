package dev.fluxkey.ime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import java.nio.ByteBuffer
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A copperplate hand that writes any English text stroke by stroke, in the order and direction of a pen, on a line that runs on
 * between the words.
 *
 * The strokes are made from typefaces by training/make_calligraphy.py and are under the SIL Open Font License, see
 * assets/calligraphy/OFL.txt. Making a [Writing] takes a moment and memory; drawing one allocates nothing.
 */
class Calligraphy(data: ByteArray) {
    private class Stroke(val flags: Int, val points: FloatArray) {
        val count get() = points.size / 3
    }

    private class Glyph(val index: Int, val advance: Int, val middle: Int, val joins: Boolean, val strokes: List<Stroke>)

    private val glyphs = HashMap<Char, Glyph>()
    private val kerning: ByteArray

    init {
        val bytes = ByteBuffer.wrap(data)
        require(bytes.int == 0x48414E44 && bytes.get().toInt() == 1) { "Not a hand" }
        val count = bytes.short.toInt()
        repeat(count) { index ->
            val char = bytes.char
            val advance = bytes.short.toInt()
            val middle = bytes.short.toInt()
            val joins = bytes.get().toInt() != 0
            val strokes = List(bytes.get().toInt()) {
                val flags = bytes.get().toInt()
                val points = FloatArray(3 * (bytes.get().toInt() and 0xFF))
                for (i in points.indices step 3) {
                    points[i] = bytes.short.toFloat()
                    points[i + 1] = bytes.short.toFloat()
                    points[i + 2] = (bytes.get().toInt() and 0xFF) / 2f
                }
                Stroke(flags, points)
            }
            glyphs[char] = Glyph(index, advance, middle, joins, strokes)
        }
        kerning = ByteArray(count * count)
        repeat(count) { first ->
            repeat(bytes.get().toInt() and 0xFF) {
                val second = bytes.get().toInt() and 0xFF
                kerning[first * count + second] = bytes.get()
            }
        }
    }

    /** Whether each character has strokes, possibly those of what it is made of. [write] leaves out the others. */
    fun knows(text: String): Boolean = spell(text).none { it != ' ' && it !in glyphs }

    /** The text in characters that have strokes, accents behind their letters. */
    private fun spell(text: String): String {
        val out = StringBuilder()
        for (char in text) {
            when {
                char.isWhitespace() || char == '\u00A0' -> out.append(' ')
                char in glyphs -> out.append(char)
                char in ALIKE -> out.append(ALIKE[char])
                char == '\u00AD' || char == '\u200B' || char == '\u2060' || char == '\uFE0F' -> Unit
                else -> out.append(Normalizer.normalize(char.toString(), Normalizer.Form.NFKD))
            }
        }
        return out.toString()
    }

    /**
     * Writes a word or a few (up to [LONGEST] characters) with small letters [xHeight] px high and no line thinner than
     * [hairline] px.
     *
     * x = 0 is where the line from the left ends and the writing starts, [Writing.end] where it goes on to the right, both at
     * [Writing.level]. With [enters] and [leaves] the first and the last letter grow out of and into that line, which is [line]
     * px thick, if they are letters that can. Other characters keep a little distance to it: the pen is lifted.
     *
     * The line shows no seams if its edges are on whole px: [line] a whole number, and the canvas moved to where it fits.
     */
    fun write(
        text: String,
        xHeight: Float,
        hairline: Float,
        line: Float = hairline,
        enters: Boolean = true,
        leaves: Boolean = true,
    ): Writing {
        val ink = Ink(xHeight / X_HEIGHT, hairline / 2, line / 2)
        val words = spell(text).take(LONGEST).split(' ').map { word -> word.filter { it in glyphs } }.filter { it.isNotEmpty() }
        var x = 0f
        words.forEachIndexed { i, word ->
            if (i > 0) {
                // No dash where the pen is lifted.
                val from = joinsRight(words[i - 1])
                val to = joinsLeft(word)
                val space = SPACE * if (from) (if (to) 1f else 0.8f) else (if (to) 0.15f else 0.35f)
                if (from) ink.straight(x, x + space, to)
                x += space
            }
            val after = i > 0
            val more = i < words.lastIndex
            x = word(ink, word, x, enters || after, leaves || more, after && joinsRight(words[i - 1]), more)
        }
        return ink.dry(
            x, enters && words.isNotEmpty() && joinsLeft(words.first()), leaves && words.isNotEmpty() && joinsRight(words.last()),
        )
    }

    private fun joinsLeft(word: String) = word[0].isLowerCase()

    private fun joinsRight(word: String): Boolean {
        val last = word.lastOrNull { !isMark(it) } ?: return false
        return glyphs.getValue(last).joins && last !in LOOPED
    }

    private fun word(ink: Ink, word: String, start: Float, enters: Boolean, leaves: Boolean, after: Boolean, more: Boolean): Float {
        var x = start
        var before: Glyph? = null
        var end = start
        val late = ArrayList<Float>()
        val lateStrokes = ArrayList<Stroke>()
        val last = word.indexOfLast { !isMark(it) }
        word.forEachIndexed { i, char ->
            val glyph = glyphs.getValue(char)
            if (isMark(char)) {
                val base = word.getOrNull(i - 1) ?: return@forEachIndexed
                val origin = x - glyphs.getValue(base).advance + glyphs.getValue(base).middle
                val up = if (char != CEDILLA && (base.isUpperCase() || base in TALL)) RAISE else 0f
                for (stroke in glyph.strokes) {
                    lateStrokes += stroke
                    late += origin + up * SLOPE
                    late += up
                }
                return@forEachIndexed
            }
            val previous = before
            if (previous != null) {
                x += kerning[previous.index * glyphs.size + glyph.index] * KERN_UNIT
            } else if (joinsLeft(word) && enters) {
                ink.enter(x, x + ENTRY, after)
                x += ENTRY
            } else if (enters) {
                x += LIFT - left(glyph)
            }
            val dotless = word.getOrNull(i + 1)?.let { isMark(it) && it != CEDILLA } == true && (char == 'i' || char == 'j')
            val goesOn = i == last && leaves && joinsRight(word)
            for (stroke in glyph.strokes) {
                if (stroke.flags and LATE != 0) {
                    if (dotless) continue
                    lateStrokes += stroke
                    late += x
                    late += 0f
                } else if (goesOn && stroke.flags and OUT != 0) {
                    end = ink.leave(stroke, x, more)
                } else {
                    ink.stroke(stroke, x, 0f)
                }
            }
            if (i == last && !goesOn) end = x + if (leaves) right(glyph) + LIFT else glyph.advance.toFloat()
            x += glyph.advance
            before = glyph
        }
        lateStrokes.forEachIndexed { i, stroke -> ink.stroke(stroke, late[2 * i], late[2 * i + 1]) }
        return end
    }

    private fun isMark(char: Char) = char in '\u0300'..'\u036F'

    private fun left(glyph: Glyph) = glyph.strokes.minOf { s -> (0 until s.count).minOf { s.points[3 * it] - s.points[3 * it + 2] } }

    /** How far a character reaches to the right where small letters are: a capital leans over them. */
    private fun right(glyph: Glyph): Float {
        var low = Float.NEGATIVE_INFINITY
        var all = low
        for (stroke in glyph.strokes) for (i in stroke.points.indices step 3) {
            val x = stroke.points[i] + stroke.points[i + 2]
            all = max(all, x)
            if (stroke.points[i + 1] < X_HEIGHT) low = max(low, x)
        }
        return max(low, all - LEAN)
    }

    /** Turns strokes into rows of four corners across the pen: transparent, ink, ink, transparent, so that the edges are smooth. */
    private inner class Ink(val scale: Float, val thinnest: Float, val line: Float) {
        /** x, y and half the width along the stroke at hand, in px, y downwards. */
        private var way = FloatArray(3 * 1024)
        private var count = 0

        private var corners = FloatArray(8 * 1024)
        private var solid = FloatArray(1024)
        private var middle = FloatArray(3 * 1024)
        private var along = FloatArray(1024)
        private var joined = BooleanArray(1024)
        private var room = FloatArray(1024)
        private var rows = 0
        private var length = 0f

        fun stroke(stroke: Stroke, x: Float, y: Float) {
            trace(stroke, x, y)
            lay(stroke.flags)
        }

        fun straight(from: Float, to: Float, goesOn: Boolean) {
            count = 0
            add(from * scale, -LEVEL * scale, line)
            add(to * scale, -LEVEL * scale, line)
            lay(FLAT_START or if (goesOn) FLAT_END else 0)
        }

        /** From the line up to where a letter at [to] takes over: the way out of an i. */
        fun enter(from: Float, to: Float, goesOn: Boolean) {
            val glyph = glyphs.getValue('i')
            trace(glyph.strokes.first { it.flags and OUT != 0 }, to - glyph.advance, 0f)
            val turn = lowest()
            val kept = count - turn
            way.copyInto(way, 0, 3 * turn, 3 * count)
            count = kept
            val x = way[0]
            for (i in 0 until count) {
                val t = smooth((way[3 * i] - x) / (way[3 * (count - 1)] - x))
                way[3 * i + 1] += (1 - t) * (-LEVEL * scale - way[1])
                way[3 * i + 2] = line + (way[3 * i + 2] - line) * t
            }
            // The turn itself, so that the change of the width begins on the line.
            val rest = way.copyOf(3 * count)
            count = 0
            add(from * scale, -LEVEL * scale, line)
            for (i in rest.indices step 3) if (rest[i] > from * scale + 0.01f) add(rest[i], rest[i + 1], rest[i + 2])
            lay(if (goesOn) FLAT_START else 0)
        }

        /** The way out of the last letter at [x], but down to the line, or up to it from below. Returns where it arrives. */
        fun leave(stroke: Stroke, x: Float, goesOn: Boolean): Float {
            trace(stroke, x, 0f)
            val level = -LEVEL * scale
            val turn = lowest()
            var from = turn
            val height = level - way[3 * turn + 1]
            var run = (170 + 12 * abs(height / scale)) * scale
            if (height < -100 * scale) {
                // Out of a loop below the line: it bends over.
                while (from < count - 1 && way[3 * from + 1] > level + 150 * scale) from++
                run = 0f
            } else if (height > 60 * scale) {
                // High above it: down in a soft bend that begins before the turn.
                while (from > 1 && way[3 * from + 1] - way[3 * from - 2] < 0.9f * (way[3 * from] - way[3 * from - 3])) from--
                run = 420 * scale
            }
            val ax = way[3 * from]
            val ay = way[3 * from + 1]
            val aw = way[3 * from + 2]
            var dx = ax - way[3 * from - 3]
            var dy = ay - way[3 * from - 2]
            if (run == 0f) run = 2 * (level - ay) * dx / dy else if (height < 60 * scale) dy = 0f
            val norm = run / dx
            dx *= norm
            dy *= norm
            count = from + 1
            for (i in 1..STEPS) {
                val t = i / STEPS.toFloat()
                val a = (1 + 2 * t) * (1 - t) * (1 - t)
                val b = t * (1 - t) * (1 - t)
                add(
                    a * ax + b * dx + (1 - a) * (ax + run) - t * t * (1 - t) * run,
                    a * ay + b * dy + (1 - a) * level,
                    aw + (line - aw) * smooth(t),
                )
            }
            lay(stroke.flags and STARTS_CUT or if (goesOn) FLAT_END else 0)
            return (ax + run) / scale
        }

        /** The last place of the way at hand where it turns from down to up. */
        private fun lowest(): Int {
            var i = count - 1
            while (i > 1 && way[3 * i - 2] >= way[3 * i + 1]) i--
            return i
        }

        private fun smooth(t: Float) = t * t * (3 - 2 * t)

        private fun add(x: Float, y: Float, half: Float) {
            if (3 * count == way.size) way = way.copyOf(2 * way.size)
            way[3 * count] = x
            way[3 * count + 1] = y
            way[3 * count + 2] = half
            count++
        }

        /** A clamped, uniform, cubic B-spline. */
        private fun trace(stroke: Stroke, x: Float, y: Float) {
            count = 0
            val n = stroke.count
            val degree = min(3, n - 1)
            val spans = n - degree
            val p = FloatArray(12)
            fun knot(i: Int) = (i - degree).coerceIn(0, spans).toFloat()
            for (i in 0..spans * STEPS) {
                val u = i / STEPS.toFloat()
                val span = min(i / STEPS, spans - 1)
                stroke.points.copyInto(p, 0, 3 * span, 3 * (span + degree + 1))
                for (r in 1..degree) for (j in degree downTo r) {
                    val low = knot(j + span)
                    val t = (u - low) / (knot(j + 1 + span + degree - r) - low)
                    for (d in 0..2) p[3 * j + d] = p[3 * j - 3 + d] * (1 - t) + p[3 * j + d] * t
                }
                val half = p[3 * degree + 2] * scale
                val thin = thinnest * thinnest
                // Never thinner than the hairline, with a soft passage from one to the other.
                add((p[3 * degree] + x) * scale, -(p[3 * degree + 1] + y) * scale, sqrt(sqrt(half * half * half * half + thin * thin)))
            }
        }

        /** Puts down the way at hand with as few rows as it takes to look round. */
        private fun lay(flags: Int) {
            val last = count - 1
            if (last < 1) return
            val topOfStart = way[1] < way[4]
            val topOfEnd = way[3 * last + 1] < way[3 * last - 2]
            val startCut = if (flags and STARTS_CUT != 0) way[1] else Float.NaN
            val endCut = if (flags and ENDS_CUT != 0) way[3 * last + 1] else Float.NaN
            var kept = 0
            var angle = 0f
            var turned = 0f
            for (i in 0..last) {
                val a = 3 * max(0, i - 1)
                val b = 3 * min(last, i + 1)
                var tx = way[b] - way[a]
                var ty = way[b + 1] - way[a + 1]
                val norm = hypot(tx, ty)
                if (norm < 1e-6f) continue
                tx /= norm
                ty /= norm
                val now = atan2(ty, tx)
                turned = if (i == 0) 0f else turned + abs(turn(now - angle))
                angle = now
                val x = way[3 * i]
                val y = way[3 * i + 1]
                val half = way[3 * i + 2]
                if (i == 0) {
                    if (flags and FLAT_START != 0) Unit else if (startCut.isNaN()) cap(x, y, half, tx, ty, -1) else cut(x, y, half, tx, ty, startCut, topOfStart, -1)
                    row(x, y, half, tx, ty, startCut, topOfStart, flags and FLAT_START == 0)
                    continue
                }
                val next = 3 * min(last, i + 1)
                val step = hypot(way[next] - way[3 * kept], way[next + 1] - way[3 * kept + 1])
                val swell = abs(way[next + 2] - way[3 * kept + 2])
                if (i == last || (step + 2 * half) * turned > 1f || turned > 0.2f || step > 14f || swell > 0.35f) {
                    // Only close to the cut: a stroke may come by at that height once more.
                    val reach = 4 * half + 2
                    when {
                        !startCut.isNaN() && hypot(x - way[0], y - way[1]) < reach -> row(x, y, half, tx, ty, startCut, topOfStart, true)
                        !endCut.isNaN() && hypot(x - way[3 * last], y - way[3 * last + 1]) < reach ->
                            row(x, y, half, tx, ty, endCut, topOfEnd, true)
                        else -> row(x, y, half, tx, ty, Float.NaN, false, true)
                    }
                    kept = i
                    turned = 0f
                }
                if (i == last) {
                    if (flags and FLAT_END != 0) Unit else if (endCut.isNaN()) cap(x, y, half, tx, ty, 1) else cut(x, y, half, tx, ty, endCut, topOfEnd, 1)
                }
            }
        }

        private fun turn(angle: Float) = when {
            angle > Math.PI -> angle - 2 * Math.PI.toFloat()
            angle < -Math.PI -> angle + 2 * Math.PI.toFloat()
            else -> angle
        }

        /** A round end: rows that get narrower like a half circle. They add nothing to the length. */
        private fun cap(x: Float, y: Float, half: Float, tx: Float, ty: Float, side: Int) {
            for (i in 1..CAP) {
                val a = (if (side < 0) CAP + 1 - i else i) * Math.PI.toFloat() / 2 / CAP
                row(x, y, half * cos(a), tx, ty, Float.NaN, false, side > 0 || i > 1, false)
                val r = rows - 1
                for (c in 0..3) {
                    val radius = if (c == 0 || c == 3) half + 0.5f else max(half - 0.5f, 0f)
                    val across = if (c < 2) -radius * cos(a) else radius * cos(a)
                    val out = side * radius * sin(a)
                    corners[8 * r + 2 * c] = x - ty * across + tx * out
                    corners[8 * r + 2 * c + 1] = y + tx * across + ty * out
                }
                solid[r] = min(1f, half + 0.5f)
            }
        }

        /** The smooth edge of a level cut, half a px on each side of it. */
        private fun cut(x: Float, y: Float, half: Float, tx: Float, ty: Float, level: Float, top: Boolean, side: Int) {
            val outwards = if (top) -0.5f else 0.5f
            if (side < 0) {
                level(x, y, half, tx, ty, level + outwards, false, 0f)
                level(x, y, half, tx, ty, level - outwards, true, 1f)
            } else {
                level(x, y, half, tx, ty, level - outwards, true, 1f)
                level(x, y, half, tx, ty, level + outwards, true, 0f)
            }
        }

        private fun level(x: Float, y: Float, half: Float, tx: Float, ty: Float, level: Float, join: Boolean, alpha: Float) {
            row(x, y, half, tx, ty, Float.NaN, false, join, false)
            val r = rows - 1
            for (c in 0..3) {
                val back = (corners[8 * r + 2 * c + 1] - level) / ty
                corners[8 * r + 2 * c] -= tx * back
                corners[8 * r + 2 * c + 1] = level
            }
            solid[r] *= alpha
        }

        private fun row(
            x: Float, y: Float, half: Float, tx: Float, ty: Float, cut: Float, top: Boolean, join: Boolean, counts: Boolean = true,
        ) {
            if (rows == along.size) {
                corners = corners.copyOf(2 * corners.size)
                solid = solid.copyOf(2 * rows)
                middle = middle.copyOf(2 * middle.size)
                along = along.copyOf(2 * rows)
                joined = joined.copyOf(2 * rows)
                room = room.copyOf(2 * rows)
            }
            val r = rows++
            if (counts && join && r > 0 && joined[r - 1] && !counted.isNaN()) length += hypot(x - countedX, y - counted)
            for (c in 0..3) {
                val off = when (c) {
                    0 -> -half - 0.5f
                    1 -> -max(half - 0.5f, 0f)
                    2 -> max(half - 0.5f, 0f)
                    else -> half + 0.5f
                }
                var cx = x - ty * off
                var cy = y + tx * off
                if (!cut.isNaN()) {
                    val limit = if (top) cut + 0.5f else cut - 0.5f
                    if (top && cy < limit || !top && cy > limit) {
                        val back = (cy - limit) / ty
                        if (abs(back) < 4 * half + 4) {
                            cx -= tx * back
                            cy = limit
                        }
                    }
                }
                corners[8 * r + 2 * c] = cx
                corners[8 * r + 2 * c + 1] = cy
            }
            solid[r] = min(1f, half + 0.5f)
            middle[3 * r] = x
            middle[3 * r + 1] = y
            middle[3 * r + 2] = half
            along[r] = length
            joined[r] = join
            room[r] = if (cut.isNaN()) 1e6f else abs(y - cut)
            if (!join) counted = Float.NaN
            if (counts) {
                countedX = x
                counted = y
            }
        }

        private var countedX = 0f
        private var counted = Float.NaN

        fun dry(end: Float, fromLine: Boolean, toLine: Boolean) = Writing(
            corners.copyOf(8 * rows), solid.copyOf(rows), middle.copyOf(3 * rows), along.copyOf(rows), joined.copyOf(rows),
            room.copyOf(rows), end * scale, -LEVEL * scale, length, fromLine, toLine,
        )
    }

    /** Written text. Origin at the baseline, y downwards; move the canvas to where it belongs. */
    class Writing internal constructor(
        allCorners: FloatArray,
        private val solid: FloatArray,
        private val middle: FloatArray,
        private val along: FloatArray,
        private val joined: BooleanArray,
        /** How far the middle is from a level cut: the round tip of the pen must not reach over it. */
        private val room: FloatArray,
        /** Where the line goes on to the right. */
        val end: Float,
        /** The height of the line between words, a little above the baseline. */
        val level: Float,
        /** How far the pen goes on the paper, without the ways through the air. */
        val length: Float,
        /** Whether the first letter grows out of the line, and the last one into it. If not, they stand free. */
        val fromLine: Boolean,
        val toLine: Boolean,
    ) {
        private val rows = along.size
        /** Batches of rows, in arrays of their own: Canvas.drawVertices crashes with an offset and without a texture. */
        private val corners = Array((rows + BATCH - 1) / BATCH) {
            allCorners.copyOfRange(8 * first(it), 8 * min(rows, (it + 1) * BATCH))
        }
        private val colors = Array(corners.size) { IntArray(corners[it].size / 2) }
        private val indices = ShortArray(18 * rows)

        /** How many [indices] the rows up to each one take. */
        private val used = IntArray(rows)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = -1 }
        private val tip = FloatArray(16)
        private val tipColors = IntArray(8)
        private var inked = 0

        val left = (0 until rows).minOfOrNull { min(allCorners[8 * it], allCorners[8 * it + 6]) } ?: 0f
        val top = (0 until rows).minOfOrNull { min(allCorners[8 * it + 1], allCorners[8 * it + 7]) } ?: 0f
        val right = (0 until rows).maxOfOrNull { max(allCorners[8 * it], allCorners[8 * it + 6]) } ?: 0f
        val bottom = (0 until rows).maxOfOrNull { max(allCorners[8 * it + 1], allCorners[8 * it + 7]) } ?: 0f

        /** Where the pen was after the last [draw] or [place], and how wide it wrote. */
        var penX = 0f
            private set
        var penY = 0f
            private set
        var penWidth = 0f
            private set

        init {
            var n = 0
            for (r in 0 until rows) {
                if (joined[r]) {
                    val before = r - 1 - first(r / BATCH)
                    for (strip in 0..2) for (corner in STRIP) {
                        indices[n++] = (4 * (before + corner % 2) + strip + corner / 2).toShort()
                    }
                }
                used[r] = n
            }
            place(0f)
        }

        /** Puts the pen where it is after [distance] px and returns the last row before that. */
        fun place(distance: Float): Int {
            if (rows == 0) return -1
            var low = 0
            var high = rows - 1
            while (low < high) {
                val mid = (low + high + 1) / 2
                if (along[mid] <= distance) low = mid else high = mid - 1
            }
            val part = part(low, distance)
            val a = 3 * low
            val b = if (part > 0f) a + 3 else a
            penX = middle[a] + (middle[b] - middle[a]) * part
            penY = middle[a + 1] + (middle[b + 1] - middle[a + 1]) * part
            penWidth = 2 * (middle[a + 2] + (middle[b + 2] - middle[a + 2]) * part)
            return low
        }

        private fun part(row: Int, distance: Float): Float {
            if (row >= rows - 1 || !joined[row + 1]) return 0f
            val step = along[row + 1] - along[row]
            return if (step > 0f) ((distance - along[row]) / step).coerceIn(0f, 1f) else 0f
        }

        /** Draws what the pen has written after [distance] px, in one opaque [color]. */
        fun draw(canvas: Canvas, distance: Float, color: Int) {
            if (rows == 0 || distance <= 0f) return
            if (color != inked) dip(color)
            val row = place(distance)
            var batch = 0
            while (batch <= row / BATCH) {
                val first = first(batch)
                val last = min(row, (batch + 1) * BATCH - 1)
                val from = used[first]
                if (used[last] > from) {
                    canvas.drawVertices(
                        Canvas.VertexMode.TRIANGLES, 8 * (last - first + 1), corners[batch], 0, null, 0, colors[batch], 0,
                        indices, from, used[last] - from, paint,
                    )
                }
                batch++
            }
            if (distance >= length) return
            val part = part(row, distance)
            if (part > 0f) {
                val next = (row + 1) / BATCH
                val at = row - first(next)
                val near = corners[next]
                near.copyInto(tip, 0, 8 * at, 8 * at + 8)
                colors[next].copyInto(tipColors, 0, 4 * at, 4 * at + 8)
                for (i in 0..7) tip[8 + i] = tip[i] + (near[8 * at + 8 + i] - tip[i]) * part
                canvas.drawVertices(Canvas.VertexMode.TRIANGLES, 16, tip, 0, null, 0, tipColors, 0, TIP, 0, 18, paint)
            }
            paint.color = color
            canvas.drawCircle(penX, penY, min(penWidth / 2, room[row] + (room[min(row + 1, rows - 1)] - room[row]) * part), paint)
            paint.color = -1
        }

        private fun dip(color: Int) {
            inked = color
            val clear = color and 0xFFFFFF
            for (batch in colors.indices) {
                val some = colors[batch]
                for (i in some.indices step 4) {
                    val ink = clear or ((color ushr 24) * solid[first(batch) + i / 4]).toInt().shl(24)
                    some[i] = clear
                    some[i + 1] = ink
                    some[i + 2] = ink
                    some[i + 3] = clear
                }
            }
        }

        /** The first row a batch needs: the last one of the batch before. */
        private fun first(batch: Int) = if (batch == 0) 0 else batch * BATCH - 1

        private companion object {
            /** Rows to draw at once. Indices are 16 bits. */
            const val BATCH = 16_000

            /** Corners of a piece of a strip: even ones in the row before, odd ones in the row. */
            val STRIP = intArrayOf(0, 1, 2, 1, 3, 2)
            val TIP = ShortArray(18) { (STRIP[it % 6] % 2 * 4 + STRIP[it % 6] / 2 + it / 6).toShort() }
        }
    }

    companion object {
        /** The most characters of one [write]. */
        const val LONGEST = 200

        fun load(context: Context) = Calligraphy(context.assets.open("calligraphy/hand.bin").use { it.readBytes() })

        private const val STARTS_CUT = 1
        private const val ENDS_CUT = 2
        private const val OUT = 4
        private const val LATE = 8

        // Ends that touch the next piece of the line. Round ones would overlap, and smooth edges on top of each other get thicker.
        private const val FLAT_START = 16
        private const val FLAT_END = 32

        // In units of the asset.
        private const val X_HEIGHT = 676f
        private const val LEVEL = 12f
        private const val KERN_UNIT = 6
        /** From the line to the first letter, as from an i to the next letter. */
        private const val ENTRY = 397f
        private const val SPACE = 460f
        private const val LIFT = 190f
        private const val LEAN = 480f
        private const val RAISE = 610f
        private const val SLOPE = 0.66f

        private const val STEPS = 16
        private const val CAP = 6
        private const val CEDILLA = '\u0327'
        /** Capitals whose way out crosses the letter: nothing to go on from. */
        private const val LOOPED = "GJY"
        private const val TALL = "bdfhklt"

        private val ALIKE = mapOf(
            '\u2026' to "...", '\u201A' to ",", '\u201E' to "\u201D", '\u2032' to "'", '\u2033' to "\"", '\u00AB' to "\u201C",
            '\u00BB' to "\u201D", '\u2039' to "\u2018", '\u203A' to "\u2019", '\u2010' to "-", '\u2011' to "-", '\u2212' to "\u2013",
            '\u00D7' to "x", '\u00F7' to "/", '\u00DF' to "ss", '\u00E6' to "ae", '\u00C6' to "AE", '\u0153' to "oe",
            '\u0152' to "OE", '\u00F8' to "o", '\u00D8' to "O", '\u0142' to "l", '\u0141' to "L", '\u0131' to "i", '\u00F0' to "d",
            '\u00FE' to "th", '\u00B7' to ".", '\u2022' to "\u00B0", '\u00BF' to "?", '\u00A1' to "!",
        )
    }
}
