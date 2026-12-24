package dev.fluxkey.ime.view

import android.app.Activity
import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import android.provider.Settings
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import dev.fluxkey.ime.EmojiCatalog
import dev.fluxkey.ime.FieldKind
import dev.fluxkey.ime.FluxPrefs
import dev.fluxkey.ime.KeyboardMode
import dev.fluxkey.ime.ShiftMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(shadows = [EmojiFont::class])
class KeyboardAccessibilityTest {

    /** Stands in for the view root: collects what the keyboard sends to the screen reader. */
    private class EventSink(context: Context) : FrameLayout(context) {
        val events = ArrayList<AccessibilityEvent>()
        override fun requestSendAccessibilityEvent(child: View, event: AccessibilityEvent): Boolean {
            events += event
            return true
        }
    }

    private lateinit var sink: EventSink

    private fun rig(
        exploring: Boolean = true,
        enabled: Boolean = true,
        qualifiers: String = PHONE,
        setup: FluxPrefs.() -> Unit = {},
    ): KeyboardRig {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val manager = activity.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        shadowOf(manager).setEnabled(enabled)
        shadowOf(manager).setTouchExplorationEnabled(exploring)
        val rig = KeyboardRig(qualifiers, setup, activity)
        sink = EventSink(activity)
        sink.addView(rig.view)
        activity.setContentView(sink)
        rig.idle(50)
        rig.layout()
        sink.events.clear()
        rig.listener.events.clear()
        return rig
    }

    private fun KeyboardRig.node(id: Int): AccessibilityNodeInfo? =
        view.accessibilityNodeProvider.createAccessibilityNodeInfo(id)

    private fun childIds(node: AccessibilityNodeInfo): List<Int> {
        val shadow = AccessibilityNodeInfo::class.java
            .getDeclaredMethod("getChildId", Int::class.javaPrimitiveType)
        return (0 until node.childCount).map { ((shadow.invoke(node, it) as Long) shr 32).toInt() }
    }

    private fun KeyboardRig.ids(): List<Int> = childIds(node(View.NO_ID)!!)

    /** The matches of the emoji search are in a list of their own. */
    private fun KeyboardRig.find(label: String): Int =
        ids().flatMap { listOf(it) + childIds(node(it)!!) }.firstOrNull { node(it)!!.contentDescription == label }
            ?: error("no node \"$label\" in ${ids().map { node(it)!!.contentDescription }}")

    private fun KeyboardRig.perform(id: Int, action: Int) = view.accessibilityNodeProvider.performAction(id, action, null)

    private fun KeyboardRig.click(label: String) =
        assertTrue(perform(find(label), AccessibilityNodeInfo.ACTION_CLICK))

    private fun KeyboardRig.custom(id: Int, label: String): Boolean {
        val action = node(id)!!.actionList.firstOrNull { it.label == label }
            ?: error("no action \"$label\" in ${node(id)!!.actionList.map { it.label }}")
        return perform(id, action.id)
    }

    private fun KeyboardRig.hover(action: Int, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        val e = MotionEvent.obtain(now, now, action, x, y, 0)
        e.source = InputDevice.SOURCE_TOUCHSCREEN
        view.dispatchGenericMotionEvent(e)
        e.recycle()
    }

    private fun announcements() =
        sink.events.filter { it.eventType == AccessibilityEvent.TYPE_ANNOUNCEMENT }.map { it.text.joinToString("") }

    @Test
    fun everyKeyIsANodeWithALabelAndItsScreenBounds() {
        val rig = rig()
        val labels = rig.ids().map { rig.node(it)!!.contentDescription.toString() }
        assertEquals(
            "qwertyuiopasdfghjkl".map { it.toString() } + "Shift, off" + "zxcvbnm".map { it.toString() } +
                listOf("Delete", "Symbols", "Emoji", "Space", "period", "Enter"),
            labels,
        )
        val origin = IntArray(2).also(rig.view::getLocationOnScreen)
        val bounds = Rect()
        for (id in rig.ids()) {
            rig.node(id)!!.getBoundsInScreen(bounds)
            assertTrue(bounds.width() > 0 && bounds.height() > 0)
            assertTrue(bounds.top >= origin[1] && bounds.bottom <= origin[1] + rig.view.height)
        }
        assertTrue(rig.node(rig.find("q"))!!.isTextEntryKey)
    }

