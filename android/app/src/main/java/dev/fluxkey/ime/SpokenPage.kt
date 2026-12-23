package dev.fluxkey.ime

import android.graphics.Canvas
import android.graphics.Paint
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * A page of lines on which a pen writes what is said, as in a letter. The pen goes from word to word in one motion, faster if it
 * has fallen behind. A wrong word at the end is taken back into the pen; one further back fades, and the right one is written in
 * its place while the pen goes on. A word stays in the line in which it was once written: the others make room for a longer one.
 *
 * What has left the page is forgotten. All lengths are in pixels, from the left margin and the line of the first words.
 */
internal class SpokenPage(private val hand: () -> Calligraphy, private val type: Paint) {
    private class Word(val text: String) {
        /** Null if there is a character in it that the hand does not know. Then it is set in type. */
        var writing: Calligraphy.Writing? = null
        var isLaid = false
        var width = 0f
        var line = 0
        var x = 0f
        private var from = 0f
        var movedAt = NEVER

        /** How much of it the pen has written, as a distance. */
        var ink = 0f
        var isDone = false

        /** It is written, or fades, by itself, from then on. */
        var since = NEVER
        private var firstInk = 0f
        var takes = 1f
            private set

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

        fun xAt(now: Long): Float {
            val part = (now - movedAt) / MOVE_MS
            return if (part >= 1f) x else from + (x - from) * VoiceLine.smooth(part)
        }

        fun writeBySelf(from: Float, at: Long, time: Float) {
            takes = time
            firstInk = from
            ink = from
            since = at
        }

        fun inkAt(now: Long, tall: Float): Float {
            if (isDone) return Float.MAX_VALUE
            if (since == NEVER) return ink
            return firstInk + (length(tall) - firstInk) * VoiceLine.smooth((now - since) / takes)
        }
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

    /** The line up to which the page has moved. It does not go back if the pen does. */
    private var lowest = 0

    /** The line it is in, and how far it is on its way to the next one. */
    var line = 0
        private set
    var turn = 0f
        private set
    private var turnTime = TURN_S

    /** The line the page shows last, on its way. */
    var scrolled = 0f
        private set
    private var scrolledFrom = 0f

    /** Where the line ahead of the pen begins. */
    var start = 0f
        private set
    private var reach = 0f

    /** How far the pen has gone on along the line after the last word, where it waits for the next one. */
    private var ahead = 0f

    /** From 0 while it writes to 1 when it has rested a while. */
    var rest = 1f
        private set
    private var now = 0L

    val isEmpty: Boolean get() = words.isEmpty() && undone.isEmpty() && fading.isEmpty()

    /** The pen is on the line, not somewhere behind the last word. */
    val isOnLine: Boolean get() = words.isEmpty() || goesOn()

    /** There is nothing left to write. */
    val isDone: Boolean
        get() {
            if (at < words.size || undone.isNotEmpty() || turn != 0f || fading.isNotEmpty()) return false
            for (i in words.indices) if (!words[i].isDone) return false
            return true
        }

    fun resize(newWidth: Float, newTall: Float, newPitch: Float, newRows: Int, newHair: Float) {
        if (width == newWidth && tall == newTall && rows == newRows) return
        width = newWidth
        tall = newTall
        pitch = newPitch
        rows = newRows
        hair = newHair
        type.textSize = newTall / 0.53f
        val all = said.words(Long.MAX_VALUE / 2)
        if (all.isNotEmpty()) stand(all, 0L)
    }

    fun clear() {
        words.clear()
        undone.clear()
        fading.clear()
        said.clear()
        at = 0
        line = 0
        lowest = 0
        turn = 0f
        scrolled = 0f
        scrolledFrom = 0f
        start = 0f
        reach = 0f
        speed = 0f
        rest = 1f
        ahead = 0f
        isOver = false
        areFirstsMissing = false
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
        if (wanted() > 1.4f * FASTEST * tall) writeRest(millis)
    }

