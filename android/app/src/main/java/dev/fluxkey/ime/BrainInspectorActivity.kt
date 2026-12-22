package dev.fluxkey.ime

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * In-App Brain Inspector & Live Typing Stats Dashboard:
 * View lifetime WPM, autocorrect save/acceptance rate, calibrated keys, learned words (with 1-tap forget),
 * and anti-correction rules (with 1-tap remove).
 */
class BrainInspectorActivity : Activity() {

    private lateinit var prefs: FluxPrefs
    private val engine = NativeEngine()
    private lateinit var brain: BrainStore.Session
    private lateinit var contentCol: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = FluxPrefs(this)
        val dp = resources.displayMetrics.density
        fun Int.dp(): Int = (this * dp).toInt()

        brain = BrainStore.get(this).openSession(engine)
        when (brain.load()) {
            BrainLoad.RECOVERED -> toast("The saved brain was damaged. Showing the previous version.")
            BrainLoad.DAMAGED -> toast("The saved brain was damaged and has been set aside.")
            BrainLoad.FAILED -> toast("Could not read the saved brain.")
            BrainLoad.LOADED, BrainLoad.NO_FILE -> {}
        }

        val basePadH = 18.dp()
        val basePadTop = 18.dp()
        val basePadBot = 32.dp()
        val outer = android.widget.FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0D0F14"))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0D0F14"))
            isFillViewport = true
            clipToPadding = false
            layoutParams = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        contentCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(basePadH, basePadTop, basePadH, basePadBot)
        }
        scroll.addView(contentCol)
        outer.addView(scroll)
        outer.setOnApplyWindowInsetsListener { _, insets ->
            val (l, t, r, sysBot, imeBot) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val ime = insets.getInsets(WindowInsets.Type.ime())
                intArrayOf(sys.left, sys.top, sys.right, sys.bottom, ime.bottom)
            } else {
                @Suppress("DEPRECATION")
                intArrayOf(
                    insets.systemWindowInsetLeft,
                    insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight,
                    insets.systemWindowInsetBottom,
                    0,
                )
            }
            val lp = scroll.layoutParams as android.widget.FrameLayout.LayoutParams
            if (lp.bottomMargin != imeBot) {
                lp.bottomMargin = imeBot
                scroll.layoutParams = lp
            }
            contentCol.setPadding(basePadH + l, basePadTop + t, basePadH + r, basePadBot + if (imeBot > 0) 0 else sysBot)
            insets
        }
        setContentView(outer)
        rebuildUi()
    }

    override fun onDestroy() {
        engine.close()
        super.onDestroy()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun edit(done: String?, change: () -> Unit) {
        // The change is applied to a freshly loaded engine if the keyboard saved in the meantime.
        if (brain.update { change() }) {
            done?.let { Toast.makeText(this, it, Toast.LENGTH_SHORT).show() }
        } else {
            toast("Could not save the change.")
        }
        rebuildUi()
    }

    private fun rebuildUi() {
        contentCol.removeAllViews()
        val dp = resources.displayMetrics.density
        fun Int.dp(): Int = (this * dp).toInt()
        val data = engine.brainInspector()

        // Header.
        val hdr = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 14.dp())
        }
        hdr.addView(TextView(this).apply {
            text = "Brain Inspector & Stats"
            textSize = 22f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        hdr.addView(Button(this).apply {
            text = "Close"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = box("#1D2230", 8f * dp)
            setOnClickListener { finish() }
        })
        contentCol.addView(hdr)

        // 2x2 Stats Cards.
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row1.addView(statCard("WORDS TYPED", "${data.totalWords}", String.format("%.0f WPM avg", data.avgWpm), "#5CE1E6"))
        row1.addView(statCard("AUTOCORRECT", "${data.autocorrects} saves", String.format("%.1f%% kept", data.acceptPct), "#34D399"))
        contentCol.addView(row1)

        val postureName = when (data.posture) {
            1 -> "One-Hand Right"
            2 -> "One-Hand Left"
            3 -> "Landscape"
            else -> "Two-Thumb"
        }
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 8.dp(), 0, 14.dp())
        }
        row2.addView(statCard("CALIBRATED KEYS", "${data.calibratedKeys} / 26", postureName, "#A78BFA"))
        row2.addView(statCard("PERSONAL BRAIN", "${data.learnedTotal} learned", "${data.antiTotal} anti-rules", "#FB7185"))
        contentCol.addView(row2)

        // Learned words section.
        contentCol.addView(sectionTitle("LEARNED WORDS (SWIPE UP)"))
        if (data.learned.isEmpty()) {
            contentCol.addView(emptyHint("No custom words learned yet. Swipe Up after typing any custom word to pin it forever."))
        } else {
            for (item in data.learned) {
                val r = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(12.dp(), 8.dp(), 10.dp(), 8.dp())
                    background = box("#151923", 10f * dp)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = 6.dp() }
                }
                r.addView(TextView(this).apply {
                    text = "${item.word}   ·   used ${item.count}×"
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                r.addView(Button(this).apply {
                    text = "Forget"
                    isAllCaps = false
                    textSize = 12f
                    setTextColor(Color.parseColor("#FF6B6B"))
                    background = box("#231820", 7f * dp)
                    setPadding(10.dp(), 4.dp(), 10.dp(), 4.dp())
                    setOnClickListener {
                        edit("Forgot \"${item.word}\"") { engine.forgetWord(item.word) }
                    }
                })
                contentCol.addView(r)
            }
        }

        // Anti-corrections section.
        contentCol.addView(sectionTitle("ANTI-CORRECTION RULES (NEVER REPEAT)"))
        if (data.anti.isEmpty()) {
            contentCol.addView(emptyHint("No suppressed corrections yet. Swiping Down/Up away from a bad autocorrect adds a rule here."))
        } else {
            for (item in data.anti) {
                val r = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(12.dp(), 8.dp(), 10.dp(), 8.dp())
                    background = box("#151923", 10f * dp)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = 6.dp() }
                }
                r.addView(TextView(this).apply {
                    text = "${item.raw}  ->  not ${item.rejected}"
                    textSize = 14f
                    setTextColor(Color.parseColor("#E2E8F0"))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                r.addView(Button(this).apply {
                    text = "Remove"
                    isAllCaps = false
                    textSize = 12f
                    setTextColor(Color.parseColor("#A7B2C6"))
                    background = box("#1F2433", 7f * dp)
                    setPadding(10.dp(), 4.dp(), 10.dp(), 4.dp())
                    setOnClickListener {
                        edit(null) { engine.removeAntiCorrection(item.raw, item.rejected) }
                    }
                })
                contentCol.addView(r)
            }
        }
    }

    private fun statCard(label: String, bigVal: String, sub: String, accentHex: String): LinearLayout {
        val dp = resources.displayMetrics.density
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt())
            background = box("#151923", 12f * dp)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (6 * dp).toInt()
            }
            addView(TextView(this@BrainInspectorActivity).apply {
                text = label
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#7D889E"))
            })
            addView(TextView(this@BrainInspectorActivity).apply {
                text = bigVal
                textSize = 19f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(Color.parseColor(accentHex))
                setPadding(0, (3 * dp).toInt(), 0, (2 * dp).toInt())
            })
            addView(TextView(this@BrainInspectorActivity).apply {
                text = sub
                textSize = 12f
                setTextColor(Color.parseColor("#A7B2C6"))
            })
        }
    }

    private fun sectionTitle(title: String): TextView {
        val dp = resources.displayMetrics.density
        return TextView(this).apply {
            text = title
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            setTextColor(Color.parseColor("#8A94A6"))
            setPadding(0, (14 * dp).toInt(), 0, (8 * dp).toInt())
        }
    }

    private fun emptyHint(msg: String): TextView {
        val dp = resources.displayMetrics.density
        return TextView(this).apply {
            text = msg
            textSize = 12.5f
            setTextColor(Color.parseColor("#6B7280"))
            setPadding((4 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt(), (10 * dp).toInt())
        }
    }

    private fun box(hex: String, radiusPx: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(hex))
            cornerRadius = radiusPx
        }
}
