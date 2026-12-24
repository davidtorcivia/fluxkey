package dev.fluxkey.ime.keys

/**
 * Signs by the words people have for them, by what they type instead of them, and by the signs they are related to.
 *
 * Each line of [TABLE] has the words, and then what they find, the best first. The lines people need most come first: if only
 * the beginning of a word is there, their order counts. After a `~` most people mean the emoji of that name.
 */
internal object SignNames {
    class Signs(val signs: List<String>, val isEmojiFirst: Boolean, val rank: Int)

    private val byWord = HashMap<String, Signs>(900)
    private val words: Array<String>

    init {
        var rank = 0
        for (line in TABLE.lineSequence()) {
            val text = line.trim()
            if (text.isEmpty()) continue
            val cut = text.indexOf(" = ")
            val isEmojiFirst = text[0] == '~' && text[1] != ' ' && text[1].isLetter()
            val names = (if (cut < 0) text else text.substring(0, cut)).removePrefix(if (isEmojiFirst) "~" else "").split(' ')
            val found = Signs(if (cut < 0) emptyList() else text.substring(cut + 3).split(' '), isEmojiFirst, rank++)
            for (name in names) byWord[name] = found
        }
        words = byWord.keys.filter { it[0].isLetter() }.toTypedArray().also { it.sort() }
    }

    /** What [word] stands for, in small letters. Null if it is not a name. */
    fun named(word: String): Signs? = byWord[word]

    /** What has a name that begins with [start], the name that is needed most first. */
    fun beginning(start: String): List<Signs> {
        if (!start[0].isLetter()) return emptyList()
        var i = words.binarySearch(start)
        if (i < 0) i = -i - 1
        val found = ArrayList<Signs>()
        while (i < words.size && words[i].startsWith(start)) {
            if (words[i] != start) found += byWord.getValue(words[i])
            i++
        }
        found.sortBy { it.rank }
        return found
    }

    /** How [sign] is drawn. Those that nobody could see have a name instead. */
    fun label(sign: String): String = when (sign) {
        TAB -> "Tab"
        NO_BREAK -> "No-break space"
        else -> sign
    }

    fun text(sign: String): String = when (sign) {
        TAB -> "\t"
        NO_BREAK -> "\u00A0"
        else -> sign
    }

    /** Among the signs are some emoji, which can have a skin tone and are kept with the others. */
    fun isEmoji(sign: String) = sign.codePointAt(0) >= 0x1F000 || sign.last() == '\uFE0F' || sign in "⭐✨⚡☕❌✅✋❓"

    /** Every name, for tests. */
    internal val names: Set<String> get() = byWord.keys

    private const val TAB = "TAB"
    private const val NO_BREAK = "NBSP"

