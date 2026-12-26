package dev.fluxkey.ime.keys

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Insets
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import android.view.RoundedCorner
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeProvider
import dev.fluxkey.ime.KeyboardTheme
import dev.fluxkey.ime.Lettering
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** A thin line of words, the line that finds signs, or the page on which speech is written. */
internal enum class BarForm { REST, OPEN, PAGE }

/**
 * All that the keyboard shows while real keys are in use. It is as wide as the screen and lies at its lower edge, and the app
 * ends where it begins.
 *
 * The view has the height of the larger form from the first to the last moment of a change, and what moves is only drawn. So
 * the app moves once and not with every frame.
 */
@SuppressLint("ViewConstructor")
internal class KeysBar(context: Context) : ViewGroup(context) {
    private val density = resources.displayMetrics.density
    private val words = BarWords(density, Lettering.keys(context), Lettering.text(context))
    private val grid = LineGrid(density, Lettering.keys(context), Lettering.text(context))
    private val markShape = MarkShape(density)
    private val ground = Paint()
    private val rim = Paint()
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val accessibility = KeysBarAccessibility(this)

    /** A word or a result was tapped. */
    var onWord: (Int) -> Unit = {}
    var onResult: (Int) -> Unit = {}

    /** The bar was touched where it says nothing, from when until when. */
    var onEmpty: (Long, Long) -> Unit = { _, _ -> }

    /** A screen reader asks for the keyboard on glass. */
    var onKeyboard: () -> Unit = {}

    var mark: KeyMark? = null
        private set
    private var isMarkLocked = false
    private var markSince = 0L

    private var wide = resources.displayMetrics.widthPixels
    private var below = 0
    private var beside = 0
    private var corner = 0

    /** How high the system draws its buttons over the lower corners of a keyboard, with gesture navigation. 0 without them. */
    private var buttons = 0
    private var given = Insets.NONE

    /** How high the view is, and with it what the app has to leave free. */
    var reserved = 0
        private set

    /** How much of it is seen now. It changes with each frame of a move. */
    var edge = 0f
        private set

    /** How much there is of a form, from 0 to 1. */
    private var openness = 0f
    private var pageness = 0f
    private var mover: ValueAnimator? = null
    private var isWaitingForRoom = false

    private val moves get() = isLaidOut && isShown && ValueAnimator.areAnimatorsEnabled()

    var form = BarForm.REST
        set(value) {
            if (field == value) return
            field = value
            pressed = NONE
            change()
            accessibility.onContentChanged()
        }

    /** What is typed is secret, and a screen reader learns nothing of it. */
    var isPrivate = false

    /** What the page shows. It has all of the bar but what the system needs below it. */
    var page: View? = null
        set(value) {
            if (field === value) return
            field?.let(::removeView)
            field = value
            if (value == null) return
            (value.parent as? ViewGroup)?.removeView(value)
            value.visibility = if (form == BarForm.PAGE) VISIBLE else GONE
            addView(value)
        }

    init {
        setWillNotDraw(false)
        isClickable = true
        isFocusable = false
        corner = cornerOfSystem()
        settle()
    }

    fun paint(theme: KeyboardTheme) {
        val colors = BarColors.of(theme)
        ground.color = colors.ground
        rim.color = colors.rim
        markPaint.color = colors.text
        words.paint(colors)
        grid.paint(colors)
        invalidate()
    }

    // ---- What it says ----

    fun show(line: BarLine) {
        if (line == words.line) return
        words.show(line, SystemClock.uptimeMillis(), moves)
        pressed = NONE
        invalidate()
        accessibility.onContentChanged()
    }

    fun show(state: LineState?) {
        // What was there goes down with the bar.
        if (state == null || state == grid.state) return
        grid.show(state, SystemClock.uptimeMillis(), moves && form == BarForm.OPEN)
        invalidate()
        accessibility.onContentChanged()
    }

