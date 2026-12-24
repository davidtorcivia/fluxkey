package dev.fluxkey.ime

import android.graphics.RectF

/**
 * Key geometry for one view size: which keys exist, where they sit, and which one a touch belongs to.
 * Rebuilt whenever the size, mode, field kind or docking changes; read-only between rebuilds.
 */
internal class KeyboardLayout {
    val keys = ArrayList<KeySpec>(40)
    var shiftKey: KeySpec? = null
        private set

    /** One-handed horizontal bounds; `0..width` when not docked. */
    var dockLeft = 0f
        private set
    var dockRight = 1f
        private set
    var letterGridTop = 0f
        private set
    var letterGridBottom = 1f
        private set
    val oneHandFlipRect = RectF()
    val oneHandExpandRect = RectF()

    val emojiSearchTabRect = RectF()
    val emojiTabRects = ArrayList<RectF>(8)
    val emojiBottomKeys = ArrayList<KeySpec>(4)

    /** Letters of the QWERTY grid and their `centerX, centerY, width, height` in grid units. */
    private val letterChars = StringBuilder(26)
    private var letterRects = FloatArray(0)

    private var splitGapLeft = 0f
    private var splitGapRight = 0f
    private var density = 1f
    private var viewHeight = 0f

    val dockWidth: Float get() = (dockRight - dockLeft).coerceAtLeast(1f)
    val letterGridHeight: Float get() = (letterGridBottom - letterGridTop).coerceAtLeast(1f)
    val isDocked: Boolean get() = !oneHandExpandRect.isEmpty

    class Params(
        val width: Float,
        val height: Float,
        val density: Float,
        val mode: KeyboardMode,
        val fieldKind: FieldKind,
        val enterLabel: String,
        val minimal3Row: Boolean,
        /** `0` full width, `1` docked left, `2` docked right. */
        val oneHandedMode: Int,
        val topBarPx: Float,
        val chinPx: Float,
        /** False if nothing but the bounds is needed. */
        val hasKeys: Boolean = true,
    )

    fun rebuild(p: Params, onLetterLayout: (String, FloatArray) -> Unit) {
        keys.clear()
        shiftKey = null
        splitGapLeft = 0f
        splitGapRight = 0f
        emojiTabRects.clear()
        emojiBottomKeys.clear()
        density = p.density
        viewHeight = p.height
        if (p.width <= 0f || p.height <= 0f) return

        if (!p.hasKeys) {
            dockLeft = 0f
            dockRight = p.width
            oneHandExpandRect.setEmpty()
            oneHandFlipRect.setEmpty()
            return
        }
        val dockedW = if (p.oneHandedMode == 0) p.width else p.width * 0.82f
        dockLeft = if (p.oneHandedMode == 2) p.width - dockedW else 0f
        dockRight = dockLeft + dockedW
        val padY = 4f * density
        val usableH = (p.height - p.topBarPx - p.chinPx - padY).coerceAtLeast(80f * density)
        placeGutterButtons(p, usableH)

        if (p.mode == KeyboardMode.EMOJI) {
            placeEmojiPanel(dockedW, p.topBarPx, usableH, padY)
        } else {
            placeRows(p, dockedW, usableH, padY)
            if (p.mode == KeyboardMode.QWERTY && letterChars.length == 26) {
                onLetterLayout(letterChars.toString(), letterRects)
            }
        }
    }

    /** One-handed side gutter controls: expand back to full width, and flip to the other side. */
    private fun placeGutterButtons(p: Params, usableH: Float) {
        if (p.oneHandedMode == 0) {
            oneHandExpandRect.setEmpty()
            oneHandFlipRect.setEmpty()
            return
        }
        val left = if (p.oneHandedMode == 2) 4f * density else dockRight + 4f * density
        val right = if (p.oneHandedMode == 2) dockLeft - 4f * density else p.width - 4f * density
        val midY = p.topBarPx + usableH * 0.5f
        val btnH = 44f * density
        oneHandExpandRect.set(left, midY - btnH - 6f * density, right, midY - 6f * density)
        oneHandFlipRect.set(left, midY + 6f * density, right, midY + btnH + 6f * density)
    }