    /** More than one hand can do: every word is written by itself, one soon after the other. */
    private fun writeRest(millis: Long) {
        for (word in undone) fade(word)
        undone.clear()
        val first = at
        for (i in first until words.size) {
            if (!words[i].isLaid) lay(i)
            val from = words[i].ink
            words[i].writeBySelf(from, now + millis * (i - first) / (words.size - first), REWRITE_MS)
        }
        at = words.size
        line = words[at - 1].line
        lowest = max(lowest, line)
        turn = 0f
        reach = 0f
        ahead = 0f
        forget()
    }

    /** What can be read on the page once everything is written, from the top. For tests. */
    fun lines(): List<String> = words.groupBy { it.line }.values.map { line -> line.joinToString(" ") { it.text } }

    // ---- What to write ----

    private fun revise(moves: Boolean) {
        nextAt = said.nextAt(now)
        if (width <= 0f) return
        if (!moves) {
            stand(said.words(Long.MAX_VALUE / 2), now)
            return
        }
        val changes = said.changes(words.map { it.text }, begun(), areFirstsMissing, now)
        for (change in changes) if (change.until == words.size) changeEnd(change) else changeWithin(change)
    }
    private var nextAt = 0L

    /** The first word nothing is written of yet. */
    private fun begun() = if (at < words.size && words[at].ink > 0f) at + 1 else at

    private fun fresh(text: String) = Word(text).also { it.due = now + DUE_MS }

    private fun changeEnd(change: SpokenWords.Change) {
        val written = begun()
        val behind = at - change.from
        if (behind in 1..3 && written == at && undone.isEmpty() && change.words.isNotEmpty() && line > words[at - 1].line) {
            // The pen has gone to the next line already, and stays there.
            while (words.size > at) words.removeAt(words.size - 1)
            changeWithin(SpokenWords.Change(change.from, at, change.words.take(behind)))
            for (text in change.words.drop(behind)) words += fresh(text)
            return
        }
        if (change.from < written) {
            val old = words.subList(change.from, written).toList()
            val keepsPen = undone.isEmpty() && turn == 0f && old.size <= 3 && old.first().line == line && old.all { it.since == NEVER || it.isDone }
            if (keepsPen) {
                undone += old
                for (word in old) if (word.isDone) {
                    word.ink = word.length(tall)
                    word.isDone = false
                }
                kept = 0f
                ahead = 0f
            } else {
                for (word in old) fade(word)
                for (word in undone) fade(word)
                undone.clear()
                reach = 0f
                turn = 0f
                // Not over what is still fading.
                waitsUntil = now + FADE_MS.toLong() * 3 / 4
                line = (if (change.from > 0) words[change.from - 1] else old.first()).line
            }
            at = change.from
        }
        while (words.size > change.from) words.removeAt(words.size - 1)
        for (text in change.words) words += fresh(text)
        if (undone.isNotEmpty() && change.from < words.size) {
            val old = undone[0].writing
            lay(change.from)
            val new = words[change.from]
            if (old != null && new.line == undone[0].line) new.writing?.let {
                kept = min(old.shared(it), undone[undone.size - 1].let { w -> if (undone.size == 1) w.ink else Float.MAX_VALUE })
                new.ink = it.shared(old).let { all -> if (kept < old.shared(it)) min(all, kept) else all }
                new.way = Float.MAX_VALUE
            }
        }
        if (change.from > 0) join(change.from - 1)
    }

    /** Words between others: those next to them stay, and the pen is not disturbed. */
    private fun changeWithin(change: SpokenWords.Change) {
        val from = change.from
        if (from >= begun()) {
            // Nobody has seen it yet.
            repeat(change.until - from) { words.removeAt(from) }
            for ((i, text) in change.words.withIndex()) words.add(from + i, fresh(text))
            for (i in from until words.size) words[i].isLaid = false
            return
        }
        val old = words.subList(from, change.until).toList()
        val isAllWritten = change.until <= at
        if (!isAllWritten) {
            // The pen is in the middle of it. It goes on from here with what is right.
            changeEnd(SpokenWords.Change(from, words.size, change.words + words.subList(change.until, words.size).map { it.text }))
            return
        }
        repeat(old.size) { words.removeAt(from) }
        // One after the other: it is one hand that does it.
        val takes = min(REWRITE_MS, REWRITES_MS / max(1, change.words.size))
        for ((i, text) in change.words.withIndex()) {
            val new = fresh(text)
            write(new)
            new.isLaid = true
            // The first one begins where the old one did.
            val before = old.getOrNull(i)
            new.line = if (i == 0 && before != null) before.line else NOWHERE
            new.x = before?.x ?: Float.NaN
            val same = before?.writing
            new.writeBySelf(if (same == null) 0f else new.writing?.shared(same) ?: 0f, now + 60 + (i * takes).toLong(), takes)
            words.add(from + i, new)
        }
        for (word in old) fade(word)
        at += change.words.size - old.size
        flow(max(0, from - 1))
    }

