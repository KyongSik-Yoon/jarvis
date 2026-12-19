package com.ksyoon.jarvis

import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** 호출어 대기 절전 조건. */
enum class WakeWordMode(val key: String, val label: String, val note: String) {
    SCREEN_OR_CHARGING("smart", "화면·충전", "화면이 켜져 있거나 충전 중일 때만 대기"),
    CHARGING_ONLY("charging", "충전 중만", "충전기에 꽂혀 있을 때만 대기"),
    ALWAYS("always", "항상", "화면이 꺼져 있어도 계속 대기"),
    ;

    companion object {
        fun fromKey(key: String?): WakeWordMode = entries.firstOrNull { it.key == key } ?: SCREEN_OR_CHARGING
    }
}

/**
 * 고를 수 있는 호출어 모델. 입출력 모양이 같아 파일만 바꿔 끼운다.
 * 점수가 나오는 버릇이 서로 달라 임계값은 모델마다 따로 저장한다([thresholdPref]).
 */
enum class WakeWordModel(
    val key: String,
    val label: String,
    val asset: String,
    val phrase: String,
    val note: String,
    val defaultThreshold: Float,
    val thresholdPref: String,
    /** 잡소리를 지운 소리를 더 잘 듣는지. 영어식은 지우면 오히려 덜 알아들어 쓰지 않는다. */
    val likesCleanSound: Boolean,
) {
    ENGLISH(
        "hey_jarvis", "영어식 (기존)", "wakeword/hey_jarvis.tflite", "헤이 자비스",
        "영어 발음 “Hey Jarvis”로 배운 모델입니다. 엉뚱하게 깨는 일이 적지만 한국어 발음은 놓칠 수 있습니다.",
        // 공식 esphome/micro-wake-word-models v2/hey_jarvis.json 의 probability_cutoff
        0.97f, "mww_threshold", likesCleanSound = false,
    ),
    KOREAN(
        "jarvis_ko", "한국어식 (새)", "wakeword_ko/jarvis_ko.tflite", "자비스",
        "한국어 발음으로 배운 모델입니다. “자비스”만 불러도, “헤이 자비스”라고 불러도 깨어납니다. 비슷한 말에 더 자주 깰 수 있습니다.",
        // 학습에 쓰지 않은 차 녹음 16번을 0.80 에서 모두 알아듣고, 한국어 말 7.5시간에 2번, 떠드는 모임 15시간에 7번 잘못 깼다.
        0.80f, "mww_threshold_ko", likesCleanSound = true,
    ),
    ;

    companion object {
        fun fromKey(key: String?): WakeWordModel = entries.firstOrNull { it.key == key } ?: ENGLISH
    }
}

