package com.ksyoon.jarvis

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * 연출 모드: 가짜 대화와 가짜 세션으로 HUD 의 단계를 차례로 보인다. 화면을 확인하고 찍기 위한 것이라 마이크·네트워크·TTS 는
 * 건드리지 않는다. 도는 동안 실제 대화는 화면을 바꾸지 않는다([Hud.demo]).
 *
 * [freeze] 를 주면 그 장면에 멈춘다: IDLE, LISTENING, READBACK, COUNTDOWN, SENDING, THINKING, SPEAKING, ALERT.
 */
class HudDemo(private val freeze: String?) {
    private val main = Handler(Looper.getMainLooper())
    private var startedAt = 0L
    private var running = false

    /** 세션 목록이 바뀔 때 화면이 다시 받아 가게 알린다. */
    var onSessions: ((List<HudSession>) -> Unit)? = null
    private var lastSessions: List<HudSession> = emptyList()

    fun start() {
        Hud.demo = true
        running = true
        startedAt = SystemClock.elapsedRealtime()
        tick()
    }

    fun stop() {
        running = false
        main.removeCallbacksAndMessages(null)
        Hud.show(HudState(), 0f)
        Hud.demo = false
    }

    private fun tick() {
        if (!running) return
        val now = SystemClock.elapsedRealtime()
        val (state, level) = if (freeze != null) still(freeze.uppercase(), now) else scene(now)
        Hud.show(state, level)
        val s = sessions(now)
        if (s != lastSessions) {
            lastSessions = s
            onSessions?.invoke(s)
        }
        main.postDelayed(::tick, 40)
    }

    /** 한 바퀴 28초: 대기 → 듣기 → 전송 대기 → 보내기 → 답 기다리기 → 답 읽기 → 대기. */
    private fun scene(now: Long): Pair<HudState, Float> {
        val at = (now - startedAt) % CYCLE_MS
        val base = now - at
        return when {
            at < 3_000 -> HudState() to 0f
            at < 6_500 -> HudState(listening = true) to voice(now)
            at < 7_000 -> HudState(listening = true) to 0f
            at < 8_000 -> HudState(user = UserTurn.CONFIRMING, heard = ASK, sendFrom = base + 7_000, sendAt = base + 8_000) to 0f
            at < 8_800 -> HudState(user = UserTurn.SENDING, heard = ASK) to 0f
            at < 15_600 -> HudState(awaiting = 1, heard = ASK) to 0f
            at < 15_600 + ANSWER_MS -> HudState(heard = ASK, speaking = ANSWER, reply = ANSWER, speakingFrom = base + 15_600) to 0f
            else -> HudState(heard = ASK, reply = ANSWER) to 0f
        }
    }

    private fun still(name: String, now: Long): Pair<HudState, Float> = when (name) {
        "LISTENING" -> HudState(listening = true) to voice(now)
        "COUNTDOWN" -> HudState(user = UserTurn.CONFIRMING, heard = ASK, sendFrom = now - 400, sendAt = now + 600) to 0f
        "SENDING" -> HudState(user = UserTurn.SENDING, heard = ASK) to 0f
        "THINKING" -> HudState(awaiting = 1, heard = ASK) to 0f
        "SPEAKING" -> HudState(heard = ASK, speaking = ANSWER, reply = ANSWER, speakingFrom = now - 4_200) to 0f
        "ALERT" -> HudState(speaking = PROBLEM, reply = PROBLEM, speakingFrom = now - 2_500, alertUntil = now + 10_000) to 0f
        else -> HudState(heard = ASK, reply = ANSWER) to 0f
    }

    /** 말소리 같은 크기: 음절의 오르내림, 구절의 높낮이, 숨 쉬는 틈. */
    private fun voice(now: Long): Float {
        val t = now / 1000.0
        val syllable = abs(sin(t * 2 * PI * 3.1))
        val phrase = 0.55 + 0.45 * sin(t * 2 * PI * 0.45)
        val pause = if ((t * 0.8) % 1.0 > 0.82) 0.08 else 1.0
        return ((0.12 + 0.88 * syllable * phrase) * pause).toFloat().coerceIn(0f, 1f)
    }

    /** 가짜 세션들. 답을 기다리는 동안 하나가 일을 마친다. */
    private fun sessions(now: Long): List<HudSession> {
        val at = (now - startedAt) % CYCLE_MS
        val finished = freeze == null && at > 13_500
        return listOf(
            HudSession("d1", "orbit", "api-server", if (finished) HudSession.Status.DONE else HudSession.Status.WORKING),
            HudSession("d2", "orbit", "docs-site", HudSession.Status.BLOCKED),
            HudSession("d3", "atlas", "claude 2", HudSession.Status.WORKING),
            HudSession("d4", "atlas", "review", HudSession.Status.DONE),
            HudSession("d5", "home", "notes", HudSession.Status.IDLE),
        ).sortedBy { it.status.ordinal }
    }

    companion object {
        private const val ASK = "오르빗 빌드 어디까지 됐는지 알려 줘"
        private const val ANSWER = "빌드는 끝났습니다, 보스. 테스트 이백열두 개가 모두 통과했고 경고만 두 개 남았습니다. 경고도 정리해 둘까요?"
        private const val PROBLEM = "마이크에서 소리가 오지 않았습니다. 속삭의 버블이나 자동 입력이 켜져 있는지 확인해 주세요."
        private val ANSWER_MS = (ANSWER.length / HudState.CHARS_PER_SECOND * 1000).toLong() + 400
        private val CYCLE_MS = 15_600 + ANSWER_MS + 3_000
    }
}
