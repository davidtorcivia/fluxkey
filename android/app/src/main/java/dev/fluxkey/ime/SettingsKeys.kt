package dev.fluxkey.ime

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import dev.fluxkey.ime.keys.HoldLetter
import dev.fluxkey.ime.keys.KeyDevice
import dev.fluxkey.ime.keys.Recorder
import kotlin.math.abs
import kotlin.math.min

/**
 * Whether there are real keys to set up. `Configuration` is not asked: it changes with the light under the keys and
 * with a cover that is closed.
 */
internal fun hasRealKeys(prefs: FluxPrefs): Boolean = prefs.realKeysUsed || InputDevice.getDeviceIds().any { id ->
    InputDevice.getDevice(id)?.isRealKeyboard == true
}

/** This phone has keys of its own. Another keyboard has no swipes, and none of its letters can be held. */
internal fun hasBuiltInKeys(): Boolean = KeyDevice().isBuiltInThere

private val InputDevice.isRealKeyboard: Boolean
    get() = !isVirtual && keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC && supportsSource(InputDevice.SOURCE_KEYBOARD)

/** A key of the Unihertz Titan 2 Elite. */
internal class HardKey(val code: Int, val scan: Int, val label: String, val row: Int, val column: Int, val span: Int = 1) {
    val rect = RectF()
    val path = Path()
    val isLetter get() = code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z

    /** Since when it is down, 0 while it is not. */
    var downAt = 0L
    var upAt = 0L
    var color = 0
    var ink = 0

    companion object {
        /** Ten columns, four rows. The order of Sym, Alt, Fn and the left Shift is an assumption. */
        fun all(): List<HardKey> = letters("QWERTYUIOP", 0, 0, 16) +
            letters("ASDFGHJKL", 1, 0, 30) +
            HardKey(KeyEvent.KEYCODE_DEL, 14, "", 1, 9) +
            HardKey(KeyEvent.KEYCODE_ALT_RIGHT, 100, "alt", 2, 0) +
            letters("ZXCVBNM", 2, 1, 44) +
            HardKey(KeyEvent.KEYCODE_SYM, 253, "sym", 2, 8) +
            HardKey(KeyEvent.KEYCODE_ENTER, 28, "", 2, 9) +
            HardKey(KeyEvent.KEYCODE_SHIFT_LEFT, 42, "", 3, 0) +
            HardKey(FN, 251, "fn", 3, 1) +
            HardKey(KeyEvent.KEYCODE_BACK, 158, "", 3, 2) +
            HardKey(KeyEvent.KEYCODE_HOME, 102, "", 3, 3) +
            HardKey(KeyEvent.KEYCODE_SPACE, 57, "", 3, 4, 4) +
            HardKey(KeyEvent.KEYCODE_APP_SWITCH, 580, "", 3, 8) +
            HardKey(KeyEvent.KEYCODE_SHIFT_RIGHT, 54, "", 3, 9)

        private fun letters(letters: String, row: Int, column: Int, scan: Int) = letters.mapIndexed { i, c ->
            HardKey(KeyEvent.KEYCODE_A + (c - 'A'), scan + i, c.toString(), row, column + i)
        }

        /** What this vendor calls its Fn key. Android has no name for it. */
        const val FN = 403
    }
}

/** The real keys in the colours of the theme. They light up when they are pressed, and a thumb on them leaves a trail. */
@SuppressLint("ViewConstructor")
internal class KeysPicture(private val kit: Kit, private val prefs: FluxPrefs) : View(kit.context) {
    val keys = HardKey.all()

    /** Space the system needs: the gesture bar, and what is left of the pane in landscape. */
    val bars = Rect()

