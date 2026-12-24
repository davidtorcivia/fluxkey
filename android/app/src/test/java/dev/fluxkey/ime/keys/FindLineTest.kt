package dev.fluxkey.ime.keys

import android.content.Context
import dev.fluxkey.ime.EmojiCatalog
import dev.fluxkey.ime.FluxPrefs
import dev.fluxkey.ime.view.EmojiFont
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(shadows = [EmojiFont::class])
class FindLineTest {
    private val app = RuntimeEnvironment.getApplication()
    private val prefs = FluxPrefs(app)
    private var line = FindLine(app, prefs)

    @Before
    fun loadEmoji() = EmojiCatalog.load(app.assets)

    private fun type(text: String) = text.forEach { assertNull(line.on(LineEvent.Type(it.toString()))) }

    private fun find(text: String): List<String> {
        line.on(LineEvent.Open)
        type(text)
        return line.state!!.results.map { it.insert }
    }

    private fun take(text: String): String? {
        find(text)
        return line.on(LineEvent.Take)
    }

    // --- What is found

    @Test
    fun theFirstResultIsWhatPeopleMean() {
        val wanted = """
            euro € eur € dollar $ pound £ yen ¥ cent ¢ rupee ₹ bitcoin ₿ percent % degree ° deg ° celsius °C and & at @ hash #
            pipe | backslash \ slash / tilde ~ caret ^ backtick ` underscore _ asterisk * equals = less < greater > brace { bracket [
            paren ( arrow → arr → right → left ← up ↑ down ↓ bullet • bul • dot • dots … ellipsis … dash – emdash — endash – section §
            sec § paragraph ¶ copyright © cop © tm ™ registered ® half ½ quarter ¼ third ⅓ threequarters ¾ fraction ½ times × x × multiply ×
            divide ÷ plus + minus − plusminus ± notequal ≠ noteq ≠ atleast ≥ atmost ≤ approx ≈ infinity ∞ inf ∞ pi π sqrt √ sum Σ micro µ
            ohm Ω omega Ω delta Δ alpha α squared ² cubed ³ m2 m² co2 CO₂ checkmark ✓ tick ✓ check ✅ checkbox ☐ xmark ✗ quote “
            apostrophe ’ interrobang ‽ dagger † inch ″ umlaut ä eszett ß eacute é ntilde ñ male ♂ female ♀ command ⌘ enter ↵ triangle ▲
            circle ● square ■ careof ℅
            1/2 ½ 3/4 ¾ -> → <- ← => ⇒ <= ≤ >= ≥ != ≠ +- ± -- — ... … (c) © <3 ❤️ :) 🙂 :( 🙁 ;) 😉
            fire 🔥 heart ❤️ love ❤️ star ⭐ sun ☀️ car 🚗 dog 🐶 cat 🐱 pig 🐷 coffee ☕ beer 🍻 cake 🎂 party 🎉 thumbsup 👍 thanks 🙏
            sad 😭 angry 😡 think 🤔 sleep 😴 cool 😎 lol 😂 ha 😂 ok 👌 yes 👍 no 👎 hi 👋 poop 💩 eyes 👀 rocket 🚀 clap 👏 100 💯
            lock 🔒 time ⏰ time ⏰ music 🎶 flag 🚩 usa 🇺🇸 uk 🇬🇧 shrug 🤷 icecream 🍦 milk 🥛 bag 👜 light 💡 dance 💃 money 💰 note 🎶
        """.trim().split(Regex("\\s+")).chunked(2)
        assertTrue("${wanted.size}", wanted.size > 140)
        val wrong = wanted.mapNotNull { (name, sign) -> find(name).firstOrNull().let { if (it == sign) null else "$name: $it, not $sign" } }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun aSignFindsItselfAndItsRelatives() {
        assertEquals(listOf("(", "[", "{", "<"), find("("))
        assertEquals(listOf("$", "€", "£", "¥", "¢"), find("$"))
        assertEquals("\"", find("\"").first())
        // Every sign and digit that is printed on the keys, and nothing that has only to do with its name.
        for (c in "0123456789()_-+@*#/:;'\"?!,.") {
            val all = find(c.toString())
            assertEquals(c.toString(), all.first())
            assertTrue("$c finds only $all", all.size in 3..5)
        }
    }

    @Test
    fun everyNameFindsSomethingToWrite() {
        for (name in SignNames.names) {
            val state = find(name).let { line.state!! }
            assertTrue(name, state.results.isNotEmpty() && state.results.size <= 5)
            assertTrue(name, state.results.none { it.label.isBlank() || it.insert.isEmpty() })
            assertEquals(name, state.results.size, state.results.map { it.insert.removeSuffix("\uFE0F") }.toSet().size)
        }
    }

    @Test
    fun capitalsDoNotMatter() {
        assertEquals("€", find("Euro").first())
        assertEquals("Euro", line.state!!.typed)
    }

    @Test
    fun signsAreThereBeforeTheEmojiAre() {
        val entries = EmojiCatalog::class.java.getDeclaredField("entries").apply { isAccessible = true }
        val all = entries.get(EmojiCatalog)
        entries.set(EmojiCatalog, emptyList<Any>())
        try {
            assertEquals("€", find("euro").first())
            assertEquals(emptyList<String>(), find("fire"))
        } finally {
            entries.set(EmojiCatalog, all)
        }
        // They came just in time.
        assertEquals("🔥", line.on(LineEvent.Take))
    }

    @Test
    fun itIsFast() {
        val names = listOf("h", "s", "sm", "fire", "arrow", "thanks", "star", "notequal")
        repeat(20) { names.forEach(::find) }
        val times = List(200) { i ->
            line.on(LineEvent.Open)
            val from = System.nanoTime()
            line.on(LineEvent.Type(names[i % names.size]))
            System.nanoTime() - from
        }.sorted()
        assertTrue("${times[100]} ns", times[100] < 2_000_000)
    }

    // --- Taking

    @Test
    fun takingWritesTheResultAndCloses() {
        assertEquals("€", take("euro"))
        assertFalse(line.isOpen)
        assertNull(line.on(LineEvent.Take))
        find("arrow")
        line.on(LineEvent.Next)
        assertEquals(1, line.state!!.chosen)
        assertEquals("←", line.on(LineEvent.Take))
    }

    @Test
    fun nextComesBackToTheFirst() {
        val count = find("arrow").size
        repeat(count) { line.on(LineEvent.Next) }
        assertEquals(0, line.state!!.chosen)
        line.on(LineEvent.Next)
        type("s")
        assertEquals("other letters, other results", 0, line.state!!.chosen)
        find("xyzzy")
        line.on(LineEvent.Next)
        assertEquals(0, line.state!!.chosen)
    }

    @Test
    fun theLettersAreNeverLost() {
        find("Hello")
        assertEquals("Hello", line.on(LineEvent.KeepLetters))
        assertFalse(line.isOpen)
        assertEquals("nothing is found", "xyzzy", take("xyzzy"))
        val long = "thisissomebodywhodoesnotlookatthescreenatall"
        assertEquals(long, take(long))
        find("")
        assertNull(line.on(LineEvent.KeepLetters))
        assertFalse(line.isOpen)
    }

    @Test
    fun deletingAndClosing() {
        find("eu")
        line.on(LineEvent.Delete)
        assertEquals("e", line.state!!.typed)
        assertTrue(line.isOpen && !line.isEmpty)
        line.on(LineEvent.Delete)
        assertTrue(line.isOpen && line.isEmpty)
        line.on(LineEvent.Delete)
        assertFalse(line.isOpen)
        find("euro")
        line.on(LineEvent.Clear)
        assertEquals("", line.state!!.typed)
        assertNull(line.on(LineEvent.Close))
        assertNull(line.state)
        assertNull(line.on(LineEvent.Delete))
        assertNull(line.state)
    }

    @Test
    fun whatNobodyCouldSeeHasAName() {
        assertEquals("\t", find("tab").first())
        assertEquals("Tab", line.state!!.results.first().label)
        assertEquals("\u00A0", find("nbsp").first())
        assertEquals("No-break space", line.state!!.results.first().label)
    }

    // --- Snippets

    @Test
    fun snippetsAreFoundByTheirTrigger() {
        prefs.putSnippet("addr", "12 Long Street, 1st floor on the left\nSome Town")
        prefs.putSnippet("@@", "me@example.com")
        prefs.putSnippet("euro", "European")
        assertTrue("12 Long Street, 1st floor on the left\nSome Town" == take("ADDR"))
        find("addr")
        assertFalse('\n' in line.state!!.results.first().label)
        assertTrue(line.state!!.results.first().label.length <= 25)
        assertTrue(find("ad").any { it.startsWith("12 Long") })
        assertEquals("me@example.com", find("@@").first())
        assertTrue("me@example.com" in find("@"))
        assertEquals(listOf("European", "€"), find("euro").take(2))
        prefs.putSnippet("addr", "")
        assertFalse(find("addr").any { it.startsWith("12 Long") })
    }

    @Test
    fun manySnippetsLeaveRoomForTheRest() {
        for (i in 1..9) prefs.putSnippet("ar$i", "Snippet $i")
        assertEquals(2, find("ar").count { it.startsWith("Snippet") })
        assertTrue("→" in find("ar"))
    }

    // --- What was taken before

    @Test
    fun whatIsTakenTwiceForTheSameLettersStaysFirst() {
        fun takeLast(text: String): String {
            val all = find(text)
            repeat(all.size - 1) { line.on(LineEvent.Next) }
            assertEquals(all.last(), line.on(LineEvent.Take))
            return all.last()
        }
        val first = find("arrow").first()
        val mine = takeLast("arrow")
        assertEquals("once is not enough", first, find("arrow").first())
        assertEquals(mine, takeLast("arrow"))
        assertEquals(mine, find("arrow").first())
        assertEquals("other letters are something else", "→", find("arro").first())
        // One other choice does not take the place away, the second one does.
        val other = takeLast("arrow")
        assertEquals(mine, find("arrow").first())
        assertEquals(other, takeLast("arrow").also { find("arrow") })
        // It is there tomorrow.
        val before = find("arrow")
        line = FindLine(app, prefs)
        assertEquals(before, find("arrow"))
    }

    @Test
    fun anEmojiAndASnippetCanBeFirstTooAndFollowTheirChanges() {
        prefs.putSnippet("home", "1 Old Road")
        repeat(2) {
            find("ho")
            while (line.state!!.results[line.state!!.chosen].insert != "1 Old Road") line.on(LineEvent.Next)
            line.on(LineEvent.Take)
        }
        prefs.putSnippet("home", "2 New Road")
        assertEquals("2 New Road", find("ho").first())
        prefs.putSnippet("home", "")
        assertFalse(find("ho").any { "Road" in it })
        repeat(2) { take("wave") }
        prefs.setEmojiChoice("👋", "👋🏽")
        assertEquals("👋🏽", find("wave").first())
        assertEquals("👋🏽", find("").first())
    }

    @Test
    fun theEmptyLineHasTheLastChoices() {
        assertEquals("nobody has chosen anything", emptyList<String>(), find(""))
        assertNull(line.on(LineEvent.Take))
        prefs.recordRecentEmoji("🦊")
        assertEquals("🦊", find("").first())
        listOf("euro", "fire", "degree", "euro").forEach(::take)
        assertEquals(listOf("€", "°", "🔥", "🦊"), find("").take(4))
        assertEquals(5, find("").size)
        assertEquals("the emoji keyboard has it as well", "🔥", prefs.getRecentEmojis().first())
        find("")
        assertEquals("€", line.on(LineEvent.Take))
    }

    @Test
    fun nothingIsRememberedInAPrivateField() {
        val emoji = prefs.getRecentEmojis()
        line.isPrivate = true
        repeat(3) {
            find("arrow")
            line.on(LineEvent.Next)
            line.on(LineEvent.Take)
            take("fire")
        }
        line.isPrivate = false
        assertEquals("→", find("arrow").first())
        assertEquals(emptyList<String>(), find(""))
        assertEquals(emoji, prefs.getRecentEmojis())
        assertTrue(app.getSharedPreferences("fluxkey_line", Context.MODE_PRIVATE).all.isEmpty())
    }

    @Test
    fun whatIsKeptIsSmallAndHasNoTextOfASnippet() {
        prefs.putSnippet("addr", "Secret Street")
        take("addr")
        val letters = ('a'..'z').flatMap { a -> ('a'..'z').map { "$a$it" } }
        for (two in letters) take(two)
        val kept = app.getSharedPreferences("fluxkey_line", Context.MODE_PRIVATE).all.values.joinToString("\n")
        assertFalse("Secret" in kept)
        assertTrue("${kept.length}", kept.length < 4000)
        // The ones that were not used for long are gone, the last ones are not.
        assertTrue("\nzz\t" in kept)
        assertFalse("\naa\t" in kept)
    }

    @Test
    fun aBrokenFileIsNoTrouble() {
        app.getSharedPreferences("fluxkey_line", Context.MODE_PRIVATE).edit()
            .putString("recent", "\n\n€\n").putString("meanings", "\n\t\t\nx\n a\tb\narrow\t←\t←\n\t\t\t").commit()
        assertEquals("←", find("arrow").first())
        assertEquals("€", find("").first())
    }
}
