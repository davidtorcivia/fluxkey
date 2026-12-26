package dev.fluxkey.ime.view

import android.graphics.Insets
import android.view.WindowInsets
import dev.fluxkey.ime.FluxPrefs
import dev.fluxkey.ime.KeyboardMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The room below the keys, where the swipe to another app starts. The system often takes it late, or not at all. */
@RunWith(RobolectricTestRunner::class)
class BelowKeysTest {

    private fun rig(setup: FluxPrefs.() -> Unit = {}) = KeyboardRig(setup = setup).apply { inset() }

    /** As Android 17 reports them. */
    private fun KeyboardRig.inset(bar: Float = 24f) {
        view.dispatchApplyWindowInsets(
            WindowInsets.Builder()
                .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, (bar * dp).toInt()))
                .setInsets(WindowInsets.Type.mandatorySystemGestures(), Insets.of(0, 0, 0, (32 * dp).toInt()))
                .build(),
        )
        layout()
        listener.events.clear()
    }

    /** So far above the lower edge: 5 is the system's, 38 is only below the keys. */
    private fun KeyboardRig.above(edge: Float) = view.height - edge * dp

    private val places = listOf(5f, 20f, 38f)
    private val columns = listOf(0.05f, 0.5f, 0.95f)

    private fun KeyboardRig.swipeFrom(column: Float, edge: Float, dx: Float, dy: Float, ms: Long = 0): List<String> {
        listener.events.clear()
        down(x(column), above(edge))
        idle(ms)
        swipe(0, dx * dp, dy * dp)
        up()
        idle(1000)
        return listener.edits
    }

    @Test
    fun aSwipeUpTypesNothing() {
        val rig = rig()
        for (edge in places) for (column in columns) for (far in listOf(12f, 20f, 30f, 60f, 300f)) {
            assertEquals("$edge $column $far", emptyList<String>(), rig.swipeFrom(column, edge, 3f, -far))
        }
        assertEquals(KeyboardMode.QWERTY, rig.view.mode)
    }

    @Test
    fun aSwipeSidewaysTypesNothing() {
        val rig = rig()
        for (edge in places) for (far in listOf(-150f, -40f, -20f, 20f, 40f, 150f)) {
            assertEquals("$edge $far", emptyList<String>(), rig.swipeFrom(0.5f, edge, far, -4f))
        }
    }

    @Test
    fun aSwipeThatIsHeldTypesNothing() {
        val rig = rig()
        for (edge in places) for (column in columns) {
            rig.listener.events.clear()
            rig.down(rig.x(column), rig.above(edge))
            rig.swipe(0, 0f, -200 * rig.dp)
            rig.idle(1500)
            rig.swipe(0, 90 * rig.dp)
            rig.up()
            assertEquals("$edge $column", emptyList<String>(), rig.listener.edits)
        }
    }

    @Test
    fun aTapStillTypes() {
        val rig = rig()
        for (edge in places) {
            for ((dx, dy) in listOf(0f to 0f, 3f to -5f, -4f to 6f, 2f to 25f)) {
                assertEquals("$edge", listOf("space"), rig.swipeFrom(0.5f, edge, dx, dy))
            }
            assertEquals("$edge", listOf("enter"), rig.swipeFrom(0.95f, edge, 0f, 0f))
        }
    }

    @Test
    fun whereTheSystemListensAKeyIsFeltWhenItIsTyped() {
        val rig = rig()
        rig.down(rig.x(0.5f), rig.above(5f))
        assertEquals(emptyList<String>(), rig.listener.events)
        assertNull(rig.view.pressedKey)
        rig.idle(40)
        rig.up()
        assertEquals(listOf("keyDown", "space"), rig.listener.events)
        rig.listener.events.clear()
        rig.swipeFrom(0.5f, 5f, 0f, -200f)
        assertEquals(emptyList<String>(), rig.listener.events)
        rig.down(rig.x(0.5f), rig.above(38f))
        assertEquals("above that it is felt at once", listOf("keyDown"), rig.listener.events)
        rig.cancel()
    }

    @Test
    fun aSecondThumbKeepsTheOrder() {
        val rig = rig()
        for (edge in places) {
            rig.listener.events.clear()
            rig.down(rig.x(0.05f), rig.row(0))
            rig.down(rig.x(0.5f), rig.above(edge), 1)
            rig.down(rig.x(0.15f), rig.row(0), 2)
            rig.up(0)
            rig.up(1)
            rig.up(2)
            assertEquals("$edge", listOf("letter q", "space", "letter w"), rig.listener.edits)
        }
    }

    @Test
    fun aSwipeBesideAnotherFingerTypesNothing() {
        val rig = rig()
        for (edge in places) {
            rig.listener.events.clear()
            rig.down(rig.x(0.05f), rig.row(0))
            rig.down(rig.x(0.5f), rig.above(edge), 1)
            rig.swipe(1, 0f, -200 * rig.dp)
            rig.up(1)
            rig.up(0)
            assertEquals("$edge", listOf("letter q"), rig.listener.edits)
        }
    }

    @Test
    fun aHoldBelowSpaceMovesTheCursorOutsideTheSystemsRoom() {
        val rig = rig()
        rig.down(rig.x(0.5f), rig.above(38f))
        rig.idle(400)
        rig.swipe(0, 60 * rig.dp)
        rig.up()
        assertEquals(true, rig.listener.edits.isNotEmpty() && rig.listener.edits.all { it.startsWith("scrub") })
        rig.listener.events.clear()
        rig.down(rig.x(0.5f), rig.above(5f))
        rig.idle(400)
        rig.swipe(0, 60 * rig.dp)
        rig.up()
        assertEquals(emptyList<String>(), rig.listener.edits)
    }

    @Test
    fun swipesOnTheKeysAreAsBefore() {
        val rig = rig()
        val space = rig.view.height - rig.row(3)
        for ((way, what) in listOf(-60f to "deleteWord", 60f to "swipeSpace")) {
            assertEquals(listOf(what), rig.swipeFrom(0.5f, space / rig.dp, way, 0f))
        }
        assertEquals(listOf("undo"), rig.swipeFrom(0.5f, space / rig.dp, 0f, -60f))
    }

    @Test
    fun aFingerThatRestsOnTheLineOfTheSystemTypesNothing() {
        val rig = rig()
        assertEquals(emptyList<String>(), rig.swipeFrom(0.5f, 5f, 0f, 0f, ms = 600))
        assertEquals(listOf("space"), rig.swipeFrom(0.5f, 5f, 0f, 0f, ms = 100))
    }

    @Test
    fun aRestingFingerIsNotTypedByTheOtherThumb() {
        val rig = rig()
        for (column in listOf(0.5f, 0.95f)) {
            rig.listener.events.clear()
            rig.down(rig.x(column), rig.above(5f))
            rig.idle(2000)
            rig.down(rig.x(0.05f), rig.row(0), 1)
            rig.idle(40)
            rig.up(1)
            rig.up(0)
            assertEquals(listOf("letter q"), rig.listener.edits)
        }
    }

    @Test
    fun whatGoesOnAfterAnotherFingerIsNoSwipeUp() {
        val rig = rig()
        for (edge in places) {
            rig.listener.events.clear()
            rig.down(rig.x(0.5f), rig.above(edge))
            rig.move(0, rig.x(0.5f), rig.above(edge + 5))
            rig.down(rig.x(0.05f), rig.row(0), 1)
            rig.up(1)
            rig.swipe(0, 0f, -200 * rig.dp)
            rig.up(0)
            assertEquals("$edge", listOf("space", "letter q"), rig.listener.edits)
        }
    }

    /** The line of the system can reach higher than the room below the keys. */
    @Test
    fun withoutRoomBelowTheKeysTheStripUnderThemIsStillTheSystems() {
        val upright = rig { bottomLiftDp = 0 }
        val sideways = KeyboardRig("w891dp-h411dp-land-notnight-420dpi").apply { inset() }
        for ((rig, edges) in listOf(upright to 5..31, sideways to 5..31)) {
            for (mode in listOf(KeyboardMode.QWERTY, KeyboardMode.SYMBOLS_1, KeyboardMode.EMOJI)) for (edge in edges step 2) {
                for ((dx, dy) in listOf(0f to -60f, 60f to 0f, -60f to 0f, 14f to -14f)) {
                    if (rig.view.mode != mode) rig.view.setMode(mode)
                    val key = rig.view.keyLayout.run { if (mode == KeyboardMode.EMOJI) emojiBottomKeys else keys }.maxOf { it.rect.bottom }
                    if (rig.above(edge.toFloat()) <= key) continue
                    assertEquals("$mode $edge $dx $dy", emptyList<String>(), rig.swipeFrom(0.5f, edge.toFloat(), dx, dy))
                }
            }
        }
    }

    @Test
    fun theKeysMakeRoomForInsetsThatComeLate() {
        val rig = KeyboardRig("w891dp-h411dp-land-notnight-420dpi")
        rig.inset(24f)
        assertTrue(rig.view.keyLayout.keys.maxOf { it.rect.bottom } <= rig.above(24f))
    }

    @Test
    fun aSwipeDoesNotEndADictation() {
        val rig = rig()
        rig.view.openVoice()
        rig.idle(600)
        rig.draw()
        for (edge in places) for (column in listOf(0.1f, 0.9f)) {
            for ((dx, dy) in listOf(0f to -15f, 0f to -40f, 0f to -60f, 0f to -200f, 40f to 0f, -40f to 0f)) {
                assertEquals("$edge $column $dx $dy", emptyList<String>(), rig.swipeFrom(column, edge, dx, dy))
            }
        }
        for (column in listOf(0.1f, 0.9f)) assertEquals(emptyList<String>(), rig.swipeFrom(column, 5f, 0f, 0f, ms = 600))
        rig.listener.events.clear()
        rig.down(rig.x(0.9f), rig.above(5f))
        assertEquals(emptyList<String>(), rig.listener.events)
        rig.up()
        assertEquals(listOf("keyDown", "voiceDone"), rig.listener.events)
    }

    @Test
    fun belowTheEmojiASwipeDoesNothing() {
        val rig = rig()
        rig.view.setMode(KeyboardMode.EMOJI)
        for (edge in places) for (column in columns) {
            for ((dx, dy) in listOf(0f to -15f, 0f to -60f, 0f to -160f, 90f to -4f, -90f to -4f)) {
                assertEquals("$edge $column $dx $dy", emptyList<String>(), rig.swipeFrom(column, edge, dx, dy))
            }
        }
        assertEquals(KeyboardMode.EMOJI, rig.view.mode)
        rig.listener.events.clear()
        rig.tap(rig.x(0.5f), rig.emojiBottomRow)
        assertEquals(listOf("space"), rig.listener.edits)
        assertEquals("from the row of keys to an emoji", emptyList<String>(), rig.swipeFrom(0.5f, 74f, 0f, -120f))
    }
}
