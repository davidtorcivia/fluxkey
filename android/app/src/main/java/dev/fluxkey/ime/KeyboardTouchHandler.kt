package dev.fluxkey.ime

import android.view.MotionEvent
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * Turns touches on the key grid into taps, swipes, long presses and cursor scrubs.
 *
 * One pointer is "active" at a time. A second finger landing commits the first one's key right away
 * and takes over, so fast two-thumb typing keeps its order.
 */
internal class KeyboardTouchHandler(private val kb: KeyboardCanvasView) {

    var pressedKey: KeySpec? = null
        private set

    /** `123` is held and the symbols layout is only showing until it is released. */
    var momentarySymbolsActive = false
        private set

    private var downKeyAtStart: KeySpec? = null
    private var downPointerId = -1
    private var downX = 0f
    private var downY = 0f
    private var downTimeMs = 0L

    // Landing samples from the first few milliseconds, averaged into the tap position.
    private var landingSumX = 0f
    private var landingSumY = 0f
    private var landingCount = 0
    private var earlyEndX = 0f
    private var earlyEndY = 0f
    private var earlyEndMs = 0L

    /**
     * How much the lift position counts in the tap position. Adapts to how much this user rolls
     * the finger; quick taps trust the landing alone.
     */
    private var tapRollBlend = 0.18f

    /** The finger landed below the keys, where a swipe to another app starts: it can tap, but not swipe. */
    private var isBelowKeys = false

    /** The system may still take the finger, so the key is not felt or lit before it is typed. */
    var isPressSilent = false
        private set
    private var lastMajor = 0f
    private var lastMinor = 0f
    private var lastOrientation = 0f

    private var hadMultiTouch = false
    private var gestureConsumed = false
    private var longPressHandled = false
    private var holdDeleteActive = false

    /** Bit per pointer id whose swipe, long press or HUD tap already fired; it must not start another gesture. */
    private var spentPointers = 0

    private var cursorScrubActive = false
    private var cursorScrubAccumX = 0f
    private var lastMoveX = 0f
    private var twoFingerStart0X = 0f
    private var twoFingerStart1X = 0f
    private var twoFingerLastAvgX = 0f
    private var twoFingerTracking = false

    private var lastShiftTapMs = 0L

    // Typing cadence: during a rapid burst swipes need a little more travel.
    private var lastLetterTapUpMs = 0L
    private var avgInterTapMs = 220f

    private val density: Float get() = kb.density
    private val layout: KeyboardLayout get() = kb.keyLayout

    private val longPressRunnable = Runnable {
        if (!gestureConsumed && !hadMultiTouch && downPointerId != -1) pressedKey?.let(::onLongPress)
    }

    private val holdBackspaceRunnable = object : Runnable {
        override fun run() {
            if (!holdDeleteActive) return
            if (kb.emojiSearch.isActive) {
                kb.emojiSearch.deleteLast()
            } else {
                kb.listener.onBackspaceTap(fromRepeat = true)
            }
            kb.mainHandler.postDelayed(this, EmojiPanel.HOLD_DELETE_INTERVAL_MS)
        }
    }

    private val holdWordDeleteRunnable = object : Runnable {
        override fun run() {
            if (!holdDeleteActive) return
            // Never both: a search that ends stops this.
            if (kb.emojiSearch.isActive) kb.emojiSearch.deleteWord() else kb.listener.onSwipeLeftDeleteWord()
            kb.mainHandler.postDelayed(this, 185L)
        }
    }

    /**
     * Forgets the touch in progress without committing anything, for when the layout or the window
     * goes away under the finger. Momentary symbols end with it.
     */
    fun cancelTouch() {
        cancelLongPress()
        stopRepeats()
        kb.emojiSearch.cancelTouch()
        kb.punctuationFan.close()
        endPointer()
        twoFingerTracking = false
        hadMultiTouch = false
        momentarySymbolsActive = false
    }

    private fun cancelLongPress() = kb.mainHandler.removeCallbacks(longPressRunnable)

    fun stopRepeats() {
        holdDeleteActive = false
        kb.mainHandler.removeCallbacks(holdBackspaceRunnable)
        kb.mainHandler.removeCallbacks(holdWordDeleteRunnable)
    }

