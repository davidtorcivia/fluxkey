package dev.fluxkey.ime

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.Switch
import kotlin.math.abs

internal enum class Route { MAIN, THEME, SIZE, KEYS, TYPING, GESTURES, SHORTCUTS, SHORTCUT, WORDS, MODEL, VOICE, BACKUP }

/** One screen of the settings. */
internal abstract class Page(val host: SettingsActivity, val title: String) {
    val kit = Kit(host, host.palette)
    protected val prefs get() = host.prefs
    protected val column = Column(host, kit.dp(SettingsShell.MAX_CONTENT_DP))
    val view = PageScroll(kit, column).apply {
        accessibilityPaneTitle = title
        onPicture = { x, y -> host.stage.press(x + left, y + top) }
    }

    /** What the camera shows on this screen. */
    abstract val crop: (KeyStage) -> Frame
    open val pane = Pane.OVER

    /** Where the page starts, as a share of the height. */
    open val horizon = 0.36f

    /** Stays put above the page, next to the way back. */
    open val slot: View? get() = away
    private var away: View? = null

    /** Lies at the lower edge of the picture, over the page if that goes so far. */
    open val dock: View? = null

    /** The screen came to the front, by navigation or from another app. */
    open fun onShown() = refresh()

    /** Something outside this screen may have changed. Must be cheap. */
    open fun refresh() = kit.sync()

    open fun onHidden() {}

    /** The app is being left, perhaps for good. */
    open fun onPaused() {}

    /** A real key, or a thumb on a surface that is not the screen. True if that was all it was for. */
    open fun onKey(event: KeyEvent) = false
    open fun onPad(event: MotionEvent) = false

    /** The window got the focus or lost it. */
    open fun onFocus(isHere: Boolean) {}

    /** True if there was something to leave before the screen itself. */
    open fun onBack() = false

    /** What fades when this screen comes or goes, and how long it takes to be gone. */
    open val fading: List<View> get() = listOfNotNull(view, slot)
    open val leavesFor = SettingsShell.FADE_OUT_MS

    /** Right before the camera sets off for this screen, or away from it. */
    open fun onEnter(moves: Boolean) {}
    open fun onLeave() {}

    /** Goes on to another screen, if this one is still there: two fingers can be lifted together. */
    protected fun open(route: Route, arg: String? = null) {
        if (host.isShowing(this)) host.open(route, arg)
    }

    open fun save(out: Bundle) {}
    open fun restore(state: Bundle) {}

    protected fun add(view: View) = column.addView(view)
    protected fun add(view: View, params: LinearLayout.LayoutParams) = column.addView(view, params)

    /** Names that open web pages, below the fine print. */
    protected fun links(vararg links: Pair<String, String>) = LinearLayout(host).apply {
        setPadding(kit.dp(Kit.INSET - 12), 0, kit.dp(Kit.INSET - 12), 0)
        for ((name, page) in links) addView(kit.textButton(name) { host.openLink(page) }.apply { textSize = 15f })
    }

    /** Adds something that goes on to the edges of the page. */
    protected fun addWide(view: View) {
        column.wide.add(view)
        add(view)
    }

    /** Leaves the crop above the page in view. */
    protected fun addPicture() {
        val room = object : View(host) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
                setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), host.headroom())
        }
        view.pictureHeight = { room.height }
        picture = room
        add(room)
    }

    private var picture: View? = null

    /** The picture has another height. Nothing else on the page would make its room be measured again. */
    fun resizePicture() {
        picture?.requestLayout()
    }

    /** The name of this screen under its picture, and at most one action. Once it is scrolled away it stands next to the way back. */
    protected fun addTitle(action: View? = null) {
        val line = kit.title(title, action)
        add(line)
        val name = kit.titleBesideBack(title).apply {
            alpha = 0f
            visibility = View.INVISIBLE
            // The one on the page has said it.
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        away = FrameLayout(host).apply { addView(name) }
        var isAway = false
        view.setOnScrollChangeListener { _, _, y, _, _ ->
            if (isAway == y > line.bottom - kit.dp(8)) return@setOnScrollChangeListener
            isAway = !isAway
            if (isAway) name.visibility = View.VISIBLE
            name.animate().alpha(if (isAway) 1f else 0f).setDuration(SettingsShell.FADE_OUT_MS).withEndAction { if (!isAway) name.visibility = View.INVISIBLE }
        }
    }

    companion object {
        fun create(host: SettingsActivity, route: Route, arg: String?): Page = when (route) {
            Route.MAIN -> MainPage(host)
            Route.THEME -> ThemePage(host)
            Route.SIZE -> SizePage(host)
            Route.KEYS -> KeysPage(host)
            Route.TYPING -> TypingPage(host)
            Route.GESTURES -> GesturesPage(host)
            Route.SHORTCUTS -> ShortcutsPage(host)
            Route.SHORTCUT -> ShortcutPage(host, arg)
            Route.WORDS -> WordsPage(host)
            Route.MODEL -> ModelPage(host)
            Route.VOICE -> VoicePage(host)
            Route.BACKUP -> BackupPage(host)
        }
    }
}

