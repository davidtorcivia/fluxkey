#!/usr/bin/env bash
set -euo pipefail

# Downloads the public word lists and rebuilds lexicon.flx + ngram.fln from them, byte for byte as
# they are in the repository. The sources are pinned, so a rebuild changes nothing unless the lists
# in training/words or the compiler did. With --check the result is only compared.
ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
DATA_DIR="$ROOT_DIR/training/data"
ASSETS_DIR="$ROOT_DIR/android/app/src/main/assets"
CHECK="${1:-}"

die() {
  echo "error: $*" >&2
  exit 1
}

[[ -z "$CHECK" || "$CHECK" == "--check" ]] || die "usage: $0 [--check]"
for tool in curl cargo python3 tar; do
  command -v "$tool" >/dev/null 2>&1 || die "$tool not found."
done

mkdir -p "$DATA_DIR" "$ASSETS_DIR"
# Inside DATA_DIR so the final mv is a rename on the same filesystem.
TMP_DIR="$(mktemp -d "$DATA_DIR/.tmp.XXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

sha256() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1
}

# fetch SHA256 URL FILE: keeps an earlier download if it is the right file.
fetch() {
  local want="$1" url="$2" name="$3" got
  if [[ -f "$DATA_DIR/$name" && "$(sha256 "$DATA_DIR/$name")" == "$want" ]]; then return; fi
  curl -fL --silent --show-error --retry 4 --connect-timeout 20 --speed-limit 1000 --speed-time 30 \
    -o "$TMP_DIR/$name" "$url" || die "could not download $url"
  got="$(sha256 "$TMP_DIR/$name")"
  [[ "$got" == "$want" ]] || die "$url has the checksum $got, not $want."
  mv -f "$TMP_DIR/$name" "$DATA_DIR/$name"
}

echo "[1/4] Subtitle word counts, word pairs and wordfreq..."
fetch 5351ff405b1126ef555791dd4d9798a48e3e9a501a9fc481a9da957752cfb458 \
  "https://raw.githubusercontent.com/hermitdave/FrequencyWords/525f9b560de45753a5ea01069454e72e9aa541c6/content/2018/en/en_50k.txt" \
  en_50k.txt
fetch dffae8066b78dce0a6667cf5f58e567054f902674667090a7ac8a8a44628b05c \
  "https://raw.githubusercontent.com/rspeer/wordfreq/912caf64b657478d1dff1138efdc078947d54bb1/wordfreq/data/large_en.msgpack.gz" \
  large_en.msgpack.gz
# Peter Norvig's count_2w.txt in lower case. His own page has no fixed version.
fetch 3dcc7cd1e9bba3f3ffe6a0e54d98377bc502fc34e9e9d8c8199ac5636924f023 \
  "https://files.pythonhosted.org/packages/64/68/08112f4c2888f41520e54e2d0b22dcec5adb28cddf4eeca344eb9da04177/wordsegment-1.3.1.tar.gz" \
  wordsegment-1.3.1.tar.gz
tar -xzOf "$DATA_DIR/wordsegment-1.3.1.tar.gz" wordsegment-1.3.1/wordsegment/bigrams.txt >"$TMP_DIR/bigrams.txt"
mv -f "$TMP_DIR/bigrams.txt" "$DATA_DIR/bigrams.txt"

echo "[2/4] Merging the word lists..."
python3 "$ROOT_DIR/training/merge_words.py" \
  "$DATA_DIR/en_50k.txt" "$DATA_DIR/large_en.msgpack.gz" "$TMP_DIR/words.txt"
mv -f "$TMP_DIR/words.txt" "$DATA_DIR/words.txt"

echo "[3/4] Compiling lexicon.flx and ngram.fln..."
(cd "$ROOT_DIR/core" && cargo run --release -p fluxkey-bench -- compile-assets \
  "$DATA_DIR/words.txt" "$DATA_DIR/bigrams.txt" "$TMP_DIR/assets")

echo "[4/4] Comparing with $ASSETS_DIR..."
changed=0
for asset in lexicon.flx ngram.fln; do
  [[ -s "$TMP_DIR/assets/$asset" ]] || die "compile-assets did not produce $asset."
  if cmp -s "$TMP_DIR/assets/$asset" "$ASSETS_DIR/$asset"; then
    echo "  $asset is the same"
  else
    echo "  $asset is different"
    changed=1
  fi
done
if [[ "$CHECK" == "--check" ]]; then exit "$changed"; fi
mv -f "$TMP_DIR/assets/lexicon.flx" "$TMP_DIR/assets/ngram.fln" "$ASSETS_DIR/"

echo ""
echo "Done! Assets written to: $ASSETS_DIR"
echo ""
echo "Optional: the language model (38 MB) is downloaded in FluxKey under Settings, Language model."
echo "To get the same file by hand and import it there:"
echo "  curl -fL --retry 4 -o \"$DATA_DIR/futo-english-tap-v4b-q8_0.gguf\" \\"
echo "    \"https://huggingface.co/trevon/futo-english-tap/resolve/f1dd2367b16ff07adf185a26ece8ec0e81f21ecc/futo-english-tap-v4b-q8_0.gguf\""
