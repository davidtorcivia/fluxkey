package dev.fluxkey.ime

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.graphics.text.LineBreaker
import android.os.Build
import android.text.InputType
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max

/** Builds the controls of the settings screens and recolours them when the keyboard theme changes. */
internal class Kit(val context: Context, palette: Palette) {
    var palette = palette
        private set
    private val density = context.resources.displayMetrics.density
    private val keyFace = Lettering.keys(context)
    private val textFace = Lettering.text(context)
    private val painters = ArrayList<(Palette) -> Unit>()
    private val syncs = ArrayList<() -> Unit>()

    fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    fun dp(v: Float): Float = v * density

    /** Runs [paint] now and again for every later palette. */
    fun painted(paint: (Palette) -> Unit) {
        paint(palette)
        painters.add(paint)
    }

    fun repaint(p: Palette) {
        palette = p
        for (i in painters.indices) painters[i](p)
    }

    /** Runs [read] now and whenever the stored values may have changed behind the screen's back. */
    fun synced(read: () -> Unit) {
        read()
        syncs.add(read)
    }

    fun sync() {
        for (i in syncs.indices) syncs[i]()
    }

    /** The name of a screen, on one line with the way back. */
    fun titleBesideBack(title: String) = text(TITLE, medium = true).apply {
        text = title
        isAccessibilityHeading = true
        letterSpacing = -0.02f
        gravity = Gravity.CENTER_VERTICAL
        maxLines = 1
        setAutoSizeTextTypeUniformWithConfiguration(14, (TITLE * resources.configuration.fontScale).toInt(), 1, TypedValue.COMPLEX_UNIT_DIP)
        setPadding(dp(SettingsShell.BACK_END), 0, dp(INSET), 0)
        layoutParams = LinearLayout.LayoutParams(MATCH, dp(HEADER))
    }

    fun text(size: Float, medium: Boolean = false, color: (Palette) -> Int = Palette::text) = TextView(context).apply {
        textSize = size
        typeface = if (medium) keyFace else textFace
        painted { setTextColor(color(it)) }
    }

    /** A paragraph in the page column. */
    fun note(text: String = "", color: (Palette) -> Int = Palette::secondary) = text(15f, color = color).apply {
        this.text = text
        setLineSpacing(dp(3f), 1f)
        breakStrategy = LineBreaker.BREAK_STRATEGY_BALANCED
        setPadding(dp(INSET), dp(4), dp(INSET), dp(12))
    }

    /** The name of one of several lists on a page. */
    fun heading(title: String, first: Boolean = false) = text(BODY, color = Palette::secondary).apply {
        text = title
        isAccessibilityHeading = true
        setPadding(dp(INSET), dp(if (first) 4 else 32), dp(INSET), dp(6))
    }

    fun gap(height: Int) = View(context).apply { layoutParams = LinearLayout.LayoutParams(MATCH, dp(height)) }

