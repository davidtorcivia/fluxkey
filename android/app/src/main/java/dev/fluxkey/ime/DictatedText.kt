package dev.fluxkey.ime

import android.text.InputType
import android.view.inputmethod.InputConnection

/**
 * What one dictation puts into the field. Where the keyboard shows words while they are typed, it is the composing text
 * until it is final. Elsewhere, and where text is selected, the field stays as it is until then.
 *
 * Every edit first makes sure that the text is still what this left there. If not, the user or the app has done something
 * else meanwhile, and nothing is written over it.
 *
 * @param startsSentence whether a capital comes after a text.
 * @param isLowerWord whether a word has a capital only at the start of a sentence.
 */
internal class DictatedText(
    private val bridge: InputConnectionBridge,
    ic: InputConnection,
    startsSentence: (String) -> Boolean,
    private val isLowerWord: (String) -> Boolean,
) {
    private val hasSelection: Boolean
    private val selected: String?
    private val before: String
    private val leading: String
    private val trailing: String
    private val hasCapital: Boolean

    /** What stands after the cursor belongs to the same sentence. */
    private val goesOn: Boolean

    /** The part of the field that is from here, with its spaces. */
    var shown = ""
        private set

    /** The selected text that [shown] has taken the place of. */
    var replaced = ""
        private set

    /** The app has ended the composing text, but it is still there. */
    var composingLost = false

    init {
        // An opening quote can be a while back.
        val snap = bridge.getSurroundingSnapshot(ic, 512, 8)
        before = snap?.before.orEmpty()
        hasSelection = snap?.hasSelection == true
        selected = if (hasSelection) ic.getSelectedText(0)?.toString() else null
        val after = snap?.after.orEmpty()
        leading = if (needsSpaceAfter(before)) " " else ""
        trailing = if (after.firstOrNull()?.isLetterOrDigit() == true) " " else ""
        goesOn = after.trimStart(' ', '\u00A0').firstOrNull()?.let { it.isLowerCase() || it in ".,;:!?" } == true
        hasCapital = startsSentence(before + leading)
    }

    private val isLive = !bridge.isRawField && !hasSelection

    /** Returns false if the field is not as it was left. */
    fun show(ic: InputConnection, text: String): Boolean {
        if (!isLive) return true
        val next = written(text)
        return next == shown || replace(ic, next, isFinal = false)
    }

    /** Like [show], for the final text. */
    fun commit(ic: InputConnection, text: String): Boolean {
        if (text.isEmpty()) return isThere(ic)
        if (!replace(ic, written(text), isFinal = true)) return false
        replaced = selected.orEmpty()
        return true
    }

    /** Leaves the field as it was before. */
    fun remove(ic: InputConnection): Boolean = shown.isEmpty() || replace(ic, "", isFinal = true)

    private fun replace(ic: InputConnection, next: String, isFinal: Boolean): Boolean {
        if (!isThere(ic)) return false
        if (composingLost && shown.isNotEmpty()) {
            // The app may have changed its capitals or quotes.
            val now = bridge.readContextBeforeCursor(ic, shown.length)
            if (shape(now) != shape(shown)) return false
            if (!bridge.replaceBeforeCursor(ic, now, if (isFinal) next else "", if (isFinal) "" else next)) return false
        } else if (isFinal) {
            ic.commitText(next, 1)
        } else {
            ic.setComposingText(next, 1)
        }
        composingLost = false
        shown = next
        return true
    }

    /** True if the cursor still stands behind [shown]. Also if the app does not say, as in a terminal. */
    fun isThere(ic: InputConnection): Boolean {
        val expected = before + shown
        val place = expected.takeLast(PLACE_CHARS)
        val snap = bridge.getSurroundingSnapshot(ic, PLACE_CHARS + 1, 0) ?: return true
        if (snap.hasSelection != (hasSelection && shown.isEmpty())) return false
        if (snap.hasSelection && ic.getSelectedText(0)?.toString() != selected) return false
        if (bridge.endsWithSpaceAware(snap.before, place)) return expected.length >= PLACE_CHARS || snap.before.length == place.length
        if (snap.before.isEmpty()) return ic.getTextBeforeCursor(1, 0) == null
        // Some apps make other quotes and dashes of what they are given.
        val found = letters(snap.before)
        return shown.isNotEmpty() && if (expected.length < PLACE_CHARS) found == letters(place) else found.endsWith(letters(place))
    }

    private fun letters(text: String) = text.filter { it.isLetterOrDigit() }.lowercase()

    /** Which letters and spaces are where. */
    private fun shape(text: String) = text.map {
        if (it.isLetterOrDigit()) it.lowercaseChar() else if (it.isWhitespace() || it == '\u00A0') ' ' else '.'
    }

    /** [text] as it goes into the field. */
    private fun written(text: String): String {
        if (text.isEmpty()) return ""
        val body = if (goesOn) text.removeSuffix(".").ifEmpty { text } else text
        val cased = when {
            bridge.capsEveryLetter -> body.uppercase()
            bridge.capFlags and InputType.TYPE_TEXT_FLAG_CAP_WORDS != 0 ->
                WORD_START.replace(body) { it.value.uppercase() }
            hasCapital -> body.replaceFirstChar { it.uppercaseChar() }
            hasSentenceCapital(body) -> body.replaceFirstChar { it.lowercaseChar() }
            else -> body
        }
        return (if (cased.first() in ".,;:!?") "" else leading) + cased + trailing
    }

    /** True if the first word would not have its capital inside a sentence. */
    private fun hasSentenceCapital(text: String): Boolean {
        val word = text.takeWhile { it.isLetter() || it == '\'' || it == '’' }.replace('’', '\'')
        if (word.firstOrNull()?.isUpperCase() != true || word.drop(1).any { it.isUpperCase() }) return false
        // "I", "I'd" and the like, "X-ray".
        if (word == "I" || word.startsWith("I'") || word.length == 1 && word != "A") return false
        return isLowerWord(word)
    }

    private companion object {
        const val PLACE_CHARS = 64
        val WORD_START = Regex("""(?<![\p{L}\p{N}'’])\p{Ll}""")
    }
}

/** Whether a word that follows [before] needs a space first. */
internal fun needsSpaceAfter(before: String): Boolean {
    val last = before.lastOrNull() ?: return false
    if (last.isWhitespace() || last == '\u00A0' || last in "([{<“‘/\\@#_$€£¥~-–—") return false
    if (last != '"' && last != '\'') return true
    // A closing quote, or an opening one?
    val line = before.dropLast(1).substringAfterLast('\n')
    return if (last == '"') line.count { it == '"' } % 2 == 1 else line.lastOrNull()?.isWhitespace() == false
}
