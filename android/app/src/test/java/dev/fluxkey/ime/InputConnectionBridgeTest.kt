package dev.fluxkey.ime

import android.text.Annotation
import android.text.InputType
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.SuggestionSpan
import android.text.style.UnderlineSpan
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
open class InputConnectionBridgeTest {
    /** The kind of [FakeEditor] to run against. */
    protected open val queued get() = false
    private val ed by lazy { FakeEditor(RuntimeEnvironment.getApplication(), queued = queued) }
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
            assertEquals(name, mode, typingModeFor(FieldFacts(type)))
            assertEquals("$name in a terminal", TypingMode.RAW, typingModeFor(FieldFacts(type, isTerminal = true)))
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

    @Test fun `apps, hints and earlier typing decide what the flag is worth`() {
        val plain = TEXT or NO_SUGGESTIONS
        val chat = FieldFacts(plain, packageName = "com.instagram.android")
        val unknown = FieldFacts(plain, packageName = "com.example.app")
        val learned = unknown.copy(isProseByUse = true)
        fun FieldFacts.type(flags: Int) = copy(inputType = inputType or flags)
        fun FieldFacts.hint(vararg texts: String) = copy(texts = texts.toList())
        val table = listOf(
            "Instagram message" to chat to TypingMode.CORRECTED,
            "Slack" to chat.copy(packageName = "com.Slack") to TypingMode.CORRECTED,
            "only the exact package counts" to chat.copy(packageName = "com.instagram.android.fake") to TypingMode.LITERAL,
            "Instagram message, Next key" to chat.copy(action = EditorInfo.IME_ACTION_NEXT) to TypingMode.CORRECTED,
            "Instagram login" to chat.hint("Username, email or mobile number") to TypingMode.LITERAL,
            "Instagram code" to chat.hint("Confirmation code") to TypingMode.LITERAL,
            "login by field name" to chat.hint("", "loginName") to TypingMode.LITERAL,
            "hint and label disagree" to chat.hint("Message", "Username") to TypingMode.LITERAL,
            "login beats Send" to unknown.copy(action = EditorInfo.IME_ACTION_SEND).hint("Coupon") to TypingMode.LITERAL,
            "unknown app" to unknown to TypingMode.LITERAL,
            "unknown app, Send key" to unknown.copy(action = EditorInfo.IME_ACTION_SEND) to TypingMode.CORRECTED,
            "unknown app, learned" to learned to TypingMode.CORRECTED,
            "learned, but says username" to learned.hint("Enter your user name") to TypingMode.LITERAL,
            "learned, but a name" to learned.type(InputType.TYPE_TEXT_VARIATION_PERSON_NAME) to TypingMode.LITERAL,
            "learned, but a voucher" to learned.type(CAP_CHARACTERS) to TypingMode.LITERAL,
            "learned, but a title-case field" to learned.type(CAP_WORDS) to TypingMode.LITERAL,
            "code editor" to learned.copy(packageName = "com.foxdebug.acode").type(MULTI_LINE) to TypingMode.LITERAL,
            // Nothing makes these anything else.
            "password in a chat app" to chat.type(InputType.TYPE_TEXT_VARIATION_PASSWORD).copy(isProseByUse = true)
                .hint("Message") to TypingMode.RAW,
            "shown password in a chat app" to chat.type(InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD).copy(isProseByUse = true)
                to TypingMode.RAW,
            "password by hint only" to chat.copy(isProseByUse = true).hint("Password") to TypingMode.RAW,
            "voucher in a chat app" to chat.type(CAP_CHARACTERS) to TypingMode.LITERAL,
            "person's name in a chat app" to chat.type(InputType.TYPE_TEXT_VARIATION_PERSON_NAME) to TypingMode.LITERAL,
            // Telegram tells nothing about its proxy fields, and its message box needs no help.
            "Telegram proxy user" to chat.copy(packageName = "org.telegram.messenger", action = EditorInfo.IME_ACTION_NEXT)
                to TypingMode.LITERAL,
            "Telegram message" to chat.copy(packageName = "org.telegram.messenger").type(CAP_SENTENCES or MULTI_LINE)
                to TypingMode.CORRECTED,
            "Instagram search" to chat.copy(action = EditorInfo.IME_ACTION_SEARCH) to TypingMode.LITERAL,
            "password by hint only, several lines" to chat.type(MULTI_LINE).hint("Login or password") to TypingMode.RAW,
            "address bar" to learned.type(InputType.TYPE_TEXT_VARIATION_URI) to TypingMode.RAW,
            "filter" to learned.type(InputType.TYPE_TEXT_VARIATION_FILTER) to TypingMode.RAW,
            "terminal" to learned.copy(isTerminal = true) to TypingMode.RAW,
            "no text class" to chat.copy(inputType = InputType.TYPE_NULL) to TypingMode.RAW,
            // Many apps set no flag either while they show a password.
            "password without the flag" to unknown.copy(inputType = TEXT).hint("Password") to TypingMode.RAW,
            "recovery phrase without the flag" to unknown.copy(inputType = TEXT).hint("Recovery phrase") to TypingMode.RAW,
            "password with sentence capitals" to unknown.copy(inputType = TEXT or CAP_SENTENCES).hint("Password") to TypingMode.RAW,
            "text about a password" to unknown.copy(inputType = TEXT or MULTI_LINE).hint("Why did you lose your password?")
                to TypingMode.CORRECTED,
            // Otherwise nothing changes without the flag.
            "username without the flag" to unknown.copy(inputType = TEXT).hint("Username") to TypingMode.CORRECTED,
        )
        for ((case, mode) in table) assertEquals(case.first, mode, typingModeFor(case.second))

        // In an unknown app a hint can turn correction on, in a known one off.
        fun modes(hint: String) = typingModeFor(unknown.hint(hint)) to typingModeFor(chat.hint(hint))
        for (hint in listOf(
            "Type a message", "Message", "Message…", "Reply", "Add a comment...", "Add a caption", "Say something",
            "Message #code-review", "Reply to login_help", "Comment on this code", "Write a message to Pin",
            "Write something or paste a link", "Ask anything or paste a link", "Tell everyone what your Pin is about",
            "What's on your mind?", "Secret message", "Got a promo? Tell your followers",
        )) assertEquals(hint, TypingMode.CORRECTED to TypingMode.CORRECTED, modes(hint))
        for (hint in listOf(
            "Username", "user_name", "Handle", "Login", "Log in", "Enter the 6-digit code from the message", "OTP", "PIN",
            "Coupon code", "Serial number", "Phone, e-mail or username", "First name", "Post code",
            // The word for the place does not make it a message.
            "Chat PIN", "Chat username", "DM username", "Post URL", "Review code", "Message to username", "@username",
            "Search username", "Find people by username", "Usernames", "User", "Account", "ID", "Tenant ID", "Display name",
            "E-mail", "2FA key", "OTPCode", "Pincode", "Promocode", "Zipcode", "User IDs", "PINs",
        )) assertEquals(hint, TypingMode.LITERAL to TypingMode.LITERAL, modes(hint))
        for (hint in listOf(
            "Password", "Message password", "Enter note password", "Post password", "Comment or password", "PassWord",
            "Pass word", "Passwords", "Pwd", "Secret", "Secret key", "Message secret", "Recovery key", "Recovery code",
            "Security key", "CVV", "Enter your recovery phrase", "Mnemonic", "Seed",
        )) assertEquals(hint, TypingMode.RAW to TypingMode.RAW, modes(hint))
        // Parts of words say nothing.
        for (hint in listOf("", "Decode", "Pinned", "Opinion", "Aa", "Nachricht", "Text or link", "Keyboard")) {
            assertEquals(hint, TypingMode.LITERAL to TypingMode.CORRECTED, modes(hint))
        }
        // The app list is about writing, not about looking for people.
        for (hint in listOf("Search", "Search messages", "Find a chat")) {
            assertEquals(hint, TypingMode.LITERAL to TypingMode.LITERAL, modes(hint))
        }
        // A field made for sentences can talk about logins and codes. Only a short hint names what belongs there.
        val lines = unknown.type(MULTI_LINE)
        val send = unknown.type(CAP_SENTENCES).copy(action = EditorInfo.IME_ACTION_SEND)
        for (field in listOf(lines, send)) {
            for (hint in listOf(
                "What went wrong with your login?", "Tell us why you can't sign in", "Got a promo? Tell your followers",
                "Write something or paste a link", "Tell everyone what your Pin is about", "Text or link", "Message login",
            )) assertEquals(hint, TypingMode.CORRECTED, typingModeFor(field.hint(hint)))
            for (hint in listOf("Username", "Login", "Enter promo code")) {
                assertEquals(hint, TypingMode.LITERAL, typingModeFor(field.hint(hint)))
            }
            assertEquals(TypingMode.RAW, typingModeFor(field.hint("Tell us your old password and the new one")))
        }
        // "Your pin" on a board, and other text about codes.
        assertEquals(TypingMode.CORRECTED, typingModeFor(chat.type(MULTI_LINE).hint("What is your Pin about?")))
    }