private class MainPage(host: SettingsActivity) : Page(host, "FluxKey") {
    override val crop = Crops::main

    private var setup = host.setupState()
    /** Until the keyboard is in use there is one thing to do here, and the settings can wait below it. */
    override val horizon get() = if (setup == SetupState.READY) 0.40f else 0.56f

    private val turnOn = kit.primary("Turn on FluxKey") { host.openKeyboardList() }
    private val switchTo = kit.primary("Switch to FluxKey") { host.pickKeyboard() }
    private val firstSteps = slot(20, turnOn, switchTo)
    private val tryOut: EditText = kit.field("Type here to try it", lines = 3)
    private val tryOutSlot = slot(14, tryOut)
    private val keys = kit.largeRow("Keys") { open(Route.KEYS) }
    private val model = kit.largeRow("Language model") { open(Route.MODEL) }
    private val voice = kit.largeRow("Voice typing") { open(Route.VOICE) }
    private val ownSettings = kit.largeRow("Use my settings again", "Off after a crash") { tryAgain() }.apply { stacked = true }
    private val crashReport = kit.largeRow("Save crash report") { host.pickReport() }.apply { visibility = View.GONE }
    private val backup = kit.largeRow("Backup") { open(Route.BACKUP) }

    init {
        addPicture()
        add(firstSteps)
        add(kit.gap(12))
        for (row in listOf(
            ownSettings,
            kit.largeRow("Theme") { open(Route.THEME) },
            kit.largeRow("Size and layout") { open(Route.SIZE) },
            keys,
            kit.largeRow("Typing") { open(Route.TYPING) },
            kit.largeRow("Gestures") { open(Route.GESTURES) },
            kit.largeRow("Shortcuts") { open(Route.SHORTCUTS) },
            kit.largeRow("Your words") { open(Route.WORDS) },
            model,
            voice,
            backup,
            crashReport,
        )) add(row)
        add(tryOutSlot)

        kit.synced {
            // Only what is going on right now: the settings themselves show the rest.
            val off = CrashGuard.level(host)
            model.value(ModelDownloader.progress().ifEmpty { if (off != CrashGuard.NORMAL && host.modelFile() != null) "Off" else "" })
            voice.value(VoiceDownloader.progress().ifEmpty { if (CrashGuard.speechAllowed(host) && off != CrashGuard.BASIC) "" else "Off" })
            keys.visibility = visible(hasRealKeys(prefs))
            ownSettings.visibility = visible(off == CrashGuard.BASIC)
            backup.value(if (AutoBackup.status(host).problem != null) "Not saved" else "")
            setup = host.setupState()
            turnOn.visibility = visible(setup == SetupState.OFF)
            switchTo.visibility = visible(setup == SetupState.NOT_CURRENT)
            firstSteps.visibility = visible(setup != SetupState.READY)
            tryOutSlot.visibility = visible(setup == SetupState.READY)
            host.reframe(this)
        }
    }

    private fun slot(top: Int, vararg views: View) = FrameLayout(host).apply {
        setPadding(kit.dp(Kit.INSET), kit.dp(top), kit.dp(Kit.INSET), 0)
        for (v in views) addView(v, FrameLayout.LayoutParams(Kit.MATCH, Kit.WRAP))
    }

    /** Also after coming back from saving it. */
    override fun onShown() {
        super.onShown()
        host.lookForCrash { crashReport.visibility = visible(it) }
    }

