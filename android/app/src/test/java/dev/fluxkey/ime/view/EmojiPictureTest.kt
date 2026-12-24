package dev.fluxkey.ime.view

import android.graphics.Bitmap
import dev.fluxkey.ime.EmojiCatalog
import dev.fluxkey.ime.FluxPrefs
import dev.fluxkey.ime.KeyboardMode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.roundToInt

/** What the emoji panel and its search draw while a finger moves them, with the real font. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EmojiPictureTest {

    private fun rig(page: Int = 1, qualifiers: String = PHONE, setup: FluxPrefs.() -> Unit = {}): KeyboardRig {
        EmojiCatalog.load(RuntimeEnvironment.getApplication().assets)
        return KeyboardRig(qualifiers, setup).apply {
            view.setMode(KeyboardMode.EMOJI)
            view.emojiPanel.selectCategory(page)
            repeat(30) { idle(8); draw() }
        }
    }

    private fun KeyboardRig.picture(name: String): Bitmap = draw().also { picture ->
        System.getenv("FLUXKEY_PICTURES")?.let { dir ->
            File(dir, "$name.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    /** The grid in the columns from [left] on. */
    private fun KeyboardRig.grid(picture: Bitmap, left: Int, width: Int): IntArray {
        val top = view.emojiPanel.gridTop.toInt() + 1
        val height = view.emojiPanel.gridBottom.toInt() - 1 - top
        return IntArray(width * height).also { picture.getPixels(it, 0, width, left, top, width, height) }
    }

    /** Drags the pages by whole pixels, after the first few that only start the drag. */
    private fun KeyboardRig.pull(px: Int, fromX: Float, y: Float = 130f * dp) {
        down(fromX, y)
        swipe(0, px + (if (px < 0) -10f else 10f) * dp)
    }

    @Test
    fun bothHalvesAreThePagesAsTheyStand() {
        val rig = rig(page = 2)
        rig.view.emojiPanel.scrollPage(true)
        val next = rig.picture("people")
        rig.view.emojiPanel.selectCategory(1)
        repeat(30) { rig.idle(8); rig.draw() }
        val open = rig.draw()
        val width = rig.view.width
        val turned = width * 45 / 100
        rig.pull(-turned, rig.x(0.9f))
        val both = rig.picture("half-turned")
        assertTrue(rig.grid(open, 0, width).toSet().size > 1000)
        assertArrayEquals(rig.grid(open, turned, width - turned), rig.grid(both, 0, width - turned))
        assertArrayEquals(rig.grid(next, 0, turned), rig.grid(both, width - turned, turned))
        rig.up()
        assertEquals(2, rig.view.emojiPanel.categoryIndex)
    }

    @Test
    fun theEndsShowTheBackground() {
        for ((page, sign) in listOf(0 to 1, EmojiCatalog.CATEGORIES.lastIndex to -1)) {
            val rig = rig(page)
            val width = rig.view.width
            rig.pull(sign * width * 7 / 10, rig.x(if (sign > 0) 0.1f else 0.9f))
            val picture = rig.picture(if (sign > 0) "first-end" else "last-end")
            val free = width / 10
            assertEquals(1, rig.grid(picture, if (sign > 0) 0 else width - free, free).toSet().size)
        }
    }

    @Test
    fun aDockedPageIsCutAtTheDock() {
        for (hand in 1..2) {
            val rig = rig { oneHandedMode = hand }
            val still = rig.draw()
            val layout = rig.view.keyLayout
            rig.pull(-(layout.dockWidth * 0.45f).roundToInt(), layout.dockLeft + layout.dockWidth * 0.9f)
            val picture = rig.picture("docked-$hand")
            val gutter = rig.view.width - layout.dockWidth.toInt() - 2
            val left = if (hand == 1) rig.view.width - gutter else 0
            assertArrayEquals(rig.grid(still, left, gutter), rig.grid(picture, left, gutter))
            assertFalse(rig.grid(still, layout.dockLeft.toInt() + 2, 200).contentEquals(rig.grid(picture, layout.dockLeft.toInt() + 2, 200)))
        }
    }

    @Test
    fun aLandscapePageIsAsWideAsTheScreen() {
        val rig = rig(qualifiers = "w891dp-h411dp-land-notnight-420dpi")
        val width = rig.view.width
        val y = (rig.view.emojiPanel.gridTop + rig.view.emojiPanel.gridBottom) / 2
        rig.pull(-width / 2, rig.x(0.9f), y)
        rig.picture("landscape")
        assertEquals(1.5f, rig.view.emojiPanel.position, 0.001f)
    }

    @Test
    fun matchesAreCutBetweenTheQueryAndTheCross() {
        val rig = rig()
        rig.view.enterEmojiSearch()
        for (c in "face") rig.view.emojiSearch.append(c)
        val before = rig.picture("search")
        val list = rig.view.emojiSearch.listRect
        rig.pull(-150, list.centerX(), list.centerY())
        val after = rig.picture("search-scrolled")
        fun strip(picture: Bitmap, left: Float, right: Float): IntArray {
            val width = right.toInt() - left.toInt()
            val height = list.height().toInt()
            return IntArray(width * height).also { picture.getPixels(it, 0, width, left.toInt(), list.top.toInt(), width, height) }
        }
        assertArrayEquals(strip(before, 0f, list.left), strip(after, 0f, list.left))
        assertArrayEquals(strip(before, list.right + 1f, rig.view.width.toFloat()), strip(after, list.right + 1f, rig.view.width.toFloat()))
        assertArrayEquals(strip(before, list.left + 151f, list.right - 1f), strip(after, list.left + 1f, list.right - 151f))
        rig.up()
        for (c in "s and hearts") rig.view.emojiSearch.append(c)
        val still = rig.picture("search-long")
        rig.down(list.left - 3f * rig.dp, list.centerY())
        rig.swipe(0, -60f * rig.dp)
        for (c in "hearts") rig.view.emojiSearch.append(c)
        assertFalse("the trail is over the letters", strip(still, 0f, list.left).contentEquals(strip(rig.picture("search-swiped"), 0f, list.left)))
    }
}
