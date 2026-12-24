package dev.fluxkey.ime

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.widget.OverScroller
import java.text.BreakIterator
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Auto-fading pill above the keys: autocorrections, next-word and clipboard chips, undo hints. */
internal class GhostHud(private val kb: KeyboardCanvasView) {
    private var primary = ""
    private var alt = ""
    private var visibleUntilMs = 0L
    val rect = RectF()
    val emojiRect = RectF()

    /** Tappable emoji on the right end of the pill, if any. */
    var emoji: String? = null
        private set

    val isVisible: Boolean get() = primary.isNotEmpty() && SystemClock.uptimeMillis() <= visibleUntilMs

    val spokenText: String get() = KeySpeech.hud(primary, alt)

    /** What fits into [labelRoom], kept because the pill is placed for every frame. */
    private var label = ""
    private var labelRoom = -1f

    private val fadeRunnable = Runnable {
        reset()
        kb.invalidate()
        kb.accessibility.onContentChanged()
    }

    fun show(primaryText: String, altText: String, emojiHint: String?, durationMs: Long) {
        primary = primaryText
        alt = altText
        emoji = emojiHint
        labelRoom = -1f
        visibleUntilMs = SystemClock.uptimeMillis() + durationMs
        kb.mainHandler.removeCallbacks(fadeRunnable)
        kb.mainHandler.postDelayed(fadeRunnable, durationMs)
        kb.invalidate()
    }

    fun clear() {
        kb.mainHandler.removeCallbacks(fadeRunnable)
        reset()
        kb.invalidate()
        kb.accessibility.onContentChanged()
    }

    private fun reset() {
        primary = ""
        alt = ""
        emoji = null
    }

    /** Handles a finger landing at (x, y); true if it hit the pill. */
    fun onTap(x: Float, y: Float): Boolean {
        if (!isVisible) return false
        if (emoji != null && emojiRect.contains(x, y)) {
            tapEmoji()
        } else if (rect.contains(x, y)) {
            kb.listener.onHudPillTap()
        } else {
            return false
        }
        kb.invalidate()
        return true
    }

    fun tapEmoji() {
        kb.listener.onHudEmojiTap(emoji ?: return)
        emoji = null
        kb.invalidate()
    }

    /** Sizes the pill to its text. */
    fun place() {
        val density = kb.density
        val layout = kb.keyLayout
        val paint = kb.paints.hudText
        val pillH = 21f * density
        val top = 2f * density
        paint.textSize = 11.5f * density
        val emojiExtra = if (emoji != null) 34f * density else 0f
        val widest = layout.dockWidth - 20f * density
        val room = widest - 28f * density - emojiExtra
        if (room != labelRoom) {
            labelRoom = room
            label = fit(paint, room)
        }
        val pillW = min(widest, paint.measureText(label) + 28f * density + emojiExtra)
        val cx = (layout.dockLeft + layout.dockRight) * 0.5f
        rect.set(cx - pillW * 0.5f, top, cx + pillW * 0.5f, top + pillH)
        if (emoji != null) emojiRect.set(rect.right - 34f * density, rect.top, rect.right, rect.bottom)
    }

    /** Shortens the text and not the hint behind it, which says what a swipe does now. */
    private fun fit(paint: Paint, room: Float): String {
        val hint = if (alt.isNotEmpty()) "  |  $alt" else ""
        if (paint.measureText(primary + hint) <= room) return primary + hint
        val left = room - paint.measureText("…$hint")
        // A hint that takes all of the pill itself.
        if (left <= 0f) return cut(paint, primary + hint, room - paint.measureText("…"))
        return cut(paint, primary, left) + hint
    }

    private fun cut(paint: Paint, text: String, room: Float) =
        text.cutAt(paint.breakText(text, true, room.coerceAtLeast(0f), null)) + "…"