    @Test fun `a password known only by its hint is private`() {
        for (everywhere in listOf(false, true)) {
            val b = InputConnectionBridge()
            b.onStartInput(field(TEXT or NO_SUGGESTIONS, "com.whatsapp", hint = "Chat passcode"), everywhere) { true }
            assertTrue(b.isRawField && b.isPasswordField && b.isIncognitoField)
            assertFalse(b.isTextMasked || b.isLiteralField)
            assertNull(b.fieldKey)
            ed.set("hunter |")
            assertNull(b.switchToProse(ic))
        }
    }

    @Test fun `a password stays private when the app reveals it`() {
        val masked = TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        fun afterPassword(type: Int, text: String, id: Int = 5, sameVisit: Boolean = true) = InputConnectionBridge().apply {
            ed.set("zorb|")
            onStartInput(field(masked, id = 5), ic = ic)
            ed.set(text)
            // The service reports each field twice.
            onStartInput(field(type, id = id), sameVisit = sameVisit, ic = ic)
            onStartInput(field(type, id = id), sameVisit = true, ic = ic)
        }
        // Showing it can move the cursor to the start.
        for (text in listOf("zorb|", "|zorb", "|zorb|")) for (type in listOf(TEXT, TEXT or CAP_SENTENCES)) {
            val b = afterPassword(type, text)
            assertTrue(text, b.isRawField && b.isPasswordField && b.isIncognitoField)
            assertFalse(text, b.isTextMasked)
            assertEquals(0, b.capFlags)
            // Until the user moves on, in Compose within the same view.
            ed.set("")
            b.onStartInput(field(TEXT, id = 5), sameVisit = true, ic = ic)
            assertFalse(b.isRawField || b.isPasswordField || b.isIncognitoField)
        }
        for (b in listOf(
            afterPassword(TEXT, "|"),
            afterPassword(TEXT, "hello|", id = 6),
            afterPassword(TEXT, "hello|", sameVisit = false),
            afterPassword(TEXT or MULTI_LINE, "hello|"),
        )) assertFalse(b.isRawField || b.isPasswordField || b.isIncognitoField)
    }

