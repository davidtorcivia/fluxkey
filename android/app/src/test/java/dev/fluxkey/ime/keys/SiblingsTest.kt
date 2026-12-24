package dev.fluxkey.ime.keys

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SiblingsTest {
    @Test
    fun `every sign without a key can be reached from a printed one`() {
        val printed = Keys.letters.map { Keys.signOf(it).toString() }
        val reached = printed.flatMap { Siblings.of(it) }.toSet()
        val missing = "$%&=[]{}<>\\|~^`€£°–".map { it.toString() }.filter { it !in reached }
        assertTrue("$missing", missing.isEmpty())
    }

    @Test
    fun `they go round`() {
        assertEquals("[", Siblings.next("("))
        assertEquals("(", Siblings.next("<"))
        assertEquals(listOf("&", "@"), Siblings.of("&"))
        for (sign in listOf("(", ")", "/", "-", "_", "@", "#", "*")) {
            var now = sign
            repeat(Siblings.of(sign).size) { now = Siblings.next(now)!! }
            assertEquals(sign, now)
        }
    }

    @Test
    fun `marks with a cycle of their own are left out`() {
        for (sign in listOf(".", ",", "?", "!", "...", ":", ";", "a", "")) assertNull(Siblings.next(sign))
    }
}
