package dev.fluxkey.ime.view

import android.animation.ValueAnimator
import android.graphics.RectF
import android.view.View
import dev.fluxkey.ime.EmojiCatalog
import dev.fluxkey.ime.FluxPrefs
import dev.fluxkey.ime.KeyAction
import dev.fluxkey.ime.KeyboardMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import kotlin.math.abs

/** Swipes in the emoji panel and in its search. */
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [EmojiFont::class])
class EmojiSwipeTest {

    @After
    fun animationsOn() = animations(1f)

    private fun animations(scale: Float) {
        ReflectionHelpers.callStaticMethod<Unit>(
            ValueAnimator::class.java, "setDurationScale", ClassParameter.from(Float::class.javaPrimitiveType!!, scale),
        )
    }

    private fun panel(qualifiers: String = PHONE, page: Int = 1, setup: FluxPrefs.() -> Unit = {}): KeyboardRig {
        EmojiFont.missing = emptySet()
        EmojiCatalog.load(RuntimeEnvironment.getApplication().assets)
        return KeyboardRig(qualifiers, setup).apply {
            view.setMode(KeyboardMode.EMOJI)
            view.emojiPanel.selectCategory(page)
            settle()
            listener.felt.clear()
        }
    }

    private val KeyboardRig.panel get() = view.emojiPanel
    private val KeyboardRig.at get() = panel.position
    private val KeyboardRig.dock get() = view.keyLayout.dockWidth
    private val KeyboardRig.search get() = view.emojiSearch

    /** Row that starts the scroll of the open page. */
    private val KeyboardRig.topRow get() = panel.cellIndexAt(view.keyLayout.dockLeft + 1f, panel.gridTop + 1f) / 8

    private val KeyboardRig.mark: Float
        get() = at + panel.javaClass.getDeclaredField("markLag").apply { isAccessible = true }.getFloat(panel)

    private fun KeyboardRig.frame() {
        idle(8)
        draw()
    }

    private fun KeyboardRig.settle() = repeat(30) { frame() }

    /** Lets the finger rest, so it lifts without speed. */
    private fun KeyboardRig.rest(id: Int = 0) {
        idle(200)
        swipe(id, 0f, steps = 2)
    }

    private fun KeyboardRig.flick(dx: Float, y: Float = 130f) {
        down(view.keyLayout.dockLeft + dock * 0.5f, y * dp)
        swipe(0, dx * dp)
        up()
    }

    // ---- Turning pages ----

    @Test
    fun pagesFollowTheFingerOneToOne() {
        val rig = panel()
        rig.down(rig.x(0.8f), 130f * rig.dp)
        rig.swipe(0, -30f * rig.dp)
        val from = rig.at
        for (dx in listOf(-20f, -150f, 35f)) {
            val before = rig.at
            rig.swipe(0, dx * rig.dp, steps = 3)
            assertEquals(before - dx * rig.dp / rig.dock, rig.at, 0.001f)
            assertEquals(rig.at, rig.mark, 0.001f)
        }
        // The first step takes the few dp that tell a drag from a tap, and nothing jumps.
        assertEquals(1f + 20f * rig.dp / rig.dock, from, 0.001f)
        assertEquals(1, rig.panel.categoryIndex)
        assertEquals(emptyList<String>(), rig.listener.felt)
    }

    @Test
    fun aFlickTurnsOnePageAndTicksOnce() {
        for (sign in listOf(-1, 1)) {
            val rig = panel(page = 3)
            rig.flick(sign * 45f)
            assertEquals(3 - sign, rig.panel.categoryIndex)
            assertEquals(listOf("tick"), rig.listener.felt)
            assertTrue("${rig.at}", abs(rig.at - 3) < 0.2f)
            rig.settle()
            assertEquals(3f - sign, rig.at)
            assertEquals(emptyList<String>(), rig.listener.edits)
        }
    }

    @Test
    fun aSlowDragTurnsFromAThirdOfThePage() {
        for ((part, page) in listOf(-0.28f to 1, -0.42f to 2, 0.28f to 1, 0.42f to 0)) {
            val rig = panel()
            rig.down(rig.x(0.5f), 130f * rig.dp)
            rig.swipe(0, part * rig.dock)
            rig.rest()
            rig.up()
            rig.settle()
            assertEquals("$part", page.toFloat(), rig.at)
            assertEquals(page, rig.panel.categoryIndex)
            assertEquals(if (page == 1) 0 else 1, rig.listener.felt.size)
            assertEquals(emptyList<String>(), rig.listener.edits)
        }
    }

