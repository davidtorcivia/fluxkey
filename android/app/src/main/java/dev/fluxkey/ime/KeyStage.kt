package dev.fluxkey.ime

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator

/**
 * The user's keyboard under a [Camera]. Every screen of the settings is a crop of this one keyboard, and
 * going from one to another moves the camera.
 *
 * The camera is the scale and translation of the keyboard view, and the page colour around the picture
 * is two plain views that slide. A move therefore records, measures and lays out nothing: the drawing
 * commands of the keys are replayed at the size they are seen. There is no layer or bitmap to run out of
 * pixels or to exceed the largest texture, and [KeyboardPreview] draws its lettering as outlines, so no
 * glyph has to be rasterised again for every size it passes through.
 */
@SuppressLint("ViewConstructor")
internal class KeyStage(private val kit: Kit, val preview: KeyboardPreview) : ViewGroup(kit.context) {
    private val camera = Camera()
    private var framing: (KeyStage) -> Frame = { whole() }
    private var target: Frame? = null
    private var from: Frame? = null
    private var hop = false
    private var moved = 1f
    private var animator: ValueAnimator? = null

    private val groundView = View(context)
    private val skyView = View(context)
    private val asideView = View(context)

    /** Part of the stage the camera composes for. The rest is covered by the page colour. */
    var paneWidth = 0
    /** Where the page starts on screens with a crop above it. */
    var horizon = 0f
    var insetTop = 0
    /** Down to here the clock and the way back stay on clear ground when a picture scrolls away under them. */
    var headerBottom = 0

    /** How far the page on top has been scrolled: the picture goes with it. */
    var scroll = 0f
        set(value) {
            if (field == value) return
            field = value
            place()
        }

    /** The picture moved, other than by scrolling. */
    var onMoved: (() -> Unit)? = null

    /** How far the camera has come on its way, 0 to 1. */
    val progress: Float get() = moved

    init {
        addView(preview)
        for (v in listOf(groundView, skyView, asideView)) addView(v)
        kit.painted {
            setBackgroundColor(it.background)
            for (v in listOf(groundView, skyView, asideView)) v.setBackgroundColor(it.background)
        }
    }

    // ---- Framing ----

    val keys: List<KeySpec> get() = preview.keyboard.keyLayout.keys
    /** The pages lie next to the picture, not on it. */
    val beside: Boolean get() = paneWidth < width
    /** Enlargement at which the keyboard is as wide as the pane. */
    val fit: Float get() = paneWidth / preview.measuredWidth.coerceAtLeast(1).toFloat()
    val density: Float = resources.displayMetrics.density

    fun letter(c: Char): KeySpec = keys.firstOrNull { it.action == KeyAction.LETTER && it.label[0] == c } ?: keys.first()

    /** The first of [actions] this layout has a key for. */
    fun key(vararg actions: KeyAction): KeySpec = actions.firstNotNullOfOrNull { a -> keys.firstOrNull { it.action == a } } ?: keys.last()

    /**
     * [scale] times the keyboard, with the keyboard point ([x], [y]) at the stage point ([atX], [atY]). A window
     * without room for the picture asks for nothing or less of it, and from there no camera finds its way.
     */
    fun frame(scale: Float, x: Float, y: Float, atX: Float, atY: Float, ground: Float = Float.MAX_VALUE, sky: Float = 0f, steady: Boolean = false): Frame {
        val seen = if (scale.isFinite()) scale.coerceAtLeast(SMALLEST) else 1f
        return Frame(seen, x + (paneWidth / 2f - atX) / seen, y + (height / 2f - atY) / seen, ground, sky, steady)
    }

    /** The keyboard at its real size, where it really appears. */
    fun whole(): Frame {
        val w = preview.measuredWidth.toFloat().coerceAtLeast(1f)
        return frame(wholeScale(), w / 2, preview.measuredHeight.toFloat(), paneWidth / 2f, height.toFloat())
    }

    private fun wholeScale(): Float =
        ((height - insetTop - (if (beside) 0f else kit.dp(120f))) / preview.measuredHeight.coerceAtLeast(1)).coerceIn(SMALLEST, 1f)

    val wholeHeight: Int get() = (preview.measuredHeight * wholeScale()).toInt()

