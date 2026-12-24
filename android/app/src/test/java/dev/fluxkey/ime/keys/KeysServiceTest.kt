package dev.fluxkey.ime.keys

import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.Configuration
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.KeyEvent
import dev.fluxkey.ime.CAP_CHARACTERS
import dev.fluxkey.ime.CAP_SENTENCES
import dev.fluxkey.ime.CAP_WORDS
import dev.fluxkey.ime.FluxKeyImeService
import dev.fluxkey.ime.FluxKeyImeServiceTest
import dev.fluxkey.ime.NO_SUGGESTIONS
import dev.fluxkey.ime.Notices
import dev.fluxkey.ime.PillNotices
import dev.fluxkey.ime.ShiftMode
import dev.fluxkey.ime.TEXT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy

/** Types all of it on real keys. */
open class KeysServiceTest : FluxKeyImeServiceTest() {
    private val keys = RealKeys({ ime }, { ed.takeIf { isOpen } })
    private val isOpen get() = ime.currentInputStarted

    override fun startService(hasView: Boolean) {
        super.startService(hasView)
        keys.forget()
        ime.haveKeys()
        // The pill of the glass gets everything too, so that [hud] can tell what the user was told.
        val both = listOf(ime.notices, PillNotices({ if (hasView) kv else null }, { ime.isPasswordField }))
        ime.notices = Proxy.newProxyInstance(Notices::class.java.classLoader, arrayOf(Notices::class.java)) { _, method, args ->
            try {
                both.map { method.invoke(it, *(args ?: emptyArray())) }.last()
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } as Notices
    }

    override val shiftMode: ShiftMode
        get() = FluxKeyImeService::class.java.getDeclaredField("shift").apply { isAccessible = true }.get(ime) as ShiftMode

    override val shiftMakesSmall get() = false

    private fun tap(key: String) {
        keys.later(120)
        keys.press(key)
    }

    override fun letter(c: Char) = tap(c.toString())
    override fun space() = tap(Keys.SPACE)
    override fun enter() = tap(Keys.ENTER)
    override fun backspace() = tap(Keys.BACK)
    override fun shift() = tap(Keys.SHIFT)
    override fun capital(c: Char) {
        if (!isLocked) shift()
        letter(c)
    }

    /** A second tap, and the next ends it. So does the end of the word. */
    override fun capsLock() {
        while (!isLocked) shift()
    }

    private val isLocked: Boolean
        get() {
            val router = ime.keys.javaClass.getDeclaredField("router").apply { isAccessible = true }.get(ime.keys)
            return router.javaClass.getDeclaredField("isShownLocked").apply { isAccessible = true }.getBoolean(router)
        }

    /** What is not printed on a key comes from the line, which writes it like this. */
    override fun symbol(text: String) {
        val key = keyOf(text) ?: return super.symbol(text)
        tap(Keys.ALT)
        tap(key)
    }

    override fun deleteWord() {
        keys.later(120)
        keys.chord(Keys.ALT, Keys.BACK)
    }

    override fun cycle() {
        keys.later(200)
        keys.chord(Keys.SYM, "n")
        keys.idle()
    }

    override fun undo() = keys.swipe(Swipe.UP)

    @Test fun `this is typed on keys`() = assertTrue(ime.keys.isOn)

    // ---- What is another matter on glass

    /** A tap on Shift is for the next letter and shows on the bar, not in the shift state. */
    @Test override fun `shift inside a word capitalizes one letter and turns off`() {
        open(text = "my ")
        type("i")
        shift()
        type("p")
        assertEquals("my iP|", ed.toString())
        type("hone ")
        assertEquals("my iPhone |", ed.toString())
        type("and McDonald sent two PDFs from eBay on macOS,thanks O'Brien ")
        assertEquals("my iPhone and McDonald sent two PDFs from eBay on macOS, thanks O'Brien |", ed.toString())
    }

    /** It ends with the word as well. */
    @Test override fun `caps lock inside a word lasts until it is turned off`() {
        open(text = "a ")
        type("ab")
        shift(); capsLock()
        type("cd")
        assertEquals("a abCD|", ed.toString())
        shift()
        type("ef ")
        assertEquals("a abCDef |", ed.toString())
        capsLock()
        type("teh ")
        capsLock()
        type("wrold dont ")
        assertEquals("a abCDef THE WORLD don't |", ed.toString())
    }

    /** Shift makes capitals here and never small letters, whatever the field wants. */
    @Test override fun `caps flags in literal fields`() {
        open(TEXT or NO_SUGGESTIONS or CAP_WORDS)
        type("ab. cd")
        assertEquals("Ab. Cd|", ed.toString())
        open(TEXT or NO_SUGGESTIONS or CAP_CHARACTERS)
        type("ab c")
        shift()
        type("de")
        assertEquals("AB CDE|", ed.toString())
    }

    /** The same without the part in which Shift is turned off by hand. */
    @Test override fun `capitals from the field or a sentence start are not learned`() {
        fun typeIn(text: String, keys: String, type: Int = TEXT): String {
            open(type, text)
            type(keys)
            return ed.toString()
        }
        repeat(2) { assertEquals("MEET TADHG NOW |", typeIn("", "meet tadhg now ", TEXT or CAP_CHARACTERS)) }
        repeat(2) { assertEquals("The Kubectl Output |", typeIn("", "the kubectl output ", TEXT or CAP_WORDS)) }
        repeat(2) { assertEquals("Ok. Grafana is down |", typeIn("Ok. ", "grafana is down ", TEXT or CAP_SENTENCES)) }
        ime.onFinishInputView(true); settle()
        assertEquals(setOf("tadhg", "kubectl", "grafana"), engine.brainInspector().learned.map { it.word }.toSet())
        assertEquals("the grafana is up |", typeIn("the ", "grafana is up "))
    }

    /** The engine learns from the first of them how sure this user is of the Q, so each begins anew. */
    @Test override fun `undoing a correction restores the typed case`() {
        for ((typed, corrected) in listOf("Qork" to "Work", "QORK" to "WORK", "qork" to "work")) {
            startClean()
            open(text = "my ")
            type("$typed ")
            assertEquals("my $corrected |", ed.toString())
            undo()
            assertEquals("my $typed |", ed.toString())
        }
    }

    /** Letters in the wrong order are a slip only if they came fast. */
    @Test override fun `words inserted in front of a word are corrected`() {
        open(text = "I like |cats")
        type("teh b")
        for (key in listOf("g", "i")) {
            keys.later(40)
            keys.press(key)
        }
        space()
        assertEquals("I like the big |cats", ed.toString())
        open(text = "|cats")
        type("teh ")
        assertEquals("The |cats", ed.toString())
        open(text = "say |ello")
        report { type("h") }
        later(1000)
        enter()
        assertEquals("say hello", ed.buffer.toString())
        open(text = "I li|ke")
        type("teh ")
        assertEquals("I liteh |ke", ed.toString())
    }

    /** Sym and V paste, and the bar offers nothing for it. */
    @Test override fun `what is copied while the keyboard is open can be pasted`() {
        later(System.currentTimeMillis() - SystemClock.uptimeMillis() - 5000)
        open()
        type("to ")
        app.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("", "123 Main Street"))
        settle()
        assertFalse(hud(), "Paste" in hud())
        ed.clip = "123 Main Street"
        keys.later(200)
        keys.chord(Keys.SYM, "v")
        assertEquals("To 123 Main Street|", ed.toString())
    }

