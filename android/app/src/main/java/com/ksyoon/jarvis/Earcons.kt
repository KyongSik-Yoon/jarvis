package com.ksyoon.jarvis

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 자비스의 신호음. 화면을 못 볼 때 지금 무슨 일이 일어났는지 소리로 가른다.
 *
 * - [LISTEN] 듣기 시작(마이크가 열렸다). 짧게 오르는 소리 — 그 뒤에 말하면 된다. 녹음 첫머리에 들어가므로 짧게 둔다.
 * - [HEARD] 말이 끝났다(알아들었다). 짧게 내려앉는 소리.
 * - [SENT] PC 의 자비스 세션에 보냈다. 따뜻한 두 음이 부드럽게 오른다.
 * - [ERROR] 문제가 생겼다. 낮게 두 번 내려간다. 그 뒤에 무엇이 안 됐는지 말한다.
 * - [THINKING] 답을 기다리는 중이다(보낸 뒤 몇 초가 지나도 답이 없을 때 한 번). 아주 작고 낮게 부풀었다 사라진다.
 */
enum class Earcon { LISTEN, HEARD, SENT, ERROR, THINKING }

/** 신호음을 코드로 만든다(음원 파일 없음). 순수 함수라 PC 의 단위 테스트에서 그대로 WAV 로 뽑아 들어 볼 수 있다. */
object Earcons {
    const val RATE = 48_000

    /**
     * 블루투스 통화 길로 낼 때 줄이는 크기(약 -10dB, 귀에는 절반쯤). 통화 음량은 음악·답에 쓰는 미디어 음량과 따로 맞춰지고
     * 더 크게 되어 있기 쉬워, 같은 크기로 내면 신호음만 튈 수 있다(2026-12-19 사용자가 이어폰으로 듣고 알려 줌).
     * 차에서도 이 크기를 그대로 쓴다(2026-12-21 사용자 결정).
     */
    const val CALL_PATH_GAIN = 0.32f

    /**
     * 음 하나: [at] 초에 시작해 [length] 초 동안 [from] Hz 에서 [to] Hz 로 미끄러진다(귀에 고르게 들리도록 지수로).
     * [partials] 는 (배음 배수, 세기). 시작은 [attack] 초 동안 부드럽게 올리고 끝 [release] 초 동안 0 까지 내린다 —
     * 소리가 툭 끊기며 나는 딸깍 소리를 막는다. [decay] 는 초당 잦아드는 빠르기(0 이면 고르게).
     */
    private class Note(
        val at: Double,
        val length: Double,
        val from: Double,
        val to: Double = from,
        val gain: Double = 1.0,
        val attack: Double = 0.006,
        val release: Double = 0.05,
        val decay: Double = 0.0,
        val partials: List<Pair<Double, Double>> = GLASS,
    ) {
        /** 높이의 흐름과 크기는 그대로 두고 [k] 배로 늘인다. 시작과 끝의 매끈함도 함께 늘어난다. */
        fun stretched(k: Double) = Note(at * k, length * k, from, to, gain, attack * k, release * k, decay / k, partials)
    }

    /** 맑은 소리: 바탕음에 옥타브 위를 조금. */
    private val GLASS = listOf(1.0 to 1.0, 2.0 to 0.12)

    /** 따뜻한 소리: 옥타브 아래를 받쳐 준다. */
    private val WARM = listOf(1.0 to 1.0, 0.5 to 0.35, 2.0 to 0.06)

    /** 부드러운 목관·마림바 질감: 고배음을 줄이고 옥타브 아래를 살짝 받친다. */
    private val SOFT_WOOD = listOf(1.0 to 1.0, 0.5 to 0.22, 2.0 to 0.04)

    /** 속이 빈 소리: 홀수 배음. 경고에 쓴다. */
    private val HOLLOW = listOf(1.0 to 1.0, 3.0 to 0.12, 5.0 to 0.04)

