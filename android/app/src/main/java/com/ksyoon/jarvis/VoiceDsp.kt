package com.ksyoon.jarvis

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/** 자비스 목소리 음향 후처리(DSP) 모드. */
enum class VoiceDspMode(val id: String, val label: String) {
    RAW("raw", "원음"),
    HUD("hud", "HUD Light"),
    JARVIS("jarvis", "HUD Full"),
    ;

    companion object {
        fun of(id: String?): VoiceDspMode = entries.firstOrNull { it.id == id } ?: RAW
    }
}

/**
 * 16비트 리틀 엔디언 모노 PCM 에 실시간으로 자비스 HUD 음향 질감을 입히는 경량 DSP(외부 의존성 없음).
 * 청음 페이지의 ffmpeg 체인(HPF + 파라메트릭 EQ + 미세 플랜저/타이트 룸 에코 병렬 블렌드 + 컴프레서)을
 * 동일 파라미터로 구현한다.
 */
object VoiceDsp {
    fun process(pcm: ByteArray, sampleRate: Int, mode: VoiceDspMode): ByteArray {
        if (mode == VoiceDspMode.RAW || pcm.size < 2 || sampleRate <= 0) return pcm
        val count = pcm.size / 2
        val samples = FloatArray(count) { i ->
            val lo = pcm[i * 2].toInt() and 0xff
            val hi = pcm[i * 2 + 1].toInt()
            ((hi shl 8) or lo).toShort() / 32768f
        }
        val inRms = rms(samples)
        val processed = when (mode) {
            VoiceDspMode.RAW -> samples
            VoiceDspMode.HUD -> applyHud(samples, sampleRate)
            VoiceDspMode.JARVIS -> applyJarvis(samples, sampleRate)
        }
        // 원음과 체감 음량 편차가 커지지 않도록 RMS 보정 + -1.5 dBFS 소프트 리미터.
        val outRms = rms(processed)
        val gain = if (inRms > 1e-4f && outRms > 1e-4f) (inRms / outRms).coerceIn(0.6f, 1.8f) else 1f
        val out = ByteArray(count * 2)
        for (i in 0 until count) {
            val s = softLimit(processed[i] * gain)
            val v = (s * 32767f).toInt().coerceIn(-32768, 32767)
            out[i * 2] = (v and 0xff).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xff).toByte()
        }
        return out
    }

    /** HUD Light: 차량·이어폰 명료도 EQ + 부드러운 컴프레서. */
    private fun applyHud(samples: FloatArray, sr: Int): FloatArray {
        val hpf = Biquad.highPass(sr, 135.0, 0.7071)
        val eq1 = Biquad.peaking(sr, 1100.0, 1.2, -1.8)
        val eq2 = Biquad.peaking(sr, 3200.0, 1.3, 2.5)
        val eq3 = Biquad.peaking(sr, 9500.0, 0.9, 1.5)
        val comp = Compressor(sr, thresholdDb = -18.0, ratio = 2.8, attackMs = 8.0, releaseMs = 90.0, makeupDb = 2.0)
        val out = FloatArray(samples.size)
        for (i in samples.indices) {
            var x = samples[i].toDouble()
            x = hpf.step(x)
            x = eq1.step(x)
            x = eq2.step(x)
            x = eq3.step(x)
            x = comp.step(x)
            out[i] = x.toFloat()
        }
        return out
    }

    /** HUD Full: 강화된 HUD EQ + 미세 홀로그램 플랜저/타이트 룸 에코 16% 블렌드 + 단단한 컴프레서. */
    private fun applyJarvis(samples: FloatArray, sr: Int): FloatArray {
        val hpf = Biquad.highPass(sr, 175.0, 0.7071)
        val eq1 = Biquad.peaking(sr, 1050.0, 1.1, -3.2)
        val eq2 = Biquad.peaking(sr, 3600.0, 1.4, 3.5)
        val eq3 = Biquad.peaking(sr, 10000.0, 0.8, 2.5)
        val wetHpf = Biquad.highPass(sr, 300.0, 0.7071)
        val comp = Compressor(sr, thresholdDb = -20.0, ratio = 4.0, attackMs = 5.0, releaseMs = 70.0, makeupDb = 3.0)

        // 미세 플랜저(2.2ms ± 0.4ms, 0.45Hz, 피드백 10%)
        val flangerBufLen = ((sr * 0.015).toInt()).coerceAtLeast(64)
        val flangerBuf = DoubleArray(flangerBufLen)
        var flangerPos = 0
        val baseDelaySamples = sr * 0.0022
        val depthSamples = sr * 0.0004
        val lfoInc = 2.0 * PI * 0.45 / sr

        // 타이트 스튜디오/헬멧 에코(16ms 0.22 + 31ms 0.12)
        val tap1 = (sr * 0.016).toInt().coerceAtLeast(1)
        val tap2 = (sr * 0.031).toInt().coerceAtLeast(tap1 + 1)
        val echoBufLen = tap2 + 8
        val echoBuf = DoubleArray(echoBufLen)
        var echoPos = 0

        val out = FloatArray(samples.size)
        for (i in samples.indices) {
            var dry = samples[i].toDouble()
            dry = hpf.step(dry)
            dry = eq1.step(dry)
            dry = eq2.step(dry)
            dry = eq3.step(dry)

            // 플랜저 선형 보간 읽기
            val delay = baseDelaySamples + depthSamples * sin(lfoInc * i)
            val dInt = delay.toInt()
            val frac = delay - dInt
            val idx0 = (flangerPos - dInt + flangerBufLen) % flangerBufLen
            val idx1 = (idx0 - 1 + flangerBufLen) % flangerBufLen
            val delayed = flangerBuf[idx0] * (1.0 - frac) + flangerBuf[idx1] * frac
            val flanged = 0.6 * dry + 0.4 * delayed
            flangerBuf[flangerPos] = dry + delayed * 0.10
            flangerPos = (flangerPos + 1) % flangerBufLen

            // 멀티탭 타이트 에코
            val e1 = echoBuf[(echoPos - tap1 + echoBufLen) % echoBufLen]
            val e2 = echoBuf[(echoPos - tap2 + echoBufLen) % echoBufLen]
            val echoed = 0.85 * flanged + 0.80 * (0.22 * e1 + 0.12 * e2)
            echoBuf[echoPos] = flanged
            echoPos = (echoPos + 1) % echoBufLen

            val wet = wetHpf.step(echoed)
            val mixed = dry * 0.92 + wet * 0.16
            out[i] = comp.step(mixed).toFloat()
        }
        return out
    }

    private fun rms(samples: FloatArray): Float {
        var sum = 0.0
        for (s in samples) sum += s * s
        return sqrt(sum / samples.size.coerceAtLeast(1)).toFloat()
    }

    /** -1.5 dBFS(~0.84) 이상만 부드럽게 눌러 디지털 클리핑을 막는다. */
    private fun softLimit(x: Float): Float {
        val ceiling = 0.84f
        val ax = abs(x)
        if (ax <= ceiling) return x
        val sign = if (x >= 0f) 1f else -1f
        val excess = (ax - ceiling) / (1f - ceiling)
        return sign * (ceiling + (1f - ceiling) * tanh(excess.toDouble()).toFloat())
    }

    /** Audio EQ Cookbook 2차 Biquad 필터(Direct Form II Transposed). */
    private class Biquad(
        private val b0: Double,
        private val b1: Double,
        private val b2: Double,
        private val a1: Double,
        private val a2: Double,
    ) {
        private var z1 = 0.0
        private var z2 = 0.0

        fun step(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }

        companion object {
            fun highPass(sr: Int, freq: Double, q: Double): Biquad {
                val f = freq.coerceIn(10.0, sr * 0.45)
                val w0 = 2.0 * PI * f / sr
                val c = cos(w0)
                val alpha = sin(w0) / (2.0 * q)
                val a0 = 1.0 + alpha
                return Biquad(
                    b0 = ((1.0 + c) * 0.5) / a0,
                    b1 = -(1.0 + c) / a0,
                    b2 = ((1.0 + c) * 0.5) / a0,
                    a1 = (-2.0 * c) / a0,
                    a2 = (1.0 - alpha) / a0,
                )
            }

            fun peaking(sr: Int, freq: Double, q: Double, gainDb: Double): Biquad {
                val f = freq.coerceIn(10.0, sr * 0.45)
                val a = 10.0.pow(gainDb / 40.0)
                val w0 = 2.0 * PI * f / sr
                val c = cos(w0)
                val alpha = sin(w0) / (2.0 * q)
                val a0 = 1.0 + alpha / a
                return Biquad(
                    b0 = (1.0 + alpha * a) / a0,
                    b1 = (-2.0 * c) / a0,
                    b2 = (1.0 - alpha * a) / a0,
                    a1 = (-2.0 * c) / a0,
                    a2 = (1.0 - alpha / a) / a0,
                )
            }
        }
    }

    /** 피드포워드 다이나믹 컴프레서. */
    private class Compressor(
        sr: Int,
        private val thresholdDb: Double,
        private val ratio: Double,
        attackMs: Double,
        releaseMs: Double,
        makeupDb: Double,
    ) {
        private val attackCoef = kotlin.math.exp(-1.0 / (sr * attackMs / 1000.0))
        private val releaseCoef = kotlin.math.exp(-1.0 / (sr * releaseMs / 1000.0))
        private val makeup = 10.0.pow(makeupDb / 20.0)
        private var env = 0.0

        fun step(x: Double): Double {
            val level = abs(x)
            env = if (level > env) attackCoef * env + (1.0 - attackCoef) * level
            else releaseCoef * env + (1.0 - releaseCoef) * level
            val db = 20.0 * ln(env.coerceAtLeast(1e-6)) / ln(10.0)
            val gainDb = if (db > thresholdDb) (thresholdDb - db) * (1.0 - 1.0 / ratio) else 0.0
            val gain = 10.0.pow(gainDb / 20.0) * makeup
            return x * gain
        }
    }
}