    @Test
    fun noSymbolIsLeftUnnamed() {
        val rig = rig()
        val raw = Regex("[^A-Za-z0-9 ,-]")
        for (mode in listOf(KeyboardMode.SYMBOLS_1, KeyboardMode.SYMBOLS_2, KeyboardMode.NUMPAD)) {
            rig.view.setMode(mode)
            for (id in rig.ids()) {
                val node = rig.node(id)!!
                val spoken = listOf(node.contentDescription) + node.actionList.mapNotNull { it.label }
                for (s in spoken) assertFalse("\"$s\" in $mode", raw.containsMatchIn(s) || s == "," || s == "-")
            }
        }
    }

    @Test
    fun everyEmojiHasASpokenName() {
        EmojiCatalog.load(RuntimeEnvironment.getApplication().assets)
        for (e in EmojiCatalog.CATEGORIES.flatMap { it.emojis } + EmojiCatalog.DEFAULT_RECENTS) {
            val name = EmojiCatalog.spokenName(e)
            // Country names have letters such as the one in Åland.
            assertTrue("$e -> $name", name != "emoji" && name.any { it.isLetter() } && name.none { it.isSurrogate() })
        }
        assertEquals("face with tears of joy", EmojiCatalog.spokenName("\uD83D\uDE02"))
        assertEquals("red heart", EmojiCatalog.spokenName("\u2764\uFE0F"))
    }

    @Test
    fun clickTypesTheKeyOnce() {
        val rig = rig()
        rig.click("h")
        rig.click("Space")
        rig.click("Delete")
        rig.click("Enter")
        assertEquals(listOf("letter h", "space", "backspace", "enter"), rig.listener.edits)
        assertEquals(4, sink.events.count { it.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED })
    }

    @Test
    fun longClickUsesTheHintAndSaysWhatItDoes() {
        val rig = rig()
        val q = rig.find("q")
        val action = rig.node(q)!!.actionList.first { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK }
        assertEquals("Insert 1", action.label)
        assertTrue(rig.perform(q, AccessibilityNodeInfo.ACTION_LONG_CLICK))
        assertFalse(rig.perform(rig.find("a"), AccessibilityNodeInfo.ACTION_LONG_CLICK))
        assertTrue(rig.perform(rig.find("Shift, off"), AccessibilityNodeInfo.ACTION_LONG_CLICK))
        assertEquals(listOf("symbol 1", "caps"), rig.listener.edits)
    }

    @Test
    fun hoverMovesBetweenKeysAndNeverTypes() {
        val rig = rig()
        rig.hover(MotionEvent.ACTION_HOVER_ENTER, rig.x(0.05f), rig.row(0))
        rig.hover(MotionEvent.ACTION_HOVER_MOVE, rig.x(0.06f), rig.row(0))
        rig.hover(MotionEvent.ACTION_HOVER_MOVE, rig.x(0.15f), rig.row(0))
        rig.hover(MotionEvent.ACTION_HOVER_EXIT, rig.x(0.15f), rig.row(0))
        val seen = sink.events.map { it.eventType to it.contentDescription }
        assertEquals(
            listOf(
                AccessibilityEvent.TYPE_VIEW_HOVER_ENTER to "q",
                AccessibilityEvent.TYPE_VIEW_HOVER_ENTER to "w",
                AccessibilityEvent.TYPE_VIEW_HOVER_EXIT to "q",
                AccessibilityEvent.TYPE_VIEW_HOVER_EXIT to "w",
            ),
            seen,
        )
        assertEquals(emptyList<String>(), rig.listener.events)
    }

    @Test
    fun swipesAreAvailableAsNamedActions() {
        val rig = rig()
        val space = rig.find("Space")
        assertTrue(rig.custom(space, "Delete last word"))
        assertTrue(rig.custom(space, "Next suggestion"))
        assertTrue(rig.custom(space, "Undo or learn word"))
        assertTrue(rig.custom(space, "Move cursor left"))
        assertTrue(rig.custom(rig.find("Delete"), "Delete last word"))
        assertTrue(rig.custom(rig.find("period"), "Insert question mark"))
        assertEquals(
            listOf("deleteWord", "cycle", "undo", "scrub -1", "deleteWord", "symbol ?"),
            rig.listener.edits,
        )
    }

    @Test
    fun threeRowLayoutOffersItsMissingKeysOnEveryKey() {
        val rig = rig(setup = { minimal3Row = true })
        for (label in listOf("q", "Enter")) {
            val id = rig.find(label)
            assertTrue(rig.custom(id, "Insert space"))
            assertTrue(rig.custom(id, "Delete character"))
            assertTrue(rig.custom(id, "Shift"))
        }
        assertEquals(List(2) { listOf("space", "backspace", "shift") }.flatten(), rig.listener.edits)
    }