    private val density = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val print = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Lettering.keys(context)
    }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Lettering.text(context)
    }
    private val sign = Paint(small).apply { textAlign = Paint.Align.RIGHT }
    private val icons = KeyIcons().apply { setStrokeWidth(1.6f * density) }
    private val block = RectF()
    private var pitch = 0f
    private var rowHeight = 0f
    private var presses = 0

    /** A hairline where a page lies under the picture. */
    var isOverPage = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /** Keys that are asked for: they have a frame. */
    var asked: (HardKey) -> Boolean = { false }
        set(value) {
            field = value
            invalidate()
        }

    init {
        contentDescription = "Keys"
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        kit.painted {
            setBackgroundColor(it.background)
            invalidate()
        }
    }

    // ---- Size ----

    private fun pitchFor(width: Int) = min((width - bars.left) / COLUMNS.toFloat(), WIDEST * density)
    private fun rowFor(pitch: Float) = (pitch * 0.95f).coerceAtLeast(30 * density)

    /** Without the gesture bar below it. */
    fun heightFor(width: Int): Int = (rowFor(pitchFor(width)) * ROWS + (TOP + BOTTOM) * density).toInt()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, heightFor(w) + bars.bottom)
        place()
    }

    private fun place() {
        pitch = pitchFor(measuredWidth)
        rowHeight = rowFor(pitch)
        val gap = GAP * density / 2
        val left = bars.left + (measuredWidth - bars.left - pitch * COLUMNS) / 2
        val top = TOP * density
        block.set(left, top, left + pitch * COLUMNS, top + rowHeight * ROWS)
        val r = CORNER * density
        val end = END * density
        val round = FloatArray(8)
        for (k in keys) {
            k.rect.set(left + k.column * pitch + gap, top + k.row * rowHeight + gap, left + (k.column + k.span) * pitch - gap, top + (k.row + 1) * rowHeight - gap)
            round.fill(r)
            // The lower corners follow those of the phone.
            if (k.row == ROWS - 1 && k.column == 0) round.fill(end, 6, 8)
            if (k.row == ROWS - 1 && k.column + k.span == COLUMNS) round.fill(end, 4, 6)
            k.path.rewind()
            k.path.addRoundRect(k.rect, round, Path.Direction.CW)
        }
    }

    // ---- Keys ----

    /** The scan code says which key it is, whatever the settings of the phone made of it. */
    fun find(code: Int, scan: Int): HardKey? = keys.firstOrNull { scan != 0 && it.scan == scan } ?: keys.firstOrNull { it.code == code }

    /** Lights up the key of [e]. */
    fun key(e: KeyEvent) {
        val key = find(e.keyCode, e.scanCode) ?: return
        if (e.action != KeyEvent.ACTION_DOWN) release(key) else if (e.repeatCount == 0) press(key)
    }

    private fun press(key: HardKey) {
        val light = kit.palette.isLight
        val pop = ColorPopPalettes.byId(prefs.colorPopId)
        val chameleon = kit.palette.accent
        key.color = kit.palette.toned(ColorPopPalettes.colorAt(pop, (key.rect.centerX() - block.left) / block.width(), ++presses, chameleon, light))
        key.ink = listOf(kit.palette.background, kit.palette.text).maxBy { Palette.contrast(it, key.color) }
        key.downAt = SystemClock.uptimeMillis()
        key.upAt = 0
        invalidate()
    }

    private fun release(key: HardKey) {
        if (key.downAt == 0L || key.upAt != 0L) return
        key.upAt = SystemClock.uptimeMillis()
        invalidate()
    }

    /** Nothing is pressed: what was let go of elsewhere is not reported. */
    fun rest() {
        for (k in keys) k.downAt = 0
        used = 0
        isTouched = false
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) keys.firstOrNull { it.rect.contains(event.x, event.y) }?.let {
            press(it)
            release(it)
        }
        return true
    }

    // ---- The trail ----

    private val xs = FloatArray(TRAIL)
    private val ys = FloatArray(TRAIL)
    private val times = LongArray(TRAIL)
    private var newest = 0
    private var used = 0
    private var isTouched = false
    private var startX = 0f
    private var startY = 0f

    /** The thumb has gone as far as a swipe has to. */
    private var isSwipe = false
    private var measuredBy = -1
    private var minX = 0f
    private var minY = 0f
    private var maxX = SURFACE_X
    private var maxY = SURFACE_Y

    /** Follows a thumb on the surface. */
    fun pad(e: MotionEvent) {
        if (measuredBy != e.deviceId) measure(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> begin(e.getX(0), e.getY(0), e.eventTime)
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until e.historySize) go(e.getHistoricalX(0, i), e.getHistoricalY(0, i), e.getHistoricalEventTime(i))
                go(e.getX(0), e.getY(0), e.eventTime)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> isTouched = false
        }
        invalidate()
    }

    private fun measure(e: MotionEvent) {
        measuredBy = e.deviceId
        val x = e.device?.getMotionRange(MotionEvent.AXIS_X, e.source)
        val y = e.device?.getMotionRange(MotionEvent.AXIS_Y, e.source)
        if (x == null || y == null || x.range <= 0f || y.range <= 0f) return
        minX = x.min
        maxX = x.max
        minY = y.min
        maxY = y.max
    }

    private fun begin(x: Float, y: Float, at: Long) {
        used = 0
        isTouched = true
        isSwipe = false
        startX = x
        startY = y
        add(x, y, at)
    }

    private fun go(x: Float, y: Float, at: Long) {
        // A contact can start without saying so, and after a key it goes on somewhere else.
        if (!isTouched || at - times[newest] > BREAK_MS) return begin(x, y, at)
        val percent = prefs.keySwipePercent / 100f
        if (abs(x - startX) >= SWIPE_X * percent * (maxX - minX) || abs(y - startY) >= SWIPE_Y * percent * (maxY - minY)) isSwipe = true
        add(x, y, at)
    }

    private fun add(x: Float, y: Float, at: Long) {
        newest = (newest + 1) % TRAIL
        xs[newest] = x
        ys[newest] = y
        times[newest] = at
        if (used < TRAIL) used++
    }

    private fun onBlockX(x: Float) = block.left + ((x - minX) / (maxX - minX)).coerceIn(0f, 1f) * block.width()
    private fun onBlockY(y: Float) = block.top + ((y - minY) / (maxY - minY)).coerceIn(0f, 1f) * block.height()

    /** True while it is still getting shorter. */
    private fun drawTrail(canvas: Canvas, now: Long): Boolean {
        if (used == 0) return false
        val p = kit.palette
        stroke.color = if (isSwipe) p.text else p.secondary
        val width = THUMB * density
        var alive = false
        var at = newest
        for (i in 1 until used) {
            val before = (at + TRAIL - 1) % TRAIL
            // It gets thinner towards its end, like ink. Fading would show where the pieces meet.
            val left = 1f - (now - times[at]) / TAIL_MS
            if (left <= 0f) break
            alive = true
            stroke.strokeWidth = width * left
            canvas.drawLine(onBlockX(xs[before]), onBlockY(ys[before]), onBlockX(xs[at]), onBlockY(ys[at]), stroke)
            at = before
        }
        if (isTouched) {
            fill.color = stroke.color
            canvas.drawCircle(onBlockX(xs[newest]), onBlockY(ys[newest]), width * 0.8f, fill)
        } else if (!alive) used = 0
        return alive
    }

    // ---- How far a swipe goes ----

    private var shownPercent = 0

    /** A line as long as the shortest swipe is, instead of the letters below it. 0 takes it away. */
    fun showSwipe(percent: Int) {
        shownPercent = percent
        invalidate()
    }

    private fun swipeEnd() = MEASURE_FROM * pitch + SWIPE_X * COLUMNS * pitch * shownPercent / 100f

    private fun drawSwipe(canvas: Canvas) {
        val y = block.top + 1.5f * rowHeight
        val from = block.left + MEASURE_FROM * pitch
        val to = block.left + swipeEnd()
        fill.color = kit.palette.text
        canvas.drawCircle(from, y, 5 * density, fill)
        stroke.color = kit.palette.text
        stroke.strokeWidth = 3.5f * density
        canvas.drawLine(from, y, to, y, stroke)
        val head = 7 * density
        canvas.drawLine(to - head, y - head, to, y, stroke)
        canvas.drawLine(to - head, y + head, to, y, stroke)
    }

    /** The line runs over what is printed on [k]. */
    private fun isUnderLine(k: HardKey) = shownPercent > 0 && k.row == 1 &&
        k.column < (swipeEnd() + 6 * density) / pitch - 0.25f && k.column + 0.75f > MEASURE_FROM

    // ---- Drawing ----

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val p = kit.palette
        var moving = false
        if (isOverPage) {
            fill.color = p.outline.withAlpha(0.5f)
            canvas.drawRect(0f, 0f, width.toFloat(), density, fill)
        }
        for (i in keys.indices) if (drawKey(canvas, keys[i], p, now)) moving = true
        if (shownPercent > 0) drawSwipe(canvas)
        if (drawTrail(canvas, now)) moving = true
        if (moving) postInvalidateOnAnimation()
    }

    /** True while the light is still going out. */
    private fun drawKey(canvas: Canvas, k: HardKey, p: Palette, now: Long): Boolean {
        val theme = p.theme
        val cap = if (k.isLetter) theme.keyBgColor else theme.specialKeyBgColor
        val lit = when {
            k.downAt == 0L -> 0f
            k.upAt == 0L -> 1f
            else -> (1f - (now - maxOf(k.upAt, k.downAt + LIT_MS)).coerceAtLeast(0) / FADE_MS).coerceAtLeast(0f)
        }
        if (lit == 0f) k.downAt = 0
        fill.color = Palette.blend(cap, k.color, lit)
        canvas.drawPath(k.path, fill)
        if (theme.keyEdgeColor != 0 && lit < 1f) edge(canvas, k, theme.keyEdgeColor, 1f)
        if (asked(k)) edge(canvas, k, p.text, 2f)
        if (!isUnderLine(k)) drawPrint(canvas, k, Palette.blend(p.text, k.ink, lit), Palette.blend(theme.hintTextColor, k.ink, lit))
        return lit > 0f && k.upAt != 0L
    }

    private fun edge(canvas: Canvas, k: HardKey, color: Int, width: Float) {
        canvas.save()
        canvas.clipPath(k.path)
        stroke.color = color
        // Half of it is outside.
        stroke.strokeWidth = 2 * width * density
        canvas.drawPath(k.path, stroke)
        canvas.restore()
    }

    private fun drawPrint(canvas: Canvas, k: HardKey, color: Int, signColor: Int) {
        val x = k.rect.centerX()
        val y = k.rect.centerY()
        val size = min(pitch, rowHeight) / 42f
        when (k.code) {
            KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> icons.drawForKey(canvas, SHIFT, x, y, 8 * size, color, ShiftMode.LOWER)
            KeyEvent.KEYCODE_DEL -> icons.drawForKey(canvas, BACKSPACE, x, y, 8 * size, color, ShiftMode.LOWER)
            KeyEvent.KEYCODE_ENTER -> icons.drawForKey(canvas, ENTER, x, y, 8 * size, color, ShiftMode.LOWER)
            KeyEvent.KEYCODE_BACK -> icons.drawChevron(canvas, x, y, 6 * size, signColor, pointsLeft = true)
            KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_APP_SWITCH -> {
                stroke.color = signColor
                stroke.strokeWidth = 1.6f * density
                val r = 5 * size
                if (k.code == KeyEvent.KEYCODE_HOME) canvas.drawCircle(x, y, r, stroke)
                else canvas.drawRoundRect(x - r, y - r, x + r, y + r, 1.5f * size, 1.5f * size, stroke)
            }
            KeyEvent.KEYCODE_SPACE -> {
                fill.color = signColor.withAlpha(0.47f)
                val half = k.rect.width() * 0.14f
                canvas.drawRoundRect(x - half, y - 1.25f * density, x + half, y + 1.25f * density, density, density, fill)
            }
            else -> if (!k.isLetter) {
                small.textSize = 12.5f * size
                small.color = color
                canvas.drawText(k.label, x, small.centeredBaseline(y), small)
            } else {
                print.textSize = 19 * size
                print.color = color
                canvas.drawText(k.label, x, print.centeredBaseline(y + 3 * size), print)
                sign.textSize = 10.5f * size
                sign.color = signColor
                canvas.drawText(signOf(k), k.rect.right - 4 * size, k.rect.top + 12 * size, sign)
            }
        }
    }

    // ---- What is printed ----

    private var signs = signsNow()

    /** What the keyboard writes with Alt. */
    fun readSigns() {
        signs = signsNow()
        invalidate()
    }

    private fun signsNow(): Map<Int, String> {
        val devices = InputDevice.getDeviceIds().toList().mapNotNull(InputDevice::getDevice).filter { it.isRealKeyboard }
        val device = devices.firstOrNull { !it.isExternal } ?: devices.firstOrNull()
        val reader = KeyDevice()
        return keys.filter { it.isLetter }.associate { k ->
            // Keys that belong to no device are those of the phone.
            val sign = reader.read(KeyEvent(0L, 0L, KeyEvent.ACTION_UP, k.code, 0, 0, device?.id ?: 0, k.scan)).alt
            k.code to if (sign > ' '.code) String(Character.toChars(sign)) else ""
        }
    }

    fun signOf(k: HardKey): String = signs[k.code].orEmpty()

    companion object {
        private const val COLUMNS = 10
        private const val ROWS = 4
        /** Widest column, in dp: on a tablet the keys do not get larger than keys. */
        private const val WIDEST = 56
        private const val TOP = 10
        private const val BOTTOM = 8
        private const val GAP = 2.5f
        private const val CORNER = 5
        private const val END = 16

        /** The surface of the Elite, for one that does not say how large it is. */
        private const val SURFACE_X = 1079f
        private const val SURFACE_Y = 599f

        /** The usual swipe, as a share of the surface. */
        const val SWIPE_X = 0.185f
        const val SWIPE_Y = 0.27f

        private const val TRAIL = 128
        private const val THUMB = 7
        private const val TAIL_MS = 380f
        /** Longer silence is another contact. */
        private const val BREAK_MS = 150
        /** A short press can still be seen. */
        private const val LIT_MS = 60
        private const val FADE_MS = 210f

        /** The column where the line for the length of a swipe starts. */
        private const val MEASURE_FROM = 2.5f

        private val SHIFT = KeySpec("", "", KeyAction.SHIFT, 1f)
        private val BACKSPACE = KeySpec("", "", KeyAction.BACKSPACE, 1f)
        private val ENTER = KeySpec("", "", KeyAction.ENTER, 1f)
    }
}

