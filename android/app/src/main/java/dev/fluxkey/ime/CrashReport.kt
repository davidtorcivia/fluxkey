package dev.fluxkey.ime

import android.annotation.TargetApi
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Parcel
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Only here to be told of an exception that ends the process, wherever it comes from. */
class FluxKeyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val system = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            CrashReport.note(this, thread, e)
            system?.uncaughtException(thread, e)
        }
    }
}

/**
 * What the user can save and send after a crash.
 *
 * Nothing typed may get into it. An exception's message, the memory and the registers in the system's native trace and
 * the reason a process gave for aborting can all hold pieces of text, so of those only what is known to be harmless is
 * taken over. The rest is left out, not cleaned.
 */
internal object CrashReport {
    private const val DAY_MS = 24 * 3600_000L
    private const val REPORTED = "reported"
    private const val PANICS = "panics"
    private const val PANIC_AT = "panic_at"
    private const val PANIC_TIME = "panic_time"

    private fun stackFile(app: Context) = File(app.filesDir, "crash_stack.txt")

    // ---- Taking notes ----

    /** Runs in a process that is about to end, maybe because there is no memory left. */
    fun note(app: Context, thread: Thread, e: Throwable) = CrashGuard.orElse(Unit) {
        stackFile(app).writeText("${version(app)}, thread ${thread.name}\n${stackOf(e)}")
    }

    /** The class and the frames, without what the exception says about its values. */
    fun stackOf(e: Throwable): String = buildString {
        var cause: Throwable? = e
        for (depth in 0 until 5) {
            val c = cause ?: break
            if (depth > 0) append("Caused by: ")
            append(c.javaClass.name)
            if (isHarmless(c)) c.message?.let { append(": ").append(it) }
            append('\n')
            for (frame in c.stackTrace.take(50)) append("    at ").append(frame).append('\n')
            cause = c.cause
        }
    }

    /** The runtime makes up these messages from names in the code and from numbers. */
    private val HARMLESS = setOf(
        NullPointerException::class.java, ClassCastException::class.java, IndexOutOfBoundsException::class.java,
        ArrayIndexOutOfBoundsException::class.java, StringIndexOutOfBoundsException::class.java,
        UninitializedPropertyAccessException::class.java, UnsatisfiedLinkError::class.java, NoSuchMethodError::class.java,
        NoClassDefFoundError::class.java,
    )

    /** One that arrived from another app says what that app wanted. */
    private fun isHarmless(e: Throwable) =
        e.javaClass in HARMLESS && e.stackTrace.none { it.className == Parcel::class.java.name }

    private var panicsSeen = 0

    /** What the engine caught by itself. It counts from the start of the process. */
    @Synchronized fun notePanics(app: Context, stats: EngineStats): Unit = CrashGuard.orElse(Unit) {
        val new = stats.panics - panicsSeen
        if (new <= 0) return
        panicsSeen = stats.panics
        val store = CrashGuard.store(app)
        store.edit().putInt(PANICS, store.getInt(PANICS, 0) + new).putString(PANIC_AT, stats.panicAt)
            .putLong(PANIC_TIME, System.currentTimeMillis()).apply()
    }

    // ---- Offering it ----

    /** Whether something crashed lately that no saved report has. Asks the system, so not for the main thread. */
    fun isDue(app: Context): Boolean = CrashGuard.orElse(false) {
        val store = CrashGuard.store(app)
        val since = maxOf(store.getLong(REPORTED, 0L), System.currentTimeMillis() - 7 * DAY_MS)
        stackFile(app).lastModified() > since || store.getLong(PANIC_TIME, 0L) > since ||
            CrashGuard.exits(app).any { CrashGuard.isCrash(it) && it.timestamp > since }
    }

    /** The report of now is in the hands of the user. */
    fun saved(app: Context) =
        CrashGuard.store(app).edit().putLong(REPORTED, System.currentTimeMillis()).remove(PANICS).remove(PANIC_AT).apply()

