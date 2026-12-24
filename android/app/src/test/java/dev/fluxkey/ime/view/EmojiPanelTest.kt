package dev.fluxkey.ime.view

import android.graphics.RectF
import dev.fluxkey.ime.EmojiCatalog
import dev.fluxkey.ime.FieldKind
import dev.fluxkey.ime.FluxPrefs
import dev.fluxkey.ime.KeyboardMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The full list of emoji: what is in it, how it is found and how the panel offers it. */
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [EmojiFont::class])
class EmojiPanelTest {

    private val all get() = EmojiCatalog.CATEGORIES.drop(1).flatMap { it.emojis }

    /** Reads the list again, as in a new process. */
    private fun forget() {
        EmojiCatalog::class.java.getDeclaredField("entries").apply { isAccessible = true }.set(null, emptyList<Any>())
        for (c in EmojiCatalog.CATEGORIES) c.javaClass.getDeclaredField("emojis").apply { isAccessible = true }.set(c, emptyList<String>())
    }

    private fun load(missing: Set<String> = emptySet()) {
        forget()
        EmojiFont.missing = missing
        EmojiCatalog.load(RuntimeEnvironment.getApplication().assets)
    }

    private fun panel(setup: FluxPrefs.() -> Unit = {}): KeyboardRig {
        load()
        return KeyboardRig(setup = setup).apply { view.setMode(KeyboardMode.EMOJI) }
    }

    private fun KeyboardRig.open(category: String) =
        view.emojiPanel.selectCategory(EmojiCatalog.CATEGORIES.indexOfFirst { it.name == category })

    /** Scrolls a cell into view and returns its middle. */
    private fun KeyboardRig.find(emoji: String): Pair<Float, Float> {
        val panel = view.emojiPanel
        val index = panel.currentList().indexOf(emoji)
        assertTrue("$emoji is not in the open tab", index >= 0)
        val rect = RectF()
        while (panel.canScroll(false)) panel.scrollPage(false)
        while (!panel.cellBounds(index, rect) || rect.height() < 41f * dp) {
            assertTrue(panel.canScroll(true))
            panel.scrollPage(true)
        }
        return rect.centerX() to rect.centerY()
    }

    private fun KeyboardRig.hold(emoji: String) {
        val (x, y) = find(emoji)
        down(x, y)
        idle(400)
    }

    private val KeyboardRig.popup: RectF
        get() = view.emojiPanel.variants.javaClass.getDeclaredField("rect").apply { isAccessible = true }
            .get(view.emojiPanel.variants) as RectF

    /** Middle of a place in the popup. */
    private fun KeyboardRig.slot(rows: List<List<String>>, form: String): Pair<Float, Float> {
        val row = rows.indexOfFirst { form in it }
        return popup.left + popup.width() * (rows[row].indexOf(form) + 0.5f) / rows.maxOf { it.size } to
            popup.top + popup.height() * (row + 0.5f) / rows.size
    }

    // ---- The list ----

    @Test
    fun theWholeStandardIsThere() {
        load()
        val sizes = EmojiCatalog.CATEGORIES.drop(1).associate { it.name to it.emojis.size }
        assertTrue("$sizes", sizes.values.all { it > 80 })
        assertTrue("$sizes", all.size > 1700 && sizes.getValue("Flags") > 250)
        assertEquals(all.size, all.toSet().size)
        for (e in "🥲 🫣 🩷 💐 ⏰ 👶 💍 🐕 🚨 🚩 🇳🇱 🏴󠁧󠁢󠁳󠁣󠁴󠁿 🎅 🫩".split(' ')) assertTrue(e, e in all)
        val forms = all.flatMap { e -> EmojiCatalog.variants(e).flatten().ifEmpty { listOf(e) } }
        assertEquals(forms.size, forms.toSet().size)
        // Every fully-qualified emoji of version 18, the woman, the man and every skin tone included.
        assertEquals(3963, forms.size)
        for (e in EmojiCatalog.DEFAULT_RECENTS) assertTrue(e, e in all)
    }

