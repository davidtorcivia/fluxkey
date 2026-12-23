package dev.fluxkey.ime

import android.content.Context
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException

/** One exact model file. Size and digest are those of the download, whatever becomes of it. */
data class PinnedModel(
    val url: String,
    val sizeBytes: Long,
    val sha256: String,
    /** If it is gzipped, the size of what is in it. */
    val unpackedBytes: Long? = null,
) {
    companion object {
        val FUTO_ENGLISH_TAP = PinnedModel(
            url = "https://huggingface.co/trevon/futo-english-tap/resolve/f1dd2367b16ff07adf185a26ece8ec0e81f21ecc/futo-english-tap-v4b-q8_0.gguf",
            sizeBytes = 39_464_064L,
            sha256 = "c8943241f994d039a9ea4e0b335a92e8b7e6580bd188d20e8d327a4f9130f625",
        )
        const val FUTO_ENGLISH_TAP_PAGE = "https://huggingface.co/trevon/futo-english-tap"
        const val FUTO_LICENSE_PAGE = "https://gitlab.futo.org/keyboard/latinime/-/blob/master/LICENSE.md"
    }
}

class DownloadCancelled : IOException("cancelled")
class ModelMismatch(message: String) : IOException(message)

/**
 * Streams [input] to [tmp], checking size and digest on the way and unpacking it if it is packed, and moves it to [dest]
 * only if everything matches. [tmp] never outlives a failure and [dest] is untouched by one.
 */
fun installPinned(
    input: InputStream,
    model: PinnedModel,
    tmp: File,
    dest: File,
    isCancelled: () -> Boolean = { false },
    onProgress: (Long) -> Unit = {},
) {
    val digest = MessageDigest.getInstance("SHA-256")
    var total = 0L
    val checked = object : InputStream() {
        override fun read(): Int = throw UnsupportedOperationException()
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (isCancelled()) throw DownloadCancelled()
            val n = input.read(b, off, len)
            if (n < 0) return n
            total += n
            if (total > model.sizeBytes) throw ModelMismatch("larger than ${model.sizeBytes} bytes")
            digest.update(b, off, n)
            onProgress(total)
            return n
        }
    }
    try {
        val buf = ByteArray(64 * 1024)
        FileOutputStream(tmp).use { out ->
            var written = 0L
            val limit = model.unpackedBytes ?: model.sizeBytes
            try {
                val content = if (model.unpackedBytes == null) checked else GZIPInputStream(checked.buffered(buf.size), buf.size)
                while (true) {
                    val n = content.read(buf)
                    if (n < 0) break
                    written += n
                    if (written > limit) throw ModelMismatch("more than $limit bytes in it")
                    out.write(buf, 0, n)
                }
                // What is behind the end of a packed file counts too.
                while (checked.read(buf) >= 0) continue
            } catch (e: ZipException) {
                throw ModelMismatch("${e.message}")
            } catch (_: EOFException) {
                // Its size says so below.
            }
            if (total < model.sizeBytes) throw IOException("connection closed after $total of ${model.sizeBytes} bytes")
            if (written != limit) throw ModelMismatch("$written bytes in it")
            out.fd.sync()
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (actual != model.sha256) throw ModelMismatch("SHA-256 is $actual")
        if (!tmp.renameTo(dest)) throw IOException("could not move the file into place")
    } finally {
        tmp.delete()
    }
}

/** Downloads the language model. */
internal object ModelDownloader : Downloader(listOf(PinnedModel.FUTO_ENGLISH_TAP)) {
    // Packing writes the file a second time.
    override val roomNeeded = 2 * PinnedModel.FUTO_ENGLISH_TAP.sizeBytes

    override fun fetch(app: Context, get: (PinnedModel, tmp: File, dest: File) -> Unit) {
        if (!CrashGuard.modelAllowed(app)) throw IOException("the language model is off after a crash")
        get(files.single(), ModelFile.temporary(app, "part"), ModelFile.temporary(app, "download"))
    }

    override fun install(app: Context) = ModelFile.install(app, ModelFile.temporary(app, "download"))
}

/**
 * Downloads the pinned [files] of one model, one download at a time: it survives rotating or leaving Settings.
 * [listener] is called on the download thread.
 */
internal abstract class Downloader(val files: List<PinnedModel>) {
    data class State(
        val active: Boolean = false,
        /** 0..100, or -1 while connecting. At 100 it is being installed. */
        val percent: Int = -1,
        /** Why the last download failed; empty after a success or a cancel. */
        val error: String = "",
    )

    private val size = files.sumOf { it.sizeBytes }
    private val executor = Executors.newSingleThreadExecutor()
    private var cancelled = false
    private var connection: HttpURLConnection? = null

