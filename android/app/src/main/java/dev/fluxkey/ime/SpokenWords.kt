package dev.fluxkey.ime

/**
 * Which words of a live dictation are worth writing down by hand, and which of those written have to be done anew.
 *
 * The speech engine says everything again each time. Its last word is a guess that the next text corrects as often as not, and
 * now and then it changes its mind about a word further back, and back again. A hand cannot follow that and stay calm. So the
 * last word waits until another one follows it or nothing better comes, and a word that is written already is only replaced once
 * two texts in a row say so, or the final one.
 */
internal class SpokenWords {
    /** In the words written so far, those [from] until [until] make way for [words]. */
    class Change(val from: Int, val until: Int, val words: List<String>)

    private var before = emptyList<String>()
    private var now = emptyList<String>()

    /** When the last word was first heard as it is now. */
    private var lastSince = 0L

    /** When the last text came. */
    private var heardAt = 0L

    /** Since when words are kept back that change what was written in a finished line. 0 if there are none. */
    private var doubtSince = 0L
    var isFinal = false
        private set

    /** That is only so because nobody waits any longer: what was written stays until the final text says otherwise. */
    private var isSettled = false

    fun clear() {
        before = emptyList()
        now = emptyList()
        doubtSince = 0L
        isFinal = false
        isSettled = false
    }

    fun hear(text: String, at: Long, final: Boolean) {
        before = now
        now = split(text)
        if (now.size != before.size || letters(now.lastOrNull()) != letters(before.lastOrNull())) lastSince = at
        heardAt = at
        isFinal = final
        isSettled = false
        guessedAfter = null
    }

    /** Nothing more will be heard but the final text, and nothing better than this for a while. */
    fun settle() {
        if (isFinal) return
        isFinal = true
        isSettled = true
    }

    /** When there will be more to write than now, if nothing else is heard until then. 0 if there is nothing left. */
    fun nextAt(at: Long): Long = when {
        isFinal || now.isEmpty() -> 0L
        isLastHeldBack(at) -> lastSince + WORD_MS
        at < lastSince + MARK_MS -> lastSince + MARK_MS
        at < heardAt + MARK_MS -> heardAt + MARK_MS
        else -> 0L
    }

    private fun isLastHeldBack(at: Long) = !isFinal && now.isNotEmpty() && at < lastSince + WORD_MS

    /** The last word if it comes after the [written] one but is not to be written yet, as it was heard. */
    fun guess(written: String, at: Long): String? {
        if (!isLastHeldBack(at) || now.size < 2) return null
        if (written !== guessedAfter) {
            guessedAfter = written
            guess = if (letters(written) == letters(now[now.size - 2])) now.last().trimEnd { it in MARKS }.ifEmpty { null } else null
        }
        return guess
    }
    private var guessedAfter: String? = null
    private var guess: String? = null

    /** What to write as it is known at the time [at]. */
    fun words(at: Long): List<String> {
        if (isFinal || now.isEmpty()) return now
        val last = now.last()
        // The engine ends every guess with a full stop.
        val bare = last.trimEnd { it in MARKS }
        return when {
            isLastHeldBack(at) || bare.isEmpty() -> now.subList(0, now.size - 1)
            at < lastSince + MARK_MS -> now.subList(0, now.size - 1) + bare
            else -> now
        }
    }

