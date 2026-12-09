package com.ksyoon.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Random

class WakeWordTest {
    @Test
    fun 워밍업과_임계값과_쿨다운을_지켜_호출어를_판정한다() {
        val d = WakeWordDetector(threshold = 0.5f, warmupChunks = 4, cooldownMs = 2_500L)
        // 워밍업 3청크 동안은 점수가 높아도 무시한다.
        assertFalse(d.feed(0.95f, 100L))
        assertFalse(d.feed(0.95f, 200L))
        assertFalse(d.feed(0.95f, 300L))
        // 4번째 청크부터 임계값 미만은 무시, 이상이면 감지.
        assertFalse(d.feed(0.49f, 400L))
        assertTrue(d.feed(0.55f, 500L))
        // 감지 직후에는 리셋 + 쿨다운으로 중복 트리거를 막는다.
        for (i in 1..10) {
            assertFalse(d.feed(0.99f, 500L + i * 100L))
        }
        // 쿨다운(2500ms)과 워밍업이 지나면 다시 감지할 수 있다.
        assertTrue(d.feed(0.75f, 3_500L))
    }

    @Test
    fun 절전_대기_모드에_따라_마이크와_웨이크락_여부를_정확히_가른다() {
        // 화면·충전 모드(기본): 화면 꺼지고 배터리 상태에서는 마이크·웨이크락 모두 0.
        assertTrue(WakeWordPolicy.shouldListenMic(WakeWordMode.SCREEN_OR_CHARGING, screenOn = true, charging = false, hudIdle = true, listening = false, speakerBusy = false))
        assertTrue(WakeWordPolicy.shouldListenMic(WakeWordMode.SCREEN_OR_CHARGING, screenOn = false, charging = true, hudIdle = true, listening = false, speakerBusy = false))
        assertFalse(WakeWordPolicy.shouldListenMic(WakeWordMode.SCREEN_OR_CHARGING, screenOn = false, charging = false, hudIdle = true, listening = false, speakerBusy = false))
        assertFalse(WakeWordPolicy.shouldHoldWakeLock(WakeWordMode.SCREEN_OR_CHARGING, screenOn = true, charging = false))
        assertFalse(WakeWordPolicy.shouldHoldWakeLock(WakeWordMode.SCREEN_OR_CHARGING, screenOn = false, charging = false))
        assertTrue(WakeWordPolicy.shouldHoldWakeLock(WakeWordMode.SCREEN_OR_CHARGING, screenOn = false, charging = true))

        // 충전 중만 모드: 화면이 켜져 있어도 배터리 상태에서는 대기하지 않는다.
        assertFalse(WakeWordPolicy.shouldListenMic(WakeWordMode.CHARGING_ONLY, screenOn = true, charging = false, hudIdle = true, listening = false, speakerBusy = false))
        assertTrue(WakeWordPolicy.shouldListenMic(WakeWordMode.CHARGING_ONLY, screenOn = false, charging = true, hudIdle = true, listening = false, speakerBusy = false))
        assertFalse(WakeWordPolicy.shouldHoldWakeLock(WakeWordMode.CHARGING_ONLY, screenOn = false, charging = false))

        // 항상 모드: 화면 꺼진 배터리에서도 대기하고 WakeLock 을 잡는다.
        assertTrue(WakeWordPolicy.shouldListenMic(WakeWordMode.ALWAYS, screenOn = false, charging = false, hudIdle = true, listening = false, speakerBusy = false))
        assertTrue(WakeWordPolicy.shouldHoldWakeLock(WakeWordMode.ALWAYS, screenOn = false, charging = false))
        assertFalse(WakeWordPolicy.shouldHoldWakeLock(WakeWordMode.ALWAYS, screenOn = true, charging = false))

        // 대화 중(듣기·말하기·비대기)에는 어느 모드에서도 마이크를 양보한다.
        assertFalse(WakeWordPolicy.shouldListenMic(WakeWordMode.ALWAYS, screenOn = true, charging = true, hudIdle = false, listening = false, speakerBusy = false))
        assertFalse(WakeWordPolicy.shouldListenMic(WakeWordMode.ALWAYS, screenOn = true, charging = true, hudIdle = true, listening = true, speakerBusy = false))
        assertFalse(WakeWordPolicy.shouldListenMic(WakeWordMode.ALWAYS, screenOn = true, charging = true, hudIdle = true, listening = false, speakerBusy = true))
    }

