package com.ksyoon.jarvis

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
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
 * 호출어 감지 상태 판정(순수 로직): 워밍업 구간, 임계값, 쿨다운을 관리한다.
 */
class WakeWordDetector(
    @Volatile var threshold: Float = DEFAULT_THRESHOLD,
    private val warmupChunks: Int = FEATURE_FRAMES,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
) {
    private var chunks = 0
    private var lastTriggerAt = Long.MIN_VALUE

    /** 새 청크의 [score] 를 넣는다. 워밍업이 끝났고 쿨다운 밖에서 [threshold] 이상이면 true. */
    fun feed(score: Float, nowMs: Long): Boolean {
        chunks++
        if (chunks < warmupChunks) return false
        if (lastTriggerAt != Long.MIN_VALUE && nowMs - lastTriggerAt < cooldownMs) return false
        if (score >= threshold) {
            lastTriggerAt = nowMs
            chunks = 0
            return true
        }
        return false
    }

    fun reset() {
        chunks = 0
    }

    companion object {
        const val DEFAULT_THRESHOLD = 0.5f
        const val MIN_THRESHOLD = 0.25f
        const val MAX_THRESHOLD = 0.80f
        const val THRESHOLD_STEP = 0.05f
        const val DEFAULT_COOLDOWN_MS = 2_500L
        const val FEATURE_FRAMES = 16
    }
}

/**
 * openWakeWord 온디바이스 3단계 ONNX 추론 파이프라인(안드로이드 의존 없음).
 *
 * 16kHz 모노 16비트 PCM 을 1280샘플(80ms) 단위로 받는다:
 * 1. `melspectrogram.onnx`: 직전 480샘플 + 새 1280샘플([1, 1760], raw int16 범위 float32) → 8개 멜 프레임([8, 32]), `x / 10 + 2` 변환
 * 2. `embedding_model.onnx`: 누적 76개 멜 프레임([1, 76, 32, 1]) → 96차원 임베딩 1개
 * 3. `hey_jarvis_v0.1.onnx`: 누적 16개 임베딩([1, 16, 96]) → 호출어 확률(0~1)
 *
 * 모든 내부 버퍼를 미리 할당해 재사용하고, 무음이 [SILENT_GRACE_CHUNKS] 이상 이어지면 ONNX 추론을 건너뛰어 CPU/배터리를 아낀다.
 */
