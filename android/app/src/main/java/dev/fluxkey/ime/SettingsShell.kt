package dev.fluxkey.ime

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import kotlin.math.max
import kotlin.math.min

/** How a page and the keyboard behind it share the screen. */
internal enum class Pane {
    /** The page starts below the crop, and the two scroll as one surface. */
    OVER,

    /** The crop and the title above it stay; the page scrolls under them. */
    BELOW,

    /** Above the whole keyboard, which sits exactly where the real one appears. */
    ABOVE,
}

/**
 * Lays out the pages over the keyboard. Where there is too little height for both, the keyboard takes
 * the left part of the screen and the pages the right.
 */
@SuppressLint("ViewConstructor")
internal class SettingsShell(private val kit: Kit, val stage: KeyStage) : ViewGroup(kit.context) {
    val pages = Pages(kit.context)

    /** The title next to the way back, above the page. */
    val slot = FrameLayout(kit.context)
    val message = FrameLayout(kit.context)
    val back = kit.backKey()

    var pane = Pane.OVER
    /** Where the page starts, as a share of the height. */
    var horizon = 0.4f

    /** The real keyboard was put away. */
    var onKeyboardClosed: () -> Unit = {}

    /** The page has been scrolled this far. The picture goes with a page that lies on it. */
    fun scrolled(y: Int) {
        stage.scroll = if (pane == Pane.OVER && !beside) y.toFloat() else 0f
    }

    private val bars = Rect()
    private var imeHeight = 0
    private var beside = false

    init {
        addView(stage)
        addView(pages)
        addView(slot)
        addView(back)
        addView(message)
        setOnApplyWindowInsetsListener { _, insets ->
            val wasOpen = imeHeight > 0
            readInsets(insets)
            requestLayout()
            if (wasOpen && imeHeight == 0) onKeyboardClosed()
            insets
        }
    }

