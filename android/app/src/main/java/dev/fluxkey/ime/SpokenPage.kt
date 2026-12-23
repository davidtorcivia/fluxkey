package dev.fluxkey.ime

import android.graphics.Canvas
import android.graphics.Paint
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * A page of lines on which a pen writes what is said, as in a letter. There is one pen, which goes from word to word in one motion,
 * faster if it has fallen behind, and never back to a line that is finished. A wrong word under the pen is taken back into it. One
 * further back stands until the pen is between two words, and then gives way to the right one where it stands. A word stays in the
 * line in which it was once written: the others make room for a longer one.
 *
 * What has left the page is forgotten. All lengths are in pixels, from the left margin and the line of the first words.
 */
internal class SpokenPage(private val hand: () -> Calligraphy?, private val type: Paint) {
    private class Word(val text: String) {
        /** Null if there is no hand, or a character in it that the hand does not know. Then it is set in type. */
        var writing: Calligraphy.Writing? = null
        var isLaid = false
        var width = 0f
        var line = 0
        var x = 0f
        private var from = 0f
        private var movedAt = NEVER

        /** How much of it the pen has written, as a distance. */
        var ink = 0f
        var isDone = false

        /** When it began to come, or to go, without the pen, and how long that takes. */
        var since = NEVER
        var takes = CHANGE_MS

        /** As much of it was there already. */
        var kept = 0f

        /** The line that leads to it was there already. */
        var isLinkKept = false

        /** How far the line behind it reaches, if it is on its way out. */
        var tail = 0f

        /** The time by which it should be there. */
        var due = 0L

        /** The last letter ends by itself because the next word does not begin on the line. */
        var isFree = false

        /** How far the pen has come from the word before. */
        var way = 0f

        fun length(tall: Float): Float = writing?.length ?: (width * 2.2f + tall)

        fun moveTo(to: Float, now: Long, moves: Boolean) {
            if (to == x) return
            from = xAt(now)
            movedAt = if (moves) now else NEVER
            x = to
        }

        fun standAt(to: Float) {
            x = to
            movedAt = NEVER
        }

        fun xAt(now: Long): Float {
            val part = (now - movedAt) / MOVE_MS
            return if (part >= 1f) x else from + (x - from) * VoiceLine.smooth(part)
        }

        /** It is there from [now] on, all at once. */
        fun appear(now: Long, kept: Float) {
            this.kept = kept
            since = now
            isDone = true
            way = WHOLE
        }

        /** From 0 to 1 as it comes. What was there before is gone by then: two words in one place cannot be read. */
        fun come(now: Long) = VoiceLine.smooth((now - since - COME_AFTER_MS) / (CHANGE_MS - COME_AFTER_MS))

        /** From 0 to 1 as it goes. */
        fun gone(now: Long) = VoiceLine.smooth((now - since) / if (takes == CHANGE_MS) GONE_MS else takes.toFloat())
    }

    /** What is on the page and what the pen has yet to write, up to [at]. */
    private val words = ArrayList<Word>()

    /** The word the pen is at. */
    private var at = 0

    /** Words at the end that go back into the pen, the last one first, until only [kept] of the first is left. */
    private val undone = ArrayList<Word>()
    private var kept = 0f
    private val fading = ArrayList<Word>()
    private val said = SpokenWords()
    private var areFirstsMissing = false

    /** There is more to say about the words than is done yet. */
    private var isDue = false
    private var nextAt = 0L

    // The page.
    private var width = 0f
    private var tall = 0f
    private var hair = 1f
    private var pitch = 0f
    private var rows = 1

    /** By how much the words of a line stand closer together than they should, by the last digit of its number. */
    private val narrow = FloatArray(16) { 1f }
    private val narrowGoal = FloatArray(16) { 1f }

    // The pen.
    private var speed = 0f
    private var waitsUntil = NEVER

    /** The line it is in, and how far it is on its way to the next one. */
    var line = 0
        private set
    var turn = 0f
        private set

    /** The line up to which the page has moved, or is moving. It does not go back if the pen does. */
    private var lowest = 0
    private var scrolledFrom = 0f
    private var scrolledFor = 0f

    /** The line the page shows last, on its way. */
    var scrolled = 0f
        private set

    /** Where the line ahead of the pen begins, and where it began in the line that the pen is leaving. */
    var start = 0f
        private set
    var left = 0f
        private set
    private var reach = 0f

    /** How far the pen has gone on along the line after the last word, where it waits for the next one. */
    private var ahead = 0f

    /** From 0 while it writes to 1 when it has rested a while. */
    var rest = 1f
        private set

    /** How much of the line ahead there is, and how much of the voice is to be seen on it. Both are gone while words are taken away. */
    val grown: Float get() = VoiceLine.smooth((now - growsFrom) / GROW_MS)
    val voice: Float get() = VoiceLine.smooth(voicePart)
    private var voicePart = 1f
    private var growsFrom = NEVER
    private var voiceFrom = NEVER

    /** When the voice is on a new line although there is nothing in it yet. */
    private var listensFrom = NEVER

    /** The pen has nothing in this line yet. */
    private var isLineNew = false
    private var isOver = false
    private var now = 0L

    val isEmpty: Boolean get() = words.isEmpty() && undone.isEmpty() && fading.isEmpty()

