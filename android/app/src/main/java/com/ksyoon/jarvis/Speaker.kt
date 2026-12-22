package com.ksyoon.jarvis

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/** 오디오 모드·통신 장치·미디어 라우팅 대상의 실시간 스냅샷(JVM 단위 테스트 가능). */
data class AudioRouteSnapshot(
    val mode: Int,
    val commDeviceType: Int?,
    val hasA2dpOutput: Boolean,
    /** API 33+ AudioManager.getAudioDevicesForAttributes(USAGE_MEDIA) 결과(미지원 시 null). */
    val mediaTargetTypes: Set<Int>? = null,
)

/** 블루투스 SCO → A2DP 전환 안정화 판정 결과. */
enum class A2dpSettleDecision {
    /** 아직 통화/SCO 경로에 머물러 있어 A2DP 복귀를 더 기다려야 함. */
    WAIT_FOR_A2DP,
    /** 폰에서 A2DP 경로는 돌아왔으나 차량 헤드유닛 전환 여유를 더 기다려야 함. */
    WAIT_POST_SETTLE,
    /** 응답 오디오 재생을 시작해도 됨. */
    READY,
}

/** 블루투스 기기 유형별 SCO → A2DP 안정화 대기 프로필. */
enum class A2dpSettleProfile(
    val label: String,
    val minTotalMs: Long,
    val postA2dpMs: Long,
    val maxWaitMs: Long,
    /** 통화 길이 열린 직후 준비 신호음 앞에 두는 무음: 기기가 통화 소리를 내보내기 시작하기 전의 첫소리가 잘리지 않게. */
    val cueLeadMs: Int,
) {
    /** 일반 블루투스 이어폰·헤드셋: 전환이 빨라 최소한의 안정화만 기다린다. */
    HEADSET("이어폰", minTotalMs = 220L, postA2dpMs = 120L, maxWaitMs = 650L, cueLeadMs = 120),
    /** 차량 헤드유닛(HFP→A2DP 전환 및 앰프 언뮤트가 느림): 넉넉한 안정화 여유를 둔다. */
    // 신호음은 재서 정했다: 차 소리 시험([CallPathTest])을 EV6 에서 다섯 번 하니 1.0초에 읽은 숫자는 매번 놓치고 1.5초에 읽은 것은 매번 또렷했다(2026-12-22).
    // 1.0초에 내던 신호음은 들리다 말다 했고, 들려도 끝만 남아 잡음 같았다.
    CAR("차량", minTotalMs = 900L, postA2dpMs = 650L, maxWaitMs = 2_000L, cueLeadMs = 1_500),
}

