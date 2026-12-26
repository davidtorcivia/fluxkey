package dev.fluxkey.ime

import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.animation.AnimationUtils
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/**
 * Takes the place of the keys while the user dictates. The line of the space bar rises and stretches across the page, the voice
 * runs along it, and at its end a pen writes down what is said. The keys beside the space bar become Cancel and Done. In the end
 * the writing is pulled straight, and the line lies on the space bar again as the keys come back.
 *
 * With real keys ([KeyboardCanvasView.isPageOnly]) there is only the page. The keys are the buttons, and the line comes from the
 * edge of the screen above them, and goes there.
 */
internal class VoicePanel(private val kb: KeyboardCanvasView) {
    var isOpen = false
        private set

    /** The microphone is off. The final text takes a moment. */
    var isFinishing = false
        set(value) {
            if (field == value) return
            field = value
            finishingFor = 0f
            level = 0f
            if (value) onPage { page.settle(clock, moves) }
            finished.go(if (value) 1f else 0f, 120)
            kb.invalidate()
        }
    private var finishingFor = 0f

    /** How loud it is, from 0 to 1. */
    var level = 0f
        set(value) {
            if (field == value) return
            field = value
            kb.invalidate()
        }

    /** Everything said so far. */
    var text = ""
        set(value) {
            if (field == value) return
            field = value
            onPage { page.hear(value, clock, isFinishing || !isOpen, moves && kb.width > 0) }
            kb.invalidate()
        }

    val cancelRect = RectF()
    val doneRect = RectF()

    /** The middle of the page. It is Done as well, but the space around it is not: a palm lands there. */
    private val middleRect = RectF()

    private var pressed: RectF? = null
    private var pointerId = -1
    private var downX = 0f
    private var downY = 0f
    private var downTimeMs = 0L

    /** The system may still take the finger, so the button is not felt or lit before it is used. */
    private var isSilent = false

    /** What was tapped last. Null if nothing was, and it closes by itself. */
    private var tapped: RectF? = null
    private var closedAt = -LATE_MS

    /** The same for all but Done, which is seen for longer and has Enter under it. Long ago once somebody types. */
    private var endedAt = -LATE_MS

    /** The late tap was on Cancel, where keys are that do something if they are held. */
    var isLateForCancel = false
        private set

    /** Closed with the words in the text field, not thrown away. */
    private var isKept = true

    private val type = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    val page = SpokenPage({ hand(kb) }, type)
    private val line = VoiceLine()

    /** Something is wrong with the page. Until the dictation ends its words are set in type. */
    private var isPlain = false
    private val pose = VoiceLine.Pose()
    private var moves = true

    /** The time as far as it was seen: a frame that takes long does not make the pen jump. */
    private var clock = 0L
    private var drawnAt = 0L

    // All motion of the screen itself, each from 0 for the keys to 1. A change of mind takes them on from where they are.
    private val ink = Glide()
    private val rise = Glide()
    private val stretch = Glide()
    private val grown = Glide()
    private val covered = Glide()

    /** How far each row is gone, the lowest first. */
    private val gone = Array(8) { Glide() }

    /** How much there is of the page itself, where no keys make way for it. */
    private val sheet = Glide()
    private val glides = arrayOf(ink, rise, stretch, grown, covered, sheet, *gone)
    private val finished = Glide()

    /** The writing is pulled straight, or is gone. */
    private val flat = Glide()
    private val lost = Glide()

    /** What is left of the lines above the last one on the way out. */
    private val above = Glide()

    /** There are words, and the voice beside them is only a ripple. */
    private val whisper = Glide()

    /** Thrown away or on its way round the bend, the line goes with the ink, and comes back as the straight one that falls. */
    private var isCut = false
    private var wasCut = false

    /** How much there is of the drop of ink with which it all begins. */
    private var drop = 0f

    /** Everything is written, and what is left of the line has gone into the pen. */
    private val drawnIn = Glide()

    /** The final text is written to its end and stays until then, or for as long as the pen needs. 0 if it is on its way out. */
    private var staysUntil = 0L

    /** Then the keys come back whatever the pen does. */
    private var staysAtMostUntil = 0L

    // The page, in pixels.
    private var left = 0f
    private var width = 0f
    private var middle = 0f
    private var tall = 0f
    private var pitch = 0f
    private var rows = 1
    private var hair = 1f

    /** Somebody waits to hear that the page is gone. */
    private var isAwaited = false

