package dev.fluxkey.ime

import android.content.res.AssetManager
import android.graphics.Paint

/** A tab of the emoji panel. */
class EmojiCategory(
    val icon: String,
    val name: String,
) {
    /** What this phone can draw of the group, in the standard order. Empty until the list is loaded. */
    @Volatile
    var emojis: List<String> = emptyList()
        internal set
}

/**
 * Every emoji of the Unicode standard with its English name and search words, from the asset that
 * training/make_emoji.py builds. The first use of the panel loads it, off the main thread.
 */
object EmojiCatalog {
    val DEFAULT_RECENTS = listOf(
        "😂", "❤️", "🔥", "👍", "😭", "😊", "🙏", "🎉",
        "😎", "🤔", "👀", "💯", "✨", "🚀", "💀", "🙌",
    )

    /** Recent emoji first, then the groups of the asset by name. */
    val CATEGORIES: List<EmojiCategory> = listOf(
        EmojiCategory("🕒", "Recent"),
        EmojiCategory("😀", "Smileys"),
        EmojiCategory("👋", "People"),
        EmojiCategory("🐻", "Nature"),
        EmojiCategory("🍔", "Food"),
        EmojiCategory("🚗", "Travel"),
        EmojiCategory("🏀", "Activities"),
        EmojiCategory("💡", "Objects"),
        EmojiCategory("✅", "Symbols"),
        EmojiCategory("🏁", "Flags"),
    )

    /**
     * @property title the name in plain lower-case words.
     * @property words the words of the name and the search words, each with a space on both sides.
     * @property rank place among the often used emoji, [UNRANKED] for the rest.
     * @property tones the same emoji in every skin tone, split by spaces.
     * @property owner the emoji to hold for this one: a shrugging person for a shrugging woman.
     */
    private class Entry(
        val text: String,
        val name: String,
        val title: String,
        val words: String,
        val rank: Int,
        val tones: String,
        val owner: Entry?,
    ) {
        /** The other persons this emoji can be, such as a woman and a man. */
        val people = ArrayList<Entry>(0)

        fun forms(): List<String> = if (tones.isEmpty()) listOf(text) else listOf(text) + tones.split(' ')
    }

    @Volatile
    private var entries: List<Entry> = emptyList()
    private var byText: Map<String, Entry> = emptyMap()

    val isLoaded: Boolean get() = entries.isNotEmpty()

    /** Reads the asset and asks the font about every emoji. Takes a moment: not for the main thread. */
    @Synchronized
    fun load(assets: AssetManager) {
        if (isLoaded) return
        val paint = Paint()
        val all = ArrayList<Entry>(2000)
        val groups = HashMap<String, ArrayList<String>>()
        var group = ArrayList<String>()
        var owner: Entry? = null
        assets.open("emoji/emoji.tsv").bufferedReader().forEachLine { line ->
            if (line[0] == '=') {
                group = groups.getOrPut(line.substring(1)) { ArrayList(400) }
                return@forEachLine
            }
            val cols = line.split('\t')
            val isPerson = line[0] == '+'
            val text = if (isPerson) cols[0].substring(1) else cols[0]
            if (!isPerson) owner = null
            if ((isPerson && owner == null) || !paint.canDraw(text)) return@forEachLine
            val title = plain(cols[1])
            val entry = Entry(
                text = text,
                name = cols[1],
                title = title,
                words = " $title ${cols.getOrElse(2) { "" }} ",
                rank = cols.getOrNull(3)?.toIntOrNull() ?: UNRANKED,
                tones = cols.getOrElse(4) { "" },
                owner = owner,
            )
            all += entry
            if (isPerson) {
                owner?.people?.add(entry)
            } else {
                owner = entry
                group += text
            }
        }
        byText = all.associateBy { it.text }
        for (c in CATEGORIES) groups[c.name]?.let { c.emojis = it }
        entries = all
    }

    /** False if this phone cannot draw [emoji]. While the list is not loaded nobody knows. */
    fun has(emoji: String): Boolean = !isLoaded || emoji in byText

    /** False if the phone's font is older than the emoji and would show a box or several pictures for it. */
    private fun Paint.canDraw(emoji: String): Boolean =
        hasGlyph(emoji) || (EMOJI_VARIATION in emoji && hasGlyph(emoji.replace(EMOJI_VARIATION.toString(), "")))

    private fun find(emoji: String): Entry? {
        if (!isLoaded) return null
        byText[emoji]?.let { return it }
        // A form with a skin tone. Rare enough not to keep a table of two thousand more.
        return entries.firstOrNull { it.tones.contains(emoji) && emoji in it.tones.split(' ') }
    }

    /** The emoji that stands in the grid for [emoji] in all its forms. */
    fun gridEmoji(emoji: String): String = find(emoji)?.let { it.owner ?: it }?.text ?: emoji

    /**
     * What there is to choose from when [emoji] is held, in rows: skin tones next to each other, persons
     * below each other. Empty if there is only one form.
     */
    fun variants(emoji: String): List<List<String>> {
        val main = find(emoji)?.let { it.owner ?: it } ?: return emptyList()
        val paint = Paint()
        val all = (listOf(main) + main.people).map { it.forms().filter { form -> paint.canDraw(form) } }
        if (all.sumOf { it.size } < 2) return emptyList()
        val rows = if (all.all { it.size == 1 }) listOf(all.flatten()) else all
        return rows.flatMap { it.chunked(VARIANT_COLUMNS) }
    }

