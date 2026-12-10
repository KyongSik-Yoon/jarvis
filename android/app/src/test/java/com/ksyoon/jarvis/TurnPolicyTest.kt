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
    fun 듣는_중과_이어_듣기_대기_중에만_화면_꺼짐을_막는다() {
        assertTrue(TurnPolicy.shouldKeepScreenOn(listening = true, followUpPending = false))
        assertTrue(TurnPolicy.shouldKeepScreenOn(listening = false, followUpPending = true))
        assertTrue(TurnPolicy.shouldKeepScreenOn(listening = true, followUpPending = true))
        assertFalse(TurnPolicy.shouldKeepScreenOn(listening = false, followUpPending = false))
    }
}
