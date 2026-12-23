#!/usr/bin/env python3
"""
Builds the emoji list of the picker (android/app/src/main/assets/emoji/emoji.tsv) from the Unicode
emoji data and the English names and keywords of CLDR.

The sources are pinned by commit and checksum and cached in training/data/emoji. Rerun after
changing a pin, POPULAR or EXTRA:

  python3 training/make_emoji.py

One line per emoji, in the standard order, with four columns split by tabs:

  emoji   name   other search words   place in POPULAR (or empty)   skin tones

  =Name   starts a group
  !word   among the search words: as good as the name, see EXTRA
  +       in front of a line: another person of the emoji above (woman shrugging). It is shown when
          that one is held.
"""

import collections
import hashlib
import pathlib
import re
import sys
import unicodedata
import urllib.request
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parent.parent
CACHE = ROOT / "training/data/emoji"
OUT = ROOT / "android/app/src/main/assets/emoji"

TOOLS = "https://raw.githubusercontent.com/unicode-org/unicodetools/243a758f24ad7d9a900235c580d3ac97de8668e8/"
CLDR = "https://raw.githubusercontent.com/unicode-org/cldr/2518bf7c0c7993b4e4ece18b6d21385efed50409/"  # 49.1
SOURCES = {
    "emoji-test.txt": (
        TOOLS + "unicodetools/data/emoji/18.0/emoji-test.txt",
        "8f3735cda1f92a779d78af67cf86066bb1f07143dc22f2ac29394d9bc57ab21a",
    ),
    "annotations.xml": (
        CLDR + "common/annotations/en.xml",
        "14d0e9bb5003c085250df4ac7bd7ba1e26d92e74174d7a3a2f42dc16e07fb155",
    ),
    "annotationsDerived.xml": (
        CLDR + "common/annotationsDerived/en.xml",
        "a4a6c1a4c341d94179cb116623c5f44c47400a5bc55da483423ef7430ecf622e",
    ),
    "LICENSE": (CLDR + "LICENSE", "3c1daa06f24f8df995f571c2c26010f7d6e334c8d9cfdb153050b66896eff91a"),
}

GROUPS = {
    "Smileys & Emotion": "Smileys",
    "People & Body": "People",
    "Animals & Nature": "Nature",
    "Food & Drink": "Food",
    "Travel & Places": "Travel",
    "Activities": "Activities",
    "Objects": "Objects",
    "Symbols": "Symbols",
    "Flags": "Flags",
}

# Often used emoji, most used first. Decides which of several matches comes first.
POPULAR = """
😂 ❤️ 🤣 👍 😭 🙏 😘 🥰 😍 😊 🎉 😁 💕 🥺 😅 🔥 ☺️ 🤦 ♥️ 🤷 🙄 😆 🤗 😉 🎂 🤔 👏 🙂 😳 🥳 😎 👌 💜 😔 💪 ✨ 💖 👀 😋 😏 😢
👉 💗 😩 💯 🌹 💞 🎈 💙 😃 😡 💐 😜 🙈 🤞 😄 🤤 🙌 🤪 ❣️ 😀 💋 💀 👇 💔 😌 💓 🤩 🙃 😬 😱 😴 🤭 😐 🌞 😒 😇 🌸 😈 🎶 ✌️ 🎊
🥵 😞 💚 ☀️ 🖤 💰 😚 👑 🎁 💥 🙋 ☹️ 😑 🥴 👈 💩 ✅ 👋 🤮 😤 🤢 🌟 ❗ 😥 🌈 💛 😝 😫 😲 🖕 ‼️ 🔴 🌻 🤯 💃 👊 🤬 🏃 😕 👁️ ⚡ ☕
🍀 💦 ⭐ 🦋 🤨 🌺 😹 🤘 🌷 💝 💤 🤝 🐰 😓 💘 🍻 😟 😣 🧐 😠 🤠 😻 🌙 😛 🤙 🙊
🫶 🫡 🫠 🥹 🩷 🤍 🧡 🩵 🤎 ❤️‍🔥 😮‍💨 🫣 🤌 🫂 🥲 😮 🫢 🤫 🥶 🤧 🤒 😷 🤡 👻 🤖 👎 🐶 🐱 🐻 🐸 🦄 🐝 🐐 🚀 🍕 🍔 🌮 🍟 🍣 🍦 🍰 🍩 🍪 🍫 🍿
🍎 🍓 🍑 🍆 🥑 🍌 🍺 🍷 🥂 🍹 🍸 🍾 🧋 🍵 🎃 🎄 🎅 ❄️ 🌧️ ⛄ 🌊 🏖️ 🏠 🚗 ✈️ 🚲 🚌 🚆 ⚽ 🏀 🏈 🎾 🏆 🎮 🎵 🎧 🎤 🎯 📱 💻 📷 📞 📧 📅 📍 📝 📚 📈 ⏰
💡 🔑 🔒 🔗 💵 💸 💎 💍 💊 💄 👶 👩 👨 🏳️‍🌈 ❌ ⚠️ ❓ 🚨 🚩 ♻️ 🆗 🆘 ➡️ ⬅️ ⬆️ ⬇️ ➕ 🇺🇸 🇬🇧
""".split()

