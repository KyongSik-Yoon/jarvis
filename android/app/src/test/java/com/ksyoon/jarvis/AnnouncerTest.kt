package com.ksyoon.jarvis

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 상태가 바뀌는 순서는 2026-12-07 에 실제 스트림에서 본 것들이다(idle→working→done→idle, done→idle, working→idle). */
class AnnouncerTest {
    private fun agent(id: String, status: String, name: String = "claude-1", where: String = "agent-world") =
        JSONObject().put("id", id).put("status", status).put("name", name).put("workspaceLabel", where)

    private fun snapshot(vararg agents: JSONObject) = JSONObject().put("agents", JSONArray(agents.toList()))

    private fun patch(order: List<String>, vararg agents: JSONObject) =
        JSONObject().put("order", JSONArray(order)).put("agents", JSONArray(agents.toList()))

    private fun kinds(notices: List<Notice>) = notices.map { "${it.id} ${it.kind}" }

    @Test
    fun theFirstSnapshotAnnouncesNothing() {
        val a = Announcer()
        assertEquals(emptyList<Notice>(), a.feed("snapshot", snapshot(agent("a", "done"), agent("b", "blocked"), agent("c", "working"))))
    }

    @Test
    fun aSessionThatFinishesOrBlocksIsAnnouncedOnce() {
        val a = Announcer()
        val order = listOf("a", "b")
        a.feed("snapshot", snapshot(agent("a", "idle"), agent("b", "working")))
        assertEquals(emptyList<String>(), kinds(a.feed("patch", patch(order, agent("a", "working")))))
        assertEquals(listOf("a DONE"), kinds(a.feed("patch", patch(order, agent("a", "done")))))
        // 확인함: done → idle 은 새 소식이 아니다.
        assertEquals(emptyList<String>(), kinds(a.feed("patch", patch(order, agent("a", "idle")))))
        assertEquals(listOf("b BLOCKED"), kinds(a.feed("patch", patch(order, agent("b", "blocked")))))
        // 답을 받아 다시 일하다 끝난다.
        assertEquals(emptyList<String>(), kinds(a.feed("patch", patch(order, agent("b", "working")))))
        assertEquals(listOf("b DONE"), kinds(a.feed("patch", patch(order, agent("b", "done")))))
    }

    @Test
    fun aTabLeftOpenOnThePcFinishesStraightToIdle() {
        val a = Announcer()
        a.feed("snapshot", snapshot(agent("a", "working"), agent("b", "blocked")))
        assertEquals(listOf("a DONE"), kinds(a.feed("patch", patch(listOf("a", "b"), agent("a", "idle")))))
        // 일하다 끝난 것이 아니면(질문을 닫았다) 끝났다고 하지 않는다.
        assertEquals(emptyList<String>(), kinds(a.feed("patch", patch(listOf("a", "b"), agent("b", "idle")))))
    }

    @Test
    fun newSessionsAndCompactionsAreNotAnnounced() {
        val a = Announcer()
        a.feed("snapshot", snapshot(agent("a", "working"), agent("b", "working"), agent("c", "working")))
        assertEquals(emptyList<String>(), kinds(a.feed("patch", patch(listOf("a", "b", "c", "n"), agent("n", "done")))))
        assertEquals(emptyList<String>(), kinds(a.feed("patch", patch(listOf("a", "b", "c", "n"), agent("a", "done").put("compacted", true)))))
        // 이미 확인된 세션이나 PC 탭이 열린 세션의 자동 컴팩션: compacted 없이 summarized=true 와 working -> idle 로 온다.
        assertEquals(
            emptyList<String>(),
            kinds(
                a.feed(
                    "patch",
                    patch(
                        listOf("a", "b", "c", "n"),
                        agent("b", "idle", name = "jarvis", where = "jarvis-resident")
                            .put("summarized", true)
                            .put("lastReply", "직전 응답입니다."),
                    ),
                ),
            ),
        )
        // Claude compact_boundary 직후 summarized 가 채워지기 전이라도 recent 끝이 compact 면 알리지 않는다.
        assertEquals(
            emptyList<String>(),
            kinds(
                a.feed(
                    "patch",
                    patch(
                        listOf("a", "b", "c", "n"),
                        agent("c", "idle")
                            .put("lastReply", "직전 응답입니다.")
                            .put(
                                "recent",
                                JSONArray()
                                    .put(JSONObject().put("kind", "text").put("text", "직전 응답입니다."))
                                    .put(JSONObject().put("kind", "compact").put("text", "")),
                            ),
                    ),
                ),
            ),
        )
    }

