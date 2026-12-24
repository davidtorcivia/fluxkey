package dev.fluxkey.ime.keys

import android.view.KeyEvent
import kotlin.math.abs
import kotlin.math.hypot

internal enum class Swipe { LEFT, RIGHT, UP, DOWN }

internal enum class PadAction { DOWN, MOVE, UP, CANCEL }

/** Limits of the swipes on the keys, in units of the surface and milliseconds. To be tried on the phone. */
internal object PadLimits {
    /** The surface as the recognizer sees it, whatever the phone reports. */
    const val WIDTH = 1080f
    const val HEIGHT = 750f
    const val KEY = WIDTH / 10
    const val ROW = HEIGHT / 4

    const val ACROSS = 200f
    const val ALONG = 0.27f * HEIGHT

    /** Right after a key a swipe has to be this much longer. */
    const val AFTER_KEY = 1.4f
    const val AFTER_KEY_MS = 150L

    const val MAX_MS = 250L

    /** Units per millisecond, from start to end. */
    const val MIN_SPEED = 0.8f

    /** How much the main direction exceeds the other. */
    const val STRAIGHT = 2.5f

    /** Farther and faster than this no thumb moves. The surface knows only one touch and took two for it. */
    const val JUMP = 150f
    const val JUMP_SPEED = 10f

    /** A thumb that stays this close for this long rests. A swipe can begin after that. */
    const val REST = 20f
    const val REST_MS = 100L

    /** Less is no movement. */
    const val STILL = 8f
    const val SILENCE_MS = 60L

    /** So long a swipe waits for the key that would make it a slide to that key. */
    const val ALIBI_MS = 40L

    /** In keys. */
    const val ALIBI_KEYS = 1.2f
    const val SAME_THUMB_KEYS = 1f

    /** A touch at a key let go this short ago is the thumb that pressed it. */
    const val SAME_THUMB_MS = 60L

    /** A key down for longer may have gone up unnoticed, a touch silent for longer may be over. */
    const val LOST_KEY_MS = 2000L
    const val LOST_TOUCH_MS = 500L

    /** Moving the cursor: where it begins, and how far to the next letter and line. */
    const val SLIDE_START = 40f
    const val SLIDE_START_MS = 100L
    const val SLIDE_CHAR = 40f
    const val SLIDE_LINE = 110f
}

/**
 * Finds swipes in the touches on the keys, and tells them from a thumb on its way to the next key.
 *
 * A thumb that slides to a key ends in a press. So a swipe waits a moment for a key where it ended.
 */
