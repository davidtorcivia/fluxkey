package dev.fluxkey.ime.keys

import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.fluxkey.ime.EmojiCatalog
import dev.fluxkey.ime.FluxPrefs
import dev.fluxkey.ime.quotedShort
import kotlin.math.max

/** What [FindLine.on] gave last. */
internal enum class LineGift { LETTERS, SIGN, EMOJI, SNIPPET }

/**
 * The line in which signs, emoji and snippets are found by their names. It knows nothing of the screen or the text field:
 * [on] says what is to be written, and [state] what is to be seen.
 */
internal class FindLine(context: Context, private val prefs: FluxPrefs) {
    private val app = context.applicationContext ?: context
    private val choices = LineChoices(prefs)

    /** Null while it is closed. */
    var state: LineState? = null
        private set

    /** Nothing taken now may be remembered: a password or a private field. */
    var isPrivate = false

    /** A password: no snippets either, and nothing is marked before something was typed. */
    var isSecret = false

    /** [state] is another one, though nothing was typed: the emoji have come. */
    var onChange: () -> Unit = {}

    var gift = LineGift.LETTERS
        private set

    val isOpen: Boolean get() = state != null
    val isEmpty: Boolean get() = state?.typed.isNullOrEmpty()

    /** Something to take, and what it is remembered as. */
    private class Found(val id: String, val result: LineResult)

    private var found: List<Found> = emptyList()
    private var snippets: Map<String, String> = emptyMap()
    private var forms: Map<String, String> = emptyMap()

    /** The results were looked for before there were any emoji. */
    private var isWithoutEmoji = false
    private var isPreparing = false

    /** Loads what takes a moment, in the background. As soon as there are real keys, so that the first letters find something. */
    fun prepare() {
        if (isPreparing) return
        isPreparing = true
        Thread({
            runCatching {
                SignNames.named("")
                EmojiCatalog.load(app.assets)
                EmojiCatalog.search("smile")
            }
            Handler(Looper.getMainLooper()).post(::emojiCame)
        }, "line").apply { isDaemon = true }.start()
    }

    /** Returns what goes into the text now, or null. */
    fun on(event: LineEvent): String? {
        if (state == null) when (event) {
            LineEvent.Open -> {}
            is LineEvent.Type -> open()
            else -> return null
        }
        val typed = state?.typed.orEmpty()
        gift = LineGift.LETTERS
        when (event) {
            LineEvent.Open -> open()
            LineEvent.Close -> close()
            is LineEvent.Type -> show(typed + event.text)
            LineEvent.Delete -> if (typed.isEmpty()) close() else show(typed.substring(0, typed.offsetByCodePoints(typed.length, -1)))
            LineEvent.Clear -> show("")
            LineEvent.Next -> state?.let { if (it.results.isNotEmpty()) state = it.copy(chosen = (it.chosen + 1) % it.results.size) }
            LineEvent.Take -> return take(typed)
            is LineEvent.Pick -> return pick(event.index)
            LineEvent.KeepLetters -> {
                close()
                return typed.ifEmpty { null }
            }
        }
        return null
    }

    private fun open() {
        prepare()
        snippets = if (isSecret) emptyMap() else prefs.getSnippets()
        forms = prefs.getEmojiChoices()
        choices.read()
        show("")
    }

    private fun close() {
        state = null
        found = emptyList()
    }

    private fun show(typed: String) {
        isWithoutEmoji = typed.isNotEmpty() && !EmojiCatalog.isLoaded
        if (typed.isEmpty()) return showEmpty()
        found = search(typed)
        state = LineState(typed, found.map { it.result }, 0)
    }

    /** What was marked before stays marked, because the user may be about to take it. */
    private fun emojiCame() {
        val old = state ?: return
        if (!isWithoutEmoji) return
        val seen = found
        show(old.typed)
        if (seen.isNotEmpty()) {
            val marked = place(found, seen[old.chosen])
            if (marked < 0) found = seen
            state = LineState(old.typed, found.map { it.result }, if (marked < 0) old.chosen else marked)
        }
        onChange()
    }

    /** Where nothing was found, the letters are what was meant, or the space if there are none. */
    private fun take(typed: String): String? {
        if (found.isEmpty() && isWithoutEmoji && EmojiCatalog.isLoaded) show(typed)
        val choice = state?.let { found.getOrNull(it.chosen) }
        if (choice != null) return use(typed, choice)
        close()
        return typed.ifEmpty { " " }
    }

    private fun pick(index: Int): String? = found.getOrNull(index)?.let { use(state?.typed.orEmpty(), it) }

    private fun use(typed: String, choice: Found): String {
        close()
        gift = when (choice.id[0]) {
            LineChoices.SNIPPET -> LineGift.SNIPPET
            LineChoices.EMOJI -> LineGift.EMOJI
            else -> LineGift.SIGN
        }
        if (!isPrivate) {
            choices.remember(typed.lowercase(), choice.id)
            if (gift == LineGift.EMOJI) prefs.recordRecentEmoji(choice.result.insert)
        }
        return choice.result.insert
    }

    // ---- What there is ----

    /** The last choices, marked at the newest, and then what most people look for. */
    private fun showEmpty() {
        val all = Results()
        for (id in choices.recent) all.add(known(id))
        val glass = chosenOnGlass()
        all.addEmoji(glass)
        for (s in POPULAR) all.add(sign(s))
        found = all.list
        val newest = if (isSecret) null else choices.newest?.let(::known) ?: glass.firstOrNull()?.let(::emoji)
        state = LineState("", found.map { it.result }, if (newest == null) -1 else place(found, newest))
    }

