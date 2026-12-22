package dev.fluxkey.ime

import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

private const val AUTO_CORRECT = InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
private const val AUTO_COMPLETE = InputType.TYPE_TEXT_FLAG_AUTO_COMPLETE
private const val MULTI_LINE = InputType.TYPE_TEXT_FLAG_MULTI_LINE
private const val WEB = InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT

@RunWith(RobolectricTestRunner::class)
class InputConnectionBridgeTest {
    private val ed = FakeEditor(RuntimeEnvironment.getApplication())
    private val ic get() = ed.ic
    private val bridge = InputConnectionBridge().apply { onStartInput(field(TEXT)) }

    private fun on(type: Int, pkg: String = "com.example.app", everywhere: Boolean = false) =
        InputConnectionBridge().apply { onStartInput(field(type, pkg), everywhere) }

    // --- Field classification

    @Test fun `typing mode of real-world fields`() {
        fun text(vararg flags: Int) = flags.fold(TEXT) { a, b -> a or b }
        val corrected = mapOf(
            "plain EditText" to text(),
            "chat box" to text(CAP_SENTENCES, AUTO_CORRECT, MULTI_LINE),
            "single-line message" to text(InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE),
            "email subject" to text(InputType.TYPE_TEXT_VARIATION_EMAIL_SUBJECT, CAP_SENTENCES),
            "multi-line notes without suggestions" to text(MULTI_LINE, NO_SUGGESTIONS),
            "message box without suggestions" to text(MULTI_LINE, CAP_SENTENCES, NO_SUGGESTIONS),
            "single-line message box without suggestions" to text(CAP_SENTENCES, NO_SUGGESTIONS),
            "message variation without suggestions" to text(InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE, NO_SUGGESTIONS),
            "app that corrects by itself" to text(AUTO_CORRECT, NO_SUGGESTIONS),
            "SearchView" to text(AUTO_COMPLETE),
            "SearchView with its own suggestions" to text(AUTO_COMPLETE, NO_SUGGESTIONS),
            "Chrome input" to text(WEB, AUTO_CORRECT),
            "Chrome input, autocomplete=off" to text(WEB, AUTO_CORRECT, NO_SUGGESTIONS),
            "Chrome input, autocomplete=off autocorrect=off" to text(WEB, NO_SUGGESTIONS),
            "Chrome textarea, autocomplete=off" to text(WEB, AUTO_CORRECT, MULTI_LINE, CAP_SENTENCES, NO_SUGGESTIONS),
        )
        val literal = mapOf(
            "username" to text(NO_SUGGESTIONS),
            "voucher code" to text(NO_SUGGESTIONS, CAP_CHARACTERS),
            "name without suggestions" to text(InputType.TYPE_TEXT_VARIATION_PERSON_NAME, NO_SUGGESTIONS, CAP_WORDS),
        )
        val raw = mapOf(
            "terminal or game view" to InputType.TYPE_NULL,
            "password" to text(InputType.TYPE_TEXT_VARIATION_PASSWORD),
            "password with every flag" to
                text(InputType.TYPE_TEXT_VARIATION_PASSWORD, NO_SUGGESTIONS, AUTO_CORRECT, AUTO_COMPLETE, MULTI_LINE),
            "shown password" to text(InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, NO_SUGGESTIONS),
            "Chrome password" to text(InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD),
            "address bar" to text(InputType.TYPE_TEXT_VARIATION_URI, NO_SUGGESTIONS),
            "address bar with completion" to text(InputType.TYPE_TEXT_VARIATION_URI, AUTO_COMPLETE),
            "email" to text(InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS),
            "recipients" to text(InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, AUTO_COMPLETE, MULTI_LINE),
            "Chrome email" to text(InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS, NO_SUGGESTIONS),
            "list filter" to text(InputType.TYPE_TEXT_VARIATION_FILTER),
            "list filter without suggestions" to text(InputType.TYPE_TEXT_VARIATION_FILTER, NO_SUGGESTIONS),
            "phone" to InputType.TYPE_CLASS_PHONE,
            // This number flag has the same bit pattern as a text flag.
            "decimal" to (InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL),
            "PIN" to (InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD),
            "date" to (InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_DATE),
        )
        for ((fields, mode) in listOf(
            corrected to TypingMode.CORRECTED, literal to TypingMode.LITERAL, raw to TypingMode.RAW,
        )) for ((name, type) in fields) {
            assertEquals(name, mode, typingModeFor(type, isTerminal = false))
            assertEquals("$name in a terminal", TypingMode.RAW, typingModeFor(type, isTerminal = true))
            assertEquals(name, mode != TypingMode.CORRECTED, on(type).isRawField)
            assertEquals(name, mode == TypingMode.LITERAL, on(type).isLiteralField)
            // The preference only overrules the app's wish.
            assertEquals(name, mode == TypingMode.RAW, on(type, everywhere = true).isRawField)
            assertFalse(name, on(type, everywhere = true).isLiteralField)
        }
        // A Send key marks a message box, but never a password.
        fun sends(type: Int) = InputConnectionBridge().apply {
            onStartInput(field(type).apply { imeOptions = EditorInfo.IME_ACTION_SEND })
        }
        assertFalse(sends(text(NO_SUGGESTIONS)).isRawField)
        assertTrue(sends(text(InputType.TYPE_TEXT_VARIATION_PASSWORD, NO_SUGGESTIONS)).isRawField)
        assertTrue(on(TEXT, pkg = "com.termux").isRawField)
        assertFalse(on(TEXT, pkg = "com.termux").isLiteralField)
    }

