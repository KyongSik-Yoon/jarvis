package com.ksyoon.jarvis

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-12-07 에 PC 의 자비스 세션에 프롬프트 두 번을 보내며 받은 이벤트 스트림의 흐름을 그대로 옮겼다
 * (상태·마지막 지시·마지막 답·로그 시각). 최근 활동은 턴이 끝난 뒤의 스냅샷에서 본 모양이다.
 */
class TurnTest {
    private val first = "이 폴더에 어떤 파일이 있는지 확인해서 알려줘"
    private val second = "방금 한 말을 한 문장으로 다시 말해줘"
    private val reply1 = "이 폴더에는 자비스 세션 규칙을 적은 클로드 엠디 파일 하나만 있어요."
    private val reply2 = "이 폴더에는 아직 커밋되지 않은 자비스 규칙 파일, 클로드 엠디 하나만 있어요."

    private val turn1 = listOf(Act("user", first), Act("tool", "List files in the current folder"), Act("text", reply1))
    private val turn2 = turn1 + listOf(Act("user", second), Act("text", reply2))

    private fun view(status: String, prompt: String?, reply: String?, log: Double?, recent: List<Act> = emptyList(), pending: String? = null) =
        SessionView("wDF:p1", status, prompt, reply, log, recent, pending)

    @Test
    fun firstTurnEndsWhenTheSessionIsDoneAndItsLogMoved() {
        val base = Baseline(first, null)
        assertEquals(Outcome.Waiting, Turn.judge(base, view("idle", null, null, null)))
        assertEquals(Outcome.Waiting, Turn.judge(base, view("working", null, null, null)))
        assertEquals(Outcome.Waiting, Turn.judge(base, view("working", first, null, 742765.7, turn1.take(1))))
        assertEquals(Outcome.Waiting, Turn.judge(base, view("working", first, reply1, 747879.7, turn1)))
        assertEquals(Outcome.Reply(reply1), Turn.judge(base, view("done", first, reply1, 748921.7, turn1)))
    }

    @Test
    fun theIdleBlipWhenAPromptLandsDoesNotSpeakThePreviousReply() {
        // 두 번째 프롬프트가 닿는 순간: 직전 턴이 "봤음"이 되며 idle 이 오고, 마지막 답은 아직 첫 턴의 것이다.
        val base = Baseline(second, 748921.7)
        assertEquals(Outcome.Waiting, Turn.judge(base, view("idle", first, reply1, 748921.7, turn1)))
        assertEquals(Outcome.Waiting, Turn.judge(base, view("working", second, reply1, 756321.7, turn2.take(4))))
        assertEquals(Outcome.Waiting, Turn.judge(base, view("working", second, reply2, 757610.7, turn2)))
        assertEquals(Outcome.Reply(reply2), Turn.judge(base, view("done", second, reply2, 757969.7, turn2)))
    }

    @Test
    fun aTabBeingWatchedOnThePcReportsIdleInsteadOfDone() {
        assertEquals(Outcome.Reply(reply2), Turn.judge(Baseline(second, 748921.7), view("idle", second, reply2, 757969.7, turn2)))
    }

    @Test
    fun sayingTheSameThingTwiceStillWaitsForTheNewTurn() {
        val base = Baseline(first, 748921.7)
        assertEquals(Outcome.Waiting, Turn.judge(base, view("idle", first, reply1, 748921.7, turn1)))
        assertEquals(Outcome.Reply("다시 답함"), Turn.judge(base, view("done", first, "다시 답함", 760000.0, turn1 + Act("user", first) + Act("text", "다시 답함"))))
    }

    @Test
    fun aPromptStillQueuedBehindAnEarlierTurnKeepsWaiting() {
        // 앞 턴이 끝나 done 이 와도 마지막 지시는 아직 앞의 것이다.
        assertEquals(Outcome.Waiting, Turn.judge(Baseline(second, 742765.7), view("done", first, reply1, 748921.7, turn1)))
    }

    @Test
    fun aTurnThatEndsWithoutTextIsNotMistakenForTheOldReply() {
        val recent = turn1 + listOf(Act("user", second), Act("tool", "Bash"))
        assertEquals(Outcome.Unsettled(null), Turn.judge(Baseline(second, 748921.7), view("done", second, reply1, 757969.7, recent)))
    }

