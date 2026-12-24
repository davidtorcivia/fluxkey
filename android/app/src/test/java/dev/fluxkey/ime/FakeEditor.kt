package dev.fluxkey.ime

import android.content.Context
import android.text.Editable
import android.text.InputType
import android.text.Selection
import android.text.SpannableStringBuilder
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo

/**
 * The framework's own editing logic on a plain text buffer.
 *
 * @param queued edits wait for the end of the outermost batch, and until then the old text is read, as in Compose text
 * fields. Deleting does not spare the composing word there either.
 */
class FakeEditor(context: Context, text: String = "", private val queued: Boolean = false) {
    val buffer: Editable = SpannableStringBuilder()
    val keys = ArrayList<Int>()
    val keyEvents = ArrayList<KeyEvent>()

    /** What Enter was to do. */
    val actions = ArrayList<Int>()
    var clip = ""

    /** A key that the keyboard sends takes effect only with the next edit, but before it. */
    var isLate = false
    private val lateKeys = ArrayList<KeyEvent>()

    /** Whether it can copy and the like. */
    var hasMenu = true

    /** The text after each outermost batch of edits, which is when an app reports it. */
    val batches = ArrayList<String>()
    private var batchDepth = 0
    private val waiting = ArrayList<() -> Unit>()
    private var isApplying = false

    private fun edit(step: () -> Unit): Boolean {
        val late = lateKeys.toList()
        lateKeys.clear()
        late.forEach(::key)
        if (queued && batchDepth > 0 && !isApplying) waiting += step else step()
        return true
    }

    val ic = object : BaseInputConnection(View(context), true) {
        override fun getEditable(): Editable = buffer
        override fun beginBatchEdit(): Boolean {
            batchDepth++
            return true
        }
        override fun commitText(text: CharSequence?, newCursorPosition: Int) = edit { super.commitText(text, newCursorPosition) }
        override fun setComposingText(text: CharSequence?, newCursorPosition: Int) =
            edit { super.setComposingText(text, newCursorPosition) }
        override fun finishComposingText() = edit { super.finishComposingText() }
        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int) = edit {
            if (queued) {
                buffer.delete(selEnd, minOf(buffer.length, selEnd + afterLength))
                buffer.delete(maxOf(0, selStart - beforeLength), selStart)
                if (composingStart == composingEnd) removeComposingSpans(buffer)
            } else {
                super.deleteSurroundingText(beforeLength, afterLength)
            }
        }
        override fun endBatchEdit(): Boolean {
            if (batchDepth == 1 && waiting.isNotEmpty()) {
                isApplying = true
                waiting.forEach { it() }
                waiting.clear()
                isApplying = false
            }
            if (--batchDepth == 0) batches += this@FakeEditor.toString()
            return batchDepth > 0
        }
        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.action == KeyEvent.ACTION_DOWN) keys.add(event.keyCode)
            keyEvents += event
            if (isLate) lateKeys += event
            return true
        }
        override fun performEditorAction(actionCode: Int): Boolean {
            actions += actionCode
            return true
        }
        override fun performContextMenuAction(id: Int): Boolean {
            if (!hasMenu) return false
            if (id == android.R.id.copy || id == android.R.id.cut) clip = buffer.substring(selStart, selEnd)
            when (id) {
                android.R.id.copy -> {}
                android.R.id.cut -> write("")
                android.R.id.paste -> write(clip)
                android.R.id.selectAll -> Selection.setSelection(buffer, 0, buffer.length)
                else -> return false
            }
            return true
        }
    }

    init {
        set(text)
    }

    /** `|` marks the cursor, or both ends of a selection. */
    fun set(marked: String) {
        val a = marked.indexOf('|').let { if (it < 0) marked.length else it }
        val b = marked.lastIndexOf('|').let { if (it <= a) a else it - 1 }
        buffer.replace(0, buffer.length, marked.replace("|", ""))
        BaseInputConnection.removeComposingSpans(buffer)
        Selection.setSelection(buffer, a, b)
    }

    /** What an app does with a key that the keyboard left to it. Returns false if it is none for a text. */
    fun key(event: KeyEvent): Boolean {
        val char = event.unicodeChar
        val isText = !event.isCtrlPressed && char != 0 && char and KeyCharacterMap.COMBINING_ACCENT == 0
        val step: (() -> Unit) = when (event.keyCode) {
            KeyEvent.KEYCODE_DEL -> {
                { write("", from = if (selStart == selEnd) maxOf(0, selStart - 1) else selStart) }
            }
            KeyEvent.KEYCODE_ENTER -> {
                { write("\n") }
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                { Selection.setSelection(buffer, maxOf(0, selStart - 1)) }
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                { Selection.setSelection(buffer, minOf(buffer.length, selEnd + 1)) }
            }
            else -> if (isText) ({ write(char.toChar().toString()) }) else return false
        }
        if (event.action == KeyEvent.ACTION_DOWN) step()
        return true
    }

    private fun write(text: String, from: Int = selStart) {
        val end = selEnd
        buffer.replace(from, end, text)
        Selection.setSelection(buffer, from + text.length)
    }

    val selStart get() = Selection.getSelectionStart(buffer)
    val selEnd get() = Selection.getSelectionEnd(buffer)
    val composingStart get() = BaseInputConnection.getComposingSpanStart(buffer)
    val composingEnd get() = BaseInputConnection.getComposingSpanEnd(buffer)

    /** The text with `|` at the cursor. */
    override fun toString(): String = StringBuilder(buffer).apply {
        insert(selEnd, "|")
        if (selStart != selEnd) insert(selStart, "|")
    }.toString()
}

const val TEXT = InputType.TYPE_CLASS_TEXT
const val NO_SUGGESTIONS = InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
const val CAP_SENTENCES = InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
const val CAP_WORDS = InputType.TYPE_TEXT_FLAG_CAP_WORDS
const val CAP_CHARACTERS = InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS

fun field(type: Int, pkg: String = "com.example.app", options: Int = 0, hint: String? = null, id: Int = View.NO_ID) =
    EditorInfo().apply {
        inputType = type
        packageName = pkg
        imeOptions = options
        hintText = hint
        fieldId = id
    }