    @Test
    fun aTapThatSlipsIsATapWhereItLanded() {
        for (slip in listOf(-19f, -14f, 11f, 14f, 19f)) {
            val rig = panel()
            val (x, y) = rig.emojiCell(1, 3)
            rig.down(x, y)
            rig.swipe(0, slip * rig.dp, steps = 3)
            rig.up()
            rig.settle()
            assertEquals("$slip", listOf("emoji ${EmojiCatalog.CATEGORIES[1].emojis[11]}"), rig.listener.edits)
            assertEquals(1f, rig.at)
            assertEquals(emptyList<String>(), rig.listener.felt)
            val tab = rig.view.keyLayout.emojiTabRects[5]
            rig.down(tab.centerX(), tab.centerY())
            rig.swipe(0, slip * rig.dp, steps = 3)
            rig.up()
            rig.settle()
            assertEquals("$slip", 5f, rig.at)
        }
    }

    @Test
    fun aDragThatComesBackPicksNothing() {
        for ((dx, dy) in listOf(-30f to 0f, -15f to -40f)) {
            val rig = panel()
            rig.down(rig.x(0.5f), 130f * rig.dp)
            rig.swipe(0, dx * rig.dp)
            rig.swipe(0, 0f, dy * rig.dp)
            rig.swipe(0, -dx * rig.dp, -dy * rig.dp)
            rig.rest()
            rig.up()
            rig.settle()
            assertEquals(1f, rig.at)
            assertEquals(emptyList<String>(), rig.listener.edits)
        }
    }

    @Test
    fun aFingerThatStopsSomethingPicksNothingIfItSlips() {
        for (isPage in listOf(true, false)) {
            val rig = panel()
            if (isPage) {
                rig.flick(-60f)
            } else {
                rig.down(rig.x(0.5f), 190f * rig.dp)
                rig.swipe(0, 0f, -80f * rig.dp)
                rig.up()
            }
            repeat(4) { rig.frame() }
            rig.flick(-14f)
            rig.settle()
            assertEquals(if (isPage) 2f else 1f, rig.at)
            assertEquals(emptyList<String>(), rig.listener.edits)
        }
    }

    @Test
    fun aSecondFingerEndsATapThatSlips() {
        for (slip in listOf(-19f, 11f, 18f)) {
            val rig = panel()
            val (x0, y0) = rig.emojiCell(1, 2)
            val (x1, y1) = rig.emojiCell(1, 6)
            rig.down(x0, y0, id = 0)
            rig.swipe(0, slip * rig.dp, steps = 3)
            rig.down(x1, y1, id = 1)
            rig.up(0)
            rig.idle(30)
            rig.up(1)
            rig.settle()
            val smileys = EmojiCatalog.CATEGORIES[1].emojis
            assertEquals("$slip", listOf("emoji ${smileys[10]}", "emoji ${smileys[14]}"), rig.listener.edits)
            assertEquals(1f, rig.at)
        }
    }

    @Test
    fun aFlickBackKeepsThePage() {
        val rig = panel()
        rig.down(rig.x(0.9f), 130f * rig.dp)
        rig.swipe(0, -0.6f * rig.dock)
        rig.idle(250)
        rig.swipe(0, 60f * rig.dp)
        assertTrue("it is past the third that turns it", rig.at > 1.35f)
        rig.up()
        rig.settle()
        assertEquals(1f, rig.at)
        assertEquals(emptyList<String>(), rig.listener.felt)
    }

    @Test
    fun onePagePerSwipeHoweverFar() {
        val rig = panel(setup = { oneHandedMode = 1 })
        rig.down(rig.x(0.8f), 130f * rig.dp)
        rig.swipe(0, -rig.x(0.8f))
        rig.swipe(0, -rig.x(0.3f))
        assertEquals(2f, rig.at)
        rig.up()
        rig.settle()
        assertEquals(2f, rig.at)
    }

    @Test
    fun aPageSlowsDownIntoItsPlace() {
        for (dx in listOf(-45f, -90f, -300f)) {
            val rig = panel()
            rig.flick(dx)
            val lifted = rig.at
            rig.draw()
            val steps = ArrayList<Float>()
            repeat(26) {
                val before = rig.at
                rig.frame()
                steps += rig.at - before
            }
            assertEquals("$dx: $lifted", 2f, rig.at)
            for ((a, b) in steps.zipWithNext()) assertTrue("$dx: $steps", b <= a + 0.0001f && b >= 0f)
            // Never slower than the finger, which moved this far in every frame.
            assertTrue("$dx: $steps", steps[0] >= minOf(2f - lifted, -dx * rig.dp / 6 / rig.dock) * 0.85f)
        }
    }

