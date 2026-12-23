package dev.fluxkey.ime

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CalligraphyTest {
    private val hand = Calligraphy(File(System.getProperty("fluxkey.assets")!!, "calligraphy/hand.bin").readBytes())
    private val ascii = (' '..'~').joinToString("")

    private fun write(text: String, joined: Boolean = true, xHeight: Float = 40f) =
        hand.write(text, xHeight, hairline = 3f, enters = joined, leaves = joined)

    private fun paint(writing: Calligraphy.Writing, distance: Float = Float.MAX_VALUE): Bitmap {
        val margin = 4f
        val bitmap = Bitmap.createBitmap(
            ceil(writing.right - writing.left + 2 * margin).toInt(), ceil(writing.bottom - writing.top + 2 * margin).toInt(),
            Bitmap.Config.ARGB_8888,
        )
        val canvas = Canvas(bitmap)
        canvas.translate(margin - writing.left, margin - writing.top)
        writing.draw(canvas, distance, Color.BLACK)
        return bitmap
    }

    private fun pixels(bitmap: Bitmap) =
        IntArray(bitmap.width * bitmap.height).also { bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height) }

    /** How many separate pieces of ink there are. */
    private fun pieces(bitmap: Bitmap): Int {
        val open = BooleanArray(bitmap.width * bitmap.height)
        pixels(bitmap).forEachIndexed { i, pixel -> open[i] = Color.alpha(pixel) > 140 }
        val stack = ArrayDeque<Int>()
        var count = 0
        for (start in open.indices) {
            if (!open[start]) continue
            count++
            open[start] = false
            stack += start
            while (stack.isNotEmpty()) {
                val at = stack.removeLast()
                for (dy in -1..1) for (dx in -1..1) {
                    val x = at % bitmap.width + dx
                    val y = at / bitmap.width + dy
                    if (x !in 0 until bitmap.width || y !in 0 until bitmap.height) continue
                    val next = y * bitmap.width + x
                    if (open[next]) {
                        open[next] = false
                        stack += next
                    }
                }
            }
        }
        return count
    }

    @Test fun `every printable character of ASCII is written`() {
        for (char in ascii.drop(1)) {
            assertTrue("$char", hand.knows("$char"))
            assertTrue("$char", write("$char").length > 1f)
        }
        assertTrue(hand.knows(ascii))
    }

    @Test fun `other characters are written like similar ones or left out`() {
        assertTrue(hand.knows("Zo\u00EB\u2019s caf\u00E9 \u2014 na\u00EFve, ma\u00F1ana, gar\u00E7on, Stra\u00DFe, \u20AC5, \u00A33, 20\u00B0\u2026 \u201Cyes\u201D"))
        assertFalse(hand.knows("\u65E5\u672C"))
        assertFalse(hand.knows("ok \uD83D\uDE42"))
        assertEquals(0f, write("\u65E5\uD83D\uDE42").length, 0f)
        assertEquals(write("ok").length, write("ok\uD83D\uDE42").length, 0f)
        assertEquals(write("wait...").length, write("wait\u2026").length, 0f)
        for (nothing in listOf("", "  ", "\u0301", "\u0301a", "\uD83D")) paint(write(nothing))
        // An i gives its dot for an accent.
        assertEquals(2, pieces(paint(write("\u00ED"))))
        assertEquals(3, pieces(paint(write("\u00EF"))))
    }

    @Test fun `the pen moves evenly, slower where it presses, and through the air without a jump`() {
        for (text in ascii.drop(1).map { "$it" } + listOf("Write a short", "Philadelphia?", "7:30!", "caf\u00E9", "hard-coded", "I'll")) {
            for (joined in listOf(true, false)) {
                val writing = write(text, joined)
                var lifts = 0
                var x = Float.NaN
                var y = 0f
                var down = true
                var reach = 0f
                val step = 0.25f
                var at = 0f
                while (at <= writing.length) {
                    writing.place(at)
                    assertTrue("$text at $at", writing.penX.isFinite() && writing.penY.isFinite() && writing.penWidth.isFinite())
                    assertTrue("$text at $at", writing.penWidth >= 2.99f && writing.penWidth < 26f)
                    assertTrue(writing.penX in writing.left..writing.right && writing.penY in writing.top..writing.bottom)
                    val moved = if (x.isNaN()) 0f else hypot(writing.penX - x, writing.penY - y) / step
                    assertTrue("$text at $at: $moved", moved < 3.4f)
                    // A lift can be shorter than a step.
                    if (down && (!writing.isDown || moved > 1.6f)) lifts++
                    // What the paper follows does not go back.
                    assertTrue("$text at $at: ${writing.reach} after $reach, pen ${writing.penX}", writing.reach >= reach)
                    assertTrue(!writing.isDown || writing.reach >= writing.penX)
                    x = writing.penX
                    y = writing.penY
                    down = writing.isDown
                    reach = writing.reach
                    at += step
                }
                assertTrue("$text: $lifts lifts", lifts <= 5 * text.length + 1)
            }
        }
    }

    @Test fun `long words get their dots and bars on the way`() {
        val word = write("Philadelphia")
        // The P, the rest and two dots.
        assertEquals(4, pieces(paint(word)))
        // The pen goes back to the first i when it is not even at the last p.
        var early = false
        for (i in 1..200) {
            word.place(word.length * i / 200)
            if (word.reach > word.right * 0.4f && word.reach < word.right * 0.75f && word.penY < -50f && word.penX < word.right * 0.35f) early = true
        }
        assertTrue(early)
    }

    @Test fun `a word that is heard anew keeps what is right`() {
        val short = write("Phil")
        val long = write("Philadelphia")
        val a = short.shared(long)
        val b = long.shared(short)
        assertTrue(a > 0.5f * short.length && a < short.length && b > 0f && b < 0.5f * long.length)
        short.place(a)
        val x = short.penX
        val y = short.penY
        long.place(b)
        assertEquals(x, long.penX, 0.02f)
        assertEquals(y, long.penY, 0.02f)
        assertEquals(short.length, short.shared(write("Phil")), 0f)
    }

    @Test fun `more ink the further the pen is, and never less`() {
        for (text in listOf("Write", "judge", "fox?", "A4&@$", "extra")) {
            val writing = write(text)
            var before = pixels(paint(writing, 0f))
            assertTrue(before.all { it == 0 })
            var ink = 0L
            var some = 0L
            for (i in 1..60) {
                val now = pixels(paint(writing, writing.length * i / 60))
                val sum = now.sumOf { Color.alpha(it).toLong() }
                // Through the air and across what is written the pen adds nothing, but smooth edges change a little.
                assertTrue("$text $i", sum > ink - 500)
                if (i % 10 == 0) {
                    assertTrue("$text $i", sum > some)
                    some = sum
                }
                // The round tip may be flat a moment later, by less than a pixel.
                val lost = now.indices.count { Color.alpha(before[it]) - Color.alpha(now[it]) > 150 }
                assertTrue("$text $i lost $lost", lost <= 2)
                ink = sum
                before = now
            }
        }
    }

    @Test fun `small letters are joined, each to each`() {
        for (a in 'a'..'z') for (b in 'a'..'z') {
            val dots = "$a$b".count { it == 'i' || it == 'j' }
            assertEquals("$a$b", 1 + dots, pieces(paint(write("$a$b"))))
        }
        // Capitals with a way out too.
        for (a in "ACEGHJKLMNRUXYZ") for (b in "aenou") assertEquals("$a$b", 1, pieces(paint(write("$a$b"))))
    }

    @Test fun `the line runs from word to word without a step`() {
        for (a in 'a'..'z') {
            val writing = write("$a")
            assertTrue(writing.fromLine && writing.toLine)
            writing.place(0f)
            assertEquals(0f, writing.penX, 0.01f)
            assertEquals(writing.level, writing.penY, 0.01f)
            // Where it arrives: the last place before the dots and bars, at the right height and as thick as the line.
            var found = false
            for (i in 0..ceil(4 * writing.length).toInt()) {
                writing.place(i / 4f)
                if (abs(writing.penX - writing.end) < 0.3f && abs(writing.penY - writing.level) < 0.05f && abs(writing.penWidth - 3f) < 0.05f) {
                    found = true
                }
            }
            assertTrue("$a", found)
            val dots = if (a == 'i' || a == 'j') 2 else 0
            assertEquals("$a $a", 1 + dots, pieces(paint(write("$a $a"))))
        }
    }

    @Test fun `the pen is lifted before and after capitals and signs`() {
        val capital = write("I")
        assertFalse(capital.fromLine || capital.toLine)
        assertTrue(capital.left > -2f && capital.end > 0f)
        val end = write("6th.")
        assertFalse(end.fromLine || end.toLine)
        assertTrue(write("It").toLine)
        assertTrue(write("girls'").toLine)
        assertFalse(write("it", joined = false).fromLine)
    }

    @Test fun `each word has its place after the one before`() {
        for (a in 'a'..'z') {
            for (b in listOf("a", "i", "s", "t")) {
                val first = write("$a")
                val next = write(b)
                assertTrue(first.joins(next))
                // Always a piece of straight line, and never a long one.
                assertTrue("$a $b", first.next(next) - first.end in 4f..45f)
                assertEquals(write("$a $b").end, first.next(next) + next.end, 0.01f)
            }
            for (b in listOf("A", "I", "J", "T", "B", "7", "1", "$", "(", "\"a")) {
                val first = write("$a").apply { free = 1f }
                val next = write(b)
                assertFalse(first.joins(next))
                val both = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(both)
                canvas.translate(60f, 120f)
                first.draw(canvas, Float.MAX_VALUE, Color.BLACK)
                canvas.translate(first.next(next), 0f)
                next.draw(canvas, Float.MAX_VALUE, Color.BLACK)
                assertEquals("$a $b", pieces(paint(first)) + pieces(paint(next)), pieces(both))
            }
        }
    }

    @Test fun `the last letter can let go of the line`() {
        for (a in 'a'..'z') {
            val writing = write("$a")
            val line = pixels(paint(writing))
            writing.free = 0.5f
            assertEquals(1, pieces(paint(writing)) - if (a == 'i' || a == 'j') 1 else 0)
            writing.free = 1f
            val free = pixels(paint(writing))
            assertFalse(line.contentEquals(free))
            assertEquals(1, pieces(paint(writing)) - if (a == 'i' || a == 'j') 1 else 0)
            assertTrue(pixels(paint(hand.write("$a", 40f, 3f, leaves = false))).contentEquals(free))
            writing.free = 0f
            assertTrue(line.contentEquals(pixels(paint(writing))))
        }
        // Nothing to let go.
        val sign = write("5")
        val before = pixels(paint(sign))
        sign.free = 1f
        assertTrue(before.contentEquals(pixels(paint(sign))))
    }

    @Test fun `letters are joined below an apostrophe`() {
        for (text in listOf("don't", "it's", "we're", "we'll", "she'd", "o'clock")) {
            val dots = text.count { it == 'i' }
            assertEquals(text, 2 + dots, pieces(paint(write(text))))
        }
        assertEquals(3, pieces(paint(write("I'm"))))
    }

    @Test fun `text grows to the right and a long one is cut`() {
        var end = 0f
        for (n in 1..12) {
            val now = write("m".repeat(n)).end
            assertTrue(now > end)
            end = now
        }
        val long = write("w".repeat(Calligraphy.LONGEST + 50))
        assertEquals(write("w".repeat(Calligraphy.LONGEST)).end, long.end, 0f)
        // More corners than can be drawn at once.
        val many = 125
        val large = write("m".repeat(many), xHeight = 60f)
        assertEquals(1, pieces(paint(large)))
        val letter = pixels(paint(write("m", xHeight = 60f))).sumOf { Color.alpha(it).toLong() }
        val all = pixels(paint(large)).sumOf { Color.alpha(it).toLong() }
        assertEquals(1.0, all.toDouble() / letter / many, 0.05)
    }

    @Test fun `words stand apart whatever they begin with`() {
        /** The widest strip without ink between two words, seen along the slant, from the top to [bottom]. */
        fun gap(a: String, b: String, bottom: Int): Float {
            val bitmap = Bitmap.createBitmap(600, 200, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val first = write(a).apply { free = 1f }
            val next = write(b)
            canvas.translate(20f, 120f)
            first.draw(canvas, Float.MAX_VALUE, Color.BLACK)
            canvas.translate(first.next(next), 0f)
            next.draw(canvas, Float.MAX_VALUE, Color.BLACK)
            val pixels = pixels(bitmap)
            var most = 0
            var wide = 0
            var isInside = false
            for (x in 20 until (60 + first.next(next)).toInt()) {
                val isFree = (70 until bottom).all { y -> Color.alpha(pixels[y * 600 + x + (0.82f * (120 - y)).toInt()]) < 60 }
                if (!isFree) isInside = true
                wide = if (isFree && isInside) wide + 1 else 0
                most = maxOf(most, wide)
            }
            return most / 40f
        }
        for (b in listOf("it", "at", "every", "returns", "zone", "xray", "me", "no")) assertTrue("$b ${gap("it", b, 108)}", gap("it", b, 108) > 0.7f)
        assertTrue(gap("until", "January", 150) > 0.4f)
        assertTrue(gap("the", "31st", 150) > 0.2f)
        assertTrue(gap("do", "I", 150) > 0.6f)
    }

    @Test fun `two threads can write with one hand at first use`() {
        val words = "The quick brown fox jumps over the lazy dog".split(' ')
        val expected = words.map { write(it).length }
        repeat(20) {
            val fresh = Calligraphy(File(System.getProperty("fluxkey.assets")!!, "calligraphy/hand.bin").readBytes())
            val written = List(2) { Array(words.size) { 0f } }
            written.map { mine ->
                Thread { for ((i, word) in words.withIndex()) mine[i] = fresh.write(word, 40f, 3f).length }.apply { start() }
            }.forEach { it.join() }
            for (mine in written) for (i in words.indices) assertEquals(words[i], expected[i], mine[i], 0.01f)
        }
    }

    @Test fun `the marks at the end are written last`() {
        fun ink(writing: Calligraphy.Writing, distance: Float = Float.MAX_VALUE) = pixels(paint(writing, distance)).count { it != 0 }
        for ((word, marks) in listOf("test" to ".", "it" to "?\"", "meeting" to ",")) {
            val writing = write(word + marks)
            assertTrue(word, writing.beforeStop in 0.6f * writing.length..0.99f * writing.length)
            // All of the word is there by then, with its dots and bars, and nothing else.
            val whole = ink(write(word).apply { free = 1f })
            assertEquals(word, whole.toFloat(), ink(writing, writing.beforeStop).toFloat(), 0.05f * whole)
            assertTrue(word, ink(writing) > whole + 50)
        }
        for (text in listOf("test", "...", "3.5", "")) assertEquals(text, 0f, write(text).beforeStop)
    }
}