    private fun placeRows(p: Params, dockedW: Float, usableH: Float, padY: Float) {
        val padX = 3f * density
        // Foldables and tablets get a split layout with a dead centre, so both thumbs reach.
        val split = p.mode == KeyboardMode.QWERTY &&
            !p.minimal3Row &&
            p.oneHandedMode == 0 &&
            p.width / density >= 600f
        val rows = KeyRows.forMode(p.mode, p.fieldKind, p.enterLabel, p.minimal3Row, split)
        val rowWeights = if (rows.size == 4) floatArrayOf(1f, 1f, 1f, 1.14f) else floatArrayOf(1f, 1f, 1f)
        val totalRowWeight = rowWeights.sum()

        letterGridTop = p.topBarPx
        letterGridBottom = p.topBarPx + usableH * (if (rows.size == 4) 3f / totalRowWeight else 1f)
        letterChars.setLength(0)
        letterRects = FloatArray(26 * 4)

        var y = p.topBarPx
        for (r in rows.indices) {
            val rowH = usableH * (rowWeights[r] / totalRowWeight)
            val row = rows[r]
            if (split) {
                val gap = dockedW * 0.16f
                val halfW = (dockedW - gap) * 0.5f
                splitGapLeft = dockLeft + halfW
                splitGapRight = dockLeft + halfW + gap
                val splitAt = SPLIT_LEFT_COUNTS[r].coerceIn(1, row.size - 1)
                placeRun(row.subList(0, splitAt), p.mode, r, dockLeft, halfW, dockedW, y, rowH, padX, padY)
                placeRun(row.subList(splitAt, row.size), p.mode, r, splitGapRight, halfW, dockedW, y, rowH, padX, padY)
            } else {
                val inset = if (p.mode == KeyboardMode.QWERTY && r == 1) dockedW * 0.05f else 0f
                placeRun(row, p.mode, r, dockLeft + inset, dockedW - 2f * inset, dockedW, y, rowH, padX, padY)
            }
            y += rowH
        }
    }

    /** Lays [run] out left to right across [runWidth], sharing it by key weight. */
    private fun placeRun(
        run: List<KeySpec>,
        mode: KeyboardMode,
        row: Int,
        startX: Float,
        runWidth: Float,
        dockedW: Float,
        y: Float,
        rowH: Float,
        padX: Float,
        padY: Float,
    ) {
        val totalW = run.sumOf { it.weight.toDouble() }.toFloat()
        var x = startX
        for (template in run) {
            val keyW = runWidth * (template.weight / totalW)
            val key = template.copy(rect = RectF(x + padX, y + padY, x + keyW - padX, y + rowH - padY), row = row)
            keys.add(key)
            if (key.action == KeyAction.SHIFT) shiftKey = key
            if (mode == KeyboardMode.QWERTY && key.action == KeyAction.LETTER) recordLetter(key, dockedW)
            x += keyW
        }
    }

    /** Normalized against the docked grid width so touch Gaussians hold in one-handed and split modes. */
    private fun recordLetter(key: KeySpec, dockedW: Float) {
        if (letterChars.length >= 26) return
        val base = letterChars.length * 4
        letterChars.append(key.label[0].lowercaseChar())
        letterRects[base] = (key.rect.centerX() - dockLeft) / dockedW
        letterRects[base + 1] = (key.rect.centerY() - letterGridTop) / letterGridHeight
        letterRects[base + 2] = key.rect.width() / dockedW
        letterRects[base + 3] = key.rect.height() / letterGridHeight
    }

    private fun placeEmojiPanel(w: Float, topBarPx: Float, usableH: Float, padY: Float) {
        val padX = 3f * density
        val tabH = EMOJI_TAB_DP * density
        val bottomH = EMOJI_BOTTOM_DP * density
        // Slot 0 is the search tab, the categories follow.
        val tabW = w / (EmojiCatalog.CATEGORIES.size + 1)
        emojiSearchTabRect.set(dockLeft, topBarPx, dockLeft + tabW, topBarPx + tabH)
        for (i in EmojiCatalog.CATEGORIES.indices) {
            emojiTabRects.add(
                RectF(dockLeft + (i + 1) * tabW, topBarPx, dockLeft + (i + 2) * tabW, topBarPx + tabH)
            )
        }

        val y = topBarPx + usableH - bottomH
        val totalW = KeyRows.EMOJI_BOTTOM.sumOf { it.weight.toDouble() }.toFloat()
        var x = dockLeft
        for (template in KeyRows.EMOJI_BOTTOM) {
            val keyW = w * (template.weight / totalW)
            emojiBottomKeys.add(
                template.copy(rect = RectF(x + padX, y + padY, x + keyW - padX, y + bottomH - padY))
            )
            x += keyW
        }
    }