    fun show(mark: KeyMark?, isLocked: Boolean) {
        if (mark == this.mark && isLocked == isMarkLocked) return
        if (this.mark == null) markSince = if (moves) SystemClock.uptimeMillis() else 0L
        this.mark = mark
        isMarkLocked = isLocked
        invalidate()
    }

    val line: BarLine get() = words.line
    val state: LineState? get() = grid.state.takeIf { form == BarForm.OPEN }

    // ---- Size ----

    private fun bodyOf(form: BarForm): Float = when (form) {
        BarForm.REST -> REST * density
        BarForm.PAGE -> min(PAGE * density, resources.displayMetrics.heightPixels * PAGE_SHARE - under(form)).coerceAtLeast(REST * density)
        BarForm.OPEN -> LineGrid.height(wide.toFloat(), side, density, resources.displayMetrics.heightPixels * OPEN_SHARE - under(form))
    }

    /** What is free below a form. At rest the words are between the buttons of the system. */
    private fun under(form: BarForm) = if (form == BarForm.REST) below else max(below, buttons)

    private fun heightOf(form: BarForm) = (bodyOf(form) + 0.5f).toInt() + under(form)

    /** From the sides of the screen, whose lower corners can be round. */
    private val side get() = max(SIDE * density, clearOfCorner(below + 7f * density) - 4f * density) + beside

    /** The same at rest. */
    private val restSide get() = max(
        max(side, clearOfCorner(below + 9f * density) + beside), if (buttons > below) BUTTON * density + beside else 0f,
    )

    /** How far from the side of the screen something has to stay that ends [above] pixels over its lower edge. */
    private fun clearOfCorner(above: Float): Float {
        val short = corner - min(corner.toFloat(), above)
        return if (short <= 0f) 0f else corner - sqrt(corner * corner - short * short)
    }

