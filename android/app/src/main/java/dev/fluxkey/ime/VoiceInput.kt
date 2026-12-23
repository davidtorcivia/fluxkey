package dev.fluxkey.ime

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.log10

/**
 * Listens and has it written down. One thread records, another one belongs to the [SpeechEngine], and nothing here makes the
 * main thread wait. The sound is only ever in memory, and queued for as long as the engine loads.
 *
 * To be used from the main thread, where [listener] is called too.
 */
internal class VoiceInput(private val microphone: () -> Microphone, private val listener: Listener) {
    enum class State {
        IDLE,

        /** Listening already, but the engine is not ready. */
        LOADING,
        LISTENING,

        /** The microphone is off and the final text on its way. */
        FINISHING,
    }

    enum class Problem {
        MICROPHONE_IN_USE,
        NOTHING_HEARD,

        /** Neither the user nor a pause has ended it. */
        TOO_LONG,
        ENGINE_FAILED,
    }

    interface Listener {
        fun onVoiceState(state: State)

        /** How loud it is, from 0 to 1, about 20 times a second. */
        fun onVoiceLevel(level: Float)

        /** Everything said so far. It may still change. */
        fun onVoiceText(text: String)

        /** The final text, empty only if there is a [problem]. There can be both. */
        fun onVoiceEnd(text: String, problem: Problem?)
    }

    var state = State.IDLE
        private set(value) {
            if (field == value) return
            field = value
            if (value != State.IDLE) listener.onVoiceState(value)
        }

    private val main = Handler(Looper.getMainLooper())
    private var worker: Worker? = null
    private var session: Session? = null
    private var finishingSince = 0L

    /** Engines that were given up on and still have not come back. */
    private val stuck = mutableListOf<Worker>()

    private val freeSoon = Runnable { free() }
    private val watch = object : Runnable {
        override fun run() {
            val s = session ?: return
            main.postDelayed(this, 1000L)
            val now = SystemClock.uptimeMillis()
            val busySince = s.worker.busySince
            when {
                busySince != 0L && now - busySince > PATIENCE_MS -> {
                    // It is closed when it comes back, if ever.
                    s.worker.close()
                    stuck += s.worker
                    end(s, "", Problem.ENGINE_FAILED)
                }
                // The microphone does not even say that it is lost.
                s.isRecording && now - s.soundAt > DEAF_MS -> onRecorded(s, Problem.MICROPHONE_IN_USE)
            }
        }
    }

    /** Does nothing if there is a dictation already. */
    fun start(create: () -> SpeechEngine) {
        if (state != State.IDLE) return
        main.removeCallbacks(freeSoon)
        stuck.removeAll { it.busySince == 0L }
        if (stuck.size >= MAX_STUCK) {
            listener.onVoiceEnd("", Problem.ENGINE_FAILED)
            return
        }
        val w = worker?.takeUnless { it.isGone } ?: Worker(create).also { worker = it }
        val s = Session(w, microphone())
        session = s
        state = if (w.isOpen) State.LISTENING else State.LOADING
        w.run { main.post { if (session === s && state == State.LOADING) state = State.LISTENING } }
        Thread(s, "voice-mic").apply { isDaemon = true }.start()
        main.postDelayed(watch, 1000L)
    }

    /** The user has said everything. A second time, if it takes long: the text there is will do. */
    fun finish() {
        val s = session ?: return
        if (state != State.FINISHING) {
            finishing()
            s.isDone = true
        } else if (SystemClock.uptimeMillis() - finishingSince > HURRY_MS) {
            end(s, "", null)
        }
    }

    /** Ends at once and calls nobody. Returns the text so far. */
    fun stop(): String {
        val s = session ?: return ""
        drop(s)
        return s.text
    }

    /** Gives the memory back until the next [start]. */
    fun free() {
        if (session != null) return
        worker?.close()
        worker = null
    }

    fun close() {
        stop()
        main.removeCallbacksAndMessages(null)
        free()
    }

    private fun finishing() {
        finishingSince = SystemClock.uptimeMillis()
        state = State.FINISHING
    }