    fun draw(canvas: Canvas) {
        place()
        val density = kb.density
        val paint = kb.paints.hudText
        canvas.drawRoundRect(rect, rect.height() * 0.5f, rect.height() * 0.5f, kb.paints.hudBackground)

        val ty = paint.centeredBaseline(rect.centerY())
        paint.color = kb.paints.theme.keyTextColor
        val textCenterX = if (emoji != null) rect.centerX() - 15f * density else rect.centerX()
        canvas.drawText(label, textCenterX, ty, paint)

        emoji?.let { em ->
            kb.paints.emoji.textSize = 14f * density
            canvas.drawText(em, emojiRect.centerX(), ty, kb.paints.emoji)
        }
    }
}

/** One short line of a text of any length, for a message that quotes it. */
internal fun String.quotedShort(max: Int = 24): String {
    // A bit more than is shown is enough to look at: this can be a whole page.
    val line = take(max * 4).trim().replace(WHITESPACE, " ")
    if (line.length <= max && length <= max * 4) return line
    val cut = line.cutAt(max)
    val word = if (line.getOrNull(cut.length) == ' ') cut else cut.substringBeforeLast(' ', "")
    // Whole words, unless the last one is most of it, like a link.
    return (if (word.length >= max / 2) word else cut).trimEnd { !it.isLetterOrDigit() && it.code < 0x80 }.ifEmpty { cut } + "…"
}

/** The first [index] characters or a few less: never half an emoji. */
private fun String.cutAt(index: Int): String {
    if (index >= length) return this
    val breaks = BreakIterator.getCharacterInstance().also { it.setText(this) }
    return substring(0, if (breaks.isBoundary(index)) index else breaks.preceding(index).coerceAtLeast(0)).trimEnd()
}

private val WHITESPACE = Regex("\\s+")

/** Popup opened by holding `.`: slide to pick a mark, lift to insert it. `,` sits right above `.`. */
internal class PunctuationFan(private val kb: KeyboardCanvasView) {
    val options = arrayOf("\"", "'", "!", "?", ",")
    private val rect = RectF()
    private val slotRect = RectF()
    private var index = options.lastIndex

    var isOpen = false
        private set

    val selected: String get() = options[index]

    fun open(anchor: RectF) {
        val density = kb.density
        val layout = kb.keyLayout
        isOpen = true
        index = options.lastIndex
        val availW = (layout.dockRight - layout.dockLeft - 8f * density).coerceAtLeast(80f * density)
        val fanW = min(190f * density, availW)
        // Covers the row above it to the last corner.
        val above = layout.keys.filter { it.rect.bottom < anchor.top }.maxByOrNull { it.rect.top }?.rect
        val fanH = max(42f * density, if (above == null) 0f else anchor.top - 6f * density - above.top + 2f * density)
        val minCx = layout.dockLeft + fanW * 0.5f + 4f * density
        val maxCx = (layout.dockRight - fanW * 0.5f - 4f * density).coerceAtLeast(minCx)
        // Right edge over the `.` key, so the default `,` is under the thumb.
        val cx = (anchor.right - fanW * 0.5f).coerceIn(minCx, maxCx)
        val bottom = (anchor.top - 6f * density).coerceAtLeast(fanH + 4f * density)
        rect.set(cx - fanW * 0.5f, bottom - fanH, cx + fanW * 0.5f, bottom)
        kb.listener.onFanTick()
        kb.invalidate()
    }

    fun close() {
        isOpen = false
    }

    fun slideTo(x: Float) {
        val rel = ((x - rect.left) / rect.width().coerceAtLeast(1f)).coerceIn(0f, 0.999f)
        val newIndex = (rel * options.size).toInt().coerceIn(0, options.lastIndex)
        if (newIndex != index) {
            index = newIndex
            kb.listener.onFanTick()
            kb.invalidate()
        }
    }

