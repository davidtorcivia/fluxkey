package dev.fluxkey.ime

import android.os.Build
import android.os.SystemClock
import android.text.Annotation
import android.text.InputType
import android.text.Spanned
import android.text.style.CharacterStyle
import android.text.style.ParagraphStyle
import android.text.style.SuggestionSpan
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection

/** Context-aware input field category driving automatic NumPad, PhonePad, URL, and Email layouts. */
enum class FieldKind {
    TEXT,
    NUMBER,
    PHONE,
    URI,
    EMAIL,
}

/** What [InputConnectionBridge.commitSmartPunctuation] did: the text [before] the mark, and the spaces it changed. */
data class PunctSpaces(val before: String, val tookBefore: Boolean, val addedAfter: Boolean)

/** Single-IPC snapshot of text surrounding the cursor (before, after, selection flag). */
data class SurroundingSnapshot(
    val before: String,
    val after: String,
    val hasSelection: Boolean,
)

/**
 * Hardened, low-IPC wrapper over Android's InputConnection handling app quirks (WhatsApp, Slack,
 * Chrome/WebView NBSP spaces, terminals, passwords), atomic changes of earlier words, and rock-solid Double Space.
 */
class InputConnectionBridge {
    var fieldKind: FieldKind = FieldKind.TEXT
        private set
    /**
     * Text goes in exactly as typed: no composing, correction, learning, smart spaces or double-space
     * period. True for [TypingMode.RAW] fields and [isLiteralField].
     */
    var isRawField: Boolean = false
        private set
    /**
     * Raw only because the app asked for no suggestions (usernames, codes). Unlike most other raw
     * fields it still follows the app's `TYPE_TEXT_FLAG_CAP_*` flags.
     */
    var isLiteralField: Boolean = false
        private set
    /** The `InputType.TYPE_TEXT_FLAG_CAP_*` flags to apply; 0 turns auto-capitalization off. */
    var capFlags: Int = 0
        private set
    /** Holds a password, hidden or shown: nothing typed may be learned or repeated on the HUD. */
    var isPasswordField: Boolean = false
        private set
    /** The app shows dots instead of the text. False while a password is revealed. */
    var isTextMasked: Boolean = false
        private set
    var isIncognitoField: Boolean = false
        private set
    var isUrlOrEmail: Boolean = false
        private set
    var actionLabel: String = "RETURN"
        private set
    var imeActionId: Int = EditorInfo.IME_ACTION_NONE
        private set
    var currentPackage: String = ""
        private set
    private var isEditableText = false

    // What the typing mode depends on; see [updateTypingMode].
    private var facts = FieldFacts(InputType.TYPE_CLASS_TEXT)
    private var correctEverywhere = false
    private var requestedCaps = 0
    /** What the user showed here on earlier visits, see [FluxPrefs.wantsCorrections]. */
    private var proseBefore: Boolean? = null
    /** What the typing in this visit showed. Null if nothing yet, false if the user wants no corrections. */
    private var proseThisVisit: Boolean? = null
    /** The text before the cursor when [proseThisVisit] became true. */
    private var proseText = ""

    internal val reverts = RevertCounter()

    /** For [FluxPrefs.wantsCorrections]. Null if the field cannot be recognized later or is private. */
    val fieldKey: String? get() = if (isIncognitoField) null else facts.storageKey()

    /** Corrected only because the user typed sentences here, not because of anything the app said. */
    val isLearnedProse: Boolean
        get() = !isRawField && !correctEverywhere && typingModeFor(facts.copy(isProseByUse = false)) == TypingMode.LITERAL

    /** True in all-caps fields, where auto-shift stays on from letter to letter. */
    val capsEveryLetter: Boolean get() = capFlags and InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS != 0

    /** True if auto-shift only ever depends on whether a sentence just ended. */
    val hasPlainSentenceCaps: Boolean
        get() = capFlags == InputType.TYPE_TEXT_FLAG_CAP_SENTENCES && !isRawField

