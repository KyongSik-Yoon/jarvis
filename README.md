<div align="center">

<img src="docs/assets/icon.svg" width="68" height="68" alt="Jarvis icon" />

# Jarvis

**Hands-free Android voice client for your PC coding agents — on-device wake word, real-time streaming Gemini TTS with HUD DSP, car A2DP routing, and live background briefings.**

**English** · [한국어](README.ko.md) · [Homepage](https://jarvis.ksyoon.com/)

[![Latest APK](https://img.shields.io/github/v/release/KyongSik-Yoon/jarvis?label=Download%20APK&color=1B8CA8&style=flat-square)](https://github.com/KyongSik-Yoon/jarvis/releases/latest)
[![Android](https://img.shields.io/badge/Android-12%2B%20(arm64)-0C2C3A?style=flat-square)](https://github.com/KyongSik-Yoon/jarvis/releases/latest)
[![Wake Word](https://img.shields.io/badge/Wake%20Word-microWakeWord%20v2-0E5E75?style=flat-square)](#features)
[![TTS](https://img.shields.io/badge/TTS-Gemini%20Streaming-25A894?style=flat-square)](#real-time-streaming-tts--dsp)
[![Homepage](https://img.shields.io/badge/Homepage-jarvis.ksyoon.com-0A495C?style=flat-square)](https://jarvis.ksyoon.com/)
[![License: MIT](https://img.shields.io/github/license/KyongSik-Yoon/jarvis?color=25A894&style=flat-square)](LICENSE)

<br />

<a href="https://jarvis.ksyoon.com/">
  <img src="docs/assets/demo.gif" alt="Jarvis interactive HUD showcase: Hey Jarvis wake word, Soksak dictation, Agent World dispatch, real-time streaming Gemini TTS, context-aware closing, and SSE watch alerts" width="880" />
</a>

<sub>Interactive HUD showcase at <a href="https://jarvis.ksyoon.com/">jarvis.ksyoon.com</a> · Pairs with <a href="https://soksak.ksyoon.com/">Soksak</a> (on-device STT) and <a href="https://agent-world.ksyoon.com/">Agent World</a> (PC agent hub) over Tailscale.</sub>

</div>

---

Say **"Hey Jarvis"** while driving, walking, or away from your desk — without looking at a screen. **Jarvis** listens on-device, transcribes privately via [Soksak](https://soksak.ksyoon.com/), dispatches to your resident PC agent in [Agent World](https://agent-world.ksyoon.com/), and speaks back in ~1 second through a real-time streaming Gemini TTS pipeline with a custom HUD voice core.

```text
You    : "Hey Jarvis."
Jarvis : "Yes, Boss."
You    : "Check whether the Clara build passed and tell me what's left."
Jarvis : "Sent."  ···  (streams in ~1s)  "The build finished, Boss. All 212 tests passed."
You    : "Got it, thanks."
Jarvis : "Yes, Boss."  ← context-aware closing ends follow-up cleanly (no awkward mic loop)
         (later, via SSE) "Session api-server has finished its task."
```

> **Disclaimer:** This is an unofficial open-source project built for personal developer workflows and is not affiliated with any film, media franchise, or trademark holder.

## Features

### Hands-Free Invocation & HUD Core
- **On-device wake word (`microWakeWord v2`)** — Listens locally for *"Hey Jarvis"* using ultra-light INT8 LiteRT models (`hey_jarvis` + `vad`) and native C++ `micro_frontend`, with a choice of English- or Korean-pronunciation models (the latter also wakes on just *"자비스"*), optional on-demand noise removal (GTCRN, runs only while someone is speaking) for noisy cars, configurable power modes (screen-on, charging, always-on), Bluetooth earbud mic support, and a per-device **Bluetooth exclusion list** so car head units don't get forced into call mode.
- **Multiple entry points** — Android Digital Assistant (`VoiceInteractionService`), Bluetooth earbud voice button (`ACTION_VOICE_COMMAND` / `ACTION_VOICE_SEARCH_HANDS_FREE`), and launcher **App Shortcuts** (long-press the app icon to toggle **Watch** and **Wake** on/off with live state in the label).
- **Safe cancel & delivery confirmation** — Speaks *"Yes, Boss."* on wake, gives a 2-second grace window before sending (tap the HUD core again or say *"cancel"* / *"stop"* to abort), confirms when Agent World receives your prompt, and announces delays or network failures verbally.

### Real-Time Streaming TTS & DSP
- **~1 s Time-to-First-Audio** — Streams `gemini-3.8-flash-tts` and `gemini-3.8-flash-lite-tts` over SSE directly through a thread-safe `PcmStreamBuffer` into `AudioTrack`, cutting first-sound latency on long briefings from ~10–13 s down to ~1 s, plus instant local PCM caching for short recurring phrases.
- **Stateful 16-bit PCM DSP** — Switch between **Raw**, **HUD Light**, and **HUD Full** (bandpass, dynamic compressor, subtle flanger, micro-echo) with bit-exact continuity across streaming chunks.
- **Vertex AI + AI Studio multi-key pool** — Mix Vertex AI and AI Studio keys in one pool encrypted with Android Keystore (AES-GCM), pin your primary key, automatically fail over on `429`/quota errors, pick from 10 presets or register your own **Voice Design custom voice IDs (`voice_...`)**, and fall back gracefully to Android on-device TTS if all keys are exhausted or offline.

### Field-Tested Car & Daily Audio
- **Car A2DP / HFP protection** — Unifies all playback and `AudioFocus` (`AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`) on `USAGE_MEDIA + CONTENT_TYPE_SPEECH` so car head units stay in clean media audio instead of dropping into HFP phone-call mode.
- **Real A2DP route settle & pre-warm** — After SCO/mic release, polls actual A2DP route recovery (`getAudioDevicesForAttributes`) with separate **Car** and **Headset** settle profiles plus pre-warming during HTTP wait so the first syllable is never clipped.
- **Context-aware closing (`<!-- end -->`)** — Instead of a brittle keyword list, your resident PC session judges conversational context: *"okay"* after a question confirms, while *"got it"* after a briefing appends a silent closing marker (`<!-- end -->`) that Jarvis strips from speech/UI and uses to skip follow-up listening.
- **Non-interrupting Watch Mode (SSE)** — Subscribes to `/api/events` and announces when other PC coding sessions finish or need input. If you are mid-turn or in follow-up listening, notices queue safely in `NoticeQueue` (coalescing repeated updates per session) and drain right after your turn ends.

## How It Fits Together

Jarvis is the voice front-end of a three-part local agent stack:

| Component | Role | Link |
| --- | --- | --- |
| **Jarvis** (this repo) | Hands-free Android HUD client, wake word, streaming TTS & SSE watcher | [jarvis.ksyoon.com](https://jarvis.ksyoon.com/) |
| **Soksak (속삭)** | 100% on-device Whisper & Cohere 2 `RecognitionService` (CPU & Qualcomm NPU) | [soksak.ksyoon.com](https://soksak.ksyoon.com/) |
| **Agent World** | Local PC server & 3D village hub for Claude Code, Codex & Antigravity sessions | [agent-world.ksyoon.com](https://agent-world.ksyoon.com/) |

<details>
<summary><strong>Compatible Server API &amp; STT Binding Details</strong></summary>

- **STT (`RecognitionService`)**: [`Soksak.kt`](android/app/src/main/java/com/ksyoon/jarvis/Soksak.kt) binds to `com.voicerewriter.SoksakRecognitionService`. To use another Android `RecognitionService`, swap the binding in `Soksak.kt` and `Listener.kt`.
- **PC Agent Server (HTTPS over Tailscale + `x-agent-world-key`)**: [`AgentWorld.kt`](android/app/src/main/java/com/ksyoon/jarvis/AgentWorld.kt) communicates with:
  - `GET /api/snapshot` — Active sessions and statuses
  - `POST /api/prompt` — Sends voice prompt to the resident `jarvis` session ([`Turn.kt`](android/app/src/main/java/com/ksyoon/jarvis/Turn.kt))
  - `POST /api/stop` — Stops the active turn
  - `GET /api/events` — Real-time SSE stream for Watch Mode
- **Resident control-tower persona**: [`resident/CLAUDE.md`](resident/CLAUDE.md) instructs the resident PC session to never edit code directly (delegating to worker sessions instead), respond in 2–3 markdown-free spoken sentences, and emit `<!-- end -->` on natural conversation closings.

</details>

## Download & Quick Start

Every push to `main` builds a signed `arm64-v8a` Release APK via GitHub Actions (keeping the latest 5 builds).

1. **Install Jarvis** — Download the latest APK from [**GitHub Releases**](https://github.com/KyongSik-Yoon/jarvis/releases/latest) (Android 12 / API 31+), or add `https://github.com/KyongSik-Yoon/jarvis` to [**Obtainium**](https://github.com/ImranR98/Obtainium) for automatic updates.
2. **Install Soksak & grant permissions** — Install [Soksak](https://github.com/KyongSik-Yoon/soksak/releases/latest) and download an on-device speech model, then follow the readiness cards in Jarvis **Setup** to grant Microphone and Digital Assistant permissions.
3. **Pair your PC (Agent World)** — Expose [Agent World](https://github.com/KyongSik-Yoon/agent-world) on your private Tailscale network (`tailscale serve`), run `./scripts/pair-qr.sh` to scan the keyed URL, and place [`resident/CLAUDE.md`](resident/CLAUDE.md) in your resident `jarvis` session directory.
4. **Add Gemini TTS keys (optional)** — In **Settings → Voice & Earcons**, add one or more Vertex AI or AI Studio keys (and optional custom voice IDs). Without a key, Jarvis speaks using Android's built-in Korean TTS.

## Build & Test

### Requirements
- JDK 25 (or JDK 17+ compatible with Gradle 9.9.0 / AGP 9.5.1)
- Android SDK Platform 36, NDK `25.1.8937393`, CMake `3.22.1` (`sdk.dir=...` in `android/local.properties`)

### 1. Download microWakeWord v2 TFLite Models (one-time)

Pretrained `microWakeWord v2` INT8 binaries (`hey_jarvis.tflite`, `vad.tflite`, Apache 2.0) are excluded from Git. The Korean model trained in this repo (`wakeword_ko/jarvis_ko.tflite`) is checked in. Fetch and SHA-256 verify the pretrained ones before building:

```bash
./scripts/download-wakeword-models.sh
```

### 2. Build Release APK (`arm64-v8a`) & Run Unit Tests

```bash
env -C android ./gradlew :app:assembleRelease :app:testReleaseUnitTest -Pabi=arm64 --no-daemon
```

> If the 2 TFLite models are not downloaded locally, `WakeWordTest` automatically skips only the model file spec check while running the rest of the unit test suite.

## Project Structure

```text
.
├── android/                           # Android app source (Kotlin, minSdk 31 / targetSdk 36)
│   └── app/src/main/java/com/ksyoon/jarvis/
├── docs/                              # GitHub Pages interactive HUD showcase (jarvis.ksyoon.com)
├── resident/CLAUDE.md                 # System prompt template for the PC resident jarvis session
├── scripts/
│   ├── download-wakeword-models.sh    # Downloads & SHA-256 verifies microWakeWord v2 TFLite models
│   ├── pair-qr.sh                     # Prints Tailscale pairing QR code for quick phone setup
│   └── wakeword-train/                # Trains and benchmarks the Korean wake word model
├── LICENSE                            # MIT License (source code)
└── THIRD_PARTY_NOTICES.md             # Third-party libraries & microWakeWord v2 licenses
```

## License

- Source code in this repository is licensed under the [MIT License](LICENSE).
- Third-party libraries, vendored `micro_frontend` C++ sources, and the separately downloaded `microWakeWord v2` models (Apache 2.0) are documented in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