    @Test
    fun staleReplyAfterPcRestartOrReconnectIsNotReannounced() {
        val a = Announcer()
        val oldReply = "그대로 저장하라는 말씀으로 알아들었습니다."
        val oldAt = "2026-12-17T04:08:48.000Z"
        val oldRecent = JSONArray().put(JSONObject().put("kind", "text").put("text", oldReply).put("at", oldAt))

        // PC 재시작 전: 이미 확인되어 idle 인 세션(13:08:48 응답).
        a.feed(
            "snapshot",
            snapshot(
                agent("wDF:p2", "idle", name = "jarvis", where = "jarvis-resident")
                    .put("lastReply", oldReply)
                    .put("logUpdatedAt", 1797480528000.0)
                    .put("recent", oldRecent),
            ),
        )

        // PC 재시작 후 재연결 스냅샷: herdr seq 초기화로 done 이 다시 왔지만 lastReply·lastTextAt 은 13:08:48 그대로.
        assertEquals(
            emptyList<String>(),
            kinds(
                a.feed(
                    "snapshot",
                    snapshot(
                        agent("wDF:p2", "done", name = "jarvis", where = "jarvis-resident")
                            .put("lastReply", oldReply)
                            .put("logUpdatedAt", 1797490000000.0)
                            .put("recent", oldRecent),
                    ),
                ),
            ),
        )

        // 재시작 중 working → done 을 거쳐도 마지막 text 시각과 응답이 그대로면 알리지 않는다.
        a.feed(
            "patch",
            patch(
                listOf("wDF:p2"),
                agent("wDF:p2", "working", name = "jarvis", where = "jarvis-resident")
                    .put("lastReply", oldReply)
                    .put("logUpdatedAt", 1797490000000.0)
                    .put("recent", oldRecent),
            ),
        )
        assertEquals(
            emptyList<String>(),
            kinds(
                a.feed(
                    "patch",
                    patch(
                        listOf("wDF:p2"),
                        agent("wDF:p2", "done", name = "jarvis", where = "jarvis-resident")
                            .put("lastReply", oldReply)
                            .put("logUpdatedAt", 1797490000000.0)
                            .put("recent", oldRecent),
                    ),
                ),
            ),
        )

        // 이후 실제 새 턴에서 같은 문구라도 새 시각으로 응답하면 정상적으로 알린다.
        val newAt = "2026-12-17T06:50:00.000Z"
        val newRecent = JSONArray().put(JSONObject().put("kind", "text").put("text", oldReply).put("at", newAt))
        a.feed(
            "patch",
            patch(
                listOf("wDF:p2"),
                agent("wDF:p2", "working", name = "jarvis", where = "jarvis-resident")
                    .put("lastReply", oldReply)
                    .put("logUpdatedAt", 1797490100000.0)
                    .put("recent", oldRecent),
            ),
        )
        assertEquals(
            listOf("wDF:p2 DONE"),
            kinds(
                a.feed(
                    "patch",
                    patch(
                        listOf("wDF:p2"),
                        agent("wDF:p2", "done", name = "jarvis", where = "jarvis-resident")
                            .put("lastReply", oldReply)
                            .put("logUpdatedAt", 1797490200000.0)
                            .put("recent", newRecent),
                    ),
                ),
            ),
        )
    }