    private var softInk = 0
    private val plate = RectF()
    private val bar = RectF()

    /** The keys are on their way back, and can be typed on already. */
    val isLeaving: Boolean
        get() {
            if (isOpen) return false
            if (staysUntil != 0L) return true
            for (g in glides) if (g.at != 0f) return true
            return false
        }

    /** Has the hand ready before it is needed. If that [isSoon], it also gets some practice: code that never ran is slow. */
    fun prepare(isSoon: Boolean = false) {
        if (isBroken || (if (isSoon) isPractised else loaded != null)) return
        if (isSoon) isPractised = true
        Thread({
            if (!isSoon) Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            val hand = hand(kb)
            if (isSoon && hand != null) runCatching { for (word in PRACTICE.split(' ')) hand.write(word, 40f, 2f) }
        }, "calligraphy").apply { isDaemon = true }.start()
    }

    fun open() {
        if (!isLeaving) drawnAt = AnimationUtils.currentAnimationTimeMillis()
        prepare(isSoon = true)
        moves = ValueAnimator.areAnimatorsEnabled()
        isOpen = true
        isPlain = false
        text = ""
        page.clear()
        line.clear()
        isFinishing = false
        level = 0f
        staysUntil = 0L
        pressed = null
        tapped = null
        isCut = false
        wasCut = false
        flat.set(0f)
        lost.set(0f)
        above.set(1f)
        whisper.set(0f)
        drawnIn.set(0f)
        ink.go(1f, 50)
        // Nobody sees the line cross a letter: it waits for the lowest rows to go, and they go first.
        rise.go(1f, 260, 60, SETTLE)
        stretch.go(1f, 270, 80, SETTLE)
        for (i in gone.indices) gone[i].go(1f, 80 + 20 * i, 25 * (i - 1).coerceAtLeast(0))
        covered.go(1f, 40)
        grown.go(1f, 240, 30, SETTLE)
        if (kb.isPageOnly) {
            sheet.go(1f, 90)
            isAwaited = true
        }
        // Turned to its side in the middle of a sentence, the phone has no keys to begin with.
        if (kb.width == 0) settle()
        kb.invalidate()
    }

    /** [isKept]: the words are in the text field now, and to be read for a moment. If not, they are gone at once. */
    fun close(isKept: Boolean = true) {
        if (!isOpen) return
        isOpen = false
        this.isKept = isKept
        pressed = null
        level = 0f
        closedAt = SystemClock.uptimeMillis()
        endedAt = closedAt
        val isShown = isKept && moves && kb.width > 0
        // It is in the text field now, also if it was heard only once.
        if (isShown) onPage { page.hear(text, clock, final = true, moves = true) }
        if (isShown && !page.isEmpty) {
            onPage {
                page.hurry(CATCH_UP_MS)
                page.end()
            }
            drawnIn.go(1f, 200, 0, DROP)
            staysAtMostUntil = clock + MOST_MS
            staysUntil = clock + if (page.isDone) READ_MS / 2 else READ_MS
        } else {
            leave(isKept)
        }
        if (kb.width == 0) settle()
        kb.invalidate()
    }

    /** The user is somewhere else already: there is nothing to read any more, and no tap is meant for this. */
    fun leaveNow() {
        endedAt = -LATE_MS
        if (staysUntil != 0L) leave(isKept = true)
    }

    private fun leave(isKept: Boolean) {
        staysUntil = 0L
        isCut = page.turn > 0f || !isKept && !page.isEmpty
        wasCut = isCut
        // What is thrown away does not wait.
        val hold = if (page.isEmpty) 0 else if (isKept) 160 else 50
        if (isKept) flat.go(1f, 160, 0, SINK) else lost.go(1f, 70)
        above.go(0f, 90)
        drawnIn.go(0f, 150, 0, DROP)
        rise.go(0f, 180, hold, DROP)
        stretch.go(0f, 180, hold, DROP)
        ink.go(0f, 90, hold + 110)
        // The row of the space bar is there before the line comes down on it.
        // Five rows at most: what is above them must not keep the panel from being gone.
        for (i in gone.indices) gone[i].go(0f, 120, max(0, hold - 60) + if (i == 0) 0 else 85 + 35 * min(i, 4))
        grown.go(0f, 150, max(0, hold - 110), DROP)
        covered.go(0f, 80, max(0, hold - 60) + 60)
        // The line is seen until it has arrived.
        sheet.go(0f, 110, hold + 110)
        if (kb.isPageOnly) for (g in gone) g.set(0f)
        if (!moves) settle()
        kb.invalidate()
    }

