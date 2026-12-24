package dev.fluxkey.ime.keys

import android.Manifest
import android.text.InputType
import dev.fluxkey.ime.CAP_SENTENCES
import dev.fluxkey.ime.FakeMicrophone
import dev.fluxkey.ime.FakeSpeechEngine
import dev.fluxkey.ime.MicPermissionActivity
import dev.fluxkey.ime.ServiceRig
import dev.fluxkey.ime.SpeechEngine
import dev.fluxkey.ime.TEXT
import dev.fluxkey.ime.VoiceModel
import dev.fluxkey.ime.await
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf

/** Speaks with real keys: Sym and Space, or the key that some phones have for it. */
class KeysSpeechTest : ServiceRig() {
    private val keys = RealKeys({ ime }, { ed })
    private val bar get() = ime.keys.bar
    private var mic = FakeMicrophone()
    private val speech = FakeSpeechEngine()

    override fun startService(hasView: Boolean) {
        SpeechEngine.provider = { { speech } }
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        super.startService(hasView)
        ime.microphone = { mic }
        ime.haveKeys()
        layOut(bar)
    }

    @After fun silence() {
        mic.isOn = false
        SpeechEngine.provider = VoiceModel::engine
    }

    override fun letter(c: Char) = tap(c.toString())
    override fun space() = tap(Keys.SPACE)
    private fun tap(key: String) {
        keys.later(130)
        keys.press(key)
    }

    /** Sym and Space, held for [ms]. */
    private fun ask(ms: Long) {
        await("the last dictation") { speech.samples == 0 }
        mic = FakeMicrophone()
        keys.later(300)
        keys.down(Keys.SYM)
        keys.later(60)
        keys.down(Keys.SPACE)
        keys.pass(ms)
    }

    private fun letGo() {
        keys.up(Keys.SPACE)
        keys.up(Keys.SYM)
        keys.idle()
    }

    private fun hear(live: String) {
        speech.live = live
        mic.speak(200)
        await("the sound") { mic.isWaiting && speech.samples > 0 }
        val before = speech.samples
        mic.speak(200)
        await("the engine") { speech.samples >= before + 3200 }
    }

    private fun end() {
        mic.silence(300)
        await("the end") { !ime.isDictating }
    }

    @Test fun `it listens as long as Sym and Space are held`() {
        open(TEXT or CAP_SENTENCES, "well ")
        type("teh")
        ask(200)
        assertTrue(ime.keys.isSpeaking)
        assertEquals(BarForm.PAGE, bar.form)
        hear("hello there")
        assertEquals("hello there", ime.keys.page!!.voicePanel.text)
        assertEquals("well teh hello there|", ed.toString())
        keys.pass(600)
        speech.final = "Hello there."
        letGo()
        end()
        assertEquals("well teh hello there.|", ed.toString())
        // Then the bar is there again.
        keys.pass(4500)
        assertEquals(BarForm.REST, bar.form)
        keys.swipe(Swipe.UP)
        assertEquals("well teh|", ed.toString())
    }

    @Test fun `a short press leaves it open until the next key`() {
        for (key in listOf(Keys.SYM, Keys.SPACE, Keys.ENTER)) {
            open(text = "so ")
            ask(200)
            letGo()
            assertTrue(ime.keys.isSpeaking)
            hear("it is")
            speech.final = "It is"
            tap(key)
            end()
            assertEquals("so it is|", ed.toString())
            assertFalse(ime.keys.isLineOpen)
        }
    }

    @Test fun `typing goes on where the words end`() {
        open(text = "so ")
        ask(200)
        letGo()
        hear("it is")
        speech.final = "It is"
        type("teh ")
        assertEquals("so it is the |", ed.toString())
        assertFalse(ime.isDictating)
        mic.silence(100)
        await("the microphone") { !mic.isOn }
    }

    @Test fun `Back and Backspace throw it away`() {
        for (key in listOf("back key", Keys.BACK)) {
            open(text = "so ")
            ask(200)
            letGo()
            hear("it is")
            tap(key)
            keys.idle()
            assertFalse(ime.isDictating)
            assertEquals("so |", ed.toString())
            assertEquals(BarForm.REST, bar.form)
            assertEquals(listOf("it is"), bar.line.words.map { it.text })
            keys.swipe(Swipe.UP)
            assertEquals("so it is|", ed.toString())
        }
    }

    @Test fun `the key for speech works like Sym and Space`() {
        open(text = "so ")
        mic = FakeMicrophone()
        keys.press("speech")
        assertTrue(ime.keys.isSpeaking)
        hear("yes")
        speech.final = "Yes"
        keys.later(300)
        keys.press("speech")
        end()
        assertEquals("so yes|", ed.toString())

        open(text = "so ")
        await("the last dictation") { speech.samples == 0 }
        mic = FakeMicrophone()
        keys.down("speech")
        hear("no")
        speech.final = "No"
        keys.later(700)
        keys.up("speech")
        end()
        assertEquals("so no|", ed.toString())
    }

    @Test fun `the glass and the bar take over from each other`() {
        open(text = "so ")
        ask(200)
        letGo()
        hear("it is")
        ime.keys.empty(isHeld = true)
        assertTrue(ime.isDictating)
        assertFalse(ime.keys.isOn)
        ime.haveKeys()
        speech.final = "It is"
        ime.onVoiceDone()
        end()
        assertEquals("so it is|", ed.toString())
    }

    @Test fun `without the permission the bar says so`() {
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        open(text = "so ")
        ask(200)
        letGo()
        assertFalse(ime.isDictating)
        assertEquals(MicPermissionActivity::class.java.name, shadowOf(app).nextStartedActivity.component?.className)
        assertEquals(BarForm.REST, bar.form)
        type("ok")
        assertEquals("so ok|", ed.toString())
    }

    @Test fun `without a model the settings show where it is`() {
        SpeechEngine.provider = { null }
        open(text = "so ")
        ask(200)
        letGo()
        assertFalse(ime.isDictating)
        assertTrue(shadowOf(app).nextStartedActivity != null)
        assertEquals(BarForm.REST, bar.form)
    }

    @Test fun `a microphone that is taken is told on the bar`() {
        open(text = "so ")
        mic = FakeMicrophone().apply { isTaken = true }
        keys.later(300)
        keys.press("speech")
        await("the fault") { !ime.isDictating }
        assertEquals(1, bar.line.words.size)
        assertEquals(BarForm.REST, bar.form)
    }

    @Test fun `not in passwords`() {
        open(TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        ask(200)
        letGo()
        assertFalse(ime.isDictating)
        assertEquals(BarForm.REST, bar.form)
    }
}
