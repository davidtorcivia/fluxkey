package dev.fluxkey.ime

data class EmojiCategory(
    val icon: String,
    val name: String,
    val emojis: List<String>,
)

/**
 * Curated zero-bloat Unicode emoji catalog (~260 everyday emojis across 8 tabs)
 * with fast keyword search for live inline emoji filtering.
 */
object EmojiCatalog {
    val DEFAULT_RECENTS = listOf(
        "😂", "❤️", "🔥", "👍", "😭", "😊", "🙏", "🎉",
        "😎", "🤔", "👀", "💯", "✨", "🚀", "💀", "🙌",
    )

    val CATEGORIES: List<EmojiCategory> = listOf(
        EmojiCategory("🕒", "Recent", DEFAULT_RECENTS),
        EmojiCategory(
            "😀",
            "Smileys",
            listOf(
                "😀", "😃", "😄", "😁", "😆", "😅", "🤣", "😂",
                "🙂", "🙃", "🫠", "😉", "😊", "😇", "🥰", "😍",
                "🤩", "😘", "😗", "😚", "😋", "😛", "😜", "🤪",
                "😝", "🤑", "🤗", "🤭", "🫢", "🤫", "🤔", "🫡",
                "🤐", "🤨", "😐", "😑", "😶", "😏", "😒", "🙄",
                "😬", "😮‍💨", "🤥", "😌", "😔", "😪", "🤤", "😴",
                "😷", "🤒", "🤕", "🤢", "🤮", "🥵", "🥶", "🥴",
                "😵", "🤯", "🤠", "🥳", "🥸", "😎", "🤓", "🧐",
                "😕", "😟", "🙁", "😮", "😯", "😲", "😳", "🥺",
                "🥹", "😦", "😨", "😰", "😥", "😢", "😭", "😱",
                "😖", "😣", "😞", "😓", "😩", "😫", "🥱", "😤",
                "😡", "😠", "🤬", "😈", "💀", "☠️", "💩", "🤡",
                "👻", "👽", "🤖", "🙈", "🙉", "🙊",
            ),
        ),
        EmojiCategory(
            "👋",
            "Gestures",
            listOf(
                "👋", "🤚", "🖐️", "✋", "🖖", "🫱", "🫲", "👌",
                "🤌", "🤏", "✌️", "🤞", "🫰", "🤟", "🤘", "🤙",
                "👈", "👉", "👆", "👇", "☝️", "👍", "👎", "✊",
                "👊", "🤛", "🤜", "👏", "🙌", "🫶", "👐", "🤲",
                "🤝", "🙏", "✍️", "💅", "💪", "🦾", "👀", "👁️",
                "🧠", "🫂", "🤷", "🤦", "🙆", "🙅", "💁", "🙋",
                "🙇", "💃", "🕺", "🏃", "🚶", "🧘", "🛌", "🧑‍💻",
            ),
        ),
        EmojiCategory(
            "❤️",
            "Hearts",
            listOf(
                "❤️", "🧡", "💛", "💚", "💙", "💜", "🖤", "🤍",
                "🤎", "💔", "❤️‍🔥", "❤️‍🩹", "❣️", "💕", "💞", "💓",
                "💗", "💖", "💘", "💝", "💟", "💋", "💯", "💢",
                "💥", "💫", "💦", "💨", "🕳️", "💬", "💭", "💤",
            ),
        ),
        EmojiCategory(
            "🌿",
            "Nature",
            listOf(
                "🐶", "🐱", "🐭", "🐹", "🐰", "🦊", "🐻", "🐼",
                "🐨", "🐯", "🦁", "🐮", "🐷", "🐸", "🐵", "🐔",
                "🐧", "🐦", "🦅", "🦆", "🦉", "🐺", "🐴", "🦄",
                "🐝", "🦋", "🐢", "🐍", "🦖", "🐙", "🐳", "🐬",
                "🦈", "🐐", "🌸", "🌹", "🌻", "🌼", "🌱", "🌲",
                "🌴", "🌵", "🍀", "🍁", "🍂", "☀️", "🌤️", "⛅",
                "🌧️", "⛈️", "🌩️", "❄️", "🌈", "🔥", "💧", "🌊",
                "⭐", "🌟", "✨", "⚡", "🌙", "🌍",
            ),
        ),
        EmojiCategory(
            "🍕",
            "Food",
            listOf(
                "🍎", "🍊", "🍋", "🍌", "🍉", "🍇", "🍓", "🫐",
                "🍑", "🥭", "🍍", "🥑", "🍅", "🌽", "🌶️", "🧄",
                "🍞", "🥐", "🥯", "🥞", "🧇", "🧀", "🍖", "🍗",
                "🥩", "🥓", "🍔", "🍟", "🍕", "🌭", "🥪", "🌮",
                "🌯", "🥗", "🍝", "🍜", "🍲", "🍛", "🍣", "🍤",
                "🍙", "🍚", "🥟", "🍦", "🍩", "🍪", "🎂", "🍰",
                "🧁", "🍫", "🍬", "🍿", "☕", "🍵", "🧋", "🍺",
                "🍻", "🥂", "🍷", "🥃", "🍸", "🍹", "🍾", "🥤",
            ),
        ),
        EmojiCategory(
            "🚀",
            "Travel",
            listOf(
                "🚗", "🚕", "🚙", "🚌", "🏎️", "🚓", "🚑", "🚒",
                "🚲", "🛵", "🏍️", "🚆", "🚇", "✈️", "🛫", "🛬",
                "🚀", "🛸", "🚁", "⛵", "🚤", "🚢", "🏠", "🏡",
                "🏢", "🏥", "🏦", "🏨", "🏪", "🏫", "🏛️", "🗽",
                "🗼", "🌉", "⛺", "🏖️", "🏔️", "🌋", "🗺️", "🧭",
            ),
        ),
        EmojiCategory(
            "✨",
            "Objects",
            listOf(
                "⌚", "📱", "💻", "⌨️", "🖥️", "🖱️", "📷", "🎥",
                "🎧", "🎤", "🎵", "🎶", "🎮", "🕹️", "🎲", "🎯",
                "🏆", "🥇", "🥈", "🥉", "⚽", "🏀", "🏈", "⚾",
                "🎾", "🏐", "🎳", "🏋️", "💡", "🔦", "🔋", "🔌",
                "💰", "💵", "💳", "💎", "⚖️", "🔧", "🔨", "⚙️",
                "🔒", "🔓", "🔑", "📌", "📍", "📎", "🔗", "📧",
                "📦", "📝", "📅", "📆", "📈", "📉", "📊", "📚",
                "📖", "🎉", "🎊", "🎈", "🎁", "🎂", "🎄", "🎃",
                "✅", "❌", "⚠️", "❗", "❓", "⭕", "🚫", "♻️",
                "➡️", "⬅️", "⬆️", "⬇️", "🔄", "➕", "➖", "👑",
            ),
        ),
    )

