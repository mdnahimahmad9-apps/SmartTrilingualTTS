# SmartTrilingualTTS

An offline Android **System TTS engine** (`android.speech.tts.TextToSpeechService`) that
presents itself as **one unified voice** for **Bengali (`bn`), English (`en`) and Arabic (`ar`)**.
It reads mixed-script sentences (for example `আপনার OTP হলো 4590 এবং جزاك الله خيرا`) in one
request, with the models kept in memory for fast, low-latency synthesis.

Built with Kotlin, Gradle (Kotlin DSL) and
[sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) **v1.13.8** (Piper VITS models + espeak-ng).

## How it works

1. `SmartTtsService` is registered with `android.intent.action.TTS_SERVICE` and
   `res/xml/tts_engine.xml`, so it appears in **Settings → Text-to-speech output → Preferred engine**.
2. `TtsEngineManager` is a thread-safe singleton. It loads one `OfflineTts` instance per language
   (`OfflineTtsVitsModelConfig` with `model`, `tokens.txt` and `dataDir = espeak-ng-data`) and keeps
   all of them in memory. `SmartTtsService.onCreate()` warms them up in the background.
3. **Arabic 2-mode Tashkeel (optional, offline):** before Arabic text goes to the Arabic TTS model,
   `TtsEngineManager.diacritizeArabic()` checks it for harakat (`U+064B–U+0652`, `U+0670`).
   Text that already has harakat is left untouched. Plain Arabic text gets accurate harakat from
   the CATT encoder-only model (`catt/encoder.onnx` + `catt/decoder.onnx`, from
   `abjadai/catt` v2) through `sherpa-onnx` `OfflineDiacritization`. The diacritizer is loaded
   once with the TTS models; when `catt/` is missing, plain Arabic is sent directly to TTS.
   (sherpa-onnx v1.13.8 ships the JNI methods for `OfflineDiacritization` but its JitPack AAR
   omits the Java classes, so `app/src/main/java/com/k2fsa/sherpa/onnx/OfflineDiacritization.kt`
   provides the matching Kotlin bridge.)
4. `TextRouter` splits text into contiguous script runs in one pass (microseconds):
   - Bengali `U+0980–U+09FF` → `bn`
   - Arabic `U+0600–U+06FF`, `U+0750–U+077F`, `U+08A0–U+08FF` (plus presentation forms) → `ar`
   - Latin letters and digits `A–Z a–z 0–9` → `en`
   - Spaces and neutral punctuation stay with the preceding run. Emojis and unsupported symbols are removed.
5. `AudioStitcher` resamples each run to 22050 Hz, trims leading/trailing near-silence
   (`abs(x) < 0.004`), applies a 5 ms fade-in/fade-out, adds a 24 ms pause between runs and converts
   to 16-bit little-endian PCM.
6. Samples are streamed with `callback.start(22050, ENCODING_PCM_16BIT, 1)`,
   `callback.audioAvailable(...)` and `callback.done()`. `onStop()` cancels through an `AtomicBoolean`.

## Project layout

```
app/src/main/java/com/smarttrilingual/tts/
  SmartTtsService.kt     TextToSpeechService (one unified voice, streaming, cancellation)
  TtsEngineManager.kt    thread-safe cache of OfflineTts engines (en, bn, ar), CATT diacritizer + status
  ArabicDiacritizer.kt   tashkeel detection + chunking for the 2-mode Arabic flow
  TextRouter.kt          normalization + Unicode script router
  AudioStitcher.kt       resample, trim, fade, gap, float -> 16-bit PCM
  ModelRepository.kt     SAF import + starter-models.zip download/unpack
  MainActivity.kt        status, import picker, download, test speech, TTS settings shortcut
app/src/main/java/com/k2fsa/sherpa/onnx/
  OfflineDiacritization.kt  Kotlin bridge for the v1.13.8 CATT JNI methods
app/src/main/res/xml/tts_engine.xml
scripts/piper_to_sherpa.py         Piper .onnx -> Sherpa-ONNX (tokens.txt + ONNX metadata)
scripts/prepare_starter_models.sh  builds starter-models.zip
.github/workflows/build.yml        bundles espeak-ng-data in the APK, builds artifacts, publishes the "latest" release
```

## Build

Requirements: JDK 17 and the Android SDK (`platforms;android-35`, `build-tools;35.0.0`).

```bash
chmod +x ./gradlew
./gradlew assembleDebug
# app/build/outputs/apk/debug/app-debug.apk  (arm64-v8a only)
```

`sherpa-onnx` is pinned to `com.github.k2-fsa:sherpa-onnx:v1.13.8`. Do **not** upgrade to v2.0.0+:
v2.0.0 removed the built-in espeak-ng phonemizer (`dataDir`), which Piper VITS models need.

