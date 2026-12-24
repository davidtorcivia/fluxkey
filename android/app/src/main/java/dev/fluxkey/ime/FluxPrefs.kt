package dev.fluxkey.ime

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import dev.fluxkey.ime.keys.HoldLetter
import org.json.JSONObject

data class KeyboardTheme(
    val name: String,
    val bgColor: Int,
    val keyBgColor: Int,
    val specialKeyBgColor: Int,
    val keyPressedBgColor: Int,
    val keyTextColor: Int,
    val hintTextColor: Int,
    val accentColor: Int,
    val hudBgColor: Int,
    val trailColor: Int,
    val isLight: Boolean = false,
    /** Hairline around every key; 0 for none. */
    val keyEdgeColor: Int = 0,
)

object FluxThemes {
    val ALL = listOf(
        KeyboardTheme(
            name = "Midnight",
            bgColor = 0xFF0A1030.toInt(),
            keyBgColor = 0xFF1A2868.toInt(),
            specialKeyBgColor = 0xFF121C4C.toInt(),
            keyPressedBgColor = 0xFF33489E.toInt(),
            keyTextColor = 0xFFF3E9D2.toInt(),
            hintTextColor = 0xFFAEB4D4.toInt(),
            accentColor = 0xFFF3E9D2.toInt(),
            hudBgColor = 0xF2162156.toInt(),
            trailColor = 0x80F3E9D2.toInt(),
        ),
        KeyboardTheme(
            name = "True AMOLED",
            bgColor = 0xFF000000.toInt(),
            keyBgColor = 0xFF000000.toInt(),
            specialKeyBgColor = 0xFF000000.toInt(),
            keyPressedBgColor = 0xFF2C2C2C.toInt(),
            keyTextColor = 0xFFFFFFFF.toInt(),
            hintTextColor = 0xFF8C8C8C.toInt(),
            accentColor = 0xFFFFFFFF.toInt(),
            hudBgColor = 0xF2141414.toInt(),
            trailColor = 0x80FFFFFF.toInt(),
            keyEdgeColor = 0xFF2D2D2D.toInt(),
        ),
        KeyboardTheme(
            name = "Arctic Slate",
            bgColor = 0xFFC3D0D9.toInt(),
            keyBgColor = 0xFFFAFCFD.toInt(),
            specialKeyBgColor = 0xFFDEE6EB.toInt(),
            keyPressedBgColor = 0xFFA9BCC8.toInt(),
            keyTextColor = 0xFF12191D.toInt(),
            hintTextColor = 0xFF56656F.toInt(),
            accentColor = 0xFF0B6A8C.toInt(),
            hudBgColor = 0xF2FFFFFF.toInt(),
            trailColor = 0x700B6A8C.toInt(),
            isLight = true,
        ),
        // Virtual theme slots resolved dynamically via `resolve(context, id)`:
        KeyboardTheme(
            name = "Auto (System)",
            bgColor = 0xFF0A1030.toInt(),
            keyBgColor = 0xFF1A2868.toInt(),
            specialKeyBgColor = 0xFF121C4C.toInt(),
            keyPressedBgColor = 0xFF33489E.toInt(),
            keyTextColor = 0xFFF3E9D2.toInt(),
            hintTextColor = 0xFFAEB4D4.toInt(),
            accentColor = 0xFFF3E9D2.toInt(),
            hudBgColor = 0xF2162156.toInt(),
            trailColor = 0x80F3E9D2.toInt(),
        ),
        KeyboardTheme(
            name = "Dynamic Monet",
            bgColor = 0xFF12141A.toInt(),
            keyBgColor = 0xFF202532.toInt(),
            specialKeyBgColor = 0xFF171B25.toInt(),
            keyPressedBgColor = 0xFF313B50.toInt(),
            keyTextColor = 0xFFF2F5FA.toInt(),
            hintTextColor = 0xFF8C97AB.toInt(),
            accentColor = 0xFF7CC8FF.toInt(),
            hudBgColor = 0xEB181D29.toInt(),
            trailColor = 0x807CC8FF.toInt(),
        ),
        KeyboardTheme(
            name = "Tomato",
            bgColor = 0xFFDD452B.toInt(),
            keyBgColor = 0xFFFF7355.toInt(),
            specialKeyBgColor = 0xFFF05A3E.toInt(),
            keyPressedBgColor = 0xFFFF9A82.toInt(),
            keyTextColor = 0xFF1D0402.toInt(),
            hintTextColor = 0xFF2B0703.toInt(),
            accentColor = 0xFF1D0402.toInt(),
            hudBgColor = 0xF2FF8468.toInt(),
            trailColor = 0x801D0402.toInt(),
            isLight = true,
        ),
        KeyboardTheme(
            name = "Butter",
            bgColor = 0xFFE3AC1B.toInt(),
            keyBgColor = 0xFFFFD75E.toInt(),
            specialKeyBgColor = 0xFFF5C53A.toInt(),
            keyPressedBgColor = 0xFFFFEBA6.toInt(),
            keyTextColor = 0xFF241C02.toInt(),
            hintTextColor = 0xFF5A4604.toInt(),
            accentColor = 0xFF241C02.toInt(),
            hudBgColor = 0xF2FFE68F.toInt(),
            trailColor = 0x80241C02.toInt(),
            isLight = true,
        ),
        KeyboardTheme(
            name = "Fern",
            bgColor = 0xFF07271D.toInt(),
            keyBgColor = 0xFF17573F.toInt(),
            specialKeyBgColor = 0xFF0F402E.toInt(),
            keyPressedBgColor = 0xFF267655.toInt(),
            keyTextColor = 0xFFE3F3CF.toInt(),
            hintTextColor = 0xFFA5C9A6.toInt(),
            accentColor = 0xFFE3F3CF.toInt(),
            hudBgColor = 0xF20E3A2A.toInt(),
            trailColor = 0x80E3F3CF.toInt(),
        ),
    )

