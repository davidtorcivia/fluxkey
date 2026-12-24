package dev.fluxkey.ime

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.widget.Switch
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.io.FileNotFoundException
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The app behind the picked file. Each file is one in [dir]. */
internal class FakeFiles : ContentProvider() {
    val dir = File(RuntimeEnvironment.getApplication().cacheDir, "docs").apply { deleteRecursively(); mkdirs() }
    var writes = 0
    var refuses: Exception? = null
    /** Takes what is written and keeps only this much of it. */
    var keeps = Int.MAX_VALUE
    var hangs: CountDownLatch? = null
    @Volatile var isHanging = false
    var onWrite = {}

    fun file(uri: Uri) = File(dir, uri.lastPathSegment!!)

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        hangs?.let {
            isHanging = true
            it.await(20, TimeUnit.SECONDS)
        }
        refuses?.let { throw it }
        val f = file(uri)
        if (!f.exists()) throw FileNotFoundException(uri.toString())
        if ('w' !in mode) return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        writes++
        onWrite()
        assertEquals("wt", mode)
        val target = if (keeps == Int.MAX_VALUE) f else {
            f.writeBytes(ByteArray(keeps))
            File(dir, "lost").apply { createNewFile() }
        }
        return ParcelFileDescriptor.open(target, ParcelFileDescriptor.parseMode(mode))
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? {
        refuses?.let { if (it is SecurityException) throw it }
        return if (file(uri).exists()) MatrixCursor(arrayOf("document_id")).apply { addRow(arrayOf(uri.lastPathSegment)) } else null
    }

    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
}

/** Needs the host build of `libfluxkey`, see [FluxKeyImeServiceTest]. */
@RunWith(RobolectricTestRunner::class)
class AutoBackupTest {
    private val app = RuntimeEnvironment.getApplication()
    private val prefs = FluxPrefs(app)
    private val store get() = BrainStore.get(app)
    private val uri = Uri.parse("content://test.files/fluxkey-backup.zip")
    private lateinit var files: FakeFiles
    private val file get() = files.file(uri)
    private val status get() = AutoBackup.status(app)
    private val state get() = app.getSharedPreferences("fluxkey_backup", Context.MODE_PRIVATE)

    @Before fun setUp() {
        needEngine()
        AutoBackup.looks = longArrayOf(0L, 5L)
        AutoBackup.onTyping()
        forgetStore()
        files = Robolectric.buildContentProvider(FakeFiles::class.java).create("test.files").get()
        file.createNewFile()
    }

