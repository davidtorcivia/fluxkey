package dev.fluxkey.ime

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast

/**
 * 1-Minute Blind Typing Calibration Mini-Game:
 * Uses the exact real KeyboardCanvasView geometry to capture your real thumb offsets across
 * all 26 letters a..z in ~60 seconds and immediately trains your posture-aware 2D Gaussians!
 */
class CalibrationActivity : Activity(), KeyboardListener {

    private lateinit var prefs: FluxPrefs
    private lateinit var haptics: HapticsEngine
    private val engine = NativeEngine()
    private lateinit var brain: BrainStore.Session

    private lateinit var progressBar: ProgressBar
    private lateinit var metaView: TextView
    private lateinit var sentenceView: TextView
    private lateinit var typedEchoView: TextView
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
    private var charsDone = 0
    private var startMs = 0L
    private var savedOnExit = false
    private val trainedWords = ArrayList<TrainedWord>()
    private val curTaps = ArrayList<Float>(48) // packed [x, y, orientation]
    private val curTimestamps = ArrayList<Long>(16)
    private val curEcho = StringBuilder()

    private class TrainedWord(val expected: String, val taps: FloatArray, val timestamps: LongArray)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = FluxPrefs(this)
        haptics = HapticsEngine(this).apply { enabled = prefs.hapticsEnabled }
        val dp = resources.displayMetrics.density
        fun Int.dp(): Int = (this * dp).toInt()

        // Load existing brain so calibration refines rather than overwrites existing learned words!
        brain = BrainStore.get(this).openSession(engine)
        brain.load()
        engine.setOneHandedMode(prefs.oneHandedMode)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D0F14"))
        }

        val basePadH = 18.dp()
        val basePadTop = 18.dp()
        val basePadBot = 12.dp()
        val topArea = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(basePadH, basePadTop, basePadH, basePadBot)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            setOnApplyWindowInsetsListener { v, insets ->
                val (l, t, r) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    Triple(b.left, b.top, b.right)
                } else {
                    @Suppress("DEPRECATION")
                    Triple(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight)
                }
                v.setPadding(basePadH + l, basePadTop + t, basePadH + r, basePadBot)
                insets
            }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(TextView(this).apply {
            text = "1-Minute Thumb Calibration"
            textSize = 20f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        headerRow.addView(Button(this).apply {
            text = "Save & Exit"
            isAllCaps = false
            textSize = 13f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#232938"))
                cornerRadius = 8f * dp
            }
            setPadding(12.dp(), 6.dp(), 12.dp(), 6.dp())
            setOnClickListener { finishAndSave() }
        })
        topArea.addView(headerRow)

        topArea.addView(TextView(this).apply {
            text = "Type fast and sloppy — don't worry about typos! Hit Space or Swipe Right after each word."
            textSize = 12.5f
            setTextColor(Color.parseColor("#8A94A6"))
            setPadding(0, 6.dp(), 0, 12.dp())
        })

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = sentences.sumOf { it.split(' ').size }
            progress = 0
        }
        topArea.addView(progressBar)

        metaView = TextView(this).apply {
            textSize = 12.5f
            setTextColor(Color.parseColor("#5CE1E6"))
            setPadding(0, 8.dp(), 0, 14.dp())
        }
        topArea.addView(metaView)

        sentenceView = TextView(this).apply {
            textSize = 22f
            setLineSpacing(6f * dp, 1f)
            setPadding(14.dp(), 16.dp(), 14.dp(), 16.dp())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#151923"))
                cornerRadius = 12f * dp
            }
        }
        topArea.addView(sentenceView)

        typedEchoView = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.parseColor("#A7B2C6"))
            gravity = Gravity.CENTER
            setPadding(0, 14.dp(), 0, 0)
        }
        topArea.addView(typedEchoView)

        root.addView(topArea)

        keyboardView = KeyboardCanvasView(this, prefs, this).apply {
            setShift(ShiftMode.LOWER)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        root.addView(keyboardView)

        setContentView(root)
        // Predictive Back on Android 13-16 (targetSdk=36) skips deprecated `onBackPressed()`:
        // register `OnBackInvokedCallback` so swiping back always saves completed calibration words!
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
            ) {
                if (wordsDone > 0 && !savedOnExit) finishAndSave() else finish()
            }
        }
        renderSentence()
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
            val end = sb.length
            val color = when {
                i < wordIdx -> Color.parseColor("#475569")
                i == wordIdx -> Color.WHITE
                else -> Color.parseColor("#8A94A6")
            }
            sb.setSpan(ForegroundColorSpan(color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (i == wordIdx) {
                sb.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (i < words.lastIndex) sb.append(' ')
        }
        sentenceView.text = sb
        typedEchoView.text = if (curEcho.isEmpty()) "Target: ${words[wordIdx]}" else curEcho.toString()

        val elapsedMin = if (startMs > 0L) ((SystemClock.uptimeMillis() - startMs) / 60_000.0).coerceAtLeast(0.02) else 0.0
        val wpm = if (elapsedMin > 0.0) ((charsDone / 5.0) / elapsedMin).toInt() else 0
        val calKeys = engine.brainInspector().calibratedKeys
        metaView.text = "Sentence ${sentIdx + 1}/${sentences.size}  ·  $wpm WPM  ·  $calKeys/26 keys calibrated"
        progressBar.progress = wordsDone
    }

    private fun commitCalibrationWord() {
        val expected = currentWords()[wordIdx]
        if (curTaps.isEmpty()) return
        val arr = FloatArray(curTaps.size) { curTaps[it] }
        val tsArr = LongArray(curTimestamps.size) { curTimestamps[it] }
        engine.calibrateWord(expected, arr, tsArr)
        trainedWords.add(TrainedWord(expected, arr, tsArr))
        charsDone += expected.length + 1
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
        if (prefs.debugXray) {
            keyboardView.updateXrayGaussians(engine.debugGaussians())
        }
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
        if (wordsDone > 0) {
            val msg = if (persistCalibrationSilently()) {
                "Thumb calibration saved ($wordsDone words trained)!"
            } else {
                "Could not save the calibration."
            }
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        } else {
            savedOnExit = true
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
        if (startMs == 0L) startMs = SystemClock.uptimeMillis()
        curTaps.add(normX)
        curTaps.add(normY)
        curTaps.add(orientation)
        curTimestamps.add(timestampMs)
        curEcho.append(fallbackChar)
        typedEchoView.text = curEcho.toString()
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
    override fun onLetterLayoutChanged(chars: String, rects: FloatArray) {
        engine.setLayout(chars, rects)
    }
}
