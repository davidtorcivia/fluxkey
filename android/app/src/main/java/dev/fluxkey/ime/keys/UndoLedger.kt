package dev.fluxkey.ime.keys

import dev.fluxkey.ime.needsSpaceAfter

/** Something that the keyboard or a swipe did to the text: [old] became [new]. */
internal class Act(
    val kind: Kind,
    /** The text in front of it. Less than [UndoLedger.PLACE] characters only if there is no more. */
    val place: String,
    val old: String,
    val new: String,
    val timeMs: Long,
    /** What the same key has put behind it. */
    var own: String = "",
    /** Swipe Down has put it back, so what the engine knows about it is the word as it was typed. */
    val wasPutBack: Boolean = false,
    /** The word that was deleted was still being typed. */
    val wasOpen: Boolean = false,
) {
    enum class Kind {
        CORRECTION,

        /** The word before the one that was finished. */
        WORD_BEFORE,

        /** Two words that got their space one letter further left or right. */
        MOVED_SPACE,
        DELETION,

        /** Two spaces became a period and a space. */
        SENTENCE_END,

        /** The space after a period went, as in "example.com". */
        JOIN,
        SPEECH,

        /** The opposite. */
        SPEECH_GONE,
        SNIPPET,
    }

    val isCaseOnly: Boolean get() = old.equals(new, ignoreCase = true)

    /** Something went or came as it was, so what is typed next need not fit to it. */
    val isWholeText: Boolean get() =
        kind == Kind.DELETION || kind == Kind.SPEECH || kind == Kind.SPEECH_GONE || kind == Kind.SNIPPET

    override fun toString() = "$kind \"$old\" -> \"$new\""
}

/**
 * The newest [Act] in the text.
 *
 * @param later what stands behind it, with the word being typed.
 * @param wordsSince how many words the user has finished since.
 * @param isMidWord the user is in the middle of another one.
 * @param isRightBehind nothing stands there but what came with the act, see [Act.own].
 */
internal data class Found(val later: String, val wordsSince: Int, val isMidWord: Boolean, val isRightBehind: Boolean)

/**
 * What Swipe Up can take back, the newest last. Each act knows the text around it and finds itself there again, so that
 * nobody has to count what is typed after it. What does not look as expected stays as it is.
 */
internal class UndoLedger {
    /**
     * To put an act back that was taken back. Then the text ended with [was], and now it ends with [now]. [open] is the word
     * that was being typed.
     */
    class Undone(val act: Act, val was: String, val now: String, val open: String) {
        /** The number of what Swipe Up taught the engine with it. */
        var lesson: Long? = null
    }

    private val acts = ArrayDeque<Act>()
    private val undone = ArrayDeque<Undone>()
    private var takenBackMs = Long.MIN_VALUE / 2

    val newest: Act? get() = acts.lastOrNull()
    val newestUndone: Undone? get() = undone.lastOrNull()
    val undoneCount: Int get() = undone.size

    /** How many deleted texts come back one after the other. */
    val deletions: Int get() = acts.asReversed().takeWhile { it.kind == Act.Kind.DELETION }.size

    fun add(act: Act) {
        if (acts.size == MAX_ACTS) acts.removeFirst()
        acts += act
        undone.clear()
    }

    /**
     * A key made [new] of [old], and [before] ends with that and [end]. Not kept if it does not, and then this returns
     * false. With other capitals it is the app that changed them.
     */
    fun addChange(
        kind: Act.Kind, before: String, old: String, new: String, end: String, timeMs: Long, own: String = end,
    ): Boolean {
        val from = before.length - end.length - new.length
        if (from < 0 || !isAt(before, from, new + end, ignoreCase = true)) return false
        add(Act(kind, before.take(from).takeLast(PLACE), old, before.substring(from, from + new.length), timeMs, own))
        return true
    }

    /**
     * [text] was deleted, and [before] is left: more than [PLACE] characters, or all there is.
     *
     * @param hasLeftSpace "saw[.] today": the space at the end of [before] stood behind [text].
     */
    fun addDeletion(text: String, before: String, timeMs: Long, wasOpen: Boolean = false, hasLeftSpace: Boolean = false) {
        // "one [two ]" and "one[ two] " are the same, but the space before it may still go.
        val hasBothSpaces = before.isNotEmpty() && isSpace(before.last()) && isSpace(text.last()) && !text.isBlank()
        val place = if (hasBothSpaces || hasLeftSpace) before.dropLast(1) else before
        val old = if (hasBothSpaces) before.last() + text.dropLast(1) else text
        val own = if (hasBothSpaces || hasLeftSpace) " " else ""
        add(Act(Act.Kind.DELETION, place.takeLast(PLACE), old, "", timeMs, own, wasOpen = wasOpen))
    }

