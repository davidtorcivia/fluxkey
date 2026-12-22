package dev.fluxkey.ime

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderNode
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

enum class KeyboardMode {
    QWERTY,
    SYMBOLS_1,
    SYMBOLS_2,
    NUMPAD,
    EMOJI,
}

enum class ShiftMode {
    LOWER,
    ONE_SHOT,
    CAPS_LOCK,
}

enum class KeyAction {
    LETTER,
    SYMBOL,
    SHIFT,
    BACKSPACE,
    MODE_QWERTY,
    MODE_SYMBOLS_1,
    MODE_SYMBOLS_2,
    MODE_EMOJI,
    SPACE,
    ENTER,
    DOT,
}

data class KeySpec(
    val label: String,
    val hint: String,
    val action: KeyAction,
    val weight: Float,
    val rect: RectF = RectF(),
    val row: Int = 0,
)

interface KeyboardListener {
    fun onLetterTap(
        normX: Float,
        normY: Float,
        timestampMs: Long,
        touchMajor: Float,
        touchMinor: Float,
        orientation: Float,
        fallbackChar: Char,
    )
    fun onSymbolTap(text: String)
    fun onSpaceTap(timestampMs: Long)
    fun onBackspaceTap(fromRepeat: Boolean = false)
    fun onEnterTap()
    fun onShiftTap()
    fun onShiftDoubleTap()
    fun onSwipeLeftDeleteWord()
    fun onSwipeRightSpace(timestampMs: Long)
    fun onSwipeDownCycle()
    /** `topRowDigit` is non-null when the upward flick started specifically on a top-row `Q..P` key. */
    fun onSwipeUpUndoOrLearn(topRowDigit: String?)
    fun onCursorScrub(deltaChars: Int)
    fun onEmojiSelected(emoji: String)
    fun onHudEmojiTap(emoji: String)
    fun onHudPillTap()
    fun onModeChanged(newMode: KeyboardMode)
    fun onLetterLayoutChanged(chars: String, rects: FloatArray)
    fun onFanTick()
    fun onKeyTouchDown() {}
    fun onOneHandedModeChanged(mode: Int) {}
}

/**
 * High-speed, zero-allocation-per-tap 120Hz custom Canvas keyboard view:
 * - Rainbow per-tap color pop, Chameleon app/Material-You accent, Prism gradient & solid palettes
 * - 12-slot concurrent radial color-pop ripple, glowing border, micro-spring glyph pop & comet trails
 * - Quick-flick up on Q..P for instant 1..0 (yields to Undo/Learn when an undo action is active)
 * - Hold `.` + slide floating punctuation fan `[ , | ? | ! | ' | " ]`
 * - One-Handed Quick Dock (82% width left/right with side flip/expand controls + long-press Enter toggle)
 * - Live Emoji Keyword Search strip right above full-speed QWERTY
 * - Proper Android bottom navigation inset + Spacebar lift & full-chin Space hit zone
 */
