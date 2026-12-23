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

    @Test fun `the pen moves as far as it is told and in one piece between lifts`() {
        for (text in ascii.drop(1).map { "$it" } + listOf("Write a short", "Philadelphia?", "7:30!", "caf\u00E9", "hard-coded")) {
            for (joined in listOf(true, false)) {
                val writing = write(text, joined)
                var lifts = 0
                var x = Float.NaN
                var y = 0f
                val step = 0.25f
                var at = 0f
                while (at <= writing.length) {
                    writing.place(at)
                    assertTrue("$text at $at", writing.penX.isFinite() && writing.penY.isFinite() && writing.penWidth.isFinite())
                    assertTrue("$text at $at", writing.penWidth >= 2.99f && writing.penWidth < 20f)
                    assertTrue(writing.penX in writing.left..writing.right && writing.penY in writing.top..writing.bottom)
                    if (!x.isNaN() && hypot(writing.penX - x, writing.penY - y) > step * 1.01f) lifts++
                    x = writing.penX
                    y = writing.penY
                    at += step
                }
                assertTrue("$text: $lifts lifts", lifts <= 5 * text.length + 1)
            }
        }
    }

    @Test fun `more ink the further the pen is, and never less`() {
        for (text in listOf("Write", "judge", "fox?", "A4&@$", "extra")) {
            val writing = write(text)
            var before = pixels(paint(writing, 0f))
            assertTrue(before.all { it == 0 })
            var ink = 0L
            for (i in 1..60) {
                val now = pixels(paint(writing, writing.length * i / 60))
                val sum = now.sumOf { Color.alpha(it).toLong() }
                assertTrue("$text $i", sum > ink)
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
        assertTrue(capital.left > 2f && capital.end > 0f)
        val end = write("6th.")
        assertFalse(end.fromLine || end.toLine)
        assertTrue(end.end > end.right)
        assertTrue(write("It").toLine)
        assertFalse(write("it", joined = false).fromLine)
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
}