    /**
     * @param correctEverywhere the user wants corrections even where the app asks for no suggestions.
     * @param sameVisit the user may still be in the same field, so what was found out about it stays.
     * @param ic shows whether the field has text.
     * @param wantsCorrections looks a [fieldKey] up, see [FluxPrefs.wantsCorrections].
     */
    fun onStartInput(
        info: EditorInfo?,
        correctEverywhere: Boolean = false,
        sameVisit: Boolean = false,
        ic: InputConnection? = null,
        wantsCorrections: (String) -> Boolean? = { null },
    ) {
        currentPackage = info?.packageName ?: ""
        val inputType = info?.inputType ?: InputType.TYPE_CLASS_TEXT
        val cls = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        val flags = inputType and InputType.TYPE_MASK_FLAGS

        val pkgLower = currentPackage.lowercase()
        val isTerminal = pkgLower.contains("termux") || pkgLower.contains("ssh") || pkgLower.contains("connectbot")
        val action = (info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        var newFacts = FieldFacts(
            inputType = inputType,
            action = action,
            packageName = currentPackage,
            texts = listOfNotNull(info?.hintText?.toString(), info?.label?.toString(), info?.fieldName),
            isTerminal = isTerminal,
            fieldId = info?.fieldId ?: View.NO_ID,
        )
        // "Show password" often makes the field an ordinary one. In Compose and Flutter the next field looks just
        // the same, but that one is usually empty.
        if (sameVisit && isPasswordField && cls == InputType.TYPE_CLASS_TEXT &&
            flags and InputType.TYPE_TEXT_FLAG_MULTI_LINE == 0 &&
            newFacts == facts.copy(inputType = inputType, action = action, isRevealedPassword = false) &&
            getSurroundingSnapshot(ic, 1, 1)?.let { it.hasSelection || it.before.isNotEmpty() || it.after.isNotEmpty() } == true
        ) newFacts = newFacts.copy(isRevealedPassword = true)
        // Apps change the Enter key of a field while someone types in it.
        if (!sameVisit || newFacts != facts.copy(action = action)) {
            proseThisVisit = null
            reverts.reset()
        }
        facts = newFacts

        isTextMasked = (cls == InputType.TYPE_CLASS_TEXT && (
            variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            )) || (cls == InputType.TYPE_CLASS_NUMBER &&
            variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        isPasswordField = isTextMasked || newFacts.isRevealedPassword || newFacts.isPasswordByHint ||
            (cls == InputType.TYPE_CLASS_TEXT && variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)

        val noPersonalized = ((info?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
        isIncognitoField = isPasswordField || noPersonalized

        val isUri = cls == InputType.TYPE_CLASS_TEXT && variation == InputType.TYPE_TEXT_VARIATION_URI
        val isEmail = cls == InputType.TYPE_CLASS_TEXT && (
            variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS
            )
        isUrlOrEmail = isUri || isEmail

        fieldKind = when {
            cls == InputType.TYPE_CLASS_PHONE -> FieldKind.PHONE
            cls == InputType.TYPE_CLASS_NUMBER || cls == InputType.TYPE_CLASS_DATETIME -> FieldKind.NUMBER
            isUri -> FieldKind.URI
            isEmail -> FieldKind.EMAIL
            else -> FieldKind.TEXT
        }

        isEditableText = cls == InputType.TYPE_CLASS_TEXT && !isTerminal

        this.correctEverywhere = correctEverywhere
        proseBefore = fieldKey?.let(wantsCorrections)
        requestedCaps = flags and CAP_FLAGS
        updateTypingMode()

        val noEnterAction = ((info?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        imeActionId = if (noEnterAction) EditorInfo.IME_ACTION_NONE else action
        actionLabel = when (imeActionId) {
            EditorInfo.IME_ACTION_SEARCH -> "SEARCH"
            EditorInfo.IME_ACTION_SEND -> "SEND"
            EditorInfo.IME_ACTION_GO -> "GO"
            EditorInfo.IME_ACTION_NEXT -> "NEXT"
            EditorInfo.IME_ACTION_DONE -> "DONE"
            else -> "RETURN"
        }
    }

    private fun updateTypingMode() {
        val typing = typingModeFor(facts.copy(isProseByUse = (proseThisVisit ?: proseBefore) == true))
        isLiteralField = typing == TypingMode.LITERAL && !correctEverywhere
        isRawField = typing == TypingMode.RAW || isLiteralField
        val neverCaps = isPasswordField || isUrlOrEmail || !isEditableText
        capFlags = when {
            neverCaps -> 0
            requestedCaps != 0 -> requestedCaps
            // Many apps forget the flag, so ordinary text fields get sentence caps without it.
            isRawField -> 0
            else -> InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
    }

    /**
     * For a literal field where the user just typed a space and now a letter. If that makes it a sentence, the
     * field is corrected from here on. Returns the text before the cursor then, otherwise null.
     */
    fun switchToProse(ic: InputConnection?): String? {
        if (!isLiteralField || (proseThisVisit ?: proseBefore) == false) return null
        if (typingModeFor(facts.copy(isProseByUse = true)) != TypingMode.CORRECTED) return null
        val snap = getSurroundingSnapshot(ic, 512, 128) ?: return null
        if (snap.hasSelection || !startsAnotherWord(snap.before, snap.after)) return null
        proseThisVisit = true
        proseText = snap.before.takeLast(96)
        updateTypingMode()
        return snap.before
    }

    /**
     * Compares what was learned about a field with the text it holds when the input starts. Returns true if that is
     * program code: then nothing typed here earlier counts any more.
     */
    fun recheckLearnedProse(ic: InputConnection?): Boolean {
        if (!isLearnedProse) return false
        val snap = getSurroundingSnapshot(ic, 512, 128) ?: return false
        val text = snap.before + snap.after
        if (looksLikeCode(text)) {
            forgetProse()
            return true
        }
        // In Compose all fields are one view, and moving to the next one looks like a restart of the same field.
        if (facts.storageKey() == null && proseText !in text) forgetProse()
        return false
    }

    /** Nothing is known about the field any more. The next sentence can change that. */
    fun forgetProse() {
        proseThisVisit = null
        proseBefore = null
        updateTypingMode()
    }

    /** The user does not want corrections here after all. */
    fun switchToLiteral() {
        proseThisVisit = false
        updateTypingMode()
    }

    /**
     * Read `before`, `after`, and `hasSelection` in ONE Binder IPC on Android 12+ (`API 31+`),
     * with a clean fallback for API 29-30 or custom editors that return null.
     */
    fun getSurroundingSnapshot(
        ic: InputConnection?,
        beforeLen: Int = 96,
        afterLen: Int = 1,
    ): SurroundingSnapshot? {
        ic ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val st = runCatching { ic.getSurroundingText(beforeLen, afterLen, 0) }.getOrNull()
            if (st != null && st.selectionStart >= 0 && st.selectionEnd >= 0) {
                val txt = st.text.toString()
                val s0 = st.selectionStart.coerceIn(0, txt.length)
                val s1 = st.selectionEnd.coerceIn(0, txt.length)
                val lo = minOf(s0, s1)
                val hi = maxOf(s0, s1)
                return SurroundingSnapshot(
                    before = txt.substring(0, lo),
                    after = txt.substring(hi),
                    hasSelection = hi > lo,
                )
            }
        }
        val selected = ic.getSelectedText(0)
        val before = if (beforeLen > 0) ic.getTextBeforeCursor(beforeLen, 0)?.toString() ?: "" else ""
        val after = if (afterLen > 0) ic.getTextAfterCursor(afterLen, 0)?.toString() ?: "" else ""
        return SurroundingSnapshot(
            before = before,
            after = after,
            hasSelection = !selected.isNullOrEmpty(),
        )
    }

    fun readContextBeforeCursor(ic: InputConnection?, maxChars: Int = 96): String {
        return ic?.getTextBeforeCursor(maxChars, 0)?.toString() ?: ""
    }

    fun getCharBeforeCursor(ic: InputConnection?): Char? {
        val s = ic?.getTextBeforeCursor(1, 0)?.toString()
        return if (!s.isNullOrEmpty()) s[0] else null
    }

    fun getCharAfterCursor(ic: InputConnection?): Char? {
        val s = ic?.getTextAfterCursor(1, 0)?.toString()
        return if (!s.isNullOrEmpty()) s[0] else null
    }

    /**
     * Pull a trailing ASCII/apostrophe word prefix (`"hel|"`, `"don'|"`) into composing text
     * using an already-fetched [SurroundingSnapshot] (ZERO extra read IPCs!).
     */
    fun pullTrailingWordPrefixFromSnapshot(
        ic: InputConnection?,
        snap: SurroundingSnapshot,
    ): Pair<String, String>? {
        ic ?: return null
        if (isRawField || snap.hasSelection) return null
        val afterCh = snap.after.firstOrNull()
        if (afterCh != null && (afterCh.isLetterOrDigit() || afterCh == '\'')) return null
        val before = snap.before
        if (before.isEmpty() || !isAsciiWordOrApos(before.last())) return null

        var start = before.length
        while (start > 0 && isAsciiWordOrApos(before[start - 1])) {
            start--
        }
        // Skip opening single quotes (`'hel|` -> `hel`) so quoted words reattach cleanly!
        while (start < before.length && before[start] == '\'') {
            start++
        }
        // Reject accented non-ASCII prefixes or identifiers (`foo_bar|`).
        if (start > 0 && !isWhitespaceOrNbsp(before[start - 1]) && before[start - 1] !in "([{\"'") {
            return null
        }
        val prefix = before.substring(start)
        if (prefix.isEmpty() || prefix.length > 24 || prefix.contains("''")) {
            return null
        }
        if (prefix.none { isAsciiLetter(it) }) return null
        val precedingContext = before.substring(0, start)

        ic.beginBatchEdit()
        try {
            ic.finishComposingText()
            ic.deleteSurroundingText(prefix.length, 0)
            ic.setComposingText(prefix, 1)
        } finally {
            ic.endBatchEdit()
        }
        return prefix to precedingContext
    }

    /** Convenience single-IPC wrapper for callers that don't already have a [SurroundingSnapshot]. */
    fun pullTrailingWordPrefixIntoComposing(ic: InputConnection?): Pair<String, String>? {
        val snap = getSurroundingSnapshot(ic, 96, 1) ?: return null
        return if (endsWithMarkedWord(ic, snap.before)) null else pullTrailingWordPrefixFromSnapshot(ic, snap)
    }

    private fun isAsciiLetter(c: Char): Boolean = (c in 'a'..'z') || (c in 'A'..'Z')
    private fun isAsciiWordOrApos(c: Char): Boolean = isAsciiLetter(c) || c == '\''
    private fun isSpaceOrNbsp(c: Char): Boolean = c == ' ' || c == '\u00A0'
    private fun isWhitespaceOrNbsp(c: Char): Boolean = c.isWhitespace() || c == '\u00A0'

    /** Case-insensitive suffix check treating ASCII space `' '` and NBSP `'\u00A0'` as equivalent. */
    fun endsWithSpaceAware(haystack: String, needle: String): Boolean {
        if (haystack.length < needle.length) return false
        val offset = haystack.length - needle.length
        for (i in needle.indices) {
            val h = haystack[offset + i]
            val n = needle[i]
            if (isSpaceOrNbsp(n)) {
                if (!isSpaceOrNbsp(h)) return false
            } else if (!h.equals(n, ignoreCase = true)) {
                return false
            }
        }
        return true
    }

    /** Like [endsWithSpaceAware], but [needle] must not be the tail of a longer word (`über` / `ber`). */
    fun endsWithWord(haystack: String, needle: String): Boolean {
        if (!endsWithSpaceAware(haystack, needle)) return false
        val i = haystack.length - needle.length
        return i == 0 || !haystack[i - 1].isLetterOrDigit()
    }

    fun isPrecededByDigit(ic: InputConnection?): Boolean {
        val ch = getCharBeforeCursor(ic) ?: return false
        return ch.isDigit()
    }

    fun setComposing(ic: InputConnection?, text: String) {
        ic ?: return
        if (isRawField) return
        ic.setComposingText(text, 1)
    }

    /** The space behind the cursor goes, because a new one comes in front of it. */
    fun takeSpaceBehind(ic: InputConnection): Boolean {
        if (getCharAfterCursor(ic)?.let(::isSpaceOrNbsp) != true) return false
        return ic.deleteSurroundingText(0, 1)
    }

    fun commitWord(ic: InputConnection?, word: String, appendSpace: Boolean) {
        ic ?: return
        val out = if (appendSpace) "$word " else word
        ic.commitText(out, 1)
    }

    /**
     * Replaces the previous word and the composing word [composing] with [mergedWord]. Returns false and changes nothing
     * if the editor does not have [oldPrevWord] there (something else was inserted since); the caller then commits the
     * unmerged word.
     */
    fun commitMergeWithPrev(
        ic: InputConnection?,
        composing: String,
        oldPrevWord: String,
        mergedWord: String,
        appendSpace: Boolean,
    ): Boolean {
        ic ?: return false
        val before = readBeforeWord(ic, composing, oldPrevWord.length + 4) ?: return false
        val replaced = when {
            endsWithWord(before, "$oldPrevWord ") -> oldPrevWord.length + 1
            endsWithWord(before, oldPrevWord) -> oldPrevWord.length
            else -> return false
        }
        ic.beginBatchEdit()
        try {
            ic.setComposingText("", 1)
            ic.deleteSurroundingText(replaced, 0)
            commitWord(ic, mergedWord, appendSpace)
        } finally {
            ic.endBatchEdit()
        }
        return true
    }

    /**
     * Commits [word] in place of the composing word [composing] and changes the word before it from [oldPrevWord] to
     * [newPrevWord], as one step for the app. If [oldPrevWord] is not there, [otherwise] is committed alone, and this
     * returns false.
     */
    fun commitWordAndChangePrev(
        ic: InputConnection?,
        composing: String,
        word: String,
        appendSpace: Boolean,
        oldPrevWord: String,
        newPrevWord: String,
        otherwise: String = word,
    ): Boolean {
        ic ?: return false
        val before = readBeforeWord(ic, composing, oldPrevWord.length + 4)
        val now = before?.takeLast(oldPrevWord.length + 1)
        // With other capitals the user has edited it since.
        if (now == null || !now.startsWith(oldPrevWord) || !endsWithWord(before, "$oldPrevWord ")) {
            commitWord(ic, otherwise, appendSpace)
            return false
        }
        ic.beginBatchEdit()
        try {
            ic.setComposingText("", 1)
            ic.deleteSurroundingText(now.length, 0)
            // The space as it is in the text, which can be another one.
            commitWord(ic, newPrevWord + now.last() + word, appendSpace)
        } finally {
            ic.endBatchEdit()
        }
        return true
    }

    /**
     * Up to [length] characters before the composing word, or null if the text does not end with it. To be read before
     * an edit: inside a batch, Compose still has the text from before the batch.
     */
    private fun readBeforeWord(ic: InputConnection, composing: String, length: Int): String? {
        val snap = getSurroundingSnapshot(ic, length + composing.length, 0) ?: return null
        if (snap.hasSelection || !snap.before.endsWith(composing)) return null
        return snap.before.dropLast(composing.length)
    }

    /**
     * Replaces [old], which ends with the composing word if there is one, with [new] and the composing word [composing].
     * Returns false and changes nothing if the text is another.
     */
    fun replaceBeforeCursor(ic: InputConnection?, old: String, new: String, composing: String): Boolean {
        ic ?: return false
        val snap = getSurroundingSnapshot(ic, old.length, 0) ?: return false
        if (snap.hasSelection || !endsWithSpaceAware(snap.before, old)) return false
        ic.beginBatchEdit()
        try {
            ic.finishComposingText()
            ic.deleteSurroundingText(old.length, 0)
            ic.commitText(new, 1)
            if (composing.isNotEmpty()) ic.setComposingText(composing, 1)
        } finally {
            ic.endBatchEdit()
        }
        return true
    }

    /** What the keyboard has made of the keys [typed], which are the last ones, becomes just those again, if it can be told. */
    fun writeLiterally(ic: InputConnection, typed: String) {
        val now = readContextBeforeCursor(ic, 2 * typed.length)
        var from = now.length
        for (c in typed.reversed()) {
            while (c != ' ' && from > 0 && isSpaceOrNbsp(now[from - 1])) from--
            if (from == 0 || !isAt(now[from - 1], c)) return
            from--
        }
        if (now.substring(from) != typed) replaceBeforeCursor(ic, now.substring(from), typed, "")
    }

    private fun isAt(there: Char, typed: Char) = there.equals(typed, ignoreCase = true) || typed == ' ' && isSpaceOrNbsp(there)

    /**
     * True if the app has done something with the text before the cursor that would be lost if it was written again, such as
     * a mention.
     *
     * @param length how much text is written anew. The last [later] characters of that are not what is being changed.
     */
    fun isMarkedByApp(ic: InputConnection?, length: Int, later: Int): Boolean {
        val text = ic?.getTextBeforeCursor(length, InputConnection.GET_TEXT_WITH_STYLES) ?: return false
        val from = (text.length - later).coerceAtLeast(0)
        // Apps can have marks of their own, which the system does not pass on. An image has a character of its own.
        if ((from until text.length).any { text[it] == '@' || text[it] == '\uFFFC' }) return true
        val spans = (text as? Spanned)?.getSpans(from, text.length, Any::class.java) ?: return false
        return spans.any { span ->
            val isMark = span is CharacterStyle && span !is SuggestionSpan || span is ParagraphStyle || span is Annotation
            isMark && text.getSpanFlags(span) and Spanned.SPAN_COMPOSING == 0 && text.getSpanEnd(span) > from &&
                // All of it is bold or the like.
                (text.getSpanStart(span) > 0 || text.getSpanEnd(span) < text.length)
        }
    }

    /** The word at the end of [before], which is the text before the cursor, belongs to a mention or the like. */
    fun endsWithMarkedWord(ic: InputConnection?, before: String): Boolean {
        val word = before.takeLastWhile { it.isLetter() || it == '\'' }
        return word.isNotEmpty() && isMarkedByApp(ic, before.length, word.length)
    }

    /**
     * Whether [before] ends in the middle of a word or behind one with letters that the engine does not know, such as "schö".
     * Not where words need no spaces between them.
     */
    fun endsWithForeignWord(before: String): Boolean =
        before.takeLastWhile { it.isLetter() || it == '\'' || it in '\u0300'..'\u036F' }.any { it in '\u00C0'..'\u058F' || it in '\u1E00'..'\u1FFF' }

    /**
     * Replaces the word before the last one: `too` in `I want too go `. The last one is [lastWord], followed by
     * [trailing] and the cursor. Returns false and changes nothing if the text is another.
     */
    fun changePrevWord(
        ic: InputConnection?,
        oldPrevWord: String,
        newPrevWord: String,
        lastWord: String,
        trailing: String,
    ): Boolean {
        ic ?: return false
        val tail = "$oldPrevWord $lastWord$trailing"
        ic.beginBatchEdit()
        try {
            val snap = getSurroundingSnapshot(ic, tail.length + 4, 0) ?: return false
            if (snap.hasSelection || !endsWithWord(snap.before, tail)) return false
            val now = snap.before.takeLast(tail.length)
            // With other capitals the user has edited it since.
            if (!now.startsWith(oldPrevWord)) return false
            // The rest as it is in the text, which can have other spaces.
            val rest = now.substring(oldPrevWord.length)
            ic.deleteSurroundingText(tail.length, 0)
            ic.commitText(newPrevWord + rest, 1)
            return true
        } finally {
            ic.endBatchEdit()
        }
    }

    /**
     * Replaces the most recently committed word in-place (Swipe Down cycling or Swipe Up revert/learn),
     * preserving any trailing space or punctuation cleanly.
     */
    fun replaceLastCommittedWord(
        ic: InputConnection?,
        oldWord: String,
        newWord: String,
        trailingChar: String = " ",
    ): Boolean {
        ic ?: return false
        val probeLen = oldWord.length + trailingChar.length + 4
        val targetWithTrail = oldWord + trailingChar
        ic.beginBatchEdit()
        try {
            ic.finishComposingText()
            val before = ic.getTextBeforeCursor(probeLen, 0)?.toString() ?: return false
            when {
                trailingChar.isNotEmpty() && endsWithSpaceAware(before, targetWithTrail) -> {
                    ic.deleteSurroundingText(targetWithTrail.length, 0)
                    ic.commitText(newWord + trailingChar, 1)
                    return true
                }
                endsWithSpaceAware(before, oldWord) -> {
                    ic.deleteSurroundingText(oldWord.length, 0)
                    ic.commitText(newWord, 1)
                    return true
                }
                else -> return false
            }
        } finally {
            ic.endBatchEdit()
        }
    }

    /** The [text] that went, and what is [before] the cursor now. With [hasLeftSpace] that ends with the space that stood behind the text. */
    data class Deleted(val text: String, val before: String, val hasLeftSpace: Boolean = false)

    /**
     * Swipe Left: deletes the entire preceding word (including trailing space/NBSP) and returns
     * the exact deleted text + updated preceding context so callers need ZERO follow-up read IPCs!
     */
    fun deleteLastWordWithContext(ic: InputConnection?): Deleted {
        ic ?: return Deleted("", "")
        ic.beginBatchEdit()
        try {
            ic.finishComposingText()
            val snap = getSurroundingSnapshot(ic, 96, 1) ?: return Deleted("", "")
            if (snap.hasSelection) {
                val sel = ic.getSelectedText(0)?.toString() ?: ""
                ic.commitText("", 1)
                return Deleted(sel, snap.before)
            }
            val before = snap.before
            if (before.isEmpty()) return Deleted("", "")

            var end = before.length
            // Consume trailing spaces / NBSPs (stop at newline).
            while (end > 0 && isSpaceOrNbsp(before[end - 1])) {
                end--
            }
            if (end == 0) {
                ic.deleteSurroundingText(before.length, 0)
                return Deleted(before, "")
            }
            if (before[end - 1] == '\n') {
                val delCount = before.length - (end - 1)
                val deleted = before.substring(end - 1)
                ic.deleteSurroundingText(delCount, 0)
                return Deleted(deleted, before.substring(0, end - 1))
            }

            var start = end
            val lastCh = before[start - 1]
            if (isWordChar(lastCh)) {
                while (start > 0 && isWordChar(before[start - 1])) {
                    start--
                }
            } else {
                while (start > 0 && !isWordChar(before[start - 1]) && !isSpaceOrNbsp(before[start - 1]) && before[start - 1] != '\n') {
                    start--
                }
            }

            // The 96-character window can cut an emoji in half.
            if (start == 0 && before[0].isLowSurrogate()) start++

            val delLen = before.length - start
            val deleted = before.substring(start)
            val isMarkBetweenWords = !isWordChar(lastCh) && end < before.length && start > 0 && isWordChar(before[start - 1]) &&
                snap.after.firstOrNull()?.let(::isWordChar) == true
            if (isMarkBetweenWords) {
                // `I saw. |today`: the space after the mark is the only one between the words.
                ic.deleteSurroundingText(delLen, 0)
                ic.commitText(before.substring(end, end + 1), 1)
                return Deleted(before.substring(start, end), before.substring(0, start) + before[end], hasLeftSpace = true)
            }
            if (delLen > 0) {
                ic.deleteSurroundingText(delLen, 0)
            }
            return Deleted(deleted, before.substring(0, start))
        } finally {
            ic.endBatchEdit()
        }
    }

    /**
     * Single-IPC grapheme-aware Backspace (handles ZWJ emojis `❤️‍🔥`, `🧑‍💻` cleanly) that also
     * returns the updated preceding text so context sync, lattice re-link, and auto-shift need 0 extra IPCs!
     */
    fun deleteSingleCharAndReadBefore(ic: InputConnection?): String? {
        ic ?: return null
        ic.beginBatchEdit()
        try {
            val snap = getSurroundingSnapshot(ic, 96, 0)
            if (snap == null) {
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
                return null
            }
            if (snap.hasSelection) {
                ic.commitText("", 1)
                return snap.before
            }
            val before = snap.before
            if (before.isEmpty()) {
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
                return ""
            }
            val tailStart = (before.length - 24).coerceAtLeast(0)
            val tail = before.substring(tailStart)
            val bi = java.text.BreakIterator.getCharacterInstance()
            bi.setText(tail)
            val end = bi.last()
            val prev = bi.previous()
            val delLen = if (prev != java.text.BreakIterator.DONE && end > prev) {
                end - prev
            } else {
                Character.charCount(Character.codePointBefore(tail, tail.length))
            }
            ic.deleteSurroundingText(delLen, 0)
            return before.substring(0, (before.length - delLen).coerceAtLeast(0))
        } finally {
            ic.endBatchEdit()
        }
    }

    /**
     * Try expanding a trailing symbol/mixed personal snippet trigger (e.g. `@@` -> email)
     * right before the cursor when Space / Swipe Right is pressed.
     */
    fun tryExpandTrailingSnippet(
        ic: InputConnection?,
        lookup: (String) -> String?,
    ): Pair<String, String>? {
        ic ?: return null
        ic.beginBatchEdit()
        try {
            val before = ic.getTextBeforeCursor(24, 0)?.toString() ?: return null
            if (before.isEmpty() || isWhitespaceOrNbsp(before.last())) return null
            val start = before.lastIndexOfAny(charArrayOf(' ', '\u00A0', '\n', '\t')) + 1
            val token = before.substring(start)
            if (token.isEmpty()) return null
            val expansion = lookup(token) ?: return null
            ic.deleteSurroundingText(token.length, 0)
            ic.commitText("$expansion ", 1)
            return token to expansion
        } finally {
            ic.endBatchEdit()
        }
    }

    /**
     * Editor-Truth Double Space (or Double Swipe Right) -> `. `:
     * Verifies and mutates atomically inside `beginBatchEdit()` and handles both ASCII space (`' '`)
     * and Chromium/WebView/Gmail NBSP (`'\u00A0'`).
     */
    fun tryApplyDoubleSpacePeriod(ic: InputConnection?): Boolean {
        ic ?: return false
        if (isRawField || isUrlOrEmail || isPasswordField) return false
        ic.beginBatchEdit()
        try {
            ic.finishComposingText()
            val snap = getSurroundingSnapshot(ic, 8, 0) ?: return false
            if (snap.hasSelection) return false
            val before = snap.before
            if (before.length < 2 || !isSpaceOrNbsp(before[before.length - 1])) return false
            val charBeforeSpace = before[before.length - 2]
            val blocked = isWhitespaceOrNbsp(charBeforeSpace) ||
                charBeforeSpace in ".?!,:;-/\\([{" || endsWithSmiley(before.dropLast(1))
            if (blocked) return false
            ic.deleteSurroundingText(1, 0)
            ic.commitText(". ", 1)
            return true
        } finally {
            ic.endBatchEdit()
        }
    }

    /** Revert a just-inserted `. ` back to ` ` (Swipe Up undo on Double Space). */
    fun revertDoubleSpacePeriod(ic: InputConnection?): Boolean {
        ic ?: return false
        ic.beginBatchEdit()
        try {
            val before = ic.getTextBeforeCursor(3, 0)?.toString() ?: return false
            if (!endsWithSpaceAware(before, ". ")) return false
            ic.deleteSurroundingText(2, 0)
            ic.commitText(" ", 1)
            return true
        } finally {
            ic.endBatchEdit()
        }
    }

    /** Replace trailing punctuation + space in-place (Swipe Down punctuation cycle). */
    fun replaceTrailingPunctuation(ic: InputConnection?, oldPunct: String, newPunct: String): Boolean {
        ic ?: return false
        val oldFull = "$oldPunct "
        ic.beginBatchEdit()
        try {
            val before = ic.getTextBeforeCursor(oldFull.length + 2, 0)?.toString() ?: return false
            if (!endsWithSpaceAware(before, oldFull)) return false
            ic.deleteSurroundingText(oldFull.length, 0)
            ic.commitText("$newPunct ", 1)
            return true
        } finally {
            ic.endBatchEdit()
        }
    }

    /**
     * Intelligent symbol spacing:
     * - Automatically removes a preceding single space/NBSP before attaching punctuation (`. , ! ? ; : ...`),
     *   closing brackets (`) ] }`), percent (`%`), and closing quotes (`"`).
     * - Preserves numeric formats (`3.14`, `1,000`, `10:30`) without inserting unwanted spaces.
     *
     * @param afterOwnSpace the keyboard put the space before the cursor there after another mark, and the user did not
     * press Space since. Then a closing quote goes to that mark: `"hello," they said`.
     */
    fun commitSmartPunctuation(
        ic: InputConnection?,
        punct: String,
        autoSpaceAfter: Boolean,
        afterOwnSpace: Boolean = false,
    ): PunctSpaces {
        ic ?: return PunctSpaces("", tookBefore = false, addedAfter = false)
        ic.beginBatchEdit()
        try {
            ic.finishComposingText()
            val lookback = if (punct == "\"") 512 else 64
            val snap = getSurroundingSnapshot(ic, lookback, 1)
            val before = snap?.before ?: ""
            val precededByDigit = before.isNotEmpty() && before.last().isDigit()
            val endsWithAttachableSpace = before.length >= 2 &&
                isSpaceOrNbsp(before[before.length - 1]) &&
                (before[before.length - 2].isLetterOrDigit() || before[before.length - 2] in ")]}\"'%.?!" ||
                    afterOwnSpace && before[before.length - 2] in ",;:")

            var retractedSpace = false
            val isClausePunct = punct in setOf(".", ",", "!", "?", ";", ":", "...")
            val isCloserOrPercent = punct in setOf(")", "]", "}", "%")
            val currentLineBefore = if (punct == "\"") before.substringAfterLast('\n') else before
            val isClosingQuote = punct == "\"" && isQuoteOpen(currentLineBefore)

            if (!isRawField && endsWithAttachableSpace && (isClausePunct || isCloserOrPercent || isClosingQuote)) {
                ic.deleteSurroundingText(1, 0)
                retractedSpace = true
            }

            val suppressNumericSpace = precededByDigit && (punct == "." || punct == ":" || punct == ",")
            val addTrailingSpace = when {
                isRawField -> false
                punct == "." && !retractedSpace && isUnfinishedAddress(before) -> false
                isClausePunct -> autoSpaceAfter && !suppressNumericSpace
                isCloserOrPercent || isClosingQuote -> autoSpaceAfter && retractedSpace
                else -> false
            }
            // Mid-sentence (`hello| world`) reuse the space that is already there.
            if (addTrailingSpace && snap?.hasSelection == false && snap.after.firstOrNull()?.let(::isSpaceOrNbsp) == true) {
                ic.deleteSurroundingText(0, 1)
            }
            val out = if (addTrailingSpace) "$punct " else punct
            ic.commitText(out, 1)
            return PunctSpaces(if (retractedSpace) before.dropLast(1) else before, retractedSpace, addTrailingSpace)
        } finally {
            ic.endBatchEdit()
        }
    }

    /** A `"` right after a digit stands for inches, unless there is a quote to close. */
    fun isQuoteOpen(line: String): Boolean {
        var isOpen = false
        line.forEachIndexed { i, c -> if (c == '"' && (isOpen || i == 0 || !line[i - 1].isDigit())) isOpen = !isOpen }
        return isOpen
    }

    /** Enough text before the cursor to know the place again. */
    fun readPlace(ic: InputConnection?): String = readContextBeforeCursor(ic, PLACE_CHARS)

    /** True if [before], at least [PLACE_CHARS] + 1 characters unless the text is shorter, ends at [place]. */
    fun isPlace(before: String, place: String): Boolean =
        endsWithSpaceAware(before, place) && (place.length >= PLACE_CHARS || before.length == place.length)

    /** True if the cursor stands at [place], with nothing selected. */
    fun isAtPlace(ic: InputConnection?, place: String): Boolean {
        val snap = getSurroundingSnapshot(ic, PLACE_CHARS + 1, 0) ?: return false
        return !snap.hasSelection && isPlace(snap.before, place)
    }

    /** Move cursor left/right by `steps` characters (spacebar or 2-finger cursor scrubbing). */
    fun moveCursorBy(ic: InputConnection?, steps: Int) =
        moveCursorBy(ic, steps, if (steps > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT)

    fun moveCursorByLines(ic: InputConnection?, lines: Int) =
        moveCursorBy(ic, lines, if (lines > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP)

    private fun moveCursorBy(ic: InputConnection?, steps: Int, code: Int) {
        ic ?: return
        if (steps == 0) return
        var count = kotlin.math.abs(steps).coerceAtMost(8)
        if (isEditableText) {
            // An arrow key at the edge of the text moves the focus to another view instead.
            val text = if (steps > 0) ic.getTextAfterCursor(count * 2, 0) else ic.getTextBeforeCursor(count * 2, 0)
            if (text != null) count = minOf(count, Character.codePointCount(text, 0, text.length))
        }
        for (i in 0 until count) {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        }
    }

    /** The app wants keys and not text, as a terminal does. */
    val wantsKeys: Boolean get() = facts.isTerminal || facts.inputType == InputType.TYPE_NULL

    /** More than one line fits in. */
    private val hasLines: Boolean
        get() = facts.inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT &&
            facts.inputType and (InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_IME_MULTI_LINE) != 0

    /** What Shift and Enter does. The key itself could send the text. */
    fun startLine(ic: InputConnection): Boolean {
        if (!hasLines) return performEnterOrAction(ic)
        ic.finishComposingText()
        ic.commitText("\n", 1)
        return false
    }

    /** The action of the field, also where Enter is not for it. Many apps that have none send with Ctrl and Enter. */
    fun send(ic: InputConnection): Boolean {
        ic.finishComposingText()
        val hasAction = facts.action != EditorInfo.IME_ACTION_NONE && facts.action != EditorInfo.IME_ACTION_UNSPECIFIED
        if (!hasAction || !ic.performEditorAction(facts.action)) sendKey(ic, KeyEvent.KEYCODE_ENTER, CTRL)
        return true
    }

    /** Presses the key [code] in the app, with these `META_*` down. */
    fun sendKey(ic: InputConnection, code: Int, meta: Int) {
        val now = SystemClock.uptimeMillis()
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            ic.sendKeyEvent(
                KeyEvent(
                    now, now, action, code, 0, meta, KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
                    KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE, InputDevice.SOURCE_KEYBOARD,
                )
            )
        }
    }

    /** Returns true if it was the action of the field, and false for a new line, or whatever the app makes of the key. */
    fun performEnterOrAction(ic: InputConnection?): Boolean {
        ic ?: return false
        ic.finishComposingText()
        if (imeActionId != EditorInfo.IME_ACTION_NONE &&
            imeActionId != EditorInfo.IME_ACTION_UNSPECIFIED
        ) {
            if (ic.performEditorAction(imeActionId)) return true
        }
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        return false
    }

    /** Zero-IPC in-memory auto-capitalization check from an already-read `before` string. */
    fun shouldAutoCapitalizeFromText(before: String): Boolean {
        if (capFlags == 0) return false
        if (capsEveryLetter || before.isEmpty()) return true
        if (capFlags and InputType.TYPE_TEXT_FLAG_CAP_WORDS != 0) {
            val word = before.trimEnd { it in "([{\"'" }
            return word.isEmpty() || isWhitespaceOrNbsp(word.last())
        }
        val trimmedEnd = before.trimEnd { isSpaceOrNbsp(it) }
        if (trimmedEnd.isEmpty()) return true
        // `foo.bar` must not become `foo.Bar`, and `p.m.` ends no sentence.
        if (trimmedEnd.length == before.length && trimmedEnd.last() != '\n' || endsWithInitials(trimmedEnd)) return false
        val last = trimmedEnd.last()
        return last == '.' || last == '!' || last == '?' || last == '\n'
    }

    fun shouldAutoCapitalize(ic: InputConnection?): Boolean {
        ic ?: return false
        if (capFlags == 0) return false
        if (capsEveryLetter) return true
        return shouldAutoCapitalizeFromText(readContextBeforeCursor(ic))
    }

    private fun isWordChar(c: Char): Boolean = c.isLetterOrDigit() || c == '\'' || c == '_'

    companion object {
        const val CTRL = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        private const val CAP_FLAGS = InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
            InputType.TYPE_TEXT_FLAG_CAP_WORDS or
            InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        private const val PLACE_CHARS = 64
    }
}
