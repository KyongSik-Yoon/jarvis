#!/usr/bin/env bash
# ESPHome microWakeWord v2 공식 사전학습 모델(hey_jarvis + vad)을 내려받아 SHA-256을 검증한다.
# 라이선스:
#   - hey_jarvis.tflite / vad.tflite : Apache License 2.0 (Open Home Foundation)
# 자세한 고지는 저장소 루트의 THIRD_PARTY_NOTICES.md 를 참조한다.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TARGET_DIR="$ROOT_DIR/android/app/src/main/assets/wakeword"
COMMIT="40ff33f57f8fc6ad71a75ef085abbf742495b225"
BASE_URL="https://raw.githubusercontent.com/esphome/micro-wake-word-models/${COMMIT}/models/v2"

mkdir -p "$TARGET_DIR"

verify_sha256() {
    local file="$1"
    local expected="$2"
    local actual
    if command -v sha256sum >/dev/null 2>&1; then
        actual="$(sha256sum "$file" | awk '{print $1}')"
    elif command -v shasum >/dev/null 2>&1; then
        actual="$(shasum -a 256 "$file" | awk '{print $1}')"
    else
        echo "경고: sha256sum/shasum 이 없어 체크섬 검증을 건너뜁니다: $(basename "$file")" >&2
        return 0
    fi
    [ "$actual" = "$expected" ]
}

download_model() {
    local name="$1"
    local expected_sha="$2"
    local dest="$TARGET_DIR/$name"

    if [ -f "$dest" ] && verify_sha256 "$dest" "$expected_sha"; then
        echo "확인됨(이미 존재): $name"
        return 0
    fi

    echo "다운로드 중: $name"
    local tmp="$dest.tmp"
    curl -fsSL --retry 3 -o "$tmp" "$BASE_URL/$name"
    if ! verify_sha256 "$tmp" "$expected_sha"; then
        rm -f "$tmp"
        echo "오류: $name SHA-256 체크섬이 일치하지 않습니다." >&2
        exit 1
    fi
    mv "$tmp" "$dest"
    echo "완료 및 검증됨: $name"
}

# 이전 openWakeWord ONNX 잔여 파일이 있으면 정리한다.
rm -f "$TARGET_DIR"/melspectrogram.onnx "$TARGET_DIR"/embedding_model.onnx "$TARGET_DIR"/hey_jarvis_v0.1.onnx

download_model "hey_jarvis.tflite" "21a7976add39ee24ec96c63d96b7aaa18e24d1d9824b963e451da8feb4b78b77"
download_model "vad.tflite"        "7aa4db6d5fb7c5358609f6931e7847d303c16a43d178638bc14104f50d7eff5f"

echo ""
echo "호출어 모델 2종 준비 완료: $TARGET_DIR"
echo "안내: hey_jarvis.tflite 및 vad.tflite 는 Open Home Foundation microWakeWord v2 공식 모델(Apache 2.0)입니다."
