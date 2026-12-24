package dev.fluxkey.ime.view

import android.graphics.Bitmap
import dev.fluxkey.ime.GhostHud
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The texts here are measured with the real font. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GhostHudTest {
    private val rig = KeyboardRig()

    private fun shown(primary: String, alt: String = "", emoji: String? = null): String {
        rig.view.showGhostHud(primary, alt, emoji, 60_000L)
        val picture = rig.draw()
        System.getenv("FLUXKEY_PICTURES")?.let { dir ->
            File(dir, "hud-${n++}.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        val label = GhostHud::class.java.getDeclaredField("label").apply { isAccessible = true }.get(rig.view.hud) as String
        val rect = rig.view.hud.rect
        val textEnd = if (emoji != null) rig.view.hud.emojiRect.left else rect.right
        assertTrue("$label is wider than its pill", rig.view.paints.hudText.measureText(label) <= textEnd - rect.left)
        assertTrue("$rect", rect.left >= 0 && rect.right <= rig.view.width)
        return label
    }

    @Test
    fun aTextThatFitsIsShownWhole() {
        assertEquals("Deleted \"The first line of a…\"  |  Up undo", shown("Deleted \"The first line of a…\"", "Up undo"))
        assertEquals("the", shown("the"))
    }

    @Test
    fun aLongTextLosesItsEndAndNotTheHint() {
        val label = shown("word ".repeat(400), "Up undo (3)", "😀")
        assertTrue(label, label.startsWith("word word word") && label.endsWith("word…  |  Up undo (3)"))
    }

    @Test
    fun aHintWithoutRoomIsShortenedToo() {
        val label = shown("the", "Down " + "then / than / ".repeat(40))
        assertTrue(label, label.startsWith("the  |  Down then / than") && label.endsWith("…"))
    }

    @Test
    fun theNextMessageIsNotShortenedLikeTheLast() {
        shown("word ".repeat(400))
        assertEquals("the  |  Up undo", shown("the", "Up undo"))
    }

    private companion object {
        var n = 0
    }
}
