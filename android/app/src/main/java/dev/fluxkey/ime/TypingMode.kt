package dev.fluxkey.ime

import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo

/** How far the keyboard may change what is typed. */
internal enum class TypingMode {
    /** Correction, learning and smart punctuation. */
    CORRECTED,

    /** Exactly as typed, because the app asked for it. The user can overrule this. */
    LITERAL,

    /** Exactly as typed, whatever the user prefers. */
    RAW,
}

/** What is known about a field. [typingModeFor] looks at nothing else. */
internal data class FieldFacts(
    val inputType: Int,
    /** The action of the Enter key, `EditorInfo.IME_ACTION_*`. */
    val action: Int = EditorInfo.IME_ACTION_UNSPECIFIED,
    val packageName: String = "",
    /** Hint, label and field name, as far as the app gives them. */
    val texts: List<String> = emptyList(),
    val isTerminal: Boolean = false,
    /** The user typed sentences here, today or earlier. */
    val isProseByUse: Boolean = false,
    val fieldId: Int = View.NO_ID,
    /** The app turned a password into plain text, so that the user can see it. */
    val isRevealedPassword: Boolean = false,
) {
    /**
     * Finds this field again on the next visit. Null if nothing tells it from the app's other fields.
     *
     * Only ids from the app's resources (`0x7f...`) are the same every time. Android's own (`0x01...`) are
     * shared: every settings dialog has the same one. Compose reports none, Flutter and React Native number
     * their views at run time. Rows of a form can share an id, so the hint is part of the key too. It can
     * name a person, so only its hash is kept.
     */
    fun storageKey(): String? {
        // One view shows every field of every web page.
        if (packageName.isEmpty() || packageName.startsWith("org.mozilla.")) return null
        // People search for sentences today and for a username tomorrow.
        if (isSearch) return null
        val text = texts.joinToString("\n").trim()
        val id = if (fieldId ushr 24 in 2..0x7f) "#%x".format(fieldId) else ""
        val hint = if (text.isNotEmpty()) "~%x".format(text.hashCode()) else ""
        if (id.isEmpty() && hint.isEmpty()) return null
        return "$packageName $id$hint %x".format(inputType)
    }
}

/**
 * Decides whether typing in a field is corrected.
 *
 * `TYPE_TEXT_FLAG_NO_SUGGESTIONS` should mean usernames and codes, but browsers set it for every web field
 * with `autocomplete="off"`, SearchView sets it when it shows its own suggestions, and big chat apps set it
 * on the message box. So the other signs decide what it is worth, the most reliable ones first:
 *
 * 1. Passwords (by type or by hint, also while they are shown), addresses, filters, terminals and everything
 *    but text: never corrected.
 * 2. Without the flag, text is corrected.
 * 3. A hint that names a login or a code, or a code editor: as typed.
 * 4. Several lines, sentence capitals, a Send key, a web field or a hint like "Message": corrected.
 * 5. Fields for names and codes: as typed. Names have spaces too, so rule 7 would misread them.
 * 6. An app that is all about writing to people or taking notes, except its search boxes: corrected.
 * 7. A field where the user has typed sentences before: corrected.
 * 8. Anything else: as typed.
 */
internal fun typingModeFor(field: FieldFacts): TypingMode {
    val type = field.inputType
    val variation = type and InputType.TYPE_MASK_VARIATION
    if (field.isTerminal || type and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT) return TypingMode.RAW
    if (variation in RAW_VARIATIONS || field.isRevealedPassword || field.isPasswordByHint) return TypingMode.RAW
    if (type and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS == 0) return TypingMode.CORRECTED

    val hints = field.hintKinds
    return when {
        HintKind.LOGIN in hints || field.packageName in CODE_EDITORS -> TypingMode.LITERAL
        type and PROSE_FLAGS != 0 || variation in PROSE_VARIATIONS -> TypingMode.CORRECTED
        field.action == EditorInfo.IME_ACTION_SEND || HintKind.PROSE in hints -> TypingMode.CORRECTED
        type and NAME_OR_CODE_FLAGS != 0 || variation in NAME_VARIATIONS -> TypingMode.LITERAL
        field.packageName in PROSE_APPS && !field.isSearch -> TypingMode.CORRECTED
        field.isProseByUse -> TypingMode.CORRECTED
        else -> TypingMode.LITERAL
    }
}