    private const val DOLLAR = '$'
    private const val TABLE = """
        euro euros eur = €
        dollar dollars usd = $DOLLAR
        percent percentage pct = % ‰
        degree degrees deg = °
        and ampersand amp = &
        at = @
        hash hashtag octothorpe = #
        arrow arrows = → ← ↑ ↓ ↔
        right rightarrow = → ⇒ ▶
        left leftarrow = ← ⇐ ◀
        up uparrow = ↑ ⇧ ▲
        down downarrow = ↓ ⇩ ▼
        bullet bullets bulletpoint = • ◦ ▪ ‣ ·
        dash dashes = – — - −
        emdash em longdash = —
        endash en = –
        equal equals = = ≠ ≈ ≡
        plus add = + ±
        minus subtract = − - –
        times multiply multiplication multiplied x = × · ✕
        divide divided division = ÷ /
        half onehalf = ½
        quarter onequarter = ¼ ¾
        threequarters = ¾
        third onethird = ⅓ ⅔
        twothirds = ⅔
        fraction fractions = ½ ¼ ¾ ⅓ ⅔
        section = §
        paragraph para pilcrow = ¶ §
        copyright copyrighted = ©
        trademark trade tm = ™ ®
        registered = ®
        pipe verticalbar vertical = |
        ~bar = |
        backslash = \
        slash forwardslash = / \
        tilde = ~
        caret = ^
        backtick backquote = `
        bracket brackets squarebracket squarebrackets = [ ] ( )
        brace braces curly curlybrace curlybraces curlybracket curlybrackets = { }
        parenthesis parentheses paren parens = ( )
        less lessthan = < ≤
        lessequal lessorequal atmost = ≤
        greater greaterthan = > ≥
        greaterequal greaterorequal atleast = ≥
        underscore underline = _
        asterisk = * ⁎ ※
        pound pounds sterling gbp = £ #
        cent cents = ¢
        yen yuan jpy = ¥
        currency currencies = € $DOLLAR £ ¥ ¢
        ~money cash = € $DOLLAR £ ¥
        rupee rupees inr = ₹
        bitcoin btc = ₿
        won krw = ₩
        ruble rouble rubles = ₽
        shekel shekels = ₪
        lira = ₺ ₤
        peso pesos = ₱ $DOLLAR
        franc francs = ₣
        hryvnia = ₴
        dong = ₫
        naira = ₦
        baht = ฿
        tenge = ₸
        ellipsis dots dotdotdot = …
        dot = • · … ● .
        middot middledot interpunct = ·
        hyphen = - ‑
        approx approximately approximate roughly almost = ≈ ~
        notequal unequal notequals = ≠
        plusminus = ±
        infinity infinite inf = ∞
        pi = π
        celsius centigrade = °C °
        fahrenheit = °F °
        kelvin = K
        permille = ‰
        micro mu = µ
        ohm omega = Ω ω
        delta = Δ δ
        root squareroot sqrt = √ ∛
        cuberoot = ∛
        sum summation sigma = Σ σ ∑
        integral = ∫
        product = ∏
        squared square2 = ²
        cubed = ³
        superscript exponent = ² ³ ¹ ⁰ ⁿ
        subscript = ₂ ₁ ₃ ₀ ₙ
        ordinal = º ª
        m2 sqm = m²
        m3 = m³
        km2 = km²
        cm2 = cm²
        cm3 = cm³
        ft2 sqft = ft²
        co2 = CO₂
        h2o = H₂O
        checkmark tick ticks = ✓ ✔ ✅
        ~check = ✓ ✔ ☑
        checkbox = ☐ ☑ ☒
        todo = ☐
        ~done = ✓
        cross = ✗ ❌ ✕ × ✝️
        xmark = ✗ ✕ ❌
        number numbersign = # №
        numero = №
        quote quotes quotation quotationmark curlyquotes doublequote = “ ” „ « "
        openquote = “ ‘
        closequote = ” ’
        singlequote = ‘ ’ '
        apostrophe = ’ '
        guillemet guillemets anglequotes = « » ‹ ›
        lowquote = „ ‚
        question questionmark = ? ¿
        exclamation exclamationmark exclamationpoint bang = ! ¡
        interrobang = ‽
        inverted = ¿ ¡
        colon = :
        semicolon semi = ;
        comma = ,
        period fullstop = .
        dagger = † ‡
        doubledagger = ‡
        prime = ′ ″
        inch inches = ″
        ~feet foot = ′
        arcminute = ′
        arcsecond = ″
        implies = ⇒
        iff = ⇔
        therefore = ∴
        because = ∵
        leftright bothways = ↔ ⇄
        updown = ↕
        northeast = ↗
        northwest = ↖
        southeast = ↘
        southwest = ↙
        enter return = ↵ ⏎
        doublearrow = ⇒ ⇐ ⇔
        chevron chevrons = › ‹ » «
        ~heart hearts = ♥ ♡
        ~star stars = ★ ☆ ✦ ✩
        ~diamond diamonds = ♦ ◆ ◇
        ~spade spades = ♠
        ~club clubs = ♣
        ~music = ♪ ♫
        ~note notes = ♪ ♫
        sharp = ♯ #
        flat = ♭
        natural = ♮
        male = ♂
        female = ♀
        triangle = ▲ △ ▼ ▶ ◀
        circle = ● ○ ◉ ◌
        square = ■ □ ▪ ²
        box = □ ☐ 📦 ■
        block = █ ▓ ▒ ░
        ~info information = ℹ
        careof = ℅
        servicemark = ℠
        reference = ※
        ~shrug = ¯\_(ツ)_/¯
        tableflip = (╯°□°)╯︵┻━┻
        command cmd = ⌘
        option = ⌥
        control ctrl = ⌃
        shift = ⇧
        escape esc = ⎋
        backspace = ⌫
        tab = TAB ⇥
        nbsp nonbreaking nobreak = NBSP
        ~space = NBSP ␣
        alpha = α Α
        beta = β Β
        gamma = γ Γ
        epsilon = ε
        zeta = ζ
        eta = η
        theta = θ Θ
        iota = ι
        kappa = κ
        lambda = λ Λ
        nu = ν
        xi = ξ Ξ
        rho = ρ
        tau = τ
        phi = φ Φ
        chi = χ
        psi = ψ Ψ
        greek = α β γ δ π
        angle = ∠ 📐 ⟨ ⟩
        perpendicular = ⊥
        parallel = ∥
        element elementof = ∈ ∉
        subset = ⊂ ⊆
        superset = ⊃ ⊇
        union = ∪
        intersection = ∩
        emptyset nullset = ∅
        empty null = ∅
        forall = ∀
        exists = ∃
        negation = ¬
        not = ¬ ≠
        or = ∨ |
        xor = ⊕
        partial = ∂
        nabla = ∇
        proportional = ∝
        identical equivalent = ≡
        accent accents = é è ê ñ ç
        umlaut umlauts = ä ö ü
        eszett sharps szlig = ß
        circumflex = ê â î ô û
        acute = é á í ó ú
        grave = ` è à ù
        cedilla ccedil = ç
        ntilde enye = ñ
        eacute = é
        egrave = è
        ecirc = ê
        euml = ë
        aacute = á
        agrave = à
        acirc = â
        auml = ä
        iacute = í
        icirc = î
        iuml = ï
        oacute = ó
        ocirc = ô
        ouml = ö
        uacute = ú
        ugrave = ù
        ucirc = û
        uuml = ü
        aring = å
        oslash = ø
        ae aelig = æ
        oe oelig = œ
        eth = ð
        thorn = þ
        schwa = ə
        macron = ¯
        a = á à ä â æ
        b = 🎂 • 👋 🍺 ₿
        c = © 🎉 ☕ ç ¢
        d = ° $DOLLAR ÷ — Δ
        e = € é è ê ë
        f = 🔥 ½ ¼ ¾ ⅓
        g = 👍 🎁 > ≥
        h = ❤️ 😂 👋 ½ #
        i = ∞ í î ï ¿
        j = 😂 🤣 😉
        k = 😘 👑 ⌘
        l = 😂 ❤️ ← ♥ £
        m = µ − 🎵 💰
        n = ñ ≠ № 🎵 👎
        o = ó ö ô ø 👌
        p = | % + £ π
        q = “ ” ¿ ¼ 👑
        r = → ® √ 🚀 ❤️
        s = ß § ⭐ 😊 ²
        t = ™ ✓ × 👍 ~
        u = ü ú ù û ↑
        v = ✓ | ❤️ ✌️
        w = 👋 😉 ⚠️ ₩
        y = ¥ 👍 😋 ÿ
        z = 😴 ⚡ ζ
        ar = → ← ↑ ↓ 💪
        ba = \ [ 👶 `
        bu = • ◦ 🔥
        ca = ^ 🎂 🐱 🚗
        ch = ✓ ✅ ☐ 😘
        co = © ☕ : 🎉 ,
        cu = { } ³ 🥰
        da = – — 💃
        de = ° Δ 😅
        di = ÷ 💎 ♦
        do = $DOLLAR • 🐶 …
        eq = = ≠ 🐴
        ha = 😂 ½ # 🤣
        mi = − - µ 😘
        pe = % 🐧 🖊️
        pl = + ± 🙏 ✈️
        pr = 🙏 ′ 🎁
        qu = “ ” ? ¿ ¼
        se = § ; 👀
        sl = / \ 😴
        sq = ² √ □ ■
        st = ⭐ ✨ £ ★ ✋
        ta = TAB 🎉 🌮
        th = 👍 🙏 🤔 ⅓ ∴
        ti = ✓ × ⏰ ~
        un = _ 🦄 ∪ ≠
        ~one = ½ ¹
        ~two = ² ⅔
        ~three = ³ ¾
        ~car cat ok no eu us uk am ten ban dance doll pig pin per bull end hear lamb the there time under table bit cube open great super atm
        ~close sing mic low back spa part imp service long double parent for forward full
        think thinking = 🤔 💭
        lock locked = 🔒 🔐 🔓 🔑
        tool tools = 🛠️ 🔧 🔨 ⚙️
        smiley = 😊 🙂 😀
        care = 🤗 🫶 ℅
        milk = 🥛 🍼
        cheese = 🧀
        chocolate = 🍫
        rice = 🍚 🍙
        leaf = 🍃 🍂 🌿
        light = 💡 ☀️
        shopping = 🛒 🛍️
        bag bags = 👜 🛍️ 🎒
        shoe shoes = 👟 👞 👠
        shirt = 👕 👔
        speaker = 🔊 🔈
        knife = 🔪 🗡️
        map = 🗺️ 📍
        golf = ⛳ 🏌️
        doctor = 🧑‍⚕️ 🩺
        boat = ⛵ 🚤
        truck = 🚚 🛻
        bot = 🤖
        new = 🆕 ✨
        forbidden = 🚫 ⛔
        fingerscrossed = 🤞
        highfive = ✋ 🙏
        fistbump = 👊 🤜
        peacesign = ✌️ ☮️
        north = ↑ ↗ ↖
        south = ↓ ↘ ↙
        east = → ↗ ↘
        west = ← ↖ ↙
        ( = ( [ { <
        ) = ) ] } >
        [ = [ { ( <
        ] = ] } ) >
        { = { [ ( <
        } = } ] ) >
        < = < ≤ « ‹ ←
        > = > ≥ » › →
        / = / \ | ÷
        \ = \ / |
        | = | \ / ¦
        - = - – — −
        – = – — - −
        — = — – - −
        = = = ≠ ≈ ≡
        + = + ± × ÷
        _ = _ ~ ^ `
        ~ = ~ ≈ ^ `
        ^ = ^ ~ ` ↑
        ` = ` ´ ^ ~
        @ = @ & © ®
        & = & @ § ¶
        # = # № $DOLLAR € £
        $DOLLAR = $DOLLAR € £ ¥ ¢
        € = € $DOLLAR £ ¥ ¢
        £ = £ € $DOLLAR ¥ ¢
        ¥ = ¥ € $DOLLAR £ ¢
        * = * × • ° %
        % = % ‰ ° *
        ° = ° °C °F % *
        ' = ' ’ ‘ ′ `
        " = " “ ” „ «
        : = : ; … ÷
        ; = ; : · ,
        , = , ; „ ‚
        . = . … • ·
        ! = ! ¡ ‼ ≠
        ? = ? ¿ ‽
        0 = 0 ° ⁰ ₀ ∅
        1 = 1 ½ ¼ ¹ ₁
        2 = 2 ² ₂ ½ ⅔
        3 = 3 ³ ₃ ¾ ⅓
        4 = 4 ⁴ ₄ ¼ ¾
        5 = 5 ⁵ ₅ ⅕ ⅝
        6 = 6 ⁶ ₆ ⅙
        7 = 7 ⁷ ₇ ⅞
        8 = 8 ⁸ ₈ ⅛
        9 = 9 ⁹ ₉
        1/2 = ½
        1/3 = ⅓
        2/3 = ⅔
        1/4 = ¼
        3/4 = ¾
        1/5 = ⅕
        2/5 = ⅖
        3/5 = ⅗
        4/5 = ⅘
        1/6 = ⅙
        5/6 = ⅚
        1/8 = ⅛
        3/8 = ⅜
        5/8 = ⅝
        7/8 = ⅞
        -> --> = → ➜
        <- <-- = ←
        <-> = ↔
        => = ⇒
        <=> = ⇔
        <= = ≤ ⇐
        >= = ≥
        != =/= /= = ≠
        ~= ~~ = ≈
        +- +/- = ±
        -- = — –
        --- = —
        ... .. = …
        << = «
        >> = »
        (c) = ©
        (r) = ®
        (tm) = ™
        !? ?! = ‽ ⁉️
        !! = ‼
        ?? = ⁇ ❓
        <3 = ❤️ ♥ 💕
        </3 = 💔
        :) :-) = 🙂 😊 😀
        :( :-( = 🙁 😞 😢
        ;) ;-) = 😉
        :d :-d = 😄 😁
        :p :-p = 😛 😜
        :o :-o = 😮
        :/ :-/ = 😕 🫤
        :| :-| = 😐
        :* :-* = 😘
        :'( = 😢 😭
        xd = 😆 🤣
        ^^ = 😊
    """
}