    @Test
    fun aTurnWhoseLogEndsInAToolIsHeldBackInCaseTheLastWordsAreStillComing() {
        // "확인하겠습니다" 뒤에 도구를 쓰고 끝난 것처럼 보인다 — 상태가 로그보다 먼저 왔으면 마지막 글이 아직 안 온 것이다.
        val recent = turn1 + listOf(Act("user", second), Act("text", "확인하겠습니다."), Act("tool", "Bash"))
        assertEquals(Outcome.Unsettled("확인하겠습니다."), Turn.judge(Baseline(second, 748921.7), view("done", second, "확인하겠습니다.", 757969.7, recent)))
    }

    @Test
    fun blockedAndGoneAreReported() {
        val base = Baseline(second, 748921.7)
        assertEquals(Outcome.NeedsInput("어느 브랜치에 할까요?"), Turn.judge(base, view("blocked", second, reply1, 757000.0, turn2.take(4), "어느 브랜치에 할까요?")))
        assertEquals(Outcome.Gone, Turn.judge(base, null))
    }

    @Test
    fun promptsAreComparedTheWayAgentWorldComparesThem() {
        assertTrue(Turn.samePrompt("첫 줄 둘째 줄", "첫 줄\n둘째 줄"))
        val long = "가나다라마바사아자차카타파하".repeat(5)
        assertTrue(Turn.samePrompt(long.take(50) + "…", long))
        assertTrue(!Turn.samePrompt(first, second))
        assertTrue(!Turn.samePrompt(null, first))
    }

    @Test
    fun picksTheSessionByNameAndRefusesToGuess() {
        fun agent(id: String, name: String?, vendor: String = "claude", log: Double = 0.0) = JSONObject()
            .put("id", id)
            .put("vendor", vendor)
            .put("workspaceLabel", "ws")
            .put("status", "idle")
            .put("logUpdatedAt", log)
            .apply { if (name != null) put("name", name) }
        val jarvis = agent("wDF:p1", "jarvis", vendor = "claude", log = 100.0)
        val agy = agent("wE1:p1", "jarvis-agy", vendor = "agy", log = 200.0)
        val codex = agent("wE2:p1", "jarvis-codex", vendor = "codex", log = 150.0)
        val worker = agent("a", "claude-1", vendor = "claude", log = 300.0)

        assertEquals(Turn.Pick.Found(jarvis), Turn.pick(listOf(worker, jarvis, agent("b", null))))
        assertEquals(Turn.Pick.Found(agy), Turn.pick(listOf(worker, jarvis, agy, codex), "jarvis-agy"))
        assertEquals(Turn.Pick.Found(codex), Turn.pick(listOf(worker, jarvis, agy, codex), "  jarvis-codex  "))
        assertEquals(Turn.Pick.Found(jarvis), Turn.pick(listOf(worker, jarvis), "   "))
        assertEquals(Turn.Pick.None, Turn.pick(listOf(worker)))
        assertEquals(Turn.Pick.Many(2), Turn.pick(listOf(jarvis, agent("c", "jarvis"))))

        // 후보 목록은 현재 선택 세션 → jarvis 접두사(최근 갱신순) → 기타 세션 순으로 정렬하고 중복 개수를 집계한다.
        val cands = Turn.candidates(
            listOf(worker, jarvis, agy, codex, agent("d", "jarvis-agy", vendor = "agy", log = 50.0), agent("b", null)),
            currentTarget = "jarvis-codex",
        )
        assertEquals(listOf("jarvis-codex", "jarvis-agy", "jarvis", "claude-1"), cands.map { it.name })
        assertEquals(2, cands.first { it.name == "jarvis-agy" }.count)
        assertEquals("codex", cands.first().vendor)
    }

    private fun agentJson(id: String, status: String, prompt: String, reply: String?, log: Double, recent: List<Act>) = JSONObject()
        .put("id", id).put("name", "jarvis").put("status", status).put("lastPrompt", prompt).put("logUpdatedAt", log)
        .put("recent", org.json.JSONArray(recent.map { JSONObject().put("kind", it.kind).put("text", it.text) }))
        .apply { if (reply != null) put("lastReply", reply) }

