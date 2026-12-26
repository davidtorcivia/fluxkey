package dev.fluxkey.ime

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.RectF
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.animation.AnimationUtils
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

/** The emoji picker: category tabs, a page to scroll for each of them, side by side, and a bottom row of keys. */
internal class EmojiPanel(private val kb: KeyboardCanvasView) {
    var categoryIndex = 0
        private set

    /** Every category with the skin tones and persons this user picked, the recent emoji first. */
    private val pages = Array(EmojiCatalog.CATEGORIES.size) { emptyList<String>() }.also { it[0] = kb.prefs.getRecentEmojis() }
    private val scrolls = FloatArray(pages.size)
    private var scrollY: Float
        get() = scrolls[categoryIndex]
        set(value) {
            scrolls[categoryIndex] = value
        }

    /** The page at the left edge, with a fraction while two are in view: [categoryIndex] when nothing moves. */
    var position = 0f
        private set
    private var settleFrom = 0f
    private var settleStartMs = 0L
    private var settleMs = 0f
    private var settleBend = 0f

    /** How far the mark under the tabs is from the page after a tap on a tab. */
    private var markLag = 0f
    private var markFrom = 0f
    private var markStartMs = 0L

    /** An emoji was picked from the recent ones, which move only while they are out of sight. */
    private var isRecentOld = false
    private var choices: Map<String, String> = kb.prefs.getEmojiChoices()
    private var loading = false
    val variants = EmojiVariants(kb)
    private var pressedKey: KeySpec? = null
    private val tmpRect = RectF()

    // The one finger being tracked; another finger landing finishes its tap, as on the letter keys.
    private var pointerId = -1
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var drag = Drag.NONE
    private var turnFromX = 0f
    private var turnFrom = 0f

    /** The pages follow this finger, but it went no farther than a tap that slips. */
    private var isSlip = false
    private var holdDeleting = false
    private val scroller = OverScroller(kb.context)
    private var velocity: VelocityTracker? = null

    val gridTop: Float get() = kb.topBarPx + KeyboardLayout.EMOJI_TAB_DP * kb.density
    val gridBottom: Float
        get() = kb.height - kb.bottomChinPx() - KeyboardLayout.EMOJI_BOTTOM_DP * kb.density - 4f * kb.density
    private val cellHeight: Float get() = 42f * kb.density

    private enum class Drag {
        NONE,

        /** This finger stopped the grid, so it picks nothing. It may still turn the page. */
        STOPPED,

        /** This finger caught a page on its way, so it picks nothing. It may still turn it or scroll. */
        CAUGHT,
        SCROLL,
        TURN,
    }

    private val holdEmoji = Runnable {
        if (drag == Drag.NONE && pointerId != -1) openVariants(cellIndexAt(downX, downY))
    }

    private val holdDeleteStart = Runnable {
        if (pressedKey?.action == KeyAction.BACKSPACE && drag == Drag.NONE) {
            holdDeleting = true
            kb.mainHandler.post(holdDeleteRepeat)
        }
    }

    private val holdDeleteRepeat = object : Runnable {
        override fun run() {
            if (!holdDeleting) return
            kb.listener.onBackspaceTap(fromRepeat = true)
            kb.mainHandler.postDelayed(this, HOLD_DELETE_INTERVAL_MS)
        }
    }

    fun reloadRecents() {
        // An imported backup may have brought others.
        pages[0] = kb.prefs.getRecentEmojis()
        isRecentOld = false
        choices = kb.prefs.getEmojiChoices()
    }

    fun onShown() {
        reloadRecents()
        scrolls.fill(0f)
        rest()
        loadCatalog()
    }

    /** The grid stays empty for the moment this takes; the recent emoji, which open first, do not need it. */
    private fun loadCatalog() {
        if (EmojiCatalog.isLoaded) {
            refreshShown()
            return
        }
        if (loading) return
        loading = true
        val assets = kb.context.applicationContext.assets
        Thread({
            runCatching { EmojiCatalog.load(assets) }
            kb.mainHandler.post(::onCatalogLoaded)
        }, "emoji").start()
    }

