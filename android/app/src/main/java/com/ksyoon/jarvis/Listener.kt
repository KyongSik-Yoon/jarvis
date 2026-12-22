package com.ksyoon.jarvis

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/**
 * 속삭의 인식 서비스를 불러 한 마디를 듣는다. 결과와 조건을 로그 한 줄로 남기고, 들은 말은 [Conversation] 에
 * 넘긴다. 오류는 화면을 못 보는 상황을 위해 소리로 알린다.
 *
 * SpeechRecognizer 는 메인 스레드에서만 쓸 수 있다. 여기의 함수는 모두 메인 스레드에서 부른다.
 */
object Listener {
    private var recognizer: SpeechRecognizer? = null
    private var cell: Cell? = null
    private var startedAt = 0L
    private var heardSpeech = false
    private var stopping = false
    private var usedBtSco = false
    private var speechGate = SpeechStartGate()
    /** 마지막으로 속삭 듣기(정상 종료·타임아웃·취소 포함)가 끝난 시각(elapsedRealtime). */
    @Volatile var lastEndedAt = 0L
        private set
    private val idleWatchers = mutableSetOf<() -> Unit>()
    private val handler = Handler(Looper.getMainLooper())
    private var watchdog: Runnable? = null
    private var noSpeechTimer: Runnable? = null

    /** 속삭이 이만큼 아무 소식이 없으면 죽은 요청으로 본다. 듣는 동안에는 소리 크기가 계속 오고, 받아쓰기는 몇 초다. */
    private const val SILENCE_LIMIT_MS = 30_000L

    /** 직접 부른 뒤 말소리가 시작되지 않을 때 최대 대기 시간(배경 소음에 속삭이 오래 묶이지 않게). */
    const val NO_SPEECH_DIRECT_MS = 8_000L

    /** 답 뒤 자동 이어 듣기에서 말소리가 시작되지 않을 때 최대 대기 시간. */
    const val NO_SPEECH_FOLLOW_UP_MS = 5_000L

    /** 마이크 점검이 열어 두는 시간. 화면 밖 마이크가 5초쯤 뒤에 막히는 경우가 있어 그보다 길게 둔다. */
    private const val PROBE_MS = 7_000L

    /** 차 소리 시험에서 마이크가 열리기를 기다리는 가장 긴 시간. 블루투스는 보통 1~2초다. */
    private const val OPEN_LIMIT_MS = 8_000L

    /** 시험 소리를 다 낸 뒤 닫기까지의 여유: 차가 소리를 조금 늦게 틀어도 끝이 잘리지 않게. */
    private const val CALL_PATH_TAIL_MS = 600L

    /** 속삭이 알리는 소리 크기의 바닥. 막힌 마이크는 0 만 주므로 이 값에 머문다. */
    private const val SILENT_DB = -90f

    /** 준비 신호음이 끝나기까지 이만큼 걸리면(차) 늦게 알린 것으로 본다. */
    private const val LATE_CUE_MS = 1_000

    /** 말하라는 신호를 늦게 냈으면, 말을 기다리는 시간도 신호음이 끝난 때부터 잰다. 곧바로 알린 때(이어폰·폰)는 그대로다. */
    internal fun noSpeechAfterCue(limitMs: Long, cueMs: Int): Long = if (cueMs >= LATE_CUE_MS) limitMs + cueMs else limitMs

    val listening: Boolean get() = recognizer != null

    /** 지금 듣는 동안 말소리가 시작됐는지(자동 이어 듣기 취소 시 말하기 시작한 턴을 끊지 않으려고 쓴다). */
    val spoke: Boolean get() = heardSpeech || stopping

    /** 듣기가 끝날 때(결과든 오류든) 한 번 불린다. */
    fun whenIdle(block: () -> Unit) { idleWatchers += block }

    private fun checkListenSco(app: Context) {
        if (!usedBtSco && SpeakerAudio.isMediaRoutedToSco(Speaker.audioRouteSnapshot(app))) {
            usedBtSco = true
        }
    }

