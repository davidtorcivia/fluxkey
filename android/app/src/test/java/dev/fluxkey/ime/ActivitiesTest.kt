package dev.fluxkey.ime

import android.net.Uri
import android.os.Looper
import android.view.ViewGroup
import android.widget.Switch
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import java.io.File
import java.time.Duration

/** Needs the host build of `libfluxkey`, see [FluxKeyImeServiceTest]. */
@RunWith(RobolectricTestRunner::class)
class ActivitiesTest {
    private val app = RuntimeEnvironment.getApplication()
    private val brainFile get() = File(app.filesDir, "brain.flb")
    private val uri = Uri.parse("content://docs/brain")

    @Before fun setUp() {
        needEngine()
        BrainStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
    }

    private fun brainWith(vararg words: String) =
        NativeEngine().use { e -> words.forEach { e.learnWord(it) }; e.saveBrain() }

    /** Types [word], and takes back what it is corrected to. */
    private fun turnDown(e: NativeEngine, word: String) {
        val assets = File(System.getProperty("fluxkey.assets") ?: "src/main/assets")
        e.loadLexicon(File(assets, "lexicon.flx").readBytes())
        val rows = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
        val inset = floatArrayOf(0f, 0.5f, 1.5f)
        val rects = rows.flatMapIndexed { r, row -> row.indices.flatMap { listOf((it + 0.5f + inset[r]) / 10f, (r + 0.5f) / 3f, 0.09f, 0.3f) } }.toFloatArray()
        val chars = rows.joinToString("")
        e.setLayout(chars, rects)
        word.forEachIndexed { i, c -> chars.indexOf(c).let { e.pushTap(rects[it * 4], rects[it * 4 + 1], 100L * i, 0.1f, 0.1f, 0f, LetterCase.LOWER) } }
        assertTrue(e.commitWord(2000).autocorrected)
        e.revertAndLearn()
        e.flushPendingObs()
    }

    private fun learned() = NativeEngine().use { e ->
        assertTrue(e.loadBrain(brainFile.readBytes()))
        e.brainInspector().learned.map { it.word }.toSet()
    }

    private fun settings(vararg path: String): SettingsActivity =
        Robolectric.buildActivity(SettingsActivity::class.java).setup().get().apply {
            settle()
            path.forEach(::tap)
        }

    @Test fun `the model page states where the model is from`() {
        val a = settings("Language model")
        assertTrue("unofficial fine-tune of FUTO" in a.shownText())
        assertTrue("non-commercial" in a.shownText())
        a.tap("License")
        assertEquals(PinnedModel.FUTO_LICENSE_PAGE, shadowOf(a).nextStartedActivity.dataString)
        a.tap("Model page")
        assertEquals(PinnedModel.FUTO_ENGLISH_TAP_PAGE, shadowOf(a).nextStartedActivity.dataString)
    }

    @Test fun `correcting where apps ask not to is off until switched on`() {
        val a = settings("Typing")
        assertFalse((a.find("Correct everywhere") as Switch).isChecked)
        a.tap("Correct everywhere")
        assertTrue(FluxPrefs(app).correctEverywhere)
    }

    @Test fun `settings reject a damaged backup and import a good one`() {
        brainFile.writeBytes(brainWith("mine"))
        val a = settings("Backup")
        val good = brainWith("theirs")

        shadowOf(app.contentResolver).registerInputStream(uri, good.copyOf(good.size / 2).inputStream())
        a.picked(102, uri)
        assertTrue("Not imported" in a.shownText())
        assertEquals(setOf("mine"), learned())

        shadowOf(app.contentResolver).registerInputStream(uri, good.inputStream())
        a.picked(102, uri)
        assertTrue("Backup imported" in a.shownText())
        assertFalse("Not imported" in a.shownText())
        assertEquals(setOf("theirs"), learned())

        val out = ByteArrayOutputStream()
        shadowOf(app.contentResolver).registerOutputStream(uri, out)
        a.picked(101, uri)
        assertTrue("Backup saved" in a.shownText())
        // The words are one part of it, next to the settings.
        val words = ZipInputStream(out.toByteArray().inputStream()).use { zip ->
            zip.nextEntry
            zip.readBytes()
        }
        assertArrayEquals(good, words)
    }

