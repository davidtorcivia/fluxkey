package dev.fluxkey.ime

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.inline.InlineContentView
import kotlin.math.max

/**
 * The row of password manager suggestions above the keys: a close button, the suggestions, which scroll
 * sideways, and pinned ones at the end.
 *
 * Every chip is a surface of another process that floats above this window. Nothing here can see or cover
 * its content, and it ignores the bounds of the scrolling row unless it is clipped to them ([clipChips]).
 */
@TargetApi(Build.VERSION_CODES.R)
internal class InlineSuggestionStrip(context: Context, onClose: () -> Unit) : LinearLayout(context) {
    private val density: Float get() = resources.displayMetrics.density
    private val closeButton = CloseButton(context, onClose)
    private val row = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private val scroller = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        isFocusable = false
        isFillViewport = true
        addView(row, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        setOnScrollChangeListener { _, _, _, _, _ -> clipChips() }
    }
    private val pinnedRow = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private var pillColor = 0
    private var pillEdgeColor = 0

    val heightPx: Int get() = (HEIGHT_DP * density).toInt()
    val isEmpty: Boolean get() = row.childCount == 0 && pinnedRow.childCount == 0

    init {
        orientation = HORIZONTAL
        isFocusable = false
        accessibilityPaneTitle = "Autofill suggestions"
        addView(closeButton, LayoutParams((CLOSE_WIDTH_DP * density).toInt(), LayoutParams.MATCH_PARENT))
        addView(scroller, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        addView(pinnedRow, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
    }

    fun applyTheme(theme: KeyboardTheme) {
        setBackgroundColor(theme.bgColor)
        closeButton.setColors(theme.hintTextColor, theme.keyPressedBgColor)
    }

    /** The colours behind the chips. They have to fit the text colours that were sent with the request. */
    fun setPillColors(theme: KeyboardTheme) {
        pillColor = theme.keyBgColor
        pillEdgeColor = theme.keyEdgeColor
    }

    /** Takes the taps between the chips. Not by being clickable, which would make it a stop for TalkBack. */
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean = true

    /**
     * Shows exactly these chips. Those already there keep their place in the window: taking a surface out
     * and putting it back makes it flash.
     */
    fun setChips(suggestions: List<InlineContentView>, pinned: List<InlineContentView>) {
        val pinnedWidth = pinned.sumOf { it.layoutParams.width + gapPx }
        val pinnedFits = pinnedWidth <= (width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels) * MAX_PINNED_SHARE
        val scrolling = if (pinnedFits) suggestions else suggestions + pinned
        // A late chip joins the others where they are; a new set starts with its best match.
        if (scrolling.none { it.parent === row }) scrollToStart()
        sync(row, scrolling)
        sync(pinnedRow, if (pinnedFits) pinned else emptyList())
    }

    fun clearChips() {
        row.removeAllViews()
        pinnedRow.removeAllViews()
        scrollToStart()
    }

    private fun scrollToStart() {
        scroller.scrollTo(0, 0)
        // Ends a fling, which would go on from where it was.
        scroller.fling(0)
    }

    private val gapPx: Int get() = (GAP_DP * density).toInt()

    private fun sync(parent: LinearLayout, chips: List<InlineContentView>) {
        for (i in parent.childCount - 1 downTo 0) {
            if (parent.getChildAt(i) !in chips) parent.removeViewAt(i)
        }
        chips.forEachIndexed { i, chip ->
            if (parent.getChildAt(i) === chip) return@forEachIndexed
            (chip.parent as? ViewGroup)?.removeView(chip)
            val size = chip.layoutParams
            chip.background = pill()
            parent.addView(chip, i, LayoutParams(size.width, size.height).apply { marginEnd = gapPx })
        }
    }

    private fun pill() = InsetDrawable(
        GradientDrawable().apply {
            setColor(pillColor)
            if (pillEdgeColor != 0) setStroke(density.toInt().coerceAtLeast(1), pillEdgeColor)
            cornerRadius = heightPx.toFloat()
        },
        0, (PILL_INSET_DP * density).toInt(), 0, (PILL_INSET_DP * density).toInt(),
    )

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(heightPx, MeasureSpec.EXACTLY))

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        clipChips()
    }