    private fun onCatalogLoaded() {
        loading = false
        refreshShown()
        if (kb.emojiSearch.isActive) kb.emojiSearch.refresh()
        kb.invalidate()
        kb.accessibility.onContentChanged()
    }

    private fun refreshShown() {
        for (i in 1 until pages.size) pages[i] = EmojiCatalog.CATEGORIES[i].emojis.map(::preferred)
    }

    /** The skin tone or person picked last for [emoji]. */
    fun preferred(emoji: String): String = choices[emoji] ?: emoji

    fun cancelTouch() {
        endPointer()
        variants.close()
        scroller.forceFinished(true)
        velocity?.recycle()
        velocity = null
        if (position != categoryIndex.toFloat() && settleFrom == 0f) settle()
    }

    private fun endPointer() {
        stopHoldDelete()
        kb.mainHandler.removeCallbacks(holdEmoji)
        pointerId = -1
        pressedKey = null
        drag = Drag.NONE
        isSlip = false
    }

    private fun stopHoldDelete() {
        holdDeleting = false
        kb.mainHandler.removeCallbacks(holdDeleteStart)
        kb.mainHandler.removeCallbacks(holdDeleteRepeat)
    }

    fun currentList(): List<String> = pages[categoryIndex]

    private fun maxScrollY(page: Int = categoryIndex): Float {
        val rows = (pages[page].size + COLUMNS - 1) / COLUMNS
        return max(0f, rows * cellHeight - (gridBottom - gridTop))
    }

    /** Ends every movement where it leads. */
    private fun rest() {
        position = categoryIndex.toFloat()
        settleFrom = 0f
        markLag = 0f
    }

    /**
     * Lets the open page glide into its place, at least as fast as the finger that let it go was:
     * [speed] is in pages per millisecond.
     */
    private fun settle(speed: Float = 0f) {
        settleFrom = position - categoryIndex
        if (settleFrom == 0f) return
        if (!ValueAnimator.areAnimatorsEnabled()) return rest()
        // In distances per SETTLE_MS. Slower than 2 it would first have to speed up, faster than 3 it would run past.
        val rate = max(2f, -speed * SETTLE_MS / settleFrom)
        settleBend = 3f - min(rate, 3f)
        settleMs = SETTLE_MS * min(1f, 3f / rate)
        settleStartMs = AnimationUtils.currentAnimationTimeMillis()
        kb.postInvalidateOnAnimation()
    }

    /** Moves the pages and the mark to where they are now. */
    private fun moveOn() {
        val now = AnimationUtils.currentAnimationTimeMillis()
        if (settleFrom != 0f) {
            val done = max(0f, (now - settleStartMs) / settleMs)
            val left = 1f - done
            if (left <= 0f) settleFrom = 0f
            position = categoryIndex + settleFrom * left * left * left * (1f + settleBend * done)
        }
        if (markLag != 0f) {
            val left = (1f - (now - markStartMs) / SETTLE_MS).coerceIn(0f, 1f)
            markLag = markFrom * left * left * left
        }
        if (settleFrom != 0f || markLag != 0f) kb.postInvalidateOnAnimation()
    }