    private fun tryAgain() {
        CrashGuard.tryAgain(host)
        refresh()
    }

    override fun save(out: Bundle) = out.putString("try", tryOut.text.toString())
    override fun restore(state: Bundle) = tryOut.setText(state.getString("try"))
}

internal fun visible(on: Boolean) = if (on) View.VISIBLE else View.GONE

/** [FluxPrefs.oneHandedMode] values, left to right as the keyboard moves. */
private val HANDS = listOf(1 to "Left hand", 0 to "Full width", 2 to "Right hand")

private class ThemePage(host: SettingsActivity) : Page(host, "Theme") {
    private val bands = ThemeBands(host, kit) { id ->
        prefs.themeId = id
        host.applyTheme(animate = true)
    }.apply { page = view }
    override val slot = kit.titleBesideBack(title)
    private val around = arrayListOf<View>(slot)

    /** The bands are never faded, which would mix their colours: they open like a blind. */
    override val fading: List<View> get() = if (host.stage.beside) super.fading else around
    override val leavesFor get() = if (host.stage.beside) super.leavesFor else 230L

    override fun onEnter(moves: Boolean) {
        view.alpha = 1f
        bands.reveal(leave = false, returning = !moves || view.parent != null)
    }

    override fun onLeave() = bands.reveal(leave = true, returning = false)

    // Next to the bands, the same letter again would be one too many.
    override val crop: (KeyStage) -> Frame = { if (it.beside) it.whole() else Crops.themes(it, bands.room(it.paneWidth)) }

    init {
        addWide(bands)
        val colorName = kit.row("Tap color")
        around += colorName
        add(colorName.apply { setPadding(paddingLeft, kit.dp(16), paddingRight, 0) })
        kit.synced { colorName.value(tapColorLabel(prefs.colorPopId)) }
        add(LinearLayout(host).apply {
            setPadding(kit.dp(Kit.INSET - Swatch.MARGIN), 0, kit.dp(Kit.INSET - Swatch.MARGIN), 0)
            for (id in ColorPopPalettes.ALL.indices) {
                val swatch = Swatch(kit, ColorPopPalettes.byId(id).mode) { tapColors(id) }
                swatch.contentDescription = tapColorLabel(id)
                addView(pick(swatch, { prefs.colorPopId == id }) {
                    prefs.colorPopId = id
                    host.preview.refresh()
                }, LinearLayout.LayoutParams(0, Kit.WRAP, 1f))
            }
        }.also(around::add))
        add(kit.switch("Tap animation", read = { prefs.keyAnimEnabled }) {
            prefs.keyAnimEnabled = it
            host.preview.refresh()
        }.also(around::add))
    }

    /** Makes [view] one of a set of choices. */
    private fun pick(view: View, selected: () -> Boolean, choose: () -> Unit): View {
        view.isFocusable = true
        view.accessibilityDelegate = Role(RadioButton::class.java, selected)
        kit.painted { view.background = kit.ripple(it, null, Kit.CORNER + 5) }
        kit.synced { view.isSelected = selected() }
        view.setOnClickListener {
            if (selected()) return@setOnClickListener
            choose()
            kit.sync()
        }
        return view
    }

    private fun tapColorLabel(id: Int) = when (ColorPopPalettes.byId(id).mode) {
        ColorPopMode.RAINBOW_PER_TAP -> "New color each tap"
        ColorPopMode.CHAMELEON_APP -> "Matches the app"
        ColorPopMode.PRISM_GRADIENT -> "Left to right"
        ColorPopMode.SOLID -> ColorPopPalettes.byId(id).name
    }

    /** The colours a tap can take: a few of them stand for all. */
    private fun tapColors(id: Int): List<Int> {
        val light = kit.palette.isLight
        val palette = ColorPopPalettes.byId(id)
        return when (palette.mode) {
            ColorPopMode.SOLID -> listOf(palette.previewColor)
            ColorPopMode.RAINBOW_PER_TAP -> listOf(10, 2, 6).map { ColorPopPalettes.rainbowForTapIndex(it, light) }
            ColorPopMode.PRISM_GRADIENT -> palette.stops.toList().let { listOf(it.first(), it[2], it.last()) }
            ColorPopMode.CHAMELEON_APP -> listOf(kit.palette.accent)
        }.map { ColorPopPalettes.adaptForTheme(it, light) }
    }
}