# What people type that CLDR has no word for. A word with ! counts like the emoji's name, so the
# emoji comes before the many that only have it as a keyword.
EXTRA = {
    "😂": "!lol !haha ha hahaha",
    "😭": "!sad !cry lol sobbing",
    "💀": "lol dying rip",
    "🤣": "!lol lmfao",
    "😀": "glad hey",
    "😊": "!happy glad cute warm sweet",
    "🙂": "fine okay",
    "😅": "phew oops awkward",
    "😉": "joke kidding jk",
    "😍": "crush adore wow",
    "🥰": "!love cute happy warm adore",
    "🤩": "!wow amazing awesome",
    "😮": "!wow wtf",
    "😳": "wtf",
    "🤯": "wow wtf omg crazy",
    "😱": "!omg wtf scared",
    "🫠": "awkward embarrassed",
    "🤗": "!hug hugs warm welcome",
    "🤫": "secret quiet",
    "🤔": "hmm wonder idk",
    "🙄": "annoyed ugh whatever sigh",
    "😬": "!nervous !awkward cringe yikes oops",
    "😮‍💨": "tired phew",
    "😩": "ugh",
    "😫": "!tired ugh",
    "😔": "sorry",
    "🥺": "!sorry !please cute pls aww",
    "🥹": "aww grateful touched proud",
    "😢": "!sad !cry upset sorry miss",
    "🙁": "sad unhappy",
    "😞": "sorry",
    "🤒": "!sick fever flu",
    "🤢": "ew gross yuck",
    "🤮": "ew gross yuck puke",
    "🥶": "!cold freeze ice brr",
    "🥴": "tipsy",
    "🥱": "!tired !bored boring sleepy",
    "😪": "sleepy",
    "😴": "!sleep goodnight sleepy gn",
    "😤": "huff frustrated determined",
    "😡": "!angry !mad furious wtf",
    "🤬": "curse angry fuck wtf damn",
    "😈": "naughty",
    "💩": "shit crap",
    "🤡": "silly joke",
    "👻": "spooky boo",
    "🤖": "ai bot tech",
    "🙈": "shy oops",
    "🫣": "scared nervous",
    "👋": "!hi !hello !hey !bye goodbye",
    "🖕": "fuck",
    "👌": "!ok nice perfect great",
    "✌️": "two bye",
    "🤞": "!luck hope hopefully",
    "👍": "!yes !good ok okay agree great nice cool",
    "👏": "bravo",
    "🙌": "celebrate yay amazing",
    "🙏": "!thanks !please grateful sorry god hopefully",
    "🫶": "!thanks ily",
    "💪": "workout strength",
    "👀": "watch looking",
    "🧠": "think mind ai smart",
    "🫡": "respect roger",
    "🤦": "duh oops ugh",
    "🙇": "!sorry",
    "🏃": "!run running late",
    "🧑‍💻": "programmer laptop work",
    "👩": "mom mum mother lady",
    "👨": "dad father guy",
    "👴": "grandpa",
    "👵": "grandma",
    "👶": "newborn",
    "🫂": "!hug sorry hugs",
    "💃": "dancing",
    "👑": "!king !queen slay",
    "🍑": "butt ass booty",
    "🍆": "dick",
    "💕": "aww",
    "❤️": "!heart !love loves ily",
    "🧡": "love ily",
    "🖤": "love ily",
    "🤍": "love ily",
    "🩷": "ily",
    "❤️‍🔥": "passion",
    "💯": "facts real true exactly",
    "💥": "bang",
    "💬": "chat",
    "🐶": "good boy",
    "🦁": "king",
    "🐸": "pepe",
    "🐐": "greatest",
    "🦄": "magic",
    "🐰": "easter",
    "🐣": "easter",
    "🥚": "easter",
    "🌸": "!flower !flowers pink",
    "☀️": "!summer hot morning day good",
    "🌧️": "!rain wet raining",
    "❄️": "!winter ice snowing",
    "⛄": "!winter !snowman",
    "🌈": "color colour",
    "🔥": "!lit !hot awesome",
    "🌊": "sea",
    "⭐": "favorite favourite gold",
    "✨": "shine clean magical",
    "⚡": "fast bolt power",
    "🌙": "!night goodnight sleep gn",
    "🌅": "gm sunrise",
    "🌞": "goodmorning gm summer good",
    "🍕": "dinner hungry",
    "🍔": "lunch hungry",
    "🌮": "food lunch",
    "🍜": "noodles",
    "🥗": "healthy",
    "🎂": "!birthday !cake party hbd",
    "🎈": "hbd",
    "🧋": "drink",
    "☕": "cafe",
    "🍺": "pub drinks",
    "🍻": "party friday drinks",
    "🥂": "champagne cheers toast congrats",
    "🍾": "congrats champagne",
    "🍷": "dinner",
    "🚗": "drive ride",
    "✈️": "!travel flight airport vacation trip",
    "🚀": "fast moon",
    "🏖️": "!beach !summer vacation holiday",
    "🏔️": "hike",
    "📱": "android call",
    "📞": "call",
    "💻": "!work code",
    "⌨️": "type fluxkey",
    "📷": "picture",
    "🎧": "headphones music audio",
    "🎵": "!music song",
    "🎮": "!game gaming play",
    "🎯": "goal",
    "🏆": "award",
    "💡": "bright",
    "💵": "cash",
    "💎": "crystal",
    "🔧": "fix repair",
    "⚙️": "settings config",
    "🔒": "secure",
    "🔑": "access",
    "📌": "save note",
    "🔗": "url chain",
    "📧": "inbox",
    "📝": "write list",
    "📅": "schedule",
    "📈": "stonks",
    "🎉": "!congrats !party congratulations yay newyear",
    "🥳": "!party yay congrats congratulations",
    "🎊": "!congrats congratulations",
    "🎄": "!christmas !xmas holidays",
    "🎁": "!present gift bday",
    "✅": "!yes ok green correct yep",
    "❌": "!no wrong nope",
    "🙅": "nope stop",
    "🚫": "nope",
    "🛑": "!stop no",
    "⚠️": "alert careful",
    "❗": "important alert",
    "❓": "what help huh",
    "🔄": "sync repeat",
    "🚨": "alert",
    "✝️": "jesus god",
    "🇺🇸": "!us !usa !america american",
    "🇬🇧": "!uk !britain british england",
    "🇳🇱": "holland dutch",
    "🇩🇪": "german",
    "🇫🇷": "french",
    "🇪🇸": "spanish",
    "🇮🇹": "italian",
    "🇹🇷": "turkey",
    "🇰🇷": "korea",
    "🇨🇿": "czech republic",
    "🇦🇪": "uae dubai",
    "👎": "!no",
    "😃": "!happy",
    "💔": "!heartbroken",
    "🥵": "!hot",
    "🎅": "!christmas",
    "🏠": "!home",
    "🎶": "!music",
    "🍂": "!autumn !fall",
    "🌹": "!flower !flowers",
    "💐": "!flower !flowers",
    "🌷": "!flower !flowers",
    "🌻": "!flower !flowers",
    "🚲": "!bike",
    "😷": "!sick",
    "😠": "!angry",
    "🌳": "!tree",
    "⏰": "!clock !time",
    "🇪🇺": "!eu !europe",
    "🚩": "!flag",
    "😎": "!cool",
    "😰": "!nervous",
    "💒": "!wedding",
    "👰": "!wedding",
    "💍": "!wedding",
    "🐥": "!bird",
    "🍽️": "!food !dinner",
    "😘": "!kiss",
    "💋": "!kiss",
    "🚓": "!police",
    "👮": "!police",
    "🌍": "!world !earth",
    "😇": "!angel",
    "🍀": "!luck",
    "✋": "!stop",
}

