package dev.fluxkey.ime.view

import android.animation.ValueAnimator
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
        rig.idle(600)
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
    fun aSlowTapOnTheEmojiKeyIsStillATap() {
        rig.view.hasVoiceKey = true
        rig.down(rig.x(0.19f), rig.row(3))
        rig.idle(350)
        rig.up()
        assertEquals(KeyboardMode.EMOJI, rig.view.mode)
        assertEquals(emptyList<String>(), rig.listener.edits)
    }

    @Test
    fun aTapThatWasMeantForItTypesNothing() {
        rig.view.openVoice()
        rig.draw()
        val spots = listOf(panel.cancelRect, panel.doneRect).map { it.centerX() to it.centerY() } + (rig.x(0.5f) to panel.doneRect.top * 0.5f)
        for ((x, y) in spots) {
            rig.view.openVoice()
            rig.view.closeVoice()
            rig.idle(300)
            rig.tap(x, y)
            assertEquals(emptyList<String>(), rig.listener.edits)
            assertEquals(KeyboardMode.QWERTY, rig.view.mode)
        }
        rig.idle(200)
        rig.tap(spots[2].first, spots[2].second)
        assertEquals(1, rig.listener.edits.size)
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
    fun aTapThatComesTooLateForAButtonTypesNothing() {
        rig.view.openVoice()
        rig.draw()
        val y = panel.doneRect.centerY()
        val enter = panel.doneRect.left + panel.doneRect.width() * 0.8f
        // It closes by itself, and the finger is on its way.
        rig.view.closeVoice()
        for (x in listOf(enter, panel.doneRect.centerX(), panel.cancelRect.centerX(), rig.x(0.5f))) {
            rig.tap(x, if (x == rig.x(0.5f)) panel.doneRect.top * 0.5f else y)
        }
        assertEquals(emptyList<String>(), rig.listener.edits)
        assertEquals(KeyboardMode.QWERTY, rig.view.mode)
        // The other keys work at once.
        rig.tap(rig.x(0.05f), rig.row(0))
        assertEquals(listOf("letter q"), rig.listener.edits)
        rig.idle(600)
        rig.tap(enter, y)
        assertEquals(listOf("letter q", "enter"), rig.listener.edits)
    }

    @Test
    fun afterAButtonOnlyASecondTapOnItTypesNothing() {
        rig.view.openVoice()
        rig.draw()
        val y = panel.doneRect.centerY()
        rig.tap(panel.doneRect.centerX(), y)
        rig.view.closeVoice()
        rig.tap(panel.doneRect.centerX(), y)
        assertEquals(listOf("voiceDone"), rig.listener.edits)
        rig.tap(rig.x(0.5f), panel.doneRect.top * 0.5f)
        assertEquals(2, rig.listener.edits.size)
        assertTrue(rig.listener.edits.last().startsWith("letter"))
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
            rig.tap(p.doneRect.centerX(), rig.view.height - 47 * rig.dp)
            rig.tap(p.cancelRect.centerX(), rig.view.height - 47 * rig.dp)
            assertEquals(listOf("voiceDone", "voiceCancel"), rig.listener.edits)
        }
    }

    private fun frames(ms: Int) = repeat(ms / 16) {
        rig.idle(16)
        rig.draw()
    }

    @Test
    fun theTextStaysForAMomentAndTheKeysWorkMeanwhile() {
        rig.view.openVoice()
        frames(400)
        panel.level = 1f
        panel.text = "Hello there"
        frames(1000)
        panel.isFinishing = true
        frames(200)
        rig.view.closeVoice()
        frames(48)
        assertTrue(panel.isLeaving)
        rig.tap(rig.x(0.05f), rig.row(0))
        assertEquals(listOf("letter q"), rig.listener.edits)
        // Whoever types has read it.
        frames(500)
        assertFalse(panel.isLeaving)
    }

    @Test
    fun aSecondTapOnDoneIsNotEnter() {
        rig.view.openVoice()
        frames(400)
        rig.tap(panel.doneRect.centerX(), panel.doneRect.centerY())
        panel.isFinishing = true
        panel.text = "This has yet to be written"
        rig.view.closeVoice()
        frames(300)
        rig.tap(panel.doneRect.right - 5, panel.doneRect.centerY())
        assertEquals(listOf("voiceDone"), rig.listener.edits)
        frames(2500)
        assertFalse(panel.isLeaving)
        rig.tap(panel.doneRect.right - 5, panel.doneRect.centerY())
        assertEquals(listOf("voiceDone", "enter"), rig.listener.edits)
    }

    @Test
    fun evenALongFinalTextLeavesInTime() {
        rig.view.openVoice()
        frames(400)
        panel.isFinishing = true
        panel.text = "Nothing was heard of it before, but there is a whole lot of text now, and more than anybody could write"
        rig.view.closeVoice()
        frames(2000)
        assertFalse(panel.isLeaving)
    }

    @Test
    fun itCanBeOpenedAgainOnItsWayOutAndStartsWithAnEmptyPage() {
        for (isKept in listOf(true, false)) {
            rig.view.openVoice()
            frames(400)
            panel.text = "Hello"
            frames(300)
            rig.view.closeVoice(isKept)
            frames(96)
            rig.view.openVoice()
            assertEquals("", panel.text)
            assertFalse(panel.isLeaving)
            frames(500)
            assertTrue(panel.isOpen)
        }
        rig.view.closeVoice()
        frames(500)
        assertFalse("there was nothing to read", panel.isLeaving)
    }

    @Test
    fun aLineThrownAwayOnItsWayRoundTheBendFallsStraight() {
        rig.view.openVoice()
        frames(400)
        panel.level = 1f
        val words = "There is more than one line of this to be written down here".split(" ")
        var said = 1
        var wait = 0
        while (panel.page.turn !in 0.2f..0.8f) {
            assertTrue("it never turned", wait++ < 400)
            if (wait % 8 == 0) said = minOf(words.size, said + 1)
            panel.text = words.take(said).joinToString(" ")
            frames(16)
        }
        rig.view.closeVoice(false)
        assertTrue("it is still seen", panel.page.turn > 0f)
        frames(160)
        assertEquals(0f, panel.page.turn)
        frames(600)
        assertFalse(panel.isLeaving)
    }

    @Test
    fun whoSwitchedAnimationsOffHasTheWordsAndTheKeysInOneFrame() {
        val scale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
        scale.invoke(null, 0f)
        try {
            rig.view.openVoice()
            rig.draw()
            panel.level = 0.7f
            panel.text = "Hello there"
            rig.draw()
            rig.view.closeVoice()
            rig.draw()
            assertFalse(panel.isLeaving)
        } finally {
            scale.invoke(null, 1f)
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
