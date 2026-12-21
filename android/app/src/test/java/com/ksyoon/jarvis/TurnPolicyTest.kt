package com.ksyoon.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnPolicyTest {
    @Test
    fun 답이_정상적으로_끝나고_화면이_보이면_이어서_듣는다() {
        assertTrue(
            TurnPolicy.shouldFollowUp(
                enabled = true,
                uiVisible = true,
                isReply = true,
                silent = false,
                completed = true,
                listening = false,
                userTurn = UserTurn.NONE,
                awaiting = 0,
                speakerBusy = false,
            ),
        )
    }

    @Test
    fun 옵션이_꺼져있거나_화면이_없거나_중단되면_이어_듣지_않는다() {
        fun check(
            enabled: Boolean = true,
            uiVisible: Boolean = true,
            isReply: Boolean = true,
            silent: Boolean = false,
            completed: Boolean = true,
            listening: Boolean = false,
            userTurn: UserTurn = UserTurn.NONE,
            awaiting: Int = 0,
            speakerBusy: Boolean = false,
        ) = TurnPolicy.shouldFollowUp(enabled, uiVisible, isReply, silent, completed, listening, userTurn, awaiting, speakerBusy)

        assertFalse(check(enabled = false))
        assertFalse(check(uiVisible = false))
        assertFalse(check(isReply = false))
        assertFalse(check(silent = true))
        assertFalse(check(completed = false))
        assertFalse(check(listening = true))
        assertFalse(check(userTurn = UserTurn.CONFIRMING))
        assertFalse(check(userTurn = UserTurn.SENDING))
        assertFalse(check(awaiting = 1))
        assertFalse(check(speakerBusy = true))
    }

    @Test
    fun 이어폰_핸즈프리_턴은_화면이_보이지_않아도_이어서_듣는다() {
        assertTrue(
            TurnPolicy.shouldFollowUp(
                enabled = true,
                uiVisible = false,
                isReply = true,
                silent = false,
                completed = true,
                listening = false,
                userTurn = UserTurn.NONE,
                awaiting = 0,
                speakerBusy = false,
                handsFree = true,
            ),
        )
        // 이어폰 턴이라도 옵션이 꺼져 있거나 중단되면 이어 듣지 않는다.
        assertFalse(
            TurnPolicy.shouldFollowUp(
                enabled = false,
                uiVisible = false,
                isReply = true,
                silent = false,
                completed = true,
                listening = false,
                userTurn = UserTurn.NONE,
                awaiting = 0,
                speakerBusy = false,
                handsFree = true,
            ),
        )
    }

    @Test
    fun 자동_이어_듣기에서_아무_말도_없으면_조용히_끝낸다() {
        assertEquals(
            TurnPolicy.NotHeardAction.SILENT,
            TurnPolicy.notHeardAction(cancelled = false, autoListening = true, nothingSaid = true),
        )
        // 자동 이어 듣기라도 실제 마이크·인식 오류면 알린다.
        assertEquals(
            TurnPolicy.NotHeardAction.ERROR,
            TurnPolicy.notHeardAction(cancelled = false, autoListening = true, nothingSaid = false),
        )
        // 전송 취소 뒤 무발화는 취소 안내.
        assertEquals(
            TurnPolicy.NotHeardAction.CANCELLED,
            TurnPolicy.notHeardAction(cancelled = true, autoListening = false, nothingSaid = true),
        )
        // 사용자가 직접 불렀을 때 아무 말이 없으면 오류 안내.
        assertEquals(
            TurnPolicy.NotHeardAction.ERROR,
            TurnPolicy.notHeardAction(cancelled = false, autoListening = false, nothingSaid = true),
        )
    }

    @Test
    fun 블루투스_오디오_연결_중_폰_터치_호출은_핸즈프리_이어_듣기를_허용한다() {
        val touchTriggers = listOf("hud", "overlay", "assist", "notification", "button")
        for (t in touchTriggers) {
            assertTrue("$t (블루투스 연결)", TurnPolicy.isHandsFreeTrigger(t, bluetoothAudioConnected = true))
            assertFalse("$t (블루투스 미연결)", TurnPolicy.isHandsFreeTrigger(t, bluetoothAudioConnected = false))
        }
        val alwaysHandsFree = listOf("voice-command", "wake-word-bt", "wake-word", "headset", "assist-keyguard")
        for (t in alwaysHandsFree) {
            assertTrue("$t (항상 핸즈프리)", TurnPolicy.isHandsFreeTrigger(t, bluetoothAudioConnected = false))
            assertTrue("$t (블루투스 연결)", TurnPolicy.isHandsFreeTrigger(t, bluetoothAudioConnected = true))
        }
        assertFalse(TurnPolicy.isHandsFreeTrigger("timer", bluetoothAudioConnected = true))
    }

    @Test
    fun 이어_듣기를_건너뛸_때_막힌_조건_사유를_반환한다() {
        assertEquals(
            null,
            TurnPolicy.followUpBlockReason(
                enabled = true,
                uiVisible = false,
                isReply = true,
                silent = false,
                completed = true,
                listening = false,
                userTurn = UserTurn.NONE,
                awaiting = 0,
                speakerBusy = false,
                handsFree = true,
            ),
        )
        assertEquals(
            "uiVisible=false, handsFree=false",
            TurnPolicy.followUpBlockReason(
                enabled = true,
                uiVisible = false,
                isReply = true,
                silent = false,
                completed = true,
                listening = false,
                userTurn = UserTurn.NONE,
                awaiting = 0,
                speakerBusy = false,
                handsFree = false,
            ),
        )
        val multi = TurnPolicy.followUpBlockReason(
            enabled = false,
            uiVisible = true,
            isReply = true,
            silent = false,
            completed = false,
            listening = false,
            userTurn = UserTurn.SENDING,
            awaiting = 1,
            speakerBusy = true,
            handsFree = false,
        )!!
        assertTrue(multi.contains("enabled=false"))
        assertTrue(multi.contains("completed=false"))
        assertTrue(multi.contains("userTurn=SENDING"))
        assertTrue(multi.contains("awaiting=1"))
        assertTrue(multi.contains("speakerBusy=true"))
    }

    @Test
    fun 같은_답은_10초_안에_중복_억제하되_연속_실패_안내는_삼키지_않는다() {
        assertTrue(TurnPolicy.shouldSuppressDuplicate("확인했습니다.", "확인했습니다.", 3_000L, 10_000L, isError = false))
        assertFalse(TurnPolicy.shouldSuppressDuplicate("확인했습니다.", "확인했습니다.", 10_000L, 10_000L, isError = false))
        assertFalse(TurnPolicy.shouldSuppressDuplicate("다른 답", "확인했습니다.", 1_000L, 10_000L, isError = false))
        // 연속 실패 안내는 10초 안이어도 항상 읽는다.
        assertFalse(TurnPolicy.shouldSuppressDuplicate("PC에 닿지 못했습니다.", "PC에 닿지 못했습니다.", 3_000L, 10_000L, isError = true))
    }

    @Test
    fun 코어_재터치는_듣기_전송대기_말하기_호출응답을_취소하고_대기에서만_시작한다() {
        assertEquals(
            TurnPolicy.CoreTapAction.START,
            TurnPolicy.coreTapAction(listening = false, ackPending = false, userTurn = UserTurn.NONE, speakerBusy = false),
        )
        assertEquals(
            TurnPolicy.CoreTapAction.CANCEL,
            TurnPolicy.coreTapAction(listening = true, ackPending = false, userTurn = UserTurn.NONE, speakerBusy = false),
        )
        assertEquals(
            TurnPolicy.CoreTapAction.CANCEL,
            TurnPolicy.coreTapAction(listening = false, ackPending = true, userTurn = UserTurn.NONE, speakerBusy = false),
        )
        assertEquals(
            TurnPolicy.CoreTapAction.CANCEL,
            TurnPolicy.coreTapAction(listening = false, ackPending = false, userTurn = UserTurn.CONFIRMING, speakerBusy = false),
        )
        assertEquals(
            TurnPolicy.CoreTapAction.CANCEL,
            TurnPolicy.coreTapAction(listening = false, ackPending = false, userTurn = UserTurn.NONE, speakerBusy = true),
        )
        assertEquals(
            TurnPolicy.CoreTapAction.IGNORE,
            TurnPolicy.coreTapAction(listening = false, ackPending = false, userTurn = UserTurn.SENDING, speakerBusy = false),
        )
    }

    @Test
    fun 말을_끊은_직후의_터치는_다시_부르기가_아니다() {
        fun tap(sinceCut: Long, bluetooth: Boolean, speaking: Boolean = false) = TurnPolicy.coreTapAction(
            listening = false, ackPending = false, userTurn = UserTurn.NONE, speakerBusy = speaking,
            sinceSpeechCutMs = sinceCut, bluetoothAudio = bluetooth,
        )
        // 블루투스는 이미 보낸 소리가 더 오래 남는다.
        assertEquals(TurnPolicy.CoreTapAction.ALREADY_STOPPED, tap(1_000, bluetooth = true))
        assertEquals(TurnPolicy.CoreTapAction.START, tap(1_000, bluetooth = false))
        assertEquals(TurnPolicy.CoreTapAction.ALREADY_STOPPED, tap(200, bluetooth = false))
        assertEquals(TurnPolicy.CoreTapAction.START, tap(1_500, bluetooth = true))
        assertEquals(TurnPolicy.CoreTapAction.START, tap(-1, bluetooth = true))
        // 그새 다른 말이 시작됐으면 그 말도 끊는다.
        assertEquals(TurnPolicy.CoreTapAction.CANCEL, tap(300, bluetooth = true, speaking = true))
    }

    @Test
    fun 보고_알림은_이어듣기_사용자차례_답대기_말하기_중에_모두_보류하고_완전_유휴에만_재생한다() {
        fun defer(
            listening: Boolean = false,
            ackPending: Boolean = false,
            userTurn: UserTurn = UserTurn.NONE,
            awaiting: Int = 0,
            followUpPending: Boolean = false,
            speakerBusy: Boolean = false,
        ) = TurnPolicy.shouldDeferAnnouncement(listening, ackPending, userTurn, awaiting, followUpPending, speakerBusy)

        assertFalse(defer())
        assertTrue("이어 듣기 또는 직접 듣기 중", defer(listening = true))
        assertTrue("호출 응답 재생·전환 중", defer(ackPending = true))
        assertTrue("전송 대기 중", defer(userTurn = UserTurn.CONFIRMING))
        assertTrue("프롬프트 전송 중", defer(userTurn = UserTurn.SENDING))
        assertTrue("답 기다리는 중", defer(awaiting = 1))
        assertTrue("답 끝→이어 듣기 350ms 틈", defer(followUpPending = true))
        assertTrue("자비스 답 또는 직전 알림 읽는 중", defer(speakerBusy = true))
    }

    @Test
    fun 전송_지연_안내_조건과_타임아웃_실패_문구를_정확히_판정한다() {
        assertTrue(TurnPolicy.shouldSpeakSlowSend(sending = true, sent = false, stopped = false, quiet = false))
        assertFalse(TurnPolicy.shouldSpeakSlowSend(sending = false, sent = false, stopped = false, quiet = false))
        assertFalse(TurnPolicy.shouldSpeakSlowSend(sending = true, sent = true, stopped = false, quiet = false))
        assertFalse(TurnPolicy.shouldSpeakSlowSend(sending = true, sent = false, stopped = true, quiet = false))
        assertFalse(TurnPolicy.shouldSpeakSlowSend(sending = true, sent = false, stopped = false, quiet = true))

        assertEquals("PC 응답이 늦어 전송을 확인하지 못했습니다.", TurnPolicy.sendFailureMessage(timeout = true, ioFailure = true))
        assertEquals("PC에 닿지 못했습니다.", TurnPolicy.sendFailureMessage(timeout = false, ioFailure = true))
        assertEquals("예상하지 못한 오류가 났습니다.", TurnPolicy.sendFailureMessage(timeout = false, ioFailure = false))
    }

    @Test
    fun 맺음말_표시가_있으면_이어_듣기를_건너뛰고_closing_marker_사유를_남긴다() {
        assertFalse(
            TurnPolicy.shouldFollowUp(
                enabled = true,
                uiVisible = true,
                isReply = true,
                silent = false,
                completed = true,
                listening = false,
                userTurn = UserTurn.NONE,
                awaiting = 0,
                speakerBusy = false,
                handsFree = true,
                closing = true,
            ),
        )
        assertEquals(
            "closing marker",
            TurnPolicy.followUpBlockReason(
                enabled = true,
                uiVisible = false,
                isReply = true,
                silent = false,
                completed = true,
                listening = false,
                userTurn = UserTurn.NONE,
                awaiting = 0,
                speakerBusy = false,
                handsFree = true,
                closing = true,
            ),
        )
        // 표시가 없으면 기존처럼 이어 듣기를 연다(하위 호환).
        assertEquals(
            null,
            TurnPolicy.followUpBlockReason(
                enabled = true,
                uiVisible = false,
                isReply = true,
                silent = false,
                completed = true,
                listening = false,
                userTurn = UserTurn.NONE,
                awaiting = 0,
                speakerBusy = false,
                handsFree = true,
                closing = false,
            ),
        )
    }

    @Test
    fun 호출어_대기가_꺼져_있으면_질문형_응답에서만_이어_듣고_켜져_있으면_평문도_이어_듣는다() {
        // 호출어 대기 켜짐(requireQuestion = false): 평문 응답도 기존처럼 이어 듣기를 연다.
        assertTrue(
            TurnPolicy.shouldFollowUp(
                enabled = true,
                uiVisible = true,
                isReply = true,
                silent = false,
                completed = true,
                listening = false,
                userTurn = UserTurn.NONE,
                awaiting = 0,
                speakerBusy = false,
                handsFree = true,
                closing = false,
                requireQuestion = false,
                isQuestion = false,
            ),
        )
        // 호출어 대기 꺼짐(requireQuestion = true) + 평문 응답(isQuestion = false): 이어 듣기를 건너뛴다.
        assertFalse(
            TurnPolicy.shouldFollowUp(
                enabled = true,
                uiVisible = true,
                isReply = true,
                silent = false,
                completed = true,
                listening = false,
                userTurn = UserTurn.NONE,
                awaiting = 0,
                speakerBusy = false,
                handsFree = true,
                closing = false,
                requireQuestion = true,
                isQuestion = false,
            ),
        )
        assertEquals(
            "wakeWordOff, notQuestion",
            TurnPolicy.followUpBlockReason(
                enabled = true,
                uiVisible = true,
                isReply = true,
                silent = false,
                completed = true,
                listening = false,
                userTurn = UserTurn.NONE,
                awaiting = 0,
                speakerBusy = false,
                handsFree = true,
                closing = false,
                requireQuestion = true,
                isQuestion = false,
            ),
        )
        // 호출어 대기 꺼짐(requireQuestion = true) + 질문형 응답(isQuestion = true): 이어 듣기를 연다.
        assertTrue(
            TurnPolicy.shouldFollowUp(
                enabled = true,
                uiVisible = true,
                isReply = true,
                silent = false,
                completed = true,
                listening = false,
                userTurn = UserTurn.NONE,
                awaiting = 0,
                speakerBusy = false,
                handsFree = true,
                closing = false,
                requireQuestion = true,
                isQuestion = true,
            ),
        )
        // closing 마커가 있으면 중복 사유 없이 closing marker 만 기록한다.
        assertEquals(
            "closing marker",
            TurnPolicy.followUpBlockReason(
                enabled = true,
                uiVisible = true,
                isReply = true,
                silent = false,
                completed = true,
                listening = false,
                userTurn = UserTurn.NONE,
                awaiting = 0,
                speakerBusy = false,
                handsFree = true,
                closing = true,
                requireQuestion = true,
                isQuestion = false,
            ),
        )
    }

    @Test
    fun 활성_대화_진행_중에만_화면_꺼짐을_막고_대기_상태에서는_푼다() {
        assertTrue(TurnPolicy.shouldKeepScreenOn(listening = true, followUpPending = false, speaking = false))
        assertTrue(TurnPolicy.shouldKeepScreenOn(listening = false, followUpPending = true, speaking = false))
        assertTrue(TurnPolicy.shouldKeepScreenOn(listening = false, followUpPending = false, speaking = true))
        assertTrue(TurnPolicy.shouldKeepScreenOn(listening = false, followUpPending = false, userTurn = UserTurn.CONFIRMING))
        assertTrue(TurnPolicy.shouldKeepScreenOn(listening = false, followUpPending = false, userTurn = UserTurn.SENDING))
        assertTrue(TurnPolicy.shouldKeepScreenOn(listening = false, followUpPending = false, awaiting = 1))
        assertTrue(TurnPolicy.shouldKeepScreenOn(listening = true, followUpPending = true, speaking = true))
        assertFalse(
            TurnPolicy.shouldKeepScreenOn(
                listening = false,
                followUpPending = false,
                speaking = false,
                userTurn = UserTurn.NONE,
                awaiting = 0,
            ),
        )
    }

    @Test
    fun 질문이나_확인_요청으로_끝나는_보고_문구만_정확히_감지한다() {
        val questions = listOf(
            "jarvis, 작업을 마쳤습니다. 커밋하고 푸시할까요?",
            "jarvis, 작업을 마쳤습니다. 커밋하고 푸시할까요？",
            "jarvis, 작업을 마쳤습니다. \"이대로 진행할까요?\"",
            "jarvis, 작업을 마쳤습니다. 커밋하고 푸시할까요.",
            "jarvis, 작업을 마쳤습니다. 다음 단계로 진행하시겠습니까.",
            "jarvis, 작업을 마쳤습니다. 어떤 방식으로 진행할지 알려 주세요.",
            "jarvis, 작업을 마쳤습니다. 진행 여부를 확인해주세요.",
            "jarvis, 작업을 마쳤습니다. 배포 여부를 선택해 주세요.",
            "jarvis, 작업을 마쳤습니다. 승인 여부 확인 부탁드립니다.",
            "네, 말씀하십시오.",
            "무엇을 도와드릴지 말씀해 주십시오.",
            "Build passed. Push now?",
        )
        for (q in questions) {
            assertTrue("질문·확인으로 감지돼야 함: $q", TurnPolicy.looksLikeQuestion(q))
        }

        val statements = listOf(
            "",
            "   ",
            "jarvis, 작업을 마쳤습니다.",
            "jarvis, 작업을 마쳤습니다. 빌드와 단위 테스트를 모두 통과했습니다.",
            "jarvis, 작업을 마쳤습니다. 수정 후 커밋하고 푸시했습니다.",
            "jarvis, 작업을 마쳤습니다. 변경 사항을 정리해 두었습니다.",
            "jarvis, 작업을 마쳤습니다. 자세한 로그는 참고 부탁드립니다.",
            "jarvis, 작업을 마쳤습니다. 요약 내용 이하 생략.",
        )
        for (s in statements) {
            assertFalse("일반 완료로 분류돼야 함: $s", TurnPolicy.looksLikeQuestion(s))
        }
    }

    @Test
    fun 보고_알림_이어_듣기는_질문이나_BLOCKED이면_바로_연다() {
        // 질문형 완료 보고
        assertTrue(
            TurnPolicy.shouldFollowUpAnnouncement(
                optionEnabled = true,
                silent = false,
                kind = Notice.Kind.DONE,
                spokenText = "jarvis, 작업을 마쳤습니다. 커밋하고 푸시할까요?",
            ),
        )
        // 확인 대기(BLOCKED) 보고는 문구가 물음표로 끝나지 않아도 연다(예: 도구 실행 허락).
        assertTrue(
            TurnPolicy.shouldFollowUpAnnouncement(
                optionEnabled = true,
                silent = false,
                kind = Notice.Kind.BLOCKED,
                spokenText = "demo-api의 claude-1, 확인을 기다립니다. Bash 실행을 허락할지 기다립니다",
            ),
        )
        // 일반 완료 보고는 열지 않는다.
        assertFalse(
            TurnPolicy.shouldFollowUpAnnouncement(
                optionEnabled = true,
                silent = false,
                kind = Notice.Kind.DONE,
                spokenText = "jarvis, 작업을 마쳤습니다. 빌드를 통과했습니다.",
            ),
        )
        // 옵션이 꺼져 있거나 소리 없는 시험이면 열지 않는다.
        assertFalse(
            TurnPolicy.shouldFollowUpAnnouncement(
                optionEnabled = false,
                silent = false,
                kind = Notice.Kind.BLOCKED,
                spokenText = "jarvis, 확인을 기다립니다. 진행할까요?",
            ),
        )
        assertFalse(
            TurnPolicy.shouldFollowUpAnnouncement(
                optionEnabled = true,
                silent = true,
                kind = Notice.Kind.BLOCKED,
                spokenText = "jarvis, 확인을 기다립니다. 진행할까요?",
            ),
        )
    }

    @Test
    fun 원문_마크다운에서_마지막_질문_문장만_정확히_추출하고_오탐을_막는다() {
        // 마크다운 강조·목록 뒤 질문
        assertEquals(
            "1단계 검증 착수를 진행할까요?",
            TurnPolicy.extractTrailingQuestion(
                "## 전수 조사\n- 항목 1 완료\n- 항목 2 완료\n\n**1단계 검증 착수**를 진행할까요?",
            ),
        )
        // 장식 구분선·맺음말 표시가 뒤에 붙어 있어도 원문 질문을 추출한다.
        assertEquals(
            "커밋하고 푸시할까요?",
            TurnPolicy.extractTrailingQuestion("검증 완료했습니다.\n커밋하고 푸시할까요?\n\n---\n<!-- end -->"),
        )
        // 줄바꿈으로 잘린 짧은 질문 꼬리는 직전 문맥과 합쳐 추출한다.
        assertEquals(
            "1단계 검증 착수를 진행할까요?",
            TurnPolicy.extractTrailingQuestion("조사 완료했습니다.\n\n1단계 검증 착수를\n진행할까요?"),
        )
        // 1,000자 넘는 긴 응답 끝의 질문도 앞부분 잘림 없이 추출한다.
        val longWithQuestion = "세부 조사 항목을 정리했습니다. ".repeat(80) + "\n\n1단계 검증 착수를 진행할까요?"
        assertEquals("1단계 검증 착수를 진행할까요?", TurnPolicy.extractTrailingQuestion(longWithQuestion))

        // 앞쪽 수사적 질문 뒤 평서문으로 끝나면 질문이 아니다.
        assertEquals(
            null,
            TurnPolicy.extractTrailingQuestion("왜 실패했을까요? 원인은 캐시 키 누락이었고 수정해서 테스트를 통과했습니다."),
        )
        assertEquals(
            null,
            TurnPolicy.extractTrailingQuestion("무엇이 달라졌을까요? 응답 시간이 30% 줄어들었습니다."),
        )
        assertEquals(
            null,
            TurnPolicy.extractTrailingQuestion("어떻게 고쳤을까요? 캐시 키를 분리했습니다."),
        )
        assertEquals(
            null,
            TurnPolicy.extractTrailingQuestion("테스트를 통과했습니다. (상세 로그는 생략합니다.)"),
        )
        // 코드 블록 안의 물음표나 URL 쿼리 물음표는 질문이 아니다.
        assertEquals(
            null,
            TurnPolicy.extractTrailingQuestion("수정했습니다.\n```kotlin\nval prompt = \"진행할까요?\"\n```"),
        )
        assertEquals(
            null,
            TurnPolicy.extractTrailingQuestion("릴리즈를 올렸습니다. https://example.com/build?id=22"),
        )
    }

    @Test
    fun twin_메타데이터_꼬리줄과_질문_뒤_부연_문장이_붙어도_원문_질문을_놓치지_않는다() {
        // /twin 대괄호+백틱 메타데이터 꼬리 줄
        assertEquals(
            "이 두 가지(특히 1번 KV 최적화나 2번 Step 3 통합)까지 이번 !1285에 이어서 반영할까요?",
            TurnPolicy.extractTrailingQuestion(
                "### 개선 여지\n1. KV 캐시 적용\n\n이 두 가지(특히 1번 KV 최적화나 2번 Step 3 통합)까지 이번 `!1285`에 이어서 반영할까요?\n\n`[conversation_id=c_f57f1b46f4e5cf38 | model=4 Neon | device=sam-p14s]`",
            ),
        )
        // /twin 대괄호 없는 백틱+구분선 메타데이터 꼬리 줄
        assertEquals(
            "바로 1단계부터 진행할까요?",
            TurnPolicy.extractTrailingQuestion(
                "확인 완료했습니다.\n\n바로 1단계부터 진행할까요?\n\n---\n`conversation_id=c_a28e2dabe547d87a` | `model=4 Neon` | `device=sam-p14s`",
            ),
        )
        // /twin 중점(·) 구분 메타데이터 꼬리 줄
        assertEquals(
            "변경 사항을 릴리즈 빌드해 로컬 바이너리에 바로 반영할까요?",
            TurnPolicy.extractTrailingQuestion(
                "테스트 224건 통과했습니다.\n\n변경 사항을 릴리즈 빌드해 로컬 바이너리에 바로 반영할까요?\n\n`conversation_id=c_d06ea6618d26e6ca` · `model=4 Neon` · `device=sam-p14s`",
            ),
        )
        // 질문 바로 뒤 짧은 부연 평서문 1문장
        assertEquals(
            "이 바뀐 계획으로 워커 수정을 새 브랜치에서 시작할까요?",
            TurnPolicy.extractTrailingQuestion(
                "조사를 마쳤습니다.\n\n이 바뀐 계획으로 워커 수정을 새 브랜치에서 시작할까요? 내용은 워커 수정, 가짜 에이전트 수정, 그 뒤 1284 닫기입니다.",
            ),
        )
        assertEquals(
            "MR !72 브랜치에 푸시할까요?",
            TurnPolicy.extractTrailingQuestion(
                "확인 완료.\n\nMR !72 브랜치에 푸시할까요? 푸시하면 스테이징에 자동으로 올라가고, 13466이 404로 나오는지 제가 브라우저로 확인할게요.",
            ),
        )
        // 질문 바로 뒤 괄호 참고문
        assertEquals(
            "이 변경을 커밋하고 origin/main에 푸시할까요?",
            TurnPolicy.extractTrailingQuestion(
                "검증을 마쳤습니다.\n\n이 변경을 커밋하고 `origin/main`에 푸시할까요? *(참고: `resident/**`만 바뀌므로 앱 릴리즈 빌드는 새로 돌지 않습니다.)*",
            ),
        )
        // 원문 기준 질문형 보고 판정에서도 동일하게 true 로 감지된다.
        assertTrue(
            TurnPolicy.isQuestionAnnouncement(
                kind = Notice.Kind.DONE,
                spokenText = "성능전수조사, 작업을 마쳤습니다. 워커와 가짜 에이전트 수정 후 1284를 닫는 계획입니다.",
                rawDetail = "이 바뀐 계획으로 워커 수정을 새 브랜치에서 시작할까요? 내용은 워커 수정, 가짜 에이전트 수정, 그 뒤 1284 닫기입니다.",
            ),
        )
    }

    @Test
    fun 질문형_보고_판정은_요약문이_평서문이거나_비어_있어도_원문_기준으로_감지한다() {
        val rawQuestion = "## 조사 완료\n- 항목 정리 끝\n\n1단계 검증 착수를 진행할까요?"
        // 요약이 꺼져 있거나 평서문으로 읽혀도 원문 끝이 질문이면 질문형 보고로 판정한다.
        assertTrue(
            TurnPolicy.isQuestionAnnouncement(
                kind = Notice.Kind.DONE,
                spokenText = "clara-apm-dispatcher, 작업을 마쳤습니다.",
                rawDetail = rawQuestion,
            ),
        )
        assertTrue(
            TurnPolicy.shouldFollowUpAnnouncement(
                optionEnabled = true,
                silent = false,
                kind = Notice.Kind.DONE,
                spokenText = "clara-apm-dispatcher, 작업을 마쳤습니다. 결과를 정리해 두었습니다.",
                rawDetail = rawQuestion,
            ),
        )
        // 요약문과 원문 모두 평서문이면 열지 않는다.
        assertFalse(
            TurnPolicy.shouldFollowUpAnnouncement(
                optionEnabled = true,
                silent = false,
                kind = Notice.Kind.DONE,
                spokenText = "clara-apm-dispatcher, 작업을 마쳤습니다. 빌드를 통과했습니다.",
                rawDetail = "전체 빌드와 테스트가 모두 통과했습니다.",
            ),
        )
        // 원문이 다음 단계 예고(비질문)면 요약문이 잘못 질문형으로 나와도 원문 기준으로 비질문 판정한다.
        val nextStepPreview = "!1273 확인·머지 후 말씀해 주시면 MR 5(후속 정리)로 이어서 진행하겠습니다."
        assertEquals(null, TurnPolicy.extractTrailingQuestion(nextStepPreview))
        assertFalse(
            TurnPolicy.isQuestionAnnouncement(
                kind = Notice.Kind.DONE,
                spokenText = "clara-server, 작업을 마쳤습니다. 1273 확인·머지 후 MR 5로 이어서 진행할까요?",
                rawDetail = nextStepPreview,
            ),
        )
        assertFalse(
            TurnPolicy.shouldFollowUpAnnouncement(
                optionEnabled = true,
                silent = false,
                kind = Notice.Kind.DONE,
                spokenText = "clara-server, 작업을 마쳤습니다. 1273 확인·머지 후 MR 5로 이어서 진행할까요?",
                rawDetail = nextStepPreview,
            ),
        )
    }

    @Test
    fun 이어_듣기가_꺼져_있어도_질문형_응답이면_마이크를_열고_평서문과_closing은_막는다() {
        // 이어 듣기 OFF + 질문형 응답: 허용
        assertTrue(
            TurnPolicy.shouldFollowUp(
                enabled = false,
                uiVisible = true,
                isReply = true,
                silent = false,
                completed = true,
                listening = false,
                userTurn = UserTurn.NONE,
                awaiting = 0,
                speakerBusy = false,
                handsFree = false,
                closing = false,
                requireQuestion = false,
                isQuestion = true,
                allowQuestionWhenDisabled = true,
            ),
        )
        // 이어 듣기 OFF + 평서문 응답: 차단
        assertEquals(
            "enabled=false, notQuestion",
            TurnPolicy.followUpBlockReason(
                enabled = false,
                uiVisible = true,
                isReply = true,
                silent = false,
                completed = true,
                listening = false,
                userTurn = UserTurn.NONE,
                awaiting = 0,
                speakerBusy = false,
                handsFree = false,
                closing = false,
                requireQuestion = false,
                isQuestion = false,
                allowQuestionWhenDisabled = true,
            ),
        )
        // 이어 듣기 OFF + 질문형이지만 closing 마커 있음: 차단
        assertEquals(
            "closing marker",
            TurnPolicy.followUpBlockReason(
                enabled = false,
                uiVisible = true,
                isReply = true,
                silent = false,
                completed = true,
                listening = false,
                userTurn = UserTurn.NONE,
                awaiting = 0,
                speakerBusy = false,
                handsFree = false,
                closing = true,
                requireQuestion = false,
                isQuestion = true,
                allowQuestionWhenDisabled = true,
            ),
        )
    }

    @Test
    fun 원격_메타데이터_꼬리표가_붙은_질문_응답도_질문형으로_추출하고_음성에서_제거한다() {
        val raw = """
            아직 안 돌고 있습니다. ci.yml은 main 브랜치 푸시 시 Android Release 빌드와 GitHub Release를 실행하도록 돼 있는데, 방금 수정한 6개 파일이 아직 로컬에만 있고 커밋·푸시되지 않았습니다.

            지금 바로 커밋하고 main에 푸시해서 릴리즈 파이프라인을 돌릴까요?

            (remote: c_7d167419a5d39d43, 4 Neon, sam-p14s)
        """.trimIndent()
        assertEquals(
            "지금 바로 커밋하고 main에 푸시해서 릴리즈 파이프라인을 돌릴까요?",
            TurnPolicy.extractTrailingQuestion(raw),
        )
        assertTrue(
            TurnPolicy.isQuestionAnnouncement(
                kind = Notice.Kind.DONE,
                spokenText = "jarvis, 작업을 마쳤습니다. 수정한 6개 파일이 아직 로컬에만 있습니다.",
                rawDetail = raw,
            ),
        )
        assertFalse(Speakable.clean(raw).contains("remote:"))
    }

    @Test
    fun 보류_보고_알림의_라이브_상태_가드는_작업_재개와_세션_종료와_확인_해제를_폐기한다() {
        // 연결 끊김·스냅샷 미도착(liveStateKnown=false)일 때는 오탐 방지를 위해 폐기하지 않는다.
        assertEquals(
            null,
            TurnPolicy.staleAnnouncementReason(
                kind = Notice.Kind.DONE,
                liveStatus = null,
                sessionPresent = false,
                liveStateKnown = false,
            ),
        )
        // 세션이 목록에서 사라졌으면 DONE/BLOCKED 모두 폐기
        assertEquals(
            "세션 종료",
            TurnPolicy.staleAnnouncementReason(
                kind = Notice.Kind.DONE,
                liveStatus = null,
                sessionPresent = false,
                liveStateKnown = true,
            ),
        )
        // DONE 알림 대기 중 세션이 새 지시를 받아 WORKING으로 돌아갔으면 폐기
        assertEquals(
            "세션 작업 재개",
            TurnPolicy.staleAnnouncementReason(
                kind = Notice.Kind.DONE,
                liveStatus = HudSession.Status.WORKING,
                sessionPresent = true,
                liveStateKnown = true,
            ),
        )
        // DONE 알림은 현재 DONE 또는 IDLE(PC 탭 확인·working->idle 직행)이면 유효
        assertEquals(
            null,
            TurnPolicy.staleAnnouncementReason(
                kind = Notice.Kind.DONE,
                liveStatus = HudSession.Status.DONE,
                sessionPresent = true,
                liveStateKnown = true,
            ),
        )
        assertEquals(
            null,
            TurnPolicy.staleAnnouncementReason(
                kind = Notice.Kind.DONE,
                liveStatus = HudSession.Status.IDLE,
                sessionPresent = true,
                liveStateKnown = true,
            ),
        )
        // BLOCKED 알림은 현재 BLOCKED일 때만 유효, IDLE/DONE/WORKING이면 폐기
        assertEquals(
            null,
            TurnPolicy.staleAnnouncementReason(
                kind = Notice.Kind.BLOCKED,
                liveStatus = HudSession.Status.BLOCKED,
                sessionPresent = true,
                liveStateKnown = true,
            ),
        )
        assertEquals(
            "세션 작업 재개",
            TurnPolicy.staleAnnouncementReason(
                kind = Notice.Kind.BLOCKED,
                liveStatus = HudSession.Status.WORKING,
                sessionPresent = true,
                liveStateKnown = true,
            ),
        )
        assertEquals(
            "확인 대기 해제(IDLE)",
            TurnPolicy.staleAnnouncementReason(
                kind = Notice.Kind.BLOCKED,
                liveStatus = HudSession.Status.IDLE,
                sessionPresent = true,
                liveStateKnown = true,
            ),
        )
        assertEquals(
            "확인 대기 해제(DONE)",
            TurnPolicy.staleAnnouncementReason(
                kind = Notice.Kind.BLOCKED,
                liveStatus = HudSession.Status.DONE,
                sessionPresent = true,
                liveStateKnown = true,
            ),
        )
    }

    @Test
    fun 내장_스피커와_화면_켜짐_잠금해제_상태의_질문_보고는_수동_오버레이_표시_대상이다() {
        assertTrue(
            TurnPolicy.shouldShowPassiveOverlayForAnnouncement(
                candidateFollowUp = true,
                uiVisible = false,
                bluetoothAudioConnected = false,
                screenInteractiveUnlocked = true,
            ),
        )
        // 이미 HUD 나 오버레이가 보이면 중복으로 띄우지 않는다.
        assertFalse(
            TurnPolicy.shouldShowPassiveOverlayForAnnouncement(
                candidateFollowUp = true,
                uiVisible = true,
                bluetoothAudioConnected = false,
                screenInteractiveUnlocked = true,
            ),
        )
        // 블루투스 연결 상태는 핸즈프리 경로를 타므로 오버레이를 띄우지 않는다.
        assertFalse(
            TurnPolicy.shouldShowPassiveOverlayForAnnouncement(
                candidateFollowUp = true,
                uiVisible = false,
                bluetoothAudioConnected = true,
                screenInteractiveUnlocked = true,
            ),
        )
        // 화면이 꺼져 있거나 잠겨 있으면 오버레이는 띄우지 않고 핸즈프리 이어 듣기 경로를 사용한다.
        assertFalse(
            TurnPolicy.shouldShowPassiveOverlayForAnnouncement(
                candidateFollowUp = true,
                uiVisible = false,
                bluetoothAudioConnected = false,
                screenInteractiveUnlocked = false,
            ),
        )
        // 일반 비질문 보고는 띄우지 않는다.
        assertFalse(
            TurnPolicy.shouldShowPassiveOverlayForAnnouncement(
                candidateFollowUp = false,
                uiVisible = false,
                bluetoothAudioConnected = false,
                screenInteractiveUnlocked = true,
            ),
        )
    }

    @Test
    fun 내장_스피커에서_화면이_꺼져_있거나_잠겨_있어도_질문_보고는_핸즈프리_이어_듣기를_허용한다() {
        // 내장 스피커 + 화면 꺼짐/잠금 + 질문 보고 -> 핸즈프리 이어 듣기 허용
        assertTrue(
            TurnPolicy.shouldHandsFreeFollowUpAnnouncement(
                candidateFollowUp = true,
                uiVisible = false,
                bluetoothAudioConnected = false,
                screenInteractiveUnlocked = false,
            ),
        )
        // 블루투스 오디오 연결 시 화면 상태와 무관하게 핸즈프리 허용
        assertTrue(
            TurnPolicy.shouldHandsFreeFollowUpAnnouncement(
                candidateFollowUp = true,
                uiVisible = false,
                bluetoothAudioConnected = true,
                screenInteractiveUnlocked = true,
            ),
        )
        // 화면 켜짐 + 잠금 해제 + 패시브 오버레이 표시 성공 시에도 질문 보고는 핸즈프리 이어 듣기를 허용한다.
        assertTrue(
            TurnPolicy.shouldHandsFreeFollowUpAnnouncement(
                candidateFollowUp = true,
                uiVisible = false,
                bluetoothAudioConnected = false,
                screenInteractiveUnlocked = true,
                passiveOverlayRequested = true,
            ),
        )
        // 화면 켜짐 + 잠금 해제 + 오버레이 미지원(실패) 시에도 허용한다.
        assertTrue(
            TurnPolicy.shouldHandsFreeFollowUpAnnouncement(
                candidateFollowUp = true,
                uiVisible = false,
                bluetoothAudioConnected = false,
                screenInteractiveUnlocked = true,
                passiveOverlayRequested = false,
            ),
        )
        // 화면 켜짐 + 이미 HUD/오버레이가 보이는 상태에서 질문 보고는 낭독 중 오버레이가 내려가도 허용되도록 true.
        assertTrue(
            TurnPolicy.shouldHandsFreeFollowUpAnnouncement(
                candidateFollowUp = true,
                uiVisible = true,
                bluetoothAudioConnected = false,
                screenInteractiveUnlocked = true,
            ),
        )
        // 비질문 보고는 허용하지 않는다.
        assertFalse(
            TurnPolicy.shouldHandsFreeFollowUpAnnouncement(
                candidateFollowUp = false,
                uiVisible = false,
                bluetoothAudioConnected = false,
                screenInteractiveUnlocked = false,
            ),
        )
    }

    @Test
    fun 인용구_메타데이터_줄이_붙은_질문_응답도_질문_보고로_정확히_판정한다() {
        val raw = """
            로그만으로 단정할 수 없습니다.

            질문 판별 조건을 좁히거나 진단 로그에 이어 듣기 판정 근거를 남기도록 보강해 드릴까요?

            > `conversation_id=c_b674227dce7d170e` | `model=4 Neon High` | `device=sam-p14s`
        """.trimIndent()
        assertEquals(
            "질문 판별 조건을 좁히거나 진단 로그에 이어 듣기 판정 근거를 남기도록 보강해 드릴까요?",
            TurnPolicy.extractTrailingQuestion(raw),
        )
        assertTrue(
            TurnPolicy.isQuestionAnnouncement(
                kind = Notice.Kind.DONE,
                spokenText = "자비스 - 개발, 질문 판별 조건을 보강해 드릴까요?",
                rawDetail = raw,
            ),
        )
    }

    @Test
    fun 질문_보고_낭독_도중_화면이_꺼지거나_잠기면_핸즈프리_이어_듣기로_승격한다() {
        // 시작 시 패시브 오버레이로 출발(initialHandsFree=false)했으나 낭독 중 화면이 꺼지거나 잠김 -> true 승격
        assertTrue(
            TurnPolicy.resolveFollowUpHandsFree(
                initialHandsFree = false,
                fromAnnouncement = true,
                isQuestion = true,
                bluetoothAudioConnected = false,
                screenInteractiveUnlocked = false,
            ),
        )
        // 낭독 중 블루투스 연결 시에도 true 승격
        assertTrue(
            TurnPolicy.resolveFollowUpHandsFree(
                initialHandsFree = false,
                fromAnnouncement = true,
                isQuestion = true,
                bluetoothAudioConnected = true,
                screenInteractiveUnlocked = true,
            ),
        )
        // 화면이 켜진 채 패시브 오버레이가 도중에 숨겨져 uiVisible=false 가 되더라도 질문 보고를 끝까지 들었으면 허용한다.
        val promoted = TurnPolicy.resolveFollowUpHandsFree(
            initialHandsFree = false,
            fromAnnouncement = true,
            isQuestion = true,
            bluetoothAudioConnected = false,
            screenInteractiveUnlocked = true,
        )
        assertTrue(promoted)
        assertEquals(
            null,
            TurnPolicy.followUpBlockReason(
                enabled = true,
                uiVisible = false,
                isReply = true,
                silent = false,
                completed = true,
                listening = false,
                userTurn = UserTurn.NONE,
                awaiting = 0,
                speakerBusy = false,
                handsFree = promoted,
                isQuestion = true,
            ),
        )
        // 코어 탭 취소(completed=false)나 옵션 꺼짐(enabled=false)이면 질문 보고라도 차단한다.
        assertTrue(
            TurnPolicy.followUpBlockReason(
                enabled = true,
                uiVisible = false,
                isReply = true,
                silent = false,
                completed = false,
                listening = false,
                userTurn = UserTurn.NONE,
                awaiting = 0,
                speakerBusy = false,
                handsFree = promoted,
                isQuestion = true,
            )!!.contains("completed=false"),
        )
        assertTrue(
            TurnPolicy.followUpBlockReason(
                enabled = false,
                uiVisible = false,
                isReply = true,
                silent = false,
                completed = true,
                listening = false,
                userTurn = UserTurn.NONE,
                awaiting = 0,
                speakerBusy = false,
                handsFree = promoted,
                isQuestion = true,
            )!!.contains("enabled=false"),
        )
        // 일반 대화 응답(fromAnnouncement=false)이나 비질문 보고는 승격하지 않는다.
        assertFalse(
            TurnPolicy.resolveFollowUpHandsFree(
                initialHandsFree = false,
                fromAnnouncement = false,
                isQuestion = true,
                bluetoothAudioConnected = false,
                screenInteractiveUnlocked = false,
            ),
        )
        assertFalse(
            TurnPolicy.resolveFollowUpHandsFree(
                initialHandsFree = false,
                fromAnnouncement = true,
                isQuestion = false,
                bluetoothAudioConnected = false,
                screenInteractiveUnlocked = false,
            ),
        )
    }

    @Test
    fun 클로드_선택지_응답_끝문장은_질문_보고로_정확히_감지한다() {
        val raw = """
            **그래서 이렇게 나누면 좋겠어요**
            - 크롬은 플레이라이트로 해요.
            - 계산기 같은 다른 앱은, 일하는 동안만 접근성 스위치를 켜요.

            **고르기**
            1. **작은 시험 먼저** (추천). 플레이라이트를 데몬에 잠깐 붙여서, 제가 만든 시험 페이지의 단추만 눌러 보게 해요.
            2. 시험 없이 바로 만들기. Gemini가 도구를 못 알아보면 헛일이 돼요.

            1번대로 데몬 설정에 플레이라이트를 잠깐 넣고 데몬을 다시 켜서, 쓰시는 크롬에서 제 시험 페이지로 시험해 볼까요?
        """.trimIndent()
        assertEquals(
            "1번대로 데몬 설정에 플레이라이트를 잠깐 넣고 데몬을 다시 켜서, 쓰시는 크롬에서 제 시험 페이지로 시험해 볼까요?",
            TurnPolicy.extractTrailingQuestion(raw),
        )
        assertTrue(
            TurnPolicy.isQuestionAnnouncement(
                kind = Notice.Kind.DONE,
                spokenText = "gemini desktop sync, 1번대로 시험해 볼까요?",
                rawDetail = raw,
            ),
        )
    }

    @Test
    fun 질문_뒤에_짧은_선택지_목록이_이어진_응답을_감지하고_비질문과_장문_목록은_거른다() {
        // 번호 선택지 목록
        assertEquals(
            "어떤 방식으로 진행할까요?",
            TurnPolicy.extractTrailingQuestion(
                "준비를 마쳤습니다.\n\n어떤 방식으로 진행할까요?\n\n1. 작은 시험 먼저 (추천)\n2. 바로 본 구현 진행",
            ),
        )
        // 불릿 선택지 목록(들여쓴 연속 줄 포함)
        assertEquals(
            "어느 쪽으로 적용할까요?",
            TurnPolicy.extractTrailingQuestion(
                "변경안을 정리했습니다. 어느 쪽으로 적용할까요?\n- A안: 최소 수정만 반영\n  기존 정책은 유지합니다.\n- B안: 전체 정리 후 반영",
            ),
        )
        // 평서문 뒤 목록은 비질문
        assertEquals(
            null,
            TurnPolicy.extractTrailingQuestion(
                "수정을 마쳤습니다.\n- 항목 1\n- 항목 2",
            ),
        )
        // 수사적 질문 뒤 원인 목록은 비질문
        assertEquals(
            null,
            TurnPolicy.extractTrailingQuestion(
                "왜 실패했을까요?\n- 원인 1: 캐시 만료\n- 원인 2: 타임아웃",
            ),
        )
        // 6개 초과 장문 목록은 오탐 방지를 위해 제외
        assertEquals(
            null,
            TurnPolicy.extractTrailingQuestion(
                "확인할까요?\n1. 하나\n2. 둘\n3. 셋\n4. 넷\n5. 다섯\n6. 여섯",
            ),
        )
    }

    @Test
    fun 메인_HUD가_포그라운드에_열려_있거나_잠금_상태이면_직접_호출_오버레이를_띄우지_않는다() {
        // 화면 켜짐 + 잠금 해제 + 메인 HUD 미표시 -> 하단 오버레이 표시
        assertTrue(
            TurnPolicy.shouldShowAssistantOverlay(
                screenInteractiveUnlocked = true,
                hudVisible = false,
                quiet = false,
            ),
        )
        // 메인 HUD 가 이미 포그라운드에 열려 있으면 중복 오버레이를 띄우지 않는다.
        assertFalse(
            TurnPolicy.shouldShowAssistantOverlay(
                screenInteractiveUnlocked = true,
                hudVisible = true,
                quiet = false,
            ),
        )
        // 화면이 꺼져 있거나 잠겨 있으면 오버레이를 띄우지 않는다.
        assertFalse(
            TurnPolicy.shouldShowAssistantOverlay(
                screenInteractiveUnlocked = false,
                hudVisible = false,
                quiet = false,
            ),
        )
        // 무음 시험 호출이면 오버레이를 띄우지 않는다.
        assertFalse(
            TurnPolicy.shouldShowAssistantOverlay(
                screenInteractiveUnlocked = true,
                hudVisible = false,
                quiet = true,
            ),
        )
    }
}