    /** There are keys now, or there are none any more. */
    fun onFormChanged() {
        if (!isOpen) settle()
        sheet.set(if (isOpen && kb.isPageOnly) 1f else 0f)
        isAwaited = isOpen && kb.isPageOnly
        for (g in gone) g.set(if (isOpen) 1f else 0f)
    }

    private fun settle() {
        if (staysUntil != 0L) {
            // Its way out has yet to begin.
            leave(isKept = true)
            if (!moves) return
        }
        for (g in glides) g.settle()
        finished.settle()
        flat.settle()
        lost.settle()
        above.settle()
        whisper.settle()
        drawnIn.settle()
    }

    /** Whatever goes wrong with the page, the dictation goes on. */
    private inline fun onPage(act: () -> Unit) {
        if (isPlain) return
        try {
            act()
        } catch (e: Throwable) {
            Log.e("VoicePanel", "The page has failed", e)
            isPlain = true
            page.clear()
        }
    }

    // ---- Where everything is ----

    fun place() {
        val density = kb.density
        val layout = kb.keyLayout
        val keys = layout.keys
        if (kb.isPageOnly) {
            placeWithoutKeys()
            return
        }
        if (keys.isEmpty()) return
        val row = keys[keys.lastIndex].rect
        cancelRect.set(row)
        doneRect.set(row)
        cancelRect.left = layout.dockLeft + PAD * density
        doneRect.right = layout.dockRight - PAD * density
        // As wide as the keys on that side of the space bar, or about as wide where it is another row.
        var before = 0f
        var after = 0f
        for (i in keys.indices) if (keys[i].action == KeyAction.SPACE) {
            if (before == 0f) before = keys[i].rect.left - layout.dockLeft
            after = layout.dockRight - keys[i].rect.right
        }
        cancelRect.right = layout.dockLeft + width(before) - PAD * density
        doneRect.left = layout.dockRight - width(after) + PAD * density

        val r = min(42f * density, (row.top - 16f * density) * 0.32f)
        val cx = (layout.dockLeft + layout.dockRight) * 0.5f
        val cy = (4f * density + row.top) * 0.5f
        middleRect.set(cx - r, cy - r, cx + r, cy + r)
        placePage(row.top, TOP_DP * density, BOTTOM_DP * density)
    }

    private fun placeWithoutKeys() {
        val layout = kb.keyLayout
        val floor = kb.height - kb.bottomChinPx()
        // Not to be seen, but a screen reader needs something to point at.
        cancelRect.set(layout.dockLeft, 0f, layout.dockLeft + 0.25f * layout.dockWidth, floor)
        doneRect.set(cancelRect.right, 0f, layout.dockRight, floor)
        val r = min(42f * kb.density, 0.4f * floor)
        val cx = (layout.dockLeft + layout.dockRight) * 0.5f
        middleRect.set(cx - r, 0.5f * floor - r, cx + r, 0.5f * floor + r)
        placePage(floor, 8f * kb.density, 10f * kb.density)
    }

    private fun width(beside: Float): Float {
        val dock = kb.keyLayout.dockWidth
        val keys = beside - PAD * kb.density
        return if (keys > 0.17f * dock && keys < 0.3f * dock) keys else 0.255f * dock
    }

    /** As many lines as can be read well, as large as they fit, in a column that is not too wide for them. */
    private fun placePage(floor: Float, above: Float, below: Float) {
        val density = kb.density
        val layout = kb.keyLayout
        val margin = MARGIN_DP * density
        val high = floor - above - below
        rows = MOST_ROWS
        while (rows > 1 && high / heights(rows) < SMALLEST_DP * density) rows--
        tall = max(1f, min(min(high / heights(rows), LARGEST_DP * density), (layout.dockWidth - 2 * margin) / 17f))
        // A little more air between the lines if there is some to spare.
        pitch = min((high - (UP + DOWN) * tall) / max(1, rows - 1), 3.9f * tall)
        width = max(1f, min(layout.dockWidth - 2 * margin, WIDEST * tall))
        left = layout.dockLeft + (layout.dockWidth - width) * 0.5f
        hair = max(1f, Math.round(1.14f * density).toFloat())
        // The middle of the writing is a little higher than half of the way: what hangs weighs less than what stands.
        middle = above + high * 0.5f + (UP - DOWN) * 0.5f * tall
        type.typeface = kb.paints.text.typeface
        onPage { page.resize(width, tall, pitch, rows, hair) }
    }