    private fun frame(order: List<String>, vararg agents: JSONObject) =
        JSONObject().put("order", org.json.JSONArray(order)).put("agents", org.json.JSONArray(agents.toList()))

    @Test
    fun followsPatchesThatOnlyCarryChangedSessions() {
        val f = Follower(Baseline(second, 748921.7), "wDF:p1", 3_000)
        val other = JSONObject().put("id", "w1:p1").put("status", "working")
        // 스냅샷이 오기 전에는 세션이 없다고 단정하지 않는다.
        assertEquals(null, f.feed("keepalive", JSONObject(), 0))
        assertEquals(null, f.feed("snapshot", frame(listOf("w1:p1", "wDF:p1"), other, agentJson("wDF:p1", "idle", first, reply1, 748921.7, turn1)), 10))
        assertEquals(null, f.feed("patch", frame(listOf("w1:p1", "wDF:p1"), other), 20))
        assertEquals(null, f.feed("patch", frame(listOf("w1:p1", "wDF:p1"), agentJson("wDF:p1", "working", second, reply1, 756321.7, turn2.take(4))), 30))
        assertEquals(null, f.feed("keepalive", JSONObject(), 40))
        assertEquals(Outcome.Reply(reply2), f.feed("patch", frame(listOf("w1:p1", "wDF:p1"), agentJson("wDF:p1", "done", second, reply2, 757969.7, turn2)), 50))
        assertEquals(3, f.frames - 1)
    }

    @Test
    fun aReconnectStartsFromTheNextFullSnapshot() {
        val f = Follower(Baseline(second, 748921.7), "wDF:p1", 3_000)
        assertEquals(null, f.feed("snapshot", frame(listOf("wDF:p1"), agentJson("wDF:p1", "working", second, reply1, 756321.7, turn2.take(4))), 0))
        f.reconnected()
        assertEquals(null, f.feed("keepalive", JSONObject(), 10))
        assertEquals(Outcome.Reply(reply2), f.feed("snapshot", frame(listOf("wDF:p1"), agentJson("wDF:p1", "done", second, reply2, 757969.7, turn2)), 20))
    }

    @Test
    fun aPromptOvertakenByALaterOneMidTurnIsMergedIntoIt() {
        // 실제로 본 흐름: 첫 말로 일하는 중에 둘째 말이 줄을 섰다가 받아들여지고, 턴은 한 번만 끝난다.
        val old = Follower(Baseline(first, 631944.0), "wDF:p1", 3_000)
        val new = Follower(Baseline(second, 682230.0), "wDF:p1", 3_000)
        val working1 = agentJson("wDF:p1", "working", first, reply1, 682230.0, listOf(Act("user", first), Act("tool", "Bash")))
        val working2 = agentJson("wDF:p1", "working", second, reply1, 697383.0, listOf(Act("user", first), Act("tool", "Bash"), Act("user", second)))
        val done = agentJson("wDF:p1", "done", second, reply2, 716711.0, turn2)
        assertEquals(null, old.feed("snapshot", frame(listOf("wDF:p1"), working1), 0))
        assertEquals(null, new.feed("snapshot", frame(listOf("wDF:p1"), working1), 0))
        assertEquals(Outcome.Superseded, old.feed("patch", frame(listOf("wDF:p1"), working2), 10))
        assertEquals(null, new.feed("patch", frame(listOf("wDF:p1"), working2), 10))
        assertEquals(Outcome.Reply(reply2), new.feed("patch", frame(listOf("wDF:p1"), done), 20))
    }

    @Test
    fun aPromptThatHasNotLandedYetIsNotMistakenForOvertaken() {
        // 보낸 말이 닿기 전에는 마지막 지시가 앞의 것이다 — 그것만으로 밀려났다고 보지 않는다.
        val f = Follower(Baseline(second, 748921.7), "wDF:p1", 3_000)
        assertEquals(null, f.feed("snapshot", frame(listOf("wDF:p1"), agentJson("wDF:p1", "idle", first, reply1, 748921.7, turn1)), 0))
        assertEquals(null, f.feed("patch", frame(listOf("wDF:p1"), agentJson("wDF:p1", "working", second, reply1, 756321.7, turn2.take(4))), 10))
        assertEquals(Outcome.Reply(reply2), f.feed("patch", frame(listOf("wDF:p1"), agentJson("wDF:p1", "done", second, reply2, 757969.7, turn2)), 20))
    }

