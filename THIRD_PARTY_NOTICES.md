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

### 직접 학습한 한국어 호출어 모델 (저장소에 포함)

`android/app/src/main/assets/wakeword_ko/jarvis_ko.tflite` 는 이 저장소의 `scripts/wakeword-train/` 으로 학습했습니다. 학습 도구는 [`kahrendt/microWakeWord`](https://github.com/kahrendt/microWakeWord) (Apache License 2.0)이고, 아래 자료를 자르고 섞고 변형해 썼습니다. 저장소 주인이 직접 부른 호출어 녹음도 본인 동의로 썼습니다. 자료와 녹음 자체는 저장소와 APK 에 들어 있지 않습니다.

| 자료 | 라이선스 | 쓰임 |
| --- | --- | --- |
| [Supertonic 3](https://huggingface.co/Supertone/supertonic-3) | OpenRAIL-M | 호출어와 헷갈리는 말의 합성 목소리 |
| [Zeroth-Korean](https://huggingface.co/datasets/Bingsu/zeroth-korean) | CC BY 4.0 | 호출어가 아닌 한국어 말 |
| [FLEURS](https://huggingface.co/datasets/google/fleurs) | CC BY 4.0 | 호출어가 아닌 한국어 말 |
| [YODAS](https://huggingface.co/datasets/espnet/yodas2) | CC BY 4.0 | 호출어가 아닌 한국어 말 |
| [AMI Meeting Corpus](https://huggingface.co/datasets/edinburghcstr/ami) | CC BY 4.0 | 여럿이 떠드는 회의 소리 |
| [MUSAN](https://www.openslr.org/17/) | CC BY 4.0 | 음악·소음·말소리 |
| [DEMAND](https://zenodo.org/records/1227121) | CC BY 4.0 | 차 안과 여러 장소 소음 |

차 소리 시험이 읽는 숫자 `android/app/src/main/assets/callpath/count.wav` 는 [Supertonic 3](https://huggingface.co/Supertone/supertonic-3) (OpenRAIL-M)로 이 저장소의 `scripts/make-call-path-count.py` 를 돌려 만든 합성 목소리입니다.

## 2. 벤더링된 네이티브 오디오 전처리 소스

`android/app/src/main/cpp/micro_frontend/third_party/`에는 [`rhasspy/pymicro-features`](https://github.com/rhasspy/pymicro-features)에서 가져온 아래 컴포넌트가 포함됩니다.

| 컴포넌트 | 라이선스 | 용도 |
| --- | --- | --- |
| TensorFlow Lite Micro `microfrontend` (`tensorflow/lite/experimental/microfrontend/lib/`) | Apache License 2.0 | 16 kHz PCM → 40-bin 로그멜 피처 추출(노이즈 억제·PCAN AGC) |
| KissFFT (`kissfft/`) | BSD-3-Clause | 16비트 고정소수점 FFT |

"잡소리 지우고 듣기"의 잡음 제거 모델은 [`Xiaobin-Rong/gtcrn`](https://github.com/Xiaobin-Rong/gtcrn) (MIT License, Copyright (c) 2024 Rong Xiaobin)입니다. 설계를 `android/app/src/main/cpp/micro_frontend/gtcrn.cpp` 로 옮겨 쓰고, 공개된 학습 결과 `gtcrn_simple.onnx` 의 숫자를 `scripts/wakeword-train/export_gtcrn.py` 로 뽑아 `android/app/src/main/assets/denoise/gtcrn.bin` 에 담았습니다. 라이선스 전문은 `gtcrn.LICENSE` 에 있습니다.

## 3. 빌드 및 런타임 오픈소스 라이브러리

| 라이브러리 | 라이선스 | 용도 |
| --- | --- | --- |
| `com.google.ai.edge.litert:litert` (`1.4.2`) | Apache License 2.0 | Android 온디바이스 호출어·VAD INT8 추론 |
| `com.google.ai.edge.litert:litert-api` (`1.4.2`) | Apache License 2.0 | LiteRT Java/Kotlin 인터프리터 API |
| `junit:junit` (`4.13.2`) | Eclipse Public License 1.0 | JVM 단위 테스트 전용 |
| `org.json:json` (`20240303`) | JSON License | JVM 단위 테스트 전용 (APK 미포함) |
