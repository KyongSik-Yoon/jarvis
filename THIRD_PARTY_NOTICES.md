# Third-Party Notices

이 저장소의 소스 코드는 [LICENSE](LICENSE) (MIT License)로 제공됩니다.
빌드 시 의존하는 외부 라이브러리, 벤더링된 네이티브 전처리 소스 및 스크립트로 내려받는 사전학습 모델은 각 프로젝트의 라이선스를 따릅니다.

## 1. microWakeWord v2 사전학습 모델 (별도 다운로드)

`./scripts/download-wakeword-models.sh` 스크립트는 [`esphome/micro-wake-word-models`](https://github.com/esphome/micro-wake-word-models) (Open Home Foundation)에서 아래 2종의 INT8 TFLite 모델을 내려받습니다. 모델 파일 자체는 이 Git 저장소에 포함되지 않습니다.

| 파일 | 출처 | 라이선스 | 비고 |
| --- | --- | --- | --- |
| `hey_jarvis.tflite` | `esphome/micro-wake-word-models` (`models/v2`) | Apache License 2.0 | 호출어 스트리밍 감지(INT8) |
| `vad.tflite` | `esphome/micro-wake-word-models` (`models/v2`) | Apache License 2.0 | 음성 활동 감지 게이트(INT8) |

> ESPHome `micro_wake_word` Model Collection — Copyright 2024–2026 Open Home Foundation (https://www.openhomefoundation.org/). Licensed under the Apache License, Version 2.0 (trained `.tflite` weights and `.json` manifests included).

## 2. 벤더링된 네이티브 오디오 전처리 소스

`android/app/src/main/cpp/micro_frontend/third_party/`에는 [`rhasspy/pymicro-features`](https://github.com/rhasspy/pymicro-features)에서 가져온 아래 컴포넌트가 포함됩니다.

| 컴포넌트 | 라이선스 | 용도 |
| --- | --- | --- |
| TensorFlow Lite Micro `microfrontend` (`tensorflow/lite/experimental/microfrontend/lib/`) | Apache License 2.0 | 16 kHz PCM → 40-bin 로그멜 피처 추출(노이즈 억제·PCAN AGC) |
| KissFFT (`kissfft/`) | BSD-3-Clause | 16비트 고정소수점 FFT |

## 3. 빌드 및 런타임 오픈소스 라이브러리

| 라이브러리 | 라이선스 | 용도 |
| --- | --- | --- |
| `com.google.ai.edge.litert:litert` (`1.4.2`) | Apache License 2.0 | Android 온디바이스 호출어·VAD INT8 추론 |
| `com.google.ai.edge.litert:litert-api` (`1.4.2`) | Apache License 2.0 | LiteRT Java/Kotlin 인터프리터 API |
| `junit:junit` (`4.13.2`) | Eclipse Public License 1.0 | JVM 단위 테스트 전용 |
| `org.json:json` (`20240303`) | JSON License | JVM 단위 테스트 전용 (APK 미포함) |
