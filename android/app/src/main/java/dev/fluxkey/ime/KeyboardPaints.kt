package dev.fluxkey.ime

import android.graphics.Paint
import android.graphics.Typeface

/** Theme colours and the paints built from them, shared by the key grid, the overlays and the emoji panel. */
internal class KeyboardPaints(var theme: KeyboardTheme) {
    val background = Paint()
    val key = Paint(Paint.ANTI_ALIAS_FLAG)
    val specialKey = Paint(Paint.ANTI_ALIAS_FLAG)
    val pressedKey = Paint(Paint.ANTI_ALIAS_FLAG)
    val hudBackground = Paint(Paint.ANTI_ALIAS_FLAG)

    /** Scratch fill: every user sets the colour right before drawing. */
    val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    /** Key labels: every user sets size and colour right before drawing. */
    val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    val hint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
        typeface = Typeface.DEFAULT
    }
    val hudText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    val emoji = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }

    fun apply(newTheme: KeyboardTheme) {
        theme = newTheme
        background.color = newTheme.bgColor
        key.color = newTheme.keyBgColor
        specialKey.color = newTheme.specialKeyBgColor
        pressedKey.color = newTheme.keyPressedBgColor
        hint.color = newTheme.hintTextColor
        hudBackground.color = newTheme.hudBgColor
    }

    fun forKey(action: KeyAction): Paint = when (action) {
        KeyAction.LETTER, KeyAction.SYMBOL, KeyAction.DOT -> key
        else -> specialKey
    }
}

/** Baseline that centres text vertically on [centerY]. Allocates nothing. */
internal fun Paint.centeredBaseline(centerY: Float): Float = centerY - (ascent() + descent()) * 0.5f
