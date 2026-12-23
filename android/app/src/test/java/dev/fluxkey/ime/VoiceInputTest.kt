package dev.fluxkey.ime

import android.os.Looper
import dev.fluxkey.ime.VoiceInput.Problem
import dev.fluxkey.ime.VoiceInput.State
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.Duration
import java.util.concurrent.CountDownLatch

@RunWith(RobolectricTestRunner::class)
class VoiceInputTest {
    private val events = ArrayList<String>()
    private var loudest = 0f
    private var mic = FakeMicrophone()
    private var engine = FakeSpeechEngine()
    private val blocked = CountDownLatch(1)
    private val voice = VoiceInput({ mic }, object : VoiceInput.Listener {
        override fun onVoiceState(state: State) { events += state.name }
        override fun onVoiceLevel(level: Float) { loudest = maxOf(loudest, level) }
        override fun onVoiceText(text: String) { events += "live $text" }
        override fun onVoiceEnd(text: String, problem: Problem?) { events += "end $text" + (problem?.let { " $it" } ?: "") }
    })

    private val lastEvent get() = events.lastOrNull().orEmpty()

    private fun start() = voice.start { engine }

    private fun heard(ms: Int) = await("$ms ms of sound") { engine.samples >= ms * 16 }

    private fun ended() = await("the end") { voice.state == State.IDLE }