    @Test
    fun aSessionThatLeavesTheOrderIsGone() {
        val f = Follower(Baseline(second, 748921.7), "wDF:p1", 3_000)
        assertEquals(null, f.feed("snapshot", frame(listOf("wDF:p1"), agentJson("wDF:p1", "working", second, reply1, 756321.7, turn2.take(4))), 0))
        assertEquals(Outcome.Gone, f.feed("patch", frame(listOf("w1:p1")), 10))
        assertEquals(Outcome.Gone, Follower(Baseline(second, null), "wDF:p1", 3_000).feed("snapshot", frame(listOf("w1:p1")), 0))
    }

    @Test
    fun aTurnWithoutTextIsOnlyBelievedAfterTheLogHadTimeToCatchUp() {
        val f = Follower(Baseline(second, 748921.7), "wDF:p1", 3_000)
        val noText = agentJson("wDF:p1", "done", second, reply1, 757000.0, turn2.take(4))
        assertEquals(null, f.feed("snapshot", frame(listOf("wDF:p1"), noText), 1_000))
        assertEquals(null, f.feed("keepalive", JSONObject(), 2_000))
        assertEquals(null, f.feed("keepalive", JSONObject(), 3_999))
        // 그사이 로그가 따라와 글이 생기면 그 글을 낸다.
        val g = Follower(Baseline(second, 748921.7), "wDF:p1", 3_000)
        assertEquals(null, g.feed("snapshot", frame(listOf("wDF:p1"), noText), 1_000))
        assertEquals(Outcome.Reply(reply2), g.feed("patch", frame(listOf("wDF:p1"), agentJson("wDF:p1", "done", second, reply2, 757969.7, turn2)), 2_000))
        assertEquals(Outcome.NoText, f.feed("keepalive", JSONObject(), 4_000))
        // 이 턴에서 쓴 글이 있었는데 그 뒤로 더 오지 않으면 그 글을 낸다.
        val h = Follower(Baseline(second, 748921.7), "wDF:p1", 3_000)
        val midText = agentJson("wDF:p1", "done", second, "확인하겠습니다.", 757000.0, turn2.take(4) + Act("text", "확인하겠습니다.") + Act("tool", "Bash"))
        assertEquals(null, h.feed("snapshot", frame(listOf("wDF:p1"), midText), 1_000))
        assertEquals(Outcome.Reply("확인하겠습니다."), h.feed("keepalive", JSONObject(), 4_000))
    }

    @Test
    fun readsASessionOutOfASnapshot() {
        val agent = JSONObject(
            """{"id":"wDF:p1","name":"jarvis","status":"blocked","lastPrompt":"배포해줘","logUpdatedAt":1796615757969.789,
               "recent":[{"kind":"user","name":"","text":"배포해줘","at":""},{"kind":"tool","name":"AskUserQuestion","text":"","at":""}],
               "pending":{"tool":"AskUserQuestion","detail":"질문","asksUser":true,"questions":[{"question":"어느 서버에 할까요?","options":[]}]}}""",
        )
        val v = SessionView.from(agent)
        assertEquals("blocked", v.status)
        assertEquals(null, v.lastReply)
        assertEquals(1796615757969.789, v.logUpdatedAt!!, 0.0)
        assertEquals(listOf(Act("user", "배포해줘"), Act("tool", "")), v.recent)
        assertEquals("어느 서버에 할까요?", v.pending)
        assertEquals("Bash: rm -rf x", SessionView.from(JSONObject("""{"id":"p","status":"blocked","pending":{"tool":"Bash","detail":"Bash: rm -rf x"}}""")).pending)
        // Antigravity(agy) 는 pending 대신 ask 카드에 질문을 싣는다.
        val agyAsk = JSONObject(
            """{"id":"wE1:p1","name":"jarvis-agy","vendor":"agy","status":"blocked",
               "ask":{"card":1,"questions":[{"question":"코덱스로 전환할까요?","options":[]}]}}""",
        )
        assertEquals("코덱스로 전환할까요?", SessionView.from(agyAsk).pending)
    }

