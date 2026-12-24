package dev.fluxkey.ime

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.database.ContentObserver
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.view.WindowInsetsController
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import dev.fluxkey.ime.keys.Recorder
import java.io.File
import java.util.concurrent.Executors

internal enum class SetupState {
    /** Not turned on in the system's keyboard list. */
    OFF,

    /** Turned on, but another keyboard is in use. */
    NOT_CURRENT,
    READY,
}

/** The settings: a stack of [Page]s over one keyboard that a camera moves across. */
class SettingsActivity : Activity() {
    internal lateinit var prefs: FluxPrefs
        private set
    internal lateinit var palette: Palette
        private set
    internal lateinit var preview: KeyboardPreview
        private set
    internal lateinit var stage: KeyStage
        private set
    private lateinit var kit: Kit
    private lateinit var shell: SettingsShell
    internal lateinit var quay: Quay
        private set

    private class Entry(val route: Route, val arg: String?, var page: Page? = null, var state: Bundle? = null)

    private val stack = ArrayList<Entry>()
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var recolor: ValueAnimator? = null
    private var backCallback: OnBackInvokedCallback? = null

    /** The screen a finger went down on the way back of. */
    private var backTouchedOn: Entry? = null
    private var backTakesTouches = true

    // Only touched on [io], where every engine call that can take long runs.
    private val engine by lazy { NativeEngine() }
    private val words by lazy { BrainStore.get(this).openSession(engine) }
    private var engineUsed = false
    private var lastLoad = BrainLoad.LOADED