    @Test
    fun aFingerCatchesAPageOnItsWay() {
        val rig = panel()
        rig.flick(-60f)
        repeat(4) { rig.frame() }
        val caught = rig.at
        assertTrue("$caught", caught in 1.2f..1.9f)
        rig.down(rig.x(0.5f), 130f * rig.dp)
        repeat(20) { rig.frame() }
        assertEquals("it stands under the finger", caught, rig.at, 0.05f)
        // No few dp to get over: the finger has it already.
        val held = rig.at
        rig.swipe(0, 5f * rig.dp)
        assertEquals(held - 5f * rig.dp / rig.dock, rig.at, 0.001f)
        rig.rest()
        rig.up()
        rig.settle()
        assertEquals(emptyList<String>(), rig.listener.edits)
        assertTrue(rig.at == rig.panel.categoryIndex.toFloat())
    }

    @Test
    fun aCaughtPageThatIsLetGoGoesOn() {
        val rig = panel()
        rig.flick(-60f)
        repeat(3) { rig.frame() }
        rig.down(rig.x(0.5f), 130f * rig.dp)
        rig.idle(100)
        rig.up()
        rig.settle()
        assertEquals(2f, rig.at)
        assertEquals(emptyList<String>(), rig.listener.edits)
    }

    @Test
    fun aFingerThatTremblesDoesNotTurnACaughtPageBack() {
        for (frames in 1..5) for (tremble in listOf(1f, 3f, 9f)) {
            val rig = panel()
            rig.flick(-60f)
            repeat(frames) { rig.frame() }
            rig.down(rig.x(0.5f), 130f * rig.dp)
            rig.swipe(0, tremble * rig.dp, steps = 2)
            rig.rest()
            rig.up()
            rig.settle()
            assertEquals("$tremble after $frames", 2f, rig.at)
            assertEquals(listOf("tick"), rig.listener.felt)
        }
    }

    @Test
    fun aCaughtPageCanBeDraggedBack() {
        val rig = panel()
        rig.flick(-60f)
        rig.frame()
        rig.down(rig.x(0.5f), 130f * rig.dp)
        rig.swipe(0, 40f * rig.dp)
        rig.rest()
        rig.up()
        rig.settle()
        assertEquals(1f, rig.at)
        assertEquals(listOf("tick", "tick"), rig.listener.felt)
    }

    @Test
    fun aScrollThatCatchesAPageLetsItGoOn() {
        for (dx in listOf(-60f, -200f)) {
            val rig = panel()
            rig.flick(dx)
            repeat(8) { rig.frame() }
            assertTrue("${rig.at}", 2f - rig.at > 0.03f)
            rig.down(rig.x(0.6f), 180f * rig.dp)
            rig.swipe(0, 3f * rig.dp, -120f * rig.dp)
            repeat(30) { rig.frame() }
            assertEquals("while the finger is down", 2f, rig.at)
            assertEquals(2, rig.topRow)
            rig.up()
            rig.settle()
            assertEquals(2f, rig.at)
            assertEquals(emptyList<String>(), rig.listener.edits)
            assertEquals(listOf("tick"), rig.listener.felt)
        }
    }

    @Test
    fun quickFlicksTurnAPageEach() {
        val rig = panel()
        repeat(3) {
            rig.flick(-60f)
            repeat(5) { rig.frame() }
        }
        rig.settle()
        assertEquals(4f, rig.at)
        assertEquals(3, rig.listener.felt.size)
        rig.flick(-60f)
        repeat(3) { rig.frame() }
        rig.flick(60f)
        rig.settle()
        assertEquals("there and back", 4f, rig.at)
    }

    @Test
    fun aPageAlmostInItsPlaceTakesTaps() {
        val rig = panel()
        rig.flick(-60f)
        while (2f - rig.at > 0.02f) rig.frame()
        assertTrue(rig.at < 2f)
        val (x, y) = rig.emojiCell(0, 0)
        rig.tap(x, y)
        assertEquals(listOf("emoji ${EmojiCatalog.CATEGORIES[2].emojis[0]}"), rig.listener.edits)
    }

    @Test
    fun theEndsGiveWayAndComeBack() {
        val last = EmojiCatalog.CATEGORIES.lastIndex
        for ((page, sign) in listOf(0 to 1, last to -1)) {
            val rig = panel(page = page)
            rig.down(rig.x(if (sign > 0) 0.05f else 0.95f), 130f * rig.dp)
            rig.swipe(0, sign * 0.3f * rig.dock)
            val some = abs(rig.at - page)
            assertTrue("$some", some > 0.04f && some < 0.15f)
            rig.swipe(0, sign * 0.55f * rig.dock)
            val more = abs(rig.at - page)
            assertTrue("$more", more > some && more < 0.3f)
            assertEquals("the mark stays on the tabs", page.toFloat(), rig.mark.coerceIn(0f, last.toFloat()))
            rig.up()
            rig.settle()
            assertEquals(page.toFloat(), rig.at)
            assertEquals(page, rig.panel.categoryIndex)
            assertEquals(emptyList<String>(), rig.listener.felt)
        }
    }

