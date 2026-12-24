package dev.fluxkey.ime

import android.content.Context
import dev.fluxkey.ime.keys.FindLine
import dev.fluxkey.ime.keys.HoldLetter
import dev.fluxkey.ime.keys.LineEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Needs the host build of `libfluxkey`, see [FluxKeyImeServiceTest]. */
@RunWith(RobolectricTestRunner::class)
class BackupTest {
    private val app = RuntimeEnvironment.getApplication()
    private val prefs = FluxPrefs(app)
    private val store get() = BrainStore.get(app)
    private val stored get() = app.getSharedPreferences("fluxkey_prefs", Context.MODE_PRIVATE)

    @Before fun setUp() {
        needEngine()
        forgetStore()
    }

    private fun forgetStore() =
        BrainStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)

    private fun learn(word: String) = NativeEngine().use { e -> assertTrue(store.openSession(e).update { e.learnWord(word) }) }

    private fun wordsHere() = NativeEngine().use { e ->
        store.openSession(e).load()
        e.brainInspector().learned.map { it.word }.toSet()
    }

    private fun wipe() {
        app.filesDir.listFiles()!!.forEach { it.deleteRecursively() }
        stored.edit().clear().commit()
        forgetStore()
    }

    private fun entries(zip: ByteArray): Map<String, ByteArray> = ZipInputStream(zip.inputStream()).use { z ->
        generateSequence { z.nextEntry }.associate { it.name to z.readBytes() }
    }

    private fun zip(vararg entries: Pair<String, ByteArray>) = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { z -> for ((name, bytes) in entries) { z.putNextEntry(ZipEntry(name)); z.write(bytes); z.closeEntry() } }
    }.toByteArray()

    private fun restore(bytes: ByteArray) = Backup.restore(app, bytes.inputStream())

    @Test fun `a new phone gets words, shortcuts and settings back`() {
        learn("zorbl")
        prefs.putSnippet("omw", "on my way")
        prefs.themeId = 5
        prefs.keyboardHeightDp = 250
        prefs.bottomLiftDp = 40
        prefs.hapticsEnabled = false
        prefs.holdLetter = HoldLetter.SIGN
        prefs.setSymKey(403, 251)
        prefs.keySwipePercent = 70
        prefs.recordRecentEmoji("\uD83E\uDD80")
        prefs.putSnippet("adr", "Private Lane")
        val line = FindLine(app, prefs)
        repeat(2) { line.on(LineEvent.Type("arrow")); line.on(LineEvent.Next); line.on(LineEvent.Take) }
        line.on(LineEvent.Type("adr")); line.on(LineEvent.Take)
        prefs.putSnippet("adr", "")
        prefs.ggufModelPath = "/data/model"
        prefs.rememberField("com.example.app #1 1", true)
        putVoice(app)
        CrashGuard.onSpeechBusy(app)
        val before = stored.all.filterKeys { it !in listOf("gguf_path", "gguf_import_gen", "prose_fields") }
        val saved = Backup.build(app)!!
        assertEquals("the fields the user typed in and the model stay here", emptyList<String>(),
            entries(saved).values.map { String(it, Charsets.ISO_8859_1) }.filter { "example" in it || "model" in it })
        val settings = String(entries(saved).getValue("settings.json"))
        assertTrue(settings, "arrow" in settings && "adr" in settings && "Private" !in settings)

        assertEquals(listOf("settings.json", "words.flb"), entries(saved).keys.sorted())

        wipe()
        prefs.swipeThresholdDp = 50
        prefs.modelCallMs = 6f
        assertEquals(BrainImport.IMPORTED, restore(saved))
        assertEquals(setOf("zorbl"), wordsHere())
        assertEquals(before, stored.all - "model_call_ms")
        assertEquals("what the line was taught", "←", line.on(LineEvent.Type("arrow")).let { line.state!!.results.first().insert })
        assertEquals("a setting that was never changed is at its default again", 30, prefs.swipeThresholdDp)
        assertEquals(6f, prefs.modelCallMs)
    }

    /** Fails for a new setting until it is decided whether it goes into the backup. */
    @Test fun `every setting is in the backup or belongs to this phone`() {
        for (m in FluxPrefs::class.java.methods.filter { it.name.startsWith("set") && it.parameterCount == 1 }) {
            when (m.parameterTypes[0]) {
                Int::class.java -> m.invoke(prefs, 1)
                Long::class.java -> m.invoke(prefs, 1L)
                Float::class.java -> m.invoke(prefs, 1f)
                Boolean::class.java -> m.invoke(prefs, true)
                String::class.java -> m.invoke(prefs, "x")
                HoldLetter::class.java -> m.invoke(prefs, HoldLetter.SIGN)
                else -> throw AssertionError("cannot try ${m.name}")
            }
        }
        prefs.setSymKey(403, 251)
        val device = setOf("gguf_path", "gguf_import_gen", "model_call_ms", "model_broken", "real_keys_used", "key_surface_seen")
        val exported = prefs.exportSettings().keys().asSequence().toSet()
        assertEquals("add these to BACKED_UP in FluxPrefs, or to the list here", emptySet<String>(), stored.all.keys - exported - device)
        assertEquals(emptySet<String>(), exported intersect device)
    }

    @Test fun `settings of the wrong type are left out`() {
        prefs.themeId = 5
        prefs.keyboardHeightDp = 250
        val odd = """{"theme_id":"red","height_dp":9999,"haptics":0,"recent_emojis":7,"gguf_path":"/etc","new_thing":[1]}"""
        assertEquals(BrainImport.IMPORTED, restore(zip("settings.json" to odd.toByteArray())))
        assertEquals(5, prefs.themeId)
        assertEquals(280, prefs.keyboardHeightDp)
        assertTrue(prefs.hapticsEnabled)
        assertEquals(EmojiCatalog.DEFAULT_RECENTS, prefs.getRecentEmojis())
        assertEquals("", prefs.ggufModelPath)
        assertFalse(stored.contains("new_thing"))
    }

    @Test fun `a file that is not whole changes nothing`() {
        learn("theirs")
        prefs.themeId = 5
        val whole = Backup.build(app)!!
        val brain = entries(whole).getValue("words.flb")
        wipe()
        learn("mine")
        prefs.themeId = 1
        val settings = """{"theme_id":3}""".toByteArray()
        // Up to the end of the settings. What follows is only the table of contents, which nothing needs.
        val cuts = (0 until 40).map { whole.size * it / 40 }.filter { runCatching { "settings.json" !in entries(whole.copyOf(it)) }.getOrDefault(true) }
        assertTrue(cuts.size > 5)
        for (n in cuts) assertEquals("cut at $n", BrainImport.NOT_A_BRAIN, restore(whole.copyOf(n)))
        for (bad in listOf(
            whole.clone().also { it[80] = (it[80] + 1).toByte() },
            zip("words.flb" to brain),
            zip("words.flb" to brain.copyOf(brain.size - 3), "settings.json" to settings),
            zip("words.flb" to brain, "settings.json" to "{\"theme_id\":".toByteArray()),
            zip("photo.jpg" to ByteArray(100)),
        )) assertEquals(BrainImport.NOT_A_BRAIN, restore(bad))
        val old = brain.clone().also { "FLB6".toByteArray().copyInto(it) }
        assertEquals(BrainImport.OTHER_VERSION, restore(zip("words.flb" to old, "settings.json" to settings)))
        assertEquals(setOf("mine"), wordsHere())
        assertEquals(1, prefs.themeId)
    }

    @Test fun `an export from before the settings were in it still works`() {
        learn("old")
        prefs.themeId = 5
        val old = store.export()!!
        wipe()
        prefs.themeId = 1
        assertEquals(BrainImport.IMPORTED, restore(old))
        assertEquals(setOf("old"), wordsHere())
        assertEquals("it says nothing about the settings", 1, prefs.themeId)
    }

    @Test fun `without any words only the settings are replaced`() {
        prefs.themeId = 5
        val bytes = Backup.build(app)!!
        learn("mine")
        prefs.themeId = 1
        assertEquals(BrainImport.IMPORTED, restore(bytes))
        assertEquals(setOf("mine"), wordsHere())
        assertEquals(5, prefs.themeId)
    }
}