/**
 * A password whose input type does not say so, only its hint. The app shows it, but it is just as private.
 * Several lines without the flag are for text, which can be about passwords.
 */
internal val FieldFacts.isPasswordByHint: Boolean
    get() = inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT &&
        (inputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0 || inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE == 0) &&
        HintKind.PASSWORD in hintKinds

private val FieldFacts.isSearch: Boolean
    get() = action == EditorInfo.IME_ACTION_SEARCH || HintKind.SEARCH in hintKinds

private val FieldFacts.hintKinds: List<HintKind>
    get() = texts.map { hintKind(it, this) }

private val RAW_VARIATIONS = setOf(
    InputType.TYPE_TEXT_VARIATION_PASSWORD,
    InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
    InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
    InputType.TYPE_TEXT_VARIATION_URI,
    InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
    InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
    InputType.TYPE_TEXT_VARIATION_FILTER,
)

private val PROSE_VARIATIONS = setOf(
    InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT,
    InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE,
    InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE,
    InputType.TYPE_TEXT_VARIATION_EMAIL_SUBJECT,
)

private val NAME_VARIATIONS = setOf(
    InputType.TYPE_TEXT_VARIATION_PERSON_NAME,
    InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS,
)

private const val PROSE_FLAGS = InputType.TYPE_TEXT_FLAG_AUTO_CORRECT or
    InputType.TYPE_TEXT_FLAG_AUTO_COMPLETE or
    InputType.TYPE_TEXT_FLAG_MULTI_LINE or
    InputType.TYPE_TEXT_FLAG_CAP_SENTENCES

private const val NAME_OR_CODE_FLAGS = InputType.TYPE_TEXT_FLAG_CAP_WORDS or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS

// --- What a hint says (English only)

private enum class HintKind { UNKNOWN, SEARCH, PROSE, LOGIN, PASSWORD }

/**
 * Passwords and usernames count wherever they stand. Of the other telling words the last one before a "to",
 * "from" and so on decides: "Chat PIN" is a code, "Message #code" a message, "Code from the message" a code.
 */
private fun hintKind(text: String, field: FieldFacts): HintKind {
    // Field names are often written `loginName` or `OTPCode`.
    val words = HINT_WORD.findAll(text.replace(WORD_END, "$1 ")).map { singular(it.value.lowercase()) }.toList()
    fun at(i: Int, set: Set<String>) = words[i] in set || "${words[i]} ${words.getOrNull(i + 1)}" in set
    fun has(set: Set<String>) = words.indices.any { at(it, set) }

    if (has(PASSWORD_WORDS)) return HintKind.PASSWORD
    val isSentence = words.count { it[0].isLetter() } > 3
    val multiLine = field.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0
    if (has(USERNAME_WORDS) && !(multiLine && isSentence)) return HintKind.LOGIN
    // "What went wrong with your login?" or "Text or link" on a field that is made for sentences.
    val forSentences = multiLine || field.inputType and InputType.TYPE_TEXT_FLAG_CAP_SENTENCES != 0 ||
        field.action == EditorInfo.IME_ACTION_SEND
    if (forSentences && (isSentence || has(PROSE_WORDS) || "text" in words)) return HintKind.UNKNOWN

    val isTalk = has(TALK_WORDS)
    var kind = HintKind.UNKNOWN
    for ((i, word) in words.withIndex()) {
        if (word in CONNECTORS && (kind > HintKind.SEARCH || "text" in words.take(i))) break
        kind = when {
            at(i, SECRET_WORDS) -> HintKind.PASSWORD
            // "Recovery code" stays private.
            at(i, LOGIN_WORDS) || (at(i, CODE_WORDS) && !isTalk) -> maxOf(kind, HintKind.LOGIN)
            word in SEARCH_WORDS && kind == HintKind.UNKNOWN -> HintKind.SEARCH
            // "Search messages" is no message.
            (word in PROSE_WORDS || word in TALK_WORDS) && kind != HintKind.SEARCH -> HintKind.PROSE
            else -> kind
        }
    }
    return kind
}

private fun singular(word: String) =
    if (word.length > 2 && word.endsWith('s') && !word.endsWith("ss")) word.dropLast(1) else word