    /** There is nothing left to write. */
    val isDone: Boolean
        get() {
            if (at < words.size || isDue || undone.isNotEmpty() || turn != 0f || fading.isNotEmpty() || scrolled != lowest.toFloat()) return false
            for (i in words.indices) if (now - words[i].since < words[i].takes) return false
            return true
        }

    /** The last line there is something in. */
    val lastLine: Int get() = if (at > 0) words[at - 1].line else line

    // Where the first word begins, seen from the left end of the first line.
    private var dropX = 0f
    private var dropY = 0f

    /** How far the drop is on its way to the first word, from 0 to 1, and where it is. */
    val drop: Float get() = if (words.isEmpty() || at > 0) 0f else min(1f, words[0].way)
    val penX: Float get() = dropX * VoiceLine.smooth(drop)
    val penY: Float get() = dropY * VoiceLine.smooth(drop)

    /** Nothing is written yet. */
    val isBlank: Boolean get() = isEmpty || at == 0 && fading.isEmpty() && undone.isEmpty() && words[0].ink == 0f

    fun resize(newWidth: Float, newTall: Float, newPitch: Float, newRows: Int, newHair: Float) {
        pitch = newPitch
        hair = newHair
        if (width == newWidth && tall == newTall && rows == newRows) return
        width = newWidth
        tall = newTall
        rows = newRows
        type.textSize = newTall / 0.53f
        val all = said.words(Long.MAX_VALUE / 2)
        if (all.isNotEmpty()) stand(all)
    }

    fun clear() {
        empty()
        fading.clear()
        said.clear()
        guess = null
        scrolled = 0f
        start = 0f
        reach = 0f
        speed = 0f
        rest = 1f
        voicePart = 1f
        growsFrom = NEVER
        voiceFrom = NEVER
        listensFrom = NEVER
        waitsUntil = NEVER
        isOver = false
        isDue = false
        nextAt = 0L
        areFirstsMissing = false
    }

    private fun empty() {
        words.clear()
        undone.clear()
        fading.clear()
        at = 0
        line = 0
        lowest = 0
        turn = 0f
        ahead = 0f
        isLineNew = false
        narrow.fill(1f)
        narrowGoal.fill(1f)
    }

    /** [moves]: the pen writes it. If not, it stands there. */
    fun hear(text: String, now: Long, final: Boolean, moves: Boolean) {
        said.hear(text, now, final)
        this.now = now
        revise(moves)
    }

    /** Nothing better will come for a while. */
    fun settle(now: Long, moves: Boolean) {
        said.settle()
        this.now = now
        revise(moves)
    }

    /** The pen has only that many milliseconds left. */
    fun hurry(millis: Long) {
        val due = now + millis
        for (word in words) if (word.due > due) word.due = due
        if (wanted() > 1.2f * FASTEST * tall) writeRest()
    }

    /** More than one hand can do: what is missing is there all at once. */
    private fun writeRest() {
        if (words.size - at > mostWords()) {
            stand(said.words(Long.MAX_VALUE / 2))
            return
        }
        for (word in undone) fade(word, CHANGE_MS)
        undone.clear()
        for (i in at until words.size) {
            if (!words[i].isLaid) lay(i)
            words[i].appear(now, words[i].ink)
        }
        at = words.size
        line = words[at - 1].line
        turn = 0f
        reach = 0f
        ahead = 0f
        raise(line)
        forget()
    }

    /** Everything is said: the last word ends by itself. */
    fun end() {
        isOver = true
        ahead = 0f
        words.lastOrNull()?.isFree = true
    }

    /** There will be nothing in the line to which the pen is on its way. */
    fun straighten() {
        turn = 0f
        start = 0f
    }

    // ---- For tests ----

    /** What can be read on the page once everything is written, from the top. */
    fun lines(): List<String> = words.groupBy { it.line }.values.map { line -> line.joinToString(" ") { it.text } }

    /** Between which words there is a line, how long it is, and in which line of the page they are. */
    fun links(): List<Triple<String, Float, Int>> =
        (0 until words.size - 1).filter { it < at }.map { Triple(words[it].text + " " + words[it + 1].text, link(it), words[it].line) }

    /** The word the pen is writing. */
    val writes: String? get() = words.getOrNull(at)?.takeIf { it.ink > 0f && undone.isEmpty() }?.text

    val inkOfPen: Float get() = words.getOrNull(at)?.ink ?: 0f

    /** Words that are changing without the pen. */
    val changing: Int get() = words.count { now - it.since < it.takes }

    // ---- What to write ----