    fun draw(canvas: Canvas) {
        moveOn()
        val density = kb.density
        val layout = kb.keyLayout
        val theme = kb.paints.theme
        val emojiPaint = kb.paints.emoji
        canvas.drawRect(0f, 0f, kb.width.toFloat(), kb.height.toFloat(), kb.paints.background)

        val search = layout.emojiSearchTabRect
        kb.icons.drawSearch(canvas, search.centerX(), search.centerY(), 6.8f * density, theme.keyTextColor)
        emojiPaint.textSize = 16f * density
        val tabs = layout.emojiTabRects
        if (tabs.isNotEmpty()) {
            val mark = (position + markLag).coerceIn(0f, tabs.lastIndex.toFloat())
            val left = tabs[0].left + mark * tabs[0].width()
            tmpRect.set(left + 8f * density, tabs[0].bottom - 2.5f * density, left + tabs[0].width() - 8f * density, tabs[0].bottom)
            kb.paints.fill.color = theme.keyTextColor
            canvas.drawRoundRect(tmpRect, 2f * density, 2f * density, kb.paints.fill)
        }
        for (i in tabs.indices) {
            val r = tabs[i]
            canvas.drawText(
                EmojiCatalog.CATEGORIES[i].icon, r.centerX(), emojiPaint.centeredBaseline(r.centerY()), emojiPaint,
            )
        }

        if (scroller.computeScrollOffset()) {
            scrollY = scroller.currY.toFloat()
            kb.postInvalidateOnAnimation()
        }
        canvas.save()
        canvas.clipRect(layout.dockLeft, gridTop, layout.dockRight, gridBottom)
        emojiPaint.textSize = 23f * density
        val first = floor(position).toInt()
        for (page in first..first + 1) {
            if (page in pages.indices) drawPage(canvas, page, layout.dockLeft + (page - position) * layout.dockWidth)
        }
        canvas.restore()

        kb.drawGutterButtons(canvas)
        val cornerR = 7f * density
        for (i in layout.emojiBottomKeys.indices) {
            val k = layout.emojiBottomKeys[i]
            canvas.drawRoundRect(k.rect, cornerR, cornerR, if (k == pressedKey) kb.paints.pressedKey else kb.paints.specialKey)
            kb.renderer.drawEdge(canvas, k.rect)
            if (k.action == KeyAction.SPACE ||
                kb.icons.drawForKey(canvas, k, k.rect.centerX(), k.rect.centerY(), 8.5f * density, theme.keyTextColor, kb.shiftMode)
            ) {
                continue
            }
            val text = kb.paints.text
            text.textSize = 13.5f * density
            text.color = theme.keyTextColor
            canvas.drawText(k.label, k.rect.centerX(), text.centeredBaseline(k.rect.centerY()), text)
        }
        if (variants.isOpen) variants.draw(canvas)
    }

    /** The cells of a page that are in view when its left edge is at [left]. */
    private fun drawPage(canvas: Canvas, page: Int, left: Float) {
        val layout = kb.keyLayout
        val paint = kb.paints.emoji
        val emojis = pages[page]
        val cellW = layout.dockWidth / COLUMNS
        val cellH = cellHeight
        val firstCol = max(0, ((layout.dockLeft - left) / cellW).toInt())
        val lastCol = min(COLUMNS - 1, ((layout.dockRight - left) / cellW).toInt())
        val scroll = scrolls[page].coerceIn(0f, maxScrollY(page))
        scrolls[page] = scroll
        val baseline = paint.centeredBaseline(gridTop + cellH * 0.5f - scroll)
        for (row in (scroll / cellH).toInt()..((scroll + gridBottom - gridTop) / cellH).toInt()) {
            for (col in firstCol..lastCol) {
                val i = row * COLUMNS + col
                if (i >= emojis.size) return
                canvas.drawText(emojis[i], left + (col + 0.5f) * cellW, baseline + row * cellH, paint)
            }
        }
    }