    @Test
    fun replyLoggedDuringWorkingStillAnnouncesWhenSettlingToDoneOrIdle() {
        val a = Announcer()
        val prevReply = "이전 턴 응답입니다."
        val prevAt = "2026-12-17T04:00:00.000Z"
        val midReply = "잠시만 확인해 보겠습니다."
        val midAt = "2026-12-17T04:10:00.000Z"
        val finalReply = "수정을 마쳤고 테스트까지 통과했습니다."
        val finalAt = "2026-12-17T04:10:05.000Z"

        fun recentOf(text: String, at: String) =
            JSONArray().put(JSONObject().put("kind", "text").put("text", text).put("at", at))

        // 초기 스냅샷: 직전 턴이 idle 상태로 확정되어 있음.
        a.feed(
            "snapshot",
            snapshot(
                agent("a", "idle").put("lastReply", prevReply).put("logUpdatedAt", 1000.0).put("recent", recentOf(prevReply, prevAt)),
                agent("b", "idle").put("lastReply", prevReply).put("logUpdatedAt", 1000.0).put("recent", recentOf(prevReply, prevAt)),
                agent("c", "idle").put("lastReply", prevReply).put("logUpdatedAt", 1000.0).put("recent", recentOf(prevReply, prevAt)),
            ),
        )
        val order = listOf("a", "b", "c")

        // 1) working 중 중간 텍스트 → 최종 텍스트가 먼저 도착한 뒤, 같은 값으로 done 패치가 이어지는 경우 (AGY 실제 흐름).
        assertEquals(
            emptyList<String>(),
            kinds(a.feed("patch", patch(order, agent("a", "working").put("lastReply", midReply).put("logUpdatedAt", 2000.0).put("recent", recentOf(midReply, midAt))))),
        )
        assertEquals(
            emptyList<String>(),
            kinds(a.feed("patch", patch(order, agent("a", "working").put("lastReply", finalReply).put("logUpdatedAt", 2100.0).put("recent", recentOf(finalReply, finalAt))))),
        )
        assertEquals(
            listOf("a DONE"),
            kinds(a.feed("patch", patch(order, agent("a", "done").put("lastReply", finalReply).put("logUpdatedAt", 2100.0).put("recent", recentOf(finalReply, finalAt))))),
        )

        // 2) PC 탭이 열려 있어 working → idle 로 바로 끝나는 경우에도 working 중 선행 도착한 최종 응답이 정상 알림된다.
        assertEquals(
            emptyList<String>(),
            kinds(a.feed("patch", patch(order, agent("b", "working").put("lastReply", finalReply).put("logUpdatedAt", 2200.0).put("recent", recentOf(finalReply, finalAt))))),
        )
        assertEquals(
            listOf("b DONE"),
            kinds(a.feed("patch", patch(order, agent("b", "idle").put("lastReply", finalReply).put("logUpdatedAt", 2200.0).put("recent", recentOf(finalReply, finalAt))))),
        )

        // 3) 직전과 같은 문구라도 새 시각의 응답이 working 중 먼저 도착한 뒤 done 이 오면 정상 알림된다.
        val sameTextNewAt = "2026-12-17T04:15:00.000Z"
        assertEquals(
            emptyList<String>(),
            kinds(a.feed("patch", patch(order, agent("c", "working").put("lastReply", prevReply).put("logUpdatedAt", 2300.0).put("recent", recentOf(prevReply, sameTextNewAt))))),
        )
        assertEquals(
            listOf("c DONE"),
            kinds(a.feed("patch", patch(order, agent("c", "done").put("lastReply", prevReply).put("logUpdatedAt", 2300.0).put("recent", recentOf(prevReply, sameTextNewAt))))),
        )
    }

    @Test
    fun whatFinishedWhileDisconnectedComesOutOfTheNextSnapshot() {
        val a = Announcer()
        a.feed("snapshot", snapshot(agent("a", "working"), agent("b", "working"), agent("c", "idle"), agent("gone", "working")))
        val after = a.feed("snapshot", snapshot(agent("a", "done"), agent("b", "blocked"), agent("c", "idle")))
        assertEquals(listOf("a DONE", "b BLOCKED"), kinds(after))
        // 사라졌다 같은 id 로 다시 나타난 세션은 처음 보는 것이다.
        assertEquals(emptyList<String>(), kinds(a.feed("patch", patch(listOf("a", "b", "c", "gone"), agent("gone", "done")))))
    }

    @Test
    fun aBlockedSessionSaysWhatItWaitsFor() {
        val a = Announcer()
        a.feed("snapshot", snapshot(agent("a", "working"), agent("b", "working"), agent("j", "working", name = "jarvis", where = "jarvis-resident")))
        val asks = agent("a", "blocked").put("pending", JSONObject().put("tool", "AskUserQuestion").put("asksUser", true)
            .put("questions", JSONArray().put(JSONObject().put("question", "어느 브랜치에 올릴까요?"))))
        val permission = agent("b", "blocked").put("pending", JSONObject().put("tool", "Bash").put("detail", "rm -rf build/"))
        val spoke = agent("j", "done", name = "jarvis", where = "jarvis-resident").put("lastReply", "아까 시작한 기다리기가 끝났어요.")
        val notices = a.feed("patch", patch(listOf("a", "b", "j"), asks, permission, spoke))
        assertEquals(listOf("어느 브랜치에 올릴까요?", "Bash 실행을 허락할지 기다립니다", "아까 시작한 기다리기가 끝났어요."), notices.map { it.detail })
        assertEquals(listOf(false, false, true), notices.map { it.jarvis })
    }