VS16 = "\ufe0f"
ZWJ = "\u200d"
TONES = "\U0001f3fb\U0001f3fc\U0001f3fd\U0001f3fe\U0001f3ff"
TONE_NAME = re.compile(r"(light|medium-light|medium|medium-dark|dark) skin tone$")


def fetch(name):
    url, digest = SOURCES[name]
    path = CACHE / name
    if not path.exists():
        with urllib.request.urlopen(url, timeout=60) as r:
            data = r.read()
    else:
        data = path.read_bytes()
    if hashlib.sha256(data).hexdigest() != digest:
        sys.exit(f"error: {name} is not the pinned version ({path if path.exists() else url})")
    CACHE.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    return data.decode("utf-8")


def bare(text):
    return text.replace(VS16, "")


def words(text):
    """Lower-case words as the search sees them. `T-shirt` is found as t, shirt and tshirt."""
    text = unicodedata.normalize("NFKD", text).lower()
    text = re.sub(r"[\u0300-\u036f'’.]", "", text)
    out = []
    for part in text.split():
        pieces = re.findall(r"[a-z0-9]+", part)
        out += pieces
        if len(pieces) > 1:
            out.append("".join(pieces))
    return out


def read_annotations():
    names, keywords = {}, collections.defaultdict(list)
    for file in ("annotations.xml", "annotationsDerived.xml"):
        for a in ET.fromstring(fetch(file)).iter("annotation"):
            if a.get("type") == "tts":
                names[a.get("cp")] = a.text.strip()
            else:
                keywords[a.get("cp")] = [k.strip() for k in a.text.split("|")]
    return names, keywords