    // ---- Writing it ----

    /** Each part on its own: the one that fails may be the one that explains the crash. */
    fun text(app: Context): String = buildString {
        part { append("FluxKey ${version(app)}, installed ${time(CrashGuard.updated(app))}\n") }
        part { append("Android ${Build.VERSION.RELEASE} (${Build.VERSION.SDK_INT}), ${Build.SUPPORTED_ABIS.firstOrNull()}\n") }
        part { append("${Build.MANUFACTURER} ${Build.MODEL}, ${Build.FINGERPRINT}\n") }
        part { append(settings(app)) }
        part {
            val store = CrashGuard.store(app)
            val n = store.getInt(PANICS, 0)
            append("Engine panics: $n")
            if (n > 0) append(", last ${time(store.getLong(PANIC_TIME, 0L))} at ${store.getString(PANIC_AT, "")}")
            append('\n')
        }
        part {
            val file = stackFile(app)
            if (file.exists()) append("\nException, ${time(file.lastModified())}\n${file.readText()}")
        }
        part { if (CrashGuard.knowsExits()) appendExits(app) }
    }

    private inline fun StringBuilder.part(write: StringBuilder.() -> Unit) {
        try {
            write()
        } catch (e: Throwable) {
            append("(failed: ${e.javaClass.name})\n")
        }
    }

    private fun settings(app: Context): String {
        val prefs = FluxPrefs(app)
        val model = ModelFile.installed(prefs)
        val guard = when (CrashGuard.level(app)) {
            CrashGuard.NO_MODEL -> "model off"
            CrashGuard.BASIC -> "basic settings"
            else -> "nothing off"
        }
        return "Crash guard: $guard\n" +
            "Model: " + (if (model == null) "none" else "${model.length()} bytes, ${prefs.modelCallMs} ms per check") +
            (if (prefs.modelBroken) ", broken" else "") + "\n" +
            "Voice typing: " + (if (!VoiceModel.isInstalled(app)) "none" else if (CrashGuard.speechAllowed(app)) "on" else "off") + "\n" +
            "Keyboard: height ${prefs.keyboardHeightDp}, lift ${prefs.bottomLiftDp}, theme ${prefs.themeId}, " +
            "pop ${prefs.colorPopId}, three rows ${prefs.minimal3Row}, hand ${prefs.oneHandedMode}\n"
    }

    @TargetApi(Build.VERSION_CODES.R)
    private fun StringBuilder.appendExits(app: Context) {
        val exits = CrashGuard.exits(app)
        val updated = CrashGuard.updated(app)
        append("\nHow earlier runs ended, newest first\n")
        for (exit in exits) {
            append("${time(exit.timestamp)}  ${nameOf(exit.reason)}, status ${exit.status}")
            if (exit.pss > 0) append(", ${exit.pss / 1024} MB")
            append(if (exit.timestamp < updated) ", before the update\n" else "\n")
        }
        // Android 11 has no trace of these.
        for (exit in exits.filter { it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE }.distinctBy { it.pid }.take(3)) {
            append("\nNative trace, ${time(exit.timestamp)}\n")
            part { append(exit.traceInputStream?.use { nativeTrace(it.readBytes()) } ?: "none\n") }
        }
    }

    @TargetApi(Build.VERSION_CODES.R)
    private fun nameOf(reason: Int) = when (reason) {
        ApplicationExitInfo.REASON_CRASH -> "exception"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
        ApplicationExitInfo.REASON_SIGNALED -> "signal"
        ApplicationExitInfo.REASON_ANR -> "not responding"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "low memory"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "failed to start"
        else -> "reason $reason"
    }

    private fun version(app: Context): String {
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        return "${info.versionName} (${info.longVersionCode})"
    }

