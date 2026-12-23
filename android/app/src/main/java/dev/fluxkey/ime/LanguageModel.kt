package dev.fluxkey.ime

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

/**
 * The installed model file. The keyboard and the settings share a process, and loading a file that is not packed yet
 * writes it anew, so whoever loads, replaces or deletes it holds the lock.
 *
 * The engine reads it where it is, so it must never be written over, only renamed over or deleted. A mapped file that
 * gets shorter ends the process.
 */
internal object ModelFile {
    private const val NAME = "semantic_lm.gguf"
    /** What has to stay free. */
    const val SPACE_MARGIN = 8L * 1024 * 1024
    private var cleaned = false

    fun installed(prefs: FluxPrefs): File? =
        prefs.ggufModelPath.takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.exists() }

    /** For a file on its way to [install]. [NativeEngine.loadGgufFile] can leave another one next to it. */
    fun temporary(app: Context, purpose: String): File {
        cleanUpOnce(app)
        return File(app.filesDir, "$NAME.$purpose")
    }

    /**
     * Makes [from] the installed model if it runs on this phone, which is what the result says. It is packed while it is
     * tried, so the keyboard finds it ready. [from] is gone afterwards.
     */
    fun install(app: Context, from: File): Boolean = try {
        // A model that crashes takes the settings with it.
        if (!CrashGuard.modelAllowed(app)) throw IOException("the language model is off after a crash")
        // Tried before it replaces a model that works.
        CrashGuard.tryingModel(app) { NativeEngine().use { load(it, from) } } && synchronized(this) {
            val dest = File(app.filesDir, NAME)
            if (!from.renameTo(dest)) throw IOException("could not move the file into place")
            FluxPrefs(app).ggufModelPath = dest.path
            true
        }
    } finally {
        from.delete()
    }

    /** Deletes the file unless another one was installed since the setting was cleared. */
    @Synchronized fun deleteUnused(app: Context) {
        if (FluxPrefs(app).ggufModelPath.isEmpty()) File(app.filesDir, NAME).delete()
    }

    private fun load(engine: NativeEngine, file: File) =
        engine.loadGgufFile(file.path, mayPack = file.usableSpace > file.length() + SPACE_MARGIN) > 0

    /** Gives [engine] the installed model or none, and returns the [FluxPrefs.ggufImportGen] this is right for. */
    @Synchronized fun loadInto(engine: NativeEngine, app: Context, prefs: FluxPrefs): Long {
        cleanUpOnce(app)
        // Read first: if the setting changes meanwhile, the result is out of date and not wrong.
        val gen = prefs.ggufImportGen
        val file = installed(prefs)?.takeIf { CrashGuard.modelAllowed(app) }
        val loaded = file != null && load(engine, file)
        if (!loaded) engine.unloadGguf()
        // A closed engine says nothing about the file.
        if (!engine.isOpen) return gen
        val broken = file != null && !loaded
        if (broken != prefs.modelBroken && gen == prefs.ggufImportGen) prefs.modelBroken = broken
        return gen
    }

    /** Before the first use, when nothing can be on its way yet. */
    @Synchronized private fun cleanUpOnce(app: Context) {
        if (!cleaned) cleanUp(app)
        cleaned = true
    }

    /** Deletes what a killed process left behind. */
    internal fun cleanUp(app: Context) {
        val keep = installed(FluxPrefs(app))
        app.filesDir.listFiles { f -> f.name.startsWith("semantic_lm") && f != keep }?.forEach { it.delete() }
    }
}

/**
 * The model in the keyboard's engine: there from the first time the keyboard is shown until the system runs short of
 * memory. Called on the main thread, and nothing here makes it wait.
 */
internal class LanguageModel(
    private val app: Context,
    private val prefs: FluxPrefs,
    private val engine: NativeEngine,
    /** On the main thread, each time a model was wanted and [CrashGuard] was asked about it. */
    private val onChecked: () -> Unit = {},
) {
    // Not the thread that saves: loading takes long, and so does waiting for a prediction.
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var wanted = false
    @Volatile private var asked = 0

    /** The [FluxPrefs.ggufImportGen] the engine is up to date with. Only touched on [executor]. */
    private var loaded = NOT_LOADED

    fun onKeyboardShown() {
        wanted = true
        sync()
    }

    /** Until the keyboard is shown again. */
    fun free() {
        wanted = false
        sync()
    }

    /** Each change is followed by a run of this, and it looks at how things are by then. */
    private fun sync() = execute {
        if (!wanted) {
            if (loaded != NOT_LOADED) engine.unloadGguf()
            loaded = NOT_LOADED
        } else if (loaded != prefs.ggufImportGen) {
            loaded = ModelFile.loadInto(engine, app, prefs)
            main.post(onChecked)
        }
    }

    /** Remembers for the settings how fast the model is here. */
    fun onKeyboardHidden() = execute {
        val stats = engine.stats()
        CrashReport.notePanics(app, stats)
        val ms = stats.modelCallMs
        if (ms > 0f && ms != prefs.modelCallMs && loaded == prefs.ggufImportGen) prefs.modelCallMs = ms
    }

    /** Calls [then] with the word that probably comes next, if the model has one in time and nobody asked again. */
    fun nextWord(then: (String) -> Unit) {
        val ask = ++asked
        val deadline = SystemClock.uptimeMillis() + NEXT_WORD_WAIT_MS
        execute {
            val left = deadline - SystemClock.uptimeMillis()
            if (ask != asked || left <= 0) return@execute
            val word = engine.nextWord(left.toInt()) ?: return@execute
            main.post { if (ask == asked) then(word) }
        }
    }

    /** Closes the engine too, because that has to wait for the calls that run here. */
    fun close() {
        wanted = false
        asked++
        execute { engine.close() }
        executor.shutdown()
    }

    private fun execute(job: () -> Unit) {
        if (!executor.isShutdown) executor.execute { runCatching(job) }
    }

    private companion object {
        const val NOT_LOADED = -1L
        const val NEXT_WORD_WAIT_MS = 600L
    }
}
