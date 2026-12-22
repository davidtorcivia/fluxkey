package dev.fluxkey.ime

import android.app.Application
import android.net.Uri
import android.os.Looper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** The tests of the core have a model with the right structure. It is tiny, and it knows nothing. */
internal val TINY_MODEL = File(System.getProperty("fluxkey.assets") ?: "src/main/assets", "../../../../../core/fluxkey-core/tests/data/tap_tiny_q8.bin")

/** Waits for the thread of the model in [owner], or hands it a job. */
internal fun modelThread(owner: LanguageModel): ExecutorService =
    LanguageModel::class.java.getDeclaredField("executor").apply { isAccessible = true }.get(owner) as ExecutorService

/** Needs the host build of `libfluxkey`, see [FluxKeyImeServiceTest]. */
@RunWith(RobolectricTestRunner::class)
class LanguageModelTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val prefs = FluxPrefs(app)
    private lateinit var engine: NativeEngine
    private lateinit var model: LanguageModel
    private val installed = File(app.filesDir, "semantic_lm.gguf")

    @Before fun setUp() {
        try {
            engine = NativeEngine()
        } catch (e: LinkageError) {
            assumeNoException("libfluxkey is not built for this machine", e)
        }
        ModelFile::class.java.getDeclaredField("cleaned").apply { isAccessible = true }.set(ModelFile, false)
        model = LanguageModel(app, prefs, engine)
    }

    @After fun tearDown() {
        if (::model.isInitialized) model.close()
    }

    private fun settle() {
        modelThread(model).submit {}.get()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun isLoaded(): Boolean {
        settle()
        return engine.stats().neuralLoaded
    }

    private fun install() {
        val from = ModelFile.temporary(app, "test")
        TINY_MODEL.copyTo(from, overwrite = true)
        assertTrue(ModelFile.install(app, from))
    }

    private fun files() = app.filesDir.list()!!.filter { "semantic_lm" in it }

    // ---- The file ----

    @Test fun `installing packs the file and leaves nothing else`() {
        val gen = prefs.ggufImportGen
        install()
        assertEquals(listOf(installed.name), files())
        assertEquals(TINY_MODEL.length(), installed.length())
        assertFalse("not packed", installed.readBytes().contentEquals(TINY_MODEL.readBytes()))
        assertEquals(installed, ModelFile.installed(prefs))
        assertNotEquals(gen, prefs.ggufImportGen)
        // What the keyboard loads has nothing left to pack.
        val packed = installed.readBytes()
        model.onKeyboardShown()
        assertTrue(isLoaded())
        assertTrue(installed.readBytes().contentEquals(packed))
    }

    @Test fun `a file that does not load replaces nothing`() {
        install()
        val good = installed.readBytes()
        val gen = prefs.ggufImportGen
        for (bad in listOf(ByteArray(0), "GGUF".toByteArray(), TINY_MODEL.readBytes().let { it.copyOf(it.size / 2) })) {
            val from = ModelFile.temporary(app, "test").apply { writeBytes(bad) }
            assertFalse(ModelFile.install(app, from))
            assertEquals(listOf(installed.name), files())
            assertTrue(installed.readBytes().contentEquals(good))
            assertEquals(gen, prefs.ggufImportGen)
        }
    }

    @Test fun `leftovers go once, before anything new is on its way`() {
        install()
        ModelFile::class.java.getDeclaredField("cleaned").apply { isAccessible = true }.set(ModelFile, false)
        val others = listOf("brain.flb").onEach { File(app.filesDir, it).writeText("x") }
        val old = listOf("semantic_lm.gguf.packing", "semantic_lm.gguf.tmp", "semantic_lm_import.gguf.tmp", "semantic_lm.gguf.download")
        for (name in old) File(app.filesDir, name).writeText("x")
        val new = ModelFile.temporary(app, "part").apply { writeText("a running download") }
        assertEquals(setOf(installed.name, new.name), files().toSet())
        for (name in others) assertTrue(File(app.filesDir, name).exists())
        // The keyboard is shown for the first time while the download runs.
        model.onKeyboardShown()
        assertTrue(isLoaded())
        assertTrue(new.exists())
    }

    @Test fun `a file nobody uses is a leftover too`() {
        installed.writeText("the process ended while it was removed")
        ModelFile.cleanUp(app)
        assertFalse(installed.exists())
    }

    @Test fun `removing does not take a file that was installed since`() {
        install()
        prefs.ggufModelPath = ""
        install()
        ModelFile.deleteUnused(app)
        assertTrue(installed.exists())
        prefs.ggufModelPath = ""
        ModelFile.deleteUnused(app)
        assertFalse(installed.exists())
    }

    @Test fun `a picked file is imported`() {
        val uri = Uri.parse("content://docs/model")
        shadowOf(app.contentResolver).registerInputStream(uri, TINY_MODEL.inputStream())
        FileWork.importModel(app, uri, Executor { it.run() })
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("", FileWork.importStatus)
        assertFalse(FileWork.importing)
        assertEquals(listOf(installed.name), files())
        model.onKeyboardShown()
        assertTrue(isLoaded())
    }

    // ---- In memory ----

    @Test fun `it is loaded when the keyboard is shown and stays until it is freed`() {
        install()
        assertFalse(isLoaded())
        model.onKeyboardShown()
        assertTrue(isLoaded())
        // Loading it again would not find it.
        installed.delete()
        model.onKeyboardHidden()
        model.onKeyboardShown()
        model.onKeyboardShown()
        assertTrue(isLoaded())
        model.free()
        assertFalse(isLoaded())
    }

    @Test fun `it follows what the settings do to the file`() {
        model.onKeyboardShown()
        assertFalse(isLoaded())
        install()
        model.onKeyboardShown()
        assertTrue(isLoaded())
        prefs.ggufModelPath = ""
        ModelFile.deleteUnused(app)
        model.onKeyboardShown()
        assertFalse(isLoaded())
        install()
        model.onKeyboardShown()
        assertTrue(isLoaded())
        // Not written over: the engine has it mapped.
        installed.delete()
        installed.writeText("damaged")
        prefs.ggufModelPath = installed.path
        assertFalse(prefs.modelBroken)
        model.onKeyboardShown()
        assertFalse(isLoaded())
        assertTrue(prefs.modelBroken)
        install()
        assertFalse(prefs.modelBroken)
        model.onKeyboardShown()
        assertTrue(isLoaded())
        assertFalse(prefs.modelBroken)
    }

    @Test fun `without room for a second file the first one is used as it is`() {
        TINY_MODEL.copyTo(installed)
        assertTrue(engine.loadGgufFile(installed.path, mayPack = false) > 0)
        assertTrue(installed.readBytes().contentEquals(TINY_MODEL.readBytes()))
        assertTrue(engine.loadGgufFile(installed.path, mayPack = true) > 0)
        assertFalse(installed.readBytes().contentEquals(TINY_MODEL.readBytes()))
    }

    @Test fun `whatever happens while it loads, the last word counts`() {
        val random = Random(7)
        repeat(60) { round ->
            var shown = round > 0
            repeat(1 + random.nextInt(6)) {
                when (random.nextInt(4)) {
                    0 -> { model.free(); shown = false }
                    1 -> install()
                    2 -> { prefs.ggufModelPath = ""; if (random.nextBoolean()) ModelFile.deleteUnused(app) }
                    else -> { model.onKeyboardShown(); shown = true }
                }
                if (random.nextBoolean()) Thread.sleep(random.nextLong(3))
            }
            if (!shown) assertFalse("round $round", isLoaded())
            model.onKeyboardShown()
            assertEquals("round $round", prefs.ggufModelPath.isNotEmpty(), isLoaded())
        }
    }

    @Test fun `nobody waits for a load, and closing ends everything`() {
        install()
        val hold = CountDownLatch(1)
        modelThread(model).execute { hold.await() }
        val start = System.nanoTime()
        model.onKeyboardShown()
        model.nextWord { throw AssertionError("too late for $it") }
        model.onKeyboardHidden()
        model.free()
        model.onKeyboardShown()
        model.close()
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 500)
        assertTrue(engine.isOpen)
        hold.countDown()
        assertTrue(modelThread(model).awaitTermination(10, TimeUnit.SECONDS))
        assertFalse(engine.isOpen)
        // The system can still call after that.
        model.onKeyboardShown()
        model.free()
        model.nextWord { throw AssertionError(it) }
        shadowOf(Looper.getMainLooper()).idle()
    }

    // ---- Speed ----

    @Test fun `another file has another speed`() {
        install()
        prefs.modelCallMs = 6.4f
        install()
        assertEquals(0f, prefs.modelCallMs, 0f)
        prefs.modelCallMs = 6.4f
        prefs.ggufModelPath = ""
        assertEquals(0f, prefs.modelCallMs, 0f)
        // Nor does the time of the old one count for a file the keyboard has not loaded yet.
        model.onKeyboardHidden()
        settle()
        assertEquals(0f, prefs.modelCallMs, 0f)
    }
}
