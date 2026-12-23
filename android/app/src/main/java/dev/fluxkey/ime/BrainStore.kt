package dev.fluxkey.ime

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicLong

/** The part of an engine that [BrainStore] needs: turning learned data into bytes and back. */
interface BrainCodec {
    /** False once the engine is closed. A closed engine rejects every file, damaged or not. */
    val isOpen: Boolean

    /** True only if everything was loaded; on false the engine is unchanged. */
    fun loadBrain(data: ByteArray): Boolean

    /** Empty when the engine is closed. */
    fun saveBrain(): ByteArray
}

enum class BrainLoad {
    /** The current file loaded. */
    LOADED,

    /** The current file was missing or damaged, the previous version loaded instead. */
    RECOVERED,

    /** Nothing was ever saved, or only by a version of FluxKey with another file format: start empty. */
    NO_FILE,

    /** No usable version was left, and not just because of an update. The damaged files were set aside: start empty. */
    DAMAGED,

    /** The files could not be read or set aside, or the engine is closed. Saving stays blocked. */
    FAILED,
}

enum class BrainImport { IMPORTED, NOT_A_BRAIN, OTHER_VERSION, TOO_LARGE, SAVE_FAILED }

/**
 * Single owner of `brain.flb` for the keyboard service and all activities (they share one process).
 *
 * On disk: `brain.flb` is the current version, `brain.flb.bak` the one before it, `brain.flb.tmp` a
 * write in progress, and `brain.flb.corrupt*` are files that could not be read, kept for inspection. They
 * are damaged or from a version of FluxKey with another format.
 *
 * Every engine works through its own [Session]. Each write bumps [revision]; a session whose engine is
 * based on an older revision must reload before it may write, so nobody overwrites changes they have
 * not seen.
 *
 * @param verify loads the bytes into a throwaway engine; true if they are a complete brain.
 * @param onImported called with an imported brain before the keyboard loads it.
 * @param forExport may change what is exported; gets null if there is no brain yet.
 * @param onLost called when there were files but none could be loaded, so that an engine starts empty.
 */