/** A key lit up by a tap, in this theme's shade of its colours. A ring marks the selected one. */
private class Swatch(private val kit: Kit, private val mode: ColorPopMode, private val colors: () -> List<Int>) : View(kit.context) {
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = kit.dp(2.5f)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clip = Path()
    private val rect = RectF()
    private var shown = emptyList<Int>()

    init {
        kit.painted {
            ring.color = it.text
            shown = if (mode == ColorPopMode.CHAMELEON_APP) listOf(it.accent) else colors().map(it::toned)
            invalidate()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), kit.dp(68))

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val pad = kit.dp(MARGIN.toFloat())
        rect.set(pad, pad, w - pad, h - pad)
        clip.rewind()
        clip.addRoundRect(rect, kit.dp(8f), kit.dp(8f), Path.Direction.CW)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.save()
        canvas.clipPath(clip)
        val n = shown.size
        for (i in 0 until n) {
            fill.color = shown[i]
            if (mode == ColorPopMode.PRISM_GRADIENT) {
                canvas.drawRect(rect.left + rect.width() * i / n, rect.top, rect.left + rect.width() * (i + 1) / n, rect.bottom, fill)
            } else {
                canvas.drawRect(rect.left, rect.top + rect.height() * i / n, rect.right, rect.top + rect.height() * (i + 1) / n, fill)
            }
        }
        canvas.restore()
        if (isSelected) {
            val out = kit.dp(4.5f)
            canvas.drawRoundRect(rect.left - out, rect.top - out, rect.right + out, rect.bottom + out, kit.dp(12f), kit.dp(12f), ring)
        }
    }

    companion object {
        /** Room around the sample for its ring, in dp. */
        const val MARGIN = 7
    }
}

/** The lower end of a phone, with the keyboard as it would lie in it for one hand or for two. */
private class TinyPhone(private val hand: Int, private val real: KeyboardPreview, private val rows: () -> Boolean, private val palette: Palette) : FlatDrawable() {
    private val layout = KeyboardLayout()
    private val density = real.keyboard.density

    override fun draw(canvas: Canvas) {
        val width = real.measuredWidth.toFloat()
        if (width == 0f) return
        layout.rebuild(
            KeyboardLayout.Params(
                width = width, height = real.measuredHeight.toFloat(), density = density,
                mode = KeyboardMode.QWERTY, fieldKind = FieldKind.TEXT, enterLabel = "",
                minimal3Row = rows(), oneHandedMode = hand, topBarPx = real.keyboard.topBarPx, chinPx = real.keyboard.bottomChinPx(),
            ),
        ) { _, _ -> }
        val chosen = has(android.R.attr.state_checked)
        paint.color = if (chosen) palette.text else palette.outline
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = (if (chosen) 2.5f else 1f) * density
        val half = paint.strokeWidth / 2
        val b = bounds
        val round = 14 * density
        canvas.drawRoundRect(b.left + half, b.top + half, b.right - half, b.bottom - half, round, round, paint)
        paint.style = Paint.Style.FILL
        val inset = INSET * density
        val top = layout.keys.minOf { it.rect.top }
        val scale = minOf((b.width() - 2 * inset) / width, (b.height() - 2 * inset) / (layout.keys.maxOf { it.rect.bottom } - top))
        // Where the frame is too low for the space below the keys, the keys come first.
        val lift = maxOf(b.bottom - inset - real.measuredHeight * scale, b.top + inset - top * scale)
        canvas.save()
        canvas.translate(b.exactCenterX() - width / 2 * scale, lift)
        canvas.scale(scale, scale)
        val corner = KeyboardRenderer.CORNER_DP * density
        for (k in layout.keys) canvas.drawRoundRect(k.rect, corner, corner, paint)
        canvas.restore()
    }

    private companion object {
        const val INSET = 6
    }
}