    /** Knows [act] from an earlier visit to this place, unless it is here already. */
    fun addIfUnknown(act: Act) {
        if (acts.any { it.kind == act.kind && it.old == act.old && it.new == act.new }) return
        if (acts.size == MAX_ACTS) acts.removeFirst()
        acts += act
    }

    /**
     * The user swiped from the word [was] to [word]. They get [typed] back at once, not one word after the other.
     *
     * @param before ends with [word] and [end].
     * @param changedBefore the newest act came with this word and changed the one before.
     */
    fun chose(typed: String, was: String, word: String, before: String, end: String, changedBefore: Boolean, timeMs: Long) {
        val top = if (changedBefore) acts.lastOrNull()?.takeIf { it.kind == Act.Kind.WORD_BEFORE } else null
        if (top != null) acts.removeLast()
        val known = acts.lastOrNull()?.takeIf { it.kind == Act.Kind.CORRECTION && it.new == was }
        if (known != null) acts.removeLast()
        val old = known?.old ?: typed
        if (old != word) {
            val place = known?.place ?: top?.let { "${it.place}${it.old} " } ?: before.dropLast(word.length + end.length)
            add(Act(Act.Kind.CORRECTION, place.takeLast(PLACE), old, word, timeMs, end))
        }
        if (top != null) acts += top.also { it.own = " $word$end" }
    }

    /** The mark that two spaces made is another one now, or null: the user typed it after all. */
    fun changeSentenceEnd(new: String?) {
        val act = newest?.takeIf { it.kind == Act.Kind.SENTENCE_END } ?: return
        acts.removeLast()
        if (new != null) acts += Act(act.kind, act.place, act.old, new, act.timeMs)
    }

    /** The mark that came with the newest acts is another one now. */
    fun changeOwnMark(old: String, new: String) {
        for (act in acts.reversed()) {
            if (!act.own.endsWith("$old ")) return
            act.own = act.own.dropLast(old.length + 1) + new + " "
        }
    }

    /**
     * Forgets what the user has undone by hand. [before] is the text that has not changed since then, or its end.
     *
     * @param isWhole there is nothing in front of [before].
     */
    fun prune(before: String, isWhole: Boolean) {
        while (true) if (mayBeIn(newest ?: return, before, isWhole)) return else acts.removeLast()
    }

    /** Whether the newest act is where [before] ends, and there is some text to tell. */
    fun isNear(before: String, isWhole: Boolean): Boolean {
        val act = newest ?: return false
        val isSpeech = act.kind == Act.Kind.SPEECH || act.kind == Act.Kind.SPEECH_GONE
        return (isSpeech || act.place.isNotBlank() || act.new.isNotBlank()) && mayBeIn(act, before, isWhole)
    }

    /** How much text before the cursor [look] needs. */
    fun reach(act: Act): Int = PLACE + act.new.length + MAX_LATER

    /**
     * Where the newest act is. Null if the text is another, or if the user has gone on too far.
     *
     * @param before the text before the cursor, at least [reach] characters, or all of it: then it [isWhole].
     * @param open the word being typed.
     */
    fun look(before: String, isWhole: Boolean, open: String, nowMs: Long): Found? {
        val act = newest ?: return null
        if (act.place.length < PLACE && !isWhole) return null
        val later = find(act, before)?.takeIf { it.endsWith(open) } ?: return null
        val settled = later.dropLast(open.length)
        var words = wordsIn(settled) - wordsIn(act.own)
        val isUnfinished = open.isEmpty() && words > 0 && isWordChar(settled.last())
        if (isUnfinished) words--
        val isMidWord = isUnfinished || open.isNotEmpty()
        val isLate = words > 1 || isMidWord && isTooLateMidWord(act, nowMs)
        return if (isLate) null else Found(later, words, isMidWord, isRightBehind = isAt(act.own, 0, later))
    }

    fun isTooLateMidWord(act: Act, nowMs: Long) = nowMs - maxOf(act.timeMs, takenBackMs) > MID_WORD_MS

