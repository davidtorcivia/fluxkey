package dev.fluxkey.ime

import android.content.ContentProviderClient
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.DocumentsContract
import android.util.Log
import java.io.FileNotFoundException
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Keeps the file the user picked up to date: at most once a day, and only while nobody types.
 *
 * The file can be in the cloud, so its app may be slow, hang or crash. Everything that asks it runs on a
 * thread of its own, and through an unstable client: with the usual one, Android ends this process too
 * when the other app dies while the file is open.
 *
 * A document cannot be replaced in one step. So a write counts as failed until the file has been read back.
 * If it was cut off, the words are still on the phone, and the next try repairs the file.
 */
internal object AutoBackup {
    enum class Problem {
        /** There is no such file any more, or it may not be opened. */
        GONE,

        /** It was not written, or not completely. */
        FAILED,

        /** The words on this phone were lost, so the file may be the only copy left. It is not touched. */
        PAUSED,
    }

    class Status(val on: Boolean, val saving: Boolean = false, /** 0 if never. */ val savedAt: Long = 0L, val problem: Problem? = null)

    private class Run(val uri: Uri) {
        val since = SystemClock.elapsedRealtime()
        val cancel = CancellationSignal()
        val isLate get() = SystemClock.elapsedRealtime() - since >= LIMIT_MS
    }

    private const val TAG = "FluxKeyBackup"
    private const val ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    private const val QUIET_MS = 10_000L
    private const val RETRY_MS = 60 * 60_000L
    private const val LIMIT_MS = 60_000L

    /** How long to wait before each look at a written file. The cloud apps take it over with a delay. */
    internal var looks = longArrayOf(0L, 1_000L, 4_000L, 10_000L)

    private val main = Handler(Looper.getMainLooper())
    private var later: Runnable? = null
    @Volatile private var typing = false
    @Volatile private var running: Run? = null

    /** Apart from the settings, as none of this means anything on another phone. */
    private fun state(context: Context) = context.getSharedPreferences("fluxkey_backup", Context.MODE_PRIVATE)
    private val SharedPreferences.uri get() = getString("uri", null)?.let(Uri::parse)
    private val SharedPreferences.savedAt get() = getLong("saved_at", 0L)
    private val SharedPreferences.problem get() = getString("problem", null)?.let { name -> Problem.entries.find { it.name == name } }

    fun status(context: Context): Status {
        val sp = state(context)
        val uri = sp.uri ?: return Status(on = false)
        val run = running?.takeIf { it.uri == uri }
        return when {
            run == null -> Status(true, savedAt = sp.savedAt, problem = sp.problem)
            run.isLate -> Status(true, savedAt = sp.savedAt, problem = Problem.FAILED)
            else -> Status(true, saving = true, savedAt = sp.savedAt)
        }
    }

    /** From now on [uri] is the file, and is written right away. False if its app gives no lasting access. */
    fun choose(context: Context, uri: Uri): Boolean {
        try {
            context.contentResolver.takePersistableUriPermission(uri, ACCESS)
        } catch (e: SecurityException) {
            Log.w(TAG, "No lasting access", e)
            return false
        }
        state(context).uri?.let { if (it != uri) release(context, it) }
        state(context).edit().clear().putString("uri", uri.toString()).apply()
        start(context, uri) { app, run -> save(app, run, asked = true) }
        return true
    }

    /** The file itself stays. */
    fun turnOff(context: Context) {
        state(context).uri?.let { release(context, it) }
        state(context).edit().clear().apply()
    }

    private fun release(context: Context, uri: Uri) {
        runCatching { context.contentResolver.releasePersistableUriPermission(uri, ACCESS) }
    }

    /** Nothing could be loaded: the keyboard starts with no words, which must not replace the ones in the file. */
    @Synchronized fun onWordsLost(context: Context) {
        val sp = state(context)
        if (sp.uri != null) sp.edit().putString("problem", Problem.PAUSED.name).commit()
    }

    /** A backup was imported, so the words are worth saving again. */
    @Synchronized fun onWordsBack(context: Context) {
        val sp = state(context)
        if (sp.problem == Problem.PAUSED) sp.edit().remove("problem").apply()
    }

    fun onTyping() {
        typing = true
        later?.let(main::removeCallbacks)
        later = null
    }

    fun onTypingEnded(context: Context) {
        onTyping()
        typing = false
        val app = context.applicationContext
        later = Runnable {
            val sp = state(app)
            val uri = sp.uri
            if (uri != null && isDue(sp)) start(app, uri) { _, run -> save(app, run, asked = false) }
        }.also { main.postDelayed(it, QUIET_MS) }
    }