    /** Theme ids in the order the picker shows them, light and dark apart where two would run together. */
    val SHOWN = listOf(3, 1, 4, 0, 7, 5, 6, 2)

    const val ID_AUTO = 3
    const val ID_DYNAMIC = 4

    fun byId(id: Int): KeyboardTheme = ALL[id.coerceIn(0, ALL.lastIndex)]

    /** Resolve live theme respecting Android system Dark/Light mode and Material You Monet wallpaper tokens (API 31+). */
    fun resolve(context: Context, id: Int): KeyboardTheme {
        val isNight = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        return when (id) {
            ID_AUTO -> if (isNight) ALL[0] else ALL[2]
            ID_DYNAMIC -> buildMonetTheme(context, isNight)
            else -> byId(id)
        }
    }

    private fun buildMonetTheme(context: Context, isNight: Boolean): KeyboardTheme {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return if (isNight) ALL[0] else ALL[2]
        }
        return runCatching {
            if (isNight) {
                val bg = context.getColor(android.R.color.system_accent1_900)
                val key = context.getColor(android.R.color.system_accent1_700)
                val special = context.getColor(android.R.color.system_accent1_800)
                val pressed = context.getColor(android.R.color.system_accent1_600)
                val text = context.getColor(android.R.color.system_accent1_50)
                val hint = context.getColor(android.R.color.system_accent1_200)
                val accent = context.getColor(android.R.color.system_accent1_100)
                val hud = (0xEB shl 24) or (key and 0x00FFFFFF)
                val trail = (0x80 shl 24) or (accent and 0x00FFFFFF)
                KeyboardTheme(
                    name = "Dynamic Monet",
                    bgColor = bg,
                    keyBgColor = key,
                    specialKeyBgColor = special,
                    keyPressedBgColor = pressed,
                    keyTextColor = text,
                    hintTextColor = hint,
                    accentColor = accent,
                    hudBgColor = hud,
                    trailColor = trail,
                    isLight = false,
                )
            } else {
                val bg = context.getColor(android.R.color.system_accent1_200)
                val key = context.getColor(android.R.color.system_accent1_100)
                val special = context.getColor(android.R.color.system_accent2_100)
                val pressed = context.getColor(android.R.color.system_accent1_50)
                val text = context.getColor(android.R.color.system_accent1_900)
                val hint = context.getColor(android.R.color.system_accent1_700)
                val accent = context.getColor(android.R.color.system_accent1_800)
                val hud = (0xF2 shl 24) or (key and 0x00FFFFFF)
                val trail = (0x70 shl 24) or (accent and 0x00FFFFFF)
                KeyboardTheme(
                    name = "Dynamic Monet",
                    bgColor = bg,
                    keyBgColor = key,
                    specialKeyBgColor = special,
                    keyPressedBgColor = pressed,
                    keyTextColor = text,
                    hintTextColor = hint,
                    accentColor = accent,
                    hudBgColor = hud,
                    trailColor = trail,
                    isLight = true,
                )
            }
        }.getOrElse { if (isNight) ALL[0] else ALL[2] }
    }
}