    private fun heights(rows: Int) = UP + DOWN + PITCH * (rows - 1)

    /** Where the last line is: the lines there are stand in the middle of the page together. */
    private fun level() = middle + min(page.scrolled, rows - 1f) * 0.5f * pitch

    // ---- Drawing ----

    fun draw(canvas: Canvas) {
        if (kb.keyLayout.keys.isEmpty() && !kb.isPageOnly) return
        val now = AnimationUtils.currentAnimationTimeMillis()
        val millis = (now - drawnAt).coerceIn(0L, 50L).toInt()
        // Nobody wants to see the rest of a way back that something else has covered.
        val isLate = !isOpen && now - drawnAt > HIDDEN_MS
        drawnAt = now
        clock += millis
        place()
        if (moves && !isLate) advance(millis) else settle()
        if (!moves) drop = if (page.isBlank) 1f else 0f
        if (!isOpen && !isLeaving) {
            if (kb.isPageOnly) tellGone() else kb.renderer.draw(canvas)
            return
        }

        if (kb.isPageOnly) {
            kb.paints.fill.color = seenOf(kb.paints.theme.bgColor, sheet.at)
            canvas.drawRect(0f, 0f, kb.width.toFloat(), kb.height.toFloat(), kb.paints.fill)
        } else if (gone.any { it.at < 1f }) drawKeysLeaving(canvas) else {
            canvas.drawRect(0f, 0f, kb.width.toFloat(), kb.height.toFloat(), kb.paints.background)
            kb.drawGutterButtons(canvas)
        }
        if (!kb.isPageOnly) drawButtons(canvas)
        val theme = kb.paints.theme
        val saves = canvas.save()
        if (!kb.isPageOnly) canvas.clipRect(0f, 0f, kb.width.toFloat(), cancelRect.top - PAD * kb.density + (kb.height - cancelRect.top) * max(1f - rise.at, flat.at))
        onPage {
            page.draw(canvas, left, level(), theme.keyTextColor, theme.bgColor, seenOfPage(), flat.at, above.at, kb.paints.fill)
            drawLines(canvas)
        }
        canvas.restoreToCount(saves)
        if (isPlain) drawPlain(canvas)
        if (moves && (isOpen || isLeaving)) kb.postInvalidateOnAnimation()
    }

    private fun tellGone() {
        if (!isAwaited) return
        isAwaited = false
        kb.mainHandler.post { if (!isOpen && kb.isPageOnly) kb.onPageGone() }
    }

    private fun seenOf(color: Int, part: Float) = color and 0x00FFFFFF or ((part * 255f).toInt() shl 24)

    /** Pulled straight, the letters become the line, which is there already. */
    private fun seenOfPage() = (1f - lost.at) * (1f - VoiceLine.smooth((flat.at - 0.7f) / 0.3f))

    /** The last lines of the text, without the page, and one below them that gets thicker with the voice. */
    private fun drawPlain(canvas: Canvas) {
        val theme = kb.paints.theme
        type.textSize = 1.8f * tall
        type.color = VoiceLine.blend(theme.bgColor, theme.keyTextColor, seenOfPage() * stretch.at)
        val lines = ArrayList<StringBuilder>()
        var x = 0f
        val words = SpokenWords.split(text)
        // Not from the beginning if there is much, but from the same word for a while, or the lines would break anew every time.
        for (word in words.drop(max(0, words.size / 100 - 1) * 100)) {
            val wide = type.measureText("$word ")
            if (lines.isEmpty() || x + wide > width) {
                lines += StringBuilder()
                x = 0f
            }
            lines.last().append(word).append(' ')
            x += wide
        }
        val shown = lines.takeLast(rows)
        val first = middle - 0.5f * pitch * max(0, shown.size - 1)
        for (i in shown.indices) canvas.drawText(shown[i].toString(), left, first + i * pitch, type)
        val y = first + pitch * max(0, shown.size - 1) + 1.1f * tall
        canvas.drawRect(left, y, left + width, y + hair + LOUD_DP * kb.density * level, type)
    }

