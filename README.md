# Dastur — دستیار

**Offline Persian speech-to-text for Android.** Dictate in Persian (and English), or transcribe any audio file — entirely on your phone, with no internet connection and no account.

[![Download APK](https://img.shields.io/badge/⬇_Download_APK-v1.0_(126_MB)-0F766E?style=for-the-badge&logo=android&logoColor=white)](https://github.com/Taher31/Dastur/releases/latest/download/Dastur-1.0-arm64.apk)
[![Requires Android](https://img.shields.io/badge/Android-8.0+-3DDC84?style=for-the-badge&logo=android&logoColor=white)](#install)
[![License](https://img.shields.io/badge/License-GPL--3.0-blue?style=for-the-badge)](LICENSE)

## Install

**➡️ [Download the latest APK](https://github.com/Taher31/Dastur/releases/latest/download/Dastur-1.0-arm64.apk)** — or open the [Releases page](https://github.com/Taher31/Dastur/releases/latest).

- Android **8.0+**, **arm64-v8a** phones (all modern devices)
- Size: **126 MB** — models are bundled inside the APK, nothing is downloaded at runtime
- Permissions: **microphone only**. The app has no `INTERNET` permission at all.

Install with adb:

```bash
adb install -r Dastur-1.0-arm64.apk
```

Or copy the APK to your phone and allow "Install unknown apps" for your file manager / browser.

> The APK is signed with a test key. If you plan to publish on Google Play, sign it with your own keystore.

## Features

- **Live Persian dictation (two-pass)** — a cache-aware streaming encoder shows words as you speak (grey), and every finished sentence is re-decoded with the full-context encoder + beam search (black) for the best accuracy.
- **Audio file transcription** — pick m4a, mp3, wav, ogg, flac, opus, 3gp… via the system file picker. Files are decoded with `MediaCodec`, converted to 16 kHz mono with a band-limited resampler, and transcribed with beam search. Long files are split at silent gaps (≤ 25 s per chunk).
- **Copy / Share** the transcript.
- **100% offline, CPU only** — no GPU, no ONNX download, no telemetry.
- Works with mixed **Persian + English** speech (single model, no language switch needed).

## Model & benchmarks

[Dastur](https://github.com/Taher31/Dastur) runs **Shenava Rizeh v1.5** — a 60M-parameter Zipformer2 RNN-T transducer (int4/int8, exported for sherpa-onnx) — on top of the [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) v2.0.4 runtime.

| Item | Value |
|---|---|
| Model | Shenava Rizeh v1.5 (fine-tune of TinyASR `en-fa` on ~149 h of Persian speech) |
| Architecture | Zipformer2 RNN-T, 60M params, int4 encoder / int8 decoder+joiner |
| Languages | Persian (fa) + English (en) |
| Model size in APK | ~86 MB (44.3 MB offline encoder + 39.5 MB streaming encoder + 2.3 MB decoder/joiner) |
| Runtime libraries | ~36 MB (`libonnxruntime.so`, `libsherpa-onnx-*.so`, arm64-v8a) |

Accuracy on the [PersianASR Triple Threat](https://huggingface.co/spaces/Reza2kn/PersianASR-TrippleThreat) benchmark (lower is better, no language model):

| Engine / model | Score (TT) |
|---|---|
| Shenava Rizeh v1.5 + Persian LM (tinyasr engine) | 3.20 |
| Shenava Rizeh v1.5, no LM (tinyasr engine) | 3.69 |
| **Shenava Rizeh v1.5, sherpa-onnx int4 offline (this app)** | **4.24** |
| Shenava Rizeh v1.5, sherpa-onnx streaming int4 (live pass) | 5.22 |
| TinyASR `en-fa` original, no LM | 4.14 |

> The best accuracy (3.20) needs the Persian 4-gram KenLM that ships with the original `tinyasr` engine. With sherpa-onnx, the full-context offline pass is the accuracy ceiling, and the streaming pass is only used while you speak.

## How it works

```
microphone ──► AudioRecord (16 kHz PCM16) ──► 100 ms chunks ─┐
                                                             ├─► OnlineRecognizer (streaming encoder, greedy)
audio file ──► MediaExtractor/MediaCodec ──► mono ──► 16 kHz ┘          │
                                                             sentence endpoint? (1.4 s silence)
                                                                        ▼
                                                             sentence audio ──► OfflineRecognizer
                                                                                (full-context int4 encoder,
                                                                                 modified beam search, beam 4)
                                                                                        │
                                                                                        ▼
                                                                               final transcript

audio file ──► OfflineRecognizer (beam 4), split at quiet 20 ms frames every ≤ 25 s
```

- All recognition work runs on one dedicated `shenava-asr-engine` thread; recognizers are only ever touched from that thread.
- Models are loaded once in `onCreate` (a few seconds) and stay in memory until the app closes.
- Each model uses `clamp(cores / 2, 2, 4)` ONNX Runtime threads.
- The resampler is an exact rational polyphase FIR (windowed sinc, Blackman) so 48 k / 44.1 k / 24 k / 8 k … all land on 16 kHz with flat memory.

## Project structure

```
app/
  libs/sherpa-onnx-2.0.4.aar              sherpa-onnx runtime (Kotlin API + JNI libs)
  src/main/assets/shenava/
    encoder.int4.onnx                     44 MB  full-context encoder (second pass, files)
    streaming/encoder.int4.onnx           40 MB  streaming encoder (live dictation)
    decoder.int8.onnx                    1.3 MB
    joiner.int8.onnx                     1.0 MB
    tokens.txt                           2,080 tokens (Persian + English)
  src/main/java/com/shenava/offlineasr/
    Asr.kt                                recognizer setup, transcribe(), splitAtSilence()
    MainActivity.kt                       single-screen UI, mic loop, two-pass pipeline, file flow
    AudioDecoder.kt                       MediaExtractor/MediaCodec → 16 kHz mono float PCM
    StreamingResampler.kt                 polyphase FIR resampler (pure Kotlin, unit-tested)
  src/test/java/...                       10 unit tests (resampler, audio splitting)
```

## Build from source

Requirements: JDK 17, Android SDK with `platforms;android-35` and `build-tools;35.0.0` (Android Studio includes them), Android 8.0+ device.

```bash
./gradlew :app:assembleRelease        # release APK (signed with local debug key)
./gradlew :app:assembleDebug          # debug APK
./gradlew :app:testDebugUnitTest      # unit tests
adb install -r app/build/outputs/apk/release/app-release.apk
```

Notes:

- The APK contains only `arm64-v8a` by default. To add other ABIs:
  `./gradlew assembleDebug -Pshenava.abis=arm64-v8a,armeabi-v7a`
- `settings.gradle.kts` lists Aliyun mirrors first (Google Maven / Maven Central / Gradle Plugin Portal) and falls back to the official repositories, and `gradle.properties` raises HTTP timeouts, so the build survives slow connections.
- If Gradle prints `Failed connecting to Kotlin compile daemon`, it automatically continues with in-process compilation and the build still succeeds.
- The 86 MB of model weights and the 55 MB runtime AAR are committed in this repository, so a fresh clone builds without downloading anything else.

## Limitations & roadmap

- **No Persian LM yet** — adding the 4-gram KenLM via the original `tinyasr` engine would improve accuracy to ~3.2 TT (needs KenLM cross-compiled for Android).
- **No Silero VAD** — endpointing is done by sherpa-onnx's own silence rules; a VAD could cut battery use.
- **File limit: 20 minutes** — longer files can be streamed into `OfflineRecognizer` with incremental chunking.
- **System-wide voice keyboard** — wrap the same `Asr` helpers in an `InputMethodService` or `RecognitionService` to get dictation in every app.
- **Other models** — swap the asset paths in `Asr.kt` for any sherpa-onnx transducer export.

## Credits & license

- Model: [Reza2kn/Shenava-Rizeh-v1.5-sherpa-onnx](https://huggingface.co/Reza2kn/Shenava-Rizeh-v1.5-sherpa-onnx) → [Shenava Rizeh v1.5](https://huggingface.co/Reza2kn/Shenava-Rizeh-v1.5) — base model and engine [dkaraush/tinyasr](https://github.com/dkaraush/tinyasr)
- Runtime: [k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) v2.0.4 (Apache-2.0)
- Architecture: Zipformer2 from [k2-fsa/icefall](https://github.com/k2-fsa/icefall)
- Voice activity detection: [Silero VAD](https://github.com/snakers4/silero-vad) (MIT)

Licensed under **GPL-3.0** (see [LICENSE](LICENSE)), because the bundled model weights are GPL-3.0.