/** 답·보고 낭독 동안 다른 앱의 재생 소리(팟캐스트·영어 학습·음악 등)를 다루는 오디오 포커스 모드. */
enum class ResponseAudioFocusMode(
    val id: String,
    val label: String,
    val focusGain: Int,
) {
    /** 낭독 동안 다른 앱 재생을 잠시 멈추고 끝나면 자동 재개하도록 요청한다(기본값). */
    PAUSE("pause", "잠시 멈추기", AudioManager.AUDIOFOCUS_GAIN_TRANSIENT),
    /** 낭독 동안 다른 앱 음량만 작게 줄여(덕킹) 재생을 유지한다. */
    DUCK("duck", "작게 줄이기(덕킹)", AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK),
    ;

    companion object {
        val DEFAULT: ResponseAudioFocusMode = PAUSE

        fun of(id: String?): ResponseAudioFocusMode =
            entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}

/** 응답 음성·신호음 오디오 속성 상수와 진단용 라우팅 이름 변환(JVM 단위 테스트 가능). */
object SpeakerAudio {
    /**
     * 차량 블루투스(HFP/SCO 통화 모드 전환)를 피하고 A2DP 미디어 경로로 재생하기 위해
     * `USAGE_ASSISTANT` 대신 `USAGE_MEDIA` + `CONTENT_TYPE_SPEECH` 로 통일한다.
     */
    const val RESPONSE_USAGE: Int = AudioAttributes.USAGE_MEDIA
    const val RESPONSE_CONTENT_TYPE: Int = AudioAttributes.CONTENT_TYPE_SPEECH
    /** 기본 응답 오디오 포커스(일시 정지): 말소리 콘텐츠가 목소리와 섞이지 않게 잠시 멈춘 뒤 끝나면 재개한다. */
    const val RESPONSE_FOCUS_GAIN: Int = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT

    /** 선택한 응답 오디오 포커스 모드에 대응하는 `AudioManager.AUDIOFOCUS_*` 값을 돌려준다. */
    fun focusGainFor(mode: ResponseAudioFocusMode): Int = mode.focusGain

    /** SCO 해제 직후 차량(HFP→A2DP) 전환을 위한 기본 프로필 상수(하위 호환·테스트 참조용). */
    const val SCO_SETTLE_MIN_TOTAL_MS: Long = 900L
    const val SCO_SETTLE_POST_A2DP_MS: Long = 650L
    const val SCO_SETTLE_MAX_MS: Long = 2_000L

    /** 차량 블루투스 헤드유닛 이름 판별 패턴(단어 경계 기준, 이어폰 오탐 방지). */
    private val CAR_DEVICE_REGEX = Regex(
        """(?i)(?:^|[\s\-_/])(?:kia|ev\d|hyundai|genesis|gv\d{2}|g\d{2}|ioniq|palisade|sorento|sportage|carnival|santafe|tucson|avante|sonata|grandeur|casper|k[35789]|niro|kona|ray|morning|seltos|car|auto|carplay|handsfree|handsfreelink|bmw|benz|mercedes|audi|volvo|tesla|porsche|lexus|toyota|honda|ford|chevrolet|renault|kgm|ssangyong|volkswagen|vw|mini|jeep|subaru|mazda|nissan|polestar)(?:$|[\s\-_/])""",
    )

    fun isCarAudioDeviceName(name: String?): Boolean {
        val trimmed = name?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        return CAR_DEVICE_REGEX.containsMatchIn(trimmed)
    }

    /** 차량 UI 모드이거나 연결된 블루투스 오디오 기기 이름이 차량 헤드유닛이면 [A2dpSettleProfile.CAR], 아니면 [A2dpSettleProfile.HEADSET]. */
    fun settleProfileFor(isCarUiMode: Boolean, bluetoothDeviceNames: Collection<String>): A2dpSettleProfile =
        if (isCarUiMode || bluetoothDeviceNames.any { isCarAudioDeviceName(it) }) {
            A2dpSettleProfile.CAR
        } else {
            A2dpSettleProfile.HEADSET
        }

    /** 말하는 동안 차에 "재생 중"을 알려야 하는지([CarPlayback]): 차량 블루투스 미디어(A2DP)로 소리가 나갈 때만. */
    fun shouldAnnounceToCar(hasA2dpOutput: Boolean, profile: A2dpSettleProfile): Boolean =
        hasA2dpOutput && profile == A2dpSettleProfile.CAR

    fun isBtCommType(type: Int?): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET

    /** 지금 블루투스 통화 길(차·이어폰 마이크)로 듣고 있는지. 전화 통화 중은 제외한다. */
    fun isListeningOverBluetooth(snapshot: AudioRouteSnapshot): Boolean =
        snapshot.mode != AudioManager.MODE_IN_CALL && isBtCommType(snapshot.commDeviceType)

    /** 현재 미디어 재생이 블루투스 통화(SCO/BLE) 채널에 묶여 있거나 통신 모드인지 판별한다(실제 전화 통화 MODE_IN_CALL 은 제외). */
    fun isMediaRoutedToSco(snapshot: AudioRouteSnapshot): Boolean {
        if (snapshot.mode == AudioManager.MODE_IN_CALL) return false
        if (snapshot.mode == AudioManager.MODE_IN_COMMUNICATION) return true
        if (isBtCommType(snapshot.commDeviceType)) return true
        return snapshot.mediaTargetTypes?.any { isBtCommType(it) } == true
    }

    /** 폰 오디오 정책상 응답(USAGE_MEDIA)이 SCO 를 벗어나 A2DP 경로로 돌아왔는지 확인한다. */
    fun isA2dpRouteRestored(snapshot: AudioRouteSnapshot): Boolean {
        if (snapshot.mode == AudioManager.MODE_IN_CALL) return true
        if (snapshot.mode != AudioManager.MODE_NORMAL) return false
        if (isBtCommType(snapshot.commDeviceType)) return false
        val targets = snapshot.mediaTargetTypes
        if (targets != null) {
            if (targets.any { isBtCommType(it) }) return false
            if (snapshot.hasA2dpOutput && AudioDeviceInfo.TYPE_BLUETOOTH_A2DP !in targets) return false
        }
        return true
    }

    /** 지금 재생을 시작하기 전에 SCO→A2DP 복귀·안정화 대기가 필요한지 판단한다(일반 A2DP 유지·폰 스피커에서는 false). */
    fun shouldWaitForA2dp(
        snapshot: AudioRouteSnapshot,
        lastScoReleasedAtMs: Long,
        nowMs: Long,
        profile: A2dpSettleProfile = A2dpSettleProfile.CAR,
    ): Boolean {
        if (snapshot.mode == AudioManager.MODE_IN_CALL) return false
        if (isMediaRoutedToSco(snapshot)) return true
        if (lastScoReleasedAtMs > 0L) {
            val elapsed = nowMs - lastScoReleasedAtMs
            if (elapsed in 0 until profile.maxWaitMs) return true
        }
        return false
    }

    /**
     * SCO→A2DP 안정화 대기 루프의 다음 상태를 결정한다.
     * - [a2dpConfirmedAtMs] 가 음수면 아직 A2DP 복귀가 확인되지 않은 상태.
     * - 실제 A2DP 복귀 확인 뒤 [profile.postA2dpMs] 와 전체 최소 [profile.minTotalMs] 를 모두 채우면 READY.
     */
    fun evaluateA2dpSettle(
        snapshot: AudioRouteSnapshot,
        startedAtMs: Long,
        lastScoReleasedAtMs: Long,
        a2dpConfirmedAtMs: Long,
        nowMs: Long,
        profile: A2dpSettleProfile = A2dpSettleProfile.CAR,
    ): A2dpSettleDecision {
        if (snapshot.mode == AudioManager.MODE_IN_CALL) return A2dpSettleDecision.READY
        val anchor = if (lastScoReleasedAtMs > 0L && lastScoReleasedAtMs <= startedAtMs) lastScoReleasedAtMs else startedAtMs
        if (nowMs - anchor >= profile.maxWaitMs) return A2dpSettleDecision.READY
        if (!isA2dpRouteRestored(snapshot)) return A2dpSettleDecision.WAIT_FOR_A2DP
        val confirmedAt = if (a2dpConfirmedAtMs >= 0L) a2dpConfirmedAtMs else nowMs
        val postEnough = nowMs - confirmedAt >= profile.postA2dpMs
        val totalEnough = nowMs - anchor >= profile.minTotalMs
        return if (postEnough && totalEnough) A2dpSettleDecision.READY else A2dpSettleDecision.WAIT_POST_SETTLE
    }

    fun audioModeName(mode: Int): String = when (mode) {
        AudioManager.MODE_NORMAL -> "NORMAL"
        AudioManager.MODE_RINGTONE -> "RINGTONE"
        AudioManager.MODE_IN_CALL -> "IN_CALL"
        AudioManager.MODE_IN_COMMUNICATION -> "IN_COMMUNICATION"
        AudioManager.MODE_CALL_SCREENING -> "CALL_SCREENING"
        else -> "MODE($mode)"
    }

    fun deviceTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BLUETOOTH_A2DP"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BLUETOOTH_SCO"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLE_HEADSET"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "BLE_SPEAKER"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "BUILTIN_SPEAKER"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "BUILTIN_EARPIECE"
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "BUILTIN_MIC"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "WIRED_HEADSET"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "WIRED_HEADPHONES"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEVICE"
        else -> "TYPE($type)"
    }

    /**
     * 기기 TextToSpeech 엔진이 장시간 유휴로 바인딩이 끊겨 재생 시작 전 오류가 났을 때
     * 엔진을 재초기화해 1회 재시도해야 하는지 판단한다.
     */
    fun shouldRetryTts(started: Boolean, retried: Boolean): Boolean = !started && !retried
}

