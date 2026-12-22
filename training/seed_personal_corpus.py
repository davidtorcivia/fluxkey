#!/usr/bin/env python3
"""
FluxKey Personal Corpus Seeder (runs entirely offline).

Reads a plain-text export of your own messages, emails, or notes (one message per line),
computes your personal word frequencies and bigrams, and merges them with the base English
frequency lists before compiling `lexicon.flx` and `ngram.fln`.

Usage:
  python3 training/seed_personal_corpus.py \
      --personal ~/Desktop/my_messages.txt \
      --base-freq training/data/en_50k.txt \
      --base-bigrams training/data/count_2w.txt \
      --out-dir training/data/personalized
"""

import argparse
import collections
import pathlib
import re
import shlex
import sys

REPO = pathlib.Path(__file__).resolve().parent.parent

# Phones and Macs type U+2019 by default, so "don't" usually arrives with a curly apostrophe.
APOSTROPHES = str.maketrans({"\u2019": "'", "\u2018": "'", "\u02bc": "'", "\uff07": "'"})
NOT_PROSE_RE = re.compile(r"\S*(?:://|@|www\.)\S*|[^\s.]+(?:\.[A-Za-z0-9]{2,})+(?:/\S*)?")
SENTENCE_END_RE = re.compile(r"[.!?\u2026]+[\"')\]\u201d]*(?=\s|$)")
WORD_RE = re.compile(r"[A-Za-z]+(?:'[A-Za-z]+)*")
MAX_WORD_LEN = 24  # `compile-assets` drops anything longer

# `Lexicon::seed_contraction_variants` gives these a tuned prior, but only when the frequency file
# has no row for them, so a low personal count would make them rarer instead of more common.
COMPILER_SEEDED = {"it's", "we're", "we'll", "i'll", "i'd", "we'd", "he'll", "she'll", "lets"}

# Base bigram counts come from a trillion-word corpus and `compile-assets` keeps the top 120k rows
# (count >= ~266,000), so a repeated personal bigram needs a weight that clears that bar.
BIGRAM_BOOST = 2_000.0
MAX_PERSONAL_BIGRAMS = 40_000


def sentences(text: str):
    """Yields sentences as lists of words; None marks a gap (number, URL, non-English word)."""
    for line in text.translate(APOSTROPHES).splitlines():
        for sentence in SENTENCE_END_RE.split(NOT_PROSE_RE.sub(" \x00 ", line)):
            words = []
            for chunk in sentence.split():
                # Split "well-known" / "and/or", then reject pieces with digits or accents whole:
                # keeping the ASCII part would teach the lexicon fragments such as "caf".
                for piece in re.split(r"[^\w'\x00]+|_", chunk):
                    piece = piece.strip("'")
                    if piece:
                        ok = WORD_RE.fullmatch(piece) and len(piece) <= MAX_WORD_LEN
                        words.append(piece if ok else None)
            if any(words):
                yield words


def count_personal(text: str):
    uni = collections.Counter()
    bi = collections.Counter()
    forms = collections.defaultdict(collections.Counter)
    for words in sentences(text):
        letters = "".join(w for w in words if w)
        shouting = letters.isupper() and len([w for w in words if w]) > 1
        prev = None
        for i, word in enumerate(words):
            if word is None:
                prev = None
                continue
            low = word.lower()
            uni[low] += 1
            # The first word's capital is only grammar, unless the capital is inside (iPhone).
            if not shouting and (i > 0 or not word[1:].islower()):
                forms[low][word] += 1
            if prev is not None:
                bi[(prev, low)] += 1
            prev = low

    casing = {}
    for low, seen in forms.items():
        form, cnt = seen.most_common(1)[0]
        if form != low and len(low) > 1 and cnt >= 2 and cnt * 2 > sum(seen.values()):
            casing[low] = form
    return uni, bi, casing


