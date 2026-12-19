package com.ksyoon.jarvis

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HudTest {
    @Test
    fun theUsersTurnShowsBeforeTheReplyAndTheReplyBeforeWaiting() {
        // 듣는 중에는 다른 것이 함께 일어나도 듣는 중이 보인다.
        assertEquals(Phase.LISTENING, HudState(listening = true, user = UserTurn.CONFIRMING, speaking = "답", awaiting = 2).phase())
        // 전송 대기 중에는 붙잡아 두지 못한 말(이전 답의 끝)이 소리로 이어져도 전송 대기로 보인다: 지금 누르면 취소된다.
        assertEquals(Phase.CONFIRMING, HudState(user = UserTurn.CONFIRMING, speaking = "이전 답", heard = "들은 말").phase())
        assertEquals(Phase.SENDING, HudState(user = UserTurn.SENDING, awaiting = 1).phase())
        // 다른 답을 기다리는 중에 온 보고를 읽는 것은 말하는 중이다.
        assertEquals(Phase.SPEAKING, HudState(speaking = "보고", awaiting = 1).phase())
        assertEquals(Phase.THINKING, HudState(awaiting = 1).phase())
        assertEquals(Phase.IDLE, HudState().phase())
    }

    @Test
    fun anAlertLastsUntilItsTimeAndDoesNotRelabelListening() {
        val s = HudState(alertUntil = 1_000L)
        assertTrue(s.alert(999L))
        assertFalse(s.alert(1_000L))
        assertEquals("ALERT", s.label(500L).first)
        assertEquals("STANDBY", s.label(1_500L).first)
        assertEquals("LISTENING", s.copy(listening = true).label(500L).first)
    }

    @Test
    fun anAlertStaysWhileItsExplanationIsSpokenAndAMomentAfter() {
        val raised = HudState().raiseAlert(1_000L)
        // 음성 엔진이 뜨는 데 시간이 걸려 설명은 경고 뒤 몇 초 만에 읽히기 시작할 수 있다.
        val speaking = raised.startSpeaking("오류. 속삭이 응답하지 않습니다", 5_000L)
        assertTrue(speaking.alert(1_000L + HudState.ALERT_MS + 10_000L))
        val done = speaking.stopSpeaking(20_000L)
        assertTrue(done.alert(20_000L + HudState.ALERT_AFTER_MS - 1))
        assertFalse(done.alert(20_000L + HudState.ALERT_AFTER_MS))
        // 경고가 없을 때 읽는 말은 경고를 켜지 않는다.
        assertFalse(HudState().startSpeaking("보고", 5_000L).alert(5_001L))
        // 들은 말을 그대로 읽는 것(연결이 없을 때)은 자비스의 말로 남지 않는다.
        assertEquals("", HudState(heard = "들은 말").startSpeaking("들은 말", 1L).reply)
        assertEquals("답", HudState(heard = "들은 말").startSpeaking("답", 1L).reply)
    }

    @Test
    fun theCountdownRunsDownToTheSendAndSaysTapToCancel() {
        val waiting = HudState(user = UserTurn.CONFIRMING, sendFrom = 1_000L, sendAt = 2_000L)
        assertEquals(1f, waiting.countdown(1_000L), 0.001f)
        assertEquals(0.5f, waiting.countdown(1_500L), 0.001f)
        assertEquals(0f, waiting.countdown(4_000L), 0f)
        assertEquals("CONFIRM" to "곧 보냅니다 · 누르면 취소", waiting.label(1_500L))
        // 시계를 걸기 전(사용자 차례가 막 바뀐 순간)은 가득 찬 채로 보인다.
        assertEquals(1f, HudState(user = UserTurn.CONFIRMING).countdown(5_000L), 0f)
        assertEquals(0f, HudState().countdown(2_000L), 0f)
    }

    @Test
    fun soksakPeakDecibelsMapToZeroForRoomNoiseAndOneForCloseSpeech() {
        assertEquals(0f, HudState.levelOf(-90f), 0f)
        assertEquals(0f, HudState.levelOf(-55f), 0f)
        assertEquals(0.5f, HudState.levelOf(-32.5f), 0.001f)
        assertEquals(1f, HudState.levelOf(-10f), 0f)
        assertEquals(1f, HudState.levelOf(0f), 0f)
    }

    @Test
    fun theSpokenPositionComesFromTheEngineOrFromTime() {
        val text = "가나다라마바사아자차카타파하"
        val s = HudState(speaking = text, speakingFrom = 1_000L)
        assertEquals(0, s.spokenChars(1_000L))
        assertEquals(7, s.spokenChars(1_000L + 1_000L * 7 / HudState.CHARS_PER_SECOND.toLong()))
        assertEquals(text.length, s.spokenChars(60_000L))
        assertEquals(3, s.copy(spokenTo = 3).spokenChars(60_000L))
        assertEquals(0, HudState().spokenChars(60_000L))
    }

    @Test
    fun aLongReplyIsWindowedAroundWhereItIsBeingRead() {
        assertEquals(0..4, captionWindow("짧은 답.", 2, 150))
        val long = (1..60).joinToString(" ") { "말$it" }
        val start = captionWindow(long, 0, 40)
        assertEquals(0, start.first)
        assertEquals(40, start.count())
        val later = captionWindow(long, 150, 40)
        assertTrue(later.first in 1..150)
        assertTrue("시작이 낱말 머리: '${long.substring(later)}'", long[later.first - 1] == ' ')
        assertTrue(150 in later)
        val end = captionWindow(long, long.length, 40)
        assertEquals(long.length - 1, end.last)
    }

    @Test
    fun sessionsAreListedBlockedFirstThenWorkingThenDoneThenTheRest() {
        fun a(id: String, status: String) = JSONObject().put("id", id).put("status", status).put("name", "n$id").put("workspaceLabel", "w")
        val snap = JSONObject().put("agents", JSONArray(listOf(a("1", "idle"), a("2", "done"), a("3", "working"), a("4", "blocked"), a("5", "working"), a("6", "starting"))))
        val list = HudSession.list(snap)
        assertEquals(listOf("4", "3", "5", "2", "1", "6"), list.map { it.id })
        assertEquals(HudSession.Status.IDLE, list.last().status)
        assertEquals("n4", list.first().name)
        assertEquals(emptyList<HudSession>(), HudSession.list(JSONObject()))
    }

    @Test
    fun amongSessionsInTheSameStateTheMostRecentlyChangedComesFirst() {
        fun a(id: String, status: String, at: Double?) = JSONObject().put("id", id).put("status", status).apply { if (at != null) put("logUpdatedAt", at) }
        // 실제 폰 화면(2026-12-07)처럼 끝난 세션만 여럿일 때: 방금 끝난 것이 위로.
        val snap = JSONObject().put("agents", JSONArray(listOf(
            a("old", "done", 1_000.0), a("unknown", "done", null), a("new", "done", 9_000.0), a("mid", "done", 5_000.0), a("work", "working", 1.0),
        )))
        assertEquals(listOf("work", "new", "mid", "old", "unknown"), HudSession.list(snap).map { it.id })
    }

    @Test
    fun 화면_유지는_활성_대화_진행_중에만_켜지고_대기로_돌아가면_꺼진다() {
        assertTrue(HudState(listening = true).keepScreenOn())
        assertTrue(HudState(followUpPending = true).keepScreenOn())
        assertTrue(HudState(speaking = "답변").keepScreenOn())
        assertTrue(HudState(user = UserTurn.CONFIRMING).keepScreenOn())
        assertTrue(HudState(user = UserTurn.SENDING).keepScreenOn())
        assertTrue(HudState(awaiting = 1).keepScreenOn())
        assertTrue(HudState(listening = true, followUpPending = true).keepScreenOn())
        // 낭독이 끝나고 다른 진행 중 상태가 없으면 다시 꺼짐 방지가 해제된다.
        assertFalse(HudState().startSpeaking("답변", 1_000L).stopSpeaking(5_000L).keepScreenOn())
        // 낭독이 끝나도 답 대기 중이면 화면 유지가 계속 켜져 있어야 한다.
        assertTrue(HudState(awaiting = 1).startSpeaking("알림", 1_000L).stopSpeaking(5_000L).keepScreenOn())
        // 이어 듣기 대기 상태는 기존 IDLE·호출어 복귀·오버레이 닫기 판정(phase)을 바꾸지 않는다.
        assertEquals(Phase.IDLE, HudState(followUpPending = true).phase())

        assertFalse(HudState().keepScreenOn())
        assertFalse(HudState().keepScreenOn(alwaysOn = false))
        // 메인 HUD 상시 켜짐 유지 옵션을 켜면 대기(IDLE) 상태에서도 화면이 꺼지지 않는다.
        assertTrue(HudState().keepScreenOn(alwaysOn = true))
        assertTrue(TurnPolicy.shouldKeepScreenOn(listening = false, followUpPending = false, alwaysOn = true))
    }

    @Test
    fun externalSyncWaitsForAudioHeadAndTransientDoesNotOverwriteReply() {
        // 외부 동기화(Gemini AudioTrack) 중 spokenTo 가 아직 -1이면 워밍업 동안 시간 폴백으로 미리 진행하지 않는다.
        val ext = HudState(reply = "이전 답").startSpeaking("새 답변입니다.", now = 1_000L, externalSync = true)
        assertEquals(0, ext.spokenChars(5_000L))
        assertEquals(4, ext.copy(spokenTo = 4).spokenChars(5_000L))
        assertEquals("새 답변입니다.", ext.reply)

        // 기기 TTS 배속(1.5x)이 시간 추정 진행 속도에 반영된다.
        val fast = HudState().startSpeaking("가나다라마바사아자차카타파하", now = 1_000L, speechRate = 1.5f)
        val normal = HudState().startSpeaking("가나다라마바사아자차카타파하", now = 1_000L, speechRate = 1.0f)
        assertTrue(fast.spokenChars(1_800L) > normal.spokenChars(1_800L))

        // 짧은 시스템 확인 멘트(transient=true)는 기존 답변 reply 를 덮어쓰지 않는다.
        val ack = HudState(reply = "빌드는 끝났습니다.").startSpeaking("네, 보스.", now = 1_000L, transient = true)
        assertTrue(ack.speakingTransient)
        assertEquals("빌드는 끝났습니다.", ack.reply)
        val stopped = ack.stopSpeaking(2_000L)
        assertFalse(stopped.speakingTransient)
        assertEquals("빌드는 끝났습니다.", stopped.reply)
    }

    @Test
    fun hudSessionExtractsTitleLastReplyAndWaitingQuestionsForSessionTapRead() {
        val agyBlocked = JSONObject()
            .put("id", "w1:p1")
            .put("status", "blocked")
            .put("name", "agy-1")
            .put("workspaceLabel", "jarvis")
            .put("title", "자비스 - 개발")
            .put("ask", JSONObject().put("questions", JSONArray().put(JSONObject().put("question", "푸시할까요?"))))
        val claudeDone = JSONObject()
            .put("id", "w2:p1")
            .put("status", "done")
            .put("name", "claude-2")
            .put("workspaceLabel", "agent-world")
            .put("lastReply", "검증을 마쳤습니다. MR을 올릴까요?")
        val idleEmpty = JSONObject()
            .put("id", "w3:p1")
            .put("status", "idle")
            .put("name", "codex-1")
            .put("workspaceLabel", "clara")
        val snap = JSONObject().put("agents", JSONArray(listOf(idleEmpty, claudeDone, agyBlocked)))
        val list = HudSession.list(snap)

        assertEquals(listOf("w1:p1", "w2:p1", "w3:p1"), list.map { it.id })
        assertEquals("자비스 - 개발", list[0].title)
        assertEquals("푸시할까요?", list[0].waitingFor)
        assertEquals("자비스 - 개발, 확인을 기다립니다. 푸시할까요?", Announcer.sessionReadPhrase(list[0]))

        assertEquals("검증을 마쳤습니다. MR을 올릴까요?", list[1].lastReply)
        assertEquals(
            "agent-world의 claude-2, 검증을 마쳤습니다. MR을 올릴까요?",
            Announcer.sessionReadPhrase(list[1], "검증을 마쳤습니다. MR을 올릴까요?"),
        )

        assertEquals("clara의 codex-1, 아직 읽을 응답이 없습니다.", Announcer.sessionReadPhrase(list[2]))
        assertEquals(
            "clara의 codex-1, 현재 작업 중입니다. 마지막 응답은, 테스트 중입니다.",
            Announcer.sessionReadPhrase(list[2].copy(status = HudSession.Status.WORKING), "테스트 중입니다."),
        )
    }

    @Test
    fun 세션_스토어는_SSE_스냅샷과_패치를_증분_반영하고_변화가_없으면_알리지_않는다() {
        fun agent(id: String, status: String, updatedAt: Double, reply: String? = null) = JSONObject()
            .put("id", id)
            .put("status", status)
            .put("name", "s-$id")
            .put("workspaceLabel", "ws")
            .put("logUpdatedAt", updatedAt)
            .apply { if (reply != null) put("lastReply", reply) }

        val store = HudSessionStore()
        // 초기 스냅샷 반영 및 정렬(BLOCKED -> WORKING -> DONE -> IDLE)
        val snap = JSONObject().put(
            "agents",
            JSONArray(listOf(agent("a", "idle", 10.0), agent("b", "working", 20.0))),
        )
        assertTrue(store.feed("snapshot", snap))
        assertEquals(listOf("b", "a"), store.sessions().map { it.id })

        // 변경 없는 패치는 false 를 돌려줘 불필요한 UI 재드로잉을 막는다.
        val samePatch = JSONObject()
            .put("order", JSONArray(listOf("a", "b")))
            .put("agents", JSONArray())
        assertFalse(store.feed("patch", samePatch))

        // 일부 세션 상태·응답 변경과 사라진 세션 제거를 증분 반영한다.
        val updatedPatch = JSONObject()
            .put("order", JSONArray(listOf("b", "c")))
            .put(
                "agents",
                JSONArray(
                    listOf(
                        agent("b", "done", 30.0, "끝났습니다."),
                        agent("c", "blocked", 25.0).put(
                            "ask",
                            JSONObject().put("questions", JSONArray().put(JSONObject().put("question", "진행할까요?"))),
                        ),
                    ),
                ),
            )
        assertTrue(store.feed("patch", updatedPatch))
        assertEquals(listOf("c", "b"), store.sessions().map { it.id })
        assertEquals("진행할까요?", store.sessions()[0].waitingFor)
        assertEquals("끝났습니다.", store.sessions()[1].lastReply)
    }

    @Test
    fun 포그라운드_성능_정책은_대기_저프레임과_적응형_폴링_주기를_반환한다() {
        // 코어: 대기 시 10fps(100ms), 80스텝(step=2), 2프레임당 1회 블러 갱신
        assertEquals(HudPerformancePolicy.CORE_IDLE_FRAME_MS, HudPerformancePolicy.coreFrameDelayMs(calm = true))
        assertEquals(0L, HudPerformancePolicy.coreFrameDelayMs(calm = false))
        assertEquals(2, HudPerformancePolicy.coreVoiceStep(calm = true))
        assertEquals(1, HudPerformancePolicy.coreVoiceStep(calm = false))
        assertTrue(HudPerformancePolicy.shouldRefreshCoreGlow(calm = true, frameIndex = 0, force = false))
        assertFalse(HudPerformancePolicy.shouldRefreshCoreGlow(calm = true, frameIndex = 1, force = false))
        assertTrue(HudPerformancePolicy.shouldRefreshCoreGlow(calm = true, frameIndex = 1, force = true))
        assertTrue(HudPerformancePolicy.shouldRefreshCoreGlow(calm = false, frameIndex = 1, force = false))

        // 세션 목록 상태 점: WORKING=15fps, BLOCKED 단독=8fps, 정적 상태=0(정지)
        assertEquals(HudPerformancePolicy.SESSIONS_WORKING_FRAME_MS, HudPerformancePolicy.sessionsFrameDelayMs(hasWorking = true, hasBlocked = true))
        assertEquals(HudPerformancePolicy.SESSIONS_BLOCKED_FRAME_MS, HudPerformancePolicy.sessionsFrameDelayMs(hasWorking = false, hasBlocked = true))
        assertEquals(0L, HudPerformancePolicy.sessionsFrameDelayMs(hasWorking = false, hasBlocked = false))

        // 폴백 폴링: 작업·확인 대기 세션이 있으면 15초, 모두 대기·완료면 30초, 미연결이면 15초
        val idle = listOf(HudSession("1", "w", "a", HudSession.Status.DONE))
        val working = listOf(HudSession("1", "w", "a", HudSession.Status.WORKING))
        val blocked = listOf(HudSession("1", "w", "a", HudSession.Status.BLOCKED))
        assertEquals(HudPerformancePolicy.POLL_IDLE_MS, HudPerformancePolicy.fallbackPollDelayMs(idle, connected = true))
        assertEquals(HudPerformancePolicy.POLL_ACTIVE_MS, HudPerformancePolicy.fallbackPollDelayMs(working, connected = true))
        assertEquals(HudPerformancePolicy.POLL_ACTIVE_MS, HudPerformancePolicy.fallbackPollDelayMs(blocked, connected = true))
        assertEquals(HudPerformancePolicy.POLL_OFFLINE_MS, HudPerformancePolicy.fallbackPollDelayMs(idle, connected = false))
    }

    @Test
    fun 사용자_발화_자막_정책은_답변_전에는_확장_강조하고_답변_도착_후에는_보조_높이로_접는다() {
        // 전송 대기·전송 중·답변 대기 중에는 사용자 발화가 주 영역으로 확장·강조된다.
        assertTrue(HudCaptionPolicy.isHeardPrimary("긴 명령입니다", "", Phase.CONFIRMING))
        assertTrue(HudCaptionPolicy.isHeardPrimary("긴 명령입니다", "", Phase.SENDING))
        assertTrue(HudCaptionPolicy.isHeardPrimary("긴 명령입니다", "", Phase.THINKING))
        assertTrue(HudCaptionPolicy.isHeardPrimary("긴 명령입니다", "이전 답", Phase.CONFIRMING))

        // 자비스 답변이 표시되면 사용자 발화는 보조 영역으로 전환된다.
        assertFalse(HudCaptionPolicy.isHeardPrimary("긴 명령입니다", "알겠습니다, 보스.", Phase.SPEAKING))
        assertFalse(HudCaptionPolicy.isHeardPrimary("긴 명령입니다", "알겠습니다, 보스.", Phase.IDLE))
        assertFalse(HudCaptionPolicy.isHeardPrimary("", "", Phase.CONFIRMING))

        // 메인 HUD 와 오버레이 모두 주 영역일 때 높이가 더 크게 확장된다.
        assertTrue(
            HudCaptionPolicy.heardMaxHeightDp(compact = false, heardPrimary = true) >
                HudCaptionPolicy.heardMaxHeightDp(compact = false, heardPrimary = false),
        )
        assertTrue(
            HudCaptionPolicy.heardMaxHeightDp(compact = true, heardPrimary = true) >
                HudCaptionPolicy.heardMaxHeightDp(compact = true, heardPrimary = false),
        )

        // 일반 STT 결과 도착 시 끝부분 자동 추적 스크롤을 켜고, 되읽기(heardSpoken >= 0) 중에는 읽는 줄 추적을 우선한다.
        assertTrue(HudCaptionPolicy.shouldAutoScrollHeardToEnd("긴 사용자 발화", heardSpoken = -1))
        assertFalse(HudCaptionPolicy.shouldAutoScrollHeardToEnd("긴 사용자 발화", heardSpoken = 0))
        assertFalse(HudCaptionPolicy.shouldAutoScrollHeardToEnd("   ", heardSpoken = -1))
    }

    @Test
    fun 마이크가_열리기_전에는_듣는_중이라고_하지_않는다() {
        val opening = HudState(listening = true, micOpening = true)
        assertEquals("마이크 여는 중", opening.label(0L).second)
        // 단계는 그대로라 여는 동안에도 코어를 눌러 취소할 수 있다.
        assertEquals(Phase.LISTENING, opening.phase())
        assertEquals("듣는 중", opening.copy(micOpening = false).label(0L).second)
    }
}