    private fun revise(moves: Boolean) {
        nextAt = said.nextAt(now)
        if (width <= 0f) return
        if (!moves) {
            stand(said.words(Long.MAX_VALUE / 2))
            return
        }
        isDue = false
        // All that was left on the page has been taken back: what comes now is its beginning.
        if (words.isEmpty()) areFirstsMissing = false
        val written = begun()
        val first = firstInLine()
        val changes = said.changes(words.map { it.text }, written, first, areFirstsMissing, now)
        if (areFirstsMissing && changes.isNotEmpty()) {
            // Little of the page would be left, because the new words seem to belong to what has gone from it before.
            val all = said.words(now)
            val left = words.size + changes.sumOf { it.words.size - (it.until - it.from) }
            if (2 * left < min(all.size, words.size)) {
                stand(all)
                for (word in words) word.since = now
                return
            }
        }
        // Whatever the pen has to do with comes first. That is the last one, or two.
        var n = 0
        while (n < changes.size && changes[n].until >= written) {
            val change = changes[n++]
            if (change.from >= written) changeUnseen(change) else if (change.from >= first) changeUnderPen(change) else {
                if (!isFree(isPenWrong = true)) {
                    isDue = true
                    return
                }
                changeAcross(change, first)
            }
        }
        if (n == changes.size) return
        if (!isFree(isPenWrong = false)) {
            isDue = true
            return
        }
        // One after the other as they are read, or all at once if there are many. From the right, so that the numbers stay right.
        var many = 0
        for (i in n until changes.size) many += max(changes[i].words.size, changes[i].until - changes[i].from)
        val until = if (many > 2 || said.isFinal) n else changes.size - 1
        for (i in until until changes.size) changeWritten(changes[i])
        flow(max(0, changes.last().from - 1))
        isDue = until > n
        waitsUntil = now + CHANGE_MS
        returnIfBlank()
    }

    /** Nothing else is going on that a change of written words would disturb. */
    private fun isFree(isPenWrong: Boolean): Boolean {
        if (now < waitsUntil || undone.isNotEmpty() || turn != 0f) return false
        return isPenWrong || said.isFinal || at >= words.size || words[at].ink == 0f
    }

    /** The first word nothing is written of yet. */
    private fun begun() = if (at < words.size && words[at].ink > 0f && undone.isEmpty()) at + 1 else at

    /** The first word that is in the line of the pen, or will be. */
    private fun firstInLine(): Int {
        var i = at
        while (i > 0 && words[i - 1].line == line) i--
        return i
    }

    private fun fresh(text: String) = Word(text).also { it.due = now + DUE_MS }

    private fun changeUnseen(change: SpokenWords.Change) {
        // The pen may be on its way there.
        if (change.from == at && at < words.size && at > 0 && words[at].way < WHOLE) ahead = max(ahead, words[at].way)
        words.subList(change.from, change.until).clear()
        for ((i, text) in change.words.withIndex()) words.add(change.from + i, fresh(text))
        for (i in change.from until words.size) words[i].isLaid = false
        if (change.from == at) goOn()
    }

    /** The last words of the line the pen is in: it takes them back, and goes on from there. */
    private fun changeUnderPen(change: SpokenWords.Change) {
        val written = begun()
        val old = words.subList(change.from, written).toList()
        val link = if (change.from > 0) link(change.from - 1) else 0f
        var far = 0f
        for (word in old) far += if (word.isDone) word.length(tall) else word.ink
        if (turn == 0f && far < FARTHEST_BACK * tall) {
            for (word in old) if (word.isDone) {
                word.ink = word.length(tall)
                word.isDone = false
            }
            undone.addAll(0, old)
            kept = 0f
        } else {
            for (word in old) fade(word, TAKE_MS)
            for (word in undone) fade(word, TAKE_MS)
            undone.clear()
            reach = 0f
            takeAway()
        }
        words.subList(change.from, change.until).clear()
        for ((i, text) in change.words.withIndex()) words.add(change.from + i, fresh(text))
        at = change.from
        for (i in at until words.size) words[i].isLaid = false
        ahead = if (link > 0f) link else 0f
        goOn()
        // What was a word is a line now, or the beginning of another word.
        if (at < words.size && link > 0f && joins(words[at - 1], words[at]) && words[at].line == words[at - 1].line) words[at].way = WHOLE
        returnIfBlank()
    }

    /** From a finished line into that of the pen: what is up there changes where it is, and the pen writes the rest anew. */
    private fun changeAcross(change: SpokenWords.Change, first: Int) {
        // As many of the new words as there is room for above.
        var n = 0
        var before: Word? = null
        for (text in change.words) {
            val word = Word(text)
            write(word)
            // The first one begins where the old one did.
            val beside = if (n == 0) words[change.from].x else before!!.x + next(before, word)
            word.line = if (n == 0) words[change.from].line else before!!.line
            word.x = beside
            if (beside + right(word) > width && (n > 0 || change.from > 0 && words[change.from - 1].line == word.line)) {
                if (++word.line >= line) break
                word.x = hang(word)
            }
            before = word
            n++
        }
        val below = SpokenWords.Change(first, change.until, change.words.drop(n))
        if (first < begun()) changeUnderPen(below) else changeUnseen(below)
        changeWritten(SpokenWords.Change(change.from, first, change.words.take(n)), 1)
        flow(max(0, change.from - 1))
        waitsUntil = now + CHANGE_MS
        returnIfBlank()
    }