    /** The name of the screen, and at most one action. */
    fun title(title: String, action: View? = null) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(INSET), dp(20), dp(if (action == null) INSET else INSET - 12), dp(8))
        addView(text(TITLE, medium = true).apply {
            text = title
            isAccessibilityHeading = true
            letterSpacing = -0.02f
        }, LinearLayout.LayoutParams(0, WRAP, 1f))
        if (action != null) addView(action)
    }

    /** The way back: a key in the colour of the letters. */
    fun backKey(onClick: () -> Unit = {}) = ImageButton(context).apply {
        contentDescription = "Back"
        val icon = GlyphDrawable(Glyph.BACK, density)
        setImageDrawable(icon)
        painted {
            icon.color = it.background
            background = RippleDrawable(ColorStateList.valueOf(it.background.withAlpha(0.25f)), rounded(it.text, KEY), null)
        }
        setOnClickListener { onClick() }
    }

    /** A title bar for screens that show the real keyboard: back, the title, and one action. */
    fun header(title: String, onBack: () -> Unit, action: View) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(INSET), dp(8), dp(INSET - 12), dp(4))
        addView(backKey(onBack), LinearLayout.LayoutParams(dp(48), dp(48)))
        addView(text(26f, medium = true).apply {
            text = title
            maxLines = 1
            // Not in sp: whatever the font scale, the title has the same room.
            setAutoSizeTextTypeUniformWithConfiguration(12, (26 * resources.configuration.fontScale).toInt(), 1, TypedValue.COMPLEX_UNIT_DIP)
            isAccessibilityHeading = true
            setPadding(dp(16), 0, 0, 0)
            gravity = Gravity.CENTER_VERTICAL
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        addView(action)
    }

    /** A borderless action, for the title bar. */
    fun textButton(label: String, onClick: () -> Unit) = Button(context).apply {
        text = label
        isAllCaps = false
        textSize = 17f
        typeface = keyFace
        stateListAnimator = null
        minWidth = 0
        minimumWidth = dp(48)
        minHeight = dp(48)
        minimumHeight = dp(48)
        setPadding(dp(12), 0, dp(12), 0)
        painted {
            setTextColor(it.text)
            background = ripple(it, null, CORNER)
        }
        setOnClickListener { onClick() }
    }

    fun iconButton(glyph: Glyph, description: String, color: (Palette) -> Int, onClick: () -> Unit) =
        ImageButton(context).apply {
            contentDescription = description
            val icon = GlyphDrawable(glyph, density)
            setImageDrawable(icon)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            painted {
                icon.color = color(it)
                background = RippleDrawable(ColorStateList.valueOf(it.text.withAlpha(0.14f)), null, null).apply { radius = dp(22) }
            }
            setOnClickListener { onClick() }
        }

    /**
     * Something that leads somewhere or does something: the title, and its current value at the far edge.
     * Where the two do not fit on one line, the value goes under the title.
     */
    inner class Row(title: String, onClick: (() -> Unit)?, large: Boolean = false, least: Int = if (large) LARGE_ROW else ROW) : LinearLayout(context) {
        private val title = text(if (large) LARGE else BODY, medium = large).apply { text = title }
        private val value = text(17f, color = Palette::secondary)
        private val both = Both(this.title, value)

        /** Under the title, whether or not there is room next to it. */
        var stacked by both::stacked

        init {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(least)
            setPadding(dp(INSET), dp(5), dp(INSET), dp(5))
            if (large) this.title.letterSpacing = -0.015f
            value.maxLines = 3
            value.ellipsize = TextUtils.TruncateAt.END
            addView(both, LayoutParams(0, WRAP, 1f))
            if (onClick != null) {
                painted { background = ripple(it, null, 0) }
                setOnClickListener { onClick() }
                accessibilityDelegate = Role(Button::class.java)
            }
        }

        /** Puts [text] right after the title, as the rest of a sentence. */
        fun besides(text: String) {
            both.apart = false
            value(text)
        }

        fun value(text: String) {
            if (value.text.toString() == text) return
            value.text = text
            value.visibility = if (text.isEmpty()) GONE else VISIBLE
        }

        /** Whether a row [width] wide holds everything on one line. */
        fun fits(width: Int) = both.fits(width - paddingLeft - paddingRight)
    }

    /** Rows that are read down the page: if one of them has to put its value under the title, all do. */
    inner class Rows : LinearLayout(context) {
        init {
            orientation = VERTICAL
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            var all = true
            for (i in 0 until childCount) (getChildAt(i) as? Row)?.let { if (!it.fits(width)) all = false }
            for (i in 0 until childCount) (getChildAt(i) as? Row)?.stacked = !all
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    /** Two texts on one baseline, or one under the other. */
    private inner class Both(private val title: TextView, private val value: TextView) : ViewGroup(context) {
        var stacked = false
            set(new) {
                if (field == new) return
                field = new
                requestLayout()
            }
        /** The value stands at the far edge, not right after the title. */
        var apart = true
        private var under = false
        private val gap get() = dp(if (apart) 20 else 8)

        init {
            addView(title)
            addView(value)
            value.visibility = GONE
        }

        private fun natural(v: TextView) = Math.ceil(Layout.getDesiredWidth(v.text, v.paint).toDouble()).toInt() + 1
        fun say(text: String) {
            value.text = text
            value.visibility = VISIBLE
        }

        fun fits(width: Int) = value.visibility == GONE || natural(title) + gap + natural(value) <= width

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            under = value.visibility != GONE && (stacked || !fits(w))
            val most = MeasureSpec.makeMeasureSpec(w, MeasureSpec.AT_MOST)
            title.measure(most, 0)
            val h = if (value.visibility == GONE) title.measuredHeight else {
                value.measure(most, 0)
                if (under) title.measuredHeight + dp(1) + value.measuredHeight
                else max(title.baseline, value.baseline) + max(title.measuredHeight - title.baseline, value.measuredHeight - value.baseline)
            }
            setMeasuredDimension(w, h)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val w = r - l
            val line = if (under || value.visibility == GONE) title.baseline else max(title.baseline, value.baseline)
            fun put(v: TextView, x: Int, y: Int) = v.layout(x, y, x + v.measuredWidth, y + v.measuredHeight)
            val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
            put(title, if (rtl) w - title.measuredWidth else 0, line - title.baseline)
            if (value.visibility == GONE) return
            val x = if (under) 0 else if (apart) w - value.measuredWidth else title.measuredWidth + gap
            put(value, if (rtl) w - x - value.measuredWidth else x, if (under) title.measuredHeight + dp(1) else line - value.baseline)
        }
    }

    fun row(title: String, value: String = "", least: Int = ROW, onClick: (() -> Unit)? = null) = Row(title, onClick, least = least).apply { value(value) }

    /** A row whose title is a thing in itself: a screen, a word. */
    fun largeRow(title: String, value: String = "", onClick: (() -> Unit)? = null) = Row(title, onClick, large = true).apply { value(value) }

    /**
     * The whole row is the switch, so a tap anywhere toggles it and screen readers hear one control.
     * [caption] is only for settings that would be switched on by mistake without it.
     */
    fun switch(title: String, caption: String = "", read: () -> Boolean, write: (Boolean) -> Unit) = Switch(context).apply {
        textSize = BODY
        typeface = textFace
        showText = false
        minHeight = dp(ROW)
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(INSET), dp(12), dp(INSET), dp(12))
        switchPadding = dp(16)
        thumbTextPadding = 0
        switchMinWidth = dp(SwitchTrack.WIDTH)
        val track = SwitchTrack(density)
        val thumb = SwitchThumb(density)
        trackDrawable = track
        thumbDrawable = thumb
        painted { p ->
            track.on = p.text
            track.off = p.outline
            thumb.on = p.background
            thumb.off = p.outline
            setTextColor(enabledOr(p.text, p.text.withAlpha(DISABLED)))
            background = ripple(p, null, 0)
            text = if (caption.isEmpty()) title else SpannableString("$title\n$caption").apply {
                setSpan(RelativeSizeSpan(15f / BODY), title.length, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(p.secondary), title.length, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            invalidate()
        }
        if (caption.isNotEmpty()) setLineSpacing(dp(2f), 1f)
        breakStrategy = LineBreaker.BREAK_STRATEGY_BALANCED
        synced { isChecked = read() }
        setOnCheckedChangeListener { _, on -> if (on != read()) write(on) }
    }

    /**
     * A key that fills up, under its name. It catches the finger at the [default], which is marked while
     * the value is another one. [say] puts a value in words, for what the keyboard cannot show.
     */
    fun slider(title: String, range: IntRange, default: Int, read: () -> Int, say: ((Int) -> String)? = null, write: (Int) -> Unit) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(INSET), dp(10), dp(INSET), 0)
        val name = Both(text(BODY).apply { text = title }, text(17f, color = Palette::secondary))
        name.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(name, LinearLayout.LayoutParams(MATCH, WRAP))
        addView(SeekBar(context).apply {
            contentDescription = title
            val span = range.last - range.first
            val track = SliderTrack(density, (default - range.first) / span.toFloat())
            max = span
            background = null
            splitTrack = false
            // The track is the whole control, not a line in the middle of it.
            maxHeight = dp(SLIDER)
            minHeight = dp(SLIDER)
            progressDrawable = track
            thumb = ColorDrawable(0)
            setPadding(0, 0, 0, 0)
            painted {
                track.on = it.text
                track.off = it.surface
                track.mark = it.outline
                invalidate()
            }
            fun tell() {
                val words = say?.invoke(read()) ?: return
                name.say(words)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) stateDescription = words
            }
            synced {
                progress = read() - range.first
                tell()
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    var v = range.first + p
                    if (v != default && abs(v - default) <= span / 40) {
                        bar.progress = default - range.first
                        v = default
                    }
                    if (v == read()) return
                    if (v == default) bar.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    write(v)
                    tell()
                }
                override fun onStartTrackingTouch(bar: SeekBar) {}
                override fun onStopTrackingTouch(bar: SeekBar) {}
            })
        }, LinearLayout.LayoutParams(MATCH, dp(SLIDER)))
    }

    /** As tall as the button it stands in for, with room for words on it. */
    fun slab() = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 100
        val level = SlabBar(dp(KEY.toFloat()))
        progressDrawable = level
        painted {
            level.groove = it.surface
            level.bar = it.raised
            invalidate()
        }
    }

    /** A thin line that fills up to [steps]. */
    fun progress(steps: Int) = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = steps
        // Recoloured in place: replacing a plain drawable makes the bar drop back to its secondary progress, 0.
        val level = LevelBar(dp(4f))
        progressDrawable = level
        painted {
            level.groove = it.surface
            level.bar = it.text
            invalidate()
        }
    }

    /** Exactly one of a few [options], each shown as a picture: its value, and what a screen reader says. */
    fun choice(options: List<Pair<Int, String>>, read: () -> Int, picture: (Int) -> FlatDrawable, write: (Int) -> Unit) = RadioGroup(context).apply {
        orientation = LinearLayout.HORIZONTAL
        for ((value, spoken) in options) {
            addView(RadioButton(context).apply {
                id = value + 1
                contentDescription = spoken
                buttonDrawable = null
                minHeight = dp(48)
                painted { p -> background = ripple(p, picture(value), KEY) }
            }, RadioGroup.LayoutParams(0, MATCH, 1f).apply { if (value != options.first().first) marginStart = dp(12) })
        }
        synced { check(read() + 1) }
        setOnCheckedChangeListener { _, id -> if (id > 0 && id - 1 != read()) write(id - 1) }
    }

    /** The one thing to do on a screen. */
    fun primary(label: String, onClick: () -> Unit) = Button(context).apply {
        text = label
        isAllCaps = false
        textSize = BODY
        typeface = keyFace
        stateListAnimator = null
        minHeight = dp(BAR)
        minimumHeight = dp(BAR)
        setPadding(dp(16), dp(8), dp(16), dp(8))
        painted {
            setTextColor(enabledOr(it.background, it.secondary))
            val fill = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_enabled), rounded(it.text, KEY))
                addState(intArrayOf(), rounded(it.surface, KEY))
            }
            background = RippleDrawable(ColorStateList.valueOf(it.background.withAlpha(0.2f)), fill, null)
        }
        setOnClickListener { onClick() }
    }

    fun field(hint: String, lines: Int = 1) = EditText(context).apply {
        this.hint = hint
        textSize = BODY
        typeface = textFace
        // Not minHeight, which changing the input type resets.
        minimumHeight = dp(BAR)
        maxLines = lines
        gravity = Gravity.CENTER_VERTICAL
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT or
            (if (lines > 1) InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0)
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        setPadding(dp(16), dp(12), dp(16), dp(12))
        painted { p ->
            setTextColor(p.text)
            setHintTextColor(p.secondary)
            highlightColor = p.accent.withAlpha(0.35f)
            textCursorDrawable = GradientDrawable().apply {
                setColor(p.accent)
                setSize(dp(2), 0)
            }
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), rounded(p.surface, KEY).apply { setStroke(dp(2f).toInt(), p.text) })
                addState(intArrayOf(), rounded(p.surface, KEY))
            }
        }
    }

    fun rounded(color: Int, cornerDp: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(cornerDp).toFloat()
    }

    fun ripple(p: Palette, content: Drawable?, cornerDp: Int) =
        RippleDrawable(ColorStateList.valueOf(p.text.withAlpha(0.10f)), content, rounded(-1, cornerDp))

    private fun enabledOr(enabled: Int, disabled: Int) =
        ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(disabled, enabled))

    companion object {
        const val INSET = 24
        /** A line with the way back in it, below the status bar. */
        const val HEADER = 64
        const val ROW = 56
        /** For a list that is read as a whole. */
        const val DENSE_ROW = 48
        const val LARGE_ROW = 52
        const val SLIDER = 48
        /** Fields and buttons that span the page. */
        const val BAR = 60
        /** Matches the keys. */
        const val CORNER = 7
        /** Corners of controls taller than a key. */
        const val KEY = 10
        const val TITLE = 38f
        const val LARGE = 27f
        const val BODY = 18f
        const val DISABLED = 0.4f
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        val motionAllowed: Boolean get() = ValueAnimator.areAnimatorsEnabled()
    }
}