    /** 신호음마다 음들과 가장 큰 진폭(0~1). 크기는 TTS 목소리보다 조금 작게, 생각 중은 훨씬 작게. */
    private fun score(e: Earcon): Pair<List<Note>, Double> = when (e) {
        Earcon.LISTEN -> listOf(
            Note(0.0, 0.13, 880.0, 1318.5, attack = 0.008, release = 0.06, decay = 4.0),
            Note(0.0, 0.13, 883.0, 1322.5, gain = 0.3, attack = 0.008, release = 0.06, decay = 4.0),
            Note(0.0, 0.12, 440.0, 659.3, gain = 0.25, attack = 0.008, release = 0.06, partials = WARM),
        ) to 0.40
        Earcon.HEARD -> listOf(
            Note(0.0, 0.085, 1318.5, 1046.5, attack = 0.004, release = 0.05, decay = 10.0),
            Note(0.0, 0.085, 1321.5, 1049.0, gain = 0.3, attack = 0.004, release = 0.05, decay = 10.0),
        ) to 0.30
        Earcon.SENT -> listOf(
            Note(0.00, 0.10, 523.25, gain = 0.85, attack = 0.012, release = 0.06, decay = 10.0, partials = SOFT_WOOD),
            Note(0.085, 0.18, 783.99, gain = 1.0, attack = 0.014, release = 0.12, decay = 8.5, partials = SOFT_WOOD),
        ) to 0.29
        Earcon.ERROR -> listOf(
            Note(0.00, 0.14, 587.3, 554.4, release = 0.05, partials = HOLLOW),
            Note(0.15, 0.22, 440.0, 415.3, release = 0.14, decay = 4.0, partials = HOLLOW),
        ) to 0.40
        Earcon.THINKING -> listOf(
            Note(0.0, 0.38, 392.0, attack = 0.12, release = 0.2, partials = WARM),
            // 2.5Hz 어긋난 음을 겹쳐 느리게 일렁이게 한다.
            Note(0.0, 0.38, 394.5, gain = 0.5, attack = 0.12, release = 0.2, partials = WARM),
        ) to 0.16
    }

    /** 신호음 하나를 16비트 모노 PCM([RATE])으로. 같은 입력이면 늘 같은 소리다. [stretch] 배로 길게 낼 수 있다(크기는 같다). */
    fun render(e: Earcon, stretch: Double = 1.0): ShortArray {
        val (score, peak) = score(e)
        val notes = if (stretch == 1.0) score else score.map { it.stretched(stretch) }
        val total = ((notes.maxOf { it.at + it.length } + TAIL) * RATE).roundToInt()
        val mix = DoubleArray(total)
        for (n in notes) add(mix, n)
        val loudest = mix.maxOf { abs(it) }.takeIf { it > 0 } ?: 1.0
        return ShortArray(total) { (mix[it] / loudest * peak * Short.MAX_VALUE).roundToInt().toShort() }
    }

    fun scaled(pcm: ShortArray, gain: Float): ShortArray = ShortArray(pcm.size) { (pcm[it] * gain).roundToInt().toShort() }

    /** 블루투스 마이크가 열린 뒤 통화 길로 내는 소리 전체: [leadMs] 동안 무음, 그 뒤에 [stretch] 배로 늘인 듣기 시작음. */
    fun readyCue(leadMs: Int, stretch: Double): ShortArray =
        ShortArray(leadMs * RATE / 1000) + scaled(render(Earcon.LISTEN, stretch), CALL_PATH_GAIN)

    fun durationMs(e: Earcon): Int = render(e).size * 1000 / RATE

    private fun add(mix: DoubleArray, n: Note) {
        val start = (n.at * RATE).roundToInt()
        val count = (n.length * RATE).roundToInt()
        val ratio = n.to / n.from
        var phase = 0.0
        for (i in 0 until count) {
            val t = i.toDouble() / RATE
            val f = n.from * ratio.pow(t / n.length)
            var v = 0.0
            for ((multiple, gain) in n.partials) v += gain * sin(phase * multiple)
            mix[start + i] += n.gain * envelope(n, t) * v
            phase += 2 * PI * f / RATE
        }
    }

    /** 0 에서 시작해 0 으로 끝난다(양 끝 모두 코사인 곡선). */
    private fun envelope(n: Note, t: Double): Double {
        val rise = if (t < n.attack) 0.5 - 0.5 * cos(PI * t / n.attack) else 1.0
        val fallFrom = n.length - n.release
        val fall = if (t > fallFrom) 0.5 + 0.5 * cos(PI * ((t - fallFrom) / n.release).coerceAtMost(1.0)) else 1.0
        return rise * fall * exp(-n.decay * t)
    }

    /** 16비트 모노 PCM 을 WAV 파일 내용으로. */
    fun wav(pcm: ShortArray, rate: Int = RATE): ByteArray {
        val data = pcm.size * 2
        val b = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + data).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(data)
        pcm.forEach { b.putShort(it) }
        return b.array()
    }

    /** 끝에 붙이는 짧은 무음(초). 재생기가 마지막 조각을 자르지 않게. */
    private const val TAIL = 0.01
}