    /** Words that are written and behind the pen: the right ones come where they are as they go. [flow] finds the places, and
     * the first ones, [stay] of them, keep to the line if they can. */
    private fun changeWritten(change: SpokenWords.Change, stay: Int = Int.MAX_VALUE) {
        val old = words.subList(change.from, change.until).toList()
        val isLinked = change.from > 0 && link(change.from - 1) > 0f
        for (i in change.from until change.until) words[i].tail = link(i)
        words.subList(change.from, change.until).clear()
        for ((i, text) in change.words.withIndex()) {
            val word = fresh(text)
            write(word)
            word.isLaid = true
            val before = old.getOrNull(i)
            // Into the line of the same word, or of the one that is as far on: a few words must not all go to the first line.
            val like = old.find { SpokenWords.letters(it.text) == SpokenWords.letters(text) }
                ?: if (old.size > change.words.size) old[(2 * i + 1) * old.size / (2 * change.words.size)] else before
            word.line = if (like != null && i < stay) max(like.line, if (i > 0) words[change.from + i - 1].line else 0) else NOWHERE
            word.standAt(if (word.line == NOWHERE) Float.NaN else (before?.takeIf { it.line == word.line } ?: like!!).xAt(now))
            word.appear(now, if (i == 0) before?.writing?.let { word.writing?.shared(it) } ?: 0f else 0f)
            word.isLinkKept = isLinked && i == 0
            words.add(change.from + i, word)
        }
        for (word in old) fade(word, CHANGE_MS)
        at += change.words.size - old.size
    }

    /** Finds the place of the word the pen is at, and what is left of the ones that go back into it. */
    private fun goOn() {
        val word = words.getOrNull(at)
        if (word != null) lay(at) else if (at > 0) join(at - 1)
        if (undone.isEmpty()) return
        val old = undone[0]
        kept = 0f
        val before = old.writing ?: return
        val after = word?.writing ?: return
        if (word.line != old.line) return
        val added = word.text.removePrefix(old.text)
        if (undone.size == 1 && abs(word.x - old.x) < 0.5f && old.ink >= before.length - 0.01f && after.beforeStop > 0f &&
            old.text.last() !in Calligraphy.STOPS && added != word.text && added.all { it in Calligraphy.STOPS }
        ) {
            // Only a mark behind it: the word stays as it is.
            undone.clear()
            reach = 0f
            word.ink = after.beforeStop
            word.way = WHOLE
            return
        }
        val all = before.shared(after)
        // Too little to begin with.
        if (all < tall) return
        kept = if (undone.size == 1) min(all, old.ink) else all
        word.ink = if (kept < all) kept else after.shared(before)
        word.way = WHOLE
        if (at == 0 || abs(word.x - old.x) < 0.5f) return
        val x = word.x
        word.standAt(old.xAt(now))
        word.moveTo(x, now, true)
        old.moveTo(x, now, true)
    }

    /** Where something is taken away, the line is gone for a moment. Then it grows, and only then the voice comes back. */
    private fun takeAway() {
        waitsUntil = now + TAKE_MS
        growsFrom = now + TAKE_MS
        voiceFrom = now + TAKE_MS + GROW_MS.toLong()
        voicePart = 0f
        start = min(goal(), width)
    }

    /** A line without a word above that of the pen would be a hole. */
    private fun returnIfBlank() {
        if (line == 0 || turn != 0f && at > 0) return
        val above = if (at > 0) words[at - 1].line else if (areFirstsMissing) lowest - rows else -1
        if (line <= above + 1) return
        line = max(above + 1, lowest - rows + 1)
        turn = 0f
        isLineNew = false
        for (word in undone) fade(word, TAKE_MS)
        undone.clear()
        for (i in at until words.size) {
            words[i].isLaid = false
            words[i].ink = 0f
            words[i].way = 0f
        }
        reach = 0f
        ahead = 0f
        takeAway()
    }

    /**
     * Puts the words from [from] on where they belong. Each stays in its line as long as there is room for it: they stand a
     * little closer if there has to be. Only one for which even that is not enough goes to the next line.
     */
    private fun flow(from: Int) {
        var first = min(from, words.size)
        while (first > 0 && first < words.size && words[first - 1].line == words[first].line) first--
        // By how much the lines have moved up.
        var up = 0
        var i = first
        while (i < words.size && words[i].isLaid) {
            val word = words[i]
            val before = if (i > 0) words[i - 1] else null
            val was = word.line
            var to = if (was == NOWHERE) before?.line ?: line else was - up
            var x = hang(word)
            if (before != null) {
                val beside = before.x + next(before, word)
                if (to > before.line + 1) {
                    up += to - before.line - 1
                    to = before.line + 1
                }
                if (to <= before.line) {
                    val room = if (was == NOWHERE) width else width / NARROWEST
                    if (beside + right(word) > room) to = before.line + 1 else {
                        to = before.line
                        x = beside
                    }
                }
            }
            word.line = to
            if (word.x.isNaN()) word.standAt(x) else if (was == NOWHERE || was == to) word.moveTo(x, now, was != NOWHERE) else {
                if (i < at) {
                    if (now != word.since) fading += trace(word, was)
                    word.appear(now, 0f)
                } else if (word.ink > 0f) {
                    fading += trace(word, was)
                    word.ink = 0f
                }
                word.standAt(x)
                word.way = if (i < at) WHOLE else 0f
            }
            if (i > first) join(i - 1)
            i++
        }
        if (i > first) join(i - 1)
        for (k in first until i) if (k == i - 1 || words[k + 1].line != words[k].line) squeeze(words[k])
        // The pen goes along if a word has been pushed beyond it. It does not go back.
        if (at > 0 && words[at - 1].line > line) {
            line = words[at - 1].line
            turn = 0f
            for (k in at until words.size) words[k].isLaid = false
        }
        raise(line)
    }