    private fun readInsets(insets: WindowInsets) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            bars.set(b.left, b.top, b.right, b.bottom)
            imeHeight = insets.getInsets(WindowInsets.Type.ime()).bottom
        } else {
            @Suppress("DEPRECATION")
            bars.set(insets.stableInsetLeft, insets.stableInsetTop, insets.stableInsetRight, insets.stableInsetBottom)
            @Suppress("DEPRECATION")
            val bottom = insets.systemWindowInsetBottom
            imeHeight = if (bottom > bars.bottom) bottom else 0
        }
    }

    /** Room a page of kind [Pane.OVER] leaves for the crop above its first line. */
    val headroom: Int get() = if (!beside) (stage.horizon.toInt() - pagesTop()).coerceAtLeast(0) else if (back.visibility == VISIBLE) 0 else kit.dp(24)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        beside = w > h && resources.configuration.screenHeightDp < MIN_STACKED_DP
        stage.paneWidth = if (beside) bars.left + min(kit.dp(412), ((w - bars.left - bars.right) * 0.46f).toInt()) else w
        stage.insetTop = bars.top
        stage.horizon = if (beside) h.toFloat() else h * horizon
        stage.headerBottom = pagesTop()
        stage.measure(exactly(w), exactly(h))

        val pageWidth = if (beside) w - stage.paneWidth else w
        slot.measure(exactly(pageWidth - bars.right - (if (beside) 0 else bars.left) - kit.dp(BACK_END + Kit.INSET)), exactly(kit.dp(Kit.HEADER)))
        val docked = pane == Pane.ABOVE && !beside
        val bottom = h - max(imeHeight, if (docked) stage.wholeHeight else 0)
        val pageLeft = w - pageWidth
        val top = pagesTop()
        pages.place.set(pageLeft, top, w, max(top, bottom))
        val below = if (docked || imeHeight > 0) 0 else bars.bottom + kit.dp(20)
        pages.current?.setPadding(if (beside) 0 else bars.left, 0, bars.right, below)
        pages.measure(exactly(w), exactly(h))
        back.measure(exactly(kit.dp(48)), exactly(kit.dp(48)))
        message.measure(exactly(pageWidth), MeasureSpec.makeMeasureSpec(h, MeasureSpec.AT_MOST))
        setMeasuredDimension(w, h)
    }

    /** Below the way back, so that nothing that is scrolled comes under it or under the clock. */
    private fun pagesTop() = when {
        pane == Pane.BELOW && !beside -> stage.horizon.toInt()
        back.visibility == VISIBLE -> bars.top + kit.dp(Kit.HEADER)
        else -> bars.top
    }

    /** Next to the way back a thumb can still scroll the page, or try a key of the picture. */
    private fun isForPage(event: MotionEvent): Boolean {
        val page = pages.current as? PageScroll ?: return false
        return page.takesTouches && pane != Pane.BELOW && event.y < page.top && event.x > back.right
    }

    override fun onInterceptTouchEvent(event: MotionEvent) = event.actionMasked == MotionEvent.ACTION_DOWN && isForPage(event)

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN && !isForPage(event)) return false
        val page = pages.current ?: return false
        event.offsetLocation(-page.left.toFloat(), -page.top.toFloat())
        return page.onTouchEvent(event)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val h = b - t
        stage.layout(0, 0, w, h)
        // Also when the stage itself has not changed: the page may start somewhere else.
        stage.aim()
        val left = if (beside) stage.paneWidth else 0
        pages.layout(0, 0, w, h)
        val slotLeft = (if (beside) left else bars.left) + kit.dp(BACK_END)
        slot.layout(slotLeft, bars.top, slotLeft + slot.measuredWidth, bars.top + slot.measuredHeight)
        val margin = kit.dp(Kit.INSET)
        val x = (if (beside) left else bars.left) + margin
        val y = bars.top + kit.dp(8)
        back.layout(x, y, x + back.measuredWidth, y + back.measuredHeight)
        val messageBottom = pages.place.bottom
        message.layout(left, messageBottom - message.measuredHeight, left + message.measuredWidth, messageBottom)
    }

    /** Below a message: the gesture bar, unless the keyboard is there. */
    val messageInset: Int get() = if (pages.place.bottom < height) 0 else bars.bottom

    /** The way back comes first, as it stands first, and the keyboard after what changes it. */
    override fun addChildrenForAccessibility(outChildren: ArrayList<View>) {
        for (v in listOf(back, slot, message, pages, stage)) if (v.visibility == VISIBLE) {
            if (v.includeForAccessibility()) outChildren.add(v) else v.addChildrenForAccessibility(outChildren)
        }
    }

    private fun View.includeForAccessibility() = isImportantForAccessibility

    private fun exactly(px: Int) = MeasureSpec.makeMeasureSpec(px, MeasureSpec.EXACTLY)

    companion object {
        const val MAX_CONTENT_DP = 560
        /** Where a title next to the way back starts. */
        const val BACK_END = Kit.INSET + 48 + 16
        /** Below this height there is no room for settings above a keyboard. */
        const val MIN_STACKED_DP = 600
        const val FADE_OUT_MS = 90L
        const val FADE_IN_MS = 190L
        /** Into a move of the camera: the new page appears as the picture comes to rest. */
        const val FADE_IN_AFTER_MS = 200L
        /** Into a move: enough of the new page is there to be used. */
        const val USABLE_AFTER_MS = 280L
    }
}

/**
 * The page on screen, and for a moment the one before it. A page that is leaving stays exactly as it was
 * laid out: the new one may start somewhere else and end somewhere else.
 */
internal class Pages(context: Context) : ViewGroup(context) {
    /** Where the [current] page belongs. */
    val place = Rect()
    var current: View? = null
        private set

    init {
        clipChildren = true
    }

    fun show(page: View) {
        current = page
        if (page.parent == null) addView(page) else bringChildToFront(page)
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        current?.measure(
            MeasureSpec.makeMeasureSpec(place.width(), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(place.height(), MeasureSpec.EXACTLY),
        )
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        current?.layout(place.left, place.top, place.right, place.bottom)
    }
}