    @Test fun `only fields that can be found again have a key`() {
        val type = TEXT or NO_SUGGESTIONS
        fun key(id: Int, hint: String = "", pkg: String = "com.example.app", inputType: Int = type) =
            FieldFacts(inputType, packageName = pkg, texts = listOf(hint), fieldId = id).storageKey()
        val message = 0x7f0a0123
        assertEquals("com.example.app #7f0a0123 80001", key(message))
        assertTrue("a form can use one id for every row", key(message, "Nachricht") != key(message, "Benutzername"))
        assertEquals(4, setOf(key(message), key(message + 1), key(message, pkg = "a.b"), key(message, inputType = TEXT)).size)
        // No id, or one that was made up at run time, or the one of every settings dialog.
        for (id in listOf(-1, 0, 7, 0xF1F2, android.R.id.edit)) {
            assertNull(key(id))
            val byHint = key(id, "Write to Anna")!!
            assertFalse(byHint, "Anna" in byHint)
            assertTrue(byHint != key(id, "Write to Bob"))
        }
        assertNull("usernames are searched for as well", key(message, "Search"))
        // All pages of a browser share one view.
        assertNull(key(message, pkg = "org.mozilla.firefox"))
        fun bridge(options: Int) = InputConnectionBridge().apply { onStartInput(field(type, options = options, id = message)) }
        assertEquals(key(message), bridge(0).fieldKey)
        assertNull(bridge(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING).fieldKey)
    }