    /** On the main thread, when the microphone is off again. */
    private fun onRecorded(s: Session, problem: Problem?) {
        if (session !== s || !s.isRecording) return
        s.isRecording = false
        if (problem == Problem.MICROPHONE_IN_USE && !s.hasSound) {
            end(s, "", problem)
            return
        }
        if (state != State.FINISHING) finishing()
        s.worker.run { engine ->
            if (s.isDropped) return@run
            val text = tidy(engine.finish())
            main.post { end(s, text, problem) }
        }
    }

    /** On the main thread. The engine's last word may be less than what it said before. */
    private fun end(s: Session, final: String, problem: Problem?) {
        if (session !== s) return
        drop(s)
        val text = final.ifEmpty { s.text }
        listener.onVoiceEnd(text, problem ?: Problem.NOTHING_HEARD.takeIf { text.isEmpty() })
    }

    private fun drop(s: Session) {
        session = null
        s.isDropped = true
        main.removeCallbacks(watch)
        s.worker.run { it.cancel() }
        main.postDelayed(freeSoon, KEEP_MS)
        state = State.IDLE
    }

    /** An engine and its thread. */
    private inner class Worker(private val create: () -> SpeechEngine) {
        /** Takes no notice of jobs that come after the end. */
        private val executor = ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.SECONDS, LinkedBlockingQueue(),
            { Thread(it, "voice").apply { isDaemon = true } }, ThreadPoolExecutor.DiscardPolicy(),
        )

        /** Only touched on [executor]. */
        private var engine: SpeechEngine? = null
        @Volatile var isOpen = false
            private set
        @Volatile var isGone = false
            private set

        /** When the call began that has not returned yet, or 0. */
        @Volatile var busySince = 0L
            private set

        fun run(job: (SpeechEngine) -> Unit) {
            executor.execute {
                if (isGone) return@execute
                busySince = SystemClock.uptimeMillis()
                try {
                    val e = engine ?: create().also { engine = it }
                    if (!isOpen) e.open()
                    isOpen = true
                    job(e)
                } catch (_: Throwable) {
                    close()
                    main.post { session?.let { if (it.worker === this) end(it, "", Problem.ENGINE_FAILED) } }
                }
                busySince = 0L
            }
        }

        fun close() {
            isGone = true
            executor.execute(::closeEngine)
            executor.shutdown()
        }

