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

@RunWith(RobolectricTestRunner::class)
class InputConnectionBridgeTest {
    private val ed = FakeEditor(RuntimeEnvironment.getApplication())
    private val ic get() = ed.ic
    private val bridge = InputConnectionBridge().apply { onStartInput(field(TEXT)) }

    private fun on(type: Int, pkg: String = "com.example.app", everywhere: Boolean = false) =
        InputConnectionBridge().apply { onStartInput(field(type, pkg), everywhere) }

    // --- Field classification

    @Test fun `fields that ask for no suggestions are literal`() {
        for (type in listOf(
            TEXT or NO_SUGGESTIONS,
            TEXT or NO_SUGGESTIONS or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            TEXT or NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT,
        )) {
            assertTrue(on(type).isLiteralField)
            assertTrue(on(type).isRawField)
            assertFalse(on(type).isIncognitoField)
            assertFalse(on(type, everywhere = true).isLiteralField)
            assertFalse(on(type, everywhere = true).isRawField)
        }
    }

    @Test fun `ordinary text is neither literal nor raw`() {
        for (type in listOf(
            TEXT,
            TEXT or CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT,
            TEXT or InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
        )) {
            assertFalse(on(type).isRawField)
            assertFalse(on(type).isLiteralField)
        }
    }

    @Test fun `other raw fields stay raw whatever the preference says`() {
        for (type in listOf(
            TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or NO_SUGGESTIONS,
            TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS or NO_SUGGESTIONS,
            TEXT or InputType.TYPE_TEXT_VARIATION_FILTER or NO_SUGGESTIONS,
            InputType.TYPE_CLASS_PHONE,
            // This number flag has the same bit pattern as a text flag.
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL,
            InputType.TYPE_NULL,
        )) {
            for (everywhere in listOf(false, true)) {
                assertTrue(on(type, everywhere = everywhere).isRawField)
                assertFalse(on(type, everywhere = everywhere).isLiteralField)
            }
        }
        assertTrue(on(TEXT, pkg = "com.termux").isRawField)
        assertFalse(on(TEXT, pkg = "com.termux").isLiteralField)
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
        assertTrue(caps(TEXT or NO_SUGGESTIONS or CAP_SENTENCES, ""))
        assertTrue(caps(TEXT or NO_SUGGESTIONS or CAP_SENTENCES, "x. "))
        assertTrue(caps(TEXT or NO_SUGGESTIONS or CAP_SENTENCES, "x.\n"))
        assertFalse(caps(TEXT or NO_SUGGESTIONS or CAP_SENTENCES, "foo."))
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