    private val KEYWORD_INDEX: List<Pair<String, String>> = listOf(
        "😂" to "laugh lol lmao haha funny tears joy",
        "🤣" to "rofl laugh lol lmao hilarious floor",
        "😀" to "smile happy grin glad",
        "😊" to "smile blush happy cute warm",
        "😉" to "wink flirt joke",
        "😍" to "love heart eyes crush adore",
        "🥰" to "love hearts cute happy warm",
        "😘" to "kiss love flirt",
        "😎" to "cool sunglasses swag chill",
        "🤩" to "star wow excited amazing",
        "🥳" to "party birthday celebrate hooray",
        "🤔" to "think thinking hmm wonder",
        "🫡" to "salute respect sir yes",
        "🫠" to "melt melting awkward hot",
        "🤗" to "hug hugs warm",
        "🤫" to "shh quiet secret",
        "🙄" to "eyeroll annoyed whatever",
        "😬" to "grimace awkward cringe yikes",
        "😮‍💨" to "sigh exhale relief tired",
        "😴" to "sleep tired bed night zzz",
        "🤒" to "sick ill fever",
        "🥵" to "hot sweat heat",
        "🥶" to "cold freeze ice",
        "🤯" to "mindblown explode shock wow",
        "🥺" to "please puppy cute sad beg",
        "😢" to "sad cry tear upset",
        "😭" to "cry crying sob tears sad lol",
        "😱" to "scream shock omg scared",
        "😤" to "mad angry huff frustrated",
        "😡" to "angry mad furious rage",
        "🤬" to "swear curse angry mad",
        "😈" to "devil evil naughty",
        "💀" to "skull dead rip lol",
        "💩" to "poop shit crap",
        "🤡" to "clown silly",
        "👻" to "ghost spooky boo",
        "🤖" to "robot ai bot tech",
        "🙈" to "monkey hide shy oops",
        "👋" to "wave hi hello bye hey",
        "👌" to "ok okay nice perfect",
        "✌️" to "peace victory two",
        "🤞" to "luck fingers crossed hope",
        "👍" to "thumbs up yes good ok agree",
        "👎" to "thumbs down no bad",
        "👏" to "clap bravo applause congrats",
        "🙌" to "hands celebrate yay praise",
        "🫶" to "heart hands love",
        "🤝" to "handshake deal agree",
        "🙏" to "pray please thanks thank grateful",
        "💪" to "muscle strong gym workout flex",
        "👀" to "eyes look watch see",
        "🧠" to "brain smart think mind ai",
        "🤷" to "shrug dunno idk whatever",
        "🤦" to "facepalm duh oops",
        "🧑‍💻" to "code developer programmer laptop work",
        "❤️" to "heart love red",
        "🧡" to "orange heart love",
        "💛" to "yellow heart love",
        "💚" to "green heart love",
        "💙" to "blue heart love",
        "💜" to "purple heart love",
        "🖤" to "black heart love",
        "🤍" to "white heart love",
        "💔" to "broken heart sad",
        "❤️‍🔥" to "fire heart passion love",
        "💯" to "100 hundred perfect facts real",
        "💥" to "boom bang explode",
        "💬" to "chat message bubble talk",
        "🐶" to "dog puppy pet",
        "🐱" to "cat kitty pet",
        "🐻" to "bear animal",
        "🦊" to "fox animal",
        "🦁" to "lion king",
        "🐸" to "frog pepe",
        "🐐" to "goat greatest",
        "🦄" to "unicorn magic",
        "🌸" to "flower blossom pink spring",
        "🌹" to "rose flower love",
        "🍀" to "clover luck lucky",
        "☀️" to "sun sunny hot morning day",
        "🌧️" to "rain weather wet",
        "❄️" to "snow cold winter ice",
        "🌈" to "rainbow pride color",
        "🔥" to "fire flame lit hot awesome",
        "🌊" to "wave ocean water sea",
        "⭐" to "star favorite gold",
        "✨" to "sparkles shine magic clean",
        "⚡" to "lightning fast bolt zap power",
        "🌙" to "moon night sleep",
        "🌍" to "earth world globe",
        "🍕" to "pizza food dinner",
        "🍔" to "burger food lunch",
        "🍟" to "fries food",
        "🌮" to "taco food",
        "🍣" to "sushi food",
        "🍜" to "ramen noodles soup food",
        "🥗" to "salad healthy food",
        "🍦" to "icecream dessert sweet",
        "🍩" to "donut sweet",
        "🍪" to "cookie sweet",
        "🎂" to "cake birthday party",
        "🍰" to "cake slice dessert",
        "🍫" to "chocolate sweet",
        "🍿" to "popcorn movie",
        "☕" to "coffee cafe morning tea",
        "🧋" to "boba tea drink",
        "🍺" to "beer drink bar pub",
        "🍻" to "cheers beer drinks party",
        "🥂" to "champagne cheers toast celebrate",
        "🍷" to "wine drink dinner",
        "🚗" to "car drive ride",
        "🚲" to "bike bicycle ride",
        "✈️" to "plane flight travel airport",
        "🚀" to "rocket launch fast space moon",
        "🏠" to "home house",
        "🏖️" to "beach vacation summer",
        "🏔️" to "mountain hike snow",
        "📱" to "phone mobile android call",
        "💻" to "laptop computer code work",
        "⌨️" to "keyboard type fluxkey",
        "📷" to "camera photo picture",
        "🎧" to "headphones music audio",
        "🎵" to "music song note",
        "🎮" to "game gaming controller play",
        "🎯" to "target bullseye goal hit",
        "🏆" to "trophy win champion award",
        "👑" to "crown king queen royal",
        "💡" to "idea light bulb bright",
        "💰" to "money cash rich bag dollar",
        "💵" to "dollar money cash bill",
        "💎" to "gem diamond crystal",
        "🔧" to "wrench fix tool repair",
        "⚙️" to "gear settings config",
        "🔒" to "lock secure private",
        "🔑" to "key unlock access",
        "📌" to "pin save note",
        "🔗" to "link url chain",
        "📧" to "email mail inbox",
        "📝" to "note memo write list",
        "📅" to "calendar date schedule",
        "📈" to "chart stonks growth up",
        "📚" to "books read study library",
        "🎉" to "party tada congrats celebrate",
        "🎁" to "gift present birthday",
        "✅" to "check done yes ok green",
        "❌" to "cross no wrong x cancel",
        "⚠️" to "warning alert caution",
        "❗" to "exclamation important alert",
        "❓" to "question what help",
        "🔄" to "refresh sync repeat",
    )

