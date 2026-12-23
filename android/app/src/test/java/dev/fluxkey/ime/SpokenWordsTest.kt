package dev.fluxkey.ime

import org.junit.Assert.assertEquals
import org.junit.Test

class SpokenWordsTest {
    private val said = SpokenWords()
    private val written = ArrayList<String>()
    private var now = 0L

    /** Writes everything down at once and tells what had to be done for it. */
    private fun write(isBegun: Boolean = true, areFirstsMissing: Boolean = false): String {
        val changes = said.changes(written.toList(), if (isBegun) written.size else 0, areFirstsMissing, now)
        for (change in changes) {
            repeat(change.until - change.from) { written.removeAt(change.from) }
            written.addAll(change.from, change.words)
        }
        return changes.joinToString("; ") { "${it.from}-${it.until} ${it.words.joinToString(" ")}".trim() }
    }

    private fun hear(text: String, after: Long = 500, final: Boolean = false): String {
        now += after
        said.hear(text, now, final)
        return write()
    }

    private val page get() = written.joinToString(" ")

    @Test
    fun `the last word waits until it is certain`() {
        hear("Write a sure.")
        assertEquals("Write a", page)
        hear("Write a short out.")
        assertEquals("Write a short", page)
        now += SpokenWords.WORD_MS
        write()
        assertEquals("without the full stop that every guess has", "Write a short out", page)
        now += SpokenWords.MARK_MS
        write()
        assertEquals("Write a short out.", page)
        assertEquals(0L, said.nextAt(now))
    }

    @Test
    fun `it tells when there is more to write`() {
        assertEquals(0L, said.nextAt(now))
        hear("Hello.")
        assertEquals("", page)
        while (said.nextAt(now) != 0L) {
            now = said.nextAt(now)
            write()
        }
        assertEquals("Hello.", page)
    }

    @Test
    fun `a word further back changes only when it is said twice`() {
        hear("the dock string is here now")
        assertEquals("the dock string is here", page)
        assertEquals("5-5 now", hear("the dockstring is here now and"))
        // The engine has changed its mind back.
        hear("the dock string is here now and then")
        assertEquals("the dock string is here now and", page)
        hear("the dockstring is here now and then")
        assertEquals("1-3 dockstring", hear("the dockstring is here now and then."))
        assertEquals("the dockstring is here now and", page)
    }

    @Test
    fun `what is not written yet changes at once`() {
        now += 500
        said.hear("the dock string is here now", now, false)
        write()
        said.hear("the dockstring is here now", now + 500, false)
        assertEquals("1-3 dockstring", write(isBegun = false))
    }

    @Test
    fun `the final text is right at once and to the last mark`() {
        hear("Agenda for the apparent volunteer meeting")
        hear("Agenda for the parent volunteer meeting at noon", final = true)
        assertEquals("Agenda for the parent volunteer meeting at noon", page)
        hear("Agenda: for the parent volunteer meeting at noon.", final = true)
        assertEquals("Agenda: for the parent volunteer meeting at noon.", page)
        assertEquals("", hear("Agenda: for the parent volunteer meeting at noon.", final = true))
        assertEquals("0-8", hear("", final = true))
    }

    @Test
    fun `a word that is said more than once is not mistaken for another one`() {
        hear("Priya Ramon at Priya.raman at Northwind", final = true)
        assertEquals("5-6 northwind.io for; 1-4 Roman atria.raman", hear("Priya Roman atria.raman at northwind.io for", final = true))
    }

    @Test
    fun `words that have left the page are not written again`() {
        val all = (1..400).map { "w$it" }
        written += all.subList(380, 398)
        said.hear(all.joinToString(" "), 1000L, true)
        now = 1000L
        assertEquals("18-18 w399 w400", write(areFirstsMissing = true))
        said.hear(all.toMutableList().also { it[2] = "other"; it[390] = "new" }.joinToString(" "), 2000L, true)
        assertEquals("10-11 new", write(areFirstsMissing = true))
    }
}