    private fun endPointer() {
        pressedKey = null
        downKeyAtStart = null
        isBelowKeys = false
        isPressSilent = false
        downPointerId = -1
        cursorScrubActive = false
        gestureConsumed = false
        longPressHandled = false
    }

    fun onTouch(event: MotionEvent): Boolean {
        if (kb.emojiSearch.isTouched && event.actionMasked != MotionEvent.ACTION_DOWN) {
            kb.emojiSearch.onTouch(event)
            // A finger that ends the tap of the one on the strip has its own place to go.
            if (event.actionMasked != MotionEvent.ACTION_POINTER_DOWN || kb.emojiSearch.isTouched) return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> onDown(event)
            MotionEvent.ACTION_POINTER_DOWN -> onPointerDown(event)
            MotionEvent.ACTION_MOVE -> onMove(event)
            MotionEvent.ACTION_POINTER_UP -> onPointerUp(event)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> onUpOrCancel(event)
        }
        return true
    }

    private fun onDown(event: MotionEvent) {
        // Raw samples instead of frame-batched ones: earlier commits and a denser landing trace.
        kb.requestUnbufferedDispatch(event)
        spentPointers = 0
        val x = event.x
        val y = event.y
        if (kb.handleGutterTap(x, y)) return
        if (isOnMatches(x, y)) {
            kb.emojiSearch.beginTouch(event, 0)
            return
        }
        // Without room of its own it lies over the keys, which still work.
        if (!kb.emojiSearch.isActive && kb.prefs.showGhostHud && kb.hud.onTap(x, y)) {
            downPointerId = event.getPointerId(0)
            gestureConsumed = true
            return
        }
        if (layout.isInSplitDeadZone(x) && y >= layout.letterGridTop) return

        cancelTouch()
        beginPointer(event, 0)
        val hold = when (pressedKey?.action) {
            KeyAction.DOT -> 230L
            // Not by a slow tap: it turns on the microphone or leaves the app.
            KeyAction.MODE_EMOJI -> ViewConfiguration.getLongPressTimeout().toLong()
            else -> 285L
        }
        if (!isPressSilent) kb.mainHandler.postDelayed(longPressRunnable, hold)
    }

    private fun isOnStrip(y: Float) = kb.emojiSearch.isActive && y <= kb.topBarPx

    /** The part of the strip with its own touches. Swipes on the letters of the query are those of the keys. */
    private fun isOnMatches(x: Float, y: Float): Boolean {
        if (!isOnStrip(y)) return false
        kb.emojiSearch.place()
        return x > kb.emojiSearch.queryRect.right
    }

    private fun onPointerDown(event: MotionEvent) {
        if (kb.punctuationFan.isOpen) return
        val idx = event.actionIndex
        val x = event.getX(idx)
        val y = event.getY(idx)
        if (layout.isInGutter(x) || (layout.isInSplitDeadZone(x) && y >= layout.letterGridTop)) return
        // A stray extra finger must not hijack a cursor scrub that is already under way.
        if (cursorScrubActive) return

        cancelLongPress()
        stopRepeats()
        if (momentarySymbolsActive) {
            val symKey = layout.findKeyAt(x, y)
            if (symKey?.action == KeyAction.SYMBOL) {
                kb.renderer.startTap(symKey, x, y)
                kb.renderer.releaseTap()
                kb.listener.onSymbolTap(symKey.label)
            }
            return
        }

        if (event.pointerCount == 2) {
            anchorTwoFingers(event, 0, 1)
            twoFingerTracking = true
        }

        // It can still become the swipe to another app.
        if (isBelowKeys && downPointerId != -1) spentPointers = spentPointers or (1 shl downPointerId)
        val previous = pressedKey
        if (!gestureConsumed && !longPressHandled) {
            if (previous != null && !isResting(event) && !hasLeftTap(event, event.findPointerIndex(downPointerId))) {
                feelLate(previous)
                kb.renderer.releaseTap()
                kb.commitKey(previous, landingCentroidX(), landingCentroidY(), downTimeMs)
            }
        } else if (downPointerId != -1) {
            spentPointers = spentPointers or (1 shl downPointerId)
        }
        if (isOnMatches(x, y)) {
            cancelTouch()
            kb.emojiSearch.beginTouch(event, idx)
            return
        }
        hadMultiTouch = true
        beginPointer(event, idx)
    }