internal class PadSwipes(
    private val moment: KeyMoment,
    private val timer: KeyTimer,
    private val onSwipe: (Swipe, Long) -> Unit,
    private val onSlide: (chars: Int, lines: Int) -> Unit,
) {
    /** Above 1 swipes have to be longer. */
    var reach = 1f

    private var isTouching = false

    /** Does nothing more until it lifts. */
    private var isSpent = false
    private var isSliding = false

    // Where the stroke starts, where it moved last, and the last sample.
    private var startX = 0f
    private var startY = 0f
    private var startMs = 0L
    private var endX = 0f
    private var endY = 0f
    private var endMs = 0L
    private var lastX = 0f
    private var lastY = 0f
    private var lastMs = NEVER

    private var touchMs = 0L
    private var hasSlid = false

    private var ready: Swipe? = null
    private var readyX = 0f
    private var readyY = 0f
    private var readyDueMs = NEVER

    private class Down(val spot: Spot?, var seenMs: Long)

    private val keysDown = HashMap<Int, Down>()
    private var lastKeyMs = NEVER
    private var lastUpMs = NEVER
    private var lastUpSpot: Spot? = null

    private var stopTimer: (() -> Unit)? = null
    private var timerDueMs = NEVER

    /** [x] and [y] run to [PadLimits.WIDTH] and [PadLimits.HEIGHT]. */
    fun onSample(action: PadAction, x: Float, y: Float, timeMs: Long) {
        settle(timeMs)
        when (action) {
            PadAction.DOWN -> begin(x, y, timeMs)
            PadAction.MOVE ->
                if (!isTouching || isNewTouch(x, y, timeMs)) begin(x, y, timeMs) else move(x, y, timeMs)
            PadAction.UP -> if (isTouching) {
                move(x, y, timeMs)
                endMs = timeMs
                isTouching = false
                if (!isSpent && !isSliding) judge()?.let { prepare(it, timeMs) }
            }
            PadAction.CANCEL -> isTouching = false
        }
        setTimer(timeMs)
    }

    /** Has to hear of a key before anything is done with it, so that a swipe just before it comes first. */
    fun onKey(key: KeyIn) {
        settle(key.timeMs)
        if (!key.isDown) {
            keysDown.remove(key.id)?.let {
                lastUpSpot = it.spot
                lastUpMs = key.timeMs
            }
        } else if (key.repeat > 0) {
            keysDown[key.id]?.seenMs = key.timeMs
        } else {
            val spot = spotOf(key)
            if (ready != null) {
                if (isNear(spot, readyX, readyY, PadLimits.ALIBI_KEYS)) ready = null else fire()
            }
            if (isTouching && !isSpent) {
                if (!isSliding && !isNear(spot, lastX, lastY, PadLimits.ALIBI_KEYS)) {
                    judge()?.let {
                        isSpent = true
                        onSwipe(it, key.timeMs)
                    }
                } else {
                    isSpent = true
                }
            }
            keysDown[key.id] = Down(spot, key.timeMs)
            lastKeyMs = key.timeMs
        }
        setTimer(key.timeMs)
    }

    /** The focus changed. A touch that goes on is over for us. */
    fun forget() {
        isSpent = true
        ready = null
        keysDown.clear()
        lastUpMs = NEVER
        stopTimer?.invoke()
        stopTimer = null
        timerDueMs = NEVER
    }

    /** The last one ended without telling. */
    private fun isNewTouch(x: Float, y: Float, timeMs: Long): Boolean {
        val silence = timeMs - lastMs
        return isSpent && silence > PadLimits.LOST_TOUCH_MS ||
            silence > PadLimits.SILENCE_MS && hypot(x - lastX, y - lastY) > PadLimits.JUMP
    }

    private fun begin(x: Float, y: Float, timeMs: Long) {
        isTouching = true
        isSpent = isSameThumb(x, y, timeMs)
        isSliding = moment.isLineOpen && moment.isLineEmpty && !moment.isSpeaking
        hasSlid = false
        touchMs = timeMs
        lastX = x
        lastY = y
        lastMs = timeMs
        startAt(x, y, timeMs)
    }

    private fun startAt(x: Float, y: Float, timeMs: Long) {
        startX = x
        startY = y
        startMs = timeMs
        endX = x
        endY = y
        endMs = timeMs
    }

    /** The surface reports a lift at each press, although the thumb stays. */
    private fun isSameThumb(x: Float, y: Float, timeMs: Long): Boolean {
        if (timeMs - lastUpMs < PadLimits.SAME_THUMB_MS && isNear(lastUpSpot, x, y, PadLimits.SAME_THUMB_KEYS)) return true
        return keysDown.values.any {
            timeMs - it.seenMs < PadLimits.LOST_KEY_MS && isNear(it.spot, x, y, PadLimits.SAME_THUMB_KEYS)
        }
    }

    private fun move(x: Float, y: Float, timeMs: Long) {
        val jump = hypot(x - lastX, y - lastY)
        if (jump > PadLimits.JUMP && jump > PadLimits.JUMP_SPEED * (timeMs - lastMs)) isSpent = true
        lastX = x
        lastY = y
        lastMs = timeMs
        if (isSpent) return
        if (isSliding) {
            slide(x, y, timeMs)
            return
        }
        if (hypot(x - endX, y - endY) >= PadLimits.STILL) {
            endX = x
            endY = y
            endMs = timeMs
        }
        if (timeMs - touchMs >= PadLimits.REST_MS && hypot(x - startX, y - startY) <= PadLimits.REST) startMs = timeMs
    }

    /** The swipe that the stroke is so far. */
    private fun judge(): Swipe? {
        val dx = endX - startX
        val dy = endY - startY
        val isAcross = abs(dx) > abs(dy)
        val main = if (isAcross) abs(dx) else abs(dy)
        val side = if (isAcross) abs(dy) else abs(dx)
        val ms = maxOf(endMs - startMs, 1)
        var least = (if (isAcross) PadLimits.ACROSS else PadLimits.ALONG) * reach
        if (lastKeyMs > startMs - PadLimits.AFTER_KEY_MS) least *= PadLimits.AFTER_KEY
        if (main < least || main < PadLimits.STRAIGHT * side) return null
        if (ms > PadLimits.MAX_MS || main < PadLimits.MIN_SPEED * ms) return null
        return if (isAcross) {
            if (dx < 0) Swipe.LEFT else Swipe.RIGHT
        } else {
            if (dy < 0) Swipe.UP else Swipe.DOWN
        }
    }

    private fun prepare(swipe: Swipe, timeMs: Long) {
        if (ready != null) fire()
        ready = swipe
        readyX = endX
        readyY = endY
        readyDueMs = timeMs + PadLimits.ALIBI_MS
    }

    private fun fire() {
        val swipe = ready ?: return
        ready = null
        onSwipe(swipe, readyDueMs)
    }

    /** Moves the cursor. [startX] and [startY] are where it was moved last. */
    private fun slide(x: Float, y: Float, timeMs: Long) {
        if (!moment.isLineOpen || !moment.isLineEmpty) {
            isSpent = true
            return
        }
        if (!hasSlid) {
            if (hypot(x - startX, y - startY) < PadLimits.SLIDE_START) return
            hasSlid = true
            startAt(x, y, timeMs)
        }
        // A thumb on its way to a key is over before.
        if (timeMs - touchMs < PadLimits.SLIDE_START_MS) return
        while (abs(x - startX) >= PadLimits.SLIDE_CHAR) {
            val step = if (x > startX) 1 else -1
            startX += step * PadLimits.SLIDE_CHAR
            startY = y
            onSlide(step, 0)
        }
        while (abs(y - startY) >= PadLimits.SLIDE_LINE) {
            val step = if (y > startY) 1 else -1
            startY += step * PadLimits.SLIDE_LINE
            startX = x
            onSlide(0, step)
        }
    }

    /** Does what was due until [timeMs]. */
    private fun settle(timeMs: Long) {
        if (ready != null && readyDueMs <= timeMs) fire()
        if (!isTouching || isSpent || isSliding || timeMs - endMs < PadLimits.SILENCE_MS) return
        // It stopped without a lift.
        val swipe = judge()
        if (swipe == null) {
            startAt(endX, endY, timeMs)
            return
        }
        isSpent = true
        prepare(swipe, endMs + PadLimits.SILENCE_MS)
        if (readyDueMs <= timeMs) fire()
    }

    private fun setTimer(nowMs: Long) {
        val due = when {
            ready != null -> readyDueMs
            isTouching && !isSpent && !isSliding && judge() != null -> endMs + PadLimits.SILENCE_MS
            else -> NEVER
        }
        // One that comes too early sets itself again. That is cheaper than a new one at each sample.
        if (due == NEVER || timerDueMs != NEVER && timerDueMs <= due) return
        stopTimer?.invoke()
        timerDueMs = due
        stopTimer = timer.after(maxOf(due - nowMs, 0)) {
            stopTimer = null
            timerDueMs = NEVER
            settle(due)
            setTimer(due)
        }
    }

    // --- Where the keys are

    private class Spot(val left: Float, val right: Float, val y: Float) {
        /** In keys, to the middle of this one. */
        fun distanceTo(x: Float, y: Float) = hypot(
            maxOf(left - x, 0f, x - right) / PadLimits.KEY,
            (y - this.y) / PadLimits.ROW,
        )
    }

    /** A key whose place is not known is one of the last row. */
    private fun isNear(spot: Spot?, x: Float, y: Float, keys: Float) =
        if (spot != null) spot.distanceTo(x, y) <= keys else y > LAST_ROW - (keys - 0.5f) * PadLimits.ROW

    private fun spotOf(key: KeyIn): Spot? {
        val letter = key.code - KeyEvent.KEYCODE_A
        return when {
            // The scan code tells the place, whatever a key was made to mean.
            key.scan != 0 -> SPOTS[key.scan]
            letter in 0..25 -> SPOTS[LETTER_SCANS[letter]]
            key.code == KeyEvent.KEYCODE_SPACE -> SPOTS[SPACE]
            key.code == KeyEvent.KEYCODE_DEL -> SPOTS[BACKSPACE]
            key.code == KeyEvent.KEYCODE_ENTER -> SPOTS[ENTER]
            else -> null
        }
    }

    private companion object {
        const val NEVER = Long.MIN_VALUE / 2
        const val LAST_ROW = PadLimits.HEIGHT - PadLimits.ROW

        // Scan codes
        const val BACKSPACE = 14
        const val ENTER = 28
        const val SHIFT_RIGHT = 54
        const val SPACE = 57

        val LETTER_SCANS = IntArray(26)
        val SPOTS = HashMap<Int, Spot>().apply {
            fun spot(row: Int, from: Int, until: Int = from + 1) =
                Spot((from + 0.5f) * PadLimits.KEY, (until - 0.5f) * PadLimits.KEY, (row + 0.5f) * PadLimits.ROW)

            fun letters(row: Int, column: Int, scan: Int, text: String) = text.forEachIndexed { i, letter ->
                put(scan + i, spot(row, column + i))
                LETTER_SCANS[letter - 'a'] = scan + i
            }
            letters(0, 0, 16, "qwertyuiop")
            letters(1, 0, 30, "asdfghjkl")
            letters(2, 1, 44, "zxcvbnm")
            put(BACKSPACE, spot(1, 9))
            put(ENTER, spot(2, 9))
            put(SHIFT_RIGHT, spot(3, 9))
            put(SPACE, spot(3, 3, 7))
        }
    }
}
