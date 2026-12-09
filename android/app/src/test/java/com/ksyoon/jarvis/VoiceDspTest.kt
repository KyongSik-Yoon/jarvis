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

    @Test
    fun 스트리밍_DSP는_홀수_바이트로_잘게_나눠_넣어도_한_번에_넣은_결과와_정확히_같다() {
        val sr = 24_000
        val frames = sr * 400 / 1_000
        val pcm = ByteArray(frames * 2)
        for (i in 0 until frames) {
            val v = (4_000.0 * sin(2.0 * PI * 120.0 * i / sr) +
                6_000.0 * sin(2.0 * PI * 1100.0 * i / sr) +
                3_500.0 * sin(2.0 * PI * 3600.0 * i / sr)).toInt().coerceIn(-32768, 32767)
            pcm[i * 2] = (v and 0xff).toByte()
            pcm[i * 2 + 1] = ((v shr 8) and 0xff).toByte()
        }
        val inRms = pcmRms(pcm)

        for (mode in VoiceDspMode.entries) {
            val whole = VoiceDsp.openStream(sr, mode).process(pcm)
            val chunkedProc = VoiceDsp.openStream(sr, mode)
            val stitched = java.io.ByteArrayOutputStream()
            // 일부러 2바이트 샘플 경계를 깨는 홀수 크기(257바이트)로 잘라 흘려보낸다.
            var offset = 0
            while (offset < pcm.size) {
                val len = minOf(257, pcm.size - offset)
                stitched.write(chunkedProc.process(pcm.copyOfRange(offset, offset + len)))
                offset += len
            }
            val chunked = stitched.toByteArray()
            assertEquals("스트리밍 분할 출력 길이가 유지돼야 한다 ($mode)", whole.size, chunked.size)
            assertTrue("홀수 청크 분할 결과가 단일 처리와 비트 단위로 같아야 한다 ($mode)", whole.contentEquals(chunked))
            if (mode == VoiceDspMode.RAW) {
                assertTrue("원음 스트리밍은 입력과 완전히 같아야 한다", pcm.contentEquals(chunked))
            } else {
                val outRms = pcmRms(chunked)
                assertTrue("스트리밍 DSP 음량이 원음 근처를 유지해야 한다 ($mode): in=$inRms out=$outRms", outRms in (inRms * 0.5)..(inRms * 1.7))
            }
        }
    }
}
