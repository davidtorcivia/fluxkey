package dev.fluxkey.ime

import android.graphics.Canvas
import android.graphics.RectF
import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.max

/** The emoji picker: category tabs, a scrolling grid and a bottom row of keys. */
internal class EmojiPanel(private val kb: KeyboardCanvasView) {
    var categoryIndex = 0
        private set
    private var scrollY = 0f
    private var recents: List<String> = kb.prefs.getRecentEmojis()
    private var pressedKey: KeySpec? = null
    private val tmpRect = RectF()

    // The one finger being tracked; another finger landing finishes its tap, as on the letter keys.
    private var pointerId = -1
    private var downX = 0f
    private var downY = 0f
    private var lastY = 0f
    private var dragging = false
    private var holdDeleting = false

    val gridTop: Float get() = kb.topBarPx + KeyboardLayout.EMOJI_TAB_DP * kb.density
    val gridBottom: Float
        get() = kb.height - kb.bottomChinPx() - KeyboardLayout.EMOJI_BOTTOM_DP * kb.density - 4f * kb.density
    private val cellHeight: Float get() = 42f * kb.density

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
        recents = kb.prefs.getRecentEmojis()
    }

    fun onShown() {
        reloadRecents()
        scrollY = 0f
    }

    fun cancelTouch() {
        stopHoldDelete()
        pointerId = -1
        pressedKey = null
        dragging = false
    }

    private fun stopHoldDelete() {
        holdDeleting = false
        kb.mainHandler.removeCallbacks(holdDeleteStart)
        kb.mainHandler.removeCallbacks(holdDeleteRepeat)
    }

    fun currentList(): List<String> =
        if (categoryIndex == 0) recents else EmojiCatalog.CATEGORIES[categoryIndex].emojis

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
        scrollY = scrollY.coerceIn(0f, maxScrollY())
        canvas.save()
        canvas.clipRect(layout.dockLeft, top, layout.dockRight, bottom)
        emojiPaint.textSize = 23f * density
        for (i in emojis.indices) {
            val cy = top + (i / COLUMNS) * cellH + cellH * 0.5f - scrollY
            if (cy < top - cellH || cy > bottom + cellH) continue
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
    }

    fun onTouch(event: MotionEvent): Boolean {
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
                    if (abs(y - downY) > 10f * kb.density) dragging = true
                    if (dragging) {
                        scrollY = (scrollY + lastY - y).coerceIn(0f, maxScrollY())
                        kb.invalidate()
                    }
                    lastY = y
                }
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
        cancelTouch()
        pointerId = event.getPointerId(idx)
        downX = event.getX(idx)
        downY = event.getY(idx)
        lastY = downY
        pressedKey = kb.keyLayout.emojiBottomKeys.firstOrNull { it.rect.contains(downX, downY) }
        if (pressedKey != null) kb.listener.onKeyTouchDown()
        if (pressedKey?.action == KeyAction.BACKSPACE) kb.mainHandler.postDelayed(holdDeleteStart, 310L)
        kb.invalidate()
    }

    private fun finishPointer(event: MotionEvent, idx: Int) {
        val wasDragging = dragging
        val wasHoldDeleting = holdDeleting
        cancelTouch()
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
    }
}