    @Test
    fun whatThePhoneCannotDrawIsLeftOut() {
        load(setOf("🫩", "🧌", "👋🏽", "🤷‍♀️", "🤷‍♀", "🧑‍🩰", "❤️", "🧿"))
        assertFalse("🫩" in all || "🧌" in all || "🧑‍🩰" in all || "🧿" in all)
        // Only the form with the variation selector is unknown to this font.
        assertTrue("❤️" in all)
        assertEquals(listOf(listOf("👋", "👋🏻", "👋🏼", "👋🏾", "👋🏿")), EmojiCatalog.variants("👋"))
        assertFalse("🤷‍♀️" in EmojiCatalog.variants("🤷").flatten())
        assertFalse("🧌" in EmojiCatalog.search("troll"))
        load()
        assertTrue("🧌" in all)
    }

    @Test
    fun personsAndTonesAreBehindOneEmoji() {
        load()
        val shrugs = EmojiCatalog.variants("🤷")
        assertEquals(listOf("🤷", "🤷‍♂️", "🤷‍♀️"), shrugs.map { it.first() })
        assertEquals(listOf(6, 6, 6), shrugs.map { it.size })
        assertEquals(shrugs, EmojiCatalog.variants("🤷🏽‍♀️"))
        assertEquals("🤷", EmojiCatalog.gridEmoji("🤷🏽‍♀️"))
        assertEquals(listOf(listOf("🧞", "🧞‍♂️", "🧞‍♀️")), EmojiCatalog.variants("🧞"))
        assertEquals(26, EmojiCatalog.variants("🤝").flatten().size)
        assertEquals(emptyList<List<String>>(), EmojiCatalog.variants("🍕"))
        assertFalse("🤷‍♀️" in all)
    }

    @Test
    fun namesOfEveryForm() {
        load()
        for (e in all.flatMap { listOf(it) + EmojiCatalog.variants(it).flatten() }) {
            val name = EmojiCatalog.spokenName(e)
            // Letters of other languages are in the names of countries, a picture in none.
            assertTrue("$e -> $name", name.any { it.isLetter() } && name.none { it.isSurrogate() || it == '\u200D' })
        }
        assertEquals("woman shrugging: medium skin tone", EmojiCatalog.spokenName("🤷🏽‍♀️"))
        assertEquals("handshake: light skin tone, dark skin tone", EmojiCatalog.spokenName("🫱🏻‍🫲🏿"))
        assertEquals("flag: Côte d’Ivoire", EmojiCatalog.spokenName("🇨🇮"))
        // Before the list is there a reader still hears something.
        forget()
        assertEquals("pile of poo", EmojiCatalog.spokenName("💩"))
    }

    // ---- Search ----

    @Test
    fun everydayWordsFindTheirEmoji() {
        load()
        val first = mapOf(
            "lol" to "😂", "congrats" to "🎉", "love" to "❤️", "omg" to "😱", "thanks" to "🙏", "party" to "🎉",
            "dog" to "🐶", "christmas" to "🎄", "shrug" to "🤷", "facepalm" to "🤦", "yay" to "🎉", "sad" to "😭",
            "yes" to "👍", "no" to "👎", "uk" to "🇬🇧", "bus" to "🚌", "pill" to "💊", "baby" to "👶", "clock" to "⏰",
            "france" to "🇫🇷", "red heart" to "❤️", "thumbs up" to "👍", "kangaroo" to "🦘",
        )
        for ((word, emoji) in first) assertEquals(word, emoji, EmojiCatalog.search(word).firstOrNull())
        val among = mapOf(
            "sorry" to "🙏", "bird" to "🐦", "wedding" to "👰", "nervous" to "😰", "flag" to "🏳️", "ring" to "💍",
            "happy birthday" to "🎂", "sad" to "😢",
        )
        for ((word, emoji) in among) assertTrue(word, emoji in EmojiCatalog.search(word))
    }

