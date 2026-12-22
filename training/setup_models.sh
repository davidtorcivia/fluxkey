#!/usr/bin/env bash
set -euo pipefail

# One-command asset & optional neural GGUF semantic model fetcher for FluxKey.
ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
DATA_DIR="$ROOT_DIR/training/data"
ASSETS_DIR="$ROOT_DIR/android/app/src/main/assets"
mkdir -p "$DATA_DIR" "$ASSETS_DIR"

echo "[1/3] Downloading OpenSubtitles English 50k conversational frequency list..."
curl -fsSL -o "$DATA_DIR/en_50k.txt" \
  "https://raw.githubusercontent.com/hermitdave/FrequencyWords/master/content/2018/en/en_50k.txt"

echo "[2/3] Downloading Peter Norvig English 2-word bigram counts..."
curl -fsSL -o "$DATA_DIR/count_2w.txt" \
  "https://norvig.com/ngrams/count_2w.txt"

echo "[3/3] Compiling binary FLX1 lexicon + FLN1 n-gram assets..."
(cd "$ROOT_DIR/core" && cargo run --release -p fluxkey-bench -- compile-assets \
  "$DATA_DIR/en_50k.txt" "$DATA_DIR/count_2w.txt" "$ASSETS_DIR")

echo ""
echo "Done! Assets written to: $ASSETS_DIR"
echo ""
echo "Optional: To enable Tier-2 Neural Transformer semantic reranking (~36M Q8_0 GGUF),"
echo "download an English keyboard GGUF model and import it in FluxKey Settings -> Import Semantic LM:"
echo "  curl -fsSL -o \"$DATA_DIR/futo-english-tap-v4b-q8_0.gguf\" \\"
echo "    \"https://huggingface.co/trevon/futo-english-tap/resolve/main/futo-english-tap-v4b-q8_0.gguf\""
