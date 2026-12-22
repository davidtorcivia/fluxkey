package dev.fluxkey.ime

import android.content.Context
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

/** Needs the host build of `libfluxkey`, see [FluxKeyImeServiceTest]. */
@RunWith(RobolectricTestRunner::class)
class BackupSnippetsTest {
    private val app = RuntimeEnvironment.getApplication()
    private val prefs get() = FluxPrefs(app)
    private val store get() = BrainStore.get(app)

    @Before fun setUp() {
        try {
            NativeEngine().close()
        } catch (e: LinkageError) {
            assumeNoException("libfluxkey is not built for this machine", e)
        }
        forgetStore()
    }

    private fun forgetStore() =
        BrainStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)

    private fun reinstall() {
        app.filesDir.listFiles()!!.forEach { it.deleteRecursively() }
        app.getSharedPreferences("fluxkey_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        forgetStore()
        assertEquals(emptyMap<String, String>(), prefs.getSnippets())
    }

    private fun backup(vararg snippets: Pair<String, String>, word: String = "zorbl") = NativeEngine().use { e ->
        e.learnWord(word)
        for ((t, x) in snippets) e.setSnippet(t, x)
        e.saveBrain()
    }

    private fun inspect(brain: ByteArray) = NativeEngine().use { e ->
        assertTrue(e.loadBrain(brain))
        e.brainInspector().learned.map { it.word } to e.snippets()
    }

    @Test fun `export, reinstall, import loses nothing`() {
        val mine = mapOf(
            "@@" to "me@example.com",
            "addr" to "1 \"Main\" St\nTown\tUK \\ \uD83D\uDE97",
            "\"q\\" to "odd trigger",
        )
        store.importFrom(backup().inputStream())
        for ((t, x) in mine) prefs.putSnippet(t, x)
        // The keyboard was not opened since, so its brain does not know them yet.
        assertEquals(emptyMap<String, String>(), inspect(File(app.filesDir, "brain.flb").readBytes()).second)
        val exported = store.export()!!

        reinstall()
        assertEquals(BrainImport.IMPORTED, store.importFrom(exported.inputStream()))
        assertEquals(mine, prefs.getSnippets())
        assertEquals(listOf("zorbl") to mine, inspect(store.export()!!))
    }

    @Test fun `snippets of the settings win over the backup`() {
        prefs.putSnippet("OMW", "mine")
        prefs.putSnippet("same", "equal")
        store.importFrom(backup("omw" to "theirs", "same" to "equal", "brb" to "be right back").inputStream())
        assertEquals(mapOf("OMW" to "mine", "same" to "equal", "brb" to "be right back"), prefs.getSnippets())
    }

    @Test fun `a rejected backup adds no snippets`() {
        val bytes = backup("brb" to "be right back")
        assertEquals(BrainImport.NOT_A_BRAIN, store.importFrom(bytes.copyOf(bytes.size - 9).inputStream()))
        assertEquals(emptyMap<String, String>(), prefs.getSnippets())
    }

    @Test fun `export leaves out snippets that were removed`() {
        store.importFrom(backup("brb" to "be right back", "omw" to "on my way").inputStream())
        prefs.putSnippet("brb", "")
        assertEquals(listOf("zorbl") to mapOf("omw" to "on my way"), inspect(store.export()!!))
    }

    @Test fun `export without a change is the file itself`() {
        val bytes = backup("brb" to "be right back")
        store.importFrom(bytes.inputStream())
        assertArrayEquals(bytes, store.export())
    }

    @Test fun `snippets can be exported before anything was typed`() {
        assertNull(store.export())
        prefs.putSnippet("brb", "be right back")
        assertEquals(mapOf("brb" to "be right back"), inspect(store.export()!!).second)
    }
}