/** The settings, and at the lower edge of their picture what a page puts there: right above the real keys. */
@SuppressLint("ViewConstructor")
internal class Quay(private val shell: SettingsShell, private val stage: KeyStage) : ViewGroup(stage.context) {
    val slot = FrameLayout(context)
    private val bars = Rect()
    private val moved = ::follow

    init {
        addView(shell)
        addView(slot)
        slot.setOnHierarchyChangeListener(object : OnHierarchyChangeListener {
            override fun onChildViewAdded(parent: View, child: View) {
                stage.onMoved = moved
            }

            override fun onChildViewRemoved(parent: View, child: View) {
                // Another page may already listen.
                if (stage.onMoved === moved) stage.onMoved = null
            }
        })
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            bars.set(b.left, b.top, b.right, b.bottom)
        } else {
            @Suppress("DEPRECATION")
            bars.set(insets.stableInsetLeft, insets.stableInsetTop, insets.stableInsetRight, insets.stableInsetBottom)
        }
        requestLayout()
        return insets
    }

    private fun picture() = slot.getChildAt(0) as? KeysPicture

    /** How much of a page that ends at the lower edge of the screen [KeysPicture] covers, besides the gesture bar. */
    fun covers(picture: KeysPicture): Int = if (stage.beside) 0 else fit(picture).heightFor(stage.paneWidth)

    /** The height of [picture] at the lower edge of the screen. */
    fun heightOf(picture: KeysPicture): Int = fit(picture).heightFor(stage.paneWidth) + bars.bottom

    private fun fit(picture: KeysPicture) = picture.apply {
        val left = if (stage.beside) this@Quay.bars.left else 0
        if (bars.left == left && bars.bottom == this@Quay.bars.bottom) return@apply
        bars.set(left, 0, 0, this@Quay.bars.bottom)
        requestLayout()
    }

    /** The real keys lie below those on glass, so they come and go with the lower edge of these. */
    private fun follow() {
        slot.translationY = if (stage.isMoving) stage.preview.run { translationY + stage.scroll + height * scaleY - slot.top } else 0f
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // First, as it decides how wide the pane is.
        shell.measure(widthMeasureSpec, heightMeasureSpec)
        picture()?.let(::fit)
        slot.measure(MeasureSpec.makeMeasureSpec(stage.paneWidth, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(heightMeasureSpec), MeasureSpec.AT_MOST))
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        shell.layout(0, 0, r - l, b - t)
        slot.layout(0, b - t - slot.measuredHeight, slot.measuredWidth, b - t)
        follow()
    }
}