    @Test
    fun anEndCaughtOnItsWayBackDoesNotJump() {
        val rig = panel(page = 0)
        rig.down(rig.x(0.1f), 130f * rig.dp)
        rig.swipe(0, 0.8f * rig.dock)
        rig.up()
        repeat(3) { rig.frame() }
        val caught = rig.at
        rig.down(rig.x(0.5f), 130f * rig.dp)
        rig.swipe(0, 0.5f, steps = 1)
        assertEquals(caught, rig.at, 0.03f)
    }

    @Test
    fun theTabsRowTurnsPagesToo() {
        val rig = panel(page = 4)
        val tab = rig.view.keyLayout.emojiTabRects[5]
        rig.down(tab.centerX(), tab.centerY())
        rig.swipe(0, -80f * rig.dp)
        rig.up()
        rig.settle()
        assertEquals(5f, rig.at)
        rig.down(rig.view.keyLayout.emojiSearchTabRect.centerX(), tab.centerY())
        rig.swipe(0, 80f * rig.dp)
        rig.up()
        rig.settle()
        assertEquals(4f, rig.at)
        assertFalse(rig.search.isActive)
        assertEquals(emptyList<String>(), rig.listener.edits)
    }

    @Test
    fun theBottomRowStillDeletesAndSpaces() {
        val rig = panel()
        for (dx in listOf(-80f, 80f)) {
            rig.down(rig.x(0.5f), rig.emojiBottomRow)
            rig.swipe(0, dx * rig.dp)
            assertEquals(1f, rig.at)
            rig.up()
        }
        rig.settle()
        assertEquals(1f, rig.at)
        assertEquals(listOf("deleteWord", "swipeSpace"), rig.listener.edits)
    }

    @Test
    fun withoutAnimationsPagesFollowAndJump() {
        val rig = panel()
        animations(0f)
        rig.down(rig.x(0.8f), 130f * rig.dp)
        rig.swipe(0, -0.5f * rig.dock)
        assertEquals(1.5f, rig.at, 0.05f)
        rig.rest()
        rig.up()
        assertEquals(2f, rig.at)
        rig.panel.selectCategory(7)
        assertEquals(7f, rig.mark)
    }

    @Test
    fun aCancelledSwipeGoesBack() {
        val rig = panel()
        rig.down(rig.x(0.8f), 130f * rig.dp)
        rig.swipe(0, -0.6f * rig.dock)
        rig.cancel()
        rig.settle()
        assertEquals(1f, rig.at)
        // The window goes away in the middle of the next one.
        rig.down(rig.x(0.8f), 130f * rig.dp)
        rig.swipe(0, -0.6f * rig.dock)
        rig.view.dispatchWindowVisibilityChanged(View.GONE)
        rig.settle()
        assertEquals(1f, rig.at)
    }

    @Test
    fun aDockedPageIsAsWideAsTheDock() {
        for (hand in 1..2) {
            val rig = panel(setup = { oneHandedMode = hand })
            val layout = rig.view.keyLayout
            assertTrue(rig.dock < rig.view.width * 0.9f)
            rig.down(layout.dockLeft + rig.dock * 0.8f, 130f * rig.dp)
            rig.swipe(0, -10f * rig.dp)
            rig.swipe(0, -0.5f * rig.dock)
            assertEquals(1.5f, rig.at, 0.01f)
            rig.up()
            rig.settle()
            assertEquals(2f, rig.at)
        }
    }

    // ---- What must stay as it was ----

    @Test
    fun aSlantedScrollStaysAScroll() {
        for (slant in listOf(-0.85f, -0.5f, 0.5f, 0.85f)) {
            val rig = panel()
            rig.down(rig.x(0.5f), 190f * rig.dp)
            rig.swipe(0, 90f * slant * rig.dp, -90f * rig.dp)
            // Decided is decided: it does not turn into a swipe any more.
            rig.swipe(0, -120f * rig.dp)
            assertEquals("$slant", 1f, rig.at)
            rig.rest()
            rig.up()
            rig.settle()
            assertEquals(1f, rig.at)
            assertEquals(2, rig.topRow)
            assertEquals(emptyList<String>(), rig.listener.edits)
        }
    }

    @Test
    fun aSwipeDoesNotTurnIntoAScroll() {
        val rig = panel()
        rig.down(rig.x(0.9f), 190f * rig.dp)
        rig.swipe(0, -60f * rig.dp, -20f * rig.dp)
        rig.swipe(0, 0f, -100f * rig.dp)
        rig.up()
        rig.settle()
        assertEquals(0, rig.topRow)
        assertEquals(emptyList<String>(), rig.listener.edits)
    }

