package dev.fluxkey.ime

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder
import org.robolectric.shadows.ShadowProcess
import org.robolectric.util.ReflectionHelpers
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Duration
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executor

/** Needs the host build of `libfluxkey`, see [FluxKeyImeServiceTest]. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
class CrashGuardTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val sdk = Build.VERSION.SDK_INT
    private var service: ServiceController<FluxKeyImeService>? = null
    private val brainFile = File(app.filesDir, "brain.flb")

    /** The newest crash happened just now, as it does when the next process looks for it. */
    private var clock = System.currentTimeMillis() - 100_000

    @Before fun setUp() {
        try {
            NativeEngine().close()
        } catch (e: LinkageError) {
            assumeNoException("libfluxkey is not built for this machine", e)
        }
        BrainStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        updatedAt(1000L)
        newProcess()
    }

    @After fun tearDown() {
        setSdk(sdk)
        service?.destroy()
        newProcess()
    }

    private fun setSdk(level: Int) = ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", level)

    private fun updatedAt(time: Long) {
        shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).lastUpdateTime = time
    }

    private var pid = 100

    private fun ended(reason: Int, status: Int = 0, after: Long = 1000, sameProcess: Boolean = false) {
        clock += after
        if (!sameProcess) pid++
        shadowOf(app.getSystemService(ActivityManager::class.java)).addApplicationExitInfo(
            ApplicationExitInfoBuilder.newBuilder().setReason(reason).setStatus(status).setTimestamp(clock).setPid(pid)
                .setProcessName(app.packageName).build(),
        )
    }

    /** Forgets what only the memory of a process knows. */
    private fun newProcess() {
        for (name in listOf("openings", "trials")) {
            val unfinished = CrashGuard::class.java.getDeclaredField(name).apply { isAccessible = true }.get(CrashGuard)
            unfinished.javaClass.getDeclaredField("counted").apply { isAccessible = true }.set(unfinished, false)
        }
        for (name in listOf("basic", "shown")) {
            CrashGuard::class.java.getDeclaredField(name).apply { isAccessible = true }.set(CrashGuard, false)
        }
        CrashReport::class.java.getDeclaredField("panicsSeen").apply { isAccessible = true }.set(CrashReport, 0)
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** The keyboard opens in a new process, and that ends with [reason] before it is in use. */
    private fun opensAndDies(reason: Int = NATIVE) {
        newProcess()
        CrashGuard.onKeyboardCreated(app)
        CrashGuard.onKeyboardShown(app)
        ended(reason)
    }

    private fun opens(): Int {
        clock = maxOf(clock, System.currentTimeMillis())
        newProcess()
        CrashGuard.onKeyboardCreated(app)
        CrashGuard.onKeyboardShown(app)
        return CrashGuard.level(app)
    }

    private fun install() {
        val from = ModelFile.temporary(app, "test")
        TINY_MODEL.copyTo(from, overwrite = true)
        assertTrue(ModelFile.install(app, from))
    }

    // ---- The model ----

    @Test fun `two crashes turn the model off until the app is updated`() {
        assertTrue(CrashGuard.modelAllowed(app))
        for (other in listOf(ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_ANR)) {
            repeat(3) { ended(other) }
        }
        repeat(3) { ended(ApplicationExitInfo.REASON_SIGNALED, status = 9) }
        ended(NATIVE)
        assertTrue("one crash", CrashGuard.modelAllowed(app))
        ended(KOTLIN)
        assertFalse(CrashGuard.modelAllowed(app))
        newProcess()
        assertFalse("remembered", CrashGuard.modelAllowed(app))
        updatedAt(System.currentTimeMillis())
        assertTrue("another version", CrashGuard.modelAllowed(app))
        assertEquals(CrashGuard.NORMAL, CrashGuard.level(app))
    }

    @Test fun `crashes far apart or of the version before mean nothing`() {
        clock -= 3 * HOUR
        repeat(3) { ended(NATIVE, after = 20 * 60_000L) }
        assertTrue(CrashGuard.modelAllowed(app))
        repeat(2) { ended(NATIVE) }
        updatedAt(clock + 1)
        assertTrue(CrashGuard.modelAllowed(app))
    }

    @Test fun `a crash the system only knows the signal of counts`() {
        ended(NATIVE)
        ended(NATIVE, status = 11, sameProcess = true)
        assertTrue("one crash, listed twice", CrashGuard.modelAllowed(app))
        ended(ApplicationExitInfo.REASON_SIGNALED, status = 11)
        assertFalse(CrashGuard.modelAllowed(app))
    }

    @Test fun `try again forgets the crashes so far and no others`() {
        repeat(2) { ended(NATIVE) }
        assertFalse(CrashGuard.modelAllowed(app))
        CrashGuard.tryAgain(app)
        assertTrue(CrashGuard.modelAllowed(app))
        clock = System.currentTimeMillis() + 10
        repeat(2) { ended(NATIVE) }
        assertFalse(CrashGuard.modelAllowed(app))
    }

    @Test fun `the settings do not try a model either`() {
        repeat(2) { ended(NATIVE) }
        val uri = Uri.parse("content://docs/model")
        shadowOf(app.contentResolver).registerInputStream(uri, TINY_MODEL.inputStream())
        FileWork.importModel(app, uri, Executor { it.run() })
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(FileWork.importStatus, "off after a crash" in FileWork.importStatus)
        FileWork.importStatus = ""
        assertNull(ModelFile.installed(FluxPrefs(app)))
        CrashGuard.tryAgain(app)
        install()
        assertNotNull(ModelFile.installed(FluxPrefs(app)))
    }

    // ---- Dictation ----

    /** A process of its own dictates and ends with [reason], or does not end if that is null. */
    private fun dictates(reason: Int? = NATIVE) {
        // What happens after this one has a later time.
        Thread.sleep(5)
        opens()
        ShadowProcess.setPid(pid + 1)
        CrashGuard.onSpeechBusy(app)
        CrashGuard.onKeyboardUsed(app)
        if (reason != null) {
            ended(reason, after = 0)
            CrashGuard.onKeyboardDestroyed(app)
        } else {
            CrashGuard.onSpeechIdle(app)
        }
        ShadowProcess.setPid(1)
    }

    @Test fun `two crashes while dictating turn that off and nothing else`() {
        install()
        assertTrue(CrashGuard.speechAllowed(app))
        dictates()
        assertTrue("one crash", CrashGuard.speechAllowed(app))
        dictates(null)
        dictates()
        assertFalse(CrashGuard.speechAllowed(app))
        assertTrue(CrashGuard.modelAllowed(app))
        assertEquals(CrashGuard.NORMAL, opens())
        assertNull(CrashGuard.notice(app))
        newProcess()
        assertFalse("remembered", CrashGuard.speechAllowed(app))
        CrashGuard.trySpeechAgain(app)
        assertTrue(CrashGuard.speechAllowed(app))
        dictates()
        assertTrue("one crash", CrashGuard.speechAllowed(app))
        dictates()
        assertFalse(CrashGuard.speechAllowed(app))
        updatedAt(System.currentTimeMillis())
        assertTrue("another version", CrashGuard.speechAllowed(app))
        assertTrue(CrashGuard.modelAllowed(app))
    }

    @Test fun `a dictation the system ended was no crash, and a crash without one is no dictation's`() {
        repeat(4) { dictates(ApplicationExitInfo.REASON_LOW_MEMORY) }
        dictates()
        repeat(2) {
            dictates(null)
            ended(NATIVE)
        }
        assertTrue(CrashGuard.speechAllowed(app))
        assertFalse(CrashGuard.modelAllowed(app))
    }

    @Test fun `Android 10 only knows that the dictations did not end`() {
        setSdk(29)
        repeat(3) { dictates(null) }
        dictates()
        assertTrue(CrashGuard.speechAllowed(app))
        dictates()
        assertFalse(CrashGuard.speechAllowed(app))
        assertEquals(CrashGuard.NORMAL, opens())
    }

    // ---- Opening ----

    @Test fun `if it still dies without the model the defaults are next`() {
        install()
        opensAndDies()
        assertEquals(CrashGuard.NORMAL, opens())
        ended(NATIVE)
        assertEquals(CrashGuard.NO_MODEL, opens())
        assertFalse(CrashGuard.basic)
        ended(NATIVE)
        assertEquals(CrashGuard.NO_MODEL, opens())
        ended(NATIVE)
        assertEquals(CrashGuard.BASIC, opens())
        assertTrue(CrashGuard.basic)
        assertEquals("and it stays", CrashGuard.BASIC, opens())
    }

    @Test fun `exceptions are not the fault of the model`() {
        install()
        repeat(2) { opensAndDies(KOTLIN) }
        assertEquals(CrashGuard.BASIC, opens())
    }

    @Test fun `exceptions do not turn the model off`() {
        repeat(2) { ended(KOTLIN) }
        install()
        assertTrue(CrashGuard.modelAllowed(app))
    }

    @Test fun `crashes in the settings are not those of the keyboard`() {
        repeat(3) {
            newProcess()
            CrashGuard.onKeyboardCreated(app)
            CrashGuard.onKeyboardLoaded(app)
            ended(KOTLIN)
        }
        assertEquals(CrashGuard.NORMAL, opens())
        // While its view is made, they are.
        repeat(2) {
            newProcess()
            CrashGuard.onKeyboardCreated(app)
            CrashGuard.onKeyboardLoaded(app)
            CrashGuard.onKeyboardOpening(app)
            ended(KOTLIN)
        }
        assertEquals(CrashGuard.BASIC, opens())
    }

    @Test fun `crashes before the keyboard last opened well mean nothing`() {
        repeat(2) { opensAndDies(KOTLIN) }
        // Not in a new version, and without the consequences.
        val openings = File(app.filesDir, "unfinished_opening")
        openings.delete()
        newProcess()
        CrashGuard.onKeyboardCreated(app)
        CrashGuard.onKeyboardShown(app)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        repeat(2) { opensAndDies(ApplicationExitInfo.REASON_LOW_MEMORY) }
        assertEquals(CrashGuard.NORMAL, opens())
    }

    @Test fun `a keyboard that is in use has opened`() {
        repeat(2) {
            newProcess()
            CrashGuard.onKeyboardCreated(app)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofHours(1))
            CrashGuard.onKeyboardShown(app)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
            ended(NATIVE)
        }
        assertEquals(CrashGuard.NORMAL, opens())
    }

    @Test fun `an early end that was no crash means nothing`() {
        repeat(5) { opensAndDies(ApplicationExitInfo.REASON_LOW_MEMORY) }
        assertEquals(CrashGuard.NORMAL, opens())
        // Another keyboard was chosen at once, which says nothing about the ones before.
        newProcess()
        app.filesDir.listFiles()!!.forEach { it.deleteRecursively() }
        opensAndDies(KOTLIN)
        opens()
        CrashGuard.onKeyboardDestroyed(app)
        opensAndDies(KOTLIN)
        assertEquals(CrashGuard.BASIC, opens())
    }

    @Test fun `Android 10 says nothing, so unfinished openings and trials count by themselves`() {
        setSdk(29)
        repeat(4) {
            newProcess()
            CrashGuard.onKeyboardCreated(app)
        }
        assertEquals("never shown", CrashGuard.NORMAL, opens())
        repeat(1) { opens() }
        assertEquals(CrashGuard.BASIC, opens())
        CrashGuard.tryAgain(app)
        repeat(2) {
            newProcess()
            assertTrue(CrashGuard.modelAllowed(app))
            // What a process that dies in the trial leaves behind.
            File(app.filesDir, "unfinished_model_trial").appendBytes(ByteArray(1))
        }
        assertFalse(CrashGuard.modelAllowed(app))
        CrashGuard.tryAgain(app)
        repeat(3) { install() }
        assertEquals(CrashGuard.NORMAL, CrashGuard.level(app))
    }

    @Test fun `a guard that fails changes nothing`() {
        File(app.filesDir, "unfinished_opening/x").mkdirs()
        repeat(3) { ended(NATIVE) }
        shadowOf(app.packageManager).removePackage(app.packageName)
        assertEquals(CrashGuard.NORMAL, opens())
        assertTrue(CrashGuard.modelAllowed(app))
        assertNull(CrashGuard.notice(app))
        CrashGuard.tryAgain(app)
        CrashGuard.onKeyboardDestroyed(app)
        assertTrue("Android" in CrashReport.text(app))
    }

    // ---- The keyboard itself ----

    private fun field(of: Any, name: String): Any? = of.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(of)

    private fun startKeyboard(): FluxKeyImeService {
        newProcess()
        service = Robolectric.buildService(FluxKeyImeService::class.java).create()
        val ime = service!!.get()
        val view = ime.onCreateInputView()
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.AT_MOST))
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        show(ime)
        return ime
    }

    private fun show(ime: FluxKeyImeService) {
        val info = EditorInfo().apply {
            packageName = "com.example.app"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        ime.onCreateInputMethodInterface().startInput(FakeEditor(app, "").ic, info)
        ime.onStartInputView(info, false)
        settle(ime)
    }

    private fun settle(ime: FluxKeyImeService) {
        (field(ime, "ioExecutor") as ExecutorService).submit {}.get()
        modelThread(field(ime, "model") as LanguageModel).submit {}.get()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun stopKeyboard() {
        service?.destroy()
        service = null
    }

    private fun engineOf(ime: FluxKeyImeService) = field(ime, "engine") as NativeEngine
    private fun prefsOf(ime: FluxKeyImeService) = field(ime, "prefs") as FluxPrefs
    private fun hud(ime: FluxKeyImeService) = field((field(ime, "keyboardView") as KeyboardCanvasView).hud, "primary")

    @Test fun `the keyboard goes on without the model and says so once`() {
        install()
        var ime = startKeyboard()
        assertTrue(engineOf(ime).stats().neuralLoaded)
        assertEquals("", hud(ime))
        stopKeyboard()

        repeat(2) { ended(NATIVE) }
        ime = startKeyboard()
        assertFalse(engineOf(ime).stats().neuralLoaded)
        assertEquals("Language model off after a crash", hud(ime))
        assertFalse(FluxPrefs(app).modelBroken)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(7))
        show(ime)
        assertEquals("", hud(ime))

        // The process goes on, so this has to reach the keyboard that is running.
        CrashGuard.tryAgain(app)
        show(ime)
        assertTrue(engineOf(ime).stats().neuralLoaded)
        assertEquals("", hud(ime))
    }

    @Test fun `with basic settings nothing of the user is used or lost`() {
        FluxPrefs(app).run {
            keyboardHeightDp = 270
            themeId = 7
            putSnippet("omw", "on my way")
        }
        brainFile.writeBytes(NativeEngine().use { it.learnWord("Flibber"); it.saveBrain() })
        val words = brainFile.readBytes()
        repeat(2) { opensAndDies(KOTLIN) }

        val ime = startKeyboard()
        assertEquals("Basic settings after a crash", hud(ime))
        assertEquals(220, prefsOf(ime).keyboardHeightDp)
        assertEquals(0, prefsOf(ime).themeId)
        assertEquals(0, engineOf(ime).stats().learnedWords)
        assertNull(engineOf(ime).expandSnippet("omw"))
        engineOf(ime).learnWord("Quuxy")
        prefsOf(ime).themeId = 1
        ime.onFinishInputView(true)
        settle(ime)
        assertArrayEquals(words, brainFile.readBytes())
        assertEquals("the settings show what is saved", 7, FluxPrefs(app).themeId)

        CrashGuard.tryAgain(app)
        show(ime)
        assertEquals(270, prefsOf(ime).keyboardHeightDp)
        assertEquals(7, prefsOf(ime).themeId)
        assertEquals("on my way", engineOf(ime).expandSnippet("omw"))
        assertEquals(listOf("Flibber"), engineOf(ime).brainInspector().learned.map { it.word })
        stopKeyboard()
        assertEquals(listOf("Flibber"), NativeEngine().use { it.loadBrain(brainFile.readBytes()); it.brainInspector().learned.map { w -> w.word } })
    }

    // ---- The settings ----

    private fun settings(vararg path: String): SettingsActivity {
        installKeyboard(enabled = true, current = true)
        return Robolectric.buildActivity(SettingsActivity::class.java).setup().get().apply {
            settle()
            path.forEach(::tap)
        }
    }

    @Test fun `the model page offers to try again`() {
        install()
        assertNull(settings("Language model").find("Try again"))
        repeat(2) { ended(NATIVE) }
        assertFalse(CrashGuard.modelAllowed(app))
        val a = settings("Language model")
        assertTrue(a.shownText(), "Turned off because FluxKey crashed." in a.shownText())
        for (gone in listOf("Download again", "Import a .gguf file")) assertNull(gone, a.find(gone))
        a.tap("Try again")
        assertTrue(a.shownText(), "Installed" in a.shownText())
        assertNull(a.find("Try again"))
        assertNotNull(a.find("Download again"))
        assertTrue(CrashGuard.modelAllowed(app))
    }

    @Test fun `the main page gives the own settings back`() {
        assertNull(settings().find("Use my settings again"))
        repeat(2) { opensAndDies(KOTLIN) }
        opens()
        val a = settings()
        a.tap("Use my settings again")
        assertNull(a.find("Use my settings again"))
        assertFalse(CrashGuard.basic)
        assertEquals(CrashGuard.NORMAL, CrashGuard.level(app))
    }

    @Test fun `a report can be saved after a crash and only then`() {
        ended(ApplicationExitInfo.REASON_LOW_MEMORY)
        assertNull(settings().find("Save crash report"))
        ended(NATIVE)
        val a = settings()
        a.tap("Save crash report")
        assertEquals("fluxkey-crash.txt", shadowOf(a).nextStartedActivityForResult.intent.getStringExtra(Intent.EXTRA_TITLE))
        val uri = Uri.parse("content://docs/report")
        val out = ByteArrayOutputStream()
        shadowOf(app.contentResolver).registerOutputStream(uri, out)
        a.picked(104, uri)
        assertTrue(a.shownText(), "Crash report saved" in a.shownText())
        assertTrue(out.toString(), "native crash" in out.toString())
        assertNull("nothing new since", settings().find("Save crash report"))
        clock = System.currentTimeMillis() + 10
        ended(NATIVE)
        assertNotNull(settings().find("Save crash report"))
    }

    private companion object {
        const val NATIVE = ApplicationExitInfo.REASON_CRASH_NATIVE
        const val KOTLIN = ApplicationExitInfo.REASON_CRASH
        const val HOUR = 3600_000L
    }
}