    @Test
    fun 블루투스_호출어_대기는_음악과_통화가_없을_때만_동작하고_화면꺼짐에서도_깨어있는다() {
        // 옵션 ON + 블루투스 연결 + 음악/통화 꺼짐 + 대기 상태 -> 블루투스 마이크 허용.
        assertTrue(
            WakeWordPolicy.shouldUseBluetoothMic(
                bluetoothOption = true,
                bluetoothConnected = true,
                mediaActive = false,
                inCall = false,
                hudIdle = true,
                listening = false,
                speakerBusy = false,
            ),
        )
        // 옵션 OFF, 미연결, 음악 재생 중, 통화 중, 대화 중에는 즉시 블루투스 마이크를 놓는다.
        assertFalse(WakeWordPolicy.shouldUseBluetoothMic(false, true, false, false, true, false, false))
        assertFalse(WakeWordPolicy.shouldUseBluetoothMic(true, false, false, false, true, false, false))
        assertFalse(WakeWordPolicy.shouldUseBluetoothMic(true, true, true, false, true, false, false))
        assertFalse(WakeWordPolicy.shouldUseBluetoothMic(true, true, false, true, true, false, false))
        assertFalse(WakeWordPolicy.shouldUseBluetoothMic(true, true, false, false, false, false, false))
        assertFalse(WakeWordPolicy.shouldUseBluetoothMic(true, true, false, false, true, true, false))
        assertFalse(WakeWordPolicy.shouldUseBluetoothMic(true, true, false, false, true, false, true))

        // 충전 중만 모드라도 이어폰 대기가 활성화된 동안에는 화면 꺼진 배터리에서 대기 + WakeLock 유지.
        assertTrue(WakeWordPolicy.shouldListenMic(WakeWordMode.CHARGING_ONLY, screenOn = false, charging = false, hudIdle = true, listening = false, speakerBusy = false, bluetoothWakeActive = true))
        assertTrue(WakeWordPolicy.shouldHoldWakeLock(WakeWordMode.CHARGING_ONLY, screenOn = false, charging = false, bluetoothWakeActive = true))
        assertFalse(WakeWordPolicy.shouldHoldWakeLock(WakeWordMode.CHARGING_ONLY, screenOn = true, charging = false, bluetoothWakeActive = true))
    }

    @Test
    fun 블루투스_제외_기기_목록은_기본이_비어있고_대소문자_무시_부분일치로_제외한다() {
        assertTrue(WakeWordPolicy.parseExcludedBluetoothDevices(null).isEmpty())
        assertTrue(WakeWordPolicy.parseExcludedBluetoothDevices("  ").isEmpty())
        assertFalse(WakeWordPolicy.isBluetoothDeviceExcluded("KIA EV6", emptySet()))

        val tokens = WakeWordPolicy.parseExcludedBluetoothDevices("EV6, my car\nSoundcore; ")
        assertTrue(WakeWordPolicy.isBluetoothDeviceExcluded("KIA EV6", tokens))
        assertTrue(WakeWordPolicy.isBluetoothDeviceExcluded("ev6 handsfree", tokens))
        assertTrue(WakeWordPolicy.isBluetoothDeviceExcluded("My Car Audio", tokens))
        assertFalse(WakeWordPolicy.isBluetoothDeviceExcluded("Anker C50i", tokens))
        assertFalse(WakeWordPolicy.isBluetoothDeviceExcluded(null, tokens))

        assertEquals("EV6", WakeWordPolicy.appendExcludedBluetoothDevice("", "EV6"))
        assertEquals("EV6", WakeWordPolicy.appendExcludedBluetoothDevice("EV6", "KIA EV6"))
        assertEquals("EV6, Car BT", WakeWordPolicy.appendExcludedBluetoothDevice("EV6", "Car BT"))
    }

    @Test
    fun 실제_openWakeWord_ONNX_모델_3종이_무음과_잡음에서_정상_동작한다() {
        val dir = File("src/main/assets/wakeword")
        val melFile = File(dir, "melspectrogram.onnx")
        val embedFile = File(dir, "embedding_model.onnx")
        val modelFile = File(dir, "hey_jarvis_v0.1.onnx")
        assumeTrue(
            "호출어 ONNX 모델이 없습니다. 저장소 루트에서 ./scripts/download-wakeword-models.sh 를 먼저 실행하세요.",
            melFile.isFile && embedFile.isFile && modelFile.isFile,
        )
        val mel = melFile.readBytes()
        val embed = embedFile.readBytes()
        val model = modelFile.readBytes()

        // 1) 에너지 게이트: 무음이 20청크(1.6초) 넘으면 ONNX 추론을 건너뛴다.
        WakeWordEngine(mel, embed, model, energyGate = true).use { engine ->
            val silence = ShortArray(WakeWordEngine.CHUNK_SAMPLES)
            repeat(WakeWordEngine.SILENT_GRACE_CHUNKS) {
                val s = engine.process(silence)
                assertFalse(engine.skippedByGate)
                assertTrue("유효 확률 범위: $s", s in 0f..1f)
            }
            val gated = engine.process(silence)
            assertTrue("무음 지속 시 에너지 게이트가 추론을 건너뛰어야 한다", engine.skippedByGate)
            assertTrue(gated == 0f)
        }

        // 2) 게이트 OFF + 백색 잡음 30청크(2.4초): 3단계 텐서 형상이 맞고 오탐이 없어야 한다.
        WakeWordEngine(mel, embed, model, energyGate = false).use { engine ->
            val rng = Random(42)
            val noise = ShortArray(WakeWordEngine.CHUNK_SAMPLES)
            var maxScore = 0f
            repeat(30) {
                for (i in noise.indices) noise[i] = (rng.nextInt(4000) - 2000).toShort()
                val score = engine.process(noise)
                assertTrue("유효 확률 범위: $score", score in 0f..1f)
                if (score > maxScore) maxScore = score
            }
            assertTrue("백색 잡음에서 오탐 없어야 함 (max=$maxScore)", maxScore < WakeWordDetector.DEFAULT_THRESHOLD)
        }
    }
}