    @Test
    fun searchTakesBeginningsAndSeveralWords() {
        load()
        assertTrue("🦘" in EmojiCatalog.search("kang"))
        assertEquals("🫶", EmojiCatalog.search("heart hands").first())
        assertEquals(EmojiCatalog.search("cat fa"), EmojiCatalog.search(" Cat  fa"))
        assertEquals(listOf("🤷‍♀️"), EmojiCatalog.search("woman shrug"))
        assertEquals(listOf("🤷"), EmojiCatalog.search("shrug"))
        assertTrue(EmojiCatalog.search("dogs").take(2).containsAll(listOf("🐶", "🐕")))
        assertTrue("🍦" in EmojiCatalog.search("icecream"))
        assertEquals(emptyList<String>(), EmojiCatalog.search("dog pizza"))
        assertEquals(emptyList<String>(), EmojiCatalog.search("qxz"))
        assertEquals(EmojiCatalog.DEFAULT_RECENTS, EmojiCatalog.search(" "))
    }

    @Test
    fun searchOnTheKeyboardTakesASpace() {
        val rig = panel()
        rig.view.enterEmojiSearch()
        val search = rig.view.emojiSearch
        for (c in "red") search.append(c)
        rig.tap(rig.x(0.45f), rig.row(3))
        rig.tap(rig.x(0.45f), rig.row(3))
        assertEquals("red ", search.queryText)
        for (c in "hea") search.append(c)
        assertEquals("❤️", search.topResult)
        repeat(7) { search.deleteLast() }
        rig.tap(rig.x(0.45f), rig.row(3))
        assertFalse(search.isActive)
        assertEquals(emptyList<String>(), rig.listener.edits)
    }

    // ---- Opening ----

    @Test
    fun theListLoadsWhileTheRecentEmojiAreShown() {
        forget()
        EmojiFont.missing = emptySet()
        val rig = KeyboardRig(setup = { recordRecentEmoji("🧑‍💻"); recordRecentEmoji("💃🏽") })
        rig.view.setMode(KeyboardMode.EMOJI)
        // Saved by an earlier version, and shown before there is a list.
        assertEquals(listOf("💃🏽", "🧑‍💻", "😂"), rig.view.emojiPanel.currentList().take(3))
        rig.open("People")
        val until = System.nanoTime() + 20_000_000_000
        while (!EmojiCatalog.isLoaded && System.nanoTime() < until) Thread.sleep(5)
        Thread.sleep(50)
        rig.idle(20)
        assertEquals("👋", rig.view.emojiPanel.currentList().first())
    }

    // ---- Skin tones and persons ----

    @Test
    fun holdSlideAndLiftPicksAFormAndKeepsIt() {
        val rig = panel()
        rig.open("People")
        val rows = EmojiCatalog.variants("🤷")
        rig.hold("🤷")
        assertTrue(rig.view.emojiPanel.variants.isOpen)
        val (x, y) = rig.slot(rows, "🤷🏽‍♀️")
        rig.move(0, x, y)
        rig.up()
        assertEquals(listOf("emoji 🤷🏽‍♀️"), rig.listener.edits)
        assertFalse(rig.view.emojiPanel.variants.isOpen)
        assertEquals("🤷🏽‍♀️", rig.prefs.getRecentEmojis().first())

        // From now on this one stands in the grid and in the search.
        val (cx, cy) = rig.find("🤷🏽‍♀️")
        rig.tap(cx, cy)
        assertEquals("emoji 🤷🏽‍♀️", rig.listener.edits.last())
        assertFalse("🤷" in rig.view.emojiPanel.currentList())
        rig.view.enterEmojiSearch()
        for (c in "shrug") rig.view.emojiSearch.append(c)
        assertEquals("🤷🏽‍♀️", rig.view.emojiSearch.topResult)

        // Until the plain one is picked again.
        rig.view.setMode(KeyboardMode.EMOJI)
        rig.hold("🤷🏽‍♀️")
        val (px, py) = rig.slot(rows, "🤷")
        rig.move(0, px, py)
        rig.up()
        assertEquals("emoji 🤷", rig.listener.edits.last())
        assertEquals(emptyMap<String, String>(), rig.prefs.getEmojiChoices())
    }