/** Reports a composed view to screen readers as the control it behaves like. */
internal class Role(private val control: Class<out View>, private val checked: (() -> Boolean)? = null) : View.AccessibilityDelegate() {
    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(host, info)
        info.className = control.name
        checked?.let {
            info.isCheckable = true
            @Suppress("DEPRECATION")
            info.isChecked = it()
        }
    }
}

/** Page column that stops growing at a readable width. */
internal class Column(context: Context, private val maxWidth: Int) : LinearLayout(context) {
    /** Children that take the whole width of the page. */
    val wide = ArrayList<View>()

    init {
        orientation = VERTICAL
        clipToPadding = false
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val side = ((MeasureSpec.getSize(widthMeasureSpec) - maxWidth) / 2).coerceAtLeast(0)
        if (side != paddingLeft) setPadding(side, paddingTop, side, paddingBottom)
        for (v in wide) (v.layoutParams as LayoutParams).setMargins(-side, 0, -side, 0)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/** Scrolls a page and shows a hairline at the lower edge while something is cut off there. */
internal class PageScroll(kit: Kit, column: View) : ScrollView(kit.context) {
    private val line = Paint()
    private val lineHeight = kit.dp(1f)

    /** The page moved, or was touched where only the picture behind it is. */
    var onScrolled: () -> Unit = {}
    var onPicture: (x: Float, y: Float) -> Unit = { _, _ -> }
    var pictureHeight: () -> Int = { 0 }

    /** Off while the page is not there to be seen, so that the second half of a double tap changes nothing. */
    var takesTouches = true

    override fun dispatchTouchEvent(ev: MotionEvent) = if (takesTouches) super.dispatchTouchEvent(ev) else true

    /** Fading one of these is a single picture getting lighter, as long as its rows do not overlap. */
    override fun hasOverlappingRendering() = false

    init {
        isVerticalScrollBarEnabled = false
        clipToPadding = false
        // Takes the initial focus, so a text field on the page does not open the keyboard by itself.
        isFocusableInTouchMode = true
        descendantFocusability = FOCUS_BEFORE_DESCENDANTS
        addView(column, FrameLayout.LayoutParams(Kit.MATCH, Kit.WRAP, Gravity.CENTER_HORIZONTAL))
        kit.painted {
            line.color = it.outline.withAlpha(0.5f)
            setEdgeEffectColor(it.secondary)
            invalidate()
        }
    }

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        onScrolled()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && ev.y + scrollY < pictureHeight()) onPicture(ev.x, ev.y)
        return super.onTouchEvent(ev)
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (paddingBottom == 0 && canScrollVertically(1)) {
            val y = (scrollY + height).toFloat()
            canvas.drawRect(0f, y - lineHeight, width.toFloat(), y, line)
        }
    }
}