/** Gives its only child the height there is, but no more than makes a well shaped phone. */
private class UpTo(context: Context, private val least: Int, private val most: Int) : FrameLayout(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val given = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) 0 else MeasureSpec.getSize(heightMeasureSpec)
        val space = paddingTop + paddingBottom
        val child = (given - space).coerceIn(least, most)
        getChildAt(0).measure(
            MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(child, MeasureSpec.EXACTLY),
        )
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), maxOf(given, child + space))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) = getChildAt(0).run {
        val bottom = b - t - this@UpTo.paddingBottom
        layout(this@UpTo.paddingLeft, bottom - measuredHeight, this@UpTo.paddingLeft + measuredWidth, bottom)
    }
}

private class SizePage(host: SettingsActivity) : Page(host, "Size and layout") {
    override val crop = KeyStage::whole
    override val pane = Pane.ABOVE
    override val slot = kit.titleBesideBack(title)

    init {
        val hands = kit.choice(HANDS, { prefs.oneHandedMode }, { TinyPhone(it, host.preview, { prefs.minimal3Row }, kit.palette) }) {
            prefs.oneHandedMode = it
            host.preview.refresh()
        }
        fun <T> live(write: (T) -> Unit): (T) -> Unit = {
            write(it)
            host.preview.refresh()
            // The small keyboards change with the real one, once that has its new size.
            hands.post { for (i in 0 until hands.childCount) hands.getChildAt(i).invalidate() }
        }
        // What there is to set lies right above the keyboard it changes.
        view.isFillViewport = true
        add(UpTo(host, least = kit.dp(66), most = kit.dp(190)).apply {
            setPadding(kit.dp(Kit.INSET), kit.dp(10), kit.dp(Kit.INSET), kit.dp(6))
            addView(hands)
        }, LinearLayout.LayoutParams(Kit.MATCH, 0, 1f))
        add(kit.switch("Three rows", "Swipe right for space and left to delete.", { prefs.minimal3Row }, live { prefs.minimal3Row = it }))
        add(kit.slider("Height", 160..280, 220, { prefs.keyboardHeightDp }, write = live { prefs.keyboardHeightDp = it }))
        add(kit.slider("Space below the keys", 0..56, 16, { prefs.bottomLiftDp }, write = live { prefs.bottomLiftDp = it }))
        add(kit.gap(10))
    }
}

private class TypingPage(host: SettingsActivity) : Page(host, "Typing") {
    override val crop = Crops::typing
    private val calibrate = kit.row("Calibrate touch") { host.startActivity(Intent(host, CalibrationActivity::class.java)) }

    init {
        addPicture()
        addTitle()
        val aboveKeys = ArrayList<Switch>()
        add(kit.switch("Show corrections above the keys", read = { prefs.showGhostHud }) {
            prefs.showGhostHud = it
            kit.sync()
            host.preview.refresh()
        })
        val nextWord = kit.switch("Suggest the next word", read = { prefs.nextWordGhost }) { prefs.nextWordGhost = it }
        aboveKeys += nextWord
        aboveKeys += kit.switch("Offer to paste what you copied", read = { prefs.clipboardGhost }) { prefs.clipboardGhost = it }
        aboveKeys.forEach(::add)
        // The keyboard shows both in the same strip as the corrections, so without it they do nothing.
        kit.synced {
            aboveKeys.forEach { it.isEnabled = prefs.showGhostHud }
            // Only the language model knows next words.
            nextWord.visibility = visible(host.modelFile() != null && !prefs.modelBroken)
        }
        add(kit.switch("Period after two spaces", read = { prefs.doubleSpacePeriod }) { prefs.doubleSpacePeriod = it })
        add(kit.switch("Swipe up for numbers", read = { prefs.quickFlickNumbers }) { prefs.quickFlickNumbers = it })
        add(kit.switch("Vibration", read = { prefs.hapticsEnabled }) { prefs.hapticsEnabled = it })
        add(kit.switch("Correct everywhere", "Also where apps turn it off, such as username and code fields.", { prefs.correctEverywhere }) {
            prefs.correctEverywhere = it
        })
        add(calibrate)
    }

    override fun onShown() {
        super.onShown()
        host.loadWords { calibrate.value(if (it.calibratedKeys == 0) "Not done" else "${it.calibratedKeys} of 26 keys") }
    }
}

private class GesturesPage(host: SettingsActivity) : Page(host, "Gestures") {
    private val hasKeys = hasBuiltInKeys()
    private val gestures = Gesture.all(prefs.quickFlickNumbers, prefs.minimal3Row, hasKeys)

