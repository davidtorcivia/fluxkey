package dev.fluxkey.ime

import android.Manifest
import android.app.Application
import android.content.Context
import android.os.Looper
import android.text.InputType
import android.view.View
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Files of the right size, with nothing in them. */
internal fun putVoice(app: Context, dir: File = VoiceModel.home(app)) {
    dir.mkdirs()
    for (m in VoiceDownloader.files) RandomAccessFile(VoiceModel.file(dir, m), "rw").use { it.setLength(m.unpackedBytes!!) }
}

/**
 * The speech engine and its files. Needs the host build of `libfluxkey`, and some of it the real model:
 * `FLUXKEY_VOICE_MODEL` names a directory with that, see `fluxkey-voice/tests/model.rs`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
class VoiceTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val home = VoiceModel.home(app)
    private val incoming = VoiceModel.incoming(app)
    private var service: ServiceController<FluxKeyImeService>? = null
    private val real get() = System.getenv("FLUXKEY_VOICE_MODEL").let {
        assumeTrue("FLUXKEY_VOICE_MODEL is not set", it != null)
        File(it!!)
    }

    @Before fun setUp() {
        try {
            NativeEngine().close()
        } catch (e: LinkageError) {
            assumeNoException("libfluxkey is not built for this machine", e)
        }
        BrainStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
    }

    @After fun tearDown() {
        service?.destroy()
    }

    private fun installReal(dir: File = home) {
        dir.mkdirs()
        for (m in VoiceDownloader.files) VoiceModel.file(dir, m).let { real.resolve(it.name).copyTo(it, overwrite = true) }
    }

    // ---- The files ----

    @Test fun `there is an engine only with both files whole`() {
        assertNull(VoiceModel.engine(app))
        putVoice(app)
        assertNotNull(VoiceModel.engine(app))
        RandomAccessFile(VoiceModel.file(home, VoiceModel.ASR), "rw").use { it.setLength(5000) }
        assertNull(VoiceModel.engine(app))
        putVoice(app)
        VoiceModel.file(home, VoiceModel.VAD).delete()
        assertNull(VoiceModel.engine(app))
    }

    @Test fun `a download is there as a whole or not at all`() {
        incoming.mkdirs()
        File(incoming, "left behind").writeText("x")
        val got = mutableListOf<PinnedModel>()
        VoiceDownloader.fetch(app) { model, tmp, dest ->
            assertEquals("room is measured where the files go", app.filesDir, tmp.parentFile!!.parentFile)
            got += model
            tmp.writeText("x")
            assertTrue(tmp.renameTo(dest))
        }
        assertEquals(listOf(VoiceModel.ASR, VoiceModel.VAD), got)
        assertEquals(setOf("en-ru-uk.tzf", "silero_vad.onnx"), incoming.list()!!.toSet())
        assertFalse(home.exists())
        assertThrows(DownloadCancelled::class.java) {
            VoiceDownloader.fetch(app) { model, _, dest ->
                if (model == VoiceModel.VAD) throw DownloadCancelled()
                dest.writeText("x")
            }
        }
        assertFalse(incoming.exists())
    }

    @Test fun `a model that does not run is not installed`() {
        putVoice(app)
        val old = home.list()!!.toSet()
        putVoice(app, incoming)
        assertFalse(VoiceModel.install(app))
        assertFalse(incoming.exists())
        assertEquals("the one before stays", old, home.list()!!.toSet())
    }

    @Test fun `an installed model that cannot be opened makes room for another`() {
        putVoice(app)
        val engine = VoiceModel.engine(app)!!()
        assertThrows(IllegalStateException::class.java) { engine.open() }
        engine.close()
        assertEquals(emptyList<String>(), home.list()!!.toList())
        assertTrue(VoiceModel.isBroken(app))
        assertNull(VoiceModel.engine(app))
    }

    @Test fun `a closed engine does nothing`() {
        val engine = VoiceEngine(app)
        engine.cancel()
        engine.close()
        assertThrows(IllegalStateException::class.java) { engine.push(ShortArray(1600)) }
        assertThrows(IllegalStateException::class.java) { engine.finish() }
        engine.close()
    }

    // ---- The real model ----

    @Test fun `the real model is installed`() {
        installReal(incoming)
        assertTrue(VoiceModel.install(app))
        assertFalse(incoming.exists())
        assertTrue(VoiceModel.isInstalled(app))
        assertEquals(emptySet<String>(), app.getSharedPreferences("crash_guard", 0).getStringSet("speaking", null).orEmpty())
    }

    @Test fun `what is said into the microphone is in the editor`() {
        installReal()
        assertNotNull(VoiceModel.engine(app))
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val controller = Robolectric.buildService(FluxKeyImeService::class.java).create().also { service = it }
        val ime = controller.get()
        var mic = FakeMicrophone()
        ime.microphone = { mic }
        val kv = ime.onCreateInputView() as KeyboardCanvasView
        kv.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.AT_MOST))
        kv.layout(0, 0, kv.measuredWidth, kv.measuredHeight)
        val clips = real.listFiles()!!.filter { it.extension == "wav" }.sorted()
        assertTrue(clips.isNotEmpty())
        val ed = FakeEditor(app, "", false)
        val info = field(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, "com.example.app")
        ime.onCreateInputMethodInterface().startInput(ed.ic, info)
        ime.onStartInputView(info, false)
        assertTrue(kv.canDictate)

        fun words(text: String) = text.lowercase().split(Regex("[^\\p{L}\\p{N}']+")).filter { it.isNotEmpty() }
        fun dictate(sound: ShortArray): String {
            val before = "${ed.buffer}"
            mic = FakeMicrophone()
            ime.onVoiceKey()
            mic.play(sound)
            await("the sound to be heard") { mic.isWaiting || !kv.voicePanel.isOpen }
            ime.onVoiceDone()
            mic.silence(300)
            await("the text", seconds = 120) { !kv.voicePanel.isOpen }
            assertFalse(mic.isOn)
            assertTrue("${ed.buffer}".startsWith(before))
            return "${ed.buffer}".removePrefix(before)
        }
        for (clip in clips) {
            val text = dictate(readWav(clip))
            println(text)
            val expected = words(clip.resolveSibling(clip.nameWithoutExtension + ".txt").readText())
            val missing = expected - words(text).toSet()
            assertTrue("$missing is missing in: $text", missing.size * 5 <= expected.size)
            assertEquals("one space before it", if (clip == clips.first()) 0 else 1, text.length - text.trimStart().length)
        }
        val all = "${ed.buffer}"
        assertEquals("", dictate(ShortArray(32_000) { (it % 7 - 3).toShort() }))
        assertEquals(all, "${ed.buffer}")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(CrashGuard.speechAllowed(app))
    }

    private fun readWav(file: File): ShortArray {
        val bytes = file.readBytes()
        val start = String(bytes, Charsets.ISO_8859_1).indexOf("data") + 8
        val samples = ByteBuffer.wrap(bytes, start, bytes.size - start).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return ShortArray(samples.remaining()).also { samples.get(it) }
    }
}