    private fun forgetStore() =
        BrainStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)

    private fun running() = AutoBackup::class.java.getDeclaredField("running").apply { isAccessible = true }.get(AutoBackup) != null

    private fun finish() {
        val until = System.currentTimeMillis() + 20_000
        while (running()) {
            assertTrue("the backup hangs", System.currentTimeMillis() < until)
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun turnOn() {
        assertTrue(AutoBackup.choose(app, uri))
        finish()
    }

    private fun learn(word: String) = NativeEngine().use { e -> assertTrue(store.openSession(e).update { e.learnWord(word) }) }

    private fun wordsHere() = NativeEngine().use { e ->
        store.openSession(e).load()
        e.brainInspector().learned.map { it.word }.toSet()
    }

    /** The keyboard was up and closes. */
    private fun type(word: String? = null) {
        AutoBackup.onTyping()
        word?.let(::learn)
        AutoBackup.onTypingEnded(app)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        finish()
    }

    /** As if everything so far was [hours] earlier. */
    private fun passes(hours: Long) {
        val edit = state.edit()
        for (key in listOf("saved_at", "tried_at")) if (state.contains(key)) edit.putLong(key, state.getLong(key, 0L) - hours * 3_600_000L)
        edit.commit()
    }

    private fun restore(bytes: ByteArray) = Backup.restore(app, bytes.inputStream())

    // ---- When it is written ----

    @Test fun `it is written at once, then once a day if something changed`() {
        learn("one")
        turnOn()
        assertArrayEquals(Backup.build(app), file.readBytes())
        assertTrue(app.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission && it.isReadPermission })
        assertEquals(1, files.writes)
        assertNull(status.problem)

        type("two")
        assertEquals("not twice on one day", 1, files.writes)
        passes(24)
        type("three")
        assertEquals(2, files.writes)
        assertArrayEquals(Backup.build(app), file.readBytes())
        passes(24)
        type()
        assertEquals("nothing new", 2, files.writes)
        assertTrue(System.currentTimeMillis() - status.savedAt < 60_000)
        passes(24)
        prefs.themeId = 5
        type()
        assertEquals("a setting is something new", 3, files.writes)
    }

    @Test fun `it waits until typing has ended for good`() {
        learn("one")
        turnOn()
        passes(24)
        learn("two")
        AutoBackup.onTypingEnded(app)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        AutoBackup.onTyping()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(60))
        finish()
        assertEquals("the keyboard came back", 1, files.writes)
        type()
        assertEquals(2, files.writes)
    }

    @Test fun `the keyboard writes it after closing`() {
        turnOn()
        passes(24)
        prefs.themeId = 5
        val c = Robolectric.buildService(FluxKeyImeService::class.java).create()
        c.get().onStartInputView(android.view.inputmethod.EditorInfo(), false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(60))
        assertEquals(1, files.writes)
        c.get().onFinishInputView(true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        finish()
        assertEquals(2, files.writes)
        c.destroy()
    }

    @Test fun `off means that nothing is written or remembered`() {
        turnOn()
        AutoBackup.turnOff(app)
        assertTrue(app.contentResolver.persistedUriPermissions.isEmpty())
        assertEquals(emptyMap<String, Any>(), state.all)
        type("one")
        assertEquals(1, files.writes)
        assertTrue("the file stays", file.length() > 0)
    }

    // ---- What can go wrong ----

    @Test fun `a file that is gone is noticed and can come back`() {
        learn("one")
        turnOn()
        val saved = status.savedAt
        file.delete()
        AutoBackup.check(app)
        finish()
        assertEquals(AutoBackup.Problem.GONE, status.problem)
        assertEquals("the last good one", saved, status.savedAt)
        file.createNewFile()
        type()
        assertEquals("not yet again", 1, files.writes)
        passes(2)
        type()
        assertNull(status.problem)
        assertArrayEquals(Backup.build(app), file.readBytes())
    }

    @Test fun `a cut off file is not called saved, and is repaired`() {
        learn("one")
        turnOn()
        passes(24)
        files.keeps = 20
        var meanwhile: String? = null
        files.onWrite = { meanwhile = state.getString("problem", null) }
        type("two")
        assertEquals("should the process end while it writes", "FAILED", meanwhile)
        assertEquals(AutoBackup.Problem.FAILED, status.problem)
        assertEquals(20L, file.length())
        files.keeps = Int.MAX_VALUE
        type()
        assertEquals("at most once an hour", 2, files.writes)
        passes(2)
        type()
        assertNull(status.problem)
        assertArrayEquals(Backup.build(app), file.readBytes())
    }

    @Test fun `no failure of the other app reaches the keyboard`() {
        turnOn()
        for ((e, problem) in listOf(
            SecurityException("no") to AutoBackup.Problem.GONE,
            FileNotFoundException("no") to AutoBackup.Problem.GONE,
            IllegalStateException("bug") to AutoBackup.Problem.FAILED,
        )) {
            passes(48)
            files.refuses = e
            type("w$problem".lowercase())
            assertEquals("$e", problem, status.problem)
        }
        files.refuses = null
        AutoBackup.check(app)
        finish()
        assertNull("looking at the page tries again", status.problem)
    }

    @Test fun `an app that hangs is waited for by one thread only`() {
        files.hangs = CountDownLatch(1)
        try {
            assertTrue(AutoBackup.choose(app, uri))
            assertTrue(status.saving)
            // Given up on before it gets there, it would never ask the app.
            val until = System.currentTimeMillis() + 15_000
            while (!files.isHanging) {
                assertTrue("the app is not asked", System.currentTimeMillis() < until)
                Thread.sleep(5)
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(61))
            ShadowSystemClock.advanceBy(Duration.ofSeconds(61))
            assertEquals(AutoBackup.Problem.FAILED, status.problem)
            AutoBackup.check(app)
            AutoBackup.onTypingEnded(app)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
            assertEquals(1, Thread.getAllStackTraces().keys.count { it.name == "FluxKeyBackup" })
            // Turned off meanwhile: the late outcome counts for nothing.
            AutoBackup.turnOff(app)
        } finally {
            files.hangs!!.countDown()
        }
        finish()
        assertFalse(status.on)
        assertEquals(emptyMap<String, Any>(), state.all)
    }

    @Test fun `lost words do not replace the ones in the file`() {
        learn("precious")
        turnOn()
        val good = file.readBytes()
        for (name in listOf("brain.flb", "brain.flb.bak")) File(app.filesDir, name).writeText("FLB7 damaged")
        forgetStore()
        passes(24)
        type("new")
        assertEquals(AutoBackup.Problem.PAUSED, status.problem)
        passes(24)
        type("newer")
        AutoBackup.check(app)
        finish()
        assertArrayEquals(good, file.readBytes())

        assertEquals(BrainImport.IMPORTED, restore(good))
        assertNull(status.problem)
        type("newest")
        assertEquals(2, files.writes)
        assertEquals(setOf("precious", "newest"), wordsHere())
    }

    // ---- The page ----

    private fun settings() = Robolectric.buildActivity(SettingsActivity::class.java).setup().get().apply {
        settle()
        tap("Backup")
    }

    private val label = "Keep a backup file up to date"

    @Test fun `the page turns it on, shows the date and turns it off`() {
        val a = settings()
        assertNull(a.find("Last saved"))
        a.tap(label)
        assertFalse("not on before there is a file", (a.find(label) as Switch).isChecked)
        val asked = shadowOf(a).nextStartedActivityForResult
        assertEquals("android.intent.action.CREATE_DOCUMENT", asked.intent.action)
        a.picked(asked.requestCode, uri)
        finish()
        assertTrue((a.find(label) as Switch).isChecked)
        assertNotNull(a.find("Last saved"))
        assertNotNull(a.shownText(), a.find("Today"))
        assertNull(a.find("Choose another file"))
        passes(24)
        a.refresh()
        assertNotNull(a.shownText(), a.find("Yesterday"))
        a.tap(label)
        assertFalse(status.on)
        assertNull(a.find("Last saved"))
    }

    @Test fun `the page says that the file is gone and takes another one`() {
        turnOn()
        file.delete()
        val a = settings()
        finish()
        assertNotNull(a.shownText(), a.find("The file is gone or cannot be opened."))
        val other = Uri.parse("content://test.files/other.zip")
        files.file(other).createNewFile()
        a.tap("Choose another file")
        a.picked(shadowOf(a).nextStartedActivityForResult.requestCode, other)
        finish()
        assertNull(a.find("Choose another file"))
        assertTrue(files.file(other).length() > 0)
        assertEquals(listOf(other), app.contentResolver.persistedUriPermissions.map { it.uri })
        files.file(other).delete()
        a.onBackPressed()
        a.tap("Backup")
        finish()
        a.onBackPressed()
        assertNotNull("the main screen tells it too", a.find("Not saved"))
    }

    @Test fun `an import shows its settings right away`() {
        prefs.themeId = 6
        val bytes = Backup.build(app)!!
        prefs.themeId = 0
        val a = settings()
        file.writeBytes(bytes)
        a.picked(102, uri)
        assertTrue(a.shownText(), "Backup imported" in a.shownText())
        assertEquals("Butter", a.palette.theme.name)
    }

    // VERIFY
    private fun note(a: SettingsActivity) = a.shownText().lines().filter { "damaged" in it || "imported" in it.lowercase() }
    @Test fun `v3 note`() {
        learn("precious"); turnOn()
        val good = file.readBytes()
        for (name in listOf("brain.flb", "brain.flb.bak")) File(app.filesDir, name).writeText("FLB7 damaged")
        forgetStore()
        type("new")
        val a = settings()
        println("V3 before ${status.problem} ${note(a)}")
        file.writeBytes(good)
        a.picked(102, uri)
        println("V3 after ${status.problem} ${note(a)} words=${wordsHere()} files=${app.filesDir.list()!!.toList()}")
        a.finish()
        println("V3 new activity ${note(settings())}")
    }

    @Test fun `v3b never loaded`() {
        learn("precious"); turnOn()
        val good = file.readBytes()
        File(app.filesDir, "brain.flb").writeText("FLB7 damaged")
        forgetStore()
        assertEquals(BrainImport.IMPORTED, restore(good))
        println("V3b ${note(settings())} files=${app.filesDir.list()!!.toList()}")
    }

    @Test fun `v5 import`() {
        EmojiCatalog.load(app.assets)
        prefs.setEmojiChoice("👍", "👍🏿")
        prefs.themeId = 2
        val good = Backup.build(app)!!
        prefs.setEmojiChoice("👍", "👍")
        val c = Robolectric.buildService(FluxKeyImeService::class.java).create()
        val v = c.get().onCreateInputView()
        c.get().onStartInputView(android.view.inputmethod.EditorInfo(), false)
        c.get().onFinishInputView(true)
        assertEquals(BrainImport.IMPORTED, restore(good))
        c.get().onStartInput(android.view.inputmethod.EditorInfo(), false)
        c.get().onStartInputView(android.view.inputmethod.EditorInfo(), false)
        val kv = FluxKeyImeService::class.java.getDeclaredField("keyboardView").apply { isAccessible = true }.get(c.get()) as KeyboardCanvasView
        kv.setMode(KeyboardMode.EMOJI)
        kv.emojiPanel.selectCategory(2)
        println("V5 pref=${prefs.getEmojiChoices()} theme=${prefs.themeId} preferred=${kv.emojiPanel.preferred("👍")}")
        c.destroy()
    }
}
