package dev.fluxkey.ime

import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import kotlin.math.roundToInt

/** The optional model file: getting it, and getting rid of it. */
internal class ModelPage(host: SettingsActivity) : Page(host, "Language model") {
    override val crop = Crops::model

    private val about = kit.note()
    private val button = DownloadButton(kit, ModelDownloader, "Download, 38 MB") { ModelDownloader.start(host) }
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
        addTitle()
        for (v in listOf(about, button, outcome, tryAgain, speed, again, import, remove)) add(v)
        // Fine print: at the foot, and no louder than that.
        add(kit.note("The download is an unofficial fine-tune of FUTO's English keyboard model, for non-commercial use.").apply {
            setPadding(paddingLeft, kit.dp(28), paddingRight, 0)
        })
        add(links("License" to PinnedModel.FUTO_LICENSE_PAGE, "Model page" to PinnedModel.FUTO_ENGLISH_TAP_PAGE))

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
            button.sync(!busy)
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

/** Holding the emoji key to dictate, or two of the phone's own keys, and the two files that needs. */
internal class VoicePage(host: SettingsActivity) : Page(host, "Voice typing") {
    override val crop = Crops::voice

    private val about = kit.note()
    private val button = DownloadButton(kit, VoiceDownloader, "Download, 34 MB") { VoiceDownloader.start(host) }
    private val outcome = kit.note(color = Palette::warning).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val tryAgain = kit.row("Try again") {
        CrashGuard.trySpeechAgain(host)
        refresh()
    }
    private val remove = kit.row("Remove") { host.removeVoice() }

    init {
        // What a killed process left behind.
        if (!VoiceDownloader.state.active) VoiceModel.incoming(host).deleteRecursively()
        addPicture()
        addTitle()
        for (v in listOf(about, button, outcome, tryAgain, remove)) add(v)
        add(kit.note("Speech recognition by TinyASR (GPL-3.0) and Silero VAD (MIT).").apply {
            setPadding(paddingLeft, kit.dp(28), paddingRight, 0)
        })
        add(links("TinyASR" to VoiceModel.ASR_PAGE, "Silero VAD" to VoiceModel.VAD_PAGE))

        val how = (if (hasBuiltInKeys()) "Hold Sym and Space, and speak." else "Hold the emoji key and speak.") + " The sound stays on this phone."
        kit.synced {
            val state = VoiceDownloader.state
            val installed = VoiceModel.isInstalled(host)
            val crashed = !CrashGuard.speechAllowed(host)
            val off = crashed || CrashGuard.level(host) == CrashGuard.BASIC
            host.preview.keyboard.canDictate = installed && !off
            about.text = when {
                crashed -> "Turned off because FluxKey crashed."
                off -> "Off until you use your settings again."
                VoiceModel.isBroken(host) -> "The installed files did not work. Download them again."
                installed -> "$how Installed, 39 MB."
                else -> how
            }
            tryAgain.visibility = visible(crashed)
            button.visibility = visible(state.active || !installed && !off)
            button.sync(true)
            remove.visibility = visible(!state.active && installed)
            outcome.text = state.error
            outcome.visibility = visible(state.error.isNotEmpty())
        }
    }

    /** What went wrong has been read by now. */
    override fun onHidden() = VoiceDownloader.clearError()
}

/** Starts [downloader] and then fills up, where it was. */
private class DownloadButton(kit: Kit, private val downloader: Downloader, label: String, start: () -> Unit) : FrameLayout(kit.context) {
    private val download = kit.primary(label, start)
    private val progress = kit.slab()
    private val progressText = kit.text(Kit.BODY, medium = true).apply { setPadding(kit.dp(18), 0, 0, 0) }
    private val cancel = kit.textButton("Cancel") { downloader.cancel() }
    private val downloading = FrameLayout(context).apply {
        addView(progress, LayoutParams(Kit.MATCH, Kit.MATCH))
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, kit.dp(6), 0)
            addView(progressText, LinearLayout.LayoutParams(0, Kit.WRAP, 1f))
            addView(cancel)
        }, LayoutParams(Kit.MATCH, Kit.MATCH))
    }

    init {
        setPadding(kit.dp(Kit.INSET), kit.dp(4), kit.dp(Kit.INSET), kit.dp(12))
        addView(download, LayoutParams(Kit.MATCH, Kit.WRAP))
        addView(downloading, LayoutParams(Kit.MATCH, kit.dp(Kit.BAR)))
    }

    fun sync(mayStart: Boolean) {
        val state = downloader.state
        download.visibility = visible(!state.active)
        download.isEnabled = mayStart
        downloading.visibility = visible(state.active)
        progressText.text = when (state.percent) {
            -1 -> "Connecting"
            100 -> "Installing"
            else -> "Downloading, ${state.percent}%"
        }
        cancel.visibility = visible(state.percent < 100)
        progress.progress = state.percent.coerceAtLeast(0)
    }
}

/** What the main screen says about a model while something is going on. */
internal fun Downloader.progress(): String =
    if (!state.active) "" else if (state.percent < 0) "Connecting" else "${state.percent}%"

internal class BackupPage(host: SettingsActivity) : Page(host, "Backup") {
    override val crop = Crops::backup

    /** There is little to say here, so the picture has the room. */
    override val horizon = 0.5f

    private val saved = kit.row("Last saved")
    private val problem = kit.note(color = Palette::warning).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val another = kit.row("Choose another file") { host.pickAutoBackup() }

    init {
        addPicture()
        addTitle()
        add(kit.note("Words, shortcuts, settings and touch calibration."))
        add(kit.largeRow("Export") { host.pickExport() })
        add(kit.largeRow("Import", "Replaces words and settings, adds shortcuts") { host.pickImport() }.apply { stacked = true })
        add(kit.switch("Keep a backup file up to date", read = { AutoBackup.status(host).on }) { on ->
            if (on) host.pickAutoBackup() else AutoBackup.turnOff(host)
            // Off until there is a file.
            refresh()
        })
        for (v in listOf(saved, problem, another)) add(v)
        val damaged = kit.note("A saved file was damaged earlier and could not be read. Importing a backup brings its words back.")
        add(damaged)

        kit.synced {
            val state = AutoBackup.status(host)
            val today = AutoBackup.day(System.currentTimeMillis())
            saved.value(when {
                state.savedAt == 0L -> "Saving"
                AutoBackup.day(state.savedAt) == today -> "Today"
                AutoBackup.day(state.savedAt) == today.minusDays(1) -> "Yesterday"
                else -> DateUtils.formatDateTime(host, state.savedAt, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
            })
            saved.visibility = visible(state.savedAt > 0L || state.saving)
            problem.text = when (state.problem) {
                AutoBackup.Problem.GONE -> "The file is gone or cannot be opened."
                AutoBackup.Problem.FAILED -> "The last backup failed. Trying again later."
                AutoBackup.Problem.PAUSED -> "Paused, because the words on this phone were damaged. Import this file to bring them back."
                null -> ""
            }
            for (v in listOf(problem, another)) v.visibility = visible(state.problem != null)
            damaged.visibility = visible(state.problem != AutoBackup.Problem.PAUSED && BrainStore.get(host).hasDamagedFiles())
        }
    }

    override fun onShown() {
        AutoBackup.check(host)
        super.onShown()
    }
}
