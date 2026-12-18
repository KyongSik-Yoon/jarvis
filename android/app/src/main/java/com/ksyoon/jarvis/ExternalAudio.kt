package com.ksyoon.jarvis

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/** 타 앱의 통화·마이크·오디오 포커스 점유 여부를 판정하는 순수 정책(JVM 단위 테스트 가능). */
object ExternalAudioPolicy {
    /** 활성 녹음 세션 하나(자비스 자신의 호출어 감지와 외부 앱을 가르기 위해 세션 ID·묵음 여부만 담는다). */
    data class RecordingEntry(val sessionId: Int, val silenced: Boolean)

    /**
     * [entries] 중 자비스 자신([ownSessionId] 및 방금 해제한 유예 구간 내 [recentOwnSessionId])이 아닌
     * 비묵음 녹음 세션이 하나라도 있으면 true.
     * 시스템이 백그라운드로 묵음 처리한(`silenced=true`) 유령 세션은 무시한다.
     */
    fun hasExternalRecording(
        entries: List<RecordingEntry>,
        ownSessionId: Int,
        recentOwnSessionId: Int = AudioManager.AUDIO_SESSION_ID_GENERATE,
    ): Boolean = entries.any { entry ->
        !entry.silenced &&
            (ownSessionId <= 0 || entry.sessionId != ownSessionId) &&
            (recentOwnSessionId <= 0 || entry.sessionId != recentOwnSessionId)
    }

    /**
     * 현재 다른 앱이 통화·음성 통신·마이크를 점유해 자비스 낭독을 미뤄야 하면 사유 문구를, 바로 말해도 되면 null 을 돌려준다.
     * 자비스 호출어 대기가 스스로 `MODE_IN_COMMUNICATION`을 잡은 상태([ownCommunicationMode])는 외부 점유로 보지 않는다.
     * 일반 미디어 재생(`MODE_NORMAL` + 외부 마이크 미사용)은 음악 덕킹으로 낭독할 수 있으므로 null 이다.
     */
    fun busyReason(
        mode: Int,
        hasExternalRecording: Boolean,
        ownCommunicationMode: Boolean = false,
    ): String? = when {
        mode == AudioManager.MODE_IN_CALL -> "전화 통화 중"
        mode == AudioManager.MODE_RINGTONE -> "전화 벨소리 울리는 중"
        mode == AudioManager.MODE_CALL_SCREENING -> "통화 확인 중"
        mode == AudioManager.MODE_IN_COMMUNICATION && !ownCommunicationMode -> "다른 앱 음성 통신 중"
        hasExternalRecording -> "다른 앱 마이크 사용 중"
        else -> null
    }

    /** `requestAudioFocus` 결과가 지연(DELAYED) 또는 거절(FAILED)이면 재생을 강행하지 않고 보류해야 한다. */
    fun shouldDeferForFocusResult(result: Int): Boolean =
        result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED || result == AudioManager.AUDIOFOCUS_REQUEST_FAILED

    /**
     * 방금 자비스가 연 속삭(SpeechRecognizer)이 닫힌 직후 [graceWindowMs] 안에는
     * 속삭 프로세스가 아직 `MODE_IN_COMMUNICATION`·SCO 를 내려놓는 중일 수 있어,
     * 곧바로 타 앱 점유(2.5초 대기)로 확정하지 않고 짧은 유예 뒤 재확인한다.
     */
    fun isWithinPostListenGrace(elapsedSinceListenEndMs: Long, graceWindowMs: Long): Boolean =
        elapsedSinceListenEndMs in 0L until graceWindowMs
}

/**
 * 다른 앱의 통화·VoIP·마이크·독점 오디오 포커스 점유를 감지하고, 점유가 끝날 때까지 보류했다가
 * 안정화 뒤 1회 재개 콜백을 부른다. 보류 중인 알림·답이 있을 때만 리스너를 등록해 평소 대기 비용은 0 이다.
 * 모든 함수는 메인 스레드에서 부른다.
 */
object ExternalAudio {
    /** 타 앱의 마이크·통화가 끝난 뒤 대화 틈(예: 영어 회화 턴 사이)에 곧바로 끼어들지 않게 기다리는 안정화 시간. */
    private const val SETTLE_MS = 2_500L

