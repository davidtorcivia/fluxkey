package dev.fluxkey.ime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import java.nio.ByteBuffer
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cbrt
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
 * assets/calligraphy/OFL.txt. Making a [Writing] takes a moment and memory; drawing one allocates nothing. What a character
 * looks like is worked out when it is first needed, on any thread.
 */
class Calligraphy(data: ByteArray) {
    private class Stroke(val flags: Int, private val points: FloatArray) {
        /** The places on the way of the pen, three numbers each, from a clamped, uniform, cubic B-spline. */
        val places by lazy(LazyThreadSafetyMode.PUBLICATION) {
            val count = points.size / 3
            val degree = min(3, count - 1)
            val spans = count - degree
            val places = FloatArray(3 * (spans * STEPS + 1))
            val p = FloatArray(12)
            val knots = FloatArray(count + degree + 1) { (it - degree).coerceIn(0, spans).toFloat() }
            for (i in 0..spans * STEPS) {
                val u = i / STEPS.toFloat()
                val span = min(i / STEPS, spans - 1)
                points.copyInto(p, 0, 3 * span, 3 * (span + degree + 1))
                for (r in 1..degree) for (j in degree downTo r) {
                    val low = knots[j + span]
                    val t = (u - low) / (knots[j + 1 + span + degree - r] - low)
                    for (d in 0..2) p[3 * j + d] = p[3 * j - 3 + d] * (1 - t) + p[3 * j + d] * t
                }
                p.copyInto(places, 3 * i, 3 * degree, 3 * degree + 3)
            }
            places
        }

        inline fun trace(put: (x: Float, y: Float, half: Float) -> Unit) {
            val places = places
            for (i in places.indices step 3) put(places[i], places[i + 1], places[i + 2])
        }
    }

    private class Glyph(val index: Int, val advance: Int, val middle: Int, val joins: Boolean, val strokes: List<Stroke>) {
        private val reach by lazy(LazyThreadSafetyMode.PUBLICATION) { Reach(strokes) }
        val left get() = reach.left
        val right get() = reach.right
        val bodyLeft get() = reach.bodyLeft
        val bodyRight get() = reach.bodyRight
    }

    private class Reach(strokes: List<Stroke>) {
        /** How far the ink reaches to both sides in each of the [BANDS], if there is any. */
        val left = FloatArray(BANDS) { Float.POSITIVE_INFINITY }
        val right = FloatArray(BANDS) { Float.NEGATIVE_INFINITY }

        /** The same for the first and the last stem or bowl of a small letter, without its hairlines, seen along the slant. */
        var bodyLeft = Float.POSITIVE_INFINITY
        var bodyRight = Float.NEGATIVE_INFINITY

        init {
            for (stroke in strokes) {
                var last = Int.MAX_VALUE
                if (stroke.flags and OUT != 0) {
                    // The way out does not count from where it turns up for the last time.
                    var before = Float.NEGATIVE_INFINITY
                    var i = 0
                    stroke.trace { _, y, _ ->
                        if (y < before) last = i
                        before = y
                        i++
                    }
                }
                var i = 0
                stroke.trace { x, y, half ->
                    val band = ((y - LOWEST) / BAND).toInt().coerceIn(0, BANDS - 1)
                    left[band] = min(left[band], x - half)
                    right[band] = max(right[band], x + half)
                    if (y in 150f..520f && stroke.flags and LATE == 0) {
                        if (half > 28) bodyLeft = min(bodyLeft, x - 1.29f * half - STEM * y)
                        if (i <= last) bodyRight = max(bodyRight, x + 1.29f * half - STEM * y)
                    }
                    i++
                }
            }
            if (bodyLeft.isInfinite()) bodyLeft = left.min()
            if (bodyRight.isInfinite()) bodyRight = right.max()
        }
    }

    /**
     * One side of a written word, in units from where it begins. [line]: whether it grows out of or into the line, at [end].
     * [near] is how far it reaches where small letters are, and [front] what a stroke in front of the [body] needs.
     */
    internal class Side(
        val line: Boolean, val end: Float, val body: Float, val near: Float, val bands: FloatArray, val kind: Int, val front: Float = 0f,
    )

    /** A word whose characters have their places. */
    private class Laid(val text: String, val glyphs: List<Glyph>, val at: FloatArray, val left: Side, val right: Side)