    /** What is left of [word] in the line where it [was]. */
    private fun trace(word: Word, was: Int) = Word(word.text).also {
        it.writing = word.writing
        it.width = word.width
        it.line = was
        it.standAt(word.xAt(now))
        it.ink = if (word.isDone) WHOLE else word.ink
        it.since = now
    }

    private fun fade(word: Word, millis: Long) {
        if (word.isDone) word.ink = WHOLE
        word.isDone = false
        word.standAt(word.xAt(now))
        word.since = now
        word.takes = millis
        fading += word
    }

    /** Everything as it is in the end, without a pen: only as many words as there is room for. */
    private fun stand(all: List<String>) {
        empty()
        isDue = false
        val seen = mostWords()
        areFirstsMissing = all.size > seen
        for (text in all.takeLast(seen)) words += Word(text)
        while (at < words.size) {
            lay(at)
            words[at].isDone = true
            words[at].way = WHOLE
            line = words[at++].line
        }
        lowest = line
        for (i in 0 until words.size - 1) join(i)
        scrolled = line.toFloat()
        if (goesOn()) ahead = AHEAD * tall
        start = goal()
        forget()
    }

    /** No more than that can be on the page. */
    private fun mostWords() = (rows * width / (1.6f * tall) / 3f).toInt() + 4

    // ---- Where it is ----

    private fun write(word: Word) {
        if (word.writing != null || word.width > 0f) return
        val hand = hand()
        if (hand != null && hand.knows(word.text) && word.text.length <= Calligraphy.LONGEST) {
            word.writing = hand.write(word.text, tall, hair)
            // Longer than the page, it gets smaller.
            val wide = word.writing!!.right
            if (wide > width) word.writing = hand.write(word.text, tall * width / wide * 0.97f, hair)
        } else {
            word.width = type.measureText(word.text)
        }
    }

    private fun right(word: Word) = word.writing?.right ?: word.width

    /** At the margin the line that leads to a small letter hangs out a little: the letters are what stands in a row. */
    private fun hang(word: Word): Float {
        val writing = word.writing ?: return 0f
        val out = if (writing.fromLine) -0.3f * tall else -min(writing.margin, 0.8f * tall)
        // The loop of a j must not reach the edge of the screen.
        return max(out, -1.25f * tall - writing.left)
    }

    private fun next(a: Word, b: Word): Float {
        val first = a.writing
        val second = b.writing
        // A quotation mark is up there where the word before may end, and would seem to belong to it.
        if (first != null && second != null) return first.next(second) + if (b.text[0] == '"') 0.4f * tall else 0f
        return right(a) + 0.7f * tall - (second?.left ?: 0f)
    }

    private fun joins(a: Word, b: Word): Boolean {
        val first = a.writing ?: return false
        return first.joins(b.writing ?: return false)
    }

    /** Whether [word] can stand in the same line as the one before, [last]. For a line that is short without it they stand a little closer. */
    private fun fits(last: Word, word: Word): Boolean {
        write(word)
        val room = if (last.x + right(last) < SHORT * width) width / CLOSER else width
        return last.x + next(last, word) + right(word) <= room
    }

    private fun squeeze(last: Word) {
        narrowGoal[last.line and 15] = min(1f, (width + 0.25f * tall) / (last.x + right(last)))
    }

    /** Finds the place of the word [i], whose neighbour before has one. The pen does not go back a line for it. */
    private fun lay(i: Int) {
        val word = words[i]
        write(word)
        word.isLaid = true
        val before = words.getOrNull(i - 1)
        if (before != null && (i > at || before.line == line) && fits(before, word)) {
            word.line = before.line
            word.standAt(before.x + next(before, word))
            squeeze(word)
        } else {
            word.line = if (before == null) line else max(before.line + 1, line)
            word.standAt(hang(word))
            narrow[word.line and 15] = 1f
            narrowGoal[word.line and 15] = 1f
        }
        if (i == 0) word.writing?.let {
            it.place(0f)
            dropX = if (it.fromLine) 0f else word.x + it.penX
            dropY = if (it.fromLine) 0f else it.penY - it.level
        }
        if (before != null) join(i - 1)
    }

    /** How the word [i] ends, now that it is known what comes after it. */
    private fun join(i: Int) {
        val word = words[i]
        val writing = word.writing ?: return
        val next = words.getOrNull(i + 1)
        if (next == null && isOver) return
        word.isFree = if (next != null && next.isLaid) next.line != word.line || !joins(word, next) else word.line != line && i < at
        // Still nothing to see of it.
        if (!word.isDone && word.ink < 0.5f * writing.length || now == word.since) writing.free = if (word.isFree) 1f else 0f
    }

    /** How long the line from the word [i] to the next one is, as far as the pen has come. */
    private fun link(i: Int): Float {
        val word = words[i]
        val writing = word.writing ?: return 0f
        if (!word.isDone || word.isFree) return 0f
        val next: Word? = if (i + 1 == at && undone.isNotEmpty()) undone[0] else if (i < at) words.getOrNull(i + 1) else null
        if (next == null || !next.isLaid || next.line != word.line || !joins(word, next)) return 0f
        val from = word.xAt(now) + writing.end
        val whole = next.xAt(now) - from
        return max(0f, if (next.way == WHOLE || next.ink > 0f || next.isDone) whole else min(whole, next.way))
    }

