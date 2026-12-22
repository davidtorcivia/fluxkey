package dev.fluxkey.ime

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Ultra-lean zero-dependency Settings, Live Typing Sandbox, and 1-Click Semantic GGUF Downloader.
 */
class SettingsActivity : Activity() {

    private lateinit var prefs: FluxPrefs
    private lateinit var statsView: TextView
    private lateinit var modelStatusView: TextView
    private lateinit var downloadBtn: Button
    private lateinit var downloadProgress: ProgressBar
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private var myDownloadListener: ((Boolean, Int, String, String?) -> Unit)? = null

    companion object {
        private const val REQ_EXPORT_BRAIN = 101
        private const val REQ_IMPORT_BRAIN = 102
        private const val REQ_IMPORT_GGUF = 103
        private const val DEFAULT_GGUF_URL =
            "https://huggingface.co/trevon/futo-english-tap/resolve/main/futo-english-tap-v4b-q8_0.gguf"

        // Process-scoped single-flight downloader so rotating SettingsActivity mid-download
        // never spawns overlapping downloads or corrupts `semantic_lm.gguf.tmp`.
        private val downloadExecutor = Executors.newSingleThreadExecutor()
        @Volatile private var downloadingModel = false
        @Volatile private var downloadPct = -1
        @Volatile private var downloadStatusText = ""
        @Volatile private var activeListener: ((Boolean, Int, String, String?) -> Unit)? = null
    }

    override fun onPause() {
        if (activeListener === myDownloadListener) {
            activeListener = null
        }
        super.onPause()
    }

