package dev.fluxkey.ime

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Typeface
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.text.Selection
import android.text.Spanned
import android.text.style.StyleSpan
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import androidx.autofill.inline.Renderer
import dev.fluxkey.ime.autofill.RemoteChip
import dev.fluxkey.ime.autofill.chipViews
import dev.fluxkey.ime.autofill.response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.w3c.dom.Element
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.random.Random

/**
 * Types into the real service with the real engine. Needs `libfluxkey` built for the host:
 * `cargo build --release -p fluxkey-ffi` and `-Djava.library.path=<core>/target/release`. Skipped otherwise.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
open class FluxKeyImeServiceTest : ServiceRig() {
    /** Shift takes back the capitals that the field wants. */
    protected open val shiftMakesSmall get() = true

    // --- Normal typing

    @Test fun `types and corrects`() {
        open()
        type("hello teh wolrd ")
        assertEquals("Hello the world |", ed.toString())
    }

    @Test fun `sentence caps after punctuation, numbers and enter`() {
        open()
        assertEquals(ShiftMode.ONE_SHOT, shiftMode)
        type("hello. ")
        assertEquals(ShiftMode.ONE_SHOT, shiftMode)
        open(text = "at 10")
        type(". ")
        assertEquals("at 10. |", ed.toString())
        assertEquals(ShiftMode.ONE_SHOT, shiftMode)
    }

    // --- Capitals inside words

    private fun learnedWords(): List<String> {
        ime.onFinishInputView(true); settle()
        return engine.brainInspector().learned.map { it.word }
    }

    @Test open fun `shift inside a word capitalizes one letter and turns off`() {
        open(text = "my ")
        type("i")
        shift()
        assertEquals(ShiftMode.ONE_SHOT, shiftMode)
        type("p")
        assertEquals("my iP|", ed.toString())
        assertEquals(ShiftMode.LOWER, shiftMode)
        type("hone ")
        assertEquals("my iPhone |", ed.toString())
        type("and McDonald sent two PDFs from eBay on macOS,thanks O'Brien ")
        assertEquals("my iPhone and McDonald sent two PDFs from eBay on macOS, thanks O'Brien |", ed.toString())
    }

    @Test open fun `caps lock inside a word lasts until it is turned off`() {
        open(text = "a ")
        type("ab")
        shift(); capsLock()
        type("cd")
        assertEquals(ShiftMode.CAPS_LOCK, shiftMode)
        assertEquals("a abCD|", ed.toString())
        shift()
        type("ef ")
        assertEquals("a abCDef |", ed.toString())
        shift(); capsLock()
        type("teh wrold dont ")
        assertEquals("a abCDef THE WORLD DON'T |", ed.toString())
    }

    @Test fun `a word with inner capitals comes back in lower case typing`() {
        open(text = "at ")
        type("McDonald ")
        assertEquals("a use counts once the word survived", emptyList<String>(), engine.brainInspector().learned)
        type("and PDFs ")
        assertEquals(setOf("McDonald", "PDFs"), learnedWords().toSet())
        open(text = "at ")
        type("mcdonald and pdfs ")
        assertEquals("at McDonald and PDFs |", ed.toString())
        type("MCDONALD ")
        assertEquals("at McDonald and PDFs MCDONALD |", ed.toString())
    }

    @Test fun `automatic capital does not spoil a known word`() {
        open()
        type("iPhone ")
        assertEquals("iPhone |", ed.toString())
        open()
        type("iphone ")
        assertEquals("iPhone |", ed.toString())
        open()
        type("McDonald ")
        assertEquals("McDonald |", ed.toString())
        // Shift pressed by hand stays.
        open(text = "my ")
        type("IPhone ")
        assertEquals("my IPhone |", ed.toString())
    }

    @Test fun `backspace over a capital forgets it`() {
        open(text = "my ")
        type("iP")
        backspace()
        assertEquals("my i|", ed.toString())
        assertEquals(ShiftMode.LOWER, shiftMode)
        type("p")
        assertEquals("my ip|", ed.toString())
        repeat(2) { backspace() }
        type("PDFx")
        backspace()
        type("s ")
        assertEquals("my PDFs |", ed.toString())
        // The word is no longer composing now.
        repeat(3) { backspace() }
        assertEquals("my PD|", ed.toString())
        type("Fs ")
        assertEquals("my PDFs |", ed.toString())
    }

    @Test fun `going back into a word keeps its capitals`() {
        open()
        report { ed.set("my McDon| x") }
        later(1000)
        type("ald")
        assertEquals("my McDonald| x", ed.toString())
        type(",")
        assertEquals("my McDonald, |x", ed.toString())

        open()
        report { ed.set("two PDF|") }
        later(1000)
        type("s ")
        assertEquals("two PDFs |", ed.toString())

        // Letters put inside a word take the case of the shift key too.
        open()
        report { ed.set("my i|hone") }
        later(1000)
        type("P")
        assertEquals("my iP|hone", ed.toString())
        assertEquals(ShiftMode.LOWER, shiftMode)

        open()
        report { type("mcd") }
        later(1000)
        report(400) { ed.ic.setSelection(2, 2) }
        type("X")
        type("y")
        assertEquals("McXy|d", ed.toString())
    }

    @Test fun `digits and apostrophes do not shift the capitals`() {
        open(text = "a ")
        type("iPhone15Pro ")
        assertEquals("a iPhone15Pro |", ed.toString())
        type("rock'N'Roll ")
        assertEquals("a iPhone15Pro rock'N'Roll |", ed.toString())
        type("wi-Fi ")
        assertEquals("a iPhone15Pro rock'N'Roll wi-Fi |", ed.toString())
    }

    @Test fun `swipes with inner capitals`() {
        open(text = "the ")
        type("wOrlf ")
        assertEquals("the wOrlf |", ed.toString())
        cycle()
        val cycled = ed.toString()
        assertTrue(cycled, cycled != "the wOrlf |" && cycled.startsWith("the w"))
        undo()
        assertEquals("the wOrlf |", ed.toString())
        assertEquals("Learned \"wOrlf\" | saved to brain", hud())

        open(text = "the ")
        type("eBay ")
        deleteWord()
        assertEquals("the |", ed.toString())
        undo()
        assertEquals("the eBay |", ed.toString())
        type("gR")
        deleteWord()
        undo()
        assertEquals("the eBay gR|", ed.toString())
        type("u")
        undo()
        assertEquals("the eBay gRu |", ed.toString())
        assertTrue("gRu" in learnedWords())
    }

    @Test open fun `undoing a correction restores the typed case`() {
        for ((typed, corrected) in listOf("Qork" to "Work", "QORK" to "WORK", "qork" to "work")) {
            open(text = "my ")
            type("$typed ")
            assertEquals("my $corrected |", ed.toString())
            undo()
            assertEquals("my $typed |", ed.toString())
            engine.forgetWord(typed)
            engine.removeAntiCorrection(typed, corrected)
        }
    }

    @Test fun `swipe up takes an unwanted capital back, and it stays away`() {
        for (end in listOf(" ", ", ")) {
            startClean()
            open(text = "the ")
            type("monday$end")
            assertEquals("the Monday$end|", ed.toString())
            undo()
            assertEquals("the monday$end|", ed.toString())
            assertEquals("Learned \"monday\" | saved to brain", hud())
            type("monday ")
            assertEquals("the monday${end}monday |", ed.toString())
        }
    }

    @Test fun `a digit flicked after a name is a digit`() {
        for (end in listOf(" ", ", ")) {
            startClean()
            open(text = "the ")
            type("monday$end")
            ime.onSwipeUpUndoOrLearn("5")
            assertTrue(ed.toString(), ed.toString().startsWith("the Monday${end}5"))
        }
    }

    @Test fun `private and literal fields take capitals but learn nothing`() {
        for (type in listOf(
            TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            TEXT or NO_SUGGESTIONS,
        )) {
            open(username(type))
            repeat(2) { type("pAss4wOrD zOrbLe ") }
            assertEquals("pAss4wOrD zOrbLe pAss4wOrD zOrbLe |", ed.toString())
            capsLock()
            type("ab")
            shift()
            type("c")
            assertEquals("pAss4wOrD zOrbLe pAss4wOrD zOrbLe ABc|", ed.toString())
        }
        ed = FakeEditor(app, "")
        val info = field(TEXT, options = android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        ime.onCreateInputMethodInterface().startInput(ed.ic, info)
        ime.onStartInputView(info, false)
        settle(); later(1000)
        repeat(3) { type("my zOrbLe ") }
        assertEquals("My zOrbLe my zOrbLe my zOrbLe |", ed.toString())
        type("gRuu")
        undo()
        open()
        assertEquals(emptyList<String>(), learnedWords())
    }

    // --- What is learned from use

    private fun uses(word: String): Int {
        ime.onFinishInputView(true); settle()
        return engine.brainInspector().learned.firstOrNull { it.word == word }?.count ?: 0
    }

    private fun typeIn(text: String, keys: String, type: Int = TEXT): String {
        open(type, text)
        type(keys)
        return ed.toString()
    }

    @Test open fun `capitals from the field or a sentence start are not learned`() {
        repeat(2) { assertEquals("MEET TADHG NOW |", typeIn("", "meet tadhg now ", TEXT or CAP_CHARACTERS)) }
        repeat(2) { assertEquals("The Kubectl Output |", typeIn("", "the kubectl output ", TEXT or CAP_WORDS)) }
        repeat(2) { assertEquals("Ok. Grafana is down |", typeIn("Ok. ", "grafana is down ", TEXT or CAP_SENTENCES)) }
        assertEquals(setOf("tadhg", "kubectl", "grafana"), learnedWords().toSet())
        assertEquals("ask Tadhg now |", typeIn("ask ", "Tadhg now "))
        assertEquals("the grafana is up |", typeIn("the ", "grafana is up "))
        assertEquals("run kubectl now |", typeIn("run ", "kubectl now "))
        // Shift turned off by hand in a field of capitals.
        open(TEXT or CAP_CHARACTERS, "THE ")
        type("ansib")
        shift()
        type("le is ")
        assertTrue(ed.toString(), ed.toString().startsWith("THE ANSIBle "))
        assertFalse("ANSIBle" in learnedWords())
    }

    @Test fun `caps lock turned off late can be corrected`() {
        open(text = "the ")
        shift(); capsLock()
        type("kube")
        shift()
        type("rnetes is ")
        assertEquals("the KUBErnetes is |", ed.toString())
        repeat(2) { assertEquals("the Kubernetes is |", typeIn("the ", "Kubernetes is ")) }
        assertEquals("the Kubernetes is |", typeIn("the ", "kubernetes is "))

        repeat(2) { typeIn("not ", "suRe now ") }
        assertEquals("not suRe |", typeIn("not ", "sure "))
        deleteWord()
        type("sure now ")
        assertEquals("not sure now |", ed.toString())
        assertEquals("not sure now |", typeIn("not ", "sure now "))
    }

    @Test fun `a name is not doubted while it stays in the text`() {
        repeat(3) { typeIn("ask ", "Tadhg now ") }
        val before = uses("Tadhg")
        repeat(3) {
            open()
            type("tadhg ")
            backspace()
            type(",are you there ")
            assertEquals("Tadhg, are you there |", ed.toString())
        }
        assertEquals(before + 3, uses("Tadhg"))
        repeat(3) {
            open()
            type("tadhg 12")
            deleteWord()
            type("called me ")
            assertEquals("Tadhg called me |", ed.toString())
        }
        assertEquals(before + 6, uses("Tadhg"))
        repeat(3) {
            open()
            type("tadhg cakl")
            deleteWord()
            type("called ")
            assertEquals("Tadhg called |", ed.toString())
        }
        assertEquals(before + 9, uses("Tadhg"))
        repeat(3) {
            open(text = "|\nsee you soon")
            type("tadhg ")
            later(1000)
            report(400) { ed.ic.setSelection(ed.buffer.length, ed.buffer.length) }
            type(" maybe later ")
        }
        assertEquals(before + 9, uses("Tadhg"))
        // Really replaced.
        open()
        type("tadhg ")
        deleteWord()
        type("maybe ")
        assertEquals((before + 9) / 2, uses("Tadhg"))
    }

    @Test fun `contractions start a clause after a verb and after a comma`() {
        for ((typed, shown) in listOf(
            "if he was id know " to "so if he was I'd know |",
            "if you have ill be happy " to "so if you have I'll be happy |",
            "whatever it was,ill deal with it " to "so whatever it was, I'll deal with it |",
            "if he was,id know " to "so if he was, I'd know |",
            "yes we were,its fine " to "so yes we were, it's fine |",
            "yes we have,its fine " to "so yes we have, it's fine |",
            "she was ill last week " to "so she was ill last week |",
            "the dog has its own bed " to "so the dog has its own bed |",
        )) {
            assertEquals(shown, typeIn("so ", typed))
        }
        // The comma is only in the text, or comes and goes.
        assertEquals("he was, I'll |", typeIn("he was, ", "ill "))
        open(text = "he ")
        type("was,")
        repeat(2) { backspace() }
        type(" ill ")
        assertEquals("he was ill |", ed.toString())
        open(text = "he ")
        type("was,")
        deleteWord()
        undo()
        type("ill ")
        assertEquals("he was, I'll |", ed.toString())
    }

    // --- Literal mode

    /** Nothing typed here can make it look like prose. */
    private fun username(type: Int = TEXT or NO_SUGGESTIONS) = field(type, hint = "Username")

    @Test fun `literal field gets exactly the typed letters`() {
        open(username())
        assertEquals(ShiftMode.LOWER, shiftMode)
        type("teh wolrd.foo  x")
        assertEquals("teh wolrd.foo  x|", ed.toString())
        assertEquals(-1, ed.composingStart)
    }

    @Test fun `nothing typed in a literal field is learned`() {
        open()
        type("hello world ")
        ime.onFinishInputView(true); settle()
        val before = NativeEngine().use { it.loadBrain(brainFile.readBytes()); it.brainInspector() }

        open(username(), "hello world ")
        type("zorbl qux ")
        // Swiping up learns the last word elsewhere, swiping down cycles and records a rejection.
        undo()
        cycle()
        deleteWord()
        deleteWord()
        cycle()
        undo()
        open()
        ime.onFinishInputView(true); settle()
        val after = NativeEngine().use { it.loadBrain(brainFile.readBytes()); it.brainInspector() }
        assertEquals(before, after)
    }

    @Test fun `preference turns correction back on`() {
        FluxPrefs(app).correctEverywhere = true
        open(TEXT or NO_SUGGESTIONS)
        type("teh ")
        assertEquals("The |", ed.toString())
    }

    @Test open fun `caps flags in literal fields`() {
        open(TEXT or NO_SUGGESTIONS or CAP_WORDS)
        type("ab. cd")
        assertEquals("Ab. Cd|", ed.toString())
        open(TEXT or NO_SUGGESTIONS or CAP_CHARACTERS)
        type("ab c")
        assertEquals("AB C|", ed.toString())
        // Shift still turns it off by hand.
        shift()
        type("de")
        assertEquals("AB Cde|", ed.toString())
    }

    @Test fun `message boxes without suggestions are corrected`() {
        for (type in listOf(
            TEXT or NO_SUGGESTIONS or CAP_SENTENCES,
            TEXT or NO_SUGGESTIONS or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            TEXT or NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE,
        )) {
            open(type)
            type("teh wolrd ")
            assertEquals("The world |", ed.toString())
        }
    }

    @Test fun `web fields and search boxes without suggestions are corrected`() {
        val web = TEXT or NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
        for (type in listOf(
            web,
            web or InputType.TYPE_TEXT_FLAG_MULTI_LINE or CAP_SENTENCES,
            TEXT or NO_SUGGESTIONS or InputType.TYPE_TEXT_FLAG_AUTO_COMPLETE,
        )) {
            open(type)
            type("teh wolrd dont work  see you tomorow ")
            assertEquals("The world don't work. See you tomorrow |", ed.toString())
        }
    }

    // --- Apps that ask for no suggestions where people write sentences

    private val noSuggestions = TEXT or NO_SUGGESTIONS
    private val messageBox = 0x7f0a0123

    @Test fun `Instagram messages are corrected from the first word`() {
        for (pkg in listOf("com.instagram.android", "com.whatsapp", "com.Slack")) {
            open(field(noSuggestions, pkg))
            assertEquals(ShiftMode.ONE_SHOT, shiftMode)
            type("teh wolrd dont work  see you tomorow ")
            assertEquals("The world don't work. See you tomorrow |", ed.toString())
            assertTrue(FluxPrefs(app).proseFields.isEmpty())
        }
        open(field(noSuggestions, "com.instagram.android", hint = "Username"))
        type("teh wolrd ")
        assertEquals("teh wolrd |", ed.toString())
    }

    @Test fun `an unknown app is learned from the second word on`() {
        val box = { field(noSuggestions, id = messageBox) }
        open(box())
        assertEquals(ShiftMode.LOWER, shiftMode)
        type("teh")
        assertEquals(-1, ed.composingStart)
        type(" w")
        // The first letter of the second word is already part of it.
        assertEquals(4, ed.composingStart)
        type("olrd dont work  see you tomorow.its fine ")
        assertEquals("teh world don't work. See you tomorrow. It's fine |", ed.toString())
        // Deleting back into the words from before the switch.
        repeat(11) { deleteWord() }
        assertEquals("|", ed.toString())
        // From the first word next time, also after the keyboard was restarted.
        stopService(); startService()
        open(box())
        assertEquals(ShiftMode.ONE_SHOT, shiftMode)
        type("teh wolrd ")
        assertEquals("The world |", ed.toString())
        // Other fields of that app are not affected.
        for (other in listOf(field(noSuggestions, id = messageBox + 1), field(noSuggestions, "com.example.b", id = messageBox))) {
            open(other)
            type("teh ")
            assertEquals("teh |", ed.toString())
        }
    }

    @Test fun `the switch works for an editor that reports every change`() {
        open(field(noSuggestions, id = messageBox))
        for (c in "teh wolrd dont") report { type(c.toString()) }
        assertEquals("teh world dont|", ed.toString())
        report { type(" ") }
        later(1000)
        report(400) { type("wokr ") }
        assertEquals("teh world don't work |", ed.toString())
        // Swipes work on corrected words as usual.
        undo()
        assertEquals("teh world don't wokr |", ed.toString())
    }

    protected fun restart(info: EditorInfo) {
        ime.onStartInput(info, true)
        ime.onStartInputView(info, true)
    }

    @Test fun `what was learned lasts until the user leaves the field`() {
        // Nothing tells this field from others, so it is not remembered.
        open(field(noSuggestions))
        type("teh wolrd ")
        assertEquals("teh world |", ed.toString())
        assertTrue(FluxPrefs(app).proseFields.isEmpty())
        // The app restarts the input, also with another Enter key.
        restart(field(noSuggestions))
        restart(field(noSuggestions, options = EditorInfo.IME_ACTION_NONE))
        type("freind ")
        assertEquals("teh world friend |", ed.toString())
        // Another field of the same view, as in Compose: the text is not the one from before.
        for (text in listOf("", "wokr ")) {
            ed.set(text)
            restart(field(noSuggestions))
            type("jonh")
            assertEquals("${text}jonh|", ed.toString())
            type(" teh ")
            assertEquals("${text}jonh the |", ed.toString())
        }
        // A field that can be told from others keeps it.
        open(field(noSuggestions, id = messageBox))
        type("teh wolrd ")
        ed.set("")
        restart(field(noSuggestions, id = messageBox))
        type("teh ")
        assertEquals("The |", ed.toString())
        // The app turns the same field into a password.
        ed.set("")
        restart(field(noSuggestions or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, id = messageBox))
        type("teh wolrd x")
        assertEquals("teh wolrd x|", ed.toString())
        open(field(noSuggestions))
        type("teh ")
        assertEquals("teh |", ed.toString())
    }

    @Test fun `usernames, codes, names and passwords stay as typed`() {
        val prefs = FluxPrefs(app)
        for ((info, text) in listOf(
            username() to "teh wolrd helo ",
            field(noSuggestions, id = messageBox) to "teh_wolrd99 ",
            field(noSuggestions, id = messageBox) to "teh.wolrd ",
            field(noSuggestions, hint = "Enter code") to "teh wolrd ",
            field(noSuggestions, id = messageBox) to "AB12 cdef GH34 ",
            field(noSuggestions, id = messageBox) to "Jnae Deo ",
            field(noSuggestions or InputType.TYPE_TEXT_VARIATION_PERSON_NAME, id = messageBox) to "jnae deo ",
            field(noSuggestions or InputType.TYPE_TEXT_VARIATION_PASSWORD, "com.instagram.android") to "teh wolrd helo ",
            field(noSuggestions or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, id = messageBox) to "teh wolrd helo ",
            field(noSuggestions, "com.instagram.android", hint = "Password") to "teh wolrd helo ",
            field(InputType.TYPE_NULL, "com.instagram.android") to "teh wolrd ",
        )) {
            open(info)
            type(text)
            assertEquals("$text|", ed.toString())
            assertEquals("$text", emptyList<String>(), prefs.proseFields)
        }
        assertEquals(emptyList<String>(), learnedWords())
    }

    @Test fun `a shown password is neither corrected nor learned`() {
        repeat(3) {
            open(field(TEXT, hint = "Password"))
            type("zorblixa! recieve ")
            assertEquals("zorblixa! recieve |", ed.toString())
            // Shown while it is typed, by an app that gives no hint.
            open(TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
            type("zorbli")
            restart()
            type("xa recieve\n")
            assertEquals("zorblixa recieve|", ed.toString())
        }
        assertEquals(emptyList<String>(), learnedWords())
        open()
        type("recieve ")
        assertEquals("Receive |", ed.toString())
    }

    @Test fun `accounts and secrets in chat apps are neither corrected nor learned`() {
        val next = EditorInfo.IME_ACTION_NEXT
        val fields = listOf(
            // Telegram's proxy fields: the hint is drawn by the app and never reaches the keyboard.
            { field(noSuggestions, "org.telegram.messenger", next) },
            { field(noSuggestions, hint = "Message password") },
            { field(noSuggestions, "com.samsung.android.app.notes", hint = "Enter note password") },
            { field(noSuggestions, "com.whatsapp", hint = "Chat PIN") },
            { field(noSuggestions, "com.instagram.android", hint = "PassWord") },
            { field(noSuggestions, "com.instagram.android", EditorInfo.IME_ACTION_SEARCH, "Search") },
            { field(noSuggestions, "com.instagram.android", EditorInfo.IME_ACTION_GO, "Find people by username") },
            { field(noSuggestions or CAP_CHARACTERS, "ch.threema.app", hint = "Enter Threema ID") },
        )
        for (f in fields) repeat(3) {
            val info = f()
            open(info)
            capsLock(); shift()
            type("jonh")
            type("\n")
            val isLower = shiftMakesSmall || info.inputType and CAP_CHARACTERS == 0
            assertEquals(if (isLower) "jonh|" else "JONH|", ed.toString().trim())
            open(f())
            capsLock(); shift()
            type("zorblfrq\n")
        }
        assertEquals(emptyList<String>(), learnedWords())
        open(field(noSuggestions, "com.wallet", hint = "Enter your recovery phrase", id = messageBox))
        type("abandon abilty abuot ")
        assertEquals("abandon abilty abuot |", ed.toString())
        assertEquals(emptyList<String>(), FluxPrefs(app).proseFields)
    }

    @Test fun `one learned field says nothing about others with its id`() {
        // Every settings dialog has this id.
        open(field(noSuggestions, id = android.R.id.edit))
        type("sent from my phone ")
        open(field(noSuggestions, id = android.R.id.edit))
        type("jonh ")
        assertEquals("jonh |", ed.toString())
        // Rows of a form, in a language the hint rules do not know.
        open(field(noSuggestions, id = messageBox, hint = "Nachricht"))
        type("teh wolrd ")
        assertEquals("teh world |", ed.toString())
        for (hint in listOf("Benutzername", "Passwort")) {
            open(field(noSuggestions, id = messageBox, hint = hint))
            type("jonh ")
            assertEquals("jonh |", ed.toString())
        }
        open(field(noSuggestions, id = messageBox, hint = "Nachricht"))
        type("teh ")
        assertEquals("The |", ed.toString())
    }

    @Test fun `program code ends what was learned`() {
        val prefs = FluxPrefs(app)
        val box = { field(noSuggestions, id = messageBox) }
        fun learn() {
            open(box())
            type("import teh ")
            assertEquals("import the |", ed.toString())
            assertEquals(1, prefs.proseFields.size)
        }
        // While typing. The word before the symbol is left alone.
        for ((code, expected) in listOf(
            "public static void mian() { retrun teh; " to "public static void mian() { retrun teh; ",
            "let counter = teh; " to "let counter = teh; ",
            "so mian{teh " to "so mian{teh ",
            "call teh;\nretrun teh " to null,
        )) {
            learn()
            open(box(), "x ")
            type(code)
            if (expected != null) assertEquals("x $expected|", ed.toString())
            else assertTrue(ed.toString(), ed.toString().endsWith("retrun teh |"))
            assertEquals(code, emptyList<String>(), prefs.proseFields)
        }
        // When a file is opened.
        learn()
        open(box(), "fn main() { let x = 1; }\n")
        type("retrun teh vlaue ")
        assertTrue(ed.toString(), ed.toString().endsWith("\nretrun teh vlaue |"))
        assertEquals(emptyList<String>(), prefs.proseFields)
        // A wink is no code.
        learn()
        open(box(), "teh ;) ")
        type("wolrd (teh) ")
        assertEquals("teh ;) world (the) |", ed.toString())
        // Where the app wants corrections symbols change nothing.
        open(text = "a = {")
        type("teh ")
        assertEquals("a = {the |", ed.toString().replace("The", "the"))
    }

    @Test fun `program code stays as typed`() {
        // A known editor, however much is written there.
        open(field(noSuggestions or InputType.TYPE_TEXT_FLAG_MULTI_LINE, "com.foxdebug.acode"))
        type("retrun teh vlaue ")
        assertEquals("retrun teh vlaue |", ed.toString())
        // An unknown one, by the symbols.
        for (code in listOf("x = teh vlaue ", "fn(teh vlaue ", "{ teh vlaue ")) {
            open(field(noSuggestions, id = messageBox))
            type(code)
            assertEquals("$code|", ed.toString())
        }
        open(field(noSuggestions, id = messageBox), "|; }")
        type("retrun teh vlaue ")
        assertEquals("retrun teh vlaue |; }", ed.toString())
        assertEquals(emptyList<String>(), FluxPrefs(app).proseFields)
    }

    @Test fun `a private field is corrected but not remembered`() {
        open(field(noSuggestions, options = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING, id = messageBox))
        type("teh wolrd zorble ")
        assertTrue(ed.toString(), ed.toString().startsWith("teh world "))
        assertEquals(emptyList<String>(), FluxPrefs(app).proseFields)
        assertEquals(emptyList<String>(), learnedWords())
    }

    @Test fun `taking back three corrections in a row ends it`() {
        val prefs = FluxPrefs(app)
        val box = { field(noSuggestions, id = messageBox) }
        prefs.rememberField("com.example.app #7f0a0123 80001", true)
        fun takeBack(word: String, trail: String = " ") {
            type("$word$trail")
            assertFalse(ed.toString(), ed.toString().endsWith("$word$trail|"))
            undo()
            assertTrue(ed.toString(), "$word$trail|" in ed.toString() || "$word$trail |" in ed.toString())
        }
        open(box(), "so ")
        takeBack("wolrd"); takeBack("tomorow")
        type("teh ")
        assertEquals("so wolrd tomorow the |", ed.toString())
        takeBack("wokr"); takeBack("becuase", ",")
        assertEquals(1, prefs.proseFields.size)
        takeBack("freind")
        assertEquals("Autocorrect off here | ", hud())
        // It stays off, now and on later visits.
        type("peopel thier ")
        assertTrue(ed.toString(), ed.toString().endsWith(" freind peopel thier |"))
        for (visit in 1..2) {
            open(box())
            type("peopel thier ")
            assertEquals("peopel thier |", ed.toString())
        }
        assertEquals(listOf("!com.example.app #7f0a0123 80001"), prefs.proseFields)

        // Where the app wants corrections this changes nothing.
        open(text = "so ")
        for (w in listOf("recieve", "wierd", "untill")) takeBack(w)
        type("teh ")
        assertTrue(ed.toString(), ed.toString().endsWith(" the |"))
    }

    // --- Marks that are no punctuation

    /** Types keys in three ways and compares with the text that belongs to them. Marks are typed on the page where they are. */
    private fun checkTyped(vararg table: Pair<String, String>) {
        val wrong = LinkedHashSet<String>()
        for ((keys, want) in table) for (way in listOf("quietly", "with reports", "with late reports")) {
            open()
            for (c in keys) {
                val key = {
                    if (c !in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ.,'\n ") kv.setMode(KeyboardMode.SYMBOLS_1)
                    type(c.toString())
                    if (c.isLetter() || c == ' ') kv.setMode(KeyboardMode.QWERTY)
                }
                when (way) {
                    "quietly" -> key()
                    "with reports" -> report { key() }
                    else -> report(200) { key() }
                }
            }
            if (ed.toString() != want) wrong += "$keys-> $ed"
        }
        assertEquals("", wrong.joinToString("; "))
    }

    @Test fun `smileys, addresses and abbreviations stay in one piece, sentences do not`() {
        checkTyped(
            // Smileys
            "hello :)" to "Hello :)|",
            "hello :) " to "Hello :) |",
            "hello:) ok " to "Hello:) ok |",
            "hello ;) ok " to "Hello ;) ok |",
            "hello :( " to "Hello :( |",
            "hello :-) " to "Hello :-) |",
            "hello ;-) " to "Hello ;-) |",
            "hello :'( " to "Hello :'( |",
            "hello :/ " to "Hello :/ |",
            "hello :| " to "Hello :| |",
            "hello :* " to "Hello :* |",
            "hello :)) " to "Hello :)) |",
            "hello :D" to "Hello :D|",
            "hello :D " to "Hello :D |",
            "hello :P " to "Hello :P |",
            "hello :p " to "Hello :p |",
            "hello ;D " to "Hello ;D |",
            "hello :-D " to "Hello :-D |",
            "hello :O " to "Hello :O |",
            "hello :D! ok " to "Hello :D! Ok |",
            "hello <3 " to "Hello <3 |",
            "ok! :) " to "Ok! :) |",
            "ok. :) thanks " to "Ok. :) thanks |",
            "really?:) " to "Really? :) |",
            "at 5 :) " to "At 5 :) |",
            "so (sure ;)) " to "So (sure ;)) |",
            ":) hello " to ":) hello |",
            "sad :(. ok " to "Sad :(. Ok |",
            "teh :) " to "The :) |",
            // Addresses and files
            "example.com" to "Example.com|",
            "example.com " to "Example.com |",
            "see www.google.com now " to "See www.google.com now |",
            "see www.guardian.co.uk now " to "See www.guardian.co.uk now |",
            "see github.com/foo now " to "See github.com/foo now |",
            "see github.io/foo now " to "See github.io/foo now |",
            "see https://example.org/teh now " to "See https://example.org/teh now |",
            "mail me@example.com now " to "Mail me@example.com now |",
            "mail john.smith@example.com now " to "Mail john.smith@example.com now |",
            "mail me@example.com. thanks " to "Mail me@example.com. Thanks |",
            "see www.google.com. thanks " to "See www.google.com. Thanks |",
            "see example.com, ok " to "See example.com, ok |",
            "open file.txt now " to "Open file.txt now |",
            "open song.mp3 now " to "Open song.mp3 now |",
            "open index.html now " to "Open index.html now |",
            "example.com's page " to "Example.com's page |",
            "the .com bubble " to "The .com bubble |",
            // Abbreviations
            "at 5 p.m. today " to "At 5 p.m. today |",
            "at 5 p.m today " to "At 5 p.m today |",
            "at 5p.m. today " to "At 5p.m. today |",
            "3 a.m. ok " to "3 a.m. ok |",
            "e.g. this " to "E.g. this |",
            "so e.g. this " to "So e.g. this |",
            "so i.e. this " to "So i.e. this |",
            "the U.S. is " to "The U.S. is |",
            "the U.K. is " to "The U.K. is |",
            "John a.k.a. teh " to "John a.k.a. the |",
            "J.K.Smith " to "J.K. Smith |",
            "Ph.D. student " to "Ph.D. Student |",
            "J.K. Smith " to "J.K. Smith |",
            // Quotes
            "\"hello,\" they said " to "\"hello,\" they said |",
            "\"hello;\" they said " to "\"hello;\" they said |",
            "\"hello:\" they said " to "\"hello:\" they said |",
            "\"hello.\" they said " to "\"hello.\" they said |",
            "they said, \"hello\" " to "They said, \"hello\" |",
            "they said:\"hello\" " to "They said: \"hello\" |",
            // Numbers
            "its 5:30 now " to "It's 5:30 now |",
            "its 5.30 now " to "It's 5.30 now |",
            "it is 3.14 or 1,000 or 1,234.50 " to "It is 3.14 or 1,000 or 1,234.50 |",
            "costs $5.50 each " to "Costs $5.50 each |",
            // Ordinary sentences
            "hello.how are you " to "Hello. How are you |",
            "hello. how are you " to "Hello. How are you |",
            "hello , ok " to "Hello, ok |",
            "teh wolrd,ok " to "The world, ok |",
            "note: (optional) ok " to "Note: (optional) ok |",
            "note:(optional) ok " to "Note: (optional) ok |",
            "note :(optional) ok " to "Note: (optional) ok |",
            "note:(3 things) " to "Note: (3 things) |",
            "note: *bold* " to "Note: *bold* |",
            "time: dinner " to "Time: dinner |",
            "time:dinner " to "Time: dinner |",
            "time :dinner " to "Time: dinner |",
            "time:Dinner " to "Time: Dinner |",
            "time :Dinner " to "Time: Dinner |",
            "answer:D " to "Answer: D |",
            "ok. net result " to "Ok. Net result |",
            "ok.net result " to "Ok. Net result |",
            "ok.come here " to "Ok. Come here |",
            "ok.organize it " to "Ok. Organize it |",
            "ok. com " to "Ok. Com |",
            "got it.PDF attached " to "Got it. PDF attached |",
            "plan b.then we go " to "Plan b. Then we go |",
            "plan b.i agree " to "Plan b. I agree |",
            "plan a.maybe later " to "Plan a. Maybe later |",
            "i like it.a lot " to "I like it. A lot |",
            "yes... ok " to "Yes... Ok |",
            "what?! ok " to "What?! Ok |",
            "at 10! ok " to "At 10! Ok |",
            "hello - there " to "Hello - there |",
            "and/or " to "And/or |",
            "hello  " to "Hello. |",
            "hello :)  " to "Hello :)  |",
            "at 5 p.m. " to "At 5 p.m. |",
            "hello :)\n" to "Hello :)|",
            "example.com\n" to "Example.com|",
        )
    }

    @Test fun `what the app gets when it sends the text itself`() {
        for ((keys, want) in listOf("see example.com" to "See example.com|", "ok :D" to "Ok :D|", "till 5 p.m" to "Till 5 p.m|")) {
            checkTyped(keys to want)
            ed.ic.finishComposingText()
            assertEquals(want, ed.toString())
        }
    }

    @Test fun `addresses, abbreviations and quotes that end in more signs`() {
        checkTyped(
            "see x.com/dril " to "See x.com/dril |",
            "see t.co/abc " to "See t.co/abc |",
            "open 9 a.m.-5 p.m. daily " to "Open 9 a.m.-5 p.m. daily |",
            "5 a.m./p.m. ok " to "5 a.m./p.m. ok |",
            "the U.S.-based firm " to "The U.S.-based firm |",
            "the U.S.'s plan " to "The U.S.'s plan |",
            "9 a.m.- 5 " to "9 a.m. - 5 |",
            "to do:[ ] milk " to "To do: [ ] milk |",
            "he is 5'10\" tall,\"hi\" ok " to "He is 5'10\" tall, \"hi\" ok |",
        )
    }

    @Test fun `a word is corrected again after what kept it raw is gone`() {
        open()
        type("mail me@exmaple")
        repeat(10) { backspace() }
        type("wolrd ")
        assertEquals("Mail world |", ed.toString())
        open(text = "I like |cats and dogs")
        type("big ")
        report(400) { ed.ic.setSelection(ed.buffer.length, ed.buffer.length) }
        type(" because i want teh\n")
        assertEquals("I like big cats and dogs because I want the", ed.buffer.toString())
        open()
        type("note:(")
        backspace()
        type("yes ")
        assertEquals("Note: yes |", ed.toString())
    }

    @Test fun `smileys with a nose survive late reports`() {
        for ((keys, want) in listOf("ok :-) " to "Ok :-) |", "ok :'( " to "Ok :'( |")) {
            open()
            for (c in keys) report(300) { type(c.toString()) }
            assertEquals(want, ed.toString())
        }
    }

    @Test fun `backspace after a mark was joined takes one letter`() {
        for ((keys, deletes, more, want) in listOf(
            listOf("example.con", "1", "m ", "Example.com |"),
            listOf("example.com", "1", "", "Example.co|"),
            listOf("example.com", "1", "m ", "Example.com |"),
            listOf("example.com", "3", "", "Example.|"),
            listOf("example.com", "3", "org ", "Example.org |"),
            listOf("example.com ", "1", "", "Example.com|"),
            listOf("example.com ", "3", "m ", "Example.cm |"),
            listOf("example.", "1", "teh ", "Example.teh |"),
            listOf("hello :)", "1", "", "Hello :|"),
            listOf("hello :)", "1", "( ", "Hello :( |"),
            listOf("hello :D", "1", ") ", "Hello :) |"),
            listOf("p.m.", "1", " ok ", "P.m. ok |"),
        )) {
            open()
            type(keys)
            repeat(deletes.toInt()) { backspace() }
            type(more)
            assertEquals("$keys -$deletes +$more", want, ed.toString())
        }
    }

    @Test fun `swipe up brings the space after the period back`() {
        open()
        type("ok.com")
        ime.onSwipeUpUndoOrLearn("5")
        assertEquals("Ok. Com|", ed.toString())
        type("e in ")
        assertEquals("Ok. Come in |", ed.toString())
        open()
        type("ok.com ")
        assertEquals("Ok.com |", ed.toString())
        ime.onSwipeUpUndoOrLearn("5")
        assertEquals("Ok. Com |", ed.toString())
        // Swipe Right ends a word like Space.
        open()
        type("see example.org")
        ime.onSwipeRightSpace(SystemClock.uptimeMillis())
        type("now ")
        assertEquals("See example.org now |", ed.toString())
    }

    @Test fun `an address is not corrected, not learned and no context for corrections`() {
        startClean()
        open()
        type("see fluxkey.com and teh@wolrd.org now ")
        assertEquals("See fluxkey.com and teh@wolrd.org now |", ed.toString())
        assertFalse(learnedWords().any { it.lowercase() in setOf("fluxkey", "com", "wolrd", "org") })
    }

    @Test fun `other fields keep marks as they were`() {
        for (type in listOf(
            TEXT or InputType.TYPE_TEXT_VARIATION_URI, TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, TEXT or NO_SUGGESTIONS,
        )) for (keys in listOf("www.google.com", "me@example.com", "a :) b", "p.m. x", "note:(x)")) {
            open(type)
            type(keys)
            assertEquals("$keys|", ed.toString())
        }
        // Search boxes are corrected, so addresses matter there.
        open(field(TEXT or InputType.TYPE_TEXT_FLAG_AUTO_COMPLETE, options = EditorInfo.IME_ACTION_SEARCH))
        type("example.com\n")
        assertEquals("Example.com|", ed.toString())
    }

    // --- The space the keyboard adds after punctuation

    @Test fun `a space pressed out of habit after punctuation is not doubled`() {
        for (mark in listOf(".", ",", "!", "?", ";", ":")) for (swipe in listOf(false, true)) {
            fun space() = if (swipe) ime.onSwipeRightSpace(SystemClock.uptimeMillis()) else type(" ")
            open(text = "so ")
            type("hello$mark")
            assertEquals("so hello$mark |", ed.toString())
            val shift = shiftMode
            space()
            assertEquals("so hello$mark |", ed.toString())
            assertEquals(shift, shiftMode)
            // The next one is meant.
            space()
            assertEquals("so hello$mark  |", ed.toString())
            space()
            assertEquals("so hello$mark   |", ed.toString())
        }
        open()
        type("hello. teh wolrd, ok ")
        assertEquals("Hello. The world, ok |", ed.toString())
        // Late reports from the editor do not matter.
        open()
        type("hello")
        later(1000)
        report(400) { type(".") }
        report(400) { type(" ") }
        assertEquals("Hello. |", ed.toString())
    }

    @Test fun `only the keyboard's own space is swallowed`() {
        fun check(expected: String, start: String = "", keys: String, between: () -> Unit) {
            open(text = start)
            type(keys)
            between()
            type(" ")
            assertEquals(expected, ed.toString())
        }
        check("at 10. |", "at 10", ".") {}
        check("at 10.30 |", "at 10", ".30") {}
        check("Hello.x |", keys = "hello.") { backspace(); type("x") }
        check("Hello. |", keys = "hello.") { backspace() }
        // The user looked elsewhere and came back.
        check("Hello.  |", keys = "hello.") {
            later(1000); report(400) { ed.ic.setSelection(2, 2) }
            later(1000); report(400) { ed.ic.setSelection(7, 7) }
        }
        check("Bye |", keys = "hello.") { later(1000); report(400) { ed.set("Bye") } }
        // The app changed the text without a word.
        check("Hello.\u200b |", keys = "hello.") { ed.set("Hello.\u200b") }
        check("Hello. \ud83d\ude00. |", keys = "hello.") { ime.onHudEmojiTap("\ud83d\ude00") }
        // Undone correction.
        check("so teh.  |", "so ", "teh.") { undo() }
        // Another field.
        open(); type("hello.")
        open(text = "Hello. ")
        type(" ")
        assertEquals("Hello.  |", ed.toString())
        // Raw fields never get one.
        open(TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        type("a.  b")
        assertEquals("a.  b|", ed.toString())
    }

    @Test fun `a space in the middle of the text is not doubled either`() {
        for (delay in listOf(5L, 100L, 300L, 700L)) {
            open(text = "hello| world")
            report(delay) { type(",") }
            later(1000)
            report(delay) { type(" ") }
            assertEquals("reported after $delay ms", "hello, |world", ed.toString())
            report(delay) { type(" ") }
            assertEquals("hello,  |world", ed.toString())
        }
    }

    @Test fun `a tap to a similar place is no habit`() {
        fun check(start: String, keys: String, cursor: Int, expected: String) {
            for (reported in listOf(true, false)) {
                open(text = start)
                later(1000)
                for (c in keys) report { type(c.toString()) }
                later(1000)
                if (reported) report { ed.ic.setSelection(cursor, cursor) } else ed.ic.setSelection(cursor, cursor)
                later(1000)
                val before = ed.toString()
                type(" ")
                // Without a report the press may still make a double-space period.
                if (reported) assertEquals(expected, ed.toString()) else assertFalse(ed.toString(), ed.toString() == before)
            }
        }
        check("Yes! 5|", "!", 5, "Yes!  |5! ")
        check("1) 2 |", ")", 3, "1)  |2) ")
        check("Fine| Thanks. ", ".", 14, "Fine. Thanks.  |")
    }

    @Test fun `gestures still work after the swallowed space`() {
        for (keys in listOf("teh.", "teh. ")) {
            open(text = "so ")
            type(keys)
            cycle()
            assertEquals("so the, |", ed.toString())
            open(text = "so ")
            type(keys)
            undo()
            assertEquals("so teh. |", ed.toString())
            engine.forgetWord("teh")
            engine.removeAntiCorrection("teh", "the")
        }
        // Cycling first: the space is still the keyboard's own.
        open()
        type("hello.")
        cycle()
        type(" ")
        assertEquals("Hello, |", ed.toString())
    }

    @Test fun `spaces never make a second period`() {
        for ((keys, expected) in listOf(
            "hello  " to "Hello. |",
            "hello   " to "Hello. |",
            "hello    " to "Hello.  |",
            "hello  ." to "Hello. |",
            "hello  . " to "Hello. |",
            "hello   ." to "Hello. |",
            "hello  ..." to "Hello... |",
            "hello   . " to "Hello. |",
            "hello   .  " to "Hello.  |",
            "hello. ." to "Hello. |",
            "hello. . " to "Hello. |",
            "hello. . . ." to "Hello. |",
            "hello. ..." to "Hello... |",
            "hello..." to "Hello... |",
            "hello    ." to "Hello.  |",
            "hello?  ." to "Hello?  . |",
            "hello.  " to "Hello.  |",
            "hello.   you" to "Hello.   You|",
            // The space after a closing bracket is the keyboard's as well.
            "(hello ) " to "(Hello) |",
            "(hello ) yes" to "(Hello) yes|",
        )) {
            open()
            type(keys)
            assertEquals(keys, expected, ed.toString())
        }
        // Typing over selected text is something else.
        open(text = "Hello.  |x|")
        type(".")
        assertEquals("Hello.  . |", ed.toString())
        open()
        type("hello  ")
        type(" ")
        undo()
        assertEquals("Hello |", ed.toString())
        type(" ")
        assertEquals("Hello  |", ed.toString())
    }

    @Test fun `caps flags in corrected fields`() {
        open(TEXT or CAP_WORDS)
        type("hello world ")
        assertEquals("Hello World |", ed.toString())
        open(TEXT or CAP_CHARACTERS)
        type("hello world ")
        assertEquals("HELLO WORLD |", ed.toString())
        open(TEXT or CAP_CHARACTERS, "I")
        type("t ")
        assertEquals("IT |", ed.toString())
    }

    @Test fun `snippets do not touch passwords`() {
        FluxPrefs(app).putSnippet("@@", "me@example.com")
        open(TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, "my ")
        type("@@ x")
        assertEquals("my @@ x|", ed.toString())
        open(TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        type("@@ ")
        assertEquals("me@example.com |", ed.toString())
    }

    @Test fun `the HUD never shows what is typed in a password field`() {
        for (type in listOf(
            TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        )) {
            open(type)
            kv.clearGhostHud()
            fun check(expected: String, gesture: () -> Unit) {
                gesture()
                assertEquals(expected, hud())
                kv.clearGhostHud()
            }
            check(" | ") { type("hunter zyxxy ") }
            check(" | ") { cycle() }
            check("Deleted | Up undo") { deleteWord() }
            check("Deleted | Up undo (2)") { deleteWord() }
            check("Restored | 1 left") { undo() }
            check("Restored | ") { undo() }
            check(" | ") { undo() }
            assertEquals("hunter zyxxy |", ed.toString())
            check(" | ") { type("ab.") }
            check(" | ") { cycle() }
            assertEquals("hunter zyxxy ab.|", ed.toString())
            check(" | ") { backspace() }
            check(" | ") { type("teh  \n") }
        }
        open()
        type("hunter ")
        deleteWord()
        assertTrue(hud(), hud().startsWith("Deleted \"Hunter\""))
    }

    @Test fun `a large deleted text is one short line above the keys and comes back whole`() {
        val text = "The first line of a letter\nand then ${"so many words that ".repeat(200)}end"
        open()
        report { ed.set("|$text|") }
        deleteWord()
        assertEquals("|", ed.toString())
        assertEquals("Deleted \"The first line of a…\" | Up undo", hud())
        undo()
        assertEquals("$text|", ed.toString())
        assertEquals("Restored \"The first line of a…\" | ", hud())
    }

    @Test fun `quotes in messages are short and whole`() {
        assertEquals("short", "short".quotedShort())
        assertEquals("two lines", " two\n\n lines ".quotedShort())
        assertEquals("exactly twenty four chars", "exactly twenty four chars".quotedShort(25))
        assertEquals("one, two, three, four…", "one, two, three, four, five, six".quotedShort())
        assertEquals("https://example.com/a/ve…", "https://example.com/a/very/long/link".quotedShort())
        // A family is eleven characters, and half of one is somebody else.
        val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66"
        assertEquals("$family$family…", family.repeat(9).quotedShort())
        assertEquals("…", "\n".repeat(3000).plus("x").quotedShort())
    }

    @Test open fun `only masked fields hide the key names`() {
        open(TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        assertTrue(kv.isPasswordField)
        open(TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        assertFalse(kv.isPasswordField)
        ime.onStartInput(field(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD), false)
        assertTrue(kv.isPasswordField)
    }

    // --- The next word changes the one before

    /** A `u` typed towards the `i`, which the engine takes for `I` once `love` comes. */
    private fun typeU() {
        val (x, y) = keyCenters.getValue('u')
        later(120)
        ime.onLetterTap(x + 0.2f * (keyCenters.getValue('i').first - x), y, SystemClock.uptimeMillis(), 60f, 50f, 0f, 'u')
    }

    /** Starts with an empty memory, as it learns what is taken back here. */
    private fun whenU(rest: String) {
        startClean()
        open()
        type("when ")
        typeU()
        type(" ")
        assertEquals("When u |", ed.toString())
        type(rest)
    }

    @Test fun `the word before is changed in one step, and the hint says so`() {
        open()
        type("when ")
        typeU()
        type(" love")
        ed.batches.clear()
        type(" ")
        assertEquals("When I love |", ed.toString())
        // Not once with `u` first.
        assertEquals(listOf("When I love |"), ed.batches.distinct())
        assertEquals("u -> I | Up undo", hud())
        type("so ")
        assertEquals("When I love so |", ed.toString())
    }

    @Test fun `swipe up brings the word before back, and it stays`() {
        for (undoIt in listOf<() -> Unit>({ undo() }, { ime.onSwipeUpUndoOrLearn("1") }, { ime.onHudPillTap() })) {
            whenU("love ")
            undoIt()
            assertEquals("When u love |", ed.toString())
            assertEquals("Reverted -> u | ", hud())
            // There is nothing more to undo.
            undo()
            assertEquals("When u love |", ed.toString())
            type("so ")
            assertEquals("When u love so |", ed.toString())
            // Typing the next word again is no new reason.
            repeat(2) { deleteWord() }
            type("love ")
            assertEquals("When u love |", ed.toString())
            repeat(3) { backspace() }
            type("ve ")
            assertEquals("When u love |", ed.toString())
        }
    }

    @Test fun `the word before comes back after a mark, a deleted space and a deleted word`() {
        whenU("love, ")
        assertEquals("When I love, |", ed.toString())
        undo()
        assertEquals("When u love, |", ed.toString())
        type("so ")
        assertEquals("When u love, so |", ed.toString())

        whenU("love.")
        assertEquals("When I love. |", ed.toString())
        cycle()
        assertEquals("When I love, |", ed.toString())
        cycle()
        assertEquals("When I love? |", ed.toString())
        undo()
        assertEquals("When u love? |", ed.toString())
        type("yes ")
        assertEquals("When u love? Yes |", ed.toString())

        whenU("love ")
        backspace()
        undo()
        assertEquals("When u love|", ed.toString())

        whenU("love ")
        deleteWord()
        assertEquals("When I |", ed.toString())
        undo()
        assertEquals("When I love |", ed.toString())
        undo()
        assertEquals("When u love |", ed.toString())

        // The period first, it came last.
        whenU("love  ")
        assertEquals("When I love. |", ed.toString())
        undo()
        assertEquals("When I love |", ed.toString())
        undo()
        assertEquals("When u love |", ed.toString())
    }

    @Test fun `two corrections at once are undone one by one`() {
        whenU("lvoe ")
        assertEquals("When I love |", ed.toString())
        undo()
        assertEquals("When u love |", ed.toString())
        assertEquals("Reverted -> u | Up learn lvoe", hud())
        undo()
        assertEquals("When u lvoe |", ed.toString())

        whenU("lvoe,")
        assertEquals("When I love, |", ed.toString())
        undo()
        assertEquals("When u love, |", ed.toString())
        undo()
        assertEquals("When u lvoe, |", ed.toString())
    }

    @Test fun `a word that became two can be taken back after the text was read again`() {
        for (deleted in listOf(0, 1)) {
            startClean()
            open()
            type("i needthe ")
            assertEquals("I need the |", ed.toString())
            repeat(deleted) { backspace() }
            ime.onSwipeUpUndoOrLearn("5")
            assertEquals(if (deleted == 0) "I needthe |" else "I needthe|", ed.toString())
        }
        startClean()
        open()
        type("i needthe,")
        cycle()
        assertEquals("I need the? |", ed.toString())
        ime.onSwipeUpUndoOrLearn("5")
        assertEquals("I needthe? |", ed.toString())
    }

    @Test fun `another choice for the last word leaves the change before it undoable`() {
        whenU("love ")
        cycle()
        val last = ed.toString().removePrefix("When I ")
        assertNotEquals("love |", last)
        assertTrue(hud(), hud().endsWith("Up undo u -> I"))
        undo()
        assertEquals("When u $last", ed.toString())
    }

    @Test fun `the word before stays if the text is another by now`() {
        for (now in listOf("When you |", "When U |", "When u, |", "|")) {
            whenU("")
            ed.set(now)
            type("love ")
            assertEquals(now.replace("|", "love |"), ed.toString())
            assertFalse(hud(), "undo" in hud())
            assertEquals(null, engine.peekLastSlot()?.retroNew)
            undo()
            type("so ")
            assertEquals(now.replace("|", "love so |"), ed.toString())
        }
        // The user went elsewhere before the undo.
        whenU("love ")
        report(500) { ed.set("When I love |of it") }
        ime.onFinishInputView(true); settle()
        report(500) { ed.set("When| I love of it") }
        undo()
        assertEquals("When| I love of it", ed.toString())
        // The app wrote something else and did not say so.
        whenU("love ")
        ed.set("When we love |")
        undo()
        assertEquals("When we love |", ed.toString())
    }

    @Test fun `filled text before the word is not changed`() {
        open()
        fill("maria u")
        type(" love ")
        assertEquals("maria u love |", ed.toString())
        // It may be the filled one as far as anyone can tell.
        open()
        fill("maria uma")
        type(" "); typeU(); type(" love ")
        assertEquals("maria uma u love |", ed.toString())
        assertEquals(null, engine.peekLastSlot()?.retroNew)
        // What the user typed is.
        startClean()
        open()
        fill("maria")
        type(" "); typeU(); type(" love ")
        assertEquals("maria I love |", ed.toString())
        undo()
        assertEquals("maria u love |", ed.toString())
    }

    @Test fun `nothing before is changed where text stays as typed`() {
        for (info in listOf(username(), field(TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD))) {
            open(info, "do ")
            typeU()
            type(" love ")
            assertEquals("do u love |", ed.toString())
        }
    }

    @Test fun `an app that reports late does not take the undo away`() {
        whenU("love")
        report(500) { type(" ") }
        assertEquals("When I love |", ed.toString())
        undo()
        assertEquals("When u love |", ed.toString())
    }

    @Test fun `screen readers hear what an autocorrection replaced`() {
        val spoken = ArrayList<String>()
        val manager = app.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        shadowOf(manager).setEnabled(true)
        fun listen() = object : FrameLayout(app) {
            override fun requestSendAccessibilityEvent(child: View, event: AccessibilityEvent): Boolean {
                if (event.eventType == AccessibilityEvent.TYPE_ANNOUNCEMENT) spoken += event.text.joinToString("")
                return true
            }
        }.addView(kv)
        listen()
        open()
        type("hello teh ")
        // This correction has alternatives, so the pill has no room for the typed word.
        assertTrue(hud(), hud().startsWith("the | Down "))
        assertEquals(listOf("Autocorrected teh to the"), spoken)
        spoken.clear()
        for (next in listOf("love ", "lvoe ")) {
            whenU("")
            listen()
            type(next)
        }
        assertEquals(listOf("Changed u to I", "Changed u to I. Autocorrected lvoe to love"), spoken)
    }

    // --- Swipe up takes back, also when the user has typed on

    /** The user reads the result for a moment. */
    private fun pause() = later(2500)

    @Test fun `a correction is taken back from behind the next letters`() {
        open()
        type("hello teh wo")
        assertEquals("Hello the wo|", ed.toString())
        undo()
        assertEquals("Hello teh wo|", ed.toString())
        assertEquals("the word is still open", 10 to 12, ed.composingStart to ed.composingEnd)
        type("rld ")
        assertEquals("Hello teh world |", ed.toString())
    }

    @Test fun `later than two seconds the word being typed is meant`() {
        open()
        type("hello teh ")
        pause()
        type("zorbl")
        undo()
        assertEquals("Hello the zorbl |", ed.toString())
        assertTrue(hud(), hud().startsWith("Learned \"zorbl\""))
        // It took nothing back, so the correction can still go: one word was finished after it.
        undo()
        assertEquals("Hello teh zorbl |", ed.toString())
    }

    @Test fun `one word later a correction can be taken back, two words later not`() {
        open()
        type("hello teh ")
        pause()
        type("world ")
        pause()
        undo()
        assertEquals("Hello teh world |", ed.toString())
        startClean()
        open()
        type("hello teh ")
        pause()
        type("world is ")
        pause()
        undo()
        assertEquals("Hello the world is |", ed.toString())
    }

    @Test fun `up again takes back the act before, and down puts them back`() {
        open()
        type("hello teh wrold ")
        assertEquals("Hello the world |", ed.toString())
        undo()
        assertEquals("Hello the wrold |", ed.toString())
        undo()
        assertEquals("Hello teh wrold |", ed.toString())
        cycle()
        assertEquals("Hello the wrold |", ed.toString())
        cycle()
        assertEquals("Hello the world |", ed.toString())
        undo()
        assertEquals("Hello the wrold |", ed.toString())
        // A letter ends that: then swipe down is about the last word.
        type("a")
        cycle()
        assertFalse("$ed", "world" in ed.toString())
    }

    @Test fun `what down puts back is not remembered as the user's word`() {
        open()
        type("hello teh ")
        undo()
        cycle()
        assertEquals("Hello the |", ed.toString())
        assertFalse("teh" in learnedWords().map { it.lowercase() })
        open()
        type("hello teh ")
        assertEquals("Hello the |", ed.toString())
    }

    @Test fun `a deleted word comes back in front of what was typed since`() {
        open(text = "the quick brown ")
        deleteWord()
        type("re")
        undo()
        assertEquals("the quick brown re|", ed.toString())
        type("d ")
        assertEquals("the quick brown red |", ed.toString())
    }

    @Test fun `a word that was deleted while it was typed goes on where it was`() {
        open(text = "the quick ")
        type("brow")
        deleteWord()
        assertEquals("the quick |", ed.toString())
        type("n")
        undo()
        assertEquals("the quick brown|", ed.toString())
        cycle()
        assertEquals("the quick n|", ed.toString())
        undo()
        type(" ")
        assertEquals("the quick brown |", ed.toString())
    }

    @Test fun `what is left of a word does not go together with the next one`() {
        open()
        type("Tim zylka ")
        repeat(9) { ime.onBackspaceTap(fromRepeat = false) }
        assertEquals("T|", ed.toString())
        deleteWord()
        type("in")
        assertEquals("In|", ed.toString())
        undo()
        assertEquals("In |", ed.toString())
        open(text = "so bro")
        deleteWord()
        type("wn")
        undo()
        assertEquals("so wn |", ed.toString())
    }

    @Test fun `the period of two spaces is taken back from behind the next word`() {
        open()
        type("hello world  ")
        assertEquals("Hello world. |", ed.toString())
        type("An")
        undo()
        assertEquals("Hello world An|", ed.toString())
    }

    @Test fun `a word before is taken back from behind the next letters`() {
        whenU("love t")
        assertEquals("When I love t|", ed.toString())
        undo()
        assertEquals("When u love t|", ed.toString())
        type("his ")
        assertEquals("When u love this |", ed.toString())
    }

    @Test fun `a new line does not end it, but sending does`() {
        open(field(TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE, options = EditorInfo.IME_FLAG_NO_ENTER_ACTION))
        type("hello teh")
        enter()
        ed.set("Hello the\n|")
        undo()
        assertEquals("Hello teh\n|", ed.toString())
        // The app takes the key and sends.
        open(field(TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE, options = EditorInfo.IME_FLAG_NO_ENTER_ACTION), "hello ")
        deleteWord()
        type("hi")
        enter()
        ed.set("|")
        undo()
        assertEquals("|", ed.toString())
    }

    @Test fun `swipe up changes nothing where the text is another`() {
        for (now in listOf("Hello them |", "Hallo the |", "the |", "|", "Hello th| world", "Hello |the| ")) {
            open()
            type("hello teh ")
            ed.set(now)
            undo()
            assertEquals(now, ed.toString())
        }
    }

    @Test fun `a digit comes where nothing has just been changed`() {
        fun digit() = ime.onSwipeUpUndoOrLearn("5")
        open()
        type("hello teh ")
        digit()
        assertEquals("Hello teh |", ed.toString())
        digit()
        assertEquals("Hello teh 5|", ed.toString())
        // The user has gone on.
        startClean()
        open()
        type("hello teh ")
        type("world ")
        digit()
        assertEquals("Hello the world 5|", ed.toString())
        open(text = "one two ")
        deleteWord()
        digit()
        assertEquals("one two |", ed.toString())
    }

    @Test fun `a digit is typed behind anything that did not come with the change`() {
        fun digit() = ime.onSwipeUpUndoOrLearn("5")
        for ((typed, want) in listOf(
            "hello teh (" to "Hello the (5|",
            "hello teh -" to "Hello the -5|",
            "hello teh - " to "Hello the - 5|",
            "hello teh \"" to "Hello the \"5|",
            // The mark ended the word, so it came with the change, also if it is another one by now.
            "hello teh," to "Hello teh, |",
        )) {
            startClean()
            open()
            type(typed)
            digit()
            assertEquals(want, ed.toString())
            assertEquals(!want.contains('5'), "teh" in learned())
        }
        startClean()
        open()
        type("i needthe,")
        cycle()
        digit()
        assertEquals("I needthe? |", ed.toString())
        open(field(TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE, options = EditorInfo.IME_FLAG_NO_ENTER_ACTION))
        type("hello wrold\n")
        ed.set("Hello world\n|")
        digit()
        assertEquals("Hello world\n5|", ed.toString())
        open(text = "costs about ")
        deleteWord()
        type("$")
        digit()
        assertEquals("costs $5|", ed.toString())
        // Nor does it undo anything while a word is typed.
        open()
        type("hello wrold wo")
        digit()
        assertEquals("Hello world wo |", ed.toString())
    }

    private fun learned() = engine.brainInspector().learned.map { it.word }

    @Test fun `a word typed in place of a cleared one is not glued to it`() {
        for ((typed, pause) in listOf("zylka " to 3000L, "zylka " to 0L, "zylka" to 0L)) {
            startClean()
            open(text = "dear ")
            type("zylla")
            deleteWord()
            type(typed)
            later(pause)
            undo()
            assertEquals("dear zylka |", ed.toString())
            cycle()
            undo()
            undo()
            assertEquals("dear zylla zylka |", ed.toString())
            cycle()
            assertEquals("dear zylka |", ed.toString())
        }
        open(text = "one two")
        deleteWord()
        type("or ")
        undo()
        assertEquals("one two or |", ed.toString())
        open(text = "two ")
        deleteWord()
        ed.set(" x|")
        undo()
        assertEquals("two x|", ed.toString())
    }

    // --- What swipe up teaches

    /** The user's words and rejected corrections. */
    private fun taught() = engine.brainInspector().run { learned.toSet() to anti.toSet() }

    @Test fun `down forgets what the last up has taught, and nothing else`() {
        fun play(text: String, ups: Int, downs: Int) {
            type(text)
            repeat(ups) { undo() }
            repeat(downs) { cycle() }
        }
        for (word in listOf("qwork", "zylka")) {
            startClean()
            open()
            play("so i $word ", ups = 2, downs = 1)
            assertEquals("So I $word |", ed.toString())
            assertEquals(listOf(word), learned())
            type("my $word ")
            assertEquals("So I $word my $word |", ed.toString())
        }
        startClean()
        open()
        type("yo ucan ")
        val moved = ed.toString().dropLast(1)
        assertNotEquals("Yo ucan ", moved)
        play("", ups = 1, downs = 1)
        assertEquals("$moved|", ed.toString())
        play("qwork ", ups = 2, downs = 1)
        assertEquals("${moved}qwork |", ed.toString())
        assertEquals(listOf("qwork"), learned())
    }

    @Test fun `as many downs as ups forget all of it`() {
        for ((text, ups) in listOf(
            "so teh wrold " to 2, "so i qwork " to 2, "yo ucan qwork " to 2, "so i zylka " to 2, "so teh wrold, " to 2,
        )) {
            startClean()
            open()
            type(if (text.endsWith(", ")) text.trimEnd() else text)
            val shown = ed.toString()
            val before = taught()
            repeat(ups) { undo() }
            assertNotEquals(text, shown, ed.toString())
            repeat(ups) { cycle() }
            assertEquals(shown, ed.toString())
            assertEquals(text, before, taught())
            type("a ")
            assertEquals(text, before, taught())
        }
        startClean()
        open()
        type("so teh wrold ")
        repeat(2) { undo() }
        repeat(2) { cycle() }
        type("my wrold ")
        assertEquals("So the world my world |", ed.toString())
        assertEquals(emptyList<String>(), learned())
    }

    @Test fun `up after down teaches the same again`() {
        for (text in listOf("qwork ", "some thing ", "so teh ", "yo ucan ")) {
            startClean()
            open()
            type(text)
            undo()
            val shown = ed.toString()
            val once = taught()
            cycle()
            undo()
            assertEquals(shown, ed.toString())
            assertEquals(text, once.first, taught().first)
            assertEquals(text, once.second.map { it.raw to it.rejected }.toSet(), taught().second.map { it.raw to it.rejected }.toSet())
        }
        type("my ")
        open()
        type("yo ucan ")
        assertEquals("Yo ucan |", ed.toString())
    }

    // --- Snippets, marks and spaces that come and go

    @Test fun `a snippet is taken back like a correction, but teaches nothing`() {
        FluxPrefs(app).putSnippet("spr", "Springfield")
        FluxPrefs(app).putSnippet("adr", "1 Main Street")
        FluxPrefs(app).putSnippet("@@", "me@example.com")
        startService()
        open()
        type("see teh spr ")
        assertEquals("See the Springfield |", ed.toString())
        val before = taught()
        undo()
        assertEquals("See the spr |", ed.toString())
        assertEquals(before, taught())
        undo()
        assertEquals("See teh spr |", ed.toString())
        cycle()
        assertEquals("See the spr |", ed.toString())
        cycle()
        assertEquals("See the Springfield |", ed.toString())
        assertEquals(before, taught())

        for ((typed, there, back) in listOf(
            Triple("adr ", "at 1 Main Street |", "at adr |"),
            Triple("spr.", "at Springfield. |", "at spr. |"),
            Triple("adr ok", "at 1 Main Street ok|", "at adr ok|"),
            Triple("@@ ", "at me@example.com |", "at @@ |"),
        )) {
            open(text = "at ")
            type(typed)
            assertEquals(there, ed.toString())
            undo()
            assertEquals(back, ed.toString())
            cycle()
            assertEquals(there, ed.toString())
            undo()
            assertEquals(back, ed.toString())
        }
    }

    @Test fun `a period that ended a sentence after all can be one in a word again`() {
        for (word in listOf("hello", "dont")) {
            startClean()
            open()
            type("$word.com")
            val joined = ed.toString()
            assertTrue(joined, joined.endsWith(".com|"))
            undo()
            val split = ed.toString()
            assertTrue(split, split.endsWith(". Com|"))
            cycle()
            assertEquals(joined, ed.toString())
            assertEquals("the word is still open", "com", ed.buffer.substring(ed.composingStart, ed.composingEnd))
            undo()
            assertEquals(split, ed.toString())
            cycle()
            type(" ")
            assertEquals("${joined.dropLast(1)} |", ed.toString())
        }
    }

    @Test fun `Down goes back through every Up, also those that only taught or ended a word`() {
        for (typed in listOf("so teh is ", "so teh is", "so zylka teh is ", "so teh zylka ", "so teh dont.com")) {
            startClean()
            open()
            type(typed)
            val seen = arrayListOf(ed.toString())
            val before = taught()
            // The second one finds nothing left to do for the last word, or does it.
            repeat(2) { undo(); seen += ed.toString() }
            assertFalse(typed, seen[0] == seen[2])
            for (text in seen.dropLast(1).reversed()) {
                cycle()
                assertEquals(typed, text, ed.toString())
            }
            assertEquals(typed, before, taught())
        }
    }

    @Test fun `letters behind digits stay as typed`() {
        for ((typed, there) in listOf("2nd" to "2nd", "10mg" to "10mg", "3pm" to "3pm", "3D" to "3D", "covid19s" to "covid19s", "5teh" to "5teh")) {
            open(text = "the ")
            type("$typed ")
            assertEquals("the $there |", ed.toString())
            type("teh ")
            assertEquals("the $there the |", ed.toString())
            open()
            type("$typed wolrd ")
            val first = there.replaceFirstChar { it.uppercase() }
            assertEquals("$first world |", ed.toString())
        }
    }

    @Test fun `a mark that goes leaves the space between the words`() {
        for ((text, there) in listOf(
            "I saw him. |today" to "I saw him |today",
            "I saw him.| today" to "I saw him| today",
            "foo.|bar" to "foo|bar",
            "I (saw) |today" to "I (saw |today",
            // Here it stood in front of the mark already.
            "I saw -|" to "I saw |",
            "I saw -|today" to "I saw |today",
            "I saw \n|" to "I saw |",
        )) {
            open()
            report(500) { ed.set(text) }
            deleteWord()
            assertEquals(there, ed.toString())
            undo()
            assertEquals(text, ed.toString())
            cycle()
            assertEquals(there, ed.toString())
            undo()
            assertEquals(text, ed.toString())
        }
    }

    @Test fun `a word that is ended in front of a space gets no second one`() {
        for (end in listOf(this::undo, this::cycle)) {
            startClean()
            open()
            report(500) { ed.set("I saw| today") }
            type(" zylka")
            val open = ed.toString()
            assertEquals("I saw zylka| today", open)
            end()
            assertFalse("$ed", "  " in ed.toString().replace("|", ""))
            assertTrue("$ed", ed.toString().endsWith("|today"))
            if (end == this::undo) {
                cycle()
                assertEquals(open, ed.toString())
                assertEquals("zylka", ed.buffer.substring(ed.composingStart, ed.composingEnd))
                undo()
                assertEquals("I saw zylka |today", ed.toString())
            }
        }
    }

    @Test fun `what the app has marked is not typed anew`() {
        for ((typed, there) in listOf("s" to "Anna Smiths", "'s" to "Anna Smith's")) {
            open(text = "hi Anna Smith")
            val mark = StyleSpan(Typeface.BOLD)
            ed.buffer.setSpan(mark, 3, 13, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            type(typed)
            assertEquals("hi $there|", ed.toString())
            assertEquals(3 to 13, ed.buffer.getSpanStart(mark) to ed.buffer.getSpanEnd(mark))
            assertTrue("$typed ${ed.composingStart}", ed.composingStart == -1 || ed.composingStart >= 13)
            type(" teh ")
            assertEquals("hi $there the |", ed.toString())
        }
    }

    @Test fun `up on a word that was typed anew is about that word`() {
        for ((wrong, right) in listOf("zylla" to "zylka", "wrodl" to "wrong")) {
            startClean()
            open(text = "dear ")
            type(wrong)
            deleteWord()
            type(right)
            undo()
            assertEquals("dear $right |", ed.toString())
            // The same for a word that was finished.
            open(text = "dear $wrong ")
            deleteWord()
            type(right)
            undo()
            assertEquals("dear $right |", ed.toString())
        }
        for (rest in listOf("fo", "fox")) {
            open(text = "the quick brown ")
            deleteWord()
            type(rest)
            undo()
            assertEquals("the quick brown $rest|", ed.toString())
        }
    }

    @Test fun `the first word gets its capital again after a swipe left`() {
        open()
        type("helo")
        deleteWord()
        assertEquals(ShiftMode.ONE_SHOT, shiftMode)
        type("teh ")
        assertEquals("The |", ed.toString())
    }

    @Test fun `a letter that is faster than the app's new line starts a word`() {
        open(field(TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE, options = EditorInfo.IME_FLAG_NO_ENTER_ACTION))
        type("one two")
        assertEquals("One two|", ed.toString())
        ed.isLate = true
        enter()
        type("on")
        assertEquals("One two\nOn|", ed.toString())
        type("e teh ")
        assertEquals("One two\nOne the |", ed.toString())
        // Back in the line before, a letter is part of its word again.
        ed.isLate = false
        enter()
        report(500) { ed.set("One tw|\n") }
        type("o ")
        assertEquals("One two |\n", ed.toString())
    }

    @Test fun `swipe up does what the hint says before older changes`() {
        fun swipeTo(word: String) = repeat(6) { if (" $word " !in ed.toString()) cycle() }
        startClean()
        open()
        type("hello teh wrold ")
        swipeTo("wrold")
        assertEquals("Hello the wrold |", ed.toString())
        assertTrue(hud(), hud().endsWith("Up learn"))
        undo()
        assertEquals("Hello the wrold |", ed.toString())
        assertEquals(listOf("wrold"), learned())
        undo()
        assertEquals("Hello teh wrold |", ed.toString())
        assertEquals(setOf("wrold", "teh"), learned().toSet())
        repeat(2) { cycle() }
        assertEquals("Hello the wrold |", ed.toString())
        assertEquals("forgets both", emptyList<String>(), learned())

        for (end in listOf(" ", ", ")) {
            startClean()
            open()
            type("hello teh zylka$end".trimEnd() + if (end == " ") " " else "")
            undo()
            assertEquals("Hello the zylka$end|", ed.toString())
            assertEquals(listOf("zylka"), learned())
            undo()
            assertEquals("Hello teh zylka$end|", ed.toString())
        }
        // Where nothing is learned, there is only the change.
        startClean()
        open(field(TEXT, options = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING))
        type("hello teh zylka ")
        undo()
        assertEquals("Hello teh zylka |", ed.toString())
    }

    @Test fun `a kept word can be typed on`() {
        startClean()
        open(text = "so ")
        type("zorb")
        undo()
        assertEquals("so zorb |", ed.toString())
        cycle()
        assertEquals("so zorb|", ed.toString())
        assertEquals(3 to 7, ed.composingStart to ed.composingEnd)
        type("el")
        assertEquals("so zorbel|", ed.toString())
        undo()
        type("is ")
        assertEquals(listOf("zorbel"), learned())
    }

    @Test fun `down restores what was learned before`() {
        for ((word, typed) in listOf("McZorb" to "mczorb", "eBay" to "ebay")) {
            for (rest in listOf("", "no", "no ")) {
                startClean()
                open(text = "my ")
                type("$word is so ")
                assertEquals(listOf(word), learnedWords().filter { it.equals(word, ignoreCase = true) })
                open(text = "my ")
                type("$typed $rest")
                val before = engine.brainInspector()
                assertEquals("my $word $rest|", ed.toString())
                undo()
                // In the middle of a word this was about that word.
                if (rest != "no") {
                    assertEquals("my $typed $rest|", ed.toString())
                    assertTrue(typed in learned())
                }
                cycle()
                assertEquals("my $word $rest|", ed.toString())
                assertEquals(before.learned.toSet(), engine.brainInspector().learned.toSet())
                assertEquals(before.anti.toSet(), engine.brainInspector().anti.toSet())
            }
        }
        // A change of the word before teaches no word.
        whenU("love ")
        engine.learnWord("u")
        val before = engine.brainInspector()
        undo()
        cycle()
        assertEquals("When I love |", ed.toString())
        assertEquals(before.learned, engine.brainInspector().learned)
        assertEquals(before.anti, engine.brainInspector().anti)
    }

    @Test fun `a name kept at the start of a sentence keeps its capital`() {
        startClean()
        open()
        type("london")
        undo()
        type("is nice ")
        assertEquals(listOf("London"), learned())
        open(text = "in ")
        type("london ")
        assertEquals("in London |", ed.toString())
    }

    @Test fun `an I that got its capital is not in the way`() {
        startClean()
        open(text = "so ")
        type("i zyl")
        undo()
        assertEquals("so I zyl |", ed.toString())
        type("and ")
        assertEquals(listOf("zyl"), learned())
        // One word later it goes, but only there.
        open(text = "so ")
        type("i like ")
        undo()
        assertEquals("so i like |", ed.toString())
        assertFalse("i" in learned())
        open(text = "so ")
        type("i am ")
        assertEquals("so I am |", ed.toString())
    }

    @Test fun `swipe down works in an app that starts the input anew each time`() {
        startClean()
        open()
        for (word in listOf("hello ", "that ", "teh ")) {
            type(word)
            restart()
        }
        assertEquals("Hello that the |", ed.toString())
        undo()
        restart()
        assertEquals("Hello that teh |", ed.toString())
        cycle()
        restart()
        assertEquals("Hello that the |", ed.toString())
        assertEquals(emptyList<String>(), learned())
        deleteWord()
        restart()
        undo()
        restart()
        cycle()
        restart()
        assertEquals("Hello that |", ed.toString())
        // Not where the text is another by now.
        undo()
        restart()
        ed.set("Hello them |")
        restart()
        ed.set("Hello that the |")
        cycle()
        assertNotEquals("Hello that |", ed.toString())
    }

    @Test fun `a kept word is learned when the user goes elsewhere`() {
        startClean()
        open(text = "so ")
        type("teh ")
        pause()
        type("zorbl")
        // The report of that comes late.
        report(500) { undo() }
        assertEquals(emptyList<String>(), learned())
        report(500) { ed.set("so the| zorbl ") }
        assertEquals(listOf("zorbl"), learned())
        backspace()
        assertEquals(listOf("zorbl"), learnedWords())
    }

    @Test fun `text with marks of the app is not written again`() {
        for (isBold in listOf(true, false)) {
            startClean()
            open()
            type("hello teh ")
            val at = ed.selStart
            val name = if (isBold) "Anna" else "@Anna"
            report(500) {
                ed.buffer.insert(at, "$name ")
                if (isBold) ed.buffer.setSpan(StyleSpan(Typeface.BOLD), at, at + 4, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                Selection.setSelection(ed.buffer, at + name.length + 1)
            }
            undo()
            assertEquals("Hello the $name |", ed.toString())
            assertEquals(if (isBold) 1 else 0, ed.buffer.getSpans(0, ed.buffer.length, StyleSpan::class.java).size)
        }
        // What the user types in bold is their own.
        open()
        ed.buffer.setSpan(StyleSpan(Typeface.BOLD), 0, 0, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        type("hello wrold and ")
        undo()
        assertEquals("Hello wrold and |", ed.toString())
    }

    @Test fun `a kept word is learned with the next one`() {
        fun learned() = engine.brainInspector().learned.map { it.word }
        startClean()
        open(text = "so ")
        type("zorbl")
        undo()
        assertEquals("so zorbl |", ed.toString())
        assertEquals(emptyList<String>(), learned())
        type("is ")
        assertEquals(listOf("zorbl"), learned())
        // Not if the user corrects it by hand.
        type("quuxy")
        undo()
        repeat(2) { backspace() }
        type("z ")
        type("so ")
        assertFalse("quuxy" in learned())
        // The capital was not theirs.
        open()
        type("flibber")
        undo()
        assertEquals("Flibber |", ed.toString())
        assertTrue("flibber" in learnedWords())
    }

    @Test fun `nothing private is learned by taking back late`() {
        startClean()
        open(field(TEXT).apply { imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING })
        type("hello teh wo")
        undo()
        assertEquals("Hello teh wo|", ed.toString())
        type("rld zorbl")
        pause()
        undo()
        type("is ")
        assertEquals(emptyList<String>(), learnedWords())
    }

    @Test fun `nothing deleted in one field comes back in another`() {
        open(field(TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD))
        type("abc")
        deleteWord()
        open(id = 2)
        undo()
        assertEquals("|", ed.toString())
        cycle()
        assertEquals("|", ed.toString())
    }

    /**
     * Swipe Up gives the text as it was before the keyboard's newest change, with everything that was typed since. Or it
     * changes nothing, but can end the word being typed. That is only right if they have typed on.
     */
    @Test fun `whatever the user does, swipe up keeps what they typed`() {
        /** What the text would be without the change, and what it became. */
        class Change(val without: String, val with: String)
        val words = "hello world the teh wrold quick brown dont lvoe love u i when jumpd recieve this that needthe back space".split(' ')
        for (seed in 1..60) {
            val random = Random(seed)
            val log = StringBuilder("seed $seed:")
            open()
            // What is on the text now has been typed or changed in this order.
            val changes = ArrayDeque<Change>()
            fun text() = ed.toString().also { assertTrue("$log $it", it.endsWith("|")) }.removeSuffix("|")
            fun forgetGone() {
                while (changes.isNotEmpty() && !text().startsWith(changes.last().with)) changes.removeLast()
            }
            fun step(name: String, act: () -> Unit) {
                log.append(' ').append(name)
                report(if (random.nextInt(4) == 0) 600 else random.nextLong(1, 90), act)
            }
            var taken = 0
            repeat(12) {
                val before = text()
                when (random.nextInt(13)) {
                    in 0..5 -> {
                        val word = words.random(random)
                        val part = if (random.nextInt(3) == 0) word.take(random.nextInt(1, word.length + 1)) else word
                        for (c in part) {
                            val old = text()
                            step(c.toString()) { type(c.toString()) }
                            if (!text().startsWith(old)) changes.clear()
                            // It goes on with a finished word.
                            while (changes.lastOrNull()?.with == old && old.lastOrNull()?.isLetter() == true) changes.removeLast()
                        }
                        if (part == word) {
                            val old = text()
                            step("_") { space() }
                            // A mark can take the place of the space.
                            if (text() != "$old ") changes += Change(old, text().dropLast(1))
                        }
                    }
                    6 -> if (before.isNotEmpty()) {
                        step("space") { space() }
                        // The second space only asked for the period.
                        if (text() != "$before " && text() != before) changes += Change(before.trimEnd() + " ", text())
                    }
                    7 -> if (before.isNotEmpty()) {
                        step("delete") { deleteWord() }
                        // The space in front may go too.
                        val space = if (text().endsWith(' ') && before.endsWith(' ')) 1 else 0
                        changes += Change(before.dropLast(space), text().dropLast(space))
                    }
                    10, 11 -> if (before.isNotEmpty()) {
                        val mark = ",.!?".random(random).toString()
                        step(mark) { symbol(mark) }
                        // Now it is the user's own.
                        if (text() == before) changes.removeLastOrNull()
                        val plain = before.trimEnd() + mark + " "
                        val isOpen = before.last() != ' '
                        if (text() != plain && isOpen) changes += Change(plain.dropLast(2), text().dropLast(2)) else forgetGone()
                    }
                    12 -> step("restart") { restart() }
                    8 -> later(random.nextLong(0, 3000)).also { log.append(" ...") }
                    9 -> if (before.isNotEmpty()) {
                        step("back") { backspace() }
                        forgetGone()
                    }
                }
                if (random.nextInt(3) > 0) return@repeat
                val now = text()
                val wasOpen = ed.composingStart >= 0
                step("UP") { undo() }
                val after = text()
                if (after == now || wasOpen && after == "$now ") {
                    // In an empty field it could have been sent.
                    val isMissed = !wasOpen && now.isNotBlank() && changes.lastOrNull()?.let {
                        now.startsWith(it.with) && now.removePrefix(it.with).isBlank()
                    } == true
                    assertFalse("$log // $now", isMissed)
                    return@repeat
                }
                val change = changes.removeLastOrNull() ?: throw AssertionError("$log // $now // $after")
                assertTrue("$log $now", now.startsWith(change.with))
                val rest = now.removePrefix(change.with)
                // Two words stay two, unless the one being typed goes on with what was cleared.
                val areTwo = change.without.lastOrNull()?.isLetter() == true && rest.firstOrNull()?.isLetter() == true
                val expected = change.without + (if (areTwo && !(wasOpen && ' ' !in rest)) " " else "") + rest
                if (after != expected) {
                    // Two words were changed at once: the one before comes first.
                    step("UP") { undo() }
                    assertEquals("$log // $now // $after", expected, text())
                }
                taken++
                if (random.nextBoolean()) {
                    // Swipe down brings back exactly what was there.
                    val undone = text()
                    if (after == expected) {
                        step("DOWN") { cycle() }
                        assertEquals("$log // $undone", now, text())
                        changes += change
                    }
                }
            }
            takenBack += taken
        }
        assertTrue("$takenBack", takenBack > 30)
    }

    private var takenBack = 0

    // --- Before and without the keys on the screen

    private fun startWithoutView() {
        stopService()
        startService(hasView = false)
    }

    @Test open fun `everything works without a view`() {
        startWithoutView()
        open()
        ime.typeAll("hello teh ")
        assertEquals("Hello the |", ed.toString())
        undo()
        assertEquals("Hello teh |", ed.toString())
        cycle()
        assertEquals("Hello the |", ed.toString())
        deleteWord()
        assertEquals("Hello |", ed.toString())
        undo()
        shift()
        ime.typeAll("anna")
        assertEquals("Hello the Anna|", ed.toString())
        symbol("!")
        assertEquals("Hello the Anna! |", ed.toString())
        capsLock()
        ime.typeAll("so ")
        shift()
        ime.typeAll("be")
        backspace()
        enter()
        assertEquals("Hello the Anna! SO b|", ed.toString())
        assertEquals(listOf(KeyEvent.KEYCODE_ENTER), ed.keys)
        ime.onFinishInputView(true)
        ime.onFinishInput()
    }

    /** Letters without a place. */
    private fun FluxKeyImeService.typeAll(text: String) {
        for (c in text) {
            later(120)
            if (c == ' ') {
                onSpaceTap(SystemClock.uptimeMillis())
            } else {
                val (x, y) = keyCenters.getValue(c)
                val now = SystemClock.uptimeMillis()
                typeLetter(c, now) { case -> engine.pushTap(x, y, now, 0f, 0f, 0f, case).first }
            }
        }
    }

    @Test open fun `a view that never was on the screen shows the shift state`() {
        startWithoutView()
        open(text = "so ")
        shift(); capsLock()
        val view = ime.onCreateInputView() as KeyboardCanvasView
        assertEquals(ShiftMode.CAPS_LOCK, view.shiftMode)
        ime.typeAll("no")
        assertEquals("so NO|", ed.toString())
        shift()
        assertEquals(ShiftMode.LOWER, view.shiftMode)
    }

    @Test open fun `the source of a letter can know its case`() {
        open(text = "so ")
        val case = ArrayList<LetterCase>()
        for ((c, own) in listOf('a' to LetterCase.SHIFT, 'b' to LetterCase.LOWER, 'c' to null)) {
            shift()
            val (x, y) = keyCenters.getValue(c)
            later(100)
            ime.typeLetter(c, SystemClock.uptimeMillis(), own) {
                case += it
                engine.pushTap(x, y, SystemClock.uptimeMillis(), 0f, 0f, 0f, it).first
            }
            assertEquals(ShiftMode.LOWER, shiftMode)
        }
        assertEquals("so AbC|", ed.toString())
        assertEquals(listOf(LetterCase.SHIFT, LetterCase.LOWER, LetterCase.SHIFT), case)
    }

    @Test fun `a letter that comes before the keyboard is shown stays in its word`() {
        startClean()
        val info = field(TEXT or CAP_SENTENCES).apply { fieldId = 7 }
        ed = FakeEditor(app, "", queued)
        info.initialSelStart = 0
        info.initialSelEnd = 0
        ime.onCreateInputMethodInterface().startInput(ed.ic, info)
        type("t")
        ime.onStartInputView(info, false)
        settle()
        assertEquals(0 to 1, ed.composingStart to ed.composingEnd)
        assertEquals(ShiftMode.LOWER, shiftMode)
        type("eh ")
        assertEquals("The |", ed.toString())
        undo()
        assertEquals("Teh |", ed.toString())
        // The engine still knew that the capital was not the user's.
        assertEquals(listOf("teh"), learnedWords())
    }

    @Test fun `what was typed before the keyboard is shown can still be undone`() {
        for ((typed, want) in listOf("teh " to "Teh |", "hello teh, " to "Hello teh, |")) {
            startClean()
            val info = field(TEXT or CAP_SENTENCES).apply { fieldId = 7 }
            ed = FakeEditor(app, "", queued)
            info.initialSelStart = 0
            info.initialSelEnd = 0
            ime.onCreateInputMethodInterface().startInput(ed.ic, info)
            type(typed)
            val shown = ed.toString()
            ime.onStartInputView(info, false)
            settle()
            undo()
            assertEquals(want, ed.toString())
            cycle()
            assertEquals(shown, ed.toString())
            // The same with the keyboard gone in between.
            ime.onFinishInputView(false)
            type("wrold ")
            ime.onStartInputView(info, false)
            undo()
            assertTrue("$ed", ed.toString().endsWith("rold |"))
        }
    }

    // --- Real keys

    private fun press(text: String) {
        for (c in text) {
            later(130)
            val now = SystemClock.uptimeMillis()
            if (c == ' ') {
                ime.onSpaceTap(now)
            } else {
                val case = if (c.isUpperCase()) LetterCase.SHIFT else null
                ime.typeLetter(c.lowercaseChar(), now, case) { engine.pushPress(c.lowercaseChar(), now, it, shiftHeld = false).first }
            }
        }
    }

    @Test fun `a space off by one letter is one change of two words`() {
        startClean()
        open(text = "see ")
        press("th ecat ")
        assertEquals("see the cat |", ed.toString())
        assertEquals("th ecat -> the cat | Up undo", hud())
        undo()
        assertEquals("see th ecat |", ed.toString())
        assertEquals("nothing is learned of the pieces", emptyList<String>(), learned())
        cycle()
        assertEquals("see the cat |", ed.toString())
        assertEquals(emptyList<AntiCorrectionEntry>(), engine.brainInspector().anti)
        for ((rest, want) in listOf("sleep " to "see th ecat sleep |", "sl" to "see th ecat sl|", "" to "see th ecat |")) {
            startClean()
            open(text = "see ")
            press("th ecat $rest")
            undo()
            assertEquals(want, ed.toString())
            assertEquals(emptyList<String>(), learned())
            // The user wants it so.
            assertEquals(listOf("th ecat" to "the cat"), engine.brainInspector().anti.map { it.raw to it.rejected })
        }
        startClean()
        open(text = "see ")
        press("th ecat")
        symbol(",")
        assertEquals("see the cat, |", ed.toString())
        ime.onSwipeUpUndoOrLearn("5")
        assertEquals("see th ecat, |", ed.toString())
        // A space deleted by hand changes nothing about it.
        startClean()
        open(text = "see ")
        press("th ecat ")
        backspace()
        undo()
        assertEquals("see th ecat|", ed.toString())
    }

    @Test fun `no letter is lost if the word before a moved space is gone`() {
        for (now in listOf("see 5 |", "see TH |", "|")) {
            startClean()
            open(text = "see ")
            press("th ")
            ed.set(now)
            press("ecat ")
            assertEquals(now.replace("|", "ecat |"), ed.toString())
            assertFalse(hud(), "undo" in hud())
            undo()
            assertEquals(now.replace("|", "ecat |"), ed.toString())
        }
        startClean()
        open()
        fill("maria th")
        press(" ecat ")
        assertEquals("maria th ecat |", ed.toString())
    }

    @Test fun `words with letters that the engine does not know stay as typed`() {
        for ((typed, want) in listOf(
            "schön " to "schön |", "élan " to "élan |", "naïve " to "naïve |", "Ärger " to "Ärger |", "ÉLAN " to "ÉLAN |",
            "привет " to "привет |", "teh schön teh " to "the schön the |", "schönteh, wrold " to "schönteh, world |",
            "l'été " to "l'été |",
        )) {
            open(text = "so ")
            for (c in typed) if (c.isLetter() || c == ' ') press(c.toString()) else symbol(c.toString())
            assertEquals("so $want", ed.toString())
        }
        startClean()
        open()
        press("élan ")
        assertEquals("Élan |", ed.toString())
        press("vital  ")
        assertEquals("Élan vital. |", ed.toString())
        assertEquals(emptyList<String>(), learnedWords())

        // Backspace, and on from there.
        open(text = "so ")
        press("schönw")
        backspace()
        press("eteh ")
        assertEquals("so schöneteh |", ed.toString())
        repeat(7) { backspace() }
        assertEquals("so sch|", ed.toString())
        press("öntn ")
        assertEquals("so schöntn |", ed.toString())
        deleteWord()
        assertEquals("so |", ed.toString())
        undo()
        assertEquals("so schöntn |", ed.toString())
        open(text = "so schö")
        press("teh wrold ")
        assertEquals("so schöteh world |", ed.toString())
        // Up to there the word is known.
        open(text = "so ")
        press("tehö")
        repeat(2) { backspace() }
        press("h ")
        assertEquals("so the |", ed.toString())
        // Behind it, an older change goes back as usual.
        open(text = "so ")
        press("wrold schön ")
        undo()
        assertEquals("so wrold schön |", ed.toString())
        cycle()
        assertEquals("so world schön |", ed.toString())
        // Where words need no spaces, a new one begins.
        open(text = "\u4F60\u597D")
        press("teh ")
        assertEquals("\u4F60\u597Dthe |", ed.toString())
    }

    @Test fun `a letter that is held becomes a capital`() {
        startClean()
        open(text = "my ")
        press("z")
        ed.batches.clear()
        ime.changeHeldLetter()
        assertEquals("my Z|", ed.toString())
        press("ylka ")
        assertEquals("my Zylka |", ed.toString())
        undo()
        assertEquals("the capital is the user's", listOf("Zylka"), learned())
        open(text = "in ")
        press("zylka ")
        assertEquals("in Zylka |", ed.toString())

        // Automatic at the start, and then meant.
        startClean()
        open()
        press("z")
        ime.changeHeldLetter()
        press("orbl")
        undo()
        press("is ")
        assertEquals(listOf("Zorbl"), learned())

        // The engine knows as well.
        open(text = "my ")
        press("iph")
        ime.changeHeldLetter()
        assertEquals("my ipH|", ed.toString())
        assertEquals("ipH", engine.pushApostrophe().first.dropLast(1))

        // Only the last letter, and only once.
        for (between in listOf({ backspace() }, { symbol("-") }, { space() }, { ime.changeHeldLetter() })) {
            open(text = "my ")
            press("ab")
            between()
            val now = ed.toString()
            ime.changeHeldLetter()
            assertEquals(now, ed.toString())
        }
        open(text = "my ")
        press("schö")
        ime.changeHeldLetter()
        assertEquals("my schÖ|", ed.toString())
        press("n")
        ime.changeHeldLetter()
        press("e ")
        assertEquals("my schÖNe |", ed.toString())
        open(username())
        press("ab")
        ime.changeHeldLetter()
        assertEquals("aB|", ed.toString())
    }

    @Test fun `a letter that is held becomes a sign`() {
        for ((text, typed, sign, want) in listOf(
            listOf("so ", "a", "@", "so @|"),
            listOf("so ", "teha", ",", "so the, |"),
            listOf("so ", "teha", "@", "so teh@|"),
            listOf("", "a", "(", "(|"),
            listOf("so ", "schön", "?", "so schö? |"),
        )) {
            open(text = text)
            press(typed)
            ime.changeHeldLetter(sign)
            assertEquals(want, ed.toString())
        }
        // A sentence still begins.
        open()
        press("a")
        ime.changeHeldLetter("(")
        press("hello")
        assertEquals("(Hello|", ed.toString())
        // As if the sign had been typed right away.
        for (before in listOf("hello:", "hello :", "hello;", "hello.", "hello, ", "till 5 p.m.", "he said \"hello,", "see example.")) {
            for (sign in listOf(")", "-", "/", "\"", "'", "?")) {
                open()
                type(before + sign)
                val want = ed.toString()
                for (letter in listOf("a", "ö")) {
                    open()
                    type(before)
                    press(letter)
                    ime.changeHeldLetter(sign)
                    assertEquals(want, ed.toString())
                }
            }
        }
        open(username(), "ab")
        press("c")
        ime.changeHeldLetter("4")
        assertEquals("ab4|", ed.toString())
    }

    @Test fun `the next word is offered without a view`() {
        startWithoutView()
        open()
        val offered = ArrayList<String>()
        ime.notices = object : Notices by ime.notices {
            override fun offerNextWord(word: String) = offered.plusAssign(word)
        }
        ime.typeAll("hello ")
        suggest("world")
        assertEquals(listOf("world"), offered)
        ime.onHudPillTap()
        assertEquals("Hello world |", ed.toString())
    }

    @Test fun `a word is over if the text is another when the keyboard is shown`() {
        open(text = "so ")
        type("te")
        ed.set("so |")
        ime.onStartInputView(field(TEXT).apply { fieldId = 1; initialSelStart = 3; initialSelEnd = 3 }, false)
        settle()
        type("and ")
        assertEquals("so and |", ed.toString())
    }

    // --- A physical keyboard comes or goes

    @Test fun `the editor takes the keys that the keyboard leaves`() {
        fun key(code: Int, meta: Int = 0) = ed.key(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0, meta))
        open(text = "so| no")
        assertTrue(key(KeyEvent.KEYCODE_A) && key(KeyEvent.KEYCODE_B, KeyEvent.META_SHIFT_ON))
        assertEquals("soaB| no", ed.toString())
        key(KeyEvent.KEYCODE_DEL)
        key(KeyEvent.KEYCODE_DPAD_LEFT)
        key(KeyEvent.KEYCODE_ENTER)
        assertEquals("so\n|a no", ed.toString())
        assertFalse(key(KeyEvent.KEYCODE_SHIFT_LEFT) || key(KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON))
        assertEquals("so\n|a no", ed.toString())
    }

    private fun Configuration.withKeyboard() = Configuration(this).apply {
        keyboard = Configuration.KEYBOARD_QWERTY
        hardKeyboardHidden = Configuration.HARDKEYBOARDHIDDEN_NO
        keyboardHidden = Configuration.KEYBOARDHIDDEN_NO
        navigation = Configuration.NAVIGATION_TRACKBALL
    }

    /** The system reads this from method.xml, from Android 12 on. */
    private fun setHandledChanges(sdk: Int) {
        val keyboard = ActivityInfo.CONFIG_KEYBOARD or ActivityInfo.CONFIG_KEYBOARD_HIDDEN or ActivityInfo.CONFIG_NAVIGATION
        val changes = if (sdk < Build.VERSION_CODES.S) 0 else keyboard
        val tracker = ReflectionHelpers.getField<Any>(ime, "mConfigTracker")
        ReflectionHelpers.setField(tracker, "mHandledConfigChanges", changes)
        ReflectionHelpers.callInstanceMethod<Any>(tracker, "onBindInput", ReflectionHelpers.ClassParameter.from(Resources::class.java, ime.resources))
    }

    private fun methodXml(): Element {
        val assets = File(System.getProperty("fluxkey.assets") ?: "src/main/assets")
        return DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File(assets, "../res/xml/method.xml")).documentElement
    }

    @Test fun `the system knows which changes the keyboard handles`() {
        val changes = methodXml().getAttributeNS(ANDROID_NS, "configChanges")
        assertEquals(setOf("keyboard", "keyboardHidden", "navigation"), changes.split('|').toSet())
    }

    @Test fun `a physical keyboard ends no word`() {
        // Before Android 12 the system starts all over on every change that it is told of.
        for (sdk in listOf(Build.VERSION.SDK_INT, 30)) {
            setHandledChanges(sdk)
            val real = Build.VERSION.SDK_INT
            open(text = "so ")
            type("te")
            val config = ime.resources.configuration
            try {
                ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
                ime.onConfigurationChanged(config.withKeyboard())
                ime.onConfigurationChanged(config)
            } finally {
                ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", real)
            }
            assertEquals(3 to 5, ed.composingStart to ed.composingEnd)
            type("h ")
            assertEquals("so the |", ed.toString())
        }
    }

    @Test open fun `the system is asked again whether to show the keyboard`() {
        val asked = ArrayList<String>()
        val ops = Class.forName("com.android.internal.inputmethod.IInputMethodPrivilegedOperations")
        val proxy = Proxy.newProxyInstance(ops.classLoader, arrayOf(ops)) { _, method, args ->
            asked += method.name
            args?.filterIsInstance<CompletableFuture<Any?>>()?.forEach { it.complete(null) }
            null
        }
        val service = InputMethodService::class.java
        val privileged = ReflectionHelpers.getField<Any>(ime, "mPrivOps")
        ReflectionHelpers.callInstanceMethod<Any>(privileged, "set", ReflectionHelpers.ClassParameter(ops, proxy))
        open(text = "so ")
        ReflectionHelpers.setField(service, ime, "mShowInputRequested", true)
        setHandledChanges(Build.VERSION.SDK_INT)
        val real = Configuration(ime.resources.configuration)
        fun change(config: Configuration) {
            asked.clear()
            @Suppress("DEPRECATION")
            ime.resources.updateConfiguration(config, null)
            ime.onConfigurationChanged(config)
        }
        try {
            ime.onShowInputRequested(0, false)
            change(real.withKeyboard())
            assertEquals(listOf("hideMySoftInput"), asked.filter { "hide" in it })
            change(real)
            assertEquals(emptyList<String>(), asked.filter { "hide" in it })
            // The user wants it all the same.
            Settings.Secure.putInt(app.contentResolver, "show_ime_with_hard_keyboard", 1)
            shadowOf(Looper.getMainLooper()).idle()
            change(real.withKeyboard())
            assertEquals(emptyList<String>(), asked.filter { "hide" in it })
        } finally {
            change(real)
        }
    }

    // --- Autofill

    private fun pick() {
        val chip = RemoteChip(200)
        ime.onInlineSuggestionsResponse(response(chip))
        settle()
        chip.tap()
        settle()
        assertEquals(-1, ed.composingStart)
    }

    /** Taps a suggestion, then lets the password manager write [text], as an app reports it. */
    private fun fill(text: String, restart: Boolean = false) {
        pick()
        report { ed.set("$text|") }
        if (restart) restart()
        later(500)
    }

    /** What rotation does, a return to the app, or an app that changed the text. */
    private fun restart(type: Int = TEXT, id: Int = 1) {
        val info = field(type).apply {
            fieldId = id
            initialSelStart = ed.selStart
            initialSelEnd = ed.selEnd
        }
        ime.onStartInput(info, true)
        ime.onStartInputView(info, true)
    }

    /**
     * The saved memory after [steps] with an empty one. All of it, since the inspector leaves out word
     * pairs, but sorted and without its checksum: the file has no fixed order for equally frequent ones.
     */
    private fun brainAfter(steps: () -> Unit): List<Byte> {
        startClean()
        steps()
        ime.onFinishInputView(true); settle()
        return brainFile.readBytes().dropLast(4).sorted()
    }

    @Test fun `filled text is neither corrected nor continued`() {
        for (restart in listOf(false, true)) {
            open()
            type("te")
            fill("teh wolrd", restart)
            assertEquals("teh wolrd|", ed.toString())
            type("s")
            assertEquals("teh wolrds|", ed.toString())
            assertEquals(-1, ed.composingStart)
            type(" ")
            assertEquals("teh wolrds |", ed.toString())
            // What the user types after it is corrected as always.
            type("teh ")
            assertEquals("teh wolrds the |", ed.toString())
        }
    }

    @Test fun `a filled login with a space in it does not make its field one for sentences`() {
        val login = { field(noSuggestions, id = messageBox) }
        open(login())
        fill("jane doe")
        type(" teh wolrd ")
        assertEquals("jane doe teh wolrd |", ed.toString())
        // Nor on the next visit.
        open(login())
        type("teh ")
        assertEquals("teh |", ed.toString())
    }

    @Test fun `gestures leave filled text alone`() {
        open()
        type("wolrd ")
        fill("world")
        cycle()
        assertEquals("world|", ed.toString())
        undo()
        assertEquals("world|", ed.toString())
        type("'")
        assertEquals("world'|", ed.toString())
        assertEquals(-1, ed.composingStart)
    }

    @Test fun `deleting and restoring filled text teaches nothing`() {
        fun steps(filled: String) = brainAfter {
            open()
            type("hello there ")
            deleteWord()
            fill(filled)
            deleteWord()
            undo()
            assertEquals("$filled|", ed.toString())
        }
        assertEquals(steps("zebra"), steps("tiger"))
        val typed = brainAfter { open(); type("hello there "); deleteWord() }
        assertEquals(typed, steps("tiger"))
    }

    @Test fun `the word typed after filled text is not learned as following it`() {
        fun steps(filled: String) = brainAfter { open(); fill(filled); type("kind regards ") }
        assertEquals(steps("Hunter "), steps("Correct horse "))
        // So that this compares something: typed words are learned as pairs.
        val typed = { word: String -> brainAfter { open(text = "$word "); type("kind regards ") } }
        assertNotEquals(typed("Hunter"), typed("Correct"))
    }

    @Test fun `filled text stays protected when the field restarts after a letter`() {
        open()
        fill("teh wolr")
        ime.onKeyTouchDown()
        type("l")
        restart()
        type("d")
        assertEquals("teh wolrld|", ed.toString())
        assertEquals(-1, ed.composingStart)
        type(" ")
        assertEquals("teh wolrld |", ed.toString())
    }

    @Test fun `filled text stays protected when the user comes back to it`() {
        for (minutes in listOf(0L, 60L)) {
            open(id = 1)
            fill("recieve")
            open(TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, id = 2)
            for (c in "abc") { ime.onKeyTouchDown(); type(c.toString()) }
            open(text = "Teh stret", id = 3)
            type("s")
            assertEquals("filled by the same tap", "Teh strets|", ed.toString())
            assertEquals(-1, ed.composingStart)
            later(minutes * 60_000)
            open(text = "recieve", id = 1)
            type("d\n")
            assertEquals("recieved|", ed.toString())
        }
    }

    @Test fun `coming back to filled text teaches nothing about it`() {
        fun steps(filled: String) = brainAfter {
            open(id = 1)
            fill(filled)
            open(TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, id = 2)
            ime.onKeyTouchDown()
            type("abc")
            open(text = filled, id = 1)
            type("s kind regards ")
        }
        assertEquals(steps("hunter"), steps("tiger"))
    }

    @Test fun `other fields are as before`() {
        open(id = 1)
        fill("recieve")
        later(3000)
        // Empty when it was opened, so all of its text is the user's, also after a restart.
        open(id = 2)
        report { type("hello wol") }
        restart(id = 2)
        type("r")
        assertEquals("Hello wolr|", ed.toString())
        assertEquals("continued as a word", 6, ed.composingStart)
        open(text = "hel", id = 2, pkg = "com.example.other")
        type("p")
        assertTrue(ed.composingStart >= 0)

        // Long after the form, only the filled fields themselves are left out. In a web page they share an id.
        later(3_600_000)
        for (id in 1..2) {
            open(text = "hel", id = id)
            type("p")
            assertTrue(ed.composingStart >= 0)
        }
    }

    @Test fun `a key between the tap and the text does not get mixed in`() {
        for (delay in listOf(20L, 100L, 200L, 300L)) for (next in listOf("a", " ")) {
            open()
            pick()
            type("s")
            report(delay) { ed.set("hunter|") }
            type(next)
            assertEquals("$delay ms", "hunter$next|", ed.toString())
            assertEquals(-1, ed.composingStart)

            // The same after a trip to the password manager to unlock it.
            open()
            pick()
            open(TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, pkg = "com.example.vault")
            type("abc")
            open()
            type("s")
            report(delay) { ed.set("hunter|") }
            type(next)
            assertEquals("$delay ms", "hunter$next|", ed.toString())
        }
    }

    @Test fun `filled text that equals the typed word is not doubled`() {
        open(text = "x ")
        pick()
        type("hunter")
        report(20) { ed.set("x hunter|") }
        type("a")
        assertEquals("x huntera|", ed.toString())
    }

    @Test fun `while filled text is awaited typing goes on as usual`() {
        open()
        pick()
        open()
        type("hello wo")
        // An editor that is behind: this is the space.
        ime.onUpdateSelection(5, 5, 6, 6, -1, -1)
        type("lrd teh ")
        assertEquals("Hello world the |", ed.toString())
        report { type("wolrd") }
        report { type(" ") }
        assertEquals("Hello world the world |", ed.toString())
    }

    @Test fun `the paste chip still pastes after a fill`() {
        open()
        val action = FluxKeyImeService::class.java.getDeclaredField("currentHudAction").apply { isAccessible = true }
        val paste = Class.forName("dev.fluxkey.ime.FluxKeyImeService\$HudAction\$PasteClipboard")
            .getDeclaredConstructor(String::class.java).apply { isAccessible = true }
        action.set(ime, paste.newInstance("482913"))
        kv.showGhostHud("Paste 482913", "OTP", null, 5000L)
        fill("me@example.com")
        assertTrue(hud(), hud().startsWith("Paste 482913"))
        // The same if the user moves the cursor.
        later(4000)
        report(400) { ed.set("me@example.com |") }
        assertTrue(hud(), hud().startsWith("Paste 482913"))
        ime.onHudPillTap()
        assertEquals("me@example.com 482913|", ed.toString())
    }

    private fun copy(text: String) {
        (app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("", text))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test open fun `what is copied while the keyboard is open can be pasted`() {
        // Clip timestamps come from Robolectric's clock, which starts near 0.
        later(System.currentTimeMillis() - SystemClock.uptimeMillis() - 5000)
        open()
        type("to ")
        copy("123 Main Street")
        assertTrue(hud(), hud().startsWith("Paste \"123 Main Street\""))
        ime.onHudPillTap()
        assertEquals("To 123 Main Street|", ed.toString())
        // Not in the middle of a word, not over a correction, not in private fields and not once the keyboard is closed.
        type(" hel")
        copy("one")
        assertFalse(hud(), "Paste" in hud())
        type("lo teh ")
        copy("two")
        assertTrue(hud(), hud().startsWith("the"))
        open(TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        kv.clearGhostHud()
        copy("three")
        assertEquals(" | ", hud())
        open()
        kv.clearGhostHud()
        ime.onFinishInputView(false)
        copy("four")
        assertEquals(" | ", hud())
    }

    @Test fun `a hint about the last word goes when the cursor moves away`() {
        open()
        report { type("hello teh ") }
        assertTrue(hud(), hud().startsWith("the"))
        later(1000)
        report(400) { ed.set("he|llo the ") }
        assertFalse(kv.hud.isVisible)
    }

    @Test fun `snippets expand unless their trigger was filled`() {
        FluxPrefs(app).putSnippet("@@", "me@example.com")
        FluxPrefs(app).putSnippet("x@@", "wrong")
        open(id = 1)
        fill("x@@")
        type(" ")
        assertEquals("x@@ |", ed.toString())
        type("@@ ")
        assertEquals("x@@ me@example.com |", ed.toString())
        open(id = 2)
        type("@@ ")
        assertEquals("me@example.com |", ed.toString())
        // Filled along with the first field.
        open(id = 3, text = "x@@")
        type(" ")
        assertEquals("x@@ |", ed.toString())
    }

    @Test fun `the strip belongs to the input window and its insets`() {
        val extras = Renderer.getSupportedInlineUiVersionsAsBundle()
        assertNotNull(ime.onCreateInlineSuggestionsRequest(extras))
        ime.setInputView(kv)
        val host = kv.parent as InlineSuggestionHost
        val top = 300
        fun place(): InputMethodService.Insets {
            host.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.AT_MOST),
            )
            host.layout(0, top, 1080, top + host.measuredHeight)
            return InputMethodService.Insets().also(ime::onComputeInsets)
        }
        fun check(insets: InputMethodService.Insets) {
            val at = IntArray(2)
            host.getLocationInWindow(at)
            assertEquals(at[1], insets.contentTopInsets)
            assertEquals(at[1], insets.visibleTopInsets)
            assertEquals(InputMethodService.Insets.TOUCHABLE_INSETS_VISIBLE, insets.touchableInsets)
        }
        open()
        check(place())
        val closed = host.height
        assertTrue(ime.onInlineSuggestionsResponse(response(RemoteChip(200))))
        settle()
        check(place())
        assertEquals(closed + 132, host.height)

        // Leaving the field takes the chips away at once, hiding the keyboard the strip as well.
        ime.onFinishInputView(true)
        assertEquals(0, chipViews(host).size)
        ime.onFinishInputView(false)
        place()
        assertEquals(closed, host.height)
    }

    @Test fun `the system is told that suggestions are supported, also with TalkBack`() {
        val method = methodXml()
        assertEquals("true", method.getAttributeNS(ANDROID_NS, "supportsInlineSuggestions"))
        assertEquals("true", method.getAttributeNS(ANDROID_NS, "supportsInlineSuggestionsWithTouchExploration"))
    }

    // --- Cursor reports

    @Test open fun `words inserted in front of a word are corrected`() {
        open(text = "I like |cats")
        type("teh bgi ")
        assertEquals("I like the big |cats", ed.toString())
        open(text = "|cats")
        type("teh ")
        assertEquals("The |cats", ed.toString())
        // A letter that belongs to the word stays as it is, however the user goes on.
        for (leave in listOf<() -> Unit>(
            { report(400) { ed.ic.setSelection(5, 5) } },
            { enter() },
            { ime.onFinishInputView(true) },
        )) {
            open(text = "say |ello")
            report { type("h") }
            later(1000)
            leave()
            assertEquals("say hello", ed.buffer.toString())
            open(text = "so |thing")
            type("sme")
            leave()
            assertEquals("so smething", ed.buffer.toString())
        }
        assertFalse(learnedWords().any { it in setOf("h", "sme") })
        // Inside a word nothing is corrected, as before.
        open(text = "I li|ke")
        type("teh ")
        assertEquals("I liteh |ke", ed.toString())
    }

    @Test fun `a word that the app changes while it is typed is not doubled`() {
        for (delay in listOf(5L, 50L, 400L)) {
            open()
            report { type("hel") }
            report(delay) { ed.set("Hel|") }
            type("lo ")
            assertEquals("changed after $delay ms", "Hello |", ed.toString())
        }
    }

    @Test fun `letter goes to the cursor inside the composing word`() {
        open()
        report { type("helo") }
        later(1000)
        report(400) { ed.ic.setSelection(3, 3) }
        type("l")
        assertEquals("Hell|o", ed.toString())
    }

    @Test fun `deleting the only word can be undone`() {
        open()
        report { type("hello ") }
        later(1000)
        report { deleteWord() }
        assertEquals("|", ed.toString())
        undo()
        assertEquals("Hello |", ed.toString())
    }

    @Test fun `undo survives an editor that reports late`() {
        open()
        report { type("hello world ") }
        later(1000)
        report(400) { deleteWord() }
        undo()
        assertEquals("Hello world |", ed.toString())
    }

    @Test fun `undo survives two quick deletes that are reported together`() {
        open()
        report { type("one two ") }
        later(1000)
        repeat(2) { deleteWord() }
        ime.onUpdateSelection(8, 8, 4, 4, -1, -1)
        ime.onUpdateSelection(4, 4, 0, 0, -1, -1)
        repeat(2) { undo() }
        assertEquals("One two |", ed.toString())
    }

    @Test fun `several deleted words come back in order`() {
        open()
        report { type("one two three ") }
        later(1000)
        repeat(3) { report { deleteWord() } }
        assertEquals("|", ed.toString())
        repeat(3) { report { undo() } }
        assertEquals("One two three |", ed.toString())
    }

    @Test fun `text sent mid-word does not come back`() {
        open()
        report { type("hello") }
        report { ed.set("") }
        type("a")
        assertEquals("a|", ed.toString().lowercase())
    }

    @Test fun `a late report of an older edit does not break the word`() {
        open()
        report { type("hello ") }
        later(1000)
        deleteWord()
        type("wor")
        ime.onUpdateSelection(6, 6, 0, 0, -1, -1)
        type("ld ")
        assertEquals("world |", ed.toString().lowercase())
    }

    @Test fun `comma inside a sentence`() {
        open(text = "hello| world")
        type(",")
        assertEquals("hello, |world", ed.toString())
        type("big ")
        assertEquals("hello, big |world", ed.toString())
    }

    @Test fun `a word is not merged across text the engine did not see`() {
        open()
        type("some thing ")
        assertEquals("Something |", ed.toString())
        open()
        type("some 5 thing ")
        assertEquals("Some 5 thing |", ed.toString())
    }

    // --- Engine and brain lifetime

    @Test fun `keyboard still types if the engine is gone`() {
        open()
        type("he")
        engine.close()
        type("llo you")
        assertEquals("hello you|", ed.toString().lowercase())
    }

    @Test fun `closing mid-word keeps the typed letters`() {
        open()
        type("hel")
        engine.close()
        type(" ")
        assertEquals("Hel |", ed.toString())
    }

    @Test fun `brain survives a restart and a damaged file`() {
        open()
        type("zorbl")
        undo()
        stopService()
        fun learned() = NativeEngine().use { e ->
            assertTrue(e.loadBrain(brainFile.readBytes()))
            e.brainInspector().learned.map { it.word.lowercase() }
        }
        assertTrue("zorbl" in learned())

        startService()
        open()
        type("quuxy")
        undo()
        stopService()
        assertTrue("quuxy" in learned())

        // Damaged while the app was not running: the .bak from before `quuxy` is used.
        brainFile.writeBytes(brainFile.readBytes().let { it.copyOf(it.size / 2) })
        BrainStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        startService()
        open()
        ime.onFinishInputView(true); settle()
        assertTrue("zorbl" in learned())
        assertFalse("quuxy" in learned())
        assertTrue(File(app.filesDir, "brain.flb.corrupt").exists())
    }

    @Test fun `the store knows the format of the engine`() {
        assertEquals(BrainStore.FORMAT, String(NativeEngine().use { it.saveBrain() }, 0, 4))
    }

    @Test fun `import reaches a running keyboard`() {
        open()
        val backup = NativeEngine().use { it.learnWord("Flibber"); it.saveBrain() }
        type("hello ")
        assertEquals(BrainImport.IMPORTED, BrainStore.get(app).importFrom(backup.inputStream()))
        settle()
        type("flibber ")
        ime.onFinishInputView(true); settle()
        val words = NativeEngine().use { it.loadBrain(brainFile.readBytes()); it.brainInspector().learned.map { w -> w.word } }
        assertEquals(listOf("Flibber"), words)
        assertEquals(BrainImport.NOT_A_BRAIN, BrainStore.get(app).importFrom(backup.copyOf(backup.size - 9).inputStream()))
        assertTrue(brainFile.exists())
    }

    @Test fun `imported snippets work in a running keyboard`() {
        open()
        type("hello ")
        val backup = NativeEngine().use { it.setSnippet("@@", "me@example.com"); it.setSnippet("omw", "on my way"); it.saveBrain() }
        FluxPrefs(app).putSnippet("OMW", "mine")
        assertEquals(BrainImport.IMPORTED, BrainStore.get(app).importFrom(backup.inputStream()))
        settle()
        open()
        type("@@ omw ")
        assertEquals("me@example.com mine |", ed.toString())
        ime.onFinishInputView(true); settle()
        val saved = NativeEngine().use { it.loadBrain(brainFile.readBytes()); it.snippets() }
        assertEquals(mapOf("@@" to "me@example.com", "omw" to "mine"), saved)
    }

    // --- Language model

    private fun installModel() {
        val from = ModelFile.temporary(app, "test")
        TINY_MODEL.copyTo(from, overwrite = true)
        assertTrue(ModelFile.install(app, from))
    }

    private fun isModelLoaded(): Boolean {
        settle()
        return engine.stats().neuralLoaded
    }

    @Test fun `the model comes with the keyboard and goes when memory is short`() {
        installModel()
        assertFalse("before the keyboard is shown", isModelLoaded())
        open()
        assertTrue(isModelLoaded())
        ime.onFinishInputView(true)
        // Comes each time the keyboard closes.
        ime.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertTrue(isModelLoaded())
        for (level in listOf(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, ComponentCallbacks2.TRIM_MEMORY_COMPLETE)) {
            ime.onTrimMemory(level)
            assertFalse("level $level", isModelLoaded())
            open()
            type("hello ")
            assertEquals("Hello |", ed.toString())
            assertTrue("level $level", isModelLoaded())
        }
    }

    @Test fun `a busy model holds up neither typing nor saving nor closing`() {
        installModel()
        open()
        val hold = CountDownLatch(1)
        modelThread(model).execute { hold.await() }
        type("teh qwop ")
        undo()
        type("and more ")
        ime.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        ime.onFinishInputView(true)
        val f = FluxKeyImeService::class.java.getDeclaredField("ioExecutor").apply { isAccessible = true }
        (f.get(ime) as java.util.concurrent.ExecutorService).submit {}.get(10, TimeUnit.SECONDS)
        assertTrue(brainFile.exists())
        val thread = modelThread(model)
        val old = engine
        stopService()
        assertTrue(old.isOpen)
        hold.countDown()
        assertTrue(thread.awaitTermination(10, TimeUnit.SECONDS))
        assertFalse(old.isOpen)
    }

    @Test fun `how fast the model was is known after typing`() {
        installModel()
        open()
        assertTrue(isModelLoaded())
        assertEquals(0f, FluxPrefs(app).modelCallMs, 0f)
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        do {
            type("the ")
            Thread.sleep(30)
        } while (engine.stats().modelCallMs == 0f && System.nanoTime() < end)
        ime.onFinishInputView(true); settle()
        assertTrue(FluxPrefs(app).modelCallMs > 0f)
    }

    /** Puts what the model would answer in its place, as the tiny one is never sure of anything. */
    private fun suggest(word: String) {
        FluxKeyImeService::class.java.getDeclaredMethod("offerNextWord").apply { isAccessible = true }.invoke(ime)
        val asked = LanguageModel::class.java.getDeclaredField("asked").apply { isAccessible = true }
        assertTrue("nobody asked", asked.getInt(model) > 0)
        FluxKeyImeService::class.java.getDeclaredMethod("showNextWord", String::class.java, Long::class.java)
            .apply { isAccessible = true }.invoke(ime, word, epoch())
    }

    private fun epoch() = FluxKeyImeService::class.java.getDeclaredField("contextEpoch").apply { isAccessible = true }.getLong(ime)

    private fun showLate(word: String, epoch: Long) = FluxKeyImeService::class.java
        .getDeclaredMethod("showNextWord", String::class.java, Long::class.java).apply { isAccessible = true }.invoke(ime, word, epoch)

    @Test fun `the next word is offered, and dropped once the text has moved on`() {
        open()
        type("hello ")
        suggest("world")
        assertTrue(hud(), hud().startsWith("-> world"))
        ime.onHudPillTap()
        assertEquals("Hello world |", ed.toString())

        val before = epoch()
        type("a")
        showLate("late", before)
        assertFalse(hud(), "late" in hud())
        type(" ")
        showLate("late", before)
        assertFalse(hud(), "late" in hud())
    }

    @Test fun `hints about earlier words do not keep the next word away`() {
        for (text in listOf("hello teh ", "well, then ", "done. Then ")) {
            open()
            type(text)
            later(5000)
            shadowOf(Looper.getMainLooper()).idle()
            type("more ")
            suggest("word")
            assertTrue("$text: ${hud()}", hud().startsWith("-> word"))
        }
    }

    /**
     * There is no way to look at the text the model has. But it is a function of that text, so it has to say the same as
     * one that was just given what stands in the field.
     */
    @Test fun `the model reads what is in the field`() {
        installModel()
        FluxPrefs(app).putSnippet("@@", "me at home")
        val delete = { deleteWord() }
        val cases = mapOf<String, () -> Unit>(
            "hyphen" to { type("she is well-known ") },
            "slash" to { type("tea and/or coffee ") },
            "digits in a word" to { type("my covid19 test ") },
            "bracket" to { type("the function(x is ") },
            "quotes" to { type("he said \"hello\" and then ") },
            "digits" to { type("at 2200 we ") },
            "two marks" to { type("wow!! that ") },
            "dash" to { type("the key - in ") },
            "taught word" to { type("i met zorblax"); undo(); type("and ") },
            "word before changed" to { type("when "); typeU(); type(" love ") },
            "word before changed and undone" to { type("when "); typeU(); type(" love "); undo(); type("so ") },
            "the same with a mark" to { type("when "); typeU(); type(" love."); undo(); type("so ") },
            "delete and undo" to { type("see you in there "); delete(); undo() },
            "delete, undo and go on" to { type("see you in there now "); repeat(3) { delete() }; repeat(2) { undo() }; type("the ") },
            "backspace after quotes" to { type("he said \"hello\" and then "); backspace(); type(" the ") },
            "another mark" to { type("see you. "); cycle(); type("how ") },
            "emoji inside a word" to {
                type("i love pizza")
                ime.onModeChanged(KeyboardMode.EMOJI)
                ime.onEmojiSelected("\uD83C\uDF55")
                ime.onModeChanged(KeyboardMode.QWERTY)
                type(" so ")
            },
            "shortcut" to { type("mail @@ so ") },
        )
        NativeEngine().use { other ->
            assertTrue(other.loadGgufFile(File(app.filesDir, "semantic_lm.gguf").path, mayPack = false) > 0)
            other.setNextWordWanted(true)
            var sure = 0
            for ((name, steps) in cases) for (start in listOf("", "hello in ", "the key ", "you ")) {
                open(text = start)
                assertTrue(isModelLoaded())
                steps()
                other.setContextText(ed.buffer.toString())
                val want = other.nextWord(10_000)
                assertEquals("$name: $ed", want, engine.nextWord(10_000))
                if (want != null) sure++
            }
            assertTrue("$sure", sure >= 10)
        }
    }

    @Test fun `the model is only asked for a next word that may be shown`() {
        val field = FluxKeyImeService::class.java.getDeclaredField("nextWordWanted").apply { isAccessible = true }
        fun wanted() = field.get(ime)
        val prefs = FluxPrefs(app)
        open()
        assertEquals(true, wanted())
        for (type in listOf(
            TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            InputType.TYPE_CLASS_NUMBER,
        )) {
            open(type)
            assertEquals(false, wanted())
        }
        open(field(TEXT).apply { imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING })
        assertEquals(false, wanted())
        open()
        assertEquals(true, wanted())
        // Switched off and on in the settings, with the keyboard open there.
        prefs.nextWordGhost = false
        type("hello ")
        assertEquals(false, wanted())
        prefs.nextWordGhost = true
        type("there ")
        assertEquals(true, wanted())
        // The strip it would be shown in.
        prefs.showGhostHud = false
        type("you ")
        assertEquals(false, wanted())
    }
}

private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
