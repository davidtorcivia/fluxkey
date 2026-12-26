package dev.fluxkey.ime

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeProvider
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * The keyboard, drawn on one custom canvas.
 *
 * The view owns the mode, shift state and measurements and wires the parts together:
 * [KeyboardLayout] places keys, [KeyboardRenderer] draws them, [KeyboardTouchHandler] interprets
 * touches, [EmojiPanel] replaces both in emoji mode, and [VoicePanel] all of them while the user dictates.
 */
class KeyboardCanvasView(
    context: Context,
    internal val prefs: FluxPrefs,
    internal val listener: KeyboardListener,
) : View(context) {

    internal val density: Float
        get() = resources.displayMetrics.density
    internal val mainHandler = Handler(Looper.getMainLooper())

    internal val paints = KeyboardPaints(FluxThemes.resolve(context, prefs.themeId), Lettering.keys(context), Lettering.text(context))
    internal val icons = KeyIcons()
    internal val keyLayout = KeyboardLayout()
    internal val hud = GhostHud(this)
    internal val punctuationFan = PunctuationFan(this)
    internal val emojiSearch = EmojiSearchStrip(this)
    internal val renderer = KeyboardRenderer(this)
    private val touch = KeyboardTouchHandler(this)
    internal val emojiPanel = EmojiPanel(this)
    internal val voicePanel = VoicePanel(this)
    /** The touch going on was meant for [voicePanel], which has just closed. */
    private var isLateForVoice = false
    /** But if it holds the key it is on, that is not what it was meant for. */
    private var mayHold = false
    internal val accessibility = KeyboardAccessibility(this)

    /**
     * There are real keys: nothing but the page of [voicePanel] is ever here, as wide as the screen, and nobody is told where
     * the letters are. While nobody dictates it is empty, and best not visible.
     */
    var isPageOnly: Boolean = false
        set(value) {
            if (field == value) return
            cancelActiveTouch()
            field = value
            voicePanel.onFormChanged()
            keyLayout.keys.clear()
            requestLayout()
            if (value) rebuildLayout()
        }

    /** Where [isPageOnly], the last of the page has left the screen after [closeVoice]. */
    var onPageGone: () -> Unit = {}

    var mode: KeyboardMode = KeyboardMode.QWERTY
        private set
    var shiftMode: ShiftMode = ShiftMode.ONE_SHOT
        private set
    val isMomentarySymbols: Boolean
        get() = touch.momentarySymbolsActive
    var enterLabel: String = "RETURN"
        set(value) {
            if (field != value) {
                field = value
                rebuildLayout()
            }
        }

    internal var fieldKind: FieldKind = FieldKind.TEXT
        private set

    /** Nothing typed here may be remembered (password or private field). */
    internal var incognito: Boolean = false
        private set

    internal var isPasswordField: Boolean = false
        private set

    /** Holding the emoji key does something: it dictates, or leads to where that is set up. */
    var hasVoiceKey: Boolean = false

    /** It dictates, and it says so. */
    var canDictate: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) voicePanel.prepare()
            renderer.invalidateCache()
            invalidate()
            accessibility.onContentChanged()
        }

    /** Height reserved above the keys for the HUD or the emoji search strip. */
    internal var topBarPx = 0f
        private set
    private var navBarBottomInsetPx = 0
    private var systemSwipePx = 0

    /**
     * Whether a finger that landed at [y] is below what ends at [bottom], such as a key: a swipe to another app starts
     * there. The system may see it late or not at all, so what lands there can tap, but not swipe.
     */
    internal fun isBelow(bottom: Float?, y: Float): Boolean =
        y > height - bottomChinPx() || isSystems(y) && bottom != null && y > bottom

    /** Whether a swipe that starts at [y] belongs to the system. */
    internal fun isSystems(y: Float) = y >= height - systemSwipePx

    /** Whether a finger that landed below the keys has gone too far for a tap. Nobody swipes down from there. */
    internal fun isPastTap(dx: Float, dy: Float) = hypot(dx, min(dy, 0f)) > TAP_REACH_DP * density

    internal val pressedKey: KeySpec? get() = touch.pressedKey.takeUnless { touch.isPressSilent }

    private val isLandscape: Boolean
        get() = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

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
            val swipe = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.mandatorySystemGestures()).bottom
            } else {
                @Suppress("DEPRECATION")
                insets.mandatorySystemGestureInsets.bottom
            }
            systemSwipePx = max(bottom, swipe)
            if (bottom != navBarBottomInsetPx) {
                navBarBottomInsetPx = bottom
                // Also if the height stays the same.
                rebuildLayout()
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
        cancelActiveTouch()
        mainHandler.removeCallbacksAndMessages(null)
        renderer.releaseCache()
        accessibility.onDetached()
        super.onDetachedFromWindow()
    }

    /** A hidden window gets no further touch events, not even a cancel, so nothing may keep repeating. */
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) cancelActiveTouch()
    }

    private fun cancelActiveTouch() {
        val wasMomentary = isMomentarySymbols
        renderer.releaseTap()
        touch.cancelTouch()
        emojiPanel.cancelTouch()
        if (wasMomentary) setMode(KeyboardMode.QWERTY)
        invalidate()
    }

    fun setActiveAppPackage(pkg: String) {
        renderer.setActiveAppPackage(pkg)
        invalidate()
    }

    /**
     * @param password the field shows dots instead of the text: keys and messages must not be spoken aloud.
     * Assumed for any [incognito] field unless the caller knows better.
     */
    fun setFieldContext(kind: FieldKind, incognito: Boolean, password: Boolean = incognito) {
        val changed = fieldKind != kind || this.incognito != incognito || isPasswordField != password
        fieldKind = kind
        this.incognito = incognito
        isPasswordField = password
        if (changed) rebuildLayout()
    }

    fun applyPrefs() {
        paints.apply(FluxThemes.resolve(context, prefs.themeId))
        renderer.applyPrefs()
        emojiPanel.reloadRecents()
        topBarPx = activeTopBarPx()
        requestLayout()
        rebuildLayout()
    }

    fun setShift(newShift: ShiftMode) {
        if (shiftMode != newShift) {
            shiftMode = newShift
            invalidate()
            accessibility.onShiftChanged()
        }
    }

    fun setMode(newMode: KeyboardMode) {
        if (mode == newMode && !emojiSearch.isActive) return
        val changed = mode != newMode
        // A finger still down belongs to the old layout.
        touch.cancelTouch()
        emojiPanel.cancelTouch()
        renderer.cancelAnimations()
        if (emojiSearch.isActive) {
            emojiSearch.close()
            topBarPx = activeTopBarPx()
        }
        mode = newMode
        if (newMode == KeyboardMode.EMOJI) emojiPanel.onShown()
        listener.onModeChanged(newMode)
        rebuildLayout()
        if (changed) accessibility.onModeChanged(newMode)
    }

    internal fun enterEmojiSearch() {
        emojiSearch.open()
        mode = KeyboardMode.QWERTY
        topBarPx = activeTopBarPx()
        listener.onModeChanged(KeyboardMode.QWERTY)
        rebuildLayout()
        accessibility.onSearchResults("", emojiSearch.results)
    }

    internal fun exitEmojiSearch() {
        if (!emojiSearch.isActive) return
        // What a finger held in the search must not go on in the text.
        touch.stopRepeats()
        emojiSearch.close()
        topBarPx = activeTopBarPx()
        rebuildLayout()
    }

    internal fun pickEmojiFromSearch(emoji: String) {
        if (!incognito) {
            prefs.recordRecentEmoji(emoji)
            emojiPanel.reloadRecents()
        }
        exitEmojiSearch()
        listener.onEmojiSelected(emoji)
    }

    /**
     * Shows a short-lived message above the keys and tells screen readers about it.
     *
     * @param announcement what to say instead of a sentence derived from the text; empty for nothing.
     * @param always also over the keys if the user has turned off what is shown above them.
     */
    fun showGhostHud(
        primary: String,
        alt: String = "",
        emoji: String? = null,
        durationMs: Long = 1600L,
        announcement: String? = null,
        always: Boolean = false,
    ) {
        accessibility.onHudMessage(primary, alt, announcement)
        if (!prefs.showGhostHud && !always || emojiSearch.isActive) return
        hud.show(primary, alt, emoji, accessibility.hudDurationMs(durationMs))
        accessibility.onContentChanged()
    }

    fun clearGhostHud() = hud.clear()

    fun updateXrayGaussians(points: List<GaussianOverlayPoint>) {
        renderer.xrayPoints = points
        if (prefs.debugXray) invalidate()
    }

    /** Space kept clear below the keys for the navigation bar and the user's bottom lift. */
    internal fun bottomChinPx(): Float = if (isPageOnly) {
        navBarBottomInsetPx.toFloat()
    } else if (isLandscape) {
        max(navBarBottomInsetPx.toFloat(), 6f * density)
    } else {
        max(navBarBottomInsetPx.toFloat(), 28f * density) + prefs.bottomLiftDp * density
    }

    private fun hudBarPx(): Float = (if (prefs.showGhostHud) 24f else 4f) * density

    private fun activeTopBarPx(): Float = if (emojiSearch.isActive) 36f * density else hudBarPx()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (isPageOnly) {
            val high = min(VoicePanel.PAGE_DP * density, resources.displayMetrics.heightPixels * 0.46f - navBarBottomInsetPx)
            val own = high.toInt().coerceAtLeast(1) + navBarBottomInsetPx
            // The bar around it knows how much room there is.
            val given = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) MeasureSpec.getSize(heightMeasureSpec) else own
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), given)
            return
        }
        topBarPx = activeTopBarPx()
        // Measured with the plain HUD bar in every mode, so the app above never resizes on a mode switch.
        val stableTopPx = hudBarPx()
        val chinPx = bottomChinPx()
        val desiredGridH = prefs.keyboardHeightDp * density
        val gridH = if (isLandscape) {
            min(desiredGridH, resources.displayMetrics.heightPixels * 0.46f - stableTopPx - chinPx)
                .coerceAtLeast(120f * density)
        } else {
            desiredGridH
        }
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), (gridH + stableTopPx + chinPx).toInt())
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (changed || keyLayout.keys.isEmpty() && !isPageOnly) {
            rebuildLayout()
            if (isPageOnly) {
                systemGestureExclusionRects = emptyList()
                return
            }
            // The system honours at most 200dp of exclusion per edge; spend it on the lowest rows.
            val exclBottom = (height - bottomChinPx()).toInt().coerceAtLeast(0)
            val exclTop = max(0, exclBottom - (200f * density).toInt())
            systemGestureExclusionRects = listOf(Rect(0, exclTop, width, exclBottom))
        }
    }

    private fun rebuildLayout() {
        renderer.invalidateCache()
        val params = KeyboardLayout.Params(
            width = width.toFloat(),
            height = height.toFloat(),
            density = density,
            mode = mode,
            fieldKind = fieldKind,
            enterLabel = enterLabel,
            minimal3Row = prefs.minimal3Row,
            oneHandedMode = if (isLandscape) 0 else prefs.oneHandedMode,
            topBarPx = topBarPx,
            chinPx = bottomChinPx(),
            hasKeys = !isPageOnly,
        )
        keyLayout.rebuild(params, listener::onLetterLayoutChanged)
        invalidate()
        accessibility.onContentChanged()
    }

    override fun onDraw(canvas: Canvas) {
        when {
            isPageOnly -> voicePanel.draw(canvas)
            mode == KeyboardMode.EMOJI && !voicePanel.isOpen -> emojiPanel.draw(canvas)
            voicePanel.isOpen || voicePanel.isLeaving -> voicePanel.draw(canvas)
            else -> renderer.draw(canvas)
        }
    }

    internal fun drawGutterButtons(canvas: Canvas) = renderer.drawGutterButtons(canvas)

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (voicePanel.isOpen) {
            voicePanel.onTouch(event)
            return true
        }
        if (isPageOnly) return false
        val isLate = voicePanel.isLateTap(event)
        // The rest of this touch as well.
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            isLateForVoice = isLate
            mayHold = isLate && voicePanel.isLateForCancel && mode != KeyboardMode.EMOJI
        }
        if (isLateForVoice && mayHold) holdOnly(event)
        if (isLate || isLateForVoice) return true
        return if (mode == KeyboardMode.EMOJI) emojiPanel.onTouch(event) else touch.onTouch(event)
    }

    /** A touch that can become a long press, but not a tap. */
    private fun holdOnly(event: MotionEvent) {
        if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_MOVE) {
            touch.onTouch(event)
            return
        }
        val end = MotionEvent.obtain(event)
        end.action = MotionEvent.ACTION_CANCEL
        touch.onTouch(end)
        end.recycle()
    }

    /** Shows [voicePanel] and keeps the screen on, which nobody touches while they speak. */
    fun openVoice() {
        touch.cancelTouch()
        renderer.cancelAnimations()
        voicePanel.open()
        keepScreenOn = true
        accessibility.onContentChanged()
    }

    /** The keys come back as they were. [isKept] is false if the words are thrown away. */
    fun closeVoice(isKept: Boolean = true) {
        voicePanel.close(isKept)
        keepScreenOn = false
        accessibility.onContentChanged()
    }

    override fun getAccessibilityNodeProvider(): AccessibilityNodeProvider = accessibility

    override fun dispatchHoverEvent(event: MotionEvent): Boolean =
        accessibility.onHover(event) || super.dispatchHoverEvent(event)

    internal fun toggleCapsLock() {
        if (shiftMode == ShiftMode.CAPS_LOCK) listener.onShiftTap() else listener.onShiftDoubleTap()
    }

    internal val canToggleOneHanded: Boolean get() = !isLandscape

    internal fun toggleOneHanded() {
        val next = if (prefs.oneHandedMode == 0) 2 else 0
        setOneHandedMode(next)
        if (next == 0) {
            showGhostHud("Full Width", "", null, 1400L)
        } else {
            showGhostHud("One-Handed Mode", "tap side arrow to flip", null, 1400L)
        }
    }

    internal fun setOneHandedMode(newMode: Int) {
        prefs.oneHandedMode = newMode
        listener.onOneHandedModeChanged(newMode)
        rebuildLayout()
    }

    internal fun flipOneHandedSide() = setOneHandedMode(if (prefs.oneHandedMode == 2) 1 else 2)

    /** Handles a finger landing in the one-handed gutter: its two buttons, or nothing on the empty part. */
    internal fun handleGutterTap(x: Float, y: Float): Boolean {
        if (!keyLayout.isDocked) return false
        when {
            keyLayout.oneHandExpandRect.contains(x, y) -> setOneHandedMode(0)
            keyLayout.oneHandFlipRect.contains(x, y) -> flipOneHandedSide()
            else -> return keyLayout.isInGutter(x)
        }
        return true
    }

    /** Performs a key's action for a tap at (x, y). */
    internal fun commitKey(k: KeySpec, x: Float, y: Float, timeMs: Long) {
        if (emojiSearch.isActive) {
            commitSearchKey(k)
            return
        }
        when (k.action) {
            KeyAction.LETTER -> touch.commitLetter(k, x, y, timeMs)
            KeyAction.SYMBOL -> listener.onSymbolTap(k.label)
            KeyAction.DOT -> listener.onSymbolTap(".")
            KeyAction.SPACE -> listener.onSpaceTap(timeMs)
            KeyAction.BACKSPACE -> listener.onBackspaceTap()
            KeyAction.ENTER -> listener.onEnterTap()
            KeyAction.SHIFT -> if (touch.registerShiftTap(timeMs)) listener.onShiftDoubleTap() else listener.onShiftTap()
            KeyAction.MODE_QWERTY -> setMode(KeyboardMode.QWERTY)
            KeyAction.MODE_SYMBOLS_1 -> setMode(KeyboardMode.SYMBOLS_1)
            KeyAction.MODE_SYMBOLS_2 -> setMode(KeyboardMode.SYMBOLS_2)
            KeyAction.MODE_EMOJI -> setMode(KeyboardMode.EMOJI)
        }
    }

    /** While the search strip is open the letter keys edit the query, not the text field. */
    private fun commitSearchKey(k: KeySpec) {
        when (k.action) {
            KeyAction.LETTER -> emojiSearch.append(k.label[0].lowercaseChar())
            KeyAction.BACKSPACE -> if (emojiSearch.isQueryEmpty) exitEmojiSearch() else emojiSearch.deleteLast()
            KeyAction.ENTER -> {
                val top = emojiSearch.topResult
                if (top != null) pickEmojiFromSearch(top) else exitEmojiSearch()
            }
            KeyAction.MODE_EMOJI -> {
                exitEmojiSearch()
                setMode(KeyboardMode.EMOJI)
            }
            KeyAction.SPACE -> if (emojiSearch.isQueryEmpty) exitEmojiSearch() else emojiSearch.append(' ')
            else -> {}
        }
    }

    private companion object {
        /** A thumb that taps rolls less than this. */
        const val TAP_REACH_DP = 10f
    }
}
