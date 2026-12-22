package dev.fluxkey.ime

import android.graphics.Color
import kotlin.math.max
import kotlin.math.min

/**
 * Page colours derived from a keyboard theme.
 *
 * Themes are tuned for key caps, so anything carrying text or marking a control is moved towards the
 * theme's own text colour until it reads: 4.5:1 for text, 3:1 for control outlines.
 */
internal class Palette private constructor(
    val theme: KeyboardTheme,
    val background: Int,
    /** Fills of fields, groups and quiet buttons: the key colour. */
    val surface: Int,
    val text: Int,
    val secondary: Int,
    val outline: Int,
    val accent: Int,
    val warning: Int,
) {
    val isLight: Boolean get() = theme.isLight

    /** [surface] with some light on it, as far as [text] stays readable. */
    val raised: Int get() = (14 downTo 0).firstNotNullOf { step ->
        blend(surface, text, 0.02f * step).takeIf { step == 0 || contrast(it, text) >= 4.6f }
    }

    /** [color] as this theme would have it: taken some way towards its lettering, and clear of the page. */
    fun toned(color: Int): Int = readable(blend(color, text, 0.4f), background, text, 3f)

    companion object {
        fun of(theme: KeyboardTheme): Palette {
            val bg = theme.bgColor
            val surface = if (contrast(theme.keyBgColor, bg) >= 1.12f) theme.keyBgColor else blend(bg, theme.keyTextColor, 0.10f)
            // Pages lie on the page colour, on letter keys and on the space key.
            val hardest = listOf(bg, surface, theme.specialKeyBgColor).minByOrNull { contrast(theme.keyTextColor, it) } ?: bg
            return Palette(
                theme = theme,
                background = bg,
                surface = surface,
                text = theme.keyTextColor,
                secondary = readable(theme.hintTextColor, hardest, theme.keyTextColor, 4.6f),
                outline = readable(blend(bg, theme.keyTextColor, 0.3f), hardest, theme.keyTextColor, 3f),
                accent = theme.accentColor,
                warning = readable(if (theme.isLight) 0xFFC62839.toInt() else 0xFFFF7A85.toInt(), bg, theme.keyTextColor, 4.6f),
            )
        }

        fun mix(a: Palette, b: Palette, t: Float): Palette = when {
            t <= 0f -> a
            t >= 1f -> b
            else -> Palette(
                theme = mix(a.theme, b.theme, t),
                background = blend(a.background, b.background, t),
                surface = blend(a.surface, b.surface, t),
                text = blend(a.text, b.text, t),
                secondary = blend(a.secondary, b.secondary, t),
                outline = blend(a.outline, b.outline, t),
                accent = blend(a.accent, b.accent, t),
                warning = blend(a.warning, b.warning, t),
            )
        }

        private fun mix(a: KeyboardTheme, b: KeyboardTheme, t: Float) = b.copy(
            bgColor = blend(a.bgColor, b.bgColor, t),
            keyBgColor = blend(a.keyBgColor, b.keyBgColor, t),
            specialKeyBgColor = blend(a.specialKeyBgColor, b.specialKeyBgColor, t),
            keyPressedBgColor = blend(a.keyPressedBgColor, b.keyPressedBgColor, t),
            keyTextColor = blend(a.keyTextColor, b.keyTextColor, t),
            hintTextColor = blend(a.hintTextColor, b.hintTextColor, t),
            keyEdgeColor = blend(a.edge, b.edge, t),
        )

        /** What the edge of a key looks like, drawn or not. */
        private val KeyboardTheme.edge: Int get() = if (keyEdgeColor == 0) keyBgColor else keyEdgeColor

        fun blend(from: Int, to: Int, t: Float): Int {
            fun channel(shift: Int): Int {
                val a = from ushr shift and 0xFF
                val b = to ushr shift and 0xFF
                return (a + (b - a) * t + 0.5f).toInt().coerceIn(0, 255) shl shift
            }
            return channel(24) or channel(16) or channel(8) or channel(0)
        }

        fun contrast(a: Int, b: Int): Float {
            val la = Color.luminance(a)
            val lb = Color.luminance(b)
            return (max(la, lb) + 0.05f) / (min(la, lb) + 0.05f)
        }

        /** [color], moved towards [target] only as far as needed to reach [ratio] on [on]. */
        private fun readable(color: Int, on: Int, target: Int, ratio: Float): Int {
            for (step in 0..20) {
                val c = blend(color, target, step / 20f)
                if (contrast(c, on) >= ratio) return c
            }
            return target
        }
    }
}

internal fun Int.withAlpha(alpha: Float): Int = ((alpha * 255).toInt() shl 24) or (this and 0xFFFFFF)

/** Theme names as the settings show them. */
internal fun themeLabel(id: Int): String = when (id) {
    0 -> "Midnight"
    1 -> "Black"
    2 -> "Arctic"
    FluxThemes.ID_AUTO -> "Match system"
    FluxThemes.ID_DYNAMIC -> "Wallpaper"
    else -> FluxThemes.byId(id).name
}
