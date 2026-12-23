package dev.fluxkey.ime

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SpokenPageTest {
    private val hand = Calligraphy(File(System.getProperty("fluxkey.assets")!!, "calligraphy/hand.bin").readBytes())
    private val page = SpokenPage({ hand }, Paint()).also { it.resize(955f, 44f, 152f, 3, 3f) }
    private val bitmap = Bitmap.createBitmap(1080, 480, Bitmap.Config.ARGB_8888)
    private var now = 0L

    private fun frames(ms: Long, isHeard: Boolean = false) {
        val until = now + ms
        while (now < until) {
            now += 16
            page.step(16, now, isHeard)
        }
    }

    private fun hear(text: String, wait: Long = 500, final: Boolean = false) {
        page.hear(text, now, final, moves = true)
        frames(wait)
    }

    private fun draw(): Bitmap = bitmap.also {
        it.eraseColor(0)
        page.draw(Canvas(it), 60f, 420f, Color.BLACK, Color.WHITE, 1f, 0f, 1f, Paint())
    }

    private fun pixels() = IntArray(1080 * 480).also { draw().getPixels(it, 0, 1080, 0, 0, 1080, 480) }
    private fun alpha(pixel: Int) = pixel ushr 24
    private fun ink() = pixels().count { it != 0 }

    /** What the engine said to a real recording, and when. */
    private val live = listOf(
        560L to "Write a short out.", 140L to "Write a short out. of", 630L to "Write a short out of office message.",
        530L to "Write a short out of office message, saying", 170L to "Write a short out of office message, saying \"I",
        620L to "Write a short out of office message, saying, \"I'm a way and I'm sorry.\"",
        210L to "Write a short out of office message, saying, \"I'm away until January 2.\"",
        400L to "Write a short out of office message, saying, \"I'm away until January 2.\" J",
        700L to "Write a short out of office message saying, \"I'm a until January 6th.\"",
        620L to "Write a short out of office message saying, \"I'm away until January 6th and to continue.\"",
        620L to "Write a short out of office message saying, \"I'm away until January 6th and to contact Priya.\"",
        1200L to "Write a short out of office message saying, \"I'm away until January 6th and to contact Priya Ramon.\"",
    )

    /** Plays [live] and looks at the page after every frame. */
    private fun play(look: () -> Unit) {
        fun wait(ms: Long) {
            val until = now + ms
            while (now < until) {
                now += 16
                page.step(16, now, isHeard = true)
                look()
            }
        }
        for ((wait, text) in live) {
            page.hear(text, now, final = false, moves = true)
            look()
            wait(wait)
        }
        page.hear(live.last().second.removeSuffix(".\"") + " at northwind.", now, final = true, moves = true)
        look()
        wait(2500)
        assertTrue(page.isDone)
    }

    @Test
    fun `no line between two words that stay gets shorter`() {
        var before = emptyList<Triple<String, Float, Int>>()
        var most = 0
        play {
            val links = page.links()
            for ((words, length, line) in before) {
                // As often as they are said, in the same line.
                val same = links.filter { it.first == words && it.third == line }
                if (same.size == 1) assertTrue("$words: $length ${same[0].second} at $now", same[0].second > length - 0.6f)
            }
            before = links
            most = maxOf(most, links.count { it.second > 0f })
        }
        assertTrue("$most", most > 3)
    }

    @Test
    fun `there is one pen, it does not go back a line, and it waits while something else changes`() {
        var line = 0
        var ink = 0f
        var writes: String? = null
        var changes = 0
        var isChanging = false
        play {
            assertTrue(page.line >= line)
            line = page.line
            val inkNow = page.inkOfPen
            if (page.changing > 0 && isChanging && page.writes == writes) assertTrue("$writes at $now", inkNow <= ink)
            if (page.changing > 0 && !isChanging) changes++
            isChanging = page.changing > 0
            writes = page.writes
            ink = inkNow
        }
        assertTrue("$changes", changes in 1..12)
        assertTrue(line >= 3)
    }

    @Test
    fun `the page has moved before the line lies down there`() {
        var turns = 0
        play {
            if (page.turn > 0.01f) {
                assertEquals(page.line.toFloat(), page.scrolled)
                turns++
            }
        }
        assertTrue(turns > 20)
    }

    @Test
    fun `the voice is not to be seen where words are taken away`() {
        hear("I am on the check", 2000)
        assertEquals(1f, page.voice)
        page.hear("I am on it now", now, final = false, moves = true)
        frames(150)
        assertTrue("${page.voice}", page.voice < 0.2f)
        frames(1500)
        assertEquals(1f, page.voice)
    }

    @Test
    fun `every word is written soon after it is known`() {
        page.hear("Write a short out", now, final = true, moves = true)
        assertFalse(page.isDone)
        frames(300)
        assertFalse("nobody writes that fast", page.isDone)
        val some = ink()
        assertTrue(some > 0)
        frames(500)
        assertTrue(page.isDone)
        assertTrue(ink() > some)
        assertEquals(listOf("Write a short out"), page.lines())
    }

    @Test
    fun `whatever was heard before, the final text is what remains`() {
        for ((wait, text) in live) hear(text, wait)
        val final = "Write a short out of office message, saying: I'm away until January 6th, and to contact Priya Raman."
        page.hear(final, now, final = true, moves = true)
        page.hurry(now + 420)
        frames(900)
        assertTrue(page.isDone)
        val lines = page.lines()
        assertTrue("$lines", final.endsWith(lines.joinToString(" ")) && lines.size >= 3)
        // Only that is to be seen, as if it had been written without a mistake.
        frames(1000)
        val ink = ink()
        val other = SpokenPage({ hand }, Paint()).also { it.resize(955f, 44f, 152f, 3, 3f) }
        other.hear(final, 0L, final = true, moves = false)
        assertTrue(other.isDone && ink > 0)
    }

    @Test
    fun `a line that is full stays as it is when a word in it changes`() {
        hear("Write a sure out of office message saying that", 3000)
        val before = page.lines()
        assertEquals("Write a sure out of office message saying that", before.joinToString(" "))
        hear("Write a short out of office message saying that", 100)
        hear("Write a short out of office message saying that", 1000)
        assertEquals(before.map { it.replace("sure", "short") }, page.lines())
        assertTrue(page.isDone)
    }

    @Test
    fun `a wrong word at the end goes back into the pen`() {
        hear("I am on the check", 2000)
        assertEquals(listOf("I am on the check"), page.lines())
        val ink = ink()
        hear("I am on the", 200, final = true)
        frames(600)
        assertTrue(page.isDone)
        assertTrue(ink() < ink)
    }

    @Test
    fun `the page moves up and does not come back`() {
        assertEquals(0f, page.scrolled)
        hear("Write a short out of office", 3000)
        assertEquals(1f, page.scrolled)
        hear("Write a short", 1500, final = true)
        assertEquals(1f, page.scrolled)
        page.clear()
        assertTrue(page.isEmpty)
        assertEquals(0f, page.scrolled)
        assertEquals(0, ink())
    }

    @Test
    fun `where there is no room for a word there is none for the voice`() {
        hear("Write a short out of", 2000)
        val line = page.line
        frames(500)
        if (955f - page.start < 3.4f * 44f) {
            frames(500, isHeard = true)
            assertEquals(line + 1, page.line)
        }
        assertTrue(page.start < 955f)
    }

    @Test
    fun `a mark that comes when the pen is on the next line is only added`() {
        hear("at northwind.io for anything urgent.", 2000)
        val line = page.line
        hear("at northwind.io for anything urgent. Congratulations", 600)
        assertEquals("the next word has no room, although nobody has written it yet", line + 1, page.line)
        page.hear("at northwind.io for anything urgent.\"", now, final = true, moves = true)
        assertEquals(line + 1, page.line)
        frames(500)
        assertTrue(page.isDone)
        assertEquals("at northwind.io for anything urgent.\"", page.lines().joinToString(" "))
        assertEquals(line + 1, page.line)
    }

    @Test
    fun `three minutes leave no more behind than three lines`() {
        val some = "one more word for you and me then there was never any time left but we all went home with them in vain".split(' ')
        val text = StringBuilder()
        var most = 0
        for (i in 0 until 500) {
            text.append(some[i * 7 % 23]).append(i % 10).append(if (i % 9 == 8) ". " else " ")
            page.hear(text.toString(), now, final = false, moves = true)
            frames(360, isHeard = true)
            most = maxOf(most, page.lines().size)
        }
        assertTrue("$most", most in 3..6 && page.line > 100)
        page.hear(text.toString(), now, final = true, moves = true)
        frames(1500)
        assertTrue(page.isDone)
        assertTrue(text.trim().endsWith(page.lines().joinToString(" ")))
        // The same without a pen.
        page.hear("$text at last", now, final = true, moves = false)
        assertTrue(page.isDone)
        assertTrue(page.lines().last().endsWith("at last") && page.lines().size <= 5)
    }

    @Test
    fun `characters the hand has not learned are set in type`() {
        hear("Send 你好 to 🙂 Zoë at $5 (now)", 4000, final = true)
        assertTrue(page.isDone)
        assertTrue(ink() > 0)
        val long = "https://github.com/fluxkey/android/app/src/main/java/dev/fluxkey/ime/view/and/so/on/and/on".repeat(2)
        hear("Open $long now", 6000, final = true)
        assertTrue(page.isDone)
        assertTrue(page.lines().joinToString(" ").endsWith("$long now"))
    }

    @Test
    fun `a page of another size has the same text`() {
        hear("Write a short out of office message", 3000)
        page.resize(2000f, 44f, 152f, 2, 3f)
        assertEquals(listOf("Write a short out of office message"), page.lines())
        assertTrue(page.isDone)
    }

    @Test
    fun `a full stop leaves the dots and bars of the word where they are`() {
        for (word in listOf("urgent", "test", "until", "it")) {
            page.clear()
            hear("One more $word", 3000)
            // What reaches above the small letters.
            fun top() = pixels().copyOf(1080 * (420 - 48))
            val before = top()
            page.hear("One more $word.", now, final = true, moves = true)
            var lost = 0
            repeat(40) {
                frames(16)
                val pixels = top()
                lost = maxOf(lost, before.indices.count { alpha(before[it]) == 255 && alpha(pixels[it]) < 60 })
            }
            assertTrue(page.isDone)
            assertEquals(word, 0, lost)
        }
    }

    @Test
    fun `fewer words than before do not all go to the first line`() {
        val words = "We are on a date with them now and there is one more thing to say about it and we can see how that goes in the end"
        hear(words, 6000, final = true)
        val lines = page.lines()
        // The last words of one line that is finished, and most of the next.
        val from = words.split(" ").size - lines.drop(2).sumOf { it.split(" ").size } - lines[1].split(" ").size - 2
        val until = from + lines[1].split(" ").size
        val text = (words.split(" ").take(from) + listOf("I", "do") + words.split(" ").drop(until)).joinToString(" ")
        hear(text, 1500, final = true)
        assertTrue(text.endsWith(page.lines().joinToString(" ")))
        assertEquals("$lines ${page.lines()}", 3, page.lines()[1].split(" ").size)
    }

    @Test
    fun `of a long text that comes at once only the end is written`() {
        var written = 0
        val page = SpokenPage({ hand.also { written++ } }, Paint()).also { it.resize(955f, 44f, 152f, 3, 3f) }
        val words = List(400) { "word$it" }.joinToString(" ")
        page.hear(words, now, final = true, moves = true)
        page.hurry(420)
        page.end()
        repeat(60) { page.step(16, now + 16 * it, false) }
        assertTrue(page.isDone)
        assertTrue("$written", written < 40)
        assertTrue(words.endsWith(page.lines().joinToString(" ")))
    }

    @Test
    fun `the loop of a j stays on the page`() {
        for (word in listOf("jumping", "just", "job")) {
            page.clear()
            hear(word, 2000, final = true)
            val pixels = pixels()
            // The margin is never less than 1.33 small letters.
            val edge = 60 - (1.33f * 44f).toInt()
            assertTrue(word, (0 until 480).none { y -> alpha(pixels[y * 1080 + edge]) != 0 })
        }
    }
}
