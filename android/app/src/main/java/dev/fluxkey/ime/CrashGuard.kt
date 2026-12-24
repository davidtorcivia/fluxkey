package dev.fluxkey.ime

import android.annotation.TargetApi
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream

/**
 * A keyboard that dies each time it opens leaves no way to type. After two crashes close together it goes without the
 * language model. If it still dies while it opens, it also goes without the user's settings and words, which stay on
 * disk untouched. An update puts everything back, and so does the user with [tryAgain].
 *
 * One of the two crashes may have been in the settings, which share the process. Then the model is off for no reason
 * until the user reads the notice, which is better than a keyboard that does not come back.
 *
 * The guard itself must never be what fails: whatever goes wrong in here, the keyboard starts as if there was no guard.
 */
internal object CrashGuard {
    const val NORMAL = 0
    const val NO_MODEL = 1
    /** Default settings, no learned words and no model. */
    const val BASIC = 2

    private const val LIMIT = 2
    private const val WINDOW_MS = 10 * 60_000L
    /** A keyboard that was shown for this long has opened. */
    private const val SETTLED_MS = 10_000L

    /** Whether the keyboard in this process runs in [BASIC]. */
    @Volatile var basic = false
        private set

    private val openings = Unfinished("opening")
    private val trials = Unfinished("model_trial")
    private var shown = false
    private var opening = false
    private var hasKeyFailed = false
    private val main = Handler(Looper.getMainLooper())

    // ---- The keyboard ----

    /** On the main thread, before anything reads the settings. Asks the system only if opening went wrong twice. */
    fun onKeyboardCreated(app: Context) = orElse(Unit) {
        val failed = openings.count(app)
        if (failed >= LIMIT && level(app) != BASIC) {
            val crashes = repeatedCrashes(app, store(app).getLong(OPENED, 0L))
            if (!knowsExits() || crashes.isNotEmpty()) {
                // The model is native code, so if it was only exceptions it is not to blame.
                val maybeModel = level(app) == NORMAL && ModelFile.installed(FluxPrefs(app)) != null &&
                    (!knowsExits() || crashes.any { it.reason != ApplicationExitInfo.REASON_CRASH })
                trip(app, if (maybeModel) NO_MODEL else BASIC)
            }
        }
        basic = level(app) == BASIC
        shown = false
        opening = false
        // Android 10 does not say whether a keyboard that was never shown crashed or was only cleared away.
        if (knowsExits()) openings.begin(app)
    }

    /** Everything is loaded. Until the keyboard is about to be shown, a crash is one of the settings. */
    fun onKeyboardLoaded(app: Context) = orElse(Unit) {
        if (!opening) openings.takeBack(app)
    }

    /** Before the view is made. */
    fun onKeyboardOpening(app: Context) = orElse(Unit) {
        opening = true
        if (!shown && knowsExits()) openings.begin(app)
    }

    fun onKeyboardShown(app: Context): Unit = orElse(Unit) {
        if (shown) return
        shown = true
        opening = true
        openings.begin(app)
        main.postDelayed({ onKeyboardUsed(app) }, openings, SETTLED_MS)
    }

    /** It has opened, or the user would not get to do anything with it. */
    fun onKeyboardUsed(app: Context) = orElse(Unit) {
        openings.end(app)
        store(app).edit().putLong(OPENED, System.currentTimeMillis()).apply()
    }

    /** What a real key or a swipe on the keys was to do has failed. The app gets the key, so the user can still type. */
    fun onKeyFailed(app: Context, e: Exception): Unit = orElse(Unit) {
        // Once is enough to look for it, and writing takes time that the next keys need.
        if (hasKeyFailed) return
        hasKeyFailed = true
        CrashReport.note(app, Thread.currentThread(), e)
    }

    fun onKeyboardDestroyed(app: Context) = orElse(Unit) {
        main.removeCallbacksAndMessages(openings)
        openings.takeBack(app)
    }

    // ---- The model ----

    /** To ask before each load of a model. Not for the main thread. */
    fun modelAllowed(app: Context): Boolean = orElse(true) {
        val tooMany = level(app) == NORMAL && if (knowsExits()) repeatedCrashes(app).any { it.reason != ApplicationExitInfo.REASON_CRASH } else trials.count(app) >= LIMIT
        if (tooMany) trip(app, NO_MODEL)
        level(app) == NORMAL
    }

    /** Around the first run of a new file in the settings, which [onKeyboardCreated] knows nothing about. */
    fun <T> tryingModel(app: Context, run: () -> T): T {
        if (knowsExits()) return run()
        orElse(Unit) { trials.begin(app) }
        try {
            return run()
        } finally {
            orElse(Unit) { trials.end(app) }
        }
    }

    // ---- Dictation ----

    /** A crash from here to [onSpeechIdle] counts against dictation and nothing else. Not for the main thread. */
    fun onSpeechBusy(app: Context) = orElse(Unit) {
        val busy = speaking(app)
        if (me !in busy) store(app).edit().putStringSet(SPEAKING, busy + me).commit()
    }

    fun onSpeechIdle(app: Context) = orElse(Unit) {
        val busy = speaking(app)
        if (me in busy) store(app).edit().putStringSet(SPEAKING, busy - me).commit()
    }

    /** False after two crashes, until an update or [trySpeechAgain]. */
    fun speechAllowed(app: Context): Boolean = orElse(true) {
        val ended = speaking(app) - me
        if (ended.size >= LIMIT) {
            // Not all of them have to be crashes.
            val crashed = if (!knowsExits()) ended else crashes(app).map { "${it.pid}" }.intersect(ended)
            if (crashed.size >= LIMIT) switchSpeech(app, off = updated(app))
            else store(app).edit().putStringSet(SPEAKING, speaking(app) - ended + crashed).apply()
        }
        val off = store(app).getLong(SPEECH_OFF, 0L)
        off == 0L || off != updated(app)
    }