enum class ColorPopMode {
    RAINBOW_PER_TAP,
    CHAMELEON_APP,
    PRISM_GRADIENT,
    SOLID,
}

data class ColorPopPalette(
    val name: String,
    val mode: ColorPopMode,
    val previewColor: Int,
    val stops: IntArray,
)

object ColorPopPalettes {
    val ALL = listOf(
        ColorPopPalette(
            name = "Rainbow",
            mode = ColorPopMode.RAINBOW_PER_TAP,
            previewColor = 0xFFFB7185.toInt(),
            stops = intArrayOf(0xFFFB7185.toInt()),
        ),
        ColorPopPalette(
            name = "Chameleon",
            mode = ColorPopMode.CHAMELEON_APP,
            previewColor = 0xFF34D399.toInt(),
            stops = intArrayOf(0xFF34D399.toInt()),
        ),
        ColorPopPalette(
            name = "Prism",
            mode = ColorPopMode.PRISM_GRADIENT,
            previewColor = 0xFF5CE1E6.toInt(),
            stops = intArrayOf(
                0xFF38BDF8.toInt(),
                0xFF818CF8.toInt(),
                0xFFC084FC.toInt(),
                0xFFFB7185.toInt(),
                0xFFFBBF24.toInt(),
            ),
        ),
        ColorPopPalette(
            name = "Cyan",
            mode = ColorPopMode.SOLID,
            previewColor = 0xFF38E8F0.toInt(),
            stops = intArrayOf(0xFF38E8F0.toInt()),
        ),
        ColorPopPalette(
            name = "Violet",
            mode = ColorPopMode.SOLID,
            previewColor = 0xFFA78BFA.toInt(),
            stops = intArrayOf(0xFFA78BFA.toInt()),
        ),
        ColorPopPalette(
            name = "Ember",
            mode = ColorPopMode.SOLID,
            previewColor = 0xFFFF6B4A.toInt(),
            stops = intArrayOf(0xFFFF6B4A.toInt()),
        ),
    )

    fun byId(id: Int): ColorPopPalette = ALL[id.coerceIn(0, ALL.lastIndex)]

    /** Adapt pop luminance so colors stay crisp and legible on Arctic Slate light keys/HUD. */
    fun adaptForTheme(color: Int, isLightTheme: Boolean): Int {
        if (!isLightTheme) return color
        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        hsv[1] = hsv[1].coerceAtLeast(0.76f)
        hsv[2] = hsv[2].coerceAtMost(0.66f)
        return Color.HSVToColor(hsv)
    }

    /** Vibrant HSV rainbow color stepped smoothly per key tap (+31° stride so consecutive taps always pop!). */
    fun rainbowForTapIndex(tapIndex: Int, isLightTheme: Boolean = false): Int {
        val hue = ((tapIndex * 31) % 360).toFloat()
        return if (isLightTheme) {
            Color.HSVToColor(floatArrayOf(hue, 0.84f, 0.66f))
        } else {
            Color.HSVToColor(floatArrayOf(hue, 0.78f, 1.0f))
        }
    }

