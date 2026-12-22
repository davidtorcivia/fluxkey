package dev.fluxkey.ime

import android.os.Build
import android.text.InputType
import android.view.KeyEvent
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

/** Single-IPC snapshot of text surrounding the cursor (before, after, selection flag). */
data class SurroundingSnapshot(
    val before: String,
    val after: String,
    val hasSelection: Boolean,
)

/**
 * Hardened, low-IPC wrapper over Android's InputConnection handling app quirks (WhatsApp, Slack,
 * Chrome/WebView NBSP spaces, terminals, passwords), atomic retroactive edits, and rock-solid Double Space.
 */
class InputConnectionBridge {
    var fieldKind: FieldKind = FieldKind.TEXT
        private set
    var isRawField: Boolean = false
        private set
    var isPasswordField: Boolean = false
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

    fun onStartInput(info: EditorInfo?) {
        currentPackage = info?.packageName ?: ""
        val inputType = info?.inputType ?: InputType.TYPE_CLASS_TEXT
        val cls = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        val flags = inputType and InputType.TYPE_MASK_FLAGS

        isPasswordField = (cls == InputType.TYPE_CLASS_TEXT && (
            variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            )) || (cls == InputType.TYPE_CLASS_NUMBER &&
            variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)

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

        val pkgLower = currentPackage.lowercase()
        val isTerminal = pkgLower.contains("termux") || pkgLower.contains("ssh") || pkgLower.contains("connectbot")
        val noSuggestions = (flags and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS) != 0

        isRawField = isPasswordField || isUrlOrEmail || isTerminal ||
            cls != InputType.TYPE_CLASS_TEXT ||
            (noSuggestions && variation == InputType.TYPE_TEXT_VARIATION_FILTER)

        val action = (info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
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
        return pullTrailingWordPrefixFromSnapshot(ic, snap)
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

    fun isPrecededByDigit(ic: InputConnection?): Boolean {
        val ch = getCharBeforeCursor(ic) ?: return false
        return ch.isDigit()
    }

    fun setComposing(ic: InputConnection?, text: String) {
        ic ?: return
        if (isRawField) return
        ic.setComposingText(text, 1)
    }

    fun commitWord(ic: InputConnection?, word: String, appendSpace: Boolean) {
        ic ?: return
        val out = if (appendSpace) "$word " else word
        ic.commitText(out, 1)
    }

    fun commitMergeWithPrev(
        ic: InputConnection?,
        oldPrevWord: String,
        mergedWord: String,
        appendSpace: Boolean,
    ) {
        ic ?: return
        ic.beginBatchEdit()
        try {
            ic.setComposingText("", 1)
            val before = ic.getTextBeforeCursor(oldPrevWord.length + 4, 0)?.toString() ?: ""
            val expectedWithSpace = "$oldPrevWord "
            if (endsWithSpaceAware(before, expectedWithSpace)) {
                ic.deleteSurroundingText(expectedWithSpace.length, 0)
            } else if (endsWithSpaceAware(before, oldPrevWord)) {
                ic.deleteSurroundingText(oldPrevWord.length, 0)
            }
            val out = if (appendSpace) "$mergedWord " else mergedWord
            ic.commitText(out, 1)
        } finally {
            ic.endBatchEdit()
        }
    }

    /**
     * Atomically replaces the word BEFORE the most recently committed word in-place
     * (used by the 3-word Viterbi lattice retroactive 1-word lookahead).
     * Example: `"I want too go "` -> `"I want to go "`.
     */
    fun applyRetroactiveEdit(
        ic: InputConnection?,
        oldPrevWord: String,
        newPrevWord: String,
        justCommittedWord: String,
        hadTrailingSpace: Boolean,
    ): Boolean {
        ic ?: return false
        val suffix = if (hadTrailingSpace) "$justCommittedWord " else justCommittedWord
        val expectedTail = "$oldPrevWord $suffix"
        ic.beginBatchEdit()
        try {
            val before = ic.getTextBeforeCursor(expectedTail.length + 4, 0)?.toString() ?: return false
            if (!endsWithSpaceAware(before, expectedTail)) return false
            ic.deleteSurroundingText(expectedTail.length, 0)
            ic.commitText("$newPrevWord $suffix", 1)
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

    /**
     * Swipe Left: deletes the entire preceding word (including trailing space/NBSP) and returns
     * the exact deleted text + updated preceding context so callers need ZERO follow-up read IPCs!
     */
    fun deleteLastWordWithContext(ic: InputConnection?): Pair<String, String> {
        ic ?: return "" to ""
        ic.beginBatchEdit()
        try {
            ic.finishComposingText()
            val snap = getSurroundingSnapshot(ic, 96, 0) ?: return "" to ""
            if (snap.hasSelection) {
                val sel = ic.getSelectedText(0)?.toString() ?: ""
                ic.commitText("", 1)
                return sel to snap.before
            }
            val before = snap.before
            if (before.isEmpty()) return "" to ""

            var end = before.length
            // Consume trailing spaces / NBSPs (stop at newline).
            while (end > 0 && isSpaceOrNbsp(before[end - 1])) {
                end--
            }
            if (end == 0) {
                ic.deleteSurroundingText(before.length, 0)
                return before to ""
            }
            if (before[end - 1] == '\n') {
                val delCount = before.length - (end - 1)
                val deleted = before.substring(end - 1)
                ic.deleteSurroundingText(delCount, 0)
                return deleted to before.substring(0, end - 1)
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

            val delLen = before.length - start
            val deleted = before.substring(start)
            if (delLen > 0) {
                ic.deleteSurroundingText(delLen, 0)
            }
            return deleted to before.substring(0, start)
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
                charBeforeSpace in ".?!,:;-/\\([{"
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
     */
    fun commitSmartPunctuation(ic: InputConnection?, punct: String, autoSpaceAfter: Boolean) {
        ic ?: return
        ic.beginBatchEdit()
        try {
            ic.finishComposingText()
            val lookback = if (punct == "\"") 512 else 64
            val before = ic.getTextBeforeCursor(lookback, 0)?.toString() ?: ""
            val precededByDigit = before.isNotEmpty() && before.last().isDigit()
            val endsWithAttachableSpace = before.length >= 2 &&
                isSpaceOrNbsp(before[before.length - 1]) &&
                (before[before.length - 2].isLetterOrDigit() || before[before.length - 2] in ")]}\"'%.?!")

            var retractedSpace = false
            val isClausePunct = punct in setOf(".", ",", "!", "?", ";", ":", "...")
            val isCloserOrPercent = punct in setOf(")", "]", "}", "%")
            val currentLineBefore = if (punct == "\"") before.substringAfterLast('\n') else before
            val isClosingQuote = punct == "\"" && (currentLineBefore.count { it == '"' } % 2 == 1)

            if (!isRawField && endsWithAttachableSpace && (isClausePunct || isCloserOrPercent || isClosingQuote)) {
                ic.deleteSurroundingText(1, 0)
                retractedSpace = true
            }

            val suppressNumericSpace = precededByDigit && (punct == "." || punct == ":" || punct == ",")
            val addTrailingSpace = when {
                isRawField -> false
                isClausePunct -> autoSpaceAfter && !suppressNumericSpace
                isCloserOrPercent || isClosingQuote -> autoSpaceAfter && retractedSpace
                else -> false
            }
            val out = if (addTrailingSpace) "$punct " else punct
            ic.commitText(out, 1)
        } finally {
            ic.endBatchEdit()
        }
    }

    /** Move cursor left/right by `steps` characters (spacebar or 2-finger cursor scrubbing). */
    fun moveCursorBy(ic: InputConnection?, steps: Int) {
        ic ?: return
        if (steps == 0) return
        val code = if (steps > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
        val count = kotlin.math.abs(steps).coerceAtMost(8)
        for (i in 0 until count) {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        }
    }

    fun performEnterOrAction(ic: InputConnection?) {
        ic ?: return
        ic.finishComposingText()
        if (imeActionId != EditorInfo.IME_ACTION_NONE &&
            imeActionId != EditorInfo.IME_ACTION_UNSPECIFIED
        ) {
            if (ic.performEditorAction(imeActionId)) return
        }
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
    }

    /** Zero-IPC in-memory auto-capitalization check from an already-read `before` string. */
    fun shouldAutoCapitalizeFromText(before: String): Boolean {
        if (isRawField || isPasswordField || isUrlOrEmail) return false
        if (before.isEmpty()) return true
        val trimmedEnd = before.trimEnd { isSpaceOrNbsp(it) }
        if (trimmedEnd.isEmpty()) return true
        val last = trimmedEnd.last()
        return last == '.' || last == '!' || last == '?' || last == '\n'
    }

    fun shouldAutoCapitalize(ic: InputConnection?): Boolean {
        ic ?: return false
        if (isRawField || isPasswordField || isUrlOrEmail) return false
        val before = ic.getTextBeforeCursor(4, 0)?.toString() ?: ""
        return shouldAutoCapitalizeFromText(before)
    }

    private fun isWordChar(c: Char): Boolean = c.isLetterOrDigit() || c == '\'' || c == '_'
}