    /** Makes the pointer at [idx] the active one, with a clean gesture state. */
    private fun beginPointer(event: MotionEvent, idx: Int) {
        val x = event.getX(idx)
        val y = event.getY(idx)
        endPointer()
        downPointerId = event.getPointerId(idx)
        downX = x
        downY = y
        lastMoveX = x
        downTimeMs = event.eventTime
        landingSumX = x
        landingSumY = y
        landingCount = 1
        earlyEndX = x
        earlyEndY = y
        earlyEndMs = event.eventTime
        lastMajor = event.getTouchMajor(idx) / layout.dockWidth
        lastMinor = event.getTouchMinor(idx) / layout.dockWidth
        lastOrientation = event.getOrientation(idx)
        val key = if (isOnStrip(y)) null else layout.findKeyAt(x, y)
        pressedKey = key
        downKeyAtStart = key
        isBelowKeys = kb.isBelow(key?.rect?.bottom, y)
        isPressSilent = isBelowKeys && kb.isSystems(y)
        if (key != null && !isPressSilent) {
            kb.listener.onKeyTouchDown()
            kb.renderer.startTap(key, x, y)
        }
        kb.invalidate()
    }

    /** The feeling and the light of a key that was silent when the finger landed. */
    private fun feelLate(key: KeySpec) {
        if (!isPressSilent) return
        kb.listener.onKeyTouchDown()
        kb.renderer.startTap(key, downX, downY)
        kb.renderer.releaseTap()
    }

    /** Whether the finger rests on the line of the system. It wants something from the system, or nothing. */
    private fun isResting(event: MotionEvent) =
        isPressSilent && event.eventTime - downTimeMs >= ViewConfiguration.getLongPressTimeout()

    /** Whether the finger that landed below the keys has moved on, so that it does not mean one of them. */
    private fun hasLeftTap(event: MotionEvent, idx: Int) =
        isBelowKeys && idx >= 0 && kb.isPastTap(event.getX(idx) - downX, event.getY(idx) - downY)

    private fun anchorTwoFingers(event: MotionEvent, i0: Int, i1: Int) {
        twoFingerStart0X = event.getX(i0)
        twoFingerStart1X = event.getX(i1)
        twoFingerLastAvgX = (twoFingerStart0X + twoFingerStart1X) * 0.5f
    }

    private fun onPointerUp(event: MotionEvent) {
        val upIdx = event.actionIndex
        val upId = event.getPointerId(upIdx)
        spentPointers = spentPointers and (1 shl upId).inv()

        val twoFingerScrub = cursorScrubActive && twoFingerTracking
        if (upId == downPointerId) {
            cancelLongPress()
            stopRepeats()
            kb.renderer.releaseTap()
            if (kb.punctuationFan.isOpen) {
                kb.punctuationFan.close()
                kb.listener.onSymbolTap(kb.punctuationFan.selected)
            } else {
                commitPressedKey(event, upIdx)
            }
            endPointer()
            if (twoFingerScrub) {
                cursorScrubActive = true
                gestureConsumed = true
            }
        }

        if (event.pointerCount == 3 && twoFingerTracking) {
            // A different pair of fingers is left: measure the drag from where they are now.
            anchorTwoFingers(event, if (upIdx == 0) 1 else 0, if (upIdx == 2) 1 else 2)
        }
        if (event.pointerCount == 2) {
            twoFingerTracking = false
            hadMultiTouch = false
            // After a two-finger scrub, re-anchor on the finger left behind so the cursor does not jump.
            if (downPointerId == -1 || twoFingerScrub) adoptPointer(event, if (upIdx == 0) 1 else 0)
        }
        kb.invalidate()
    }

    /** Lets a finger that stayed down start a new swipe; its own key was committed long ago. */
    private fun adoptPointer(event: MotionEvent, idx: Int) {
        downPointerId = event.getPointerId(idx)
        if (spentPointers and (1 shl downPointerId) != 0) gestureConsumed = true
        downX = event.getX(idx)
        downY = event.getY(idx)
        lastMoveX = downX
        cursorScrubAccumX = 0f
        downTimeMs = event.eventTime
        isBelowKeys = kb.isBelow(null, downY)
    }