    /** At first the keys of the first gesture, so that playing it takes the camera nowhere. */
    private var framing: (KeyStage) -> Frame = { stage ->
        val first = gestures.first()
        val key = host.preview.key(first.at)
        if (key == null) Crops.typing(stage) else Crops.gesture(stage, first, key, reach(first, key))(stage)
    }
    override val crop get() = framing
    override val pane = Pane.BELOW
    override val horizon = 0.345f
    private val sample = SampleLine(kit, title)
    override val slot = sample

    private val rows = ArrayList<View>()
    private var current = -1

    init {
        sample.fitTo(gestures.flatMap { listOf(it.before, it.after) })
        add(kit.gap(6))
        if (hasKeys) {
            val list = kit.Rows()
            for ((keys, effect) in Gesture.WITH_KEYS) list.addView(kit.row(keys, effect, Kit.DENSE_ROW))
            add(list)
        }
        add(kit.slider("Swipe distance", 18..52, 30, { prefs.swipeThresholdDp }, say = { if (it < 26) "Short" else if (it <= 36) "Medium" else "Long" }) {
            prefs.swipeThresholdDp = it
            showDistance()
        })
        add(kit.gap(4))
        val list = kit.Rows()
        gestures.forEachIndexed { i, gesture ->
            val row = kit.row(gesture.name, gesture.effect, Kit.DENSE_ROW) {
                play(i)
                rows[i].run { requestRectangleOnScreen(Rect(0, 0, width, height)) }
            }
            rows.add(row)
            kit.painted { paintRow(i) }
            list.addView(row)
        }
        add(list)
        kit.painted { host.preview.overlay.paint(it) }
    }

    override fun onShown() {
        super.onShown()
        view.post { if (host.isShowing(this)) when (current) {
            -1 -> rest()
            DISTANCE -> showDistance()
            else -> play(current)
        } }
    }

    /** A thumb on the first key: here is where something is about to happen. */
    private fun rest() {
        val key = host.preview.key(gestures.first().at) ?: return
        host.preview.overlay.rest(key.rect.centerX(), key.rect.centerY(), host.stage.keys, host.stage::ink)
    }

    /**
     * From the middle of [key] to the middle of the next one, so that the arrow covers one letter at most.
     * Where there is no next one, as far as looks right.
     */
    private fun reach(gesture: Gesture, key: KeySpec): Float {
        val plain = kit.dp(if (gesture.dy == 0) 60f else 46f)
        if (key.action != KeyAction.LETTER) return plain
        val x = key.rect.centerX()
        val y = key.rect.centerY()
        val level = gesture.dy == 0
        fun ahead(k: KeySpec) = if (level) (k.rect.centerX() - x) * gesture.dx else (k.rect.centerY() - y) * gesture.dy
        fun inLine(k: KeySpec) = if (level) k.row == key.row else abs(k.rect.centerX() - x) < key.rect.width() / 2
        return host.stage.keys.filter { it.action == KeyAction.LETTER && inLine(it) && ahead(it) > 1f }.minOfOrNull(::ahead) ?: plain
    }

    override fun onHidden() {
        reset()
        host.preview.overlay.clear()
    }

    private fun paintRow(i: Int) {
        val p = kit.palette
        val fill = if (rows[i].isSelected) kit.rounded(p.surface, 0) else null
        rows[i].background = kit.ripple(p, fill, 0)
    }

    private fun reset() {
        val kb = host.preview.keyboard
        kb.punctuationFan.close()
        kb.setMode(KeyboardMode.QWERTY)
        kb.setShift(ShiftMode.LOWER)
        kb.applyPrefs()
    }

