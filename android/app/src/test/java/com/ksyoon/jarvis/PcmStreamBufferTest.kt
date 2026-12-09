package com.ksyoon.jarvis

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class PcmStreamBufferTest {
    private fun pcmBytes(ms: Int, rate: Int = 24_000, seed: Int = 1): ByteArray {
        val len = rate * ms / 1_000 * 2
        return ByteArray(len) { ((it + seed) and 0xff).toByte() }
    }

    @Test
    fun 프리버퍼가_차면_스트림이_끝나기_전에도_즉시_재생을_시작한다() {
        val buf = PcmStreamBuffer(prebufferMs = 200, collectForCache = true)
        val first = pcmBytes(120, seed = 1)
        val second = pcmBytes(120, seed = 2)
        val third = pcmBytes(100, seed = 3)
        val started = CountDownLatch(1)
        val releaseThird = CountDownLatch(1)

        val producer = thread {
            buf.push(first, 24_000, firstMs = 450L, endpoint = GeminiEndpoint.VERTEX_AI)
            Thread.sleep(20)
            buf.push(second, 24_000, firstMs = 450L, endpoint = GeminiEndpoint.VERTEX_AI)
            assertTrue("프리버퍼 충족 후 소비자가 바로 시작돼야 한다", releaseThird.await(2, TimeUnit.SECONDS))
            buf.push(third, 24_000, firstMs = 450L, endpoint = GeminiEndpoint.VERTEX_AI)
            buf.finish(totalMs = 1_800L)
        }

        val header = buf.awaitStart(2_000L)
        assertFalse("아직 finish 전이어야 한다", buf.isFinished)
        assertEquals(24_000, header.sampleRate)
        assertEquals(450L, header.firstMs)
        assertEquals(GeminiEndpoint.VERTEX_AI, header.endpoint)
        assertFalse(header.saved)
        assertFalse(header.fallback)
        started.countDown()

        val received = ByteArrayOutputStream()
        received.write(buf.nextChunk(1_000L)!!)
        received.write(buf.nextChunk(1_000L)!!)
        assertTrue(buf.hasConsumed)
        releaseThird.countDown()
        received.write(buf.nextChunk(1_000L)!!)
        assertNull(buf.nextChunk(1_000L))
        producer.join(2_000L)

        assertTrue(buf.isFinished)
        assertEquals(1_800L, buf.totalMs)
        val expected = first + second + third
        assertArrayEquals(expected, received.toByteArray())
        assertArrayEquals(expected, buf.collectedPcm())
    }

    @Test
    fun 프리버퍼보다_짧은_문장은_finish가_오면_기다리지_않고_바로_재생한다() {
        val buf = PcmStreamBuffer(prebufferMs = 250, collectForCache = true)
        val tiny = pcmBytes(60)
        buf.push(tiny, 24_000, firstMs = 300L, endpoint = GeminiEndpoint.AI_STUDIO)
        buf.finish(totalMs = 420L)

        val header = buf.awaitStart(500L)
        assertEquals(300L, header.firstMs)
        assertArrayEquals(tiny, buf.nextChunk(500L))
        assertNull(buf.nextChunk(500L))
        assertArrayEquals(tiny, buf.collectedPcm())
    }

    @Test
    fun 홀수_바이트_청크도_2바이트_프레임으로_정렬해_무손실_전달한다() {
        val buf = PcmStreamBuffer(prebufferMs = 0, collectForCache = true)
        val raw = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10)
        buf.push(raw.copyOfRange(0, 3), 24_000, firstMs = 100L)
        buf.push(raw.copyOfRange(3, 6), 24_000, firstMs = 100L)
        buf.push(raw.copyOfRange(6, 10), 24_000, firstMs = 100L)
        buf.finish(totalMs = 200L)

        buf.awaitStart(500L)
        val out = ByteArrayOutputStream()
        while (true) {
            val c = buf.nextChunk(500L) ?: break
            assertEquals("모든 출력 청크는 짝수 바이트여야 한다", 0, c.size % 2)
            out.write(c)
        }
        assertArrayEquals(raw, out.toByteArray())
        assertArrayEquals(raw, buf.collectedPcm())
    }

    @Test
    fun 첫_청크_전_오류는_awaitStart에서_전파되어_폴백할_수_있다() {
        val buf = PcmStreamBuffer(prebufferMs = 200)
        buf.fail(GeminiError(429, "RESOURCE_EXHAUSTED"))
        try {
            buf.awaitStart(500L)
            fail("예외가 전파돼야 한다")
        } catch (e: GeminiError) {
            assertEquals(429, e.status)
            assertFalse(buf.hasConsumed)
        }
    }

    @Test
    fun 재생_시작_후_중간_끊김은_nextChunk에서_예외를_전파하고_캐시를_남기지_않는다() {
        val buf = PcmStreamBuffer(prebufferMs = 100, collectForCache = true)
        val first = pcmBytes(120)
        buf.push(first, 24_000, firstMs = 200L)
        buf.awaitStart(500L)
        assertArrayEquals(first, buf.nextChunk(500L))
        assertTrue(buf.hasConsumed)

        buf.fail(IOException("connection reset"))
        try {
            buf.nextChunk(500L)
            fail("중간 끊김 예외가 전파돼야 한다")
        } catch (e: IOException) {
            assertEquals("connection reset", e.message)
        }
        assertNull("중간에 실패한 스트림은 캐시에 저장하면 안 된다", buf.collectedPcm())
    }

    @Test
    fun 대체_보이스_폴백_스트림은_캐시_수집에서_제외된다() {
        val buf = PcmStreamBuffer(prebufferMs = 0, collectForCache = true)
        buf.push(pcmBytes(80), 24_000, firstMs = 200L, fallback = true)
        buf.finish(totalMs = 300L)
        assertTrue(buf.awaitStart(500L).fallback)
        assertNull(buf.collectedPcm())
    }

    @Test
    fun 취소하면_대기_중인_소비자가_즉시_깨어난다() {
        val buf = PcmStreamBuffer(prebufferMs = 200)
        thread {
            Thread.sleep(50)
            buf.cancel()
        }
        val t0 = System.nanoTime()
        try {
            buf.awaitStart(5_000L)
            fail("취소 시 InterruptedException 이 나야 한다")
        } catch (_: InterruptedException) {
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertTrue("취소가 즉시 반응해야 한다: ${elapsedMs}ms", elapsedMs < 1_000L)
        }
    }
}