    /**
     * [later] as it has to follow [left], which ends with [Act.old]: no two words become one, and no space is left over where
     * something went.
     */
    fun follow(act: Act, left: String, later: String): String {
        val first = later.firstOrNull() ?: return later
        if (!act.isWholeText) return later
        val isApart = left.isEmpty() || left.last().isWhitespace() || isSpace(left.last())
        return when {
            isSpace(first) && isApart -> later.drop(1)
            !isWordChar(first) || isApart -> later
            isWordChar(left.last()) || act.kind == Act.Kind.SPEECH_GONE && needsSpaceAfter(left) -> " $later"
            else -> later
        }
    }

    /** The newest act is undone. [now] stands in its place, with all that is behind it. */
    fun takeBack(found: Found, open: String, nowMs: Long, now: String = newest!!.old + found.later) {
        val act = acts.removeLast()
        undone += Undone(act, act.new + found.later, now, open)
        takenBackMs = nowMs
        when (act.kind) {
            Act.Kind.SPEECH -> acts += Act(Act.Kind.SPEECH_GONE, act.place, act.new, act.old, nowMs)
            Act.Kind.SPEECH_GONE -> acts += Act(Act.Kind.SPEECH, act.place, act.new, act.old, nowMs)
            else -> {}
        }
    }

    /** [newestUndone] is there again. */
    fun putBack(nowMs: Long) {
        val act = undone.removeLast().act
        if (act.kind == Act.Kind.SPEECH || act.kind == Act.Kind.SPEECH_GONE) acts.removeLast()
        acts += Act(act.kind, act.place, act.old, act.new, nowMs, act.own, wasPutBack = true, act.wasOpen)
    }

    /** The app may have sent the text and emptied the field. Then nothing may come back that would fit in there. */
    fun onNewLine() {
        acts.removeAll { it.place.isBlank() && it.new.isBlank() }
        undone.clear()
    }

    fun forgetUndone() = undone.clear()

    fun clear() {
        acts.clear()
        undone.clear()
    }

    /** What stands behind [act]. Null if it is not there, or if it could be in two places and that makes a difference. */
    private fun find(act: Act, before: String): String? {
        val text = act.place + act.new
        var found = -1
        for (end in (if (act.place.length < PLACE) text.length else before.length) downTo text.length) {
            if (end > before.length || !isAt(before, end - text.length, text) || isWordGoingOn(act, before, end)) continue
            if (found < 0) found = end else if (without(act, before, found) != without(act, before, end)) return null
        }
        return if (found < 0) null else before.substring(found)
    }

    private fun without(act: Act, before: String, end: Int) = before.take(end - act.new.length) + act.old + before.substring(end)

    /** Letters right behind it: it is part of another word now. */
    private fun isWordGoingOn(act: Act, before: String, end: Int): Boolean =
        end in 1 until before.length && isWordChar(before[end]) && isWordChar(before[end - 1]) &&
            !(act.new.isEmpty() && isWordChar(act.old.first()))

    private fun mayBeIn(act: Act, before: String, isWhole: Boolean): Boolean {
        val text = act.place + act.new
        if (act.place.length < PLACE) return !isWhole || isAt(before, 0, text)
        for (end in before.length downTo 1) {
            if (end >= text.length) {
                if (isAt(before, end - text.length, text)) return true
            } else {
                // The rest of the place can be out of sight.
                if (isWhole || end < MIN_PLACE) return false
                if (isAt(text, text.length - end, before.take(end))) return true
            }
        }
        return false
    }

    companion object {
        const val PLACE = 64
        private const val MIN_PLACE = 16
        private const val MAX_ACTS = 10

        /** More than two words can be. */
        private const val MAX_LATER = 200

        /** In the middle of a word, Swipe Up is about that word as soon as the user must have seen what happened before. */
        const val MID_WORD_MS = 2000L

        private fun isSpace(c: Char) = c == ' ' || c == '\u00A0'
        private fun isWordChar(c: Char) = c.isLetterOrDigit() || c == '\''
        private fun wordsIn(text: String) =
            text.indices.count { isWordChar(text[it]) && (it == 0 || !isWordChar(text[it - 1])) }

        /** Editors make other spaces of the ones they are given. */
        private fun isAt(text: String, from: Int, part: String, ignoreCase: Boolean = false): Boolean {
            if (from < 0 || from + part.length > text.length) return false
            for (i in part.indices) {
                val a = text[from + i]
                val b = part[i]
                if (!a.equals(b, ignoreCase) && !(isSpace(a) && isSpace(b))) return false
            }
            return true
        }
    }
}