    private fun onUpOrCancel(event: MotionEvent) {
        val lifted = event.actionMasked == MotionEvent.ACTION_UP
        kb.renderer.releaseTap()
        when {
            kb.punctuationFan.isOpen -> if (lifted) kb.listener.onSymbolTap(kb.punctuationFan.selected)
            momentarySymbolsActive -> kb.setMode(KeyboardMode.QWERTY)
            lifted -> commitPressedKey(event, 0)
        }
        cancelTouch()
        kb.invalidate()
    }

    private fun commitPressedKey(event: MotionEvent, idx: Int) {
        val key = pressedKey ?: return
        if (gestureConsumed || cursorScrubActive || longPressHandled || momentarySymbolsActive) return
        if (hasLeftTap(event, idx)) return
        if (isResting(event)) return
        feelLate(key)
        val (x, y) = resolvedTapCoords(event.getX(idx), event.getY(idx), event.eventTime)
        kb.commitKey(key, x, y, event.eventTime)
    }

    private fun onMove(event: MotionEvent) {
        if (kb.punctuationFan.isOpen) {
            val idx = event.findPointerIndex(downPointerId)
            if (idx >= 0) kb.punctuationFan.slideTo(event.getX(idx))
            return
        }
        // While searching there is no cursor to move.
        if (event.pointerCount == 2 && twoFingerTracking && !momentarySymbolsActive && !kb.emojiSearch.isActive &&
            trackTwoFingerScrub(event)
        ) {
            return
        }

        val idx = event.findPointerIndex(downPointerId)
        if (idx < 0) return
        collectLandingSamples(event, idx)
        val x = event.getX(idx)
        val y = event.getY(idx)
        if (cursorScrubActive) {
            scrubBy(x - lastMoveX, 13f * density)
        } else if (isBelowKeys) {
            if (!gestureConsumed && !longPressHandled && !momentarySymbolsActive && hasLeftTap(event, idx)) leaveTap()
        } else if (!gestureConsumed && !hadMultiTouch && !longPressHandled && !momentarySymbolsActive) {
            detectSwipe(x, y, event.eventTime)
        }
        lastMoveX = x
    }

    private fun leaveTap() {
        cancelLongPress()
        gestureConsumed = true
        kb.renderer.releaseTap()
        pressedKey = null
        kb.invalidate()
    }

    /** Two fingers dragging the same way move the cursor; returns true while they do. */
    private fun trackTwoFingerScrub(event: MotionEvent): Boolean {
        val x0 = event.getX(0)
        val x1 = event.getX(1)
        val avgX = (x0 + x1) * 0.5f
        if (!cursorScrubActive) {
            val d0 = x0 - twoFingerStart0X
            val d1 = x1 - twoFingerStart1X
            val sameDir = (d0 > 0f && d1 > 0f) || (d0 < 0f && d1 < 0f)
            if (!sameDir || min(abs(d0), abs(d1)) < 22f * density) return false
            cursorScrubActive = true
            gestureConsumed = true
            kb.renderer.releaseTap()
            pressedKey = null
            cursorScrubAccumX = 0f
            twoFingerLastAvgX = avgX
        }
        scrubBy(avgX - twoFingerLastAvgX, 14f * density)
        twoFingerLastAvgX = avgX
        val activeIdx = event.findPointerIndex(downPointerId)
        if (activeIdx >= 0) lastMoveX = event.getX(activeIdx)
        return true
    }

    private fun scrubBy(dx: Float, stepPx: Float) {
        cursorScrubAccumX += dx
        val steps = (cursorScrubAccumX / stepPx).toInt()
        if (steps != 0) {
            cursorScrubAccumX -= steps * stepPx
            kb.listener.onCursorScrub(steps)
        }
    }

    private fun collectLandingSamples(event: MotionEvent, idx: Int) {
        for (h in 0 until event.historySize) {
            addLandingSample(event.getHistoricalX(idx, h), event.getHistoricalY(idx, h), event.getHistoricalEventTime(h))
        }
        addLandingSample(event.getX(idx), event.getY(idx), event.eventTime)
    }

    private fun addLandingSample(x: Float, y: Float, timeMs: Long) {
        if (timeMs - downTimeMs > 14L) return
        landingSumX += x
        landingSumY += y
        landingCount++
        earlyEndX = x
        earlyEndY = y
        earlyEndMs = timeMs
    }

