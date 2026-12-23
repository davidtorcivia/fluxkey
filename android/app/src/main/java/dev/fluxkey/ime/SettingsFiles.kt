package dev.fluxkey.ime

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executor

/**
 * Reading and writing the files the user picked. One for the whole app, like [ModelDownloader]: turning
 * the phone must neither lose the outcome nor offer to start the same import again.
 */
internal object FileWork {
    interface Listener {
        /** Something about the model import or the automatic backup changed. */
        fun onChange()
        fun say(text: String)
    }

    /** What became of the last model import, for the model page. Empty once it succeeded. */
    var importStatus = ""
    var importing = false
        private set

    /** An outcome nobody was there to show. */
    private var unsaid: String? = null

    /** Only touched on the main thread. */
    var listener: Listener? = null
        set(value) {
            field = value
            val text = unsaid ?: return
            if (value != null) {
                unsaid = null
                value.say(text)
            }
        }

    private val main = Handler(Looper.getMainLooper())

    /** On the main thread. */
    fun changed() {
        listener?.onChange()
    }

    fun export(context: Context, uri: Uri, on: Executor) = report(on, context) { exportBackup(it, uri) }
    fun import(context: Context, uri: Uri, on: Executor) = report(on, context) { importBackup(it, uri) }

    fun saveReport(context: Context, uri: Uri, on: Executor) = report(on, context) {
        if (!write(it, uri, CrashReport.text(it).toByteArray())) return@report "The file could not be written."
        CrashReport.saved(it)
        "Crash report saved"
    }

    fun importModel(context: Context, uri: Uri, on: Executor) {
        if (ModelDownloader.state.active || importing) return
        val app = context.applicationContext
        importing = true
        importStatus = "Checking the file"
        changed()
        on.execute {
            val result = attempt { readModel(app, uri) }
            main.post {
                importing = false
                importStatus = result
                if (result.isEmpty()) ModelDownloader.clearError()
                changed()
            }
        }
    }

    private fun report(on: Executor, context: Context, job: (Context) -> String) {
        val app = context.applicationContext
        on.execute {
            val result = attempt { job(app) }
            main.post { listener?.say(result) ?: run { unsaid = result } }
        }
    }

    private fun attempt(job: () -> String): String =
        runCatching(job).getOrElse { "That did not work: ${it.message ?: it.javaClass.simpleName}" }

    private fun exportBackup(app: Context, uri: Uri): String {
        val bytes = Backup.build(app) ?: return "Not exported. Your words could not be read."
        return if (write(app, uri, bytes)) "Backup saved" else "The file could not be written."
    }

    private fun write(app: Context, uri: Uri, bytes: ByteArray): Boolean {
        // "wt" because plain "w" may leave the tail of a longer file that is being replaced.
        val out = runCatching { app.contentResolver.openOutputStream(uri, "wt") }.getOrNull()
            ?: app.contentResolver.openOutputStream(uri)
            ?: return false
        out.use { it.write(bytes) }
        return true
    }

    private fun importBackup(app: Context, uri: Uri): String {
        val input = app.contentResolver.openInputStream(uri) ?: return "The file could not be read."
        return when (input.use { Backup.restore(app, it) }) {
            BrainImport.IMPORTED -> "Backup imported"
            BrainImport.NOT_A_BRAIN, BrainImport.TOO_LARGE -> "Not imported. The file is damaged or not a FluxKey backup. Nothing was changed."
            BrainImport.OTHER_VERSION -> "Not imported. This backup is from another version of FluxKey. Nothing was changed."
            BrainImport.SAVE_FAILED -> "Not imported. The file could not be saved."
        }
    }

    /** Empty on success. */
    private fun readModel(app: Context, uri: Uri): String {
        val tmp = ModelFile.temporary(app, "import")
        try {
            val input = app.contentResolver.openInputStream(uri) ?: return "The file could not be read."
            input.use { from -> tmp.outputStream().use { from.copyTo(it) } }
            return if (ModelFile.install(app, tmp)) "" else "Not imported. FluxKey cannot run this file."
        } finally {
            tmp.delete()
        }
    }
}
