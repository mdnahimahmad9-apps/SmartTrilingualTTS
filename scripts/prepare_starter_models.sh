#!/usr/bin/env bash
# Builds starter-models.zip with this layout:
#
#   espeak-ng-data/
#   en/   (vits-piper-en_US-lessac-medium.onnx, tokens.txt, ...)
#   bn/   (bn_BD-google-medium.onnx converted to Sherpa-ONNX, tokens.txt, ...)
#   ar/   (vits-piper-ar_JO-kareem-medium.onnx, tokens.txt, ...)
#   catt/ (encoder.onnx + decoder.onnx, CATT Arabic diacritization model)
#
# Requirements: bash, curl, tar (bzip2), zip, python3 with `onnx` installed.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK="${WORK_DIR:-$ROOT/build/starter-models}"
OUT_ZIP="${OUT_ZIP:-$ROOT/starter-models.zip}"
RELEASE_BASE="https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models"
HF_BASE="https://huggingface.co/rhasspy/piper-voices/resolve/main/bn/bn_BD/google/medium"
CATT_URL="${CATT_MODEL_URL:-https://github.com/abjadai/catt/releases/download/v2/eo_model_onnx.zip}"

EN_ASSET="vits-piper-en_US-lessac-medium.tar.bz2"
AR_ASSET="vits-piper-ar_JO-kareem-medium.tar.bz2"
BN_ONNX="bn_BD-google-medium.onnx"
BN_JSON="bn_BD-google-medium.onnx.json"

mkdir -p "$WORK/downloads" "$WORK/staging"
cd "$WORK"

fetch() {
  local url="$1" dest="$2"
  if [[ -s "$dest" ]]; then
    echo "Already downloaded: $dest"
    return
  fi
  echo "Downloading $url"
  curl -fL --retry 3 --retry-delay 2 -o "$dest.part" "$url"
  mv "$dest.part" "$dest"
}

fetch "$RELEASE_BASE/espeak-ng-data.tar.bz2" "downloads/espeak-ng-data.tar.bz2"
fetch "$RELEASE_BASE/$EN_ASSET" "downloads/$EN_ASSET"
fetch "$RELEASE_BASE/$AR_ASSET" "downloads/$AR_ASSET"
fetch "$HF_BASE/$BN_ONNX" "downloads/$BN_ONNX"
fetch "$HF_BASE/$BN_JSON" "downloads/$BN_JSON"
fetch "$CATT_URL" "downloads/eo_model_onnx_zip.zip"

rm -rf staging
mkdir -p staging

# 1. espeak-ng-data (shared by all Piper models)
tar xjf downloads/espeak-ng-data.tar.bz2 -C staging
test -d staging/espeak-ng-data

# 2. English and Arabic Piper models (already in Sherpa-ONNX format)
for pair in "en:$EN_ASSET" "ar:$AR_ASSET"; do
  lang="${pair%%:*}"
  asset="${pair#*:}"
  unpack="$WORK/unpack-$lang"
  rm -rf "$unpack"
  mkdir -p "$unpack" "staging/$lang"
  tar xjf "downloads/$asset" -C "$unpack"
  src="$(find "$unpack" -mindepth 1 -maxdepth 1 -type d | head -n 1)"
  # Copy only the model files. The shared espeak-ng-data copy inside each
  # archive is skipped so the zip stays small.
  for f in "$src"/*.onnx "$src"/tokens.txt "$src"/*.json; do
    [[ -f "$f" ]] && cp -f "$f" "staging/$lang/"
  done
  rm -rf "$unpack"
  test -f "staging/$lang/tokens.txt"
  ls -lh "staging/$lang"
done

# 3. Bengali Piper voice -> Sherpa-ONNX (tokens.txt + ONNX metadata)
mkdir -p "staging/bn"
python3 "$ROOT/scripts/piper_to_sherpa.py" \
  --onnx "downloads/$BN_ONNX" \
  --config "downloads/$BN_JSON" \
  --out-dir "staging/bn" \
  --lang bn
test -f "staging/bn/tokens.txt"
ls -lh "staging/bn"

# 4. CATT Arabic diacritization model (encoder-only, from abjadai/catt v2)
#    eo_model_onnx.zip contains encoder.onnx and decoder.onnx at the top level.
mkdir -p staging/catt
rm -rf "$WORK/unpack-catt"
mkdir -p "$WORK/unpack-catt"
unzip -q -o downloads/eo_model_onnx_zip.zip -d "$WORK/unpack-catt"
find "$WORK/unpack-catt" -name "encoder.onnx" -exec cp -f {} staging/catt/encoder.onnx \;
find "$WORK/unpack-catt" -name "decoder.onnx" -exec cp -f {} staging/catt/decoder.onnx \;
rm -rf "$WORK/unpack-catt"
test -f staging/catt/encoder.onnx
[ -f staging/catt/decoder.onnx ] || { echo "decoder.onnx missing from CATT zip" >&2; exit 1; }
ls -lh staging/catt

# 5. Package
rm -f "$OUT_ZIP"
(cd staging && zip -r -q "$OUT_ZIP" espeak-ng-data en bn ar catt)
echo "Created $OUT_ZIP"
unzip -l "$OUT_ZIP" | tail -n 20