    @Test
    fun popupStaysForATapWhenTheFingerLiftsAtOnce() {
        val rig = panel()
        rig.open("People")
        rig.hold("👋")
        // A finger that rolls a little on its way up has not chosen anything.
        rig.move(0, rig.x(1f / 16f) + 14f * rig.dp)
        rig.up()
        assertTrue(rig.view.emojiPanel.variants.isOpen)
        assertEquals(emptyList<String>(), rig.listener.edits)
        val (x, y) = rig.slot(EmojiCatalog.variants("👋"), "👋🏿")
        rig.tap(x, y)
        assertEquals(listOf("emoji 👋🏿"), rig.listener.edits)

        // A tap next to it closes it and does nothing else.
        rig.hold("👋🏿")
        rig.up()
        rig.tap(rig.x(0.5f), rig.emojiBottomRow)
        assertFalse(rig.view.emojiPanel.variants.isOpen)
        assertEquals(1, rig.listener.edits.size)
        rig.tap(rig.x(0.5f), rig.emojiBottomRow)
        assertEquals("space", rig.listener.edits.last())
    }

    @Test
    fun popupIsNeverCutOff() {
        for (height in listOf(160, 280)) for (hand in 0..2) {
            val rig = panel { keyboardHeightDp = height; oneHandedMode = hand }
            rig.open("People")
            for (e in listOf("👋", "🖐️", "🤝", "🤷", "👪", "🧑‍🤝‍🧑")) {
                rig.hold(e)
                rig.up()
                val p = rig.popup
                val layout = rig.view.keyLayout
                assertTrue("$height $hand $e $p", p.left >= layout.dockLeft && p.right <= layout.dockRight)
                assertTrue("$height $hand $e $p", p.top >= 0f && p.bottom <= rig.view.height)
                rig.draw()
                rig.view.emojiPanel.cancelTouch()
            }
        }
    }

    @Test
    fun holdDoesNothingWithoutFormsOrWhileScrolling() {
        val rig = panel()
        rig.open("Food")
        rig.hold("🍕")
        assertFalse(rig.view.emojiPanel.variants.isOpen)
        rig.up()
        assertEquals(listOf("emoji 🍕"), rig.listener.edits)
        rig.open("People")
        rig.down(rig.x(0.5f), 180f * rig.dp)
        rig.swipe(0, 0f, -40f * rig.dp)
        rig.idle(500)
        assertFalse(rig.view.emojiPanel.variants.isOpen)
        rig.up()
        assertEquals(1, rig.listener.edits.size)
    }

    @Test
    fun privateFieldsRememberNoChoice() {
        val rig = panel()
        rig.view.setFieldContext(FieldKind.TEXT, incognito = true, password = false)
        rig.open("People")
        rig.hold("👋")
        val (x, y) = rig.slot(EmojiCatalog.variants("👋"), "👋🏿")
        rig.move(0, x, y)
        rig.up()
        assertEquals(listOf("emoji 👋🏿"), rig.listener.edits)
        assertEquals("👋", rig.view.emojiPanel.currentList().first())
        assertEquals(EmojiCatalog.DEFAULT_RECENTS, rig.prefs.getRecentEmojis())
    }

    @Test
    fun leavingThePanelClosesThePopup() {
        val rig = panel()
        rig.open("People")
        rig.hold("👋")
        rig.up()
        rig.view.setMode(KeyboardMode.QWERTY)
        rig.view.setMode(KeyboardMode.EMOJI)
        assertFalse(rig.view.emojiPanel.variants.isOpen)
    }

    // ---- Scrolling ----

    @Test
    fun aFastDragRunsOnAndATouchStopsIt() {
        val rig = panel()
        rig.open("People")
        val panel = rig.view.emojiPanel
        rig.down(rig.x(0.5f), 190f * rig.dp)
        rig.swipe(0, 0f, -80f * rig.dp)
        rig.up()
        val lifted = panel.cellIndexAt(rig.x(0.5f), 100f * rig.dp)
        repeat(10) { rig.idle(16); rig.draw() }
        val later = panel.cellIndexAt(rig.x(0.5f), 100f * rig.dp)
        assertTrue("$lifted -> $later", later > lifted + 8)
        rig.down(rig.x(0.5f), 100f * rig.dp)
        rig.idle(16)
        rig.draw()
        val stopped = panel.cellIndexAt(rig.x(0.5f), 100f * rig.dp)
        rig.idle(500)
        rig.draw()
        rig.up()
        rig.idle(100)
        rig.draw()
        assertEquals(stopped, panel.cellIndexAt(rig.x(0.5f), 100f * rig.dp))
        assertFalse(panel.variants.isOpen)
        assertEquals(emptyList<String>(), rig.listener.edits)
        rig.tap(rig.x(0.5f), 100f * rig.dp)
        assertEquals(1, rig.listener.edits.size)
        assertNotEquals("emoji 👋", rig.listener.edits.last())
    }

