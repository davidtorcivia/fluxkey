package dev.fluxkey.ime.keys

/** Signs that turn into each other. They start from printed ones and reach those that no key has. */
internal object Siblings {
    private val families = listOf(
        listOf("(", "[", "{", "<"),
        listOf(")", "]", "}", ">"),
        listOf("/", "\\", "|"),
        listOf("-", "–", "=", "+"),
        listOf("_", "~", "^", "`"),
        listOf("@", "&"),
        listOf("#", "$", "€", "£"),
        listOf("*", "%", "°"),
    )

    /** What [sign] can become, itself first. Empty if it has no siblings. */
    fun of(sign: String): List<String> {
        val family = families.firstOrNull { sign in it } ?: return emptyList()
        val at = family.indexOf(sign)
        return family.drop(at) + family.take(at)
    }

    fun next(sign: String): String? = of(sign).getOrNull(1)
}
