package dev.fluxkey.ime

import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import kotlin.math.roundToInt

/** The optional model file: getting it, and getting rid of it. */
internal class ModelPage(host: SettingsActivity) : Page(host, "Language model") {
    override val crop = Crops::model

    private val about = kit.note()
    private val download = kit.primary("Download, 38 MB") { ModelDownloader.start(host) }
    private val progress = kit.slab()
    private val progressText = kit.text(Kit.BODY, medium = true).apply { setPadding(kit.dp(18), 0, 0, 0) }

    private val cancel = kit.textButton("Cancel") { ModelDownloader.cancel() }

    /** The button itself fills up, where it was. */
    private val downloading = FrameLayout(host).apply {
        addView(progress, FrameLayout.LayoutParams(Kit.MATCH, Kit.MATCH))
        addView(LinearLayout(host).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, kit.dp(6), 0)
            addView(progressText, LinearLayout.LayoutParams(0, Kit.WRAP, 1f))
            addView(cancel)
        }, FrameLayout.LayoutParams(Kit.MATCH, Kit.MATCH))
    }
    private val button = FrameLayout(host).apply {
        setPadding(kit.dp(Kit.INSET), kit.dp(4), kit.dp(Kit.INSET), kit.dp(12))
        addView(download, FrameLayout.LayoutParams(Kit.MATCH, Kit.WRAP))
        addView(downloading, FrameLayout.LayoutParams(Kit.MATCH, kit.dp(Kit.BAR)))
    }
    private val outcome = kit.note(color = { if (FileWork.importing) it.secondary else it.warning })
        .apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val tryAgain = kit.row("Try again") {
        CrashGuard.tryAgain(host)
        refresh()
    }
    private val speed = kit.row("Speed")
    private val again = kit.row("Download again") { ModelDownloader.start(host) }
    private val import = kit.row("Import a .gguf file") { host.pickModel() }
    private val remove = kit.row("Remove") {
        host.removeModel()
        refresh()
    }

    init {
        addPicture()
        add(kit.title(title))
        for (v in listOf(about, button, outcome, tryAgain, speed, again, import, remove)) add(v)
        // Fine print: at the foot, and no louder than that.
        add(kit.note("The download is an unofficial fine-tune of FUTO's English keyboard model, for non-commercial use.").apply {
            setPadding(paddingLeft, kit.dp(28), paddingRight, 0)
        })
        add(LinearLayout(host).apply {
            setPadding(kit.dp(Kit.INSET - 12), 0, kit.dp(Kit.INSET - 12), 0)
            for ((name, page) in listOf("License" to PinnedModel.FUTO_LICENSE_PAGE, "Model page" to PinnedModel.FUTO_ENGLISH_TAP_PAGE)) {
                addView(kit.textButton(name) { host.openLink(page) }.apply { textSize = 15f })
            }
        })

        kit.synced {
            val state = ModelDownloader.state
            val file = host.modelFile()
            val busy = state.active || FileWork.importing
            val off = CrashGuard.level(host) != CrashGuard.NORMAL
            about.text = when {
                off -> "Turned off because FluxKey crashed."
                file == null -> "Improves corrections and suggests the next word. Runs on this phone."
                host.prefs.modelBroken -> "The installed file does not work. Download it again."
                else -> "Improves corrections and suggests the next word. Installed, %.0f MB.".format(file.length() / (1024.0 * 1024.0))
            }
            // Any other file would be refused too, so there is one thing to do first.
            tryAgain.visibility = visible(off)
            button.visibility = visible(state.active || file == null && !off)
            download.visibility = visible(!state.active)
            download.isEnabled = !busy
            downloading.visibility = visible(state.active)
            progressText.text = when (state.percent) {
                -1 -> "Connecting"
                100 -> "Installing"
                else -> "Downloading, ${state.percent}%"
            }
            cancel.visibility = visible(state.percent < 100)
            progress.progress = state.percent.coerceAtLeast(0)
            val callMs = host.prefs.modelCallMs
            speed.value(if (callMs > TOO_SLOW_MS) "Too slow on this phone" else "${callMs.roundToInt().coerceAtLeast(1)} ms per check")
            speed.visibility = visible(file != null && callMs > 0f && !off)
            again.visibility = visible(!busy && file != null && !off)
            remove.visibility = visible(!busy && file != null)
            import.visibility = visible(!busy && !off)
            val text = FileWork.importStatus.ifEmpty { state.error }
            outcome.text = text
            outcome.setTextColor(if (FileWork.importing) kit.palette.secondary else kit.palette.warning)
            outcome.visibility = visible(text.isNotEmpty() && !state.active)
        }
    }

    private companion object {
        /** `IDLE_ABOVE` in `model_worker.rs`: beyond this the model does nothing. */
        const val TOO_SLOW_MS = 150f
    }

    /** What went wrong has been read by now. */
    override fun onHidden() {
        if (!FileWork.importing) FileWork.importStatus = ""
        ModelDownloader.clearError()
    }
}

/** What the main screen says about the model while something is going on. */
internal fun downloadProgress(): String {
    val download = ModelDownloader.state
    return if (!download.active) "" else if (download.percent < 0) "Connecting" else "${download.percent}%"
}

internal class BackupPage(host: SettingsActivity) : Page(host, "Backup") {
    override val crop = Crops::backup

    /** There is little to say here, so the picture has the room. */
    override val horizon = 0.5f

    init {
        addPicture()
        add(kit.title(title))
        add(kit.note("Words, shortcuts and touch calibration."))
        add(kit.largeRow("Export") { host.pickExport() })
        add(kit.largeRow("Import", "Replaces your words, adds the shortcuts") { host.pickImport() }.apply { stacked = true })
        if (BrainStore.get(host).hasDamagedFiles()) {
            add(kit.note("A saved file was damaged earlier and could not be read. Importing a backup brings its words back."))
        }
    }
}