    /** Names for emoji whose Unicode character names are misleading or that join several characters. */
    private val NAMES = mapOf(
        "❤️" to "red heart",
        "❤️‍🔥" to "heart on fire",
        "❤️‍🩹" to "mending heart",
        "❣️" to "heart exclamation",
        "😮‍💨" to "face exhaling",
        "🧑‍💻" to "person at laptop",
        "🙏" to "folded hands",
        "☝️" to "index finger pointing up",
        "👆" to "finger pointing up",
        "👇" to "finger pointing down",
        "👈" to "finger pointing left",
        "👉" to "finger pointing right",
        "☀️" to "sun",
        "⭐" to "star",
        "🌟" to "glowing star",
        "✅" to "check mark",
        "❗" to "exclamation mark",
        "❓" to "question mark",
        "♻️" to "recycling",
        "➡️" to "right arrow",
        "⬅️" to "left arrow",
        "⬆️" to "up arrow",
        "⬇️" to "down arrow",
        "➕" to "plus",
        "➖" to "minus",
    )

    /** Name for a screen reader, e.g. "face with tears of joy". */
    fun spokenName(emoji: String): String = NAMES[emoji] ?: buildString {
        var i = 0
        while (i < emoji.length) {
            val cp = emoji.codePointAt(i)
            i += Character.charCount(cp)
            if (cp == ZERO_WIDTH_JOINER || cp == EMOJI_VARIATION) continue
            val name = Character.getName(cp) ?: continue
            if (isNotEmpty()) append(", ")
            append(name.lowercase().removeSuffix(" sign").removeSuffix(" symbol"))
        }
    }.ifEmpty { "emoji" }

    private const val ZERO_WIDTH_JOINER = 0x200D
    private const val EMOJI_VARIATION = 0xFE0F

    /** Live prefix/substring search over keywords (returns up to 24 matching emojis). */
    fun search(query: String): List<String> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return DEFAULT_RECENTS
        val exactStarts = ArrayList<String>(16)
        val contains = ArrayList<String>(16)
        for ((emoji, tags) in KEYWORD_INDEX) {
            val words = tags.split(' ')
            if (words.any { it.startsWith(q) }) {
                exactStarts.add(emoji)
            } else if (tags.contains(q)) {
                contains.add(emoji)
            }
        }
        val out = ArrayList<String>(24)
        out.addAll(exactStarts)
        out.addAll(contains)
        return out.take(24)
    }
}