    @Test fun `a shown password is private but not masked`() {
        val number = InputType.TYPE_CLASS_NUMBER
        for (type in listOf(
            TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            number or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
        )) assertTrue(on(type).isTextMasked && on(type).isPasswordField && on(type).isIncognitoField)

        val shown = on(TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        assertFalse(shown.isTextMasked)
        assertTrue(shown.isPasswordField && shown.isIncognitoField && shown.isRawField)

        // The password variations of numbers and text have different values.
        for (type in listOf(TEXT, number, number or InputType.TYPE_TEXT_VARIATION_PASSWORD, TEXT or InputType.TYPE_NUMBER_VARIATION_PASSWORD)) {
            assertFalse(on(type).isTextMasked || on(type).isPasswordField)
        }
    }

    // --- Auto-capitalization

    private fun caps(type: Int, before: String): Boolean {
        val b = on(type)
        val fromText = b.shouldAutoCapitalizeFromText(before)
        ed.set(before)
        assertEquals(fromText, b.shouldAutoCapitalize(ic))
        return fromText
    }

    @Test fun `text without cap flags gets sentence caps`() {
        for (type in listOf(TEXT, TEXT or CAP_SENTENCES)) {
            assertTrue(caps(type, ""))
            assertFalse(caps(type, "hello "))
            assertTrue(caps(type, "hello. "))
            assertTrue(caps(type, "really? "))
            assertTrue(caps(type, "one\n"))
            assertFalse(caps(type, "hello    "))
        }
    }

    @Test fun `word and character caps follow the flags`() {
        assertTrue(caps(TEXT or CAP_WORDS, ""))
        assertTrue(caps(TEXT or CAP_WORDS, "jane "))
        assertTrue(caps(TEXT or CAP_WORDS, "jane ("))
        assertFalse(caps(TEXT or CAP_WORDS, "jane"))
        assertFalse(caps(TEXT or CAP_WORDS, "don'"))
        assertTrue(caps(TEXT or CAP_CHARACTERS, "AB"))
        assertTrue(on(TEXT or CAP_CHARACTERS).capsEveryLetter)
        assertTrue(on(TEXT).hasPlainSentenceCaps)
        assertFalse(on(TEXT or CAP_SENTENCES or CAP_WORDS).hasPlainSentenceCaps)
    }

    @Test fun `literal fields capitalize only if the app asks for it`() {
        assertFalse(caps(TEXT or NO_SUGGESTIONS, ""))
        assertFalse(caps(TEXT or NO_SUGGESTIONS, "x. "))
        assertTrue(caps(TEXT or NO_SUGGESTIONS or CAP_CHARACTERS, "AB"))
        assertTrue(caps(TEXT or NO_SUGGESTIONS or CAP_WORDS, "jane "))
    }

    @Test fun `passwords and addresses never capitalize`() {
        for (v in listOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_URI,
            InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
        )) assertFalse(caps(TEXT or v or CAP_CHARACTERS, ""))
    }

    // --- Deleting

    @Test fun `delete word returns what it removed`() {
        ed.set("say hello  |")
        assertEquals("hello  " to "say ", bridge.deleteLastWordWithContext(ic))
        assertEquals("say |", ed.toString())
    }

    @Test fun `delete word with a selection removes only the selection`() {
        ed.set("say |hello| you")
        assertEquals("hello" to "say ", bridge.deleteLastWordWithContext(ic))
        assertEquals("say | you", ed.toString())
    }

    @Test fun `delete word does not cut an emoji at the edge of the window`() {
        ed.set("\uD83D\uDE00".repeat(60) + "!|")
        val (deleted, _) = bridge.deleteLastWordWithContext(ic)
        val left = ed.buffer.toString()
        assertEquals(0, left.length % 2)
        assertFalse(left.last().isHighSurrogate())
        assertFalse(deleted.first().isLowSurrogate())
    }

    @Test fun `backspace removes whole characters`() {
        ed.set("a\uD83D\uDE00|")
        assertEquals("a", bridge.deleteSingleCharAndReadBefore(ic))
        assertEquals("a|", ed.toString())
        ed.set("ab|cd|e")
        assertEquals("ab", bridge.deleteSingleCharAndReadBefore(ic))
        assertEquals("ab|e", ed.toString())
        ed.set("|abc")
        bridge.deleteSingleCharAndReadBefore(ic)
        assertEquals(listOf(KeyEvent.KEYCODE_DEL), ed.keys)
    }

