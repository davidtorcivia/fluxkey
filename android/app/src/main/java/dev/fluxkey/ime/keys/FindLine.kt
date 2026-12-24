package dev.fluxkey.ime.keys

import android.content.Context
import dev.fluxkey.ime.EmojiCatalog
import dev.fluxkey.ime.FluxPrefs
import dev.fluxkey.ime.quotedShort

/**
 * The line in which signs, emoji and snippets are found by their names. It knows nothing of the screen or the text field:
 * [on] says what is to be written, and [state] what is to be seen.
 */
internal class FindLine(context: Context, private val prefs: FluxPrefs) {
    private val app = context.applicationContext ?: context
    private val choices by lazy { LineChoices(app) }

    /** Null while it is closed. */
    var state: LineState? = null
        private set

    /** Nothing taken now may be remembered: a password or a private field. */
    var isPrivate = false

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
                choices.recent()
                SignNames.named("")
                EmojiCatalog.load(app.assets)
                EmojiCatalog.search("smile")
            }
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
        when (event) {
            LineEvent.Open -> open()
            LineEvent.Close -> close()
            is LineEvent.Type -> show(typed + event.text)
            LineEvent.Delete -> if (typed.isEmpty()) close() else show(typed.substring(0, typed.offsetByCodePoints(typed.length, -1)))
            LineEvent.Clear -> show("")
            LineEvent.Next -> state?.let { if (it.results.size > 1) state = it.copy(chosen = (it.chosen + 1) % it.results.size) }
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
        snippets = prefs.getSnippets()
        forms = prefs.getEmojiChoices()
        show("")
    }

    private fun close() {
        state = null
        found = emptyList()
    }

    private fun show(typed: String) {
        isWithoutEmoji = !EmojiCatalog.isLoaded
        found = if (typed.isEmpty()) recent() else search(typed)
        state = LineState(typed, found.map { it.result }, 0)
    }

    /** Where nothing was found, the letters are what was meant. */
    private fun take(typed: String): String? {
        if (isWithoutEmoji && EmojiCatalog.isLoaded && state?.chosen == 0) show(typed)
        val choice = found.getOrNull(state?.chosen ?: 0)
        if (choice != null) return use(typed, choice)
        close()
        return typed.ifEmpty { null }
    }

    private fun pick(index: Int): String? = found.getOrNull(index)?.let { use(state?.typed.orEmpty(), it) }

    private fun use(typed: String, choice: Found): String {
        close()
        if (!isPrivate) {
            choices.remember(typed.lowercase(), choice.id)
            if (choice.id[0] == LineChoices.EMOJI) prefs.recordRecentEmoji(choice.result.insert)
        }
        return choice.result.insert
    }

    // ---- What there is ----

    private fun recent(): List<Found> {
        val all = Results()
        for (id in choices.recent()) all.add(known(id))
        // Those of the other keyboard, but not the ones that nobody has chosen.
        val emoji = prefs.getRecentEmojis()
        if (emoji != EmojiCatalog.DEFAULT_RECENTS) for (e in emoji) all.add(emoji(e))
        return all.list
    }

    private fun search(typed: String): List<Found> {
        val all = Results()
        if (typed.length > LONGEST) return all.list
        val letters = typed.lowercase()
        choices.kept(letters)?.let { all.add(known(it)) }
        for (trigger in snippets.keys) if (trigger.equals(typed, ignoreCase = true)) all.add(snippet(trigger))

        // A short word can be all of a name and the beginning of a trigger. Then there is room for both.
        val longer = snippets.keys.filter { it.length > typed.length && it.startsWith(typed, ignoreCase = true) }.take(2)

        val emoji = (if (letters.all { it.isLetterOrDigit() }) EmojiCatalog.search(letters) else emptyList()).iterator()
        val exact = SignNames.named(letters)
        if (exact != null) {
            if (exact.isEmojiFirst) repeat(2) { if (emoji.hasNext()) all.add(emoji(emoji.next())) }
            for (sign in exact.signs) if (all.list.size < MOST - longer.size) all.add(sign(sign))
        }
        for (trigger in longer) all.add(snippet(trigger))
        val beginning = SignNames.beginning(letters)
        val signs = beginning.asSequence().flatMap { it.signs.asSequence() }.iterator()
        // Two letters begin too many names to say much, and most people have an emoji in mind.
        var isEmojiNext = exact != null || letters.length < 3 || beginning.firstOrNull()?.isEmojiFirst == true
        while (all.list.size < MOST && (emoji.hasNext() || signs.hasNext())) {
            if (isEmojiNext && emoji.hasNext()) all.add(emoji(emoji.next())) else if (signs.hasNext()) all.add(sign(signs.next()))
            isEmojiNext = !isEmojiNext
        }
        return all.list
    }

    private fun known(id: String): Found? = when (id[0]) {
        LineChoices.SNIPPET -> snippet(id.substring(1))
        LineChoices.EMOJI -> emoji(id.substring(1))
        else -> sign(id)
    }

    private fun sign(sign: String) = if (SignNames.isEmoji(sign)) emoji(sign) else Found(sign, LineResult(SignNames.label(sign), SignNames.text(sign)))

    private fun emoji(emoji: String) = (forms[emoji] ?: emoji).let { Found(LineChoices.EMOJI + emoji, LineResult(it, it)) }

    private fun snippet(trigger: String): Found? =
        snippets[trigger]?.let { Found(LineChoices.SNIPPET + trigger, LineResult(it.trim().quotedShort(), it)) }

    /** Nothing twice, and not more than [MOST]. */
    private class Results {
        val list = ArrayList<Found>(MOST)

        fun add(found: Found?) {
            if (found == null || list.size == MOST) return
            // A copyright sign is one, coloured or not.
            val text = plain(found.result.insert)
            if (list.none { plain(it.result.insert) == text }) list += found
        }

        private fun plain(text: String) = text.removeSuffix("\uFE0F")
    }

    private companion object {
        const val MOST = 5

        /** Nobody looks for a name that long. */
        const val LONGEST = 24
    }
}