    /** The outline of the letter or symbol printed on [key], where the keyboard has it. */
    fun outline(key: KeySpec): Path {
        val into = Path()
        preview.keyboard.icons.outline(key, KeyboardRenderer.ICON_DP * density, into)
        if (into.isEmpty) {
            preview.keyboard.renderer.outlineLabel(key, into)
        }
        return into
    }

    /** The room [outline] takes up, or the whole key if nothing is printed on it. */
    fun ink(key: KeySpec) = RectF().also {
        outline(key).computeBounds(it, true)
        if (it.isEmpty) it.set(key.rect)
    }

    // ---- Camera ----

    /** Goes to the frame [at], from wherever the camera is now: a move under way is simply redirected. */
    fun look(at: (KeyStage) -> Frame, animate: Boolean, ms: Long = MOVE_MS) {
        val start = if (width > 0) visible() else null
        val underway = animator != null
        animator?.cancel()
        animator = null
        framing = at
        scroll = 0f
        if (!animate || start == null) {
            from = null
            moved = 1f
            aim()
            return
        }
        from = start
        hop = ms != MOVE_MS
        moved = 0f
        aim()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ms
            // Starting again from a standstill halfway would look like a stumble.
            interpolator = if (underway) EASE_ON else EASE
            addUpdateListener {
                moved = it.animatedFraction
                if (moved >= 1f) {
                    from = null
                    animator = null
                }
                place()
            }
            start()
        }
    }

    val isMoving: Boolean get() = animator != null

    /** Closes faster than the picture moves, so that nothing is seen next to the way back that only half fits. */
    private val covered: Float get() = maxOf(camera.sky, (scroll * 4).coerceIn(0f, headerBottom.toFloat()))

    /** The current picture as a frame of its own, scrolling included. */
    private fun visible() = camera.run { Frame(scale, x, y + scroll / scale, ground - scroll, covered, target?.steady == true) }

    /** The frame the camera shows, or is on its way to. */
    fun destination(): Frame = target ?: framing(this)

    /** Works out where the camera is going. Only for a new picture or a new layout, never on every frame of a move. */
    fun aim() {
        if (width == 0 || preview.measuredWidth == 0) return
        val to = framing(this)
        target = to
        from?.let { camera.plan(it, to, paneWidth.toFloat(), height.toFloat(), clears = !hop && !it.steady && !to.steady) }
        place()
    }

    /** Upper edge of the page colour below the picture, where it is now. */
    val ground: Float get() = groundView.translationY

    /** Runs on every frame of a move. */
    private fun place() {
        val to = target ?: return
        if (from == null) camera.jump(to, height.toFloat()) else camera.travel(moved)
        preview.scaleX = camera.scale
        preview.scaleY = camera.scale
        preview.translationX = paneWidth / 2f - camera.x * camera.scale
        preview.translationY = height / 2f - camera.y * camera.scale - scroll
        groundView.translationY = (camera.ground - scroll).coerceIn(0f, height.toFloat())
        skyView.translationY = covered - height
        onMoved?.invoke()
    }

    /** Presses the key seen at ([x], [y]). */
    fun press(x: Float, y: Float) {
        if (y < groundView.translationY && x < paneWidth) preview.press((x - preview.translationX) / preview.scaleX, (y - preview.translationY) / preview.scaleY)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
        preview.measure(MeasureSpec.makeMeasureSpec(paneWidth, MeasureSpec.EXACTLY), 0)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val h = b - t
        preview.pivotX = 0f
        preview.pivotY = 0f
        preview.layout(0, 0, preview.measuredWidth, preview.measuredHeight)
        groundView.layout(0, 0, w, h)
        skyView.layout(0, 0, w, h)
        asideView.layout(paneWidth, 0, w, h)
    }

    /** The layers of a view this large could exceed the largest texture, and nothing here overlaps anyway. */
    override fun hasOverlappingRendering() = false

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }

    companion object {
        /** From one screen to another. */
        const val MOVE_MS = 430L
        /** Between two places on the same screen. */
        const val HOP_MS = 320L
        /** Enlargement at which there is nothing left to see. */
        private const val SMALLEST = 0.01f
        val EASE = PathInterpolator(0.4f, 0f, 0.1f, 1f)
        private val EASE_ON = PathInterpolator(0.1f, 0.4f, 0.2f, 1f)
    }
}