    /**
     * How to get from [written] to what should be there, from right to left. [firsts] are missing if words before the first one of
     * [written] have left the page. Words from [begun] on are not written yet and can change without anybody seeing it. Those from
     * [open] on are in the line of the pen, and it has to put right at once what it is writing there. A finished line is not touched
     * before it is sure.
     */
    fun changes(written: List<String>, begun: Int, open: Int, areFirstsMissing: Boolean, at: Long): List<Change> {
        val all = words(at)
        // Only the end can still be seen.
        val skipped = if (areFirstsMissing) (all.size - written.size - AHEAD).coerceAtLeast(0) else 0
        val next = all.subList(skipped, all.size)
        val n = written.size
        val m = next.size
        val a = Array(n) { letters(written[it]).orEmpty() }
        val b = Array(m) { letters(next[it]).orEmpty() }
        fun unlike(i: Int, j: Int) = if (written[i] == next[j]) 0 else unlike(a[i], b[j])
        val cost = Array(n + 1) { IntArray(m + 1) }
        for (i in 0..n) for (j in 0..m) {
            cost[i][j] = when {
                i == 0 -> if (areFirstsMissing) 0 else j * GAP
                j == 0 -> i * GAP
                else -> minOf(cost[i - 1][j - 1] + unlike(i - 1, j - 1), cost[i - 1][j] + GAP, cost[i][j - 1] + GAP)
            }
        }
        val out = ArrayList<Change>()
        var isDoubted = false
        var i = n
        var j = m
        while (i > 0 || j > 0) {
            if (i > 0 && j > 0 && written[i - 1] == next[j - 1] && cost[i][j] == cost[i - 1][j - 1]) {
                i--
                j--
                continue
            }
            // Before the first word that is left.
            if (i == 0 && areFirstsMissing) break
            val until = i
            val end = j
            while (i > 0 || j > 0) {
                if (i == 0 && areFirstsMissing) break
                val isLike = i > 0 && j > 0 && cost[i][j] == cost[i - 1][j - 1] + unlike(i - 1, j - 1)
                if (isLike && written[i - 1] == next[j - 1]) break
                // What is said last is new rather than another word for what is there.
                if (j > 0 && cost[i][j] == cost[i][j - 1] + GAP) j-- else {
                    // The pen can go on in an empty line whatever becomes of the one before.
                    if (i == n && n == open && j < end) break
                    i--
                    if (isLike) j--
                }
            }
            val isAtEnd = until == n
            // A last word that is wrong stays until it is known what it is instead.
            if (isAtEnd && j == end && isLastHeldBack(at)) continue
            val isUnderPen = i >= open && (isAtEnd || until >= begun)
            val isSure = isFinal && !isSettled || at >= heardAt + MARK_MS || isAtEnd && doubtSince != 0L && at >= doubtSince + DOUBT_MS
            if (isUnderPen || i >= begun || isSure || isSaidTwice(next, j, end, isOnlySpelling(written, i, until, next, j, end))) out += Change(i, until, next.subList(j, end).toList())
            else if (isAtEnd) isDoubted = true
        }
        if (!isDoubted) doubtSince = 0L else if (doubtSince == 0L) doubtSince = at
        return out
    }

    /** Only capitals and marks change, not the words. */
    private fun isOnlySpelling(written: List<String>, i: Int, until: Int, next: List<String>, j: Int, end: Int) =
        until - i == end - j && (0 until end - j).all { letters(written[i + it]) == letters(next[j + it]) }

    /** Whether the last text had the same words here, between the same ones. How they are spelt matters if it [isSpelling] that changes. */
    private fun isSaidTwice(next: List<String>, from: Int, until: Int, isSpelling: Boolean): Boolean {
        val first = maxOf(from - 1, 0)
        val last = minOf(until + 1, next.size)
        for (start in 0..before.size - (last - first)) {
            if ((first until last).all { k ->
                    val old = before[start + k - first]
                    if (isSpelling && k in from until until) old == next[k] else letters(old) == letters(next[k])
                }
            ) return true
        }
        return false
    }

    /** For the letters of two words: the less, the more likely it is the same word, heard better. */
    private fun unlike(a: String, b: String): Int {
        var same = 0
        while (same < minOf(a.length, b.length) && a[same] == b[same]) same++
        return if (a == b) 1 else if (2 * same >= minOf(a.length, b.length)) 4 else 7
    }

    companion object {
        /** About as long as it takes until the engine says something new. */
        const val WORD_MS = 620L

        /** A sentence that has ended. */
        const val MARK_MS = 1300L

        /** The engine cannot make up its mind, and the pen has to go on. */
        const val DOUBT_MS = 900L

        private const val MARKS = ".,;:!?\"”’…"
        private const val GAP = 4
        private const val AHEAD = 24

        fun split(text: String): List<String> = text.split(' ').filter { it.isNotEmpty() }

        /** Without marks and capitals. */
        fun letters(word: String?): String? = word?.filter { it.isLetterOrDigit() }?.lowercase()?.ifEmpty { word }
    }
}