/** 호출어 마이크·웨이크락·블루투스 라우팅 제어 순수 정책(단위 테스트 가능). */
object WakeWordPolicy {
    /** 쉼표·줄바꿈·세미콜론으로 구분된 블루투스 제외 기기 문자열을 정규화 집합으로 파싱한다(기본 비어 있음). */
    fun parseExcludedBluetoothDevices(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        return raw.split(',', '\n', '\r', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toCollection(LinkedHashSet())
    }

    /** 블루투스 기기 이름([productName])이 제외 목록([excludedTokens])에 대소문자 무시 부분 일치하는지 판단한다. */
    fun isBluetoothDeviceExcluded(productName: String?, excludedTokens: Set<String>): Boolean {
        if (excludedTokens.isEmpty()) return false
        val name = productName?.trim().orEmpty()
        if (name.isEmpty()) return false
        return excludedTokens.any { token -> token.isNotEmpty() && name.contains(token, ignoreCase = true) }
    }

    /**
     * 차량 블루투스면 true. 호출어 대기는 통신 장치(SCO)를 대기 내내 잡으므로, 차량에서는 헤드유닛이 이를
     * 전화 통화로 인식해 통화 화면에 머문다. 그래서 차량은 수동 제외 목록과 무관하게 폰 내장 마이크로 대기한다.
     * 입력 이름이 비어 있는 헤드유닛은 연결된 차량 출력([carOutputConnected])으로 보완 판정한다.
     */
    fun isCarBluetooth(productName: String?, isCarUiMode: Boolean, carOutputConnected: Boolean): Boolean =
        isCarUiMode || SpeakerAudio.isCarAudioDeviceName(productName) ||
            (productName.isNullOrBlank() && carOutputConnected)

    /** 제외 기기 문자열에 새 기기 이름을 중복 없이 덧붙인다. */
    fun appendExcludedBluetoothDevice(raw: String?, productName: String): String {
        val clean = productName.trim()
        if (clean.isEmpty()) return raw?.trim().orEmpty()
        val existing = parseExcludedBluetoothDevices(raw)
        if (isBluetoothDeviceExcluded(clean, existing)) return existing.joinToString(", ")
        return (existing + clean).joinToString(", ")
    }

    /** 블루투스 이어폰 마이크로 호출어를 대기할 조건(옵션 켬 + 이어폰 연결 + 음악/통화 아님 + 대화 비활성). */
    fun shouldUseBluetoothMic(
        bluetoothOption: Boolean,
        bluetoothConnected: Boolean,
        mediaActive: Boolean,
        inCall: Boolean,
        hudIdle: Boolean,
        listening: Boolean,
        speakerBusy: Boolean,
    ): Boolean = bluetoothOption && bluetoothConnected && !mediaActive && !inCall &&
        hudIdle && !listening && !speakerBusy

    fun shouldListenMic(
        mode: WakeWordMode,
        screenOn: Boolean,
        charging: Boolean,
        hudIdle: Boolean,
        listening: Boolean,
        speakerBusy: Boolean,
        bluetoothWakeActive: Boolean = false,
    ): Boolean {
        if (!hudIdle || listening || speakerBusy) return false
        if (bluetoothWakeActive) return true
        return when (mode) {
            WakeWordMode.ALWAYS -> true
            WakeWordMode.SCREEN_OR_CHARGING -> screenOn || charging
            WakeWordMode.CHARGING_ONLY -> charging
        }
    }

    /** 화면이 꺼진 상태에서 마이크를 계속 읽어야 할 때만 WakeLock 을 잡는다. */
    fun shouldHoldWakeLock(
        mode: WakeWordMode,
        screenOn: Boolean,
        charging: Boolean,
        bluetoothWakeActive: Boolean = false,
    ): Boolean = !screenOn && (
        bluetoothWakeActive || when (mode) {
            WakeWordMode.ALWAYS -> true
            WakeWordMode.SCREEN_OR_CHARGING -> charging
            WakeWordMode.CHARGING_ONLY -> charging
        }
    )
}

/**
 * microWakeWord v2 슬라이딩 윈도우 평균 확률(uint8 0..255 누적, ESPHome 공식 판정과 동일).
 */
class SlidingWindowProbability(val windowSize: Int = WakeWordDetector.SLIDING_WINDOW_SIZE) {
    private val ring = IntArray(windowSize.coerceAtLeast(1))
    private var cursor = 0
    private var sum = 0

    /** 새 uint8 확률(0..255)을 넣고 최신 슬라이딩 평균(0..1)을 반환한다. */
    fun push(probUint8: Int): Float {
        val clamped = probUint8.coerceIn(0, 255)
        sum -= ring[cursor]
        ring[cursor] = clamped
        sum += clamped
        cursor = (cursor + 1) % ring.size
        return average()
    }

    fun average(): Float = sum.toFloat() / (ring.size * 255f)

    fun reset() {
        ring.fill(0)
        cursor = 0
        sum = 0
    }
}

/**
 * 설정 화면 점수판을 보는 동안 마이크에 들어온 것의 요약(순수 로직). 호출어가 안 잡힐 때 마이크가 조용한 것인지,
 * 소리는 들어오는데 소음에 묻혀 말로 안 들리는 것인지 가른다.
 */
class WakeWordMeter {
    private var chunks = 0L
    private var peakSum = 0L
    private var maxPeak = 0
    private var maxVad = 0f
    private var maxScore = 0f

