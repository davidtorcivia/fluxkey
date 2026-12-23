package dev.fluxkey.ime.view

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import dev.fluxkey.ime.EmojiCatalog
import dev.fluxkey.ime.KeyboardMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(shadows = [EmojiFont::class])
class KeyboardTouchTest {

    // ---- Existing behaviour that must keep working ----

    @Test
    fun tapsTypeTheKeyUnderTheFinger() {
        val rig = KeyboardRig()
        rig.tap(rig.x(0.45f), rig.row(0))
        rig.tap(rig.x(0.6f), rig.row(1))
        rig.tap(rig.x(0.45f), rig.row(3))
        assertEquals(listOf("letter t", "letter h", "space"), rig.listener.edits)
    }

    @Test
    fun overlappingThumbsTypeInTouchDownOrder() {
        val rig = KeyboardRig()
        rig.down(rig.x(0.15f), rig.row(0), id = 0)
        rig.idle(30)
        rig.down(rig.x(0.85f), rig.row(0), id = 1)
        rig.idle(20)
        rig.up(0)
        rig.idle(20)
        rig.up(1)
        assertEquals(listOf("letter w", "letter o"), rig.listener.edits)
    }

    @Test
    fun eachSwipeDirectionFiresOnce() {
        val expected = mapOf(
            (-60f to 0f) to "deleteWord",
            (60f to 0f) to "swipeSpace",
            (0f to -60f) to "undo",
            (0f to 60f) to "cycle",
        )
        for ((delta, event) in expected) {
            val rig = KeyboardRig()
            rig.down(rig.x(0.5f), rig.row(1))
            rig.swipe(0, delta.first * rig.dp, delta.second * rig.dp)
            rig.up()
            assertEquals(listOf(event), rig.listener.edits)
        }
    }

    @Test
    fun shiftBeforeEveryLetterIsNotCapsLock() {
        val rig = KeyboardRig()
        fun shift() = rig.tap(rig.x(0.06f), rig.row(2))
        repeat(2) {
            shift()
            rig.tap(rig.x(0.45f), rig.row(0))
        }
        assertEquals(listOf("shift", "letter t", "shift", "letter t"), rig.listener.edits)
        rig.listener.events.clear()
        repeat(2) { shift() }
        assertEquals(listOf("shift", "caps"), rig.listener.edits)
    }

    @Test
    fun longPressInsertsTheHintAndNothingElse() {
        val rig = KeyboardRig()
        rig.down(rig.x(0.05f), rig.row(0))
        rig.idle(400)
        rig.up()
        assertEquals(listOf("symbol 1"), rig.listener.edits)
    }

    @Test
    fun splitGapIsDeadButBothHalvesType() {
        val rig = KeyboardRig(TABLET)
        rig.tap(rig.x(0.5f), rig.row(0))
        assertEquals(emptyList<String>(), rig.listener.edits)
        rig.tap(rig.x(0.03f), rig.row(0))
        rig.tap(rig.x(0.97f), rig.row(0))
        assertEquals(listOf("letter q", "letter p"), rig.listener.edits)
    }

    @Test
    fun cancelDropsTheTapAndTheLongPress() {
        val rig = KeyboardRig()
        rig.down(rig.x(0.05f), rig.row(0))
        rig.idle(30)
        rig.cancel()
        rig.idle(1000)
        assertEquals(emptyList<String>(), rig.listener.edits)
    }

    // ---- Regressions: a second finger landing while the first one is still down ----

    @Test
    fun deleteRepeatStopsWhenAnotherFingerLands() {
        val rig = KeyboardRig()
        rig.down(rig.x(0.95f), rig.row(2), id = 0)
        rig.idle(600)
        assertTrue(rig.listener.edits.isNotEmpty())
        rig.down(rig.x(0.15f), rig.row(0), id = 1)
        rig.idle(20)
        rig.up(0)
        rig.listener.events.clear()
        rig.idle(1000)
        assertEquals("nothing may keep deleting", emptyList<String>(), rig.listener.edits)
        rig.up(1)
        assertEquals(listOf("letter w"), rig.listener.edits)
    }

    @Test
    fun deleteRepeatStopsWhenItsFingerLiftsBesideARestingPalm() {
        val rig = KeyboardRig(TABLET)
        rig.down(rig.x(0.97f), rig.row(2), id = 0)
        rig.down(rig.x(0.5f), rig.row(1), id = 1)
        rig.idle(600)
        assertTrue(rig.listener.edits.contains("repeat"))
        rig.up(0)
        rig.listener.events.clear()
        rig.idle(1000)
        assertEquals(emptyList<String>(), rig.listener.edits)
    }