    /** The bar shows no names of keys, but it has to know as well. */
    @Test override fun `only masked fields hide the key names`() {
        for ((type, isMasked) in listOf(
            TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD to true,
            TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD to true,
            TEXT to false,
        )) {
            open(type)
            assertEquals(isMasked, ime.keys.bar.isPrivate)
        }
    }

    /** There is no shift state to show. */
    @Test override fun `a view that never was on the screen shows the shift state`() {
        stopService()
        startService(hasView = false)
        open(text = "so ")
        shift(); capsLock()
        assertNotNull(ime.onCreateInputView())
        type("no")
        assertEquals("so NO|", ed.toString())
        shift()
        type("w")
        assertEquals("so NOw|", ed.toString())
    }

    /** All of it on keys. */
    @Test override fun `everything works without a view`() {
        stopService()
        startService(hasView = false)
        open()
        type("hello teh ")
        assertEquals("Hello the |", ed.toString())
        undo()
        assertEquals("Hello teh |", ed.toString())
        cycle()
        assertEquals("Hello the |", ed.toString())
        deleteWord()
        assertEquals("Hello |", ed.toString())
        undo()
        type("Anna!")
        assertEquals("Hello the Anna! |", ed.toString())
        capsLock()
        type("so be")
        backspace()
        enter()
        assertEquals("Hello the Anna! SO b|", ed.toString())
        assertEquals(listOf(KeyEvent.KEYCODE_ENTER), ed.keys)
        ime.onFinishInputView(true)
        ime.onFinishInput()
    }

    /** Shift is held, was tapped, or was not touched. */
    @Test override fun `the source of a letter can know its case`() {
        open(text = "so ")
        keys.later(120)
        keys.chord(Keys.SHIFT, "a")
        type("b")
        shift()
        type("c")
        assertEquals("so AbC|", ed.toString())
    }

    /** The bar belongs to the real keys, so nothing about them takes it away. */
    @Test override fun `the system is asked again whether to show the keyboard`() {
        open(text = "so ")
        assertTrue(ime.onEvaluateInputViewShown())
        for (setting in 0..1) {
            Settings.Secure.putInt(app.contentResolver, "show_ime_with_hard_keyboard", setting)
            settle()
            val config = Configuration(ime.resources.configuration).apply {
                keyboard = Configuration.KEYBOARD_QWERTY
                hardKeyboardHidden = Configuration.HARDKEYBOARDHIDDEN_NO
            }
            @Suppress("DEPRECATION")
            ime.resources.updateConfiguration(config, null)
            ime.onConfigurationChanged(config)
            assertTrue(ime.onEvaluateInputViewShown())
            assertTrue(ime.onShowInputRequested(0, true))
            assertFalse(ime.onEvaluateFullscreenMode())
        }
    }
}

class QueuedKeysServiceTest : KeysServiceTest() {
    override val queued get() = true
}
