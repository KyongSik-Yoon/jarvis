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

    fun openStream(sampleRate: Int, mode: VoiceDspMode): StreamProcessor = StreamProcessor(sampleRate, mode)

    /**
     * SSE 실시간 스트리밍 PCM 청크를 끊김 없이 이어서 처리하는 상태 유지형 DSP 프로세서.
     * - 필터(Biquad)·컴프레서·플랜저·에코의 내부 상태를 청크 사이에 그대로 유지한다.
     * - 16비트 PCM(2바이트/샘플) 경계에 어긋나는 홀수 바이트 청크가 들어와도 잔여 1바이트를 다음 청크와 이어 붙인다.
     * - 2-pass 전체 RMS 대신 부드러운 이동 평균 게인 추종으로 청크 경계 클릭 없이 원음 근처 음량을 유지한다.
     */
    class StreamProcessor(private val sampleRate: Int, private val mode: VoiceDspMode) {
        private val active = mode != VoiceDspMode.RAW && sampleRate > 0
        private val chain: SampleChain? = when {
            !active -> null
            mode == VoiceDspMode.HUD -> HudChain(sampleRate)
            else -> JarvisChain(sampleRate)
        }
        private val envAlpha = if (sampleRate > 0) 1.0 - kotlin.math.exp(-1.0 / (sampleRate * 0.12)) else 0.0
        private val gainAlpha = if (sampleRate > 0) 1.0 - kotlin.math.exp(-1.0 / (sampleRate * 0.04)) else 0.0
        private var inPow = 0.0
        private var outPow = 0.0
        private var gain = 1.0
        private var hasCarry = false
        private var carryByte: Byte = 0

        fun process(chunk: ByteArray): ByteArray {
            if (chunk.isEmpty()) return ByteArray(0)
            // 홀수 바이트 잔여분을 이번 청크 앞에 붙여 16비트 샘플 정렬을 보장한다.
            val aligned: ByteArray
            if (hasCarry) {
                aligned = ByteArray(chunk.size + 1)
                aligned[0] = carryByte
                System.arraycopy(chunk, 0, aligned, 1, chunk.size)
                hasCarry = false
            } else {
                aligned = chunk
            }
            val usableBytes = aligned.size and 1.inv()
            if (usableBytes < aligned.size) {
                carryByte = aligned[aligned.size - 1]
                hasCarry = true
            }
            if (usableBytes == 0) return ByteArray(0)
            val proc = chain ?: return if (usableBytes == aligned.size) aligned else aligned.copyOf(usableBytes)

            val count = usableBytes / 2
            val out = ByteArray(usableBytes)
            for (i in 0 until count) {
                val lo = aligned[i * 2].toInt() and 0xff
                val hi = aligned[i * 2 + 1].toInt()
                val raw = ((hi shl 8) or lo).toShort() / 32768.0
                val y = proc.step(raw)
                inPow += envAlpha * (raw * raw - inPow)
                outPow += envAlpha * (y * y - outPow)
                if (inPow > 1e-6 && outPow > 1e-6) {
                    val target = sqrt(inPow / outPow).coerceIn(0.6, 1.8)
                    gain += gainAlpha * (target - gain)
                }
                val s = softLimit((y * gain).toFloat())
                val v = (s * 32767f).toInt().coerceIn(-32768, 32767)
                out[i * 2] = (v and 0xff).toByte()
                out[i * 2 + 1] = ((v shr 8) and 0xff).toByte()
            }
            return out
        }
    }

    private interface SampleChain {
        fun step(x: Double): Double
    }

    /** HUD Light: 차량·이어폰 명료도 EQ + 부드러운 컴프레서. */
    private class HudChain(sr: Int) : SampleChain {
        private val hpf = Biquad.highPass(sr, 135.0, 0.7071)
        private val eq1 = Biquad.peaking(sr, 1100.0, 1.2, -1.8)
        private val eq2 = Biquad.peaking(sr, 3200.0, 1.3, 2.5)
        private val eq3 = Biquad.peaking(sr, 9500.0, 0.9, 1.5)
        private val comp = Compressor(sr, thresholdDb = -18.0, ratio = 2.8, attackMs = 8.0, releaseMs = 90.0, makeupDb = 2.0)

        override fun step(x: Double): Double {
            var v = hpf.step(x)
            v = eq1.step(v)
            v = eq2.step(v)
            v = eq3.step(v)
            return comp.step(v)
        }
    }

    /** HUD Full: 강화된 HUD EQ + 미세 홀로그램 플랜저/타이트 룸 에코 16% 블렌드 + 단단한 컴프레서. */
    private class JarvisChain(sr: Int) : SampleChain {
        private val hpf = Biquad.highPass(sr, 175.0, 0.7071)
        private val eq1 = Biquad.peaking(sr, 1050.0, 1.1, -3.2)
        private val eq2 = Biquad.peaking(sr, 3600.0, 1.4, 3.5)
        private val eq3 = Biquad.peaking(sr, 10000.0, 0.8, 2.5)
        private val wetHpf = Biquad.highPass(sr, 300.0, 0.7071)
        private val comp = Compressor(sr, thresholdDb = -20.0, ratio = 4.0, attackMs = 5.0, releaseMs = 70.0, makeupDb = 3.0)

        private val flangerBufLen = ((sr * 0.015).toInt()).coerceAtLeast(64)
        private val flangerBuf = DoubleArray(flangerBufLen)
        private var flangerPos = 0
        private val baseDelaySamples = sr * 0.0022
        private val depthSamples = sr * 0.0004
        private val lfoInc = 2.0 * PI * 0.45 / sr
        private var sampleIndex = 0L

        private val tap1 = (sr * 0.016).toInt().coerceAtLeast(1)
        private val tap2 = (sr * 0.031).toInt().coerceAtLeast(tap1 + 1)
        private val echoBufLen = tap2 + 8
        private val echoBuf = DoubleArray(echoBufLen)
        private var echoPos = 0

        override fun step(x: Double): Double {
            var dry = hpf.step(x)
            dry = eq1.step(dry)
            dry = eq2.step(dry)
            dry = eq3.step(dry)

            val delay = baseDelaySamples + depthSamples * sin(lfoInc * sampleIndex++)
            val dInt = delay.toInt()
            val frac = delay - dInt
            val idx0 = (flangerPos - dInt + flangerBufLen) % flangerBufLen
            val idx1 = (idx0 - 1 + flangerBufLen) % flangerBufLen
            val delayed = flangerBuf[idx0] * (1.0 - frac) + flangerBuf[idx1] * frac
            val flanged = 0.6 * dry + 0.4 * delayed
            flangerBuf[flangerPos] = dry + delayed * 0.10
            flangerPos = (flangerPos + 1) % flangerBufLen

            val e1 = echoBuf[(echoPos - tap1 + echoBufLen) % echoBufLen]
            val e2 = echoBuf[(echoPos - tap2 + echoBufLen) % echoBufLen]
            val echoed = 0.85 * flanged + 0.80 * (0.22 * e1 + 0.12 * e2)
            echoBuf[echoPos] = flanged
            echoPos = (echoPos + 1) % echoBufLen

            val wet = wetHpf.step(echoed)
            val mixed = dry * 0.92 + wet * 0.16
            return comp.step(mixed)
        }
    }

    /** HUD Light: 차량·이어폰 명료도 EQ + 부드러운 컴프레서. */
    private fun applyHud(samples: FloatArray, sr: Int): FloatArray {
        val chain = HudChain(sr)
        return FloatArray(samples.size) { i -> chain.step(samples[i].toDouble()).toFloat() }
    }

    /** HUD Full: 강화된 HUD EQ + 미세 홀로그램 플랜저/타이트 룸 에코 16% 블렌드 + 단단한 컴프레서. */
    private fun applyJarvis(samples: FloatArray, sr: Int): FloatArray {
        val chain = JarvisChain(sr)
        return FloatArray(samples.size) { i -> chain.step(samples[i].toDouble()).toFloat() }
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
