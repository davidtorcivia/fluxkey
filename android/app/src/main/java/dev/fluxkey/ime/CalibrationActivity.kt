package dev.fluxkey.ime

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast

/**
 * Learns where the user's thumbs really land: sentences are typed on the user's own keyboard, and each
 * finished word trains the touch model for the letters in it.
 */
class CalibrationActivity : Activity(), KeyboardListener {

    private lateinit var prefs: FluxPrefs
    private lateinit var haptics: HapticsEngine
    private val engine = NativeEngine()
    private lateinit var brain: BrainStore.Session

    private lateinit var kit: Kit
    private lateinit var progressBar: ProgressBar
    private lateinit var wordView: WordPoster
    private lateinit var sentenceView: TextView
    private lateinit var advice: TextView
    private lateinit var doneButton: View
    private lateinit var keyboardView: KeyboardCanvasView

    private val sentences = listOf(
        "the quick brown fox jumps over the lazy dog",
        "pack my box with five dozen liquor jugs",
        "double space for a period feels super fast",
        "just let me know when you get home tonight",
        "we can grab coffee or pizza later this week",
        "fix my crazy keyboard layout with exact speed",
        "swipe left to delete and swipe up to learn",
        "quietly jazzing up every single awkward key",
    )

    private var sentIdx = 0
    private var wordIdx = 0
    private var wordsDone = 0
    private var savedOnExit = false
    private val trainedWords = ArrayList<TrainedWord>()
    private val curTaps = ArrayList<Float>(48) // packed [x, y, orientation]
    private val curTimestamps = ArrayList<Long>(16)
    private val curEcho = StringBuilder()

    /** Words from before a restart, until the keyboard is there to train them on. */
    private var restored = emptyList<TrainedWord>()

    private class TrainedWord(val expected: String, val taps: FloatArray, val timestamps: LongArray)

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = FluxPrefs(this)
        val palette = Palette.of(FluxThemes.resolve(this, prefs.themeId))
        setTheme(if (palette.isLight) android.R.style.Theme_DeviceDefault_Light_NoActionBar else android.R.style.Theme_DeviceDefault_NoActionBar)
        super.onCreate(savedInstanceState)
        haptics = HapticsEngine(this).apply { enabled = prefs.hapticsEnabled }
        // Load existing brain so calibration refines rather than overwrites existing learned words!
        brain = BrainStore.get(this).openSession(engine)
        brain.load()
        engine.setOneHandedMode(prefs.oneHandedMode)
        savedInstanceState?.let(::resume)

        SettingsActivity.edgeToEdge(window)
        kit = Kit(this, palette)
        kit.painted { SettingsActivity.paintWindow(window, it) }

        doneButton = kit.textButton("Done") { finishAndSave() }
        // On a phone held sideways, the word takes the place of the title.
        val low = resources.configuration.screenHeightDp < 480
        wordView = WordPoster(kit, low)
        progressBar = kit.progress(sentences.sumOf { it.split(' ').size })
        sentenceView = kit.text(22f, color = Palette::secondary).apply {
            setLineSpacing(kit.dp(4f), 1f)
            setPadding(kit.dp(Kit.INSET), kit.dp(16), kit.dp(Kit.INSET), kit.dp(8))
        }
        advice = kit.note("Type at your usual speed and leave the mistakes in.")

        val header = kit.header(if (low) "" else "Calibrate touch", ::leave, doneButton)
        // The way back is read first, wherever the word is.
        header.getChildAt(0).run {
            id = View.generateViewId()
            wordView.accessibilityTraversalAfter = id
        }
        val poster = FrameLayout(this).apply {
            kit.painted { setBackgroundColor(it.theme.keyBgColor) }
            addView(header, FrameLayout.LayoutParams(Kit.MATCH, Kit.WRAP))
            addView(wordView, FrameLayout.LayoutParams(Kit.MATCH, Kit.MATCH).apply { topMargin = if (low) 0 else kit.dp(60) })
        }
        val column = BelowTheFold(kit).apply {
            addView(progressBar, LinearLayout.LayoutParams(Kit.MATCH, kit.dp(4)).apply { setMargins(kit.dp(Kit.INSET), kit.dp(20), kit.dp(Kit.INSET), 0) })
            addView(sentenceView)
            addView(advice)
            addView(kit.switch("Show where each key is hit", read = { prefs.debugXray }) {
                prefs.debugXray = it
                showTouchMap()
            })
        }
        val scroll = PageScroll(kit, column).apply { accessibilityPaneTitle = "Calibrate touch" }