    /**
     * Clips each chip to the visible part of its row, in the chip's own coordinates. For a chip that is
     * scrolled out this is a rectangle beside it, never an empty one: the system reads that as "no clip".
     */
    private fun clipChips() {
        for (parent in arrayOf(row, pinnedRow)) {
            val window = if (parent === row) scroller else pinnedRow
            val shift = if (parent === row) scroller.scrollX else 0
            for (i in 0 until parent.childCount) {
                val chip = parent.getChildAt(i)
                val left = shift - chip.left
                val clip = Rect(left, -chip.top, left + window.width, window.height - chip.top)
                // Setting it causes a redraw even if nothing changed.
                if (!clip.isEmpty && clip != chip.clipBounds) chip.clipBounds = clip
            }
        }
    }

    @SuppressLint("ViewConstructor")
    private class CloseButton(context: Context, onClose: () -> Unit) : View(context) {
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
        private val pressed = Paint(Paint.ANTI_ALIAS_FLAG)

        init {
            contentDescription = "Hide suggestions"
            setOnClickListener { onClose() }
            isFocusable = false
        }

        fun setColors(icon: Int, pressedColor: Int) {
            stroke.color = icon
            pressed.color = pressedColor
            invalidate()
        }

        override fun drawableStateChanged() {
            super.drawableStateChanged()
            invalidate()
        }

        override fun getAccessibilityClassName(): CharSequence = "android.widget.Button"

        override fun onDraw(canvas: Canvas) {
            val density = resources.displayMetrics.density
            val cx = width * 0.5f
            val cy = height * 0.5f
            if (isPressed) canvas.drawCircle(cx, cy, 15f * density, pressed)
            val arm = 4.5f * density
            stroke.strokeWidth = 1.7f * density
            canvas.drawLine(cx - arm, cy - arm, cx + arm, cy + arm, stroke)
            canvas.drawLine(cx - arm, cy + arm, cx + arm, cy - arm, stroke)
        }
    }

    companion object {
        const val HEIGHT_DP = 44f
        const val CLOSE_WIDTH_DP = 40f
        private const val GAP_DP = 6f
        private const val PILL_INSET_DP = 3f
        private const val MAX_PINNED_SHARE = 0.4f
    }
}

/**
 * Stacks the strip on top of the keyboard. The input window grows upwards, so the keys stay where they are
 * on the screen; while a finger is down the strip still waits, because its touches would jump.
 */
@SuppressLint("ViewConstructor")
@TargetApi(Build.VERSION_CODES.R)
internal class InlineSuggestionHost(
    context: Context,
    private val strip: InlineSuggestionStrip,
    private val keyboard: View,
) : LinearLayout(context) {
    private var touching = false
    private var wantsStrip = !strip.isEmpty
    private var insetLeft = 0
    private var insetRight = 0
    private val applyStrip = Runnable(::applyStripVisibility)

    init {
        orientation = VERTICAL
        isFocusable = false
        (strip.parent as? ViewGroup)?.removeView(strip)
        addView(strip, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(keyboard, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        applyStripVisibility()
    }

    fun showStrip(show: Boolean) {
        wantsStrip = show
        applyStripVisibility()
    }

    /** For a window that is going out of sight, whatever a finger is doing. */
    fun hideStripNow() {
        touching = false
        showStrip(false)
    }

    private fun applyStripVisibility() {
        // A replaced host can still get the end of a touch.
        if (!touching && strip.parent === this) strip.visibility = if (wantsStrip) VISIBLE else GONE
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> touching = true
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touching = false
                post(applyStrip)
            }
        }
        return super.dispatchTouchEvent(event)
    }

    /** A hidden window gets no further touch events, not even a cancel. */
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) touching = false
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        val sides = insets.getInsets(WindowInsets.Type.displayCutout() or WindowInsets.Type.navigationBars())
        if (sides.left != insetLeft || sides.right != insetRight) {
            insetLeft = sides.left
            insetRight = sides.right
            requestLayout()
        }
        return super.onApplyWindowInsets(insets)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (strip.visibility == GONE) return
        // Next to the keys in one-handed mode, and clear of cutouts and side bars. Where the keys are is
        // only known once the keyboard has its size.
        val dock = (keyboard as? KeyboardCanvasView)?.keyLayout
        val left = max(dock?.dockLeft?.toInt() ?: 0, insetLeft)
        val right = max(if (dock == null) 0 else width - dock.dockRight.toInt(), insetRight)
        if (left == strip.paddingLeft && right == strip.paddingRight) return
        strip.setPadding(left, 0, right, 0)
        strip.measure(
            MeasureSpec.makeMeasureSpec(strip.width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(strip.height, MeasureSpec.EXACTLY),
        )
        strip.layout(strip.left, strip.top, strip.right, strip.bottom)
    }
}
