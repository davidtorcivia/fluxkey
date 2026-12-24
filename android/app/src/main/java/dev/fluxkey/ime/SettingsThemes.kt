package dev.fluxkey.ime

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.RadioButton
import kotlin.math.max

/**
 * The themes as one enormous letter, cut into bands: the same letter continues from band to band, each
 * in its own colours. The band in use is the tall one. The letter is as large as it can be without
 * touching a name, whichever theme is in use.
 */
@SuppressLint("ViewConstructor")
internal class ThemeBands(private val host: SettingsActivity, private val kit: Kit, private val choose: (Int) -> Unit) : ViewGroup(host) {
    private val order = FluxThemes.SHOWN
    private val low = kit.dp(LOW)
    private val tall = kit.dp(TALL)
    private val stage get() = host.stage

    /** How far each band is open: 1 for the one in use, and always 1 in total. */
    private val open = FloatArray(order.size) { if (order[it] == host.prefs.themeId) 1f else 0f }
    private val openFrom = FloatArray(order.size)
    private var selected = host.prefs.themeId
    private var animator: ValueAnimator? = null

    /** Empty until the keyboard, which it is taken from, has been laid out. */
    private val letter = Path()
    private val letterBounds = RectF()
    private val bands: List<Band>

    /**
     * How much of the bands is there, 0 to 1. They open from the one in use, whose colours are those of
     * the picture underneath, and close again the same way. Nothing is ever blended.
     */
    private var shown = 1f
    private var shownFrom = 1f
    private var leaving = false
    private val window = Rect()

    /** The page these are on, which scrolls them. */
    var page: View? = null
    private val scrolled get() = page?.scrollY ?: 0
    private var spread = false

    /** Where the letter stands, from the upper left corner of the bands. */
    private val place = RectF()
    private var placedFor = 0

    init {
        bands = order.map { Band(host, it) }
        bands.forEach(::addView)
        kit.synced { select(host.prefs.themeId) }
    }

    /** Where the letter stands on a stage [width] wide. */
    fun room(width: Int): RectF {
        solve(width)
        val top = stage.insetTop + kit.dp(TOP).toFloat()
        return RectF(place.left, place.top + top, place.right, top + kit.dp(HEIGHT))
    }

    /** The camera is about to come here, or with [leave] to go away. */
    fun reveal(leave: Boolean, returning: Boolean) {
        if (!leave && !returning) shown = 0f
        shownFrom = shown
        leaving = leave
    }

    /** What the picture shows, whether or not the bands cover it yet. */
    private fun reveal() {
        val s = stage
        if (s.beside || !s.isMoving && !leaving) shown = 1f else {
            val t = s.progress
            // Not before the camera is close, and gone before it is far.
            shown = if (leaving) shownFrom * (1f - t / 0.5f).coerceAtLeast(0f) else shownFrom + (1f - shownFrom) * ((t - 0.35f) / 0.6f).coerceIn(0f, 1f)
        }
        val chosen = order.indexOf(selected)
        for (i in bands.indices) bands[i].name.alpha = if (i == chosen) shown else 1f
        if (shown >= 1f) {
            if (clipBounds != null) clipBounds = null
            return
        }
        val middle = bands[chosen].top0 + heightOf(chosen) / 2
        // The page colour below the picture is on its way too.
        val ground = s.ground - s.insetTop - kit.dp(TOP) - top + scrolled
        window.set(0, (middle * (1f - shown)).toInt(), width, minOf(middle + (height - middle) * shown, ground).toInt())
        if (window.bottom < window.top) window.bottom = window.top
        clipBounds = window
    }