    @Test
    fun AGY_ask_카드_질문과_커스텀_상주_대상_세션_이름을_정확히_인식한다() {
        var target = "jarvis-agy"
        val a = Announcer { target }
        a.feed(
            "snapshot",
            snapshot(
                agent("j1", "working", name = "jarvis-agy", where = "jarvis-resident"),
                agent("w1", "working", name = "agy-2", where = "demo-api"),
            ),
        )
        val agyAsk = agent("w1", "blocked", name = "agy-2", where = "demo-api").put(
            "ask",
            JSONObject().put("card", 1).put("questions", JSONArray().put(JSONObject().put("question", "커밋하고 푸시할까요?"))),
        )
        val residentDone = agent("j1", "done", name = "jarvis-agy", where = "jarvis-resident").put("lastReply", "확인했습니다.")
        val notices = a.feed("patch", patch(listOf("j1", "w1"), residentDone, agyAsk))
        assertEquals(listOf(true, false), notices.map { it.jarvis })
        assertEquals(listOf("확인했습니다.", "커밋하고 푸시할까요?"), notices.map { it.detail })

        // 실행 중 대상 세션 이름을 바꾸면 재시작 없이 즉시 새 이름을 상주 세션으로 판정한다.
        target = "jarvis-codex"
        a.feed("patch", patch(listOf("j1", "w1"), agent("j1", "working", name = "jarvis-agy", where = "jarvis-resident")))
        val afterSwitch = a.feed("patch", patch(listOf("j1", "w1"), agent("j1", "done", name = "jarvis-agy", where = "jarvis-resident")))
        assertEquals(listOf(false), afterSwitch.map { it.jarvis })
    }

    @Test
    fun otherSessionsRepliesAreKeptForSummaryWithoutReadingRawInPhrase() {
        val a = Announcer()
        a.feed("snapshot", snapshot(agent("a", "working")))
        val n = a.feed("patch", patch(listOf("a"), agent("a", "done").put("lastReply", "## 결과\n- 길고 기호가 많은 글"))).single()
        assertEquals("## 결과\n- 길고 기호가 많은 글", n.detail)
        // 요약이 준비되지 않은 상태에서는 원문을 그대로 읽지 않고 응답 도착 여부만 말한다.
        assertEquals("agent-world의 claude-1, 응답이 도착했습니다.", Announcer.phrase(listOf(n)))
        // 요약 문장이 준비되면 고정 완료 문구 없이 세션 이름 뒤에 바로 이어 읽는다.
        assertEquals(
            "agent-world의 claude-1, 빌드와 단위 테스트를 모두 통과했습니다.",
            Announcer.phrase(listOf(n.copy(summary = "빌드와 단위 테스트를 모두 통과했습니다."))),
        )
        assertEquals(
            "agent-world의 claude-1, 커밋하고 푸시할까요?",
            Announcer.phrase(listOf(n), summary = "커밋하고 푸시할까요?"),
        )
        // 요약 문자열이 공백만 남으면 폴백 문구로 말한다.
        assertEquals(
            "agent-world의 claude-1, 응답이 도착했습니다.",
            Announcer.phrase(listOf(n.copy(summary = "   "))),
        )
    }

    private fun done(where: String, name: String, title: String = "") = Notice("x", Notice.Kind.DONE, where, name, false, null, title)
    private fun blocked(where: String, name: String, detail: String?, title: String = "") = Notice("x", Notice.Kind.BLOCKED, where, name, false, detail, title)

    @Test
    fun phrasesNameTheSessionAndStayShort() {
        assertEquals("agent-world의 claude-3, 응답이 도착했습니다.", Announcer.phrase(listOf(done("agent-world", "claude-3"))))
        assertEquals("demo-api의 claude-1, 확인을 기다립니다. 어느 브랜치에 올릴까요?", Announcer.phrase(listOf(blocked("demo-api", "claude-1", "어느 **브랜치**에 올릴까요?"))))
        assertEquals("web-app, 응답이 도착했습니다.", Announcer.phrase(listOf(done("web-app", ""))))
        assertEquals("이름 없는 세션, 응답이 도착했습니다.", Announcer.phrase(listOf(done("", ""))))
        assertEquals(
            "세션 2개에서 응답이 왔습니다. agent-world의 claude-3. web-app의 worker-1.",
            Announcer.phrase(listOf(done("agent-world", "claude-3"), done("web-app", "worker-1"))),
        )
        assertEquals("세션 4개에서 응답이 왔습니다.", Announcer.phrase(List(4) { done("w$it", "c$it") }))
        // 확인이 필요한 것을 먼저 말한다 — 사람이 움직여야 풀린다.
        assertEquals(
            "demo-api의 claude-1, 확인을 기다립니다. agent-world의 claude-3, 응답이 도착했습니다.",
            Announcer.phrase(listOf(done("agent-world", "claude-3"), blocked("demo-api", "claude-1", null))),
        )
    }