/** One key, and what is on it: filled when it is the chosen one. */
private class KeyTile(private val kit: Kit, private val palette: Palette, private val label: () -> String) : FlatDrawable() {
    init {
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = Lettering.keys(kit.context)
        paint.textSize = kit.dp(24f)
    }

    override fun draw(canvas: Canvas) {
        val chosen = has(android.R.attr.state_checked)
        val b = bounds
        paint.color = if (chosen) palette.text else palette.surface
        canvas.drawRoundRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), kit.dp(Kit.KEY.toFloat()), kit.dp(Kit.KEY.toFloat()), paint)
        paint.color = if (chosen) palette.background else palette.text
        canvas.drawText(label(), b.exactCenterX(), paint.centeredBaseline(b.exactCenterY()), paint)
    }
}

/** `KEYCODE_CTRL_LEFT` is Left ctrl. A key that Android has no name for is a number. */
internal fun keyName(constant: String): String {
    val words = constant.removePrefix("KEYCODE_").lowercase().split('_')
    return if (words.first().toIntOrNull() != null) "Key $constant" else words.reversed().joinToString(" ").replaceFirstChar(Char::uppercase)
}

/** What real keys do, above a picture of them if they belong to the phone. */
internal class KeysPage(host: SettingsActivity) : Page(host, "Keys") {
    private val isBuiltIn = hasBuiltInKeys()
    private val picture = KeysPicture(kit, prefs)
    override val dock: View? get() = picture.takeIf { isBuiltIn }

