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
    private var isFinal = false

    fun clear() {
        before = emptyList()
        now = emptyList()
        isFinal = false
    }

    fun hear(text: String, at: Long, final: Boolean) {
        before = now
        now = split(text)
        if (now.size != before.size || letters(now.lastOrNull()) != letters(before.lastOrNull())) lastSince = at
        heardAt = at
        isFinal = final
    }

    /** Nothing more will be heard but the final text, and nothing better than this for a while. */
    fun settle() {
        isFinal = true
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
     * [written] have left the page. Words from [begun] on are not written yet and can change without anybody seeing it.
     */
    fun changes(written: List<String>, begun: Int, areFirstsMissing: Boolean, at: Long): List<Change> {
        val all = words(at)
        // Only the end can still be seen.
        val skipped = if (areFirstsMissing) (all.size - written.size - AHEAD).coerceAtLeast(0) else 0
        val next = all.subList(skipped, all.size)
        val n = written.size
        val m = next.size
        val cost = Array(n + 1) { IntArray(m + 1) }
        for (i in 0..n) for (j in 0..m) {
            cost[i][j] = when {
                i == 0 -> if (areFirstsMissing) 0 else j * GAP
                j == 0 -> i * GAP
                else -> minOf(cost[i - 1][j - 1] + unlike(written[i - 1], next[j - 1]), cost[i - 1][j] + GAP, cost[i][j - 1] + GAP)
            }
        }
        val out = ArrayList<Change>()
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
                if (i > 0 && j > 0 && cost[i][j] == cost[i - 1][j - 1] + unlike(written[i - 1], next[j - 1])) {
                    if (written[i - 1] == next[j - 1]) break
                    i--
                    j--
                } else if (i > 0 && cost[i][j] == cost[i - 1][j] + GAP) i-- else j--
            }
            val isAtEnd = until == n
            // A last word that is wrong stays until it is known what it is instead.
            if (isAtEnd && j == end && isLastHeldBack(at)) continue
            val isSure = isFinal || at >= heardAt + MARK_MS
            if (isAtEnd || i >= begun || isSure || isSaidTwice(next, j, end)) out += Change(i, until, next.subList(j, end).toList())
        }
        return out
    }

    /** Whether the last text had the same words here, between the same ones. */
    private fun isSaidTwice(next: List<String>, from: Int, until: Int): Boolean {
        val first = maxOf(from - 1, 0)
        val last = minOf(until + 1, next.size)
        for (start in 0..before.size - (last - first)) {
            if ((first until last).all { k ->
                    val old = before[start + k - first]
                    if (k in from until until) old == next[k] else letters(old) == letters(next[k])
                }
            ) return true
        }
        return false
    }

    /** The less, the more likely it is the same word, heard better. */
    private fun unlike(a: String, b: String): Int {
        if (a == b) return 0
        val first = letters(a).orEmpty()
        val second = letters(b).orEmpty()
        val same = first.commonPrefixWith(second).length
        return if (first == second) 1 else if (2 * same >= minOf(first.length, second.length)) 4 else 7
    }

    companion object {
        /** About as long as it takes until the engine says something new. */
        const val WORD_MS = 620L

        /** A sentence that has ended. */
        const val MARK_MS = 1300L

        private const val MARKS = ".,;:!?\"”’…"
        private const val GAP = 4
        private const val AHEAD = 24

        fun split(text: String): List<String> = text.split(' ').filter { it.isNotEmpty() }

        private fun letters(word: String?): String? = word?.filter { it.isLetterOrDigit() }?.lowercase()?.ifEmpty { word }
    }
}