    /** 듣기를 오류 없이 조용히 접는다(취소 버튼 또는 자동 이어 듣기 화면 이탈 시). */
    fun cancel(ctx: Context) {
        val r = recognizer ?: return
        val app = ctx.applicationContext
        val c = cell
        val hadSco = usedBtSco || SpeakerAudio.isMediaRoutedToSco(Speaker.audioRouteSnapshot(app))
        watchdog?.let(handler::removeCallbacks)
        watchdog = null
        noSpeechTimer?.let(handler::removeCallbacks)
        noSpeechTimer = null
        Speaker.stopReadyCue()
        runCatching { r.cancel() }
        runCatching { r.destroy() }
        recognizer = null
        cell = null
        heardSpeech = false
        stopping = false
        usedBtSco = false
        lastEndedAt = SystemClock.elapsedRealtime()
        if (hadSco) Speaker.noteBluetoothScoReleased("listen-sco")
        Hud.listening(false)
        Diagnostics.log(app, "■ ${c?.describe() ?: "listen"} → CANCELLED (조용히 접음)")
        idle()
    }

    /** 듣기 시작. 이미 듣는 중이면 그만 듣고 받아쓰게 한다 — 버튼 하나로 시작과 끝을 낸다. */
    fun toggle(ctx: Context, trigger: String, quiet: Boolean = false, silentReady: Boolean = false) {
        val app = ctx.applicationContext
        if (recognizer == null) Diagnostics.quiet = quiet
        recognizer?.let {
            // 받아쓰는 중에 한 번 더 멈추라고 하면 시스템이 CLIENT 오류로 요청을 끝내 버린다.
            if (stopping) {
                Diagnostics.log(app, "· 받아쓰는 중 — 기다리세요 (trigger=$trigger)")
                return
            }
            stopping = true
            noSpeechTimer?.let(handler::removeCallbacks)
            noSpeechTimer = null
            Speaker.stopReadyCue()
            Diagnostics.log(app, "· stop requested (trigger=$trigger)")
            it.stopListening()
            return
        }
        val c = Diagnostics.cell(app, trigger)
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            end(app, c, "FAIL 마이크 권한이 없음", "마이크 권한이 없습니다. 자비스 앱을 열어 허락해 주세요.")
            return
        }
        if (!Soksak.installed(app, c.target)) {
            end(app, c, "FAIL ${c.target} 에 인식 서비스가 없음", "속삭 설정에서 다른 앱에서 받아쓰기를 켜 주세요.")
            return
        }
        // 호출어 대기 서비스가 마이크를 잡고 있으면 속삭이 열기 전에 즉시 놓게 한다.
        WakeWordService.suspendMicNow()
        val r = SpeechRecognizer.createSpeechRecognizer(app, Soksak.component(c.target))
        recognizer = r
        cell = c
        Hud.listening(true)
        startedAt = SystemClock.elapsedRealtime()
        heardSpeech = false
        stopping = false
        usedBtSco = false
        speechGate = SpeechStartGate()
        val noSpeechLimit = if (trigger == "follow-up") NO_SPEECH_FOLLOW_UP_MS else NO_SPEECH_DIRECT_MS
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                alive(app, c)
                checkListenSco(app)
                Hud.micReady()
                // 블루투스 마이크는 "네, 보스." 뒤로도 통화 길이 열리기까지 1초 안팎이 더 걸린다: 열린 때를 소리로 따로 알린다.
                // 폰 마이크는 곧바로 열리므로, 음성 응답으로 이미 알린 호출에 뽕 소리를 겹치지 않는다.
                val cueMs = when {
                    SpeakerAudio.isListeningOverBluetooth(Speaker.audioRouteSnapshot(app)) -> Speaker.readyCueOverBluetooth(app)
                    !silentReady && !Diagnostics.quiet -> {
                        Speaker.earcon(app, Earcon.LISTEN)
                        Earcons.durationMs(Earcon.LISTEN)
                    }
                    else -> 0
                }
                if (cueMs > 0) speechGate.cuePlaying(SystemClock.elapsedRealtime(), cueMs)
                armNoSpeech(app, c, noSpeechAfterCue(noSpeechLimit, cueMs))
                Diagnostics.log(app, "· ready after ${elapsed()} ms (무발화 제한 ${noSpeechLimit / 1000}초)")
            }
            override fun onBeginningOfSpeech() {
                alive(app, c)
                checkListenSco(app)
                if (speechGate.begin(SystemClock.elapsedRealtime())) speechStarted()
            }
            override fun onRmsChanged(rmsdB: Float) {
                alive(app, c)
                if (speechGate.level(SystemClock.elapsedRealtime(), rmsdB)) speechStarted()
                Hud.level(rmsdB)
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                alive(app, c)
                checkListenSco(app)
                noSpeechTimer?.let(handler::removeCallbacks)
                noSpeechTimer = null
                stopping = true
                Speaker.stopReadyCue()
                Speaker.earcon(app, Earcon.HEARD)
                Diagnostics.log(app, "· end of speech at ${elapsed()} ms")
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onError(error: Int) {
                val nothingSaid = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                end(app, c, "FAIL ${errorName(error)} at ${elapsed()} ms (sound heard: $heardSpeech)", errorKo(error), nothingSaid = nothingSaid)
            }

            override fun onResults(results: Bundle?) {
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                end(app, c, "OK ${text.length} chars in ${elapsed()} ms (sound heard: $heardSpeech): $text", null, heard = text)
            }
        })
        Diagnostics.log(app, "▶ ${c.describe()}")
        alive(app, c)
        r.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, app.packageName),
        )
    }

    /**
     * [CallPathTest] 용: 부를 때와 똑같이 속삭의 마이크를 열고, 열리자마자 통화 길로 [sound] 를 낸다. 다 나가면 닫는다.
     * 받아쓴 글은 버린다. 듣기가 어떻게 끝나든 [done] 이 한 번 불린다.
     */
    fun playWhileOpen(ctx: Context, sound: ShortArray, done: (CallPathTest.Outcome) -> Unit) {
        val app = ctx.applicationContext
        val target = Soksak.target(app)
        val problem = when {
            recognizer != null -> "이미 듣는 중입니다."
            app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED -> "마이크 권한이 없습니다."
            !Soksak.installed(app, target) -> "속삭 설정에서 다른 앱에서 받아쓰기를 켜 주세요."
            else -> null
        }
        if (problem != null) return done(CallPathTest.Outcome(0, 0, "-", problem))
        WakeWordService.suspendMicNow()
        val r = SpeechRecognizer.createSpeechRecognizer(app, Soksak.component(target))
        recognizer = r
        startedAt = SystemClock.elapsedRealtime()
        stopping = false
        var readyMs = 0L
        var length = 0
        var route = "-"
        var error: String? = "마이크가 열리기 전에 끝났습니다."
        var limit: Runnable? = null
        // 끝나는 길이 여럿이라(다 냄·오류·취소) 듣기가 비는 한곳에서만 알린다.
        whenIdle {
            limit?.let(handler::removeCallbacks)
            WakeWordService.resumeMic(app)
            val played = if (length > 0) (elapsed() - readyMs).coerceAtMost(length.toLong()) else 0L
            done(CallPathTest.Outcome(readyMs, played, route, error))
        }
        fun close(why: String?) {
            if (recognizer !== r) return
            error = why
            val hadSco = SpeakerAudio.isMediaRoutedToSco(Speaker.audioRouteSnapshot(app))
            Speaker.stopReadyCue()
            runCatching { r.cancel() }
            runCatching { r.destroy() }
            recognizer = null
            stopping = false
            lastEndedAt = SystemClock.elapsedRealtime()
            if (hadSco) Speaker.noteBluetoothScoReleased("listen-sco")
            idle()
        }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (recognizer !== r) return
                readyMs = elapsed()
                val snapshot = Speaker.audioRouteSnapshot(app)
                route = "통화 장치=${snapshot.commDeviceType?.let(SpeakerAudio::deviceTypeName) ?: "-"}"
                if (!SpeakerAudio.isListeningOverBluetooth(snapshot)) return close("차의 통화 소리로 이어지지 않았습니다. 폰이 차에 연결돼 있는지 봐 주세요.")
                error = "소리를 다 내기 전에 듣기가 끝났습니다."
                length = Speaker.playOnCallPath(app, sound, 0, "차 소리 시험")
                if (length == 0) return close("소리를 내지 못했습니다.")
                limit?.let(handler::removeCallbacks)
                limit = Runnable { close(null) }.also { handler.postDelayed(it, length + CALL_PATH_TAIL_MS) }
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() = close("속삭이 말이 끝난 줄 알고 먼저 닫았습니다.")
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onError(error: Int) = close("속삭 오류 ${errorName(error)}")
            override fun onResults(results: Bundle?) = close("속삭이 먼저 끝냈습니다.")
        })
        limit = Runnable { close("속삭이 응답하지 않습니다.") }.also { handler.postDelayed(it, OPEN_LIMIT_MS) }
        r.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, app.packageName),
        )
    }

    /**
     * 시험용: 마이크가 막히는지만 본다. [PROBE_MS] 동안 열어 두었다가 취소한다 — 받아쓰게 두지 않고, 결과가 와도 버린다.
     * 그래서 주변 말소리가 글이 되어 어디로 가는 일이 없다. 로그에는 소리가 온 마지막 시각과 가장 큰 소리만 남는다.
     */
    fun probe(ctx: Context) {
        val app = ctx.applicationContext
        if (recognizer != null) return Diagnostics.log(app, "· probe skipped: already listening")
        val c = Diagnostics.cell(app, "probe")
        if (!Soksak.installed(app, c.target)) return Diagnostics.log(app, "■ ${c.describe()} → FAIL ${c.target} 에 인식 서비스가 없음")
        WakeWordService.suspendMicNow()
        val r = SpeechRecognizer.createSpeechRecognizer(app, Soksak.component(c.target))
        recognizer = r
        startedAt = SystemClock.elapsedRealtime()
        // 화면이 꺼진 폰에서도 정해진 시간에 닫히게 깨워 둔다.
        val awake = app.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:probe").apply { acquire(PROBE_MS + 10_000L) }
        var loudest = SILENT_DB
        var soundUntil = -1L
        var timer: Runnable? = null
        fun done(outcome: String) {
            if (recognizer !== r) return
            timer?.let(handler::removeCallbacks)
            r.destroy()
            recognizer = null
            runCatching { awake.release() }
            Diagnostics.log(app, "■ ${c.describe()} → $outcome; sound until ${soundUntil} ms, loudest ${loudest.toInt()} dB")
            WakeWordService.resumeMic(app)
            idle()
        }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Diagnostics.log(app, "· ready after ${elapsed()} ms")
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {
                if (rmsdB > SILENT_DB) {
                    soundUntil = elapsed()
                    if (rmsdB > loudest) loudest = rmsdB
                }
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            // 속삭이 말이 끝났다고 보고 받아쓰려는 참이다. 받아쓰기 전에 버린다.
            override fun onEndOfSpeech() {
                runCatching { r.cancel() }
                done("OPEN until auto-stop at ${elapsed()} ms")
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onError(error: Int) = done("FAIL ${errorName(error)} at ${elapsed()} ms")
            override fun onResults(results: Bundle?) = done("OPEN, a result came at ${elapsed()} ms and was discarded")
        })
        timer = Runnable {
            runCatching { r.cancel() }
            done("OPEN for ${elapsed()} ms")
        }.also { handler.postDelayed(it, PROBE_MS) }
        Diagnostics.log(app, "▶ ${c.describe()}")
        r.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, app.packageName),
        )
    }

    /** 속삭에서 소식이 왔다: 감시 타이머를 다시 건다. 타이머가 다 되면 요청을 버리고 실패로 적는다. */
    private fun alive(app: Context, c: Cell) {
        watchdog?.let(handler::removeCallbacks)
        watchdog = Runnable {
            if (recognizer == null) return@Runnable
            runCatching { recognizer?.cancel() }
            end(app, c, "FAIL no callback for ${SILENCE_LIMIT_MS / 1000}s (at ${elapsed()} ms)", "속삭이 응답하지 않습니다.")
        }.also { handler.postDelayed(it, SILENCE_LIMIT_MS) }
    }

    private fun speechStarted() {
        noSpeechTimer?.let(handler::removeCallbacks)
        noSpeechTimer = null
        heardSpeech = true
    }

    /** 준비 완료 뒤 [limitMs] 동안 말소리가 시작되지 않으면 직접 종료한다(배경 소음에 속삭이 오래 묶이지 않게). */
    private fun armNoSpeech(app: Context, c: Cell, limitMs: Long) {
        noSpeechTimer?.let(handler::removeCallbacks)
        noSpeechTimer = Runnable {
            if (recognizer == null || heardSpeech || stopping) return@Runnable
            runCatching { recognizer?.cancel() }
            end(app, c, "FAIL NO_SPEECH_TIMEOUT at ${elapsed()} ms (limit=${limitMs}ms)", "말씀이 들리지 않았습니다.", nothingSaid = true)
        }.also { handler.postDelayed(it, limitMs) }
    }

    private fun end(app: Context, c: Cell, outcome: String, say: String?, heard: String? = null, nothingSaid: Boolean = false) {
        val hadSco = usedBtSco || SpeakerAudio.isMediaRoutedToSco(Speaker.audioRouteSnapshot(app))
        watchdog?.let(handler::removeCallbacks)
        watchdog = null
        noSpeechTimer?.let(handler::removeCallbacks)
        noSpeechTimer = null
        Speaker.stopReadyCue()
        recognizer?.destroy()
        recognizer = null
        cell = null
        usedBtSco = false
        lastEndedAt = SystemClock.elapsedRealtime()
        if (hadSco) Speaker.noteBluetoothScoReleased("listen-sco")
        Hud.listening(false)
        Diagnostics.log(app, "■ ${c.describe()} → $outcome")
        // 대화가 먼저 안다: 받아쓴 말이 있으면 전송 대기로, 없으면 사유를 말하고 붙잡아 둔 답 읽기로 간다.
        if (heard != null) Conversation.heard(app, heard) else Conversation.notHeard(app, say.orEmpty(), nothingSaid)
        idle()
    }

    private fun idle() {
        val watchers = idleWatchers.toList()
        idleWatchers.clear()
        watchers.forEach { it() }
    }

    private fun elapsed() = SystemClock.elapsedRealtime() - startedAt

    fun errorName(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "NETWORK_TIMEOUT"
        SpeechRecognizer.ERROR_NETWORK -> "NETWORK"
        SpeechRecognizer.ERROR_AUDIO -> "AUDIO"
        SpeechRecognizer.ERROR_SERVER -> "SERVER"
        SpeechRecognizer.ERROR_CLIENT -> "CLIENT"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "SPEECH_TIMEOUT"
        SpeechRecognizer.ERROR_NO_MATCH -> "NO_MATCH"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "RECOGNIZER_BUSY"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "INSUFFICIENT_PERMISSIONS"
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "TOO_MANY_REQUESTS"
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "SERVER_DISCONNECTED"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "LANGUAGE_NOT_SUPPORTED"
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "LANGUAGE_UNAVAILABLE(model not downloaded)"
        else -> "ERROR_$error"
    }

    /** 화면을 못 볼 때 듣는 설명. 마이크가 막힌 것(AUDIO, 권한)과 말이 없던 것을 귀로 구분할 수 있어야 한다. */
    private fun errorKo(error: Int): String = when (error) {
        // 속삭이 화면 밖에서 마이크를 쓸 자격이 없을 때 이렇게 끝난다. 속삭의 버블이나 접근성(자동 입력)이 켜져 있으면 자격이 생긴다.
        SpeechRecognizer.ERROR_AUDIO -> "마이크에서 소리가 오지 않았습니다. 속삭의 버블이나 자동 입력이 켜져 있는지 확인해 주세요."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "마이크 권한이 막혔습니다."
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "말씀이 들리지 않았습니다."
        SpeechRecognizer.ERROR_NO_MATCH -> "알아듣지 못했습니다. 다시 말씀해 주세요."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "속삭이 다른 받아쓰기를 하고 있습니다."
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "속삭에 받아쓰기 모델이 없습니다."
        SpeechRecognizer.ERROR_SERVER -> "받아쓰기에 실패했습니다."
        else -> "받아쓰기 오류, 코드 $error."
    }
}

