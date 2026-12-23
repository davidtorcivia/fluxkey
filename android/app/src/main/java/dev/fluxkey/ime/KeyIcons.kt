package dev.fluxkey.ime

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF

/** Monochrome vector glyphs for the function keys, drawn with reused paints and one reused path. */
internal class KeyIcons {
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val path = Path()
    private val tmpRect = RectF()

    fun setStrokeWidth(px: Float) {
        strokePaint.strokeWidth = px
    }

    /** Draws the glyph for a function key; returns false for keys that show their label instead. */
    fun drawForKey(c: Canvas, k: KeySpec, cx: Float, cy: Float, size: Float, color: Int, shift: ShiftMode): Boolean {
        when (k.action) {
            KeyAction.MODE_EMOJI -> drawSmiley(c, cx, cy, size, color)
            KeyAction.ENTER -> drawEnter(c, k.label, cx, cy, size, color)
            KeyAction.SHIFT -> drawShift(c, cx, cy, size, color, shift)
            KeyAction.BACKSPACE -> drawBackspace(c, cx, cy, size, color)
            else -> return false
        }
        return true
    }

    private fun drawSmiley(c: Canvas, cx: Float, cy: Float, radius: Float, color: Int) {
        strokePaint.color = color
        fillPaint.color = color
        c.drawCircle(cx, cy, radius, strokePaint)
        val eyeOffsetX = radius * 0.34f
        val eyeOffsetY = radius * 0.22f
        val eyeR = radius * 0.12f
        c.drawCircle(cx - eyeOffsetX, cy - eyeOffsetY, eyeR, fillPaint)
        c.drawCircle(cx + eyeOffsetX, cy - eyeOffsetY, eyeR, fillPaint)
        tmpRect.set(cx - radius * 0.48f, cy - radius * 0.35f, cx + radius * 0.48f, cy + radius * 0.50f)
        c.drawArc(tmpRect, 20f, 140f, false, strokePaint)
    }

    fun drawSearch(c: Canvas, cx: Float, cy: Float, radius: Float, color: Int) {
        strokePaint.color = color
        val lensCx = cx - radius * 0.22f
        val lensCy = cy - radius * 0.22f
        val lensR = radius * 0.68f
        c.drawCircle(lensCx, lensCy, lensR, strokePaint)
        val handleStart = lensR * 0.72f
        val handleEnd = radius * 1.15f
        c.drawLine(lensCx + handleStart, lensCy + handleStart, lensCx + handleEnd, lensCy + handleEnd, strokePaint)
    }

    private fun drawEnter(c: Canvas, action: String, cx: Float, cy: Float, s: Float, color: Int) {
        strokePaint.color = color
        fillPaint.color = color
        when (action) {
            "SEARCH" -> drawSearch(c, cx, cy, s * 0.88f, color)
            "DONE" -> {
                path.rewind()
                path.moveTo(cx - s * 0.72f, cy + s * 0.04f)
                path.lineTo(cx - s * 0.16f, cy + s * 0.56f)
                path.lineTo(cx + s * 0.82f, cy - s * 0.52f)
                c.drawPath(path, strokePaint)
            }
            "SEND" -> {
                path.rewind()
                path.moveTo(cx - s * 0.74f, cy - s * 0.60f)
                path.lineTo(cx + s * 0.84f, cy)
                path.lineTo(cx - s * 0.74f, cy + s * 0.60f)
                path.lineTo(cx - s * 0.42f, cy)
                path.close()
                c.drawPath(path, strokePaint)
            }
            "GO" -> {
                c.drawLine(cx - s * 0.78f, cy, cx + s * 0.74f, cy, strokePaint)
                path.rewind()
                path.moveTo(cx + s * 0.24f, cy - s * 0.50f)
                path.lineTo(cx + s * 0.76f, cy)
                path.lineTo(cx + s * 0.24f, cy + s * 0.50f)
                c.drawPath(path, strokePaint)
            }
            "NEXT" -> {
                c.drawLine(cx - s * 0.78f, cy, cx + s * 0.44f, cy, strokePaint)
                path.rewind()
                path.moveTo(cx - s * 0.02f, cy - s * 0.46f)
                path.lineTo(cx + s * 0.46f, cy)
                path.lineTo(cx - s * 0.02f, cy + s * 0.46f)
                c.drawPath(path, strokePaint)
                c.drawLine(cx + s * 0.76f, cy - s * 0.48f, cx + s * 0.76f, cy + s * 0.48f, strokePaint)
            }
            else -> { // RETURN
                traceReturn(path, cx, cy, s)
                c.drawPath(path, strokePaint)
            }
        }
    }

    private fun traceReturn(into: Path, cx: Float, cy: Float, s: Float) {
        into.rewind()
        into.moveTo(cx + s * 0.70f, cy - s * 0.46f)
        into.lineTo(cx + s * 0.70f, cy + s * 0.16f)
        into.lineTo(cx - s * 0.68f, cy + s * 0.16f)
        into.moveTo(cx - s * 0.22f, cy - s * 0.28f)
        into.lineTo(cx - s * 0.70f, cy + s * 0.16f)
        into.lineTo(cx - s * 0.22f, cy + s * 0.60f)
    }

    private fun drawShift(c: Canvas, cx: Float, cy: Float, s: Float, color: Int, shift: ShiftMode) {
        strokePaint.color = color
        fillPaint.color = color
        traceShift(path, cx, if (shift == ShiftMode.CAPS_LOCK) cy - s * 0.12f else cy, s)
        if (shift == ShiftMode.LOWER) {
            c.drawPath(path, strokePaint)
        } else {
            c.drawPath(path, fillPaint)
            if (shift == ShiftMode.CAPS_LOCK) {
                tmpRect.set(cx - s * 0.56f, cy + s * 0.74f, cx + s * 0.56f, cy + s * 0.96f)
                c.drawRoundRect(tmpRect, s * 0.11f, s * 0.11f, fillPaint)
            }
        }
    }

