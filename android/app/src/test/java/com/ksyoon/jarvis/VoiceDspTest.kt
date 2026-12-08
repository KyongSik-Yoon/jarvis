package com.ksyoon.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class VoiceDspTest {
    private fun sinePcm(rate: Int, durationMs: Int, freqHz: Double, amp: Double = 10_000.0): ByteArray {
        val frames = rate * durationMs / 1_000
        val out = ByteArray(frames * 2)
        for (i in 0 until frames) {
            val s = (amp * sin(2.0 * PI * freqHz * i / rate)).toInt().coerceIn(-32768, 32767)
            out[i * 2] = (s and 0xff).toByte()
            out[i * 2 + 1] = ((s shr 8) and 0xff).toByte()
        }
        return out
    }

    private fun pcmRms(pcm: ByteArray): Double {
        val n = pcm.size / 2
        var sum = 0.0
        for (i in 0 until n) {
            val v = ((pcm[i * 2].toInt() and 0xff) or (pcm[i * 2 + 1].toInt() shl 8)).toShort().toDouble()
            sum += v * v
        }
        return sqrt(sum / n.coerceAtLeast(1))
    }

    @Test
    fun 원음_모드는_PCM_배열을_그대로_반환한다() {
        val pcm = sinePcm(24_000, 200, 440.0)
        assertSame(pcm, VoiceDsp.process(pcm, 24_000, VoiceDspMode.RAW))
    }

    @Test
    fun HUD와_Full_JARVIS_DSP는_유효한_PCM을_생성하고_클리핑이나_NaN이_없다() {
        val sr = 24_000
        // 음성 대역 혼합 파형(저음 100Hz + 중음 1000Hz + 프레즌스 3500Hz)
        val frames = sr * 500 / 1_000
        val pcm = ByteArray(frames * 2)
        for (i in 0 until frames) {
            val v = (4_000.0 * sin(2.0 * PI * 100.0 * i / sr) +
                6_000.0 * sin(2.0 * PI * 1000.0 * i / sr) +
                4_000.0 * sin(2.0 * PI * 3500.0 * i / sr)).toInt().coerceIn(-32768, 32767)
            pcm[i * 2] = (v and 0xff).toByte()
            pcm[i * 2 + 1] = ((v shr 8) and 0xff).toByte()
        }
        val inRms = pcmRms(pcm)

        for (mode in listOf(VoiceDspMode.HUD, VoiceDspMode.JARVIS)) {
            val out = VoiceDsp.process(pcm, sr, mode)
            assertEquals(pcm.size, out.size)
            assertFalse("DSP 결과가 원음과 동일하면 안 된다 ($mode)", out.contentEquals(pcm))
            val outRms = pcmRms(out)
            assertTrue("체감 음량이 원음 근처로 유지돼야 한다 ($mode): in=$inRms out=$outRms", outRms in (inRms * 0.5)..(inRms * 1.6))
            // 하드 클리핑(±32767 포화) 없이 안정적인 진폭 유지
            var maxAbs = 0
            for (i in 0 until frames) {
                val s = ((out[i * 2].toInt() and 0xff) or (out[i * 2 + 1].toInt() shl 8)).toShort().toInt()
                maxAbs = maxOf(maxAbs, abs(s))
            }
            assertTrue("과도한 클리핑 방지 ($mode): max=$maxAbs", maxAbs < 32_767)
        }
    }

    @Test
    fun 모드_파싱은_알_수_없는_값에서_원음으로_안전하게_돌아간다() {
        assertEquals(VoiceDspMode.RAW, VoiceDspMode.of(null))
        assertEquals(VoiceDspMode.RAW, VoiceDspMode.of("unknown"))
        assertEquals(VoiceDspMode.HUD, VoiceDspMode.of("hud"))
        assertEquals(VoiceDspMode.JARVIS, VoiceDspMode.of("jarvis"))
    }
}