    @Test
    fun 세션에_위쪽_타이틀이_있으면_공간과_기본이름_대신_타이틀을_읽는다() {
        assertEquals(
            "demo-api-worker, 응답이 도착했습니다.",
            Announcer.phrase(listOf(done("demo-api", "worker-5", title = "demo-api-worker"))),
        )
        assertEquals(
            "자비스 개발, 잠시 뒤 재확인해 보겠습니다.",
            Announcer.phrase(listOf(done("jarvis", "worker-1", title = "자비스 개발")), summary = "잠시 뒤 재확인해 보겠습니다."),
        )
        assertEquals(
            "호출어 대기 수정, 확인을 기다립니다. 진행할까요?",
            Announcer.phrase(listOf(blocked("jarvis", "worker-1", "진행할까요?", title = "호출어 대기 수정"))),
        )
        // 타이틀이 기본 세션 이름(worker-5)과 똑같을 때는 공간 이름을 붙여 구분한다.
        assertEquals(
            "demo-api의 worker-5, 응답이 도착했습니다.",
            Announcer.phrase(listOf(done("demo-api", "worker-5", title = "worker-5"))),
        )
        // 실제 스트림 JSON 의 title 필드가 Notice 로 실린다.
        val a = Announcer()
        a.feed("snapshot", snapshot(agent("p5", "working", name = "worker-5", where = "demo-api").put("title", "demo-api-worker")))
        val notices = a.feed("patch", patch(listOf("p5"), agent("p5", "done", name = "worker-5", where = "demo-api").put("title", "demo-api-worker")))
        assertEquals("demo-api-worker, 응답이 도착했습니다.", Announcer.phrase(notices))
    }

    @Test
    fun 보고_알림_큐는_도착_순서를_지키고_같은_세션은_마지막_알림만_남긴다() {
        val q = NoticeQueue()
        assertTrue(q.isEmpty)
        q.enqueue(
            listOf(
                Notice("s1", Notice.Kind.BLOCKED, "demo-api", "claude-1", false, "진행할까요?"),
                Notice("s2", Notice.Kind.DONE, "web-app", "worker-1", false, null),
            ),
        )
        assertEquals(2, q.size)
        // 같은 세션 s1 이 확인 대기에서 완료로 바뀌면 마지막 알림(DONE)으로 교체되고 순서는 유지된다.
        q.enqueue(Notice("s1", Notice.Kind.DONE, "demo-api", "claude-1", false, null))
        assertEquals(2, q.size)

        val first = q.poll()!!
        assertEquals("s1", first.id)
        assertEquals(Notice.Kind.DONE, first.kind)
        assertEquals("demo-api의 claude-1, 응답이 도착했습니다.", Announcer.phrase(listOf(first)))

        val second = q.poll()!!
        assertEquals("s2", second.id)
        assertEquals(Notice.Kind.DONE, second.kind)
        assertTrue(q.isEmpty)
        assertEquals(null, q.poll())

        // id 가 비어 있는 익명 알림은 서로 덮어쓰지 않고 순서대로 남긴다.
        q.enqueue(Notice("", Notice.Kind.DONE, "a", "c1", false, null))
        q.enqueue(Notice("", Notice.Kind.DONE, "b", "c2", false, null))
        assertEquals(2, q.size)
        q.clear()
        assertTrue(q.isEmpty)
    }

