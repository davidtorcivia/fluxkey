package dev.fluxkey.ime

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import java.text.BreakIterator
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

/** Keyword search strip shown above the letter keys: query on the left, live matches, close button. */
internal class EmojiSearchStrip(private val kb: KeyboardCanvasView) {
    private val query = StringBuilder()
    var results: List<String> = EmojiCatalog.DEFAULT_RECENTS
        private set
    private val barRect = RectF()
    val queryRect = RectF()
    val closeRect = RectF()
    val itemRects = Array(12) { RectF() }
    var itemCount = 0
        private set

    var isActive = false
        private set

    val isQueryEmpty: Boolean get() = query.isEmpty()
    val queryText: String get() = query.toString()
    val topResult: String? get() = results.firstOrNull()

    fun open() {
        isActive = true
        query.clear()
        results = EmojiCatalog.DEFAULT_RECENTS.map(kb.emojiPanel::preferred)
    }

    fun close() {
        isActive = false
        query.clear()
    }

    fun append(c: Char) {
        if (query.length >= 18 || (c == ' ' && query.endsWith(' '))) return
        query.append(c)
        refresh()
    }

    fun deleteLast() {
        if (query.isEmpty()) return
        query.deleteCharAt(query.length - 1)
        refresh()
    }

    fun refresh() {
        results = EmojiCatalog.search(query.toString()).map(kb.emojiPanel::preferred)
        kb.invalidate()
        kb.accessibility.onSearchResults(query.toString(), results)
    }

    /** Handles a finger landing inside the strip. */
    fun onTap(x: Float, y: Float) {
        if (closeRect.contains(x, y)) {
            kb.exitEmojiSearch()
            return
        }
        for (i in 0 until itemCount) {
            if (i < results.size && itemRects[i].contains(x, y)) {
                kb.pickEmojiFromSearch(results[i])
                return
            }
        }
    }

    /** Lays out the close button and as many results as fit. */
    fun place() {
        val density = kb.density
        val layout = kb.keyLayout
        val top = 2f * density
        val pad = 6f * density
        barRect.set(layout.dockLeft + pad, top, layout.dockRight - pad, top + 32f * density)
        closeRect.set(barRect.right - 30f * density, barRect.top, barRect.right, barRect.bottom)
        val itemsLeft = barRect.left + QUERY_WIDTH_DP * density
        queryRect.set(barRect.left, barRect.top, itemsLeft, barRect.bottom)
        val cellW = 34f * density
        val maxItems = ((closeRect.left - itemsLeft) / cellW).toInt().coerceIn(1, itemRects.size)
        itemCount = min(results.size, maxItems)
        for (i in 0 until itemCount) {
            val left = itemsLeft + i * cellW
            itemRects[i].set(left, barRect.top, left + cellW, barRect.bottom)
        }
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
        val qRight = barRect.left + QUERY_WIDTH_DP * density - 4f * density
        canvas.save()
        canvas.clipRect(qLeft, barRect.top, qRight, barRect.bottom)
        paint.textSize = 12.5f * density
        paint.color = if (query.isEmpty()) theme.hintTextColor else theme.keyTextColor
        val label = if (query.isEmpty()) "search..." else query.toString()
        if (paint.measureText(label) > qRight - qLeft) {
            paint.textAlign = Paint.Align.RIGHT
            canvas.drawText(label, qRight, ty, paint)
        } else {
            paint.textAlign = Paint.Align.LEFT
            canvas.drawText(label, qLeft, ty, paint)
        }
        canvas.restore()
        paint.textAlign = Paint.Align.CENTER

        val emojiPaint = kb.paints.emoji
        emojiPaint.textSize = 20f * density
        val ety = emojiPaint.centeredBaseline(barRect.centerY())
        for (i in 0 until itemCount) {
            canvas.drawText(results[i], itemRects[i].centerX(), ety, emojiPaint)
        }
    }

    private companion object {
        const val QUERY_WIDTH_DP = 86f
    }
}
