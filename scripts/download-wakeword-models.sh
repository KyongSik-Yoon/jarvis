#!/usr/bin/env bash
# openWakeWord ONNX 모델 3종을 공식 GitHub 릴리스(v0.5.1)에서 내려받아 SHA-256을 검증한다.
# 라이선스:
#   - melspectrogram.onnx / embedding_model.onnx : Apache 2.0
#   - hey_jarvis_v0.1.onnx                       : CC BY-NC-SA 4.0 (비상업적 용도)
# 자세한 고지는 저장소 루트의 THIRD_PARTY_NOTICES.md 를 참조한다.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TARGET_DIR="$ROOT_DIR/android/app/src/main/assets/wakeword"
BASE_URL="https://github.com/dscripka/openWakeWord/releases/download/v0.5.1"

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

download_model "melspectrogram.onnx"  "ba2b0e0f8b7b875369a2c89cb13360ff53bac436f2895cced9f479fa65eb176f"
download_model "embedding_model.onnx" "70d164290c1d095d1d4ee149bc5e00543250a7316b59f31d056cff7bd3075c1f"
download_model "hey_jarvis_v0.1.onnx" "94a13cfe60075b132f6a472e7e462e8123ee70861bc3fb58434a73712ee0d2cb"

echo ""
echo "호출어 모델 3종 준비 완료: $TARGET_DIR"
echo "안내: hey_jarvis_v0.1.onnx 는 openWakeWord 공식 모델이며 CC BY-NC-SA 4.0(비상업적 용도)이 적용됩니다."
