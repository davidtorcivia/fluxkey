package dev.fluxkey.ime

/** What a mark is after all, once something was typed after it. */
internal enum class MarkUse {
    /** Punctuation: the text keeps the space after it. */
    PUNCTUATION,

    /** The eyes of a smiley. */
    SMILEY,

    /** Part of an address, a file name or an abbreviation. */
    IN_WORD,
}

/**
 * The keyboard puts a space after a mark, and takes away one before it. What is typed next can show that the mark ends
 * nothing: `:)`, `example.com`, `p.m.`. Then the keyboard undoes its own spacing, and the text is as it was typed.
 * It is over as soon as the user presses Space: that space stays.
 *
 * @param token what stands before [mark], back to the last space, as it was typed.
 * @param word the end of [token] as it is in the text, where it may be corrected. [typedWord] is the same as it was typed.
 * @param tookSpace a space before the mark was taken away.
 */
internal class MarkSpacing(
    val mark: Char,
    private val token: String,
    private val word: String,
    private val typedWord: String,
    private val tookSpace: Boolean,
) {
    /** What the text says now. */
    var use = MarkUse.PUNCTUATION

    /** The user has overruled [use], it stays from here on. */
    var isSettled = false

    /** Signs typed since the mark, like the nose of a smiley. The word being typed is not in here. */
    var signs = ""

    /** The text up to the last of [signs], see [InputConnectionBridge.readPlace]. */
    var place: String? = null

    /** The shift key turned itself on for the word being typed. */
    var isAutoCapital = false

    /** [FluxKeyImeService] counts what happens. If the count is another, something else has happened since. */
    var epoch = 0L

    /** The mark is the last period of "p.m.". */
    val endsInitials get() = mark == '.' && !tookSpace && endsWithInitials("$token.")

    /** What the text has from the word before the mark up to the word being typed. */
    fun textFor(use: MarkUse): String {
        val before = if (tookSpace) " " else ""
        return when (use) {
            MarkUse.PUNCTUATION -> "$word$mark "
            MarkUse.SMILEY -> "$word$before$mark"
            MarkUse.IN_WORD -> "$typedWord$before$mark"
        } + signs
    }

    /** @param typed the word being typed, as the engine has it, and maybe a sign after it. */
    fun useWith(typed: String): MarkUse {
        if (isSettled) return use
        val all = signs + if (isAutoCapital && mark == '.') typed.replaceFirstChar { it.lowercaseChar() } else typed
        val isApart = tookSpace || token.lastOrNull()?.isLetterOrDigit() != true
        return when {
            endsInitials && signs.isNotEmpty() -> MarkUse.IN_WORD
            mark == '.' -> if (isPeriodInWord(token, tookSpace, all)) MarkUse.IN_WORD else MarkUse.PUNCTUATION
            mark == ':' && all.startsWith("//") -> MarkUse.IN_WORD
            SMILEY.matches(all) || isApart && LETTER_SMILEY.matches(all) -> MarkUse.SMILEY
            else -> MarkUse.PUNCTUATION
        }
    }

    /** The word being typed as the text shows it: a capital that was only there after the period goes. */
    fun shown(typed: String, use: MarkUse): String {
        if (use != MarkUse.IN_WORD || !isAutoCapital) return typed
        // "U.S." and "Ph.D.", but "E.g." at the start of a sentence.
        val isUpper = typed.length == 1 && token.any { it.isUpperCase() } &&
            "$token$mark$typed".lowercase().takeLast(3) !in LOWER_ABBREVIATIONS
        return if (isUpper) typed else typed.replaceFirstChar { it.lowercaseChar() }
    }

    /** The opposite of [shown]: what the keyboard would have made of the word after a space. */
    fun shownAfterSpace(shown: String): String = if (isAutoCapital) shown.replaceFirstChar { it.uppercaseChar() } else shown

    /** The user goes on with a word that was joined: it stays joined, whatever it becomes. */
    fun settleJoined() {
        if (use != MarkUse.PUNCTUATION) isSettled = true
    }

    companion object {
        /** A nose or a tear, which can still become a smiley. */
        fun isNose(text: String) = text == "-" || text == "'"

        // After a mouth like "(" a letter means that it was a bracket: "note: (maybe)".
        private val SMILEY = Regex("""[-']?(?:[)\]].*|[(\[/\\|*][^\p{L}\p{N}"'#$@&]*)""")
        private val LETTER_SMILEY = Regex("""-?[DPpOo]""")
    }
}

