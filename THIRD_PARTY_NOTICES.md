# Third-Party Notices

이 저장소의 소스 코드는 [LICENSE](LICENSE) (MIT License)로 제공됩니다.
빌드 시 의존하는 외부 라이브러리 및 스크립트로 내려받는 사전학습 모델은 각 프로젝트의 라이선스를 따릅니다.

## 1. openWakeWord 사전학습 모델 (별도 다운로드)

`./scripts/download-wakeword-models.sh` 스크립트는 [`dscripka/openWakeWord`](https://github.com/dscripka/openWakeWord) 공식 릴리스(`v0.5.1`)에서 아래 3종의 ONNX 모델을 내려받습니다. 모델 파일 자체는 이 Git 저장소에 포함되지 않습니다.

| 파일 | 출처 | 라이선스 | 비고 |
| --- | --- | --- | --- |
| `melspectrogram.onnx` | `dscripka/openWakeWord` (PyTorch 기반) | Apache License 2.0 | 오디오 특징 추출 |
| `embedding_model.onnx` | `dscripka/openWakeWord` (Google `speech_embedding` 기반) | Apache License 2.0 | 음성 임베딩 |
| `hey_jarvis_v0.1.onnx` | `dscripka/openWakeWord` 공식 사전학습 모델 | **CC BY-NC-SA 4.0** | **비상업적 용도 제한 및 동일조건변경허락** |

- 상업적 배포가 필요한 경우 `hey_jarvis_v0.1.onnx` 대신 직접 학습하거나 상업적 이용이 허용된 호출어 모델로 교체해야 합니다.
- 원저작자 및 상세 라이선스: https://github.com/dscripka/openWakeWord

## 2. 빌드 및 런타임 오픈소스 라이브러리

| 라이브러리 | 라이선스 | 용도 |
| --- | --- | --- |
| `com.microsoft.onnxruntime:onnxruntime-android` (`1.32.0`) | MIT License | Android 온디바이스 호출어 추론 |
| `com.microsoft.onnxruntime:onnxruntime` (`1.32.0`) | MIT License | JVM 단위 테스트 전용 |
| `junit:junit` (`4.13.2`) | Eclipse Public License 1.0 | JVM 단위 테스트 전용 |
| `org.json:json` (`20240303`) | JSON License | JVM 단위 테스트 전용 (APK 미포함) |
