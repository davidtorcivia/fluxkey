package dev.fluxkey.ime

import android.graphics.Canvas
import android.graphics.RectF
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** The emoji picker: category tabs, a scrolling grid and a bottom row of keys. */
internal class EmojiPanel(private val kb: KeyboardCanvasView) {
    var categoryIndex = 0
        private set
    private var scrollY = 0f
    private var recents: List<String> = kb.prefs.getRecentEmojis()

    /** The open category with the skin tones and persons this user picked; not used for the recent ones. */
    private var shown: List<String> = emptyList()
    private var choices: Map<String, String> = kb.prefs.getEmojiChoices()
    private var loading = false
    val variants = EmojiVariants(kb)
    private var pressedKey: KeySpec? = null
    private val tmpRect = RectF()

    // The one finger being tracked; another finger landing finishes its tap, as on the letter keys.
    private var pointerId = -1
    private var downX = 0f
    private var downY = 0f
    private var lastY = 0f
    private var dragging = false
    private var holdDeleting = false
    private val scroller = OverScroller(kb.context)
    private var velocity: VelocityTracker? = null

    val gridTop: Float get() = kb.topBarPx + KeyboardLayout.EMOJI_TAB_DP * kb.density
    val gridBottom: Float
        get() = kb.height - kb.bottomChinPx() - KeyboardLayout.EMOJI_BOTTOM_DP * kb.density - 4f * kb.density
    private val cellHeight: Float get() = 42f * kb.density

    private val holdEmoji = Runnable {
        if (!dragging && pointerId != -1) openVariants(cellIndexAt(downX, downY))
    }