## Models

Everything lives under the app's `filesDir`:

```
filesDir/
  espeak-ng-data/        shared espeak-ng phonemizer data (dataDir)
  catt/                  encoder.onnx + decoder.onnx (CATT Arabic diacritization)
  models/
    espeak-ng-data/      optional alternate location
    catt/                optional alternate location
    en/  *.onnx + tokens.txt
    bn/  *.onnx + tokens.txt
    ar/  *.onnx + tokens.txt
```

`espeak-ng-data` is bundled inside the APK at `app/src/main/assets/espeak-ng-data/`. On first
start (and on service start) the app copies it to `filesDir/espeak-ng-data` automatically, so it is
never MISSING. The GitHub Actions workflow downloads `espeak-ng-data.tar.bz2` into that assets
folder before `./gradlew assembleDebug`; the folder is git-ignored and not committed.

### Starter models

`scripts/prepare_starter_models.sh` builds `starter-models.zip` with `espeak-ng-data/`, `en/`,
`bn/`, `ar/` and `catt/`:

- `espeak-ng-data.tar.bz2`, `vits-piper-en_US-lessac-medium.tar.bz2` and
  `vits-piper-ar_JO-kareem-medium.tar.bz2` from `k2-fsa/sherpa-onnx` release `tts-models`.
- `eo_model_onnx.zip` from `abjadai/catt` release `v2`; `encoder.onnx` and `decoder.onnx`
  are extracted into `catt/`.
- `bn_BD-google-medium.onnx` + `.onnx.json` from `rhasspy/piper-voices`, converted by
  `scripts/piper_to_sherpa.py`. It writes `tokens.txt`, injects the Sherpa-ONNX metadata
  (`model_type=vits`, `comment=piper`, `language`, `voice`, `version=1`, `has_espeak=1`,
  `has_g2pw=0`, `n_speakers`, `sample_rate`, plus `espeak_ng=1` and `num_speakers` aliases).
  Note: Sherpa-ONNX reads one Unicode code point per token, so multi-codepoint Piper symbols
  (`aɪ`, `aʊ`, `ɔɪ`, `eɪ`, `oʊ` in the Bengali voice) are left out of `tokens.txt`.

The GitHub Actions workflow uploads `starter-models.zip` as an artifact **and** publishes
`app-debug.apk` and `starter-models.zip` to a GitHub Release tagged `latest`
(`softprops/action-gh-release@v2`, `permissions: contents: write`). The in-app
**Download Starter Models** button downloads
`https://github.com/mdnahimahmad9-apps/SmartTrilingualTTS/releases/latest/download/starter-models.zip`.
You can also pick `starter-models.zip` in the app with **Import Custom Models → Import
starter-models.zip (All-in-One)**, which unpacks `espeak-ng-data/`, `en/`, `bn/`, `ar/` and `catt/`
in one step. For a custom URL:

```bash
./gradlew assembleDebug -PstarterModelsUrl="https://example.com/starter-models.zip"
```

### Custom models

**Import Custom Models (EN / BN / AR)** chooses a language, opens the Storage Access Framework
picker, and copies the selected `.onnx`, `tokens.txt` (and optional `.json` / `lexicon.txt`) into
`filesDir/models/<lang>/`. The old model for that language is replaced and all engines reload.
The same dialog has an **Arabic Tashkeel (CATT)** entry that imports `encoder.onnx` and
`decoder.onnx` into `filesDir/catt/`, and a **starter-models.zip (All-in-One)** entry that unpacks
all starter folders (`espeak-ng-data/`, `en/`, `bn/`, `ar/`, `catt/`) in one step.

## Using the engine

1. Install the debug APK.
2. Open **SmartTrilingualTTS** → **Open Android TTS Settings** → choose **SmartTrilingualTTS** as
   the preferred engine.
3. Use **Test speech** in the app, or any app that uses Android's `TextToSpeech` API.
   The second button plays the mixed 3-language sample
   (`আপনার মেসেজ এসেছে السلام عليكم ورحمة الله status confirmed`) with unvocalized Arabic.

The engine reports `LANG_AVAILABLE` for `eng`/`en`, `ben`/`bn` and `ara`/`ar`, and exposes a single
voice (`smart-trilingual-unified`).

## Notes

- `minSdk 26`, `targetSdk 35`, `compileSdk 35`, `abiFilters = ["arm64-v8a"]`.
- The APK is large (about 41 MB in debug) only because of the bundled ONNX Runtime, sherpa-onnx
  native libraries for arm64 and the bundled espeak-ng-data.
- Model weights keep their own licenses (Piper voices: MIT / CC-BY as stated on
  `rhasspy/piper-voices`; espeak-ng data: GPLv3).
