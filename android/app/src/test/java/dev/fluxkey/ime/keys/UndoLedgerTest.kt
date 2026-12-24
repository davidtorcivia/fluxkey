package dev.fluxkey.ime.keys

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class UndoLedgerTest {
    private val ledger = UndoLedger()
    private var now = 10_000L

    /** What Swipe Up does to the text in front of the cursor. Null if nothing. */
    private fun up(text: String, open: String = ""): String? {
        val act = ledger.newest ?: return null
        val seen = text.takeLast(ledger.reach(act))
        val found = ledger.look(seen, seen.length < ledger.reach(act), open, now) ?: return null
        assertTrue(text.endsWith(act.new + found.later))
        ledger.takeBack(found, open, now)
        return text.dropLast(act.new.length + found.later.length) + act.old + found.later
    }

    private fun correct(before: String, old: String, new: String, end: String = " ") =
        ledger.addChange(Act.Kind.CORRECTION, before, old, new, end, now)

    @Test fun `finds the act behind what was typed since`() {
        correct("see the ", "teh", "the")
        assertEquals("see teh wo", up("see the wo", "wo"))
        assertNull(up("see teh wo", "wo"))
    }

    @Test fun `one finished word may follow, not two`() {
        correct("see the ", "teh", "the")
        now += 5000
        assertNull(up("see the one two "))
        assertEquals("see teh one. ", up("see the one. "))
    }

    @Test fun `in the middle of a word there are two seconds, and again two after the last time`() {
        correct("the ", "teh", "the")
        correct("the world ", "wrold", "world")
        now += 2000
        assertEquals("the wrold a", up("the world a", "a"))
        now += 2000
        assertEquals("teh wrold a", up("the wrold a", "a"))
        correct("the ", "teh", "the")
        now += 2001
        assertNull(up("the a", "a"))
        // After the word it can go again.
        assertEquals("teh a ", up("the a "))
    }

    @Test fun `the words that came with an act do not count`() {
        ledger.addChange(Act.Kind.WORD_BEFORE, "when I love ", "u", "I", " love ", now)
        assertEquals("when u love it ", up("when I love it "))
        ledger.addChange(Act.Kind.WORD_BEFORE, "when I love ", "u", "I", " love ", now)
        assertNull(up("when I love it so "))
    }

    @Test fun `another text is left alone`() {
        for (now in listOf("", "the ", "see them ", "saw the ", "see The ", "I see the ")) {
            correct("see the ", "teh", "the")
            assertNull(now, up(now))
            ledger.clear()
        }
        // The app did not take the correction as it was.
        correct("see tha ", "teh", "the")
        assertNull(ledger.newest)
    }

    @Test fun `it does not guess between two places`() {
        ledger.addDeletion("ha ", "ha ".repeat(40), now)
        // It could have been before or after these. Both give the same text.
        assertEquals("ha ".repeat(42), up("ha ".repeat(41)))
        ledger.addDeletion("ho ", "ha ".repeat(40), now)
        assertNull(up("ha ".repeat(41)))
    }

    @Test fun `spaces can have become others, and stay as they are`() {
        correct("see the ", "teh", "the")
        assertEquals("see\u00A0teh\u00A0a", up("see\u00A0the\u00A0a", "a"))
    }

    @Test fun `what was undone by hand is forgotten`() {
        correct("see the ", "teh", "the")
        ledger.prune("see the", isWhole = true)
        assertNotNull(ledger.newest)
        ledger.prune("see th", isWhole = true)
        assertNull(ledger.newest)
        // Only the end of the text can be seen.
        correct("x".repeat(200) + " the ", "teh", "the")
        ledger.prune("x".repeat(60) + " the", isWhole = false)
        assertNotNull(ledger.newest)
        ledger.prune("x".repeat(60) + " th", isWhole = false)
        assertNull(ledger.newest)
    }

    @Test fun `swiping through the choices is one act`() {
        correct("see the ", "teh", "the")
        ledger.chose("teh", "the", "tea", "see tea ", " ", changedBefore = false, now)
        ledger.chose("teh", "tea", "ten", "see ten ", " ", changedBefore = false, now)
        assertEquals("see teh ", up("see ten "))
        assertNull(ledger.newest)
        ledger.chose("teh", "the", "teh", "see teh ", " ", changedBefore = false, now)
        assertNull("the typed word is no act", ledger.newest)
    }

    @Test fun `a dictation goes and comes`() {
        ledger.addChange(Act.Kind.SPEECH, "so hello there", "", "hello there", "", now)
        assertEquals("so ", up("so hello there"))
        assertEquals("so hello there", up("so "))
        assertEquals("so ", up("so hello there"))
    }

    @Test fun `what comes back has one space on each side`() {
        fun follow(kind: Act.Kind, left: String, later: String) = ledger.follow(Act(kind, "", "", "", 0), left, later)
        for ((left, later, want) in listOf(
            Triple("one two", "x ", " x "), Triple("one two ", " x", "x"), Triple("one two ", "x", "x"), Triple("one two", " x", " x"),
            Triple("", " x", "x"), Triple("one", ", x", ", x"), Triple("one\n", " x", "x"), Triple("one", "", ""),
        )) {
            for (kind in listOf(Act.Kind.DELETION, Act.Kind.SPEECH, Act.Kind.SPEECH_GONE)) assertEquals(want, follow(kind, left, later))
        }
        assertEquals(" x", follow(Act.Kind.SPEECH_GONE, "Hello there.", "x"))
        assertEquals("the user typed it", "  x", follow(Act.Kind.CORRECTION, "teh", "  x"))
    }

    @Test fun `only the last ten are kept`() {
        val text = "a b c d e f g h i j k l"
        for (end in text.length - 1 downTo 1 step 2) ledger.addDeletion(text.substring(end - 1, end + 1), text.take(end - 1), now)
        var left = "a"
        repeat(10) { left = up(left)!! }
        assertEquals("a b c d e f g h i j k", left)
        assertNull(up(left))
    }

    /** Random acts and typing. An act that is taken back leaves the text before it with all that was typed since. */
    @Test fun `text after up is text before the act plus later typing`() {
        class Known(val without: String, val with: String)
        var hits = 0
        for (seed in 1..4000) {
            val random = Random(seed)
            fun word() = (1..random.nextInt(1, 6)).map { "aab'e"[random.nextInt(5)] }.joinToString("")
            ledger.clear()
            var text = (0..random.nextInt(30)).joinToString("") { word() + " " }
            var open = ""
            val known = ArrayDeque<Known>()
            repeat(random.nextInt(2, 25)) {
                now += random.nextLong(900)
                when (random.nextInt(7)) {
                    0, 1 -> "abe"[random.nextInt(3)].let { text += it; open += it }
                    2 -> { text += " "; open = "" }
                    3 -> if (open.isNotEmpty()) {
                        val new = word()
                        val place = text.dropLast(open.length)
                        known += Known(text, "$place$new")
                        text = "$place$new "
                        if (new != open) correct(text, open, new) else known.removeLast()
                        open = ""
                    }
                    4 -> if (open.isEmpty() && text.isNotBlank()) {
                        val left = text.trimEnd().dropLastWhile { it != ' ' }
                        val space = if (left.endsWith(' ') && text.endsWith(' ')) 1 else 0
                        known += Known(text.dropLast(space), left.dropLast(space))
                        ledger.addDeletion(text.drop(left.length), left.takeLast(96), now)
                        text = left
                    }
                    5 -> if (text.isNotEmpty() && open.isEmpty()) {
                        text = text.dropLast(1)
                        while (known.isNotEmpty() && !text.startsWith(known.last().with)) known.removeLast()
                        ledger.prune(text.takeLast(96), text.length <= 96)
                    }
                    6 -> {
                        val result = up(text, open) ?: return@repeat
                        val last = known.removeLastOrNull() ?: throw AssertionError("seed $seed: $text -> $result")
                        assertEquals("seed $seed", last.without + text.removePrefix(last.with), result)
                        text = result
                        hits++
                        // Half a word that came back belongs to the letters behind it.
                        if (open.isNotEmpty()) open = text.takeLastWhile { it != ' ' }
                    }
                }
            }
        }
        assertTrue("$hits", hits > 1000)
    }
}
