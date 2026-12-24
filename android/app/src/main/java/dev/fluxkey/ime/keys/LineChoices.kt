package dev.fluxkey.ime.keys

import dev.fluxkey.ime.FluxPrefs

/**
 * What the user took from the line before: the last things, and for some letters what they mean to them. An entry is a sign,
 * an emoji after [EMOJI], or the trigger of a snippet after [SNIPPET], never its text.
 */
internal class LineChoices(private val prefs: FluxPrefs) {
    /** What was taken for some letters the last time, and what was taken twice in a row and is theirs since then. */
    private class Meaning(var last: String, var kept: String)

    private val places = ArrayList<String>()
    private val meanings = LinkedHashMap<String, Meaning>(64, 0.75f, true)
    private var recentRead = ""
    private var meaningsRead = ""

    /** The one taken last. */
    var newest: String? = null
        private set

    /** The last ones, each in its place. The newest is among the first, but it does not push the others around. */
    val recent: List<String> get() = places

    /** A backup can bring others while the keyboard runs. */
    fun read() {
        val recent = prefs.lineRecent
        if (recent != recentRead) {
            recentRead = recent
            val all = lines(recent)
            newest = all.firstOrNull()
            places.clear()
            // The first one only says which is the newest, unless that is all there is.
            places += all.drop(1).ifEmpty { all }.distinct().take(MOST_RECENT)
        }
        val known = prefs.lineMeanings
        if (known != meaningsRead) {
            meaningsRead = known
            meanings.clear()
            for (line in lines(known).takeLast(MOST_MEANINGS)) {
                val parts = line.split('\t')
                if (parts.size == 3 && parts[1].isNotEmpty()) meanings[parts[0]] = Meaning(parts[1], parts[2])
            }
        }
    }

    private fun lines(text: String) = text.split('\n').filter { it.isNotEmpty() }

    /** Null if nothing was taken twice for [letters]. */
    fun kept(letters: String): String? = meanings[letters]?.kept?.ifEmpty { null }

    fun remember(letters: String, choice: String) {
        if ('\n' in choice || '\t' in choice) return
        newest = choice
        if (places.indexOf(choice) !in 0 until STILL) {
            places.remove(choice)
            places.add(0, choice)
            if (places.size > MOST_RECENT) places.removeAt(places.lastIndex)
        }
        recentRead = (listOf(choice) + places).joinToString("\n")
        prefs.lineRecent = recentRead
        if (letters.isEmpty()) return
        val known = meanings.getOrPut(letters) { Meaning("", "") }
        if (known.last == choice) known.kept = choice
        known.last = choice
        // The eldest is the one that was not used for the longest time.
        if (meanings.size > MOST_MEANINGS) meanings.remove(meanings.keys.first())
        meaningsRead = meanings.entries.joinToString("\n") { "${it.key}\t${it.value.last}\t${it.value.kept}" }
        prefs.lineMeanings = meaningsRead
    }

    companion object {
        const val SNIPPET = '\u0001'
        const val EMOJI = '\u0002'
        private const val MOST_RECENT = 16
        private const val MOST_MEANINGS = 200

        /** So many of the first ones keep their places when they are taken again. */
        private const val STILL = 8
    }
}
