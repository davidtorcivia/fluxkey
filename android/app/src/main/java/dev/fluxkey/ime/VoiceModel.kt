package dev.fluxkey.ime

import android.content.Context
import java.io.File
import java.io.IOException

/**
 * The speech model: two files in a directory that is there as a whole or not at all, or empty if they did not work.
 * Nothing is loaded from it but by a [VoiceEngine], and that needs the files only while it opens.
 */
internal object VoiceModel {
    const val ASR_PAGE = "https://huggingface.co/TelegramMessenger/TinyASR"
    const val VAD_PAGE = "https://github.com/snakers4/silero-vad"
    private const val FILES_AT = "$ASR_PAGE/resolve/66eb28e9aa05ea81270ea0d4d65a4e1676df85b7/models"
    val ASR = PinnedModel(
        url = "$FILES_AT/en-ru-uk.tzf.gz",
        sizeBytes = 33_400_935L,
        sha256 = "5215d4e6c90b9c119f1267862d83833ba5b6ea9c28c5df4ebefe4265e26f2f53",
        unpackedBytes = 38_257_705L,
    )
    val VAD = PinnedModel(
        url = "$FILES_AT/silero_vad.onnx.gz",
        sizeBytes = 1_936_861L,
        sha256 = "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13",
        unpackedBytes = 2_204_103L,
    )
    private val FILES = listOf(ASR, VAD)

    /** Unpacked. */
    val SIZE = FILES.sumOf { it.unpackedBytes!! }

    fun file(dir: File, model: PinnedModel) = File(dir, model.url.substringAfterLast('/').removeSuffix(".gz"))
    fun home(app: Context) = File(app.filesDir, "voice")

    /** Where a download lies until it is complete. */
    fun incoming(app: Context) = File(app.filesDir, "voice.part")

    fun isInstalled(app: Context) = FILES.all { file(home(app), it).length() == it.unpackedBytes }

    /** It was, but could not be opened. */
    fun isBroken(app: Context) = home(app).list()?.isEmpty() == true

    /** For [SpeechEngine.provider]. */
    fun engine(app: Context): (() -> SpeechEngine)? =
        if (isInstalled(app) && CrashGuard.speechAllowed(app)) ({ VoiceEngine(app) }) else null

    /** Makes [incoming] the installed model if it runs on this phone, which is what the result says. It is gone afterwards. */
    @Synchronized fun install(app: Context): Boolean {
        val from = incoming(app)
        val runs = runCatching {
            VoiceEngine(app, from).use {
                it.open()
                it.push(ShortArray(VoiceInput.RATE))
                it.finish()
            }
        }.isSuccess
        if (runs) {
            remove(app)
            if (!from.renameTo(home(app))) throw IOException("could not move the files into place")
        } else {
            from.deleteRecursively()
        }
        return runs
    }

    @Synchronized fun remove(app: Context) {
        home(app).deleteRecursively()
    }
}

/** Downloads the speech model. */
internal object VoiceDownloader : Downloader(listOf(VoiceModel.ASR, VoiceModel.VAD)) {
    override val roomNeeded = VoiceModel.SIZE

    override fun fetch(app: Context, get: (PinnedModel, tmp: File, dest: File) -> Unit) {
        val dir = VoiceModel.incoming(app)
        try {
            dir.deleteRecursively()
            dir.mkdirs()
            for (model in files) get(model, File(dir, "part"), VoiceModel.file(dir, model))
        } catch (e: IOException) {
            dir.deleteRecursively()
            throw e
        }
    }

    override fun install(app: Context) = VoiceModel.install(app)
}