    @Test
    fun 세션이_working으로_돌아가거나_사라지면_보류_알림_무효화_대상에_포함되고_큐에서_제거된다() {
        val a = Announcer()
        val q = NoticeQueue()
        val order = listOf("wE0:p1", "wA1:p1", "wB2:p1")
        // 초기 스냅샷: 세 세션 모두 작업 중
        val init = a.observe(
            "snapshot",
            snapshot(
                agent("wE0:p1", "working"),
                agent("wA1:p1", "working"),
                agent("wB2:p1", "working"),
            ),
        )
        assertTrue(init.notices.isEmpty())
        assertTrue(init.invalidatedIds.isEmpty())

        // 1차 완료 + 확인 대기 발생
        val firstDone = a.observe("patch", patch(order, agent("wE0:p1", "done"), agent("wA1:p1", "done"), agent("wB2:p1", "blocked")))
        assertEquals(listOf("wE0:p1 DONE", "wA1:p1 DONE", "wB2:p1 BLOCKED"), kinds(firstDone.notices))
        assertTrue(firstDone.invalidatedIds.isEmpty())
        q.enqueue(firstDone.notices)
        assertEquals(3, q.size)

        // wE0:p1이 사용자 승낙 지시를 받고 다시 working으로 진입 -> 보류 중이던 wE0:p1 알림만 무효화
        val resumed = a.observe("patch", patch(order, agent("wE0:p1", "working")))
        assertTrue(resumed.notices.isEmpty())
        assertEquals(setOf("wE0:p1"), resumed.invalidatedIds)
        assertEquals(1, q.removeByIds(resumed.invalidatedIds))
        assertEquals(2, q.size)

        // wB2:p1 확인 창이 닫혀 idle로 전환 -> 보류 중이던 BLOCKED 알림 무효화
        val dismissed = a.observe("patch", patch(order, agent("wB2:p1", "idle")))
        assertTrue(dismissed.notices.isEmpty())
        assertEquals(setOf("wB2:p1"), dismissed.invalidatedIds)
        assertEquals(1, q.removeByIds(dismissed.invalidatedIds))
        assertEquals(1, q.size)

        // wA1:p1이 목록에서 사라짐 -> 무효화 대상에 포함
        val removed = a.observe("patch", patch(listOf("wE0:p1", "wB2:p1")))
        assertTrue(removed.notices.isEmpty())
        assertEquals(setOf("wA1:p1"), removed.invalidatedIds)
        assertEquals(1, q.removeByIds(removed.invalidatedIds))
        assertTrue(q.isEmpty)

        // 재연결 스냅샷에서 이미 working 중인 세션도 무효화 대상에 포함된다.
        val reconnected = a.observe("snapshot", snapshot(agent("wE0:p1", "working"), agent("wB2:p1", "idle")))
        assertTrue(reconnected.notices.isEmpty())
        assertEquals(setOf("wE0:p1"), reconnected.invalidatedIds)

        // working -> idle 완료 전이는 알림을 내고 무효화하지 않는다.
        val straightIdle = a.observe("patch", patch(listOf("wE0:p1", "wB2:p1"), agent("wE0:p1", "idle")))
        assertEquals(listOf("wE0:p1 DONE"), kinds(straightIdle.notices))
        assertTrue(straightIdle.invalidatedIds.isEmpty())
    }

    @Test
    fun BLOCKED_질문의_선택지와_추가_질문_건수를_함께_추출하고_요약을_우선_읽는다() {
        val a = Announcer()
        a.feed("snapshot", snapshot(agent("a", "working"), agent("b", "working")))
        val options = JSONArray()
            .put(JSONObject().put("label", "테일넷 전용"))
            .put(JSONObject().put("label", "전체 공개"))
        val claudeAsk = agent("a", "blocked").put(
            "pending",
            JSONObject().put("tool", "AskUserQuestion").put("asksUser", true).put(
                "questions",
                JSONArray()
                    .put(JSONObject().put("question", "공개 범위를 어떻게 설정할까요?").put("options", options))
                    .put(JSONObject().put("question", "포트 번호는 몇 번으로 할까요?")),
            ),
        )
        val agyAsk = agent("b", "blocked").put(
            "ask",
            JSONObject().put("card", 1).put(
                "questions",
                JSONArray().put(
                    JSONObject().put("question", "어느 방식으로 진행할까요?").put("options", options),
                ),
            ),
        )
        val notices = a.feed("patch", patch(listOf("a", "b"), claudeAsk, agyAsk))
        assertEquals(
            "공개 범위를 어떻게 설정할까요? 선택지는 1번 테일넷 전용, 2번 전체 공개입니다. 외 질문 1건이 더 있습니다.",
            notices[0].detail,
        )
        assertEquals(
            "어느 방식으로 진행할까요? 선택지는 1번 테일넷 전용, 2번 전체 공개입니다.",
            notices[1].detail,
        )

        // 준비된 요약이 있으면 BLOCKED 도 요약을 우선 사용한다.
        val summarized = notices[0].copy(summary = "공개 범위를 정할까요? 1번 테일넷 전용, 2번 전체 공개입니다.")
        assertEquals(
            "agent-world의 claude-1, 확인을 기다립니다. 공개 범위를 정할까요? 1번 테일넷 전용, 2번 전체 공개입니다.",
            Announcer.phrase(listOf(summarized)),
        )

        // 요약 없이 긴 원문으로 phrase 를 직접 불러도 이하 생략 대신 끝 질문과 선택지를 보존한다.
        val longDetail = "현재 CI 러너 2번 서버의 디스크가 3일 만에 43GB가 새로 쌓여 가득 찼고 크론탭은 일요일마다 정상 동작 중입니다. " +
            "캐시 정리 정책을 어떤 방향으로 수정할까요? 선택지는 1번 주기 단축, 2번 대상 축소입니다."
        val spoken = Announcer.phrase(listOf(blocked("jarvis", "worker-1", longDetail, title = "릴리즈 배포 영문화")))
        assertTrue(!spoken.contains("이하 생략"))
        assertTrue(spoken.contains("어떤 방향으로 수정할까요?"))
        assertTrue(spoken.contains("1번 주기 단축"))
        assertTrue(spoken.contains("2번 대상 축소"))
    }