    /** Chameleon Mode: matches current foreground app's signature color or Material You dynamic wallpaper accent! */
    fun chameleonForApp(context: Context, packageName: String?, isLightTheme: Boolean = false): Int {
        val p = (packageName ?: "").lowercase()
        val raw = when {
            p.contains("whatsapp") -> 0xFF25D366.toInt()
            p.contains("instagram") -> 0xFFF43F5E.toInt()
            p.contains("slack") -> 0xFFE879F9.toInt()
            p.contains("discord") -> 0xFF818CF8.toInt()
            p.contains("telegram") || p.contains("signal") -> 0xFF38BDF8.toInt()
            p.contains("messaging") || p.contains("mms") || p.contains("messenger") -> 0xFF60A5FA.toInt()
            p.contains("gmail") || p.contains("youtube") || p.contains("reddit") -> 0xFFFF6B4A.toInt()
            p.contains("spotify") -> 0xFF1DB954.toInt()
            p.contains("termux") || p.contains("github") || p.contains("ssh") -> 0xFF34D399.toInt()
            p.contains("twitter") || p.contains("x.android") -> 0xFF38BDF8.toInt()
            else -> materialYouAccent(context, isLightTheme)
        }
        return adaptForTheme(raw, isLightTheme)
    }

    private fun materialYouAccent(context: Context, isLightTheme: Boolean): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return runCatching {
                context.getColor(
                    if (isLightTheme) android.R.color.system_accent1_600
                    else android.R.color.system_accent1_300
                )
            }.getOrDefault(if (isLightTheme) 0xFF0077CC.toInt() else 0xFF5CE1E6.toInt())
        }
        return if (isLightTheme) 0xFF0077CC.toInt() else 0xFF5CE1E6.toInt()
    }

    fun colorAt(
        palette: ColorPopPalette,
        normX: Float,
        tapIndex: Int,
        chameleonColor: Int,
        isLightTheme: Boolean = false,
    ): Int = when (palette.mode) {
        ColorPopMode.RAINBOW_PER_TAP -> rainbowForTapIndex(tapIndex, isLightTheme)
        ColorPopMode.CHAMELEON_APP -> adaptForTheme(chameleonColor, isLightTheme)
        ColorPopMode.SOLID -> adaptForTheme(palette.stops[0], isLightTheme)
        ColorPopMode.PRISM_GRADIENT -> {
            val stops = palette.stops
            val clamped = normX.coerceIn(0f, 1f) * (stops.size - 1)
            val idx = clamped.toInt().coerceIn(0, stops.size - 2)
            val frac = clamped - idx
            val c0 = stops[idx]
            val c1 = stops[idx + 1]
            val r = ((c0 shr 16 and 0xFF) + (((c1 shr 16 and 0xFF) - (c0 shr 16 and 0xFF)) * frac)).toInt()
            val g = ((c0 shr 8 and 0xFF) + (((c1 shr 8 and 0xFF) - (c0 shr 8 and 0xFF)) * frac)).toInt()
            val b = ((c0 and 0xFF) + (((c1 and 0xFF) - (c0 and 0xFF)) * frac)).toInt()
            adaptForTheme((0xFF shl 24) or (r shl 16) or (g shl 8) or b, isLightTheme)
        }
    }
}

/**
 * The settings that go into a backup, each with a value of its type. Not among them: what belongs to this phone, such
 * as the model file, which fields the user typed in, and the shortcuts, which the brain in the backup holds.
 */
private val BACKED_UP: Map<String, Any> = mapOf(
    "theme_id" to 0, "color_pop_id" to 0, "key_anim" to true,
    "height_dp" to 0, "bottom_lift_dp" to 0, "minimal_3row" to true, "one_handed_mode" to 0,
    "ghost_hud" to true, "next_word_ghost" to true, "clipboard_ghost" to true,
    "quick_flick_nums" to true, "double_space_period" to true, "correct_everywhere" to true,
    "haptics" to true, "swipe_dp" to 0, "debug_xray" to true,
    "recent_emojis" to "", "emoji_choices" to "", "line_recent" to "", "line_meanings" to "",
    "hold_letter" to 0, "sym_key_code" to 0, "sym_key_scan" to 0, "key_swipe_percent" to 0,
)