    /** The camera goes on down to where the keyboard on glass ends. It has left the picture when the real one is there. */
    override val crop: (KeyStage) -> Frame = { s ->
        val keyboard = s.whole()
        val top = s.height - (if (isBuiltIn) host.quay.heightOf(picture) else 0).toFloat()
        s.frame(keyboard.scale, keyboard.x, s.preview.measuredHeight.toFloat(), s.paneWidth / 2f, top, sky = top)
    }

    override val slot = kit.titleBesideBack(title)
    private val settings = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }

    /** The three keys show what becomes of this one. It is the letter pressed last. */
    private var sample = picture.keys.first { it.label == "B" }
    private val held = kit.choice(HoldLetter.entries.map { it.ordinal to nameOf(it) }, { prefs.holdLetter.ordinal }, { KeyTile(kit, kit.palette) { heldLabel(it) } }) {
        prefs.holdLetter = HoldLetter.entries[it]
        kit.sync()
    }

    private var waitsForSym = false
    private val sym = kit.row("Sym key") { waitForSym(!waitsForSym) }

    private val hideSwipe = Runnable { picture.showSwipe(0) }
    private val swipe = kit.slider("Swipe length", 60..140, 100, { prefs.keySwipePercent }, say = { if (it < 85) "Short" else if (it <= 115) "Medium" else "Long" }) {
        prefs.keySwipePercent = it
        picture.showSwipe(it)
        picture.removeCallbacks(hideSwipe)
        picture.postDelayed(hideSwipe, 1200)
    }

    private val record = kit.row("Record 20 sentences") { record() }
    private val saveRecord = kit.row("Save recording") { host.pickRecording() }
    private val deleteRecord = kit.row("Delete recording") { deleteRecording() }

    private val sentence = kit.text(Kit.LARGE, medium = true, color = Palette::secondary).apply {
        letterSpacing = -0.015f
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setPadding(kit.dp(Kit.INSET), kit.dp(12), kit.dp(Kit.INSET), kit.dp(12))
    }
    private val done = kit.primary("Done") { stop() }
    private val recording = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        addView(sentence, LinearLayout.LayoutParams(Kit.MATCH, Kit.WRAP))
        addView(done, LinearLayout.LayoutParams(Kit.MATCH, Kit.WRAP).apply { setMargins(kit.dp(Kit.INSET), kit.dp(8), kit.dp(Kit.INSET), 0) })
    }

    /** What the picture covers can be scrolled out from under it. */
    private val room = object : View(host) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), if (isBuiltIn) host.quay.covers(picture) else 0)
    }

    /** The picture does not fade: it has to be out of sight first. */
    override val leavesFor = 230L

    init {
        Recorder.endIfLeft()
        add(settings)
        add(recording)
        add(room)

        val holds = kit.row("Hold a letter")
        if (isBuiltIn) {
            settings.addView(holds)
            settings.addView(held, LinearLayout.LayoutParams(Kit.MATCH, kit.dp(56)).apply { setMargins(kit.dp(Kit.INSET), 0, kit.dp(Kit.INSET), kit.dp(10)) })
        }
        for (v in if (isBuiltIn) listOf(sym, swipe, record, saveRecord, deleteRecord) else listOf(sym)) settings.addView(v)
        kit.synced {
            holds.value(nameOf(prefs.holdLetter))
            sym.value(if (waitsForSym) "Press it" else symName())
            swipe.visibility = visible(prefs.keySurfaceSeen)
            val saved = Recorder.exists(host) && !isDeleting
            record.visibility = visible(!saved)
            saveRecord.visibility = visible(saved)
            deleteRecord.visibility = visible(saved)
            showRecording()
        }
        kit.painted { showSentence() }
        view.setOnScrollChangeListener { _, _, _, _, _ -> picture.isOverPage = overPage() }
        view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> picture.isOverPage = overPage() }
    }

    private fun overPage() = !host.stage.beside && view.canScrollVertically(1)

    private fun nameOf(what: HoldLetter) = when (what) {
        HoldLetter.CAPITAL -> "Capital"
        HoldLetter.SIGN -> "Printed sign"
        HoldLetter.NOTHING -> "Nothing"
    }

    private fun heldLabel(what: Int) = when (HoldLetter.entries[what]) {
        HoldLetter.CAPITAL -> sample.label
        HoldLetter.SIGN -> picture.signOf(sample)
        HoldLetter.NOTHING -> sample.label.lowercase()
    }

    // ---- What the keys say ----

    override fun onKey(event: KeyEvent): Boolean {
        val code = event.keyCode
        val isDown = event.action == KeyEvent.ACTION_DOWN
        val first = isDown && event.repeatCount == 0
        if (isBuiltIn) picture.key(event)
        if (first) picture.find(code, event.scanCode)?.let(::show)
        val recorder = Recorder.current
        if (recorder != null) {
            recorder.key(event, SystemClock.uptimeMillis())
            showRecording()
            return code !in SYSTEM
        }
        if (waitsForSym && first && canBeSym(event)) {
            prefs.setSymKey(code, event.scanCode)
            waitForSym(false)
            return true
        }
        // A key that is only tried out does not scroll the page. On a control it does what it always does.
        return view.isFocused && (event.getUnicodeChar(0) != 0 || code == KeyEvent.KEYCODE_DEL) && code != KeyEvent.KEYCODE_TAB
    }

    private fun show(key: HardKey) {
        if (!key.isLetter || key === sample || picture.signOf(key).isEmpty()) return
        sample = key
        for (i in 0 until held.childCount) held.getChildAt(i).invalidate()
    }

    override fun onPad(event: MotionEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_TOUCHPAD)) {
            Recorder.current?.pad(event)
            return false
        }
        picture.pad(event)
        Recorder.current?.pad(event)
        if (!prefs.keySurfaceSeen) {
            prefs.keySurfaceSeen = true
            kit.sync()
        }
        return true
    }

    override fun onFocus(isHere: Boolean) {
        if (isHere && Recorder.current != null) {
            Recorder.endIfLeft()
            if (Recorder.current == null) end()
        }
        Recorder.current?.focus(isHere, SystemClock.uptimeMillis())
        if (!isHere) picture.rest()
    }

    // ---- The Sym key ----

    private fun waitForSym(on: Boolean) {
        waitsForSym = on
        if (on) view.requestFocus()
        picture.asked = if (on) { k -> k === symKey() } else { _ -> false }
        kit.sync()
    }

    private fun symKey(): HardKey? = if (prefs.symKeyCode == 0) picture.keys.first { it.code == KeyEvent.KEYCODE_SYM } else picture.find(prefs.symKeyCode, prefs.symKeyScan)

    private fun symName(): String {
        val code = prefs.symKeyCode
        return when (prefs.symKeyScan) {
            FN_SCAN -> "Fn"
            SYM_SCAN -> "Sym"
            else -> when (code) {
                0 -> if (isBuiltIn) "Sym" else "Right Alt"
                KeyEvent.KEYCODE_ALT_RIGHT -> "Right Alt"
                KeyEvent.KEYCODE_SYM -> "Sym"
                HardKey.FN, KeyEvent.KEYCODE_FUNCTION -> "Fn"
                else -> keyName(KeyEvent.keyCodeToString(code))
            }
        }
    }

    /** Not a key that writes, moves or belongs to the system, nor the Alt that the printed signs need. */
    private fun canBeSym(e: KeyEvent): Boolean = e.getUnicodeChar(0) == 0 && !e.isSystem && e.keyCode !in SYSTEM && when (e.keyCode) {
        KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_TAB,
        KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT,
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> false
        KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> e.device?.isExternal == true
        else -> true
    }

    // ---- Recording ----

    private var isDeleting = false

    private fun record() {
        if (!host.isShowing(this)) return
        waitForSym(false)
        // Or it would delete this recording instead of the old one.
        host.hideMessage()
        Recorder.current = Recorder(Recorder.about(host), SystemClock.uptimeMillis())
        view.scrollTo(0, 0)
        view.requestFocus()
        kit.sync()
    }

    /** Ends it. What was typed so far is kept if it is at least one sentence. */
    private fun stop() {
        keep()
        end()
        view.post { view.scrollTo(0, column.height) }
    }

    private fun end() {
        Recorder.current = null
        picture.asked = { false }
        kit.sync()
    }

    private fun keep() {
        val recorder = Recorder.current ?: return
        if (recorder.step == 0) return
        val text = recorder.text()
        host.background({ Recorder.save(host.applicationContext, text) }) { host.refresh() }
    }

    private var shownStep = -1
    private var shownTyped = -1

    private fun showRecording() {
        val recorder = Recorder.current
        settings.visibility = visible(recorder == null)
        recording.visibility = visible(recorder != null)
        if (recorder == null) {
            slot.text = title
            shownStep = -1
            return
        }
        val isLast = recorder.sentence == null
        done.visibility = visible(isLast)
        slot.text = if (isLast) title else "${recorder.step + 1} of ${Recorder.SENTENCES.size}"
        if (isLast) picture.asked = { k -> k.code !in SYSTEM && !recorder.wasHeld(k.code, k.scan) }
        val typed = if (recorder.isTyped || isLast && picture.keys.none(picture.asked)) Int.MAX_VALUE else recorder.typed
        if (recorder.step == shownStep && typed == shownTyped) return
        shownStep = recorder.step
        shownTyped = typed
        showSentence()
        if (!isLast) picture.asked = if (recorder.isTyped) { k -> k.code == KeyEvent.KEYCODE_ENTER } else { _ -> false }
    }

    /** What has been typed is as bright as it gets. */
    private fun showSentence() {
        val recorder = Recorder.current ?: return
        val text = recorder.sentence
        val rest = if (picture.keys.any(picture.asked)) "Hold each outlined key for a second." else "That is all."
        sentence.text = SpannableString(text ?: rest).apply {
            setSpan(ForegroundColorSpan(kit.palette.text), 0, if (text == null) length else min(recorder.typed, length), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun deleteRecording() {
        isDeleting = true
        kit.sync()
        host.showMessage("Recording deleted", "Undo", onGone = {
            isDeleting = false
            Recorder.delete(host)
            kit.sync()
        }) {
            isDeleting = false
            kit.sync()
        }
    }

    // ---- Coming and going ----

    override fun onShown() {
        super.onShown()
        picture.readSigns()
    }

    override fun onBack(): Boolean {
        if (Recorder.current != null) stop() else if (waitsForSym) waitForSym(false) else return false
        return true
    }

    override fun onHidden() {
        waitForSym(false)
        picture.rest()
        picture.removeCallbacks(hideSwipe)
        picture.showSwipe(0)
    }

    override fun onPaused() {
        // It goes on when the user comes back, but that is not certain.
        keep()
        if (host.isFinishing) Recorder.current = null
    }

    private companion object {
        const val FN_SCAN = 251
        const val SYM_SCAN = 253

        /** They do what they always do, whatever goes on here. */
        val SYSTEM = setOf(
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_APP_SWITCH, KeyEvent.KEYCODE_POWER,
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE,
        )
    }
}
