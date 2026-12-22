#!/usr/bin/env bash
set -euo pipefail

# Downloads the public word-frequency corpora and rebuilds lexicon.flx + ngram.fln from them.
# Existing downloads and assets are only replaced once their new version is complete.
ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
DATA_DIR="$ROOT_DIR/training/data"
ASSETS_DIR="$ROOT_DIR/android/app/src/main/assets"

die() {
  echo "error: $*" >&2
  exit 1
}

for tool in curl cargo; do
  command -v "$tool" >/dev/null 2>&1 || die "$tool not found."
done

mkdir -p "$DATA_DIR" "$ASSETS_DIR"
# Inside DATA_DIR so the final mv is a rename on the same filesystem.
TMP_DIR="$(mktemp -d "$DATA_DIR/.tmp.XXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

# fetch URL FILE FIELDS MIN_ROWS: rejects anything that is not mostly "word... count" rows, so a
# captive portal or error page served with status 200 cannot end up compiled into the assets.
fetch() {
  local url="$1" name="$2" fields="$3" min_rows="$4" rows
  curl -fL --silent --show-error --retry 4 --connect-timeout 20 --speed-limit 1000 --speed-time 30 \
    -o "$TMP_DIR/$name" "$url" || die "could not download $url"
  rows="$(awk -v n="$fields" 'NF == n && $n ~ /^[0-9]+$/ { c++ } END { print c + 0 }' "$TMP_DIR/$name")"
  [[ "$rows" -ge "$min_rows" ]] \
    || die "$url returned only $rows usable rows (expected at least $min_rows)."
  mv -f "$TMP_DIR/$name" "$DATA_DIR/$name"
}

echo "[1/3] Downloading OpenSubtitles English 50k conversational frequency list..."
fetch "https://raw.githubusercontent.com/hermitdave/FrequencyWords/master/content/2018/en/en_50k.txt" \
  en_50k.txt 2 45000

echo "[2/3] Downloading Peter Norvig English 2-word bigram counts..."
fetch "https://norvig.com/ngrams/count_2w.txt" count_2w.txt 3 200000

echo "[3/3] Compiling binary FLX2 lexicon + FLN3 n-gram assets..."
(cd "$ROOT_DIR/core" && cargo run --release -p fluxkey-bench -- compile-assets \
  "$DATA_DIR/en_50k.txt" "$DATA_DIR/count_2w.txt" "$TMP_DIR/assets")
for asset in lexicon.flx ngram.fln; do
  [[ -s "$TMP_DIR/assets/$asset" ]] || die "compile-assets did not produce $asset."
done
mv -f "$TMP_DIR/assets/lexicon.flx" "$TMP_DIR/assets/ngram.fln" "$ASSETS_DIR/"

echo ""
echo "Done! Assets written to: $ASSETS_DIR"
echo ""
echo "Optional: To enable Tier-2 Neural Transformer semantic reranking (~36M Q8_0 GGUF),"
echo "download an English keyboard GGUF model and import it in FluxKey Settings -> Import Local .gguf:"
echo "  curl -fL --retry 4 -o \"$DATA_DIR/futo-english-tap-v4b-q8_0.gguf\" \\"
echo "    \"https://huggingface.co/trevon/futo-english-tap/resolve/main/futo-english-tap-v4b-q8_0.gguf\""