    override fun onDestroy() {
        if (activeListener === myDownloadListener) {
            activeListener = null
        }
        bgExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = FluxPrefs(this)
        val dp = resources.displayMetrics.density
        fun Int.dp(): Int = (this * dp).toInt()

        val basePadH = 18.dp()
        val basePadTop = 20.dp()
        val basePadBot = 36.dp()
        val outer = android.widget.FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0D0F14"))
        }
        val root = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0D0F14"))
            isFillViewport = true
            clipToPadding = false
            layoutParams = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(basePadH, basePadTop, basePadH, basePadBot)
        }
        root.addView(col)
        outer.addView(root)

        // Apply `WindowInsets.Type.ime()` as `ScrollView` bottomMargin (NOT ScrollView padding!) so
        // `ScrollView.getHeight()` physically shrinks above the keyboard — enabling Android's native
        // `computeScrollDeltaToGetChildRectOnScreen()` to auto-slide bottom EditTexts smoothly on API 30-36!
        var lastImeBot = 0
        var pendingScrollToFocus = false
        root.addOnLayoutChangeListener { _, _, _, _, bottom, _, _, _, oldBottom ->
            if (pendingScrollToFocus && bottom != oldBottom) {
                pendingScrollToFocus = false
                root.post {
                    currentFocus?.let { focused ->
                        val rect = android.graphics.Rect(0, 0, focused.width, focused.height + 24.dp())
                        focused.requestRectangleOnScreen(rect, false)
                    }
                }
            }
        }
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
            val lp = root.layoutParams as android.widget.FrameLayout.LayoutParams
            if (lp.bottomMargin != imeBot) {
                if (imeBot > lastImeBot) pendingScrollToFocus = true
                lp.bottomMargin = imeBot
                root.layoutParams = lp
            }
            col.setPadding(basePadH + l, basePadTop + t, basePadH + r, basePadBot + if (imeBot > 0) 0 else sysBot)
            lastImeBot = imeBot
            insets
        }

        col.addView(TextView(this).apply {
            text = "FluxKey"
            textSize = 28f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.WHITE)
        })
        col.addView(TextView(this).apply {
            text = "Ultra-fast personal Fleksy-class keyboard · offline typing engine"
            textSize = 13f
            setTextColor(Color.parseColor("#8A94A6"))
            setPadding(0, 2.dp(), 0, 14.dp())
        })

        // Setup action buttons.
        val setupRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 14.dp())
        }
        setupRow.addView(styledButton("1. Enable FluxKey", "#1A1E29", "#E8EDF5") {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 8.dp()
            }
        })
        setupRow.addView(styledButton("2. Switch Keyboard", "#272D3D", "#FFFFFF") {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showInputMethodPicker()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        col.addView(setupRow)

        // Live Sandbox typing test box!
        col.addView(sectionTitle("LIVE TEST SANDBOX"))
        col.addView(EditText(this).apply {
            hint = "Tap here to test autocorrect on Space, double-space period, swipe left/up/down, 123, and emoji..."
            setHintTextColor(Color.parseColor("#5D667A"))
            setTextColor(Color.WHITE)
            textSize = 15f
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            setPadding(14.dp(), 12.dp(), 14.dp(), 12.dp())
            background = roundedBox("#151923", 12f * dp)
        })

        // Gesture cheat sheet.
        col.addView(TextView(this).apply {
            text = "Swipe Left: delete last word (hold to repeat; Swipe Up restores up to 10 words)\n" +
                "Swipe Right / Space: autocorrect + space (Double Space = . with no timer)\n" +
                "Swipe Down: cycle autocorrect options or punctuation (works after going back too!)\n" +
                "Swipe Up: revert + learn word (or flick up on Q-P for 1-0)\n" +
                "Hold Shift: Caps Lock  |  Hold . + slide: punctuation fan  |  Hold Enter: one-handed"
            textSize = 12f
            setLineSpacing(4f * dp, 1f)
            setTextColor(Color.parseColor("#9BA5B8"))
            setPadding(4.dp(), 10.dp(), 4.dp(), 12.dp())
        })

        // Power Tools row: 1-Minute Thumb Calibration & Brain Inspector!
        val toolsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 8.dp())
        }
        toolsRow.addView(styledButton("1-Min Calibration", "#1D2638", "#5CE1E6") {
            startActivity(Intent(this, CalibrationActivity::class.java))
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 8.dp()
            }
        })
        toolsRow.addView(styledButton("Brain Inspector & Stats", "#1D2638", "#A78BFA") {
            startActivity(Intent(this, BrainInspectorActivity::class.java))
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        col.addView(toolsRow)

        // Semantic Neural LM (1-Click Auto-Download!).
        col.addView(sectionTitle("SEMANTIC AI MODEL (36M Q8_0 TRANSFORMER)"))
        modelStatusView = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#C2CAD8"))
            setPadding(0, 0, 0, 8.dp())
        }
        col.addView(modelStatusView)

        downloadProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = 8.dp() }
        }
        col.addView(downloadProgress)

        downloadBtn = styledButton("Download Semantic AI Model (38 MB)", "#252C3D", "#FFFFFF") {
            startAutoDownloadGguf()
        }
        col.addView(downloadBtn)

        val modelAltRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 8.dp(), 0, 4.dp())
        }
        modelAltRow.addView(styledButton("Import Local .gguf", "#171B24", "#B5C0D4") {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            startActivityForResult(intent, REQ_IMPORT_GGUF)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 8.dp()
            }
        })
        modelAltRow.addView(styledButton("Remove Model", "#171B24", "#B5C0D4") {
            val f = File(filesDir, "semantic_lm.gguf")
            if (f.exists()) f.delete()
            prefs.ggufModelPath = ""
            prefs.ggufImportGen = System.currentTimeMillis()
            Toast.makeText(this, "Removed GGUF model (built-in fast LM remains active).", Toast.LENGTH_SHORT).show()
            refreshStats()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        col.addView(modelAltRow)

        // Size & Layout.
        col.addView(sectionTitle("SIZE & SPACEBAR POSITION"))
        val heightLabel = TextView(this).apply {
            text = "Keyboard Height: ${prefs.keyboardHeightDp} dp"
            textSize = 14f
            setTextColor(Color.WHITE)
        }
        col.addView(heightLabel)
        col.addView(SeekBar(this).apply {
            max = 120 // 160..280 dp
            progress = (prefs.keyboardHeightDp - 160).coerceIn(0, 120)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = 160 + p
                    prefs.keyboardHeightDp = v
                    heightLabel.text = "Keyboard Height: $v dp"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })

        val liftLabel = TextView(this).apply {
            text = "Bottom Lift (raises Spacebar above edge): ${prefs.bottomLiftDp} dp"
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(0, 10.dp(), 0, 0)
        }
        col.addView(liftLabel)
        col.addView(SeekBar(this).apply {
            max = 56 // 0..56 dp
            progress = prefs.bottomLiftDp
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    prefs.bottomLiftDp = p
                    liftLabel.text = "Bottom Lift (raises Spacebar above edge): $p dp"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })

        col.addView(toggleRow("Ultra-Minimal 3-Row Mode", "Hides bottom spacebar row (123 & emoji stay on row 3)", prefs.minimal3Row) {
            prefs.minimal3Row = it
        })
        col.addView(toggleRow("Double Space for Period", "Double-tap Space or double Swipe Right -> '. '", prefs.doubleSpacePeriod) {
            prefs.doubleSpacePeriod = it
        })
        col.addView(toggleRow("Ghost Micro-HUD", "Subtle auto-fading pill for autocorrect, next-word & clipboard chips", prefs.showGhostHud) {
            prefs.showGhostHud = it
        })
        col.addView(toggleRow("Next-Word Ghost Completion", "Shows high-confidence neural next-word chip (tap to insert)", prefs.nextWordGhost) {
            prefs.nextWordGhost = it
        })
        col.addView(toggleRow("Smart Clipboard & OTP Chip", "Shows 5-sec paste chip for recently copied OTPs & links", prefs.clipboardGhost) {
            prefs.clipboardGhost = it
        })
        col.addView(toggleRow("Quick-Flick Numbers (Q–P)", "Flick up on top row for instant 1–0 (yields to Undo/Learn)", prefs.quickFlickNumbers) {
            prefs.quickFlickNumbers = it
        })
        col.addView(toggleRow("120Hz Tap Ripple & Color Pop", "Smooth borderless radial color pop and glyph spring on tap", prefs.keyAnimEnabled) {
            prefs.keyAnimEnabled = it
        })

        // One-Handed Quick Dock selector.
        col.addView(sectionTitle("ONE-HANDED DOCK (OR LONG-PRESS ENTER)"))
        val ohRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("Full Width", "Dock Left", "Dock Right").forEachIndexed { idx, lbl ->
            ohRow.addView(styledButton(lbl, "#1A1E29", "#E5EAF2") {
                prefs.oneHandedMode = idx
                Toast.makeText(this, "Layout: $lbl", Toast.LENGTH_SHORT).show()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < 2) marginEnd = 6.dp()
                }
            })
        }
        col.addView(ohRow)
        col.addView(toggleRow("Differentiated Haptics", "Distinct tactile clicks for tap, autocorrect, delete, learn", prefs.hapticsEnabled) {
            prefs.hapticsEnabled = it
        })
        col.addView(toggleRow("Debug X-Ray Gaussians", "Show live learned per-key thumb hit ellipses", prefs.debugXray) {
            prefs.debugXray = it
        })

        val swipeLabel = TextView(this).apply {
            text = "Swipe Gesture Distance: ${prefs.swipeThresholdDp} dp"
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(0, 10.dp(), 0, 0)
        }
        col.addView(swipeLabel)
        col.addView(SeekBar(this).apply {
            max = 34 // 18..52 dp
            progress = prefs.swipeThresholdDp - 18
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = 18 + p
                    prefs.swipeThresholdDp = v
                    swipeLabel.text = "Swipe Gesture Distance: $v dp"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })

        // Color Pop Palette picker (with monochrome dark key caps + vibrant tap burst!).
        col.addView(sectionTitle("TAP COLOR POP"))
        val popRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val popRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 6.dp(), 0, 0)
        }
        ColorPopPalettes.ALL.forEachIndexed { idx, pal ->
            val hexPreview = String.format("#%06X", pal.previewColor and 0xFFFFFF)
            val btn = styledButton(pal.name, "#1A1E29", hexPreview) {
                prefs.colorPopId = idx
                Toast.makeText(this, "Color Pop: ${pal.name}", Toast.LENGTH_SHORT).show()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx % 3 != 2) marginEnd = 6.dp()
                }
            }
            if (idx < 3) popRow1.addView(btn) else popRow2.addView(btn)
        }
        col.addView(popRow1)
        col.addView(popRow2)

        // Theme picker (static themes + Auto System Dark/Light + Material You Dynamic Monet).
        col.addView(sectionTitle("THEME"))
        val themeRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val themeRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 6.dp(), 0, 0)
        }
        FluxThemes.ALL.forEachIndexed { idx, th ->
            val btn = styledButton(th.name.split(" ").first(), "#1A1E29", "#E5EAF2") {
                prefs.themeId = idx
                Toast.makeText(this, "Theme: ${th.name}", Toast.LENGTH_SHORT).show()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < 2 || idx == 3) marginEnd = 6.dp()
                }
            }
            if (idx < 3) themeRow1.addView(btn) else themeRow2.addView(btn)
        }
        col.addView(themeRow1)
        col.addView(themeRow2)

        // Personal Snippets.
        col.addView(sectionTitle("PERSONAL TEXT SNIPPETS"))
        val trigInput = EditText(this).apply {
            hint = "Trigger (e.g. @@)"
            setHintTextColor(Color.parseColor("#5D667A"))
            setTextColor(Color.WHITE)
            setPadding(12.dp(), 8.dp(), 12.dp(), 8.dp())
            background = roundedBox("#151923", 10f * dp)
        }
        val expInput = EditText(this).apply {
            hint = "Expansion (e.g. you@domain.com)"
            setHintTextColor(Color.parseColor("#5D667A"))
            setTextColor(Color.WHITE)
            setPadding(12.dp(), 8.dp(), 12.dp(), 8.dp())
            background = roundedBox("#151923", 10f * dp)
        }
        col.addView(trigInput)
        col.addView(LinearLayout(this).apply { setPadding(0, 6.dp(), 0, 0) })
        col.addView(expInput)
        col.addView(styledButton("Save Snippet", "#1A1E29", "#E8EDF5") {
            val t = trigInput.text.toString().trim()
            val e = expInput.text.toString().trim()
            if (t.isNotEmpty()) {
                prefs.putSnippet(t, e)
                trigInput.setText("")
                expInput.setText("")
                Toast.makeText(this, if (e.isEmpty()) "Removed snippet $t" else "Saved $t -> $e", Toast.LENGTH_SHORT).show()
                refreshStats()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = 8.dp()
            }
        })

        // Brain backup.
        col.addView(sectionTitle("PERSONAL BRAIN BACKUP"))
        statsView = TextView(this).apply {
            textSize = 12.5f
            setTextColor(Color.parseColor("#A7B2C6"))
            setPadding(0, 0, 0, 8.dp())
        }
        col.addView(statsView)

        val brainRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        brainRow.addView(styledButton("Export Brain", "#1A1E29", "#E5EAF2") {
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/octet-stream"
                putExtra(Intent.EXTRA_TITLE, "fluxkey_brain.flb")
            }
            startActivityForResult(intent, REQ_EXPORT_BRAIN)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 8.dp()
            }
        })
        brainRow.addView(styledButton("Import Brain", "#1A1E29", "#E5EAF2") {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            startActivityForResult(intent, REQ_IMPORT_BRAIN)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        col.addView(brainRow)

        setContentView(outer)
        refreshStats()
    }

    override fun onResume() {
        super.onResume()
        val listener: (Boolean, Int, String, String?) -> Unit = { active, pct, label, toastMsg ->
            runOnUiThread {
                downloadBtn.isEnabled = !active
                downloadProgress.visibility = if (active) View.VISIBLE else View.GONE
                if (active) {
                    downloadProgress.isIndeterminate = pct < 0
                    if (pct >= 0) downloadProgress.progress = pct
                    downloadBtn.text = label
                } else {
                    refreshStats()
                    if (label.isNotEmpty() && !File(filesDir, "semantic_lm.gguf").exists()) {
                        downloadBtn.text = label
                    }
                }
                toastMsg?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
            }
        }
        myDownloadListener = listener
        activeListener = listener
        if (downloadingModel) {
            downloadBtn.isEnabled = false
            downloadProgress.visibility = View.VISIBLE
            downloadProgress.isIndeterminate = downloadPct < 0
            if (downloadPct >= 0) downloadProgress.progress = downloadPct
            if (downloadStatusText.isNotEmpty()) downloadBtn.text = downloadStatusText
        }
        refreshStats()
    }

    private fun startAutoDownloadGguf() {
        if (downloadingModel) return
        downloadingModel = true
        downloadPct = -1
        downloadStatusText = "Connecting..."
        activeListener?.invoke(true, -1, downloadStatusText, null)

        val appCtx = applicationContext
        val appFilesDir = appCtx.filesDir
        val appPrefs = FluxPrefs(appCtx)

        downloadExecutor.execute {
            val dest = File(appFilesDir, "semantic_lm.gguf")
            val tmp = File(appFilesDir, "semantic_lm.gguf.tmp")
            var conn: HttpURLConnection? = null
            try {
                var currentUrl = DEFAULT_GGUF_URL
                var redirects = 0
                while (redirects < 8) {
                    conn?.disconnect()
                    val c = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = false
                        connectTimeout = 15_000
                        readTimeout = 30_000
                        setRequestProperty("User-Agent", "FluxKey/1.7 Android")
                    }
                    val code = c.responseCode
                    if (code in setOf(301, 302, 303, 307, 308)) {
                        val loc = c.getHeaderField("Location") ?: throw IllegalStateException("Redirect without Location")
                        currentUrl = URL(URL(currentUrl), loc).toString()
                        c.disconnect()
                        redirects++
                        continue
                    }
                    if (code != 200) {
                        throw IllegalStateException("HTTP $code downloading model")
                    }
                    conn = c
                    break
                }
                val activeConn = conn ?: throw IllegalStateException("Too many redirects")
                val expectedLen = activeConn.contentLengthLong
                val displayTotal = if (expectedLen > 0L) expectedLen else 39_500_000L

                var downloaded = 0L
                activeConn.inputStream.use { inp ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(32 * 1024)
                        var lastUiUpdate = 0L
                        while (true) {
                            val n = inp.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            downloaded += n
                            val now = System.currentTimeMillis()
                            if (now - lastUiUpdate >= 120L) {
                                lastUiUpdate = now
                                val pct = ((downloaded * 100L) / displayTotal).toInt().coerceIn(0, 100)
                                val mbDone = downloaded / (1024.0 * 1024.0)
                                val mbTot = displayTotal / (1024.0 * 1024.0)
                                downloadPct = pct
                                downloadStatusText = String.format("Downloading %.1f / %.1f MB (%d%%)", mbDone, mbTot, pct)
                                activeListener?.invoke(true, pct, downloadStatusText, null)
                            }
                        }
                    }
                }

                // Exact length + GGUF header verification (prevents accepting truncated files!).
                if (expectedLen > 0L && downloaded != expectedLen) {
                    tmp.delete()
                    throw IllegalStateException("Incomplete download ($downloaded / $expectedLen bytes)")
                }
                val magic = ByteArray(4)
                tmp.inputStream().use { it.read(magic) }
                if (String(magic) != "GGUF" || tmp.length() < 10_000_000L) {
                    tmp.delete()
                    throw IllegalStateException("Downloaded file failed GGUF verification")
                }

                if (!tmp.renameTo(dest)) {
                    throw IllegalStateException("Could not save model file")
                }

                appPrefs.ggufModelPath = dest.absolutePath
                appPrefs.ggufImportGen = System.currentTimeMillis()
                downloadingModel = false
                downloadPct = 100
                activeListener?.invoke(false, 100, "", "Semantic AI model installed & active!")
            } catch (e: Exception) {
                tmp.delete()
                downloadingModel = false
                downloadPct = -1
                activeListener?.invoke(
                    false,
                    -1,
                    "Retry Download Semantic AI Model (38 MB)",
                    "Download failed: ${e.message}",
                )
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun refreshStats() {
        val bf = File(filesDir, "brain.flb")
        val brainKb = if (bf.exists()) String.format("%.1f KB", bf.length() / 1024.0) else "not saved yet"
        statsView.text = "Local Brain vault: $brainKb · Snippets: ${prefs.getSnippets().size}"
        val gp = prefs.ggufModelPath
        if (gp.isNotEmpty() && File(gp).exists()) {
            val mb = String.format("%.1f MB", File(gp).length() / (1024.0 * 1024.0))
            modelStatusView.text = "Active: 36M Q8_0 English Tap Transformer ($mb) · KV-cached"
            if (!downloadingModel) downloadBtn.text = "Re-download Semantic AI Model (38 MB)"
        } else {
            modelStatusView.text = "Built-in 47k Lexicon + 108k Bigram Semantic LM active.\nTap below to auto-download the 36M Q8_0 neural Transformer:"
            if (!downloadingModel) downloadBtn.text = "Download Semantic AI Model (38 MB)"
        }
    }

    @Deprecated("Uses framework activity result for zero-dependency APK")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return

        when (requestCode) {
            REQ_EXPORT_BRAIN -> {
                val bf = File(filesDir, "brain.flb")
                if (!bf.exists()) {
                    Toast.makeText(this, "Type a few words first to initialize your brain!", Toast.LENGTH_SHORT).show()
                    return
                }
                contentResolver.openOutputStream(uri)?.use { out ->
                    bf.inputStream().use { it.copyTo(out) }
                }
                Toast.makeText(this, "Exported FluxKey Brain!", Toast.LENGTH_SHORT).show()
            }
            REQ_IMPORT_BRAIN -> {
                Toast.makeText(this, "Importing FluxKey Brain...", Toast.LENGTH_SHORT).show()
                bgExecutor.execute {
                    val tmp = File(filesDir, "brain_import.tmp")
                    val dest = File(filesDir, "brain.flb")
                    val errMsg: String? = runCatching {
                        contentResolver.openInputStream(uri)?.use { inp ->
                            tmp.outputStream().use { inp.copyTo(it) }
                        } ?: return@runCatching "Could not read selected file."
                        val magic = ByteArray(4)
                        val n = tmp.inputStream().use { it.read(magic) }
                        val hdr = if (n == 4) String(magic) else ""
                        if (hdr != "FLB1" && hdr != "FLB2" && hdr != "FLB3" && hdr != "FLB4") {
                            tmp.delete()
                            return@runCatching "Invalid FluxKey Brain file (expected FLB1–FLB4)."
                        }
                        if (!tmp.renameTo(dest)) {
                            tmp.delete()
                            return@runCatching "Could not save Brain file."
                        }
                        null
                    }.getOrElse {
                        tmp.delete()
                        "Failed to import Brain file."
                    }
                    runOnUiThread {
                        if (errMsg == null) {
                            prefs.brainImportGen = System.currentTimeMillis()
                            Toast.makeText(this, "Imported FluxKey Brain! Applied automatically.", Toast.LENGTH_SHORT).show()
                            refreshStats()
                        } else {
                            Toast.makeText(this, errMsg, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            REQ_IMPORT_GGUF -> {
                if (downloadingModel) {
                    Toast.makeText(this, "Wait for active model download to finish first.", Toast.LENGTH_SHORT).show()
                    return
                }
                Toast.makeText(this, "Copying Semantic LM (.gguf) in background...", Toast.LENGTH_SHORT).show()
                bgExecutor.execute {
                    val tmp = File(filesDir, "semantic_lm_import.gguf.tmp")
                    val dest = File(filesDir, "semantic_lm.gguf")
                    val errMsg: String? = runCatching {
                        contentResolver.openInputStream(uri)?.use { inp ->
                            tmp.outputStream().use { inp.copyTo(it) }
                        } ?: return@runCatching "Could not read selected file."
                        val magic = ByteArray(4)
                        val n = tmp.inputStream().use { it.read(magic) }
                        val hdr = if (n == 4) String(magic) else ""
                        if (hdr != "GGUF" || tmp.length() < 1_000_000L) {
                            tmp.delete()
                            return@runCatching "Invalid GGUF model file."
                        }
                        if (!tmp.renameTo(dest)) {
                            tmp.delete()
                            return@runCatching "Could not save GGUF model."
                        }
                        null
                    }.getOrElse {
                        tmp.delete()
                        "Failed to import GGUF model."
                    }
                    runOnUiThread {
                        if (errMsg == null) {
                            prefs.ggufModelPath = dest.absolutePath
                            prefs.ggufImportGen = System.currentTimeMillis()
                            Toast.makeText(this, "Semantic LM imported! Activating on next keyboard open.", Toast.LENGTH_LONG).show()
                            refreshStats()
                        } else {
                            Toast.makeText(this, errMsg, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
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
            setPadding(0, (16 * dp).toInt(), 0, (8 * dp).toInt())
        }
    }

    private fun toggleRow(title: String, subtitle: String, initial: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
        val dp = resources.displayMetrics.density
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (8 * dp).toInt(), 0, (8 * dp).toInt())

            val textCol = LinearLayout(this@SettingsActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(this@SettingsActivity).apply {
                text = title
                textSize = 14.5f
                setTextColor(Color.WHITE)
            })
            textCol.addView(TextView(this@SettingsActivity).apply {
                text = subtitle
                textSize = 12f
                setTextColor(Color.parseColor("#7D889E"))
            })
            addView(textCol)

            addView(Switch(this@SettingsActivity).apply {
                isChecked = initial
                setOnCheckedChangeListener { _, checked -> onChange(checked) }
            })
        }
    }

    private fun styledButton(label: String, bgHex: String, fgHex: String, onClick: () -> Unit): Button {
        val dp = resources.displayMetrics.density
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 13.5f
            setTextColor(Color.parseColor(fgHex))
            background = roundedBox(bgHex, 10f * dp)
            setPadding((10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt())
            setOnClickListener { onClick() }
        }
    }

    private fun roundedBox(hex: String, radiusPx: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(hex))
            cornerRadius = radiusPx
        }
}