    private fun play(i: Int) {
        val previous = current
        current = i
        for (r in setOf(previous, i)) if (r >= 0) {
            rows[r].isSelected = r == i
            paintRow(r)
        }
        reset()
        val gesture = gestures[i]
        val key = host.preview.key(gesture.at) ?: return
        val kb = host.preview.keyboard
        val x = key.rect.centerX()
        val y = key.rect.centerY()
        val reach = reach(gesture, key)
        // The other finger is a row higher and further in, as those of one hand are.
        val other = if (gesture.motion == Motion.TWO_FINGERS) host.preview.key { it.label.equals("y", ignoreCase = true) }?.rect else null
        val track = GestureOverlay.Track(x, y, gesture.dx * reach, gesture.dy * reach, other?.centerX() ?: x, other?.centerY() ?: y)
        framing = Crops.gesture(host.stage, gesture, key, reach)
        host.stage.look(framing, Kit.motionAllowed, KeyStage.HOP_MS)
        sample.sample = gesture.before
        var done = false
        host.preview.overlay.play(gesture.motion, track, kb.keyLayout.keys.toList(), host.stage::ink, held = { heldKey(key)?.rect }) { slid ->
            when (key.action) {
                KeyAction.DOT -> {
                    if (!kb.punctuationFan.isOpen) kb.punctuationFan.open(key.rect)
                    // The mark second from the right.
                    kb.punctuationFan.slideTo(key.rect.right - kit.dp(19f) - slid * kit.dp(38f))
                }
                KeyAction.MODE_SYMBOLS_1 -> kb.setMode(KeyboardMode.SYMBOLS_1)
                KeyAction.SHIFT -> kb.setShift(ShiftMode.CAPS_LOCK)
                KeyAction.ENTER -> if (!done) dock(kb)
                else -> {}
            }
            if (gesture.dx != 0 && key.action == KeyAction.SPACE || gesture.motion == Motion.TWO_FINGERS) {
                val from = gesture.before.indexOf('|')
                val to = gesture.after.indexOf('|')
                val text = gesture.before.removeRange(from, from + 1)
                sample.sample = StringBuilder(text).insert((from + (to - from) * slid + 0.5f).toInt(), '|').toString()
            } else if (slid > 0.55f) {
                sample.sample = gesture.after
            }
            done = true
        }
    }

    /** [key] in the layout as it is now. Holding 123 turns it into ABC. */
    private fun heldKey(key: KeySpec): KeySpec? = host.preview.key {
        it.action == key.action && it.label.equals(key.label, ignoreCase = true) || key.action == KeyAction.MODE_SYMBOLS_1 && it.action == KeyAction.MODE_QWERTY
    }

    /** The one-handed layout without switching the setting. */
    private fun dock(kb: KeyboardCanvasView) {
        kb.keyLayout.rebuild(
            KeyboardLayout.Params(
                width = kb.width.toFloat(),
                height = kb.height.toFloat(),
                density = kb.density,
                mode = KeyboardMode.QWERTY,
                fieldKind = FieldKind.TEXT,
                enterLabel = kb.enterLabel,
                minimal3Row = prefs.minimal3Row,
                oneHandedMode = if (prefs.oneHandedMode == 0) 2 else 0,
                topBarPx = kb.topBarPx,
                chinPx = kb.bottomChinPx(),
            )
        ) { _, _ -> }
        kb.renderer.invalidateCache()
        kb.invalidate()
    }

    private fun showDistance() {
        reset()
        val key = host.preview.key { it.label == "f" } ?: return
        val reach = kit.dp(prefs.swipeThresholdDp.toFloat())
        if (current != DISTANCE) {
            if (current >= 0) {
                rows[current].isSelected = false
                paintRow(current)
            }
            current = DISTANCE
            framing = Crops.gesture(host.stage, gestures.first { it.dx > 0 }, key, kit.dp(52f))
            host.stage.look(framing, Kit.motionAllowed, KeyStage.HOP_MS)
        }
        host.preview.overlay.showDistance(GestureOverlay.Track(key.rect.centerX(), key.rect.centerY(), reach), host.stage.keys, host.stage::ink)
        sample.sample = ""
    }

    private companion object {
        /** In place of a gesture: the length of a swipe is being set. */
        const val DISTANCE = -2
    }
}

private class ShortcutsPage(host: SettingsActivity) : Page(host, "Shortcuts") {
    override val crop = Crops::shortcuts
    override val horizon = 0.44f

    private val list = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
    private var shown: Map<String, String>? = null
    private var rows = kit

    init {
        addPicture()
        addTitle(kit.textButton("Add") { open(Route.SHORTCUT) })
        add(list)
        kit.painted { if (rows !== kit) rows.repaint(it) }
        kit.synced { render(prefs.getSnippets()) }
    }

