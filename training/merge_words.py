#!/usr/bin/env python3
"""
Merges the word lists that `compile-assets` turns into `lexicon.flx`.

The subtitle list (en_50k.txt) keeps its counts. Words that only wordfreq knows are added with the
count they would have there, except short scraps and possessives. words/left_out.txt names what is
not taken from either, words/capitals.txt what is written with capitals. Standard library only.

Usage: python3 training/merge_words.py en_50k.txt large_en.msgpack.gz OUT
"""

import gzip
import itertools
import pathlib
import re
import sys

WORDS = pathlib.Path(__file__).resolve().parent / "words"
WORDFREQ_WORDS = 100_000  # further down there are mostly rare names and scraps
WORD_RE = re.compile(r"[a-z][a-z']*[a-z]")


def unpack(data: bytes, pos: int = 0):
    """Reads one msgpack value (only the types wordfreq uses). Returns it and the next position."""
    tag = data[pos]
    pos += 1
    if tag < 0x80:
        return tag, pos
    if 0xA0 <= tag < 0xC0 or tag in (0xD9, 0xDA):
        size = tag & 0x1F
        if tag >= 0xD9:
            width = tag - 0xD8
            size, pos = int.from_bytes(data[pos:pos + width], "big"), pos + width
        return data[pos:pos + size].decode("utf-8"), pos + size
    if 0x80 <= tag < 0xA0 or tag in (0xDC, 0xDD):
        size = tag & 0x0F
        if tag >= 0xDC:
            width = 2 * (tag - 0xDB)
            size, pos = int.from_bytes(data[pos:pos + width], "big"), pos + width
        items = []
        for _ in range(size * 2 if tag < 0x90 else size):
            item, pos = unpack(data, pos)
            items.append(item)
        return (dict(zip(items[::2], items[1::2])) if tag < 0x90 else items), pos
    raise ValueError(f"unexpected msgpack type {tag:#x}")


def wordfreq(path: str):
    """Yields (word, frequency), most common first. Group n holds the words of 10^(-n/100)."""
    groups, _ = unpack(gzip.decompress(pathlib.Path(path).read_bytes()))
    if groups[0] != {"format": "cB", "version": 1}:
        raise ValueError(f"{path} is not a wordfreq list")
    for centibels, words in enumerate(groups[1:]):
        for word in words:
            yield word, 10 ** (-centibels / 100)


def listed(name: str):
    lines = (WORDS / name).read_text(encoding="ascii").splitlines()
    return [line for line in lines if line and not line.startswith("#")]


def letters(word: str) -> str:
    return word.replace("'", "").lower()


def main() -> None:
    if len(sys.argv) != 4:
        sys.exit(__doc__.strip())
    subtitles = [line.split() for line in open(sys.argv[1], encoding="utf-8")]
    left_out = set(listed("left_out.txt"))
    total = sum(int(count) for _, count in subtitles)
    rows = [(word, int(count)) for word, count in subtitles if word not in left_out]
    # "dont" and "don't" are one word here: the lexicon looks words up by their letters.
    known = {letters(word) for word, _ in rows if WORD_RE.fullmatch(word)}
    capitals = {word.lower(): word for word in listed("capitals.txt")}

    words = (entry for entry in wordfreq(sys.argv[2]) if WORD_RE.fullmatch(entry[0]))
    for word, frequency in itertools.islice(words, WORDFREQ_WORDS):
        if letters(word) in known or word in left_out:
            continue
        if word not in capitals and (len(letters(word)) < 4 or word.endswith("'s")):
            continue
        known.add(letters(word))
        rows.append((word, round(frequency * total)))

    with open(sys.argv[3], "w", encoding="utf-8") as out:
        out.writelines(f"{capitals.get(word, word)} {count}\n" for word, count in rows)


if __name__ == "__main__":
    main()