    fun draw(canvas: Canvas) {
        val density = kb.density
        val text = kb.paints.text
        val theme = kb.paints.theme
        // Opaque: the letters of the keys underneath would get between the marks.
        kb.paints.fill.color = theme.keyPressedBgColor
        canvas.drawRoundRect(rect, 10f * density, 10f * density, kb.paints.fill)
        kb.renderer.drawEdge(canvas, rect)

        val slotW = rect.width() / options.size
        text.textSize = 20f * density
        val ty = text.centeredBaseline(rect.centerY())
        for (i in options.indices) {
            val sx = rect.left + i * slotW
            if (i == index) {
                slotRect.set(sx + 3f * density, rect.top + 3f * density, sx + slotW - 3f * density, rect.bottom - 3f * density)
                kb.paints.fill.color = theme.keyTextColor
                canvas.drawRoundRect(slotRect, 7f * density, 7f * density, kb.paints.fill)
                text.color = theme.keyPressedBgColor
            } else {
                text.color = theme.keyTextColor
            }
            canvas.drawText(options[i], sx + slotW * 0.5f, ty, text)
        }
    }
}

/** Keyword search strip shown above the letter keys: query on the left, a row of matches to drag, close button. */
internal class EmojiSearchStrip(private val kb: KeyboardCanvasView) {
    private val query = StringBuilder()

    /** What the last swipe deleted, until the query changes in another way. */
    private val swiped = StringBuilder()
    var results: List<String> = EmojiCatalog.DEFAULT_RECENTS
        private set
    private val barRect = RectF()
    val queryRect = RectF()
    val closeRect = RectF()

    /** Where the matches are, as many as fit. */
    val listRect = RectF()
    private val cellW: Float get() = CELL_DP * kb.density
    private var scrollX = 0f
    private val scroller = OverScroller(kb.context)

    private var pointerId = -1
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var dragFromX = 0f
    private var dragFrom = 0f
    private var velocity: VelocityTracker? = null

    /** A finger is on the matches or the close button. */
    val isTouched: Boolean get() = pointerId != -1

    /** The finger landed on the close button, so it drags nothing. */
    private val isOnClose: Boolean get() = closeRect.contains(downX, downY)

    var isActive = false
        private set

    val isQueryEmpty: Boolean get() = query.isEmpty()
    val queryText: String get() = query.toString()
    val topResult: String? get() = results.firstOrNull()

    fun open() {
        isActive = true
        query.clear()
        swiped.clear()
        show(EmojiCatalog.DEFAULT_RECENTS)
    }

    fun close() {
        isActive = false
        query.clear()
        swiped.clear()
        cancelTouch()
    }

    fun append(c: Char) {
        if (query.length >= 18 || (c == ' ' && query.endsWith(' '))) return
        query.append(c)
        swiped.clear()
        refresh()
    }

    fun deleteLast() {
        if (query.isEmpty()) return
        query.deleteCharAt(query.length - 1)
        swiped.clear()
        refresh()
    }

    /** A new swipe to the left. Without a query it closes the search, as Backspace does. */
    fun startSwipeDelete() {
        swiped.clear()
        if (query.isNotEmpty()) return deleteWord()
        kb.listener.onSearchDelete()
        kb.exitEmojiSearch()
    }

    /** The last word and the spaces behind it. */
    fun deleteWord() {
        if (query.isEmpty()) return
        var start = query.length
        while (start > 0 && query[start - 1] == ' ') start--
        while (start > 0 && query[start - 1] != ' ') start--
        swiped.insert(0, query, start, query.length)
        query.setLength(start)
        kb.listener.onSearchDelete()
        refresh()
    }

    fun undoSwipeDelete() {
        if (swiped.isEmpty()) return
        query.append(swiped)
        swiped.clear()
        kb.listener.onSearchUndo()
        refresh()
    }

    fun refresh() {
        show(EmojiCatalog.search(query.toString()))
        kb.invalidate()
        kb.accessibility.onSearchResults(query.toString(), results)
    }