    // ---- The pen ----

    fun step(millis: Int, at: Long, isHeard: Boolean) {
        now = at
        val seconds = millis * 0.001f
        for (i in words.indices) {
            words[i].writing?.let {
                val goal = if (words[i].isFree) 1f else 0f
                if (it.free != goal) it.free += (goal - it.free).coerceIn(-seconds / FREE_S, seconds / FREE_S)
            }
        }
        for (i in fading.indices.reversed()) if (now - fading[i].since >= fading[i].takes) fading.removeAt(i)
        for (i in narrow.indices) if (narrow[i] != narrowGoal[i]) {
            narrow[i] += (narrowGoal[i] - narrow[i]) * (1f - exp(-seconds / 0.05f))
            if (abs(narrow[i] - narrowGoal[i]) < 0.0005f) narrow[i] = narrowGoal[i]
        }
        if (scrolled != lowest.toFloat()) {
            scrolledFor += millis
            val part = scrolledFor / if (isOver) SCROLL_FAST_MS else SCROLL_MS
            scrolled = if (part >= 1f) lowest.toFloat() else scrolledFrom + (lowest - scrolledFrom) * VoiceLine.smooth(part)
        }
        if (nextAt != 0L && now >= nextAt || isDue && isFree(isPenWrong = false)) revise(true)
        // One word for each frame: that takes a moment.
        for (i in this.at until min(this.at + 3, words.size)) if (!words[i].isLaid) {
            lay(i)
            break
        }
        go(seconds)
        follow(seconds, isHeard)
    }

    /** The page moves up until [to] is its last line. */
    private fun raise(to: Int) {
        if (to <= lowest) return
        lowest = to
        scrolledFrom = scrolled
        scrolledFor = 0f
    }

    private fun turnTo(next: Int) {
        raise(next)
        line = next
        left = start
        start = 0f
        reach = 0f
        ahead = 0f
        turn = 1e-4f
        isLineNew = true
        listensFrom = now + VOICE_MS
    }

    private fun go(seconds: Float) {
        var time = seconds
        val wanted = wanted().coerceIn(SLOWEST * tall, FASTEST * tall)
        speed += (wanted - speed) * (1f - exp(-seconds / 0.06f))
        if (turn > 0f) {
            // The page makes room before the line lies down there.
            if (scrolled != lowest.toFloat()) return
            turn += seconds / if (isOver) TURN_FAST_S else TURN_S
            // The pen begins as soon as the line has come to the margin, while its other end is still on its way.
            if (turn < BEGINS) return
            if (turn >= 1f) turn = 0f
        }
        while (time > 0f) {
            if (undone.isNotEmpty()) {
                val word = undone[undone.size - 1]
                val until = if (undone.size == 1) kept else 0f
                // The line between two words goes with the second one.
                val step = min(word.ink - until, BACK * tall * time)
                word.ink -= step
                time -= step / (BACK * tall)
                voiceFrom = now + GROW_MS.toLong()
                if (word.ink > until + 0.01f) return
                undone.removeAt(undone.size - 1)
                reach = 0f
                continue
            }
            if (at >= words.size || now < waitsUntil) {
                speed *= exp(-seconds / 0.05f)
                return
            }
            val word = words[at]
            if (!word.isLaid) lay(at)
            if (word.line > line) {
                turnTo(word.line)
                return
            }
            val before = if (at > 0) words[at - 1] else null
            if (ahead > 0f) {
                word.way = max(word.way, ahead)
                ahead = 0f
            }
            if (word.way < WHOLE) {
                val step = if (before == null) {
                    // The drop goes to where the first word begins, and becomes its first stroke.
                    if (word.line == 0 && hypot(dropX, dropY) > 0.5f * tall && word.way < 1f) {
                        word.way = min(1f, word.way + time / DROP_S)
                        return
                    }
                    0f
                } else if (before.line == word.line) {
                    // From the word before, along the line or through the air.
                    val far = word.x - before.x - (before.writing?.end ?: before.width)
                    min(far * (if (joins(before, word)) 1f else AIR) - word.way, speed * time)
                } else 0f
                if (step > 0f) {
                    word.way += step
                    time -= step / speed
                    if (time <= 0f) return
                }
                word.way = WHOLE
            }
            val length = word.length(tall)
            val step = min(length - word.ink, speed * time)
            word.ink += step
            time -= step / speed
            isLineNew = false
            // The page moves while the last letters of the line are written, so that nobody waits for it.
            if (endsLine(at) && length - word.ink < speed * (SCROLL_MS * 0.0008f)) raise(line + 1)
            if (word.ink < length - 0.01f) return
            word.isDone = true
            at++
            forget()
            // Between two words there is time to put something right.
            if (isDue) return
        }
    }

    /** Whether it is known by now that what comes after the word [i] has no room in its line. */
    private fun endsLine(i: Int): Boolean {
        val next = words.getOrNull(i + 1)
        if (next != null) return next.isLaid && next.line > words[i].line
        return !isOver && !fitsGuess(words[i])
    }

