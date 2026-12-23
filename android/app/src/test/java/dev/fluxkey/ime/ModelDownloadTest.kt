package dev.fluxkey.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

class ModelDownloadTest {
    @get:Rule val folder = TemporaryFolder()

    private val data = ByteArray(200_000) { (it * 31).toByte() }
    private val model = PinnedModel(
        url = "https://example.com/m.gguf",
        sizeBytes = data.size.toLong(),
        sha256 = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) },
    )
    private lateinit var tmp: File
    private lateinit var dest: File

    @Before fun setUp() {
        tmp = File(folder.root, "m.tmp")
        dest = File(folder.root, "m.gguf").apply { writeText("working model") }
    }

    private fun assertRejected(type: Class<out Throwable>, input: InputStream, cancelled: () -> Boolean = { false }) {
        assertThrows(type) { installPinned(input, model, tmp, dest, cancelled) }
        assertEquals("working model", dest.readText())
        assertFalse(tmp.exists())
    }

    @Test fun `matching file is installed`() {
        var last = 0L
        installPinned(data.inputStream(), model, tmp, dest) { last = it }
        assertTrue(dest.readBytes().contentEquals(data))
        assertEquals(model.sizeBytes, last)
        assertFalse(tmp.exists())
    }

    @Test fun `one flipped bit is rejected`() {
        val bad = data.copyOf().also { it[123_456] = (it[123_456].toInt() xor 1).toByte() }
        assertRejected(ModelMismatch::class.java, bad.inputStream())
    }

    @Test fun `wrong size is rejected`() {
        assertRejected(ModelMismatch::class.java, (data + 0).inputStream())
        assertRejected(IOException::class.java, data.copyOf(data.size - 1).inputStream())
    }

    @Test fun `an endless stream stops at the pinned size`() {
        var served = 0L
        val endless = object : InputStream() {
            override fun read() = 0
            override fun read(b: ByteArray, off: Int, len: Int) = len.also { served += it }
        }
        assertRejected(ModelMismatch::class.java, endless)
        assertTrue(served < model.sizeBytes + 100_000)
    }

    @Test fun `cancelling and connection errors clean up`() {
        var calls = 0
        assertRejected(DownloadCancelled::class.java, data.inputStream()) { ++calls > 2 }
        val broken = object : InputStream() {
            var n = 0
            override fun read() = throw IOException("reset")
            override fun read(b: ByteArray, off: Int, len: Int) = if (n++ < 2) len else throw IOException("reset")
        }
        assertRejected(IOException::class.java, broken)
    }

    @Test fun `a packed file is unpacked`() {
        fun packed(content: ByteArray) = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(content) } }.toByteArray()
        fun pin(file: ByteArray, unpacked: Int) = PinnedModel(
            "https://example.com/m.gz", file.size.toLong(),
            MessageDigest.getInstance("SHA-256").digest(file).joinToString("") { "%02x".format(it) }, unpacked.toLong(),
        )
        val file = packed(data)
        val good = pin(file, data.size)
        fun rejected(type: Class<out Throwable>, sent: ByteArray, pin: PinnedModel = good, cancelled: () -> Boolean = { false }) {
            assertThrows(type) { installPinned(sent.inputStream(), pin, tmp, dest, cancelled) }
            assertEquals("working model", dest.readText())
            assertFalse(tmp.exists())
        }
        for (i in listOf(0, 5, file.size / 2, file.size - 1)) {
            rejected(ModelMismatch::class.java, file.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() })
        }
        rejected(IOException::class.java, file.copyOf(file.size / 2))
        rejected(ModelMismatch::class.java, file + 0)
        rejected(ModelMismatch::class.java, data.copyOf(file.size))
        // More comes out than is said, or less.
        rejected(ModelMismatch::class.java, file, pin(file, data.size - 1))
        rejected(ModelMismatch::class.java, file, pin(file, data.size + 1))
        val bomb = packed(ByteArray(20_000_000))
        rejected(ModelMismatch::class.java, bomb, pin(bomb, data.size))
        var calls = 0
        rejected(DownloadCancelled::class.java, file, cancelled = { ++calls > 1 })

        var last = 0L
        installPinned(file.inputStream(), good, tmp, dest) { last = it }
        assertTrue(dest.readBytes().contentEquals(data))
        assertEquals(file.size.toLong(), last)
    }

    @Test fun `errors are explained`() {
        fun text(e: Exception) = ModelDownloader.describe(e)
        assertTrue("internet" in text(UnknownHostException("huggingface.co")))
        assertTrue("storage" in text(IOException("write failed", IOException("ENOSPC (No space left on device)"))))
        assertTrue("not the model" in text(ModelMismatch("x")))
        assertTrue("HTTP 503" in text(IOException("server answered HTTP 503")))
    }

    @Test fun `the shipped pin`() {
        // A commit, so that nobody can change the file behind the address.
        assertTrue(Regex("https://huggingface\\.co/.+/resolve/[0-9a-f]{40}/.+\\.gguf").matches(PinnedModel.FUTO_ENGLISH_TAP.url))
        assertEquals(39_464_064L, PinnedModel.FUTO_ENGLISH_TAP.sizeBytes)
        assertEquals(
            "c8943241f994d039a9ea4e0b335a92e8b7e6580bd188d20e8d327a4f9130f625",
            PinnedModel.FUTO_ENGLISH_TAP.sha256,
        )
        for (model in VoiceDownloader.files) {
            assertTrue(Regex("https://huggingface\\.co/TelegramMessenger/TinyASR/resolve/66eb28e9aa05ea81270ea0d4d65a4e1676df85b7/models/[^/]+\\.gz").matches(model.url))
        }
        assertEquals(35_337_796L, VoiceDownloader.files.sumOf { it.sizeBytes })
        assertEquals("33.7 MB, 38.6 MB", "%.1f MB, %.1f MB".format(35_337_796 / 1048576.0, VoiceModel.SIZE / 1048576.0))
    }
}
