#!/usr/bin/env python3
"""scripts/session-brief.py 단위 테스트."""

from __future__ import annotations

import importlib.util
import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest import mock

SCRIPT_PATH = Path(__file__).resolve().parent / "session-brief.py"
SPEC = importlib.util.spec_from_file_location("session_brief", SCRIPT_PATH)
assert SPEC and SPEC.loader
sb = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(sb)


SAMPLE_AGENTS = [
    {
        "id": "w1:p1",
        "paneId": "w1:p1",
        "vendor": "claude",
        "workspaceLabel": "jarvis",
        "cwd": "/repo/jarvis",
        "branch": "main",
        "name": "jarvis",
        "title": "jarvis",
        "status": "working",
        "logUpdatedAt": 1_700_000_900_000,
        "lastPrompt": "카카오톡 리눅스 버그 고친 거 확인해 줘",
        "lastReply": "확인해 보겠습니다.",
        "recent": [],
    },
    {
        "id": "w2:p1",
        "paneId": "w2:p1",
        "vendor": "agy",
        "workspaceLabel": "kakaotalk-linux",
        "cwd": "/repo/kakaotalk-linux",
        "branch": "fix/tray-click",
        "name": "agy-2",
        "title": "트레이 클릭 버그 수정",
        "status": "done",
        "logUpdatedAt": 1_700_000_800_000,
        "lastPrompt": "트레이 아이콘 클릭 시 창이 안 뜨는 버그를 고쳐 줘",
        "lastReply": "Wayland SNI 활성화 토큰 누락을 수정하고 빌드를 확인했습니다.",
        "recent": [
            {"kind": "user", "name": "", "text": "트레이 아이콘 클릭 시 창이 안 뜨는 버그를 고쳐 줘", "at": ""},
            {"kind": "tool", "name": "edit_file", "text": "tray.rs 수정", "at": ""},
            {"kind": "text", "name": "", "text": "Wayland SNI 활성화 토큰 누락을 수정하고 빌드를 확인했습니다.", "at": ""},
        ],
    },
    {
        "id": "w3:p1",
        "paneId": "w3:p1",
        "vendor": "claude",
        "workspaceLabel": "clara-server",
        "cwd": "/repo/clara-server",
        "branch": "feat/mr-4",
        "name": "claude-1",
        "title": "MR 4 정리",
        "status": "blocked",
        "logUpdatedAt": 1_700_000_700_000,
        "lastPrompt": "MR 4 푸시해 줘",
        "lastReply": "테스트 통과했습니다.",
        "pending": {"tool": "Bash", "detail": "git push origin feat/mr-4", "asksUser": False},
        "recent": [],
    },
]


class SessionBriefTest(unittest.TestCase):
    def test_기본_조회는_자비스_자신을_제외하고_확인대기_우선으로_정렬한다(self) -> None:
        result = sb.filter_and_sort_agents(SAMPLE_AGENTS)
        self.assertEqual([a["id"] for a in result], ["w3:p1", "w2:p1"])

        custom_self = sb.filter_and_sort_agents(SAMPLE_AGENTS, self_name="agy-2")
        self.assertEqual([a["id"] for a in custom_self], ["w3:p1", "w1:p1"])

    def test_저장소와_내용_키워드로_직접_지시한_세션을_찾는다(self) -> None:
        by_repo = sb.filter_and_sort_agents(SAMPLE_AGENTS, queries=["kakaotalk"])
        self.assertEqual([a["id"] for a in by_repo], ["w2:p1"])

        by_content = sb.filter_and_sort_agents(SAMPLE_AGENTS, queries=["트레이", "SNI"])
        self.assertEqual([a["id"] for a in by_content], ["w2:p1"])

    def test_상세_출력은_경로와_마지막_지시_응답과_최근_활동을_포함한다(self) -> None:
        matched = sb.filter_and_sort_agents(SAMPLE_AGENTS, queries=["kakaotalk"])
        out = sb.format_report(
            matched,
            sb.filter_and_sort_agents(SAMPLE_AGENTS),
            queries=["kakaotalk"],
            detail=True,
            now_ms=1_700_000_860_000,
        )
        self.assertIn("[완료] kakaotalk-linux / agy-2 — 트레이 클릭 버그 수정", out)
        self.assertIn("경로: /repo/kakaotalk-linux", out)
        self.assertIn("마지막 지시: 트레이 아이콘 클릭 시 창이 안 뜨는 버그를 고쳐 줘", out)
        self.assertIn("마지막 응답: Wayland SNI 활성화 토큰 누락을 수정하고 빌드를 확인했습니다.", out)
        self.assertIn("[tool:edit_file] tray.rs 수정", out)
        self.assertIn("1분 전", out)

    def test_검색어_미일치_시_열린_세션_목록을_함께_안내한다(self) -> None:
        all_others = sb.filter_and_sort_agents(SAMPLE_AGENTS)
        out = sb.format_report([], all_others, queries=["없는프로젝트"])
        self.assertIn("일치하는 열린 세션이 없습니다", out)
        self.assertIn("kakaotalk-linux", out)
        self.assertIn("clara-server", out)

    def test_상태_디렉터리에서_server_json과_key를_읽고_환경변수를_우선한다(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            state = Path(tmp) / "agent-world"
            state.mkdir(parents=True)
            (state / "server.json").write_text(json.dumps({"url": "http://127.0.0.1:4899", "port": 4899}), encoding="utf-8")
            (state / "key").write_text("0123456789abcdef0123456789abcdef\n", encoding="utf-8")
            with mock.patch.dict(os.environ, {"XDG_STATE_HOME": tmp}, clear=False):
                os.environ.pop("AGENT_WORLD_URL", None)
                os.environ.pop("AGENT_WORLD_KEY", None)
                url, key = sb.resolve_connection()
                self.assertEqual(url, "http://127.0.0.1:4899")
                self.assertEqual(key, "0123456789abcdef0123456789abcdef")


if __name__ == "__main__":
    unittest.main()