    /** The last word heard is not written yet, but whether there is room for it can be said. */
    private fun fitsGuess(last: Word): Boolean {
        val text = said.guess(last.text, now) ?: return true
        val word = guess?.takeIf { it.text == text } ?: Word(text).also { guess = it }
        return fits(last, word)
    }
    private var guess: Word? = null

    /** How fast it has to be for each word to be there in time. */
    private fun wanted(): Float {
        var most = 0f
        var far = 0f
        var turns = if (turn > 0f) (1f - turn) * TURN_S else 0f
        for (i in at until words.size) {
            val word = words[i]
            far += (if (word.isLaid) word.length(tall) else word.text.length * LETTER * tall) - word.ink + 0.6f * tall
            if (word.isLaid && word.line > (if (i > 0) words[i - 1].line else line)) turns += TURN_S
            most = max(most, far / max(0.09f, (word.due - now) * 0.001f - turns))
        }
        // It comes to a stop as softly as it goes.
        return if (far < 5f * tall) most * (0.5f + 0.1f * far / tall) else most
    }

    /** The line ahead begins under the pen, or where the last word has ended. */
    private fun follow(seconds: Float, isHeard: Boolean) {
        val isResting = undone.isEmpty() && at >= words.size && turn == 0f
        rest += ((if (isResting) 1f else 0f) - rest) * (1f - exp(-seconds / if (isResting) 0.12f else 0.03f))
        // The new line stays plain until there is something in it, but if nothing comes it has to show that it listens.
        val isQuiet = turn > 0f || undone.isNotEmpty() || now < voiceFrom || isLineNew && now < listensFrom
        voicePart = (voicePart + if (isQuiet) -seconds / 0.09f else seconds / 0.12f).coerceIn(0f, 1f)
        if (turn > 0f && turn < BEGINS) return
        if (isResting && !isOver) ahead += ((if (goesOn()) AHEAD * tall else 0f) - ahead) * (1f - exp(-seconds / 0.16f))
        val goal = min(goal(), width)
        start += (goal - start) * (1f - exp(-seconds / if (goal > start) 0.014f else 0.03f))
        if (abs(goal - start) < 0.1f) start = goal
        // Without room for the next word there is nothing left to do in this line.
        if (!isResting || isOver || isDue || words.isEmpty() || now < waitsUntil) return
        val last = words[words.size - 1]
        val room = if (said.isFinal) ROOM else ROOM_TO_HEAR
        if (last.line == line && (isHeard && width - start < room * tall || !fitsGuess(last))) {
            last.isFree = true
            turnTo(line + 1)
        }
    }

    private fun goal(): Float {
        val narrow = narrow[line and 15]
        if (undone.isNotEmpty()) return narrow * foot(undone[undone.size - 1])
        val next = words.getOrNull(at)
        if (next != null && next.isLaid && next.line == line && next.ink > 0f) {
            reach = max(reach, foot(next))
            return narrow * reach
        }
        reach = 0f
        val last = words.getOrNull(at - 1) ?: return 0f
        if (last.line < line) return 0f
        val writing = last.writing
        if (writing != null && writing.toLine && !last.isFree) return narrow * (last.xAt(now) + writing.end + max(ahead, link(at - 1)))
        // Not so close that it could be a full stop.
        return narrow * (last.xAt(now) + right(last) + (if (at >= words.size) 0.9f else 0.45f) * tall)
    }

    /** The last word runs out into the line, and the pen with it. */
    private fun goesOn(): Boolean {
        val last = words.lastOrNull() ?: return false
        return last.line == line && !last.isFree && last.writing?.toLine == true
    }

    /** Where the pen would be if it went down to the line along the slant. */
    private fun foot(word: Word): Float {
        val x = word.xAt(now)
        val writing = word.writing ?: return x + word.width * (word.ink / word.length(tall))
        writing.place(word.ink)
        return x + min(writing.penX + LEAN * (writing.penY - writing.level), writing.end) + 0.12f * tall
    }

    private fun forget() {
        val first = lowest - rows - 1
        var n = 0
        while (n < at && n < words.size && words[n].line < first) n++
        if (n == 0) return
        words.subList(0, n).clear()
        at -= n
        areFirstsMissing = true
    }

    // ---- Drawing ----

    /** How far the line [which] is below the last one. */
    fun below(which: Float) = (which - scrolled) * pitch

