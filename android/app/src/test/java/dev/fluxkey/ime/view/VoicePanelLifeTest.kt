package dev.fluxkey.ime.view

import android.animation.ValueAnimator
import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import dev.fluxkey.ime.Calligraphy
import dev.fluxkey.ime.KeyboardMode
import dev.fluxkey.ime.VoicePanel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode
import java.io.FileNotFoundException

/** What can come in between while the user dictates and right after it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VoicePanelLifeTest {
    private var rig = KeyboardRig()
    private val panel get() = rig.view.voicePanel
    private val bitmap = Bitmap.createBitmap(rig.view.width, rig.view.height, Bitmap.Config.ARGB_8888)

    @After
    fun animationsOn() = animate(1f)

    private fun animate(scale: Float) {
        ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType).invoke(null, scale)
    }

    private fun frames(ms: Int, canvas: Canvas = Canvas(bitmap)) = repeat(ms / 16) {
        rig.idle(16)
        rig.view.draw(canvas)
    }

    private fun shot() = bitmap.copy(Bitmap.Config.ARGB_8888, false)

    private fun type(label: String) = rig.view.keyLayout.keys.first { it.label.equals(label, true) }.rect.let { rig.tap(it.centerX(), it.centerY()) }

    /** Writes [live], and ends by itself with [final]. */
    private fun dictate(live: String, final: String = live) {
        rig.view.openVoice()
        frames(400)
        panel.text = live
        frames(2600)
        panel.isFinishing = true
        frames(96)
        panel.text = final
        rig.view.closeVoice()
    }

    // --- The keys come back

    @Test
    fun theKeysComeBackAlthoughFramesAreMissing() {
        frames(16)
        val keys = shot()
        // One slow frame, or hidden, or the screen was off.
        for (gap in listOf(140L, 180L, 3000L)) for (after in listOf(0, 48, 300)) {
            dictate("See you at the lake")
            frames(after)
            rig.idle(gap)
            frames(1500)
            assertFalse("$gap ms, $after ms after its end", panel.isLeaving)
            assertTrue("$gap ms, $after ms after its end", bitmap.sameAs(keys))
        }
    }

    // --- Who types at once

    @Test
    fun whoTypesAtOnceLosesNoLetter() {
        dictate("See you")
        frames(80)
        "what".forEach { type(it.toString()) }
        assertEquals(listOf("letter w", "letter h", "letter a", "letter t"), rig.listener.edits)
    }

    @Test
    fun theKeysInTheMiddleWorkWhileTheTextCanStillBeRead() {
        dictate("We should meet tomorrow", "We should meet tomorrow with the others")
        frames(608)
        assertTrue(panel.isLeaving)
        type("h")
        assertEquals(listOf("letter h"), rig.listener.edits)
    }

    @Test
    fun whoIsSomewhereElseCanTypeAtOnce() {
        dictate("We should meet tomorrow", "We should meet tomorrow with the others")
        panel.leaveNow()
        frames(100)
        type("h")
        assertEquals(listOf("letter h"), rig.listener.edits)
    }

    @Test
    fun itCanBeStartedAgainAsSoonAsItHasEnded() {
        rig.view.hasVoiceKey = true
        for (after in listOf(0, 80, 480, 1008)) {
            dictate("We should meet tomorrow", "We should meet tomorrow with the others")
            rig.listener.events.clear()
            frames(after)
            rig.down(rig.x(0.19f), rig.row(3))
            frames(700)
            rig.up()
            assertEquals("$after ms", listOf("voice"), rig.listener.edits)
            assertEquals(KeyboardMode.QWERTY, rig.view.mode)
            frames(2000)
        }
        // But a tap was for Cancel.
        dictate("See you")
        rig.listener.events.clear()
        rig.tap(rig.x(0.19f), rig.row(3))
        assertEquals(emptyList<String>(), rig.listener.edits)
        assertEquals(KeyboardMode.QWERTY, rig.view.mode)
        // Another finger ends it.
        frames(2000)
        dictate("See you")
        rig.listener.events.clear()
        rig.down(rig.x(0.19f), rig.row(3))
        rig.down(rig.x(0.05f), rig.row(0), id = 1)
        frames(700)
        rig.up(1)
        rig.up(0)
        assertEquals(emptyList<String>(), rig.listener.edits)
        assertEquals(KeyboardMode.QWERTY, rig.view.mode)
    }

    @Test
    fun symbolsHeldRightAfterItsEndGoWithTheFinger() {
        dictate("See you")
        rig.down(rig.x(0.05f), rig.row(3))
        frames(700)
        assertEquals(KeyboardMode.SYMBOLS_1, rig.view.mode)
        rig.up()
        assertEquals(KeyboardMode.QWERTY, rig.view.mode)
    }

    // --- What is on the page

    private fun speak(text: String) {
        val words = text.split(" ")
        for (i in words.indices) {
            panel.text = words.take(i + 1).joinToString(" ")
            frames(320)
        }
    }

    private val long = "one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen " +
        "eighteen nineteen twenty and then again one more line of it to be sure that the first ones have left the page"

    private fun assertIsEndOf(text: String, atLeast: Int) {
        val seen = panel.page.lines().joinToString(" ")
        assertTrue("page '$seen'", text.endsWith(seen) && seen.split(" ").size >= atLeast)
    }

    @Test
    fun aFinalTextOfOtherWordsIsOnThePage() {
        val words = long.split(" ")
        val other = "but nobody could have known what a mess would come out of that machine once it was left alone".split(" ")
        for (final in listOf(
            other.joinToString(" "), (words.dropLast(12) + other.take(12)).joinToString(" "), words.dropLast(20).joinToString(" "), "Hello.",
        )) {
            rig.view.openVoice()
            frames(400)
            speak(long)
            frames(1500)
            assertFalse("the first line has left the page", panel.page.lines().any { "three" in it.split(" ") })
            panel.isFinishing = true
            frames(96)
            panel.text = final
            rig.view.closeVoice()
            frames(960)
            assertIsEndOf(final, minOf(8, final.split(" ").size))
            frames(2000)
            assertFalse(panel.isLeaving)
        }
    }

    @Test
    fun aPageThatWasEmptiedIsWrittenOnAgain() {
        rig.view.openVoice()
        frames(400)
        speak(long)
        panel.text = ""
        frames(1000)
        for (text in listOf("Hello", "Hello again to all", "Hello again to all of you out there")) {
            panel.text = text
            frames(1500)
        }
        assertEquals("Hello again to all of you out there", panel.page.lines().joinToString(" "))
    }

    @Test
    fun aCorrectionHeardOnceIsOnThePageInTheEnd() {
        rig.view.openVoice()
        frames(400)
        speak("I started building after emerged previous branch and then we went home")
        frames(1500)
        val final = "I started felling after emerged previous branch and then we went home"
        panel.text = final
        frames(96)
        panel.isFinishing = true
        frames(300)
        assertTrue("it is not certain yet", "building" in panel.page.lines().joinToString(" "))
        panel.text = final
        rig.view.closeVoice()
        frames(300)
        assertEquals(final, panel.page.lines().joinToString(" "))
    }

    @Test
    fun whatIsHeardOnlyAtTheEndCanStillBeRead() {
        rig.view.openVoice()
        frames(400)
        panel.text = "Yes"
        rig.view.closeVoice()
        frames(300)
        assertEquals(listOf("Yes"), panel.page.lines())
        frames(3000)
        assertFalse(panel.isLeaving)
    }

    // --- Its size and motion

    @Test
    fun theVoiceIsSeenWithoutAnimations() {
        animate(0f)
        rig.view.openVoice()
        for (text in listOf("", "Hello there")) {
            panel.text = text
            panel.level = 0f
            frames(32)
            val quiet = shot()
            panel.level = 1f
            frames(32)
            assertFalse(text, bitmap.sameAs(quiet))
        }
    }

    @Test
    fun theLinesFollowTheHeightOfTheKeyboard() {
        fun pitch(of: Any) = of.javaClass.getDeclaredField("pitch").apply { isAccessible = true }.getFloat(of)
        for (height in listOf(260, 280, 260)) {
            rig.prefs.keyboardHeightDp = height
            rig.view.applyPrefs()
            rig.layout()
            rig.view.openVoice()
            rig.draw()
            assertEquals(pitch(panel), pitch(panel.page), 0.01f)
            rig.view.closeVoice()
            rig.idle(1000)
            rig.draw()
        }
    }

    @Test
    fun noSizeIsTooSmall() {
        for (width in listOf(1, 40, 100, 125, 130, 200)) for (height in listOf(1, 60, 756)) {
            rig.view.layout(0, 0, width, height)
            rig.view.openVoice()
            frames(100)
            panel.level = 1f
            panel.text = "Hello there my friend"
            frames(300)
            rig.view.closeVoice()
            frames(300)
        }
    }

    // --- Something is wrong

    private fun set(name: String, value: Any?) =
        VoicePanel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(null, value)

    private fun loaded() = VoicePanel::class.java.getDeclaredField("loaded").apply { isAccessible = true }.get(null) as Calligraphy?

    /** Dictates to the end, and to the keys, and again. Says whether the words were to be seen. */
    private fun dictateAnyway(canvas: Canvas = Canvas(bitmap)) {
        repeat(2) {
            rig.view.openVoice()
            Thread.sleep(50)
            frames(480, canvas)
            val empty = shot()
            panel.text = "we go"
            frames(480, canvas)
            panel.text = "we go home"
            frames(1500, canvas)
            panel.level = 0f
            // There is more to see than a line.
            var ink = 0
            for (y in 0 until panel.doneRect.top.toInt() - 8 step 2) for (x in 0 until bitmap.width step 2) if (bitmap.getPixel(x, y) != empty.getPixel(x, y)) ink++
            assertTrue("$ink", ink > 300)
            panel.isFinishing = true
            frames(96, canvas)
            panel.text = "We go home."
            rig.view.closeVoice()
            frames(2000, canvas)
            assertFalse(panel.isLeaving)
            type("q")
            assertEquals("letter q", rig.listener.edits.last())
        }
    }

    @Test
    fun withoutItsHandItSetsTheWordsInType() {
        var isGone = false
        val host = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun getAssets(): AssetManager = if (isGone) throw FileNotFoundException("calligraphy/hand.bin") else super.getAssets()
        }
        try {
            for (scale in listOf(1f, 0f)) {
                rig = KeyboardRig(host = host)
                isGone = true
                set("loaded", null)
                set("isBroken", false)
                animate(scale)
                dictateAnyway()
                assertNull(loaded())
                isGone = false
            }
        } finally {
            set("isBroken", false)
        }
    }

    @Test
    fun aPageThatCannotBeWrittenDoesNotEndTheDictation() {
        rig.view.openVoice()
        panel.text = "we"
        val glyphs = Calligraphy::class.java.getDeclaredField("glyphs").apply { isAccessible = true }.get(loaded()) as HashMap<*, *>
        // Every small letter at the beginning of a word needs it.
        val i = glyphs.remove('i')!!
        try {
            for (scale in listOf(1f, 0f)) {
                animate(scale)
                dictateAnyway()
            }
        } finally {
            @Suppress("UNCHECKED_CAST")
            (glyphs as HashMap<Any, Any>)['i'] = i
        }
    }

    @Test
    fun aPageThatCannotBeDrawnDoesNotEndTheDictation() {
        val canvas = object : Canvas(bitmap) {
            override fun drawVertices(
                mode: VertexMode, vertexCount: Int, verts: FloatArray, vertOffset: Int, texs: FloatArray?, texOffset: Int, colors: IntArray?,
                colorOffset: Int, indices: ShortArray?, indexOffset: Int, indexCount: Int, paint: Paint,
            ) = error("not here")
        }
        for (scale in listOf(1f, 0f)) {
            animate(scale)
            val saves = canvas.saveCount
            dictateAnyway(canvas)
            assertEquals(saves, canvas.saveCount)
        }
        // The next one has its page again.
        animate(1f)
        rig.view.openVoice()
        frames(400)
        panel.text = "Hello there"
        frames(1500)
        assertEquals(listOf("Hello there"), panel.page.lines())
    }
}
