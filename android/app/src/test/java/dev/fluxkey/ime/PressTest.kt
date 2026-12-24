package dev.fluxkey.ime

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Real keys, from Kotlin to the engine and back. */
@RunWith(RobolectricTestRunner::class)
class PressTest {
    private lateinit var engine: NativeEngine
    private var now = 10_000L

    @Before
    fun setUp() {
        needEngine()
        engine = NativeEngine()
        val assets = RuntimeEnvironment.getApplication().assets
        assertTrue(engine.loadLexicon(assets.open("lexicon.flx").readBytes()) > 0)
        assertTrue(engine.loadNgram(assets.open("ngram.fln").readBytes()))
    }

    @After
    fun tearDown() = engine.close()

    private fun type(keys: String): Pair<String, String> = keys.map {
        now += 130
        val case = if (it.isUpperCase()) LetterCase.SHIFT else LetterCase.LOWER
        engine.pushPress(it, now, case, shiftHeld = it.isUpperCase())
    }.last()

    private fun word(keys: String, isEnter: Boolean = false): CommitResult {
        type(keys)
        now += 130
        return engine.commitWord(now, isEnter)
    }

    @Test
    fun `the keys and what they become`() {
        assertEquals("tge" to "the", type("tge"))
        assertEquals("tge" to "the", engine.pushPress('4', now, LetterCase.LOWER, shiftHeld = false))
        val done = engine.commitWord(now + 130)
        assertEquals("the", done.committed)
        assertEquals("tge", done.raw)
        assertTrue(done.autocorrected)
        assertFalse(done.movedSpace)
        assertEquals("The", word("THe").committed)
        assertEquals("IDs", word("IDs").committed)
    }

    @Test
    fun `Enter leaves a word that exists and the word before`() {
        word("th")
        assertNull(word("ecat", isEnter = true).retroNew)
        engine.resetSentence()
        assertEquals("form", word("form", isEnter = true).committed)
        assertEquals("the", word("teh", isEnter = true).committed)
    }

    @Test
    fun `a space off by one letter`() {
        val before = word("th").committed
        val done = word("ecat")
        assertTrue(done.movedSpace)
        assertEquals(listOf(before, "the", "cat", "ecat"), listOf(done.retroOld, done.retroNew, done.committed, done.raw))
        type("sl")
        assertEquals("the cat" to "$before ecat", engine.takeBackPrevious())
        assertNull(engine.takeBackPrevious())
        assertEquals("sleep", type("eep").first)
    }

    @Test
    fun `the last change goes back while the next word is open`() {
        word("a")
        word("quikc")
        type("bro")
        assertEquals("quick" to "quikc", engine.takeBackPrevious())
        assertEquals("brown", type("wn").first)
    }

    @Test
    fun `a moved space goes back as a whole from behind one more word`() {
        word("yo")
        assertTrue(word("ucan").movedSpace)
        word("sleep")
        assertEquals("you can sleep" to "yo ucan sleep", engine.takeBackPrevious())
        assertNull(engine.takeBackPrevious())
    }

    private fun words() = engine.brainInspector().learned.map { it.word to it.count }.toSet()

    @Test
    fun `what was taught last is taken back`() {
        engine.learnWord("McZorb")
        val before = words()
        assertEquals("McZorb", word("mczorb").committed)
        assertEquals("McZorb" to "mczorb", engine.revertAndLearn())
        assertEquals(setOf("mczorb"), words().map { it.first }.toSet())
        val lesson = engine.newestLesson()
        engine.takeBackLearning(lesson - 1)
        assertEquals("another one", setOf("mczorb"), words().map { it.first }.toSet())
        engine.takeBackLearning(lesson)
        assertEquals(before, words())
        engine.takeBackLearning(lesson)
        assertEquals(before, words())
    }

    @Test
    fun `a word that is gone is learned without the capital of the keyboard`() {
        engine.learnLate("London", "", isByHand = false)
        engine.learnLate("Zylka", "", isByHand = false)
        engine.learnLate("Mirko", "", isByHand = true)
        assertEquals(setOf("London", "zylka", "Mirko"), words().map { it.first }.toSet())
        engine.learnLate("quikc", "quick", isByHand = true)
        engine.rejectLate("yo ucan", "you can")
        assertEquals(setOf("quikc" to "quick", "yo ucan" to "you can"), engine.brainInspector().anti.map { it.raw to it.rejected }.toSet())
        assertEquals(4, words().size)
    }
}
