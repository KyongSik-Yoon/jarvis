package com.ksyoon.jarvis

import android.content.Context
import android.os.Handler
import android.os.Looper

/** 숫자가 어디서부터 들렸는지. [number] 번째(1부터), 0 은 숫자는 못 듣고 끝의 "뿅"만 들음, -1 은 아무것도 못 들음. */
@JvmInline
value class FirstHeard(val number: Int)

/** 시험 끝의 "뿅"이 어떻게 들렸는지. 통화 길이 다 열린 뒤에 나므로, 여기서도 지직거리면 잘려서 그런 것이 아니다. */
enum class CueHeard(val label: String, val answer: String) {
    CLEAN("깨끗함", "깨끗했어요"),
    NOISY("잡음처럼 들림", "잡음처럼 들렸어요"),
    NOTHING("안 들림", "안 들렸어요"),
}

/**
 * 차 소리 시험: 마이크가 열린 뒤 차가 통화 소리를 실제로 틀기 시작하는 데 얼마나 걸리는지 잰다.
 *
 * 폰은 소리를 내보냈다고 알 뿐 차 스피커에서 났는지는 모른다. 그래서 부를 때와 똑같이 "네, 보스" 뒤에 속삭의 마이크를 열고,
 * 준비 신호음과 같은 길로 숫자를 [STEP_MS] 마다 읽어 준다. 처음 또렷하게 들린 숫자가 곧 차가 소리를 튼 때다.
 * 끝에는 실제 "뿅"을 같은 크기로 낸다. 받아쓰기 결과는 버린다. 모두 메인 스레드에서 부른다.
 */
object CallPathTest {
    val NUMBERS = listOf("하나", "둘", "셋", "넷", "다섯", "여섯", "일곱", "여덟")
    const val STEP_MS = 500
    /** 마지막 숫자 칸이 끝나고 "뿅"까지 두는 무음. */
    const val CUE_GAP_MS = 700
    private const val ASSET = "callpath/count.wav"
    private const val WAV_HEADER = 44
    private val main = Handler(Looper.getMainLooper())

    /** 한 번의 시험이 어떻게 끝났는지. [error] 가 있으면 소리를 끝까지 내지 못한 것이다. */
    data class Outcome(val readyMs: Long, val playedMs: Long, val route: String, val error: String?)

    private var gen = 0
    var running = false
        private set
    private val results = mutableListOf<String>()

    /** 이 앱이 떠 있는 동안 적어 둔 답들. */
    val history: List<String> get() = results.toList()

    /** 숫자들 뒤에 준비 신호음과 똑같은 "뿅"을 이은 소리. */
    fun sound(count: ShortArray): ShortArray =
        count + ShortArray(CUE_GAP_MS * Earcons.RATE / 1000) + Earcons.readyCue(0)

    /** WAV(16비트 모노, [Earcons.RATE])의 소리 부분. */
    fun pcm(wav: ByteArray): ShortArray =
        ShortArray((wav.size - WAV_HEADER) / 2) { i ->
            val at = WAV_HEADER + i * 2
            ((wav[at].toInt() and 0xff) or (wav[at + 1].toInt() shl 8)).toShort()
        }

    /** 답 한 줄. 차가 소리를 튼 때는 앞 숫자가 시작된 뒤, 들린 숫자가 시작되기 전이다. */
    fun describe(first: FirstHeard, cue: CueHeard?): String {
        val n = first.number
        val heard = when {
            n < 0 -> "아무것도 안 들림"
            n == 0 -> "숫자는 안 들림"
            n == 1 -> "하나부터 들림(바로)"
            else -> "${NUMBERS[n - 1]}부터 들림(${seconds((n - 2) * STEP_MS)}~${seconds((n - 1) * STEP_MS)}초)"
        }
        return listOfNotNull(heard, cue?.let { "뿅 ${it.label}" }).joinToString(", ")
    }

    private fun seconds(ms: Int) = "%.1f".format(java.util.Locale.US, ms / 1000.0)

    fun start(ctx: Context, done: (Outcome) -> Unit) {
        val app = ctx.applicationContext
        if (running || Listener.listening || Speaker.busy) {
            return done(Outcome(0, 0, "-", "자비스가 말하거나 듣는 중입니다. 끝난 뒤에 다시 눌러 주세요."))
        }
        val mine = ++gen
        running = true
        val finish = { o: Outcome ->
            if (mine == gen && running) {
                running = false
                Diagnostics.log(app, "· 차 소리 시험 끝: 마이크 준비 ${o.readyMs} ms, 낸 소리 ${o.playedMs} ms, ${o.route}${o.error?.let { ", 멈춤: $it" }.orEmpty()}")
                done(o)
            }
        }
        val sound = runCatching { sound(pcm(app.assets.open(ASSET).use { it.readBytes() })) }.getOrElse {
            return finish(Outcome(0, 0, "-", "숫자 소리를 읽지 못했습니다."))
        }
        Diagnostics.log(app, "▶ 차 소리 시험")
        Speaker.say(app, Conversation.VOICE_ACK_TEXT, transient = true) { completed ->
            if (mine != gen || !running) return@say
            if (!completed) return@say finish(Outcome(0, 0, "-", "“${Conversation.VOICE_ACK_TEXT}”가 끊겼습니다."))
            main.postDelayed({
                if (mine == gen && running) Listener.playWhileOpen(app, sound, finish)
            }, Conversation.ACK_TO_LISTEN_MS)
        }
    }

    /** 화면을 떠나면 그만둔다. 답을 묻지 않는다. */
    fun stop(ctx: Context) {
        if (!running) return
        gen++
        running = false
        Diagnostics.log(ctx, "· 차 소리 시험 그만둠")
        if (Listener.listening) Listener.cancel(ctx) else Speaker.stop()
    }

    fun record(ctx: Context, first: FirstHeard, cue: CueHeard?) {
        val line = describe(first, cue)
        results += line
        Diagnostics.log(ctx, "· 차 소리 시험 답 ${results.size}: $line")
    }
}
