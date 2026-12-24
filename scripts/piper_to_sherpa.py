#!/usr/bin/env python3
"""Convert a Piper VITS voice to Sherpa-ONNX format.

This mirrors k2-fsa/sherpa-onnx/scripts/piper/add_meta_data.py:

  1. Generate tokens.txt from the Piper config's phoneme_id_map.
  2. Inject the metadata Sherpa-ONNX needs into the .onnx file:
       model_type=vits, comment=piper, language, voice, version=1,
       has_espeak=1, has_g2pw=0, n_speakers, sample_rate
     Extra aliases (espeak_ng=1, num_speakers) are added too.
  3. Write <onnx>, tokens.txt and the Piper .onnx.json to --out-dir.

Usage:
  python3 scripts/piper_to_sherpa.py \
      --onnx bn_BD-google-medium.onnx \
      --config bn_BD-google-medium.onnx.json \
      --out-dir staging/bn
"""

import argparse
import json
import os
import shutil
import sys

import onnx

# Sherpa-ONNX reads `language` as a human readable name, like the official
# add_meta_data.py (iso639: Lang("bn").name == "Bengali").
LANGUAGE_NAMES = {
    "en": "English",
    "bn": "Bengali",
    "ar": "Arabic",
    "hi": "Hindi",
    "ur": "Urdu",
    "fa": "Persian",
    "zh": "Chinese",
    "fr": "French",
    "de": "German",
    "es": "Spanish",
}


def parse_args():
    parser = argparse.ArgumentParser(description="Piper .onnx -> Sherpa-ONNX model")
    parser.add_argument("--onnx", required=True, help="Path to the Piper .onnx file")
    parser.add_argument("--config", required=True, help="Path to the Piper .onnx.json file")
    parser.add_argument("--out-dir", required=True, help="Output directory")
    parser.add_argument("--lang", default="", help="ISO 639-1 language code (auto-detected if empty)")
    return parser.parse_args()


def generate_tokens(config, out_path):
    """Write tokens.txt in the "symbol id" format used by Sherpa-ONNX.

    Sherpa-ONNX's PiperPhonemizeLexicon reads one Unicode code point per
    token. Piper configs can contain multi-character symbols (for example
    the Bengali diphthongs "aɪ", "aʊ", "ɔɪ", "eɪ", "oʊ"). Sherpa-ONNX would
    abort on those lines, so they are skipped. Their single-character parts
    are already in the map and espeak-ng emits them one by one.
    """
    id_map = config["phoneme_id_map"]
    skipped = []
    written = 0
    with open(out_path, "w", encoding="utf-8") as f:
        for symbol, ids in id_map.items():
            if symbol == "\n":
                continue
            if len(symbol) != 1:
                skipped.append(symbol)
                continue
            if isinstance(ids, list):
                ids = ids[0]
            f.write(f"{symbol} {ids}\n")
            written += 1
    print(f"Generated {out_path} with {written} entries")
    if skipped:
        print(f"Skipped multi-codepoint symbols (not supported by Sherpa-ONNX): {skipped}")


def add_meta_data(filename, meta_data):
    model = onnx.load(filename)
    while len(model.metadata_props):
        model.metadata_props.pop()
    for key, value in meta_data.items():
        meta = model.metadata_props.add()
        meta.key = key
        meta.value = str(value)
    onnx.save(model, filename)


def detect_lang(config, onnx_name):
    if "lang_code" in config:
        return config["lang_code"].lower().split("_")[0]
    family = config.get("language", {}).get("family")
    if family:
        return family.lower().split("_")[0]
    voice = config.get("espeak", {}).get("voice", "")
    if voice:
        return voice.lower().split("-")[0].split("_")[0]
    return os.path.basename(onnx_name).split("_")[0].lower()


def main():
    args = parse_args()
    if not os.path.isfile(args.onnx):
        sys.exit(f"ONNX file not found: {args.onnx}")
    if not os.path.isfile(args.config):
        sys.exit(f"Config file not found: {args.config}")

    with open(args.config, "r", encoding="utf-8") as f:
        config = json.load(f)

    os.makedirs(args.out_dir, exist_ok=True)
    onnx_name = os.path.basename(args.onnx)
    out_onnx = os.path.join(args.out_dir, onnx_name)
    if os.path.abspath(out_onnx) != os.path.abspath(args.onnx):
        shutil.copyfile(args.onnx, out_onnx)

    generate_tokens(config, os.path.join(args.out_dir, "tokens.txt"))

    shutil.copyfile(args.config, os.path.join(args.out_dir, os.path.basename(args.config)))

    sample_rate = int(config["audio"]["sample_rate"])
    if sample_rate == 22500:
        print("Change sample rate from 22500 to 22050")
        sample_rate = 22050

    lang = (args.lang or detect_lang(config, onnx_name)).lower()
    voice = config.get("espeak", {}).get("voice") or lang
    if "lang_code" in config and not config.get("espeak"):
        voice = config["lang_code"]
    num_speakers = int(config.get("num_speakers", 1))

    meta_data = {
        "model_type": "vits",
        "comment": "piper",  # must contain "piper" for Piper models
        "language": LANGUAGE_NAMES.get(lang, lang),
        "voice": voice,  # e.g. "bn", "en-us"
        "version": 1,
        "has_espeak": 1,
        "has_g2pw": 0,
        "n_speakers": num_speakers,
        "sample_rate": sample_rate,
        # Extra aliases, harmless for Sherpa-ONNX.
        "espeak_ng": 1,
        "num_speakers": num_speakers,
    }
    print(f"Metadata for {out_onnx}: {meta_data}")
    add_meta_data(out_onnx, meta_data)
    print(f"Wrote Sherpa-ONNX model to {args.out_dir}")


if __name__ == "__main__":
    main()
