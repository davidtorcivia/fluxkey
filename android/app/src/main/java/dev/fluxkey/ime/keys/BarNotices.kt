package dev.fluxkey.ime.keys

import dev.fluxkey.ime.Notices
import dev.fluxkey.ime.quotedShort

/** Says in the bar what the pill above the keys says on glass. What the text shows by itself is not said again. */
internal class BarNotices(
    private val signs: Signs,
    /** The user wants to read more than what only they can put right. */
    private val isOn: () -> Boolean,
    /** Shows what the last word or sign could be as well, the present one first. */
    private val offer: (List<String>) -> Unit,
) : Notices {
    override val isShowing: Boolean get() = false

    override fun corrected(typed: String, word: String, others: List<String>) = signs.changed(word, typed)
    override fun changedBefore(old: String, new: String, typed: String?, word: String) = signs.changed(new, old)
    override fun expanded(trigger: String, text: String, canTakeBack: Boolean) =
        signs.changed(text.quotedShort(), if (canTakeBack) trigger else "")
    override fun endedSentence() = signs.settle()
    override fun tookBack(word: String, isLearned: Boolean) = signs.tookBack(word)
    override fun tookBackBefore(word: String, typed: String?) = signs.tookBack(word)
    override fun tookBackSentenceEnd() = signs.clear()
    override fun restored(text: String, left: Int) = signs.tookBack(text.quotedShort())
    override fun kept(word: String, isLearned: Boolean) = signs.clear()
    override fun choices(word: String, others: List<String>) = offer(listOf(word) + others)
    override fun chose(word: String, old: String?, new: String?, others: List<String>) = offer(listOf(word) + others)
    override fun choseMark(mark: String, others: List<String>) = offer(listOf(mark) + others)
    override fun deleted(text: String, count: Int, isOpenWord: Boolean, others: List<String>) = signs.deleted(text.quotedShort())
    override fun deletedSpeech(text: String) = signs.deleted(text.quotedShort())

    override fun message(text: String, ms: Long, isNeeded: Boolean) {
        if (isNeeded || isOn()) signs.fault(text)
    }

    /** Sym and V do that. */
    override fun offerPaste(label: String, isCode: Boolean) {}
    override fun offerNextWord(word: String) = signs.nextWord(word)
    override fun settle() = signs.settle()
    override fun clear() = signs.clear()
}