    private val holdDeleteStart = Runnable {
        if (pressedKey?.action == KeyAction.BACKSPACE && !dragging) {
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
        recents = kb.prefs.getRecentEmojis()
        choices = kb.prefs.getEmojiChoices()
    }

    fun onShown() {
        reloadRecents()
        scrollY = 0f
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
        shown = EmojiCatalog.CATEGORIES[categoryIndex].emojis.map(::preferred)
    }

    /** The skin tone or person picked last for [emoji]. */
    fun preferred(emoji: String): String = choices[emoji] ?: emoji

    fun cancelTouch() {
        endPointer()
        variants.close()
        scroller.forceFinished(true)
        velocity?.recycle()
        velocity = null
    }

    private fun endPointer() {
        stopHoldDelete()
        kb.mainHandler.removeCallbacks(holdEmoji)
        pointerId = -1
        pressedKey = null
        dragging = false
    }

    private fun stopHoldDelete() {
        holdDeleting = false
        kb.mainHandler.removeCallbacks(holdDeleteStart)
        kb.mainHandler.removeCallbacks(holdDeleteRepeat)
    }

    fun currentList(): List<String> = if (categoryIndex == 0) recents else shown

    private fun maxScrollY(): Float {
        val rows = (currentList().size + COLUMNS - 1) / COLUMNS
        return max(0f, rows * cellHeight - (gridBottom - gridTop))
    }

    fun draw(canvas: Canvas) {
        val density = kb.density
        val layout = kb.keyLayout
        val theme = kb.paints.theme
        val emojiPaint = kb.paints.emoji
        canvas.drawRect(0f, 0f, kb.width.toFloat(), kb.height.toFloat(), kb.paints.background)

        val search = layout.emojiSearchTabRect
        kb.icons.drawSearch(canvas, search.centerX(), search.centerY(), 6.8f * density, theme.keyTextColor)
        emojiPaint.textSize = 16f * density
        for (i in layout.emojiTabRects.indices) {
            val r = layout.emojiTabRects[i]
            if (i == categoryIndex) {
                tmpRect.set(r.left + 8f * density, r.bottom - 2.5f * density, r.right - 8f * density, r.bottom)
                kb.paints.fill.color = theme.keyTextColor
                canvas.drawRoundRect(tmpRect, 2f * density, 2f * density, kb.paints.fill)
            }
            canvas.drawText(
                EmojiCatalog.CATEGORIES[i].icon, r.centerX(), emojiPaint.centeredBaseline(r.centerY()), emojiPaint,
            )
        }

        val top = gridTop
        val bottom = gridBottom
        val emojis = currentList()
        val cellW = layout.dockWidth / COLUMNS
        val cellH = cellHeight
        if (scroller.computeScrollOffset()) {
            scrollY = scroller.currY.toFloat()
            kb.postInvalidateOnAnimation()
        }
        scrollY = scrollY.coerceIn(0f, maxScrollY())
        canvas.save()
        canvas.clipRect(layout.dockLeft, top, layout.dockRight, bottom)
        emojiPaint.textSize = 23f * density
        val firstRow = (scrollY / cellH).toInt()
        val lastRow = ((scrollY + bottom - top) / cellH).toInt()
        for (i in firstRow * COLUMNS until min(emojis.size, (lastRow + 1) * COLUMNS)) {
            val cy = top + (i / COLUMNS) * cellH + cellH * 0.5f - scrollY
            val cx = layout.dockLeft + (i % COLUMNS) * cellW + cellW * 0.5f
            canvas.drawText(emojis[i], cx, emojiPaint.centeredBaseline(cy), emojiPaint)
        }
        canvas.restore()

        kb.drawGutterButtons(canvas)
        val cornerR = 7f * density
        for (k in layout.emojiBottomKeys) {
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
                if (dragging) return true
                val prevIdx = event.findPointerIndex(pointerId)
                if (prevIdx >= 0) finishPointer(event, prevIdx)
                // The first finger may have switched mode; the new one then belongs to that keyboard.
                if (kb.mode != KeyboardMode.EMOJI) return kb.onTouchEvent(event)
                beginPointer(event, event.actionIndex)
            }
            MotionEvent.ACTION_MOVE -> {
                val idx = event.findPointerIndex(pointerId)
                if (idx >= 0 && downY in gridTop..gridBottom) {
                    val y = event.getY(idx)
                    // A swipe to the side holds nothing.
                    if (abs(event.getX(idx) - downX) > DRAG_DP * kb.density) kb.mainHandler.removeCallbacks(holdEmoji)
                    if (!dragging && abs(y - downY) > DRAG_DP * kb.density) {
                        dragging = true
                        kb.mainHandler.removeCallbacks(holdEmoji)
                    }
                    if (dragging) {
                        scrollY = (scrollY + lastY - y).coerceIn(0f, maxScrollY())
                        kb.invalidate()
                    }
                    lastY = y
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val idx = event.actionIndex
                if (event.getPointerId(idx) == pointerId) {
                    if (dragging) fling()
                    finishPointer(event, idx)
                }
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
        lastY = downY
        pressedKey = kb.keyLayout.emojiBottomKeys.firstOrNull { it.rect.contains(downX, downY) }
        if (pressedKey != null) kb.listener.onKeyTouchDown()
        if (pressedKey?.action == KeyAction.BACKSPACE) kb.mainHandler.postDelayed(holdDeleteStart, 310L)
        if (!scroller.isFinished) {
            // This finger stops the grid, so it picks nothing.
            scroller.forceFinished(true)
            dragging = downY in gridTop..gridBottom
        } else if (cellIndexAt(downX, downY) in currentList().indices) {
            kb.mainHandler.postDelayed(holdEmoji, HOLD_EMOJI_MS)
        }
        kb.invalidate()
    }

    /** Lets the grid run on after a fast drag. */
    private fun fling() {
        val tracker = velocity ?: return
        val config = ViewConfiguration.get(kb.context)
        tracker.computeCurrentVelocity(1000, config.scaledMaximumFlingVelocity.toFloat())
        val vy = tracker.getYVelocity(pointerId)
        if (abs(vy) < config.scaledMinimumFlingVelocity) return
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
        val wasDragging = dragging
        val wasHoldDeleting = holdDeleting
        endPointer()
        kb.invalidate()
        if (wasDragging || wasHoldDeleting) return

        val x = event.getX(idx)
        val y = event.getY(idx)
        val dx = x - downX
        if (abs(dx) >= kb.prefs.swipeThresholdDp * kb.density && abs(dx) > abs(y - downY) * 1.6f) {
            if (dx < 0f) kb.listener.onSwipeLeftDeleteWord() else kb.listener.onSwipeRightSpace(event.eventTime)
            return
        }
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

    fun selectCategory(index: Int) {
        categoryIndex = index
        if (index == 0) reloadRecents()
        cancelTouch()
        loadCatalog()
        scrollY = 0f
        kb.invalidate()
        kb.accessibility.onContentChanged()
    }

    fun pick(emoji: String) {
        if (!kb.incognito) {
            kb.prefs.recordRecentEmoji(emoji)
            // While the Recent tab is open, keep its order: cells must not move under the thumb.
            if (categoryIndex != 0) reloadRecents()
        }
        kb.listener.onEmojiSelected(emoji)
    }

    companion object {
        const val COLUMNS = 8
        const val HOLD_DELETE_INTERVAL_MS = 65L
        const val HOLD_EMOJI_MS = 300L
        const val DRAG_DP = 10f
    }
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