    @Test
    fun samePromptMatchesTwinPrefixAndInlineOptionsWithoutAffectingNormalPrompts() {
        val body = "빌드 상태 확인해서 짧게 알려줘"
        // 보낸 말에 /twin + 옵션이 있고 로그에는 본문만 남은 경우
        assertTrue(Turn.samePrompt(body, "/twin -t low $body"))
        assertTrue(Turn.samePrompt(body, "/twin --thinking high $body"))
        assertTrue(Turn.samePrompt(body, "/twin --thinking=medium -m gemini-2.5-pro --wait 30 --temp --no-agent -c conv-123 -d mac $body"))
        assertTrue(Turn.samePrompt(body, "/twin --model=pro --conv=c1 --device=d1 --wait=30 $body"))
        // agent-world 가 /twin 만 먼저 떼고 옵션(-t low, --wait 30 등)이 로그 앞부분에 남아 있는 경우
        assertTrue(Turn.samePrompt("-t low $body", "/twin -t low $body"))
        assertTrue(Turn.samePrompt("--wait 30 -t high $body", "/twin --wait 30 -t high $body"))
        // 로그에 /twin 이 남고 옵션만 빠진 경우
        assertTrue(Turn.samePrompt("/twin $body", "/twin -t low $body"))
        // 양쪽 동일하거나 말줄임(…)이 붙은 긴 프롬프트
        val longBody = "가나다라마바사아자차카타파하".repeat(5)
        assertTrue(Turn.samePrompt(longBody.take(50) + "…", "/twin -t low $longBody"))
        // 본문이 다르면 일치하지 않는다.
        assertTrue(!Turn.samePrompt("다른 질문입니다", "/twin -t low $body"))
        assertTrue(!Turn.samePrompt(body, "/twin -t low"))
        // 일반 비-twin 프롬프트가 우연히 -t 등으로 시작해도 오매칭되지 않는다.
        assertTrue(!Turn.samePrompt("-t low $body", body))
        assertTrue(!Turn.samePrompt(body, "-t low $body"))
        assertTrue(Turn.samePrompt("-t low $body", "-t low $body"))
        assertTrue(!Turn.samePrompt("다른 말", body))
    }

    @Test
    fun formatTwinPromptWrapsPlainPromptsAndLeavesCommandsUntouched() {
        assertEquals("/twin -t low 지금 날씨 어때", Turn.formatTwinPrompt("지금 날씨 어때", "low"))
        assertEquals("/twin -t medium 지금 날씨 어때", Turn.formatTwinPrompt("지금 날씨 어때", "medium"))
        assertEquals("/twin -t high 지금 날씨 어때", Turn.formatTwinPrompt("지금 날씨 어때", "high"))
        assertEquals("/twin 지금 날씨 어때", Turn.formatTwinPrompt("지금 날씨 어때", "default"))
        assertEquals("/twin 지금 날씨 어때", Turn.formatTwinPrompt("지금 날씨 어때", ""))
        assertEquals("/twin 지금 날씨 어때", Turn.formatTwinPrompt("지금 날씨 어때", null))
        assertEquals("/twin 이미 감싼 말", Turn.formatTwinPrompt("/twin 이미 감싼 말", "low"))
        assertEquals("/help", Turn.formatTwinPrompt("/help", "medium"))
        assertEquals("!git status", Turn.formatTwinPrompt("!git status", "high"))
    }

    @Test
    fun targetCandidatesPreserveTwinFlag() {
        val twinAgy = JSONObject()
            .put("id", "wT1:p1")
            .put("name", "jarvis-twin")
            .put("vendor", "agy")
            .put("workspaceLabel", "jarvis")
            .put("status", "idle")
            .put("twin", true)
            .put("logUpdatedAt", 200.0)
        val normalAgy = JSONObject()
            .put("id", "wN1:p1")
            .put("name", "jarvis-agy")
            .put("vendor", "agy")
            .put("workspaceLabel", "jarvis")
            .put("status", "idle")
            .put("logUpdatedAt", 100.0)

        val cands = Turn.candidates(listOf(normalAgy, twinAgy), currentTarget = "jarvis-twin")
        assertEquals(true, cands.first { it.name == "jarvis-twin" }.twin)
        assertEquals(false, cands.first { it.name == "jarvis-agy" }.twin)
    }