    @Test fun `words and backups of an older version are not called damaged`() {
        val old = brainWith("old").also { "FLB6".toByteArray().copyInto(it) }
        brainFile.writeBytes(old)
        File(app.filesDir, "brain.flb.bak").writeBytes(old)
        val words = settings("Your words").shownText()
        assertFalse(words, "damaged" in words)
        val a = settings("Backup")
        assertFalse(a.shownText(), "damaged" in a.shownText())
        shadowOf(app.contentResolver).registerInputStream(uri, old.inputStream())
        a.picked(102, uri)
        assertTrue(a.shownText(), "from another version of FluxKey" in a.shownText())
        assertFalse(a.shownText(), "damaged" in a.shownText())
    }

    @Test fun `settings reject a model that does not load`() {
        val model = File(app.filesDir, "semantic_lm.gguf").apply { writeText("working model") }
        FluxPrefs(app).ggufModelPath = model.path
        val a = settings("Language model")
        shadowOf(app.contentResolver).registerInputStream(uri, ("GGUF" + "x".repeat(2_000_000)).byteInputStream())
        a.picked(103, uri)
        assertTrue("Not imported" in a.shownText())
        assertEquals("working model", model.readText())
        assertEquals(model.path, FluxPrefs(app).ggufModelPath)
    }

