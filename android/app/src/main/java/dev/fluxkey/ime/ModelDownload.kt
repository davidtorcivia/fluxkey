package dev.fluxkey.ime

import android.content.Context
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
import java.util.Locale
import java.util.concurrent.Executors

/** One exact model file. Size and digest are those of the download: the installed file is packed and differs. */
data class PinnedModel(val url: String, val sizeBytes: Long, val sha256: String) {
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
 * Streams [input] to [tmp], checking size and digest on the way, and moves it to [dest] only if both
 * match. [tmp] never outlives a failure and [dest] is untouched by one.
 */
fun installPinned(
    input: InputStream,
    model: PinnedModel,
    tmp: File,
    dest: File,
    isCancelled: () -> Boolean = { false },
    onProgress: (Long) -> Unit = {},
) {
    try {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        FileOutputStream(tmp).use { out ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                if (isCancelled()) throw DownloadCancelled()
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > model.sizeBytes) throw ModelMismatch("larger than ${model.sizeBytes} bytes")
                digest.update(buf, 0, n)
                out.write(buf, 0, n)
                onProgress(total)
            }
            out.fd.sync()
        }
        if (total < model.sizeBytes) throw IOException("connection closed after $total of ${model.sizeBytes} bytes")
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (actual != model.sha256) throw ModelMismatch("SHA-256 is $actual")
        if (!tmp.renameTo(dest)) throw IOException("could not move the file into place")
    } finally {
        tmp.delete()
    }
}

/**
 * Downloads the pinned model, one download per process: it survives rotating or leaving Settings.
 * [listener] is called on the download thread.
 */
object ModelDownloader {
    data class State(
        val active: Boolean = false,
        /** 0..100, or -1 while connecting. At 100 it is being installed. */
        val percent: Int = -1,
        val label: String = "",
        /** Why the last download failed; empty after a success or a cancel. */
        val error: String = "",
    )

    private val executor = Executors.newSingleThreadExecutor()
    private var cancelled = false
    private var connection: HttpURLConnection? = null

    @Volatile var state = State()
        private set
    @Volatile var listener: ((State) -> Unit)? = null

    fun start(context: Context) {
        val app = context.applicationContext
        synchronized(this) {
            if (state.active) return
            cancelled = false
            state = State(active = true, label = "Connecting... (tap to cancel)")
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
        val model = PinnedModel.FUTO_ENGLISH_TAP
        val tmp = ModelFile.temporary(app, "part")
        val checked = ModelFile.temporary(app, "download")
        val error = try {
            if (!CrashGuard.modelAllowed(app)) throw IOException("the language model is off after a crash")
            // Packing writes the file a second time.
            if (app.filesDir.usableSpace < 2 * model.sizeBytes + ModelFile.SPACE_MARGIN) throw IOException("ENOSPC")
            val conn = open(model.url)
            val length = conn.contentLengthLong
            if (length > 0L && length != model.sizeBytes) throw ModelMismatch("server offers $length bytes")
            var lastUpdate = 0L
            conn.inputStream.use { inp ->
                installPinned(inp, model, tmp, checked, ::isCancelled) { done ->
                    val now = System.currentTimeMillis()
                    if (now - lastUpdate >= 120L) {
                        lastUpdate = now
                        val pct = (done * 100L / model.sizeBytes).toInt()
                        val label = String.format(
                            Locale.US, "%.1f / %.1f MB (tap to cancel)", done / MB, model.sizeBytes / MB,
                        )
                        state = State(active = true, percent = pct, label = label)
                        listener?.invoke(state)
                    }
                }
            }
            // From here on it is too late to cancel.
            synchronized(this) {
                if (cancelled) throw DownloadCancelled()
                state = State(active = true, percent = 100)
            }
            listener?.invoke(state)
            if (!ModelFile.install(app, checked)) throw IOException("the model does not run on this phone")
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

    private const val MAX_REDIRECTS = 8
    private const val MB = 1024.0 * 1024.0
    private val REDIRECTS = setOf(301, 302, 303, 307, 308)
}