    private fun change() {
        mover?.cancel()
        mover = null
        isWaitingForRoom = false
        val target = heightOf(form)
        // Also if it had not even begun to change.
        if (!moves || edge == target.toFloat()) return settle()
        val from = edge
        val openFrom = openness
        val pageFrom = pageness
        val openTo = if (form == BarForm.OPEN) 1f else 0f
        val pageTo = if (form == BarForm.PAGE) 1f else 0f
        if (pageTo > 0f) page?.visibility = VISIBLE
        mover = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = MOVE_MS
            interpolator = BAR_EASE
            addUpdateListener {
                val t = it.animatedFraction
                edge = from + (target - from) * t
                openness = openFrom + (openTo - openFrom) * t
                pageness = pageFrom + (pageTo - pageFrom) * t
                movePage()
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                private var isCancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    isCancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (!isCancelled) settle()
                }
            })
        }
        if (target > reserved) {
            reserved = target
            isWaitingForRoom = true
            requestLayout()
        } else {
            mover?.start()
        }
    }

    /** All is as [form] wants it. */
    private fun settle() {
        mover = null
        isWaitingForRoom = false
        openness = if (form == BarForm.OPEN) 1f else 0f
        pageness = if (form == BarForm.PAGE) 1f else 0f
        if (form != BarForm.OPEN) grid.show(null, 0L, false)
        page?.visibility = if (form == BarForm.PAGE) VISIBLE else GONE
        val target = heightOf(form)
        edge = target.toFloat()
        if (target != reserved) {
            reserved = target
            requestLayout()
        }
        movePage()
        invalidate()
    }

    private fun movePage() {
        val page = page ?: return
        page.translationY = heightOf(BarForm.PAGE) - edge
        page.alpha = pageness
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        wide = MeasureSpec.getSize(widthMeasureSpec)
        readInsets()
        if (mover == null) {
            reserved = heightOf(form)
            edge = reserved.toFloat()
        }
        val high = resolveSize(reserved, heightMeasureSpec)
        setMeasuredDimension(wide, high)
        val body = min(bodyOf(BarForm.PAGE).toInt(), (high - under(BarForm.PAGE)).coerceAtLeast(0))
        page?.measure(
            MeasureSpec.makeMeasureSpec((wide - 2 * beside).coerceAtLeast(0), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(body, MeasureSpec.EXACTLY),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        placeAll()
        page?.let {
            val bottom = height - under(BarForm.PAGE)
            it.layout(beside, bottom - it.measuredHeight, beside + it.measuredWidth, bottom)
            movePage()
        }
        if (isWaitingForRoom) {
            isWaitingForRoom = false
            mover?.start()
        }
    }

    private fun placeAll() {
        // Room for the mark at both ends, or the words would not be in the middle.
        val ends = restSide + MARK_ROOM * density
        val bottom = (height - below).toFloat()
        words.place(min(ends, width * 0.5f), max(width - ends, width * 0.5f), bottom - REST * density, bottom)
        grid.place(width.toFloat(), bodyOf(BarForm.OPEN), side)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        readInsets()
        requestApplyInsets()
    }

    override fun onDetachedFromWindow() {
        mover?.cancel()
        settle()
        accessibility.onDetached()
        super.onDetachedFromWindow()
    }

    /** Not for the page: it has nothing below it that is not its own. */
    override fun dispatchApplyWindowInsets(insets: WindowInsets): WindowInsets {
        val oldBelow = below
        val oldBeside = beside
        val oldCorner = corner
        val oldButtons = buttons
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            given = insets.getInsets(barTypes())
            buttons = insets.getInsets(WindowInsets.Type.captionBar()).bottom
        } else {
            @Suppress("DEPRECATION")
            given = Insets.of(insets.systemWindowInsetLeft, 0, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
        }
        readInsets()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            corner = max(
                insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)?.radius ?: 0,
                insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_RIGHT)?.radius ?: 0,
            )
        }
        if (below != oldBelow || beside != oldBeside || corner != oldCorner || buttons != oldButtons) requestLayout()
        return insets
    }

    /** After a turn, what the system gives to the window is cut to a size that it no longer has. The screen knows better. */
    private fun readInsets() {
        val real = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !isAttachedToWindow) given
        else Insets.max(given, context.getSystemService(WindowManager::class.java).currentWindowMetrics.windowInsets.getInsets(barTypes()))
        below = real.bottom
        beside = max(real.left, real.right)
    }

    private fun barTypes() = WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout()

    /** What the system knew about its corners before apps could ask. */
    @SuppressLint("DiscouragedApi")
    private fun cornerOfSystem(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return 0
        val id = listOf("rounded_corner_radius_bottom", "rounded_corner_radius")
            .map { resources.getIdentifier(it, "dimen", "android") }.firstOrNull { it != 0 && resources.getDimensionPixelSize(it) > 0 }
        return if (id == null) 0 else resources.getDimensionPixelSize(id)
    }

    // ---- Drawing ----

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val top = height - edge
        canvas.drawRect(0f, top, width.toFloat(), height.toFloat(), ground)
        canvas.drawRect(0f, top, width.toFloat(), top + max(1f, 0.5f * density), rim)

        var isMoving = false
        val rest = (1f - 2.5f * max(openness, pageness)).coerceIn(0f, 1f)
        if (rest > 0f) isMoving = words.draw(canvas, now, rest)
        if (openness > 0f && grid.state != null) {
            val isThin = openness < 1f
            if (isThin) canvas.saveLayerAlpha(0f, top, width.toFloat(), height.toFloat(), (openness * 255).toInt())
            canvas.save()
            canvas.translate(0f, top)
            isMoving = grid.draw(canvas, now) || isMoving
            canvas.restore()
            if (isThin) canvas.restore()
        }
        mark?.let {
            val here = min((now - markSince).toFloat() / BarWords.IN_MS, 1f) * (1f - pageness)
            isMoving = here < 1f && pageness == 0f || isMoving
            // It goes up with the bar, to the letters that are typed there.
            val restY = height - below - REST * 0.5f * density
            val openY = top + (LineGrid.TYPED * 0.5f + 1f) * density
            val restX = restSide + MARK_ROOM * 0.35f * density
            val openX = side + LineGrid.START * 0.3f * density
            val alpha = markPaint.color ushr 24
            markPaint.alpha = (alpha * here * MARK_ALPHA).toInt()
            markShape.draw(canvas, it, isMarkLocked, restX + (openX - restX) * openness, restY + (openY - restY) * openness, markPaint)
            markPaint.alpha = alpha
        }
        if (pressed != NONE && cellOf(pressed, box)) {
            box.inset(2f * density, 2f * density)
            canvas.drawRoundRect(box, 9f * density, 9f * density, rim)
        }
        if (isMoving) postInvalidateOnAnimation()
    }

    // ---- Touch ----

    private val box = RectF()
    private var pressed = NONE

    /** The touch began on something, wherever it is now. */
    private var isOnTarget = false
    private var downX = 0f
    private var downY = 0f

    /** The places that can be tapped, also for a screen reader. Results come after [RESULT]. */
    fun targets(): List<Int> = when (form) {
        BarForm.REST -> words.seen.toList()
        BarForm.OPEN -> grid.seen.map { RESULT + it }
        BarForm.PAGE -> emptyList()
    }

    fun cellOf(target: Int, into: RectF): Boolean = when (form) {
        BarForm.REST -> words.cellOf(target, into)
        BarForm.OPEN -> grid.cellOf(target - RESULT, into).also { into.offset(0f, height - edge) }
        BarForm.PAGE -> false
    }

    fun typedRow(into: RectF): Boolean {
        grid.typedRow(into)
        into.offset(0f, height - edge)
        return form == BarForm.OPEN
    }

    fun targetAt(x: Float, y: Float): Int = when (form) {
        BarForm.REST -> if (y >= height - below - REST * density) words.at(x) else NONE
        BarForm.OPEN -> grid.at(x, y - (height - edge)).let { if (it < 0) NONE else RESULT + it }
        BarForm.PAGE -> NONE
    }

    fun take(target: Int) {
        if (target >= RESULT) onResult(target - RESULT) else onWord(target)
    }

    private fun press(target: Int) {
        if (target == pressed) return
        pressed = target
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                press(targetAt(event.x, event.y))
                isOnTarget = pressed != NONE
            }
            MotionEvent.ACTION_MOVE -> if (pressed != NONE && targetAt(event.x, event.y) != pressed) press(NONE)
            MotionEvent.ACTION_UP -> {
                val target = pressed
                press(NONE)
                when {
                    target != NONE -> if (downY < height - below || !hasMoved(event)) take(target)
                    form != BarForm.REST || isOnTarget || hasMoved(event) -> {}
                    targetAt(event.x, event.y) == NONE -> onEmpty(event.downTime, event.eventTime)
                }
            }
            MotionEvent.ACTION_CANCEL -> press(NONE)
        }
        return true
    }

    /** A swipe to another app can start on the bar. */
    private fun hasMoved(event: MotionEvent) =
        hypot(event.x - downX, event.y - downY) > TAP * density

    override fun dispatchHoverEvent(event: MotionEvent): Boolean =
        form != BarForm.PAGE && accessibility.onHover(event) || super.dispatchHoverEvent(event)

    /** The page is a view of its own and speaks for itself. */
    override fun getAccessibilityNodeProvider(): AccessibilityNodeProvider? = if (form == BarForm.PAGE) null else accessibility

    fun announce(text: String) = accessibility.announce(text)

    companion object {
        const val REST = 24f
        const val PAGE = 172f
        const val MOVE_MS = 160L

        /** A thumb that taps rolls less than this. */
        private const val TAP = 10f
        const val NONE = -1
        const val RESULT = 1000

        /** The open line leaves three quarters of the screen to the app. */
        private const val OPEN_SHARE = 0.245f

        /** On a low screen the page gets no more of it than a keyboard on glass does. */
        private const val PAGE_SHARE = 0.46f
        private const val SIDE = 8f

        /** So far from the side of the screen a button of the system ends. */
        private const val BUTTON = 78f
        private const val MARK_ROOM = 20f
        private const val MARK_ALPHA = 0.75f
    }
}