    /** 포커스 FAILED 처럼 시스템 콜백이 오지 않을 수 있는 보류 상황을 위한 안전망 재확인 주기. */
    private const val RETRY_POLL_MS = 5_000L

    /** 호출어 대기 해제 직후 Android AudioManager 가 이전 세션·통신 모드를 비동기로 정리하는 짧은 유예 창. */
    private const val POST_WAKEWORD_RELEASE_GRACE_MS = 400L

    private val main = Handler(Looper.getMainLooper())
    private var watchingApp: Context? = null
    private var onReadyCallback: (() -> Unit)? = null
    private var modeListener: AudioManager.OnModeChangedListener? = null
    private var recordingCallback: AudioManager.AudioRecordingCallback? = null
    private var delayedFocusRequest: AudioFocusRequest? = null
    private var waitingForFocusGain = false

    private val settleTask = Runnable { tryResumeNow() }
    private val pollTask = Runnable { onPollTick() }

    /** 현재 외부 오디오 해제를 기다리며 리스너를 걸어 둔 상태인지. */
    val watching: Boolean get() = watchingApp != null

    /**
     * 지금 다른 앱이 통화·음성 통신·마이크를 점유하고 있는지 비침습으로 확인한다(오디오 포커스를 건드리지 않는다).
     * 자비스 자신의 호출어 감지([WakeWordService.activeRecorderSessionId])는 외부 녹음에서 제외한다.
     */
    fun busyReason(ctx: Context): String? {
        val am = runCatching { ctx.applicationContext.getSystemService(AudioManager::class.java) }.getOrNull() ?: return null
        val mode = runCatching { am.mode }.getOrDefault(AudioManager.MODE_NORMAL)
        val now = SystemClock.elapsedRealtime()
        val ownSessionId = WakeWordService.activeRecorderSessionId
        val recentOwnSessionId = if (
            WakeWordService.lastReleasedAtMs > 0L &&
            ExternalAudioPolicy.isWithinPostListenGrace(now - WakeWordService.lastReleasedAtMs, POST_WAKEWORD_RELEASE_GRACE_MS)
        ) {
            WakeWordService.lastReleasedSessionId
        } else {
            AudioManager.AUDIO_SESSION_ID_GENERATE
        }
        val entries = runCatching { am.activeRecordingConfigurations }.getOrDefault(emptyList()).map { cfg ->
            ExternalAudioPolicy.RecordingEntry(
                sessionId = cfg.clientAudioSessionId,
                silenced = cfg.isClientSilenced,
            )
        }
        val externalRec = ExternalAudioPolicy.hasExternalRecording(entries, ownSessionId, recentOwnSessionId)
        val ownComm = WakeWordService.holdingCommMode || (
            WakeWordService.lastCommReleasedAtMs > 0L &&
                ExternalAudioPolicy.isWithinPostListenGrace(now - WakeWordService.lastCommReleasedAtMs, POST_WAKEWORD_RELEASE_GRACE_MS)
            )
        return ExternalAudioPolicy.busyReason(mode, externalRec, ownCommunicationMode = ownComm)
    }

