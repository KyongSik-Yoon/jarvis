package com.ksyoon.jarvis

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalAudioPolicyTest {
    @Test
    fun 통화_벨소리_음성통신_타앱마이크_사용중에는_보류_사유를_반환하고_일반모드는_허용한다() {
        assertEquals("전화 통화 중", ExternalAudioPolicy.busyReason(AudioManager.MODE_IN_CALL, hasExternalRecording = false))
        assertEquals("전화 벨소리 울리는 중", ExternalAudioPolicy.busyReason(AudioManager.MODE_RINGTONE, hasExternalRecording = false))
        assertEquals("통화 확인 중", ExternalAudioPolicy.busyReason(AudioManager.MODE_CALL_SCREENING, hasExternalRecording = false))
        assertEquals("다른 앱 음성 통신 중", ExternalAudioPolicy.busyReason(AudioManager.MODE_IN_COMMUNICATION, hasExternalRecording = false))
        assertEquals("다른 앱 마이크 사용 중", ExternalAudioPolicy.busyReason(AudioManager.MODE_NORMAL, hasExternalRecording = true))
        // 일반 미디어 재생(음악·팟캐스트 등)은 MODE_NORMAL + 외부 마이크 미사용이므로 덕킹 재생을 허용한다.
        assertNull(ExternalAudioPolicy.busyReason(AudioManager.MODE_NORMAL, hasExternalRecording = false))
        // 자비스 호출어 대기가 스스로 MODE_IN_COMMUNICATION 을 잡은 상태는 외부 점유로 오판하지 않는다.
        assertNull(ExternalAudioPolicy.busyReason(AudioManager.MODE_IN_COMMUNICATION, hasExternalRecording = false, ownCommunicationMode = true))
        // 단, 자비스 통신 모드 중에도 실제 통화나 타 앱 녹음이 있으면 여전히 보류한다.
        assertEquals("전화 통화 중", ExternalAudioPolicy.busyReason(AudioManager.MODE_IN_CALL, hasExternalRecording = false, ownCommunicationMode = true))
        assertEquals("다른 앱 마이크 사용 중", ExternalAudioPolicy.busyReason(AudioManager.MODE_IN_COMMUNICATION, hasExternalRecording = true, ownCommunicationMode = true))
    }

    @Test
    fun 자비스_호출어_세션과_묵음_세션은_외부_녹음에서_제외하고_실제_타앱_녹음만_감지한다() {
        val ownId = 42
        val ownOnly = listOf(ExternalAudioPolicy.RecordingEntry(sessionId = ownId, silenced = false))
        assertFalse(ExternalAudioPolicy.hasExternalRecording(ownOnly, ownSessionId = ownId))

        // 백그라운드에 밀려 묵음 처리된 타 앱 유령 세션은 무시한다.
        val silencedExternal = listOf(
            ExternalAudioPolicy.RecordingEntry(sessionId = ownId, silenced = false),
            ExternalAudioPolicy.RecordingEntry(sessionId = 99, silenced = true),
        )
        assertFalse(ExternalAudioPolicy.hasExternalRecording(silencedExternal, ownSessionId = ownId))

        // 프라티카 등 다른 앱이 실제로 마이크를 열고 있으면 감지한다.
        val activeExternal = listOf(
            ExternalAudioPolicy.RecordingEntry(sessionId = ownId, silenced = false),
            ExternalAudioPolicy.RecordingEntry(sessionId = 105, silenced = false),
        )
        assertTrue(ExternalAudioPolicy.hasExternalRecording(activeExternal, ownSessionId = ownId))

        // 호출어 대기가 꺼져 있을 때(ownSessionId == AUDIO_SESSION_ID_GENERATE == 0)도 타 앱 녹음을 감지한다.
        val externalOnly = listOf(ExternalAudioPolicy.RecordingEntry(sessionId = 105, silenced = false))
        assertTrue(ExternalAudioPolicy.hasExternalRecording(externalOnly, ownSessionId = AudioManager.AUDIO_SESSION_ID_GENERATE))
        assertFalse(ExternalAudioPolicy.hasExternalRecording(emptyList(), ownSessionId = AudioManager.AUDIO_SESSION_ID_GENERATE))

        // 호출어 대기 해제 직후 유예 구간에는 방금 닫은 자비스 세션 ID(recentOwnSessionId)를 타 앱 녹음으로 오탐하지 않는다.
        assertFalse(
            ExternalAudioPolicy.hasExternalRecording(
                ownOnly,
                ownSessionId = AudioManager.AUDIO_SESSION_ID_GENERATE,
                recentOwnSessionId = ownId,
            ),
        )
        // 단, 유예 중이라도 다른 앱의 녹음 세션은 여전히 감지한다.
        assertTrue(
            ExternalAudioPolicy.hasExternalRecording(
                activeExternal,
                ownSessionId = AudioManager.AUDIO_SESSION_ID_GENERATE,
                recentOwnSessionId = ownId,
            ),
        )
    }

    @Test
    fun 오디오_포커스_지연과_거절만_보류하고_승인은_즉시_재생한다() {
        assertFalse(ExternalAudioPolicy.shouldDeferForFocusResult(AudioManager.AUDIOFOCUS_REQUEST_GRANTED))
        assertTrue(ExternalAudioPolicy.shouldDeferForFocusResult(AudioManager.AUDIOFOCUS_REQUEST_DELAYED))
        assertTrue(ExternalAudioPolicy.shouldDeferForFocusResult(AudioManager.AUDIOFOCUS_REQUEST_FAILED))
    }

    @Test
    fun 속삭_종료_직후_유예_시간_안에만_재확인_대상을_판정한다() {
        assertFalse(ExternalAudioPolicy.isWithinPostListenGrace(elapsedSinceListenEndMs = -1L, graceWindowMs = 350L))
        assertTrue(ExternalAudioPolicy.isWithinPostListenGrace(elapsedSinceListenEndMs = 0L, graceWindowMs = 350L))
        assertTrue(ExternalAudioPolicy.isWithinPostListenGrace(elapsedSinceListenEndMs = 150L, graceWindowMs = 350L))
        assertTrue(ExternalAudioPolicy.isWithinPostListenGrace(elapsedSinceListenEndMs = 349L, graceWindowMs = 350L))
        assertFalse(ExternalAudioPolicy.isWithinPostListenGrace(elapsedSinceListenEndMs = 350L, graceWindowMs = 350L))
        assertFalse(ExternalAudioPolicy.isWithinPostListenGrace(elapsedSinceListenEndMs = 2_000L, graceWindowMs = 350L))
    }
}