    fun onTouch(event: MotionEvent): Boolean {
        if (variants.isOpen) {
            variants.onTouch(event)
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) velocity?.clear()
        (velocity ?: VelocityTracker.obtain().also { velocity = it }).addMovement(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointerId = -1
                if (kb.handleGutterTap(event.x, event.y)) return true
                beginPointer(event, 0)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (drag != Drag.NONE && !isSlip) return true
                val prevIdx = event.findPointerIndex(pointerId)
                if (prevIdx >= 0) finishPointer(event, prevIdx)
                // The first finger may have switched mode; the new one then belongs to that keyboard.
                if (kb.mode != KeyboardMode.EMOJI) return kb.onTouchEvent(event)
                beginPointer(event, event.actionIndex)
            }
            MotionEvent.ACTION_MOVE -> {
                val idx = event.findPointerIndex(pointerId)
                if (idx >= 0 && downY <= gridBottom) dragTo(event.getX(idx), event.getY(idx))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val idx = event.actionIndex
                if (event.getPointerId(idx) == pointerId) finishPointer(event, idx)
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelTouch()
                kb.invalidate()
            }
        }
        return true
    }

    private fun beginPointer(event: MotionEvent, idx: Int) {
        endPointer()
        pointerId = event.getPointerId(idx)
        downX = event.getX(idx)
        downY = event.getY(idx)
        lastX = downX
        lastY = downY
        pressedKey = kb.keyLayout.emojiBottomKeys.firstOrNull { it.rect.contains(downX, downY) }
        if (pressedKey != null) kb.listener.onKeyTouchDown()
        if (pressedKey?.action == KeyAction.BACKSPACE) kb.mainHandler.postDelayed(holdDeleteStart, 310L)
        val isInGrid = downY in gridTop..gridBottom
        if (!scroller.isFinished) {
            scroller.forceFinished(true)
            if (isInGrid) drag = Drag.STOPPED
        }
        moveOn()
        // A page that is almost in its place takes taps already.
        if (isInGrid && abs(position - categoryIndex) * kb.keyLayout.dockWidth > DRAG_DP * kb.density) {
            holdPages(downX)
            drag = Drag.CAUGHT
        }
        if (drag == Drag.NONE && cellIndexAt(downX, downY) in currentList().indices) {
            kb.mainHandler.postDelayed(holdEmoji, HOLD_EMOJI_MS)
        }
        kb.invalidate()
    }

    private fun dragTo(x: Float, y: Float) {
        val dx = x - downX
        val dy = y - downY
        if (drag != Drag.SCROLL && drag != Drag.TURN) chooseDrag(dx, dy)
        if (max(abs(dx), abs(dy)) > SLIP_DP * kb.density) isSlip = false
        when (drag) {
            Drag.TURN, Drag.CAUGHT -> {
                val at = turnFrom + (turnFromX - x) / kb.keyLayout.dockWidth
                position = giveWay(at.coerceIn(categoryIndex - 1f, categoryIndex + 1f), pages.lastIndex.toFloat(), END_ROOM)
                kb.invalidate()
            }
            Drag.SCROLL, Drag.STOPPED -> {
                scrollY = (scrollY + lastY - y).coerceIn(0f, maxScrollY())
                kb.invalidate()
            }
            Drag.NONE -> {}
        }
        lastX = x
        lastY = y
    }

    /** Decides once per finger what it drags. A thumb scrolls in a slant, so in doubt it is that. */
    private fun chooseDrag(dx: Float, dy: Float) {
        val reach = DRAG_DP * kb.density
        if (max(abs(dx), abs(dy)) <= reach) return
        if (abs(dx) > abs(dy) * 1.3f) {
            isSlip = drag == Drag.NONE
            if (drag != Drag.CAUGHT) holdPages(downX + sign(dx) * reach)
            drag = Drag.TURN
        } else if (downY >= gridTop) {
            if (drag == Drag.CAUGHT) settle()
            drag = Drag.SCROLL
        }
    }

    /** From now on the pages follow the finger, which held them at [fromX]. */
    private fun holdPages(fromX: Float) {
        moveOn()
        settleFrom = 0f
        turnFromX = fromX
        turnFrom = pulled(position, pages.lastIndex.toFloat(), END_ROOM)
        if (isRecentOld && position >= 1f) reloadRecents()
    }

    /** The finger that held the pages has lifted: on to the next one, or back. */
    private fun letPageGo() {
        val width = kb.keyLayout.dockWidth
        val speed = -releaseSpeed(horizontal = true)
        val moved = turnFromX - lastX
        val offset = position - categoryIndex
        val way = when {
            abs(speed) >= FLICK_DP * kb.density -> sign(speed)
            abs(offset) > TURN_PART -> sign(offset)
            else -> 0f
        }
        // The finger must have gone that way too: it may only have slipped or trembled, or caught the page out there.
        val step = if (way * moved > DRAG_DP * kb.density) way.toInt() else 0
        val page = (categoryIndex + step).coerceIn(0, pages.lastIndex)
        val isTurned = page != categoryIndex
        categoryIndex = page
        settle(speed / width / 1000f)
        if (!isTurned) return
        kb.listener.onFanTick()
        kb.accessibility.onCategoryTurned()
    }

    /** Pixels per second of the tracked finger. */
    private fun releaseSpeed(horizontal: Boolean): Float {
        val tracker = velocity ?: return 0f
        tracker.computeCurrentVelocity(1000, ViewConfiguration.get(kb.context).scaledMaximumFlingVelocity.toFloat())
        return if (horizontal) tracker.getXVelocity(pointerId) else tracker.getYVelocity(pointerId)
    }

    /** Lets the grid run on after a fast drag. */
    private fun fling() {
        val vy = releaseSpeed(horizontal = false)
        if (abs(vy) < ViewConfiguration.get(kb.context).scaledMinimumFlingVelocity) return
        scroller.fling(0, scrollY.toInt(), 0, -vy.toInt(), 0, 0, 0, maxScrollY().toInt())
        kb.postInvalidateOnAnimation()
    }

    private fun openVariants(index: Int) {
        val emoji = currentList().getOrNull(index) ?: return
        val rows = EmojiCatalog.variants(emoji)
        if (rows.isEmpty() || !cellBounds(index, tmpRect)) return
        variants.open(rows, emoji, tmpRect, pointerId, downX, downY)
        endPointer()
    }

    /** Inserts a form of an emoji and shows that one from now on. */
    fun pickVariant(emoji: String) {
        if (!kb.incognito) {
            kb.prefs.setEmojiChoice(EmojiCatalog.gridEmoji(emoji), emoji)
            choices = kb.prefs.getEmojiChoices()
            refreshShown()
        }
        pick(emoji)
    }

    private fun finishPointer(event: MotionEvent, idx: Int) {
        when (drag) {
            Drag.TURN, Drag.CAUGHT -> letPageGo()
            Drag.SCROLL, Drag.STOPPED -> fling()
            Drag.NONE -> {}
        }
        val wasSlip = isSlip
        val wasDragging = drag != Drag.NONE
        val wasHoldDeleting = holdDeleting
        val key = pressedKey
        endPointer()
        kb.invalidate()
        if (wasSlip) return tapAt(downX, downY, event.eventTime)
        if (wasDragging || wasHoldDeleting) return

        val x = event.getX(idx)
        val y = event.getY(idx)
        val dx = x - downX
        if (downY > gridBottom && !kb.isBelow(key?.rect?.bottom ?: gridBottom, downY) && abs(dx) >= kb.prefs.swipeThresholdDp * kb.density && abs(dx) > abs(y - downY) * 1.6f) {
            if (dx < 0f) kb.listener.onSwipeLeftDeleteWord() else kb.listener.onSwipeRightSpace(event.eventTime)
            return
        }
        // Not on what a finger only reached from the keys or from below them.
        if (downY > gridBottom && key?.rect?.contains(x, y) != true) return
        tapAt(x, y, event.eventTime)
    }

    private fun tapAt(x: Float, y: Float, timeMs: Long) {
        val layout = kb.keyLayout
        if (layout.emojiSearchTabRect.contains(x, y)) {
            kb.enterEmojiSearch()
            return
        }
        val tab = layout.emojiTabRects.indexOfFirst { it.contains(x, y) }
        if (tab >= 0) {
            selectCategory(tab)
            return
        }
        val key = layout.emojiBottomKeys.firstOrNull { it.rect.contains(x, y) }
        if (key != null) {
            kb.commitKey(key, x, y, timeMs)
            return
        }
        currentList().getOrNull(cellIndexAt(x, y))?.let(::pick)
    }

    /** Index into [currentList] of the cell at (x, y), or -1 outside the grid. May be past the end. */
    fun cellIndexAt(x: Float, y: Float): Int {
        val layout = kb.keyLayout
        if (y !in gridTop..gridBottom || x !in layout.dockLeft..layout.dockRight) return -1
        val col = ((x - layout.dockLeft) / (layout.dockWidth / COLUMNS)).toInt().coerceIn(0, COLUMNS - 1)
        val row = ((y - gridTop + scrollY) / cellHeight).toInt()
        return row * COLUMNS + col
    }

    /** Visible part of a cell, or false if it is scrolled out of the grid. */
    fun cellBounds(index: Int, out: RectF): Boolean {
        val layout = kb.keyLayout
        val cellW = layout.dockWidth / COLUMNS
        val left = layout.dockLeft + (index % COLUMNS) * cellW
        val top = gridTop + (index / COLUMNS) * cellHeight - scrollY
        out.set(left, top, left + cellW, top + cellHeight)
        return out.intersect(layout.dockLeft, gridTop, layout.dockRight, gridBottom)
    }

    fun canScroll(forward: Boolean): Boolean = if (forward) scrollY < maxScrollY() else scrollY > 0f

    /** Scrolls by whole rows, keeping the last visible one in view. */
    fun scrollPage(forward: Boolean) {
        val rows = ((gridBottom - gridTop) / cellHeight).toInt().coerceAtLeast(2) - 1
        scrollY = (scrollY + (if (forward) rows else -rows) * cellHeight).coerceIn(0f, maxScrollY())
        kb.invalidate()
    }

    /** Jumps to a page, and to the top of it if it is open already. Only the mark takes its way past the others. */
    fun selectCategory(index: Int) {
        moveOn()
        if (index == categoryIndex) scrollY = 0f
        if (index == 0 || isRecentOld) reloadRecents()
        val mark = position + markLag
        categoryIndex = index
        rest()
        if (ValueAnimator.areAnimatorsEnabled()) {
            markFrom = mark - index
            markLag = markFrom
            markStartMs = AnimationUtils.currentAnimationTimeMillis()
        }
        cancelTouch()
        loadCatalog()
        kb.invalidate()
        kb.accessibility.onContentChanged()
    }

    fun pick(emoji: String) {
        if (!kb.incognito) {
            kb.prefs.recordRecentEmoji(emoji)
            // While the Recent tab is open, keep its order: cells must not move under the thumb.
            if (categoryIndex != 0) reloadRecents() else isRecentOld = true
        }
        kb.listener.onEmojiSelected(emoji)
    }

    companion object {
        const val COLUMNS = 8
        const val HOLD_DELETE_INTERVAL_MS = 65L
        const val HOLD_EMOJI_MS = 300L
        const val DRAG_DP = 10f

        /** Up to here a drag to the side may be a tap that slipped, and turns no page. */
        const val SLIP_DP = 2f * DRAG_DP
        const val SETTLE_MS = 200f

        /** Speed in dp per second from which a short drag turns the page too. */
        const val FLICK_DP = 400f

        /** Part of a page from which a slow drag turns it. */
        const val TURN_PART = 1f / 3f

        /** Part of a page that shows beyond the first and the last one, at most. */
        const val END_ROOM = 0.3f
    }
}