    /** Moves the clock on, as if nothing came from the other threads. */
    private fun pass(ms: Long) = repeat((ms / 500).toInt()) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500)) }

    @After fun tearDown() {
        blocked.countDown()
        voice.close()
        mic.isOn = false
    }

    @Test fun `what is said is shown and then final`() {
        start()
        engine.live = "hello"
        mic.speak(600)
        heard(600)
        engine.live = "hello  there..."
        mic.speak(200)
        heard(800)
        engine.final = " Hello there. "
        voice.finish()
        mic.silence(300)
        ended()
        assertEquals(
            listOf("LOADING", "LISTENING", "live hello", "live hello there", "FINISHING", "end Hello there."), events,
        )
        assertTrue(loudest > 0.5f)
        assertFalse(mic.isOn)
        assertEquals(setOf("voice"), engine.threads.toSet())
    }

    @Test fun `nothing is lost while the engine loads`() {
        engine.onOpen = { blocked.await() }
        engine.live = "all of it"
        start()
        mic.speak(2500)
        await("the microphone") { mic.isWaiting }
        assertEquals(listOf("LOADING"), events)
        blocked.countDown()
        heard(2500)
        await("the text") { lastEvent == "live all of it" }
    }

    @Test fun `the sound right after Done still counts`() {
        start()
        mic.speak(500)
        heard(500)
        engine.onFinish = { engine.final = "${engine.samples / 16}" }
        voice.finish()
        mic.speak(1000)
        ended()
        assertTrue(lastEvent, lastEvent.removePrefix("end ").toInt() in 700..800)
    }

    @Test fun `three seconds of silence after speech are the end`() {
        engine.final = "So."
        start()
        mic.silence(5000)
        mic.speak(500)
        mic.silence(2500)
        mic.speak(500)
        mic.silence(2800)
        await("the microphone") { mic.isWaiting }
        heard(11300)
        assertEquals(State.LISTENING, voice.state)
        mic.silence(1000)
        ended()
        assertEquals("end So.", lastEvent)
    }

    @Test fun `without a word it gives up`() {
        start()
        mic.silence(7500)
        heard(7500)
        assertEquals(State.LISTENING, voice.state)
        mic.silence(1000)
        ended()
        assertEquals("end  NOTHING_HEARD", lastEvent)
    }

    @Test fun `a cough before the first word leaves the time to think`() {
        start()
        mic.silence(500)
        mic.speak(400)
        mic.silence(6800)
        await("the microphone") { mic.isWaiting }
        heard(7700)
        assertEquals(State.LISTENING, voice.state)
        mic.silence(1000)
        ended()
        assertEquals("end  NOTHING_HEARD", lastEvent)
        // Shortly before the end of that time it can be the first word.
        mic = FakeMicrophone()
        engine.samples = 0
        start()
        mic.silence(7500)
        mic.speak(400)
        mic.silence(2500)
        await("the microphone") { mic.isWaiting }
        heard(10_400)
        assertEquals(State.LISTENING, voice.state)
    }

    @Test fun `steady noise is not speech`() {
        start()
        mic.speak(20_000, loudness = 1500)
        ended()
        assertEquals("end  NOTHING_HEARD", lastEvent)
    }

    @Test fun `it has a longest time`() {
        start()
        repeat(200) {
            mic.speak(700)
            mic.silence(300)
        }
        ended()
        assertEquals("FINISHING", events[events.size - 2])
        assertEquals(listOf("open", "push", "finish"), engine.calls.take(3))
        assertFalse(mic.isOn)
    }

    @Test fun `another app has the microphone`() {
        start()
        mic.zeros(1700)
        ended()
        assertEquals("end  MICROPHONE_IN_USE", lastEvent)

        mic = FakeMicrophone().apply { isTaken = true }
        start()
        ended()
        assertEquals("end  MICROPHONE_IN_USE", lastEvent)

        mic = FakeMicrophone().apply { error = -6 }
        start()
        ended()
        assertEquals("end  MICROPHONE_IN_USE", lastEvent)
    }

    @Test fun `what was said before another app took the microphone stays`() {
        engine.live = "the first half"
        engine.final = "The first half."
        start()
        mic.speak(1000)
        mic.zeros(1700)
        ended()
        assertEquals("end The first half. MICROPHONE_IN_USE", lastEvent)
    }

    @Test fun `a microphone that says nothing at all`() {
        start()
        await("the engine") { voice.state == State.LISTENING }
        pass(5000)
        ended()
        assertEquals("end  MICROPHONE_IN_USE", lastEvent)
    }

    @Test fun `cancel ends at once and the engine can go on`() {
        engine.live = "no"
        start()
        mic.speak(500)
        await("the text") { lastEvent == "live no" }
        assertEquals("no", voice.stop())
        assertEquals(State.IDLE, voice.state)
        events.clear()
        mic = FakeMicrophone()
        engine.live = "yes"
        start()
        mic.speak(500)
        await("the text") { lastEvent == "live yes" }
        assertEquals(listOf("LISTENING", "live yes"), events)
        assertEquals(listOf("open", "push", "cancel", "push"), engine.calls.toList())
    }

    @Test fun `an engine that throws ends only the dictation`() {
        for (step in listOf("create", "open", "push", "finish")) {
            events.clear()
            mic = FakeMicrophone()
            engine = FakeSpeechEngine().apply {
                live = "so far"
                if (step == "open") onOpen = { throw UnsatisfiedLinkError() }
                if (step == "finish") onFinish = { throw OutOfMemoryError() }
            }
            voice.start { if (step == "create") error("no model") else engine }
            mic.speak(400)
            if (step == "push" || step == "finish") await("the text") { lastEvent == "live so far" }
            if (step == "push") engine.onPush = { error("fault") }
            if (step == "finish") voice.finish()
            mic.speak(400)
            ended()
            val text = if (step == "push" || step == "finish") "so far" else ""
            assertEquals(step, "end $text ENGINE_FAILED", lastEvent)
            if (step != "create") await("the close") { engine.calls.last() == "close" }
        }
        // The next one is new.
        engine = FakeSpeechEngine().apply { live = "again" }
        mic = FakeMicrophone()
        start()
        mic.speak(400)
        await("the text") { lastEvent == "live again" }
    }

    @Test fun `an engine that never answers is given up`() {
        engine.live = "so far"
        engine.onFinish = { blocked.await() }
        start()
        mic.speak(500)
        await("the text") { lastEvent == "live so far" }
        voice.finish()
        mic.silence(500)
        await("the last call") { engine.calls.last() == "finish" }
        pass(7000)
        assertEquals(State.FINISHING, voice.state)
        pass(3000)
        ended()
        assertEquals("end so far ENGINE_FAILED", lastEvent)

        val old = engine
        engine = FakeSpeechEngine().apply { live = "new" }
        mic = FakeMicrophone()
        start()
        mic.speak(500)
        await("the text") { lastEvent == "live new" }
        blocked.countDown()
        await("the close") { old.calls.last() == "close" }
        assertEquals("live new", lastEvent)
    }

    @Test fun `there are never many engines that do not answer`() {
        var made = 0
        repeat(4) {
            mic = FakeMicrophone()
            voice.start { FakeSpeechEngine().apply { onOpen = { made++; blocked.await() } } }
            if (it < 2) {
                await("the engine") { made == it + 1 }
                mic.speak(500)
                await("the microphone") { mic.isWaiting }
                pass(9000)
            }
            ended()
            assertEquals("end  ENGINE_FAILED", lastEvent)
        }
        assertEquals(2, made)
    }

    @Test fun `Done a second time takes what there is`() {
        engine.live = "so far"
        engine.onFinish = { blocked.await() }
        start()
        mic.speak(500)
        await("the text") { lastEvent == "live so far" }
        voice.finish()
        mic.silence(500)
        voice.finish()
        assertEquals("a double tap is one", State.FINISHING, voice.state)
        pass(2000)
        voice.finish()
        assertEquals("end so far", lastEvent)
    }

    @Test fun `a second start does nothing`() {
        start()
        start()
        engine.onFinish = { blocked.await() }
        mic.speak(500)
        heard(500)
        voice.finish()
        start()
        assertEquals(1, mic.starts)
        assertEquals(State.FINISHING, voice.state)
    }

    @Test fun `the memory comes back after a minute`() {
        start()
        mic.speak(300)
        heard(300)
        voice.free()
        voice.stop()
        await("the cancel") { engine.calls.last() == "cancel" }
        pass(59_000)
        assertEquals("cancel", engine.calls.last())
        pass(2_000)
        await("the close") { engine.calls.last() == "close" }
    }

    @Test fun `text without line breaks and without the dots at the end`() {
        assertEquals("one two", VoiceInput.tidy(" one\n two \u2026"))
        assertEquals("one... two", VoiceInput.tidy("one... two..."))
        assertEquals("One.", VoiceInput.tidy("One."))
        assertEquals("", VoiceInput.tidy("..."))
    }
}