        keyboardView = KeyboardCanvasView(this, prefs, this).apply { setShift(ShiftMode.LOWER) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // The word to type gets what the sentence and the keyboard leave, which is most of it.
            addView(poster, LinearLayout.LayoutParams(Kit.MATCH, 0, 1.45f))
            addView(scroll, LinearLayout.LayoutParams(Kit.MATCH, 0, 1f))
            addView(keyboardView, LinearLayout.LayoutParams(Kit.MATCH, Kit.WRAP))
            setOnApplyWindowInsetsListener { v, insets ->
                val top: Int
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    v.setPadding(b.left, 0, b.right, 0)
                    top = b.top
                } else {
                    @Suppress("DEPRECATION")
                    v.setPadding(insets.systemWindowInsetLeft, 0, insets.systemWindowInsetRight, 0)
                    @Suppress("DEPRECATION")
                    top = insets.systemWindowInsetTop
                }
                poster.setPadding(0, top, 0, 0)
                insets
            }
        }

        setContentView(root)
        // Predictive Back from Android 13 on skips deprecated `onBackPressed()`:
        // register `OnBackInvokedCallback` so swiping back always saves completed calibration words!
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
            ) { leave() }
        }
        showTouchMap()
        renderSentence()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putIntArray(STATE_AT, intArrayOf(sentIdx, wordIdx))
        outState.putStringArray(STATE_WORDS, trainedWords.map { it.expected }.toTypedArray())
        trainedWords.forEachIndexed { i, w ->
            outState.putFloatArray("$STATE_TAPS$i", w.taps)
            outState.putLongArray("$STATE_TIMES$i", w.timestamps)
        }
    }

    /** Goes on where the activity was before the system took it away: what was typed so far is kept. */
    private fun resume(state: Bundle) {
        val (sentence, word) = state.getIntArray(STATE_AT) ?: return
        sentIdx = sentence.coerceIn(sentences.indices)
        wordIdx = word.coerceIn(currentWords().indices)
        state.getStringArray(STATE_WORDS)?.forEachIndexed { i, expected ->
            val taps = state.getFloatArray("$STATE_TAPS$i") ?: return@forEachIndexed
            val times = state.getLongArray("$STATE_TIMES$i") ?: return@forEachIndexed
            trainedWords.add(TrainedWord(expected, taps, times))
        }
        restored = trainedWords.toList()
        wordsDone = trainedWords.size
    }

    private fun leave() {
        if (wordsDone > 0 && !savedOnExit) finishAndSave() else finish()
    }

    private fun showTouchMap() {
        keyboardView.updateXrayGaussians(if (prefs.debugXray) engine.debugGaussians() else emptyList())
        keyboardView.invalidate()
    }

    override fun onPause() {
        if (isFinishing && wordsDone > 0 && !savedOnExit) {
            persistCalibrationSilently()
        }
        super.onPause()
    }

    override fun onDestroy() {
        engine.close()
        super.onDestroy()
    }

    @SuppressLint("GestureBackNavigation")
    @Deprecated("Uses framework back handling for zero-dependency APK")
    override fun onBackPressed() {
        if (wordsDone > 0 && !savedOnExit) {
            finishAndSave()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    private fun currentWords(): List<String> = sentences[sentIdx].split(' ')

    private fun renderSentence() {
        val words = currentWords()
        val sb = SpannableStringBuilder()
        for (i in words.indices) {
            val start = sb.length
            sb.append(words[i])
            if (i == wordIdx) {
                sb.setSpan(ForegroundColorSpan(kit.palette.text), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (i < words.lastIndex) sb.append(' ')
        }
        sentenceView.text = sb
        wordView.show(words[wordIdx], curEcho.length)
        // Once it has been followed, it is in the way.
        advice.visibility = if (wordsDone == 0) View.VISIBLE else View.GONE
        progressBar.progress = wordsDone
        doneButton.visibility = if (wordsDone > 0) View.VISIBLE else View.INVISIBLE
    }

    private fun commitCalibrationWord() {
        val expected = currentWords()[wordIdx]
        if (curTaps.isEmpty()) return
        val arr = FloatArray(curTaps.size) { curTaps[it] }
        val tsArr = LongArray(curTimestamps.size) { curTimestamps[it] }
        engine.calibrateWord(expected, arr, tsArr)
        trainedWords.add(TrainedWord(expected, arr, tsArr))
        wordsDone++
        curTaps.clear()
        curTimestamps.clear()
        curEcho.clear()

        wordIdx++
        if (wordIdx >= currentWords().size) {
            wordIdx = 0
            sentIdx++
            if (sentIdx >= sentences.size) {
                finishAndSave()
                return
            }
        }
        showTouchMap()
        renderSentence()
    }

    private fun persistCalibrationSilently(): Boolean {
        if (savedOnExit || wordsDone <= 0) return false
        savedOnExit = true
        return brain.update { reloaded ->
            // The keyboard saved while we were calibrating: train on top of its newer data.
            if (reloaded) trainedWords.forEach { engine.calibrateWord(it.expected, it.taps, it.timestamps) }
        }
    }

    private fun finishAndSave() {
        if (savedOnExit) return
        if (wordsDone == 0) {
            savedOnExit = true
        } else if (!persistCalibrationSilently()) {
            Toast.makeText(this, "The calibration could not be saved.", Toast.LENGTH_LONG).show()
        }
        finish()
    }

    override fun onKeyTouchDown() {
        haptics.tap()
    }

    override fun onLetterTap(
        normX: Float,
        normY: Float,
        timestampMs: Long,
        touchMajor: Float,
        touchMinor: Float,
        orientation: Float,
        fallbackChar: Char,
    ) {
        curTaps.add(normX)
        curTaps.add(normY)
        curTaps.add(orientation)
        curTimestamps.add(timestampMs)
        curEcho.append(fallbackChar)
        wordView.show(currentWords()[wordIdx], curEcho.length)
    }

    override fun onSpaceTap(timestampMs: Long) {
        haptics.autocorrect()
        commitCalibrationWord()
    }

    override fun onSwipeRightSpace(timestampMs: Long) {
        haptics.autocorrect()
        commitCalibrationWord()
    }

    override fun onBackspaceTap(fromRepeat: Boolean) {
        if (fromRepeat) haptics.tap()
        if (curTaps.size >= 3) {
            curTaps.removeAt(curTaps.lastIndex)
            curTaps.removeAt(curTaps.lastIndex)
            curTaps.removeAt(curTaps.lastIndex)
        }
        if (curTimestamps.isNotEmpty()) curTimestamps.removeAt(curTimestamps.lastIndex)
        if (curEcho.isNotEmpty()) curEcho.deleteCharAt(curEcho.length - 1)
        renderSentence()
    }

    override fun onSwipeLeftDeleteWord() {
        haptics.deleteWord()
        curTaps.clear()
        curTimestamps.clear()
        curEcho.clear()
        renderSentence()
    }

    override fun onOneHandedModeChanged(mode: Int) {
        engine.setOneHandedMode(mode)
    }

    override fun onEnterTap() { commitCalibrationWord() }
    override fun onSymbolTap(text: String) {}
    override fun onShiftTap() {}
    override fun onShiftDoubleTap() {}
    override fun onSwipeDownCycle() {}
    override fun onSwipeUpUndoOrLearn(topRowDigit: String?) {}
    override fun onCursorScrub(deltaChars: Int) {}
    override fun onEmojiSelected(emoji: String) {}
    override fun onHudEmojiTap(emoji: String) {}
    override fun onHudPillTap() {}
    override fun onModeChanged(newMode: KeyboardMode) {}
    override fun onFanTick() { haptics.cursorTick() }
    override fun onSearchDelete() { haptics.deleteWord() }
    override fun onSearchUndo() { haptics.learnOrUndo() }
    override fun onLetterLayoutChanged(chars: String, rects: FloatArray) {
        engine.setLayout(chars, rects)
        // What was typed before a restart means something only on the keys it was typed on.
        for (w in restored) engine.calibrateWord(w.expected, w.taps, w.timestamps)
        restored = emptyList()
    }

    private companion object {
        const val STATE_AT = "at"
        const val STATE_WORDS = "words"
        const val STATE_TAPS = "taps"
        const val STATE_TIMES = "times"
    }
}

/** A column whose last line is either in view as a whole or has to be scrolled to, never cut through. */
private class BelowTheFold(kit: Kit) : LinearLayout(kit.context) {
    init {
        orientation = VERTICAL
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val last = getChildAt(childCount - 1)
        val params = last.layoutParams as MarginLayoutParams
        params.topMargin = 0
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val room = MeasureSpec.getSize(heightMeasureSpec)
        val above = measuredHeight - last.measuredHeight
        if (measuredHeight <= room || above >= room) return
        params.topMargin = room - above
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/** The word to type, as large as the room allows. Its letters light up one by one as keys are hit. */
internal class WordPoster(kit: Kit, low: Boolean) : View(kit.context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Lettering.keys(context)
        letterSpacing = -0.03f
    }
    private val end = kit.dp(if (low) 96f else Kit.INSET.toFloat())
    private val air = kit.dp(8f)
    private val largest = kit.dp(168f)
    private val baseline = kit.dp(if (low) 20f else 44f)
    private val start = if (low) kit.dp(SettingsShell.BACK_END.toFloat()) else kit.dp(Kit.INSET.toFloat())
    private var word = ""
    private var typed = 0
    private var bright = 0
    private var dim = 0

    init {
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        kit.painted {
            bright = it.text
            dim = it.secondary.withAlpha(0.45f)
            invalidate()
        }
    }

    fun show(word: String, typed: Int) {
        if (word != this.word) contentDescription = "Type $word"
        this.word = word
        this.typed = typed
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        // As large as it fits between the title and the page, on a line that never moves.
        val y = height - baseline
        paint.textSize = 100f
        paint.textSize = minOf(largest, 100f * (width - start - end) / paint.measureText(word).coerceAtLeast(1f), (y - air) / ASCENDER)
        val cut = start + paint.measureText(word, 0, typed.coerceAtMost(word.length))
        paint.color = bright
        canvas.drawText(word, 0, typed.coerceAtMost(word.length), start, y, paint)
        paint.color = dim
        canvas.drawText(word, typed.coerceAtMost(word.length), word.length, cut, y, paint)
    }

    private companion object {
        /** Height of the tallest letters, as a share of the text size. */
        const val ASCENDER = 0.75f
    }
}
