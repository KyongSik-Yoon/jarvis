#!/usr/bin/env python3
"""Agent World 스냅샷(/api/snapshot)에서 다른 세션들의 최근 지시·응답을 조회하는 읽기 전용 CLI.

상주 자비스 세션이 저장소 전체를 뒤지기 전에, 사용자가 PC에서 다른 herdr pane
(claude/agy/codex 등)에 직접 내린 지시와 결과를 빠르게 확인하는 데 쓴다.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any

STATUS_ORDER = {
    "blocked": 0,
    "working": 1,
    "done": 2,
    "idle": 3,
    "unknown": 4,
}

STATUS_LABELS = {
    "blocked": "확인 대기",
    "working": "작업 중",
    "done": "완료",
    "idle": "대기",
    "unknown": "알 수 없음",
}

DEFAULT_PORT = 4780
DEFAULT_TIMEOUT_SEC = 5.0
WS_RE = re.compile(r"\s+")


def state_dir() -> Path:
    xdg = os.environ.get("XDG_STATE_HOME")
    base = Path(xdg) if xdg else Path.home() / ".local" / "state"
    return base / "agent-world"


def resolve_connection(url_override: str | None = None) -> tuple[str, str]:
    """로컬 Agent World 주소와 접속 열쇠를 찾는다(열쇠는 절대 출력하지 않는다)."""
    sdir = state_dir()
    base_url = (url_override or os.environ.get("AGENT_WORLD_URL") or "").strip()
    if not base_url:
        server_file = sdir / "server.json"
        if server_file.is_file():
            try:
                meta = json.loads(server_file.read_text(encoding="utf-8"))
                raw_url = str(meta.get("url") or "").strip()
                port = meta.get("port")
                if raw_url:
                    base_url = raw_url
                elif isinstance(port, int) and port > 0:
                    base_url = f"http://127.0.0.1:{port}"
            except (OSError, json.JSONDecodeError):
                pass
    if not base_url:
        port_env = os.environ.get("AGENT_WORLD_PORT", str(DEFAULT_PORT)).strip()
        base_url = f"http://127.0.0.1:{port_env}"
    base_url = base_url.rstrip("/")

    key = (os.environ.get("AGENT_WORLD_KEY") or "").strip()
    if not key:
        key_path = Path(os.environ.get("AGENT_WORLD_KEY_FILE") or (sdir / "key"))
        try:
            key = key_path.read_text(encoding="utf-8").strip()
        except OSError as exc:
            raise RuntimeError(f"Agent World 열쇠 파일을 읽지 못했습니다: {key_path}") from exc
    if not key:
        raise RuntimeError("Agent World 접속 열쇠가 비어 있습니다.")
    return base_url, key


def fetch_snapshot(base_url: str, key: str, timeout: float = DEFAULT_TIMEOUT_SEC) -> dict[str, Any]:
    req = urllib.request.Request(
        f"{base_url}/api/snapshot",
        headers={
            "x-agent-world-key": key,
            "accept": "application/json",
        },
        method="GET",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        raise RuntimeError(f"Agent World 응답 오류: HTTP {exc.code}") from exc
    except urllib.error.URLError as exc:
        raise RuntimeError(f"Agent World에 연결하지 못했습니다 ({base_url}): {exc.reason}") from exc


def compact(text: str | None, max_chars: int) -> str:
    if not text:
        return ""
    cleaned = WS_RE.sub(" ", text).strip()
    if len(cleaned) <= max_chars:
        return cleaned
    return cleaned[: max(0, max_chars - 1)].rstrip() + "…"


def session_label(agent: dict[str, Any]) -> str:
    where = str(agent.get("workspaceLabel") or "").strip()
    name = str(agent.get("name") or "").strip()
    title = str(agent.get("title") or "").strip()
    parts: list[str] = []
    if where:
        parts.append(where)
    if name and name.lower() != where.lower():
        parts.append(name)
    base = " / ".join(parts) if parts else str(agent.get("id") or "이름 없음")
    if title and title.lower() not in {where.lower(), name.lower()}:
        return f"{base} — {compact(title, 56)}"
    return base


def format_age(timestamp_ms: Any, now_ms: int) -> str:
    try:
        ts = int(float(timestamp_ms))
    except (TypeError, ValueError):
        return ""
    if ts <= 0:
        return ""
    diff_sec = max(0, (now_ms - ts) // 1000)
    if diff_sec < 60:
        return f"{diff_sec}초 전"
    if diff_sec < 3600:
        return f"{diff_sec // 60}분 전"
    if diff_sec < 86400:
        return f"{diff_sec // 3600}시간 전"
    return f"{diff_sec // 86400}일 전"


def pending_summary(agent: dict[str, Any], max_chars: int = 160) -> str:
    ask = agent.get("ask")
    if isinstance(ask, dict):
        questions = ask.get("questions")
        if isinstance(questions, list) and questions:
            q0 = questions[0]
            if isinstance(q0, dict) and q0.get("question"):
                return compact(str(q0["question"]), max_chars)
    pending = agent.get("pending")
    if isinstance(pending, dict):
        questions = pending.get("questions")
        if isinstance(questions, list) and questions:
            q0 = questions[0]
            if isinstance(q0, dict) and q0.get("question"):
                return compact(str(q0["question"]), max_chars)
        detail = str(pending.get("detail") or "").strip()
        tool = str(pending.get("tool") or "").strip()
        if pending.get("asksUser") and detail:
            return compact(detail, max_chars)
        if tool and detail:
            return compact(f"{tool}: {detail}", max_chars)
        if tool:
            return f"{tool} 실행 승인 대기"
    return ""


def searchable_text(agent: dict[str, Any]) -> str:
    fields = [
        agent.get("id"),
        agent.get("paneId"),
        agent.get("workspaceLabel"),
        agent.get("cwd"),
        agent.get("branch"),
        agent.get("name"),
        agent.get("title"),
        agent.get("vendor"),
        agent.get("lastPrompt"),
        agent.get("lastReply"),
    ]
    recent = agent.get("recent")
    if isinstance(recent, list):
        for item in recent[-16:]:
            if isinstance(item, dict):
                fields.append(item.get("text"))
    return " ".join(str(v) for v in fields if v).lower()


def filter_and_sort_agents(
    agents: list[dict[str, Any]],
    *,
    queries: list[str] = (),
    agent_id: str | None = None,
    status: str | None = None,
    include_self: bool = False,
    self_name: str = "jarvis",
) -> list[dict[str, Any]]:
    tokens = [t.strip().lower() for q in queries for t in q.split() if t.strip()]
    id_query = (agent_id or "").strip().lower()
    status_query = (status or "").strip().lower()
    exclude_name = (self_name or "jarvis").strip().lower()

    filtered: list[dict[str, Any]] = []
    for agent in agents:
        if not include_self and str(agent.get("name") or "").strip().lower() == exclude_name:
            continue
        if status_query and str(agent.get("status") or "").strip().lower() != status_query:
            continue
        if id_query:
            aid = str(agent.get("id") or "").lower()
            pid = str(agent.get("paneId") or "").lower()
            if id_query not in {aid, pid} and not aid.startswith(id_query) and not pid.startswith(id_query):
                continue
        if tokens:
            haystack = searchable_text(agent)
            if not all(tok in haystack for tok in tokens):
                continue
        filtered.append(agent)

    def sort_key(agent: dict[str, Any]) -> tuple[int, float]:
        st = str(agent.get("status") or "unknown").lower()
        rank = STATUS_ORDER.get(st, 9)
        updated = agent.get("logUpdatedAt") or agent.get("statusSince") or 0
        try:
            updated_num = float(updated)
        except (TypeError, ValueError):
            updated_num = 0.0
        return (rank, -updated_num)

    filtered.sort(key=sort_key)
    return filtered


def format_report(
    agents: list[dict[str, Any]],
    all_other_agents: list[dict[str, Any]],
    *,
    queries: list[str] = (),
    detail: bool = False,
    prompt_chars: int | None = None,
    reply_chars: int | None = None,
    recent_count: int = 6,
    now_ms: int | None = None,
) -> str:
    now = int(time.time() * 1000) if now_ms is None else now_ms
    if not agents:
        if queries:
            qtext = " ".join(queries)
            lines = [f"일치하는 열린 세션이 없습니다 (검색어: {qtext})."]
            if all_other_agents:
                names = ", ".join(session_label(a) for a in all_other_agents[:10])
                lines.append(f"현재 열린 다른 세션({len(all_other_agents)}개): {names}")
            return "\n".join(lines)
        return "현재 열려 있는 다른 세션이 없습니다."

    p_limit = prompt_chars if prompt_chars is not None else (600 if detail else 160)
    r_limit = reply_chars if reply_chars is not None else (1200 if detail else 240)

    blocks: list[str] = []
    for agent in agents:
        st = str(agent.get("status") or "unknown").lower()
        st_ko = STATUS_LABELS.get(st, st)
        meta: list[str] = []
        vendor = str(agent.get("vendor") or "").strip()
        if vendor:
            meta.append(vendor)
        aid = str(agent.get("id") or "").strip()
        if aid:
            meta.append(f"id={aid}")
        branch = str(agent.get("branch") or "").strip()
        if branch:
            meta.append(f"branch={branch}")
        age = format_age(agent.get("logUpdatedAt") or agent.get("statusSince"), now)
        if age:
            meta.append(age)

        lines = [f"[{st_ko}] {session_label(agent)} ({', '.join(meta)})"]
        if detail:
            cwd = str(agent.get("cwd") or "").strip()
            if cwd:
                lines.append(f"  경로: {cwd}")
        wait = pending_summary(agent, max_chars=240 if detail else 140)
        if wait:
            lines.append(f"  대기: {wait}")
        prompt = compact(agent.get("lastPrompt"), p_limit)
        if prompt:
            lines.append(f"  마지막 지시: {prompt}")
        reply = compact(agent.get("lastReply"), r_limit)
        if reply:
            lines.append(f"  마지막 응답: {reply}")
        if not prompt and not reply and not wait:
            lines.append("  기록: 아직 읽힌 지시·응답 없음")

        if detail and recent_count > 0:
            recent = agent.get("recent")
            if isinstance(recent, list) and recent:
                tail = [item for item in recent[-recent_count:] if isinstance(item, dict) and item.get("text")]
                if tail:
                    lines.append("  최근 활동:")
                    for item in tail:
                        kind = str(item.get("kind") or "")
                        tool_name = str(item.get("name") or "").strip()
                        tag = f"{kind}:{tool_name}" if tool_name else kind
                        text = compact(str(item.get("text") or ""), 160)
                        lines.append(f"    - [{tag}] {text}")
        blocks.append("\n".join(lines))

    return "\n\n".join(blocks)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Agent World 스냅샷에서 다른 세션들의 최근 지시와 결과를 조회합니다.",
    )
    parser.add_argument("query", nargs="*", help="저장소·세션 이름·브랜치·내용 키워드(공백으로 여러 개 AND 검색)")
    parser.add_argument("--id", dest="agent_id", help="특정 세션 id 또는 paneId")
    parser.add_argument("--status", choices=["blocked", "working", "done", "idle"], help="상태 필터")
    parser.add_argument("--detail", action="store_true", help="마지막 지시·응답과 최근 활동을 길게 출력")
    parser.add_argument("--brief", action="store_true", help="검색 결과가 적어도 요약 형식으로 출력")
    parser.add_argument("--include-self", action="store_true", help="상주 자비스 자기 세션도 포함")
    parser.add_argument(
        "--self-name",
        default=os.environ.get("JARVIS_SESSION_NAME", "jarvis"),
        help="제외할 상주 자비스 세션 이름 (기본: JARVIS_SESSION_NAME 또는 jarvis)",
    )
    parser.add_argument("--prompt-chars", type=int, default=None, help="마지막 지시 최대 글자 수")
    parser.add_argument("--reply-chars", type=int, default=None, help="마지막 응답 최대 글자 수")
    parser.add_argument("--recent", type=int, default=6, help="상세 모드에서 표시할 최근 활동 수")
    parser.add_argument("--json", action="store_true", dest="as_json", help="필터된 세션 JSON 출력")
    parser.add_argument("--url", help="Agent World 기본 URL 직접 지정")
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    try:
        base_url, key = resolve_connection(args.url)
        snapshot = fetch_snapshot(base_url, key)
    except RuntimeError as exc:
        print(f"오류: {exc}", file=sys.stderr)
        return 1

    raw_agents = snapshot.get("agents")
    agents_list = [a for a in raw_agents if isinstance(a, dict)] if isinstance(raw_agents, list) else []
    all_others = filter_and_sort_agents(agents_list, include_self=args.include_self, self_name=args.self_name)
    matched = filter_and_sort_agents(
        agents_list,
        queries=args.query,
        agent_id=args.agent_id,
        status=args.status,
        include_self=args.include_self,
        self_name=args.self_name,
    )

    if args.as_json:
        print(json.dumps(matched, ensure_ascii=False, indent=2))
        return 0

    auto_detail = not args.brief and (args.detail or bool(args.agent_id) or (bool(args.query) and len(matched) <= 2))
    print(
        format_report(
            matched,
            all_others,
            queries=args.query,
            detail=auto_detail,
            prompt_chars=args.prompt_chars,
            reply_chars=args.reply_chars,
            recent_count=args.recent,
        )
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