    private fun render(snippets: Map<String, String>) {
        if (snippets == shown) return
        shown = snippets
        rows = Kit(host, kit.palette)
        list.removeAllViews()
        if (snippets.isEmpty()) list.addView(rows.note("Type a few letters and get the whole phrase."))
        val table = rows.Rows()
        for ((trigger, expansion) in snippets.toSortedMap(String.CASE_INSENSITIVE_ORDER.thenBy { it })) {
            table.addView(rows.row(trigger, expansion.replace('\n', ' ')) { open(Route.SHORTCUT, trigger) })
        }
        list.addView(table)
    }
}

/** Adds a shortcut, or edits the one for [original]. */
private class ShortcutPage(host: SettingsActivity, private val original: String?) :
    Page(host, if (original == null) "New shortcut" else "Edit shortcut") {
    override val crop = Crops::shortcut
    override val horizon = 0.16f

    private val trigger = kit.field("omw").apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        // The keyboard looks up the characters before the cursor back to the last space.
        filters = arrayOf(InputFilter { source, start, end, _, _, _ ->
            source.subSequence(start, end).let { s -> if (s.any(Char::isWhitespace)) s.filterNot(Char::isWhitespace) else null }
        })
    }
    private val expansion = kit.field("On my way", lines = 8)
    private val problem = kit.note(color = Palette::warning).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val save = kit.primary("Save") { store() }

    init {
        addPicture()
        addTitle(original?.let { kit.textButton("Delete") { delete(it) } })
        if (original != null) {
            trigger.setText(original)
            expansion.setText(prefs.getSnippets()[original])
        }
        labelled("You type", trigger)
        labelled("You get", expansion)
        add(problem)
        add(FrameLayout(host).apply {
            setPadding(kit.dp(Kit.INSET), kit.dp(8), kit.dp(Kit.INSET), kit.dp(24))
            addView(save, FrameLayout.LayoutParams(Kit.MATCH, Kit.WRAP))
        })
        val check = object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable) = check()
        }
        trigger.addTextChangedListener(check)
        expansion.addTextChangedListener(check)
        check()
    }

    private fun labelled(label: String, field: EditText) {
        val id = View.generateViewId()
        field.id = id
        add(kit.text(15f, color = Palette::secondary).apply {
            text = label
            labelFor = id
            setPadding(kit.dp(Kit.INSET), kit.dp(12), kit.dp(Kit.INSET), kit.dp(8))
        })
        add(FrameLayout(host).apply {
            setPadding(kit.dp(Kit.INSET), 0, kit.dp(Kit.INSET), kit.dp(8))
            addView(field, FrameLayout.LayoutParams(Kit.MATCH, Kit.WRAP))
        })
    }

    private fun check() {
        val t = trigger.text.toString()
        // The keyboard ignores case in shortcuts made of letters.
        val taken = prefs.getSnippets().keys.firstOrNull { it != original && it.equals(t, ignoreCase = true) }
        problem.text = if (taken != null) "$taken is already a shortcut." else ""
        problem.visibility = visible(taken != null)
        save.isEnabled = t.isNotEmpty() && expansion.text.isNotBlank() && taken == null
    }

    private fun store() {
        if (!host.isShowing(this)) return
        val t = trigger.text.toString()
        if (original != null && original != t) prefs.putSnippet(original, "")
        prefs.putSnippet(t, expansion.text.toString().trim())
        host.back()
    }

    private fun delete(trigger: String) {
        if (!host.isShowing(this)) return
        val old = prefs.getSnippets()[trigger].orEmpty()
        prefs.putSnippet(trigger, "")
        host.back()
        host.showMessage("Deleted $trigger", "Undo") {
            prefs.putSnippet(trigger, old)
            host.refresh()
        }
    }

    override fun onShown() {
        super.onShown()
        if (original == null && trigger.text.isEmpty()) host.openKeyboardFor(trigger)
    }

    override fun save(out: Bundle) {
        out.putString("trigger", trigger.text.toString())
        out.putString("expansion", expansion.text.toString())
    }

    override fun restore(state: Bundle) {
        trigger.setText(state.getString("trigger"))
        expansion.setText(state.getString("expansion"))
    }
}
