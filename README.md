# Jarvis — Android 핸즈프리 음성 AI 에이전트 클라이언트

운전 중이나 이동 중처럼 화면을 보기 어려운 환경에서, PC의 AI 에이전트 세션을 **음성만으로 호출하고 지시하며 완료 보고를 듣는** Android(12+) 음성 클라이언트입니다.

> **면책 안내**: 이 프로젝트는 개인 개발 워크플로를 위해 만든 비공식 오픈소스 앱이며, 특정 영화·미디어 작품이나 상표권자와 무관합니다.

## 다운로드

`main` 브랜치에 코드가 반영될 때마다 GitHub Actions가 서명된 `arm64-v8a` Release APK를 자동 빌드해 게시합니다(최근 5개 빌드 유지).

- **최신 APK 다운로드**: [GitHub Releases (Latest)](https://github.com/KyongSik-Yoon/jarvis/releases/latest)
- **자동 업데이트**: [Obtainium](https://github.com/ImranR98/Obtainium)에 이 저장소 주소(`https://github.com/KyongSik-Yoon/jarvis`)를 등록하면 새 빌드마다 바로 업데이트할 수 있습니다.
- **모델 라이선스 안내**: Release APK에 포함된 호출어 모델(`hey_jarvis_v0.1.onnx`)은 `openWakeWord` 공식 모델로 **CC BY-NC-SA 4.0(비상업적 용도)** 라이선스가 적용됩니다.

## 주요 기능

- **핸즈프리 호출 & 어시스트 오버레이**:
  - 온디바이스 `openWakeWord` 호출어 감지(`헤이 자비스`) — 화면·충전·항상 절전 모드와 블루투스 이어폰 마이크 대기 지원
  - Android 디지털 어시스턴트(`VoiceInteractionService`) 및 블루투스 이어폰 버튼(`ACTION_VOICE_COMMAND` / `ACTION_VOICE_SEARCH_HANDS_FREE`) 호출 지원
  - 직접 호출 시 음성 응답(`"네, 보스."`), 2초 전송 취소 유예, 말로 `"취소"` / `"멈춰"` 제어, 무발화 자동 타임아웃
- **실시간 음성 합성 (Gemini TTS + 온디바이스 폴백)**:
  - `gemini-3.8-flash-tts` 스트리밍 합성, 문장 병렬 생성 및 짧은 고정 문구 로컬 PCM 캐시
  - 다중 Gemini API 키 풀(Android Keystore AES-GCM 암호화 저장) 및 429/키 오류 시 자동 스위칭
  - 공개 프리빌트 보이스 10종 + **사용자 커스텀 보이스 ID(`voice_...`) 직접 등록** 지원
  - 16비트 모노 PCM 실시간 경량 DSP(`원음` / `HUD Light` / `HUD Full`) — 캐시된 원음에 즉시 적용
  - 네트워크 오류 또는 모든 키 소진 시 기기 내장 한국어 TTS로 자동 폴백
- **보고 모드 (Watcher)**:
  - 백그라운드 SSE 스트림(`/api/events`)을 구독해 PC의 다른 작업 세션이 완료되거나 사용자 확인을 기다릴 때 먼저 음성으로 보고

## 아키텍처 및 필수 선행 구성

이 앱은 단독 챗봇이 아니라 **PC의 상주 에이전트 서버(Agent World 호환 API)**와 **음성 인식(STT) 서비스**에 연결해 동작하는 클라이언트입니다.

1. **Android 12 이상 (API 31+)**
   - `AttributionSource` 기반 마이크 권한 귀속을 사용하므로 `minSdk = 31`, `compileSdk / targetSdk = 36`입니다.
2. **음성 인식 서비스 (Soksak / 속삭)**
   - 현재 코드([`Soksak.kt`](android/app/src/main/java/com/ksyoon/jarvis/Soksak.kt))는 별도 한국어 음성 인식 앱의 `RecognitionService`(`com.voicerewriter.SoksakRecognitionService`)를 바인딩합니다.
   - 다른 STT 엔진을 쓰려면 `Soksak.kt`와 `Listener.kt`의 `RecognitionService` 바인딩을 원하는 서비스로 교체해야 합니다.
3. **PC 측 에이전트 서버 (Agent World 호환 HTTP/SSE API)**
   - 앱은 HTTPS(예: `tailscale serve`)와 `x-agent-world-key` 헤더를 통해 다음 엔드포인트와 통신합니다([`AgentWorld.kt`](android/app/src/main/java/com/ksyoon/jarvis/AgentWorld.kt)):
     - `GET /api/snapshot` — 실행 중인 세션 목록 및 상태 스냅샷
     - `POST /api/prompt` — `jarvis` 세션([`Turn.kt`](android/app/src/main/java/com/ksyoon/jarvis/Turn.kt))으로 음성 프롬프트 전달
     - `POST /api/stop` — 현재 작업 중단
     - `GET /api/events` — 실시간 상태 변경 SSE 스트림 (보고 모드)
   - PC 측 상주 `jarvis` 세션의 응답 말투·규칙 템플릿은 [`resident/CLAUDE.md`](resident/CLAUDE.md)에 있습니다.
   - QR 페어링 도우미 [`scripts/pair-qr.sh`](scripts/pair-qr.sh)는 `tailscale serve`와 `qrencode`가 설치된 PC에서 연결 주소 QR을 출력합니다.
4. **Gemini API 키 (선택)**
   - 앱의 **설정 → 목소리와 신호음**에서 AI Studio API 키를 1개 이상 넣으면 Gemini 목소리로 말합니다(미설정 시 기기 TTS 사용).
   - Google AI Studio의 Voice Design API(`POST /v1beta/voices`)로 본인 프로젝트에 만든 커스텀 보이스가 있다면, **커스텀 보이스 추가** 버튼으로 `voice_...` ID와 기본 DSP를 직접 등록해 사용할 수 있습니다.

## 빌드 및 테스트

### 요구사항
- JDK 17+
- Android SDK Platform 36 (`android/local.properties`에 `sdk.dir=...` 설정)
- Gradle 9.9.0 / AGP 9.5.1 (Gradle Wrapper 포함)

### 1. 호출어 ONNX 모델 내려받기 (최초 1회)

`openWakeWord` 모델은 라이선스 분리(`hey_jarvis_v0.1.onnx`는 CC BY-NC-SA 4.0)를 위해 저장소에 포함하지 않았습니다. 빌드 전에 아래 스크립트로 공식 릴리스에서 내려받고 체크섬을 검증하세요.

```bash
./scripts/download-wakeword-models.sh
```

### 2. Debug APK 빌드 및 단위 테스트

```bash
./android/gradlew -p android :app:assembleDebug :app:testDebugUnitTest
```

- 휴대폰(`arm64-v8a`) 전용 슬림 빌드:
  ```bash
  ./android/gradlew -p android :app:assembleDebug -Pabi=arm64
  ```
- 참고: ONNX 모델 3종을 내려받지 않은 상태에서는 `WakeWordTest`의 실제 ONNX 추론 테스트만 자동으로 건너뜁니다.

## 프로젝트 구조

```text
.
├── android/                     # Android 앱 소스 (Kotlin, minSdk 31 / targetSdk 36)
│   └── app/src/main/java/com/ksyoon/jarvis/
├── resident/CLAUDE.md           # PC 상주 음성 관제 세션(jarvis)용 시스템 프롬프트 템플릿
├── scripts/
│   ├── download-wakeword-models.sh  # openWakeWord ONNX 모델 다운로드 및 SHA-256 검증
│   └── pair-qr.sh                   # Tailscale 연결 QR 생성 스크립트
├── LICENSE                      # MIT License (소스 코드)
└── THIRD_PARTY_NOTICES.md       # 외부 라이브러리 및 openWakeWord 모델 라이선스 고지
```

## 라이선스

- 본 저장소의 소스 코드는 [MIT License](LICENSE)를 따릅니다.
- 외부 라이브러리 및 별도 다운로드하는 `openWakeWord` 모델(`hey_jarvis_v0.1.onnx` 포함)의 라이선스는 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)를 확인하세요.
