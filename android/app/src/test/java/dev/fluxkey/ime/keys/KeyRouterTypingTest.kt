package dev.fluxkey.ime.keys

import android.view.KeyEvent
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import java.util.TreeMap
import kotlin.math.exp
import kotlin.math.roundToLong

/**
 * Two thumbs at 90 to 250 ms per key. They roll from key to key, touch the key beside the one they mean, now and then
 * hit only that one, and let go of Shift and Alt too late.
 *
 * What it counts for the times in [KeyTimes]: how often something happens that nobody wanted, and how often something
 * that was wanted.
 */
class KeyRouterTypingTest {
    /** How often the thumb on a key touches another one too. Alt is beside Z, Sym between M and Enter. */
    private val besides = mapOf(
        "z" to listOf(Keys.ALT to 0.03, "left shift" to 0.005),
        "a" to listOf(Keys.ALT to 0.01),
        "m" to listOf(Keys.SYM to 0.03),
        "k" to listOf(Keys.SYM to 0.003),
        "l" to listOf(Keys.SYM to 0.01),
        Keys.SPACE to listOf(Keys.SYM to 0.005),
        Keys.BACK to listOf(Keys.SYM to 0.005),
        Keys.ENTER to listOf(Keys.SYM to 0.03, Keys.SHIFT to 0.03),
    )

    private val words = ("the be to of and a in that have it for not on with he as you do at this but his by from they we say her " +
        "she or an will my one all would there their what so up out if about who get which go me when make can like time no just him " +
        "know take people into year your good some could them see other than then now look only come its over think also back after " +
        "use two how our work first well way even new want because any these give day most us home maybe sleep am size lazy tomorrow").split(' ')

    private class Event(val name: String, val isDown: Boolean, val timeMs: Long)

    /** One person for some seconds. */
    private inner class Thumbs(seed: Int) {
        private val random = Random(seed.toLong())
        private val tempo = 90 + random.nextInt(161)
        private val events = ArrayList<Event>()
        private val freeMs = HashMap<String, Long>()

        /** When the last key went down. */
        var atMs = 1_000_500L
        val wanted = ArrayList<String>()
        var keys = 0

        fun near(middle: Int, spread: Double) = (middle * exp(random.nextGaussian() * spread)).roundToLong()
        fun chance(part: Double) = random.nextDouble() < part
        fun word() = words[random.nextInt(words.size)]
        fun letter() = 'a' + random.nextInt(26)

        /** From the last key to the next. */
        fun beat() = maxOf(near(tempo, 0.25), 35)

        private fun hold(name: String, fromMs: Long, untilMs: Long) {
            events += Event(name, true, fromMs)
            events += Event(name, false, untilMs)
            freeMs[name] = untilMs + 25
        }

        fun press(name: String, afterMs: Long = beat(), holdMs: Long = maxOf(near(60 + tempo / 3, 0.25), 35), isClean: Boolean = false): Long {
            atMs = maxOf(atMs + afterMs, freeMs[name] ?: 0)
            keys++
            val untilMs = atMs + holdMs
            val beside = besides[name]?.firstOrNull { chance(it.second) }?.first
            if (!isClean && beside != null && (freeMs[beside] ?: 0) < atMs - 60) {
                // Hit alone, instead of the key.
                if (beside == Keys.SYM && chance(0.1)) {
                    hold(beside, atMs, untilMs)
                    return untilMs
                }
                val fromMs = atMs + (random.nextGaussian() * if (chance(0.15)) 40 else 15).roundToLong()
                hold(beside, fromMs, maxOf(fromMs + 15, untilMs + (random.nextGaussian() * 20).roundToLong()))
            }
            hold(name, atMs, untilMs)
            return untilMs
        }

        fun type(text: String) {
            for (char in text) {
                press("$char")
                wanted += if (char == ' ') "space" else "$char"
            }
        }

        /** Shift, Alt or Sym held for some keys, and usually let go after them. */
        fun chord(modifier: String, keys: String, pauseMs: Long, gapMs: Int, holdMs: Long = near(90, 0.25)) {
            val fromMs = maxOf(atMs + pauseMs, freeMs[modifier] ?: 0)
            atMs = fromMs
            var keyUpMs = 0L
            keys.forEachIndexed { i, key ->
                keyUpMs = press(if (key == '\n') Keys.ENTER else "$key", if (i == 0) maxOf(near(gapMs, 0.4), 20) else beat(), holdMs, isClean = true)
            }
            hold(modifier, fromMs, maxOf(keyUpMs + if (chance(0.1)) -near(20, 0.5) else near(45, 0.5), atMs + 5))
        }

        fun tap(modifier: String, pauseMs: Long) {
            press(modifier, pauseMs, isClean = true)
        }

        fun play(): FakeKeyboard {
            val board = FakeKeyboard()
            val timer = FakeTimer()
            val router = KeyRouter(board, board, timer)
            val down = HashSet<String>()
            for (event in events.sortedBy { it.timeMs }) {
                timer.moveTo(event.timeMs)
                if (event.isDown) down += event.name else down -= event.name
                val meta = (if (Keys.SHIFT in down || "left shift" in down) KeyEvent.META_SHIFT_ON else 0) or
                    (if (Keys.ALT in down) KeyEvent.META_ALT_ON else 0) or (if (Keys.SYM in down) KeyEvent.META_SYM_ON else 0)
                router.onKey(Keys.event(event.name, event.isDown, event.timeMs, meta = meta))
            }
            timer.moveTo(timer.nowMs + 1000)
            return board
        }
    }

