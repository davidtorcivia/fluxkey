package dev.fluxkey.ime.view

import android.view.accessibility.AccessibilityNodeInfo
import dev.fluxkey.ime.KeyboardMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class VoicePanelTest {
    private val rig = KeyboardRig()
    private val panel get() = rig.view.voicePanel

    private fun holdEmoji() {
        rig.down(rig.x(0.19f), rig.row(3))
        rig.idle(400)
    }

    @Test
    fun holdingTheEmojiKeyDictatesOnlyWhereThatIsPossible() {
        holdEmoji()
        rig.up()
        assertEquals(KeyboardMode.EMOJI, rig.view.mode)
        assertEquals(emptyList<String>(), rig.listener.edits)
        rig.view.setMode(KeyboardMode.QWERTY)

        rig.view.hasVoiceKey = true
        holdEmoji()
        assertEquals(listOf("voice"), rig.listener.edits)
        rig.up()
        assertEquals(KeyboardMode.QWERTY, rig.view.mode)
        rig.tap(rig.x(0.19f), rig.row(3))
        assertEquals("a tap still opens the emoji", KeyboardMode.EMOJI, rig.view.mode)
        assertEquals(listOf("voice"), rig.listener.edits)
    }

    @Test
    fun liftingTheFingerThatOpenedItDoesNothing() {
        rig.view.hasVoiceKey = true
        holdEmoji()
        rig.view.openVoice()
        rig.draw()
        // It lies on Cancel.
        assertTrue(rig.x(0.19f) < panel.cancelRect.right)
        // The other hand is quick.
        rig.down(panel.doneRect.centerX(), panel.doneRect.centerY(), id = 1)
        rig.up(0)
        assertEquals(listOf("voice"), rig.listener.edits)
        rig.up(1)
        assertEquals(listOf("voice", "voiceDone"), rig.listener.edits)
    }

    @Test
    fun onlyTheButtonsAndTheMicrophoneTakeATouch() {
        rig.view.openVoice()
        rig.draw()
        val y = panel.doneRect.centerY()
        rig.tap(rig.x(0.5f), y)
        rig.tap(rig.x(0.1f), rig.row(1))
        rig.down(panel.cancelRect.centerX(), y)
        rig.move(0, rig.x(0.5f))
        rig.up()
        rig.down(panel.cancelRect.centerX(), y)
        rig.cancel()
        assertEquals(emptyList<String>(), rig.listener.edits)
        rig.tap(panel.cancelRect.centerX(), y)
        rig.tap(panel.doneRect.centerX(), rig.view.height - 2f)
        rig.tap(rig.x(0.5f), panel.doneRect.top * 0.5f)
        assertEquals(listOf("voiceCancel", "voiceDone", "voiceDone"), rig.listener.edits)
        rig.view.closeVoice()
        rig.tap(rig.x(0.05f), rig.row(0))
        assertEquals("letter q", rig.listener.edits.last())
    }

    @Test
    fun itFitsAtAnyHeightAndOnEitherSide() {
        for (height in listOf(160, 220, 280)) for (side in 0..2) {
            val rig = KeyboardRig(setup = { keyboardHeightDp = height; oneHandedMode = side })
            rig.view.openVoice()
            rig.draw()
            val p = rig.view.voicePanel
            val layout = rig.view.keyLayout
            assertTrue(p.cancelRect.left >= layout.dockLeft && p.doneRect.right <= layout.dockRight)
            assertTrue(p.cancelRect.right < p.doneRect.left && p.doneRect.bottom <= rig.view.height)
            assertTrue("$height", p.doneRect.top > 60 * rig.dp)
        }
    }

    @Test
    fun aScreenReaderFindsCancelAndDone() {
        fun node(id: Int): AccessibilityNodeInfo? = rig.view.accessibilityNodeProvider.createAccessibilityNodeInfo(id)
        fun labels() = (0..400).mapNotNull { node(it)?.contentDescription?.toString() }
        fun holdLabels() = (0..400).mapNotNull(::node).flatMap { it.actionList }.mapNotNull { it.label?.toString() }
        assertFalse("Cancel" in labels() || "Dictate" in holdLabels())
        rig.view.hasVoiceKey = true
        val emoji = (0..400).first { node(it)?.contentDescription == "Emoji" }
        assertTrue("Dictate" in holdLabels())
        rig.view.accessibilityNodeProvider.performAction(emoji, AccessibilityNodeInfo.ACTION_LONG_CLICK, null)
        rig.view.openVoice()
        assertEquals(listOf("Cancel", "Done"), labels())
        assertNull(node(emoji))
        val done = (0..400).first { node(it)?.contentDescription == "Done" }
        rig.view.accessibilityNodeProvider.performAction(done, AccessibilityNodeInfo.ACTION_CLICK, null)
        assertEquals(listOf("voice", "voiceDone"), rig.listener.edits)
    }
}
