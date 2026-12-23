package dev.fluxkey.ime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class BrainStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var store: BrainStore
    private val current get() = File(dir, "brain.flb")
    private val previous get() = File(dir, "brain.flb.bak")
    private val pending get() = File(dir, "brain.flb.tmp")
    private val corrupt get() = File(dir, "brain.flb.corrupt")

    /** A brain is a comma-separated word list between `<` and `>`; anything else is damaged. */
    private class FakeEngine : BrainCodec {
        var words = listOf<String>()
        var broken = false
        override var isOpen = true

        override fun loadBrain(data: ByteArray): Boolean {
            if (!isOpen || broken || !isComplete(data)) return false
            words = String(data).removeSurrounding("<", ">").split(',').filter { it.isNotEmpty() }
            return true
        }

        override fun saveBrain() = if (isOpen) brain(*words.toTypedArray()) else ByteArray(0)

        fun learn(w: String) { words = words + w }
    }

    private companion object {
        fun brain(vararg words: String) = "<${words.joinToString(",")}>".toByteArray()
        fun isComplete(b: ByteArray) = String(b).let { it.startsWith("<") && it.endsWith(">") }
    }

    @Before fun setUp() {
        dir = tmp.root
        store = newStore()
    }

    /** What a new process sees. */
    private fun newStore() = BrainStore(dir, ::isComplete)

    private fun words(f: File) = String(f.readBytes())

    @Test fun `first start has no file and may save`() {
        val e = FakeEngine()
        val s = store.openSession(e)
        assertEquals(BrainLoad.NO_FILE, s.load())
        e.learn("flux")
        assertTrue(s.save())
        assertEquals("<flux>", words(current))
        assertFalse(previous.exists())
        assertFalse(pending.exists())
    }

    @Test fun `an engine that never loaded cannot save`() {
        current.writeBytes(brain("precious"))
        assertFalse(store.openSession(FakeEngine()).save())
        assertEquals("<precious>", words(current))
    }

    @Test fun `saving keeps the previous version`() {
        val e = FakeEngine()
        val s = store.openSession(e)
        s.load()
        e.learn("one"); s.save()
        e.learn("two"); s.save()
        assertEquals("<one,two>", words(current))
        assertEquals("<one>", words(previous))
        // Saving unchanged data must not push the older version out.
        s.save()
        assertEquals("<one>", words(previous))
    }

    @Test fun `damaged file is set aside and the previous version loads`() {
        current.writeBytes("<one,tw".toByteArray())
        previous.writeBytes(brain("one"))
        val e = FakeEngine()
        val s = store.openSession(e)
        assertEquals(BrainLoad.RECOVERED, s.load())
        assertEquals(listOf("one"), e.words)
        assertEquals("<one,tw", words(corrupt))
        assertTrue(store.hasDamagedFiles())

        e.learn("three")
        assertTrue(s.save())
        assertEquals("<one,three>", words(current))
        assertEquals("<one>", words(previous))
        assertEquals("<one,tw", words(corrupt))
    }

    @Test fun `without a good version all damaged files are kept`() {
        current.writeBytes("bad1".toByteArray())
        previous.writeBytes("bad2".toByteArray())
        val e = FakeEngine()
        val s = store.openSession(e)
        assertEquals(BrainLoad.DAMAGED, s.load())
        assertTrue(s.save())
        assertEquals("bad1", words(corrupt))
        assertEquals("bad2", words(File(dir, "brain.flb.corrupt.1")))
    }

    @Test fun `it is told when an engine starts empty although there were files`() {
        var lost = 0
        fun load() = BrainStore(dir, ::isComplete, onLost = { lost++ }).openSession(FakeEngine()).load()
        load()
        assertEquals("nothing was ever saved", 0, lost)
        current.writeBytes("bad".toByteArray())
        previous.writeBytes(brain("one"))
        load()
        assertEquals("the previous version was good", 0, lost)
        previous.writeBytes("bad".toByteArray())
        load()
        assertEquals(1, lost)
        current.writeBytes("FLB6 one,two".toByteArray())
        load()
        assertEquals("another version cannot read them either", 2, lost)
    }

    @Test fun `files from before an update are not damaged`() {
        current.writeBytes("FLB6 one,two".toByteArray())
        previous.writeBytes("FLB6 one".toByteArray())
        val e = FakeEngine()
        val s = store.openSession(e)
        assertEquals(BrainLoad.NO_FILE, s.load())
        assertFalse(store.hasDamagedFiles())
        e.learn("new")
        assertTrue(s.save())
        assertEquals("<new>", words(current))
        // Still there, should anyone want them.
        assertEquals("FLB6 one,two", words(corrupt))
        assertEquals(BrainImport.OTHER_VERSION, store.importFrom("FLB6 one,two".byteInputStream()))
        assertEquals("<new>", words(current))

        // A damaged file of a format that can be read is.
        for (bad in listOf("FLB7 cut o", "FLB8 cut o", "FLB", "")) {
            current.writeBytes(bad.toByteArray())
            assertEquals(BrainLoad.DAMAGED, store.openSession(FakeEngine()).load())
            assertTrue(store.hasDamagedFiles())
            assertEquals(BrainImport.NOT_A_BRAIN, store.importFrom(bad.byteInputStream()))
            File(dir, "brain.flb.corrupt.2").delete()
        }
    }

    @Test fun `a file that cannot be set aside blocks saving`() {
        current.writeBytes("bad".toByteArray())
        // Renaming a file onto a non-empty directory fails.
        for (n in listOf("", ".1", ".2", ".3")) File(dir, "brain.flb.corrupt$n/x").mkdirs()
        val e = FakeEngine()
        val s = store.openSession(e)
        assertEquals(BrainLoad.FAILED, s.load())
        assertFalse(s.save())
        assertEquals("bad", words(current))
    }

    @Test fun `an unreadable file blocks saving`() {
        current.mkdir()
        val s = store.openSession(FakeEngine())
        assertEquals(BrainLoad.FAILED, s.load())
        assertFalse(s.save())
        assertTrue(current.exists())
    }

    @Test fun `closed or broken engine does not condemn a good file`() {
        current.writeBytes(brain("precious"))
        for (e in listOf(FakeEngine().apply { isOpen = false }, FakeEngine().apply { broken = true })) {
            val s = store.openSession(e)
            assertEquals(BrainLoad.FAILED, s.load())
            assertFalse(s.save())
            assertEquals("<precious>", words(current))
            assertFalse(corrupt.exists())
        }
        // Closing after a successful load must not write an empty file either.
        val e = FakeEngine()
        val s = store.openSession(e)
        s.load()
        e.isOpen = false
        assertFalse(s.save())
        assertEquals("<precious>", words(current))
    }

    @Test fun `crash while writing the temporary file`() {
        current.writeBytes(brain("one"))
        pending.writeBytes("<one,tw".toByteArray())
        val e = FakeEngine()
        assertEquals(BrainLoad.LOADED, store.openSession(e).load())
        assertEquals(listOf("one"), e.words)
    }

    @Test fun `crash between the two renames`() {
        previous.writeBytes(brain("one"))
        pending.writeBytes(brain("one", "two"))
        val e = FakeEngine()
        assertEquals(BrainLoad.LOADED, store.openSession(e).load())
        assertEquals(listOf("one", "two"), e.words)
        assertEquals("<one,two>", words(current))
        assertEquals("<one>", words(previous))
        assertFalse(pending.exists())
    }

    @Test fun `crash before the very first rename`() {
        pending.writeBytes("<on".toByteArray())
        assertEquals(BrainLoad.NO_FILE, store.openSession(FakeEngine()).load())
        assertFalse(pending.exists())
    }

    @Test fun `failed write leaves both versions alone`() {
        current.writeBytes(brain("two"))
        previous.writeBytes(brain("one"))
        val e = FakeEngine()
        val s = store.openSession(e)
        s.load()
        e.learn("three")
        File(pending, "x").mkdirs()
        assertFalse(s.save())
        assertEquals("<two>", words(current))
        assertEquals("<one>", words(previous))
        // Works again once the cause is gone.
        pending.deleteRecursively()
        assertTrue(s.save())
        assertEquals("<two,three>", words(current))
    }

    @Test fun `a file that would not load again is not kept`() {
        current.writeBytes(brain("one"))
        val bad = object : BrainCodec {
            override val isOpen = true
            override fun loadBrain(data: ByteArray) = true
            override fun saveBrain() = "<tru".toByteArray()
        }
        val s = store.openSession(bad)
        s.load()
        assertFalse(s.save())
        assertEquals("<one>", words(current))
        assertFalse(previous.exists())
    }

    @Test fun `bad backup is rejected and changes nothing`() {
        current.writeBytes(brain("mine"))
        previous.writeBytes(brain("older"))
        assertEquals(BrainImport.NOT_A_BRAIN, store.importFrom("<cut off".byteInputStream()))
        assertEquals(BrainImport.NOT_A_BRAIN, store.importFrom(ByteArray(0).inputStream()))
        val huge = ByteArray(BrainStore.MAX_BYTES + 1).inputStream()
        assertEquals(BrainImport.TOO_LARGE, store.importFrom(huge))
        assertEquals("<mine>", words(current))
        assertEquals("<older>", words(previous))
        assertEquals(setOf("brain.flb", "brain.flb.bak"), dir.list()!!.toSet())
    }

    @Test fun `import replaces the brain, keeps the old one and reloads the keyboard`() {
        val ime = FakeEngine()
        val live = store.openSession(ime)
        store.attachLive(live) { live.load() }
        live.load()
        ime.learn("old")
        assertEquals(BrainImport.IMPORTED, store.importFrom(brain("new").inputStream()))
        assertEquals(listOf("new"), ime.words)
        assertEquals("<new>", words(current))
        assertEquals("<old>", words(previous))
        assertTrue(live.save())
        assertEquals("<new>", words(current))
    }

    @Test fun `import and export pass the brain on`() {
        val calls = ArrayList<String>()
        val store = BrainStore(
            dir, ::isComplete,
            onImported = { calls += "imported ${String(it)}, on disk ${words(current)}" },
            forExport = { b -> b?.let { it + '!'.code.toByte() } ?: "none".toByteArray() },
        )
        assertEquals("none", String(store.export()!!))
        store.attachLive(store.openSession(FakeEngine())) { calls += "keyboard reloads" }
        store.importFrom("<cut off".byteInputStream())
        assertEquals(emptyList<String>(), calls)
        store.importFrom(brain("new").inputStream())
        assertEquals(listOf("imported <new>, on disk <new>", "keyboard reloads"), calls)
        assertEquals("<new>!", String(store.export()!!))
        current.writeBytes("bad".toByteArray())
        assertNull(store.export())
    }

    @Test fun `import over a damaged file sets it aside and keeps the good previous version`() {
        current.writeBytes("bad".toByteArray())
        previous.writeBytes(brain("older"))
        assertEquals(BrainImport.IMPORTED, store.importFrom(brain("new").inputStream()))
        assertEquals("<new>", words(current))
        assertEquals("<older>", words(previous))
        assertEquals("bad", words(File(dir, "brain.flb.replaced")))
    }

    @Test fun `queued save of the keyboard cannot undo an edit`() {
        current.writeBytes(brain("keep", "forget"))
        val ime = FakeEngine()
        val live = store.openSession(ime).apply { load() }
        val inspector = FakeEngine()
        val s = store.openSession(inspector).apply { load() }
        assertTrue(s.update { inspector.words = inspector.words - "forget" })
        assertTrue(live.needsLoad)
        assertFalse(live.save())
        assertEquals("<keep>", words(current))
        live.load()
        ime.learn("more")
        assertTrue(live.save())
        assertEquals("<keep,more>", words(current))
    }

    @Test fun `an edit does not lose what the keyboard saved or learned meanwhile`() {
        current.writeBytes(brain("a", "b"))
        val ime = FakeEngine()
        val live = store.openSession(ime).apply { load() }
        store.attachLive(live) { live.load() }
        val inspector = FakeEngine()
        val s = store.openSession(inspector).apply { load() }

        ime.learn("saved"); assertTrue(live.save())
        ime.learn("unsaved")
        var sawReload = false
        assertTrue(s.update { reloaded ->
            sawReload = reloaded
            inspector.words = inspector.words - "a"
        })
        assertTrue(sawReload)
        assertEquals("<b,saved,unsaved>", words(current))
        assertEquals(listOf("b", "saved", "unsaved"), ime.words)
    }

    @Test fun `export prefers the newest complete version`() {
        assertNull(store.export())
        previous.writeBytes(brain("older"))
        current.writeBytes("bad".toByteArray())
        assertArrayEquals(brain("older"), store.export())
        assertEquals("bad", words(current))

        current.writeBytes(brain("now"))
        val ime = FakeEngine()
        val live = store.openSession(ime).apply { load() }
        store.attachLive(live) {}
        ime.learn("fresh")
        assertArrayEquals(brain("now", "fresh"), store.export())
        store.detachLive(live)
    }

    @Test fun `concurrent writers never lose an update`() {
        val ime = FakeEngine()
        val live = store.openSession(ime).apply { load() }
        store.attachLive(live) {}
        val threads = (0 until 4).map { t ->
            Thread {
                repeat(25) { i ->
                    val e = FakeEngine()
                    assertTrue(store.openSession(e).update { e.learn("w$t-$i") })
                }
            }
        }
        val saver = Thread { repeat(200) { live.save() } }
        (threads + saver).onEach { it.start() }.forEach { it.join() }
        assertEquals(100, words(current).split(',').size)
    }

    @Test fun `a new process continues from the saved files`() {
        val e = FakeEngine()
        store.openSession(e).apply { load(); e.learn("flux"); save() }
        val e2 = FakeEngine()
        assertEquals(BrainLoad.LOADED, newStore().openSession(e2).load())
        assertEquals(listOf("flux"), e2.words)
    }
}
