package dev.fluxkey.ime.keys

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.view.animation.PathInterpolator
import dev.fluxkey.ime.KeyboardTheme
import dev.fluxkey.ime.quotedShort

/** A theme as the bar uses it. */
internal class BarColors(
    val ground: Int,
    /** The line between the bar and the app. */
    val rim: Int,
    val text: Int,
    val quiet: Int,
    /** Behind the chosen one. */
    val chosen: Int,
    val chosenRim: Int,
) {
    companion object {
        fun of(theme: KeyboardTheme): BarColors {
            val ink = theme.keyTextColor
            // A thin bar belongs to the app above it more than a whole keyboard does.
            val ground = if (theme.isLight) theme.bgColor.mix(Color.WHITE, 0.5f) else theme.bgColor.mix(Color.BLACK, 0.35f)
            return BarColors(
                ground = ground,
                rim = ink.thin(if (theme.isLight) 0.10f else 0.07f),
                text = ink,
                quiet = theme.hintTextColor,
                chosen = when {
                    theme.isLight -> theme.bgColor
                    // Keys that are only an outline have no colour of their own.
                    theme.keyBgColor == theme.bgColor -> theme.keyPressedBgColor
                    else -> theme.keyBgColor
                },
                chosenRim = ink.thin(0.12f),
            )
        }
    }
}

internal fun Int.thin(alpha: Float) = Color.argb((Color.alpha(this) * alpha + 0.5f).toInt(), Color.red(this), Color.green(this), Color.blue(this))

private fun Int.mix(other: Int, share: Float): Int {
    fun part(of: (Int) -> Int) = (of(this) + (of(other) - of(this)) * share + 0.5f).toInt()
    return Color.rgb(part(Color::red), part(Color::green), part(Color::blue))
}

internal val BAR_EASE = PathInterpolator(0.3f, 0f, 0.2f, 1f)

internal fun barType(face: Typeface) = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply { typeface = face }

/** [text] or as much of it as fits into [room]: whole words if it can be, and never half an emoji. */
internal fun Paint.fit(text: String, room: Float): String {
    // Nobody needs to measure a whole page.
    val line = text.quotedShort(LONGEST)
    if (measureText(line) <= room) return line
    val some = breakText(line, true, room - measureText("…"), null)
    return if (some > 0) line.quotedShort(some) else ""
}

private const val LONGEST = 120

/** The soft field behind the chosen one. It slides when another one in the same row is chosen. */
internal class Marker(private val density: Float) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val at = RectF()
    private val from = RectF()
    private val to = RectF()
    private var since = 0L

    fun paint(colors: BarColors) {
        fill.color = colors.chosen
        rim.color = colors.chosenRim
        rim.strokeWidth = RIM * density
    }

    fun hide() = to.setEmpty()

    fun go(target: RectF, now: Long, moves: Boolean) {
        if (target == to) return
        val slides = moves && !to.isEmpty && to.top == target.top
        if (slides) from.set(at) else from.set(target)
        to.set(target)
        since = if (slides) now else 0L
    }

    /** True while it moves. */
    fun draw(canvas: Canvas, now: Long): Boolean {
        if (to.isEmpty) return false
        val t = ((now - since).toFloat() / SLIDE_MS).coerceIn(0f, 1f)
        val eased = BAR_EASE.getInterpolation(t)
        at.set(from.left + (to.left - from.left) * eased, to.top, from.right + (to.right - from.right) * eased, to.bottom)
        val round = minOf(ROUND * density, at.height() * 0.5f)
        canvas.drawRoundRect(at, round, round, fill)
        val half = rim.strokeWidth * 0.5f
        canvas.drawRoundRect(at.left + half, at.top + half, at.right - half, at.bottom - half, round - half, round - half, rim)
        return t < 1f
    }

    private companion object {
        const val SLIDE_MS = 120L
        const val ROUND = 9f
        const val RIM = 0.6f
    }
}

/** Shift or Alt waits for the next key: a triangle or a dot, with a line under it if it is locked. */
internal class MarkShape(private val density: Float) {
    private val path = Path()

    fun draw(canvas: Canvas, mark: KeyMark, isLocked: Boolean, x: Float, y: Float, paint: Paint) {
        val half = SIZE * 0.5f * density
        val up = if (isLocked) (LINE + GAP) * 0.5f * density else 0f
        path.rewind()
        when (mark) {
            KeyMark.SHIFT -> {
                path.moveTo(x - half, y - up + half * 0.85f)
                path.lineTo(x, y - up - half * 0.85f)
                path.lineTo(x + half, y - up + half * 0.85f)
                path.close()
            }
            KeyMark.ALT -> path.addCircle(x, y - up, half * 0.8f, Path.Direction.CW)
        }
        if (isLocked) {
            val top = y - up + half * 0.85f + GAP * density
            path.addRect(x - half, top, x + half, top + LINE * density, Path.Direction.CW)
        }
        canvas.drawPath(path, paint)
    }

    companion object {
        const val SIZE = 7f
        private const val LINE = 1.4f
        private const val GAP = 1.8f
    }
}