    private fun show(emojis: List<String>) {
        results = emojis.map(kb.emojiPanel::preferred)
        scroller.forceFinished(true)
        scrollX = 0f
    }

    private fun maxScrollX(): Float = max(0f, results.size * cellW - listRect.width())

    /** The finger on the strip counts no more. */
    fun cancelTouch() {
        pointerId = -1
        velocity?.recycle()
        velocity = null
        if (dragging) letGo(0f)
        dragging = false
    }

    /** A finger lands beside the query. */
    fun beginTouch(event: MotionEvent, idx: Int) {
        place()
        cancelTouch()
        pointerId = event.getPointerId(idx)
        downX = event.getX(idx)
        downY = event.getY(idx)
        velocity = VelocityTracker.obtain().also { it.addMovement(event) }
        // A finger that stops the row picks nothing.
        if (!scroller.isFinished && listRect.contains(downX, downY)) startDrag(downX)
    }

    /** For every event while [isTouched]. */
    fun onTouch(event: MotionEvent) {
        velocity?.addMovement(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val idx = event.findPointerIndex(pointerId)
                if (idx < 0) return
                val x = event.getX(idx)
                val reach = EmojiPanel.DRAG_DP * kb.density
                if (!dragging && !isOnClose && abs(x - downX) > reach) startDrag(if (x > downX) downX + reach else downX - reach)
                if (!dragging) return
                scrollX = giveWay(dragFrom + dragFromX - x, maxScrollX(), endRoom())
                kb.invalidate()
            }
            // Another finger lands, which ends a tap as on the keys.
            MotionEvent.ACTION_POINTER_DOWN -> if (!dragging) lift(event, event.findPointerIndex(pointerId))
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                if (event.getPointerId(event.actionIndex) == pointerId) lift(event, event.actionIndex)
            }
            MotionEvent.ACTION_CANCEL -> cancelTouch()
        }
    }

    private fun startDrag(fromX: Float) {
        scroller.forceFinished(true)
        dragging = true
        dragFromX = fromX
        dragFrom = pulled(scrollX, maxScrollX(), endRoom())
    }

    private fun endRoom() = listRect.width() * EmojiPanel.END_ROOM

    private fun lift(event: MotionEvent, idx: Int) {
        val wasDragging = dragging
        if (dragging) {
            velocity?.computeCurrentVelocity(1000, ViewConfiguration.get(kb.context).scaledMaximumFlingVelocity.toFloat())
            letGo(velocity?.getXVelocity(pointerId) ?: 0f)
            dragging = false
        }
        cancelTouch()
        if (wasDragging) return
        val x = event.getX(idx)
        val y = event.getY(idx)
        if (closeRect.contains(x, y)) {
            kb.exitEmojiSearch()
        } else if (!isOnClose) {
            results.getOrNull(itemIndexAt(x, y))?.let(kb::pickEmojiFromSearch)
        }
    }

    /** Lets the row run on with the [speed] of the finger, or back from beyond its end. */
    private fun letGo(speed: Float) {
        val end = maxScrollX().toInt()
        if (!scroller.springBack(scrollX.toInt(), 0, 0, end, 0, 0) &&
            abs(speed) >= ViewConfiguration.get(kb.context).scaledMinimumFlingVelocity
        ) {
            scroller.fling(scrollX.toInt(), 0, -speed.toInt(), 0, 0, end, 0, 0, cellW.toInt(), 0)
        }
        kb.invalidate()
    }

    /** Index of the match at (x, y), or -1. May be past the end. */
    fun itemIndexAt(x: Float, y: Float): Int =
        if (listRect.contains(x, y)) floor((x - listRect.left + scrollX) / cellW).toInt() else -1

    /** Visible part of a match, or false if it is out of view. */
    fun itemBounds(index: Int, out: RectF): Boolean {
        val left = listRect.left + index * cellW - scrollX
        out.set(left, listRect.top, left + cellW, listRect.bottom)
        return index in results.indices && out.intersect(listRect)
    }

    fun canScroll(forward: Boolean): Boolean = if (forward) scrollX < maxScrollX() else scrollX > 0f

    /** Scrolls by as many whole matches as fit, starting with one at the left edge. */
    fun scrollPage(forward: Boolean) {
        val step = (listRect.width() / cellW).toInt().coerceAtLeast(1)
        val first = floor(scrollX / cellW) + if (forward) step else -step
        scroller.forceFinished(true)
        scrollX = (first * cellW).coerceIn(0f, maxScrollX())
        kb.invalidate()
    }

    /** Lays out the query, the close button and the room between them. */
    fun place() {
        val density = kb.density
        val layout = kb.keyLayout
        val top = 2f * density
        val pad = 6f * density
        barRect.set(layout.dockLeft + pad, top, layout.dockRight - pad, top + 32f * density)
        closeRect.set(barRect.right - 30f * density, barRect.top, barRect.right, barRect.bottom)
        queryRect.set(barRect.left, barRect.top, barRect.left + QUERY_WIDTH_DP * density, barRect.bottom)
        listRect.set(queryRect.right, barRect.top, closeRect.left, barRect.bottom)
        // There may be room for more of the row than before.
        if (!dragging && scroller.isFinished) scrollX = scrollX.coerceIn(0f, maxScrollX())
    }

    fun draw(canvas: Canvas) {
        place()
        val density = kb.density
        val theme = kb.paints.theme
        val paint = kb.paints.hudText
        canvas.drawRoundRect(barRect, 10f * density, 10f * density, kb.paints.hudBackground)

        paint.textSize = 15f * density
        paint.color = theme.hintTextColor
        val ty = paint.centeredBaseline(barRect.centerY())
        canvas.drawText("×", closeRect.centerX(), ty, paint)

        // The query is clipped, and right-aligned once it overflows, so it never runs into the results.
        kb.icons.drawSearch(canvas, barRect.left + 15f * density, barRect.centerY(), 5.5f * density, theme.hintTextColor)
        val qLeft = barRect.left + 25f * density
        val qRight = queryRect.right - 4f * density
        canvas.save()
        canvas.clipRect(qLeft, barRect.top, qRight, barRect.bottom)
        paint.textSize = 12.5f * density
        paint.color = if (query.isEmpty()) theme.hintTextColor else theme.keyTextColor
        val length = if (query.isEmpty()) HINT.length else query.length
        val label: CharSequence = if (query.isEmpty()) HINT else query
        if (paint.measureText(label, 0, length) > qRight - qLeft) {
            paint.textAlign = Paint.Align.RIGHT
            canvas.drawText(label, 0, length, qRight, ty, paint)
        } else {
            paint.textAlign = Paint.Align.LEFT
            canvas.drawText(label, 0, length, qLeft, ty, paint)
        }
        canvas.restore()
        paint.textAlign = Paint.Align.CENTER

        if (scroller.computeScrollOffset()) {
            scrollX = scroller.currX.toFloat()
            kb.postInvalidateOnAnimation()
        }
        val emojiPaint = kb.paints.emoji
        emojiPaint.textSize = 20f * density
        val ety = emojiPaint.centeredBaseline(barRect.centerY())
        val first = max(0, (scrollX / cellW).toInt())
        val last = min(results.lastIndex, ((scrollX + listRect.width()) / cellW).toInt())
        canvas.save()
        canvas.clipRect(listRect)
        for (i in first..last) {
            canvas.drawText(results[i], listRect.left + (i + 0.5f) * cellW - scrollX, ety, emojiPaint)
        }
        canvas.restore()
    }

    private companion object {
        const val QUERY_WIDTH_DP = 86f
        const val CELL_DP = 34f
        const val HINT = "search..."
    }
}