    /**
     * 외부 오디오 점유가 끝나거나 지연 포커스([delayedFocus])가 승인될 때까지 감시한 뒤 [onReady] 를 부른다.
     * 이미 감시 중이면 콜백과 지연 포커스 정보만 갱신한다.
     */
    fun watchUntilClear(ctx: Context, delayedFocus: AudioFocusRequest? = null, onReady: () -> Unit) {
        val app = ctx.applicationContext
        onReadyCallback = onReady
        if (delayedFocus != null) {
            if (delayedFocusRequest != null && delayedFocusRequest !== delayedFocus) {
                Speaker.releaseFocus(app, delayedFocusRequest)
            }
            delayedFocusRequest = delayedFocus
            waitingForFocusGain = true
        }
        if (watchingApp == null) {
            watchingApp = app
            val am = runCatching { app.getSystemService(AudioManager::class.java) }.getOrNull()
            if (am != null) {
                val ml = AudioManager.OnModeChangedListener { onAudioEnvironmentChanged() }
                val rc = object : AudioManager.AudioRecordingCallback() {
                    override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                        onAudioEnvironmentChanged()
                    }
                }
                runCatching { am.addOnModeChangedListener(app.mainExecutor, ml) }.onSuccess { modeListener = ml }
                runCatching { am.registerAudioRecordingCallback(rc, main) }.onSuccess { recordingCallback = rc }
            }
        }
        scheduleNextCheck()
    }

    /** 지연 포커스 요청(`AUDIOFOCUS_REQUEST_DELAYED`)이 실제로 승인(`AUDIOFOCUS_GAIN`)됐을 때 호출한다. */
    fun onDelayedFocusGranted() {
        main.post {
            val app = watchingApp ?: return@post
            waitingForFocusGain = false
            // 재개 직후 Speaker.acquireFocus 가 새 포커스를 잡으므로 대기용 요청은 깔끔히 반납한다.
            delayedFocusRequest?.let { Speaker.releaseFocus(app, it) }
            delayedFocusRequest = null
            onAudioEnvironmentChanged()
        }
    }

    /** 감시 중인 리스너·타이머·지연 포커스 요청을 모두 정리한다. */
    fun stopWatching(ctx: Context? = null) {
        main.removeCallbacks(settleTask)
        main.removeCallbacks(pollTask)
        val app = ctx?.applicationContext ?: watchingApp
        val am = app?.let { runCatching { it.getSystemService(AudioManager::class.java) }.getOrNull() }
        modeListener?.let { l -> runCatching { am?.removeOnModeChangedListener(l) } }
        recordingCallback?.let { cb -> runCatching { am?.unregisterAudioRecordingCallback(cb) } }
        delayedFocusRequest?.let { req -> if (app != null) Speaker.releaseFocus(app, req) }
        modeListener = null
        recordingCallback = null
        delayedFocusRequest = null
        waitingForFocusGain = false
        watchingApp = null
        onReadyCallback = null
    }

    private fun onAudioEnvironmentChanged() {
        val app = watchingApp ?: return
        main.removeCallbacks(settleTask)
        if (waitingForFocusGain || busyReason(app) != null) {
            schedulePoll()
            return
        }
        // 외부 점유가 막 끝난 직후 짧은 대화 틈에 끼어들지 않도록 안정화 시간 뒤에 다시 확인한다.
        main.removeCallbacks(pollTask)
        main.postDelayed(settleTask, SETTLE_MS)
    }

    private fun onPollTick() {
        val app = watchingApp ?: return
        if (waitingForFocusGain) {
            // 지연 포커스는 OS 콜백을 기다리되, 외부 통화·녹음이 없고 5초가 지났으면 재시도할 수 있게 한 번 풀어 본다.
            if (busyReason(app) == null) {
                waitingForFocusGain = false
                delayedFocusRequest?.let { Speaker.releaseFocus(app, it) }
                delayedFocusRequest = null
                tryResumeNow()
            } else {
                schedulePoll()
            }
            return
        }
        if (busyReason(app) != null) {
            schedulePoll()
        } else {
            main.removeCallbacks(settleTask)
            main.postDelayed(settleTask, SETTLE_MS)
        }
    }

    private fun scheduleNextCheck() {
        val app = watchingApp ?: return
        main.removeCallbacks(settleTask)
        if (!waitingForFocusGain && busyReason(app) == null) {
            main.removeCallbacks(pollTask)
            main.postDelayed(settleTask, SETTLE_MS)
        } else {
            schedulePoll()
        }
    }

    private fun schedulePoll() {
        main.removeCallbacks(pollTask)
        if (watchingApp != null) main.postDelayed(pollTask, RETRY_POLL_MS)
    }

    private fun tryResumeNow() {
        val app = watchingApp ?: return
        if (waitingForFocusGain || busyReason(app) != null) {
            schedulePoll()
            return
        }
        val callback = onReadyCallback
        stopWatching(app)
        Diagnostics.log(app, "· 외부 오디오 점유 해제 — 보류된 알림·답 재생 재개")
        callback?.invoke()
    }
}