    /**
     * Fast deliberate flicks trigger at the standard distance. Slow drift needs up to 28% more travel
     * and a straighter line, and a rapid typing burst adds 18% against accidental swipes.
     */
    private fun detectSwipe(x: Float, y: Float, timeMs: Long) {
        val dx = x - downX
        val dy = y - downY
        val absDx = abs(dx)
        val absDy = abs(dy)
        val dist = hypot(absDx, absDy)
        val baseThreshPx = kb.prefs.swipeThresholdDp * density
        if (dist > baseThreshPx * 0.45f) cancelLongPress()

        val speedPxPerMs = dist / (timeMs - downTimeMs).coerceAtLeast(1L)
        val slowFactor = ((0.32f * density - speedPxPerMs) / (0.12f * density)).coerceIn(0f, 1f)
        val inRapidBurst = lastLetterTapUpMs > 0L &&
            (downTimeMs - lastLetterTapUpMs) in 0L..165L &&
            avgInterTapMs < 130f
        val threshPx = baseThreshPx * (1f + 0.28f * slowFactor) * (if (inRapidBurst) 1.18f else 1.0f)
        val dirRatio = 1.55f + 0.20f * slowFactor

        val horizontal = absDx >= threshPx && absDx > absDy * dirRatio
        val vertical = !horizontal && absDy >= threshPx * 0.92f && absDy > absDx * dirRatio
        if (!horizontal && !vertical) return

        gestureConsumed = true
        kb.renderer.releaseTap()
        pressedKey = null
        val search = kb.emojiSearch
        when {
            horizontal && dx < 0f -> {
                kb.renderer.startTrail(downX, downY, x, y, 0xFFFF5C72.toInt())
                holdDeleteActive = true
                // This may close the search, and that ends the hold.
                if (search.isActive) search.startSwipeDelete() else kb.listener.onSwipeLeftDeleteWord()
                if (holdDeleteActive) kb.mainHandler.postDelayed(holdWordDeleteRunnable, 340L)
            }
            horizontal -> {
                kb.renderer.startTrail(downX, downY, x, y, kb.renderer.accentColor)
                if (!search.isActive) kb.listener.onSwipeRightSpace(timeMs) else if (!search.isQueryEmpty) search.append(' ')
            }
            dy > 0f -> if (!search.isActive) {
                kb.renderer.startTrail(downX, downY, x, y, 0xFFA78BFA.toInt())
                kb.listener.onSwipeDownCycle()
            }
            else -> {
                kb.renderer.startTrail(downX, downY, x, y, 0xFF34D399.toInt())
                if (search.isActive) search.undoSwipeDelete() else kb.listener.onSwipeUpUndoOrLearn(flickDigit())
            }
        }
    }

    /** The digit an upward flick from the top letter row stands for, if that shortcut is on. */
    private fun flickDigit(): String? {
        val key = downKeyAtStart ?: return null
        if (!kb.prefs.quickFlickNumbers || kb.mode != KeyboardMode.QWERTY) return null
        return key.hint.takeIf { key.action == KeyAction.LETTER && key.row == 0 && it.isNotEmpty() }
    }

    private fun onLongPress(k: KeySpec) {
        if (kb.emojiSearch.isActive && k.action != KeyAction.BACKSPACE) return
        when (k.action) {
            KeyAction.SPACE -> {
                longPressHandled = true
                cursorScrubActive = true
                cursorScrubAccumX = 0f
                kb.showGhostHud("< Cursor Scrub >", "", null, 1200L, announcement = "")
            }
            KeyAction.BACKSPACE -> {
                longPressHandled = true
                holdDeleteActive = true
                kb.mainHandler.post(holdBackspaceRunnable)
            }
            KeyAction.MODE_SYMBOLS_1 -> if (kb.mode == KeyboardMode.QWERTY) {
                kb.setMode(KeyboardMode.SYMBOLS_1)
                momentarySymbolsActive = true
            }
            KeyAction.SHIFT -> {
                finishLongPress()
                kb.toggleCapsLock()
            }
            KeyAction.DOT -> if (k.hint.length > 1) {
                finishLongPress()
                kb.listener.onSymbolTap(k.hint)
            } else {
                longPressHandled = true
                kb.punctuationFan.open(k.rect)
            }
            KeyAction.ENTER -> if (kb.canToggleOneHanded) {
                finishLongPress()
                kb.toggleOneHanded()
            }
            KeyAction.MODE_EMOJI -> if (kb.hasVoiceKey) {
                finishLongPress()
                kb.listener.onVoiceKey()
            }
            KeyAction.LETTER, KeyAction.SYMBOL -> if (k.hint.isNotEmpty()) {
                finishLongPress()
                kb.listener.onSymbolTap(k.hint)
            }
            else -> {}
        }
    }