    /**
     * Puts the words from [from] on where they belong. Each stays in its line as long as there is room for it: they stand a
     * little closer if there has to be. Only one for which even that is not enough goes to the next line.
     */
    private fun flow(from: Int) {
        var first = from
        while (first > 0 && words[first - 1].line == words[first].line) first--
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
            if (word.x.isNaN()) word.x = x else if (was == NOWHERE || was == to) word.moveTo(x, now, was != NOWHERE) else {
                if (i < at || word.ink > 0f) {
                    fading += trace(word, was)
                    if (i < at) word.writeBySelf(0f, now + 60, REWRITE_MS) else word.ink = 0f
                    word.isDone = false
                }
                word.x = x
                word.movedAt = NEVER
                word.way = Float.MAX_VALUE
            }
            if (i > first) join(i - 1)
            i++
        }
        var last = -1
        for (k in first until i) {
            val word = words[k]
            if (k == i - 1 || words[k + 1].line != word.line) {
                narrowGoal[word.line and 15] = min(1f, (width + 0.25f * tall) / (word.x + right(word)))
                last = word.line
            }
        }
        // Words that go back into the pen, and the pen itself, go along.
        val place = if (at < i) words[at] else if (i > 0 && i == words.size) words[i - 1] else null
        if (undone.isNotEmpty() || turn > 0f || place == null) return
        // It may have gone on to the next line, where there is nothing yet.
        if (at >= i && last >= 0) line = line.coerceIn(place.line, place.line + 1) else if (place.line < line) line = place.line
        lowest = max(lowest, line)
    }

    /** What is left of [word] in the line where it [was]. */
    private fun trace(word: Word, was: Int) = Word(word.text).also {
        it.writing = word.writing
        it.width = word.width
        it.line = was
        it.x = word.xAt(now)
        it.ink = word.inkAt(now, tall)
        it.since = now
    }

    private fun fade(word: Word) {
        word.ink = word.inkAt(now, tall)
        word.isDone = false
        word.x = word.xAt(now)
        word.movedAt = NEVER
        word.since = now
        fading += word
    }

    /** Everything as it is in the end, without a pen: only as many words as there is room for. */
    private fun stand(all: List<String>, now: Long) {
        clear0()
        val seen = (rows * width / (1.6f * tall) / 3f).toInt() + 4
        areFirstsMissing = all.size > seen
        for (text in all.takeLast(seen)) words += Word(text)
        for (i in words.indices) {
            lay(i)
            words[i].isDone = true
        }
        at = words.size
        if (words.isNotEmpty()) line = words.last().line
        lowest = line
        for (i in words.indices) if (i < words.size - 1) join(i)
        scrolled = line.toFloat()
        this.now = now
        if (goesOn()) ahead = AHEAD * tall
        start = goal()
        forget()
    }

    private fun clear0() {
        words.clear()
        undone.clear()
        fading.clear()
        at = 0
        line = 0
        lowest = 0
        turn = 0f
        ahead = 0f
        narrow.fill(1f)
        narrowGoal.fill(1f)
    }

    // ---- Where it is ----

