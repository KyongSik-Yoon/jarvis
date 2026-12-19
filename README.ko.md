<div align="center">

<img src="docs/assets/icon.svg" width="68" height="68" alt="Jarvis 아이콘" />

# Jarvis

**화면 없이 말로 지휘하는 Android 핸즈프리 AI 에이전트 클라이언트 — 온디바이스 호출어, 실시간 스트리밍 Gemini TTS · HUD DSP, 차량 A2DP 최적화, 실시간 백그라운드 보고.**

[English](README.md) · **한국어** · [홈페이지](https://jarvis.ksyoon.com/)

[![최신 APK](https://img.shields.io/github/v/release/KyongSik-Yoon/jarvis?label=APK%20%EB%8B%A4%EC%9A%B4%EB%A1%9C%EB%93%9C&color=1B8CA8&style=flat-square)](https://github.com/KyongSik-Yoon/jarvis/releases/latest)
[![Android](https://img.shields.io/badge/Android-12%2B%20(arm64)-0C2C3A?style=flat-square)](https://github.com/KyongSik-Yoon/jarvis/releases/latest)
[![호출어](https://img.shields.io/badge/%ED%98%B8%EC%B6%9C%EC%96%B4-microWakeWord%20v2-0E5E75?style=flat-square)](#무엇을-할-수-있나)
[![음성합성](https://img.shields.io/badge/TTS-Gemini%20%EC%8B%A4%EC%8B%9C%EA%B0%84%20%EC%8A%A4%ED%8A%B8%EB%A6%AC%EB%B0%8D-25A894?style=flat-square)](#실시간-스트리밍-tts--dsp)
[![홈페이지](https://img.shields.io/badge/%ED%99%88%ED%8E%98%EC%9D%B4%EC%A7%80-jarvis.ksyoon.com-0A495C?style=flat-square)](https://jarvis.ksyoon.com/)
[![라이선스: MIT](https://img.shields.io/github/license/KyongSik-Yoon/jarvis?color=25A894&style=flat-square)](LICENSE)

<br />

<a href="https://jarvis.ksyoon.com/">
  <img src="docs/assets/demo.gif" alt="Jarvis 시연: 헤이 자비스 호출어, 속삭 받아쓰기, Agent World 전달, 실시간 스트리밍 Gemini TTS, 맺음말 자동 종료, SSE 보고 알림" width="880" />
</a>

<sub>인터랙티브 HUD 소개 페이지: <a href="https://jarvis.ksyoon.com/">jarvis.ksyoon.com</a> · <a href="https://soksak.ksyoon.com/">속삭(Soksak)</a>과 <a href="https://agent-world.ksyoon.com/">Agent World</a>를 Tailscale로 연결해 동작합니다.</sub>

</div>

---

운전 중이거나 걷는 중처럼 화면을 보기 어려운 상황에서, **"헤이 자비스"** 한마디로 PC의 코딩 에이전트들에게 일을 시키고 완료 보고를 귀로 듣는 **Android 12+ 핸즈프리 음성 클라이언트**입니다. 폰 안에서 호출어를 듣고, [속삭(Soksak)](https://soksak.ksyoon.com/)으로 받아쓰고, [Agent World](https://agent-world.ksyoon.com/)의 상주 관제 세션에 전달해 실시간 스트리밍 목소리로 답을 읽어 줍니다.

```text
나     : "헤이 자비스."
자비스 : "네, 보스."
나     : "클라라 빌드 끝났는지 확인하고 남은 일 정리해 줘."
자비스 : "전달했습니다."  ···  (~1초 만에 스트리밍)  "빌드는 끝났습니다, 보스. 테스트 이백열두 개가 모두 통과했습니다."
나     : "응, 알겠어."
자비스 : "네, 보스."  ← 맥락 기반 맺음말 감지로 이어 듣기 자동 종료 (불필요한 되묻기 없음)
         (잠시 뒤 SSE 보고) "api-server 세션이 작업을 마쳤습니다."
```

> **면책 안내**: 이 프로젝트는 개인 개발 워크플로를 위해 만든 비공식 오픈소스 앱이며, 특정 영화·미디어 작품이나 상표권자와 무관합니다.

## 무엇을 할 수 있나

### 핸즈프리 호출 & HUD 코어
- **온디바이스 호출어 대기 (`microWakeWord v2`)**: LiteRT INT8(`hey_jarvis` + `vad`)과 C++ `micro_frontend`로 폰 안에서 *"헤이 자비스"*를 초저전력으로 감지합니다. 설정에서 영어식 발음 모델과 한국어식 발음 모델(*"자비스"*만 불러도 됨) 중 하나를 고를 수 있습니다. 화면·충전·항상 절전 조건과 블루투스 이어폰 마이크 대기를 지원하며, **블루투스 제외 기기 목록**에 차량을 넣어 두면 차량 통화 모드(HFP) 전환을 원천 차단할 수 있습니다.
- **다양한 호출 진입점**: Android 디지털 어시스턴트(`VoiceInteractionService`), 블루투스 이어폰 버튼(`ACTION_VOICE_COMMAND` / `ACTION_VOICE_SEARCH_HANDS_FREE`), 홈 화면 아이콘 길게 누르기 **App Shortcuts**(`보고 (켜짐/꺼짐)`, `호출 대기 (켜짐/꺼짐)`)를 지원합니다.
- **안전한 취소와 전송 확인**: 호출 시 `"네, 보스."`로 응답하고, 2초 전송 유예 동안 HUD 코어를 한 번 더 터치하거나 `"취소"`·`"멈춰"`라고 말하면 즉시 중단합니다. Agent World 서버가 프롬프트를 받으면 `"전달했습니다."`로 확인해 주고, 지연·실패도 말로 안내합니다.

### 실시간 스트리밍 TTS & DSP
- **긴 답변도 ~1초 만에 첫 소리**: `gemini-3.8-flash-tts`와 `gemini-3.8-flash-lite-tts` SSE 스트림에서 첫 PCM 조각이 도착하자마자 `PcmStreamBuffer`를 거쳐 `AudioTrack`으로 바로 재생합니다. 긴 보고 응답의 첫 소리 대기를 10~13초에서 ~1초대로 줄였고, 짧은 고정 문구는 로컬 PCM 캐시로 즉시 재생합니다.
- **상태 유지형 16-bit PCM DSP**: `원음(Raw)` / `HUD Light` / `HUD Full`(대역통과·컴프레서·미세 플랜저·숏 에코)을 스트리밍 청크 간 끊김 없이 실시간 적용합니다.
- **Vertex AI + AI Studio 다중 키 풀**: AI Studio 키와 Vertex AI 키를 한 풀에 섞어 Android Keystore(AES-GCM)로 암호화 보관하고, 우선 키 영구 지정, `429`/할당량 오류 시 자동 전환, 프리빌트 10종 + **사용자 커스텀 보이스 ID(`voice_...`) 직접 등록**, 모든 키 소진·오프라인 시 기기 내장 한국어 TTS 자동 폴백을 지원합니다.

### 실제 운전석과 사무실에서 깎아 낸 오디오·대화 디테일
- **차량 A2DP / HFP 전환 방지**: 모든 응답 재생과 `AudioFocus`(`AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`)를 `USAGE_MEDIA + CONTENT_TYPE_SPEECH`로 통일해 차량 스피커가 통화 모드로 넘어가는 현상을 막습니다.
- **실제 A2DP 복귀 감지 & 선행 워밍업**: 블루투스 마이크(SCO) 해제 직후 실제 A2DP 복귀(`getAudioDevicesForAttributes`)를 확인하고 **차량 / 이어폰** 프로필별 안정화 대기와 HTTP 대기 중 선행 워밍업을 적용해 첫 음절 잘림을 방지합니다.
- **맥락 기반 맺음말 자동 종료 (`<!-- end -->`)**: 단순 단어 목록이 아니라 상주 세션이 직전 질문과 문맥을 보고 판단합니다. 질문 뒤의 `"응"`은 승낙, 보고 뒤의 `"응 알겠어"`는 맺음말로 처리해 `"네, 보스."` 한마디 뒤 이어 듣기를 깔끔하게 닫습니다.
- **이어 듣기 방해 없는 보고 모드 (SSE)**: `/api/events` 스트림을 구독해 PC의 다른 작업 세션이 끝나거나 확인을 기다릴 때 먼저 알려 줍니다. 사용자 차례나 이어 듣기 도중 도착한 알림은 `NoticeQueue`에 보류하고 같은 세션 알림은 최신 1건으로 합쳐 턴이 끝난 직후 순서대로 읽어 줍니다.

## 생태계 및 아키텍처

Jarvis는 아래 세 로컬 프로젝트가 하나로 맞물려 동작합니다.

| 구성 요소 | 역할 | 홈페이지 |
| --- | --- | --- |
| **Jarvis** (본 저장소) | 핸즈프리 Android HUD 클라이언트, 호출어, 스트리밍 TTS, 보고 모드 | [jarvis.ksyoon.com](https://jarvis.ksyoon.com/) |
| **속삭 (Soksak)** | 100% 온디바이스 Whisper · Cohere 2 `RecognitionService` (CPU & Qualcomm NPU) | [soksak.ksyoon.com](https://soksak.ksyoon.com/) |
| **Agent World** | herdr의 Claude Code · Codex · Antigravity 세션을 관리하는 PC 3D 마을 & HTTP/SSE 서버 | [agent-world.ksyoon.com](https://agent-world.ksyoon.com/) |

<details>
<summary><strong>호환 서버 API 및 음성 인식 바인딩 상세</strong></summary>

- **음성 인식 (`RecognitionService`)**: [`Soksak.kt`](android/app/src/main/java/com/ksyoon/jarvis/Soksak.kt)는 `com.voicerewriter.SoksakRecognitionService`를 바인딩합니다. 다른 STT 앱을 쓰려면 `Soksak.kt`와 `Listener.kt`의 바인딩을 교체하세요.
- **PC 에이전트 서버 (Tailscale HTTPS + `x-agent-world-key`)**: [`AgentWorld.kt`](android/app/src/main/java/com/ksyoon/jarvis/AgentWorld.kt)가 사용하는 엔드포인트:
  - `GET /api/snapshot` — 실행 중인 세션 목록 및 상태 스냅샷
  - `POST /api/prompt` — 상주 `jarvis` 세션([`Turn.kt`](android/app/src/main/java/com/ksyoon/jarvis/Turn.kt))으로 음성 프롬프트 전달
  - `POST /api/stop` — 현재 작업 중단
  - `GET /api/events` — 보고 모드용 실시간 SSE 스트림
- **PC 상주 관제탑 페르소나**: [`resident/CLAUDE.md`](resident/CLAUDE.md) 규칙에 따라 상주 세션은 코드를 직접 수정하지 않고 열린 작업 세션에 위임하며, 마크다운 기호 없이 2~3문장 합쇼체로 답하고 맺음말에는 `<!-- end -->`를 붙입니다.

</details>

## 다운로드 및 빠른 시작

`main` 브랜치에 코드가 반영될 때마다 GitHub Actions가 서명된 `arm64-v8a` Release APK를 자동 게시합니다(최근 5개 빌드 유지).

1. **Jarvis 설치**: [**GitHub Releases (최신)**](https://github.com/KyongSik-Yoon/jarvis/releases/latest)에서 APK를 내려받아 설치합니다(Android 12 / API 31 이상). [**Obtainium**](https://github.com/ImranR98/Obtainium)에 `https://github.com/KyongSik-Yoon/jarvis`를 등록하면 새 빌드마다 자동 업데이트됩니다.
2. **속삭 설치 및 권한 허용**: [속삭(Soksak)](https://github.com/KyongSik-Yoon/soksak/releases/latest)을 설치해 온디바이스 모델을 내려받고, Jarvis **설정**의 준비 상태 카드에서 마이크·디지털 어시스턴트 권한을 켭니다.
3. **PC Agent World 연결**: [Agent World](https://github.com/KyongSik-Yoon/agent-world)를 개인 Tailscale(`tailscale serve`)로 연 뒤 `./scripts/pair-qr.sh`로 QR을 스캔합니다. 상주 `jarvis` 세션 폴더에 [`resident/CLAUDE.md`](resident/CLAUDE.md)를 두면 말투와 맺음말 규칙이 바로 적용됩니다.
4. **Gemini TTS 키 등록 (선택)**: **설정 → 목소리와 신호음**에 Vertex AI 또는 AI Studio 키를 1개 이상 넣으면 실시간 스트리밍 Gemini 목소리로 말합니다(미설정 시 기기 내장 한국어 TTS 사용).

## 빌드 및 테스트

### 요구사항
- JDK 25 (Gradle 9.9.0 / AGP 9.5.1, Gradle Wrapper 포함)
- Android SDK Platform 36, NDK `25.1.8937393`, CMake `3.22.1` (`android/local.properties`에 `sdk.dir=...` 설정)

### 1. 호출어 TFLite 모델 내려받기 (최초 1회)

`microWakeWord v2` 공식 모델(`hey_jarvis.tflite`, `vad.tflite`, Apache 2.0)은 바이너리 분리를 위해 저장소에 포함하지 않았습니다. 빌드 전 내려받고 SHA-256을 검증하세요. 직접 학습한 한국어 모델(`wakeword_ko/jarvis_ko.tflite`)은 저장소에 들어 있습니다.

```bash
./scripts/download-wakeword-models.sh
```

### 2. Release APK 빌드 (`arm64-v8a`) 및 단위 테스트

```bash
env -C android ./gradlew :app:assembleRelease :app:testReleaseUnitTest -Pabi=arm64 --no-daemon
```

> TFLite 모델 2종을 내려받지 않은 상태에서는 `WakeWordTest`의 모델 파일 규격 검증만 자동으로 건너뛰고 나머지 단위 테스트를 모두 실행합니다.

## 프로젝트 구조

```text
.
├── android/                           # Android 앱 소스 (Kotlin, minSdk 31 / targetSdk 36)
│   └── app/src/main/java/com/ksyoon/jarvis/
├── docs/                              # GitHub Pages 인터랙티브 HUD 홈페이지 (jarvis.ksyoon.com)
├── resident/CLAUDE.md                 # PC 상주 음성 관제 세션(jarvis)용 시스템 프롬프트 템플릿
├── scripts/
│   ├── download-wakeword-models.sh    # microWakeWord v2 TFLite 모델 다운로드 및 SHA-256 검증
│   ├── pair-qr.sh                     # Tailscale 연결 QR 생성 스크립트
│   └── wakeword-train/                # 한국어 호출어 모델 학습·비교 시험
├── LICENSE                            # MIT License (소스 코드)
└── THIRD_PARTY_NOTICES.md             # 외부 라이브러리 및 microWakeWord v2 라이선스 고지
```

## 라이선스

- 본 저장소의 소스 코드는 [MIT License](LICENSE)를 따릅니다.
- 외부 라이브러리, 벤더링된 `micro_frontend` 소스 및 별도 다운로드하는 `microWakeWord v2` 모델(Apache 2.0)의 라이선스는 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)를 확인하세요.
