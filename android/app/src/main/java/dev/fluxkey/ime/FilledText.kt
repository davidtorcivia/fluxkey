package dev.fluxkey.ime

import android.os.Build
import android.os.SystemClock
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import kotlin.math.abs

/**
 * Knows which fields a password manager may have filled. What it wrote is not the user's typing: it must
 * not be corrected, picked up as the start of a word, or learned as what comes before the next word.
 *
 * The keyboard only hears that a suggestion was tapped, not what is filled where. The same tap can fill
 * fields the user reaches minutes later, and unlocking the password manager can come first. So for
 * [FORM_MS] after a tap, any text in that app that was there before the user typed counts as filled, and
 * a field where such text was seen stays protected after that. A field that was empty is the user's.
 */
internal class FilledText {
    private class Field(val packageName: String, val id: Int, val inputType: Int, val isPassword: Boolean)

    /** Only how the text begins, to tell apart the fields of a web page, which all have the same id. */
    private class Seen(val packageName: String, val id: Int, val start: String)

    private var inField = Field("", 0, 0, false)
    private var text = ""
    private val seen = ArrayDeque<Seen>()

    private var pickedPackage: String? = null
    private var pickedAt = 0L
    private var awaitUntil = 0L
    private var hashAtPick: Int? = null

    /** The hash of the field's text after the keyboard's own last edit, while [isAwaiting]. */
    private var ownHash: Int? = null

    /** True in a field that may hold filled text. */
    var isActive = false
        private set

    /** A suggestion was tapped in this app and its text may still be on its way. */
    private val isAwaiting: Boolean get() = inField.packageName == pickedPackage && now() < awaitUntil

    private fun now() = SystemClock.elapsedRealtime()

    fun onPicked(ic: InputConnection?) {
        pickedPackage = inField.packageName
        pickedAt = now()
        awaitUntil = pickedAt + FORM_MS
        val current = read(ic)
        hashAtPick = current?.hashCode()
        ownHash = hashAtPick
        isActive = true
        text = if (inField.isPassword) "" else current.orEmpty()
    }

    /** @param lastCursor where the cursor was last known to be in the previous field. */
    fun onInputStarted(info: EditorInfo?, isPassword: Boolean, restarting: Boolean, lastCursor: Int, ic: InputConnection?) {
        val old = inField
        val new = Field(info?.packageName.orEmpty(), info?.fieldId ?: 0, info?.inputType ?: 0, isPassword)
        inField = new
        val isFormOpen = new.packageName == pickedPackage && now() - pickedAt < FORM_MS
        val known = seen.filter { it.packageName == new.packageName && it.id == new.id }
        if (!isFormOpen && known.isEmpty()) {
            isActive = false
            text = ""
            return
        }
        val found = read(ic)
        // Some apps restart the input after every letter. Another field of a web page is a restart too, but
        // there the cursor is somewhere else.
        val isStillOwn = restarting && !isActive && !isAwaiting &&
            old.packageName == new.packageName && old.id == new.id && old.inputType == new.inputType &&
            info != null && info.initialSelStart >= 0 && abs(info.initialSelStart - lastCursor) <= 2
        isActive = when {
            isStillOwn || found?.isEmpty() == true -> false
            isFormOpen -> true
            else -> found != null && known.any { found.startsWith(it.start) || it.start.startsWith(found) }
        }
        ownHash = found?.hashCode()
        remember(found.orEmpty())
        if (isActive && found != null && ownHash != hashAtPick) onArrived()
    }

    /** After every edit of the keyboard, to know it from the one of the password manager. */
    fun onOwnEdit(ic: InputConnection?) {
        if (isAwaiting) ownHash = read(ic)?.hashCode()
    }

    /**
     * For each cursor report: true if the password manager has just written the text. The time since the last
     * key says nothing here, the text can arrive right after one.
     *
     * @param composingLost the report has no composing word although there should be one. That is also so in
     * a late report of an earlier edit, but then [cursor] is not at the end.
     */
    fun hasArrived(ic: InputConnection?, cursor: Int, composingLost: Boolean): Boolean {
        if (!isAwaiting) return false
        val found = read(ic)
        if (found.isNullOrEmpty()) return false
        val hash = found.hashCode()
        val isOwn = ownHash == null || hash == ownHash
        if (isOwn && !(composingLost && cursor == found.length)) return false
        ownHash = hash
        isActive = true
        remember(found)
        onArrived()
        return true
    }

    /** The other fields follow at once, if there are any. */
    private fun onArrived() {
        awaitUntil = minOf(awaitUntil, now() + SETTLE_MS)
    }

    private fun remember(found: String) {
        text = if (isActive && !inField.isPassword) found else ""
        if (text.isEmpty()) return
        val start = text.take(START_CHARS)
        seen.removeAll { it.packageName == inField.packageName && it.id == inField.id && it.start == start }
        seen.addLast(Seen(inField.packageName, inField.id, start))
        if (seen.size > MAX_SEEN) seen.removeFirst()
    }

    /** True if a letter typed after [before] would continue filled text. */
    fun isContinuedAfter(before: String): Boolean =
        (isActive || isAwaiting) && before.lastOrNull()?.let { it.isLetterOrDigit() || it == '\'' } == true

    /** True if [token], the text between the last space and the cursor, begins with filled text. */
    fun startsToken(token: String): Boolean = isActive &&
        text.split(' ', '\u00A0', '\n', '\t').any { it.isNotEmpty() && (it.startsWith(token) || token.startsWith(it)) }

    private fun read(ic: InputConnection?): String? {
        ic ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { ic.getSurroundingText(MAX_CHARS, MAX_CHARS, 0) }.getOrNull()?.let { return it.text.toString() }
        }
        val before = ic.getTextBeforeCursor(MAX_CHARS, 0) ?: return null
        return "$before${ic.getSelectedText(0) ?: ""}${ic.getTextAfterCursor(MAX_CHARS, 0) ?: ""}"
    }

    private companion object {
        const val FORM_MS = 10 * 60_000L
        const val SETTLE_MS = 3_000L
        const val MAX_CHARS = 500
        const val START_CHARS = 3
        const val MAX_SEEN = 32
    }
}