    @Test
    fun 경량_보고_스트림의_lastTextAt과_lastCompact_필드만으로_정상_완료와_컴팩션_묵은_응답을_정확히_구분한다() {
        val a = Announcer()
        val order = listOf("w1:p1", "w2:p1")

        // 초기 스냅샷: recent 배열 없이 lastTextAt 만 실린 mode=watch 프레임
        a.feed(
            "snapshot",
            snapshot(
                agent("w1:p1", "idle")
                    .put("lastReply", "이전 응답입니다.")
                    .put("lastTextAt", "2026-12-18T00:00:00Z")
                    .put("logUpdatedAt", 1_000.0),
                agent("w2:p1", "working")
                    .put("lastReply", "작업 전 응답")
                    .put("lastTextAt", "2026-12-18T00:00:00Z"),
            ),
        )

        // 1) PC 재시작 후 묵은 응답(lastTextAt 동일)으로 done 이 다시 오면 차단
        assertEquals(
            emptyList<String>(),
            kinds(
                a.feed(
                    "patch",
                    patch(
                        order,
                        agent("w1:p1", "done")
                            .put("lastReply", "이전 응답입니다.")
                            .put("lastTextAt", "2026-12-18T00:00:00Z")
                            .put("logUpdatedAt", 2_000.0),
                    ),
                ),
            ),
        )

        // 2) w2:p1 이 recent 없이 lastCompact=true 로 idle 전환되면 컴팩션으로 차단
        assertEquals(
            emptyList<String>(),
            kinds(
                a.feed(
                    "patch",
                    patch(
                        order,
                        agent("w2:p1", "idle")
                            .put("lastReply", "작업 전 응답")
                            .put("lastTextAt", "2026-12-18T00:00:00Z")
                            .put("lastCompact", true),
                    ),
                ),
            ),
        )

        // 3) w1:p1 이 working 진입 후 같은 문구라도 새 lastTextAt 으로 done 전환되면 정상 알림
        a.feed(
            "patch",
            patch(
                order,
                agent("w1:p1", "working")
                    .put("lastReply", "이전 응답입니다.")
                    .put("lastTextAt", "2026-12-18T00:00:00Z"),
            ),
        )
        assertEquals(
            listOf("w1:p1 DONE"),
            kinds(
                a.feed(
                    "patch",
                    patch(
                        order,
                        agent("w1:p1", "done")
                            .put("lastReply", "이전 응답입니다.")
                            .put("lastTextAt", "2026-12-18T00:05:00Z")
                            .put("logUpdatedAt", 3_000.0),
                    ),
                ),
            ),
        )
    }