    private fun select(id: Int) {
        for (b in bands) b.isSelected = b.theme == id
        if (id == selected) return
        selected = id
        animator?.cancel()
        if (!Kit.motionAllowed) {
            for (i in open.indices) open[i] = if (order[i] == id) 1f else 0f
            settle()
            return
        }
        open.copyInto(openFrom)
        spread()
        val chosen = order.indexOf(id)
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = OPEN_MS
            interpolator = KeyStage.EASE
            addUpdateListener {
                val t = it.animatedFraction
                for (i in open.indices) open[i] = openFrom[i] + ((if (i == chosen) 1f else 0f) - openFrom[i]) * t
                if (t < 1f) slide() else settle()
            }
            start()
        }
    }

    // ---- Layout ----

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // All open by the same amount in total, so the height never changes and nothing below moves.
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), kit.dp(HEIGHT))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        solve(width)
        if (spread) spread() else settle()
    }

    private fun heightOf(i: Int) = low + (tall - low) * open[i]

    /** Gives every band its own part of the height. */
    private fun settle() {
        spread = false
        var y = 0f
        for (i in bands.indices) {
            val next = if (i == bands.lastIndex) height.toFloat() else y + heightOf(i)
            bands[i].translationY = 0f
            bands[i].layout(0, y.toInt(), width, next.toInt())
            bands[i].top0 = y.toInt().toFloat()
            y = next
        }
        for (b in bands) b.arrange()
        follow()
    }

    /** Lets the bands overlap, so that opening one only slides those after it. */
    private fun spread() {
        spread = true
        for (b in bands) b.layout(0, 0, width, tall)
        slide()
    }

    private fun slide() {
        var y = 0f
        for (i in bands.indices) {
            bands[i].top0 = y
            bands[i].translationY = y
            bands[i].arrange()
            y += heightOf(i)
        }
        follow()
    }

    /** Keeps the letter where the camera has it. */
    private fun follow() {
        // Before the first layout there is no letter yet, and what has no size has no scale.
        if (letterBounds.isEmpty) return
        val s = stage
        val scale: Float
        val x: Float
        val y: Float
        if (s.beside || !s.isMoving) {
            scale = place.width() / letterBounds.width()
            x = place.left
            y = place.top
        } else {
            scale = s.preview.scaleX
            x = s.preview.translationX + letterBounds.left * scale
            y = s.preview.translationY + letterBounds.top * scale + scrolled - s.insetTop - kit.dp(TOP) - top
        }
        for (i in bands.indices) bands[i].letterAt(scale, x, y)
        reveal()
    }

    // ---- The largest letter ----

    internal fun solve(width: Int) {
        if (width == 0 || width == placedFor || stage.keys.isEmpty()) return
        placedFor = width
        if (letter.isEmpty) {
            letter.set(stage.outline(stage.letter('g')))
            letter.computeBounds(letterBounds, true)
            letter.offset(-letterBounds.left, -letterBounds.top)
            for (b in bands) b.letterChanged()
        }
        for (b in bands) b.name.fit(width)
        val aspect = letterBounds.height() / letterBounds.width()
        val edge = leftEdge()
        // It starts where a band does, whichever band is open: a sliver of it would look like a flaw.
        // Only where that leaves no room for a large letter does it start in between, or run further
        // off the side.
        largest(width, aspect, edge, low.toFloat(), 0.72f, 0.45f, BLEED)
            || largest(width, aspect, edge, kit.dp(6f), 0.5f, 0.45f, BLEED)
            || largest(width, aspect, edge, kit.dp(6f), 0.45f, 0.55f, 0.2f)
            || largest(width, aspect, edge, kit.dp(6f), 0.4f, 0.5f, 0.35f)
            || largest(width, aspect, edge, kit.dp(6f), 0.3f, 0.1f, 0.5f)
    }

    /**
     * Puts the letter where it is widest, starting at a multiple of [step], with the share [seen] of its
     * height above the lower edge and the share [bleed] of its width beyond the right one.
     */
    private fun largest(width: Int, aspect: Float, edge: FloatArray, step: Float, seen: Float, least: Float, bleed: Float): Boolean {
        val whole = kit.dp(HEIGHT).toFloat()
        var w = width * 0.92f / (1f - bleed)
        while (w > width * least) {
            val h = w * aspect
            val left = width + w * bleed - w
            var top = 0f
            while (top <= 3 * low) {
                if ((whole - top) / h in seen..0.99f && !grazes(top, h) && clears(edge, left, top, w, h)) {
                    place.set(left, top, left + w, top + h)
                    return true
                }
                top += step
            }
            w -= kit.dp(2f)
        }
        return false
    }

    /** Whether one of the level edges of the letter nearly meets a band, whichever is open. */
    private fun grazes(top: Float, h: Float): Boolean {
        for (share in LEVELS) {
            val at = top + share * h
            for (i in 1..order.size) for (offset in 0..1) {
                // The bands above the open one are where they would be without it.
                val band = i * low + offset * (tall - low)
                if (kotlin.math.abs(at - band) < kit.dp(10f)) return true
            }
        }
        return false
    }

    private fun clears(edge: FloatArray, left: Float, top: Float, w: Float, h: Float): Boolean {
        val gap = kit.dp(GAP.toFloat())
        for (chosen in order.indices) {
            var y = 0f
            for (i in order.indices) {
                val openness = if (i == chosen) 1f else 0f
                val name = bands[i].name
                val middle = y + name.middle(openness)
                val half = name.halfHeight(openness) + gap / 2
                val from = ((middle - half - top) / h * edge.size).toInt()
                val to = ((middle + half - top) / h * edge.size).toInt()
                val right = name.right(openness) + gap
                for (row in from.coerceAtLeast(0)..to.coerceAtMost(edge.lastIndex)) if (left + edge[row] * w < right) return false
                y += if (i == chosen) tall else low
            }
        }
        return true
    }

    /** How far in from its left side the letter starts, from top to bottom, as shares of its width. */
    private fun leftEdge(): FloatArray {
        val edge = FloatArray(96) { 1f }
        val points = letter.approximate(letterBounds.width() / 400f)
        for (p in 3 until points.size - 2 step 3) {
            // A step of no length starts the next contour.
            if (points[p] == points[p - 3]) continue
            for (part in 0..8) {
                val x = points[p - 2] + (points[p + 1] - points[p - 2]) * part / 8
                val y = points[p - 1] + (points[p + 2] - points[p - 1]) * part / 8
                val row = (y / letterBounds.height() * edge.size).toInt().coerceIn(0, edge.lastIndex)
                edge[row] = minOf(edge[row], x / letterBounds.width())
            }
        }
        return edge
    }

    private val moved = ::follow

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        stage.onMoved = moved
    }

    override fun onDetachedFromWindow() {
        // Another page of themes may already be there.
        if (stage.onMoved === moved) stage.onMoved = null
        animator?.cancel()
        if (spread) {
            for (i in open.indices) open[i] = if (order[i] == selected) 1f else 0f
            spread = false
            requestLayout()
        }
        super.onDetachedFromWindow()
    }

    /** One theme: its key colour, its part of the letter, and its name. */
    internal inner class Band(context: Context, val theme: Int) : ViewGroup(context) {
        // What following the system means: one or the other.
        private val halves = (if (theme == FluxThemes.ID_AUTO) listOf(FluxThemes.byId(0), FluxThemes.byId(2)) else listOf(FluxThemes.resolve(context, theme)))
            .map { Half(context, it) }
        val name = Name(context, themeLabel(theme), halves[0].colors.keyTextColor)
        /** Upper edge among the bands. */
        var top0 = 0f

        init {
            halves.forEach(::addView)
            addView(name)
            contentDescription = themeLabel(theme)
            isFocusable = true
            accessibilityDelegate = Role(RadioButton::class.java) { host.prefs.themeId == theme }
            foreground = kit.ripple(Palette.of(halves[0].colors), null, 0)
            setOnClickListener {
                if (host.prefs.themeId != theme) {
                    choose(theme)
                    kit.sync()
                }
            }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            for (h in halves) h.layout(0, 0, r - l, tall)
            name.layout(0, 0, name.boxWidth, name.boxHeight)
        }

        /** Where everything goes for the current opening. */
        fun arrange() {
            val openness = open[order.indexOf(theme)]
            name.show(openness)
            // The name stays on one colour.
            if (halves.size > 1) halves[1].translationX = max(width / 2f, name.right(openness) + kit.dp(GAP))
        }

        fun letterChanged() {
            for (h in halves) h.letterChanged()
        }

        fun letterAt(scale: Float, x: Float, y: Float) {
            for (i in halves.indices) halves[i].letterAt(scale, x - halves[i].translationX, y - top0)
        }
    }

    private inner class Half(context: Context, val colors: KeyboardTheme) : ViewGroup(context) {
        private val part = Shape(context, letter, colors.keyTextColor)

        init {
            setBackgroundColor(colors.keyBgColor)
            part.pivotX = 0f
            part.pivotY = 0f
            addView(part)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) = letterChanged()

        fun letterChanged() {
            part.layout(0, 0, letterBounds.width().toInt() + 2, letterBounds.height().toInt() + 2)
            part.invalidate()
        }

        fun letterAt(scale: Float, x: Float, y: Float) = part.run {
            scaleX = scale
            scaleY = scale
            translationX = x
            translationY = y
        }
    }

    /** The name of a theme, drawn once at its largest and scaled from there. */
    internal inner class Name(context: Context, text: String, color: Int) : ViewGroup(context) {
        private val bounds = RectF()
        private val shape: Shape
        private val margin = kit.dp(Kit.INSET).toFloat()
        private var small = SMALL / LARGE
        private var large = 1f

        init {
            val path = Path()
            Paint().apply {
                typeface = Lettering.keys(context)
                letterSpacing = -0.015f
                textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, LARGE, resources.displayMetrics)
                getTextPath(text, 0, text.length, 0f, 0f, path)
                bounds.set(0f, ascent() * 0.75f, measureText(text), descent())
            }
            path.offset(0f, -bounds.top)
            shape = Shape(context, path, color)
            addView(shape)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }

        val boxWidth get() = bounds.width().toInt() + 2
        val boxHeight get() = bounds.height().toInt() + 2

        /** With very large type the names may take only so much of the [width] from the letter. */
        fun fit(width: Int) {
            large = ((width * 0.64f - margin) / bounds.width()).coerceAtMost(1f)
            small = minOf(SMALL / LARGE, (width * 0.5f - margin) / bounds.width(), large)
        }

        private fun size(openness: Float) = small + (large - small) * openness
        fun right(openness: Float) = margin + bounds.width() * size(openness)
        fun halfHeight(openness: Float) = bounds.height() * size(openness) / 2
        // Most names have no descender, so with the room for one centred they would seem to float.
        fun middle(openness: Float) = max(low * (0.5f + 0.12f * openness) + kit.dp(1.8f) * (1f - openness), (halfHeight(openness) + kit.dp(4)) * openness)

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) = shape.layout(0, 0, r - l, b - t)

        fun show(openness: Float) {
            pivotX = 0f
            pivotY = 0f
            scaleX = size(openness)
            scaleY = size(openness)
            translationX = margin
            translationY = middle(openness) - halfHeight(openness)
        }
    }

    /** A filled outline. Drawn once: size and place are those of the view. */
    private class Shape(context: Context, private val path: Path, color: Int) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }

        override fun onDraw(canvas: Canvas) = canvas.drawPath(path, paint)
        override fun hasOverlappingRendering() = false
    }

    companion object {
        /** Above the first band, below the status bar. */
        const val TOP = Kit.HEADER
        const val LOW = 54
        const val TALL = 132
        val HEIGHT = TALL + (FluxThemes.SHOWN.size - 1) * LOW
        /** Between a name and the letter, in dp. */
        const val GAP = 14
        private const val OPEN_MS = 320L
        /** Text sizes of a name. */
        private const val SMALL = 21f
        private const val LARGE = 34f
        /** Share of the letter beyond the right edge. */
        private const val BLEED = 0.06f
        /** Where the letter has level edges, as shares of its height: under the ear, and the top of the bowl. */
        private val LEVELS = floatArrayOf(0.112f, 0.098f)
    }
}
