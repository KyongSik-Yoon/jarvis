package com.ksyoon.jarvis

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SpeakerAudioTest {
    @Test
    fun 응답_오디오_속성은_차량_HFP_전환을_막기_위해_USAGE_MEDIA와_CONTENT_TYPE_SPEECH를_쓴다() {
        assertEquals(AudioAttributes.USAGE_MEDIA, SpeakerAudio.RESPONSE_USAGE)
        assertEquals(AudioAttributes.CONTENT_TYPE_SPEECH, SpeakerAudio.RESPONSE_CONTENT_TYPE)
        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK, SpeakerAudio.RESPONSE_FOCUS_GAIN)
        assertNotEquals(AudioAttributes.USAGE_ASSISTANT, SpeakerAudio.RESPONSE_USAGE)
        assertNotEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, SpeakerAudio.RESPONSE_USAGE)
        assertNotEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING, SpeakerAudio.RESPONSE_USAGE)
    }

    @Test
    fun 오디오_모드와_라우팅_장치_타입_이름을_진단용으로_변환한다() {
        assertEquals("NORMAL", SpeakerAudio.audioModeName(AudioManager.MODE_NORMAL))
        assertEquals("IN_COMMUNICATION", SpeakerAudio.audioModeName(AudioManager.MODE_IN_COMMUNICATION))
        assertEquals("IN_CALL", SpeakerAudio.audioModeName(AudioManager.MODE_IN_CALL))
        assertEquals("BLUETOOTH_A2DP", SpeakerAudio.deviceTypeName(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertEquals("BLUETOOTH_SCO", SpeakerAudio.deviceTypeName(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertEquals("BUILTIN_SPEAKER", SpeakerAudio.deviceTypeName(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
    }

    @Test
    fun 기기_TTS_재연결_재시도는_재생_시작_전_첫_실패에서만_1회_허용한다() {
        assertEquals(true, SpeakerAudio.shouldRetryTts(started = false, retried = false))
        assertEquals(false, SpeakerAudio.shouldRetryTts(started = true, retried = false))
        assertEquals(false, SpeakerAudio.shouldRetryTts(started = false, retried = true))
        assertEquals(false, SpeakerAudio.shouldRetryTts(started = true, retried = true))
    }

    @Test
    fun 실제_A2DP_복귀_확인_전에는_기다리고_복귀_후에는_안정화_여유까지_채워야_시작한다() {
        val scoSnap = AudioRouteSnapshot(
            mode = AudioManager.MODE_NORMAL,
            commDeviceType = AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            hasA2dpOutput = true,
            mediaTargetTypes = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO),
        )
        val commClearedButStillScoTarget = AudioRouteSnapshot(
            mode = AudioManager.MODE_NORMAL,
            commDeviceType = AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
            hasA2dpOutput = true,
            mediaTargetTypes = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO),
        )
        val a2dpRestored = AudioRouteSnapshot(
            mode = AudioManager.MODE_NORMAL,
            commDeviceType = AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
            hasA2dpOutput = true,
            mediaTargetTypes = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP),
        )

        val t0 = 10_000L
        assertEquals(true, SpeakerAudio.shouldWaitForA2dp(scoSnap, lastScoReleasedAtMs = 0L, nowMs = t0))
        assertEquals(true, SpeakerAudio.shouldWaitForA2dp(a2dpRestored, lastScoReleasedAtMs = t0 - 60L, nowMs = t0))
        // 평상시 A2DP 유지 상태(최근 SCO 해제 없음)는 대기 없이 즉시 통과한다.
        assertEquals(false, SpeakerAudio.shouldWaitForA2dp(a2dpRestored, lastScoReleasedAtMs = 0L, nowMs = t0))
        assertEquals(false, SpeakerAudio.shouldWaitForA2dp(a2dpRestored, lastScoReleasedAtMs = t0 - 5_000L, nowMs = t0))

        // commDevice 가 풀려도 mediaTargetTypes 가 아직 SCO 이면 A2DP 복귀로 보지 않는다.
        assertEquals(false, SpeakerAudio.isA2dpRouteRestored(commClearedButStillScoTarget))
        assertEquals(
            A2dpSettleDecision.WAIT_FOR_A2DP,
            SpeakerAudio.evaluateA2dpSettle(commClearedButStillScoTarget, startedAtMs = t0, lastScoReleasedAtMs = t0 - 60L, a2dpConfirmedAtMs = -1L, nowMs = t0 + 200L),
        )

        // t0 + 300ms 에 A2DP 복귀가 확인되면 추가 안정화 여유(650ms)가 찰 때까지 WAIT_POST_SETTLE.
        assertEquals(true, SpeakerAudio.isA2dpRouteRestored(a2dpRestored))
        assertEquals(
            A2dpSettleDecision.WAIT_POST_SETTLE,
            SpeakerAudio.evaluateA2dpSettle(a2dpRestored, startedAtMs = t0, lastScoReleasedAtMs = t0 - 60L, a2dpConfirmedAtMs = t0 + 300L, nowMs = t0 + 850L),
        )
        // A2DP 확인(t0+300) 후 650ms 이상(t0+950) & 전체 최소 900ms 이상이면 READY.
        assertEquals(
            A2dpSettleDecision.READY,
            SpeakerAudio.evaluateA2dpSettle(a2dpRestored, startedAtMs = t0, lastScoReleasedAtMs = t0 - 60L, a2dpConfirmedAtMs = t0 + 300L, nowMs = t0 + 960L),
        )
        // 전환이 지연돼도 최대 상한(2000ms)을 넘기지 않고 READY 로 진행한다.
        assertEquals(
            A2dpSettleDecision.READY,
            SpeakerAudio.evaluateA2dpSettle(scoSnap, startedAtMs = t0, lastScoReleasedAtMs = t0, a2dpConfirmedAtMs = -1L, nowMs = t0 + SpeakerAudio.SCO_SETTLE_MAX_MS),
        )
    }

    @Test
    fun 실제_전화_통화중_MODE_IN_CALL에서는_A2DP_복귀를_기다리지_않는다() {
        val inCall = AudioRouteSnapshot(
            mode = AudioManager.MODE_IN_CALL,
            commDeviceType = AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            hasA2dpOutput = true,
            mediaTargetTypes = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO),
        )
        assertEquals(false, SpeakerAudio.shouldWaitForA2dp(inCall, lastScoReleasedAtMs = 1_000L, nowMs = 1_050L))
        assertEquals(
            A2dpSettleDecision.READY,
            SpeakerAudio.evaluateA2dpSettle(inCall, startedAtMs = 1_050L, lastScoReleasedAtMs = 1_000L, a2dpConfirmedAtMs = -1L, nowMs = 1_050L),
        )
    }
}
