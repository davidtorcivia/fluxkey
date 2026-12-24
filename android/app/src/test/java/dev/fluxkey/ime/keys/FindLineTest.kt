package dev.fluxkey.ime.keys

import android.os.Looper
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
import org.robolectric.Shadows.shadowOf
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
            yeah 👍 ok 👌 thankyou 🙏 ty 🙏 thx 🙏 np 👍 plusone 👍 +1 👍 paper 📄 shock 😱 storm ⛈️ rainy 🌧️ sofa 🛋️ work 💻 sea 🌊 call 📞 date 📅
            idk 🤷 gn 😴 wine 🍷 water 💧 hungry 😋 win 🏆 scared 😱 hope 🤞 he ❤️ eu 🇪🇺 cop ©
            lock 🔒 time ⏰ time ⏰ music 🎶 flag 🚩 usa 🇺🇸 uk 🇬🇧 shrug 🤷 icecream 🍦 milk 🥛 bag 👜 light 💡 dance 💃 money 💰 note 🎶
            korea 🇰🇷 chilli 🌶️ chili 🌶️ chips 🍟 tax 🧾 taxi 🚕 grass 🌿 hail 🌨️ price 🏷️ salary 💰 error ❌ wifi 📶 download ⬇️ upload ⬆️
            busy 📅 motorbike 🏍️ temperature 🌡️ rolleyes 🙄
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
            assertTrue(name, state.results.isNotEmpty() && state.results.size <= 16)
            assertTrue(name, state.results.none { it.label.isBlank() || it.insert.isEmpty() })
            assertEquals(name, state.results.size, state.results.map { it.insert.removeSuffix("\uFE0F") }.toSet().size)
        }
    }

    @Test
    fun theGridIsFilledWithWhatFits() {
        assertEquals("❤️ 🩷 🧡 💛 💚 🩵 💙 💜 🤎 🖤 🤍 ♥ ♡ 💔 💕 💖".split(' '), find("heart"))
        assertEquals(16, find("arrow").size)
        assertEquals("a word begun can become much", 16, find("hea").size)
        // A word that is known has no longer ones behind it, and one letter only what was chosen for it.
        assertEquals(listOf("🔑", "🗝️", "🔐", "🔓", "🎹"), find("key").take(5))
        assertFalse(find("key").any { it.startsWith("#") })
        assertFalse("pensive" , "😔" in find("pen"))
        assertFalse("brainy", "🤓" in find("rainy"))
        for (c in 'a'..'z') assertTrue("$c", find("$c").size in 7..8)
        assertEquals("🍦", find("icecream").first())
    }

    @Test
    fun everyEmojiInTheTableIsOneThatIsKnown() {
        val unknown = SignNames.names.flatMap { SignNames.named(it)!!.signs }.filter { SignNames.isEmoji(it) && !EmojiCatalog.has(it) }.toSet()
        assertEquals(emptySet<String>(), unknown)
        val asSigns = SignNames.names.flatMap { SignNames.named(it)!!.signs }.filter { !SignNames.isEmoji(it) && EmojiCatalog.has(it) }.toSet()
        assertEquals(emptySet<String>(), asSigns)
    }

    @Test
    fun anEmojiThatThePhoneCannotDrawIsLeftOut() {
        val byText = EmojiCatalog::class.java.getDeclaredField("byText").apply { isAccessible = true }
        val all = byText.get(EmojiCatalog) as Map<*, *>
        byText.set(EmojiCatalog, all - "🩷")
        try {
            assertEquals(listOf("❤️", "🧡"), find("heart").take(2))
        } finally {
            byText.set(EmojiCatalog, all)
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
    fun whatIsMarkedStaysMarkedWhenTheEmojiCome() {
        val entries = EmojiCatalog::class.java.getDeclaredField("entries").apply { isAccessible = true }
        val all = entries.get(EmojiCatalog)
        fun findEarly(text: String, moves: Int = 0) {
            entries.set(EmojiCatalog, emptyList<Any>())
            line = FindLine(app, prefs)
            var shown: LineState? = null
            line.onChange = { shown = line.state }
            find(text)
            repeat(moves) { line.on(LineEvent.Next) }
            val seen = line.state!!
            entries.set(EmojiCatalog, all)
            repeat(200) {
                Thread.sleep(5)
                shadowOf(Looper.getMainLooper()).idle()
                if (shown != null) return@repeat
            }
            assertEquals("the screen is told", line.state, shown)
            if (seen.results.isNotEmpty()) assertEquals(seen.results[seen.chosen], line.state!!.results[line.state!!.chosen])
            assertTrue(line.state!!.results.size > seen.results.size)
        }
        findEarly("fire")
        assertEquals("🔥", line.on(LineEvent.Take))
        findEarly("check")
        assertEquals("✅", line.on(LineEvent.Take))
        findEarly("sci")
        findEarly("mon", 2)
        val marked = line.state!!.run { results[chosen].insert }
        assertEquals(marked, line.on(LineEvent.Take))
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
    fun aFingerTakesAnyOfThem() {
        val all = find("arrow")
        assertEquals(all[5], line.on(LineEvent.Pick(5)))
        assertFalse(line.isOpen)
        assertNull(line.on(LineEvent.Pick(0)))
        assertEquals("it is a choice like others", all[5], find("").first())
        assertNull("nothing is there", line.on(LineEvent.Pick(16)))
        assertTrue(line.isOpen)
        val mine = find("")[3]
        assertEquals(mine, line.on(LineEvent.Pick(3)))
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

    /** What Space would write now. */
    private fun marked() = line.state!!.run { results.getOrNull(chosen)?.insert }

    @Test
    fun theEmptyLineHasTheLastChoicesAndThenWhatMostPeopleWant() {
        val popular = find("")
        assertEquals(16, popular.size)
        assertEquals("€", popular[4])
        assertEquals("nobody has chosen anything", -1, line.state!!.chosen)
        assertEquals("so nothing is a surprise", " ", line.on(LineEvent.Take))
        assertFalse(line.isOpen)
        assertEquals(popular, find(""))
        line.on(LineEvent.Next)
        assertEquals("unless it was marked by hand", popular[0], marked())
        line.on(LineEvent.Close)

        prefs.recordRecentEmoji("🦊")
        assertEquals("only what was chosen on glass, not what was there before", listOf("🦊") + popular.dropLast(1), find(""))
        assertEquals("🦊", marked())
        listOf("euro", "fire", "degree").forEach(::take)
        val mine = find("")
        assertEquals(listOf("°", "🔥", "€", "🦊"), mine.take(4))
        assertEquals("°", marked())
        assertEquals(16, mine.toSet().size)
        // One that is there already does not push the others around.
        take("euro")
        assertEquals(mine, find(""))
        assertEquals("€", marked())
        assertEquals("€", line.on(LineEvent.Take))
        assertEquals("the emoji keyboard has it as well", "🔥", prefs.getRecentEmojis().first())
    }

    @Test
    fun theFirstPlacesStayAndTheOldestGo() {
        val taken = "arrow heart star infinity half section copyright pi yen sharp omega beta gamma dagger bullet cent tilde".split(' ').map { take(it)!! }
        val all = find("")
        assertEquals(taken.takeLast(16).reversed(), all)
        // From the second row it comes to the front, from the first it does not move.
        take("copyright")
        assertEquals(listOf("©") + (all - "©"), find(""))
        val now = find("")
        take("cent")
        assertEquals(now, find(""))
        assertEquals("¢", marked())
        line = FindLine(app, prefs)
        assertEquals(now, find(""))
        assertEquals("tomorrow as well", "¢", marked())
    }

    @Test
    fun aPasswordFindsNoSnippetsAndMarksNothingByItself() {
        prefs.putSnippet("adr", "12 Long Street")
        prefs.putSnippet("star", "Starting now")
        prefs.recordRecentEmoji("🦊")
        take("adr")
        assertTrue("12 Long Street" in find("") && "Starting now" in find("star"))
        line.on(LineEvent.Close)
        line.isPrivate = true
        line.isSecret = true
        for (text in listOf("", "adr", "ad", "star", "st")) assertFalse(text, find(text).any { it == "12 Long Street" || it == "Starting now" })
        find("")
        assertEquals(-1, line.state!!.chosen)
        assertEquals(" ", line.on(LineEvent.Take))
        assertEquals("⭐", take("star"))
        line.isPrivate = false
        line.isSecret = false
        assertEquals("nothing was learned", "12 Long Street", find("").let { marked() })
    }

    @Test
    fun aBackupCanComeWhileItRuns() {
        repeat(2) { find("arrow"); line.on(LineEvent.Next); line.on(LineEvent.Take) }
        val saved = prefs.exportSettings()
        repeat(2) { find("arrow"); line.on(LineEvent.Next); line.on(LineEvent.Next); line.on(LineEvent.Take) }
        take("euro")
        prefs.importSettings(saved)
        assertEquals("←", find("arrow").first())
        assertEquals("←", find("").first())
        assertFalse("€" == find("")[1])
        prefs.importSettings(org.json.JSONObject("""{"line_recent":null,"line_meanings":null}"""))
        assertEquals("→", find("arrow").first())
        find("")
        assertEquals(-1, line.state!!.chosen)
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
        find("")
        assertEquals(-1, line.state!!.chosen)
        assertEquals(emoji, prefs.getRecentEmojis())
        assertEquals("", prefs.lineRecent + prefs.lineMeanings)
    }

    @Test
    fun whatIsKeptIsSmallAndHasNoTextOfASnippet() {
        prefs.putSnippet("addr", "Secret Street")
        take("addr")
        val letters = ('a'..'z').flatMap { a -> ('a'..'z').map { "$a$it" } }
        for (two in letters) take(two)
        val kept = prefs.lineRecent + "\n" + prefs.lineMeanings
        assertFalse("Secret" in kept)
        assertTrue("${kept.length}", kept.length < 4000)
        // The ones that were not used for long are gone, the last ones are not.
        assertTrue("\nzz\t" in kept)
        assertFalse("\naa\t" in kept)
    }

    @Test
    fun aBrokenFileIsNoTrouble() {
        prefs.lineRecent = "\n\n€\n"
        prefs.lineMeanings = "\n\t\t\nx\n a\tb\narrow\t←\t←\n\t\t\t"
        assertEquals("←", find("arrow").first())
        assertEquals("€", find("").first())
    }
}