internal enum class Glyph { BACK, REMOVE }

internal abstract class FlatDrawable : Drawable() {
    protected val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    protected fun has(state: Int) = getState().contains(state)
    protected val fade: Float get() = if (has(android.R.attr.state_enabled) || state.isEmpty()) 1f else Kit.DISABLED
    override fun isStateful() = true
    override fun onStateChange(state: IntArray): Boolean {
        invalidateSelf()
        return true
    }
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(filter: ColorFilter?) {}
    @Deprecated("Unused by the framework since API 29")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

internal class GlyphDrawable(private val glyph: Glyph, private val density: Float) : FlatDrawable() {
    private val path = Path()
    var color = 0
        set(value) {
            field = value
            invalidateSelf()
        }

    init {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = (if (glyph == Glyph.BACK) 2.5f else 2f) * density
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
    }

    override fun getIntrinsicWidth() = (20 * density).toInt()
    override fun getIntrinsicHeight() = (20 * density).toInt()

    override fun draw(canvas: Canvas) {
        paint.color = color
        val x = bounds.exactCenterX()
        val y = bounds.exactCenterY()
        path.rewind()
        if (glyph == Glyph.BACK) {
            val s = 8 * density
            path.moveTo(x - s, y)
            path.lineTo(x + s, y)
            path.moveTo(x - s * 0.15f, y - s * 0.85f)
            path.lineTo(x - s, y)
            path.lineTo(x - s * 0.15f, y + s * 0.85f)
        } else {
            val s = 5 * density
            path.moveTo(x - s, y - s)
            path.lineTo(x + s, y + s)
            path.moveTo(x + s, y - s)
            path.lineTo(x - s, y + s)
        }
        canvas.drawPath(path, paint)
    }
}

/** Two states of one key: down in its bed when off, filled when on. */
private class SwitchTrack(private val density: Float) : FlatDrawable() {
    var on = 0
    var off = 0
    override fun getIntrinsicWidth() = (WIDTH * density).toInt()
    override fun getIntrinsicHeight() = (HEIGHT * density).toInt()
    override fun draw(canvas: Canvas) {
        val checked = has(android.R.attr.state_checked)
        val stroke = 2 * density
        val inset = if (checked) 0f else stroke / 2
        paint.style = if (checked) Paint.Style.FILL else Paint.Style.STROKE
        paint.strokeWidth = stroke
        paint.color = (if (checked) on else off).withAlpha(fade)
        val b = bounds
        val r = CORNER * density - inset
        canvas.drawRoundRect(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset, r, r, paint)
    }