/**
 * 준비 신호음이 마이크로 되돌아온 것을 말소리로 치지 않는다. 속삭은 "소리가 시작됐다"를 크기만 보고 한 번만 알리므로,
 * 신호음이 그 한 번을 써 버리면 아무 말이 없어도 무발화 제한이 풀린다. 신호음 동안 온 알림은 미뤄 두었다가,
 * 끝난 뒤에도 그만큼 큰 소리가 이어질 때 말이 시작된 것으로 본다.
 */
internal class SpeechStartGate {
    private var cueUntil = 0L
    private var held = false

    fun cuePlaying(now: Long, lengthMs: Int) {
        cueUntil = now + lengthMs + ECHO_TAIL_MS
    }

    /** 속삭이 소리가 시작됐다고 알렸다. 말소리로 쳐도 되면 true. */
    fun begin(now: Long): Boolean {
        held = now < cueUntil
        return !held
    }

    /** 소리 크기가 왔다. 미뤄 둔 알림을 이제 말소리로 쳐도 되면 한 번 true. */
    fun level(now: Long, db: Float): Boolean {
        if (!held || now < cueUntil || db < SPEECH_DB) return false
        held = false
        return true
    }

    companion object {
        /** 블루투스로 나간 소리가 차 안에 울리고 마이크로 돌아오기까지의 여유. */
        const val ECHO_TAIL_MS = 400L

        /** 속삭이 소리가 시작됐다고 보는 크기(최대 진폭 1500)를 dBFS 로. */
        const val SPEECH_DB = -26.8f
    }
}