    fun isInGutter(x: Float): Boolean = isDocked && (x < dockLeft || x > dockRight)

    /** The empty centre of the split layout, where a resting palm or thumb must not fire edge keys. */
    fun isInSplitDeadZone(x: Float): Boolean {
        if (splitGapRight <= splitGapLeft) return false
        val margin = 6f * density
        return x > splitGapLeft + margin && x < splitGapRight - margin
    }

    /** The key under a touch, or the nearest one: gaps between keys still type. */
    fun findKeyAt(x: Float, y: Float): KeySpec? {
        if (isInSplitDeadZone(x)) return null
        // Space owns the whole chin below it, on both halves of a split layout.
        val slopUp = 7f * density
        val slopSide = 4f * density
        for (k in keys) {
            if (k.action == KeyAction.SPACE &&
                x >= k.rect.left - slopSide &&
                x <= k.rect.right + slopSide &&
                y >= k.rect.top - slopUp &&
                y <= viewHeight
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
            val dx = x - x.coerceIn(k.rect.left, k.rect.right)
            val dy = y - y.coerceIn(k.rect.top, k.rect.bottom)
            val d2 = dx * dx + dy * dy
            if (d2 < bestDist) {
                bestDist = d2
                best = k
            }
        }
        return best
    }

    companion object {
        const val EMOJI_TAB_DP = 34f
        const val EMOJI_BOTTOM_DP = 44f
        private val SPLIT_LEFT_COUNTS = intArrayOf(5, 5, 5, 3)
    }
}

/** Row contents per mode. Keys here carry weights only; [KeyboardLayout] assigns rects. */
private object KeyRows {
    val EMOJI_BOTTOM = listOf(
        KeySpec("ABC", "", KeyAction.MODE_QWERTY, 1.8f),
        KeySpec("123", "", KeyAction.MODE_SYMBOLS_1, 1.5f),
        KeySpec(" ", "", KeyAction.SPACE, 4.7f),
        KeySpec("⌫", "", KeyAction.BACKSPACE, 2.0f),
    )

    fun forMode(
        mode: KeyboardMode,
        field: FieldKind,
        enterLabel: String,
        minimal3Row: Boolean,
        split: Boolean,
    ): List<List<KeySpec>> = when (mode) {
        KeyboardMode.QWERTY -> if (minimal3Row) qwerty3Row(enterLabel) else qwerty(field, enterLabel, split)
        KeyboardMode.SYMBOLS_1 -> symbols1(enterLabel)
        KeyboardMode.SYMBOLS_2 -> symbols2(enterLabel)
        KeyboardMode.NUMPAD -> numPad(field == FieldKind.PHONE, enterLabel)
        KeyboardMode.EMOJI -> emptyList()
    }

    private fun sym(label: String, hint: String = "", weight: Float = 1f) =
        KeySpec(label, hint, KeyAction.SYMBOL, weight)

    private fun letters(chars: String, weight: Float = 1f) =
        chars.map { KeySpec(it.toString(), "", KeyAction.LETTER, weight) }

    private fun space(weight: Float) = KeySpec(" ", "", KeyAction.SPACE, weight)
    private fun emoji(weight: Float) = KeySpec("", "", KeyAction.MODE_EMOJI, weight)
    private fun enter(label: String, weight: Float) = KeySpec(label, "", KeyAction.ENTER, weight)
    private fun backspace(weight: Float) = KeySpec("⌫", "", KeyAction.BACKSPACE, weight)
    private fun toQwerty(weight: Float) = KeySpec("ABC", "", KeyAction.MODE_QWERTY, weight)
    private fun toSymbols1(weight: Float) = KeySpec("123", "", KeyAction.MODE_SYMBOLS_1, weight)

    private val topRow = "qwertyuiop".mapIndexed { i, c ->
        KeySpec(c.toString(), ((i + 1) % 10).toString(), KeyAction.LETTER, 1f)
    }
    private val homeRow = letters("asdfghjkl")

    private fun qwerty3Row(enterLabel: String) = listOf(
        topRow,
        homeRow,
        listOf(toSymbols1(1.15f), emoji(1.00f)) + letters("zxcvbnm", 0.94f) + enter(enterLabel, 1.27f),
    )