    companion object {
        const val WIDTH = 52
        const val HEIGHT = 32
        const val CORNER = 8f
    }
}

private class SwitchThumb(private val density: Float) : FlatDrawable() {
    var on = 0
    var off = 0
    override fun getIntrinsicWidth() = (SwitchTrack.WIDTH / 2 * density).toInt()
    override fun getIntrinsicHeight() = (SwitchTrack.HEIGHT * density).toInt()
    override fun draw(canvas: Canvas) {
        val checked = has(android.R.attr.state_checked)
        // Opaque even when disabled on a checked track, which is already faded.
        paint.color = if (checked) on else off.withAlpha(fade)
        val x = bounds.exactCenterX() + (if (checked) -1f else 1f) * density
        val y = bounds.exactCenterY()
        val half = 10 * density
        val r = 4 * density
        canvas.drawRoundRect(x - half * 0.9f, y - half, x + half * 0.9f, y + half, r, r, paint)
    }
}

private class SliderTrack(private val density: Float, private val default: Float) : FlatDrawable() {
    var on = 0
    var off = 0
    var mark = 0
    private val clip = Path()

    override fun onLevelChange(level: Int): Boolean {
        invalidateSelf()
        return true
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val r = Kit.KEY * density
        val inset = INSET * density
        clip.rewind()
        clip.addRoundRect(b.left.toFloat(), b.top + inset, b.right.toFloat(), b.bottom - inset, r, r, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clip)
        canvas.drawColor(off)
        val edge = b.left + b.width() * level / 10000f
        paint.color = on
        canvas.drawRect(b.left.toFloat(), b.top.toFloat(), edge, b.bottom.toFloat(), paint)
        if (abs(level / 10000f - default) > 0.01f) {
            val x = b.left + b.width() * default
            paint.color = mark
            canvas.drawRect(x - density, b.top.toFloat(), x + density, b.bottom.toFloat(), paint)
        }
        canvas.restore()
        if (has(android.R.attr.state_focused) && !has(android.R.attr.state_pressed)) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2 * density
            paint.color = mark
            canvas.drawPath(clip, paint)
            paint.style = Paint.Style.FILL
        }
    }