    @Synchronized
    fun add(score: Float, peak: Int, vad: Float) {
        chunks++
        peakSum += peak
        if (peak > maxPeak) maxPeak = peak
        if (vad > maxVad) maxVad = vad
        if (score > maxScore) maxScore = score
    }

    /** 요약을 돌려주고 비운다. 들어온 것이 없으면 null. */
    @Synchronized
    fun drain(): String? {
        if (chunks == 0L) return null
        val text = "%d초, 소리 평균 %d·최대 %d, 말소리 최고 %.2f, 점수 최고 %.2f".format(
            chunks * WakeWordEngine.CHUNK_SAMPLES / WakeWordEngine.SAMPLE_RATE, peakSum / chunks, maxPeak, maxVad, maxScore,
        )
        chunks = 0
        peakSum = 0
        maxPeak = 0
        maxVad = 0f
        maxScore = 0f
        return text
    }
}

/**
 * 호출어 감지 상태 판정(순수 로직): 워밍업 구간, VAD 통과 여부, 임계값, 쿨다운을 관리한다.
 */
class WakeWordDetector(
    @Volatile var threshold: Float = WakeWordModel.ENGLISH.defaultThreshold,
    private val warmupUpdates: Int = WARMUP_UPDATES,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
) {
    private var updates = 0
    private var lastTriggerAt = Long.MIN_VALUE

    /**
     * 새 추론 결과([score], 0..1)와 VAD 통과 여부([vadPassed])를 넣는다.
     * 워밍업이 끝났고 쿨다운 밖에서 VAD 통과 + [score] >= [threshold] 이면 true.
     */
    fun feed(score: Float, nowMs: Long, vadPassed: Boolean = true): Boolean {
        updates++
        if (updates < warmupUpdates) return false
        if (lastTriggerAt != Long.MIN_VALUE && nowMs - lastTriggerAt < cooldownMs) return false
        if (vadPassed && score >= threshold) {
            lastTriggerAt = nowMs
            updates = 0
            return true
        }
        return false
    }

    fun reset() {
        updates = 0
    }

    companion object {
        const val MIN_THRESHOLD = 0.50f
        const val MAX_THRESHOLD = 0.99f
        const val THRESHOLD_STEP = 0.01f
        const val VAD_THRESHOLD = 0.50f
        const val SLIDING_WINDOW_SIZE = 5
        const val WARMUP_UPDATES = SLIDING_WINDOW_SIZE
        const val DEFAULT_COOLDOWN_MS = 2_500L
    }
}

/** 16kHz PCM 에서 40-bin INT8 로그멜 피처 프레임을 추출하는 전처리기 인터페이스. */
interface FeatureFrontend : AutoCloseable {
    /** [pcm] 의 앞 [length] 샘플을 처리해 [outFeatures] 에 40바이트씩 채우고 생성된 프레임 수를 반환한다. */
    fun process(pcm: ShortArray, length: Int, outFeatures: ByteArray): Int
    fun reset()
}

/** TFLite Micro `micro_frontend` C++ NDK/JNI 바인딩. */
class NativeMicroFrontend : FeatureFrontend {
    private var handle: Long = nativeCreate()

    init {
        check(handle != 0L) { "micro_frontend 네이티브 초기화 실패" }
    }

    override fun process(pcm: ShortArray, length: Int, outFeatures: ByteArray): Int {
        val h = handle
        if (h == 0L) return 0
        return nativeProcessChunk(h, pcm, length, outFeatures)
    }

    override fun reset() {
        val h = handle
        if (h != 0L) nativeReset(h)
    }

    override fun close() {
        val h = handle
        if (h != 0L) {
            handle = 0L
            nativeDestroy(h)
        }
    }