private val HINT_WORD = Regex("\\p{L}+(?:['\u2019]\\p{L}+)*|[#@]")
private val WORD_END = Regex("(\\p{Ll}(?=\\p{Lu})|\\p{Lu}(?=\\p{Lu}\\p{Ll}{2}))")
private val CONNECTORS = setOf(
    "to", "about", "from", "for", "on", "in", "by", "with", "of", "at", "as", "via", "or", "#", "@",
)

// All in the singular, one or two words each.

private val PASSWORD_WORDS = setOf(
    "password", "passwd", "pwd", "passcode", "passphrase", "pass word", "pass code", "pass phrase", "cvv", "cvc",
    "mnemonic", "secret key", "private key", "security key", "recovery key", "recovery phrase", "recovery word",
    "seed phrase", "seed word", "secret phrase", "secret word", "backup phrase",
)
private val USERNAME_WORDS = setOf("username", "userid", "user name", "user id")

/** Private too, but "Secret message" is a message. */
private val SECRET_WORDS = setOf("secret", "recovery", "seed")
private val LOGIN_WORDS = setOf(
    "login", "log in", "signin", "sign in", "nickname", "nick name", "display name", "screen name", "otp", "captcha",
    "surname", "first name", "last name", "full name",
)

/** These are ordinary words too: "Tell everyone what your pin is about". */
private val CODE_WORDS = setOf(
    "code", "pin", "serial", "token", "handle", "email", "e mail", "url", "link", "website", "iban", "user", "id", "key",
    "account", "promo", "coupon", "voucher", "pincode", "promocode", "zipcode", "postcode",
)

private val PROSE_WORDS = setOf(
    "message", "msg", "dm", "chat", "reply", "respond", "comment", "caption", "say", "post", "tweet", "note", "compose",
    "composer", "bio", "describe", "description", "feedback", "review", "thought",
)

/** Only a hint for free text has these. */
private val TALK_WORDS = setOf("something", "anything", "everyone", "follower", "mind", "about")
private val SEARCH_WORDS = setOf("search", "find")

// --- What the typing says

/** Letters with an apostrophe inside or a mark behind them, but not `foo.bar`, `user_1` or `@name`. */
private val WORD_AND_SPACE = Regex("(?:^|\\s)(\\p{L}[\\p{L}'’]*\\p{L})[.,!?]? +$")
private const val CODE_SYMBOLS = ";{}()[]<>=\\|_$`"

/**
 * True if a letter typed between [before] and [after] starts the second word of a sentence. Usernames and codes
 * have no spaces. `XKCD ABCD` is still a code, and program code has spaces but also symbols.
 */
internal fun startsAnotherWord(before: String, after: String): Boolean {
    val word = WORD_AND_SPACE.find(before)?.groupValues?.get(1) ?: return false
    return word.any { it.isLowerCase() } && (before + after).none { it in CODE_SYMBOLS }
}

/**
 * True for program code in a field that was taken for prose. Much stricter than [CODE_SYMBOLS]: people do
 * write brackets, and `;)`.
 */
internal fun looksLikeCode(text: String): Boolean = text.any { it in CODE_MARKS } || LINE_ENDS_IN_SEMICOLON in text

/** Typed in such a field, one of these is enough. */
internal const val CODE_MARKS = "{}="
private val LINE_ENDS_IN_SEMICOLON = Regex("; *\n")

/**
 * Counts corrections that the user takes back one after the other. Someone who does that
 * [REVERTS_TO_FORGET] times without letting a single one stand does not want any.
 */
internal class RevertCounter {
    private var reverted = 0
    private var lastStands = false

    fun corrected() {
        if (lastStands) reverted = 0
        lastStands = true
    }

    /** Returns true if this was one too many. */
    fun reverted(): Boolean {
        lastStands = false
        return ++reverted >= REVERTS_TO_FORGET
    }

    fun reset() {
        reverted = 0
        lastStands = false
    }

    companion object {
        const val REVERTS_TO_FORGET = 3
    }
}

// --- Apps, by exact package name

/** Editors for program code. They may well ask for no suggestions on a field with several lines. */
private val CODE_EDITORS = setOf(
    "com.foxdebug.acode", "com.foxdebug.acodefree", "io.spck", "com.aide.ui", "com.itsaky.androidide",
    "com.rhmsoft.code", "com.blacksquircle.ui", "com.teejay.trebedit", "com.paprbit.dcoder", "ru.iiec.pydroid3",
    "ru.iiec.jvdroid", "ru.iiec.cxxdroid", "com.alif.ide", "com.alif.ide.cpp", "com.alif.ide.python",
    "com.qamar.ide.java", "com.qamar.ide.web",
)