    @Test
    fun wordDeleteRepeatStopsWhenTypingResumes() {
        val rig = KeyboardRig()
        rig.down(rig.x(0.8f), rig.row(1), id = 0)
        rig.swipe(0, -60f * rig.dp)
        rig.down(rig.x(0.15f), rig.row(0), id = 1)
        rig.idle(30)
        rig.up(1)
        rig.idle(1000)
        rig.up(0)
        assertEquals(listOf("deleteWord", "letter w"), rig.listener.edits)
    }

    @Test
    fun keyTappedBeforeTheSwipingThumbLiftsIsTyped() {
        val rig = KeyboardRig()
        rig.down(rig.x(0.6f), rig.row(1), id = 0)
        rig.swipe(0, 50f * rig.dp)
        rig.down(rig.x(0.15f), rig.row(0), id = 1)
        rig.idle(20)
        rig.up(0)
        rig.idle(20)
        rig.up(1)
        assertEquals(listOf("swipeSpace", "letter w"), rig.listener.edits)
    }

    @Test
    fun finishedSwipeDoesNotFireAgainAfterAnInterleavedTap() {
        val rig = KeyboardRig()
        rig.down(rig.x(0.4f), rig.row(1), id = 0)
        rig.swipe(0, 50f * rig.dp)
        rig.down(rig.x(0.15f), rig.row(0), id = 1)
        rig.idle(20)
        rig.up(1)
        rig.swipe(0, 60f * rig.dp)
        rig.up(0)
        assertEquals(listOf("swipeSpace", "letter w"), rig.listener.edits)
    }

    @Test
    fun keyTappedDuringALongPressIsTyped() {
        val rig = KeyboardRig()
        rig.down(rig.x(0.05f), rig.row(0), id = 0)
        rig.idle(400)
        rig.down(rig.x(0.65f), rig.row(1), id = 1)
        rig.idle(20)
        rig.up(1)
        rig.up(0)
        assertEquals(listOf("symbol 1", "letter h"), rig.listener.edits)
    }

    @Test
    fun longPressEnterNeverSendsWhenAnotherFingerLands() {
        val rig = KeyboardRig()
        rig.down(rig.x(0.93f), rig.row(3), id = 0)
        rig.idle(400)
        rig.down(rig.x(0.5f), rig.row(1), id = 1)
        rig.idle(20)
        rig.up(1)
        rig.up(0)
        assertFalse("enter" in rig.listener.edits)
        assertEquals("oneHanded 2", rig.listener.edits.first())
    }

    @Test
    fun strayFingerDoesNotInterruptASpaceBarScrub() {
        val rig = KeyboardRig()
        rig.down(rig.x(0.4f), rig.row(3), id = 0)
        rig.idle(350)
        rig.down(rig.x(0.8f), rig.row(1), id = 1)
        rig.idle(20)
        rig.up(1)
        rig.move(0, rig.x(0.4f) + 40f * rig.dp)
        rig.up(0)
        assertEquals(listOf("scrub 3"), rig.listener.edits)
    }

    @Test
    fun liftingOneFingerOfATwoFingerScrubDoesNotJumpTheCursor() {
        for (first in 0..1) {
            val rig = KeyboardRig()
            rig.down(rig.x(0.2f), rig.row(1), id = 0)
            rig.down(rig.x(0.5f), rig.row(1), id = 1)
            repeat(20) { rig.idle(10); rig.drag(5f * rig.dp) }
            rig.up(first)
            rig.listener.events.clear()
            val other = 1 - first
            rig.move(other, rig.x(if (other == 0) 0.2f else 0.5f) + 101f * rig.dp)
            assertEquals("lifting finger $first first", emptyList<String>(), rig.listener.edits)
        }
    }

    // ---- Regressions: gestures cut short by the window ----

    @Test
    fun hidingTheWindowStopsDeleteRepeat() {
        val rig = KeyboardRig()
        rig.down(rig.x(0.95f), rig.row(2))
        rig.idle(600)
        rig.view.dispatchWindowVisibilityChanged(View.GONE)
        rig.listener.events.clear()
        rig.idle(1000)
        assertEquals(emptyList<String>(), rig.listener.edits)
    }

