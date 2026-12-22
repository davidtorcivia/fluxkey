package dev.fluxkey.ime

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.Executor

/**
 * Reading and writing the files the user picked. One for the whole app, like [ModelDownloader]: turning
 * the phone must neither lose the outcome nor offer to start the same import again.
 */
internal object FileWork {
    interface Listener {
        /** Something about the model import changed. */
        fun onImport()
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

    fun export(context: Context, uri: Uri, on: Executor) = report(on, context) { exportBackup(it, uri) }
    fun import(context: Context, uri: Uri, on: Executor) = report(on, context) { importBackup(it, uri) }

    fun importModel(context: Context, uri: Uri, on: Executor) {
        if (ModelDownloader.state.active || importing) return
        val app = context.applicationContext
        importing = true
        importStatus = "Checking the file"
        listener?.onImport()
        on.execute {
            val result = attempt { readModel(app, uri) }
            main.post {
                importing = false
                importStatus = result
                if (result.isEmpty()) ModelDownloader.clearError()
                listener?.onImport()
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
        val bytes = BrainStore.get(app).export() ?: return "There is nothing to export yet."
        // "wt" because plain "w" may leave the tail of a longer file that is being replaced.
        val out = runCatching { app.contentResolver.openOutputStream(uri, "wt") }.getOrNull()
            ?: app.contentResolver.openOutputStream(uri)
            ?: return "The file could not be written."
        out.use { it.write(bytes) }
        return "Backup saved"
    }

    private fun importBackup(app: Context, uri: Uri): String {
        val input = app.contentResolver.openInputStream(uri) ?: return "The file could not be read."
        return when (input.use { BrainStore.get(app).importFrom(it) }) {
            BrainImport.IMPORTED -> "Backup imported"
            BrainImport.NOT_A_BRAIN, BrainImport.TOO_LARGE -> "Not imported. The file is damaged or not a FluxKey backup. Your words are unchanged."
            BrainImport.OTHER_VERSION -> "Not imported. This backup is from another version of FluxKey. Your words are unchanged."
            BrainImport.SAVE_FAILED -> "Not imported. The file could not be saved."
        }
    }

    /** Empty on success. */
    private fun readModel(app: Context, uri: Uri): String {
        val tmp = File(app.filesDir, "semantic_lm_import.gguf.tmp")
        val dest = File(app.filesDir, SettingsActivity.MODEL_FILE)
        try {
            val input = app.contentResolver.openInputStream(uri) ?: return "The file could not be read."
            input.use { from -> tmp.outputStream().use { from.copyTo(it) } }
            // Try it before replacing a model that works.
            if (NativeEngine().use { it.loadGgufFile(tmp.path) } <= 0) return "Not imported. FluxKey cannot run this file."
            if (!tmp.renameTo(dest)) return "Not imported. The file could not be saved."
            val prefs = FluxPrefs(app)
            prefs.ggufModelPath = dest.absolutePath
            prefs.ggufImportGen = System.currentTimeMillis()
            return ""
        } finally {
            tmp.delete()
        }
    }
}