    /** The long press did its one thing; lifting the finger must not type as well. */
    private fun finishLongPress() {
        longPressHandled = true
        kb.renderer.releaseTap()
        pressedKey = null
        kb.invalidate()
    }

    /** Whether this tap makes a double tap with the previous shift tap. */
    fun registerShiftTap(timeMs: Long): Boolean {
        val isDouble = lastShiftTapMs > 0L && timeMs - lastShiftTapMs < 320L
        lastShiftTapMs = if (isDouble) 0L else timeMs
        return isDouble
    }

    /** Reports a letter at view position (x, y) and tracks typing cadence for the swipe guard. */
    fun commitLetter(k: KeySpec, x: Float, y: Float, timeMs: Long) {
        if (lastLetterTapUpMs > 0L) {
            val gap = (timeMs - lastLetterTapUpMs).toFloat()
            if (gap in 25f..450f) {
                avgInterTapMs = avgInterTapMs * 0.72f + gap * 0.28f
            } else if (gap > 1500f) {
                avgInterTapMs = 220f
            }
        }
        lastLetterTapUpMs = timeMs
        // Shift, letter, shift is two capitals in a row, not caps lock.
        lastShiftTapMs = 0L
        kb.listener.onLetterTap(
            normX = ((x - layout.dockLeft) / layout.dockWidth).coerceIn(0f, 1f),
            normY = ((y - layout.letterGridTop) / layout.letterGridHeight).coerceIn(0f, 1f),
            timestampMs = timeMs,
            touchMajor = lastMajor,
            touchMinor = lastMinor,
            orientation = lastOrientation,
            fallbackChar = k.label[0],
        )
    }

    /** Tap position: the landing point, blended towards the lift point for slow presses that rolled a little. */
    private fun resolvedTapCoords(upX: Float, upY: Float, upTimeMs: Long): Pair<Float, Float> {
        val lx = landingCentroidX()
        val ly = landingCentroidY()
        val dwellMs = upTimeMs - downTimeMs
        val keyW = ((layout.dockRight - layout.dockLeft) / 10f).coerceAtLeast(1f)
        val rollDist = hypot(upX - lx, upY - ly)
        if (dwellMs in 45L..170L && rollDist > 1.5f * density && rollDist < keyW * 0.38f) {
            tapRollBlend = (tapRollBlend * 0.90f + 0.30f * 0.10f).coerceIn(0.10f, 0.36f)
            return (lx + (upX - lx) * tapRollBlend) to (ly + (upY - ly) * tapRollBlend)
        }
        if (dwellMs in 1L..44L) {
            tapRollBlend = (tapRollBlend * 0.92f + 0.08f * 0.08f).coerceIn(0.08f, 0.36f)
        }
        return lx to ly
    }

    /** Average landing position, pulled back against the slide of a fast-moving finger. */
    private fun landingCentroidX(): Float {
        val base = if (landingCount > 0) landingSumX / landingCount else downX
        if (!landedMoving()) return base
        val maxCorr = layout.dockWidth * 0.022f
        return base - ((earlyEndX - downX) * 0.24f).coerceIn(-maxCorr, maxCorr)
    }

    private fun landingCentroidY(): Float {
        val base = if (landingCount > 0) landingSumY / landingCount else downY
        if (!landedMoving()) return base
        val maxCorr = layout.letterGridHeight * 0.055f
        return base - ((earlyEndY - downY) * 0.20f).coerceIn(-maxCorr, maxCorr)
    }

    private fun landedMoving(): Boolean {
        val dt = earlyEndMs - downTimeMs
        return dt > 0L && hypot(earlyEndX - downX, earlyEndY - downY) / dt > 0.35f * density
    }
}