    @Test
    fun detachingMidHoldLeavesMomentarySymbols() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val rig = KeyboardRig(host = activity)
        activity.setContentView(rig.view)
        rig.idle(50)
        rig.down(rig.x(0.06f), rig.row(3))
        rig.idle(400)
        assertTrue(rig.view.isMomentarySymbols)
        (rig.view.parent as ViewGroup).removeView(rig.view)
        assertFalse(rig.view.isMomentarySymbols)
        assertEquals(KeyboardMode.QWERTY, rig.view.mode)
    }

    @Test
    fun switchingFieldDuringMomentarySymbolsKeepsTheNewMode() {
        val rig = KeyboardRig()
        rig.down(rig.x(0.06f), rig.row(3))
        rig.idle(400)
        rig.view.setMode(KeyboardMode.NUMPAD)
        rig.up()
        assertEquals(KeyboardMode.NUMPAD, rig.view.mode)
    }

    // ---- Regressions: emoji panel with two thumbs ----

    @Test
    fun overlappingEmojiTapsInsertBothAndNeverDelete() {
        val rig = KeyboardRig()
        rig.view.setMode(KeyboardMode.EMOJI)
        val (x0, y0) = rig.emojiCell(0, 6)
        val (x1, y1) = rig.emojiCell(0, 0)
        rig.down(x0, y0, id = 0)
        rig.idle(30)
        rig.down(x1, y1, id = 1)
        rig.idle(30)
        rig.up(0)
        rig.idle(30)
        rig.up(1)
        assertEquals(listOf("emoji \uD83D\uDE4F", "emoji \uD83D\uDE02"), rig.listener.edits)
    }

    @Test
    fun fingerFromTheLetterKeyboardDoesNotPickAnEmoji() {
        val rig = KeyboardRig()
        rig.down(rig.x(0.1f), rig.row(1), id = 0)
        rig.idle(20)
        rig.down(rig.x(0.19f), rig.row(3), id = 1)
        rig.idle(20)
        rig.up(1)
        assertEquals(KeyboardMode.EMOJI, rig.view.mode)
        rig.idle(20)
        rig.up(0)
        assertEquals(listOf("letter a"), rig.listener.edits)
    }

    @Test
    fun expandingFromTheEmojiGutterDoesNotTypeOrDelete() {
        val rig = KeyboardRig(setup = { oneHandedMode = 2 })
        rig.view.setMode(KeyboardMode.EMOJI)
        val (cx, cy) = rig.emojiCell(1, 7)
        rig.tap(cx, cy)
        rig.listener.events.clear()
        val middle = 24f * rig.dp + (rig.view.height - 72f * rig.dp) * 0.5f
        rig.tap(rig.x(0.09f), middle - 25f * rig.dp)
        assertEquals(listOf("oneHanded 0"), rig.listener.edits)
    }

    @Test
    fun emojiDeleteRepeatStopsWhenItsFingerLiftsFirst() {
        val rig = KeyboardRig()
        rig.view.setMode(KeyboardMode.EMOJI)
        rig.down(rig.x(0.93f), rig.emojiBottomRow, id = 0)
        rig.idle(600)
        rig.down(rig.x(0.5f), rig.emojiBottomRow, id = 1)
        rig.up(0)
        rig.listener.events.clear()
        rig.idle(1000)
        assertEquals(emptyList<String>(), rig.listener.edits)
        rig.up(1)
        assertEquals(listOf("space"), rig.listener.edits)
    }

    @Test
    fun swipeRightAfterAnEmojiTabSwitchScrollsTheNewTab() {
        EmojiCatalog.load(RuntimeEnvironment.getApplication().assets)
        val rig = KeyboardRig()
        rig.view.setMode(KeyboardMode.EMOJI)
        rig.draw()
        val smileysTab = rig.view.keyLayout.emojiTabRects[1]
        rig.tap(smileysTab.centerX(), smileysTab.centerY())
        // No frame is drawn in between: the scroll limit must be the new tab's, not the last drawn one's.
        rig.down(rig.x(0.5f), 180f * rig.dp)
        rig.swipe(0, 0f, -84f * rig.dp)
        // The finger rests before it lifts, so the grid does not run on.
        rig.idle(200)
        rig.move(0, rig.x(0.5f))
        rig.up()
        val (x, y) = rig.emojiCell(0, 0)
        rig.tap(x, y)
        val smileys = EmojiCatalog.CATEGORIES[1].emojis
        assertEquals(listOf("emoji ${smileys[16]}"), rig.listener.edits)
    }
}
