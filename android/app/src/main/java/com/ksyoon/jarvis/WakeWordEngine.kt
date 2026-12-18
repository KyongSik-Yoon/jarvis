package com.ksyoon.jarvis

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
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
     * 차량 블루투스 헤드유닛이나 차량 UI 모드인지 판별한다.
     * 차량에서 HFP/SCO 통신 모드를 상시 점유하면 차량 A2DP 미디어 출력이 뮤트·충돌하므로 자동 제외하고 폰 내장 마이크를 유지한다.
     */
    fun isCarBluetoothAutoExcluded(
        productName: String?,
        isCarUiMode: Boolean = false,
        carOutputConnected: Boolean = false,
    ): Boolean {
        if (isCarUiMode) return true
        if (SpeakerAudio.isCarAudioDeviceName(productName)) return true
        // 입력 장치 productName 이 비어 있는 일부 차량 헤드유닛은 연결된 차량 A2DP 출력 존재 여부로 보완 판정한다.
        return productName.isNullOrBlank() && carOutputConnected
    }

    /** 수동 제외 목록 또는 차량 블루투스 자동 제외 대상이면 true. */
    fun shouldExcludeBluetoothDevice(
        productName: String?,
        excludedTokens: Set<String>,
        isCarUiMode: Boolean = false,
        carOutputConnected: Boolean = false,
    ): Boolean = isCarBluetoothAutoExcluded(productName, isCarUiMode, carOutputConnected) ||
        isBluetoothDeviceExcluded(productName, excludedTokens)

    /** 제외 기기 문자열에 새 기기 이름을 중복 없이 덧붙인다. */
    fun appendExcludedBluetoothDevice(raw: String?, productName: String): String {
        val clean = productName.trim()
        if (clean.isEmpty()) return raw?.trim().orEmpty()
        val existing = parseExcludedBluetoothDevices(raw)
        if (isBluetoothDeviceExcluded(clean, existing)) return existing.joinToString(", ")
        return (existing + clean).joinToString(", ")
    }

    /** 블루투스 이어폰 마이크로 호출어를 대기할 조건(옵션 켬 + 권한 보유 + 쿨다운 아님 + 이어폰 연결 + 음악/통화 아님 + 대화 비활성). */
    fun shouldUseBluetoothMic(
        bluetoothOption: Boolean,
        bluetoothConnected: Boolean,
        mediaActive: Boolean,
        inCall: Boolean,
        hudIdle: Boolean,
        listening: Boolean,
        speakerBusy: Boolean,
        hasBluetoothPermission: Boolean = true,
        btCommCoolingDown: Boolean = false,
        conversationBusy: Boolean = false,
    ): Boolean = bluetoothOption && hasBluetoothPermission && !btCommCoolingDown &&
        bluetoothConnected && !mediaActive && !inCall &&
        hudIdle && !listening && !speakerBusy && !conversationBusy

    fun shouldListenMic(
        mode: WakeWordMode,
        screenOn: Boolean,
        charging: Boolean,
        hudIdle: Boolean,
        listening: Boolean,
        speakerBusy: Boolean,
        bluetoothWakeActive: Boolean = false,
        conversationBusy: Boolean = false,
    ): Boolean {
        if (!hudIdle || listening || speakerBusy || conversationBusy) return false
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

    /** AudioDeviceInfo 타입이 블루투스(SCO/BLE) 마이크인지 판별한다. */
    fun isBluetoothInputType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET

    /** AudioDeviceInfo 타입이 유선·USB-C 헤드셋 마이크인지 판별한다(통신 모드 전환·음질 저하 없음). */
    fun isWiredExternalInputType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADSET

    /** AudioDeviceInfo 타입이 블루투스·USB·유선 등 외부 마이크인지 판별한다. */
    fun isExternalInputType(type: Int): Boolean =
        isBluetoothInputType(type) ||
            isWiredExternalInputType(type) ||
            type == AudioDeviceInfo.TYPE_LINE_ANALOG ||
            type == AudioDeviceInfo.TYPE_LINE_DIGITAL

    /**
     * 외부 마이크 라우팅 시 사용할 [MediaRecorder.AudioSource]를 선택한다(openWispr 검증 규칙).
     * 블루투스 SCO/BLE는 `MODE_IN_COMMUNICATION` + `setCommunicationDevice()`와 짝을 이루는
     * `VOICE_COMMUNICATION`이어야 헤드셋 마이크로 라우팅된다.
     */
    fun audioSourceForInput(deviceType: Int?, btCommActive: Boolean): Int =
        if (btCommActive && deviceType != null && isBluetoothInputType(deviceType)) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        }

    /**
     * 블루투스 통신 세션 종료 시 복구할 [AudioManager] 모드를 결정한다.
     * 실제 전화 통화 중이 아니라면 진입 시 이미 `MODE_IN_COMMUNICATION`이었더라도 `MODE_NORMAL`로 복구해 고착을 막는다.
     */
    fun restoreAudioModeFor(savedMode: Int?): Int? = when (savedMode) {
        AudioManager.MODE_IN_CALL,
        AudioManager.MODE_RINGTONE,
        AudioManager.MODE_CALL_SCREENING,
        -> null
        else -> AudioManager.MODE_NORMAL
    }

    /**
     * 블루투스 SCO/BLE 협대역(8/16 kHz)·저음량 경로에서 `microWakeWord v2` 호출어 감지 임계값을 보정한다.
     * 풀밴드(내장·유선/USB)는 설정값 그대로 쓰고, 블루투스 라우팅 시 [BT_THRESHOLD_RELAX] 만큼 완화한다.
     */
    fun effectiveThreshold(baseThreshold: Float, bluetoothRouted: Boolean): Float {
        val clamped = baseThreshold.coerceIn(WakeWordDetector.MIN_THRESHOLD, WakeWordDetector.MAX_THRESHOLD)
        if (!bluetoothRouted) return clamped
        return (clamped - BT_THRESHOLD_RELAX).coerceIn(WakeWordDetector.MIN_THRESHOLD, WakeWordDetector.MAX_THRESHOLD)
    }

    /** 블루투스 SCO/BLE 협대역 경로에서 `vad.tflite` 컷오프를 완화해 실제 음성이 잘리지 않게 한다. */
    fun effectiveVadCutoff(baseVadCutoff: Float, bluetoothRouted: Boolean): Float =
        if (bluetoothRouted) minOf(baseVadCutoff, BT_VAD_CUTOFF) else baseVadCutoff

    /** 블루투스 이어폰 마이크의 낮은 입력 레벨을 감안해 에너지 게이트 기준을 조정한다. */
    fun effectiveSilencePeak(bluetoothRouted: Boolean): Int =
        if (bluetoothRouted) BT_SILENCE_PEAK else WakeWordEngine.SILENCE_PEAK

    /** AudioDeviceInfo 타입과 이름을 진단 로그·UI용 한 줄 문자열로 변환한다. */
    fun formatDevice(type: Int?, productName: String?): String {
        val typeName = when (type) {
            null -> "unknown"
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "builtin_mic"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired_headset"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bt_sco"
            AudioDeviceInfo.TYPE_BLE_HEADSET -> "ble_headset"
            AudioDeviceInfo.TYPE_USB_DEVICE -> "usb_device"
            AudioDeviceInfo.TYPE_USB_HEADSET -> "usb_headset"
            AudioDeviceInfo.TYPE_LINE_ANALOG -> "line_analog"
            AudioDeviceInfo.TYPE_LINE_DIGITAL -> "line_digital"
            else -> "type_$type"
        }
        val name = productName?.trim().orEmpty()
        return if (name.isNotEmpty() && type != AudioDeviceInfo.TYPE_BUILTIN_MIC) "$typeName($name)" else typeName
    }

    /** 블루투스 SCO/BLE 협대역 보정치(기본 0.97 → 0.85). */
    const val BT_THRESHOLD_RELAX = 0.12f

    /** 블루투스 SCO/BLE 협대역 VAD 컷오프(기본 0.50 → 0.35). */
    const val BT_VAD_CUTOFF = 0.35f

    /** 블루투스 SCO/BLE 저음량 입력용 무음 피크 기준(약 -55 dBFS, 기본 120). */
    const val BT_SILENCE_PEAK = 60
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
 * 호출어 감지 상태 판정(순수 로직): 워밍업 구간, VAD 통과 여부, 임계값, 쿨다운을 관리한다.
 */