/**
 * Apps for writing to people and taking notes. They set the flag on ordinary text; Instagram does on direct messages.
 *
 * Telegram, its forks and FairEmail are left out on purpose. Their message boxes have other signs of prose, and
 * they set the flag alone only on fields for accounts, some without a hint.
 */
private val PROSE_APPS = setOf(
    // Messages
    "com.whatsapp", "com.whatsapp.w4b", "com.facebook.orca", "com.facebook.mlite", "com.google.android.apps.messaging",
    "com.google.android.talk", "com.samsung.android.messaging", "com.android.mms", "com.android.messaging",
    "com.oneplus.mms", "com.textra", "com.moez.QKSMS", "org.thoughtcrime.securesms", "im.molly.app", "com.discord",
    "jp.naver.line.android", "com.linecorp.linelite", "com.viber.voip", "com.tencent.mm", "com.tencent.mobileqq",
    "com.kakao.talk", "com.skype.raider", "com.zing.zalo", "com.imo.android.imoim", "ch.threema.app", "com.wire",
    "im.vector.app", "io.element.android.x", "com.beeper.android", "com.beeper.ima", "com.groupme.android",
    "kik.android", "network.loki.messenger", "org.briarproject.briar.android", "com.vk.im", "com.nhn.android.band",
    "com.valvesoftware.android.steam.friendsui",
    // Social
    "com.instagram.android", "com.instagram.lite", "com.instagram.barcelona", "com.facebook.katana", "com.facebook.lite",
    "com.facebook.pages.app", "com.twitter.android", "com.twitter.android.lite", "com.snapchat.android",
    "com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "com.ss.android.ugc.aweme", "com.reddit.frontpage",
    "ml.docilealligator.infinityforreddit", "com.laurencedawson.reddit_sync", "free.reddit.news",
    "com.andrewshu.android.reddit", "com.rubenmayayo.reddit", "com.linkedin.android", "com.pinterest", "com.tumblr",
    "xyz.blueskyweb.app", "org.joinmastodon.android", "org.joinmastodon.android.sk", "org.joinmastodon.android.moshinda",
    "com.keylesspalace.tusky", "fr.gouv.etalab.mastodon", "com.bereal.ft", "com.google.android.youtube",
    "tv.twitch.android.app", "com.vkontakte.android", "com.sina.weibo", "com.quora.android", "com.nextdoor",
    "com.clubhouse.app",
    // Dating
    "com.tinder", "com.bumble.app", "co.hinge.app", "com.badoo.mobile", "com.okcupid.okcupid",
    "com.match.android.matchmobile", "com.pof.android", "com.grindrapp.android", "com.ftw_and_co.happn",
    // Mail
    "com.google.android.gm", "com.google.android.gm.lite", "com.microsoft.office.outlook",
    "com.yahoo.mobile.client.android.mail", "com.samsung.android.email.provider", "ch.protonmail.android",
    "de.tutao.tutanota", "com.fsck.k9", "net.thunderbird.android", "me.bluemail.mail",
    "com.readdle.spark", "org.kman.AquaMail", "com.easilydo.mail", "com.my.mail", "ru.mail.mailapp", "ru.yandex.mail",
    // Notes and documents
    "com.google.android.keep", "notion.id", "com.evernote", "com.microsoft.office.onenote", "com.microsoft.todos",
    "com.todoist", "com.ticktick.task", "md.obsidian", "net.cozic.joplin", "com.standardnotes", "com.automattic.simplenote",
    "com.samsung.android.app.notes", "com.socialnmobile.dictapps.notepad.color.note", "com.google.android.apps.tasks",
    "com.google.android.apps.docs.editors.docs", "com.microsoft.office.word",
    // Work
    "com.Slack", "com.microsoft.teams", "com.google.android.apps.dynamite", "com.facebook.workchat", "com.facebook.work",
    "com.mattermost.rn", "chat.rocket.android", "com.zulipmobile", "us.zoom.videomeetings", "com.cisco.wx2.android",
    "com.asana.app", "com.trello", "com.basecamp.bc3", "com.monday.monday", "com.atlassian.android.jira.core",
)
