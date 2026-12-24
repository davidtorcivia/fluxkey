package dev.fluxkey.ime.keys

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class PadSwipesTest {
    private class Pad {
        val board = FakeKeyboard()
        val timer = FakeTimer()
        val done = ArrayList<String>()
        val swipes = PadSwipes(board, timer, { swipe, _ -> done += swipe.name }, { chars, lines -> done += "cursor $chars $lines" })

        fun at(ms: Long) = timer.moveTo(START + ms)

        fun touch(action: PadAction, x: Number, y: Number, ms: Long) {
            at(ms)
            swipes.onSample(action, x.toFloat(), y.toFloat(), START + ms)
        }

        /** A thumb from one place to another, at an even speed. */
        fun slide(x1: Int, y1: Int, x2: Int, y2: Int, from: Long, ms: Long, isLifted: Boolean = true) {
            touch(PadAction.DOWN, x1, y1, from)
            for (t in 8 until ms step 8) touch(PadAction.MOVE, x1 + (x2 - x1) * t / ms, y1 + (y2 - y1) * t / ms, from + t)
            touch(if (isLifted) PadAction.UP else PadAction.MOVE, x2, y2, from + ms)
        }

        fun down(name: String, ms: Long) {
            at(ms)
            swipes.onKey(Keys.event(name, true, START + ms))
            done += name
        }

        fun up(name: String, ms: Long) {
            at(ms)
            swipes.onKey(Keys.event(name, false, START + ms))
        }

        companion object {
            const val START = 1_000_000L
        }
    }

    private fun expect(vararg what: String, how: Pad.() -> Unit) {
        val pad = Pad()
        pad.how()
        pad.at(20_000)
        assertEquals(what.toList(), pad.done)
        assertEquals(0, pad.timer.count)
    }

    @Test
    fun `four directions`() {
        expect("LEFT") { slide(700, 300, 400, 320, 0, 120) }
        expect("RIGHT") { slide(300, 300, 600, 290, 0, 120) }
        expect("UP") { slide(500, 600, 510, 300, 0, 120) }
        expect("DOWN") { slide(500, 100, 520, 400, 0, 120) }
    }

    @Test
    fun `too short, too slow, too crooked`() {
        expect { slide(500, 300, 690, 300, 0, 120) }
        expect { slide(500, 600, 500, 400, 0, 120) }
        expect { slide(300, 300, 700, 300, 0, 270) }
        expect { slide(300, 100, 600, 230, 0, 120) }
    }

    @Test
    fun `it waits for a key, but not longer`() {
        val pad = Pad()
        pad.slide(700, 300, 400, 300, 0, 120)
        pad.at(159)
        assertEquals(emptyList<String>(), pad.done)
        pad.at(160)
        assertEquals(listOf("LEFT"), pad.done)
    }

    @Test
    fun `it counts without a lift`() {
        val pad = Pad()
        pad.slide(700, 300, 400, 300, 0, 120, isLifted = false)
        pad.at(219)
        assertEquals(emptyList<String>(), pad.done)
        pad.at(220)
        assertEquals(listOf("LEFT"), pad.done)
    }

    @Test
    fun `one touch, one swipe`() {
        expect("RIGHT") {
            slide(200, 300, 500, 300, 0, 120, isLifted = false)
            for (i in 1..12) touch(PadAction.MOVE, 500 + i * 30, 300, 300L + i * 8)
            touch(PadAction.UP, 860, 300, 400)
        }
        expect("RIGHT", "RIGHT") {
            slide(200, 300, 500, 300, 0, 120)
            slide(200, 300, 500, 300, 300, 120)
        }
    }

    @Test
    fun `a thumb that rested first can swipe`() {
        expect("LEFT") {
            touch(PadAction.DOWN, 800, 300, 0)
            for (i in 1..100) touch(PadAction.MOVE, 800 + i % 5, 300 - i % 3, i * 10L)
            for (i in 1..15) touch(PadAction.MOVE, 800 - i * 20, 300, 1000 + i * 8L)
            touch(PadAction.UP, 500, 300, 1125)
        }
    }

    @Test
    fun `a slide to the next key is typing`() {
        // F is at 378 and 281, K at 810.
        expect("k") { slide(400, 281, 790, 290, 0, 100); down("k", 130) }
        expect("k") { slide(400, 281, 790, 290, 0, 100, isLifted = false); down("k", 110) }
        expect("RIGHT", "k") { slide(400, 281, 790, 290, 0, 100); down("k", 140) }
    }

    @Test
    fun `another key comes after the swipe`() {
        expect("RIGHT", "a") { slide(400, 281, 790, 290, 0, 100); down("a", 110) }
        expect("RIGHT", "a") { slide(400, 281, 790, 290, 0, 100, isLifted = false); down("a", 105) }
    }

    @Test
    fun `a thumb that pressed a key does not swipe`() {
        expect("f") {
            touch(PadAction.DOWN, 380, 280, 0)
            down("f", 20)
            for (i in 1..15) touch(PadAction.MOVE, 380 + i * 25, 280, 20 + i * 8L)
            touch(PadAction.UP, 755, 280, 150)
        }
        // The press looks like a lift, and the thumb seems to land again.
        expect("f") {
            touch(PadAction.DOWN, 380, 280, 0)
            down("f", 20)
            touch(PadAction.UP, 380, 280, 22)
            slide(390, 280, 790, 280, 60, 120)
            up("f", 500)
        }
        expect("f") {
            touch(PadAction.DOWN, 380, 280, 0)
            down("f", 20)
            touch(PadAction.UP, 380, 280, 22)
            up("f", 80)
            slide(390, 280, 790, 280, 120, 120)
        }
        // Off the keyboard and back is a new touch, although it has to be longer.
        expect("f", "RIGHT") {
            down("f", 20)
            up("f", 80)
            slide(390, 280, 690, 280, 150, 120)
        }
        expect("f") {
            down("f", 20)
            up("f", 80)
            slide(390, 280, 660, 280, 150, 120)
        }
    }

    @Test
    fun `a key whose up got lost does not stop swipes for ever`() {
        expect("f", "RIGHT") {
            down("f", 0)
            slide(390, 280, 690, 280, 2100, 120)
        }
    }

    @Test
    fun `two thumbs that merge are no swipe`() {
        expect {
            for (i in 0..4) touch(if (i == 0) PadAction.DOWN else PadAction.MOVE, 200 + i, 300, i * 10L)
            for (i in 5..9) touch(PadAction.MOVE, 500 + i, 300, i * 10L)
            touch(PadAction.UP, 510, 300, 95)
        }
    }

    @Test
    fun `nor if the first one lay still and sent nothing`() {
        for (silence in listOf(16L, 30L, 40L, 55L, 70L, 200L)) for (distance in listOf(160, 300, 380, 540, 700)) {
            expect {
                touch(PadAction.DOWN, 900, 280, 0)
                touch(PadAction.MOVE, 902, 281, 200)
                touch(PadAction.MOVE, 902 - distance, 281, 200 + silence)
                touch(PadAction.UP, 902 - distance, 281, 250 + silence)
            }
        }
    }

    @Test
    fun `a longer reach`() {
        expect { swipes.reach = 1.5f; slide(700, 300, 450, 300, 0, 120) }
        expect("LEFT") { swipes.reach = 1.5f; slide(700, 300, 380, 300, 0, 120) }
    }

    @Test
    fun `another field ends the touch`() {
        expect { slide(700, 300, 400, 300, 0, 120); swipes.forget() }
        expect {
            slide(700, 300, 600, 300, 0, 40, isLifted = false)
            swipes.forget()
            for (i in 1..12) touch(PadAction.MOVE, 600 - i * 30, 300, 40 + i * 8L)
            touch(PadAction.UP, 240, 300, 145)
        }
    }

    // --- The cursor

    private fun Pad.openLine() {
        board.isLineOpen = true
        board.isLineEmpty = true
    }

    @Test
    fun `a slide in the empty line moves the cursor step by step`() {
        val pad = Pad()
        pad.openLine()
        pad.slide(300, 300, 500, 310, 0, 400)
        assertEquals(List(pad.done.size) { "cursor 1 0" }, pad.done)
        assertTrue("${pad.done.size}", pad.done.size in 3..4)
        pad.done.clear()
        pad.slide(500, 300, 340, 300, 600, 400)
        assertTrue("${pad.done}", pad.done.size in 2..3 && pad.done.all { it == "cursor -1 0" })
        pad.done.clear()
        pad.slide(500, 200, 510, 500, 1200, 400)
        assertEquals(listOf("cursor 0 1", "cursor 0 1"), pad.done)
    }

    @Test
    fun `never a swipe in the empty line`() {
        expect(*Array(6) { "cursor -1 0" }) { openLine(); slide(700, 300, 400, 300, 0, 120) }
    }

    @Test
    fun `a key ends the slide, and so does a letter in the line`() {
        expect("cursor 1 0", "cursor 1 0", "a") {
            openLine()
            slide(300, 300, 430, 300, 0, 200, isLifted = false)
            down("a", 210)
            for (i in 1..10) touch(PadAction.MOVE, 430 + i * 20, 300, 210 + i * 10L)
        }
        expect("cursor 1 0", "cursor 1 0") {
            openLine()
            slide(300, 300, 430, 300, 0, 200, isLifted = false)
            board.isLineEmpty = false
            for (i in 1..10) touch(PadAction.MOVE, 430 + i * 20, 300, 210 + i * 10L)
        }
    }

    @Test
    fun `a thumb on its way to a key moves nothing`() {
        expect("k") { openLine(); slide(600, 281, 790, 290, 0, 80); down("k", 100) }
    }

    // --- Many hands

    /** A flick: it speeds up and slows down, trembles, and is sampled as the surface does. */
    private fun Pad.flick(random: Random, x: Float, y: Float, angle: Double, length: Float, ms: Long, from: Long): Long {
        var action = PadAction.DOWN
        var t = 0L
        while (t < ms) {
            val part = t.toFloat() / ms
            val way = length * part * part * (3 - 2 * part)
            touch(action, x + way * cos(angle) + random.nextInt(-2, 3), y + way * sin(angle) + random.nextInt(-2, 3), from + t)
            action = PadAction.MOVE
            t += 7 + random.nextInt(4)
        }
        val endX = x + length * cos(angle)
        val endY = y + length * sin(angle)
        // Now and then nobody tells that it lifted.
        touch(if (random.nextInt(10) == 0) PadAction.MOVE else PadAction.UP, endX, endY, from + ms)
        return from + ms
    }

    @Test
    fun `flicks are caught`() {
        val count = 10_000
        var caught = 0
        var wrong = 0
        for (seed in 0 until count) {
            val random = Random(seed)
            val pad = Pad()
            val swipe = Swipe.entries[seed % 4]
            val length = 280f + random.nextInt(190)
            val straight = when (swipe) {
                Swipe.RIGHT -> 0.0
                Swipe.DOWN -> 90.0
                Swipe.LEFT -> 180.0
                Swipe.UP -> 270.0
            }
            val angle = Math.toRadians(straight + random.nextInt(-16, 17))
            // Every third one while the other thumb is still typing.
            if (seed % 3 == 0) {
                pad.down(if (swipe == Swipe.RIGHT) "p" else "q", 0)
                pad.up(if (swipe == Swipe.RIGHT) "p" else "q", 60)
                pad.done.clear()
            }
            val middle = 540f + random.nextInt(-100, 100)
            val x = middle - length / 2 * cos(angle).toFloat()
            val y = 375f - length / 2 * sin(angle).toFloat()
            pad.flick(random, x, y, angle, length, 70L + random.nextInt(130), 40L + random.nextInt(200))
            pad.at(2000)
            if (pad.done == listOf(swipe.name)) caught++
            if (pad.done.any { it != swipe.name } || pad.done.size > 1) wrong++
        }
        println("flicks caught: $caught of $count")
        assertEquals(0, wrong)
        assertTrue("$caught of $count", caught >= count * 0.95)
    }

    private val places = Keys.letters.associateWith { letter ->
        val row = listOf("qwertyuiop", "asdfghjkl", " zxcvbnm").indexOfFirst { letter in it }
        val column = listOf("qwertyuiop", "asdfghjkl", " zxcvbnm")[row].indexOf(letter)
        (column + 0.5f) * PadLimits.KEY to (row + 0.5f) * PadLimits.ROW
    }

    @Test
    fun `typing is never a swipe`() {
        val count = 10_000
        var wrong = 0
        val kinds = IntArray(5)
        for (seed in 0 until count) {
            val random = Random(seed)
            val pad = Pad()
            val from = Keys.letters.random(random)
            val to = Keys.letters.filter { it != from }.random(random)
            val (x1, y1) = places.getValue(from)
            val (x2, y2) = places.getValue(to)
            fun near(place: Float) = place + random.nextInt(-35, 36)
            fun way(startX: Float, startY: Float, endX: Float, endY: Float, ms: Long, start: Long, isLifted: Boolean) {
                val angle = kotlin.math.atan2((endY - startY).toDouble(), (endX - startX).toDouble())
                val length = kotlin.math.hypot(endX - startX, endY - startY)
                var t = 0L
                while (t < ms) {
                    val part = t.toFloat() / ms
                    val done = length * part * part * (3 - 2 * part)
                    pad.touch(if (t == 0L) PadAction.DOWN else PadAction.MOVE, startX + done * cos(angle), startY + done * sin(angle), start + t)
                    t += 7 + random.nextInt(4)
                }
                pad.touch(if (isLifted) PadAction.UP else PadAction.MOVE, endX, endY, start + ms)
            }
            val kind = seed % 5
            when (kind) {
                // A slide that ends in a press, before or after the surface reports the lift.
                0 -> {
                    val ms = 60L + random.nextInt(200)
                    way(near(x1), near(y1), near(x2), near(y2), ms, 0, isLifted = random.nextBoolean())
                    pad.down("$to", ms + 1 + random.nextInt(35))
                }
                // The thumb presses, seems to lift, and slides on to the next key.
                1 -> {
                    val x = near(x1)
                    val y = near(y1)
                    pad.touch(PadAction.DOWN, x, y, 0)
                    pad.down("$from", 15)
                    pad.touch(PadAction.UP, x, y, 16)
                    val upMs = 60L + random.nextInt(100)
                    val slideMs = if (random.nextBoolean()) upMs - 30 else upMs + random.nextInt(50)
                    if (slideMs > upMs) pad.up("$from", upMs)
                    way(x + 5, y + 5, near(x2), near(y2), 60L + random.nextInt(150), slideMs, isLifted = true)
                }
                // Two thumbs that the surface takes for one, and nobody presses anything.
                2 -> {
                    val x = near(x1)
                    val y = near(y1)
                    var t = 0L
                    val until = 20L + random.nextInt(80)
                    while (t < until) {
                        pad.touch(if (t == 0L) PadAction.DOWN else PadAction.MOVE, x + random.nextInt(-3, 4), y, t)
                        t += 7 + random.nextInt(4)
                    }
                    // Halfway between the two, or on the second.
                    val part = if (random.nextBoolean()) 0.5f else 1f
                    val jumpX = x + (x2 - x) * part
                    val jumpY = y + (y2 - y) * part
                    repeat(1 + random.nextInt(8)) {
                        pad.touch(PadAction.MOVE, jumpX + random.nextInt(-3, 4), jumpY, t)
                        t += 7 + random.nextInt(4)
                    }
                    pad.touch(PadAction.UP, jumpX, jumpY, t)
                }
                // Taps, with a finger that rolls.
                3 -> {
                    val x = near(x1)
                    val y = near(y1)
                    way(x, y, x + random.nextInt(-90, 91), y + random.nextInt(-90, 91), 30L + random.nextInt(100), 0, isLifted = true)
                }
                // A long slow slide, as if to scroll or to rest elsewhere.
                4 -> way(near(x1), near(y1), near(x2), near(y2), 280L + random.nextInt(600), 0, isLifted = random.nextBoolean())
            }
            pad.at(3000)
            val swipes = pad.done.count { name -> Swipe.entries.any { it.name == name } }
            if (swipes > 0) {
                wrong++
                kinds[kind]++
            }
        }
        println("false swipes: $wrong of $count, by kind ${kinds.toList()}")
        assertEquals(kinds.toList().toString(), 0, wrong)
    }
}
