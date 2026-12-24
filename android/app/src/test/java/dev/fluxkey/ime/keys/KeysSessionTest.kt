package dev.fluxkey.ime.keys

import android.Manifest
import android.content.res.Configuration
import android.os.SystemClock
import android.text.InputType
import android.view.inputmethod.EditorInfo
import dev.fluxkey.ime.CAP_SENTENCES
import dev.fluxkey.ime.CrashGuard
import dev.fluxkey.ime.FakeEditor
import dev.fluxkey.ime.FakeMicrophone
import dev.fluxkey.ime.FakeSpeechEngine
import dev.fluxkey.ime.FluxKeyImeService
import dev.fluxkey.ime.FluxPrefs
import dev.fluxkey.ime.NO_SUGGESTIONS
import dev.fluxkey.ime.ServiceRig
import dev.fluxkey.ime.SpeechEngine
import dev.fluxkey.ime.TEXT
import dev.fluxkey.ime.VoiceModel
import dev.fluxkey.ime.await
import dev.fluxkey.ime.field
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import kotlin.random.Random

/** Long sessions of everything, in any order. */
open class KeysSessionTest : ServiceRig() {
    private val keys = RealKeys({ ime }, { ed.takeIf { ime.currentInputStarted } })
    private val speech = FakeSpeechEngine()
    private var mic = FakeMicrophone()

    override fun startService(hasView: Boolean) {
        SpeechEngine.provider = { { speech } }
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        super.startService(hasView)
        ime.microphone = { mic }
        keys.forget()
        ime.haveKeys()
    }

    @After fun silence() {
        mic.isOn = false
        SpeechEngine.provider = VoiceModel::engine
    }

    private val openWord
        get() = FluxKeyImeService::class.java.getDeclaredField("activeRawWord").apply { isAccessible = true }.get(ime).toString()
    private val hasFailed
        get() = CrashGuard::class.java.getDeclaredField("hasKeyFailed").apply { isAccessible = true }.getBoolean(CrashGuard)

    private fun tap(key: String, gap: Long = 110) {
        keys.later(gap)
        keys.press(key)
    }

    @Test fun `text and engine agree whatever happens`() {
        FluxPrefs(app).putSnippet("adr", "1 Main Street")
        for (seed in 1..12) for (delay in listOf(5L, 330L)) session(seed, delay)
    }

    private fun session(seed: Int, delay: Long) {
        val random = Random(seed)
        val log = StringBuilder("seed $seed delay $delay: ")
        val reports = ArrayDeque<Pair<Long, () -> Unit>>()
        var editor: FakeEditor? = null
        var closed: Pair<FakeEditor, String>? = null

        fun report() {
            while (reports.isNotEmpty() && reports.first().first <= SystemClock.uptimeMillis()) reports.removeFirst().second()
        }

        fun step(name: String, act: () -> Unit) {
            report()
            log.append(name).append('|')
            val (from, to) = ed.selStart to ed.selEnd
            val before = ed.toString()
            act()
            assertFalse("$log", hasFailed)
            val word = openWord
            if (word.isNotEmpty()) {
                val shown = if (ed.composingStart >= 0) ed.buffer.substring(ed.composingStart, ed.composingEnd) else ""
                assertEquals("$log $before -> $ed", word, shown)
            }
            if (ed.toString() != before) {
                val now = intArrayOf(ed.selStart, ed.selEnd, ed.composingStart, ed.composingEnd)
                val seen = ed
                reports += SystemClock.uptimeMillis() + delay to {
                    if (seen === ed) ime.onUpdateSelection(from, to, now[0], now[1], now[2], now[3])
                }
            }
            closed?.let { (left, text) -> assertEquals("$log the field left before", text, left.buffer.toString()) }
        }

        fun letters(word: String) {
            for (c in word) step("$c") {
                tap("$c", random.nextLong(60, 200))
                assertEquals("$log $ed", c, ed.buffer[ed.selStart - 1].lowercaseChar())
            }
        }

        fun openField() {
            val old = editor
            reports.clear()
            val type = if (random.nextInt(4) == 0) TEXT else TEXT or CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            open(type, id = random.nextInt(1, 4))
            // Leaving it finishes the word there.
            closed = old?.let { it to it.buffer.toString() }
            editor = ed
        }
        openField()
        repeat(60) {
            when (random.nextInt(30)) {
                in 0..11 -> {
                    letters(WORDS.random(random))
                    if (random.nextInt(6) > 0) step("_") { tap(Keys.SPACE) }
                }
                12 -> step("_") { tap(Keys.SPACE) }
                13 -> {
                    val sign = ",.!?".random(random)
                    step("$sign") { tap(Keys.ALT); tap(keyOf("$sign")!!) }
                }
                14 -> {
                    val sign = "('-5/:)\"@#".random(random)
                    step("$sign") { tap(Keys.ALT); tap(keyOf("$sign")!!) }
                }
                15 -> step("back") { tap(Keys.BACK) }
                16 -> step("enter") { tap(Keys.ENTER) }
                in 17..18 -> Swipe.entries.random(random).let { step("$it") { keys.swipe(it) } }
                19 -> step("another") { keys.later(300); keys.chord(Keys.SYM, "n") }
                20 -> step("line") {
                    keys.later(300); keys.press(Keys.SYM); keys.pass(200)
                    for (c in listOf("euro", "heart", "adr", "hello", "tab").random(random)) tap("$c")
                    keys.later(300)
                    when (random.nextInt(4)) {
                        0 -> tap("back key")
                        1 -> keys.press(Keys.SYM)
                        else -> tap(Keys.SPACE)
                    }
                    keys.pass(200)
                    assertFalse("$log", ime.keys.isLineOpen)
                }
                21 -> step("speech") {
                    await("the last dictation") { speech.samples == 0 }
                    mic = FakeMicrophone()
                    speech.live = "it is"
                    speech.final = "It is."
                    keys.later(300)
                    keys.press("speech")
                    mic.speak(200)
                    await("the engine $log") { speech.samples > 0 || !ime.isDictating }
                    keys.later(300)
                    if (random.nextBoolean()) {
                        keys.press("speech")
                        mic.silence(300)
                        await("the end $log") { !ime.isDictating }
                    } else {
                        tap(listOf("back key", "t").random(random))
                        mic.silence(100)
                        await("the end $log") { !ime.isDictating && !mic.isOn }
                    }
                }
                22 -> openField()
                23 -> step("turn") {
                    val config = Configuration(ime.resources.configuration)
                    config.orientation = random.nextInt(1, 3)
                    ime.onConfigurationChanged(config)
                    ime.setInputView(ime.onCreateInputView())
                }
                24 -> step("glass") {
                    ime.keys.empty(isHeld = true)
                    settle()
                }
                25 -> step("restart") {
                    val info = ime.currentInputEditorInfo
                    info.initialSelStart = ed.selStart
                    info.initialSelEnd = ed.selEnd
                    ime.onCreateInputMethodInterface().restartInput(ed.ic, info)
                    ime.onStartInputView(info, true)
                    reports.clear()
                }
                26 -> step("hidden") {
                    ime.onFinishInputView(false)
                    keys.idle()
                }
                27 -> step("copy") { keys.later(300); keys.chord(Keys.SYM, "c") }
                28 -> step("left") { tap("left") }
                29 -> keys.later(1000)
            }
        }
        keys.later(400)
        report()
        // Whatever it was, a word typed now is a word.
        ed.set("so |")
        reports.clear()
        ime.onUpdateSelection(0, 0, 3, 3, -1, -1)
        letters("teh")
        step("_") { tap(Keys.SPACE) }
        assertTrue("$log $ed", ed.toString() == "so the |" || ed.toString() == "so teh |")
    }