    fun trySpeechAgain(app: Context) = orElse(Unit) { switchSpeech(app, off = 0L) }

    private fun switchSpeech(app: Context, off: Long) {
        store(app).edit().putLong(SPEECH_OFF, off).putLong(SINCE, System.currentTimeMillis()).remove(SPEAKING).commit()
    }

    private val me get() = "${Process.myPid()}"

    /** The processes that were at it when they ended, and this one if it is. */
    private fun speaking(app: Context): Set<String> = store(app).getStringSet(SPEAKING, null).orEmpty()

    // ---- What is off ----

    fun level(app: Context): Int = orElse(NORMAL) {
        val store = store(app)
        val level = store.getInt(LEVEL, NORMAL)
        // Only for the version that crashed.
        if (level != NORMAL && store.getLong(VERSION, 0L) == updated(app)) level else NORMAL
    }

    /** What to tell the user about it, once. */
    fun notice(app: Context): String? = orElse(null) {
        val level = level(app)
        if (level == NORMAL || store(app).getBoolean(TOLD, false)) return null
        store(app).edit().putBoolean(TOLD, true).apply()
        if (level == BASIC) "Basic settings after a crash" else "Language model off after a crash"
    }

    /** Everything on again, until it crashes twice more. */
    fun tryAgain(app: Context) = orElse(Unit) {
        set(app, NORMAL)
        openings.end(app)
        trials.end(app)
        // Takes effect at once, without a new process: a model counts as another one now.
        FluxPrefs(app).run { if (ggufModelPath.isNotEmpty()) ggufModelPath = ggufModelPath }
    }

    private fun trip(app: Context, level: Int) {
        set(app, level)
        openings.end(app)
        trials.end(app)
    }

    @Synchronized private fun set(app: Context, level: Int) {
        if (level == BASIC) app.getSharedPreferences(BASIC_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        store(app).edit()
            .putInt(LEVEL, level).putLong(VERSION, updated(app)).putLong(SINCE, System.currentTimeMillis()).remove(TOLD)
            // The process may not live long enough for `apply`.
            .commit()
        basic = level == BASIC
    }

    /** The crashes of this version, if two of them were close together. Those that had consequences no longer count. */
    private fun repeatedCrashes(app: Context, after: Long = 0L): List<ApplicationExitInfo> {
        val speaking = speaking(app)
        val crashes = crashes(app).filter { it.timestamp > after && "${it.pid}" !in speaking }
        val repeated = crashes.zipWithNext().any { (first, second) -> second.timestamp - first.timestamp <= WINDOW_MS }
        return if (repeated) crashes else emptyList()
    }

    /** All of them, the oldest first. */
    private fun crashes(app: Context): List<ApplicationExitInfo> {
        val since = maxOf(updated(app), store(app).getLong(SINCE, 0L))
        // For a while the system lists a native crash twice: once from when it heard of it, once from the end of the process.
        return exits(app).filter { isCrash(it) && it.timestamp > since }.distinctBy { it.pid }.sortedBy { it.timestamp }
    }

    // ---- How earlier processes ended ----

    fun knowsExits() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    /** Newest first. Takes a call to the system. */
    fun exits(app: Context): List<ApplicationExitInfo> = if (!knowsExits()) emptyList() else
        app.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 16)

    /** Not when the system wanted the memory or lost its patience: that says little about the next start. */
    @TargetApi(Build.VERSION_CODES.R)
    fun isCrash(exit: ApplicationExitInfo) = when (exit.reason) {
        ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE -> true
        // A native crash that the system failed to look into.
        ApplicationExitInfo.REASON_SIGNALED -> exit.status in CRASH_SIGNALS
        else -> false
    }

    private val CRASH_SIGNALS = setOf(OsConstants.SIGABRT, OsConstants.SIGBUS, OsConstants.SIGFPE, OsConstants.SIGILL, OsConstants.SIGSEGV)

    fun updated(app: Context): Long = app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime

    fun store(app: Context): SharedPreferences = app.getSharedPreferences("crash_guard", Context.MODE_PRIVATE)

    inline fun <T> orElse(default: T, block: () -> T): T = try {
        block()
    } catch (_: Throwable) {
        default
    }

    /**
     * A file with one byte for each process that began something and did not get to the end of it. Not synced: it has to
     * outlive the process and not the system.
     */
    private class Unfinished(private val name: String) {
        /** This process is one of them. */
        private var counted = false

        private fun file(app: Context) = File(app.filesDir, "unfinished_$name")

        /** Without this process. */
        fun count(app: Context): Int = (file(app).length().toInt() - if (counted) 1 else 0).coerceAtLeast(0)

        fun begin(app: Context) {
            if (counted) return
            FileOutputStream(file(app), true).use { it.write(1) }
            counted = true
        }

        /** This process says nothing about it. The ones before still do. */
        fun takeBack(app: Context) {
            if (!counted) return
            val others = count(app)
            if (others == 0) file(app).delete() else file(app).writeBytes(ByteArray(others))
            counted = false
        }

        fun end(app: Context) {
            file(app).delete()
            counted = false
        }
    }

    const val BASIC_PREFS = "basic_prefs"
    private const val LEVEL = "level"
    private const val VERSION = "version"
    private const val SINCE = "since"
    private const val OPENED = "opened"
    private const val TOLD = "told"
    private const val SPEAKING = "speaking"
    private const val SPEECH_OFF = "speech_off"
}