    // --- Replacing committed words

    @Test fun `retroactive edit replaces the word before the last one`() {
        ed.set("I want too go |")
        assertTrue(bridge.applyRetroactiveEdit(ic, "too", "to", "go", hadTrailingSpace = true))
        assertEquals("I want to go |", ed.toString())
    }

    @Test fun `retroactive edit leaves text alone that it does not recognize`() {
        ed.set("I want 2 go |")
        assertFalse(bridge.applyRetroactiveEdit(ic, "too", "to", "go", hadTrailingSpace = true))
        // `too` is only the end of another word here.
        ed.set("éatoo go |")
        assertFalse(bridge.applyRetroactiveEdit(ic, "too", "to", "go", hadTrailingSpace = true))
        assertEquals("éatoo go |", ed.toString())
    }

    @Test fun `merge replaces both words`() {
        ed.set("please for |")
        ic.setComposingText("get", 1)
        assertTrue(bridge.commitMergeWithPrev(ic, "for", "forget", appendSpace = true))
        assertEquals("please forget |", ed.toString())
    }

    @Test fun `merge is refused if the previous word is not there`() {
        ed.set("for 5 |")
        ic.setComposingText("get", 1)
        assertFalse(bridge.commitMergeWithPrev(ic, "for", "forget", appendSpace = true))
        assertEquals("for 5 |", ed.toString())
    }

    @Test fun `replace last word keeps the trailing text`() {
        ed.set("so teh. |")
        assertTrue(bridge.replaceLastCommittedWord(ic, "teh", "the", ". "))
        assertEquals("so the. |", ed.toString())
        assertFalse(bridge.replaceLastCommittedWord(ic, "nope", "x", " "))
        assertEquals("so the. |", ed.toString())
    }

    // --- Punctuation and spaces

    @Test fun `punctuation at the end of the text`() {
        ed.set("hello |")
        bridge.commitSmartPunctuation(ic, ",", autoSpaceAfter = true)
        assertEquals("hello, |", ed.toString())
    }

    @Test fun `punctuation in the middle does not double the space`() {
        ed.set("hello| world")
        bridge.commitSmartPunctuation(ic, ",", autoSpaceAfter = true)
        assertEquals("hello, |world", ed.toString())
        assertTrue(bridge.replaceTrailingPunctuation(ic, ",", ";"))
        assertEquals("hello; |world", ed.toString())
    }

    @Test fun `punctuation in numbers and raw fields adds no space`() {
        ed.set("3|")
        bridge.commitSmartPunctuation(ic, ".", autoSpaceAfter = true)
        assertEquals("3.|", ed.toString())
        val literal = on(TEXT or NO_SUGGESTIONS)
        ed.set("foo |")
        literal.commitSmartPunctuation(ic, ".", autoSpaceAfter = true)
        assertEquals("foo .|", ed.toString())
    }

    @Test fun `double space`() {
        ed.set("done |")
        assertTrue(bridge.tryApplyDoubleSpacePeriod(ic))
        assertEquals("done. |", ed.toString())
        assertTrue(bridge.revertDoubleSpacePeriod(ic))
        assertEquals("done |", ed.toString())
        ed.set("foo |")
        assertFalse(on(TEXT or NO_SUGGESTIONS).tryApplyDoubleSpacePeriod(ic))
    }

    @Test fun `word prefix is pulled back into composing`() {
        ed.set("say hel|")
        assertEquals("hel" to "say ", bridge.pullTrailingWordPrefixIntoComposing(ic))
        assertEquals("say hel|", ed.toString())
        assertEquals(4, ed.composingStart)
        assertEquals(7, ed.composingEnd)
        ed.set("hel|lo")
        assertNull(bridge.pullTrailingWordPrefixIntoComposing(ic))
        ed.set("say hel|")
        assertNull(on(TEXT or NO_SUGGESTIONS).pullTrailingWordPrefixIntoComposing(ic))
    }

    // --- Cursor

    @Test fun `scrubbing stops at the ends of the text`() {
        ed.set("a\uD83D\uDE00|b")
        bridge.moveCursorBy(ic, -5)
        assertEquals(List(2) { KeyEvent.KEYCODE_DPAD_LEFT }, ed.keys)
        ed.keys.clear()
        bridge.moveCursorBy(ic, 5)
        assertEquals(listOf(KeyEvent.KEYCODE_DPAD_RIGHT), ed.keys)
        ed.keys.clear()
        // In a terminal the arrows do more than move through text.
        ed.set("")
        on(TEXT, pkg = "com.termux").moveCursorBy(ic, -3)
        assertEquals(3, ed.keys.size)
    }

    @Test fun `enter action`() {
        val b = InputConnectionBridge()
        b.onStartInput(field(TEXT, options = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_ENTER_ACTION))
        assertEquals("RETURN", b.actionLabel)
        b.performEnterOrAction(ic)
        assertEquals(listOf(KeyEvent.KEYCODE_ENTER), ed.keys)
    }
}