    @Test fun `removing a word keeps what the keyboard saved meanwhile`() {
        brainFile.writeBytes(brainWith("wrongword"))
        val a = settings("Your words")
        NativeEngine().use { e ->
            BrainStore.get(app).openSession(e).update { e.learnWord("newword") }
        }
        a.tap("Remove wrongword")
        assertNull(a.find("wrongword"))
        a.tap("Undo")
        assertNotNull(a.find("wrongword"))
        assertEquals(setOf("newword", "wrongword"), learned())

        val other = a.find("Remove newword")
        a.tap("Remove wrongword")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(60))
        a.settle()
        assertNotNull("there is no hurry", a.find("Undo"))
        assertSame("the other words stay where they are", other, a.find("Remove newword"))
        assertEquals(setOf("newword", "wrongword"), learned())
        a.tap("Back")
        a.settle()
        assertEquals(setOf("newword"), learned())
        a.tap("Your words")
        assertNull(a.find("wrongword"))
        assertNull("it can no longer be undone", a.find("Undo"))
        assertNotNull(a.find("newword"))
    }

    @Test fun `removed words are gone for good once the settings are left`() {
        brainFile.writeBytes(brainWith("one", "two", "three"))
        val c = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val a = c.get()
        a.settle()
        a.tap("Your words")
        a.tap("Remove one")
        a.tap("Remove two")
        assertNull(a.find("one"))
        a.settle()
        assertEquals("one can be brought back, the one before it cannot", setOf("two", "three"), learned())
        c.pause()
        a.settle()
        assertEquals(setOf("three"), learned())
        c.stop().destroy()
    }

    @Test fun `every word is listed, without the page having to wait for a long list`() {
        val words = (0 until 200).map { n -> "word" + "$n".map { 'a' + it.digitToInt() }.joinToString("") }
        brainFile.writeBytes(brainWith(*words.toTypedArray()))
        val a = settings("Theme")
        a.tap("Back")
        a.find("Your words")!!.let { v -> generateSequence(v) { it.parent as? android.view.View }.first { it.isClickable } }.performClick()
        val main = shadowOf(Looper.getMainLooper())
        var most = 0
        var before = a.shownViews().size
        val until = System.currentTimeMillis() + 60_000
        while (a.find(words.last()) == null && System.currentTimeMillis() < until) {
            if (main.isIdle) Thread.sleep(5) else main.runOneTask()
            val now = a.shownViews().size
            most = maxOf(most, now - before)
            before = now
        }
        a.settle()
        val text = a.shownText().lines().filter { it.startsWith("word") }
        assertEquals(words.sorted(), text)
        assertTrue("$most views at once", most < 150)
        a.tap("Remove ${words[150]}")
        a.tap("Back")
        a.settle()
        assertEquals(words.toSet() - words[150], learned())
    }

    @Test fun `words that are never corrected are listed apart and can be brought back`() {
        brainFile.writeBytes(NativeEngine().use { e ->
            e.learnWord("aoife")
            turnDown(e, "taht")
            e.saveBrain()
        })
        val a = settings("Your words")
        val text = a.shownText()
        assertTrue(text.indexOf("Learned") < text.indexOf("aoife"))
        assertTrue(text.indexOf("aoife") < text.indexOf("Never corrected"))
        assertTrue(text.indexOf("Never corrected") < text.indexOf("taht"))
        assertEquals("each word is listed once", 1, Regex("taht").findAll(text).count())
        assertTrue("to that" in text)

        fun blocked() = NativeEngine().use { e -> e.loadBrain(brainFile.readBytes()); e.brainInspector().anti.map { it.raw } }
        a.tap("Correct taht again")
        assertNull(a.find("taht"))
        a.tap("Undo")
        assertNotNull(a.find("taht"))
        assertEquals(listOf("taht"), blocked())
        a.tap("Correct taht again")
        a.tap("Back")
        a.settle()
        assertEquals(emptyList<String>(), blocked())
        a.tap("Your words")
        assertNull(a.find("Never corrected"))
    }

    @Test fun `an import goes on through a restart of the activity`() {
        val c = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        var a = c.get()
        a.settle()
        a.tap("Language model")
        val gate = CountDownLatch(1)
        shadowOf(app.contentResolver).registerInputStream(uri, object : InputStream() {
            override fun read(): Int {
                gate.await(10, TimeUnit.SECONDS)
                return -1
            }
        })
        a.picked(103, uri, wait = false)
        assertNotNull(a.find("Checking the file"))
        assertFalse(a.find("Download, 38 MB")!!.isEnabled)
        c.recreate()
        a = c.get()
        assertEquals("Language model", a.title.toString())
        assertNotNull(a.find("Checking the file"))
        gate.countDown()
        val until = System.currentTimeMillis() + 10_000
        while ("Not imported" !in a.shownText() && System.currentTimeMillis() < until) {
            Thread.sleep(20)
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertTrue("Not imported" in a.shownText())
        assertTrue(a.find("Download, 38 MB")!!.isEnabled)
        c.pause().stop().destroy()
    }

    @Test fun `calibration goes on where it was after a restart of the activity`() {
        fun calibrated(restart: Boolean): List<GaussianOverlayPoint> {
            brainFile.writeBytes(brainWith("before"))
            BrainStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
            val c = Robolectric.buildActivity(CalibrationActivity::class.java).setup()
            val words = "the quick brown fox jumps over the lazy dog".split(' ')
            for ((i, word) in words.withIndex()) {
                if (i == 4 && restart) c.recreate()
                assertNotNull("word $i", c.get().find("Type $word"))
                for (ch in word) c.get().onLetterTap(0.5f, 0.5f, 100L, 60f, 50f, 0f, ch)
                c.get().onSpaceTap(200L)
            }
            c.get().tap("Done")
            c.pause().stop().destroy()
            return NativeEngine().use { e -> e.loadBrain(brainFile.readBytes()); e.debugGaussians() }
        }
        val whole = calibrated(restart = false)
        val interrupted = calibrated(restart = true)
        assertTrue(whole.sumOf { it.samples } > 0)
        assertEquals(emptyList<Any>(), whole.zip(interrupted).filter { (a, b) -> a != b })
    }

    /** On a large screen nobody can keep it upright. */
    @Test @Config(qualifiers = "w1280dp-h800dp-land-mdpi") fun `calibration fits a tablet held sideways`() {
        val c = Robolectric.buildActivity(CalibrationActivity::class.java).setup()
        val root = c.get().findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
        val (poster, sentence, keyboard) = List(3, root::getChildAt)
        assertEquals(root.height, keyboard.bottom)
        assertTrue("${keyboard.height} of ${root.height}", keyboard.height in 1..root.height / 2)
        assertTrue("${sentence.height}", sentence.height > 80)
        assertTrue("${poster.height}", poster.height > 150)
        c.pause().stop().destroy()
    }

    @Test fun `calibration trains on top of what the keyboard saved meanwhile`() {
        brainFile.writeBytes(brainWith("before"))
        val c = Robolectric.buildActivity(CalibrationActivity::class.java).setup()
        val a = c.get()
        for (ch in "the") a.onLetterTap(0.5f, 0.5f, 100L, 60f, 50f, 0f, ch)
        a.onSpaceTap(200L)
        NativeEngine().use { e ->
            BrainStore.get(app).openSession(e).update { e.learnWord("meanwhile") }
        }
        a.tap("Done")
        assertEquals(setOf("before", "meanwhile"), learned())
        c.pause().stop().destroy()
    }
}