    private fun qwerty(field: FieldKind, enterLabel: String, split: Boolean): List<List<KeySpec>> {
        val bottomLetters = listOf(KeySpec("⇧", "", KeyAction.SHIFT, 1.45f)) + letters("zxcvbnm") + backspace(1.55f)
        val bottom = if (split) splitBottomRow(field, enterLabel) else bottomRow(field, enterLabel)
        return listOf(topRow, homeRow, bottomLetters, bottom)
    }

    private fun bottomRow(field: FieldKind, enterLabel: String): List<KeySpec> = when (field) {
        FieldKind.URI, FieldKind.EMAIL -> listOf(
            toSymbols1(1.40f),
            emoji(1.10f),
            space(4.10f),
            sym(if (field == FieldKind.URI) "/" else "@", weight = 0.90f),
            KeySpec(".", ".com", KeyAction.DOT, 1.00f),
            enter(enterLabel, 1.50f),
        )
        else -> listOf(
            toSymbols1(1.40f),
            emoji(1.15f),
            space(4.95f),
            KeySpec(".", ",", KeyAction.DOT, 1.00f),
            enter(enterLabel, 1.50f),
        )
    }

    /** Three keys for the left half, the rest for the right; each half has its own space bar. */
    private fun splitBottomRow(field: FieldKind, enterLabel: String): List<KeySpec> {
        val left = listOf(toSymbols1(1.30f), emoji(1.05f), space(2.65f))
        val right = when (field) {
            FieldKind.URI, FieldKind.EMAIL -> listOf(
                space(1.95f),
                sym(if (field == FieldKind.URI) "/" else "@", weight = 0.75f),
                KeySpec(".", ".com", KeyAction.DOT, 0.90f),
            )
            else -> listOf(space(2.65f), KeySpec(".", ",", KeyAction.DOT, 0.95f))
        }
        return left + right + enter(enterLabel, 1.40f)
    }

    /** 4x4 keypad for number (PIN, amount) and phone fields. */
    private fun numPad(isPhone: Boolean, enterLabel: String) = listOf(
        listOf(sym("1"), sym("2"), sym("3"), sym("-", if (isPhone) "" else "/", 0.85f)),
        listOf(sym("4"), sym("5"), sym("6"), if (isPhone) sym("(", ")", 0.85f) else sym(",", "", 0.85f)),
        listOf(sym("7"), sym("8"), sym("9"), backspace(0.85f)),
        if (isPhone) {
            listOf(sym("*", ","), sym("0", "+"), sym("#", ";"), enter(enterLabel, 0.85f))
        } else {
            listOf(toQwerty(1f), sym("0", "+"), sym(".", ":"), enter(enterLabel, 0.85f))
        },
    )

    private fun symbols1(enterLabel: String) = listOf(
        "1234567890".map { sym(it.toString()) },
        listOf(
            sym("@"), sym("#"), sym("$", "€"), sym("_", "~"), sym("&", "%"),
            sym("-", "—"), sym("+", "="), sym("(", "["), sym(")", "]"), sym("/", "\\"),
        ),
        listOf(
            KeySpec("=\\<", "", KeyAction.MODE_SYMBOLS_2, 1.45f),
            sym("*", "×"), sym("\""), sym("'", "`"), sym(":", "°"), sym(";"), sym("!", "¡"), sym("?", "¿"),
            backspace(1.55f),
        ),
        listOf(
            toQwerty(1.45f), emoji(1.10f), sym(",", ";", 0.95f), space(4.00f), sym(".", "?"), enter(enterLabel, 1.50f),
        ),
    )

    private fun symbols2(enterLabel: String) = listOf(
        listOf("~", "`", "|", "•", "√", "π", "÷", "×", "§", "Δ").map { sym(it) },
        listOf("£", "¢", "€", "¥", "^", "°", "=", "{", "}", "\\").map { sym(it) },
        listOf(toSymbols1(1.45f)) + listOf("%", "<", ">", "±", "≠", "[", "]").map { sym(it) } + backspace(1.55f),
        listOf(
            toQwerty(1.45f), emoji(1.10f), sym(",", weight = 0.95f), space(4.00f), sym("."), enter(enterLabel, 1.50f),
        ),
    )
}