    companion object {
        init {
            System.loadLibrary("micro_frontend")
        }

        @JvmStatic private external fun nativeCreate(): Long
        @JvmStatic private external fun nativeReset(handle: Long)
        @JvmStatic private external fun nativeDestroy(handle: Long)
        @JvmStatic private external fun nativeProcessChunk(
            handle: Long,
            pcm: ShortArray,
            length: Int,
            outFeatures: ByteArray,
        ): Int
    }
}

/** 스트리밍 INT8 microWakeWord v2 모델 실행 인터페이스(단위 테스트 교체 가능). */
interface StreamingTfliteModel : AutoCloseable {
    /** 입력 텐서의 시간 축 stride 프레임 수(공식 v2 hey_jarvis/vad 모두 3). */
    val stride: Int

    /** `[1, stride, 40]` INT8 입력([stride] * 40 바이트)을 추론하고 uint8 확률(0..255)을 반환한다. */
    fun invoke(inputInt8: ByteArray): Int

    /** 모델 내부 스트리밍 상태(VarHandle 변수 텐서)를 초기화한다. */
    fun reset()
}

/** Google LiteRT(TFLite) 기반 microWakeWord v2 스트리밍 모델 실행기(추론당 힙 할당 0). */
class LiteRtStreamingModel(modelBytes: ByteArray) : StreamingTfliteModel {
    private val modelBuffer: ByteBuffer = ByteBuffer.allocateDirect(modelBytes.size)
        .order(ByteOrder.nativeOrder())
        .apply {
            put(modelBytes)
            rewind()
        }
    private var interpreter: Interpreter = createInterpreter()
    override val stride: Int
    private val inputBuffer: ByteBuffer
    private val outputBuffer: ByteBuffer = ByteBuffer.allocateDirect(1).order(ByteOrder.nativeOrder())

    init {
        val inTensor = interpreter.getInputTensor(0)
        val inShape = inTensor.shape()
        require(inShape.size == 3 && inShape[0] == 1 && inShape[2] == WakeWordEngine.FEATURE_SIZE) {
            "지원하지 않는 microWakeWord 입력 형상: ${inShape.contentToString()}"
        }
        require(inTensor.dataType() == DataType.INT8) {
            "microWakeWord 입력은 INT8 이어야 합니다: ${inTensor.dataType()}"
        }
        val outTensor = interpreter.getOutputTensor(0)
        val outShape = outTensor.shape()
        require(outShape.size == 2 && outShape[0] == 1 && outShape[1] == 1) {
            "지원하지 않는 microWakeWord 출력 형상: ${outShape.contentToString()}"
        }
        require(outTensor.dataType() == DataType.UINT8) {
            "microWakeWord 출력은 UINT8 이어야 합니다: ${outTensor.dataType()}"
        }
        stride = inShape[1]
        inputBuffer = ByteBuffer.allocateDirect(stride * WakeWordEngine.FEATURE_SIZE)
            .order(ByteOrder.nativeOrder())
    }

    private fun createInterpreter(): Interpreter {
        val opts = Interpreter.Options().apply {
            // 상시 대기 시 멀티코어 스핀을 막기 위해 싱글 스레드 + XNNPACK 으로 고정한다.
            setNumThreads(1)
            setUseXNNPACK(true)
        }
        return Interpreter(modelBuffer.duplicate().apply { rewind() }, opts)
    }

    override fun invoke(inputInt8: ByteArray): Int {
        inputBuffer.clear()
        inputBuffer.put(inputInt8, 0, stride * WakeWordEngine.FEATURE_SIZE)
        inputBuffer.rewind()
        outputBuffer.clear()
        interpreter.run(inputBuffer, outputBuffer)
        outputBuffer.rewind()
        return outputBuffer.get().toInt() and 0xFF
    }

    /**
     * microWakeWord v2 모델의 스트리밍 상태 텐서(INT8) 초기값은 0 이 아니라 -128(zero_point)이다.
     * `resetVariableTensors()`는 모든 바이트를 0x00(0)으로 덮어써 무음에서 1.00 오감지를 유발하므로,
     * 메모리 버퍼(34~52 KB)에서 인터프리터를 재생성해 모델의 `CALL_ONCE` 초기값(-128)을 정확히 복원한다.
     */
    override fun reset() {
        val old = interpreter
        interpreter = createInterpreter()
        runCatching { old.close() }
    }

