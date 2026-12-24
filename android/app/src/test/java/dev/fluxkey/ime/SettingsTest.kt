package dev.fluxkey.ime

import android.animation.ValueAnimator
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.SeekBar
import android.widget.Switch
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Needs the host build of `libfluxkey`, see [FluxKeyImeServiceTest]. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h914dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsTest {
    private val app = RuntimeEnvironment.getApplication()
    private val prefs = FluxPrefs(app)
    private lateinit var controller: ActivityController<SettingsActivity>
    private val a get() = controller.get()

    @Before fun setUp() {
        needEngine()
        BrainStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        installKeyboard(enabled = true, current = true)
    }

    @After fun tearDown() {
        setAnimatorScale(1f)
        if (::controller.isInitialized) controller.pause().stop().destroy()
    }

    /** What the system does for "Remove animations". */
    private fun setAnimatorScale(scale: Float) {
        ValueAnimator::class.java.getMethod("setDurationScale", Float::class.java).invoke(null, scale)
    }

    private fun start(vararg path: String) {
        controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        a.settle()
        path.forEach(a::tap)
    }

    private fun title() = a.title.toString()

    private fun fields() = a.shownViews().filterIsInstance<EditText>()

    private fun set(slider: String, value: Int) {
        val bar = a.find(slider) as SeekBar
        val args = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value.toFloat()) }
        assertTrue(bar.performAccessibilityAction(AccessibilityAction.ACTION_SET_PROGRESS.id, args))
        a.settle()
    }

    private fun showsPreview() = (a.find("Keyboard preview")?.parent as? View)?.isShown == true && a.preview.isShown

    // ---- Navigation ----

    @Test fun `every screen opens from the main one and goes back to it`() {
        haveKeys()
        start()
        for (name in listOf("Theme", "Size and layout", "Keys", "Typing", "Gestures", "Shortcuts", "Your words", "Language model", "Voice typing", "Backup")) {
            a.tap(name)
            assertEquals(name, title())
            a.tap("Back")
            assertEquals("FluxKey", title())
        }
        @Suppress("DEPRECATION")
        a.onBackPressed()
        assertTrue(a.isFinishing)
    }

    /** A window can be a strip: split screen, a free window, the largest display size. */
    @Test fun `every screen opens in any window, however small, with and without animations`() {
        val windows = listOf("w320dp-h470dp-mdpi", "w411dp-h180dp-xhdpi", "w411dp-h60dp-xhdpi", "w120dp-h700dp-xhdpi", "w800dp-h120dp-xhdpi", "w60dp-h60dp-xhdpi")
        for (window in windows) for (scale in listOf(1f, 0f)) {
            RuntimeEnvironment.setQualifiers(window)
            setAnimatorScale(scale)
            haveKeys()
            start()
            for (name in listOf("Theme", "Size and layout", "Keys", "Typing", "Gestures", "Shortcuts", "Your words", "Language model", "Voice typing", "Backup", "FluxKey")) {
                if (name != "FluxKey") a.tap(name) else @Suppress("DEPRECATION") a.onBackPressed()
                repeat(6) { shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS) }
                assertTrue("$name in $window: ${a.preview.scaleX}", a.preview.scaleX > 0f && a.preview.translationX.isFinite())
                if (name != "FluxKey" && name != "Backup") a.tap("Back")
            }
            controller.pause().stop().destroy()
        }
        start()
    }

    @Test fun `the open screen and what was typed survive a restart of the activity`() {
        start("Shortcuts", "Add")
        fields()[0].setText("brb")
        fields()[1].setText("Be right back")
        controller.recreate()
        a.settle()
        assertEquals("New shortcut", title())
        assertEquals(listOf("brb", "Be right back"), fields().map { it.text.toString() })
        a.tap("Back")
        assertEquals("Shortcuts", title())
        a.tap("Back")
        assertEquals("FluxKey", title())
    }

    @Test fun `calibration opens from typing`() {
        start("Typing", "Calibrate touch")
        assertEquals(CalibrationActivity::class.java.name, shadowOf(a).nextStartedActivity.component?.className)
    }

    // ---- Setup ----

    @Test fun `setup asks for one thing at a time and disappears`() {
        installKeyboard(enabled = false, current = false)
        start()
        assertNotNull(a.find("Turn on FluxKey"))
        assertNull(a.find("Switch to FluxKey"))
        a.tap("Turn on FluxKey")
        assertEquals(Settings.ACTION_INPUT_METHOD_SETTINGS, shadowOf(a).nextStartedActivity.action)

        controller.pause()
        installKeyboard(enabled = true, current = false)
        controller.resume()
        assertNull(a.find("Turn on FluxKey"))
        assertNotNull(a.find("Switch to FluxKey"))

        // The keyboard picker is a dialog: only the window focus changes.
        controller.windowFocusChanged(false)
        installKeyboard(enabled = true, current = true)
        controller.windowFocusChanged(true)
        assertNull(a.find("Switch to FluxKey"))
        assertEquals("Type here to try it", fields().single().hint.toString())
    }

    /** The picture gets smaller once there is nothing left to set up, and the list comes up with it. */
    @Test fun `once the keyboard is chosen the page is as if it had always been`() {
        fun top() = IntArray(2).also { a.find("Theme")!!.getLocationOnScreen(it) }[1]
        installKeyboard(enabled = true, current = true)
        start()
        val usual = top()
        controller.pause().stop().destroy()

        installKeyboard(enabled = true, current = false)
        start()
        assertTrue("${top()} is not below $usual", top() > usual)
        controller.windowFocusChanged(false)
        installKeyboard(enabled = true, current = true)
        controller.windowFocusChanged(true)
        a.settle()
        assertEquals(usual, top())
    }

    // ---- Preferences ----

    private fun putModel() = File(app.filesDir, "semantic_lm.gguf").apply {
        writeText("model")
        prefs.ggufModelPath = path
    }

    @Test fun `the next word is a setting only with a model`() {
        start("Typing")
        assertNull(a.find("Suggest the next word"))
        putModel()
        a.refresh()
        assertNotNull(a.find("Suggest the next word"))
    }

    @Test fun `each typing switch changes its own setting`() {
        putModel()
        start("Typing")
        val switches = mapOf<String, () -> Boolean>(
            "Show corrections above the keys" to { prefs.showGhostHud },
            "Suggest the next word" to { prefs.nextWordGhost },
            "Offer to paste what you copied" to { prefs.clipboardGhost },
            "Period after two spaces" to { prefs.doubleSpacePeriod },
            "Swipe up for numbers" to { prefs.quickFlickNumbers },
            "Vibration" to { prefs.hapticsEnabled },
            "Correct everywhere" to { prefs.correctEverywhere },
        )
        for ((name, read) in switches) {
            val before = switches.mapValues { it.value() }
            assertEquals(name, before[name], (a.find(name) as Switch).isChecked)
            a.tap(name)
            assertEquals(name, !before.getValue(name), read())
            assertEquals(name, before - name, switches.mapValues { it.value() } - name)
            a.tap(name)
            assertEquals(before, switches.mapValues { it.value() })
        }
    }

    @Test fun `what shares the strip above the keys is off with it`() {
        prefs.showGhostHud = false
        putModel()
        start("Typing")
        assertFalse(a.find("Suggest the next word")!!.isEnabled)
        assertFalse(a.find("Offer to paste what you copied")!!.isEnabled)
        a.tap("Show corrections above the keys")
        assertTrue(a.find("Suggest the next word")!!.isEnabled)
        assertTrue(a.find("Offer to paste what you copied")!!.isEnabled)
    }

    @Test fun `size and layout change the preview as they are set`() {
        start("Size and layout")
        assertTrue(showsPreview())
        val before = a.preview.height
        set("Height", 40)
        assertEquals(200, prefs.keyboardHeightDp)
        assertTrue(a.preview.height < before)
        set("Space below the keys", 40)
        assertEquals(40, prefs.bottomLiftDp)

        fun q() = a.preview.key { it.label == "q" }!!.rect.left
        val full = q()
        a.tap("Right hand")
        assertEquals(2, prefs.oneHandedMode)
        assertTrue(q() > full)
        a.tap("Left hand")
        assertEquals(1, prefs.oneHandedMode)
        a.tap("Full width")
        assertEquals(0, prefs.oneHandedMode)

        assertNotNull(a.preview.key { it.action == KeyAction.SPACE })
        a.tap("Three rows")
        assertTrue(prefs.minimal3Row)
        assertNull(a.preview.key { it.action == KeyAction.SPACE })
    }

    @Test fun `picking a theme recolours the page and the preview`() {
        prefs.themeId = 0
        start("Theme")
        val arctic = FluxThemes.byId(2)
        a.tap(themeLabel(2))
        assertEquals(2, prefs.themeId)
        assertEquals(arctic.bgColor, a.palette.background)
        assertEquals(arctic.bgColor, a.preview.keyboard.paints.theme.bgColor)
        assertTrue(a.find(themeLabel(2))!!.createAccessibilityNodeInfo().isChecked)
    }

    @Test fun `tap colour and animation are set on the theme screen`() {
        start("Theme")
        val violet = ColorPopPalettes.ALL.indices.last { ColorPopPalettes.byId(it).mode == ColorPopMode.SOLID }
        a.tap(ColorPopPalettes.byId(violet).name)
        assertEquals(violet, prefs.colorPopId)
        val before = prefs.keyAnimEnabled
        a.tap("Tap animation")
        assertEquals(!before, prefs.keyAnimEnabled)
    }

    @Test fun `the slider sets the swipe distance`() {
        start("Gestures")
        set("Swipe distance", 22)
        assertEquals(40, prefs.swipeThresholdDp)
    }

    @Test fun `gestures only teach what the layout and the settings allow`() {
        prefs.quickFlickNumbers = false
        prefs.minimal3Row = true
        start("Gestures")
        assertNull(a.find("Swipe up on the top row"))
        assertNull(a.find("Hold space, then slide"))
        assertNull(a.find("Hold shift"))
        assertNotNull(a.find("Hold return"))
        for (g in Gesture.all(flickNumbers = false, threeRows = true)) assertNotNull(g.name, a.preview.key(g.at))
    }

    @Test fun `playing gestures changes no setting and leaves the keyboard as it was`() {
        start("Gestures")
        val gestures = Gesture.all(flickNumbers = true, threeRows = false)
        for (g in gestures) assertNotNull(g.name, a.preview.key(g.at))
        for (g in gestures) a.tap(g.name)
        assertEquals(0, prefs.oneHandedMode)
        a.tap("Back")
        assertNotNull(a.preview.key { it.label == "q" })
        assertFalse(a.preview.keyboard.punctuationFan.isOpen)
    }

    @Test fun `everything works with animations removed`() {
        setAnimatorScale(0f)
        assertFalse(ValueAnimator.areAnimatorsEnabled())
        prefs.themeId = 0
        start("Theme", themeLabel(2))
        assertEquals(FluxThemes.byId(2).bgColor, a.palette.background)
        a.tap("Back")
        a.tap("Gestures")
        a.tap("Hold period, then slide")
        assertEquals("Gestures", title())
    }

    // ---- Model ----

    @Test fun `a running download shows its progress and only cancel`() {
        val state = Downloader::class.java.getDeclaredField("state").apply { isAccessible = true }
        try {
            state.set(ModelDownloader, Downloader.State(active = true, percent = 42))
            start()
            assertTrue("42%" in a.shownText())
            a.tap("Language model")
            assertTrue("Downloading, 42%" in a.shownText())
            assertEquals(4200, a.shownViews().filterIsInstance<ProgressBar>().single { it !is SeekBar }.progressDrawable.level)
            assertNotNull(a.find("Cancel"))
            assertNull(a.find("Import a .gguf file"))

            state.set(ModelDownloader, Downloader.State(active = true, percent = 100))
            a.refresh()
            assertTrue("Installing" in a.shownText())
            assertNull(a.find("Cancel"))

            state.set(ModelDownloader, Downloader.State(error = "Download failed"))
            a.refresh()
            assertNull(a.find("Cancel"))
            assertNotNull(a.find("Download failed"))
            assertNotNull(a.find("Download, 38 MB"))
        } finally {
            state.set(ModelDownloader, Downloader.State())
        }
    }

    // ---- Voice typing ----

    @Test fun `the speech model is downloaded and removed on its page`() {
        val state = Downloader::class.java.getDeclaredField("state").apply { isAccessible = true }
        try {
            start("Voice typing")
            assertNotNull(a.find("Download, 34 MB"))
            assertNull(a.find("Remove"))
            state.set(VoiceDownloader, Downloader.State(active = true, percent = 42))
            a.refresh()
            assertTrue("Downloading, 42%" in a.shownText())
            assertNotNull(a.find("Cancel"))
            a.tap("Back")
            assertTrue("42%" in a.shownText())
            a.tap("Language model")
            assertNotNull("the other one is not running", a.find("Download, 38 MB"))
            a.tap("Back")
            state.set(VoiceDownloader, Downloader.State(error = "Download failed"))
            a.tap("Voice typing")
            assertNotNull(a.find("Download failed"))
            assertNotNull(a.find("Download, 34 MB"))
            a.tap("Back")
            a.tap("Voice typing")
            assertNull(a.find("Download failed"))
        } finally {
            state.set(VoiceDownloader, Downloader.State())
        }
        putVoice(app)
        a.refresh()
        assertNull(a.find("Download, 34 MB"))
        a.tap("Remove")
        await("the files to go") { !VoiceModel.home(app).exists() }
        a.settle()
        assertNotNull(a.find("Download, 34 MB"))
    }

    @Test fun `after crashes voice typing says so and can be tried again`() {
        putVoice(app)
        shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).lastUpdateTime = 1000L
        app.getSharedPreferences("crash_guard", 0).edit().putLong("speech_off", 1000L).commit()
        start()
        assertTrue(a.shownText(), "Off" in a.shownText())
        a.tap("Voice typing")
        assertNotNull(a.find("Turned off because FluxKey crashed."))
        assertNull(VoiceModel.engine(app))
        a.tap("Try again")
        assertNull(a.find("Turned off because FluxKey crashed."))
        assertNotNull(VoiceModel.engine(app))
    }

    @Test fun `voice typing is off with the user's settings`() {
        putVoice(app)
        shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).lastUpdateTime = 1000L
        app.getSharedPreferences("crash_guard", 0).edit().putInt("level", CrashGuard.BASIC).putLong("version", 1000L).commit()
        start()
        assertTrue(a.shownText(), Regex("Voice typing\\s+Off").containsMatchIn(a.shownText()))
        a.tap("Voice typing")
        assertNotNull(a.find("Off until you use your settings again."))
        assertNull(a.find("Try again"))
        assertFalse(a.preview.keyboard.canDictate)
        a.tap("Back")
        a.tap("Use my settings again")
        a.tap("Voice typing")
        assertNull(a.find("Off until you use your settings again."))
        assertTrue(a.preview.keyboard.canDictate)
    }

    @Test fun `a speech model that did not work is downloaded again`() {
        VoiceModel.home(app).mkdirs()
        start("Voice typing")
        assertNotNull(a.find("The installed files did not work. Download them again."))
        assertNotNull(a.find("Download, 34 MB"))
        assertNull(a.find("Remove"))
    }

    @Test fun `the keyboard opens the page on top of the main one, or what is open`() {
        fun intent(): Intent {
            SettingsActivity.showVoice(app)
            return shadowOf(app).nextStartedActivity
        }
        controller = Robolectric.buildActivity(SettingsActivity::class.java, intent()).setup()
        a.settle()
        assertEquals("Voice typing", title())
        a.tap("Back")
        assertEquals("FluxKey", title())
        a.tap("Theme")
        controller.newIntent(intent())
        a.settle()
        assertEquals("Voice typing", title())
        controller.newIntent(intent())
        a.settle()
        a.tap("Back")
        assertEquals("Theme", title())
        controller.recreate()
        a.settle()
        assertEquals("Theme", title())
    }

    @Test fun `what went wrong with a download is not told twice`() {
        val state = Downloader::class.java.getDeclaredField("state").apply { isAccessible = true }
        try {
            state.set(ModelDownloader, Downloader.State(error = "Download failed"))
            start("Language model")
            assertNotNull(a.find("Download failed"))
            a.tap("Back")
            a.tap("Language model")
            assertNull(a.find("Download failed"))
        } finally {
            state.set(ModelDownloader, Downloader.State())
        }
    }

    @Test fun `an installed model can be removed`() {
        val file = putModel()
        start("Language model")
        assertNull(a.find("Download, 38 MB"))
        assertNotNull(a.shownText(), a.find("Improves corrections and suggests the next word. Installed, 0 MB."))
        a.tap("Remove")
        assertFalse(file.exists())
        assertEquals("", prefs.ggufModelPath)
        assertNotNull(a.find("Download, 38 MB"))
        assertNotNull(a.shownText(), a.find("Improves corrections and suggests the next word. Runs on this phone."))
    }

    @Test fun `a model that does not work is not shown as installed`() {
        putModel()
        start("Language model")
        assertNull(a.find("The installed file does not work. Download it again."))
        prefs.modelBroken = true
        a.refresh()
        assertNotNull(a.shownText(), a.find("The installed file does not work. Download it again."))
        assertNotNull(a.find("Download again"))
        start("Typing")
        assertNull(a.find("Suggest the next word"))
        prefs.modelBroken = false
        a.refresh()
        assertNotNull(a.find("Suggest the next word"))
    }

    @Test fun `the speed of the model is shown once it is known`() {
        putModel()
        start("Language model")
        assertNull(a.find("Speed"))
        for ((ms, text) in listOf(6.4f to "6 ms per check", 0.2f to "1 ms per check", 41.7f to "42 ms per check", 180f to "Too slow on this phone")) {
            prefs.modelCallMs = ms
            a.refresh()
            assertNotNull(a.shownText(), a.find("Speed"))
            assertNotNull(a.shownText(), a.find(text))
        }
        a.tap("Remove")
        assertNull(a.find("Speed"))
    }

    // ---- Shortcuts ----

    @Test fun `shortcuts are added, edited and deleted`() {
        for (key in prefs.getSnippets().keys) prefs.putSnippet(key, "")
        start("Shortcuts", "Add")
        assertFalse(a.find("Save")!!.isEnabled)
        fields()[0].setText("b rb")
        assertEquals("a space could never be typed as part of a shortcut", "brb", fields()[0].text.toString())
        fields()[1].setText("Be right back")
        a.tap("Save")
        assertEquals("Shortcuts", title())
        assertEquals(mapOf("brb" to "Be right back"), prefs.getSnippets())

        a.tap("brb")
        assertEquals("Edit shortcut", title())
        fields()[0].setText("bbl")
        fields()[1].setText("Back later")
        a.tap("Save")
        assertEquals(mapOf("bbl" to "Back later"), prefs.getSnippets())
        assertNull(a.find("brb"))

        a.tap("bbl")
        a.tap("Delete")
        assertTrue(prefs.getSnippets().isEmpty())
        assertNull(a.find("bbl"))
        a.tap("Undo")
        assertEquals(mapOf("bbl" to "Back later"), prefs.getSnippets())
        assertNotNull(a.find("bbl"))
    }

    @Test fun `a shortcut cannot silently replace another`() {
        prefs.putSnippet("brb", "Be right back")
        start("Shortcuts", "Add")
        fields()[0].setText("BRB")
        fields()[1].setText("Something else")
        assertFalse(a.find("Save")!!.isEnabled)
        assertTrue("brb is already a shortcut" in a.shownText())
        assertEquals("Be right back", prefs.getSnippets()["brb"])
    }

    // ---- Screen readers and touch ----

    @Test fun `controls say what they are`() {
        start("Typing")
        fun info(name: String) = a.find(name)!!.let { v ->
            generateSequence(v) { it.parent as? View }.first { it.isClickable || it is SeekBar }.createAccessibilityNodeInfo()
        }
        with(info("Vibration")) {
            assertEquals(Switch::class.java.name, className)
            assertTrue(isCheckable && isFocusable)
        }
        a.tap("Back")
        assertEquals(android.widget.Button::class.java.name, info("Theme").className)
        a.tap("Size and layout")
        assertEquals(SeekBar::class.java.name, info("Height").className)
        assertEquals(RadioButton::class.java.name, info("Left hand").className)
    }

    @Test fun `controls are large enough to hit`() {
        haveKeys()
        prefs.keySurfaceSeen = true
        start()
        val dp = app.resources.displayMetrics.density
        fun check(screen: String) {
            for (v in a.shownViews()) if (v.isShown && (v.hasOnClickListeners() || v is Switch || v is SeekBar) && v !is android.view.ViewStub) {
                assertTrue("$screen: ${v.contentDescription ?: v} is ${v.width / dp} by ${v.height / dp}", v.height >= 47 * dp && v.width >= 40 * dp)
            }
        }
        check("FluxKey")
        for (name in listOf("Theme", "Size and layout", "Keys", "Typing", "Gestures", "Shortcuts", "Your words", "Language model", "Voice typing", "Backup")) {
            a.tap(name)
            check(name)
            a.tap("Back")
        }
    }

    // ---- Camera ----

    @Test fun `every screen is a picture of keys, in every layout`() {
        for (threeRows in listOf(false, true)) for (hand in 0..2) {
            prefs.minimal3Row = threeRows
            prefs.oneHandedMode = hand
            start()
            for (name in listOf("FluxKey", "Theme", "Size and layout", "Typing", "Gestures", "Shortcuts", "Your words", "Language model", "Voice typing", "Backup")) {
                if (name != "FluxKey") a.tap(name)
                val p = a.preview
                val bottom = minOf(a.stage.destination().ground, a.stage.height.toFloat())
                val seen = p.keyboard.keyLayout.keys.count {
                    it.rect.right * p.scaleX + p.translationX > 0 && it.rect.left * p.scaleX + p.translationX < a.stage.width &&
                        it.rect.bottom * p.scaleY + p.translationY > 0 && it.rect.top * p.scaleY + p.translationY < bottom
                }
                assertTrue("$name shows no key", seen > 0)
                if (name != "FluxKey") a.tap("Back")
            }
            controller.pause().stop().destroy()
        }
        start()
    }

    @Test fun `the picture scrolls with the page on it`() {
        start("Your words")
        val before = a.preview.translationY
        a.stage.scroll = 50f
        assertEquals(before - 50f, a.preview.translationY, 0.01f)
        a.tap("Back")
        assertEquals(0f, a.stage.scroll, 0f)
    }

    // ---- Colours ----

    @Test fun `text is readable in every theme`() {
        for (id in FluxThemes.ALL.indices) for (light in listOf(false, true)) {
            RuntimeEnvironment.setQualifiers(if (light) "+notnight" else "+night")
            val p = Palette.of(FluxThemes.resolve(app, id))
            fun check(what: String, on: Int, color: Int, least: Float) {
                val c = Palette.contrast(color, on)
                assertTrue("${p.theme.name}: $what has $c:1", c >= least)
            }
            for (ground in listOf(p.background, p.surface, p.theme.specialKeyBgColor)) {
                check("text", ground, p.text, 4.5f)
                check("secondary text", ground, p.secondary, 4.5f)
            }
            check("a warning", p.background, p.warning, 4.5f)
            check("an outline", p.background, p.outline, 3f)
        }
    }
}