    private val glyphs = HashMap<Char, Glyph>()
    private val kerning: ByteArray
    private val exits = ConcurrentHashMap<Glyph, Float>()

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
     * x = 0 is where the line from the left arrives, [Writing.end] where it goes on to the right, both at [Writing.level]. With
     * [enters] and [leaves] the first and the last letter grow out of and into that line, which is [line] px thick, if they are
     * letters that can. Other characters stand free, with the ink of the first one from x = 0: the pen is lifted. [Writing.next]
     * says where the next word belongs. A last letter can let go of the line later, see [Writing.free].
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
        val words = spell(text).take(LONGEST).split(' ')
            .map { word -> word.filter { it in glyphs }.dropWhile(::isMark) }
            .filter { it.isNotEmpty() }
            .mapIndexed { i, word -> lay(word, enters || i > 0) }
        if (words.isEmpty()) return ink.dry(NOTHING, NOTHING, 0f)
        var x = 0f
        var joined = false
        for (i in 0 until words.lastIndex) {
            val a = words[i].right
            val b = words[i + 1].left
            val space = space(a, b)
            word(ink, words[i], x, if (a.line && b.line) INTO_LINE else FREE, joined)
            joined = a.line && b.line
            if (joined) ink.straight(x + a.end, x + space)
            x += space
        }
        word(ink, words.last(), x, EITHER, joined)
        return ink.dry(words.first().left, words.last().right, x).also { if (!leaves) it.free = 1f }
    }

    /** How far after the beginning of one word the next one begins. */
    private fun space(a: Side, b: Side): Float {
        var space: Float
        val apart: Float
        if (a.line && b.line) {
            // As much from stem to stem for all letters, and always a piece of the line.
            space = max(a.end + 0.12f * X_HEIGHT, a.body + WORD * X_HEIGHT + b.front - b.body)
            apart = 90f
        } else {
            val clear = when {
                b.line -> if (a.kind == STOP) 0.6f else 0.4f
                b.kind == CAPITAL -> if (a.kind == STOP) 0.9f else 0.7f
                else -> 0.8f
            }
            space = a.near + clear * X_HEIGHT - b.near
            apart = if (b.kind == OTHER) 320f else 270f
        }
        for (i in a.bands.indices) {
            if (a.line && b.line && i in SMALL) continue
            for (j in max(0, i - 1)..min(BANDS - 1, i + 1)) {
                // A loop below the line must not get under the letter before.
                val gap = a.bands[i] + (if (a.line && !b.line && j <= LOW) 400f else apart) - b.bands[j]
                if (gap > space && gap.isFinite()) space = gap
            }
        }
        return space
    }

    /** How far after its beginning a letter arrives at the line. */
    private fun exit(glyph: Glyph): Float = exits.getOrPut(glyph) { Ink(1f, 1f, 1f).exit(glyph, 0f) }

    /** Finds the places of the characters of a word, and what it is like at both sides. */
    private fun lay(word: String, enters: Boolean): Laid {
        val list = word.map { glyphs.getValue(it) }
        val at = FloatArray(word.length)
        val line = enters && word[0].isLowerCase()
        var x = if (line) ENTRY else 0f
        var before = -1
        var room = 0f
        for (i in word.indices) {
            if (isMark(word[i])) continue
            if (isApostrophe(word, i)) {
                room = room(word, i)
                continue
            }
            if (before >= 0) {
                x += list[before].advance + kerning[list[before].index * glyphs.size + list[i].index] * KERN_UNIT + room
            } else if (!line) {
                x -= list[i].left.min()
            }
            at[i] = x
            before = i
            room = 0f
        }
        // The first and the last characters together: what stands behind can reach out over them.
        val left = FloatArray(BANDS) { Float.POSITIVE_INFINITY }
        val right = FloatArray(BANDS) { Float.NEGATIVE_INFINITY }
        before = -1
        for (i in word.indices) {
            val glyph = list[i]
            if (isMark(word[i])) {
                at[i] = at[i - 1] + if (isMark(word[i - 1])) 0 else list[i - 1].middle
                continue
            }
            if (isApostrophe(word, i)) {
                // Between the letters at its sides, as seen along the slant.
                val from = at[before] + list[before].bodyRight - if (word[before] == 's') 250f else 0f
                val next = word.indices.firstOrNull { it > i && !isMark(word[it]) && !isApostrophe(word, it) }
                val to = if (next == null) from + 360 else min(from + 420, at[next] + list[next].bodyLeft)
                at[i] = max(to - 245, from + 10)
                continue
            }
            before = i
            if (at[i] - at[0] < 900) for (b in 0 until BANDS) left[b] = min(left[b], at[i] + glyph.left[b])
        }
        for (i in word.indices) {
            if (isMark(word[i]) || isApostrophe(word, i) || at[before] - at[i] > 900) continue
            for (b in 0 until BANDS) right[b] = max(right[b], at[i] + list[i].right[b])
        }
        val last = before
        var low = SMALL.minOf { left[it] }
        if (low.isInfinite()) low = at[0] + list[0].bodyLeft + STEM * X_HEIGHT / 2
        var high = SMALL.maxOf { right[it] }
        val top = at[last] + list[last].bodyRight + STEM * X_HEIGHT / 2
        if (high.isInfinite()) high = top else if (word[last] in QUOTES) high = max(high, top - 0.4f * X_HEIGHT)
        val toLine = list[last].joins && word[last] !in LOOPED
        val end = if (toLine) at[last] + exit(list[last]) else right.max()
        return Laid(
            word, list, at,
            Side(line, 0f, at[0] + list[0].bodyLeft, if (line) 0f else low, left, kind(word[0]), (FRONT[word[0]] ?: 0f) * X_HEIGHT),
            Side(toLine, end, at[last] + list[last].bodyRight, high, right, kind(word[last])),
        )
    }

    private fun kind(char: Char) = if (char.isUpperCase()) CAPITAL else if (char in ".,;:!?") STOP else OTHER

    /** An apostrophe is set when the letters at its sides are joined, as if it were not there. */
    private fun isApostrophe(word: String, at: Int) =
        (word[at] == '\'' || word[at] == '\u2019') && at > 0 && (word[at - 1].isLetter() || isMark(word[at - 1]))

    /** What the apostrophe [at] adds between its letters: more if they are tall. */
    private fun room(word: String, at: Int): Float {
        val tall = word.getOrNull(at + 1).let { it != null && (it in TALL || it.isUpperCase()) }
        return ROOM * if (word[at - 1].isUpperCase()) (if (tall) 4 else 2) else if (tall) 2 else 1
    }

    /** A stroke that waits until the pen is up, of which [letter] of the word. */
    private class Late(val stroke: Stroke, val letter: Int, val x: Float, val y: Float, val size: Float)

    /** Writes a word at [x]. [after]: the line leads to it. */
    private fun word(ink: Ink, laid: Laid, x: Float, ending: Int, after: Boolean) {
        val word = laid.text
        val waiting = ArrayList<Late>()
        var letter = 0
        val last = word.indices.lastOrNull { !isMark(word[it]) && !isApostrophe(word, it) } ?: -1
        val stop = word.indexOfLast { it !in STOPS } + 1
        ink.stop = 0
        fun putDown() {
            for (late in waiting) ink.stroke(late.stroke, late.x, late.y, late.size, true)
            waiting.clear()
        }
        for (i in word.indices) {
            val char = word[i]
            val glyph = laid.glyphs[i]
            val at = x + laid.at[i]
            if (isMark(char)) {
                val base = word.getOrNull(i - 1) ?: continue
                val up = if (char != CEDILLA && (base.isUpperCase() || base in TALL)) RAISE else 0f
                for (stroke in glyph.strokes) waiting += Late(stroke, letter, at + up * SLOPE, up, 1f)
                continue
            }
            if (isApostrophe(word, i)) {
                // Seen along the slant: at is where it would stand on the baseline.
                val size = 0.62f
                val y = if (word[i - 1].isUpperCase()) 1240f else 1150f
                for (stroke in glyphs.getValue('\'').strokes) {
                    waiting += Late(stroke, letter, at + STEM * y - 569 * size, y - 1390 * size, size)
                }
                continue
            }
            letter++
            if (i == stop && i > 0) {
                // The word is finished before them, as if they were not there.
                putDown()
                ink.stop = ink.rows
            }
            if (i == 0 && laid.left.line) ink.enter(x, at, after)
            if (waiting.isNotEmpty()) {
                // Dots and bars do not wait for the end of a long word, but for a moment when the pen is up anyway.
                val passed = letter - waiting[0].letter
                if (passed >= 5 || passed == 4 && char in LIFTED) putDown()
            }
            val dotless = word.getOrNull(i + 1)?.let { isMark(it) && it != CEDILLA } == true && (char == 'i' || char == 'j')
            val room = if (i < last && isApostrophe(word, i + 1)) room(word, i + 1) else 0f
            for (stroke in glyph.strokes) {
                if (stroke.flags and LATE != 0) {
                    if (!dotless) waiting += Late(stroke, letter, at, 0f, 1f)
                } else if (stroke.flags and OUT == 0) {
                    ink.stroke(stroke, at, 0f)
                } else if (i == last && laid.right.line && ending != FREE) {
                    ink.leave(glyph, at, ending == EITHER)
                } else {
                    ink.stroke(stroke, at, 0f, room = room)
                }
            }
        }
        putDown()
    }

    private fun isMark(char: Char) = char in '\u0300'..'\u036F'

    /** Turns strokes into rows of four corners across the pen: transparent, ink, ink, transparent, so that the edges are smooth. */
    private inner class Ink(val scale: Float, val thinnest: Float, val line: Float) {
        /** x, y and half the width along the stroke at hand, in px, y downwards. */
        private var way = FloatArray(3 * 1024)
        private var count = 0

        private var corners = FloatArray(8 * 1024)
        private var solid = FloatArray(1024)
        private var middle = FloatArray(3 * 1024)
        private var joined = BooleanArray(1024)
        private var room = FloatArray(1024)
        var rows = 0
            private set

        /** The row at which the marks at the end begin, 0 if there are none. */
        var stop = 0

        /** Where late strokes begin and end, in rows. */
        private val late = ArrayList<IntArray>()

        /** The two ways out of the last letter: into the line, and free. As many places in both, so that one can become the other. */
        private val tail = FloatArray(3 * (TAIL + 1))
        private val freeTail = FloatArray(3 * (TAIL + 1))
        private var tailRow = 0
        private var freeCorners = FloatArray(0)
        private var freeMiddle = FloatArray(0)

        fun stroke(stroke: Stroke, x: Float, y: Float, size: Float = 1f, isLate: Boolean = false, room: Float = 0f) {
            trace(stroke, x, y, size)
            if (room != 0f) {
                val turn = lowest()
                val from = way[3 * turn]
                val reach = way[3 * (count - 1)] - from
                for (i in turn until count) way[3 * i] += room * scale * (way[3 * i] - from) / reach
            }
            val first = rows
            lay(stroke.flags)
            if (isLate) late += intArrayOf(first, rows)
        }

        fun straight(from: Float, to: Float) {
            count = 0
            add(from * scale, -LEVEL * scale, line)
            add(to * scale, -LEVEL * scale, line)
            lay(FLAT_START or FLAT_END)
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

        /**
         * Finds the two ways out of a last letter at [x]: [tail], down to the line or up to it from below, and [freeTail] as if
         * another letter followed. What is before both is left as the way at hand. Returns where the line goes on.
         */
        fun exit(glyph: Glyph, x: Float): Float {
            val level = -LEVEL * scale
            val out = glyph.strokes.first { it.flags and OUT != 0 }
            if (glyph === glyphs['s']) {
                // The bowl closes along the line.
                trace(glyph.strokes.last { it.flags and OUT == 0 }, x, 0f)
                var turn = 0
                for (i in 0 until count) if (way[3 * i + 1] > way[3 * turn + 1]) turn = i
                val end = (x + glyph.bodyRight + 0.35f * X_HEIGHT) * scale
                bend(tail, way[3 * turn], way[3 * turn + 1], line, 1f, 0f, end, level)
                trace(out, x, 0f)
                spread(0, freeTail)
                count = 0
                return end / scale
            }
            trace(out, x, 0f)
            var from = lowest()
            val height = level - way[3 * from + 1]
            var dx = 1f
            var dy = 0f
            var end = way[3 * from] + (0.25f * X_HEIGHT + 12 * abs(height / scale)) * scale
            if (height < -100 * scale) {
                // Out of a loop below the line: it bends over.
                while (from < count - 1 && way[3 * from + 1] > level + 150 * scale) from++
                dx = way[3 * from] - way[3 * from - 3]
                dy = way[3 * from + 1] - way[3 * from - 2]
                end = way[3 * from] + 2 * (level - way[3 * from + 1]) * dx / dy
            } else if (height > 60 * scale) {
                // High above it: on at that height, and down in a soft bend.
                end = way[3 * from] + 0.75f * X_HEIGHT * scale
                if (way[3 * from] - way[0] < 150 * scale) {
                    // Out of a hook, which is too narrow a turn if it does not go up again.
                    val x1 = way[3 * from] + 70 * scale
                    val y1 = way[3 * from + 1] + 6 * scale
                    bend(tail, way[0], way[1], way[2], way[6] - way[0], way[7] - way[1], x1, y1, 0.1f, 0, HOOK)
                    bend(tail, x1, y1, line, 1f, 0.1f, end, level, 0f, HOOK, TAIL)
                    spread(0, freeTail)
                    count = 0
                    return end / scale
                }
            }
            bend(tail, way[3 * from], way[3 * from + 1], way[3 * from + 2], dx, dy, end, level)
            spread(from, freeTail)
            count = from + 1
            return end / scale
        }

        /** A curve that begins in the given direction and arrives level or with a [slope], as some of the places of a tail. */
        private fun bend(
            into: FloatArray, x: Float, y: Float, half: Float, dx: Float, dy: Float, end: Float, level: Float,
            slope: Float = 0f, first: Int = 0, last: Int = TAIL,
        ) {
            val run = end - x
            // A steep start has its length from the way there.
            val norm = hypot(run, level - y) / hypot(dx, dy)
            val goX = if (abs(dy) < abs(dx)) run else dx * norm
            val goY = if (abs(dy) < abs(dx)) run * dy / dx else dy * norm
            for (i in first..last) {
                val t = (i - first) / (last - first).toFloat()
                val a = (1 + 2 * t) * (1 - t) * (1 - t)
                val b = t * (1 - t) * (1 - t)
                val c = t * t * (1 - t) * run
                into[3 * i] = a * x + b * goX + (1 - a) * end - c
                into[3 * i + 1] = a * y + b * goY + (1 - a) * level - c * slope
                into[3 * i + 2] = half + (line - half) * smooth(t)
            }
        }

        /** The way at hand after place [from] in even steps. */
        private fun spread(from: Int, into: FloatArray) {
            var length = 0f
            for (i in from + 1 until count) length += hypot(way[3 * i] - way[3 * i - 3], way[3 * i + 1] - way[3 * i - 2])
            var i = from
            var passed = 0f
            for (n in 0..TAIL) {
                val goal = length * n / TAIL
                var step = 0f
                while (i < count - 1) {
                    step = hypot(way[3 * i + 3] - way[3 * i], way[3 * i + 4] - way[3 * i + 1])
                    if (passed + step >= goal) break
                    passed += step
                    i++
                }
                val t = if (i < count - 1 && step > 0f) (goal - passed) / step else 0f
                for (d in 0..2) into[3 * n + d] = way[3 * i + d] + (way[3 * min(i + 1, count - 1) + d] - way[3 * i + d]) * t
            }
        }

        /** The way out of the last letter at [x] into the line, or, for the last word, [either] that or free. */
        fun leave(glyph: Glyph, x: Float, either: Boolean) {
            exit(glyph, x)
            val flags = glyph.strokes.first { it.flags and OUT != 0 }.flags
            val stands = count > 0
            if (stands) lay(flags and STARTS_CUT or FLAT_END)
            if (either) {
                val first = rows
                tailRows(freeTail, stands, true)
                freeCorners = corners.copyOfRange(8 * first, 8 * rows)
                freeMiddle = middle.copyOfRange(3 * first, 3 * rows)
                rows = first
                tailRow = first
            }
            tailRows(tail, stands, either)
        }

        private fun tailRows(tail: FloatArray, joined: Boolean, ends: Boolean) {
            for (i in 0..TAIL) {
                val a = 3 * max(0, i - 1)
                val b = 3 * min(TAIL, i + 1)
                val norm = hypot(tail[b] - tail[a], tail[b + 1] - tail[a + 1])
                val tx = (tail[b] - tail[a]) / norm
                val ty = (tail[b + 1] - tail[a + 1]) / norm
                if (i == 0 && !joined) cap(tail[0], tail[1], tail[2], tx, ty, -1)
                row(tail[3 * i], tail[3 * i + 1], tail[3 * i + 2], tx, ty, Float.NaN, false, true)
                if (i == TAIL && ends) cap(tail[3 * i], tail[3 * i + 1], tail[3 * i + 2], tx, ty, 1)
            }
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

        private fun trace(stroke: Stroke, x: Float, y: Float, size: Float = 1f) {
            count = 0
            val thin = thinnest * thinnest
            stroke.trace { px, py, r ->
                // Never thinner than the hairline, with a soft passage from one to the other.
                val half = r * scale * if (size == 1f) 1f else 0.85f
                val square = half * half
                add((px * size + x) * scale, -(py * size + y) * scale, sqrt(cbrt(square * square * square + thin * thin * thin)))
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
            var beforeX = 0f
            var beforeY = 0f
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
                // Close to the angle, as places are close to each other.
                turned += if (i == 0) 0f else if (tx * beforeX + ty * beforeY < 0) 1f else abs(tx * beforeY - ty * beforeX)
                beforeX = tx
                beforeY = ty
                val x = way[3 * i]
                val y = way[3 * i + 1]
                val half = way[3 * i + 2]
                val grows = ((way[b + 2] - way[a + 2]) / norm).coerceIn(-0.9f, 0.9f)
                if (i == 0) {
                    when {
                        flags and FLAT_START != 0 -> Unit
                        startCut.isNaN() -> cap(x, y, half, tx, ty, -1, grows)
                        else -> cut(x, y, half, tx, ty, startCut, topOfStart, -1)
                    }
                    row(x, y, half, tx, ty, startCut, topOfStart, flags and FLAT_START == 0, grows)
                    continue
                }
                val next = 3 * min(last, i + 1)
                val step = hypot(way[next] - way[3 * kept], way[next + 1] - way[3 * kept + 1])
                val swell = abs(way[next + 2] - way[3 * kept + 2])
                if (i == last || (step + 2 * half) * turned > 1f || turned > 0.2f || step > 14f || swell > 0.35f) {
                    // Only close to the cut: a stroke may come by at that height once more.
                    val reach = 4 * half + 2
                    when {
                        !startCut.isNaN() && hypot(x - way[0], y - way[1]) < reach ->
                            row(x, y, half, tx, ty, startCut, topOfStart, true)
                        !endCut.isNaN() && hypot(x - way[3 * last], y - way[3 * last + 1]) < reach ->
                            row(x, y, half, tx, ty, endCut, topOfEnd, true)
                        else -> {
                            val bend = if (i == last) 0f else 2 / norm *
                                turn(atan2(way[b + 1] - y, way[b] - x) - atan2(y - way[a + 1], x - way[a]))
                            row(x, y, half, tx, ty, Float.NaN, false, true, grows, bend)
                        }
                    }
                    kept = i
                    turned = 0f
                }
                if (i == last) {
                    when {
                        flags and FLAT_END != 0 -> Unit
                        endCut.isNaN() -> cap(x, y, half, tx, ty, 1, grows)
                        else -> cut(x, y, half, tx, ty, endCut, topOfEnd, 1)
                    }
                }
            }
        }

        private fun turn(angle: Float) = when {
            angle > Math.PI -> angle - 2 * Math.PI.toFloat()
            angle < -Math.PI -> angle + 2 * Math.PI.toFloat()
            else -> angle
        }

        /** A round end: rows that get narrower like a half circle. They add nothing to the length. */
        private fun cap(x: Float, y: Float, half: Float, tx: Float, ty: Float, side: Int, grows: Float = 0f) {
            val first = asin(-side * grows)
            for (i in 1..CAP) {
                val a = first + (Math.PI.toFloat() / 2 - first) * (if (side < 0) CAP + 1 - i else i) / CAP
                row(x, y, half * cos(a), tx, ty, Float.NaN, false, side > 0 || i > 1)
                val r = rows - 1
                for (c in 0..3) {
                    val radius = if (c == 0 || c == 3) half + 0.5f else max(half - 0.5f, 0f)
                    val across = if (c < 2) -radius * cos(a) else radius * cos(a)
                    val out = side * radius * sin(a)
                    corners[8 * r + 2 * c] = x - ty * across + tx * out
                    corners[8 * r + 2 * c + 1] = y + tx * across + ty * out
                }
                solid[r] = min(1f, half + 0.5f)
                middle[3 * r + 2] = half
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
            row(x, y, half, tx, ty, Float.NaN, false, join)
            val r = rows - 1
            for (c in 0..3) {
                val back = (corners[8 * r + 2 * c + 1] - level) / ty
                corners[8 * r + 2 * c] -= tx * back
                corners[8 * r + 2 * c + 1] = level
            }
            solid[r] *= alpha
        }

        /**
         * [grows] is by how much the half width changes on each px: the edge of ink made by a round pen is then not straight beside
         * its middle. [bend] is the curvature: on the inner side the edge must not turn back.
         */
        private fun row(
            x: Float, y: Float, half: Float, tx: Float, ty: Float, cut: Float, top: Boolean, join: Boolean,
            grows: Float = 0f, bend: Float = 0f,
        ) {
            if (rows == joined.size) {
                corners = corners.copyOf(2 * corners.size)
                solid = solid.copyOf(2 * rows)
                middle = middle.copyOf(2 * middle.size)
                joined = joined.copyOf(2 * rows)
                room = room.copyOf(2 * rows)
            }
            val r = rows++
            for (c in 0..3) {
                val radius = if (c == 0 || c == 3) half + 0.5f else max(half - 0.5f, 0f)
                val side = if (c < 2) -1 else 1
                val most = if (bend * side > 1e-3f) max(0.9f / abs(bend), radius - half) else 1e6f
                val across = side * min(radius * sqrt(1 - grows * grows), most)
                var cx = x - ty * across - tx * radius * grows
                var cy = y + tx * across - ty * radius * grows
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
            joined[r] = join
            room[r] = if (cut.isNaN()) 1e6f else abs(y - cut)
        }

        /**
         * How far the pen is at each row. It is slower where it presses, sets in and turns, and faster in a hairline, by up to a
         * quarter; all in all as long as the way. Through the air it goes [AIR] of that, and dots and bars have a time of their own.
         */
        private fun pace(): FloatArray {
            val xHeight = X_HEIGHT * scale
            val step = FloatArray(rows)
            val slow = FloatArray(rows)
            var angle = Float.NaN
            for (r in 1 until rows) {
                val dx = middle[3 * r] - middle[3 * r - 3]
                val dy = middle[3 * r + 1] - middle[3 * r - 2]
                step[r] = hypot(dx, dy)
                if (!joined[r]) angle = Float.NaN
                if (!joined[r] || step[r] < 1e-3f) {
                    slow[r] = slow[r - 1]
                    continue
                }
                val now = atan2(dy, dx)
                val bend = if (angle.isNaN()) 0f else abs(turn(now - angle)) / step[r] * xHeight
                angle = now
                val half = middle[3 * r + 2]
                val press = (half - thinnest) / max(60 * scale - thinnest, thinnest)
                val sets = (half - middle[3 * r - 1]) / step[r]
                slow[r] = (press + min(bend / 5, 1.2f) + (4 * sets).coerceIn(0f, 0.8f) - 1).coerceIn(-1f, 1f)
            }
            // Evenly, there and back.
            for (r in 1 until rows) slow[r] = slow[r - 1] + (slow[r] - slow[r - 1]) * (step[r] / (step[r] + 0.15f * xHeight))
            for (r in rows - 2 downTo 0) slow[r] = slow[r + 1] + (slow[r] - slow[r + 1]) * (step[r + 1] / (step[r + 1] + 0.15f * xHeight))
            var plain = 0f
            var paced = 0f
            for (r in 1 until rows) if (joined[r]) {
                plain += step[r]
                paced += step[r] * (1 + 0.25f * slow[r])
            }
            val even = if (paced > 0f) plain / paced else 1f
            for (r in 1 until rows) step[r] *= if (joined[r]) (1 + 0.25f * slow[r]) * even else AIR
            for ((first, end) in late) {
                var long = 0f
                for (r in first + 1 until end) long += step[r]
                val least = (if (long < 0.3f * xHeight) DOT else BAR) * xHeight
                if (long > 0f) for (r in first + 1 until end) step[r] *= max(1f, least / long)
            }
            for (r in 1 until rows) step[r] += step[r - 1]
            return step
        }

        fun dry(left: Side, right: Side, x: Float) = Writing(
            this@Calligraphy, corners.copyOf(8 * rows), solid.copyOf(rows), middle.copyOf(3 * rows), pace(), joined.copyOf(rows),
            room.copyOf(rows), tailRow, freeCorners, freeMiddle, scale, left, right, x * scale, (x + right.end) * scale, -LEVEL * scale, stop,
        )
    }

    /** Written text. Origin at the baseline, y downwards; move the canvas to where it belongs. */
    class Writing internal constructor(
        private val hand: Calligraphy,
        allCorners: FloatArray,
        private val solid: FloatArray,
        private val middle: FloatArray,
        private val along: FloatArray,
        private val joined: BooleanArray,
        /** How far the middle is from a level cut: the round tip of the pen must not reach over it. */
        private val room: FloatArray,
        /** The first row of the way out, and what is there if it does not lead into the line. */
        private val tail: Int,
        private val freeCorners: FloatArray,
        private val freeMiddle: FloatArray,
        private val scale: Float,
        private val before: Side,
        private val after: Side,
        /** Where the last word begins. */
        private val last: Float,
        /** Where the line goes on to the right, if [toLine], or else how far the ink of the last characters reaches. */
        val end: Float,
        /** The height of the line between words, a little above the baseline. */
        val level: Float,
        stop: Int,
    ) {
        private val rows = along.size
        /** Batches of rows, in arrays of their own: Canvas.drawVertices crashes with an offset and without a texture. */
        private val corners = Array((rows + BATCH - 1) / BATCH) {
            allCorners.copyOfRange(8 * first(it), 8 * min(rows, (it + 1) * BATCH))
        }
        private val colors = Array(corners.size) { IntArray(corners[it].size / 2) }
        private val indices = ShortArray(18 * rows)
        private val farthest = FloatArray(rows)

        /** How many [indices] the rows up to each one take. */
        private val used = IntArray(rows)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = -1 }
        private val tip = FloatArray(16)
        private val tipColors = IntArray(8)
        private var inked = 0
        private val lineCorners = allCorners.copyOfRange(8 * tail, 8 * tail + freeCorners.size)
        private val lineMiddle = middle.copyOfRange(3 * tail, 3 * tail + freeMiddle.size)
        private val lineAlong = along.copyOfRange(tail, rows)

        /** How much later the pen is at the rows from [tail] on if the way out is free. */
        private val later = FloatArray(rows - tail)

        /**
         * How far the pen goes, in px. Ways through the air and dots count for the time they take, and the pace is not even: it is
         * slower in shades and turns. Move the distance evenly and the pen moves like one. An average letter is as long as small
         * letters are high 5.5 times. It changes a little with [free].
         */
        val length get() = if (rows == 0) 0f else along[rows - 1]

        /** How far the pen has come before the marks at the end. 0 if there are none. */
        val beforeStop = if (stop > 0) along[stop - 1] else 0f

        /** Whether the first letter grows out of the line, and the last one can grow into it. If not, they stand free. */
        val fromLine get() = before.line
        val toLine get() = after.line

        /** Where the ink begins at the height of the small letters, which is what makes a margin. */
        val margin get() = before.near * scale

        val left = bound(0, -1)
        val top = bound(1, -1)
        val right = bound(0, 1)
        val bottom = bound(1, 1)

        private fun bound(corner: Int, side: Int): Float {
            var most = Float.NEGATIVE_INFINITY
            for (batch in corners) for (i in corner until batch.size step 2) most = max(most, side * batch[i])
            for (i in corner until freeCorners.size step 2) most = max(most, side * freeCorners[i])
            return if (rows == 0) 0f else side * most
        }

        /** Where the pen was after the last [draw] or [place], and how wide it wrote. */
        var penX = 0f
            private set
        var penY = 0f
            private set
        var penWidth = 0f
            private set

        /** The rightmost place the pen had come to. Paper that follows it does not go back for a dot. */
        var reach = 0f
            private set

        /** Whether the pen was on the paper, not on its way to the next stroke. */
        var isDown = false
            private set

        /**
         * How the last letter ends if it can go on into the line ([toLine]): 0 in the line, 1 in a free stroke upwards, as it has to
         * before a word that does not begin on the line. Move it from 0 to 1 to take back a line already drawn, first the straight
         * one up to [end], then this.
         */
        var free = 0f
            set(value) {
                if (value == field) return
                field = value
                for (i in 0 until freeMiddle.size / 3) {
                    val row = tail + i
                    between(lineMiddle, freeMiddle, 3 * i, middle, 3 * row, 3)
                    val batch = row / BATCH
                    between(lineCorners, freeCorners, 8 * i, corners[batch], 8 * (row - first(batch)), 8)
                    // The next batch begins with the last row of this one.
                    if (batch < corners.lastIndex && row == first(batch + 1)) {
                        between(lineCorners, freeCorners, 8 * i, corners[batch + 1], 0, 8)
                    }
                }
                for (i in later.indices) along[tail + i] = lineAlong[i] + later[i] * value
                follow(tail)
            }

        private fun between(a: FloatArray, b: FloatArray, from: Int, into: FloatArray, at: Int, count: Int) {
            for (i in 0 until count) into[at + i] = a[from + i] + (b[from + i] - a[from + i]) * free
        }

        /** Whether the line runs from this word into [next] without a lift. */
        fun joins(next: Writing) = toLine && next.fromLine

        /**
         * Where [next] belongs, both of the same size: from x = 0 here to x = 0 there. If it [joins], the straight line between
         * them goes from [end] to that place. If not, nothing is drawn there, and this one ends [free].
         */
        fun next(next: Writing) = last + hand.space(after, next.before) * scale

        /** The distance up to which both have the same ink, as far as this one goes. For a word that is heard anew. */
        fun shared(other: Writing): Float {
            var r = 0
            while (r < min(rows, other.rows) && joined[r] == other.joined[r]) {
                if ((3 * r..3 * r + 2).any { abs(middle[it] - other.middle[it]) > 0.01f }) break
                r++
            }
            return if (r == 0) 0f else along[r - 1]
        }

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
            if (freeMiddle.isNotEmpty() && tail > 0 && !joined[tail]) {
                val x = middle[3 * tail - 3]
                val y = middle[3 * tail - 2]
                later[0] = AIR * (hypot(freeMiddle[0] - x, freeMiddle[1] - y) - hypot(lineMiddle[0] - x, lineMiddle[1] - y))
            }
            for (i in 1 until later.size) {
                later[i] = later[i - 1]
                if (3 * i >= freeMiddle.size) continue
                val line = hypot(lineMiddle[3 * i] - lineMiddle[3 * i - 3], lineMiddle[3 * i + 1] - lineMiddle[3 * i - 2])
                val free = hypot(freeMiddle[3 * i] - freeMiddle[3 * i - 3], freeMiddle[3 * i + 1] - freeMiddle[3 * i - 2])
                if (line > 1e-3f) later[i] += (lineAlong[i] - lineAlong[i - 1]) * (free / line - 1)
            }
            follow(0)
            place(0f)
        }

        private fun follow(from: Int) {
            for (r in from until rows) farthest[r] = max(middle[3 * r], if (r > 0) farthest[r - 1] else 0f)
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
            isDown = part == 0f || joined[low + 1]
            val a = 3 * low
            val b = if (part > 0f) a + 3 else a
            penX = middle[a] + (middle[b] - middle[a]) * part
            penY = middle[a + 1] + (middle[b + 1] - middle[a + 1]) * part
            penWidth = 2 * (middle[a + 2] + (middle[b + 2] - middle[a + 2]) * part)
            reach = max(farthest[low], if (isDown) penX else farthest[low])
            return low
        }

        private fun part(row: Int, distance: Float): Float {
            if (row >= rows - 1) return 0f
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
            if (distance >= length || !isDown) return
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
        /** How far stems lean: x for each y. */
        private const val STEM = 0.82f

        // Heights at which it is known how far a character reaches.
        private const val LOWEST = -700f
        private const val BAND = 100f
        private const val BANDS = 25
        private val SMALL = 8..12
        /** The last one below the line. */
        private const val LOW = 6

        private const val CAPITAL = 0
        private const val STOP = 1
        private const val OTHER = 2
        private val NOTHING = Side(false, 0f, 0f, 0f, FloatArray(BANDS), OTHER)

        /** From the line to the first letter, as from an i to the next letter. */
        private const val ENTRY = 397f
        /** From the last stem of a word to the first one of the next, if the line runs between them, in heights of a small letter. */
        private const val WORD = 1.45f
        /** What letters need in addition that begin with a stroke in front of the stem, in heights of a small letter. */
        private val FRONT = mapOf('m' to 0.25f, 'n' to 0.25f, 'r' to 0.33f, 'x' to 0.4f, 'z' to 0.34f)
        /** What an apostrophe adds between two letters. */
        private const val ROOM = 81f

        // How a word ends.
        private const val INTO_LINE = 0
        private const val FREE = 1
        private const val EITHER = 2
        private const val TAIL = 24
        private const val HOOK = 8

        // Time for what is not a line: the share of a way through the air, and the least for late strokes, in heights of a small letter.
        private const val AIR = 0.3f
        private const val DOT = 2f
        private const val BAR = 3f
        /** Letters before which the pen is lifted. */
        private const val LIFTED = "abcdefghkloqt"

        private const val RAISE = 610f
        private const val SLOPE = 0.66f

        private const val STEPS = 16
        private const val CAP = 6
        private const val CEDILLA = '\u0327'
        /** Capitals whose way out crosses the letter: nothing to go on from. */
        private const val LOOPED = "GJY"
        private const val QUOTES = "\"\u201D\u2019'"
        private const val TALL = "bdfhklt"
        /** Marks that are added to a word when it is heard to be the last one. */
        const val STOPS = ".,;:!?\"\u201D\u2026"

        private val ALIKE = mapOf(
            '\u2026' to "...", '\u201A' to ",", '\u201E' to "\u201D", '\u2032' to "'", '\u2033' to "\"", '\u00AB' to "\u201C",
            '\u00BB' to "\u201D", '\u2039' to "\u2018", '\u203A' to "\u2019", '\u2010' to "-", '\u2011' to "-", '\u2212' to "\u2013",
            '\u00D7' to "x", '\u00F7' to "/", '\u00DF' to "ss", '\u00E6' to "ae", '\u00C6' to "AE", '\u0153' to "oe",
            '\u0152' to "OE", '\u00F8' to "o", '\u00D8' to "O", '\u0142' to "l", '\u0141' to "L", '\u0131' to "i", '\u00F0' to "d",
            '\u00FE' to "th", '\u00B7' to ".", '\u2022' to "\u00B0", '\u00BF' to "?", '\u00A1' to "!",
        )
    }
}
