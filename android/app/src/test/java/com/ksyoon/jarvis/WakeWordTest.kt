package com.ksyoon.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WakeWordTest {
    @Test
    fun 워밍업과_VAD와_임계값과_쿨다운을_지켜_호출어를_판정한다() {
        val d = WakeWordDetector(threshold = 0.97f, warmupUpdates = 4, cooldownMs = 2_500L)
        // 워밍업 3회 동안은 점수가 높아도 무시한다.
        assertFalse(d.feed(0.99f, 100L, vadPassed = true))
        assertFalse(d.feed(0.99f, 200L, vadPassed = true))
        assertFalse(d.feed(0.99f, 300L, vadPassed = true))
        // 4번째부터 VAD 미통과 또는 임계값 미만은 무시한다.
        assertFalse(d.feed(0.99f, 400L, vadPassed = false))
        assertFalse(d.feed(0.96f, 430L, vadPassed = true))
        // VAD 통과 + 임계값 이상이면 감지한다.
        assertTrue(d.feed(0.97f, 500L, vadPassed = true))
        // 감지 직후에는 리셋 + 쿨다운으로 중복 트리거를 막는다.
        for (i in 1..10) {
            assertFalse(d.feed(1.0f, 500L + i * 100L, vadPassed = true))
        }
        // 쿨다운(2500ms)과 워밍업이 지나면 다시 감지할 수 있다.
        assertTrue(d.feed(0.98f, 3_500L, vadPassed = true))
    }

    @Test
    fun 슬라이딩_윈도우_확률은_최근_5프레임_uint8_평균과_리셋을_정확히_계산한다() {
        val w = SlidingWindowProbability(5)
        assertEquals(0f, w.average(), 1e-6f)
        assertEquals(0.2f, w.push(255), 1e-5f)
        assertEquals(0.4f, w.push(255), 1e-5f)
        assertEquals(0.6f, w.push(255), 1e-5f)
        assertEquals(0.8f, w.push(255), 1e-5f)
        assertEquals(1.0f, w.push(255), 1e-5f)
        assertEquals(0.8f, w.push(0), 1e-5f)
        w.reset()
        assertEquals(0f, w.average(), 1e-6f)
    }

    @Test
    fun 스트리밍_엔진은_stride_누적과_VAD_게이팅과_에너지_게이트_초기화를_정확히_수행한다() {
        class FakeFrontend(var framesPerCall: Int = 3) : FeatureFrontend {
            var processCalls = 0
            var resetCalls = 0
            override fun process(pcm: ShortArray, length: Int, outFeatures: ByteArray): Int {
                processCalls++
                for (i in 0 until framesPerCall * WakeWordEngine.FEATURE_SIZE) {
                    outFeatures[i] = (i % 127).toByte()
                }
                return framesPerCall
            }
            override fun reset() { resetCalls++ }
            override fun close() {}
        }

        class FakeModel(override val stride: Int = 3, var nextProb: Int = 0) : StreamingTfliteModel {
            var invokeCalls = 0
            var resetCalls = 0
            override fun invoke(inputInt8: ByteArray): Int {
                assertEquals(stride * WakeWordEngine.FEATURE_SIZE, inputInt8.size)
                invokeCalls++
                return nextProb
            }
            override fun reset() { resetCalls++ }
            override fun close() {}
        }

        val fe = FakeFrontend(framesPerCall = 1)
        val wake = FakeModel(stride = 3, nextProb = 255)
        val vad = FakeModel(stride = 3, nextProb = 0)
        val loud = ShortArray(WakeWordEngine.CHUNK_SAMPLES) { 2_000 }
        val silence = ShortArray(WakeWordEngine.CHUNK_SAMPLES)

        WakeWordEngine(fe, wake, vad, energyGate = true, vadCutoff = 0.50f, slidingWindowSize = 5).use { eng ->
            // 1) stride=3 누적: 프레임 1, 2에서는 추론하지 않고 3번째에 정확히 1회 추론한다.
            eng.process(loud)
            assertFalse(eng.inferenceUpdated)
            assertEquals(0, wake.invokeCalls)

            eng.process(loud)
            assertFalse(eng.inferenceUpdated)
            assertEquals(0, wake.invokeCalls)

            val s1 = eng.process(loud)
            assertTrue(eng.inferenceUpdated)
            assertEquals(1, wake.invokeCalls)
            assertEquals(1, vad.invokeCalls)
            assertEquals(0.2f, s1, 1e-5f)
            assertFalse("VAD 점수가 0 이므로 통과하면 안 된다", eng.vadPassed)

            // 2) 정상 3프레임/청크(30ms) + VAD 고확률: 슬라이딩 5회 후 평균 1.0, VAD 통과.
            fe.framesPerCall = 3
            vad.nextProb = 255
            var score = 0f
            repeat(5) { score = eng.process(loud) }
            assertEquals(1.0f, score, 1e-5f)
            assertTrue("VAD 평균이 0.50 을 넘었으므로 통과해야 한다", eng.vadPassed)

            // 3) 에너지 게이트: 무음이 SILENT_GRACE_CHUNKS 넘게 지속되면 추론을 건너뛰고 상태를 1회 초기화한다.
            val prevResets = wake.resetCalls
            repeat(WakeWordEngine.SILENT_GRACE_CHUNKS) {
                eng.process(silence)
                assertFalse(eng.skippedByGate)
            }
            val invokesBeforeGate = wake.invokeCalls
            val gatedScore = eng.process(silence)
            assertTrue(eng.skippedByGate)
            assertFalse(eng.inferenceUpdated)
            assertEquals(0f, gatedScore, 1e-6f)
            assertEquals("게이트 진입 시 모델 상태를 1회 초기화해야 한다", prevResets + 1, wake.resetCalls)
            assertEquals(invokesBeforeGate, wake.invokeCalls)

            // 추가 무음 청크에서도 중복 reset 없이 계속 건너뛴다.
            eng.process(silence)
            assertTrue(eng.skippedByGate)
            assertEquals(prevResets + 1, wake.resetCalls)
            assertEquals(invokesBeforeGate, wake.invokeCalls)

            // 소리가 다시 들어오면 즉시 게이트가 열리고 추론을 재개한다.
            eng.process(loud)
            assertFalse(eng.skippedByGate)
            assertTrue(eng.inferenceUpdated)
            assertEquals(invokesBeforeGate + 1, wake.invokeCalls)
        }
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
    fun 차량_블루투스는_제외_목록이_비어도_호출어_마이크에서_빠지고_이어폰은_남는다() {
        fun car(name: String?, uiMode: Boolean = false, carOutput: Boolean = false) =
            WakeWordPolicy.isCarBluetooth(name, isCarUiMode = uiMode, carOutputConnected = carOutput)

        assertTrue(car("EV6"))
        assertTrue(car("KIA EV6"))
        assertTrue(car("BT-Audio-1234", uiMode = true))
        assertTrue(car("", carOutput = true))
        assertTrue(car(null, carOutput = true))

        assertFalse(car(null))
        assertFalse(car("soundcore C50i"))
        assertFalse(car("Oscar Buds"))
        // 차와 이어폰이 함께 연결돼 있어도 이름이 있는 이어폰은 계속 쓴다.
        assertFalse(car("Galaxy Buds3 Pro", carOutput = true))
    }

    @Test
    fun 다운로드된_microWakeWord_v2_모델_2종이_TFLite_INT8_스트리밍_규격과_일치한다() {
        val dir = File("src/main/assets/wakeword")
        val wakeFile = File(dir, "hey_jarvis.tflite")
        val vadFile = File(dir, "vad.tflite")
        assumeTrue(
            "호출어 TFLite 모델이 없습니다. 저장소 루트에서 ./scripts/download-wakeword-models.sh 를 먼저 실행하세요.",
            wakeFile.isFile && vadFile.isFile,
        )
        for (f in listOf(wakeFile, vadFile)) {
            val bytes = f.readBytes()
            assertTrue("${f.name} 크기가 비정상입니다", bytes.size > 10_000)
            // TFLite FlatBuffer 매직 식별자 "TFL3" 확인(오프셋 4..7).
            assertEquals("TFL3", String(bytes, 4, 4, Charsets.US_ASCII))
            val spec = parseTfliteIoSpec(bytes)
            assertEquals("${f.name} 입력 형상", listOf(1, 3, 40), spec.inputShape)
            assertEquals("${f.name} 입력 타입(INT8=9)", 9, spec.inputType)
            assertEquals("${f.name} 출력 형상", listOf(1, 1), spec.outputShape)
            assertEquals("${f.name} 출력 타입(UINT8=3)", 3, spec.outputType)
        }
    }

    @Test
    fun 한국어_모델은_기존_모델과_같은_규격이고_임계값을_따로_기억한다() {
        val bytes = File("src/main/assets", WakeWordModel.KOREAN.asset).readBytes()
        assertEquals("TFL3", String(bytes, 4, 4, Charsets.US_ASCII))
        assertEquals(TfliteIoSpec(listOf(1, 3, 40), 9, listOf(1, 1), 3), parseTfliteIoSpec(bytes))

        assertEquals(WakeWordModel.ENGLISH, WakeWordModel.fromKey(null))
        assertEquals(WakeWordModel.ENGLISH, WakeWordModel.fromKey("없는 모델"))
        for (m in WakeWordModel.entries) {
            assertEquals(m, WakeWordModel.fromKey(m.key))
            assertTrue(m.defaultThreshold in WakeWordDetector.MIN_THRESHOLD..WakeWordDetector.MAX_THRESHOLD)
        }
        assertEquals(WakeWordModel.entries.size, WakeWordModel.entries.map { it.thresholdPref }.toSet().size)
    }

    @Test
    fun 잡소리_지우기는_말이_들릴_때만_앞_소리부터_지우고_말이_끊기면_쉰다() {
        class OneFrame : FeatureFrontend {
            override fun process(pcm: ShortArray, length: Int, outFeatures: ByteArray): Int {
                outFeatures[0] = pcm[0].toByte()
                return 1
            }
            override fun reset() {}
            override fun close() {}
        }
        // 첫 샘플이 1 이면 사람 말, 2 이면 호출어로 치는 가짜 모델.
        class Fake(val hit: (Int) -> Boolean) : StreamingTfliteModel {
            override val stride = 1
            var resets = 0
            override fun invoke(inputInt8: ByteArray) = if (hit(inputInt8[0].toInt())) 255 else 0
            override fun reset() { resets++ }
            override fun close() {}
        }
        class FakeCleaner : SoundCleaner {
            val seen = mutableListOf<Int>()
            var resets = 0
            override fun process(pcm: ShortArray, out: ShortArray) {
                seen += pcm[1].toInt()
                pcm.copyInto(out)
            }
            override fun reset() { resets++ }
            override fun close() {}
        }

        val cleaner = FakeCleaner()
        val wake = Fake { it == 2 }
        var n = 0
        val eng = CleaningWakeWordEngine(
            gate = WakeWordEngine(OneFrame(), Fake { it != 0 }, slidingWindowSize = 1),
            cleaner = cleaner,
            inner = WakeWordEngine(OneFrame(), wake, Fake { it != 0 }, energyGate = false, slidingWindowSize = 1),
        )
        fun hear(kind: Int) = eng.process(ShortArray(WakeWordEngine.CHUNK_SAMPLES) { if (it == 0) kind.toShort() else if (it == 1) n.toShort() else 2_000 }).also { n++ }

        repeat(100) { assertEquals(0f, hear(0), 0f) }
        assertTrue("말이 없으면 지우개를 돌리지 않는다", cleaner.seen.isEmpty())

        hear(1)
        assertEquals("말이 들리면 앞 소리부터 순서대로 먹인다", (101 - CleaningWakeWordEngine.PREROLL_CHUNKS..100).toList(), cleaner.seen)
        assertEquals(1f, hear(2), 0f)
        assertTrue(eng.vadPassed && eng.inferenceUpdated)

        val before = cleaner.seen.size
        repeat(CleaningWakeWordEngine.HOLD_CHUNKS + 20) { hear(0) }
        assertEquals("말이 끊기면 조금 더 듣고 쉰다", before + CleaningWakeWordEngine.HOLD_CHUNKS - 1, cleaner.seen.size)
        assertFalse(eng.inferenceUpdated)

        val rested = cleaner.seen.last()
        val again = n
        hear(1)
        assertEquals("쉬었다 이어 갈 때는 안 넘긴 소리만, 처음부터 다시가 아니라 이어서 넘긴다", (rested + 1..again).toList(), cleaner.seen.takeLast(again - rested))
        assertEquals(0, cleaner.resets)

        // 막 듣기 시작해 앞 소리가 모자라면, 자리를 잡을 때까지 점수를 내지 않는다.
        eng.reset()
        repeat(CleaningWakeWordEngine.SETTLE_CHUNKS) { assertEquals(0f, hear(2), 0f) }
        assertEquals(1f, hear(2), 0f)
        assertTrue(eng.drainUsage(minSeconds = 1)!!.contains("초 치를 지움"))
        assertEquals(null, eng.drainUsage(minSeconds = 1))
        eng.close()
    }

    private data class TfliteIoSpec(
        val inputShape: List<Int>,
        val inputType: Int,
        val outputShape: List<Int>,
        val outputType: Int,
    )

    /** 외부 의존성 없이 TFLite FlatBuffer 서브그래프 0 의 입출력 텐서 형상·타입을 해석한다. */
    private fun parseTfliteIoSpec(data: ByteArray): TfliteIoSpec {
        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        fun fieldOff(tbl: Int, idx: Int): Int {
            val voff = tbl - bb.getInt(tbl)
            val vlen = bb.getShort(voff).toInt() and 0xFFFF
            val pos = 4 + idx * 2
            if (pos >= vlen) return 0
            val off = bb.getShort(voff + pos).toInt() and 0xFFFF
            return if (off == 0) 0 else tbl + off
        }
        fun vecBase(off: Int): Pair<Int, Int> {
            val vec = off + bb.getInt(off)
            return (vec + 4) to bb.getInt(vec)
        }
        val root = bb.getInt(0)
        val (sgBase, _) = vecBase(fieldOff(root, 2))
        val sg0 = sgBase + bb.getInt(sgBase)
        val (tBase, _) = vecBase(fieldOff(sg0, 0))
        val (inBase, _) = vecBase(fieldOff(sg0, 1))
        val (outBase, _) = vecBase(fieldOff(sg0, 2))
        fun tensorSpec(tid: Int): Pair<List<Int>, Int> {
            val to = tBase + tid * 4
            val t = to + bb.getInt(to)
            val (shBase, shN) = vecBase(fieldOff(t, 0))
            val shape = (0 until shN).map { bb.getInt(shBase + it * 4) }
            val tpOff = fieldOff(t, 1)
            val tp = if (tpOff == 0) 0 else (bb.get(tpOff).toInt() and 0xFF)
            return shape to tp
        }
        val (inShape, inType) = tensorSpec(bb.getInt(inBase))
        val (outShape, outType) = tensorSpec(bb.getInt(outBase))
        return TfliteIoSpec(inShape, inType, outShape, outType)
    }

    @Test
    fun 점수판_요약은_소리_크기와_말소리와_점수를_모으고_비운다() {
        val meter = WakeWordMeter()
        assertEquals(null, meter.drain())
        repeat(100) { meter.add(score = 0.01f, peak = 1_000, vad = 0.10f) }
        repeat(100) { meter.add(score = 0.25f, peak = 3_000, vad = 0.40f) }
        assertEquals("6초, 소리 평균 2000·최대 3000, 말소리 최고 0.40, 점수 최고 0.25", meter.drain())
        assertEquals(null, meter.drain())
    }
}