    private fun drawLines(canvas: Canvas) {
        val layout = kb.keyLayout
        val density = kb.density
        val theme = kb.paints.theme
        val resting = if (kb.isPageOnly) theme.bgColor else VoiceLine.blend(theme.specialKeyBgColor, theme.hintTextColor, KeyboardRenderer.SPACE_BAR_ALPHA / 255f)
        // Nothing is certain yet of what is heard, and beside words it is not to be read.
        softInk = VoiceLine.blend(theme.bgColor, theme.keyTextColor, SOFT + (SOFTER - SOFT) * whisper.at + (1f - SOFTER) * flat.at)
        pose.color = VoiceLine.blend(resting, softInk, ink.at)
        pose.density = density
        pose.tall = tall
        pose.whisper = whisper.at
        pose.play = if (moves) stretch.at * (1f - max(flat.at, lost.at)) * page.voice else 0f
        if (kb.isPageOnly) {
            val center = (layout.dockLeft + layout.dockRight) * 0.5f
            val edge = kb.height - kb.bottomChinPx() - EDGE_DP * density
            bar.set(center, edge, center, edge)
            drawLine(canvas)
            return
        }
        // Two halves of a split keyboard have a line each, which meet in the middle and are one from there on.
        var isDrawn = false
        if (!kb.incognito) for (i in layout.keys.indices) {
            val key = layout.keys[i]
            if (key.action != KeyAction.SPACE || isDrawn && stretch.at == 1f) continue
            kb.renderer.placeSpaceBar(key.rect, bar)
            drawLine(canvas)
            isDrawn = true
        }
        if (!isDrawn) {
            val center = (layout.dockLeft + layout.dockRight) * 0.5f
            bar.set(center - 36f * density, cancelRect.top, center + 36f * density, cancelRect.bottom)
            drawLine(canvas, isHome = false)
        }
    }

    /** From the [bar], or from one of them, to where it is now. Where there is none, not [isHome], it comes from nowhere and goes there. */
    private fun drawLine(canvas: Canvas, isHome: Boolean = true) {
        val density = kb.density
        val round = 0.5f * VoiceLine.BARE_DP * density
        // The rest of the line comes back from under the words.
        val isTurning = page.turn > 0f
        val start = (if (isTurning) page.left else page.start) * (1f - max(flat.at, lost.at))
        pose.left = bar.left + round + (left + start - bar.left - round) * stretch.at
        // Too little of it to write on is only a dash.
        val room = width - start
        val rest = VoiceLine.smooth((room / tall - 3.5f) / 2.5f) * (1f - drawnIn.at) * page.grown
        pose.reached = room * rest
        pose.right = bar.right - round + (left + start + (if (isTurning) room else pose.reached) - bar.right + round) * stretch.at
        pose.thick = VoiceLine.BARE_DP * density + (hair - VoiceLine.BARE_DP * density) * stretch.at
        // Without motion this is what shows the voice.
        if (!moves) pose.thick += LOUD_DP * density * level
        val from = level() + page.below(if (isTurning) page.line - 1f else if (isOpen) page.line.toFloat() else page.lastLine.toFloat())
        var y = bar.centerY() + (from - bar.centerY()) * rise.at
        if (rise.at == 1f && !isTurning) y = Math.round(y - 0.5f * hair) + 0.5f * hair
        pose.level = y
        pose.turn = page.turn
        pose.first = left + page.start
        pose.below = pitch
        pose.bulge = min(0.5f * pitch, (kb.keyLayout.dockRight - left - width) * 0.6f)
        // The little that is left of it behind a full stop would be one more.
        val color = pose.color
        val seen = max(VoiceLine.smooth(pose.reached / (2.4f * tall) - 0.5f), max(VoiceLine.smooth(page.turn * 3f - 0.2f), 1f - stretch.at))
        // On the way out the letters become the line, so it is not to be seen before them.
        val isInLetters = !isOpen && staysUntil == 0L && flat.at < 1f && lost.at == 0f && !page.isEmpty && isKept
        val left = when {
            isCut -> 1f - max(lost.at, min(1f, 1.6f * flat.at))
            wasCut -> VoiceLine.smooth((1f - rise.at) * 3f)
            isInLetters -> VoiceLine.smooth(1.5f * flat.at - 0.2f)
            else -> 1f
        }
        val part = min(seen, left)
        // In the colour of the paper it would cut the letters it is drawn over.
        pose.color = if (kb.isPageOnly) seenOf(color, part) else if (isHome) VoiceLine.blend(kb.paints.theme.bgColor, color, part) else {
            // It comes from where the keys are, and must let them through.
            val shown = min(part, VoiceLine.smooth((rise.at - 0.35f) / 0.5f))
            color and 0x00FFFFFF or ((shown * 255f).toInt() shl 24)
        }
        if (pose.color ushr 24 != 0) line.draw(canvas, pose)
        pose.color = color
        drawDrop(canvas)
    }