    /**
     * [level] is where the line of the last words is. On the way out the words of the last line are pulled [flat], and there is only
     * [above] left of the others, both from 0 to 1.
     */
    fun draw(canvas: Canvas, left: Float, level: Float, ink: Int, ground: Int, seen: Float, flat: Float, above: Float, fill: Paint) {
        if (seen <= 0f) return
        this.ink = ink
        this.ground = ground
        this.fill = fill
        val last = lastLine
        val shown = min(if (undone.isEmpty()) at + 1 else at, words.size)
        // Of a word that goes and the one that comes the fainter is drawn first: it must not paint over the other.
        drawFading(canvas, left, level, seen, isFaint = true)
        for (i in 0 until shown) {
            val word = words[i]
            if (!word.isLaid) break
            val isLast = word.line == last
            // The line to the next word comes with it.
            val next = if (i + 1 < at) words[i + 1] else null
            val linkSeen = if (next == null || next.isLinkKept) 1f else next.come(now)
            draw(canvas, word, if (word.isDone) WHOLE else word.ink, left, level, seen * if (isLast) 1f else above, if (isLast) flat else 0f, link(i), linkSeen)
        }
        for (i in undone.indices) {
            val word = undone[i]
            val next = undone.getOrNull(i + 1)
            val link = if (next != null && joins(word, next)) next.x - word.x - word.writing!!.end else 0f
            draw(canvas, word, word.ink, left, level, seen, flat, link)
        }
        drawFading(canvas, left, level, seen, isFaint = false)
        for (i in 0 until shown) {
            val word = words[i]
            if (word.kept > 0f && now - word.since < word.takes) draw(canvas, word, word.kept, left, level, seen, flat, 0f, isWhole = true)
        }
    }
    private var ink = 0
    private var ground = 0
    private var fill = type

    private fun drawFading(canvas: Canvas, left: Float, level: Float, seen: Float, isFaint: Boolean) {
        for (i in fading.indices) {
            val word = fading[i]
            val part = word.gone(now)
            if (part > 0.5f == isFaint) draw(canvas, word, word.ink, left, level, seen * (1f - part), 0f, word.tail)
        }
    }

    private fun draw(
        canvas: Canvas, word: Word, inked: Float, left: Float, level: Float, seen: Float, flat: Float, link: Float, linkSeen: Float = 1f,
        isWhole: Boolean = false,
    ) {
        // The oldest line fades as it goes.
        val most = seen * (rows - (scrolled - word.line)).coerceIn(0f, 1f)
        if (most <= 0f) return
        val comes = if (word.isDone && !isWhole) word.come(now) else 1f
        val color = shade(most * comes)
        val writing = word.writing
        val narrow = narrow[word.line and 15]
        // On the grid of the screen, so that lines meet without a seam.
        var y = level + below(word.line.toFloat())
        if (scrolled == lowest.toFloat()) y = Math.round(y - 0.5f * hair) + 0.5f * hair
        canvas.save()
        canvas.translate(left, y)
        canvas.scale(narrow, 1f - flat)
        val x = word.xAt(now)
        // Where the pen waits for the next word.
        val tail = if (link > 0f || at < words.size || at == 0 || word !== words[at - 1]) link else ahead
        if (tail > 0f && writing != null && writing.free < 0.5f && inked >= writing.length - 0.5f) {
            fill.color = shade(most * min(comes, linkSeen))
            canvas.drawRect(x + writing.end - 0.5f, -0.5f * hair, x + writing.end + tail + 0.5f, 0.5f * hair, fill)
        }
        if (inked > 0f) {
            if (writing != null) {
                canvas.translate(x, -writing.level)
                writing.draw(canvas, min(inked, writing.length), color)
            } else {
                type.color = color
                val shown = if (inked == WHOLE) 1f else inked / word.length(tall)
                if (shown < 1f) canvas.clipRect(x - tall, -4f * tall, x + word.width * shown, 2f * tall)
                canvas.drawText(word.text, x, 0f, type)
            }
        }
        canvas.restore()
    }

    private fun shade(alpha: Float) = if (alpha >= 1f) ink else VoiceLine.blend(ground, ink, alpha)

    companion object {
        private const val NOWHERE = -1
        private const val WHOLE = Float.MAX_VALUE

        /** How close the words of a line can stand, by how they should. */
        private const val NARROWEST = 0.87f
        private const val CLOSER = 0.93f

        /** The part of the page a line should fill. */
        private const val SHORT = 0.66f

        /** Long ago. */
        private const val NEVER = Long.MIN_VALUE / 4

        /** What the pen has for a word after it is known. */
        private const val DUE_MS = 620L

        /** One word gives way to another, and those behind it to them. */
        private const val CHANGE_MS = 180L
        private const val GONE_MS = 80f
        private const val COME_AFTER_MS = 60f
        private const val MOVE_MS = 200f

        // Words are taken away, the line grows, and then the voice is there again.
        private const val TAKE_MS = 100L
        private const val GROW_MS = 140f

        /** So long a new line can stay empty before the voice is on it. */
        private const val VOICE_MS = 1100L

        // To the next line: the page moves, and then the line lies down.
        private const val SCROLL_MS = 200f
        private const val SCROLL_FAST_MS = 140f
        private const val TURN_S = 0.26f
        private const val TURN_FAST_S = 0.2f

        /** The part of the turn after which the line has come to the margin. */
        const val BEGINS = 0.72f

        /** The drop on its way to the first word. */
        private const val DROP_S = 0.13f
        private const val FREE_S = 0.14f

        // By the height of a small letter: a letter is as long as 5.5 of them.
        private const val LETTER = 5.5f
        private const val SLOWEST = 56f
        private const val FASTEST = 260f
        private const val BACK = 300f

        /** More than that goes at once, not back into the pen. */
        private const val FARTHEST_BACK = 90f
        private const val AIR = 0.3f
        private const val LEAN = 0.82f

        /** Less than any word needs, and less than there has to be for the voice to be seen. */
        private const val ROOM = 1.5f
        private const val ROOM_TO_HEAR = 4.2f
        private const val AHEAD = 0.8f
    }
}