class FluxPrefs(context: Context, private val forKeyboard: Boolean = false) {
    private val own = context.getSharedPreferences("fluxkey_prefs", Context.MODE_PRIVATE)
    private val basic by lazy { context.getSharedPreferences(CrashGuard.BASIC_PREFS, Context.MODE_PRIVATE) }

    /** While the user's settings may be what crashes the keyboard, it gets the defaults. */
    private val sp: SharedPreferences get() = if (forKeyboard && CrashGuard.basic) basic else own

    /** What was never changed is null, so that restoring it brings the default back. */
    internal fun exportSettings() = JSONObject().apply {
        val all = own.all
        for (key in BACKED_UP.keys) put(key, all[key] ?: JSONObject.NULL)
    }

    /** Leaves alone what [from] does not mention or holds in another type, which would crash every later read. */
    internal fun importSettings(from: JSONObject) {
        val edit = own.edit()
        for ((key, sample) in BACKED_UP) {
            val value = from.opt(key) ?: continue
            when {
                value == JSONObject.NULL -> edit.remove(key)
                value.javaClass != sample.javaClass -> {}
                value is Int -> edit.putInt(key, value)
                value is Boolean -> edit.putBoolean(key, value)
                value is String -> edit.putString(key, value)
            }
        }
        edit.apply()
    }

    var keyboardHeightDp: Int
        get() = sp.getInt("height_dp", 220).coerceIn(160, 280)
        set(v) = sp.edit().putInt("height_dp", v.coerceIn(160, 280)).apply()

    var bottomLiftDp: Int
        get() = sp.getInt("bottom_lift_dp", 16).coerceIn(0, 56)
        set(v) = sp.edit().putInt("bottom_lift_dp", v.coerceIn(0, 56)).apply()

    var minimal3Row: Boolean
        get() = sp.getBoolean("minimal_3row", false)
        set(v) = sp.edit().putBoolean("minimal_3row", v).apply()

    /** `0 = Full Width`, `1 = One-Handed Left (82%)`, `2 = One-Handed Right (82%)`. */
    var oneHandedMode: Int
        get() = sp.getInt("one_handed_mode", 0).coerceIn(0, 2)
        set(v) = sp.edit().putInt("one_handed_mode", v.coerceIn(0, 2)).apply()

    var showGhostHud: Boolean
        get() = sp.getBoolean("ghost_hud", true)
        set(v) = sp.edit().putBoolean("ghost_hud", v).apply()

    var nextWordGhost: Boolean
        get() = sp.getBoolean("next_word_ghost", true)
        set(v) = sp.edit().putBoolean("next_word_ghost", v).apply()

    var clipboardGhost: Boolean
        get() = sp.getBoolean("clipboard_ghost", true)
        set(v) = sp.edit().putBoolean("clipboard_ghost", v).apply()

    var quickFlickNumbers: Boolean
        get() = sp.getBoolean("quick_flick_nums", true)
        set(v) = sp.edit().putBoolean("quick_flick_nums", v).apply()

    var doubleSpacePeriod: Boolean
        get() = sp.getBoolean("double_space_period", true)
        set(v) = sp.edit().putBoolean("double_space_period", v).apply()

    /** Correct and learn even in fields whose app set `TYPE_TEXT_FLAG_NO_SUGGESTIONS`. */
    var correctEverywhere: Boolean
        get() = sp.getBoolean("correct_everywhere", false)
        set(v) = sp.edit().putBoolean("correct_everywhere", v).apply()

    /**
     * Fields with that flag where the user typed sentences ([FieldFacts.storageKey]), newest first. A `!` in front
     * marks one where the user took the corrections back. Never leaves the device: it is not in
     * [BACKED_UP].
     */
    val proseFields: List<String>
        get() = sp.getString("prose_fields", null)?.split('\n').orEmpty()