    @Test
    fun stalePreviousReplyIsNotReturnedForANewPrompt() {
        val oldRecent = listOf(
            Act("user", first, "2026-12-14T00:51:00.000Z"),
            Act("text", reply1, "2026-12-14T00:52:00.000Z"),
        )
        val beforeSend = view("idle", first, reply1, 748921.7, oldRecent)
        val base = Baseline.from(second, beforeSend)

        // 1) last-prompt 나 로그 갱신으로 logUpdatedAt·lastPrompt 가 먼저 바뀌었지만 recent/lastReply 는 09:52 그대로인 순간:
        //    직전 09:52 응답을 반환하지 않고 Waiting 으로 기다려야 한다.
        assertEquals(
            Outcome.Waiting,
            Turn.judge(base, view("idle", second, reply1, 760000.0, oldRecent)),
        )
        assertEquals(
            Outcome.Waiting,
            Turn.judge(base, view("done", second, reply1, 760000.0, oldRecent)),
        )

        // 2) at 타임스탬프가 없더라도 previousReply·previousRecent 가 동일하면 묵은 응답으로 걸러야 한다.
        val noAtOld = listOf(Act("user", first), Act("text", reply1))
        val baseNoAt = Baseline.from(first, view("idle", first, reply1, 748921.7, noAtOld))
        assertEquals(
            Outcome.Waiting,
            Turn.judge(baseNoAt, view("idle", first, reply1, 760000.0, noAtOld)),
        )

        // 3) 새 프롬프트가 recent 에 기록되고 도구만 실행한 채 글 없이 끝난 경우: 09:52 응답이 아니라 Unsettled(null) -> NoText.
        val toolOnlyNew = oldRecent + listOf(
            Act("user", second, "2026-12-14T06:20:00.000Z"),
            Act("tool", "Bash", "2026-12-14T06:20:05.000Z"),
        )
        assertEquals(
            Outcome.Unsettled(null),
            Turn.judge(base, view("done", second, reply1, 760500.0, toolOnlyNew)),
        )

        // 4) 새 턴에서 실제로 같은 문구의 응답을 새로 작성하면(새 timestamp + 새 user 뒤 text) 정상 반환한다.
        val freshSameText = oldRecent + listOf(
            Act("user", second, "2026-12-14T06:20:00.000Z"),
            Act("text", reply1, "2026-12-14T06:20:10.000Z"),
        )
        assertEquals(
            Outcome.Reply(reply1),
            Turn.judge(base, view("done", second, reply1, 761000.0, freshSameText)),
        )
    }

    @Test
    fun autoCompactionMidTurnKeepsWaitingInsteadOfSpeakingPreviousReply() {
        val base = Baseline(second, 748921.7, previousReply = reply1)
        val compactedRecent = listOf(
            Act("user", second, "2026-12-14T06:20:00.000Z"),
            Act("compact", "", "2026-12-14T06:20:05.000Z"),
        )
        val summarizedJson = agentJson("wDF:p1", "idle", second, reply1, 760500.0, compactedRecent).put("summarized", true)
        assertEquals(Outcome.Waiting, Turn.judge(base, SessionView.from(summarizedJson)))
        assertEquals(Outcome.Waiting, Turn.judge(base, view("done", second, reply1, 760500.0, compactedRecent)))

        // 컴팩션 이후 실제 응답이 나오면 정상적으로 Reply 를 반환한다.
        val afterCompact = compactedRecent + Act("text", reply2, "2026-12-14T06:20:15.000Z")
        val doneJson = agentJson("wDF:p1", "done", second, reply2, 761000.0, afterCompact)
        assertEquals(Outcome.Reply(reply2), Turn.judge(base, SessionView.from(doneJson)))
    }
}