/** 폰이 내는 소리: 말(Gemini 목소리 또는 기기의 TTS 엔진)과 신호음([Earcons]). 모두 메인 스레드에서 부른다. */
object Speaker {
    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ready = false

    /** 엔진이 뜨기 전에 들어온 말(또는 바인딩 끊김으로 1회 재연결 대기 중인 말). */
    private data class Pending(
        val text: String,
        val lead: Earcon?,
        val onDone: ((Boolean) -> Unit)?,
        val retried: Boolean = false,
        val deferOnFocusBusy: Boolean = false,
        val onDeferred: ((AudioFocusRequest?) -> Unit)? = null,
        val transient: Boolean = false,
    )
    private val waiting = ArrayDeque<Pending>()

    /** 현재 엔진에 넘겨 진행 중인 발화 정보(재생 시작 전 바인더 단절 시 1회 재연결 재시도에 쓴다). */
    private data class Attempt(val pending: Pending, @Volatile var started: Boolean = false)

    /** 엔진이 뜨면 할 일(목소리 목록 읽기 같은 것). 엔진이 끝내 안 뜨면 null 로 부른다. */
    private val onReady = ArrayList<(TextToSpeech?) -> Unit>()
    private val attempts = ConcurrentHashMap<String, Attempt>()

    /** 엔진에 넘긴 글(아직 다 읽지 않은 것). 엔진의 스레드에서도 읽으므로 동시 접근에 안전한 것을 쓴다. */
    private val texts = ConcurrentHashMap<String, String>()
    private var appContext: Context? = null

    /** 엔진에 오류 신호음을 붙여 뒀는지. 붙여 두면 오류 설명 바로 앞에 같은 줄에서 울린다(겹치지 않게). */
    private var errorLead = false
    private var ttsFocusRequest: AudioFocusRequest? = null
    /** 마지막으로 호출어 대기 또는 듣기에서 블루투스 SCO/통신 모드가 해제된 시각(elapsedRealtime)과 사유. */
    @Volatile private var lastBtScoReleasedAt = 0L
    @Volatile private var lastBtScoReason = ""
    @Volatile private var ttsSpeakGen = 0

    /** 할 말이 남아 있는지(읽는 중이거나 엔진이 뜨기를 기다리는 중, 또는 Gemini 가 만드는 중·말하는 중). */
    val busy: Boolean get() = texts.isNotEmpty() || waiting.isNotEmpty() || GeminiVoice.busy

