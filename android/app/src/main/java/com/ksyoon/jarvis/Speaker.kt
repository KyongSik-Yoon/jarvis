package com.ksyoon.jarvis

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** 응답 음성·신호음 오디오 속성 상수와 진단용 라우팅 이름 변환(JVM 단위 테스트 가능). */
object SpeakerAudio {
    /**
     * 차량 블루투스(HFP/SCO 통화 모드 전환)를 피하고 A2DP 미디어 경로로 재생하기 위해
     * `USAGE_ASSISTANT` 대신 `USAGE_MEDIA` + `CONTENT_TYPE_SPEECH` 로 통일한다.
     */
    const val RESPONSE_USAGE: Int = AudioAttributes.USAGE_MEDIA
    const val RESPONSE_CONTENT_TYPE: Int = AudioAttributes.CONTENT_TYPE_SPEECH
    /** 차량·음악 재생 중 응답이 자연스럽게 덕킹되고 A2DP 채널이 열리도록 일시 덕킹 포커스를 쓴다. */
    const val RESPONSE_FOCUS_GAIN: Int = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK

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
    private data class Pending(val text: String, val lead: Earcon?, val onDone: ((Boolean) -> Unit)?, val retried: Boolean = false)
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

    /** 할 말이 남아 있는지(읽는 중이거나 엔진이 뜨기를 기다리는 중, 또는 Gemini 가 만드는 중·말하는 중). */
    val busy: Boolean get() = texts.isNotEmpty() || waiting.isNotEmpty() || GeminiVoice.busy

    /** 신호음·Gemini AudioTrack·기기 TTS 모두 같은 미디어 음성 줄기를 쓴다. */
    internal val attributes: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(SpeakerAudio.RESPONSE_USAGE)
            .setContentType(SpeakerAudio.RESPONSE_CONTENT_TYPE)
            .build()
    }

    /** 응답 음성 재생 동안 미디어 일시 덕킹 오디오 포커스를 잡는다(HFP 통화 속성을 쓰지 않는다). */
    internal fun acquireFocus(ctx: Context): AudioFocusRequest? = runCatching {
        val am = ctx.applicationContext.getSystemService(AudioManager::class.java) ?: return null
        val req = AudioFocusRequest.Builder(SpeakerAudio.RESPONSE_FOCUS_GAIN)
            .setAudioAttributes(attributes)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener { }
            .build()
        am.requestAudioFocus(req)
        req
    }.getOrNull()

    /** 응답 음성 재생이 끝나면 잡아 둔 오디오 포커스를 즉시 돌려준다. */
    internal fun releaseFocus(ctx: Context, req: AudioFocusRequest?) {
        req ?: return
        runCatching { ctx.applicationContext.getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(req) }
    }

    /** 차량·블루투스 테스트 시 실제 오디오 모드·통신 장치·출력 라우팅을 확인하기 위한 진단 문자열(기기 이름 미포함). */
    internal fun describeAudioRoute(ctx: Context, track: AudioTrack? = null): String {
        val am = runCatching { ctx.applicationContext.getSystemService(AudioManager::class.java) }.getOrNull()
        val mode = am?.let { SpeakerAudio.audioModeName(it.mode) } ?: "UNKNOWN"
        val comm = am?.let { runCatching { it.communicationDevice }.getOrNull() }?.let { SpeakerAudio.deviceTypeName(it.type) } ?: "none"
        val routed = track?.let { runCatching { it.routedDevice }.getOrNull() }?.let { SpeakerAudio.deviceTypeName(it.type) } ?: "-"
        return "usage=USAGE_MEDIA content=CONTENT_TYPE_SPEECH mode=$mode comm=$comm routed=$routed"
    }

    /**
     * [text] 를 말한다. [lead] 가 있으면 그 신호음을 먼저 울리고 말한다(지금은 오류만).
     * 다 말했거나 [stop] 으로 끊겼으면 [onDone] 을 메인 스레드에서 한 번 부른다(끝까지 다 말했으면 true, 끊겼거나 실패면 false).
     * Gemini 목소리가 켜져 있으면 그쪽으로([GeminiVoice]), 아니면(또는 [cloud] 가 false 면) 기기 목소리로.
     */
    fun say(ctx: Context, text: String, lead: Earcon? = null, cloud: Boolean = true, onDone: ((Boolean) -> Unit)? = null) {
        if (Diagnostics.quiet || text.isBlank()) {
            // 소리 없는 시험은 Gemini 도 부르지 않는다: 시험 턴의 실제 답을 바깥으로 보내지 않는다.
            if (text.isNotBlank()) Hud.said(text)
            onDone?.let { main.post { it(false) } }
            return
        }
        // 호출어 대기 서비스가 블루투스 통신 장치를 쥐고 있었다면 응답 재생 직전에 즉시 놓게 한다.
        WakeWordService.suspendMicNow()
        if (cloud && GeminiVoice.ready(ctx)) {
            // Gemini 가 실패하면 기기 목소리로 넘긴다: 그때 엔진이 바로 말할 수 있게 미리 띄워 둔다.
            start(ctx)
            return GeminiVoice.say(ctx, text, lead, onDone)
        }
        sayOnDevice(ctx, text, lead, onDone)
    }

    /** 기기의 TTS 엔진으로 말한다. */
    internal fun sayOnDevice(ctx: Context, text: String, lead: Earcon? = null, onDone: ((Boolean) -> Unit)? = null) {
        val app = ctx.applicationContext
        appContext = app
        if (Diagnostics.quiet || text.isBlank()) {
            if (text.isNotBlank()) Hud.said(text)
            onDone?.let { main.post { it(false) } }
            return
        }
        val p = Pending(text, lead, onDone)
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
                    attempts[utteranceId]?.started = true
                    texts[utteranceId]?.let(Hud::speaking)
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
        if (ttsFocusRequest == null) ttsFocusRequest = acquireFocus(app)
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
}