    private fun isWritten(what: String) = what.length == 1 || what == "space" || what == "back" || what.startsWith("sign ") ||
        what == "enter USUAL" || what == "enter NEW_LINE"

    /** How many of [a] and [b] do not fit together. */
    private fun distance(a: List<String>, b: List<String>): Int {
        var above = IntArray(b.size + 1) { it }
        for (i in a.indices) {
            val row = IntArray(b.size + 1)
            row[0] = i + 1
            for (j in b.indices) row[j + 1] = minOf(above[j] + if (a[i] == b[j]) 0 else 1, above[j + 1] + 1, row[j] + 1)
            above = row
        }
        return above[b.size]
    }

    /** A Shift that is up late makes another capital. The engine knows of that. */
    private fun plain(log: List<String>) = log.map { it.removeSuffix(" HELD").removeSuffix(" NEXT_ONLY") }

    private fun Thumbs.sentence() {
        val first = letter()
        chord(Keys.SHIFT, "$first", 0, 80)
        wanted += "$first"
        repeat(10) {
            type(" " + word())
            if (chance(0.1)) {
                press(Keys.BACK, beat() + 100)
                wanted += "back"
            }
        }
        type(" ")
        chord(Keys.ALT, "sd", beat(), 110)
        wanted += listOf("sign 4", "sign 5")
        type(" " + word())
        press(Keys.ENTER)
        wanted += "enter USUAL"
        type(word() + " ")
    }

    @Test
    fun `hardly anything happens that nobody wanted`() {
        var keys = 0
        var wrong = 0
        val commands = TreeMap<String, Int>()
        for (seed in 0 until TYPISTS) {
            val thumbs = Thumbs(seed)
            thumbs.sentence()
            val log = plain(thumbs.play().log)
            keys += thumbs.keys
            wrong += distance(thumbs.wanted, log.filter(::isWritten))
            // What the line got is lost, and counts there.
            for (what in log) if (!isWritten(what) && (what.length != 6 || !what.startsWith("line "))) commands.merge(what, 1, Int::plus)
        }
        val wrongShare = 1000.0 * wrong / keys
        val commandShare = 1000.0 * commands.values.sum() / keys
        println("typing, per 1000 of $keys keys: %.2f lost, doubled or wrong, %.2f unwanted commands %s".format(wrongShare, commandShare, commands))
        assertTrue("$wrongShare wrong", wrongShare < 2.0)
        assertTrue("$commandShare unwanted: $commands", commandShare < 0.6)
        assertNull("sent", commands["enter SEND"])
        assertTrue("$commands", commands.filterKeys { !it.startsWith("line ") }.values.sum() <= keys / 50_000)
    }

    /** At least [least] of 100 people get what they want. [how] says what that is. */
    private fun check(what: String, least: Int, how: Thumbs.() -> List<String>) {
        var works = 0
        for (seed in 0 until TYPISTS) {
            val thumbs = Thumbs(seed)
            thumbs.type(thumbs.word())
            val before = thumbs.wanted.size
            val wanted = thumbs.how()
            if (plain(thumbs.play().log).drop(before) == wanted) works++
        }
        val share = 100.0 * works / TYPISTS
        println("%s: %.1f %%".format(what, share))
        assertTrue("$what: $share", share >= least)
    }

    /** Between typing and a command, for one who thinks a moment. */
    private fun Thumbs.pause() = beat() + near(150, 0.6)

    @Test
    fun `what is wanted happens`() {
        fun Thumbs.search(): List<String> {
            val word = word()
            type(word)
            return listOf("line Open") + word.map { "line $it" }
        }
        check("tap Sym and search", 99) {
            tap(Keys.SYM, pause())
            atMs += near(80, 0.5)
            search()
        }
        // As fast as the letters it cannot be told from a slip.
        check("the same without any pause", 70) {
            tap(Keys.SYM, beat())
            search()
        }
        check("Sym and C", 87) {
            chord(Keys.SYM, "c", pause(), 130)
            listOf("ctrl c")
        }
        check("Sym and V, then on", 87) {
            chord(Keys.SYM, "v", pause(), 130)
            atMs += near(80, 0.5)
            type("so")
            listOf("ctrl v", "s", "o")
        }
        check("Sym and Space held", 98) {
            chord(Keys.SYM, " ", pause(), 130, near(2500, 0.3))
            listOf("talk true", "talk false")
        }
        check("Sym and Enter", 90) {
            chord(Keys.SYM, "\n", pause(), 170)
            listOf("enter SEND")
        }
        check("Alt and a digit", 97) {
            type(" ")
            chord(Keys.ALT, "s", beat(), 110)
            type(" of")
            listOf("space", "sign 4", "space", "o", "f")
        }
        check("tap Alt for a sign", 98) {
            tap(Keys.ALT, beat())
            press("m")
            type(" of")
            listOf("sign .", "space", "o", "f")
        }
        check("Shift and a letter", 99) {
            type(" ")
            chord(Keys.SHIFT, "t", beat(), 80)
            type("he")
            listOf("space", "t", "h", "e")
        }
        check("tap Shift for a letter", 99) {
            type(" ")
            tap(Keys.SHIFT, beat())
            type("the")
            listOf("space", "t", "h", "e")
        }
    }

    private companion object {
        const val TYPISTS = 4000
    }
}