    private companion object {
        /** The finger may land this much above or below what is drawn, in dp. */
        const val INSET = 6
    }
}

/** A button that fills up while its work goes on. */
internal class SlabBar(private val corner: Float) : FlatDrawable() {
    var groove = 0
    var bar = 0
    private val clip = Path()

    override fun onLevelChange(level: Int): Boolean {
        invalidateSelf()
        return true
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        clip.rewind()
        clip.addRoundRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), corner, corner, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clip)
        canvas.drawColor(groove)
        paint.color = bar
        canvas.drawRect(b.left.toFloat(), b.top.toFloat(), b.left + b.width() * level / 10000f, b.bottom.toFloat(), paint)
        canvas.restore()
    }
}

/** Flat progress line. While the total is unknown the level stays at 0 and only the groove shows. */
internal class LevelBar(private val thickness: Float) : FlatDrawable() {
    var groove = 0
    var bar = 0

    override fun onLevelChange(level: Int): Boolean {
        invalidateSelf()
        return true
    }

    override fun draw(canvas: Canvas) {
        val y = bounds.exactCenterY() - thickness / 2
        paint.color = groove
        canvas.drawRect(bounds.left.toFloat(), y, bounds.right.toFloat(), y + thickness, paint)
        paint.color = bar
        canvas.drawRect(bounds.left.toFloat(), y, bounds.left + bounds.width() * level / 10000f, y + thickness, paint)
    }
}