/** Where a thing shows that a finger drags to [at]: beyond 0 and [end] it follows ever less, and never farther than [room]. */
internal fun giveWay(at: Float, end: Float, room: Float): Float = when {
    at < 0f -> room * at / (2f * room - at)
    at > end -> end + room * (at - end) / (2f * room + at - end)
    else -> at
}

/** The other way round: where the finger is that holds a thing which shows at [shown]. */
internal fun pulled(shown: Float, end: Float, room: Float): Float = when {
    shown < 0f -> 2f * room * shown / max(room + shown, 0.1f * room)
    shown > end -> end + 2f * room * (shown - end) / max(room - shown + end, 0.1f * room)
    else -> shown
}

/**
 * Popup with the skin tones and persons of an emoji that is held. Slide to one and lift, or lift at once
 * and tap one.
 */
internal class EmojiVariants(private val kb: KeyboardCanvasView) {
    private var rows: List<List<String>> = emptyList()
    private var row = 0
    private var col = 0
    private var slotW = 0f
    private var slotH = 0f
    private val rect = RectF()
    private val slotRect = RectF()

    private var pointerId = -1
    private var downX = 0f
    private var downY = 0f
    private var sliding = false

    val isOpen: Boolean get() = rows.isNotEmpty()

    /** Opens above [cell] with [emoji] marked. The finger [pointer] is at (x, y). */
    fun open(rows: List<List<String>>, emoji: String, cell: RectF, pointer: Int, x: Float, y: Float) {
        val density = kb.density
        val layout = kb.keyLayout
        val margin = 4f * density
        this.rows = rows
        row = rows.indexOfFirst { emoji in it }.coerceAtLeast(0)
        col = rows[row].indexOf(emoji).coerceAtLeast(0)
        pointerId = pointer
        downX = x
        downY = y
        sliding = false

        val columns = rows.maxOf { it.size }
        slotW = min(42f * density, (layout.dockWidth - 2f * margin) / columns)
        slotH = min(42f * density, (kb.height - kb.bottomChinPx() - 2f * margin) / rows.size)
        val w = slotW * columns
        val h = slotH * rows.size
        val left = (cell.centerX() - w * 0.5f).coerceIn(layout.dockLeft + margin, max(layout.dockLeft + margin, layout.dockRight - margin - w))
        val top = max(margin, cell.top - margin - h)
        rect.set(left, top, left + w, top + h)
        kb.listener.onFanTick()
        kb.invalidate()
    }

