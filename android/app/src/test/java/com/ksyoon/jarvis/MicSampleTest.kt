package com.ksyoon.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

class MicSampleTest {
    private fun tone(vararg hz: Int, n: Int = 16_000) =
        ShortArray(n) { i -> hz.sumOf { 4_000 * sin(2 * PI * it * i / 16_000) }.toInt().toShort() }

    @Test
    fun 높은_소리가_깎이면_높이별_크기에_드러난다() {
        val full = MicSample.bands(tone(500, 1_500, 3_000, 6_000), 16_000)
        val muffled = MicSample.bands(tone(500, 1_500, 3_000), 16_000)
        assertTrue("고른 소리는 높이별 차이가 작다: ${full.toList()}", full.max() - full.min() < 3)
        assertTrue("4kHz 위가 없으면 크게 떨어진다: ${muffled.toList()}", muffled[2] - muffled[3] > 40)
    }

    @Test
    fun 정한_길이만큼만_모으고_WAV_머리말이_맞다() {
        val s = MicSample(seconds = 1)
        val chunk = ShortArray(480) { 7 }
        repeat(33) { assertFalse(s.add(chunk, 0.1f)) }
        assertTrue(s.add(chunk, 0.4f))
        assertTrue(s.summary().startsWith("점수 최고 0.40"))

        val wav = ByteBuffer.wrap(MicSample.wav(shortArrayOf(1, -2, 300), 3)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(50, wav.capacity())
        assertEquals(42, wav.getInt(4))
        assertEquals(16_000, wav.getInt(24))
        assertEquals(6, wav.getInt(40))
        assertEquals(-2, wav.getShort(46).toInt())
    }
}