    private fun isDue(sp: SharedPreferences): Boolean {
        val now = System.currentTimeMillis()
        if (sp.problem == Problem.PAUSED || now - sp.getLong("tried_at", 0L) in 0 until RETRY_MS) return false
        return sp.problem != null || day(sp.savedAt) != day(now)
    }

    /** The date here at that time. */
    fun day(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate()

    /** The user looks at the page: finds out if the file is still there, and tries again what failed. */
    fun check(context: Context) {
        val sp = state(context)
        val uri = sp.uri ?: return
        when (sp.problem) {
            Problem.PAUSED -> {}
            null -> start(context, uri) { app, run ->
                val gone = try {
                    app.withFile(run) { !exists(it, run) }
                } catch (e: Exception) {
                    // No answer says nothing about the backup that is there.
                    problemOf(e) == Problem.GONE
                }
                if (gone) record(app, run) { putString("problem", Problem.GONE.name) }
            }
            else -> start(context, uri) { app, run -> save(app, run, asked = true) }
        }
    }

    /** At most one thread for each file. One that hangs for good is not joined by others. */
    private fun start(context: Context, uri: Uri, job: (Context, Run) -> Unit) {
        val app = context.applicationContext
        val run = Run(uri)
        synchronized(this) {
            if (running?.uri == uri) return
            running = run
        }
        val giveUp = Runnable {
            // Only asks for it. A file app that ignores this keeps the thread.
            run.cancel.cancel()
            FileWork.changed()
        }
        main.postDelayed(giveUp, LIMIT_MS)
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            try {
                job(app, run)
            } catch (e: Exception) {
                Log.w(TAG, "Backup failed", e)
                record(app, run) { putString("problem", problemOf(e).name) }
            } finally {
                main.removeCallbacks(giveUp)
                synchronized(this) { if (running === run) running = null }
                main.post { FileWork.changed() }
            }
        }, "FluxKeyBackup").start()
    }

    private fun problemOf(e: Exception) = if (e is FileNotFoundException || e is SecurityException) Problem.GONE else Problem.FAILED

    /** Notes the outcome, unless the user has turned the backup off or chosen another file since. */
    @Synchronized private fun record(app: Context, run: Run, change: SharedPreferences.Editor.() -> Unit) {
        val sp = state(app)
        // What was lost meanwhile outlives any outcome.
        if (sp.uri == run.uri && sp.problem != Problem.PAUSED) sp.edit().apply(change).commit()
    }

    private fun save(app: Context, run: Run, asked: Boolean) {
        if (typing && !asked) return
        val bytes = Backup.build(app)
        // Building may have found out that the words are lost.
        if (state(app).problem == Problem.PAUSED) return
        record(app, run) { putLong("tried_at", System.currentTimeMillis()) }
        if (bytes == null) throw IOException("the words cannot be read")
        app.withFile(run) { file ->
            if (!runCatching { holds(file, run, bytes) }.getOrDefault(false)) {
                if (typing && !asked) return record(app, run) { remove("tried_at") }
                // Should this process end now, the file counts as damaged.
                record(app, run) { putString("problem", Problem.FAILED.name) }
                write(file, run, bytes)
                if (looks.none { Thread.sleep(it); holds(file, run, bytes) }) throw IOException("the file does not hold what was written")
            }
            record(app, run) {
                remove("problem")
                putLong("saved_at", System.currentTimeMillis())
            }
        }
    }

    private inline fun <T> Context.withFile(run: Run, use: (ContentProviderClient) -> T): T {
        val client = contentResolver.acquireUnstableContentProviderClient(run.uri) ?: throw FileNotFoundException("no app for this file")
        return client.use(use)
    }

    private fun exists(file: ContentProviderClient, run: Run): Boolean =
        file.query(run.uri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null, run.cancel)?.use { it.count > 0 } ?: false

    private fun holds(file: ContentProviderClient, run: Run, bytes: ByteArray): Boolean {
        val input = file.openAssetFile(run.uri, "r", run.cancel)?.createInputStream() ?: throw FileNotFoundException("not readable")
        return input.use { BrainStore.readAtMost(it, bytes.size) }.contentEquals(bytes)
    }

    private fun write(file: ContentProviderClient, run: Run, bytes: ByteArray) {
        // "wt" because plain "w" may leave the tail of a longer file.
        val out = file.openAssetFile(run.uri, "wt", run.cancel)?.createOutputStream() ?: throw FileNotFoundException("not writable")
        out.use {
            it.write(bytes)
            it.flush()
            // Not possible for a pipe to a cloud app.
            runCatching { it.fd.sync() }
        }
    }
}