    @Test
    fun aSwipeStopsARunningGridAndTurnsThePage() {
        val rig = panel()
        rig.flick(0f)
        rig.listener.events.clear()
        rig.down(rig.x(0.5f), 190f * rig.dp)
        rig.swipe(0, 0f, -80f * rig.dp)
        rig.up()
        repeat(4) { rig.frame() }
        rig.flick(-60f)
        rig.settle()
        assertEquals(2f, rig.at)
        assertEquals(emptyList<String>(), rig.listener.edits)
        assertEquals("the next page did not scroll", 0, rig.topRow)
    }

    @Test
    fun aSwipeDoesNotOpenTheSkinTones() {
        val rig = panel(page = 2)
        val (x, y) = rig.emojiCell(0, 3)
        rig.down(x, y)
        rig.swipe(0, -30f * rig.dp)
        rig.idle(500)
        assertFalse(rig.panel.variants.isOpen)
        rig.up()
        assertEquals(emptyList<String>(), rig.listener.edits)
        // Held still it does, and then nothing turns.
        rig.panel.selectCategory(2)
        rig.down(x, y)
        rig.idle(400)
        assertTrue(rig.panel.variants.isOpen)
        rig.swipe(0, -100f * rig.dp)
        rig.up()
        rig.settle()
        assertEquals(2f, rig.at)
    }

    @Test
    fun twoFastFingersPickTwoEmoji() {
        val rig = panel()
        val (x0, y0) = rig.emojiCell(0, 6)
        val (x1, y1) = rig.emojiCell(1, 1)
        rig.down(x0, y0, id = 0)
        rig.idle(20)
        rig.down(x1, y1, id = 1)
        rig.drag(6f * rig.dp)
        rig.up(0)
        rig.up(1)
        val smileys = EmojiCatalog.CATEGORIES[1].emojis
        assertEquals(listOf("emoji ${smileys[6]}", "emoji ${smileys[9]}"), rig.listener.edits)
        assertEquals(1f, rig.at)
        // One that lands while the other turns the page does nothing.
        rig.down(x0, y0, id = 0)
        rig.swipe(0, -80f * rig.dp)
        rig.down(x1, y1, id = 1)
        rig.up(0)
        rig.up(1)
        rig.settle()
        assertEquals(2, rig.listener.edits.size)
        assertEquals(2f, rig.at)
    }

    // ---- Places and order ----

    @Test
    fun everyPageKeepsItsPlace() {
        val rig = panel()
        repeat(2) { rig.panel.scrollPage(true) }
        val row = rig.topRow
        assertTrue("$row", row > 2)
        rig.flick(-60f)
        rig.settle()
        assertEquals(0, rig.topRow)
        rig.panel.scrollPage(true)
        val next = rig.topRow
        rig.flick(60f)
        rig.settle()
        assertEquals(row, rig.topRow)
        val tab = rig.view.keyLayout.emojiTabRects[2]
        rig.tap(tab.centerX(), tab.centerY())
        assertEquals(next, rig.topRow)
        // The tab of the open page leads to its top.
        rig.tap(tab.centerX(), tab.centerY())
        assertEquals(0, rig.topRow)
        // A panel that opens again starts at the top.
        rig.view.setMode(KeyboardMode.QWERTY)
        rig.view.setMode(KeyboardMode.EMOJI)
        rig.panel.selectCategory(1)
        assertEquals(0, rig.topRow)
    }

    @Test
    fun aTabJumpsAndTheMarkGlides() {
        val rig = panel()
        val tab = rig.view.keyLayout.emojiTabRects[8]
        rig.down(tab.centerX(), tab.centerY())
        rig.up()
        assertEquals("no page between them comes by", 8f, rig.at)
        val marks = ArrayList<Float>()
        repeat(30) {
            rig.frame()
            marks += rig.mark
        }
        assertTrue("$marks", marks[0] < 3f && marks.zipWithNext().all { (a, b) -> b >= a })
        assertTrue("$marks", marks.count { it > 1.5f && it < 7.5f } > 5)
        assertEquals(8f, marks.last())
        assertEquals(emptyList<String>(), rig.listener.felt)
    }

    @Test
    fun recentEmojiMoveOnlyOutOfSight() {
        val rig = panel(page = 0)
        val before = rig.panel.currentList()
        val (x, y) = rig.emojiCell(1, 2)
        rig.tap(x, y)
        assertEquals(before, rig.panel.currentList())
        // On the way to the next page they are still in view.
        rig.down(rig.x(0.9f), 130f * rig.dp)
        rig.swipe(0, -0.5f * rig.dock)
        assertEquals(before, rig.panel.currentList())
        rig.up()
        rig.settle()
        rig.flick(60f)
        rig.settle()
        assertEquals(0f, rig.at)
        assertEquals(listOf(before[10]) + (before - before[10]), rig.panel.currentList())
    }