    @Test fun `nothing is lost where nothing is corrected`() {
        for (seed in 1..6) {
            val random = Random(seed)
            val want = StringBuilder()
            val log = StringBuilder("seed $seed: ")
            val name = { field(TEXT or NO_SUGGESTIONS, hint = "Username", id = 1) }
            open(name())
            repeat(250) {
                val step = random.nextInt(14)
                log.append(step).append(' ')
                when (step) {
                    in 0..6 -> ('a'..'z').random(random).let { tap("$it", random.nextLong(45, 160)); want.append(it) }
                    7 -> if (!want.endsWith(" ")) { tap(Keys.SPACE); want.append(' ') }
                    8 -> { tap(Keys.SHIFT); tap("q"); want.append('Q') }
                    9 -> { tap(Keys.ALT); tap("w"); want.append('1') }
                    10 -> if (want.isNotEmpty()) { tap(Keys.BACK); want.setLength(want.length - 1) }
                    11 -> {
                        // The second goes down before the first is up.
                        keys.later(110)
                        keys.down("h"); keys.later(30); keys.down("i"); keys.later(30)
                        keys.up("h"); keys.later(20); keys.up("i")
                        want.append("hi")
                    }
                    12 -> { ime.keys.empty(isHeld = true); settle() }
                    13 -> {
                        val info = name()
                        info.initialSelStart = ed.selStart
                        info.initialSelEnd = ed.selEnd
                        ime.onCreateInputMethodInterface().restartInput(ed.ic, info)
                        ime.onStartInputView(info, true)
                    }
                }
                assertEquals("$log", "$want|", ed.toString())
            }
        }
    }

    /** The phone has other work too, so a key has to need much less than one frame. */
    @Test fun `a key is quick`() {
        open(TEXT or CAP_SENTENCES)
        val text = "the quick brown fox jumps over teh lazy dog and it says hello to all of them again "
        val times = ArrayList<Long>()
        repeat(12) { round ->
            for (c in text) {
                keys.later(110)
                val name = "$c"
                val start = System.nanoTime()
                keys.press(name)
                if (round >= 4 && c != ' ') times += System.nanoTime() - start
            }
            keys.idle()
        }
        times.sort()
        val ms = times[times.size * 95 / 100] / 1e6
        assertTrue("95 of 100 keys within $ms ms", ms < 8)
    }

    private companion object {
        val WORDS = "hello world the teh wrold quick brown dont lvoe love u i when jumpd recieve this that needthe back zylka monday".split(' ')
    }
}

class QueuedKeysSessionTest : KeysSessionTest() {
    override val queued get() = true
}