    /** Name for a screen reader, e.g. "face with tears of joy". */
    fun spokenName(emoji: String): String {
        val entry = find(emoji) ?: return characterNames(emoji)
        if (entry.text == emoji) return entry.name
        val tones = emoji.codePoints().toArray().filter { it in SKIN_TONES }.distinct()
        return entry.name + tones.joinToString(prefix = ": ") { TONE_NAMES[it - SKIN_TONES.first] + " skin tone" }
    }

    /** Names from the Java runtime, until the list is loaded. */
    private fun characterNames(emoji: String): String = buildString {
        var i = 0
        while (i < emoji.length) {
            val cp = emoji.codePointAt(i)
            i += Character.charCount(cp)
            if (cp == ZERO_WIDTH_JOINER || cp == EMOJI_VARIATION.code) continue
            val name = Character.getName(cp) ?: continue
            if (isNotEmpty()) append(", ")
            append(name.lowercase().removeSuffix(" sign").removeSuffix(" symbol"))
        }
    }.ifEmpty { "emoji" }

    /**
     * Emoji for which every word of [query] starts a word of the name or a search word. Whole names come
     * first, then whole words, then beginnings of words; within these the often used emoji first.
     */
    fun search(query: String): List<String> {
        val q = plain(query)
        if (q.isEmpty()) return DEFAULT_RECENTS
        // "dogs" is a search word of one dog, the others are only found as "dog".
        val singular = if (q.length > 3 && q.endsWith('s')) matches(q.dropLast(1)) else emptyList()
        return (matches(q) + singular)
            .distinct()
            // "icecream" for "ice cream".
            .ifEmpty { entries.filter { it.owner == null && q in it.words.replace(" ", "") }.sortedBy { it.rank } }
            .take(MAX_RESULTS)
            .map { it.text }
    }

    /** [whole] have all of a word as it was typed, [begun] only its beginning. The best first in both. */
    class Matches(val whole: List<String>, val begun: List<String>)

    /** The same as [search] for one word, but it tells apart what is certain and what is only possible. */
    fun searchWord(word: String): Matches {
        val q = plain(word)
        val (whole, begun) = scored(q).partition { it.second < BEGUN }
        val singular = if (q.length > 3 && q.endsWith('s')) scored(q.dropLast(1)) else emptyList()
        val sure = (whole + singular.filter { it.second < BEGUN }).map { it.first.text }.distinct()
        val maybe = begun.ifEmpty { if (sure.isEmpty()) singular else begun }.map { it.first.text }
        return Matches(sure, if (sure.isEmpty() && maybe.isEmpty()) joined(q) else maybe - sure.toSet())
    }

    /** "icecream" for "ice cream", but no "brainy" for "rainy". */
    private fun joined(word: String): List<String> {
        fun fits(words: String): Boolean {
            var at = -1
            while (true) {
                at = words.indexOf(' ', at + 1)
                if (at < 0) return false
                var i = 0
                var j = at + 1
                while (i < word.length && j < words.length) if (words[j] == ' ') j++ else if (words[j++] == word[i]) i++ else break
                if (i == word.length) return true
            }
        }
        return entries.filter { it.owner == null && fits(it.words) }.sortedBy { it.rank }.take(MAX_RESULTS).map { it.text }
    }

    private fun matches(query: String): List<Entry> = scored(query).map { it.first }

    /** The numbers from [BEGUN] on are for beginnings of words. */
    private fun scored(query: String): List<Pair<Entry, Int>> {
        val starts = query.split(' ').map { " $it" }
        val whole = starts.map { "$it " }
        val asName = " !$query "
        val asFlag = "flag $query"
        val scored = ArrayList<Pair<Entry, Int>>()
        var ownerMatched = false
        for (e in entries) {
            // A woman and a man only if the person did not match: they are all behind the same emoji.
            if (e.owner != null && ownerMatched) continue
            val quality = when {
                asName in e.words || e.title == query || e.title == asFlag -> 0
                whole.all { it in e.words } -> 1
                starts.all { it in e.words } -> 2
                else -> -1
            }
            if (e.owner == null) ownerMatched = quality >= 0
            if (quality >= 0) scored += e to quality * (UNRANKED + 1) + e.rank
        }
        return scored.sortedBy { it.second }
    }

    /** Lower-case words with single spaces between them. */
    private fun plain(text: String): String = buildString(text.length) {
        for (c in text) {
            if (c.isLetterOrDigit()) append(c.lowercaseChar()) else if (isNotEmpty() && last() != ' ') append(' ')
        }
    }.trimEnd()

    const val VARIANT_COLUMNS = 6
    private const val MAX_RESULTS = 100
    private const val UNRANKED = 9999
    private const val BEGUN = 2 * (UNRANKED + 1)
    private const val ZERO_WIDTH_JOINER = 0x200D
    private const val EMOJI_VARIATION = '\uFE0F'
    private val SKIN_TONES = 0x1F3FB..0x1F3FF
    private val TONE_NAMES = arrayOf("light", "medium-light", "medium", "medium-dark", "dark")
}