    fun close() {
        rows = emptyList()
    }

    /** For every touch while the popup is open. A finger landing next to it only closes it. */
    fun onTouch(event: MotionEvent) {
        val idx = event.actionIndex
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointerId = event.getPointerId(0)
                sliding = true
                if (rect.contains(event.x, event.y)) moveTo(event.x, event.y) else close()
            }
            MotionEvent.ACTION_MOVE -> {
                val i = event.findPointerIndex(pointerId)
                if (i < 0) return
                val x = event.getX(i)
                val y = event.getY(i)
                // A finger that only trembles where it held picks nothing.
                val reach = EmojiPanel.DRAG_DP * kb.density
                if ((abs(x - downX) > reach || abs(y - downY) > reach) && rect.contains(x, y)) sliding = true
                if (sliding) moveTo(x, y)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> if (sliding && event.getPointerId(idx) == pointerId) {
                val picked = rows[row][col]
                close()
                kb.emojiPanel.pickVariant(picked)
            }
            MotionEvent.ACTION_CANCEL -> close()
        }
        kb.invalidate()
    }

    private fun moveTo(x: Float, y: Float) {
        val newRow = ((y - rect.top) / slotH).toInt().coerceIn(0, rows.lastIndex)
        val newCol = ((x - rect.left) / slotW).toInt().coerceIn(0, rows[newRow].lastIndex)
        if (newRow == row && newCol == col) return
        row = newRow
        col = newCol
        kb.listener.onFanTick()
    }

    fun draw(canvas: Canvas) {
        val density = kb.density
        val theme = kb.paints.theme
        kb.paints.fill.color = theme.keyPressedBgColor
        canvas.drawRoundRect(rect, 10f * density, 10f * density, kb.paints.fill)
        kb.renderer.drawEdge(canvas, rect)

        val left = rect.left + col * slotW
        val top = rect.top + row * slotH
        slotRect.set(left + 3f * density, top + 3f * density, left + slotW - 3f * density, top + slotH - 3f * density)
        kb.paints.fill.color = theme.keyTextColor
        canvas.drawRoundRect(slotRect, 7f * density, 7f * density, kb.paints.fill)

        val paint = kb.paints.emoji
        paint.textSize = min(23f * density, slotH * 0.6f)
        for ((r, forms) in rows.withIndex()) {
            val ty = paint.centeredBaseline(rect.top + (r + 0.5f) * slotH)
            for ((c, form) in forms.withIndex()) canvas.drawText(form, rect.left + (c + 0.5f) * slotW, ty, paint)
        }
    }
}
