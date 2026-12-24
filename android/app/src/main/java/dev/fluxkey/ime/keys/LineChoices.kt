package dev.fluxkey.ime.keys

import android.content.Context

/**
 * What the user took from the line before, on this phone only: the last things, and for some letters what they mean to them.
 * An entry is a sign, an emoji after [EMOJI], or the trigger of a snippet after [SNIPPET], never its text.
 */
internal class LineChoices(context: Context) {
    private val sp = context.getSharedPreferences("fluxkey_line", Context.MODE_PRIVATE)

    /** What was taken for some letters the last time, and what was taken twice in a row and is theirs since then. */
    private class Meaning(var last: String, var kept: String)

    private val recent = ArrayList<String>()
    private val meanings = LinkedHashMap<String, Meaning>(64, 0.75f, true)

    init {
        lines("recent").filterTo(recent) { it.isNotEmpty() }
        for (line in lines("meanings")) {
            val parts = line.split('\t')
            if (parts.size == 3 && parts[1].isNotEmpty()) meanings[parts[0]] = Meaning(parts[1], parts[2])
        }
    }

    private fun lines(key: String) = sp.getString(key, null)?.split('\n').orEmpty()

    /** The newest first. */
    fun recent(): List<String> = recent

    /** Null if nothing was taken twice for [letters]. */
    fun kept(letters: String): String? = meanings[letters]?.kept?.ifEmpty { null }

    fun remember(letters: String, choice: String) {
        if ('\n' in choice || '\t' in choice) return
        recent.remove(choice)
        recent.add(0, choice)
        while (recent.size > MOST_RECENT) recent.removeAt(recent.lastIndex)
        val edit = sp.edit().putString("recent", recent.joinToString("\n"))
        if (letters.isNotEmpty()) {
            val known = meanings.getOrPut(letters) { Meaning("", "") }
            if (known.last == choice) known.kept = choice
            known.last = choice
            // The eldest is the one that was not used for the longest time.
            if (meanings.size > MOST_MEANINGS) meanings.remove(meanings.keys.first())
            edit.putString("meanings", meanings.entries.joinToString("\n") { "${it.key}\t${it.value.last}\t${it.value.kept}" })
        }
        edit.apply()
    }

    companion object {
        const val SNIPPET = '\u0001'
        const val EMOJI = '\u0002'
        private const val MOST_RECENT = 16
        private const val MOST_MEANINGS = 200
    }
}