    /** Null if nothing is known about the field. */
    fun wantsCorrections(key: String): Boolean? = proseFields.let { if (key in it) true else if ("!$key" in it) false else null }

    /** @param wanted what [wantsCorrections] says from now on. */
    fun rememberField(key: String, wanted: Boolean?) {
        val others = proseFields - setOf(key, "!$key")
        saveProseFields(if (wanted == null) others else listOf(if (wanted) key else "!$key") + others)
    }

    private fun saveProseFields(keys: List<String>) {
        // An old one that drops out only has to be learned again.
        sp.edit().putString("prose_fields", keys.take(100).joinToString("\n").ifEmpty { null }).apply()
    }

    var hapticsEnabled: Boolean
        get() = sp.getBoolean("haptics", true)
        set(v) = sp.edit().putBoolean("haptics", v).apply()

    var swipeThresholdDp: Int
        get() = sp.getInt("swipe_dp", 30).coerceIn(18, 52)
        set(v) = sp.edit().putInt("swipe_dp", v.coerceIn(18, 52)).apply()

    // ---- Real keys ----

    /** What holding a letter does. */
    internal var holdLetter: HoldLetter
        get() = HoldLetter.entries.getOrElse(sp.getInt("hold_letter", 0)) { HoldLetter.CAPITAL }
        set(v) = sp.edit().putInt("hold_letter", v.ordinal).apply()

    /** `KeyEvent.KEYCODE_*` of the key chosen for Sym, 0 if the user never chose one. */
    val symKeyCode: Int get() = sp.getInt("sym_key_code", 0)

    /** Its scan code, for two keys with the same [symKeyCode]. 0 if it has none. */
    val symKeyScan: Int get() = sp.getInt("sym_key_scan", 0)

    /** One number for it: the scan code, or the key code below zero if it has none. 0 if the user never chose one. */
    val symKey: Int get() = if (symKeyScan != 0) symKeyScan else -symKeyCode

    fun setSymKey(code: Int, scan: Int) = sp.edit().putInt("sym_key_code", code).putInt("sym_key_scan", scan).apply()

    /** What was taken last from the line that finds signs, and what is meant by some letters there. See `LineChoices`. */
    internal var lineRecent: String
        get() = sp.getString("line_recent", "") ?: ""
        set(v) = sp.edit().putString("line_recent", v).apply()

    internal var lineMeanings: String
        get() = sp.getString("line_meanings", "") ?: ""
        set(v) = sp.edit().putString("line_meanings", v).apply()

    /** How far a thumb goes on the keys until it is a swipe, in percent of the usual way. */
    var keySwipePercent: Int
        get() = sp.getInt("key_swipe_percent", 100).coerceIn(60, 180)
        set(v) = sp.edit().putInt("key_swipe_percent", v.coerceIn(60, 180)).apply()

    /** Someone typed with real keys on this phone. Set by the keyboard, and not in the backup. */
    var realKeysUsed: Boolean
        get() = sp.getBoolean("real_keys_used", false)
        set(v) = sp.edit().putBoolean("real_keys_used", v).apply()

    /** The keys of this phone feel a thumb that slides over them. Not in the backup either. */
    var keySurfaceSeen: Boolean
        get() = sp.getBoolean("key_surface_seen", false)
        set(v) = sp.edit().putBoolean("key_surface_seen", v).apply()

    var themeId: Int
        get() = sp.getInt("theme_id", 0).coerceIn(0, FluxThemes.ALL.lastIndex)
        set(v) = sp.edit().putInt("theme_id", v.coerceIn(0, FluxThemes.ALL.lastIndex)).apply()

    var colorPopId: Int
        get() = sp.getInt("color_pop_id", 0).coerceIn(0, ColorPopPalettes.ALL.lastIndex)
        set(v) = sp.edit().putInt("color_pop_id", v.coerceIn(0, ColorPopPalettes.ALL.lastIndex)).apply()