def merge_unigrams(base, uni, casing, boost: float, min_count: int):
    merged = collections.defaultdict(float)
    spelling = {}
    for word, cnt in base:
        merged[word.lower()] += cnt
        spelling.setdefault(word.lower(), word)
    spelling.update(casing)
    skipped = 0
    for low, cnt in uni.items():
        if low in COMPILER_SEEDED:
            continue
        if low not in merged and cnt < min_count:
            skipped += 1
            continue
        merged[low] += cnt * boost
    # One row per word: the compiler keeps the casing of the most frequent spelling it sees.
    return {spelling.get(low, low): score for low, score in merged.items()}, skipped


def merge_bigrams(base, bi, boost: float):
    merged = collections.defaultdict(float)
    for w1, w2, cnt in base:
        merged[(w1.lower(), w2.lower())] += cnt
    for pair, cnt in bi.most_common(MAX_PERSONAL_BIGRAMS):
        if cnt >= 2:
            merged[pair] += cnt * boost * BIGRAM_BOOST
    return merged


def read_rows(path: pathlib.Path, n_words: int):
    rows = []
    with path.open(encoding="utf-8", errors="ignore") as f:
        for line in f:
            parts = line.split()
            if len(parts) <= n_words:
                continue
            try:
                rows.append((*parts[:n_words], float(parts[n_words])))
            except ValueError:
                continue
    if not rows:
        sys.exit(f"error: no usable rows in {path}")
    return rows


def existing_file(arg: str) -> pathlib.Path:
    path = pathlib.Path(arg).expanduser()
    if not path.is_file():
        raise argparse.ArgumentTypeError(f"no such file: {path}")
    return path


def main() -> None:
    ap = argparse.ArgumentParser(description="Seed FluxKey lexicon/ngrams with your personal writing style.")
    ap.add_argument("--personal", required=True, type=existing_file, help="Path to plain-text personal writing export")
    ap.add_argument("--base-freq", required=True, type=existing_file, help="Base English frequency list (word count)")
    ap.add_argument("--base-bigrams", required=True, type=existing_file, help="Base English bigram counts (w1 w2 count)")
    ap.add_argument("--out-dir", required=True, type=pathlib.Path, help="Output directory for merged frequency files")
    ap.add_argument("--boost", type=float, default=250.0, help="Weight multiplier per personal occurrence")
    ap.add_argument(
        "--min-count",
        type=int,
        default=3,
        help="Uses required before a word missing from the base list is added (keeps your typos out)",
    )
    args = ap.parse_args()
    if args.boost <= 0:
        ap.error("--boost must be positive")

    base_uni = read_rows(args.base_freq, 1)
    base_bi = read_rows(args.base_bigrams, 2)
    uni, bi, casing = count_personal(args.personal.read_text(encoding="utf-8", errors="ignore"))
    if not uni:
        sys.exit(f"error: no English words found in {args.personal}")

    merged_uni, skipped = merge_unigrams(base_uni, uni, casing, args.boost, args.min_count)
    merged_bi = merge_bigrams(base_bi, bi, args.boost)

    out_dir = args.out_dir.expanduser().resolve()
    out_dir.mkdir(parents=True, exist_ok=True)
    out_freq = out_dir / "en_personal.txt"
    with out_freq.open("w", encoding="utf-8") as f:
        for word, score in sorted(merged_uni.items(), key=lambda kv: kv[1], reverse=True):
            f.write(f"{word} {int(score)}\n")
    out_bi = out_dir / "count_2w_personal.txt"
    with out_bi.open("w", encoding="utf-8") as f:
        for (w1, w2), score in sorted(merged_bi.items(), key=lambda kv: kv[1], reverse=True)[:150_000]:
            f.write(f"{w1}\t{w2}\t{int(score)}\n")

    print(f"Merged {len(uni)} personal unique words & {len(bi)} bigrams -> {out_dir}")
    print(f"  {len(casing)} personal spellings; {skipped} unknown words used under {args.min_count} times left out")
    print("Compile into APK assets with:")
    cmd = [out_freq, out_bi, REPO / "android/app/src/main/assets"]
    print(
        f"  (cd {shlex.quote(str(REPO / 'core'))} && cargo run --release -p fluxkey-bench -- compile-assets "
        + " ".join(shlex.quote(str(c)) for c in cmd)
        + ")"
    )


if __name__ == "__main__":
    main()