    /** A drop of ink waits where the first word will begin. It goes up to it as soon as it is known, and becomes its first stroke. */
    private fun drawDrop(canvas: Canvas) {
        val there = drop * stretch.at * stretch.at * (1f - max(flat.at, lost.at)) * (1f - drawnIn.at)
        if (there < 0.01f) return
        val loud = if (moves) line.loudness else level
        val breath = 0.5f - 0.5f * cos(clock % 3200L * (2f * PI.toFloat() / 3200f))
        val size = (DROP_DP + 0.5f * max(loud, 0.6f * breath)) * kb.density
        val thin = 1.2f * hair
        val y = pose.level
        kb.paints.fill.color = kb.paints.theme.keyTextColor
        canvas.drawCircle(pose.left + page.penX, y + page.penY, 0.5f * (thin + (size * there - thin) * (1f - page.drop * page.drop * page.drop)), kb.paints.fill)
    }

    private fun advance(millis: Int) {
        val seconds = millis * 0.001f
        if (isFinishing && isOpen) finishingFor += seconds
        for (g in glides) g.move(millis)
        finished.move(millis)
        flat.move(millis)
        lost.move(millis)
        above.move(millis)
        if (isCut && (lost.at == 1f || flat.at == 1f)) {
            isCut = false
            page.straighten()
        }
        whisper.go(if (page.isEmpty) 0f else 1f, 300)
        whisper.move(millis)
        drawnIn.move(millis)
        if (!isOpen && covered.at == 0f) finished.set(0f)
        if (!isLeavingScreen()) onPage { page.step(millis, clock, level > HEARD) }
        // It becomes the first letter, or a letter grows out of the line where it was.
        drop = if (page.isBlank) 1f else if (page.penX != 0f) 0f else max(0f, drop - seconds / 0.1f)
        onPage { line.move(seconds, if (isOpen) level else 0f, whisper.at, isFinishing && isOpen && finishingFor > 0.35f && page.rest > 0.8f) }
        if (staysUntil != 0L) {
            if (!page.isDone && clock < staysAtMostUntil) staysUntil = max(staysUntil, clock + READ_MS)
            else if (clock >= staysUntil) {
                // Nobody has tapped Done, so it goes away under a finger that may be on its way.
                if (tapped == null) closedAt = SystemClock.uptimeMillis()
                leave(isKept = true)
            }
        }
    }

    private fun isLeavingScreen() = !isOpen && staysUntil == 0L

    /** The keyboard, row by row making way for the line that rises. Shades over it are cheaper than a layer. */
    private fun drawKeysLeaving(canvas: Canvas) {
        val layout = kb.keyLayout
        val density = kb.density
        kb.renderer.draw(canvas)
        val fill = kb.paints.fill
        for (i in layout.keys.indices) {
            val key = layout.keys[i]
            if (key.action != KeyAction.SPACE || kb.incognito) continue
            // The line is not there any more.
            kb.renderer.placeSpaceBar(key.rect, bar)
            bar.inset(-density, -density)
            canvas.drawRect(bar, kb.paints.specialKey)
        }
        val last = layout.keys[layout.keys.lastIndex].row
        var top = 0f
        for (row in 0..last) {
            var bottom = kb.height.toFloat()
            if (row < last) for (i in layout.keys.indices) if (layout.keys[i].row == row) bottom = layout.keys[i].rect.bottom + PAD * density
            val shade = gone[min(last - row, gone.lastIndex)].at
            fill.color = kb.paints.theme.bgColor and 0x00FFFFFF or ((shade * 255f).toInt() shl 24)
            canvas.drawRect(layout.dockLeft, top, layout.dockRight, bottom, fill)
            top = bottom
        }
    }