    @Test
    fun 워커_완료_보고_건너뛰기_옵션은_projectRole_기반으로_워커_DONE만_건너뛰고_반장_단독_BLOCKED는_유지한다() {
        var skipWorkers = true
        val a = Announcer(skipWorkerDone = { skipWorkers })
        val order = listOf("lead", "work", "solo", "j1")

        // 초기 스냅샷: 반장(leader), 워커(worker), 단독(필드 없음), 상주 자비스(혹시 worker 로 표시돼도 보호)
        a.observe(
            "snapshot",
            snapshot(
                agent("lead", "working", name = "lead-1").put("projectRole", "leader"),
                agent("work", "working", name = "work-1").put("projectRole", "worker"),
                agent("solo", "working", name = "solo-1"),
                agent("j1", "working", name = "jarvis", where = "jarvis-resident").put("projectRole", "worker"),
            ),
        )

        // 1) 모두 done 전환 → 워커(work)만 건너뛰고 반장·단독·자비스는 정상 보고
        val doneObs = a.observe(
            "patch",
            patch(
                order,
                agent("lead", "done", name = "lead-1").put("projectRole", "leader").put("lastReply", "반장 완료"),
                agent("work", "done", name = "work-1").put("projectRole", "worker").put("lastReply", "워커 완료").put("lastTextAt", "2026-12-28T06:00:00Z"),
                agent("solo", "done", name = "solo-1").put("lastReply", "단독 완료"),
                agent("j1", "done", name = "jarvis", where = "jarvis-resident").put("projectRole", "worker").put("lastReply", "자비스 완료"),
            ),
        )
        assertEquals(listOf("lead DONE", "solo DONE", "j1 DONE"), kinds(doneObs.notices))
        assertEquals(setOf("work"), doneObs.skippedWorkerIds)

        // 2) 워커의 BLOCKED(확인 대기)는 옵션이 켜져 있어도 반드시 알린다.
        a.observe("patch", patch(order, agent("work", "working", name = "work-1").put("projectRole", "worker")))
        val blockedObs = a.observe(
            "patch",
            patch(
                order,
                agent("work", "blocked", name = "work-1")
                    .put("projectRole", "worker")
                    .put("pending", JSONObject().put("tool", "Bash").put("detail", "git push")),
            ),
        )
        assertEquals(listOf("work BLOCKED"), kinds(blockedObs.notices))
        assertTrue(blockedObs.skippedWorkerIds.isEmpty())

        // 3) 워커의 working → idle 직접 완료도 건너뛴다.
        a.observe("patch", patch(order, agent("work", "working", name = "work-1").put("projectRole", "worker")))
        val idleDoneObs = a.observe(
            "patch",
            patch(
                order,
                agent("work", "idle", name = "work-1").put("projectRole", "worker").put("lastReply", "워커 탭 완료").put("lastTextAt", "2026-12-28T06:05:00Z"),
            ),
        )
        assertTrue(idleDoneObs.notices.isEmpty())
        assertEquals(setOf("work"), idleDoneObs.skippedWorkerIds)

        // 4) 옵션을 끄면 스트림 재연결 없이 즉시 워커 완료 보고를 다시 받되, 직전과 같은 묵은 응답은 재낭독하지 않는다.
        skipWorkers = false
        val staleAfterOff = a.observe(
            "patch",
            patch(
                order,
                agent("work", "done", name = "work-1").put("projectRole", "worker").put("lastReply", "워커 탭 완료").put("lastTextAt", "2026-12-28T06:05:00Z"),
            ),
        )
        assertTrue(staleAfterOff.notices.isEmpty())

        a.observe("patch", patch(order, agent("work", "working", name = "work-1").put("projectRole", "worker")))
        val freshAfterOff = a.observe(
            "patch",
            patch(
                order,
                agent("work", "done", name = "work-1").put("projectRole", "worker").put("lastReply", "새 워커 완료").put("lastTextAt", "2026-12-28T06:10:00Z"),
            ),
        )
        assertEquals(listOf("work DONE"), kinds(freshAfterOff.notices))
        assertTrue(freshAfterOff.skippedWorkerIds.isEmpty())
    }

    @Test
    fun 최상위_projects_스냅샷과_패치에서도_반장_우선_규칙과_프로젝트_해제를_정확히_반영한다() {
        val a = Announcer(skipWorkerDone = { true })
        val order = listOf("lead", "work", "solo")
        val projects = JSONArray().put(
            JSONObject()
                .put("id", "proj-1")
                .put("name", "마을 A")
                .put("coordinatorPaneId", "lead")
                .put(
                    "members",
                    JSONArray()
                        // 코디네이터와 중복 기재돼 있어도 반장(leader)을 우선한다.
                        .put(JSONObject().put("paneId", "lead"))
                        .put(JSONObject().put("paneId", "work")),
                ),
        )

        a.observe(
            "snapshot",
            snapshot(
                agent("lead", "working"),
                agent("work", "working"),
                agent("solo", "working"),
            ).put("projects", projects),
        )

        // 후속 패치에 projects 가 생략돼도 직전 프로젝트 역할 캐시를 유지해 워커 완료만 건너뛴다.
        val doneObs = a.observe(
            "patch",
            patch(order, agent("lead", "done"), agent("work", "done"), agent("solo", "done")),
        )
        assertEquals(listOf("lead DONE", "solo DONE"), kinds(doneObs.notices))
        assertEquals(setOf("work"), doneObs.skippedWorkerIds)

        // 패치에 projects: null 이 오면 프로젝트 소속 캐시를 비워 이후 워커였던 세션도 단독 세션으로 보고한다.
        a.observe("patch", patch(order, agent("work", "working")).put("projects", JSONObject.NULL))
        val afterProjectRemoved = a.observe("patch", patch(order, agent("work", "done").put("lastReply", "단독 복귀")))
        assertEquals(listOf("work DONE"), kinds(afterProjectRemoved.notices))
        assertTrue(afterProjectRemoved.skippedWorkerIds.isEmpty())
    }
}