    @Test
    fun focusStaysOnTheModeKeyAcrossAModeSwitch() {
        val rig = rig()
        val id = rig.find("Symbols")
        assertTrue(rig.perform(id, AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS))
        rig.click("Symbols")
        assertEquals("Letters", rig.node(id)!!.contentDescription)
        assertTrue(rig.node(id)!!.isAccessibilityFocused)
        assertEquals(listOf("Symbols"), announcements())
        assertTrue(sink.events.any { it.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED })
    }

    @Test
    fun focusIsClearedWhenItsNodeDisappears() {
        val rig = rig()
        val m = rig.find("m")
        rig.perform(m, AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
        rig.view.setMode(KeyboardMode.NUMPAD)
        assertNull(rig.view.accessibilityNodeProvider.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY))
        assertTrue(sink.events.any { it.eventType == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED })
    }

    @Test
    fun shiftStateIsSpokenAndReported() {
        val rig = rig()
        rig.view.setShift(ShiftMode.CAPS_LOCK)
        assertNotNull(rig.find("Shift, caps lock"))
        assertNotNull(rig.find("Q"))
        assertTrue(
            sink.events.any {
                it.contentChangeTypes == AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION &&
                    it.contentDescription == "Shift, caps lock"
            }
        )
    }

    @Test
    fun hudMessagesAreAnnouncedAsSentences() {
        val rig = rig()
        rig.view.showGhostHud("teh -> the", "Up undo")
        rig.view.showGhostHud("the", "Up learn teh")
        rig.view.showGhostHud("Deleted \"foo\"", "Up undo")
        rig.view.showGhostHud("Reverted -> \"teh\"")
        rig.view.showGhostHud(". ", "Down , ? !  |  Up undo")
        rig.view.showGhostHud("the", "Down then / than", announcement = "Autocorrected teh to the")
        assertEquals(
            listOf(
                "Changed teh to the",
                "Autocorrected teh to the",
                "Deleted foo",
                "Reverted to teh",
                "period",
                "Autocorrected teh to the",
            ),
            announcements(),
        )
    }

    @Test
    fun suggestionsAndClipboardChipsAreReachableButNotReadOutUnasked() {
        val rig = rig()
        rig.view.showGhostHud("482913", "OTP")
        rig.view.showGhostHud("-> tomorrow", "tap", null, 2400L)
        assertEquals(emptyList<String>(), announcements())
        rig.idle(4000)
        rig.click("Suggestion: tomorrow")
        assertEquals(listOf("hudPill"), rig.listener.edits)
    }

    @Test
    fun announcementsDoNotDependOnTheVisualHud() {
        val rig = rig(setup = { showGhostHud = false })
        rig.view.showGhostHud("Deleted \"foo\"", "Up undo")
        assertEquals(listOf("Deleted foo"), announcements())
    }

    @Test
    fun passwordFieldsNeverSpeakWhatIsTyped() {
        val rig = rig()
        rig.view.setFieldContext(FieldKind.TEXT, incognito = true)
        sink.events.clear()
        rig.view.showGhostHud("Cleared \"hunter2\"", "Up undo (1)")
        rig.click("dot")
        rig.hover(MotionEvent.ACTION_HOVER_ENTER, rig.x(0.15f), rig.row(0))
        val spoken = sink.events.flatMap { it.text + listOfNotNull(it.contentDescription) }.map { it.toString() }.toSet()
        assertEquals(setOf("dot"), spoken)
        val labels = rig.ids().map { rig.node(it)!!.contentDescription.toString() }.toSet()
        assertEquals(setOf("dot", "Shift, off", "Delete", "Symbols", "Emoji", "Space", "Enter"), labels)
    }

    @Test
    fun privateFieldsThatAreNotPasswordsKeepTheirKeyNames() {
        val rig = rig()
        rig.view.setFieldContext(FieldKind.TEXT, incognito = true, password = false)
        assertNotNull(rig.find("q"))
    }

    @Test
    @Suppress("DEPRECATION")
    fun speakPasswordsSettingRestoresKeyNames() {
        val rig = rig()
        Settings.Secure.putInt(rig.context.contentResolver, Settings.Secure.ACCESSIBILITY_SPEAK_PASSWORD, 1)
        rig.view.setFieldContext(FieldKind.TEXT, incognito = true)
        assertNotNull(rig.find("q"))
    }

