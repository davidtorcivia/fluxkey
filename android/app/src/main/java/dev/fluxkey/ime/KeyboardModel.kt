package dev.fluxkey.ime

import android.graphics.RectF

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
    /** A swipe took a word out of the emoji search, or brought back what the last one took. The text stays as it is. */
    fun onSearchDelete() {}
    fun onSearchUndo() {}
    fun onKeyTouchDown() {}
    fun onOneHandedModeChanged(mode: Int) {}
    /** The emoji key was held, where [KeyboardCanvasView.hasVoiceKey] is true. */
    fun onVoiceKey() {}
    fun onVoiceDone() {}
    fun onVoiceCancel() {}
}