    private val fileListener = object : FileWork.Listener {
        override fun onChange() = refresh()
        override fun say(text: String) {
            // An imported backup may have brought other settings.
            applyTheme(animate = false)
            preview.refresh()
            refresh()
            showMessage(text)
        }
    }
    private val downloads = listOf(ModelDownloader, VoiceDownloader)
    private val downloadListener: (Downloader.State) -> Unit = { runOnUiThread { refresh() } }
    private val keyboardObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) = refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = FluxPrefs(this)
        palette = Palette.of(FluxThemes.resolve(this, prefs.themeId))
        setTheme(if (palette.isLight) android.R.style.Theme_DeviceDefault_Light_NoActionBar else android.R.style.Theme_DeviceDefault_NoActionBar)
        super.onCreate(savedInstanceState)
        edgeToEdge(window)
        kit = Kit(this, palette)
        preview = KeyboardPreview(this, prefs)
        preview.keyboard.setShift(ShiftMode.LOWER)
        stage = KeyStage(kit, preview)
        shell = SettingsShell(kit, stage)
        shell.back.setOnClickListener {
            val on = backTouchedOn
            backTouchedOn = null
            // Two fingers lifted together: the other one has already left that screen.
            if (on == null || on === stack.last()) back()
        }
        shell.back.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) backTouchedOn = stack.last()
            // The second half of a double tap on a row that was where the way back appears.
            !backTakesTouches
        }
        shell.onKeyboardClosed = {
            preview.refresh()
            refresh()
        }
        kit.painted { paintWindow(window, it) }
        quay = Quay(shell, stage)
        setContentView(quay)

        val routes = savedInstanceState?.getStringArray(STATE_ROUTES)
        if (routes == null) {
            stack.add(Entry(Route.MAIN, null))
            if (intent.action == ACTION_VOICE) stack.add(Entry(Route.VOICE, null))
        } else {
            val args = savedInstanceState.getStringArray(STATE_ARGS).orEmpty()
            routes.forEachIndexed { i, r ->
                stack.add(Entry(Route.valueOf(r), args.getOrNull(i), state = savedInstanceState.getBundle("$STATE_PAGE$i")))
            }
        }
        show(animate = false)
    }

    /** From the keyboard, with the settings open somewhere already. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == ACTION_VOICE && stack.last().route != Route.VOICE) open(Route.VOICE)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArray(STATE_ROUTES, stack.map { it.route.name }.toTypedArray())
        outState.putStringArray(STATE_ARGS, stack.map { it.arg }.toTypedArray())
        stack.forEachIndexed { i, e -> outState.putBundle("$STATE_PAGE$i", e.page?.let(::saved) ?: e.state) }
    }

    private fun saved(page: Page) = Bundle().apply {
        page.save(this)
        putInt(STATE_SCROLL, page.view.scrollY)
    }

    override fun onResume() {
        super.onResume()
        for (d in downloads) d.listener = downloadListener
        FileWork.listener = fileListener
        runCatching {
            contentResolver.registerContentObserver(Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD), false, keyboardObserver)
        }
        applyTheme(animate = false)
        preview.refresh()
        current().onShown()
    }

    override fun onStop() {
        matchLaunchScreen()
        super.onStop()
    }

    override fun onPause() {
        // What can no longer be undone from here is done for good.
        hideMessage()
        current().onPaused()
        // The next instance may already have registered its own.
        for (d in downloads) if (d.listener === downloadListener) d.listener = null
        if (FileWork.listener === fileListener) FileWork.listener = null
        contentResolver.unregisterContentObserver(keyboardObserver)
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        current().onFocus(hasFocus)
        // The system's keyboard picker is a dialog: closing it does not resume this activity.
        if (hasFocus) refresh()
    }

    override fun dispatchKeyEvent(event: KeyEvent) = current().onKey(event) || super.dispatchKeyEvent(event)

    override fun dispatchGenericMotionEvent(event: MotionEvent) = current().onPad(event) || super.dispatchGenericMotionEvent(event)

    override fun onDestroy() {
        recolor?.cancel()
        main.removeCallbacksAndMessages(null)
        io.execute { if (engineUsed) engine.close() }
        io.shutdown()
        super.onDestroy()
    }

    // ---- Navigation ----

    private fun current(): Page = stack.last().page!!

    internal fun isShowing(page: Page) = stack.lastOrNull()?.page === page

    /** Re-reads the settings on the visible page. */
    internal fun refresh() {
        if (!isDestroyed) current().refresh()
    }

    internal fun open(route: Route, arg: String? = null) {
        val from = current()
        closeKeyboard()
        from.onHidden()
        stack.add(Entry(route, arg))
        show(animate = true, from = from, forward = true)
        current().onShown()
    }

    /** Leaves the current page, or something on it; false on the main one. */
    internal fun back(): Boolean {
        if (current().onBack()) return true
        if (stack.size < 2) return false
        closeKeyboard()
        val from = stack.removeAt(stack.lastIndex).page!!
        from.onHidden()
        show(animate = true, from = from)
        current().onShown()
        return true
    }

    private fun show(animate: Boolean, from: Page? = null, forward: Boolean = false) {
        val entry = stack.last()
        val page = entry.page ?: Page.create(this, entry.route, entry.arg).also { page ->
            entry.page = page
            entry.state?.let { state ->
                page.restore(state)
                page.view.post { page.view.scrollTo(0, state.getInt(STATE_SCROLL)) }
            }
            entry.state = null
        }
        page.kit.repaint(palette)
        title = page.title
        hideMessage()

        val moves = from != null && animate && motionAllowed()
        // A page called back while it was leaving carries on from there.
        val returning = page.view.parent != null
        shell.pane = page.pane
        shell.horizon = page.horizon
        fadeBack(stack.size > 1, moves)
        page.view.onScrolled = { if (isShowing(page)) shell.scrolled(page.view.scrollY) }
        from?.onLeave()
        page.onEnter(moves)
        stage.look(page.crop, moves)
        // Only a keyboard shown whole says anything a screen reader user cannot hear from the settings.
        preview.importantForAccessibility = if (page.pane == Pane.ABOVE) View.IMPORTANT_FOR_ACCESSIBILITY_YES else View.IMPORTANT_FOR_ACCESSIBILITY_NO
        main.removeCallbacks(clearAway)
        for (parent in listOf(shell.pages, shell.slot, quay.slot)) for (i in parent.childCount - 1 downTo 0) {
            val v = parent.getChildAt(i)
            if (!page.owns(v) && (!moves || from?.owns(v) != true)) {
                v.animate().cancel()
                parent.removeViewAt(i)
            }
        }
        from?.view?.takesTouches = false
        main.removeCallbacks(takeTouches)
        page.view.takesTouches = !moves
        backTakesTouches = !moves || !forward
        if (moves) main.postDelayed(takeTouches, SettingsShell.USABLE_AFTER_MS)
        shell.pages.show(page.view)
        page.slot?.let { if (it.parent == null) shell.slot.addView(it) }
        page.dock?.let { if (it.parent == null) quay.slot.addView(it) }
        page.view.requestFocus()
        page.view.onScrolled()
        for (v in page.fading) {
            v.animate().cancel()
            if (!moves) v.alpha = 1f else {
                // The new page appears as the picture comes to rest. On a layer, so that a frame of a
                // fade draws one picture and not the page.
                if (!returning) v.alpha = 0f
                v.animate().alpha(1f).setStartDelay(SettingsShell.FADE_IN_AFTER_MS).setDuration(SettingsShell.FADE_IN_MS).withLayer()
            }
        }
        if (moves) {
            // The old one is gone before the picture has moved far.
            for (v in from!!.fading) {
                v.animate().cancel()
                v.animate().alpha(0f).setStartDelay(0).setDuration(SettingsShell.FADE_OUT_MS).withLayer()
            }
            main.postDelayed(clearAway, from.leavesFor)
        }
        handleBackOnMain(stack.size > 1)
    }

    /** Takes away what has left. */
    private val clearAway = Runnable {
        val page = current()
        for (parent in listOf(shell.pages, shell.slot, quay.slot)) for (i in parent.childCount - 1 downTo 0) {
            if (!page.owns(parent.getChildAt(i))) parent.removeViewAt(i)
        }
    }

    private fun Page.owns(v: View) = v === view || v === slot || v === dock

    private fun fadeBack(show: Boolean, animate: Boolean) {
        val back = shell.back
        back.animate().cancel()
        val appears = show && back.visibility != View.VISIBLE
        back.visibility = if (show) View.VISIBLE else View.GONE
        back.alpha = 1f
        if (appears && animate) {
            back.alpha = 0f
            back.animate().alpha(1f).setDuration(SettingsShell.FADE_IN_MS)
        }
    }

    private val takeTouches = Runnable {
        current().view.takesTouches = true
        backTakesTouches = true
    }

    /** The page on screen wants its crop, or the room for it, in another place. */
    internal fun reframe(page: Page) {
        if (!isShowing(page) || shell.horizon == page.horizon) return
        shell.horizon = page.horizon
        shell.requestLayout()
        page.resizePicture()
        stage.look(page.crop, motionAllowed(), KeyStage.HOP_MS)
    }

    /** Height of the picture above the first line of a page that scrolls with it. */
    internal fun headroom() = shell.headroom

    private fun motionAllowed() = Kit.motionAllowed

    /** Registered only while there is a page to go back to, so that leaving the app stays predictive. */
    private fun handleBackOnMain(needed: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val old = backCallback
        if (needed && old == null) {
            backCallback = OnBackInvokedCallback { back() }.also {
                onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, it)
            }
        } else if (!needed && old != null) {
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(old)
            backCallback = null
        }
    }

    @SuppressLint("GestureBackNavigation")
    @Deprecated("Still how Android 12 and older report Back")
    override fun onBackPressed() {
        @Suppress("DEPRECATION")
        if (!back()) super.onBackPressed()
    }

    // ---- Theme ----

    /** Recolours everything on screen to the chosen theme. */
    internal fun applyTheme(animate: Boolean) {
        val target = Palette.of(FluxThemes.resolve(this, prefs.themeId))
        if (target.theme == palette.theme && recolor == null) return
        recolor?.cancel()
        recolor = null
        if (!animate || !motionAllowed()) {
            paint(target)
            preview.refresh()
            return
        }
        val start = palette
        recolor = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 240
            addUpdateListener {
                val t = it.animatedValue as Float
                paint(Palette.mix(start, target, t))
                if (t >= 1f) {
                    recolor = null
                    preview.refresh()
                }
            }
            start()
        }
    }

    /** The launch screen of the next start should not flash the opposite brightness. */
    private fun matchLaunchScreen() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        runCatching {
            splashScreen.setSplashScreenTheme(if (palette.isLight) android.R.style.Theme_DeviceDefault_Light_NoActionBar else Resources.ID_NULL)
        }
    }

    private fun paint(p: Palette) {
        palette = p
        kit.repaint(p)
        current().kit.repaint(p)
        preview.paint(p.theme)
    }

    // ---- Setup ----

    private val inputMethods get() = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager

    internal fun setupState(): SetupState {
        val imm = inputMethods
        if (imm.enabledInputMethodList.none { it.packageName == packageName }) return SetupState.OFF
        val current = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) imm.currentInputMethodInfo?.packageName else null
        val inUse = current ?: Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)?.substringBefore('/')
        return if (inUse == packageName) SetupState.READY else SetupState.NOT_CURRENT
    }

    internal fun openKeyboardList() {
        runCatching { startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) }
            .onFailure { showMessage("Turn on FluxKey in the system settings, under keyboards.") }
    }

    internal fun pickKeyboard() = inputMethods.showInputMethodPicker()

    internal fun openKeyboardFor(field: View) {
        field.requestFocus()
        // The window accepts the request only once the field has been laid out.
        field.post { inputMethods.showSoftInput(field, 0) }
    }

    private fun closeKeyboard() {
        inputMethods.hideSoftInputFromWindow(shell.windowToken, 0)
    }

    // ---- Learned words ----

    /** Reads the newest words, including what the keyboard has not saved yet. */
    internal fun loadWords(then: (BrainInspectorData) -> Unit) = background(
        job = {
            engineUsed = true
            val load = words.load()
            engine.brainInspector() to load
        },
        then = { (data, load) ->
            then(data)
            if (load != lastLoad) when (load) {
                BrainLoad.RECOVERED -> showMessage("Your saved words were damaged. These are from the time before.")
                BrainLoad.DAMAGED -> showMessage("Your saved words were damaged and could not be read.")
                BrainLoad.FAILED -> showMessage("Your words could not be read.")
                BrainLoad.LOADED, BrainLoad.NO_FILE -> {}
            }
            lastLoad = load
        },
    )

    internal fun editWords(change: (NativeEngine) -> Unit, then: (BrainInspectorData, saved: Boolean) -> Unit) = background(
        job = {
            engineUsed = true
            val saved = words.update { change(engine) }
            engine.brainInspector() to saved
        },
        then = { (data, saved) -> then(data, saved) },
    )

    /** Runs [job] off the main thread and hands its result to [then] if the settings are still open. */
    internal fun <T> background(job: () -> T, then: (T) -> Unit) {
        io.execute {
            val result = job()
            runOnUiThread { if (!isDestroyed) then(result) }
        }
    }

    // ---- Files ----

    internal fun modelFile(): File? = ModelFile.installed(prefs)

    internal fun removeModel() {
        prefs.ggufModelPath = ""
        // The keyboard may be loading it right now, and that takes a while.
        val app = applicationContext
        io.execute { ModelFile.deleteUnused(app) }
        FileWork.importStatus = ""
        ModelDownloader.clearError()
    }

    internal fun removeVoice() {
        VoiceDownloader.clearError()
        // The keyboard may be loading it right now, and that takes a while.
        background({ VoiceModel.remove(applicationContext) }) { refresh() }
    }

    internal fun pickModel() = openDocument(REQ_IMPORT_MODEL)
    internal fun pickImport() = openDocument(REQ_IMPORT_BACKUP)

    internal fun pickExport() = createDocument(REQ_EXPORT_BACKUP)
    internal fun pickAutoBackup() = createDocument(REQ_AUTO_BACKUP)

    private fun createDocument(request: Int) = pick(
        Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, "fluxkey-backup.zip")
        },
        request,
    )

    internal fun pickReport() = pick(
        Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/plain"
            putExtra(Intent.EXTRA_TITLE, "fluxkey-crash.txt")
        },
        REQ_CRASH_REPORT,
    )

    internal fun pickRecording() = pick(
        Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/plain"
            putExtra(Intent.EXTRA_TITLE, "fluxkey-keys.txt")
        },
        REQ_RECORDING,
    )

    /** Tells [then] whether there is a crash to report. */
    internal fun lookForCrash(then: (Boolean) -> Unit) = background({ CrashReport.isDue(applicationContext) }, then)

    private fun openDocument(request: Int) = pick(
        Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        },
        request,
    )

    private fun pick(intent: Intent, request: Int) {
        runCatching {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, request)
        }.onFailure { showMessage("There is no app to choose files with.") }
    }

    internal fun openLink(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }.onFailure { showMessage(url) }
    }

    @Deprecated("The replacement is not part of the framework")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_EXPORT_BACKUP -> FileWork.export(this, uri, io)
            REQ_IMPORT_BACKUP -> FileWork.import(this, uri, io)
            REQ_IMPORT_MODEL -> FileWork.importModel(this, uri, io)
            REQ_CRASH_REPORT -> FileWork.saveReport(this, uri, io)
            REQ_RECORDING -> background({ Recorder.export(applicationContext, uri) }) {
                showMessage(if (it) "Recording saved" else "The file could not be written.")
            }
            REQ_AUTO_BACKUP -> {
                if (!AutoBackup.choose(this, uri)) showMessage("FluxKey may not keep a file there. Choose another place.")
                refresh()
            }
        }
    }

    // ---- Message bar ----

    private val hideMessageLater = Runnable { hideMessage() }
    private var onMessageGone: (() -> Unit)? = null

    /** Says something the screen does not already show. */
    internal fun showMessage(text: String) = showMessage(text, null) {}

    /** [onGone] runs once the message has left without its [action] being used. */
    internal fun showMessage(text: String, action: String?, onGone: (() -> Unit)? = null, onAction: () -> Unit) {
        hideMessage()
        onMessageGone = onGone
        val bar = MessageBar(Kit(this, palette), text, action, current().dock?.let { if (stage.beside) null else it.height } ?: shell.messageInset) {
            onMessageGone = null
            hideMessage()
            onAction()
        }
        shell.message.addView(bar)
        val a11y = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val flags = AccessibilityManager.FLAG_CONTENT_TEXT or (if (action != null) AccessibilityManager.FLAG_CONTENT_CONTROLS else 0)
        main.postDelayed(hideMessageLater, a11y.getRecommendedTimeoutMillis(6000, flags).toLong())
    }

    internal fun hideMessage() {
        main.removeCallbacks(hideMessageLater)
        shell.message.removeAllViews()
        onMessageGone?.let {
            onMessageGone = null
            it()
        }
    }

    companion object {
        private const val ACTION_VOICE = "dev.fluxkey.ime.VOICE"

        /** From outside the settings. */
        fun showVoice(context: Context) {
            val intent = Intent(ACTION_VOICE, null, context, SettingsActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            runCatching { context.startActivity(intent) }
        }

        private const val REQ_EXPORT_BACKUP = 101
        private const val REQ_IMPORT_BACKUP = 102
        private const val REQ_IMPORT_MODEL = 103
        private const val REQ_CRASH_REPORT = 104
        private const val REQ_AUTO_BACKUP = 105
        private const val REQ_RECORDING = 106
        private const val STATE_ROUTES = "routes"
        private const val STATE_ARGS = "args"
        private const val STATE_PAGE = "page"
        private const val STATE_SCROLL = "scroll"

        internal fun edgeToEdge(window: Window) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(false)
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            }
            @Suppress("DEPRECATION")
            window.statusBarColor = 0
            @Suppress("DEPRECATION")
            window.navigationBarColor = 0
            window.decorView.isForceDarkAllowed = false
        }

        internal fun paintWindow(window: Window, p: Palette) {
            window.setBackgroundDrawable(ColorDrawable(p.background))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                window.insetsController?.setSystemBarsAppearance(if (p.isLight) light else 0, light)
            } else {
                @Suppress("DEPRECATION")
                val light = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                @Suppress("DEPRECATION")
                window.decorView.run { systemUiVisibility = if (p.isLight) systemUiVisibility or light else systemUiVisibility and light.inv() }
            }
        }
    }
}