def read_emoji():
    """(group, emoji, Unicode name) of every fully-qualified emoji, in the standard order."""
    group = ""
    for line in fetch("emoji-test.txt").splitlines():
        if line.startswith("# group:"):
            group = line.split(":", 1)[1].strip()
        elif "; fully-qualified" in line:
            codes, rest = line.split(";", 1)
            name = re.match(r"\S+ E[\d.]+ (.*)", rest.split("# ", 1)[1]).group(1)
            yield group, "".join(chr(int(c, 16)) for c in codes.split()), name


class Entry:
    def __init__(self, group, text):
        self.group, self.text = group, text
        self.tones = []
        self.people = []


def person_of(text, entries):
    """The emoji a woman's or a man's form belongs to: the same without a gender."""
    plain = bare(text)
    if plain.startswith("👨‍👩") or plain.startswith("👨‍👨"):
        return None
    for sign in ("♀", "♂"):
        if ZWJ + sign in plain:
            return entries.get(plain.replace(ZWJ + sign, "", 1))
    if plain.startswith(("👨" + ZWJ, "👩" + ZWJ)):
        return entries.get("🧑" + plain[1:])
    return None


def main():
    names, keywords = read_annotations()
    entries, by_name = {}, {}
    toned = []
    for group, text, uname in read_emoji():
        if any(t in text for t in TONES):
            toned.append((text, uname))
            continue
        entries[bare(text)] = by_name[uname] = Entry(group, text)

    for text, uname in toned:
        base = entries.get("".join(c for c in bare(text) if c not in TONES))
        if base is None:
            # Two people of different tones are written out; the emoji without tones is a single character.
            name = uname.split(": ")
            rest = [p for p in ": ".join(name[1:]).split(", ") if not TONE_NAME.match(p) and p != "person"]
            base = by_name[name[0] + (": " + ", ".join(rest) if rest else "")]
        base.tones.append(text)

    listed = []
    for key, e in entries.items():
        # The same tone twice first, as those are the usual ones.
        e.tones.sort(key=lambda t: len({c for c in t if c in TONES}))
        owner = entries["👪"] if names[key].startswith("family:") else person_of(e.text, entries)
        # With two people of 25 tones each, holding one emoji could not show them all.
        if owner is not None and owner is not e and len(e.tones) <= len(TONES):
            owner.people.append(e)
        else:
            listed.append(e)

    ranks = {text: i for i, text in enumerate(POPULAR)}
    unknown = [t for t in list(ranks) + list(EXTRA) if t not in {e.text for e in entries.values()}]
    if unknown or len(ranks) != len(POPULAR):
        sys.exit(f"error: POPULAR or EXTRA has an unknown or repeated emoji: {unknown}")

    def line(e, mark=""):
        key = bare(e.text)
        name = names[key]
        more = EXTRA.get(e.text, "")
        found = [w for k in keywords[key] for w in words(k)] + words(more)
        strong = [w for w in more.split() if w[0] == "!"]
        # The head of a dog and the whole dog are both "dog" to the one who looks for it.
        if e.group == "Animals & Nature" and re.fullmatch(r"\w+ face", name):
            strong.append("!" + name.split()[0])
        # The search splits the name at anything that is not a letter or a digit.
        in_name = re.findall(r"[^\W_]+", name.lower())
        extra = [w for w in dict.fromkeys(words(name) + found) if w not in in_name] + strong
        rank = ranks.get(e.text, "")
        return f"{mark}{e.text}\t{name}\t{' '.join(extra)}\t{rank}\t{' '.join(e.tones)}".rstrip("\t") + "\n"

    out, group = [], ""
    for e in listed:
        if e.group != group:
            group = e.group
            out.append(f"={GROUPS[group]}\n")
        out.append(line(e))
        out += [line(p, "+") for p in e.people]

    OUT.mkdir(parents=True, exist_ok=True)
    (OUT / "emoji.tsv").write_text("".join(out), encoding="utf-8")
    licence = fetch("LICENSE")
    (OUT / "LICENSE.txt").write_text(
        "emoji.tsv is made from the Unicode emoji data 18.0 and CLDR 49.1.\n\n" + licence, encoding="utf-8"
    )
    total = len(entries) + len(toned)
    print(f"{len(listed)} listed, {len(entries)} without skin tones, {total} in all, {len(''.join(out).encode())} bytes")


if __name__ == "__main__":
    main()