    private fun time(ms: Long) = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date(ms))

    // ---- The native trace ----

    /**
     * The crashed thread, and those in our library. The README says how to find the functions. [bytes] is a `Tombstone`
     * of Android's `tombstone.proto`.
     */
    fun nativeTrace(bytes: ByteArray): String = buildString {
        val dump = Message(bytes)
        val crashed = dump.number(6)
        append("*** *** *** *** *** *** *** *** *** *** *** *** *** *** *** ***\n")
        dump.message(10)?.let { signal ->
            append("signal ${signal.number(1)} (${signal.text(2)}), code ${signal.number(3)} (${signal.text(4)})")
            // Any other address could be text that was taken for one.
            if (signal.number(8) == 1L && signal.number(9) in 0..0xFFFF) append(", fault addr 0x%x".format(Locale.US, signal.number(9)))
            append('\n')
        }
        dump.text(14).takeIf { it.isNotEmpty() }?.let { append("Abort message: '${abortReason(it)}'\n") }
        for (cause in dump.messages(15)) append("Cause: ${cause.text(1)}\n")
        for ((id, thread) in dump.messages(16).mapNotNull { e -> e.message(2)?.let { e.number(1) to it } }.sortedBy { it.first != crashed }) {
            val frames = thread.messages(4)
            if (id != crashed && frames.none { "libfluxkey" in it.text(6) }) continue
            append("\ntid: $id, name: ${thread.text(2)}${if (id == crashed) ", crashed" else ""}\n")
            frames.take(64).forEachIndexed { i, f ->
                append("    #%02d pc %016x  %s".format(Locale.US, i, f.number(1), f.text(6)))
                if (f.number(7) != 0L) append(" (offset 0x%x)".format(Locale.US, f.number(7)))
                if (f.text(4).isNotEmpty()) append(" (${f.text(4)}+${f.number(5)})")
                if (f.text(8).isNotEmpty()) append(" (BuildId: ${f.text(8)})")
                append('\n')
            }
        }
    }

    /** The checks of the C library name themselves. The runtime's quote strings and exceptions. */
    private fun abortReason(message: String): String {
        val line = message.lineSequence().first()
        return if (line.startsWith("FORTIFY: ") || line.startsWith("Scudo ERROR: ")) line else "left out"
    }

    /** A protocol buffer message. A field that is absent or of another type is 0 or empty. */
    private class Message(private val buffer: ByteBuffer) {
        constructor(bytes: ByteArray) : this(ByteBuffer.wrap(bytes))

        private val fields = ArrayList<Pair<Int, Any>>()

        init {
            buffer.order(ByteOrder.LITTLE_ENDIAN)
            while (buffer.hasRemaining()) {
                val key = varint()
                val value: Any = when ((key and 7).toInt()) {
                    0 -> varint()
                    1 -> buffer.getLong()
                    2 -> {
                        val size = varint().toInt()
                        buffer.slice().apply { limit(size) }.also { buffer.position(buffer.position() + size) }
                    }
                    5 -> buffer.getInt().toLong()
                    else -> throw IllegalStateException()
                }
                fields.add((key ushr 3).toInt() to value)
            }
        }

        private fun varint(): Long {
            var value = 0L
            var shift = 0
            while (true) {
                val b = buffer.get().toLong()
                value = value or ((b and 0x7F) shl shift)
                if (b >= 0) return value
                shift += 7
            }
        }

        private inline fun <reified T> all(field: Int) = fields.filter { it.first == field }.mapNotNull { it.second as? T }
        fun number(field: Int): Long = all<Long>(field).lastOrNull() ?: 0L
        fun text(field: Int): String =
            all<ByteBuffer>(field).lastOrNull()?.duplicate()?.let { b -> ByteArray(b.remaining()).also(b::get) }?.decodeToString().orEmpty()
        fun messages(field: Int): List<Message> = all<ByteBuffer>(field).map { Message(it.duplicate()) }
        fun message(field: Int): Message? = messages(field).lastOrNull()
    }
}