    @Test fun `what counts as the second word of a sentence`() {
        for (text in listOf("hello ", "so hi ", "ok, then ", "don't ", "Hi! ", "at 5 we ", "hello  ", "\u00e9t\u00e9 ")) {
            assertTrue(text, startsAnotherWord(text, ""))
        }
        for (text in listOf(
            "", " ", "hello", "a ", "user_1 ", "john99 ", "foo.bar ", "@anna ", "XKCD ", "12 ", "- ", "'' ",
            "x = foo ", "int f() ", "if (a ", "end; begin ", "<b> text ",
        )) assertFalse(text, startsAnotherWord(text, ""))
        assertFalse(startsAnotherWord("return ", "x; }"))
    }

    @Test fun `what counts as program code in a field that was taken for prose`() {
        for (text in listOf("fn main() {", "x = 1", "return x;\nnext", "return x; \n")) assertTrue(text, looksLikeCode(text))
        for (text in listOf("", "see you ;)", "ok (maybe) :-)", "yes; no", "a <3 b\nc")) assertFalse(text, looksLikeCode(text))
    }

    @Test fun `three corrections in a row taken back`() {
        val c = RevertCounter()
        repeat(2) { c.corrected(); assertFalse(c.reverted()) }
        // One that stays starts the count again.
        c.corrected(); c.corrected()
        assertFalse(c.reverted())
        c.corrected(); assertFalse(c.reverted())
        c.corrected(); assertTrue(c.reverted())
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
            // Without a space, or after an abbreviation, no sentence has ended.
            assertFalse(caps(type, "example."))
            assertFalse(caps(type, "at 5 p.m. "))
            assertTrue(caps(type, "at 5 pm. "))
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
        assertEquals(InputConnectionBridge.Deleted("hello  ", "say "), bridge.deleteLastWordWithContext(ic))
        assertEquals("say |", ed.toString())
    }