    /** The recent emoji of the other keyboard. At its end are those that it had before anybody chose one. */
    private fun chosenOnGlass(): List<String> {
        val all = prefs.getRecentEmojis()
        var end = all.size
        var next = EmojiCatalog.DEFAULT_RECENTS.size
        while (end > 0) {
            val i = EmojiCatalog.DEFAULT_RECENTS.indexOf(all[end - 1])
            if (i < 0 || i >= next) break
            next = i
            end--
        }
        return all.subList(0, end)
    }

    private fun search(typed: String): List<Found> {
        val all = Results()
        if (typed.length > LONGEST) return all.list
        val letters = typed.lowercase()
        choices.kept(letters)?.let { all.add(known(it)) }
        for (trigger in snippets.keys) if (trigger.equals(typed, ignoreCase = true)) all.add(snippet(trigger))

        val longer = snippets.keys.filter { it.length > typed.length && it.startsWith(typed, ignoreCase = true) }.take(2)

        val emoji = if (letters.all { it.isLetterOrDigit() }) EmojiCatalog.searchWord(letters) else NOTHING
        val exact = SignNames.named(letters)
        if (exact != null) {
            if (exact.isEmojiFirst) all.addEmoji(emoji.whole.ifEmpty { emoji.begun }.take(2))
            for (sign in exact.signs) all.add(sign(sign))
        }
        for (trigger in longer) all.add(snippet(trigger))
        // One letter is the beginning of everything.
        if (exact != null && letters.length == 1) return all.list

        val begun = SignNames.beginning(letters)
        val signs = firstOfEach(begun)
        // Two letters begin too many names to say much, and most people have an emoji in mind.
        val isEmojiFirst = exact != null || letters.length < 3 || begun.firstOrNull()?.isEmojiFirst == true
        // The other way round the sea would be found behind a search.
        if (!isEmojiFirst) for (sign in signs.take(GROUP)) if (emoji.whole.isEmpty() || !SignNames.isEmoji(sign)) all.add(sign(sign))
        // A list made by hand is better than what comes after it.
        if (exact != null && !exact.isEmojiFirst) all.most = max(all.list.size, LineGrid.ROW_OF)
        all.addEmoji(emoji.whole)
        // It is a word already, and longer ones are not needed.
        if (letters.length > 2 && all.list.size >= ENOUGH && (exact != null || emoji.whole.isNotEmpty())) return all.list
        all.addEmoji(emoji.begun.take(GROUP))
        for (sign in signs) all.add(sign(sign))
        all.addEmoji(emoji.begun)
        return all.list
    }

    /** Some of the best name, then the best sign of each other name, then the second of each, and so on. */
    private fun firstOfEach(names: List<SignNames.Signs>): Set<String> {
        val all = LinkedHashSet<String>()
        names.firstOrNull()?.signs?.take(ENOUGH)?.let(all::addAll)
        for (i in 0 until (names.maxOfOrNull { it.signs.size } ?: 0)) for (name in names) name.signs.getOrNull(i)?.let(all::add)
        return all
    }

    private fun known(id: String): Found? = when (id[0]) {
        LineChoices.SNIPPET -> snippet(id.substring(1))
        LineChoices.EMOJI -> emoji(id.substring(1))
        else -> sign(id)
    }

    /** Null for an emoji that this phone cannot draw. */
    private fun sign(sign: String): Found? =
        if (!SignNames.isEmoji(sign)) Found(sign, LineResult(SignNames.label(sign), SignNames.text(sign)))
        else if (EmojiCatalog.has(sign)) emoji(sign) else null

    private fun emoji(emoji: String) = (forms[emoji] ?: emoji).let { Found(LineChoices.EMOJI + emoji, LineResult(it, it)) }

    private fun snippet(trigger: String): Found? =
        snippets[trigger]?.let { Found(LineChoices.SNIPPET + trigger, LineResult(it.trim().quotedShort(), it)) }

    /** Nothing twice, and not more than [most]. */
    private inner class Results {
        val list = ArrayList<Found>(MOST)
        var most = MOST

        fun add(found: Found?) {
            if (found != null && list.size < most && place(list, found) < 0) list += found
        }

        fun addEmoji(all: List<String>) {
            for (e in all) add(emoji(e))
        }
    }

    private companion object {
        const val MOST = LineGrid.MOST

        /** So many signs or emoji come together. */
        const val GROUP = 6

        /** With so many good results nobody misses the rest. */
        const val ENOUGH = 3
        val NOTHING = EmojiCatalog.Matches(emptyList(), emptyList())

        /** Nobody looks for a name that long. */
        const val LONGEST = 24

        /** Signs that the keys do not have, and emoji. */
        val POPULAR = "& = % $ € ° → ✓ 😂 ❤️ 👍 🙏 😊 🔥 😭 🎉".split(' ')

        /** Where [all] has what [one] writes. A copyright sign is one, coloured or not. */
        fun place(all: List<Found>, one: Found): Int = all.indexOfFirst { plain(it) == plain(one) }

        private fun plain(found: Found) = found.result.insert.removeSuffix("\uFE0F")
    }
}