        private fun closeEngine() {
            runCatching { engine?.close() }
            engine = null
        }
    }

    /** One dictation. Runs on the thread that records. */
    private inner class Session(val worker: Worker, private val microphone: Microphone) : Runnable {
        /** Nobody waits for it any more. */
        @Volatile var isDropped = false

        /** The user has pressed Done. */
        @Volatile var isDone = false

        /** Written on the main thread. */
        @Volatile var isRecording = true
        @Volatile var soundAt = SystemClock.uptimeMillis()

        /** Something else than zeros has come in. */
        @Volatile var hasSound = false

        /** The last live text. Only touched on the main thread. */
        var text = ""

        private val ears = Ears()
        private val waiting = AtomicInteger()

        /** In samples, like all times in [listen]. */
        @Volatile private var textAt = -1L

        override fun run() {
            val problem = try {
                microphone.start()
                listen()
            } catch (_: Throwable) {
                Problem.MICROPHONE_IN_USE
            }
            runCatching { microphone.stop() }
            main.post { onRecorded(this, problem) }
        }

        /** Until there is a reason to stop. Returns it if the user has to know. */
        private fun listen(): Problem? {
            var doneAt = Long.MAX_VALUE
            while (true) {
                val chunk = ShortArray(CHUNK)
                var n = 0
                while (n < CHUNK) {
                    val got = microphone.read(chunk, n, minOf(FRAME, CHUNK - n))
                    if (isDropped || !isRecording) return null
                    if (got > 0) {
                        soundAt = SystemClock.uptimeMillis()
                        val level = ears.hear(chunk, n, got)
                        if (ears.soundAt >= 0) hasSound = true
                        main.post { if (session === this && !isDone) listener.onVoiceLevel(level) }
                        n += got
                    }
                    // The last word is still on its way when the finger comes down.
                    if (isDone && doneAt == Long.MAX_VALUE) doneAt = ears.now + TAIL
                    val isLost = got <= 0 || ears.now - maxOf(ears.soundAt, 0) > DEAD
                    if (isLost || ears.now >= doneAt || ears.now >= LONGEST || isQuiet()) {
                        if (n > 0) push(chunk.copyOf(n))
                        return when {
                            isLost -> Problem.MICROPHONE_IN_USE
                            !isDone && ears.now >= LONGEST -> Problem.TOO_LONG
                            else -> null
                        }
                    }
                }
                push(chunk)
            }
        }

        private fun isQuiet(): Boolean {
            return when {
                // What was loud can have been a cough.
                textAt < 0 && ears.now <= PATIENCE_FOR_FIRST_WORD -> false
                ears.now - maxOf(ears.speechAt, textAt) > PAUSE -> true
                // A noisy place never gets quiet, but an engine that has caught up and writes nothing hears no words.
                else -> textAt >= 0 && waiting.get() <= 1 && ears.now - textAt > PAUSE_IN_NOISE
            }
        }

        private fun push(samples: ShortArray) {
            waiting.incrementAndGet()
            worker.run { engine ->
                waiting.decrementAndGet()
                if (isDropped) return@run
                val now = tidy(engine.push(samples))
                main.post { onText(now) }
            }
        }

        private fun onText(now: String) {
            if (session !== this || now == text) return
            text = now
            textAt = ears.now
            listener.onVoiceText(now)
        }
    }

    /** Tells speech from silence by how much louder it is than the quietest moments lately. Times are in samples. */
    private class Ears {
        @Volatile var now = 0L
            private set

        /** The last time there was anything but zeros, which is what Android gives when another app has the microphone. */
        var soundAt = -1L
            private set
        var speechAt = -1L
            private set
        private var floor = LOUDEST_FLOOR
        private var loudFrames = 0

        /** Returns how loud it is for the eye. */
        fun hear(samples: ShortArray, from: Int, count: Int): Float {
            var sum = 0.0
            for (i in from until from + count) sum += samples[i].toDouble() * samples[i]
            now += count
            if (sum > 0.0) soundAt = now
            val db = (10 * log10(sum / count / FULL_SCALE + 1e-9)).toFloat()
            floor = minOf(db, floor + FLOOR_RISE).coerceAtLeast(QUIETEST_FLOOR)
            // A knock on the phone is short.
            loudFrames = if (db > floor + SPEECH_DB) loudFrames + 1 else 0
            if (loudFrames >= 3) speechAt = now
            return ((db - floor - 5f) / 32f).coerceIn(0f, 1f)
        }

        private companion object {
            const val FULL_SCALE = 32768.0 * 32768.0
            const val QUIETEST_FLOOR = -62f
            const val LOUDEST_FLOOR = -45f

            /** Per frame, which is 3 dB a second. Between words it is quiet more often than that. */
            const val FLOOR_RISE = 0.15f
            const val SPEECH_DB = 10f
        }
    }

    companion object {
        /** Samples per second. */
        const val RATE = 16_000

        /** What the engine gets at a time: a tenth of a second. */
        const val CHUNK = RATE / 10
        private const val FRAME = CHUNK / 2

        const val PATIENCE_MS = 8_000L
        private const val HURRY_MS = 1_500L
        private const val DEAF_MS = 3_000L
        private const val KEEP_MS = 60_000L
        private const val MAX_STUCK = 2

        // In samples.
        private const val PAUSE = 3L * RATE
        private const val PAUSE_IN_NOISE = 10L * RATE
        private const val PATIENCE_FOR_FIRST_WORD = 8L * RATE
        private const val DEAD = 3L * RATE / 2
        private const val TAIL = 1L * RATE / 5
        private const val LONGEST = 3L * 60 * RATE

        private val SPACES = Regex("""\s+""")
        private val CUT_OFF = Regex("""\s*(?:\.{2,}|…)\s*$""")

        /** Without line breaks, which would run a command in a terminal, and without the dots of an engine that expected more. */
        internal fun tidy(text: String): String = text.replace(CUT_OFF, "").replace(SPACES, " ").trim()
    }
}