    /** The first key of the row grows into Cancel and the last one into Done. */
    private fun drawButtons(canvas: Canvas) {
        val theme = kb.paints.theme
        val seen = covered.at
        if (seen == 0f) return
        val keys = kb.keyLayout.keys
        val enter = keys[keys.lastIndex]
        val last = enter.row
        var i = keys.lastIndex
        while (i > 0 && keys[i - 1].row == last) i--
        val first = keys[i].rect
        plate.set(cancelRect)
        plate.right = first.right + (cancelRect.right - first.right) * grown.at
        val shown = VoiceLine.smooth(grown.at * 2.5f - 1.5f)
        drawButton(canvas, cancelRect, "Cancel", theme.specialKeyBgColor, theme.keyTextColor, seen, 1f, shown)
        plate.set(doneRect)
        plate.left = enter.rect.left + (doneRect.left - enter.rect.left) * grown.at
        val main = grown.at * VoiceLine.smooth(1f - finished.at)
        // From under the finger it goes on as it is. If not, the old label is gone before the key changes, and then the new one comes.
        val isTapped = tapped === doneRect && finished.at > 0f
        val isMain = finished.at < 0.5f
        val label = if (isTapped) 1f else if (isMain) 1f - finished.at * 2.4f else finished.at * 2f - 1f
        val top = if (isTapped) theme.keyPressedBgColor else theme.keyTextColor
        val ink = if (isTapped) VoiceLine.blend(theme.hintTextColor, theme.keyTextColor, main) else if (isMain) theme.bgColor else theme.hintTextColor
        drawButton(
            canvas, doneRect, "Done", VoiceLine.blend(theme.specialKeyBgColor, top, main), ink, seen, 1f - main, shown * label.coerceIn(0f, 1f),
        )
    }

    /** Draws [rect] where [plate] is now. */
    private fun drawButton(canvas: Canvas, rect: RectF, label: String, color: Int, ink: Int, seen: Float, edge: Float, shown: Float) {
        val corner = KeyboardRenderer.CORNER_DP * kb.density
        val theme = kb.paints.theme
        val isPressed = pressed === rect && !isSilent
        val text = kb.paints.text
        val fill = kb.paints.fill
        fill.color = (if (isPressed) theme.keyPressedBgColor else color) and 0x00FFFFFF or ((seen * 255f).toInt() shl 24)
        canvas.drawRoundRect(plate, corner, corner, fill)
        if (edge > 0.02f) kb.renderer.drawEdge(canvas, plate, edge * seen)
        if (shown == 0f) return
        text.textSize = 14f * kb.density
        text.color = (if (isPressed) theme.keyTextColor else ink) and 0x00FFFFFF or ((shown * 255f).toInt() shl 24)
        canvas.drawText(label, plate.centerX(), text.centeredBaseline(plate.centerY()), text)
    }

    // ---- Touch ----