    // ---- Swipes on the keys while searching ----

    private fun searching(text: String = "", setup: FluxPrefs.() -> Unit = {}): KeyboardRig = panel(setup = setup).apply {
        view.enterEmojiSearch()
        for (c in text) search.append(c)
        draw()
        listener.events.clear()
        listener.felt.clear()
    }

    private fun KeyboardRig.swipeKeys(dx: Float, dy: Float = 0f) {
        down(x(0.5f), row(1))
        swipe(0, dx * dp, dy * dp)
    }

    /** Nothing here is for the text field. */
    private fun KeyboardRig.assertTextUntouched() = assertEquals(emptyList<String>(), listener.edits)

    @Test
    fun swipeLeftDeletesTheLastWordOfTheSearch() {
        val rig = searching("red heart")
        rig.swipeKeys(-60f)
        assertEquals("red ", rig.search.queryText)
        assertEquals(listOf("delete"), rig.listener.felt)
        assertEquals(EmojiCatalog.search("red "), rig.search.results)
        rig.up()
        rig.swipeKeys(-60f)
        rig.up()
        assertEquals("", rig.search.queryText)
        assertTrue(rig.search.isActive)
        rig.swipeKeys(-60f)
        assertFalse(rig.search.isActive)
        // The finger is still down, and the keys are for the text again.
        rig.idle(1500)
        rig.up()
        rig.assertTextUntouched()
    }

    @Test
    fun aHeldSwipeDeletesWordByWordAndNeverCloses() {
        val rig = searching("a big red cat")
        rig.swipeKeys(-60f)
        assertEquals("a big red ", rig.search.queryText)
        rig.idle(300)
        assertEquals("a big red ", rig.search.queryText)
        rig.idle(50)
        assertEquals("a big ", rig.search.queryText)
        rig.idle(185)
        assertEquals("a ", rig.search.queryText)
        rig.idle(3000)
        assertEquals("", rig.search.queryText)
        assertTrue(rig.search.isActive)
        assertEquals(4, rig.listener.felt.size)
        rig.up()
        rig.idle(1000)
        rig.assertTextUntouched()
        // One swipe, one undo.
        rig.swipeKeys(0f, -60f)
        rig.up()
        assertEquals("a big red cat", rig.search.queryText)
        assertEquals("undo", rig.listener.felt.last())
        rig.assertTextUntouched()
    }

    @Test
    fun aHeldSwipeEndsWithTheSearch() {
        for (end in listOf<(KeyboardRig) -> Unit>(
            { it.view.exitEmojiSearch() },
            { it.view.pickEmojiFromSearch("🍕") },
            { it.view.setMode(KeyboardMode.SYMBOLS_1) },
        )) {
            val rig = searching("a big red cat")
            rig.swipeKeys(-60f)
            end(rig)
            rig.idle(2000)
            rig.up()
            assertFalse("deleteWord" in rig.listener.edits)
        }
    }

    @Test
    fun swipeUpBringsBackOnlyWhatStillFits() {
        val rig = searching("red heart")
        rig.swipeKeys(0f, -60f)
        rig.up()
        assertEquals("red heart", rig.search.queryText)
        rig.swipeKeys(-60f)
        rig.up()
        repeat(2) {
            rig.swipeKeys(0f, -60f)
            rig.up()
            assertEquals("red heart", rig.search.queryText)
        }
        rig.swipeKeys(-60f)
        rig.up()
        rig.tap(rig.x(0.45f), rig.row(0))
        rig.swipeKeys(0f, -60f)
        rig.up()
        assertEquals("red t", rig.search.queryText)
        assertEquals(listOf("delete", "undo", "delete"), rig.listener.felt)
        rig.assertTextUntouched()
    }

    @Test
    fun swipeRightIsTheSpaceKeyWithoutClosing() {
        val rig = searching()
        rig.swipeKeys(60f)
        rig.up()
        assertTrue(rig.search.isActive && rig.search.isQueryEmpty)
        for (c in "red") rig.search.append(c)
        repeat(2) {
            rig.swipeKeys(60f)
            rig.up()
            assertEquals("red ", rig.search.queryText)
        }
        rig.assertTextUntouched()
    }

    @Test
    fun swipeDownDoesNothing() {
        val rig = searching("red")
        rig.swipeKeys(0f, 60f)
        rig.up()
        assertEquals("red", rig.search.queryText)
        val trail = rig.view.renderer.javaClass.getDeclaredField("trailActive").apply { isAccessible = true }
        assertFalse(trail.getBoolean(rig.view.renderer))
        assertEquals(emptyList<String>(), rig.listener.felt)
        rig.swipeKeys(-60f)
        assertTrue(trail.getBoolean(rig.view.renderer))
        rig.up()
        rig.assertTextUntouched()
    }

