package dev.fluxkey.ime

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ImageView

/** For a keyboard that is looked at, not typed on. */
internal object SilentKeyboard : KeyboardListener {
    override fun onLetterTap(
        normX: Float, normY: Float, timestampMs: Long, touchMajor: Float, touchMinor: Float, orientation: Float, fallbackChar: Char,
    ) {}
    override fun onSymbolTap(text: String) {}
    override fun onSpaceTap(timestampMs: Long) {}
    override fun onBackspaceTap(fromRepeat: Boolean) {}
    override fun onEnterTap() {}
    override fun onShiftTap() {}
    override fun onShiftDoubleTap() {}
    override fun onSwipeLeftDeleteWord() {}
    override fun onSwipeRightSpace(timestampMs: Long) {}
    override fun onSwipeDownCycle() {}
    override fun onSwipeUpUndoOrLearn(topRowDigit: String?) {}
    override fun onCursorScrub(deltaChars: Int) {}
    override fun onEmojiSelected(emoji: String) {}
    override fun onHudEmojiTap(emoji: String) {}
    override fun onHudPillTap() {}
    override fun onModeChanged(newMode: KeyboardMode) {}
    override fun onLetterLayoutChanged(chars: String, rects: FloatArray) {}
    override fun onFanTick() {}
}

/**
 * The real keyboard view as a picture of itself. Touches light up keys in the chosen tap colour;
 * nothing is typed and no setting changes.
 */
@SuppressLint("ViewConstructor")
internal class KeyboardPreview(context: Context, prefs: FluxPrefs) : ViewGroup(context) {
    val keyboard = KeyboardCanvasView(portrait(context), prefs, SilentKeyboard)
    val overlay = GestureOverlay(context)

    init {
        keyboard.renderer.outlined = true
        addView(keyboard)
        addView(overlay)
        contentDescription = "Keyboard preview"
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        keyboard.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        overlay.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    fun key(match: (KeySpec) -> Boolean): KeySpec? = keyboard.keyLayout.keys.firstOrNull(match)

    /** Shows the settings as they are now. */
    fun refresh() {
        keyboard.applyPrefs()
        keyboard.setActiveAppPackage("")
    }

    fun paint(theme: KeyboardTheme) {
        keyboard.paints.apply(theme)
        keyboard.renderer.invalidateCache()
        keyboard.invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        keyboard.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), 0)
        overlay.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(keyboard.measuredHeight, MeasureSpec.EXACTLY))
        setMeasuredDimension(w, keyboard.measuredHeight)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        keyboard.layout(0, 0, keyboard.measuredWidth, keyboard.measuredHeight)
        overlay.layout(0, 0, overlay.measuredWidth, overlay.measuredHeight)
        // The keyboard reserves the screen edges for its own swipes. Here they belong to Back.
        keyboard.systemGestureExclusionRects = emptyList<Rect>()
    }

    /** Lights up the key at ([x], [y]) in the chosen tap colour. */
    fun press(x: Float, y: Float) {
        val key = keyboard.keyLayout.keys.firstOrNull { it.rect.contains(x, y) } ?: return
        keyboard.renderer.startTap(key, x, y)
        keyboard.renderer.releaseTap()
    }

    override fun onInterceptTouchEvent(ev: MotionEvent) = true

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) press(event.x, event.y)
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = ImageView::class.java.name
    }

    companion object {
        /** In landscape the preview sits beside the settings, where the portrait keyboard is the one that fits. */
        private fun portrait(context: Context): Context {
            val config = context.resources.configuration
            if (config.orientation != Configuration.ORIENTATION_LANDSCAPE || config.screenHeightDp >= SettingsShell.MIN_STACKED_DP) return context
            return context.createConfigurationContext(Configuration(config).apply { orientation = Configuration.ORIENTATION_PORTRAIT })
        }
    }
}