class BrainStore internal constructor(
    private val dir: File,
    private val verify: (ByteArray) -> Boolean,
    private val onImported: (ByteArray) -> Unit = {},
    private val forExport: (ByteArray?) -> ByteArray? = { it },
    private val onLost: () -> Unit = {},
) {
    private val lock = Any()
    private val current = File(dir, FILE_NAME)
    private val previous = File(dir, "$FILE_NAME.bak")
    private val pending = File(dir, "$FILE_NAME.tmp")

    private val revision = AtomicLong(0L)
    private var live: Session? = null
    private var onLiveStale: (() -> Unit)? = null

    fun openSession(codec: BrainCodec) = Session(codec)

    /**
     * Registers the keyboard service's session. Its engine keeps learning between saves, so it is asked
     * to save before anyone else reads or writes, and [onStale] is called after someone else wrote.
     */
    fun attachLive(session: Session, onStale: () -> Unit) = synchronized(lock) {
        live = session
        onLiveStale = onStale
    }

    fun detachLive(session: Session) = synchronized(lock) {
        if (live === session) {
            live = null
            onLiveStale = null
        }
    }

    /** One engine's view of the store. */
    inner class Session internal constructor(private val codec: BrainCodec) {
        /** Revision the engine's data is based on. [NOT_LOADED] blocks saving. */
        @Volatile private var base = NOT_LOADED

        /** True if the engine never loaded, or another session wrote since it did. */
        val needsLoad: Boolean get() = base != revision.get()

        fun load(): BrainLoad = synchronized(lock) {
            flushLive(except = this)
            val result = runCatching { loadInto(codec) }.getOrElse {
                Log.w(TAG, "Could not load the brain", it)
                BrainLoad.FAILED
            }
            base = if (result == BrainLoad.FAILED) NOT_LOADED else revision.get()
            result
        }

        /** Saves the engine. False if it never loaded, is out of date or closed, or the write failed. */
        fun save(): Boolean = synchronized(lock) { saveLocked() }

        /**
         * Applies [change] on top of the newest saved data and saves it. [change] receives true if the
         * engine had to be reloaded first, which drops anything done to it since it was last loaded.
         */
        fun update(change: (reloaded: Boolean) -> Unit): Boolean = synchronized(lock) {
            flushLive(except = this)
            var reloaded = false
            if (needsLoad) {
                if (load() == BrainLoad.FAILED) return false
                reloaded = true
            }
            change(reloaded)
            saveLocked()
        }

        internal fun saveLocked(): Boolean {
            if (needsLoad) return false
            val bytes = codec.saveBrain()
            if (bytes.isEmpty() || !write(bytes)) return false
            base = revision.get()
            if (live !== this) onLiveStale?.invoke()
            return true
        }
    }

    /** Replaces the brain with a backup. A file that is not a complete brain leaves everything as it is. */
    fun importFrom(input: InputStream): BrainImport {
        val bytes = readAtMost(input, MAX_BYTES) ?: return BrainImport.TOO_LARGE
        if (!verify(bytes)) return if (isOtherFormat(bytes)) BrainImport.OTHER_VERSION else BrainImport.NOT_A_BRAIN
        synchronized(lock) {
            // The replaced brain becomes the .bak, so it should be up to date.
            flushLive(except = null)
            if (!write(bytes)) return BrainImport.SAVE_FAILED
            // What was damaged has been made up for. Still kept, but no longer reported.
            for (f in dir.listFiles().orEmpty()) if (f.name.startsWith("$FILE_NAME.corrupt")) {
                f.renameTo(File(dir, f.name.replace("corrupt", "replaced")))
            }
            onImported(bytes)
            onLiveStale?.invoke()
        }
        return BrainImport.IMPORTED
    }

    /** The newest complete brain, including what the keyboard learned since its last save. */
    fun export(): ByteArray? = synchronized(lock) {
        flushLive(except = null)
        val files = listOf(current, previous).filter { it.exists() }
        val newest = files.firstNotNullOfOrNull { f -> runCatching { f.readBytes() }.getOrNull()?.takeIf(verify) }
        // With only damaged files there is nothing worth calling a backup.
        if (newest == null && files.isNotEmpty()) null else forExport(newest)
    }

    /** True before anything was saved. */
    fun isEmpty(): Boolean = listOf(current, previous, pending).none { it.exists() }

    /** Size of the current file in bytes, 0 if there is none. */
    fun sizeBytes(): Long = current.length()

    fun hasDamagedFiles(): Boolean = dir.listFiles()?.any { f ->
        f.name.startsWith("$FILE_NAME.corrupt") &&
            !runCatching { f.inputStream().use { s -> ByteArray(4).also { s.read(it) } } }.map(::isOtherFormat).getOrDefault(false)
    } == true

    private fun flushLive(except: Session?) {
        live?.takeIf { it !== except }?.saveLocked()
    }

    private fun loadInto(codec: BrainCodec): BrainLoad {
        var damaged = false
        var lost = false
        // A crash between the two renames in `write` leaves no current file but a complete .tmp, which
        // is newer than the .bak.
        for (f in listOf(current, pending, previous)) {
            if (!f.exists()) continue
            val bytes = f.readBytes()
            if (codec.loadBrain(bytes)) {
                if (f === pending && !pending.renameTo(current)) return BrainLoad.FAILED
                return if (f === previous) BrainLoad.RECOVERED else BrainLoad.LOADED
            }
            // Blame the file only if a fresh engine rejects it as well.
            if (!codec.isOpen || verify(bytes)) return BrainLoad.FAILED
            if (f === pending) {
                pending.delete()
            } else {
                if (!setAside(f)) return BrainLoad.FAILED
                lost = true
                if (!isOtherFormat(bytes)) damaged = true
            }
        }
        if (lost) onLost()
        return if (damaged) BrainLoad.DAMAGED else BrainLoad.NO_FILE
    }

    private fun write(bytes: ByteArray): Boolean = try {
        val existing = if (current.exists()) current.readBytes() else null
        if (existing == null || !existing.contentEquals(bytes)) {
            FileOutputStream(pending).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            if (!verify(pending.readBytes())) throw IOException("written file does not load")
            // Only a good version may replace the .bak.
            if (existing != null) {
                val kept = if (verify(existing)) current.renameTo(previous) else setAside(current)
                if (!kept) throw IOException("could not keep the previous version")
            }
            if (!pending.renameTo(current)) throw IOException("could not rename")
            syncDir()
            revision.incrementAndGet()
        }
        true
    } catch (e: IOException) {
        Log.w(TAG, "Could not save the brain", e)
        // Without a current file the .tmp may be the only new copy; the next load picks it up.
        if (current.exists()) pending.delete()
        false
    }

    private fun setAside(f: File): Boolean {
        val target = (0 until MAX_DAMAGED).map { i ->
            File(dir, if (i == 0) "$FILE_NAME.corrupt" else "$FILE_NAME.corrupt.$i")
        }.let { names -> names.firstOrNull { !it.exists() } ?: names.last() }
        Log.w(TAG, "Setting unreadable ${f.name} aside as ${target.name}")
        return f.renameTo(target)
    }

    /** Makes the renames survive a power loss. Not every file system allows it. */
    private fun syncDir() {
        runCatching { FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) } }
    }

    companion object {
        private const val TAG = "FluxKeyBrain"
        private const val FILE_NAME = "brain.flb"
        private const val NOT_LOADED = -1L

        /** The format the engine writes, `FLB_MAGIC` in the core, and the one of version 1.10, which it also reads. */
        internal const val FORMAT = "FLB8"
        private const val FORMAT_1_10 = "FLB7"

        /** True for a file of a FluxKey with another format. Nothing is wrong with it, but it does not load. */
        private fun isOtherFormat(bytes: ByteArray): Boolean {
            val header = String(bytes, 0, minOf(bytes.size, FORMAT.length), Charsets.ISO_8859_1)
            return header != FORMAT && header != FORMAT_1_10 && Regex("FLB[0-9]").matches(header)
        }

        private const val MAX_DAMAGED = 4

        /** Far above any real brain; keeps a wrongly picked video from exhausting memory. */
        internal const val MAX_BYTES = 32 * 1024 * 1024

        @Volatile private var instance: BrainStore? = null

        fun get(context: Context): BrainStore = instance ?: synchronized(this) {
            instance ?: run {
                val app = context.applicationContext
                val snippets = BackupSnippets(FluxPrefs(app))
                BrainStore(
                    app.filesDir,
                    verify = { bytes -> NativeEngine().use { it.loadBrain(bytes) } },
                    onImported = {
                        snippets.restore(it)
                        AutoBackup.onWordsBack(app)
                    },
                    forExport = snippets::embed,
                    onLost = { AutoBackup.onWordsLost(app) },
                )
            }.also { instance = it }
        }

        /** Null if there is more. */
        internal fun readAtMost(input: InputStream, max: Int): ByteArray? {
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) return out.toByteArray()
                if (out.size() + n > max) return null
                out.write(buf, 0, n)
            }
        }
    }
}