    @Test
    fun twoFingersMoveNoCursorWhileSearching() {
        val rig = searching("red")
        rig.down(rig.x(0.2f), rig.row(1), id = 0)
        rig.down(rig.x(0.5f), rig.row(1), id = 1)
        repeat(20) { rig.idle(10); rig.drag(5f * rig.dp) }
        rig.up(0)
        rig.up(1)
        rig.assertTextUntouched()
    }

    @Test
    fun holdingBackspaceStillDeletesLetters() {
        val rig = searching("red heart")
        rig.down(rig.x(0.95f), rig.row(2))
        rig.idle(300)
        assertEquals("red hear", rig.search.queryText)
        rig.idle(66)
        assertEquals("red hea", rig.search.queryText)
        rig.idle(3000)
        rig.up()
        assertTrue(rig.search.isActive && rig.search.isQueryEmpty)
        rig.assertTextUntouched()
    }

    @Test
    fun theThreeRowKeyboardCanDeleteInTheSearch() {
        val rig = searching("red heart") { minimal3Row = true }
        assertTrue(rig.view.keyLayout.keys.none { it.action == KeyAction.BACKSPACE })
        rig.swipeKeys(-60f)
        rig.up()
        assertEquals("red ", rig.search.queryText)
        rig.assertTextUntouched()
    }

    // ---- The strip ----

    private fun KeyboardRig.match(index: Int): Pair<Float, Float> {
        val rect = RectF()
        assertTrue("$index is out of view", search.itemBounds(index, rect))
        return rect.centerX() to rect.centerY()
    }

    private val KeyboardRig.firstMatch get() = search.itemIndexAt(search.listRect.left + 1f, search.listRect.centerY())

    @Test
    fun matchesCanBeDraggedAndPicked() {
        val rig = searching("face")
        assertTrue("${rig.search.results.size}", rig.search.results.size > 24)
        val (x, y) = rig.match(6)
        rig.down(x, y)
        rig.swipe(0, -(10f + 34f * 5) * rig.dp)
        rig.rest()
        rig.up()
        rig.assertTextUntouched()
        assertEquals(5, rig.firstMatch)
        rig.draw()
        val (x7, y7) = rig.match(11)
        val emoji = rig.search.results[11]
        rig.down(x7, y7)
        // On lifting, not on landing.
        rig.assertTextUntouched()
        rig.idle(40)
        rig.up()
        assertEquals(listOf("emoji $emoji"), rig.listener.edits)
        assertFalse(rig.search.isActive)
    }

    @Test
    fun matchesRunOnAfterAFlickAndAFingerStopsThem() {
        val rig = searching("face")
        val (x, y) = rig.match(6)
        rig.down(x, y)
        rig.swipe(0, -100f * rig.dp)
        rig.up()
        val lifted = rig.firstMatch
        repeat(12) { rig.frame() }
        assertTrue("$lifted -> ${rig.firstMatch}", rig.firstMatch > lifted + 1)
        rig.down(x, y)
        val stopped = rig.firstMatch
        repeat(20) { rig.frame() }
        assertEquals(stopped, rig.firstMatch)
        rig.up()
        rig.assertTextUntouched()
        assertTrue(rig.search.isActive)
        // All the way, and it stays at the end.
        repeat(20) {
            rig.down(x, y)
            rig.swipe(0, -150f * rig.dp)
            rig.up()
            rig.settle()
        }
        repeat(100) { rig.frame() }
        assertTrue(rig.search.itemBounds(rig.search.results.lastIndex, RectF()))
        assertFalse(rig.search.canScroll(true))
        assertTrue(rig.search.canScroll(false))
    }

    @Test
    fun theEndsOfTheMatchesAreSoft() {
        val rig = searching("face")
        val rect = RectF()
        rig.search.itemBounds(0, rect)
        val left = rect.left
        rig.down(rect.centerX(), rect.centerY())
        rig.swipe(0, 150f * rig.dp)
        rig.search.itemBounds(0, rect)
        assertTrue("${rect.left - left}", rect.left - left > 20f * rig.dp && rect.left - left < 80f * rig.dp)
        rig.rest()
        rig.up()
        repeat(150) { rig.frame() }
        rig.search.itemBounds(0, rect)
        assertEquals(left, rect.left)
        rig.assertTextUntouched()
    }

    @Test
    fun aNewSearchStartsAtTheFirstMatch() {
        val rig = searching("face")
        rig.search.scrollPage(true)
        assertTrue(rig.firstMatch > 5)
        rig.search.deleteLast()
        assertEquals(0, rig.firstMatch)
        rig.search.scrollPage(true)
        rig.view.exitEmojiSearch()
        rig.view.enterEmojiSearch()
        rig.draw()
        assertEquals(0, rig.firstMatch)
    }

