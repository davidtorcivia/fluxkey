package dev.fluxkey.ime

/** What the keyboard says about the text it has just changed. How it says so is up to the one who does. */
internal interface Notices {
    /** The last message can still be read. */
    val isShowing: Boolean

    // The keyboard changed a word.

    /** The word typed as [typed] is now [word]. [others] could have been meant as well, the likely ones first. */
    fun corrected(typed: String, word: String, others: List<String>)

    /** The word before the last one was [old] and is [new]. The last one may be corrected too, from [typed] to [word]. */
    fun changedBefore(old: String, new: String, typed: String?, word: String)

    /** The snippet [text] came for its [trigger]. */
    fun expanded(trigger: String, text: String, canTakeBack: Boolean)

    /** Two spaces became a period and a space. */
    fun endedSentence()

    // It took something back.

    /** [word] is as it was typed, and [isLearned]. */
    fun tookBack(word: String, isLearned: Boolean)

    /** The word before the last one is [word] again. Next time, the last one becomes [typed]. */
    fun tookBackBefore(word: String, typed: String?)
    fun tookBackSentenceEnd()

    /** A deleted text is there again. [left] more can follow. */
    fun restored(text: String, left: Int)

    /** The word being typed ended as it was. */
    fun kept(word: String, isLearned: Boolean)

    // There is a choice.

    /** [word] stands there, and it could be one of [others]. */
    fun choices(word: String, others: List<String>)

    /**
     * The user swiped to [word], and [others] are left. [old] and [new] are the word before if that is what can be taken back
     * next.
     */
    fun chose(word: String, old: String?, new: String?, others: List<String>)
    fun choseMark(mark: String, others: List<String>)

    /** [count] texts can come back. */
    fun deleted(text: String, count: Int, isOpenWord: Boolean, others: List<String>)
    fun deletedSpeech(text: String)

    /** Something else the user should know. It [isNeeded] even if they want no hints. */
    fun message(text: String, ms: Long, isNeeded: Boolean = false)

    fun offerPaste(label: String, isCode: Boolean)
    fun offerNextWord(word: String)

    /** Something newer can be taken back now than what was said last. */
    fun settle()
    fun clear()
}

/** The pill above the keys. */
internal class PillNotices(
    private val view: () -> KeyboardCanvasView?,
    /** Then the text itself must not be readable in the pill. */
    private val isPassword: () -> Boolean,
) : Notices {
    override val isShowing: Boolean get() = view()?.hud?.isVisible == true

    override fun corrected(typed: String, word: String, others: List<String>) {
        val hint = if (others.isEmpty()) "Up learn $typed" else "Down ${list(others)}"
        show(word, hint, 1600L, "Autocorrected $typed to $word")
    }

    override fun changedBefore(old: String, new: String, typed: String?, word: String) {
        val spoken = "Changed $old to $new"
        show("$old -> $new", "Up undo", 1800L, if (typed != null) "$spoken. Autocorrected $typed to $word" else spoken)
    }

    override fun expanded(trigger: String, text: String, canTakeBack: Boolean) =
        show("$trigger -> ${text.quotedShort()}", if (canTakeBack) "Up undo" else "", 1400L)

    override fun endedSentence() = show(". ", "Down , ? !  |  Up undo", 1300L)

    override fun tookBack(word: String, isLearned: Boolean) =
        if (isLearned) show("Learned \"$word\"", "saved to brain", 1700L) else show("Reverted -> \"$word\"", "", 1400L)

    override fun tookBackBefore(word: String, typed: String?) =
        show("Reverted -> $word", if (typed != null) "Up learn $typed" else "", 1400L)

    override fun tookBackSentenceEnd() = show("Reverted period", "", 1200L)

    override fun restored(text: String, left: Int) =
        show(quoting("Restored", text), if (left > 0) "$left left" else "", 1400L)

    override fun kept(word: String, isLearned: Boolean) =
        if (isLearned) show(quoting("Learned", word), "", 1600L) else show(quoting("Committed", word), "", 1400L)

    override fun choices(word: String, others: List<String>) = show(word, "Down ${list(others)}", 1500L)

    override fun chose(word: String, old: String?, new: String?, others: List<String>) =
        show(word, "Down next  |  Up ${if (new != null) "undo $old -> $new" else "learn"}", 1500L)

    override fun choseMark(mark: String, others: List<String>) {
        if (!isPassword()) show(mark, "Down cycle", 1200L)
    }

    override fun deleted(text: String, count: Int, isOpenWord: Boolean, others: List<String>) {
        if (isOpenWord) {
            show(quoting("Cleared", text), "Up undo ($count)", 1400L)
            return
        }
        val hint = when {
            others.isNotEmpty() -> "Up undo  |  Down ${list(others)}"
            count > 1 -> "Up undo ($count)"
            else -> "Up undo"
        }
        show(quoting("Deleted", text), hint, 1500L)
    }

    override fun deletedSpeech(text: String) = show("Deleted", "Up undo", 1500L, isNeeded = true)

    override fun message(text: String, ms: Long, isNeeded: Boolean) = show(text, "", ms, isNeeded = isNeeded)

    override fun offerPaste(label: String, isCode: Boolean) = show(label, if (isCode) "OTP" else "tap to paste", 5000L)

    override fun offerNextWord(word: String) = show("-> $word", "tap", 2400L)

    /** It is gone soon enough. */
    override fun settle() {}

    override fun clear() {
        view()?.clearGhostHud()
    }

    private fun show(text: String, hint: String, ms: Long, spoken: String? = null, isNeeded: Boolean = false) {
        view()?.showGhostHud(text, hint, null, ms, spoken, isNeeded)
    }

    private fun list(words: List<String>) = words.take(2).joinToString(" / ")

    private fun quoting(verb: String, text: String) = if (isPassword()) verb else "$verb \"${text.quotedShort()}\""
}