    /** 신호음·Gemini AudioTrack·기기 TTS 모두 같은 미디어 음성 줄기를 쓴다. */
    internal val attributes: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(SpeakerAudio.RESPONSE_USAGE)
            .setContentType(SpeakerAudio.RESPONSE_CONTENT_TYPE)
            .build()
    }

    /** 블루투스 SCO/통신 모드가 방금 해제됐음을 기록해 직후 응답이 A2DP 복귀를 기다리게 한다. */
    internal fun noteBluetoothScoReleased(reason: String) {
        lastBtScoReleasedAt = SystemClock.elapsedRealtime()
        lastBtScoReason = reason
    }

    /** 현재 기기의 오디오 모드·통신 장치·A2DP 연결·미디어 라우팅 대상을 조회한다. */
    internal fun audioRouteSnapshot(ctx: Context): AudioRouteSnapshot {
        val am = runCatching { ctx.applicationContext.getSystemService(AudioManager::class.java) }.getOrNull()
            ?: return AudioRouteSnapshot(AudioManager.MODE_NORMAL, null, hasA2dpOutput = false, mediaTargetTypes = null)
        val mode = runCatching { am.mode }.getOrDefault(AudioManager.MODE_NORMAL)
        val commType = runCatching { am.communicationDevice?.type }.getOrNull()
        val hasA2dp = runCatching {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        }.getOrDefault(false)
        val mediaTargets: Set<Int>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { am.getAudioDevicesForAttributes(attributes).map { it.type }.toSet() }.getOrNull()
        } else {
            null
        }
        return AudioRouteSnapshot(mode, commType, hasA2dp, mediaTargets)
    }

    /** 차량 UI 모드(Android Auto·차량 도크 등)인지 확인한다. */
    internal fun isCarUiMode(ctx: Context): Boolean = runCatching {
        ctx.applicationContext.getSystemService(UiModeManager::class.java)?.currentModeType == Configuration.UI_MODE_TYPE_CAR
    }.getOrDefault(false)

    /** 현재 연결된 블루투스 출력 기기 이름과 차량 UI 모드로 안정화 프로필(차량 vs 이어폰)을 고른다. */
    private fun currentSettleProfile(ctx: Context): A2dpSettleProfile {
        val app = ctx.applicationContext
        val isCarUi = isCarUiMode(app)
        val btNames = runCatching {
            val am = app.getSystemService(AudioManager::class.java) ?: return@runCatching emptyList()
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .filter {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                .mapNotNull { it.productName?.toString()?.trim()?.takeIf(String::isNotEmpty) }
        }.getOrDefault(emptyList())
        return SpeakerAudio.settleProfileFor(isCarUi, btNames)
    }

    /** 지금 소리가 차량 블루투스 미디어(A2DP)로 나가는 상태인지. */
    internal fun isCarA2dp(ctx: Context): Boolean =
        SpeakerAudio.shouldAnnounceToCar(audioRouteSnapshot(ctx).hasA2dpOutput, currentSettleProfile(ctx))

    /**
     * 호출어 대기나 듣기(통화 모드 SCO)가 막 끝난 직후라면, 실제 A2DP 경로 복귀를 확인한 뒤
     * 기기 프로필(차량 vs 이어폰)에 맞는 안정화 여유까지 기다린다. 평상시 A2DP 유지 상태나 폰 스피커에서는 0ms 즉시 반환한다.
     * 백그라운드 재생 스레드에서 호출한다.
     */
    internal fun awaitBluetoothA2dpReady(ctx: Context, isCancelled: () -> Boolean = { false }) {
        val app = ctx.applicationContext
        val startedAt = SystemClock.elapsedRealtime()
        val releasedAt = lastBtScoReleasedAt
        val reason = lastBtScoReason.ifEmpty { "active-sco" }
        val profile = currentSettleProfile(app)
        var snap = audioRouteSnapshot(app)
        if (!SpeakerAudio.shouldWaitForA2dp(snap, releasedAt, startedAt, profile)) return
        var a2dpConfirmedAt = -1L
        while (!isCancelled()) {
            val now = SystemClock.elapsedRealtime()
            snap = audioRouteSnapshot(app)
            if (a2dpConfirmedAt < 0L && SpeakerAudio.isA2dpRouteRestored(snap)) {
                a2dpConfirmedAt = now
            } else if (!SpeakerAudio.isA2dpRouteRestored(snap)) {
                // 잠깐 풀렸다 다시 SCO 로 튀었으면 복귀 시각을 초기화한다.
                a2dpConfirmedAt = -1L
            }
            if (SpeakerAudio.evaluateA2dpSettle(snap, startedAt, releasedAt, a2dpConfirmedAt, now, profile) == A2dpSettleDecision.READY) {
                break
            }
            try {
                Thread.sleep(30L)
            } catch (_: InterruptedException) {
                break
            }
        }
        if (isCancelled()) return
        val waitedMs = SystemClock.elapsedRealtime() - startedAt
        if (waitedMs > 0L) {
            val confirmedText = if (a2dpConfirmedAt >= 0L) "${a2dpConfirmedAt - startedAt} ms" else "상한 도달"
            val targetText = snap.mediaTargetTypes?.joinToString(",") { SpeakerAudio.deviceTypeName(it) } ?: "-"
            Diagnostics.log(
                app,
                "· 오디오 경로 안정화 대기: ${waitedMs} ms (프로필=${profile.label}, 원인=$reason, A2DP 확인=$confirmedText, " +
                    "mode=${SpeakerAudio.audioModeName(snap.mode)}, comm=${snap.commDeviceType?.let { SpeakerAudio.deviceTypeName(it) } ?: "none"}, target=$targetText)",
            )
        }
    }

    /** 오디오 포커스 요청 결과(지연 승인/거절 시 재생을 강행하지 않고 보류할 수 있게 구분한다). */
    internal data class FocusResult(
        val granted: Boolean,
        val delayed: Boolean,
        val request: AudioFocusRequest?,
    )

    /** 답·보고 낭독 동안 다른 앱 재생 소리를 어떻게 다룰지(기본: 잠시 멈추기). */
    fun audioFocusMode(ctx: Context): ResponseAudioFocusMode =
        ResponseAudioFocusMode.of(
            ctx.applicationContext.getSharedPreferences(PREFS_VOICE, Context.MODE_PRIVATE)
                .getString(PREF_AUDIO_FOCUS_MODE, null),
        )

    fun setAudioFocusMode(ctx: Context, mode: ResponseAudioFocusMode) {
        ctx.applicationContext.getSharedPreferences(PREFS_VOICE, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_AUDIO_FOCUS_MODE, mode.id)
            .apply()
    }

    /**
     * 응답 음성 재생 동안 선택한 모드(잠시 멈추기 / 작게 줄이기)의 미디어 오디오 포커스를 잡는다(HFP 통화 속성을 쓰지 않는다).
     * [deferOnBusy] 가 true 이면 지연 포커스 승인을 허용하고, OS 가 DELAYED/FAILED 를 주면 `granted=false` 로 돌려준다.
     */
    internal fun acquireFocusResult(
        ctx: Context,
        deferOnBusy: Boolean = false,
        onDelayedGain: (() -> Unit)? = null,
    ): FocusResult {
        val app = ctx.applicationContext
        val am = runCatching { app.getSystemService(AudioManager::class.java) }.getOrNull()
            ?: return FocusResult(granted = true, delayed = false, request = null)
        val mode = audioFocusMode(app)
        return runCatching {
            val req = AudioFocusRequest.Builder(SpeakerAudio.focusGainFor(mode))
                .setAudioAttributes(attributes)
                .setAcceptsDelayedFocusGain(deferOnBusy)
                .setOnAudioFocusChangeListener(
                    { change ->
                        if (deferOnBusy && change == AudioManager.AUDIOFOCUS_GAIN) onDelayedGain?.invoke()
                    },
                    main,
                )
                .build()
            val res = am.requestAudioFocus(req)
            if (!deferOnBusy) {
                FocusResult(granted = true, delayed = false, request = req)
            } else when (res) {
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> FocusResult(granted = true, delayed = false, request = req)
                AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> FocusResult(granted = false, delayed = true, request = req)
                else -> FocusResult(granted = false, delayed = false, request = null)
            }
        }.onFailure {
            Diagnostics.log(app, "· 오디오 포커스 요청 실패(${mode.id}): ${it.javaClass.simpleName}")
        }.getOrDefault(FocusResult(granted = true, delayed = false, request = null))
            .also { if (it.granted && it.request != null) CarPlayback.hold(app, it.request) }
    }

    /** 응답 음성 재생 동안 미디어 오디오 포커스를 잡는다(기존 즉시 재생 호출용). */
    internal fun acquireFocus(ctx: Context): AudioFocusRequest? = acquireFocusResult(ctx, deferOnBusy = false).request

    /** 응답 음성 재생이 끝나면 잡아 둔 오디오 포커스를 즉시 돌려준다. */
    internal fun releaseFocus(ctx: Context, req: AudioFocusRequest?) {
        req ?: return
        CarPlayback.release(req)
        runCatching { ctx.applicationContext.getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(req) }
    }

    /** 차량·블루투스 테스트 시 실제 오디오 모드·통신 장치·출력 라우팅·미디어 음량을 확인하기 위한 진단 문자열(기기 이름 미포함). */
    internal fun describeAudioRoute(ctx: Context, track: AudioTrack? = null): String {
        val am = runCatching { ctx.applicationContext.getSystemService(AudioManager::class.java) }.getOrNull()
        val mode = am?.let { SpeakerAudio.audioModeName(it.mode) } ?: "UNKNOWN"
        val comm = am?.let { runCatching { it.communicationDevice }.getOrNull() }?.let { SpeakerAudio.deviceTypeName(it.type) } ?: "none"
        val routed = track?.let { runCatching { it.routedDevice }.getOrNull() }?.let { SpeakerAudio.deviceTypeName(it.type) } ?: "-"
        val focus = audioFocusMode(ctx).id
        val volume = am?.let {
            runCatching {
                val muted = if (it.isStreamMute(AudioManager.STREAM_MUSIC)) "(음소거)" else ""
                "${it.getStreamVolume(AudioManager.STREAM_MUSIC)}/${it.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}$muted"
            }.getOrNull()
        } ?: "-"
        return "usage=USAGE_MEDIA content=CONTENT_TYPE_SPEECH mode=$mode comm=$comm routed=$routed focus=$focus 음량=$volume"
    }

    /**
     * [text] 를 말한다. [lead] 가 있으면 그 신호음을 먼저 울리고 말한다(지금은 오류만).
     * 다 말했거나 [stop] 으로 끊겼으면 [onDone] 을 메인 스레드에서 한 번 부른다(끝까지 다 말했으면 true, 끊겼거나 실패면 false).
     * [deferOnFocusBusy] 가 true 이고 오디오 포커스가 지연·거절되면 재생하지 않고 [onDeferred] 를 부른다.
     * Gemini 목소리가 켜져 있으면 그쪽으로([GeminiVoice]), 아니면(또는 [cloud] 가 false 면) 기기 목소리로.
     */
    fun say(
        ctx: Context,
        text: String,
        lead: Earcon? = null,
        cloud: Boolean = true,
        deferOnFocusBusy: Boolean = false,
        onDeferred: ((AudioFocusRequest?) -> Unit)? = null,
        transient: Boolean = false,
        onDone: ((Boolean) -> Unit)? = null,
    ) {
        if (Diagnostics.quiet || text.isBlank()) {
            // 소리 없는 시험은 Gemini 도 부르지 않는다: 시험 턴의 실제 답을 바깥으로 보내지 않는다.
            if (text.isNotBlank() && !transient) Hud.said(text)
            onDone?.let { main.post { it(false) } }
            return
        }
        // 호출어 대기 서비스가 블루투스 통신 장치를 쥐고 있었다면 응답 재생 직전에 즉시 놓게 한다.
        WakeWordService.suspendMicNow()
        if (cloud && GeminiVoice.ready(ctx)) {
            // Gemini 가 실패하면 기기 목소리로 넘긴다: 그때 엔진이 바로 말할 수 있게 미리 띄워 둔다.
            start(ctx)
            return GeminiVoice.say(ctx, text, lead, onDone, deferOnFocusBusy, onDeferred, transient)
        }
        sayOnDevice(ctx, text, lead, deferOnFocusBusy, onDeferred, transient, onDone)
    }

    /** 기기의 TTS 엔진으로 말한다. */
    internal fun sayOnDevice(
        ctx: Context,
        text: String,
        lead: Earcon? = null,
        deferOnFocusBusy: Boolean = false,
        onDeferred: ((AudioFocusRequest?) -> Unit)? = null,
        transient: Boolean = false,
        onDone: ((Boolean) -> Unit)? = null,
    ) {
        val app = ctx.applicationContext
        appContext = app
        if (Diagnostics.quiet || text.isBlank()) {
            if (text.isNotBlank() && !transient) Hud.said(text)
            onDone?.let { main.post { it(false) } }
            return
        }
        val gen = ttsSpeakGen
        val now = SystemClock.elapsedRealtime()
        val needSettle = SpeakerAudio.shouldWaitForA2dp(audioRouteSnapshot(app), lastBtScoReleasedAt, now, currentSettleProfile(app))
        if (needSettle) {
            // 메인 스레드를 막지 않고 백그라운드에서 A2DP 복귀·안정화를 기다린 뒤 TTS 를 시작한다.
            val p = Pending(text, lead, onDone, deferOnFocusBusy = deferOnFocusBusy, onDeferred = onDeferred, transient = transient)
            waiting += p
            thread(name = "tts-a2dp-wait", isDaemon = true) {
                awaitBluetoothA2dpReady(app) { gen != ttsSpeakGen }
                main.post {
                    if (gen != ttsSpeakGen) return@post
                    if (!waiting.remove(p)) return@post
                    val engine = tts
                    if (engine != null && ready) {
                        Diagnostics.log(app, "· TTS 재생: ${describeAudioRoute(app)}")
                        speak(app, engine, p)
                    } else {
                        waiting += p
                        start(app)
                    }
                }
            }
            return
        }
        val p = Pending(text, lead, onDone, deferOnFocusBusy = deferOnFocusBusy, onDeferred = onDeferred, transient = transient)
        val engine = tts
        if (engine != null && ready) {
            Diagnostics.log(app, "· TTS 재생: ${describeAudioRoute(app)}")
            return speak(app, engine, p)
        }
        waiting += p
        start(app)
    }

    /** 하던 말과 밀린 말을 끊는다. 끊긴 말의 onDone 도 불린다(completed=false). */
    fun stop() {
        ttsSpeakGen++
        val pending = waiting.toList()
        waiting.clear()
        pending.forEach { p -> p.onDone?.let { main.post { it(false) } } }
        val active = attempts.values.toList()
        attempts.clear()
        texts.clear()
        active.forEach { a -> a.pending.onDone?.let { main.post { it(false) } } }
        GeminiVoice.stop()
        Hud.silent()
        if (ready) tts?.stop()
        releaseTtsFocus()
    }

    private fun releaseTtsFocus() {
        val req = ttsFocusRequest ?: return
        ttsFocusRequest = null
        appContext?.let { releaseFocus(it, req) }
    }

    /** 신호음 하나. 말과 따로 곧바로 울린다(말로 하면 녹음에 들어가거나 시간을 잡아먹는 자리에 쓴다). */
    fun earcon(ctx: Context, e: Earcon, quiet: Boolean = Diagnostics.quiet) {
        if (quiet) {
            if (e == Earcon.THINKING) Diagnostics.log(ctx, "· earcon ${e.name} (소리 없이)")
            return
        }
        val pcm = pcm.getOrPut(e) { Earcons.render(e) }
        runCatching {
            val track = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(Earcons.RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2)
                .build()
            track.write(pcm, 0, pcm.size)
            track.play()
            main.postDelayed({ track.release() }, pcm.size * 1000L / Earcons.RATE + 500)
        }.onFailure { Diagnostics.log(ctx, "· earcon ${e.name} 재생 실패: ${it.javaClass.simpleName} ${it.message}") }
        if (e == Earcon.THINKING) Diagnostics.log(ctx, "· earcon ${e.name}")
    }
    private val pcm = HashMap<Earcon, ShortArray>()

    /**
     * 블루투스 마이크가 열린 뒤 울리는 "이제 말하세요" 신호음. 통화 길이 열려 있는 동안 미디어 소리는 어디로 나갈지
     * 기기마다 다르므로, 마이크와 같은 통화 길로 낸다. 소리가 다 나갈 때까지 걸리는 시간(ms)을 돌려준다.
     */
    fun readyCueOverBluetooth(ctx: Context, quiet: Boolean = Diagnostics.quiet): Int {
        if (quiet) return 0
        val lead = currentSettleProfile(ctx).cueLeadMs
        return playOnCallPath(ctx, Earcons.readyCue(lead), lead, "준비 신호음")
    }

    /**
     * [sound] 를 블루투스 통화 길로 낸다. 앞의 [leadMs] 는 무음이라, 실제로 울릴 때 나간 곳을 [name] 으로 적는다.
     * 다 나갈 때까지 걸리는 시간(ms)을, 못 냈으면 0 을 돌려준다. [stopReadyCue] 로 거둔다.
     */
    internal fun playOnCallPath(ctx: Context, sound: ShortArray, leadMs: Int, name: String): Int {
        val app = ctx.applicationContext
        stopReadyCue()
        val profile = currentSettleProfile(app)
        val length = sound.size * 1000 / Earcons.RATE
        return runCatching {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(Earcons.RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(sound.size * 2)
                .build()
            track.write(sound, 0, sound.size)
            track.play()
            readyCue = track
            main.postDelayed({
                if (readyCue !== track) return@postDelayed
                val to = runCatching { track.routedDevice }.getOrNull()?.let { SpeakerAudio.deviceTypeName(it.type) } ?: "-"
                val volume = runCatching {
                    val am = app.getSystemService(AudioManager::class.java)
                    "${am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)}/${am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)}" +
                        ", 미디어 음량=${am.getStreamVolume(AudioManager.STREAM_MUSIC)}/${am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}"
                }.getOrDefault("-")
                Diagnostics.log(app, "· $name: 나간 곳=$to, 앞 무음 $leadMs ms, 길이 ${length - leadMs} ms, 프로필=${profile.label}, 통화 음량=$volume")
            }, leadMs.toLong())
            main.postDelayed({ if (readyCue === track) stopReadyCue() }, length + 500L)
            length
        }.onFailure {
            Diagnostics.log(app, "· $name 재생 실패: ${it.javaClass.simpleName} ${it.message}")
        }.getOrDefault(0)
    }

    private var readyCue: AudioTrack? = null

    /** 준비 신호음을 거둔다. 울리기 전에 듣기가 끝났는데 뒤늦게 "이제 말하세요" 소리가 나지 않게 한다. 메인 스레드에서 부른다. */
    fun stopReadyCue() {
        val track = readyCue ?: return
        readyCue = null
        runCatching { track.pause() }
        runCatching { track.release() }
    }

    /** 폰에 깔린(받아 둔) 한국어 음성들과 엔진이 지금 쓰는 음성의 이름. 엔진이 안 뜨면 빈 목록. */
    fun koreanVoices(ctx: Context, then: (List<Voice>, String?) -> Unit) = withEngine(ctx) { t ->
        if (t == null) then(emptyList(), null) else then(korean(t), t.voice?.name)
    }

    /** 고른 목소리·빠르기·높낮이를 곧바로 건다(저장은 [VoicePrefs.save]). 미리 들어 볼 때 쓴다. */
    fun use(ctx: Context, choice: VoicePrefs.Choice) = withEngine(ctx) { t -> t?.let { configure(it, choice) } }

    private fun withEngine(ctx: Context, action: (TextToSpeech?) -> Unit) {
        val t = tts
        if (t != null && ready) return action(t)
        onReady += action
        start(ctx)
    }

    private fun resetEngine() {
        ready = false
        val old = tts
        tts = null
        runCatching { old?.shutdown() }
    }

    private fun start(ctx: Context) {
        val app = ctx.applicationContext
        appContext = app
        if (tts != null) return
        tts = TextToSpeech(app) { status ->
            val t = tts
            if (status != TextToSpeech.SUCCESS || t == null) {
                Diagnostics.log(app, "· TTS 엔진이 뜨지 않음 (status $status)")
                tts = null
                val pending = waiting.toList()
                waiting.clear()
                pending.forEach { p -> p.onDone?.let { main.post { it(false) } } }
                onReady.toList().also { onReady.clear() }.forEach { it(null) }
                return@TextToSpeech
            }
            t.setAudioAttributes(attributes)
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String) {
                    val attempt = attempts[utteranceId]?.also { it.started = true }
                    texts[utteranceId]?.let { text ->
                        val rate = appContext?.let { VoicePrefs.load(it).rate } ?: 1f
                        Hud.speaking(text, externalSync = false, speechRate = rate, transient = attempt?.pending?.transient == true)
                    }
                }
                // 낱말을 읽기 시작할 때마다 온다(엔진에 따라 안 올 수도 있다 — 그때 HUD 는 시간으로 어림한다).
                override fun onRangeStart(utteranceId: String, start: Int, end: Int, frame: Int) {
                    if (texts.containsKey(utteranceId)) Hud.spoken(end)
                }
                override fun onDone(utteranceId: String) = finished(utteranceId, true)
                override fun onStop(utteranceId: String, interrupted: Boolean) = finished(utteranceId, !interrupted)
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String) = failed(utteranceId, TextToSpeech.ERROR)
                override fun onError(utteranceId: String, errorCode: Int) = failed(utteranceId, errorCode)
            })
            val korean = configure(t, VoicePrefs.load(app))
            errorLead = runCatching {
                val file = File(app.cacheDir, "earcon-error.wav").apply { writeBytes(Earcons.wav(Earcons.render(Earcon.ERROR))) }
                t.addEarcon(ERROR_LEAD, file) == TextToSpeech.SUCCESS
            }.getOrDefault(false)
            // 음성 이름은 엔진의 것(예: ko-kr-x-ism-local)이라 적어도 된다.
            Diagnostics.log(app, "· TTS ready: engine ${t.defaultEngine}, korean ${if (korean >= TextToSpeech.LANG_AVAILABLE) "ok" else "unavailable($korean)"}, " +
                "voice ${t.voice?.name}, rate ${VoicePrefs.load(app).rate}, pitch ${VoicePrefs.load(app).pitch}, " +
                "korean voices ${korean(t).joinToString(" ") { it.name }}")
            ready = true
            onReady.toList().also { onReady.clear() }.forEach { it(t) }
            while (waiting.isNotEmpty()) {
                val next = waiting.removeFirst()
                if (tts == null || !ready) {
                    waiting.addFirst(next)
                    break
                }
                speak(app, t, next)
            }
        }
    }

    /** 한국어로 맞추고, 고른 목소리가 있으면 그것으로. 고른 것이 없으면 엔진이 고른 한국어 음성 그대로다. */
    private fun configure(t: TextToSpeech, choice: VoicePrefs.Choice): Int {
        val korean = t.setLanguage(Locale.KOREAN)
        choice.voice?.let { name -> t.voices?.firstOrNull { it.name == name }?.let { t.voice = it } }
        t.setSpeechRate(choice.rate)
        t.setPitch(choice.pitch)
        return korean
    }

    private fun korean(t: TextToSpeech): List<Voice> = runCatching {
        t.voices.orEmpty()
            .filter { it.locale.language == "ko" && TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features }
            .sortedWith(compareBy<Voice> { it.isNetworkConnectionRequired }.thenBy { it.name })
    }.getOrDefault(emptyList())

    private fun speak(app: Context, t: TextToSpeech, pending: Pending) {
        if (ttsFocusRequest == null) {
            val focus = acquireFocusResult(
                app,
                deferOnBusy = pending.deferOnFocusBusy,
                onDelayedGain = ExternalAudio::onDelayedFocusGranted,
            )
            if (pending.deferOnFocusBusy && !focus.granted) {
                val delayedReq = if (focus.delayed) focus.request else null
                pending.onDeferred?.let { main.post { it(delayedReq) } }
                return
            }
            ttsFocusRequest = focus.request
        }
        val id = "jarvis-${System.nanoTime()}"
        if (pending.lead == Earcon.ERROR && errorLead) t.playEarcon(ERROR_LEAD, TextToSpeech.QUEUE_ADD, null, "$id-lead")
        texts[id] = pending.text
        attempts[id] = Attempt(pending)
        val ret = runCatching { t.speak(pending.text, TextToSpeech.QUEUE_ADD, null, id) }.getOrDefault(TextToSpeech.ERROR)
        if (ret != TextToSpeech.SUCCESS) {
            texts.remove(id)
            val attempt = attempts.remove(id)
            if (attempt != null && SpeakerAudio.shouldRetryTts(attempt.started, attempt.pending.retried)) {
                Diagnostics.log(app, "· TTS speak 실패(ret=$ret) — 바인딩 끊김으로 보고 엔진 재연결 재시도")
                resetEngine()
                waiting += attempt.pending.copy(retried = true)
                start(app)
            } else {
                Diagnostics.log(app, "· TTS speak 실패(ret=$ret)")
                if (texts.isEmpty()) {
                    Hud.silent()
                    releaseTtsFocus()
                }
                attempt?.pending?.onDone?.let { main.post { it(false) } }
            }
        }
    }

    // 엔진은 자기 스레드에서 알린다.
    private fun failed(id: String, errorCode: Int) {
        if (texts.remove(id) != null && texts.isEmpty()) {
            Hud.silent()
            main.post { if (texts.isEmpty() && waiting.isEmpty()) releaseTtsFocus() }
        }
        val attempt = attempts.remove(id) ?: return
        val app = appContext
        if (app != null && SpeakerAudio.shouldRetryTts(attempt.started, attempt.pending.retried)) {
            main.post {
                Diagnostics.log(app, "· TTS 오류(code=$errorCode) — 재생 전 실패라 엔진 재연결 재시도")
                resetEngine()
                waiting += attempt.pending.copy(retried = true)
                start(app)
            }
            return
        }
        app?.let { Diagnostics.log(it, "· TTS 오류(code=$errorCode, started=${attempt.started})") }
        attempt.pending.onDone?.let { main.post { it(false) } }
    }

    private fun finished(id: String, completed: Boolean) {
        if (texts.remove(id) != null && texts.isEmpty()) {
            Hud.silent()
            main.post { if (texts.isEmpty() && waiting.isEmpty()) releaseTtsFocus() }
        }
        val attempt = attempts.remove(id) ?: return
        attempt.pending.onDone?.let { main.post { it(completed) } }
    }

    private const val ERROR_LEAD = "[jarvis-error]"
    private const val PREFS_VOICE = "voice"
    private const val PREF_AUDIO_FOCUS_MODE = "audioFocusMode"
}