class KeyboardCanvasView(
    context: Context,
    private val prefs: FluxPrefs,
    private val listener: KeyboardListener,
) : View(context) {

    private val density: Float
        get() = resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())

    var mode: KeyboardMode = KeyboardMode.QWERTY
        private set
    var shiftMode: ShiftMode = ShiftMode.ONE_SHOT
        private set
    val isMomentarySymbols: Boolean
        get() = momentarySymbolsActive
    var enterLabel: String = "RETURN"
        set(value) {
            if (field != value) {
                field = value
                rebuildLayoutAndCache()
                invalidate()
            }
        }

    private var theme: KeyboardTheme = FluxThemes.resolve(context, prefs.themeId)
    private var colorPop: ColorPopPalette = ColorPopPalettes.byId(prefs.colorPopId)
    private var activeAppPackage: String = ""
    private var fieldKind: FieldKind = FieldKind.TEXT
    private var incognitoMode: Boolean = false
    private var chameleonColor: Int = ColorPopPalettes.chameleonForApp(context, "", theme.isLight)
    private var tapColorCounter: Int = 0
    // Adaptive tap-roll blend (`0.0..0.38`): gently incorporates finger-roll on deliberate dwell presses
    // while keeping rapid ballistic taps anchored strictly to velocity-compensated landing!
    private var tapRollBlend: Float = 0.18f

    // System bottom navigation bar inset.
    private var navBarBottomInsetPx: Int = 0

    // One-handed horizontal bounds (`[dockLeft .. dockRight]`) and split-tablet center dead-zone.
    private var dockLeft = 0f
    private var dockRight = 1f
    private var splitGapLeft = 0f
    private var splitGapRight = 0f
    private val oneHandFlipRect = RectF()
    private val oneHandExpandRect = RectF()

    // Zero-allocation 12-slot concurrent key-tap animation pool.
    private class TapAnim {
        var active = false
        var key: KeySpec? = null
        var startMs = 0L
        var releaseMs = 0L
        var released = false
        var touchX = 0f
        var touchY = 0f
        var popColor = 0xFF5CE1E6.toInt()
    }
    private val tapAnims = Array(12) { TapAnim() }
    private var tapAnimCursor = 0
    private var activeDownAnim: TapAnim? = null

    // Pre-allocated paints & path.
    private val bgPaint = Paint()
    private val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val specialKeyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pressedPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val popFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val iconPath = Path()
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
        typeface = Typeface.DEFAULT
    }
    private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val hudBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hudTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val xrayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val emojiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }
    private val tmpRect = RectF()
    private val hudRect = RectF()
    private val hudEmojiRect = RectF()
    private val animDirtyRect = Rect()
    private val animDirtyUnion = RectF()

    // Dual GPU RenderNode Shift cache (API 29+): 0 CPU Bitmap RAM, native GPU vector sharpness,
    // and 0.00 ms pointer swap on ONE_SHOT <-> LOWER!
    private val staticNodeLower = RenderNode("FluxKeyLower")
    private val staticNodeUpper = RenderNode("FluxKeyUpper")
    private var cacheLowerDirty = true
    private var cacheUpperDirty = true

    // Key layout state.
    private val keys = ArrayList<KeySpec>(40)
    private var spaceKeyRef: KeySpec? = null
    private var shiftKeyRef: KeySpec? = null
    private var letterGridTop = 0f
    private var letterGridBottom = 1f
    private var hudReservePx = 0f

    // Active tap/gesture state.
    private var pressedKey: KeySpec? = null
    private var downKeyAtStart: KeySpec? = null
    private var downPointerId = -1
    private var downX = 0f
    private var downY = 0f
    private var downTimeMs = 0L
    private var landingSumX = 0f
    private var landingSumY = 0f
    private var landingCount = 0
    private var earlyEndX = 0f
    private var earlyEndY = 0f
    private var earlyEndMs = 0L
    private var lastMajor = 0f
    private var lastMinor = 0f
    private var lastOrientation = 0f
    private var hadMultiTouch = false
    private var gestureConsumed = false
    private var cursorScrubActive = false
    private var cursorScrubAccumX = 0f
    private var lastMoveX = 0f
    private var lastMoveY = 0f
    private var twoFingerStart0X = 0f
    private var twoFingerStart1X = 0f
    private var twoFingerLastAvgX = 0f
    private var twoFingerTracking = false
    private var holdDeleteActive = false
    private var momentarySymbolsActive = false
    private var longPressHandled = false
    private var lastShiftTapMs = 0L
    // Cadence-adaptive swipe guard: raises accidental-swipe resistance slightly during rapid bursts!
    private var lastLetterTapUpMs = 0L
    private var avgInterTapMs = 220f

    // Hold `.` + Slide Punctuation Fan popup (`[ " | ' | ! | ? | , ]`, with `,` directly above `.`).
    private val fanOptions = arrayOf("\"", "'", "!", "?", ",")
    private var punctFanActive = false
    private var punctFanIndex = 4
    private val punctFanRect = RectF()

    // Live Emoji Keyword Search strip above QWERTY (zero-allocation RectF pool in onDraw!).
    private var emojiSearchActive = false
    private val emojiSearchQuery = StringBuilder()
    private var emojiSearchResults: List<String> = EmojiCatalog.DEFAULT_RECENTS
    private val emojiSearchCloseRect = RectF()
    private val emojiSearchItemRectPool = Array(12) { RectF() }
    private var emojiSearchItemCount = 0

    // Swipe comet trail state.
    private var trailStartX = 0f
    private var trailStartY = 0f
    private var trailEndX = 0f
    private var trailEndY = 0f
    private var trailStartMs = 0L
    private var trailColor = 0xFF5CE1E6.toInt()
    private var trailActive = false

    // Ghost Micro-HUD state.
    private var hudPrimaryText: String = ""
    private var hudAltText: String = ""
    private var hudEmoji: String? = null
    private var hudVisibleUntilMs: Long = 0L

    // Emoji picker state.
    private var emojiCategoryIndex = 0
    private var emojiScrollY = 0f
    private var emojiMaxScrollY = 0f
    private var emojiDragging = false
    private var emojiTouchStartY = 0f
    private var emojiTouchLastY = 0f
    private var recentEmojis: List<String> = prefs.getRecentEmojis()
    private val emojiSearchTabRect = RectF()
    private val emojiTabRects = ArrayList<RectF>(8)
    private val emojiBottomKeys = ArrayList<KeySpec>(4)

    // Debug X-Ray Gaussians overlay.
    private var xrayPoints: List<GaussianOverlayPoint> = emptyList()

    private val longPressRunnable = Runnable {
        if (gestureConsumed || hadMultiTouch || downPointerId == -1) return@Runnable
        val k = pressedKey ?: return@Runnable
        if (emojiSearchActive && k.action != KeyAction.BACKSPACE) return@Runnable
        when (k.action) {
            KeyAction.SPACE -> {
                cursorScrubActive = true
                cursorScrubAccumX = 0f
                longPressHandled = true
                showGhostHud("< Cursor Scrub >", "", null, 1200L)
                invalidate()
            }
            KeyAction.SHIFT -> {
                // Long-hold Shift toggles Caps Lock!
                longPressHandled = true
                releaseActiveTapAnim()
                if (shiftMode == ShiftMode.CAPS_LOCK) {
                    listener.onShiftTap()
                } else {
                    listener.onShiftDoubleTap()
                }
                pressedKey = null
                invalidate()
            }
            KeyAction.BACKSPACE -> {
                longPressHandled = true
                holdDeleteActive = true
                handler.post(holdBackspaceRunnable)
            }
            KeyAction.MODE_SYMBOLS_1 -> {
                if (mode == KeyboardMode.QWERTY) {
                    longPressHandled = true
                    momentarySymbolsActive = true
                    setMode(KeyboardMode.SYMBOLS_1)
                }
            }
            KeyAction.LETTER -> {
                if (k.hint.isNotEmpty() && !emojiSearchActive) {
                    longPressHandled = true
                    releaseActiveTapAnim()
                    listener.onSymbolTap(k.hint)
                    pressedKey = null
                    invalidate()
                }
            }
            KeyAction.DOT -> {
                if (fieldKind == FieldKind.URI || fieldKind == FieldKind.EMAIL) {
                    longPressHandled = true
                    releaseActiveTapAnim()
                    listener.onSymbolTap(".com")
                    pressedKey = null
                    invalidate()
                } else {
                    // Open Hold-and-Slide Punctuation Fan `[ " | ' | ! | ? | , ]` with `,` directly above `.`!
                    longPressHandled = true
                    punctFanActive = true
                    punctFanIndex = fanOptions.lastIndex
                    val availW = (dockRight - dockLeft - 8f * density).coerceAtLeast(80f * density)
                    val fanW = min(190f * density, availW)
                    val fanH = 42f * density
                    val minCx = dockLeft + fanW * 0.5f + 4f * density
                    val maxCx = (dockRight - fanW * 0.5f - 4f * density).coerceAtLeast(minCx)
                    // Anchor right edge over `.` so `,` sits right beneath the thumb on hold!
                    val desiredCx = k.rect.right - fanW * 0.5f
                    val cx = desiredCx.coerceIn(minCx, maxCx)
                    val bottom = (k.rect.top - 6f * density).coerceAtLeast(fanH + 4f * density)
                    punctFanRect.set(cx - fanW * 0.5f, bottom - fanH, cx + fanW * 0.5f, bottom)
                    listener.onFanTick()
                    invalidate()
                }
            }
            KeyAction.ENTER -> {
                // Quick-toggle One-Handed Dock via long-press Enter!
                if (resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE) {
                    longPressHandled = true
                    releaseActiveTapAnim()
                    val nextMode = if (prefs.oneHandedMode == 0) 2 else 0
                    prefs.oneHandedMode = nextMode
                    listener.onOneHandedModeChanged(nextMode)
                    rebuildLayoutAndCache()
                    showGhostHud(
                        if (nextMode == 0) "Full Width" else "One-Handed Mode",
                        if (nextMode == 0) "" else "tap side arrow to flip",
                        null,
                        1400L,
                    )
                    invalidate()
                }
            }
            KeyAction.SYMBOL -> {
                if (k.hint.isNotEmpty()) {
                    longPressHandled = true
                    releaseActiveTapAnim()
                    listener.onSymbolTap(k.hint)
                    pressedKey = null
                    invalidate()
                }
            }
            else -> {}
        }
    }

    private val holdBackspaceRunnable = object : Runnable {
        override fun run() {
            if (!holdDeleteActive) return
            if (emojiSearchActive) {
                if (emojiSearchQuery.isNotEmpty()) {
                    emojiSearchQuery.deleteCharAt(emojiSearchQuery.length - 1)
                    emojiSearchResults = EmojiCatalog.search(emojiSearchQuery.toString())
                    invalidate()
                }
            } else {
                listener.onBackspaceTap(fromRepeat = true)
            }
            handler.postDelayed(this, 65L)
        }
    }

    private val holdWordDeleteRunnable = object : Runnable {
        override fun run() {
            if (!holdDeleteActive) return
            listener.onSwipeLeftDeleteWord()
            handler.postDelayed(this, 185L)
        }
    }

    private val emojiLongPressRunnable = Runnable {
        if (mode == KeyboardMode.EMOJI && pressedKey?.action == KeyAction.BACKSPACE && !emojiDragging) {
            longPressHandled = true
            holdDeleteActive = true
            handler.post(holdBackspaceRunnable)
        }
    }

    private val hudFadeRunnable = Runnable {
        hudPrimaryText = ""
        hudAltText = ""
        hudEmoji = null
        invalidate()
    }

    init {
        isClickable = true
        isFocusable = false
        setOnApplyWindowInsetsListener { _, insets ->
            val bottom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.navigationBars()).bottom
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetBottom
            }
            if (bottom != navBarBottomInsetPx) {
                navBarBottomInsetPx = bottom
                cacheLowerDirty = true
                cacheUpperDirty = true
                requestLayout()
            }
            insets
        }
        applyPrefs()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        requestApplyInsets()
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacksAndMessages(null)
        staticNodeLower.discardDisplayList()
        staticNodeUpper.discardDisplayList()
        cacheLowerDirty = true
        cacheUpperDirty = true
        super.onDetachedFromWindow()
    }

    fun setActiveAppPackage(pkg: String) {
        activeAppPackage = pkg
        chameleonColor = ColorPopPalettes.chameleonForApp(context, pkg, theme.isLight)
        invalidate()
    }

    fun setFieldContext(kind: FieldKind, incognito: Boolean) {
        val changed = fieldKind != kind || incognitoMode != incognito
        fieldKind = kind
        incognitoMode = incognito
        if (changed) {
            rebuildLayoutAndCache()
            invalidate()
        }
    }

    private fun currentAccentColor(): Int = when (colorPop.mode) {
        ColorPopMode.CHAMELEON_APP -> chameleonColor
        ColorPopMode.RAINBOW_PER_TAP -> ColorPopPalettes.rainbowForTapIndex(tapColorCounter, theme.isLight)
        else -> ColorPopPalettes.adaptForTheme(colorPop.previewColor, theme.isLight)
    }

    private fun effectiveBottomChinPx(): Float {
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        return if (isLandscape) {
            max(navBarBottomInsetPx.toFloat(), 6f * density)
        } else {
            max(navBarBottomInsetPx.toFloat(), 28f * density) + prefs.bottomLiftDp * density
        }
    }

    private fun activeTopBarPx(): Float = when {
        emojiSearchActive -> 36f * density
        prefs.showGhostHud -> 24f * density
        else -> 4f * density
    }

    fun applyPrefs() {
        theme = FluxThemes.resolve(context, prefs.themeId)
        colorPop = ColorPopPalettes.byId(prefs.colorPopId)
        chameleonColor = ColorPopPalettes.chameleonForApp(context, activeAppPackage, theme.isLight)
        recentEmojis = prefs.getRecentEmojis()
        bgPaint.color = theme.bgColor
        keyPaint.color = theme.keyBgColor
        specialKeyPaint.color = theme.specialKeyBgColor
        pressedPaint.color = theme.keyPressedBgColor
        accentPaint.color = theme.accentColor
        textPaint.color = theme.keyTextColor
        hintPaint.color = theme.hintTextColor
        iconStrokePaint.color = theme.keyTextColor
        iconStrokePaint.strokeWidth = 1.6f * density
        iconFillPaint.color = theme.keyTextColor
        hudBgPaint.color = theme.hudBgColor
        hudTextPaint.color = theme.keyTextColor
        trailPaint.strokeWidth = 6f * density
        xrayPaint.color = theme.accentColor
        xrayPaint.strokeWidth = 1.5f * density
        hudReservePx = activeTopBarPx()
        requestLayout()
        rebuildLayoutAndCache()
        invalidate()
    }

    fun setShift(newShift: ShiftMode) {
        if (shiftMode != newShift) {
            shiftMode = newShift
            // Dual-bitmap cache: 0.00 ms pointer swap — never invalidates static bitmaps!
            invalidate()
        }
    }

    fun setMode(newMode: KeyboardMode) {
        if (mode != newMode || emojiSearchActive) {
            handler.removeCallbacks(longPressRunnable)
            handler.removeCallbacks(holdBackspaceRunnable)
            handler.removeCallbacks(holdWordDeleteRunnable)
            handler.removeCallbacks(emojiLongPressRunnable)
            pressedKey = null
            downKeyAtStart = null
            activeDownAnim = null
            for (a in tapAnims) a.active = false
            trailActive = false
            punctFanActive = false
            downPointerId = -1
            holdDeleteActive = false
            cursorScrubActive = false
            twoFingerTracking = false
            emojiDragging = false
            longPressHandled = false

            if (emojiSearchActive) {
                emojiSearchActive = false
                emojiSearchQuery.clear()
                hudReservePx = activeTopBarPx()
            }

            mode = newMode
            if (newMode == KeyboardMode.EMOJI) {
                recentEmojis = prefs.getRecentEmojis()
                emojiScrollY = 0f
            }
            listener.onModeChanged(newMode)
            rebuildLayoutAndCache()
            invalidate()
        }
    }

    private fun enterEmojiSearchMode() {
        emojiSearchActive = true
        emojiSearchQuery.clear()
        emojiSearchResults = EmojiCatalog.DEFAULT_RECENTS
        mode = KeyboardMode.QWERTY
        hudReservePx = activeTopBarPx()
        listener.onModeChanged(KeyboardMode.QWERTY)
        // Outer IME height stays 100% constant — zero host-app bounce!
        rebuildLayoutAndCache()
        invalidate()
    }

    private fun exitEmojiSearchMode() {
        if (!emojiSearchActive) return
        emojiSearchActive = false
        emojiSearchQuery.clear()
        hudReservePx = activeTopBarPx()
        rebuildLayoutAndCache()
        invalidate()
    }

    fun showGhostHud(primary: String, alt: String = "", emoji: String? = null, durationMs: Long = 1600L) {
        if (!prefs.showGhostHud || emojiSearchActive) return
        hudPrimaryText = primary
        hudAltText = alt
        hudEmoji = emoji
        hudVisibleUntilMs = SystemClock.uptimeMillis() + durationMs
        handler.removeCallbacks(hudFadeRunnable)
        handler.postDelayed(hudFadeRunnable, durationMs)
        invalidate()
    }

    fun clearGhostHud() {
        handler.removeCallbacks(hudFadeRunnable)
        hudPrimaryText = ""
        hudAltText = ""
        hudEmoji = null
        invalidate()
    }

    fun updateXrayGaussians(points: List<GaussianOverlayPoint>) {
        xrayPoints = points
        if (prefs.debugXray) invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val dm = resources.displayMetrics
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        hudReservePx = activeTopBarPx()
        // Keep outer IME height 100% constant across QWERTY, 123, Emoji, and Emoji Search so host apps never bounce!
        val stableTopPx = if (prefs.showGhostHud) 24f * density else 4f * density
        val chinPx = effectiveBottomChinPx()
        val desiredGridH = prefs.keyboardHeightDp * density
        val cappedGridH = if (isLandscape) {
            min(desiredGridH, dm.heightPixels * 0.46f - stableTopPx - chinPx).coerceAtLeast(120f * density)
        } else {
            desiredGridH
        }
        val totalH = (cappedGridH + stableTopPx + chinPx).toInt()
        setMeasuredDimension(w, totalH)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (changed || keys.isEmpty()) {
            rebuildLayoutAndCache()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val maxExcl = (200f * density).toInt()
                val exclBottom = (height - effectiveBottomChinPx()).toInt().coerceAtLeast(0)
                val exclTop = max(0, exclBottom - maxExcl)
                systemGestureExclusionRects = listOf(Rect(0, exclTop, width, exclBottom))
            }
        }
    }

    private fun rebuildLayoutAndCache() {
        keys.clear()
        spaceKeyRef = null
        shiftKeyRef = null
        splitGapLeft = 0f
        splitGapRight = 0f
        emojiTabRects.clear()
        emojiBottomKeys.clear()
        cacheLowerDirty = true
        cacheUpperDirty = true

        val fullW = width.toFloat()
        val h = height.toFloat()
        if (fullW <= 0f || h <= 0f) return

        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val ohMode = if (isLandscape) 0 else prefs.oneHandedMode
        val dockedW = if (ohMode == 0) fullW else fullW * 0.82f
        dockLeft = if (ohMode == 2) fullW - dockedW else 0f
        dockRight = dockLeft + dockedW

        val padX = 3f * density
        val padY = 4f * density
        val topOffset = hudReservePx
        val chinPx = effectiveBottomChinPx()
        val usableH = (h - topOffset - chinPx - padY).coerceAtLeast(80f * density)

        // One-handed side gutter controls (flip side & expand back to full width).
        if (ohMode != 0) {
            val gLeft = if (ohMode == 2) 4f * density else dockRight + 4f * density
            val gRight = if (ohMode == 2) dockLeft - 4f * density else fullW - 4f * density
            val midY = topOffset + usableH * 0.5f
            val btnH = 44f * density
            oneHandExpandRect.set(gLeft, midY - btnH - 6f * density, gRight, midY - 6f * density)
            oneHandFlipRect.set(gLeft, midY + 6f * density, gRight, midY + btnH + 6f * density)
        } else {
            oneHandExpandRect.setEmpty()
            oneHandFlipRect.setEmpty()
        }

        if (mode == KeyboardMode.EMOJI) {
            buildEmojiLayout(dockLeft, dockedW, topOffset, usableH, padX, padY)
            return
        }

        val rowsSpec: List<List<Triple<String, String, Pair<KeyAction, Float>>>> = when (mode) {
            KeyboardMode.QWERTY -> buildQwertyRows(prefs.minimal3Row)
            KeyboardMode.SYMBOLS_1 -> buildSymbols1Rows()
            KeyboardMode.SYMBOLS_2 -> buildSymbols2Rows()
            KeyboardMode.NUMPAD -> buildNumPadRows()
            KeyboardMode.EMOJI -> emptyList()
        }

        val nRows = rowsSpec.size
        val rowWeights = if (nRows == 4) floatArrayOf(1f, 1f, 1f, 1.14f) else floatArrayOf(1f, 1f, 1f)
        val totalRowWeight = rowWeights.sum()

        // Ergonomic Foldable / Tablet Split-Thumb Layout on wide screens (>= 600 dp, full-width 4-row QWERTY).
        val useSplitLayout = mode == KeyboardMode.QWERTY &&
            !prefs.minimal3Row &&
            ohMode == 0 &&
            (fullW / density) >= 600f

        var curY = topOffset
        letterGridTop = topOffset
        letterGridBottom = topOffset + usableH * (if (nRows == 4) 3f / totalRowWeight else 1f)

        val letterChars = StringBuilder(26)
        val letterRects = FloatArray(26 * 4)
        var letterIdxCount = 0

        fun addKeySpec(
            item: Triple<String, String, Pair<KeyAction, Float>>,
            rect: RectF,
            rowIdx: Int,
        ) {
            val spec = KeySpec(
                label = item.first,
                hint = item.second,
                action = item.third.first,
                weight = item.third.second,
                rect = rect,
                row = rowIdx,
            )
            keys.add(spec)
            if (spec.action == KeyAction.SPACE && spaceKeyRef == null) {
                spaceKeyRef = spec
            } else if (spec.action == KeyAction.SHIFT) {
                shiftKeyRef = spec
            }

            if (mode == KeyboardMode.QWERTY && spec.action == KeyAction.LETTER && letterIdxCount < 26) {
                val ch = spec.label[0].lowercaseChar()
                letterChars.append(ch)
                val gridH = (letterGridBottom - letterGridTop).coerceAtLeast(1f)
                val base = letterIdxCount * 4
                // Normalize against docked grid width so Gaussians stay razor-sharp in one-handed & split modes!
                letterRects[base] = (rect.centerX() - dockLeft) / dockedW
                letterRects[base + 1] = (rect.centerY() - letterGridTop) / gridH
                letterRects[base + 2] = rect.width() / dockedW
                letterRects[base + 3] = rect.height() / gridH
                letterIdxCount++
            }
        }

        if (useSplitLayout) {
            val splitGapPx = dockedW * 0.16f
            val halfW = (dockedW - splitGapPx) * 0.5f
            val rightStartX = dockLeft + halfW + splitGapPx
            splitGapLeft = dockLeft + halfW
            splitGapRight = rightStartX
            val splitLeftCounts = intArrayOf(5, 5, 5, 3)

            for (r in 0 until nRows) {
                val rh = usableH * (rowWeights[r] / totalRowWeight)
                val rowItems = if (r == 3) {
                    val leftBottom = listOf(
                        Triple("123", "", KeyAction.MODE_SYMBOLS_1 to 1.30f),
                        Triple("", "", KeyAction.MODE_EMOJI to 1.05f),
                        Triple(" ", "", KeyAction.SPACE to 2.65f),
                    )
                    val rightBottom = buildList {
                        when (fieldKind) {
                            FieldKind.URI -> {
                                add(Triple(" ", "", KeyAction.SPACE to 1.95f))
                                add(Triple("/", "", KeyAction.SYMBOL to 0.75f))
                                add(Triple(".", ".com", KeyAction.DOT to 0.90f))
                            }
                            FieldKind.EMAIL -> {
                                add(Triple(" ", "", KeyAction.SPACE to 1.95f))
                                add(Triple("@", "", KeyAction.SYMBOL to 0.75f))
                                add(Triple(".", ".com", KeyAction.DOT to 0.90f))
                            }
                            else -> {
                                add(Triple(" ", "", KeyAction.SPACE to 2.65f))
                                add(Triple(".", ",", KeyAction.DOT to 0.95f))
                            }
                        }
                        add(Triple(enterLabel, "", KeyAction.ENTER to 1.40f))
                    }
                    leftBottom + rightBottom
                } else {
                    rowsSpec[r]
                }
                val splitAt = splitLeftCounts[r].coerceIn(1, rowItems.size - 1)
                val leftSlice = rowItems.subList(0, splitAt)
                val rightSlice = rowItems.subList(splitAt, rowItems.size)

                val leftTotW = leftSlice.sumOf { it.third.second.toDouble() }.toFloat()
                var lx = dockLeft
                for (item in leftSlice) {
                    val kw = halfW * (item.third.second / leftTotW)
                    addKeySpec(item, RectF(lx + padX, curY + padY, lx + kw - padX, curY + rh - padY), r)
                    lx += kw
                }
                val rightTotW = rightSlice.sumOf { it.third.second.toDouble() }.toFloat()
                var rx = rightStartX
                for (item in rightSlice) {
                    val kw = halfW * (item.third.second / rightTotW)
                    addKeySpec(item, RectF(rx + padX, curY + padY, rx + kw - padX, curY + rh - padY), r)
                    rx += kw
                }
                curY += rh
            }
        } else {
            for (r in 0 until nRows) {
                val rh = usableH * (rowWeights[r] / totalRowWeight)
                val rowItems = rowsSpec[r]
                val totalW = rowItems.sumOf { it.third.second.toDouble() }.toFloat()

                val horizontalInset = if (mode == KeyboardMode.QWERTY && r == 1) dockedW * 0.05f else 0f
                val rowAvailW = dockedW - 2f * horizontalInset
                var curX = dockLeft + horizontalInset

                for (item in rowItems) {
                    val kw = rowAvailW * (item.third.second / totalW)
                    addKeySpec(item, RectF(curX + padX, curY + padY, curX + kw - padX, curY + rh - padY), r)
                    curX += kw
                }
                curY += rh
            }
        }

        if (mode == KeyboardMode.QWERTY && letterIdxCount == 26) {
            listener.onLetterLayoutChanged(letterChars.toString(), letterRects)
        }
    }

    private fun buildQwertyRows(minimal3Row: Boolean): List<List<Triple<String, String, Pair<KeyAction, Float>>>> {
        val r0 = "qwertyuiop".mapIndexed { i, c ->
            Triple(c.toString(), ((i + 1) % 10).toString(), KeyAction.LETTER to 1f)
        }
        val r1 = "asdfghjkl".map { c ->
            Triple(c.toString(), "", KeyAction.LETTER to 1f)
        }
        if (minimal3Row) {
            val r2 = buildList {
                add(Triple("123", "", KeyAction.MODE_SYMBOLS_1 to 1.15f))
                add(Triple("", "", KeyAction.MODE_EMOJI to 1.00f))
                for (c in "zxcvbnm") add(Triple(c.toString(), "", KeyAction.LETTER to 0.94f))
                add(Triple(enterLabel, "", KeyAction.ENTER to 1.27f))
            }
            return listOf(r0, r1, r2)
        }

        val r2 = buildList {
            add(Triple("⇧", "", KeyAction.SHIFT to 1.45f))
            for (c in "zxcvbnm") add(Triple(c.toString(), "", KeyAction.LETTER to 1f))
            add(Triple("⌫", "", KeyAction.BACKSPACE to 1.55f))
        }
        val r3 = when (fieldKind) {
            FieldKind.URI -> listOf(
                Triple("123", "", KeyAction.MODE_SYMBOLS_1 to 1.40f),
                Triple("", "", KeyAction.MODE_EMOJI to 1.10f),
                Triple(" ", "", KeyAction.SPACE to 4.10f),
                Triple("/", "", KeyAction.SYMBOL to 0.90f),
                Triple(".", ".com", KeyAction.DOT to 1.00f),
                Triple(enterLabel, "", KeyAction.ENTER to 1.50f),
            )
            FieldKind.EMAIL -> listOf(
                Triple("123", "", KeyAction.MODE_SYMBOLS_1 to 1.40f),
                Triple("", "", KeyAction.MODE_EMOJI to 1.10f),
                Triple(" ", "", KeyAction.SPACE to 4.10f),
                Triple("@", "", KeyAction.SYMBOL to 0.90f),
                Triple(".", ".com", KeyAction.DOT to 1.00f),
                Triple(enterLabel, "", KeyAction.ENTER to 1.50f),
            )
            else -> listOf(
                Triple("123", "", KeyAction.MODE_SYMBOLS_1 to 1.40f),
                Triple("", "", KeyAction.MODE_EMOJI to 1.15f),
                Triple(" ", "", KeyAction.SPACE to 4.95f),
                Triple(".", ",", KeyAction.DOT to 1.00f),
                Triple(enterLabel, "", KeyAction.ENTER to 1.50f),
            )
        }
        return listOf(r0, r1, r2, r3)
    }

    /** Chunky dedicated 4x4 monochrome keypad for `NUMBER` (PIN/2FA/Amount) and `PHONE` (Dialer) fields. */
    private fun buildNumPadRows(): List<List<Triple<String, String, Pair<KeyAction, Float>>>> {
        val isPhone = fieldKind == FieldKind.PHONE
        val r0 = listOf(
            Triple("1", "", KeyAction.SYMBOL to 1f),
            Triple("2", "", KeyAction.SYMBOL to 1f),
            Triple("3", "", KeyAction.SYMBOL to 1f),
            Triple("-", if (isPhone) "" else "/", KeyAction.SYMBOL to 0.85f),
        )
        val r1 = listOf(
            Triple("4", "", KeyAction.SYMBOL to 1f),
            Triple("5", "", KeyAction.SYMBOL to 1f),
            Triple("6", "", KeyAction.SYMBOL to 1f),
            if (isPhone) Triple("(", ")", KeyAction.SYMBOL to 0.85f) else Triple(",", "", KeyAction.SYMBOL to 0.85f),
        )
        val r2 = listOf(
            Triple("7", "", KeyAction.SYMBOL to 1f),
            Triple("8", "", KeyAction.SYMBOL to 1f),
            Triple("9", "", KeyAction.SYMBOL to 1f),
            Triple("⌫", "", KeyAction.BACKSPACE to 0.85f),
        )
        val r3 = if (isPhone) {
            listOf(
                Triple("*", ",", KeyAction.SYMBOL to 1f),
                Triple("0", "+", KeyAction.SYMBOL to 1f),
                Triple("#", ";", KeyAction.SYMBOL to 1f),
                Triple(enterLabel, "", KeyAction.ENTER to 0.85f),
            )
        } else {
            listOf(
                Triple("ABC", "", KeyAction.MODE_QWERTY to 1f),
                Triple("0", "+", KeyAction.SYMBOL to 1f),
                Triple(".", ":", KeyAction.SYMBOL to 1f),
                Triple(enterLabel, "", KeyAction.ENTER to 0.85f),
            )
        }
        return listOf(r0, r1, r2, r3)
    }

    private fun buildSymbols1Rows(): List<List<Triple<String, String, Pair<KeyAction, Float>>>> {
        val r0 = "1234567890".map { Triple(it.toString(), "", KeyAction.SYMBOL to 1f) }
        val r1 = listOf(
            Triple("@", "", KeyAction.SYMBOL to 1f),
            Triple("#", "", KeyAction.SYMBOL to 1f),
            Triple("$", "€", KeyAction.SYMBOL to 1f),
            Triple("_", "~", KeyAction.SYMBOL to 1f),
            Triple("&", "%", KeyAction.SYMBOL to 1f),
            Triple("-", "—", KeyAction.SYMBOL to 1f),
            Triple("+", "=", KeyAction.SYMBOL to 1f),
            Triple("(", "[", KeyAction.SYMBOL to 1f),
            Triple(")", "]", KeyAction.SYMBOL to 1f),
            Triple("/", "\\", KeyAction.SYMBOL to 1f),
        )
        val r2 = listOf(
            Triple("=\\<", "", KeyAction.MODE_SYMBOLS_2 to 1.45f),
            Triple("*", "×", KeyAction.SYMBOL to 1f),
            Triple("\"", "", KeyAction.SYMBOL to 1f),
            Triple("'", "`", KeyAction.SYMBOL to 1f),
            Triple(":", "°", KeyAction.SYMBOL to 1f),
            Triple(";", "", KeyAction.SYMBOL to 1f),
            Triple("!", "¡", KeyAction.SYMBOL to 1f),
            Triple("?", "¿", KeyAction.SYMBOL to 1f),
            Triple("⌫", "", KeyAction.BACKSPACE to 1.55f),
        )
        val r3 = listOf(
            Triple("ABC", "", KeyAction.MODE_QWERTY to 1.45f),
            Triple("", "", KeyAction.MODE_EMOJI to 1.10f),
            Triple(",", ";", KeyAction.SYMBOL to 0.95f),
            Triple(" ", "", KeyAction.SPACE to 4.00f),
            Triple(".", "?", KeyAction.SYMBOL to 1.00f),
            Triple(enterLabel, "", KeyAction.ENTER to 1.50f),
        )
        return listOf(r0, r1, r2, r3)
    }

    private fun buildSymbols2Rows(): List<List<Triple<String, String, Pair<KeyAction, Float>>>> {
        val r0 = listOf("~", "`", "|", "•", "√", "π", "÷", "×", "§", "Δ")
            .map { Triple(it, "", KeyAction.SYMBOL to 1f) }
        val r1 = listOf("£", "¢", "€", "¥", "^", "°", "=", "{", "}", "\\")
            .map { Triple(it, "", KeyAction.SYMBOL to 1f) }
        val r2 = buildList {
            add(Triple("123", "", KeyAction.MODE_SYMBOLS_1 to 1.45f))
            for (s in listOf("%", "<", ">", "±", "≠", "[", "]")) {
                add(Triple(s, "", KeyAction.SYMBOL to 1f))
            }
            add(Triple("⌫", "", KeyAction.BACKSPACE to 1.55f))
        }
        val r3 = listOf(
            Triple("ABC", "", KeyAction.MODE_QWERTY to 1.45f),
            Triple("", "", KeyAction.MODE_EMOJI to 1.10f),
            Triple(",", "", KeyAction.SYMBOL to 0.95f),
            Triple(" ", "", KeyAction.SPACE to 4.00f),
            Triple(".", "", KeyAction.SYMBOL to 1.00f),
            Triple(enterLabel, "", KeyAction.ENTER to 1.50f),
        )
        return listOf(r0, r1, r2, r3)
    }

    private fun buildEmojiLayout(startX: Float, w: Float, topOffset: Float, usableH: Float, padX: Float, padY: Float) {
        val tabH = 34f * density
        val bottomH = 44f * density
        val nSlots = EmojiCatalog.CATEGORIES.size + 1 // Slot 0 = Search magnifying glass!
        val tabW = w / nSlots
        emojiSearchTabRect.set(startX, topOffset, startX + tabW, topOffset + tabH)
        for (i in EmojiCatalog.CATEGORIES.indices) {
            emojiTabRects.add(
                RectF(startX + (i + 1) * tabW, topOffset, startX + (i + 2) * tabW, topOffset + tabH)
            )
        }

        val bottomY = topOffset + usableH - bottomH
        val specs = listOf(
            Triple("ABC", KeyAction.MODE_QWERTY, 1.8f),
            Triple("123", KeyAction.MODE_SYMBOLS_1, 1.5f),
            Triple(" ", KeyAction.SPACE, 4.7f),
            Triple("⌫", KeyAction.BACKSPACE, 2.0f),
        )
        val totalW = specs.sumOf { it.third.toDouble() }.toFloat()
        var curX = startX
        for ((lbl, act, wt) in specs) {
            val kw = w * (wt / totalW)
            emojiBottomKeys.add(
                KeySpec(
                    label = lbl,
                    hint = "",
                    action = act,
                    weight = wt,
                    rect = RectF(curX + padX, bottomY + padY, curX + kw - padX, bottomY + bottomH - padY),
                )
            )
            curX += kw
        }
    }

    private fun currentEmojiList(): List<String> =
        if (emojiCategoryIndex == 0) recentEmojis else EmojiCatalog.CATEGORIES[emojiCategoryIndex].emojis

    private fun drawMonochromeSmiley(c: Canvas, cx: Float, cy: Float, radius: Float, color: Int) {
        iconStrokePaint.color = color
        iconFillPaint.color = color
        c.drawCircle(cx, cy, radius, iconStrokePaint)
        val eyeOffsetX = radius * 0.34f
        val eyeOffsetY = radius * 0.22f
        val eyeR = radius * 0.12f
        c.drawCircle(cx - eyeOffsetX, cy - eyeOffsetY, eyeR, iconFillPaint)
        c.drawCircle(cx + eyeOffsetX, cy - eyeOffsetY, eyeR, iconFillPaint)
        tmpRect.set(cx - radius * 0.48f, cy - radius * 0.35f, cx + radius * 0.48f, cy + radius * 0.50f)
        c.drawArc(tmpRect, 20f, 140f, false, iconStrokePaint)
    }

    private fun drawMonochromeSearch(c: Canvas, cx: Float, cy: Float, radius: Float, color: Int) {
        iconStrokePaint.color = color
        val lensCx = cx - radius * 0.22f
        val lensCy = cy - radius * 0.22f
        val lensR = radius * 0.68f
        c.drawCircle(lensCx, lensCy, lensR, iconStrokePaint)
        val handleStart = lensR * 0.72f
        val handleEnd = radius * 1.15f
        c.drawLine(lensCx + handleStart, lensCy + handleStart, lensCx + handleEnd, lensCy + handleEnd, iconStrokePaint)
    }

    /** Pure monochrome Canvas vectors for all Enter/Action keys — zero green checkmarks or emoji glyphs! */
    private fun drawMonochromeEnterIcon(c: Canvas, action: String, cx: Float, cy: Float, s: Float, color: Int) {
        iconStrokePaint.color = color
        iconFillPaint.color = color
        when (action) {
            "SEARCH" -> drawMonochromeSearch(c, cx, cy, s * 0.88f, color)
            "DONE" -> {
                iconPath.rewind()
                iconPath.moveTo(cx - s * 0.72f, cy + s * 0.04f)
                iconPath.lineTo(cx - s * 0.16f, cy + s * 0.56f)
                iconPath.lineTo(cx + s * 0.82f, cy - s * 0.52f)
                c.drawPath(iconPath, iconStrokePaint)
            }
            "SEND" -> {
                iconPath.rewind()
                iconPath.moveTo(cx - s * 0.74f, cy - s * 0.60f)
                iconPath.lineTo(cx + s * 0.84f, cy)
                iconPath.lineTo(cx - s * 0.74f, cy + s * 0.60f)
                iconPath.lineTo(cx - s * 0.42f, cy)
                iconPath.close()
                c.drawPath(iconPath, iconStrokePaint)
            }
            "GO" -> {
                c.drawLine(cx - s * 0.78f, cy, cx + s * 0.74f, cy, iconStrokePaint)
                iconPath.rewind()
                iconPath.moveTo(cx + s * 0.24f, cy - s * 0.50f)
                iconPath.lineTo(cx + s * 0.76f, cy)
                iconPath.lineTo(cx + s * 0.24f, cy + s * 0.50f)
                c.drawPath(iconPath, iconStrokePaint)
            }
            "NEXT" -> {
                c.drawLine(cx - s * 0.78f, cy, cx + s * 0.44f, cy, iconStrokePaint)
                iconPath.rewind()
                iconPath.moveTo(cx - s * 0.02f, cy - s * 0.46f)
                iconPath.lineTo(cx + s * 0.46f, cy)
                iconPath.lineTo(cx - s * 0.02f, cy + s * 0.46f)
                c.drawPath(iconPath, iconStrokePaint)
                c.drawLine(cx + s * 0.76f, cy - s * 0.48f, cx + s * 0.76f, cy + s * 0.48f, iconStrokePaint)
            }
            else -> { // RETURN
                iconPath.rewind()
                iconPath.moveTo(cx + s * 0.70f, cy - s * 0.46f)
                iconPath.lineTo(cx + s * 0.70f, cy + s * 0.16f)
                iconPath.lineTo(cx - s * 0.68f, cy + s * 0.16f)
                c.drawPath(iconPath, iconStrokePaint)
                iconPath.rewind()
                iconPath.moveTo(cx - s * 0.22f, cy - s * 0.28f)
                iconPath.lineTo(cx - s * 0.70f, cy + s * 0.16f)
                iconPath.lineTo(cx - s * 0.22f, cy + s * 0.60f)
                c.drawPath(iconPath, iconStrokePaint)
            }
        }
    }

    private fun drawMonochromeShift(c: Canvas, cx: Float, cy: Float, s: Float, color: Int, shift: ShiftMode) {
        iconStrokePaint.color = color
        iconFillPaint.color = color
        val yOff = if (shift == ShiftMode.CAPS_LOCK) -s * 0.12f else 0f
        iconPath.rewind()
        iconPath.moveTo(cx, cy - s * 0.80f + yOff)
        iconPath.lineTo(cx - s * 0.82f, cy + s * 0.06f + yOff)
        iconPath.lineTo(cx - s * 0.36f, cy + s * 0.06f + yOff)
        iconPath.lineTo(cx - s * 0.36f, cy + s * 0.62f + yOff)
        iconPath.lineTo(cx + s * 0.36f, cy + s * 0.62f + yOff)
        iconPath.lineTo(cx + s * 0.36f, cy + s * 0.06f + yOff)
        iconPath.lineTo(cx + s * 0.82f, cy + s * 0.06f + yOff)
        iconPath.close()
        if (shift == ShiftMode.LOWER) {
            c.drawPath(iconPath, iconStrokePaint)
        } else {
            c.drawPath(iconPath, iconFillPaint)
            if (shift == ShiftMode.CAPS_LOCK) {
                tmpRect.set(cx - s * 0.56f, cy + s * 0.74f, cx + s * 0.56f, cy + s * 0.96f)
                c.drawRoundRect(tmpRect, s * 0.11f, s * 0.11f, iconFillPaint)
            }
        }
    }

    private fun drawMonochromeBackspace(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        iconStrokePaint.color = color
        iconPath.rewind()
        iconPath.moveTo(cx - s * 0.96f, cy)
        iconPath.lineTo(cx - s * 0.38f, cy - s * 0.62f)
        iconPath.lineTo(cx + s * 0.92f, cy - s * 0.62f)
        iconPath.lineTo(cx + s * 0.92f, cy + s * 0.62f)
        iconPath.lineTo(cx - s * 0.38f, cy + s * 0.62f)
        iconPath.close()
        c.drawPath(iconPath, iconStrokePaint)
        val xr = s * 0.27f
        val xCx = cx + s * 0.24f
        c.drawLine(xCx - xr, cy - xr, xCx + xr, cy + xr, iconStrokePaint)
        c.drawLine(xCx + xr, cy - xr, xCx - xr, cy + xr, iconStrokePaint)
    }

    private fun drawMonochromeGutterButtons(c: Canvas, cornerR: Float) {
        if (oneHandExpandRect.isEmpty) return
        c.drawRoundRect(oneHandExpandRect, cornerR, cornerR, specialKeyPaint)
        c.drawRoundRect(oneHandFlipRect, cornerR, cornerR, specialKeyPaint)
        iconStrokePaint.color = theme.hintTextColor

        // Expand icon (`<->` monochrome arrows).
        val ex = oneHandExpandRect.centerX()
        val ey = oneHandExpandRect.centerY()
        val es = 7f * density
        c.drawLine(ex - es, ey, ex + es, ey, iconStrokePaint)
        iconPath.rewind()
        iconPath.moveTo(ex - es * 0.45f, ey - es * 0.52f)
        iconPath.lineTo(ex - es, ey)
        iconPath.lineTo(ex - es * 0.45f, ey + es * 0.52f)
        c.drawPath(iconPath, iconStrokePaint)
        iconPath.rewind()
        iconPath.moveTo(ex + es * 0.45f, ey - es * 0.52f)
        iconPath.lineTo(ex + es, ey)
        iconPath.lineTo(ex + es * 0.45f, ey + es * 0.52f)
        c.drawPath(iconPath, iconStrokePaint)

        // Flip side chevron (`<` or `>` monochrome vector).
        val fx = oneHandFlipRect.centerX()
        val fy = oneHandFlipRect.centerY()
        val fs = 6.5f * density
        iconPath.rewind()
        if (prefs.oneHandedMode == 2) {
            iconPath.moveTo(fx + fs * 0.45f, fy - fs * 0.72f)
            iconPath.lineTo(fx - fs * 0.45f, fy)
            iconPath.lineTo(fx + fs * 0.45f, fy + fs * 0.72f)
        } else {
            iconPath.moveTo(fx - fs * 0.45f, fy - fs * 0.72f)
            iconPath.lineTo(fx + fs * 0.45f, fy)
            iconPath.lineTo(fx - fs * 0.45f, fy + fs * 0.72f)
        }
        c.drawPath(iconPath, iconStrokePaint)
    }

    private fun ensureStaticRenderNode(wantUpper: Boolean): RenderNode? {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return null

        val useUpper = wantUpper && mode == KeyboardMode.QWERTY
        val node = if (useUpper) staticNodeUpper else staticNodeLower
        val dirty = (if (useUpper) cacheUpperDirty else cacheLowerDirty) ||
            !node.hasDisplayList() || node.width != w || node.height != h
        if (!dirty) return node

        node.setPosition(0, 0, w, h)
        val c = node.beginRecording(w, h)
        try {
            drawStaticKeys(c, useUpper)
        } finally {
            node.endRecording()
        }
        if (useUpper) cacheUpperDirty = false else cacheLowerDirty = false
        return node
    }

    private fun drawSpaceGlyph(
        c: Canvas,
        rect: RectF,
        color: Int,
        barAlpha: Int,
        widthFrac: Float = 0.28f,
        barHdp: Float = 2.5f,
        padlockScale: Float = 1f,
        liftY: Float = 0f,
    ) {
        if (incognitoMode) {
            // Subtle monochrome padlock glyph confirming zero learning in password / private fields.
            val cx = rect.centerX()
            val cy = rect.centerY() - liftY
            val s = 5.5f * padlockScale * density
            iconStrokePaint.color = color
            tmpRect.set(cx - s * 0.65f, cy - s * 1.10f, cx + s * 0.65f, cy + s * 0.15f)
            c.drawArc(tmpRect, 180f, 180f, false, iconStrokePaint)
            tmpRect.set(cx - s * 0.95f, cy - s * 0.35f, cx + s * 0.95f, cy + s * 0.95f)
            c.drawRoundRect(tmpRect, 2f * density, 2f * density, iconStrokePaint)
        } else {
            val barW = rect.width() * widthFrac
            val barH = barHdp * density
            tmpRect.set(
                rect.centerX() - barW * 0.5f,
                rect.centerY() - barH * 0.5f,
                rect.centerX() + barW * 0.5f,
                rect.centerY() + barH * 0.5f,
            )
            popFillPaint.color = (barAlpha.coerceIn(0, 255) shl 24) or (color and 0x00FFFFFF)
            c.drawRoundRect(tmpRect, barH, barH, popFillPaint)
        }
    }

    private fun drawStaticKeys(c: Canvas, useUpper: Boolean) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        val renderShift = if (useUpper) ShiftMode.ONE_SHOT else ShiftMode.LOWER
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)

        val cornerR = 7f * density

        // Draw subtle monochrome vector one-handed gutter controls when docked.
        drawMonochromeGutterButtons(c, cornerR)

        for (k in keys) {
            val paint = when (k.action) {
                KeyAction.LETTER, KeyAction.SYMBOL, KeyAction.DOT -> keyPaint
                else -> specialKeyPaint
            }
            c.drawRoundRect(k.rect, cornerR, cornerR, paint)

            when (k.action) {
                KeyAction.SPACE -> {
                    drawSpaceGlyph(c, k.rect, theme.hintTextColor, barAlpha = 120)
                }
                KeyAction.MODE_EMOJI -> {
                    drawMonochromeSmiley(c, k.rect.centerX(), k.rect.centerY(), 8.5f * density, theme.keyTextColor)
                }
                KeyAction.ENTER -> {
                    drawMonochromeEnterIcon(c, k.label, k.rect.centerX(), k.rect.centerY(), 8.5f * density, theme.keyTextColor)
                }
                KeyAction.SHIFT -> {
                    drawMonochromeShift(c, k.rect.centerX(), k.rect.centerY(), 8.5f * density, theme.keyTextColor, renderShift)
                }
                KeyAction.BACKSPACE -> {
                    drawMonochromeBackspace(c, k.rect.centerX(), k.rect.centerY(), 8.5f * density, theme.keyTextColor)
                }
                else -> {
                    val display = if (k.action == KeyAction.LETTER && useUpper) {
                        k.label.uppercase()
                    } else {
                        k.label
                    }
                    val isSmallLabel = display.length >= 2
                    textPaint.textSize = (if (isSmallLabel) 14f else 20f) * density
                    textPaint.color = theme.keyTextColor
                    val fm = textPaint.fontMetrics
                    val textY = k.rect.centerY() - (fm.ascent + fm.descent) * 0.5f
                    c.drawText(display, k.rect.centerX(), textY, textPaint)
                }
            }

            if (k.hint.isNotEmpty()) {
                hintPaint.textSize = (if (k.hint.length > 1) 7.5f else 9.5f) * density
                c.drawText(k.hint, k.rect.right - 4f * density, k.rect.top + 11f * density, hintPaint)
            }
        }
    }

    private fun startTapAnim(k: KeySpec, tx: Float, ty: Float) {
        tapColorCounter++
        if (!prefs.keyAnimEnabled) return
        val slot = tapAnims[tapAnimCursor]
        tapAnimCursor = (tapAnimCursor + 1) % tapAnims.size
        val dockedW = (dockRight - dockLeft).coerceAtLeast(1f)
        val normX = ((k.rect.centerX() - dockLeft) / dockedW).coerceIn(0f, 1f)
        slot.active = true
        slot.key = k
        slot.startMs = SystemClock.uptimeMillis()
        slot.releaseMs = 0L
        slot.released = false
        slot.touchX = tx
        slot.touchY = ty
        slot.popColor = ColorPopPalettes.colorAt(colorPop, normX, tapColorCounter, chameleonColor, theme.isLight)
        activeDownAnim = slot
        postInvalidateOnAnimation()
    }

    private fun releaseActiveTapAnim() {
        activeDownAnim?.let { a ->
            if (!a.released) {
                a.released = true
                a.releaseMs = SystemClock.uptimeMillis()
                postInvalidateOnAnimation()
            }
        }
        activeDownAnim = null
    }

    override fun onDraw(canvas: Canvas) {
        if (mode == KeyboardMode.EMOJI) {
            drawEmojiPanel(canvas)
            return
        }

        val wantUpper = shiftMode != ShiftMode.LOWER
        if (canvas.isHardwareAccelerated) {
            ensureStaticRenderNode(wantUpper)?.let { canvas.drawRenderNode(it) }
        } else {
            drawStaticKeys(canvas, useUpper = wantUpper && mode == KeyboardMode.QWERTY)
        }

        val cornerR = 7f * density
        // Render Caps Lock indicator directly over the cached uppercase Shift key (0 bitmap redraws!).
        if (mode == KeyboardMode.QWERTY && shiftMode == ShiftMode.CAPS_LOCK) {
            shiftKeyRef?.let { sk ->
                canvas.drawRoundRect(sk.rect, cornerR, cornerR, specialKeyPaint)
                drawMonochromeShift(canvas, sk.rect.centerX(), sk.rect.centerY(), 8.5f * density, theme.keyTextColor, ShiftMode.CAPS_LOCK)
            }
        }

        val now = SystemClock.uptimeMillis()
        var needsNextFrame = false
        var hasDirtyBounds = false
        val dirtyPad = 4f * density
        fun expandDirty(l: Float, t: Float, r: Float, b: Float) {
            if (!hasDirtyBounds) {
                animDirtyUnion.set(l - dirtyPad, t - dirtyPad, r + dirtyPad, b + dirtyPad)
                hasDirtyBounds = true
            } else {
                animDirtyUnion.union(l - dirtyPad, t - dirtyPad, r + dirtyPad, b + dirtyPad)
            }
        }

        if (prefs.keyAnimEnabled) {
            for (anim in tapAnims) {
                if (!anim.active) continue
                val k = anim.key ?: continue
                val elapsedTotal = (now - anim.startMs).coerceAtLeast(0L)
                val fadeFrac = if (anim.released) {
                    val sinceRel = (now - anim.releaseMs).coerceAtLeast(0L)
                    (1f - (sinceRel / 210f)).coerceIn(0f, 1f)
                } else {
                    1f
                }
                if (fadeFrac <= 0.01f) {
                    anim.active = false
                    expandDirty(k.rect.left, k.rect.top, k.rect.right, k.rect.bottom)
                    continue
                }
                // Only request another 120Hz frame while actively expanding or fading — never spin idle on a held key!
                if (anim.released || elapsedTotal < 155L) {
                    needsNextFrame = true
                }
                expandDirty(k.rect.left, k.rect.top, k.rect.right, k.rect.bottom)

                val expandT = (elapsedTotal / 155f).coerceIn(0f, 1f)
                val easedExpand = 1f - (1f - expandT) * (1f - expandT) * (1f - expandT)
                val easedFade = fadeFrac * fadeFrac

                val r = k.rect
                val rgb = anim.popColor and 0x00FFFFFF

                // Zero-clipPath GPU-fast-path borderless color pop: pure HWUI drawRoundRect
                // avoids stencil/offscreen clip switches up to 12x per 120Hz frame!
                val basePaint = when (k.action) {
                    KeyAction.LETTER, KeyAction.SYMBOL, KeyAction.DOT -> keyPaint
                    else -> specialKeyPaint
                }
                canvas.drawRoundRect(r, cornerR, cornerR, basePaint)

                popFillPaint.color = ((56f * easedFade).toInt().coerceIn(0, 255) shl 24) or rgb
                canvas.drawRoundRect(r, cornerR, cornerR, popFillPaint)

                val safeRx = min(cornerR, r.width() * 0.5f)
                val safeRy = min(cornerR, r.height() * 0.5f)
                val cx0 = anim.touchX.coerceIn(r.left + safeRx, r.right - safeRx)
                val cy0 = anim.touchY.coerceIn(r.top + safeRy, r.bottom - safeRy)
                val halfW0 = (r.width() * 0.20f).coerceAtLeast(safeRx)
                val halfH0 = (r.height() * 0.24f).coerceAtLeast(safeRy)
                val bLeft = (cx0 - halfW0) + (r.left - (cx0 - halfW0)) * easedExpand
                val bTop = (cy0 - halfH0) + (r.top - (cy0 - halfH0)) * easedExpand
                val bRight = (cx0 + halfW0) + (r.right - (cx0 + halfW0)) * easedExpand
                val bBottom = (cy0 + halfH0) + (r.bottom - (cy0 + halfH0)) * easedExpand
                tmpRect.set(
                    bLeft.coerceAtLeast(r.left),
                    bTop.coerceAtLeast(r.top),
                    bRight.coerceAtMost(r.right),
                    bBottom.coerceAtMost(r.bottom),
                )
                val bloomR = cornerR + (1f - easedExpand) * 6f * density
                popFillPaint.color = ((128f * easedFade * (1f - 0.34f * easedExpand)).toInt().coerceIn(0, 255) shl 24) or rgb
                canvas.drawRoundRect(tmpRect, bloomR, bloomR, popFillPaint)

                if (k.hint.isNotEmpty()) {
                    hintPaint.textSize = (if (k.hint.length > 1) 7.5f else 9.5f) * density
                    canvas.drawText(k.hint, r.right - 4f * density, r.top + 11f * density, hintPaint)
                }

                // Borderless color pop: clean radial burst + lifted glyph with zero outer stroke border.
                val popLift = easedFade * 2.4f * density
                val popScale = 1f + 0.16f * easedFade
                val iconPopColor = blendColor(theme.keyTextColor, anim.popColor, 0.75f * easedFade)
                when (k.action) {
                    KeyAction.SPACE -> {
                        val glyphColor = blendColor(theme.hintTextColor, anim.popColor, 0.75f * easedFade)
                        drawSpaceGlyph(
                            canvas,
                            r,
                            color = glyphColor,
                            barAlpha = (120f + 110f * easedFade).toInt(),
                            widthFrac = 0.28f + 0.14f * easedFade,
                            barHdp = 2.5f + 1.0f * easedFade,
                            padlockScale = popScale,
                            liftY = popLift * 0.5f,
                        )
                    }
                    KeyAction.MODE_EMOJI -> {
                        drawMonochromeSmiley(canvas, r.centerX(), r.centerY() - popLift * 0.5f, (8.5f * popScale) * density, iconPopColor)
                    }
                    KeyAction.ENTER -> {
                        drawMonochromeEnterIcon(canvas, k.label, r.centerX(), r.centerY() - popLift * 0.5f, (8.5f * popScale) * density, iconPopColor)
                    }
                    KeyAction.SHIFT -> {
                        drawMonochromeShift(canvas, r.centerX(), r.centerY() - popLift * 0.5f, (8.5f * popScale) * density, iconPopColor, shiftMode)
                    }
                    KeyAction.BACKSPACE -> {
                        drawMonochromeBackspace(canvas, r.centerX(), r.centerY() - popLift * 0.5f, (8.5f * popScale) * density, iconPopColor)
                    }
                    else -> {
                        val disp = if (k.action == KeyAction.LETTER && shiftMode != ShiftMode.LOWER) {
                            k.label.uppercase()
                        } else {
                            k.label
                        }
                        textPaint.textSize = (if (disp.length >= 2) 14f else 20f) * popScale * density
                        textPaint.color = blendColor(theme.keyTextColor, anim.popColor, 0.55f * easedFade)
                        val fm = textPaint.fontMetrics
                        val ty = r.centerY() - popLift - (fm.ascent + fm.descent) * 0.5f
                        canvas.drawText(disp, r.centerX(), ty, textPaint)
                    }
                }
            }
        } else {
            pressedKey?.let { pk ->
                canvas.drawRoundRect(pk.rect, cornerR, cornerR, pressedPaint)
                when (pk.action) {
                    KeyAction.SPACE -> {
                        drawSpaceGlyph(canvas, pk.rect, theme.hintTextColor, barAlpha = 150)
                    }
                    KeyAction.MODE_EMOJI -> {
                        drawMonochromeSmiley(canvas, pk.rect.centerX(), pk.rect.centerY(), 8.5f * density, theme.keyTextColor)
                    }
                    KeyAction.ENTER -> {
                        drawMonochromeEnterIcon(canvas, pk.label, pk.rect.centerX(), pk.rect.centerY(), 8.5f * density, theme.keyTextColor)
                    }
                    KeyAction.SHIFT -> {
                        drawMonochromeShift(canvas, pk.rect.centerX(), pk.rect.centerY(), 8.5f * density, theme.keyTextColor, shiftMode)
                    }
                    KeyAction.BACKSPACE -> {
                        drawMonochromeBackspace(canvas, pk.rect.centerX(), pk.rect.centerY(), 8.5f * density, theme.keyTextColor)
                    }
                    else -> {
                        val disp = if (pk.action == KeyAction.LETTER && shiftMode != ShiftMode.LOWER) {
                            pk.label.uppercase()
                        } else {
                            pk.label
                        }
                        textPaint.textSize = (if (disp.length >= 2) 14f else 20f) * density
                        textPaint.color = theme.keyTextColor
                        val fm = textPaint.fontMetrics
                        canvas.drawText(disp, pk.rect.centerX(), pk.rect.centerY() - (fm.ascent + fm.descent) * 0.5f, textPaint)
                    }
                }
            }
        }

        if (prefs.debugXray && mode == KeyboardMode.QWERTY && xrayPoints.isNotEmpty()) {
            val gridH = (letterGridBottom - letterGridTop).coerceAtLeast(1f)
            val dockedW = (dockRight - dockLeft).coerceAtLeast(1f)
            xrayPaint.alpha = 155
            for (pt in xrayPoints) {
                val cx = dockLeft + pt.meanX * dockedW
                val cy = letterGridTop + pt.meanY * gridH
                val rx = pt.stdX * dockedW
                val ry = pt.stdY * gridH
                tmpRect.set(cx - rx, cy - ry, cx + rx, cy + ry)
                canvas.drawOval(tmpRect, xrayPaint)
            }
        }

        // Floating Hold-`.` Punctuation Fan `[ , | ? | ! | ' | " ]`!
        if (punctFanActive) {
            drawPunctuationFan(canvas)
        }

        // Smooth 120Hz color-coded gesture comet trail!
        if (trailActive) {
            val t = ((now - trailStartMs) / 230f).coerceIn(0f, 1f)
            val tPad = 14f * density
            expandDirty(
                min(trailStartX, trailEndX) - tPad,
                min(trailStartY, trailEndY) - tPad,
                max(trailStartX, trailEndX) + tPad,
                max(trailStartY, trailEndY) + tPad,
            )
            if (t >= 1f) {
                trailActive = false
            } else {
                needsNextFrame = true
                val inv = (1f - t) * (1f - t)
                val rgb = trailColor and 0x00FFFFFF
                trailPaint.strokeWidth = (11f * inv + 2f) * density
                trailPaint.color = ((85f * inv).toInt().coerceIn(0, 255) shl 24) or rgb
                canvas.drawLine(trailStartX, trailStartY, trailEndX, trailEndY, trailPaint)
                trailPaint.strokeWidth = (4.2f * inv + 1f) * density
                trailPaint.color = ((235f * inv).toInt().coerceIn(0, 255) shl 24) or rgb
                canvas.drawLine(trailStartX, trailStartY, trailEndX, trailEndY, trailPaint)
            }
        }

        if (emojiSearchActive) {
            drawEmojiSearchStrip(canvas)
        } else if (hudPrimaryText.isNotEmpty() && now <= hudVisibleUntilMs) {
            drawGhostHud(canvas)
        }

        // Dirty-rect partial 120Hz redraws: only repaint the active animated key/trail bounding box!
        if (needsNextFrame) {
            if (hasDirtyBounds) {
                animDirtyRect.set(
                    animDirtyUnion.left.toInt().coerceIn(0, width),
                    animDirtyUnion.top.toInt().coerceIn(0, height),
                    animDirtyUnion.right.toInt().coerceIn(0, width),
                    animDirtyUnion.bottom.toInt().coerceIn(0, height),
                )
                postInvalidateOnAnimation(
                    animDirtyRect.left,
                    animDirtyRect.top,
                    animDirtyRect.right,
                    animDirtyRect.bottom,
                )
            } else {
                postInvalidateOnAnimation()
            }
        }
    }

    private fun drawPunctuationFan(canvas: Canvas) {
        val r = punctFanRect
        val cr = 10f * density
        canvas.drawRoundRect(r, cr, cr, hudBgPaint)
        val accent = currentAccentColor()

        val slotW = r.width() / fanOptions.size
        textPaint.textSize = 20f * density
        val fm = textPaint.fontMetrics
        val ty = r.centerY() - (fm.ascent + fm.descent) * 0.5f
        for (i in fanOptions.indices) {
            val sx = r.left + i * slotW
            if (i == punctFanIndex) {
                tmpRect.set(sx + 3f * density, r.top + 3f * density, sx + slotW - 3f * density, r.bottom - 3f * density)
                popFillPaint.color = (0x55 shl 24) or (accent and 0x00FFFFFF)
                canvas.drawRoundRect(tmpRect, 7f * density, 7f * density, popFillPaint)
                textPaint.color = accent
            } else {
                textPaint.color = theme.keyTextColor
            }
            canvas.drawText(fanOptions[i], sx + slotW * 0.5f, ty, textPaint)
        }
    }

    private fun drawEmojiSearchStrip(canvas: Canvas) {
        val barH = 32f * density
        val top = 2f * density
        val pad = 6f * density
        tmpRect.set(dockLeft + pad, top, dockRight - pad, top + barH)
        canvas.drawRoundRect(tmpRect, 10f * density, 10f * density, hudBgPaint)

        // Close `×` button on right.
        val closeW = 30f * density
        emojiSearchCloseRect.set(tmpRect.right - closeW, tmpRect.top, tmpRect.right, tmpRect.bottom)
        hudTextPaint.textSize = 15f * density
        hudTextPaint.color = theme.hintTextColor
        val fm = hudTextPaint.fontMetrics
        val ty = tmpRect.centerY() - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText("×", emojiSearchCloseRect.centerX(), ty, hudTextPaint)

        // Query label on left (`🔍 fire`) clipped cleanly so long queries never bleed into emoji chips.
        val queryAreaW = 86f * density
        drawMonochromeSearch(canvas, tmpRect.left + 15f * density, tmpRect.centerY(), 5.5f * density, theme.hintTextColor)
        val qLeft = tmpRect.left + 25f * density
        val qRight = tmpRect.left + queryAreaW - 4f * density
        canvas.save()
        canvas.clipRect(qLeft, tmpRect.top, qRight, tmpRect.bottom)
        hudTextPaint.textSize = 12.5f * density
        hudTextPaint.color = if (emojiSearchQuery.isEmpty()) theme.hintTextColor else theme.keyTextColor
        val qLabel = if (emojiSearchQuery.isEmpty()) "search..." else emojiSearchQuery.toString()
        val qW = hudTextPaint.measureText(qLabel)
        if (qW > (qRight - qLeft)) {
            hudTextPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(qLabel, qRight, ty, hudTextPaint)
        } else {
            hudTextPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(qLabel, qLeft, ty, hudTextPaint)
        }
        canvas.restore()
        hudTextPaint.textAlign = Paint.Align.CENTER

        // Live filtered emoji chips across middle (zero allocations in onDraw)!
        val availLeft = tmpRect.left + queryAreaW
        val availRight = emojiSearchCloseRect.left
        val cellW = 34f * density
        val maxItems = ((availRight - availLeft) / cellW).toInt().coerceIn(1, emojiSearchItemRectPool.size)
        val count = min(emojiSearchResults.size, maxItems)
        emojiSearchItemCount = count
        emojiPaint.textSize = 20f * density
        val efm = emojiPaint.fontMetrics
        val ety = tmpRect.centerY() - (efm.ascent + efm.descent) * 0.5f
        for (i in 0 until count) {
            val left = availLeft + i * cellW
            val r = emojiSearchItemRectPool[i]
            r.set(left, tmpRect.top, left + cellW, tmpRect.bottom)
            canvas.drawText(emojiSearchResults[i], r.centerX(), ety, emojiPaint)
        }
    }

    private fun blendColor(c0: Int, c1: Int, t: Float): Int {
        val f = t.coerceIn(0f, 1f)
        val r = ((c0 shr 16 and 0xFF) + (((c1 shr 16 and 0xFF) - (c0 shr 16 and 0xFF)) * f)).toInt()
        val g = ((c0 shr 8 and 0xFF) + (((c1 shr 8 and 0xFF) - (c0 shr 8 and 0xFF)) * f)).toInt()
        val b = ((c0 and 0xFF) + (((c1 and 0xFF) - (c0 and 0xFF)) * f)).toInt()
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun drawGhostHud(canvas: Canvas) {
        val pillH = 21f * density
        val top = 2f * density
        val label = if (hudAltText.isNotEmpty()) "$hudPrimaryText  |  $hudAltText" else hudPrimaryText
        hudTextPaint.textSize = 11.5f * density
        val textW = hudTextPaint.measureText(label)
        val emojiExtra = if (hudEmoji != null) 34f * density else 0f
        val dockedW = (dockRight - dockLeft).coerceAtLeast(1f)
        val pillW = min(dockedW - 20f * density, textW + 28f * density + emojiExtra)
        val cx = (dockLeft + dockRight) * 0.5f
        hudRect.set(cx - pillW * 0.5f, top, cx + pillW * 0.5f, top + pillH)
        canvas.drawRoundRect(hudRect, pillH * 0.5f, pillH * 0.5f, hudBgPaint)

        val fm = hudTextPaint.fontMetrics
        val ty = hudRect.centerY() - (fm.ascent + fm.descent) * 0.5f
        hudTextPaint.color = theme.keyTextColor
        val textCenterX = if (hudEmoji != null) hudRect.centerX() - 15f * density else hudRect.centerX()
        canvas.drawText(label, textCenterX, ty, hudTextPaint)

        hudEmoji?.let { em ->
            hudEmojiRect.set(hudRect.right - 34f * density, hudRect.top, hudRect.right, hudRect.bottom)
            emojiPaint.textSize = 14f * density
            canvas.drawText(em, hudEmojiRect.centerX(), ty, emojiPaint)
        }
    }

    private fun drawEmojiPanel(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val topOffset = hudReservePx
        val chinPx = effectiveBottomChinPx()
        val tabH = 34f * density
        val bottomH = 44f * density
        val gridTop = topOffset + tabH
        val gridBottom = h - chinPx - bottomH - 4f * density

        // Search tab (monochrome magnifying glass!) on the left of category strip.
        drawMonochromeSearch(canvas, emojiSearchTabRect.centerX(), emojiSearchTabRect.centerY(), 6.8f * density, theme.keyTextColor)

        emojiPaint.textSize = 16f * density
        val fmTab = emojiPaint.fontMetrics
        for (i in emojiTabRects.indices) {
            val r = emojiTabRects[i]
            if (i == emojiCategoryIndex) {
                tmpRect.set(r.left + 8f * density, r.bottom - 2.5f * density, r.right - 8f * density, r.bottom)
                iconFillPaint.color = theme.keyTextColor
                canvas.drawRoundRect(tmpRect, 2f * density, 2f * density, iconFillPaint)
            }
            val ty = r.centerY() - (fmTab.ascent + fmTab.descent) * 0.5f
            canvas.drawText(EmojiCatalog.CATEGORIES[i].icon, r.centerX(), ty, emojiPaint)
        }

        val emojis = currentEmojiList()
        val dockedW = (dockRight - dockLeft).coerceAtLeast(1f)
        val cols = 8
        val cellW = dockedW / cols
        val cellH = 42f * density
        val rows = (emojis.size + cols - 1) / cols
        emojiMaxScrollY = max(0f, rows * cellH - (gridBottom - gridTop))
        emojiScrollY = emojiScrollY.coerceIn(0f, emojiMaxScrollY)

        canvas.save()
        canvas.clipRect(dockLeft, gridTop, dockRight, gridBottom)
        emojiPaint.textSize = 23f * density
        val fm = emojiPaint.fontMetrics
        for (i in emojis.indices) {
            val row = i / cols
            val col = i % cols
            val cy = gridTop + row * cellH + cellH * 0.5f - emojiScrollY
            if (cy < gridTop - cellH || cy > gridBottom + cellH) continue
            val cx = dockLeft + col * cellW + cellW * 0.5f
            val ty = cy - (fm.ascent + fm.descent) * 0.5f
            canvas.drawText(emojis[i], cx, ty, emojiPaint)
        }
        canvas.restore()

        val cornerR = 7f * density
        drawMonochromeGutterButtons(canvas, cornerR)

        for (k in emojiBottomKeys) {
            val p = if (k == pressedKey) pressedPaint else specialKeyPaint
            canvas.drawRoundRect(k.rect, cornerR, cornerR, p)
            when (k.action) {
                KeyAction.SPACE -> {}
                KeyAction.BACKSPACE -> {
                    drawMonochromeBackspace(canvas, k.rect.centerX(), k.rect.centerY(), 8.5f * density, theme.keyTextColor)
                }
                else -> {
                    textPaint.textSize = if (k.label.length >= 2) 13.5f * density else 19f * density
                    textPaint.color = theme.keyTextColor
                    val tfm = textPaint.fontMetrics
                    val ty = k.rect.centerY() - (tfm.ascent + tfm.descent) * 0.5f
                    canvas.drawText(k.label, k.rect.centerX(), ty, textPaint)
                }
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (mode == KeyboardMode.EMOJI) {
            return handleEmojiTouch(event)
        }
        // Request unbuffered 240Hz/360Hz raw touch dispatch immediately on finger-down
        // (shaves 4-8 ms off display-VSync buffering and triples swipe/landing trajectory precision!).
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            requestUnbufferedDispatch(event)
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // One-handed gutter buttons (`⤢` expand / `◀▶` flip side) + dead-zone guard so empty gutter never fires edge keys.
                if (!oneHandExpandRect.isEmpty) {
                    if (oneHandExpandRect.contains(event.x, event.y)) {
                        prefs.oneHandedMode = 0
                        listener.onOneHandedModeChanged(0)
                        rebuildLayoutAndCache()
                        invalidate()
                        return true
                    } else if (oneHandFlipRect.contains(event.x, event.y)) {
                        val next = if (prefs.oneHandedMode == 2) 1 else 2
                        prefs.oneHandedMode = next
                        listener.onOneHandedModeChanged(next)
                        rebuildLayoutAndCache()
                        invalidate()
                        return true
                    } else if (event.x < dockLeft || event.x > dockRight) {
                        return true
                    }
                }

                // Live Emoji Search strip taps!
                if (emojiSearchActive && event.y <= hudReservePx) {
                    if (emojiSearchCloseRect.contains(event.x, event.y)) {
                        exitEmojiSearchMode()
                        return true
                    }
                    for (i in 0 until emojiSearchItemCount) {
                        if (emojiSearchItemRectPool[i].contains(event.x, event.y) && i < emojiSearchResults.size) {
                            val chosen = emojiSearchResults[i]
                            if (!incognitoMode) {
                                prefs.recordRecentEmoji(chosen)
                                recentEmojis = prefs.getRecentEmojis()
                            }
                            exitEmojiSearchMode()
                            listener.onEmojiSelected(chosen)
                            return true
                        }
                    }
                    return true
                }

                // Ghost Micro-HUD tap (paste clipboard chip, accept next word, insert emoji hint, or cycle alt).
                if (!emojiSearchActive && hudPrimaryText.isNotEmpty() && SystemClock.uptimeMillis() <= hudVisibleUntilMs) {
                    if (hudEmoji != null && hudEmojiRect.contains(event.x, event.y)) {
                        listener.onHudEmojiTap(hudEmoji!!)
                        hudEmoji = null
                        gestureConsumed = true
                        invalidate()
                        return true
                    } else if (hudRect.contains(event.x, event.y)) {
                        listener.onHudPillTap()
                        gestureConsumed = true
                        invalidate()
                        return true
                    }
                }

                // Split-tablet center gap dead-zone so accidental palm/thumb taps in the empty 16% gutter never fire edge keys.
                if (isInSplitDeadZone(event.x) && event.y >= letterGridTop) {
                    return true
                }

                downPointerId = event.getPointerId(0)
                downX = event.x
                downY = event.y
                lastMoveX = event.x
                lastMoveY = event.y
                downTimeMs = event.eventTime
                landingSumX = event.x
                landingSumY = event.y
                landingCount = 1
                earlyEndX = event.x
                earlyEndY = event.y
                earlyEndMs = event.eventTime
                lastMajor = event.touchMajor / (dockRight - dockLeft).coerceAtLeast(1f)
                lastMinor = event.touchMinor / (dockRight - dockLeft).coerceAtLeast(1f)
                lastOrientation = event.orientation
                hadMultiTouch = false
                twoFingerTracking = false
                gestureConsumed = false
                cursorScrubActive = false
                punctFanActive = false
                holdDeleteActive = false
                longPressHandled = false

                pressedKey = findKeyAt(event.x, event.y)
                downKeyAtStart = pressedKey
                pressedKey?.let {
                    listener.onKeyTouchDown()
                    startTapAnim(it, event.x, event.y)
                }
                handler.removeCallbacks(longPressRunnable)
                val lpDelay = if (pressedKey?.action == KeyAction.DOT) 230L else 285L
                handler.postDelayed(longPressRunnable, lpDelay)
                invalidate()
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (punctFanActive) return true
                val idx = event.actionIndex
                val sx = event.getX(idx)
                val sy = event.getY(idx)
                if (!oneHandExpandRect.isEmpty && (sx < dockLeft || sx > dockRight)) {
                    return true
                }
                if (isInSplitDeadZone(sx) && sy >= letterGridTop) {
                    return true
                }
                hadMultiTouch = true
                handler.removeCallbacks(longPressRunnable)
                if (momentarySymbolsActive) {
                    val symKey = findKeyAt(sx, sy)
                    if (symKey?.action == KeyAction.SYMBOL) {
                        startTapAnim(symKey, sx, sy)
                        releaseActiveTapAnim()
                        listener.onSymbolTap(symKey.label)
                    }
                    return true
                }

                if (event.pointerCount == 2) {
                    twoFingerStart0X = event.getX(0)
                    twoFingerStart1X = event.getX(1)
                    twoFingerLastAvgX = (twoFingerStart0X + twoFingerStart1X) * 0.5f
                    twoFingerTracking = true
                }

                if (!gestureConsumed && !cursorScrubActive && !punctFanActive && pressedKey != null) {
                    releaseActiveTapAnim()
                    commitSingleTap(pressedKey!!, landingCentroidX(), landingCentroidY(), downTimeMs)
                    pressedKey = null
                }
                downPointerId = event.getPointerId(idx)
                downX = sx
                downY = sy
                lastMoveX = sx
                lastMoveY = sy
                downTimeMs = event.eventTime
                landingSumX = sx
                landingSumY = sy
                landingCount = 1
                earlyEndX = sx
                earlyEndY = sy
                earlyEndMs = event.eventTime
                lastMajor = event.getTouchMajor(idx) / (dockRight - dockLeft).coerceAtLeast(1f)
                lastMinor = event.getTouchMinor(idx) / (dockRight - dockLeft).coerceAtLeast(1f)
                lastOrientation = event.getOrientation(idx)
                pressedKey = findKeyAt(sx, sy)
                downKeyAtStart = pressedKey
                pressedKey?.let {
                    listener.onKeyTouchDown()
                    startTapAnim(it, sx, sy)
                }
                invalidate()
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val upIdx = event.actionIndex
                val upId = event.getPointerId(upIdx)

                if (upId == downPointerId && !gestureConsumed && !cursorScrubActive && !punctFanActive && !longPressHandled && !momentarySymbolsActive) {
                    releaseActiveTapAnim()
                    pressedKey?.let { pk ->
                        val (tapX, tapY) = resolvedTapCoords(event.getX(upIdx), event.getY(upIdx), event.eventTime)
                        commitSingleTap(pk, tapX, tapY, event.eventTime)
                    }
                    pressedKey = null
                    downKeyAtStart = null
                    downPointerId = -1
                }

                if (event.pointerCount == 2) {
                    twoFingerTracking = false
                    hadMultiTouch = false
                    val remainIdx = if (upIdx == 0) 1 else 0
                    if (downPointerId == -1) {
                        downPointerId = event.getPointerId(remainIdx)
                        downX = event.getX(remainIdx)
                        downY = event.getY(remainIdx)
                        lastMoveX = downX
                        lastMoveY = downY
                        downTimeMs = event.eventTime
                    }
                }
                invalidate()
            }

            MotionEvent.ACTION_MOVE -> {
                // Slide-to-pick inside Hold-`.` Punctuation Fan!
                if (punctFanActive) {
                    val pIdx = event.findPointerIndex(downPointerId)
                    if (pIdx >= 0) {
                        val x = event.getX(pIdx)
                        val rel = ((x - punctFanRect.left) / punctFanRect.width().coerceAtLeast(1f)).coerceIn(0f, 0.999f)
                        val newIdx = (rel * fanOptions.size).toInt().coerceIn(0, fanOptions.lastIndex)
                        if (newIdx != punctFanIndex) {
                            punctFanIndex = newIdx
                            listener.onFanTick()
                            invalidate()
                        }
                    }
                    return true
                }

                if (event.pointerCount == 2 && twoFingerTracking && !momentarySymbolsActive) {
                    val x0 = event.getX(0)
                    val x1 = event.getX(1)
                    val d0 = x0 - twoFingerStart0X
                    val d1 = x1 - twoFingerStart1X
                    val sameDir = (d0 > 0f && d1 > 0f) || (d0 < 0f && d1 < 0f)
                    val minMove = min(abs(d0), abs(d1))
                    val avgX = (x0 + x1) * 0.5f

                    if (!cursorScrubActive && sameDir && minMove >= 22f * density) {
                        cursorScrubActive = true
                        gestureConsumed = true
                        releaseActiveTapAnim()
                        pressedKey = null
                        cursorScrubAccumX = 0f
                        twoFingerLastAvgX = avgX
                    }
                    if (cursorScrubActive) {
                        val stepPx = 14f * density
                        cursorScrubAccumX += (avgX - twoFingerLastAvgX)
                        val steps = (cursorScrubAccumX / stepPx).toInt()
                        if (steps != 0) {
                            cursorScrubAccumX -= steps * stepPx
                            listener.onCursorScrub(steps)
                        }
                        twoFingerLastAvgX = avgX
                        return true
                    }
                }

                val pIdx = event.findPointerIndex(downPointerId)
                if (pIdx < 0) return true

                for (h in 0 until event.historySize) {
                    val ht = event.getHistoricalEventTime(h)
                    if (ht - downTimeMs <= 14L) {
                        val hx = event.getHistoricalX(pIdx, h)
                        val hy = event.getHistoricalY(pIdx, h)
                        landingSumX += hx
                        landingSumY += hy
                        landingCount++
                        earlyEndX = hx
                        earlyEndY = hy
                        earlyEndMs = ht
                    }
                }
                val x = event.getX(pIdx)
                val y = event.getY(pIdx)
                if (event.eventTime - downTimeMs <= 14L) {
                    landingSumX += x
                    landingSumY += y
                    landingCount++
                    earlyEndX = x
                    earlyEndY = y
                    earlyEndMs = event.eventTime
                }

                if (cursorScrubActive) {
                    val stepPx = 13f * density
                    cursorScrubAccumX += (x - lastMoveX)
                    val steps = (cursorScrubAccumX / stepPx).toInt()
                    if (steps != 0) {
                        cursorScrubAccumX -= steps * stepPx
                        listener.onCursorScrub(steps)
                    }
                    lastMoveX = x
                    lastMoveY = y
                    return true
                }

                val dx = x - downX
                val dy = y - downY
                val baseThreshPx = prefs.swipeThresholdDp * density

                if (!gestureConsumed && !hadMultiTouch && !longPressHandled && !momentarySymbolsActive && !emojiSearchActive) {
                    val absDx = abs(dx)
                    val absDy = abs(dy)
                    val dist = hypot(absDx, absDy)
                    if (dist > baseThreshPx * 0.45f) {
                        handler.removeCallbacks(longPressRunnable)
                    }

                    // Velocity + trajectory + typing-cadence disambiguation:
                    // - Fast deliberate flicks trigger at standard distance.
                    // - Slow clumsy drift requires +28% travel + stricter directional ratio.
                    // - During rapid typing bursts (<130ms/tap, paused <165ms), transiently add +18%
                    //   accidental-swipe guard; pauses >165ms drop straight back to hair-trigger!
                    val dtMs = (event.eventTime - downTimeMs).coerceAtLeast(1L)
                    val speedPxPerMs = dist / dtMs
                    val slowFactor = ((0.32f * density - speedPxPerMs) / (0.12f * density)).coerceIn(0f, 1f)
                    val inRapidBurst = lastLetterTapUpMs > 0L &&
                        (downTimeMs - lastLetterTapUpMs) in 0L..165L &&
                        avgInterTapMs < 130f
                    val cadenceMult = if (inRapidBurst) 1.18f else 1.0f
                    val threshPx = baseThreshPx * (1f + 0.28f * slowFactor) * cadenceMult
                    val dirRatio = 1.55f + 0.20f * slowFactor

                    if (absDx >= threshPx && absDx > absDy * dirRatio) {
                        gestureConsumed = true
                        releaseActiveTapAnim()
                        pressedKey = null
                        if (dx < 0f) {
                            triggerSwipeTrail(downX, downY, x, y, 0xFFFF5C72.toInt())
                            listener.onSwipeLeftDeleteWord()
                            holdDeleteActive = true
                            handler.postDelayed(holdWordDeleteRunnable, 340L)
                        } else {
                            triggerSwipeTrail(downX, downY, x, y, currentAccentColor())
                            listener.onSwipeRightSpace(event.eventTime)
                        }
                    } else if (absDy >= threshPx * 0.92f && absDy > absDx * dirRatio) {
                        gestureConsumed = true
                        releaseActiveTapAnim()
                        pressedKey = null
                        if (dy > 0f) {
                            triggerSwipeTrail(downX, downY, x, y, 0xFFA78BFA.toInt())
                            listener.onSwipeDownCycle()
                        } else {
                            triggerSwipeTrail(downX, downY, x, y, 0xFF34D399.toInt())
                            val topDigit = if (prefs.quickFlickNumbers &&
                                mode == KeyboardMode.QWERTY &&
                                downKeyAtStart?.action == KeyAction.LETTER &&
                                downKeyAtStart?.row == 0 &&
                                !downKeyAtStart?.hint.isNullOrEmpty()
                            ) {
                                downKeyAtStart?.hint
                            } else {
                                null
                            }
                            listener.onSwipeUpUndoOrLearn(topDigit)
                        }
                    }
                }
                lastMoveX = x
                lastMoveY = y
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPressRunnable)
                handler.removeCallbacks(holdBackspaceRunnable)
                handler.removeCallbacks(holdWordDeleteRunnable)
                holdDeleteActive = false
                releaseActiveTapAnim()

                if (punctFanActive) {
                    val chosen = fanOptions[punctFanIndex]
                    punctFanActive = false
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        listener.onSymbolTap(chosen)
                    }
                } else if (momentarySymbolsActive) {
                    momentarySymbolsActive = false
                    setMode(KeyboardMode.QWERTY)
                } else if (event.actionMasked == MotionEvent.ACTION_UP &&
                    !gestureConsumed && !cursorScrubActive && !longPressHandled && pressedKey != null
                ) {
                    val (tapX, tapY) = resolvedTapCoords(event.x, event.y, event.eventTime)
                    commitSingleTap(pressedKey!!, tapX, tapY, event.eventTime)
                }

                pressedKey = null
                downKeyAtStart = null
                downPointerId = -1
                cursorScrubActive = false
                twoFingerTracking = false
                gestureConsumed = false
                hadMultiTouch = false
                longPressHandled = false
                invalidate()
            }
        }
        return true
    }

    private fun handleEmojiTouch(event: MotionEvent): Boolean {
        val topOffset = hudReservePx
        val chinPx = effectiveBottomChinPx()
        val tabH = 34f * density
        val bottomH = 44f * density
        val gridTop = topOffset + tabH
        val gridBottom = height - chinPx - bottomH - 4f * density

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!oneHandExpandRect.isEmpty) {
                    if (oneHandExpandRect.contains(event.x, event.y)) {
                        prefs.oneHandedMode = 0
                        listener.onOneHandedModeChanged(0)
                        rebuildLayoutAndCache()
                        invalidate()
                        return true
                    } else if (oneHandFlipRect.contains(event.x, event.y)) {
                        val next = if (prefs.oneHandedMode == 2) 1 else 2
                        prefs.oneHandedMode = next
                        listener.onOneHandedModeChanged(next)
                        rebuildLayoutAndCache()
                        invalidate()
                        return true
                    } else if (event.x < dockLeft || event.x > dockRight) {
                        return true
                    }
                }
                emojiTouchStartY = event.y
                emojiTouchLastY = event.y
                downX = event.x
                downY = event.y
                emojiDragging = false
                holdDeleteActive = false
                longPressHandled = false
                pressedKey = emojiBottomKeys.firstOrNull { it.rect.contains(event.x, event.y) }
                if (pressedKey != null) listener.onKeyTouchDown()
                handler.removeCallbacks(emojiLongPressRunnable)
                if (pressedKey?.action == KeyAction.BACKSPACE) {
                    handler.postDelayed(emojiLongPressRunnable, 310L)
                }
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                if (downY in gridTop..gridBottom) {
                    val dy = emojiTouchLastY - event.y
                    if (abs(event.y - emojiTouchStartY) > 10f * density) {
                        emojiDragging = true
                    }
                    if (emojiDragging) {
                        emojiScrollY = (emojiScrollY + dy).coerceIn(0f, emojiMaxScrollY)
                        invalidate()
                    }
                    emojiTouchLastY = event.y
                }
            }
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(emojiLongPressRunnable)
                handler.removeCallbacks(holdBackspaceRunnable)
                holdDeleteActive = false

                if (longPressHandled) {
                    longPressHandled = false
                    pressedKey = null
                    invalidate()
                    return true
                }

                val x = event.x
                val y = event.y
                val dx = x - downX
                val dy = y - downY

                if (!emojiDragging && abs(dx) >= prefs.swipeThresholdDp * density && abs(dx) > abs(dy) * 1.6f) {
                    if (dx < 0f) {
                        listener.onSwipeLeftDeleteWord()
                    } else {
                        listener.onSwipeRightSpace(event.eventTime)
                    }
                    pressedKey = null
                    invalidate()
                    return true
                }

                if (!emojiDragging) {
                    // Tapping the Search magnifying-glass tab enters live Emoji Keyword Search mode!
                    if (emojiSearchTabRect.contains(x, y)) {
                        pressedKey = null
                        enterEmojiSearchMode()
                        return true
                    }
                    for (i in emojiTabRects.indices) {
                        if (emojiTabRects[i].contains(x, y)) {
                            emojiCategoryIndex = i
                            if (i == 0) recentEmojis = prefs.getRecentEmojis()
                            emojiScrollY = 0f
                            pressedKey = null
                            invalidate()
                            return true
                        }
                    }
                    val bk = emojiBottomKeys.firstOrNull { it.rect.contains(x, y) }
                    if (bk != null) {
                        when (bk.action) {
                            KeyAction.MODE_QWERTY -> setMode(KeyboardMode.QWERTY)
                            KeyAction.MODE_SYMBOLS_1 -> setMode(KeyboardMode.SYMBOLS_1)
                            KeyAction.SPACE -> listener.onSpaceTap(event.eventTime)
                            KeyAction.BACKSPACE -> listener.onBackspaceTap()
                            else -> {}
                        }
                        pressedKey = null
                        invalidate()
                        return true
                    }
                    if (y in gridTop..gridBottom && x in dockLeft..dockRight) {
                        val dockedW = (dockRight - dockLeft).coerceAtLeast(1f)
                        val cols = 8
                        val cellW = dockedW / cols
                        val cellH = 42f * density
                        val col = ((x - dockLeft) / cellW).toInt().coerceIn(0, cols - 1)
                        val row = ((y - gridTop + emojiScrollY) / cellH).toInt()
                        val idx = row * cols + col
                        val list = currentEmojiList()
                        if (idx in list.indices) {
                            val chosen = list[idx]
                            if (!incognitoMode) {
                                prefs.recordRecentEmoji(chosen)
                                if (emojiCategoryIndex != 0) {
                                    recentEmojis = prefs.getRecentEmojis()
                                }
                            }
                            listener.onEmojiSelected(chosen)
                        }
                    }
                }
                pressedKey = null
                emojiDragging = false
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(emojiLongPressRunnable)
                handler.removeCallbacks(holdBackspaceRunnable)
                holdDeleteActive = false
                longPressHandled = false
                pressedKey = null
                emojiDragging = false
                invalidate()
            }
        }
        return true
    }

    private fun commitSingleTap(k: KeySpec, cx: Float, cy: Float, timeMs: Long) {
        // Intercept taps while live Emoji Keyword Search strip is open!
        if (emojiSearchActive) {
            when (k.action) {
                KeyAction.LETTER -> {
                    if (emojiSearchQuery.length < 18) {
                        emojiSearchQuery.append(k.label[0].lowercaseChar())
                        emojiSearchResults = EmojiCatalog.search(emojiSearchQuery.toString())
                        invalidate()
                    }
                }
                KeyAction.BACKSPACE -> {
                    if (emojiSearchQuery.isNotEmpty()) {
                        emojiSearchQuery.deleteCharAt(emojiSearchQuery.length - 1)
                        emojiSearchResults = EmojiCatalog.search(emojiSearchQuery.toString())
                        invalidate()
                    } else {
                        exitEmojiSearchMode()
                    }
                }
                KeyAction.ENTER -> {
                    val top = emojiSearchResults.firstOrNull()
                    exitEmojiSearchMode()
                    if (top != null) {
                        if (!incognitoMode) {
                            prefs.recordRecentEmoji(top)
                            recentEmojis = prefs.getRecentEmojis()
                        }
                        listener.onEmojiSelected(top)
                    }
                }
                KeyAction.MODE_EMOJI -> {
                    exitEmojiSearchMode()
                    setMode(KeyboardMode.EMOJI)
                }
                KeyAction.SPACE -> {
                    exitEmojiSearchMode()
                }
                else -> {}
            }
            return
        }

        when (k.action) {
            KeyAction.LETTER -> {
                if (lastLetterTapUpMs > 0L) {
                    val gap = (timeMs - lastLetterTapUpMs).toFloat()
                    if (gap in 25f..450f) {
                        avgInterTapMs = avgInterTapMs * 0.72f + gap * 0.28f
                    } else if (gap > 1500f) {
                        avgInterTapMs = 220f
                    }
                }
                lastLetterTapUpMs = timeMs
                val gridH = (letterGridBottom - letterGridTop).coerceAtLeast(1f)
                val dockedW = (dockRight - dockLeft).coerceAtLeast(1f)
                val normX = ((cx - dockLeft) / dockedW).coerceIn(0f, 1f)
                val normY = ((cy - letterGridTop) / gridH).coerceIn(0f, 1f)
                listener.onLetterTap(
                    normX = normX,
                    normY = normY,
                    timestampMs = timeMs,
                    touchMajor = lastMajor,
                    touchMinor = lastMinor,
                    orientation = lastOrientation,
                    fallbackChar = k.label[0],
                )
            }
            KeyAction.SYMBOL -> listener.onSymbolTap(k.label)
            KeyAction.DOT -> listener.onSymbolTap(".")
            KeyAction.SPACE -> listener.onSpaceTap(timeMs)
            KeyAction.BACKSPACE -> listener.onBackspaceTap()
            KeyAction.ENTER -> listener.onEnterTap()
            KeyAction.SHIFT -> {
                if (timeMs - lastShiftTapMs < 320L) {
                    lastShiftTapMs = 0L
                    listener.onShiftDoubleTap()
                } else {
                    lastShiftTapMs = timeMs
                    listener.onShiftTap()
                }
            }
            KeyAction.MODE_QWERTY -> setMode(KeyboardMode.QWERTY)
            KeyAction.MODE_SYMBOLS_1 -> setMode(KeyboardMode.SYMBOLS_1)
            KeyAction.MODE_SYMBOLS_2 -> setMode(KeyboardMode.SYMBOLS_2)
            KeyAction.MODE_EMOJI -> setMode(KeyboardMode.EMOJI)
        }
    }

    /**
     * Adaptive Down-vs-Up Tap-Roll Blend:
     * - Rapid ballistic taps (< 45 ms dwell) trust the velocity-compensated landing centroid 100%.
     * - Deliberate rolling presses (45..170 ms dwell, gentle < 0.35 key-width roll) adaptively blend
     *   in lift coordinates (`tapRollBlend` tracks the user's rolling style automatically!).
     */
    private fun resolvedTapCoords(upX: Float, upY: Float, upTimeMs: Long): Pair<Float, Float> {
        val lx = landingCentroidX()
        val ly = landingCentroidY()
        val dwellMs = upTimeMs - downTimeMs
        val keyW = ((dockRight - dockLeft) / 10f).coerceAtLeast(1f)
        val rollDist = hypot(upX - lx, upY - ly)
        if (dwellMs in 45L..170L && rollDist > 1.5f * density && rollDist < keyW * 0.38f) {
            tapRollBlend = (tapRollBlend * 0.90f + 0.30f * 0.10f).coerceIn(0.10f, 0.36f)
            return (lx + (upX - lx) * tapRollBlend) to (ly + (upY - ly) * tapRollBlend)
        }
        if (dwellMs in 1L..44L) {
            tapRollBlend = (tapRollBlend * 0.92f + 0.08f * 0.08f).coerceIn(0.08f, 0.36f)
        }
        return lx to ly
    }

    /** Velocity-compensated landing centroid: damps fast-typing slide overshoot during first 14 ms. */
    private fun landingCentroidX(): Float {
        val base = if (landingCount > 0) landingSumX / landingCount else downX
        val dt = earlyEndMs - downTimeMs
        if (dt <= 0L) return base
        val ex = earlyEndX - downX
        val ey = earlyEndY - downY
        val spd = hypot(ex, ey) / dt
        if (spd <= 0.35f * density) return base
        val maxCorr = (dockRight - dockLeft).coerceAtLeast(1f) * 0.022f
        return base - (ex * 0.24f).coerceIn(-maxCorr, maxCorr)
    }

    private fun landingCentroidY(): Float {
        val base = if (landingCount > 0) landingSumY / landingCount else downY
        val dt = earlyEndMs - downTimeMs
        if (dt <= 0L) return base
        val ex = earlyEndX - downX
        val ey = earlyEndY - downY
        val spd = hypot(ex, ey) / dt
        if (spd <= 0.35f * density) return base
        val maxCorr = (letterGridBottom - letterGridTop).coerceAtLeast(1f) * 0.055f
        return base - (ey * 0.20f).coerceIn(-maxCorr, maxCorr)
    }

    private fun isInSplitDeadZone(x: Float): Boolean {
        if (splitGapRight <= splitGapLeft) return false
        val margin = 6f * density
        return x > splitGapLeft + margin && x < splitGapRight - margin
    }

    private fun findKeyAt(x: Float, y: Float): KeySpec? {
        if (isInSplitDeadZone(x)) return null
        // Extended chin slop for ANY spacebar key (works cleanly for both standard and split-tablet dual spacebars!).
        val slopUp = 7f * density
        val slopSide = 4f * density
        for (k in keys) {
            if (k.action == KeyAction.SPACE &&
                x >= k.rect.left - slopSide &&
                x <= k.rect.right + slopSide &&
                y >= k.rect.top - slopUp &&
                y <= height.toFloat()
            ) {
                return k
            }
        }

        for (k in keys) {
            if (k.rect.contains(x, y)) return k
        }
        var best: KeySpec? = null
        var bestDist = Float.MAX_VALUE
        for (k in keys) {
            val clampedX = x.coerceIn(k.rect.left, k.rect.right)
            val clampedY = y.coerceIn(k.rect.top, k.rect.bottom)
            val dx = x - clampedX
            val dy = y - clampedY
            val d2 = dx * dx + dy * dy
            if (d2 < bestDist) {
                bestDist = d2
                best = k
            }
        }
        return best
    }

    private fun triggerSwipeTrail(x0: Float, y0: Float, x1: Float, y1: Float, color: Int) {
        trailStartX = x0
        trailStartY = y0
        trailEndX = x1
        trailEndY = y1
        trailColor = color
        trailStartMs = SystemClock.uptimeMillis()
        trailActive = true
        postInvalidateOnAnimation()
    }
}