class WakeWordDetector(
    @Volatile var threshold: Float = DEFAULT_THRESHOLD,
    private val warmupUpdates: Int = WARMUP_UPDATES,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
) {
    private var updates = 0
    private var lastTriggerAt = Long.MIN_VALUE

    /**
     * 새 추론 결과([score], 0..1)와 VAD 통과 여부([vadPassed])를 넣는다.
     * 워밍업이 끝났고 쿨다운 밖에서 VAD 통과 + [score] >= [effectiveThreshold] 이면 true.
     */
    fun feed(
        score: Float,
        nowMs: Long,
        vadPassed: Boolean = true,
        effectiveThreshold: Float = threshold,
    ): Boolean {
        updates++
        if (updates < warmupUpdates) return false
        if (lastTriggerAt != Long.MIN_VALUE && nowMs - lastTriggerAt < cooldownMs) return false
        if (vadPassed && score >= effectiveThreshold) {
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
        // 공식 esphome/micro-wake-word-models v2/hey_jarvis.json 기준: probability_cutoff=0.97, sliding_window_size=5
        const val DEFAULT_THRESHOLD = 0.97f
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
    private var interpreter: Interpreter
    override val stride: Int
    private val inputBuffer: ByteBuffer
    private val outputBuffer: ByteBuffer = ByteBuffer.allocateDirect(1).order(ByteOrder.nativeOrder())

    init {
        interpreter = createInterpreter()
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
        modelBuffer.rewind()
        val opts = Interpreter.Options().apply {
            // 상시 대기 시 멀티코어 스핀을 막기 위해 싱글 스레드 + XNNPACK 으로 고정한다.
            setNumThreads(1)
            setUseXNNPACK(true)
        }
        return Interpreter(modelBuffer, opts)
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
     * microWakeWord v2 스트리밍 상태 텐서(VarHandle)는 `CALL_ONCE` 서브그래프가 INT8 zero-point(-128)로 초기화한다.
     * `resetVariableTensors()`는 0x00(0)으로 덮어써 무음에서 score=1.00 오감지를 유발하므로,
     * 이미 메모리에 있는 초소형 모델 버퍼(34~52 KB)에서 인터프리터를 재생성해 `CALL_ONCE`를 다시 실행시킨다.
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

/**
 * microWakeWord v2 온디바이스 스트리밍 추론 파이프라인(LiteRT + C++ micro_frontend).
 *
 * 16kHz 모노 16비트 PCM 을 480샘플(30ms) 단위로 받는다:
 * 1. `micro_frontend`(C++ JNI): 30ms 윈도우 / 10ms 스텝으로 40차원 INT8 피처 프레임 추출(통상 3프레임/30ms).
 * 2. `hey_jarvis.tflite` (51 KB INT8): 누적 [stride](3)프레임(`[1, 3, 40]`) → uint8 확률(0..255) → 슬라이딩 평균(5).
 * 3. `vad.tflite` (34 KB INT8, 선택): 동일 피처 공유 → uint8 음성 확률 → 슬라이딩 평균(5) > 0.50 일 때만 감지 허용.
 *
 * 무음이 [SILENT_GRACE_CHUNKS] 이상 이어지면 전처리·추론을 모두 건너뛰고 내부 상태를 1회 초기화해 CPU/배터리를 아낀다.
 */
class WakeWordEngine(
    private val frontend: FeatureFrontend,
    private val wakeModel: StreamingTfliteModel,
    private val vadModel: StreamingTfliteModel? = null,
    private val energyGate: Boolean = true,
    @Volatile var vadCutoff: Float = WakeWordDetector.VAD_THRESHOLD,
    slidingWindowSize: Int = WakeWordDetector.SLIDING_WINDOW_SIZE,
    @Volatile var silencePeak: Int = SILENCE_PEAK,
) : AutoCloseable {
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
    var inferenceUpdated: Boolean = false
        private set

    /** 최신 청크의 16비트 PCM 절대 피크값(진단용). */
    var lastInputPeak: Int = 0
        private set

    /** 최신 슬라이딩 윈도우 VAD 평균 확률(0..1, VAD 모델이 없으면 1.0). */
    var lastVadScore: Float = if (vadModel == null) 1f else 0f
        private set

    /** 현재 VAD 통과 여부(VAD 모델이 없으면 항상 true). */
    val vadPassed: Boolean
        get() = vadModel == null || lastVadScore > vadCutoff

    fun reset() {
        silentChunks = 0
        gatedStateCleared = false
        skippedByGate = false
        inferenceUpdated = false
        lastInputPeak = 0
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
    fun process(pcm: ShortArray): Float {
        require(pcm.size == CHUNK_SAMPLES) { "expected $CHUNK_SAMPLES samples, got ${pcm.size}" }

        var peak = 0
        for (i in 0 until CHUNK_SAMPLES) {
            val a = abs(pcm[i].toInt())
            if (a > peak) peak = a
        }
        lastInputPeak = peak
        if (energyGate) {
            if (peak < silencePeak) {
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