    override fun close() {
        runCatching { interpreter.close() }
    }
}

/** 마이크 소리를 30ms 씩 받아 호출어 점수를 내는 것. */
interface WakeWordScorer : AutoCloseable {
    /** 직전 청크에서 새 점수가 나왔는지. */
    val inferenceUpdated: Boolean

    /** 직전 청크의 최대 진폭(0..32768): 마이크에 소리가 들어오는지 본다. */
    val lastPeak: Int

    /** 사람 말일 확률(0..1). */
    val lastVadScore: Float
    val vadPassed: Boolean

    /** [WakeWordEngine.CHUNK_SAMPLES] 샘플을 넣고 호출어 점수(0..1)를 받는다. */
    fun process(pcm: ShortArray): Float
    fun reset()
}

/**
 * microWakeWord v2 온디바이스 스트리밍 추론 파이프라인(LiteRT + C++ micro_frontend).
 *
 * 16kHz 모노 16비트 PCM 을 480샘플(30ms) 단위로 받는다:
 * 1. `micro_frontend`(C++ JNI): 30ms 윈도우 / 10ms 스텝으로 40차원 INT8 피처 프레임 추출(통상 3프레임/30ms).
 * 2. 고른 호출어 모델([WakeWordModel], 50~60 KB INT8): 누적 [stride](3)프레임(`[1, 3, 40]`) → uint8 확률(0..255) → 슬라이딩 평균(5).
 * 3. `vad.tflite` (34 KB INT8, 선택): 동일 피처 공유 → uint8 음성 확률 → 슬라이딩 평균(5) > 0.50 일 때만 감지 허용.
 *
 * 무음이 [SILENT_GRACE_CHUNKS] 이상 이어지면 전처리·추론을 모두 건너뛰고 내부 상태를 1회 초기화해 CPU/배터리를 아낀다.
 */
class WakeWordEngine(
    private val frontend: FeatureFrontend,
    private val wakeModel: StreamingTfliteModel,
    private val vadModel: StreamingTfliteModel? = null,
    private val energyGate: Boolean = true,
    private val vadCutoff: Float = WakeWordDetector.VAD_THRESHOLD,
    slidingWindowSize: Int = WakeWordDetector.SLIDING_WINDOW_SIZE,
) : WakeWordScorer {
    constructor(
        wakeModelBytes: ByteArray,
        vadModelBytes: ByteArray? = null,
        energyGate: Boolean = true,
    ) : this(
        frontend = NativeMicroFrontend(),
        wakeModel = LiteRtStreamingModel(wakeModelBytes),
        vadModel = vadModelBytes?.let { LiteRtStreamingModel(it) },
        energyGate = energyGate,
    )

    private val featureOutBuf = ByteArray(MAX_FRAMES_PER_CHUNK * FEATURE_SIZE)
    private val wakeStrideBuf = ByteArray(wakeModel.stride * FEATURE_SIZE)
    private var wakeStrideStep = 0
    private val vadStrideBuf = vadModel?.let { ByteArray(it.stride * FEATURE_SIZE) }
    private var vadStrideStep = 0

    private val wakeWindow = SlidingWindowProbability(slidingWindowSize)
    private val vadWindow = SlidingWindowProbability(slidingWindowSize)

    private var silentChunks = 0
    private var gatedStateCleared = false

    /** 직전 청크에서 에너지 게이트로 추론을 건너뛰었는지. */
    var skippedByGate: Boolean = false
        private set

    /** 직전 청크에서 호출어 모델 새 추론이 수행됐는지. */
    override var inferenceUpdated: Boolean = false
        private set

    override var lastPeak: Int = 0
        private set

    /** 최신 슬라이딩 윈도우 VAD 평균 확률(0..1, VAD 모델이 없으면 1.0). */
    override var lastVadScore: Float = if (vadModel == null) 1f else 0f
        private set

    /** 현재 VAD 통과 여부(VAD 모델이 없으면 항상 true). */
    override val vadPassed: Boolean
        get() = vadModel == null || lastVadScore > vadCutoff

    override fun reset() {
        silentChunks = 0
        gatedStateCleared = false
        skippedByGate = false
        inferenceUpdated = false
        resetStreamingState()
    }

    private fun resetStreamingState() {
        wakeStrideStep = 0
        vadStrideStep = 0
        wakeStrideBuf.fill(0)
        vadStrideBuf?.fill(0)
        wakeWindow.reset()
        vadWindow.reset()
        lastVadScore = if (vadModel == null) 1f else 0f
        frontend.reset()
        wakeModel.reset()
        vadModel?.reset()
    }

    /** 480샘플(30ms, 16kHz 16-bit PCM) 청크 하나를 처리하고 최신 슬라이딩 평균 호출어 확률(0..1)을 반환한다. */
    override fun process(pcm: ShortArray): Float {
        require(pcm.size == CHUNK_SAMPLES) { "expected $CHUNK_SAMPLES samples, got ${pcm.size}" }

        var peak = 0
        for (i in 0 until CHUNK_SAMPLES) {
            val a = abs(pcm[i].toInt())
            if (a > peak) peak = a
        }
        lastPeak = peak
        if (energyGate) {
            if (peak < SILENCE_PEAK) {
                silentChunks++
                if (silentChunks > SILENT_GRACE_CHUNKS) {
                    if (!gatedStateCleared) {
                        resetStreamingState()
                        gatedStateCleared = true
                    }
                    skippedByGate = true
                    inferenceUpdated = false
                    return 0f
                }
            } else {
                silentChunks = 0
                gatedStateCleared = false
            }
        }
        skippedByGate = false
        inferenceUpdated = false

        val frames = frontend.process(pcm, CHUNK_SAMPLES, featureOutBuf)
        for (f in 0 until frames) {
            val srcOff = f * FEATURE_SIZE
            // 호출어 모델 누적 및 stride 단위 스트리밍 추론
            System.arraycopy(featureOutBuf, srcOff, wakeStrideBuf, wakeStrideStep * FEATURE_SIZE, FEATURE_SIZE)
            wakeStrideStep++
            if (wakeStrideStep >= wakeModel.stride) {
                wakeStrideStep = 0
                val rawProb = wakeModel.invoke(wakeStrideBuf)
                wakeWindow.push(rawProb)
                inferenceUpdated = true
            }

            // VAD 모델 누적 및 stride 단위 스트리밍 추론(동일 피처 공유)
            val vad = vadModel
            val vadBuf = vadStrideBuf
            if (vad != null && vadBuf != null) {
                System.arraycopy(featureOutBuf, srcOff, vadBuf, vadStrideStep * FEATURE_SIZE, FEATURE_SIZE)
                vadStrideStep++
                if (vadStrideStep >= vad.stride) {
                    vadStrideStep = 0
                    val rawVad = vad.invoke(vadBuf)
                    lastVadScore = vadWindow.push(rawVad)
                }
            }
        }

        return wakeWindow.average()
    }

    override fun close() {
        runCatching { vadModel?.close() }
        runCatching { wakeModel.close() }
        runCatching { frontend.close() }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val FEATURE_SIZE = 40
        const val FEATURE_STEP_SAMPLES = 160 // 10ms @ 16kHz
        const val CHUNK_SAMPLES = 480        // 30ms @ 16kHz (stride=3 기준 1회 추론 단위)
        private const val MAX_FRAMES_PER_CHUNK = 8

        /** 16비트 PCM 무음 기준(약 -48 dBFS). 이 아래가 1.5초 넘게 이어지면 전처리·추론을 쉰다. */
        const val SILENCE_PEAK = 120
        const val SILENT_GRACE_CHUNKS = 50
    }
}