/**
 * A sentence and at most one action, in inverted colours. It lies on the page colour from side to side,
 * so that nothing of the row underneath looks out around it.
 */
private class MessageBar(kit: Kit, text: String, action: String?, below: Int, onAction: () -> Unit) : FrameLayout(kit.context) {
    init {
        kit.painted { setBackgroundColor(it.background) }
        val bar = LinearLayout(context)
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.minimumHeight = kit.dp(Kit.BAR)
        bar.accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        bar.addView(kit.text(16f, color = Palette::background).apply {
            this.text = text
            setPadding(kit.dp(16), kit.dp(12), kit.dp(16), kit.dp(12))
        }, LinearLayout.LayoutParams(0, Kit.WRAP, 1f))
        if (action != null) {
            bar.addView(kit.textButton(action, onAction).apply { kit.painted { setTextColor(it.background) } })
        }
        kit.painted { bar.background = kit.rounded(it.text, Kit.KEY) }
        // As wide as the column of the page.
        val column = Column(context, kit.dp(SettingsShell.MAX_CONTENT_DP))
        column.addView(bar, LinearLayout.LayoutParams(Kit.MATCH, Kit.WRAP).apply {
            setMargins(kit.dp(Kit.INSET), kit.dp(12), kit.dp(Kit.INSET), kit.dp(12) + below)
        })
        addView(column)
    }

    /** What it covers cannot be touched either. */
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent) = true
}