    @Volatile var state = State()
        private set
    @Volatile var listener: ((State) -> Unit)? = null

    /** What has to be free before the first file comes, besides [ModelFile.SPACE_MARGIN], in bytes. */
    protected abstract val roomNeeded: Long

    /** Has to [get] each of the [files], from the first to the last. */
    abstract fun fetch(app: Context, get: (PinnedModel, tmp: File, dest: File) -> Unit)

    /** Puts to use what was fetched, which is gone afterwards. Returns false if it does not run on this phone. */
    protected abstract fun install(app: Context): Boolean

    fun start(context: Context) {
        val app = context.applicationContext
        synchronized(this) {
            if (state.active) return
            cancelled = false
            state = State(active = true)
        }
        listener?.invoke(state)
        executor.execute { run(app) }
    }

    fun cancel() {
        val c = synchronized(this) {
            cancelled = true
            connection
        }
        // Unblocks a pending read. Off the main thread, because closing a TLS socket writes to it.
        if (c != null) Thread { c.disconnect() }.start()
    }

    /** The last failure has been seen, or no longer matters. */
    fun clearError() = synchronized(this) {
        if (!state.active) state = State()
    }

    private fun isCancelled(): Boolean = synchronized(this) { cancelled }

    private fun run(app: Context) {
        val error = try {
            var before = 0L
            fetch(app) { model, tmp, dest ->
                if (before == 0L && tmp.parentFile!!.usableSpace < roomNeeded + ModelFile.SPACE_MARGIN) throw IOException("ENOSPC")
                download(model, tmp, dest, before)
                before += model.sizeBytes
            }
            // From here on it is too late to cancel.
            synchronized(this) {
                if (cancelled) throw DownloadCancelled()
                state = State(active = true, percent = 100)
            }
            listener?.invoke(state)
            if (!install(app)) throw IOException("the model does not run on this phone")
            null
        } catch (e: Exception) {
            // Cancelling closes the socket, which surfaces as some other I/O error.
            if (isCancelled()) "" else describe(e)
        } finally {
            synchronized(this) {
                connection?.disconnect()
                connection = null
            }
        }
        state = State(error = error.orEmpty())
        listener?.invoke(state)
    }

    /** [before] is how much of the [files] is there already. */
    private fun download(model: PinnedModel, tmp: File, dest: File, before: Long) {
        val conn = open(model.url)
        val length = conn.contentLengthLong
        if (length > 0L && length != model.sizeBytes) throw ModelMismatch("server offers $length bytes")
        var lastUpdate = 0L
        conn.inputStream.use { inp ->
            installPinned(inp, model, tmp, dest, ::isCancelled) { done ->
                val now = System.currentTimeMillis()
                if (now - lastUpdate >= 120L) {
                    lastUpdate = now
                    val pct = ((before + done) * 100L / size).toInt()
                    state = State(active = true, percent = pct)
                    listener?.invoke(state)
                }
            }
        }
    }

    private fun open(url: String): HttpURLConnection {
        var current = URL(url)
        repeat(MAX_REDIRECTS) {
            if (current.protocol != "https") throw IOException("refusing to download over ${current.protocol}")
            val c = current.openConnection() as HttpURLConnection
            synchronized(this) {
                if (cancelled) throw DownloadCancelled()
                connection = c
            }
            c.instanceFollowRedirects = false
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            c.setRequestProperty("User-Agent", "FluxKey Android")
            val code = c.responseCode
            if (code == 200) return c
            if (code !in REDIRECTS) throw IOException("server answered HTTP $code")
            val location = c.getHeaderField("Location") ?: throw IOException("redirect without a target")
            c.disconnect()
            current = URL(current, location)
        }
        throw IOException("too many redirects")
    }

    internal fun describe(e: Exception): String = "Download failed: " + when {
        e is ModelMismatch ->
            "the file on the server is not the model this app was tested with, so it was discarded."
        isDiskFull(e) -> "not enough free storage."
        e is UnknownHostException || e is ConnectException || e is NoRouteToHostException ->
            "no internet connection."
        e is SocketTimeoutException -> "the server did not respond."
        else -> "${e.message ?: e.javaClass.simpleName}."
    }

    private fun isDiskFull(e: Throwable): Boolean =
        generateSequence(e) { it.cause }.take(4).any {
            it.message?.let { m -> "ENOSPC" in m || "No space left" in m } == true
        }

    private companion object {
        const val MAX_REDIRECTS = 8
        val REDIRECTS = setOf(301, 302, 303, 307, 308)
    }
}