class WakeWordEngine(
    melBytes: ByteArray,
    embedBytes: ByteArray,
    modelBytes: ByteArray,
    private val energyGate: Boolean = true,
) : AutoCloseable {
    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val options = OrtSession.SessionOptions().apply {
        // 상시 대기 시 멀티코어 스핀과 배터리 소모를 막기 위해 싱글 스레드로 제한한다.
        setIntraOpNumThreads(1)
        setInterOpNumThreads(1)
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
    }
    private val melSession: OrtSession = env.createSession(melBytes, options)
    private val embedSession: OrtSession = env.createSession(embedBytes, options)
    private val modelSession: OrtSession = env.createSession(modelBytes, options)

    private val melInputName: String = melSession.inputNames.first()
    private val embedInputName: String = embedSession.inputNames.first()
    private val modelInputName: String = modelSession.inputNames.first()

    // 매 80ms 청크마다 재사용하는 고정 버퍼(할당 최소화).
    private val prevTail = FloatArray(OVERLAP_SAMPLES)
    private val melInput = FloatArray(OVERLAP_SAMPLES + CHUNK_SAMPLES)
    private val melBuffer = FloatArray(MEL_WINDOW * MEL_BINS) { 1f }
    private val featureBuffer = FloatArray(FEATURE_FRAMES * EMBEDDING_DIM)
    private var silentChunks = 0

    /** 직전 청크에서 에너지 게이트로 ONNX 추론을 건너뛰었는지. */
    var skippedByGate: Boolean = false
        private set

    fun reset() {
        prevTail.fill(0f)
        melInput.fill(0f)
        melBuffer.fill(1f)
        featureBuffer.fill(0f)
        silentChunks = 0
        skippedByGate = false
    }

    /** 1280샘플(80ms, 16kHz 16-bit PCM) 청크 하나를 처리하고 호출어 확률(0~1)을 돌려준다. */
    fun process(pcm: ShortArray): Float {
        require(pcm.size == CHUNK_SAMPLES) { "expected $CHUNK_SAMPLES samples, got ${pcm.size}" }

        var peak = 0
        for (i in 0 until CHUNK_SAMPLES) {
            val a = abs(pcm[i].toInt())
            if (a > peak) peak = a
        }

        // 직전 480샘플 + 새 1280샘플 조합(openWakeWord 공식 스트리밍 규칙: raw int16 값 그대로 float32).
        System.arraycopy(prevTail, 0, melInput, 0, OVERLAP_SAMPLES)
        for (i in 0 until CHUNK_SAMPLES) {
            melInput[OVERLAP_SAMPLES + i] = pcm[i].toFloat()
        }
        System.arraycopy(melInput, CHUNK_SAMPLES, prevTail, 0, OVERLAP_SAMPLES)

        if (energyGate) {
            if (peak < SILENCE_PEAK) {
                silentChunks++
                if (silentChunks > SILENT_GRACE_CHUNKS) {
                    skippedByGate = true
                    return 0f
                }
            } else {
                silentChunks = 0
            }
        }
        skippedByGate = false

        // 1단계: melspectrogram.onnx ([1, 1760] -> [1, 1, F, 32])
        val melFrames = runMel()
        val take = minOf(melFrames.size / MEL_BINS, MEL_STEP)
        if (take > 0) {
            val shift = take * MEL_BINS
            System.arraycopy(melBuffer, shift, melBuffer, 0, melBuffer.size - shift)
            val srcOffset = melFrames.size - shift
            val dstOffset = melBuffer.size - shift
            for (i in 0 until shift) {
                melBuffer[dstOffset + i] = melFrames[srcOffset + i] / 10f + 2f
            }
        }

        // 2단계: embedding_model.onnx ([1, 76, 32, 1] -> [1, 1, 1, 96])
        val embedding = runEmbed()
        System.arraycopy(featureBuffer, EMBEDDING_DIM, featureBuffer, 0, featureBuffer.size - EMBEDDING_DIM)
        System.arraycopy(embedding, 0, featureBuffer, featureBuffer.size - EMBEDDING_DIM, EMBEDDING_DIM)

        // 3단계: hey_jarvis_v0.1.onnx ([1, 16, 96] -> [1, 1])
        return runModel()
    }

    private fun runMel(): FloatArray {
        val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(melInput), MEL_INPUT_SHAPE)
        return tensor.use { t ->
            melSession.run(mapOf(melInputName to t)).use { res ->
                val out = res[0] as OnnxTensor
                val fb = out.floatBuffer
                val arr = FloatArray(fb.remaining())
                fb.get(arr)
                arr
            }
        }
    }

    private fun runEmbed(): FloatArray {
        val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(melBuffer), EMBED_INPUT_SHAPE)
        return tensor.use { t ->
            embedSession.run(mapOf(embedInputName to t)).use { res ->
                val out = res[0] as OnnxTensor
                val fb = out.floatBuffer
                val arr = FloatArray(EMBEDDING_DIM)
                fb.get(arr, 0, minOf(EMBEDDING_DIM, fb.remaining()))
                arr
            }
        }
    }

    private fun runModel(): Float {
        val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(featureBuffer), MODEL_INPUT_SHAPE)
        return tensor.use { t ->
            modelSession.run(mapOf(modelInputName to t)).use { res ->
                val out = res[0] as OnnxTensor
                val fb = out.floatBuffer
                if (fb.hasRemaining()) fb.get() else 0f
            }
        }
    }

    override fun close() {
        runCatching { modelSession.close() }
        runCatching { embedSession.close() }
        runCatching { melSession.close() }
        runCatching { options.close() }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val CHUNK_SAMPLES = 1_280 // 80ms @ 16kHz
        const val OVERLAP_SAMPLES = 480 // 160 * 3 (공식 스트리밍 컨텍스트)
        const val MEL_BINS = 32
        const val MEL_WINDOW = 76
        const val MEL_STEP = 8
        const val EMBEDDING_DIM = 96
        const val FEATURE_FRAMES = 16

        /** 16비트 PCM 무음 기준(약 -48 dBFS). 이 아래가 1.6초 넘게 이어지면 ONNX 추론을 쉰다. */
        const val SILENCE_PEAK = 120
        const val SILENT_GRACE_CHUNKS = 20

        private val MEL_INPUT_SHAPE = longArrayOf(1, (OVERLAP_SAMPLES + CHUNK_SAMPLES).toLong())
        private val EMBED_INPUT_SHAPE = longArrayOf(1, MEL_WINDOW.toLong(), MEL_BINS.toLong(), 1)
        private val MODEL_INPUT_SHAPE = longArrayOf(1, FEATURE_FRAMES.toLong(), EMBEDDING_DIM.toLong())
    }
}
