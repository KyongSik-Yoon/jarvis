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
        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, SpeakerAudio.RESPONSE_FOCUS_GAIN)
        assertNotEquals(AudioAttributes.USAGE_ASSISTANT, SpeakerAudio.RESPONSE_USAGE)
        assertNotEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, SpeakerAudio.RESPONSE_USAGE)
        assertNotEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING, SpeakerAudio.RESPONSE_USAGE)
    }

    @Test
    fun 응답_오디오_포커스_모드는_기본값이_잠시_멈추기이고_덕킹과_정확히_매핑된다() {
        assertEquals(ResponseAudioFocusMode.PAUSE, ResponseAudioFocusMode.DEFAULT)
        assertEquals(ResponseAudioFocusMode.PAUSE, ResponseAudioFocusMode.of(null))
        assertEquals(ResponseAudioFocusMode.PAUSE, ResponseAudioFocusMode.of("unknown"))
        assertEquals(ResponseAudioFocusMode.PAUSE, ResponseAudioFocusMode.of("pause"))
        assertEquals(ResponseAudioFocusMode.DUCK, ResponseAudioFocusMode.of("duck"))

        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, SpeakerAudio.focusGainFor(ResponseAudioFocusMode.PAUSE))
        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK, SpeakerAudio.focusGainFor(ResponseAudioFocusMode.DUCK))
        // 포커스 모드 전환과 무관하게 A2DP 유지를 위한 USAGE_MEDIA 속성은 변하지 않는다.
        assertEquals(AudioAttributes.USAGE_MEDIA, SpeakerAudio.RESPONSE_USAGE)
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

    @Test
    fun 차량_블루투스는_CAR_프로필로_이어폰은_빠른_HEADSET_프로필로_분리된다() {
        assertEquals(A2dpSettleProfile.CAR, SpeakerAudio.settleProfileFor(isCarUiMode = false, bluetoothDeviceNames = listOf("EV6")))
        assertEquals(A2dpSettleProfile.CAR, SpeakerAudio.settleProfileFor(isCarUiMode = false, bluetoothDeviceNames = listOf("KIA MOTORS")))
        assertEquals(A2dpSettleProfile.CAR, SpeakerAudio.settleProfileFor(isCarUiMode = false, bluetoothDeviceNames = listOf("My Car")))
        assertEquals(A2dpSettleProfile.CAR, SpeakerAudio.settleProfileFor(isCarUiMode = true, bluetoothDeviceNames = listOf("Unknown BT")))

        // 일반 이어폰 및 "car" 부분 문자열이 들어간 이름은 오탐하지 않고 HEADSET 프로필을 쓴다.
        assertEquals(A2dpSettleProfile.HEADSET, SpeakerAudio.settleProfileFor(isCarUiMode = false, bluetoothDeviceNames = listOf("soundcore C50i")))
        assertEquals(A2dpSettleProfile.HEADSET, SpeakerAudio.settleProfileFor(isCarUiMode = false, bluetoothDeviceNames = listOf("Galaxy Buds3 Pro")))
        assertEquals(A2dpSettleProfile.HEADSET, SpeakerAudio.settleProfileFor(isCarUiMode = false, bluetoothDeviceNames = listOf("Oscar Buds")))

        // HEADSET 프로필은 A2DP 확인 후 120ms & 전체 220ms 만에 즉시 READY (차량의 900ms 를 기다리지 않는다).
        val a2dpRestored = AudioRouteSnapshot(
            mode = AudioManager.MODE_NORMAL,
            commDeviceType = AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
            hasA2dpOutput = true,
            mediaTargetTypes = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP),
        )
        val t0 = 20_000L
        assertEquals(
            A2dpSettleDecision.WAIT_POST_SETTLE,
            SpeakerAudio.evaluateA2dpSettle(
                a2dpRestored,
                startedAtMs = t0,
                lastScoReleasedAtMs = t0 - 50L,
                a2dpConfirmedAtMs = t0 + 100L,
                nowMs = t0 + 180L,
                profile = A2dpSettleProfile.HEADSET,
            ),
        )
        assertEquals(
            A2dpSettleDecision.READY,
            SpeakerAudio.evaluateA2dpSettle(
                a2dpRestored,
                startedAtMs = t0,
                lastScoReleasedAtMs = t0 - 50L,
                a2dpConfirmedAtMs = t0 + 100L,
                nowMs = t0 + 230L,
                profile = A2dpSettleProfile.HEADSET,
            ),
        )
    }

    @Test
    fun 차에_재생_중_알림은_차량_A2DP로_소리가_나갈_때만_켠다() {
        assertEquals(true, SpeakerAudio.shouldAnnounceToCar(hasA2dpOutput = true, profile = A2dpSettleProfile.CAR))
        // 이어폰은 지금도 잘 들리므로 재생 버튼 동작을 건드리지 않는다.
        assertEquals(false, SpeakerAudio.shouldAnnounceToCar(hasA2dpOutput = true, profile = A2dpSettleProfile.HEADSET))
        // 차량 UI 모드라도 폰 스피커로 나가면 알릴 차가 없다.
        assertEquals(false, SpeakerAudio.shouldAnnounceToCar(hasA2dpOutput = false, profile = A2dpSettleProfile.CAR))
        assertEquals(
            true,
            SpeakerAudio.shouldAnnounceToCar(true, SpeakerAudio.settleProfileFor(isCarUiMode = false, bluetoothDeviceNames = listOf("EV6"))),
        )
    }

    @Test
    fun 준비_신호음은_블루투스_마이크로_들을_때만_통화_길로_낸다() {
        fun snap(mode: Int, comm: Int?) = AudioRouteSnapshot(mode, comm, hasA2dpOutput = true, mediaTargetTypes = null)
        assertEquals(true, SpeakerAudio.isListeningOverBluetooth(snap(AudioManager.MODE_IN_COMMUNICATION, AudioDeviceInfo.TYPE_BLUETOOTH_SCO)))
        assertEquals(true, SpeakerAudio.isListeningOverBluetooth(snap(AudioManager.MODE_IN_COMMUNICATION, AudioDeviceInfo.TYPE_BLE_HEADSET)))
        // 차에 연결돼 있어도 폰 마이크로 들으면 지금까지와 같다.
        assertEquals(false, SpeakerAudio.isListeningOverBluetooth(snap(AudioManager.MODE_NORMAL, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)))
        // 전화 통화에는 소리를 섞지 않는다.
        assertEquals(false, SpeakerAudio.isListeningOverBluetooth(snap(AudioManager.MODE_IN_CALL, AudioDeviceInfo.TYPE_BLUETOOTH_SCO)))
    }

    @Test
    fun 준비_신호음이_마이크로_돌아와도_말소리로_치지_않는다() {
        val loud = SpeechStartGate.SPEECH_DB + 5f
        val end = 1_000L + 500 + SpeechStartGate.ECHO_TAIL_MS
        // 신호음만 들리고 조용하면 끝까지 말이 시작되지 않은 것이다.
        val quiet = SpeechStartGate().apply { cuePlaying(1_000L, 500) }
        assertEquals(false, quiet.begin(1_400L))
        assertEquals(false, quiet.level(1_450L, loud))
        assertEquals(false, quiet.level(end + 60, -60f))
        // 신호음에 겹쳐 말을 시작했으면 신호음이 끝난 뒤 이어지는 소리로 한 번 알아챈다.
        val over = SpeechStartGate().apply { cuePlaying(1_000L, 500) }
        assertEquals(false, over.begin(1_400L))
        assertEquals(true, over.level(end, loud))
        assertEquals(false, over.level(end + 60, loud))
        // 신호음 뒤에 시작한 말과, 신호음이 없던 듣기는 곧바로 말소리다.
        assertEquals(true, SpeechStartGate().apply { cuePlaying(1_000L, 500) }.begin(end))
        assertEquals(true, SpeechStartGate().begin(1L))
    }
}
