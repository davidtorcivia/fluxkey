package dev.fluxkey.ime

import android.content.Context
import android.text.Editable
import android.text.InputType
import android.text.Selection
import android.text.SpannableStringBuilder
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

    /** The text after each outermost batch of edits, which is when an app reports it. */
    val batches = ArrayList<String>()
    private var batchDepth = 0
    private val waiting = ArrayList<() -> Unit>()
    private var isApplying = false

    private fun edit(step: () -> Unit): Boolean {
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