    @Test
    fun aSwipeOnTheTypedLettersIsOneOnTheKeys() {
        val rig = searching("a red heart")
        val query = rig.search.queryRect
        rig.down(query.right - 4f * rig.dp, query.centerY())
        rig.swipe(0, -60f * rig.dp)
        assertEquals("a red ", rig.search.queryText)
        rig.idle(350)
        assertEquals("a ", rig.search.queryText)
        rig.up()
        rig.idle(1000)
        assertEquals("a ", rig.search.queryText)
        rig.tap(query.centerX(), query.centerY())
        assertEquals("a ", rig.search.queryText)
        rig.assertTextUntouched()
    }

    @Test
    fun theCrossClosesOnLiftingAndASlideOffDoesNothing() {
        val rig = searching("red")
        val cross = rig.search.closeRect
        val (x, y) = rig.match(2)
        for ((sx, sy) in listOf(x to y, cross.centerX() to cross.centerY())) {
            rig.down(sx, sy)
            rig.swipe(0, 0f, 80f * rig.dp)
            rig.up()
            assertTrue(rig.search.isActive)
        }
        rig.tap(cross.centerX(), cross.centerY())
        assertFalse(rig.search.isActive)
        rig.assertTextUntouched()
    }

    @Test
    fun theCrossClosesWhileTheMatchesRun() {
        for (dx in listOf(-100f, 100f)) for (frames in listOf(1, 12, 40)) {
            val rig = searching("face")
            val (x, y) = rig.match(3)
            rig.down(x, y)
            rig.swipe(0, dx * rig.dp)
            rig.up()
            repeat(frames) { rig.frame() }
            rig.tap(rig.search.closeRect.centerX(), rig.search.closeRect.centerY())
            assertFalse("$dx $frames", rig.search.isActive)
            rig.assertTextUntouched()
        }
    }

    @Test
    fun aFingerThatLandsOnTheCrossDragsNothing() {
        val rig = searching("face")
        val cross = rig.search.closeRect
        // Off it to the matches.
        rig.down(cross.left + 4f * rig.dp, cross.centerY())
        rig.swipe(0, -60f * rig.dp)
        assertEquals(0, rig.firstMatch)
        rig.up()
        assertTrue(rig.search.isActive)
        // A tap that slips.
        rig.down(cross.centerX() - 6f * rig.dp, cross.centerY())
        rig.swipe(0, 14f * rig.dp, steps = 3)
        rig.up()
        assertFalse(rig.search.isActive)
        rig.assertTextUntouched()
    }

    @Test
    fun aWiderStripShowsNoGapBehindTheLastMatch() {
        for (query in listOf("face", "dog")) {
            val rig = searching(query) { oneHandedMode = 2 }
            repeat(20) { rig.search.scrollPage(true) }
            rig.draw()
            assertTrue(rig.search.canScroll(false))
            val expand = rig.view.keyLayout.oneHandExpandRect
            rig.tap(expand.centerX(), expand.centerY())
            rig.settle()
            assertEquals(0, rig.prefs.oneHandedMode)
            val rect = RectF()
            assertTrue(rig.search.itemBounds(rig.search.results.lastIndex, rect))
            // The end of the row, or all of it if it fits now.
            if (rig.search.canScroll(false)) assertEquals(rig.search.listRect.right, rect.right, 0.5f)
            rig.search.itemBounds(0, rect)
            if (query == "dog") assertEquals(rig.search.listRect.left, rect.left, 0.01f)
        }
    }

    @Test
    fun fastFingersOnTheKeysAndTheMatchesKeepTheirOrder() {
        val rig = searching("re")
        // The letter first, then the match it leads to.
        rig.down(rig.x(0.3f), rig.row(1), id = 0)
        rig.idle(20)
        val (x, y) = rig.match(0)
        rig.down(x, y, id = 1)
        assertEquals("red", rig.search.queryText)
        val emoji = rig.search.topResult
        rig.up(0)
        rig.up(1)
        assertEquals(listOf("emoji $emoji"), rig.listener.edits)
        assertEquals(KeyboardMode.QWERTY, rig.view.mode)

        // A match, and a letter for the text before the first finger lifts.
        rig.view.enterEmojiSearch()
        rig.draw()
        rig.listener.events.clear()
        val first = rig.search.results[1]
        val (x1, y1) = rig.match(1)
        rig.down(x1, y1, id = 0)
        rig.idle(20)
        rig.down(rig.x(0.45f), rig.view.keyLayout.keys[4].rect.centerY(), id = 1)
        rig.up(0)
        rig.up(1)
        assertEquals(listOf("emoji $first", "letter t"), rig.listener.edits)
    }
}
