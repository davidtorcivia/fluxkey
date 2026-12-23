package dev.fluxkey.ime

import android.os.Looper
import org.junit.Assert.assertTrue
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin

/** Gives the sound that a test puts in, and makes the reader wait for more. */
internal class FakeMicrophone : Microphone {
    private val sound = LinkedBlockingQueue<Short>()
    private var phase = 0

    /** The next [start] fails. */
    var isTaken = false

    /** What [read] returns once the sound is used up, instead of waiting. */
    @Volatile var error: Int? = null
    @Volatile var isOn = false
    @Volatile var starts = 0

    // In samples, to know when the reader has had everything and waits.
    @Volatile private var added = 0
    private var given = 0
    @Volatile private var waitsAt = -1
    val isWaiting get() = waitsAt == added

    private fun add(ms: Int, sample: (Int) -> Int) {
        added += ms * 16
        repeat(ms * 16) { sound.add(sample(it).toShort()) }
    }

    fun speak(ms: Int, loudness: Int = 8000) = add(ms) { (loudness * sin(2 * PI * 220 * phase++ / 16000)).toInt() }

    /** A recording. */
    fun play(recording: ShortArray) = add(recording.size / 16) { recording[it].toInt() }

    /** A quiet room. */
    fun silence(ms: Int) = add(ms) { it % 7 - 3 }

    /** What Android gives while another app has the microphone. */
    fun zeros(ms: Int) = add(ms) { 0 }

    override fun start() {
        starts++
        check(!isTaken)
        isOn = true
    }

    override fun read(into: ShortArray, offset: Int, count: Int): Int {
        for (i in 0 until count) {
            var next = sound.poll()
            while (next == null) {
                error?.let { return it }
                waitsAt = given
                // Real ones return zeros or nothing when they are off. This one must not outlive the test.
                if (!isOn) return -1
                next = sound.poll(5, TimeUnit.MILLISECONDS)
            }
            given++
            into[offset + i] = next
        }
        return count
    }

    override fun stop() {
        isOn = false
    }
}

/** Says what the test tells it to. */
internal class FakeSpeechEngine : SpeechEngine {
    @Volatile var live = ""
    @Volatile var final = ""
    @Volatile var onOpen: () -> Unit = {}
    @Volatile var onPush: () -> Unit = {}
    @Volatile var onFinish: () -> Unit = {}
    val calls: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())
    val threads: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())

    /** In the dictation that is going on. */
    @Volatile var samples = 0

    private fun note(call: String) {
        threads += Thread.currentThread().name
        if (calls.lastOrNull() != call) calls += call
    }

    override fun open() {
        note("open")
        onOpen()
    }

    override fun push(samples: ShortArray): String {
        note("push")
        onPush()
        this.samples += samples.size
        return live
    }

    override fun finish(): String {
        note("finish")
        onFinish()
        samples = 0
        return final
    }

    override fun cancel() {
        note("cancel")
        samples = 0
    }

    override fun close() {
        note("close")
        samples = 0
    }
}

/** Lets the other threads work until [condition] holds. */
internal fun await(what: String, seconds: Int = 10, condition: () -> Boolean) {
    val until = System.nanoTime() + seconds * 1_000_000_000L
    while (true) {
        shadowOf(Looper.getMainLooper()).idle()
        if (condition()) return
        assertTrue("still waiting for: $what", System.nanoTime() < until)
        Thread.sleep(2)
    }
}