    private fun traceShift(into: Path, cx: Float, cy: Float, s: Float) {
        into.rewind()
        into.moveTo(cx, cy - s * 0.80f)
        into.lineTo(cx - s * 0.82f, cy + s * 0.06f)
        into.lineTo(cx - s * 0.36f, cy + s * 0.06f)
        into.lineTo(cx - s * 0.36f, cy + s * 0.62f)
        into.lineTo(cx + s * 0.36f, cy + s * 0.62f)
        into.lineTo(cx + s * 0.36f, cy + s * 0.06f)
        into.lineTo(cx + s * 0.82f, cy + s * 0.06f)
        into.close()
    }

    /** The contour of the arrow printed on a shift or return key at rest; nothing for other keys. */
    fun outline(k: KeySpec, size: Float, into: Path) {
        when (k.action) {
            KeyAction.SHIFT -> traceShift(path, k.rect.centerX(), k.rect.centerY(), size)
            KeyAction.ENTER -> traceReturn(path, k.rect.centerX(), k.rect.centerY(), size)
            else -> return
        }
        strokePaint.getFillPath(path, into)
    }

    private fun drawBackspace(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        strokePaint.color = color
        path.rewind()
        path.moveTo(cx - s * 0.96f, cy)
        path.lineTo(cx - s * 0.38f, cy - s * 0.62f)
        path.lineTo(cx + s * 0.92f, cy - s * 0.62f)
        path.lineTo(cx + s * 0.92f, cy + s * 0.62f)
        path.lineTo(cx - s * 0.38f, cy + s * 0.62f)
        path.close()
        c.drawPath(path, strokePaint)
        val xr = s * 0.27f
        val xCx = cx + s * 0.24f
        c.drawLine(xCx - xr, cy - xr, xCx + xr, cy + xr, strokePaint)
        c.drawLine(xCx + xr, cy - xr, xCx - xr, cy + xr, strokePaint)
    }

    /** `<->`: leave one-handed mode. */
    fun drawExpand(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        strokePaint.color = color
        c.drawLine(cx - s, cy, cx + s, cy, strokePaint)
        path.rewind()
        path.moveTo(cx - s * 0.45f, cy - s * 0.52f)
        path.lineTo(cx - s, cy)
        path.lineTo(cx - s * 0.45f, cy + s * 0.52f)
        c.drawPath(path, strokePaint)
        path.rewind()
        path.moveTo(cx + s * 0.45f, cy - s * 0.52f)
        path.lineTo(cx + s, cy)
        path.lineTo(cx + s * 0.45f, cy + s * 0.52f)
        c.drawPath(path, strokePaint)
    }

    /** `<` or `>`: move the one-handed keyboard to that side. */
    fun drawChevron(c: Canvas, cx: Float, cy: Float, s: Float, color: Int, pointsLeft: Boolean) {
        val tip = if (pointsLeft) -s * 0.45f else s * 0.45f
        strokePaint.color = color
        path.rewind()
        path.moveTo(cx - tip, cy - s * 0.72f)
        path.lineTo(cx + tip, cy)
        path.lineTo(cx - tip, cy + s * 0.72f)
        c.drawPath(path, strokePaint)
    }

    /** [level] fills it from below, from 0 to 1. The lines get thicker with a [size] above that of the keys. */
    fun drawMicrophone(c: Canvas, cx: Float, cy: Float, size: Float, color: Int, level: Float = 0f) {
        val keyStroke = strokePaint.strokeWidth
        strokePaint.strokeWidth = size * 0.17f
        strokePaint.color = color
        val top = cy - size
        val bottom = cy + size * 0.22f
        val half = size * 0.36f
        tmpRect.set(cx - half, top, cx + half, bottom)
        if (level > 0f) {
            fillPaint.color = color
            c.save()
            c.clipRect(cx - half, bottom - (bottom - top) * level, cx + half, bottom)
            c.drawRoundRect(tmpRect, half, half, fillPaint)
            c.restore()
        }
        c.drawRoundRect(tmpRect, half, half, strokePaint)
        val reach = size * 0.68f
        tmpRect.set(cx - reach, cy - size * 0.78f, cx + reach, cy + size * 0.58f)
        c.drawArc(tmpRect, 0f, 180f, false, strokePaint)
        c.drawLine(cx, tmpRect.bottom, cx, cy + size, strokePaint)
        strokePaint.strokeWidth = keyStroke
    }

    /** A quarter of a circle, from [start] degrees. */
    fun drawArc(c: Canvas, circle: RectF, start: Float, color: Int) {
        strokePaint.color = color
        c.drawArc(circle, start, 90f, false, strokePaint)
    }

    /** Shown on the space bar in fields where nothing is learned. */
    fun drawPadlock(c: Canvas, cx: Float, cy: Float, s: Float, bodyRadius: Float, color: Int) {
        strokePaint.color = color
        tmpRect.set(cx - s * 0.65f, cy - s * 1.10f, cx + s * 0.65f, cy + s * 0.15f)
        c.drawArc(tmpRect, 180f, 180f, false, strokePaint)
        tmpRect.set(cx - s * 0.95f, cy - s * 0.35f, cx + s * 0.95f, cy + s * 0.95f)
        c.drawRoundRect(tmpRect, bodyRadius, bodyRadius, strokePaint)
    }
}