    var keyAnimEnabled: Boolean
        get() = sp.getBoolean("key_anim", true)
        set(v) = sp.edit().putBoolean("key_anim", v).apply()

    var debugXray: Boolean
        get() = sp.getBoolean("debug_xray", false)
        set(v) = sp.edit().putBoolean("debug_xray", v).apply()

    /** Empty if there is no model. Setting it always means that the file is another one now. */
    var ggufModelPath: String
        get() = sp.getString("gguf_path", "") ?: ""
        set(v) = sp.edit()
            .putString("gguf_path", v)
            .putLong("gguf_import_gen", ggufImportGen + 1)
            .remove("model_call_ms")
            .remove("model_broken")
            .apply()

    /** Goes up with every change of the model file. */
    val ggufImportGen: Long
        get() = sp.getLong("gguf_import_gen", 0L)

    /** How long one look of the installed model takes on this phone, 0 while unknown. */
    var modelCallMs: Float
        get() = sp.getFloat("model_call_ms", 0f)
        set(v) = sp.edit().putFloat("model_call_ms", v).apply()

    /** The installed file is no model that runs here. */
    var modelBroken: Boolean
        get() = sp.getBoolean("model_broken", false)
        set(v) = sp.edit().putBoolean("model_broken", v).apply()

    fun getRecentEmojis(): List<String> {
        val raw = sp.getString("recent_emojis", "") ?: ""
        if (raw.isEmpty()) return EmojiCatalog.DEFAULT_RECENTS
        return raw.split('\t').filter { it.isNotEmpty() }
    }

    fun recordRecentEmoji(emoji: String) {
        val list = getRecentEmojis().toMutableList()
        list.remove(emoji)
        list.add(0, emoji)
        if (list.size > 32) list.subList(32, list.size).clear()
        sp.edit().putString("recent_emojis", list.joinToString("\t")).apply()
    }

    /** The skin tone or person picked last, by the emoji that stands for it in the grid. */
    fun getEmojiChoices(): Map<String, String> =
        (sp.getString("emoji_choices", "") ?: "").split('\t').filter { ' ' in it }
            .associate { it.substringBefore(' ') to it.substringAfter(' ') }

    fun setEmojiChoice(emoji: String, form: String) {
        val all = getEmojiChoices() - emoji + (if (form == emoji) emptyMap() else mapOf(emoji to form))
        sp.edit().putString("emoji_choices", all.entries.joinToString("\t") { "${it.key} ${it.value}" }).apply()
    }

    fun getSnippets(): Map<String, String> {
        val json = sp.getString("snippets_json", null) ?: return legacySnippets()
        val out = LinkedHashMap<String, String>()
        runCatching {
            val o = JSONObject(json)
            for (trigger in o.keys()) out[trigger] = o.getString(trigger)
        }
        return out
    }

    /** Snippets saved up to 1.7.0. That format cut an expansion off at its first line break. */
    private fun legacySnippets(): Map<String, String> {
        val raw = sp.getString("snippets", "") ?: ""
        if (raw.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (line in raw.split('\n')) {
            val tab = line.indexOf('\t')
            if (tab > 0) {
                out[line.substring(0, tab)] = line.substring(tab + 1)
            }
        }
        return out
    }

    fun putSnippet(trigger: String, expansion: String) = editSnippets { map ->
        if (expansion.isEmpty()) map.remove(trigger) else map[trigger] = expansion
    }

    /** Adds the snippets whose trigger is not in the list yet. */
    fun addMissingSnippets(snippets: Map<String, String>) = editSnippets { map ->
        for ((trigger, expansion) in snippets) map.putIfAbsent(trigger, expansion)
    }

    private inline fun editSnippets(change: (MutableMap<String, String>) -> Unit) {
        // All FluxPrefs share one `sp`; an import on another thread must not undo an edit in the settings.
        synchronized(sp) {
            val map = getSnippets().toMutableMap()
            change(map)
            sp.edit().putString("snippets_json", JSONObject(map.toMap()).toString()).remove("snippets").apply()
        }
    }
}
