package dev.fluxkey.ime

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Switch
import android.widget.TextView
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowToast
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ExecutorService

/** Needs the host build of `libfluxkey`, see [FluxKeyImeServiceTest]. */
@RunWith(RobolectricTestRunner::class)
class ActivitiesTest {
    private val app = RuntimeEnvironment.getApplication()
    private val brainFile get() = File(app.filesDir, "brain.flb")
    private val uri = Uri.parse("content://docs/brain")

    @Before fun setUp() {
        try {
            NativeEngine().close()
        } catch (e: LinkageError) {
            assumeNoException("libfluxkey is not built for this machine", e)
        }
        BrainStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
    }

    private fun brainWith(vararg words: String) =
        NativeEngine().use { e -> words.forEach { e.learnWord(it) }; e.saveBrain() }

    private fun learned() = NativeEngine().use { e ->
        assertTrue(e.loadBrain(brainFile.readBytes()))
        e.brainInspector().learned.map { it.word }.toSet()
    }

    private fun Activity.views(): List<View> {
        fun walk(v: View): List<View> =
            listOf(v) + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { walk(g.getChildAt(it)) } }.orEmpty())
        return walk(window.decorView)
    }

    private fun Activity.text() = views().filterIsInstance<TextView>().joinToString("\n") { it.text }

    private fun Activity.click(label: String) =
        views().filterIsInstance<TextView>().first { it.text.toString() == label }.performClick()

    /** Hands the picked document to Settings and returns the message it shows. */
    private fun SettingsActivity.pick(request: Int): String {
        SettingsActivity::class.java
            .getDeclaredMethod("onActivityResult", Int::class.java, Int::class.java, Intent::class.java)
            .apply { isAccessible = true }
            .invoke(this, request, Activity.RESULT_OK, Intent().setData(uri))
        val f = SettingsActivity::class.java.getDeclaredField("bgExecutor").apply { isAccessible = true }
        (f.get(this) as ExecutorService).submit {}.get()
        shadowOf(Looper.getMainLooper()).idle()
        return ShadowToast.getTextOfLatestToast()
    }

    @Test fun `settings show the model's origin and the correction switch`() {
        val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        assertTrue("unofficial fine-tune of FUTO" in a.text())
        assertTrue("non-commercial" in a.text())
        a.click("View License")
        assertEquals(PinnedModel.FUTO_LICENSE_PAGE, shadowOf(a).nextStartedActivity.dataString)

        val title = a.views().filterIsInstance<TextView>().first { it.text == "Autocorrect even where apps ask not to" }
        val row = title.parent.parent as ViewGroup
        val switch = (0 until row.childCount).map { row.getChildAt(it) }.filterIsInstance<Switch>().single()
        assertFalse(switch.isChecked)
        switch.performClick()
        assertTrue(FluxPrefs(app).correctEverywhere)
    }

    @Test fun `settings reject a damaged backup and import a good one`() {
        brainFile.writeBytes(brainWith("mine"))
        val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        val good = brainWith("theirs")

        shadowOf(app.contentResolver).registerInputStream(uri, good.copyOf(good.size / 2).inputStream())
        assertTrue(a.pick(102).startsWith("Not imported"))
        assertEquals(setOf("mine"), learned())

        shadowOf(app.contentResolver).registerInputStream(uri, good.inputStream())
        assertEquals("Imported FluxKey Brain!", a.pick(102))
        assertEquals(setOf("theirs"), learned())

        val out = ByteArrayOutputStream()
        shadowOf(app.contentResolver).registerOutputStream(uri, out)
        assertEquals("Exported FluxKey Brain!", a.pick(101))
        assertArrayEquals(good, out.toByteArray())
    }

    @Test fun `settings reject a model that does not load`() {
        val model = File(app.filesDir, "semantic_lm.gguf").apply { writeText("working model") }
        val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        shadowOf(app.contentResolver).registerInputStream(uri, ("GGUF" + "x".repeat(2_000_000)).byteInputStream())
        assertTrue(a.pick(103).startsWith("Not imported"))
        assertEquals("working model", model.readText())
    }

    @Test fun `inspector edits keep what the keyboard saved meanwhile`() {
        brainFile.writeBytes(brainWith("wrongword"))
        val a = Robolectric.buildActivity(BrainInspectorActivity::class.java).setup().get()
        NativeEngine().use { e ->
            BrainStore.get(app).openSession(e).update { e.learnWord("newword") }
        }
        a.click("Forget")
        assertEquals(setOf("newword"), learned())
        assertTrue("newword" in a.text())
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
        a.click("Save & Exit")
        assertEquals(setOf("before", "meanwhile"), learned())
        c.pause().stop().destroy()
    }
}