    @Test
    fun emojiPanelIsNavigable() {
        EmojiCatalog.load(RuntimeEnvironment.getApplication().assets)
        val rig = rig()
        rig.view.setMode(KeyboardMode.EMOJI)
        rig.click("Smileys")
        assertTrue(rig.node(rig.ids().first { rig.node(it)!!.isSelected })!!.contentDescription == "Smileys")
        val grid = rig.ids().first { rig.node(it)!!.isScrollable }
        val before = childIds(rig.node(grid)!!)
        assertEquals("grinning face", rig.node(before.first())!!.contentDescription)
        assertTrue(rig.perform(before.first(), AccessibilityNodeInfo.ACTION_CLICK))
        assertTrue(rig.perform(grid, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
        assertFalse(before.first() in childIds(rig.node(grid)!!))
        assertNull(rig.node(before.first()))
        while (rig.perform(grid, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) Unit
        val last = EmojiCatalog.CATEGORIES[1].emojis.last()
        assertEquals(EmojiCatalog.spokenName(last), rig.node(childIds(rig.node(grid)!!).last())!!.contentDescription)
        rig.click("Space")
        rig.click("Letters")
        assertEquals(listOf("emoji \uD83D\uDE00", "space"), rig.listener.edits)
        assertEquals(KeyboardMode.QWERTY, rig.view.mode)
    }

    @Test
    fun emojiSearchReportsResults() {
        EmojiCatalog.load(RuntimeEnvironment.getApplication().assets)
        val rig = rig()
        rig.view.setMode(KeyboardMode.EMOJI)
        rig.click("Search emoji")
        for (c in "pizza") rig.click(c.toString())
        assertEquals("pizza, first result: pizza", announcements().last())
        rig.click("pizza")
        assertEquals(listOf("emoji \uD83C\uDF55"), rig.listener.edits)
    }

    @Test
    fun everyMatchOfTheSearchIsReachable() {
        EmojiCatalog.load(RuntimeEnvironment.getApplication().assets)
        val rig = rig()
        rig.view.setMode(KeyboardMode.EMOJI)
        rig.click("Search emoji")
        for (c in "face") rig.click(c.toString())
        val search = rig.view.emojiSearch
        val list = rig.find("Results")
        assertFalse(rig.perform(list, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
        assertFalse(rig.perform(list, AccessibilityNodeInfo.ACTION_CLICK))
        val origin = IntArray(2).also(rig.view::getLocationOnScreen)
        val bounds = Rect()
        val seen = LinkedHashSet<Int>()
        do {
            assertTrue(rig.node(list)!!.isScrollable)
            for (id in childIds(rig.node(list)!!)) {
                seen += id
                // The finger finds what the reader names there.
                rig.node(id)!!.getBoundsInScreen(bounds)
                sink.events.clear()
                rig.hover(MotionEvent.ACTION_HOVER_ENTER, bounds.exactCenterX() - origin[0], bounds.exactCenterY() - origin[1])
                val entered = sink.events.single { it.eventType == AccessibilityEvent.TYPE_VIEW_HOVER_ENTER }
                assertEquals(rig.node(id)!!.contentDescription, entered.contentDescription)
                rig.hover(MotionEvent.ACTION_HOVER_EXIT, 0f, 0f)
            }
            sink.events.clear()
        } while (rig.perform(list, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD).also {
                assertEquals(it, sink.events.any { e -> e.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED })
            }
        )
        assertEquals(search.results.size, seen.size)
        assertTrue(rig.perform(list, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
        while (rig.perform(list, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) Unit
        val last = search.results.last()
        assertTrue(rig.perform(seen.last(), AccessibilityNodeInfo.ACTION_CLICK))
        assertEquals(listOf("emoji $last"), rig.listener.edits)
        assertNull(rig.node(list))
    }

    @Test
    fun aSwipeToTheNextCategoryIsSpoken() {
        EmojiCatalog.load(RuntimeEnvironment.getApplication().assets)
        val rig = rig()
        rig.view.setMode(KeyboardMode.EMOJI)
        rig.click("Smileys")
        val cell = childIds(rig.node(rig.ids().first { rig.node(it)!!.isScrollable })!!).first()
        assertTrue(rig.perform(cell, AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS))
        sink.events.clear()
        rig.down(rig.x(0.8f), 130f * rig.dp)
        rig.swipe(0, -80f * rig.dp)
        rig.up()
        assertEquals("People", announcements().single())
        assertEquals("People", rig.node(rig.ids().first { rig.node(it)!!.isSelected })!!.contentDescription)
        assertNull("the focus left with the page", rig.view.accessibilityNodeProvider.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY))
        assertTrue(sink.events.any { it.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED })
        val grid = rig.node(rig.ids().first { rig.node(it)!!.isScrollable })!!
        assertEquals("waving hand", rig.node(childIds(grid).first())!!.contentDescription)
        // A swipe that turns nothing says nothing.
        rig.idle(300)
        sink.events.clear()
        rig.down(rig.x(0.5f), 130f * rig.dp)
        rig.swipe(0, -15f * rig.dp)
        rig.idle(200)
        rig.swipe(0, 1f, steps = 2)
        rig.up()
        assertEquals(emptyList<String>(), announcements())
    }

    @Test
    fun skinTonesAreActionsOfTheEmoji() {
        EmojiCatalog.load(RuntimeEnvironment.getApplication().assets)
        val rig = rig()
        rig.view.setMode(KeyboardMode.EMOJI)
        rig.click("People")
        val grid = rig.ids().first { rig.node(it)!!.isScrollable }
        val wave = childIds(rig.node(grid)!!).first()
        val tone = rig.node(wave)!!.actionList.first { it.label == "Insert waving hand: dark skin tone" }
        assertTrue(rig.perform(wave, tone.id))
        assertEquals(listOf("emoji \uD83D\uDC4B\uD83C\uDFFF"), rig.listener.edits)
        assertEquals("waving hand: dark skin tone", rig.node(wave)!!.contentDescription)
        assertFalse(rig.perform(wave, tone.id + 100))
    }

    @Test
    fun oneHandedButtonsAreNamed() {
        val rig = rig(setup = { oneHandedMode = 2 })
        rig.click("Move keyboard left")
        rig.click("Move keyboard right")
        rig.click("Full width keyboard")
        assertEquals(listOf("oneHanded 1", "oneHanded 2", "oneHanded 0"), rig.listener.edits)
    }

    @Test
    fun splitGapHasNoNode() {
        val rig = rig(qualifiers = TABLET)
        rig.hover(MotionEvent.ACTION_HOVER_ENTER, rig.x(0.5f), rig.row(0))
        assertEquals(emptyList<AccessibilityEvent>(), sink.events)
    }

    @Test
    fun touchingTheMiddleOfAnyNodeFindsThatNode() {
        val setups = listOf<FluxPrefs.() -> Unit>({}, { minimal3Row = true }, { oneHandedMode = 1 }, { oneHandedMode = 2 })
        val bounds = Rect()
        for (qualifiers in listOf(PHONE, TABLET)) for (setup in setups) {
            val rig = rig(qualifiers = qualifiers, setup = setup)
            val origin = IntArray(2).also(rig.view::getLocationOnScreen)
            for (mode in KeyboardMode.values()) {
                rig.view.setMode(mode)
                for (id in rig.ids()) {
                    val node = rig.node(id) ?: error("child $id has no node in $mode")
                    // The emoji grid is a container; its cells are the things under the finger.
                    val targets = if (node.childCount > 0) childIds(node) else listOf(id)
                    for (target in targets) {
                        rig.node(target)!!.getBoundsInScreen(bounds)
                        sink.events.clear()
                        rig.hover(
                            MotionEvent.ACTION_HOVER_ENTER,
                            bounds.exactCenterX() - origin[0],
                            bounds.exactCenterY() - origin[1],
                        )
                        val entered = sink.events.single { it.eventType == AccessibilityEvent.TYPE_VIEW_HOVER_ENTER }
                        assertEquals("$mode", rig.node(target)!!.contentDescription, entered.contentDescription)
                        rig.hover(MotionEvent.ACTION_HOVER_EXIT, 0f, 0f)
                    }
                }
            }
        }
    }

    @Test
    fun nothingIsSentWhileAccessibilityIsOff() {
        val rig = rig(exploring = false, enabled = false)
        rig.tap(rig.x(0.15f), rig.row(0))
        rig.view.setShift(ShiftMode.CAPS_LOCK)
        rig.view.setMode(KeyboardMode.SYMBOLS_1)
        rig.view.showGhostHud("teh -> the")
        rig.hover(MotionEvent.ACTION_HOVER_ENTER, rig.x(0.5f), rig.row(0))
        val fromKeyboard = sink.events.filter { it.eventType != AccessibilityEvent.TYPE_VIEW_CLICKED }
        assertEquals(emptyList<AccessibilityEvent>(), fromKeyboard)
        assertEquals(listOf("letter w"), rig.listener.edits)
    }
}
