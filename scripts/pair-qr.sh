#!/usr/bin/env bash
# 폰의 자비스 앱에 붙여넣을 Agent World 주소(열쇠 포함)를 이 터미널에 QR 로 띄운다.
# 폰 카메라로 찍어 주소를 복사한 뒤, 자비스 앱의 설정(SETUP) → "주소 넣기"에 붙여넣는다.
#
# QR 에는 PC 의 모든 세션을 조종하는 열쇠가 들어 있다. 화면을 공유하거나 기록이 남는 곳에서 돌리지 않는다.
set -euo pipefail
port=${AGENT_WORLD_PORT:-4780}
origin=$(tailscale serve status 2>/dev/null | grep -o "https://[^ ]*:$port" | head -1 || true)
[ -n "$origin" ] || { echo "tailscale serve 에 $port 포트가 없습니다: tailscale serve --bg --https=$port http://127.0.0.1:$port" >&2; exit 1; }
key=$(cat "${AGENT_WORLD_KEY_FILE:-$HOME/.local/state/agent-world/key}")
qrencode -t ansiutf8 "$origin/#k=$key"
echo "${origin}/#k=… (열쇠는 QR 안에만 있습니다)"
