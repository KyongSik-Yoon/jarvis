package com.ksyoon.jarvis

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class CallPathTestTest {
    private val wav = File("src/main/assets/callpath/count.wav").readBytes()
    private val count = CallPathTest.pcm(wav)
    private val step = CallPathTest.STEP_MS * Earcons.RATE / 1000

    @Test
    fun 숫자는_정확히_반_초마다_시작하고_다음_숫자와_붙지_않는다() {
        val header = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("data", String(wav, 36, 4))
        assertEquals(1, header.getShort(22).toInt())
        assertEquals(Earcons.RATE, header.getInt(24))
        assertEquals(CallPathTest.NUMBERS.size * step, count.size)
        CallPathTest.NUMBERS.forEachIndexed { i, word ->
            val slot = count.copyOfRange(i * step, (i + 1) * step)
            val begins = slot.indexOfFirst { abs(it.toInt()) > 300 } * 1000 / Earcons.RATE
            val ends = slot.indexOfLast { abs(it.toInt()) > 300 } * 1000 / Earcons.RATE
            assertTrue("$word 시작 $begins ms", begins in 0..40)
            assertTrue("$word 끝 $ends ms", ends in 150..450)
        }
    }

    @Test
    fun 끝의_뿅은_실제_준비_신호음과_똑같다() {
        val sound = CallPathTest.sound(count)
        val cue = Earcons.readyCue(0)
        assertArrayEquals(count, sound.copyOf(count.size))
        assertArrayEquals(cue, sound.copyOfRange(sound.size - cue.size, sound.size))
        assertEquals(count.size + CallPathTest.CUE_GAP_MS * Earcons.RATE / 1000 + cue.size, sound.size)
        File("build/earcons").apply { mkdirs() }.let { File(it, "call-path-test.wav").writeBytes(Earcons.wav(sound)) }
    }

    @Test
    fun 처음_들린_숫자로_차가_소리를_튼_때를_적는다() {
        assertEquals("하나부터 들림(바로), 뿅 깨끗함", CallPathTest.describe(FirstHeard(1), CueHeard.CLEAN))
        assertEquals("둘부터 들림(0.0~0.5초), 뿅 깨끗함", CallPathTest.describe(FirstHeard(2), CueHeard.CLEAN))
        assertEquals("넷부터 들림(1.0~1.5초), 뿅 잡음처럼 들림", CallPathTest.describe(FirstHeard(4), CueHeard.NOISY))
        assertEquals("숫자는 안 들림, 뿅 안 들림", CallPathTest.describe(FirstHeard(0), CueHeard.NOTHING))
        assertEquals("아무것도 안 들림", CallPathTest.describe(FirstHeard(-1), null))
    }
}