    private fun write(word: Word) {
        if (word.writing != null || word.width > 0f) return
        val hand = hand()
        if (hand.knows(word.text) && word.text.length <= Calligraphy.LONGEST) {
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
        return if (writing.fromLine) -0.3f * tall else -min(writing.margin, 0.8f * tall)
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

    /** Finds the place of the word [i], whose neighbour before has one. */
    private fun lay(i: Int) {
        val word = words[i]
        write(word)
        word.isLaid = true
        if (i == 0) {
            word.line = line
            word.x = hang(word)
            return
        }
        val before = words[i - 1]
        word.x = before.x + next(before, word)
        word.line = before.line
        // The pen may have gone to the next line already.
        if (word.x + right(word) > width || before.line < line && i == at && turn == 0f && undone.isEmpty()) {
            word.line = before.line + 1
            word.x = hang(word)
            narrow[word.line and 15] = 1f
            narrowGoal[word.line and 15] = 1f
        }
        join(i - 1)
    }

    /** How the word [i] ends, now that it is known what comes after it. */
    private fun join(i: Int) {
        val word = words[i]
        val writing = word.writing ?: return
        val next = words.getOrNull(i + 1)
        if (next == null && isOver) return
        word.isFree = next != null && next.isLaid && (next.line != word.line || !joins(word, next))
        // Still nothing to see of it.
        if (!word.isDone && word.ink < 0.5f * writing.length) writing.free = if (word.isFree) 1f else 0f
    }

    // ---- The pen ----

    fun step(millis: Int, at: Long, isHeard: Boolean) {
        now = at
        if (nextAt != 0L && now >= nextAt) revise(true)
        val seconds = millis * 0.001f
        for (i in words.indices) {
            val word = words[i]
            word.writing?.let {
                val goal = if (word.isFree) 1f else 0f
                if (it.free != goal) it.free += (goal - it.free).coerceIn(-seconds / FREE_S, seconds / FREE_S)
            }
            if (!word.isDone && word.since != NEVER && now - word.since >= word.takes) word.isDone = true
        }
        while (fading.isNotEmpty() && now - fading[0].since >= FADE_MS) fading.removeAt(0)
        for (i in narrow.indices) if (narrow[i] != narrowGoal[i]) {
            narrow[i] += (narrowGoal[i] - narrow[i]) * (1f - exp(-seconds / 0.05f))
            if (abs(narrow[i] - narrowGoal[i]) < 0.0005f) narrow[i] = narrowGoal[i]
        }
        // One word for each frame: that takes a moment.
        for (i in this.at until min(this.at + 3, words.size)) if (!words[i].isLaid) {
            lay(i)
            break
        }
        go(seconds)
        follow(seconds, isHeard)
    }

    private fun go(seconds: Float) {
        var time = seconds
        val slow = SLOWEST * tall
        val wanted = wanted().coerceIn(slow, FASTEST * tall)
        speed += (wanted - speed) * (1f - exp(-seconds / 0.06f))
        while (time > 0f) {
            if (undone.isNotEmpty()) {
                val word = undone[undone.size - 1]
                val until = if (undone.size == 1) kept else 0f
                // The line between two words goes with the second one.
                val step = min(word.ink - until, BACK * tall * time)
                word.ink -= step
                time -= step / (BACK * tall)
                if (word.ink > until + 0.01f) return
                undone.removeAt(undone.size - 1)
                reach = 0f
                continue
            }
            if (turn > 0f) {
                turn = min(1f, turn + time / turnTime)
                // The page makes room before the line lies down there.
                scrolled = scrolledFrom + (lowest - scrolledFrom) * VoiceLine.smooth(turn / 0.6f)
                if (turn < 1f) return
                scrolled = lowest.toFloat()
                turn = 0f
                reach = 0f
                start = 0f
                time = 0f
                continue
            }
            if (scrolled != lowest.toFloat()) {
                scrolled += (lowest - scrolled) * (1f - exp(-seconds / 0.05f))
                if (abs(scrolled - lowest) < 0.004f) scrolled = lowest.toFloat()
            }
            if (at >= words.size || now < waitsUntil) {
                speed *= exp(-seconds / 0.05f)
                return
            }
            val word = words[at]
            if (!word.isLaid) lay(at)
            if (word.line > line) {
                turnTo(word.line)
                continue
            }
            if (word.line < line) line = word.line
            val before = if (at > 0) words[at - 1] else null
            if (ahead > 0f) {
                word.way = max(word.way, ahead)
                ahead = 0f
            }
            if (before != null && before.line == word.line && word.way < Float.MAX_VALUE) {
                // From the word before, along the line or through the air.
                val joins = joins(before, word)
                val far = word.x - before.x - (before.writing?.end ?: before.width)
                val step = min(far * (if (joins) 1f else AIR) - word.way, speed * time)
                if (step > 0f) {
                    word.way += step
                    time -= step / speed
                    if (time <= 0f) return
                }
                word.way = Float.MAX_VALUE
            }
            val length = word.length(tall)
            val step = min(length - word.ink, speed * time)
            word.ink += step
            time -= step / speed
            if (word.ink < length - 0.01f) return
            word.isDone = true
            at++
            forget()
        }
    }

    private fun turnTo(next: Int) {
        scrolledFrom = scrolled
        line = next
        lowest = max(lowest, next)
        turn = 1e-4f
        turnTime = if (wanted() > 1.6f * SLOWEST * tall) TURN_FAST_S else TURN_S
    }

    /** How fast it has to be for each word to be there in time. */
    private fun wanted(): Float {
        var most = 0f
        var far = 0f
        for (i in at until words.size) {
            val word = words[i]
            far += (if (word.isLaid) word.length(tall) else word.text.length * LETTER * tall) - word.ink + 0.6f * tall
            if (word.isLaid && word.line > line) far += 12f * tall
            most = max(most, far / max(0.09f, (word.due - now) * 0.001f))
        }
        // It comes to a stop as softly as it goes.
        return if (far < 5f * tall) most * (0.5f + 0.1f * far / tall) else most
    }

    /** The line ahead begins under the pen, or where the last word has ended. */
    private fun follow(seconds: Float, isHeard: Boolean) {
        val isResting = undone.isEmpty() && at >= words.size && turn == 0f
        rest += ((if (isResting) 1f else 0f) - rest) * (1f - exp(-seconds / if (isResting) 0.12f else 0.03f))
        if (turn > 0f) return
        if (isResting && !isOver) ahead += ((if (goesOn()) AHEAD * tall else 0f) - ahead) * (1f - exp(-seconds / 0.16f))
        val goal = min(goal(), width)
        start += (goal - start) * (1f - exp(-seconds / if (goal > start) 0.014f else 0.03f))
        if (abs(goal - start) < 0.1f) start = goal
        // With no room for a word there is none for the voice either.
        if (isResting && isHeard && words.isNotEmpty() && width - start < ROOM * tall) {
            words[words.size - 1].isFree = true
            turnTo(line + 1)
        }
    }

    private fun goal(): Float {
        val narrow = narrow[line and 15]
        if (undone.isNotEmpty()) return narrow * foot(undone[undone.size - 1])
        if (at < words.size && words[at].line == line && words[at].ink > 0f) {
            reach = max(reach, foot(words[at]))
            return narrow * reach
        }
        reach = 0f
        val last = words.getOrNull(at - 1) ?: return 0f
        if (last.line < line) return 0f
        val writing = last.writing
        if (writing != null && writing.toLine && !last.isFree) return narrow * (last.xAt(now) + writing.end + ahead)
        // Not so close that it could be a full stop.
        return narrow * (last.xAt(now) + right(last) + (if (at >= words.size) 0.9f else 0.45f) * tall)
    }

    /** The last word runs out into the line, and the pen with it. */
    private fun goesOn(): Boolean {
        val last = words.lastOrNull() ?: return false
        return last.line == line && !last.isFree && last.writing?.toLine == true
    }

    /** Everything is said: the last word ends by itself. */
    fun end() {
        isOver = true
        ahead = 0f
        words.lastOrNull()?.isFree = true
    }
    private var isOver = false

    /** Where the pen would be if it went down to the line along the slant. */
    private fun foot(word: Word): Float {
        val writing = word.writing ?: return word.x + word.width * (word.ink / word.length(tall))
        writing.place(word.ink)
        return word.x + min(writing.penX + LEAN * (writing.penY - writing.level), writing.end) + 0.12f * tall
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

    /** [level] is where the line of the last words is. [flat] pulls the letters straight, from 0 to 1. */
    fun draw(canvas: Canvas, left: Float, level: Float, ink: Int, ground: Int, seen: Float, flat: Float, fill: Paint) {
        if (seen <= 0f) return
        for (i in fading.indices) {
            val word = fading[i]
            draw(canvas, word, word.ink, left, level, ink, ground, seen * (1f - (now - word.since) / FADE_MS), flat, null, fill)
        }
        for (i in undone.indices) draw(canvas, undone[i], undone[i].ink, left, level, ink, ground, seen, flat, undone.getOrNull(i + 1), fill)
        for (i in 0 until min(at + 1, words.size)) {
            val word = words[i]
            if (!word.isLaid) return
            if (undone.isNotEmpty() && i >= at) return
            val next = if (i + 1 < words.size && i + 1 <= at && undone.isEmpty()) words[i + 1] else if (i + 1 == at) undone.firstOrNull() else null
            draw(canvas, word, word.inkAt(now, tall), left, level, ink, ground, seen, flat, next, fill)
        }
    }

    private fun draw(
        canvas: Canvas, word: Word, inked: Float, left: Float, level: Float, ink: Int, ground: Int, seen: Float, flat: Float, next: Word?, fill: Paint,
    ) {
        // The oldest line fades as it goes.
        val alpha = seen * (rows - (scrolled - word.line)).coerceIn(0f, 1f)
        if (alpha <= 0f) return
        val color = if (alpha == 1f) ink else VoiceLine.blend(ground, ink, alpha)
        val writing = word.writing
        val narrow = narrow[word.line and 15]
        // On the grid of the screen, so that lines meet without a seam.
        var y = level + below(word.line.toFloat()) * (1f - flat)
        if (scrolled == word.line.toFloat() || turn == 0f && scrolled == lowest.toFloat()) y = Math.round(y - 0.5f * hair) + 0.5f * hair
        canvas.save()
        canvas.translate(left, y)
        canvas.scale(narrow, 1f - flat)
        val x = word.xAt(now)
        if (next != null && writing != null && next.line == word.line && joins(word, next)) {
            val from = x + writing.end
            val to = if (next.way == Float.MAX_VALUE || next.ink > 0f || next.isDone) next.xAt(now) else from + next.way
            if (writing.free < 0.5f && to > from && inked >= writing.length - 0.5f) {
                fill.color = color
                canvas.drawRect(from - 0.5f, -0.5f * hair, to + 0.5f, 0.5f * hair, fill)
            }
        }
        if (inked > 0f) {
            if (writing != null) {
                canvas.translate(x, -writing.level)
                writing.draw(canvas, min(inked, writing.length), color)
            } else {
                type.color = color
                val shown = if (inked == Float.MAX_VALUE) 1f else inked / word.length(tall)
                if (shown < 1f) canvas.clipRect(x - tall, -4f * tall, x + word.width * shown, 2f * tall)
                canvas.drawText(word.text, x, 0f, type)
            }
        }
        if (ahead > 0f && at >= words.size && word === words[words.size - 1] && writing != null && word.isDone) {
            fill.color = color
            canvas.drawRect(writing.end - 0.5f, writing.level - 0.5f * hair, writing.end + ahead, writing.level + 0.5f * hair, fill)
        }
        canvas.restore()
    }

    companion object {
        private const val NOWHERE = -1

        /** How close the words of a line can stand, by how they should. */
        private const val NARROWEST = 0.87f

        /** Long ago. */
        private const val NEVER = Long.MIN_VALUE / 4

        /** What the pen has for a word after it is known. */
        private const val DUE_MS = 620L
        private const val MOVE_MS = 200f
        private const val FADE_MS = 120f
        private const val REWRITE_MS = 280f
        private const val REWRITES_MS = 420f
        private const val FREE_S = 0.14f
        private const val TURN_S = 0.34f
        private const val TURN_FAST_S = 0.26f

        // By the height of a small letter: a letter is as long as 5.5 of them.
        private const val LETTER = 5.5f
        private const val SLOWEST = 56f
        private const val FASTEST = 260f
        private const val BACK = 300f
        private const val AIR = 0.3f
        private const val LEAN = 0.82f

        /** What the shortest words need. */
        private const val ROOM = 3.4f
        private const val AHEAD = 0.8f
    }
}