    /** The finger that opened this can still be down. It does nothing here. */
    fun onTouch(event: MotionEvent) {
        val i = event.actionIndex
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val x = event.getX(i)
                val y = event.getY(i)
                if (kb.handleGutterTap(x, y)) return
                val target = targetAt(x, y) ?: return
                pressed = target
                isSilent = kb.isBelow(target.bottom, y) && kb.isSystems(y)
                pointerId = event.getPointerId(i)
                downX = x
                downY = y
                downTimeMs = event.eventTime
                if (!isSilent) kb.listener.onKeyTouchDown()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val target = pressed
                if (target == null || event.getPointerId(i) != pointerId) return
                pressed = null
                val x = event.getX(i)
                val y = event.getY(i)
                val isResting = isSilent && event.eventTime - downTimeMs >= ViewConfiguration.getLongPressTimeout()
                val isSwipe = kb.isBelow(target.bottom, downY) && kb.isPastTap(x - downX, y - downY)
                if (isResting || isSwipe) return kb.invalidate()
                if (targetAt(x, y) === target) {
                    if (isSilent) kb.listener.onKeyTouchDown()
                    tapped = target
                    if (target === cancelRect) kb.listener.onVoiceCancel() else kb.listener.onVoiceDone()
                }
            }
            MotionEvent.ACTION_CANCEL -> pressed = null
        }
        kb.invalidate()
    }

    /**
     * True if a finger lands where a button was a moment ago, and must have meant that. The keys have come back under it,
     * and Enter, which can send the message, is one of them.
     */
    fun isLateTap(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_DOWN && event.actionMasked != MotionEvent.ACTION_POINTER_DOWN) return false
        // Not if nobody can see it any more.
        if (staysUntil != 0L && AnimationUtils.currentAnimationTimeMillis() - drawnAt > HIDDEN_MS) settle()
        if (staysUntil == 0L && event.eventTime - closedAt > LATE_MS) return false
        val target = targetAt(event.getX(event.actionIndex), event.getY(event.actionIndex))
        // After a button only a double tap can be meant for it.
        val isLate = target != null && (tapped == null || target === tapped) && (target === doneRect || event.eventTime - endedAt <= LATE_MS)
        isLateForCancel = isLate && target === cancelRect && tapped == null
        // Whoever types does not look for a button.
        if (!isLate) endedAt = -LATE_MS
        // Whoever types has read enough.
        if ((!isLate || tapped == null) && staysUntil != 0L) leave(isKept = true)
        return isLate
    }

    private fun targetAt(x: Float, y: Float): RectF? {
        place()
        // A thumb on the keys can touch the rest.
        if (kb.isPageOnly) return middleRect.takeIf { it.contains(x, y) }
        // Down to the edge of the screen, as with the space bar.
        val slop = 8f * kb.density
        return when {
            middleRect.contains(x, y) -> middleRect
            y < cancelRect.top - slop -> null
            x <= cancelRect.right + slop -> cancelRect
            x >= doneRect.left - slop -> doneRect
            else -> null
        }
    }

    /** Goes from where it is to where it is told to, after a while and in a time of its own. */
    private class Glide {
        var at = 0f
            private set
        private var from = 0f
        private var to = 0f
        private var clock = 0
        private var delay = 0
        private var length = 1
        private var curve = LINEAR

        fun go(to: Float, length: Int, delay: Int = 0, curve: TimeInterpolator = LINEAR) {
            if (this.to == to) return
            this.from = at
            this.to = to
            this.delay = delay
            this.curve = curve
            // The rest of a way takes less.
            this.length = (length * (0.4f + 0.6f * abs(to - at))).toInt()
            clock = 0
        }

        fun move(millis: Int) {
            if (at == to) return
            clock += millis
            val t = (clock - delay) / length.toFloat()
            at = if (t >= 1f) to else if (t <= 0f) from else from + (to - from) * curve.getInterpolation(t)
        }

        fun set(value: Float) {
            to = value
            at = value
        }

        fun settle() {
            at = to
        }
    }

    companion object {
        /** Half the space between two keys, in dp. */
        private const val PAD = 3f
        private const val LATE_MS = 500L

        /** No frame for so long: something else is in front of it. */
        private const val HIDDEN_MS = 150L

        /** The ink of the line, by that of the words: on the empty page, and beside them. */
        private const val SOFT = 0.62f
        private const val SOFTER = 0.42f

        /** How large the drop at the beginning is. */
        private const val DROP_DP = 3f

        /** How much thicker a line gets that shows the voice without moving. */
        private const val LOUD_DP = 3f

        /** Louder than a quiet room. */
        private const val HEARD = 0.12f

        /** What the pen has for the final text, and how long that is to be read after its last change. */
        private const val CATCH_UP_MS = 420L
        private const val READ_MS = 260L
        private const val MOST_MS = 1200L

        // The page, in dp.
        /** How high it is where there is nothing else: as much as three lines need. */
        const val PAGE_DP = 172f

        /** How far above the real keys the line begins. */
        private const val EDGE_DP = 10f
        private const val MARGIN_DP = 24f
        private const val TOP_DP = 10f
        private const val BOTTOM_DP = 12f
        private const val SMALLEST_DP = 14f
        private const val LARGEST_DP = 18f
        private const val MOST_ROWS = 3

        // By the height of a small letter: how far others reach above and below the line, from one line to the next, and across.
        private const val UP = 2.32f
        private const val DOWN = 1.2f
        private const val PITCH = 3.6f
        private const val WIDEST = 36f

        private val LINEAR: TimeInterpolator = LinearInterpolator()
        private val SETTLE = PathInterpolator(0.35f, 0f, 0.1f, 1f)
        private val DROP = PathInterpolator(0.15f, 0.4f, 0.25f, 1f)
        private val SINK = PathInterpolator(0.5f, 0f, 0.9f, 0.7f)

        @Volatile private var loaded: Calligraphy? = null

        /** Its file cannot be read. That does not get better. */
        @Volatile private var isBroken = false

        @Volatile private var isPractised = false
        private const val PRACTICE = "The quick brown fox jumps over the lazy dog. I'm so sorry, can we meet at 7:30 instead?"

        /** Null if there is none. */
        @Synchronized
        private fun hand(kb: KeyboardCanvasView): Calligraphy? {
            if (loaded == null && !isBroken) {
                loaded = runCatching { Calligraphy.load(kb.context.applicationContext ?: kb.context) }
                    .onFailure { Log.e("VoicePanel", "There is no hand", it) }.getOrNull()
                isBroken = loaded == null
            }
            return loaded
        }
    }
}