/** Endings that nobody starts a sentence with. "net", "io" and the like are words too, so they need more than a period. */
private val ENDINGS = setOf(
    "com", "org", "edu", "gov",
    "txt", "pdf", "docx", "xlsx", "pptx", "csv", "html", "css", "js", "json", "py", "jpg", "jpeg", "png", "gif", "mp3", "mp4", "exe", "apk",
)
private val MORE_ENDINGS = setOf("net", "io", "dev", "app", "ai", "co", "uk", "us", "ca", "au", "nz", "ie", "eu", "de", "fr")
private val LOWER_ABBREVIATIONS = setOf("a.m", "p.m", "e.g", "i.e", "a.k", "k.a")
private val ABBREVIATIONS = setOf("a.m", "p.m", "e.g", "i.e", "a.k.a", "u.s", "u.k", "e.u", "u.n", "p.s", "ph.d")

/** One letter that ends [this], not the end of a word: "J", "p.m", "5p". */
private val INITIAL = Regex("""(?:^|[^\p{L}])\p{L}$""")
private val INITIALS = Regex("""(?:^|[^\p{L}])\p{L}\.\p{L}\.$""")
private val ADDRESS = Regex("""(?i)(?:^|\W)www\.|://|[\w.+-]+@|[\w-]{2,}\.[a-z]{2,}|(?:^|\W)\w\.[a-z]{2,}/""")
private val ADDRESS_WITHOUT_ENDING = Regex("""(?i)(?:^|.*\W)www(?:\.[\w-]+)?|.*://[\w-]+|.*\w@[\w-]+""")
private val PERIOD_IN_WORD = Regex("""\w\.\w*$""")

/** True if the period between [token] and [typed] belongs to an address, a file name or an abbreviation. */
private fun isPeriodInWord(token: String, tookSpace: Boolean, typed: String): Boolean {
    if (typed.isEmpty() || token.lastOrNull()?.isLetterOrDigit() != true) return false
    if (typed in ENDINGS || typed in MORE_ENDINGS && ADDRESS.containsMatchIn(token)) return true
    // "github.io/" and "example.co."
    if (typed.last() == '/' && typed.dropLast(1) in MORE_ENDINGS || typed == "co.") return true
    if (tookSpace) return false
    // The name before the @ can have a period.
    if (typed.length > 1 && typed.last() == '@') return typed.dropLast(1).all { it.isLetterOrDigit() || it == '_' }
    if (typed.length == 1) return (token.takeLastWhile { it.isLetter() || it == '.' } + "." + typed).lowercase() in ABBREVIATIONS
    return typed.length == 2 && typed[0].isLetter() && typed[1] == '.' && INITIAL.containsMatchIn(token)
}

private fun lastToken(before: String) = before.takeLastWhile { !it.isWhitespace() && it != '\u00A0' }

/** True after "www", "https://example" or "me@example": there is more to come after the period. */
internal fun isUnfinishedAddress(before: String): Boolean = ADDRESS_WITHOUT_ENDING.matches(lastToken(before))

/** True after "p.m.": such a period rarely ends a sentence. */
internal fun endsWithInitials(before: String): Boolean = INITIALS.containsMatchIn(before)

/** True if a letter typed after [before] continues an address, a file name or a number: "me@", "example.co", "file2.". */
internal fun continuesAddress(before: String): Boolean {
    val token = lastToken(before)
    return token.any { it == '.' || it == '@' || it == ':' } &&
        (PERIOD_IN_WORD.containsMatchIn(token) || token.first() != '@' && ADDRESS.containsMatchIn(token))
}

/** True after a smiley that ends like a word or a bracket. */
internal fun endsWithSmiley(before: String): Boolean = SMILEY_END.containsMatchIn(before)
private val SMILEY_END = Regex("""(?:^|[^\p{L}\p{N}])[:;][-']?[)\]DPpOo*|]$""")
