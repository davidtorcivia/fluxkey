#!/usr/bin/env python3
"""
FluxKey Personal Corpus Seeder (100% Offline on Mac).

Reads a plain-text export of your own messages, emails, or notes (one message per line),
computes your personal word frequencies and bigrams, and merges them cleanly with the
base English frequency list before compiling `lexicon.flx` and `ngram.fln`.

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

TOKEN_RE = re.compile(r"[A-Za-z][A-Za-z']{0,23}")


def main() -> None:
    ap = argparse.ArgumentParser(description="Seed FluxKey lexicon/ngrams with your personal writing style.")
    ap.add_argument("--personal", required=True, help="Path to plain-text personal writing export")
    ap.add_argument("--base-freq", required=True, help="Base English frequency list (word count)")
    ap.add_argument("--base-bigrams", required=True, help="Base English bigram counts (w1 w2 count)")
    ap.add_argument("--out-dir", required=True, help="Output directory for merged frequency files")
    ap.add_argument("--boost", type=float, default=250.0, help="Weight multiplier per personal occurrence")
    args = ap.parse_args()

    out_dir = pathlib.Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)

    uni = collections.Counter()
    bi = collections.Counter()
    casing_pref = collections.Counter()

    personal_text = pathlib.Path(args.personal).read_text(encoding="utf-8", errors="ignore")
    for line in personal_text.splitlines():
        toks = TOKEN_RE.findall(line)
        prev = None
        for tok in toks:
            low = tok.lower()
            uni[low] += 1
            if any(c.isupper() for c in tok[1:]) or (tok[0].isupper() and prev is not None):
                casing_pref[(low, tok)] += 1
            if prev is not None:
                bi[(prev, low)] += 1
            prev = low

    # Resolve best personal casing override (e.g., PostgreSQL, macOS, friend names).
    best_case = {}
    for (low, form), cnt in casing_pref.most_common():
        if low not in best_case and cnt >= 2:
            best_case[low] = form

    # Merge unigrams.
    merged_uni = collections.defaultdict(float)
    for line in pathlib.Path(args.base_freq).read_text(encoding="utf-8", errors="ignore").splitlines():
        parts = line.split()
        if len(parts) >= 2:
            try:
                merged_uni[parts[0]] += float(parts[1])
            except ValueError:
                pass

    for low, cnt in uni.items():
        key = best_case.get(low, low)
        merged_uni[key] += cnt * args.boost

    out_freq = out_dir / "en_personal.txt"
    with out_freq.open("w", encoding="utf-8") as f:
        for word, score in sorted(merged_uni.items(), key=lambda kv: kv[1], reverse=True):
            f.write(f"{word} {int(score)}\n")

    # Merge bigrams.
    merged_bi = collections.defaultdict(float)
    for line in pathlib.Path(args.base_bigrams).read_text(encoding="utf-8", errors="ignore").splitlines():
        parts = line.split()
        if len(parts) >= 3:
            try:
                merged_bi[(parts[0].lower(), parts[1].lower())] += float(parts[2])
            except ValueError:
                pass

    for (w1, w2), cnt in bi.items():
        if cnt >= 2:
            merged_bi[(w1, w2)] += cnt * (args.boost * 40.0)

    out_bi = out_dir / "count_2w_personal.txt"
    with out_bi.open("w", encoding="utf-8") as f:
        for (w1, w2), score in sorted(merged_bi.items(), key=lambda kv: kv[1], reverse=True)[:150_000]:
            f.write(f"{w1}\t{w2}\t{int(score)}\n")

    print(f"Merged {len(uni)} personal unique words & {len(bi)} bigrams -> {out_dir}")
    print("Compile into APK assets with:")
    print(f"  cd core && cargo run --release -p fluxkey-bench -- compile-assets {out_freq} {out_bi} ../android/app/src/main/assets")


if __name__ == "__main__":
    main()