    // VERIFY
    @Test fun v1Swipe() {
        for (cat in listOf("People", "Food", "Recent")) for (dir in listOf(-1, 1)) for (ms in listOf(100L, 250L, 320L, 450L)) for (rest in listOf(false, true)) {
            val rig = panel()
            rig.open(cat)
            val (x, y) = if (cat == "Recent") rig.find("👍") else rig.x(if (dir < 0) 0.8f else 0.2f) to 100f * rig.dp
            rig.down(x, y)
            val total = 100f * rig.dp * dir
            if (rest) { for (i in 1..6) { rig.idle(10); rig.move(0, x + total * i / 6) }; rig.idle(ms) }
            else for (i in 1..10) { rig.idle(ms / 10); rig.move(0, x + total * i / 10) }
            rig.up()
            println("V1 $cat dir=$dir ms=$ms fastThenRest=$rest edits=${rig.listener.edits} popup=${rig.view.emojiPanel.variants.isOpen}")
        }
    }

    @Test fun v2Flags() {
        load()
        for (f in EmojiCatalog.CATEGORIES.last().emojis) {
            val n = EmojiCatalog.spokenName(f)
            if (!n.startsWith("flag: ")) continue
            val r = EmojiCatalog.search(n.removePrefix("flag: "))
            if (r.firstOrNull() != f) println("V2 '$n' first=${r.take(4).map { it + " " + EmojiCatalog.spokenName(it) }} own=${r.indexOf(f)}")
        }
        println("V2 england Enter-first ${EmojiCatalog.search("england").take(3).map(EmojiCatalog::spokenName)}")
        val rig = KeyboardRig(); rig.view.setMode(KeyboardMode.EMOJI); rig.view.enterEmojiSearch()
        for (c in "netherlands") rig.view.emojiSearch.append(c)
        rig.draw()
        val enter = rig.view.keyLayout.keys.first { it.action == dev.fluxkey.ime.KeyAction.ENTER }.rect
        rig.tap(enter.centerX(), enter.centerY())
        println("V2 enter edits=${rig.listener.edits.map { it + EmojiCatalog.spokenName(it.removePrefix("emoji ")) }}")
    }

    @Test fun v4Open() {
        val rig = panel()
        rig.view.emojiPanel.pickVariant("👍🏿")
        rig.view.enterEmojiSearch()
        val s = rig.view.emojiSearch
        rig.draw()
        println("V4 open=${s.results.take(5)}")
        val r = RectF().also { s.itemBounds(3, it) }
        s.append('x'); s.deleteLast()
        println("V4 after=${s.results.take(5)}")
        rig.view.setMode(KeyboardMode.EMOJI); rig.view.enterEmojiSearch(); rig.draw()
        rig.tap(r.centerX(), r.centerY())
        println("V4 tap results=${s.results.size} edits=${rig.listener.edits}")
    }

    @Test fun v1bShrug() {
        val rig = panel()
        rig.open("People")
        val (x, y) = rig.find("🤷")
        rig.down(x, y)
        val dx = (if (x > rig.view.width / 2) -100f else 100f) * rig.dp
        for (i in 1..6) { rig.idle(10); rig.move(0, x + dx * i / 6) }
        rig.idle(300)
        rig.move(0, x + dx * 1.05f)
        rig.up()
        println("V1b y=${y / rig.dp} dx=$dx edits=${rig.listener.edits.map { it + "=" + EmojiCatalog.spokenName(it.removePrefix("emoji ")) }} choices=${rig.prefs.getEmojiChoices().size}")
    }
}
