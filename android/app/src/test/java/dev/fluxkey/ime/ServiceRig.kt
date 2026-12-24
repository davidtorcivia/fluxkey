package dev.fluxkey.ime

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.inputmethod.EditorInfo
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.lang.reflect.Proxy
import java.time.Duration

/** The real service with the real engine in it, and an editor to type into. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
abstract class ServiceRig {
    /** The kind of [FakeEditor] to type into. */
    protected open val queued get() = false
    protected val app: Application = RuntimeEnvironment.getApplication()
    private lateinit var controller: ServiceController<FluxKeyImeService>
    protected lateinit var ime: FluxKeyImeService
    protected lateinit var kv: KeyboardCanvasView
    protected lateinit var ed: FakeEditor
    private var destroyed = false
    protected val keyCenters = HashMap<Char, Pair<Float, Float>>()
    protected val brainFile get() = File(app.filesDir, "brain.flb")

    @Before fun setUp() {
        needEngine()
        // The process-wide store outlives a test, its directory does not.
        BrainStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        startService()
    }

    @After fun tearDown() {
        if (::controller.isInitialized && !destroyed) stopService()
    }

    protected fun stopService() {
        controller.destroy()
        destroyed = true
    }

    protected fun startClean() {
        stopService()
        app.filesDir.listFiles()!!.forEach { it.deleteRecursively() }
        setUp()
    }

    protected open fun startService(hasView: Boolean = true) {
        destroyed = false
        controller = Robolectric.buildService(FluxKeyImeService::class.java).create()
        ime = controller.get()
        if (hasView) {
            kv = ime.onCreateInputView() as KeyboardCanvasView
            layOut(kv)
        }
        // The same view again, to learn where its keys are.
        val recorder = Proxy.newProxyInstance(
            KeyboardListener::class.java.classLoader, arrayOf(KeyboardListener::class.java),
        ) { _, method, args ->
            if (method.name == "onLetterLayoutChanged") {
                val rects = args[1] as FloatArray
                (args[0] as String).forEachIndexed { i, c -> keyCenters[c.lowercaseChar()] = rects[i * 4] to rects[i * 4 + 1] }
            }
            null
        } as KeyboardListener
        layOut(KeyboardCanvasView(app, FluxPrefs(app), recorder))
        settle()
        if (engine.stats().lexiconWords < 1000) {
            // Not every way of running unit tests packages the app's assets.
            val assets = File(System.getProperty("fluxkey.assets") ?: "src/main/assets")
            assertTrue(engine.loadLexicon(File(assets, "lexicon.flx").readBytes()) > 0)
            assertTrue(engine.loadNgram(File(assets, "ngram.fln").readBytes()))
        }
    }

    protected val engine: NativeEngine
        get() = FluxKeyImeService::class.java.getDeclaredField("engine").apply { isAccessible = true }.get(ime) as NativeEngine

    protected val model: LanguageModel
        get() = FluxKeyImeService::class.java.getDeclaredField("model").apply { isAccessible = true }.get(ime) as LanguageModel

    protected fun layOut(view: View) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.AT_MOST),
        )
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
    }

    /** Waits for the service's background thread. */
    protected fun settle() {
        val f = FluxKeyImeService::class.java.getDeclaredField("ioExecutor").apply { isAccessible = true }
        runCatching { (f.get(ime) as java.util.concurrent.ExecutorService).submit {}.get() }
        runCatching { modelThread(model).submit {}.get() }
        shadowOf(Looper.getMainLooper()).idle()
    }

    protected fun open(type: Int = TEXT, text: String = "", id: Int = 1, pkg: String = "com.example.app") =
        open(field(type, pkg).apply { fieldId = id }, text)

    protected fun open(info: EditorInfo, text: String = "") {
        ed = FakeEditor(app, text, queued)
        info.initialSelStart = ed.selStart
        info.initialSelEnd = ed.selEnd
        ime.onCreateInputMethodInterface().startInput(ed.ic, info)
        ime.onStartInputView(info, false)
        settle()
        later(1000)
    }

    protected fun later(ms: Long) = ShadowSystemClock.advanceBy(Duration.ofMillis(ms))

    // What the user does. A subclass can do the same in another way.

    protected open fun letter(c: Char) {
        val (x, y) = keyCenters.getValue(c)
        later(120)
        ime.onLetterTap(x, y, SystemClock.uptimeMillis(), 60f, 50f, 0f, c)
        later(5)
    }

    protected open fun capital(c: Char) {
        if (shiftMode == ShiftMode.LOWER) shift()
        letter(c)
    }

    protected open fun symbol(text: String) = ime.onSymbolTap(text)

    protected open fun space() {
        later(120)
        ime.onSpaceTap(SystemClock.uptimeMillis())
    }

    protected open fun enter() = ime.onEnterTap()
    protected open fun backspace() = ime.onBackspaceTap()
    protected open fun shift() = ime.onShiftTap()
    protected open fun capsLock() = ime.onShiftDoubleTap()
    protected open fun deleteWord() = ime.onSwipeLeftDeleteWord()
    protected open fun cycle() = ime.onSwipeDownCycle()
    protected open fun undo() = ime.onSwipeUpUndoOrLearn(null)

    protected open fun type(s: String) {
        for (c in s) when (c) {
            ' ' -> space()
            '\n' -> enter()
            in 'a'..'z' -> letter(c)
            in 'A'..'Z' -> capital(c.lowercaseChar())
            else -> symbol(c.toString())
        }
    }

    /** Runs [edit] and reports the resulting selection to the keyboard [delay] ms later. */
    protected fun report(delay: Long = 5, edit: () -> Unit) {
        val (s, e) = ed.selStart to ed.selEnd
        edit()
        later(delay)
        ime.onUpdateSelection(s, e, ed.selStart, ed.selEnd, ed.composingStart, ed.composingEnd)
    }

    protected open val shiftMode: ShiftMode get() = kv.shiftMode

    /** Everything the HUD pill shows right now. */
    protected fun hud(): String = listOf("primary", "alt").joinToString(" | ") { name ->
        GhostHud::class.java.getDeclaredField(name).apply { isAccessible = true }.get(kv.hud) as String
    }
}