    @Test fun `delete word with a selection removes only the selection`() {
        ed.set("say |hello| you")
        assertEquals(InputConnectionBridge.Deleted("hello", "say "), bridge.deleteLastWordWithContext(ic))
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

    @Test fun `the word before the last one is replaced`() {
        for ((trailing, now, want) in listOf(
            Triple(" ", "I want too go |", "I want to go |"),
            Triple("", "too go| home", "to go| home"),
            Triple(", ", "want too\u00A0go,\u00A0|", "want to\u00A0go,\u00A0|"),
        )) {
            ed.set(now)
            assertTrue(bridge.changePrevWord(ic, "too", "to", "go", trailing))
            assertEquals(want, ed.toString())
        }
    }

    @Test fun `the word before the last one stays if the text is another`() {
        // `éatoo` only ends like it, and `Too` was edited since.
        val texts = listOf(
            "I want 2 go |", "éatoo go |", "Too go |", "too, go |", "too\ngo |", "too go|", "too go home |", "too go | |", "|too go ", "|",
        )
        for (text in texts) {
            ed.set(text)
            assertFalse(text, bridge.changePrevWord(ic, "too", "to", "go", " "))
            assertEquals(text, ed.toString())
        }
    }

    @Test fun `a word and the change before it are one step for the app`() {
        for ((start, changed, want) in listOf(
            Triple("I want too |", true, "I want to go |"),
            Triple("I want 2 |", false, "I want 2 go |"),
        )) {
            ed.set(start)
            ic.setComposingText("gp", 1)
            ed.batches.clear()
            assertEquals(changed, bridge.commitWordAndChangePrev(ic, "gp", "go", appendSpace = true, "too", "to"))
            assertEquals(want, ed.toString())
            assertEquals(listOf(want), ed.batches)
        }
    }

    @Test fun `without the word before, the other one can be written instead`() {
        ed.set("I want 2 |")
        ic.setComposingText("ecat", 1)
        assertFalse(bridge.commitWordAndChangePrev(ic, "ecat", "cat", appendSpace = true, "th", "the", otherwise = "ecat"))
        assertEquals("I want 2 ecat |", ed.toString())
    }

    @Test fun `marks of the app are seen, those of the keyboard are not`() {
        fun marked(text: String, later: Int, from: Int = 0, to: Int = 0, span: Any? = null, flags: Int = 0): Boolean {
            ed.set(text)
            if (span != null) ed.buffer.setSpan(span, from, to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE or flags)
            return bridge.isMarkedByApp(ic, ed.selStart, later)
        }
        assertFalse(marked("the so |", 3))
        assertTrue(marked("the @so |", 4))
        assertTrue(marked("the \uFFFC |", 2))
        assertTrue(marked("the so |", 3, 4, 6, ForegroundColorSpan(1)))
        assertTrue(marked("the so |", 3, 4, 6, Annotation("mention", "1")))
        assertFalse("the changed word", marked("the so |", 3, 0, 3, ForegroundColorSpan(1)))
        assertFalse("all of it", marked("the so |", 3, 0, 7, ForegroundColorSpan(1)))
        assertFalse("spelling", marked("the so |", 3, 4, 6, SuggestionSpan(RuntimeEnvironment.getApplication(), arrayOf("sew"), 0)))
        assertFalse(marked("the so|", 2, 4, 6, UnderlineSpan(), Spanned.SPAN_COMPOSING))
    }

    @Test fun `merge replaces both words`() {
        ed.set("please for |")
        ic.setComposingText("get", 1)
        assertTrue(bridge.commitMergeWithPrev(ic, "get", "for", "forget", appendSpace = true))
        assertEquals("please forget |", ed.toString())
    }

    @Test fun `merge is refused if the previous word is not there`() {
        ed.set("for 5 |")
        ic.setComposingText("get", 1)
        assertFalse(bridge.commitMergeWithPrev(ic, "get", "for", "forget", appendSpace = true))
        assertEquals("for 5 get|", ed.toString())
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
        assertEquals(PunctSpaces("hello", tookBefore = true, addedAfter = true), bridge.commitSmartPunctuation(ic, ",", autoSpaceAfter = true))
        assertEquals("hello, |", ed.toString())
        val place = bridge.readPlace(ic)
        assertTrue(bridge.isAtPlace(ic, place))
        for (other in listOf("hello, |x|", "oh hello, |", "hello,|", "hello, , |")) {
            ed.set(other)
            assertFalse(other, bridge.isAtPlace(ic, place))
        }
        // In a long text the end of it is enough.
        ed.set("a".repeat(300) + ". |")
        val far = bridge.readPlace(ic)
        assertTrue(bridge.isAtPlace(ic, far))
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
        assertEquals(PunctSpaces("3", tookBefore = false, addedAfter = false), bridge.commitSmartPunctuation(ic, ".", autoSpaceAfter = true))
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
