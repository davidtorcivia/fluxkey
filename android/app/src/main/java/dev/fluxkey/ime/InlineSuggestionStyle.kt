package dev.fluxkey.ime

import android.annotation.TargetApi
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.Size
import android.view.inputmethod.InlineSuggestionsRequest
import android.widget.inline.InlinePresentationSpec

/**
 * What the keyboard tells password managers about the suggestions it can show.
 *
 * The style is version 1 of the androidx.autofill inline contract, the only one there is: password
 * managers check for it by name, and the system's renderer reads these keys. They are written by hand
 * because the library would otherwise be the app's only dependency; a test compares them with it.
 */
@TargetApi(Build.VERSION_CODES.R)
internal object InlineSuggestionStyle {
    const val CHIP_HEIGHT_DP = 40f

    /** The renderer may draw this many at most for all apps together before it drops the oldest (30). */
    const val MAX_SUGGESTIONS = 8

    private const val UI_VERSIONS = "androidx.autofill.inline.ui.version:key"
    private const val UI_VERSION_1 = "androidx.autofill.inline.ui.version:v1"

    /** Null if the system cannot render the only style there is. It then shows its own popup instead. */
    fun createRequest(
        context: Context,
        uiExtras: Bundle,
        theme: KeyboardTheme,
        stripWidthPx: Int,
    ): InlineSuggestionsRequest? {
        if (uiExtras.getStringArrayList(UI_VERSIONS)?.contains(UI_VERSION_1) != true) return null
        val density = context.resources.displayMetrics.density
        val height = (CHIP_HEIGHT_DP * density).toInt()
        val maxWidth = minOf(320f * density, stripWidthPx * 0.75f).toInt().coerceAtLeast(height)
        val spec = InlinePresentationSpec.Builder(Size(height, height), Size(maxWidth, height))
            .setStyle(style(theme, density))
            .build()
        // One spec would do by the contract. One for each protects against managers that index the list.
        return InlineSuggestionsRequest.Builder(List(MAX_SUGGESTIONS) { spec })
            .setMaxSuggestionCount(MAX_SUGGESTIONS)
            .setSupportedLocales(context.resources.configuration.locales)
            .build()
    }

    /**
     * The chip itself is transparent and [InlineSuggestionStrip] draws the pill behind it. A drawable of
     * this app would have to be loaded by the renderer's process, and where that fails (work profile,
     * Secure Folder) the chip falls back to white, with the light text of a dark theme on it.
     */
    fun style(theme: KeyboardTheme, density: Float): Bundle {
        fun px(dp: Float) = (dp * density).toInt()
        val chip = Bundle().apply {
            putBoolean("style_v1", true)
            putBundle("single_icon_chip_style", viewStyle(px(9f)))
            putBundle("single_icon_chip_icon_style", iconStyle(theme.keyTextColor, px(22f)))
            putBundle("chip_style", viewStyle(px(12f)))
            putBundle("start_icon_style", iconStyle(theme.keyTextColor, px(20f)))
            putBundle("title_style", textStyle(theme.keyTextColor, 14f, px(5f)))
            putBundle("subtitle_style", textStyle(theme.hintTextColor, 13f, px(5f)))
            putBundle("end_icon_style", iconStyle(theme.hintTextColor, px(20f)))
        }
        return Bundle().apply {
            putStringArrayList(UI_VERSIONS, arrayListOf(UI_VERSION_1))
            putBundle(UI_VERSION_1, chip)
        }
    }

    private fun viewStyle(sidePadding: Int) = Bundle().apply {
        putBoolean("view_style", true)
        putInt("background_color", Color.TRANSPARENT)
        putIntArray("padding", intArrayOf(sidePadding, 0, sidePadding, 0))
    }

    private fun textStyle(color: Int, sizeSp: Float, endMargin: Int) = Bundle().apply {
        putBoolean("text_view_style", true)
        putIntArray("layout_margin", intArrayOf(endMargin, 0, endMargin, 0))
        putInt("text_color", color)
        putFloat("text_size", sizeSp)
        putString("text_font_family", "sans-serif-medium")
        putInt("text_font_style", 0)
    }

    /** Managers with a coloured logo exempt it from the tint, as the contract tells them to. */
    private fun iconStyle(tint: Int, maxSize: Int) = Bundle().apply {
        putBoolean("image_view_style", true)
        putInt("image_max_width", maxSize)
        putInt("image_max_height", maxSize)
        putParcelable("image_tint_list", ColorStateList.valueOf(tint))
    }
}
