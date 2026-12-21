package com.ksyoon.jarvis

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class EarconsTest {
    private val full = Short.MAX_VALUE.toDouble()
    private fun peak(pcm: ShortArray) = pcm.maxOf { abs(it.toInt()) } / full

    /** 구간의 대략적인 높이(Hz): 0 을 가로지르는 횟수로 어림한다. */
    private fun pitch(pcm: ShortArray, from: Int, to: Int): Double {
        var crossings = 0
        for (i in from + 1 until to) if ((pcm[i - 1] < 0) != (pcm[i] < 0)) crossings++
        return crossings / 2.0 / ((to - from).toDouble() / Earcons.RATE)
    }

    @Test
    fun eachEarconIsShortEnoughForItsPlace() {
        // 듣기 시작음은 녹음 첫머리에 들어간다: 0.2초 안.
        val limits = mapOf(Earcon.LISTEN to 200, Earcon.HEARD to 150, Earcon.SENT to 300, Earcon.ERROR to 450, Earcon.THINKING to 500)
        for ((e, limit) in limits) {
            val ms = Earcons.durationMs(e)
            assertTrue("$e 은 ${ms}ms", ms in 60..limit)
        }
    }

    @Test
    fun earconsDoNotClipAndTheThinkingCueIsMuchQuieter() {
        for (e in Earcon.entries) {
            val p = peak(Earcons.render(e))
            assertTrue("$e 최대 ${"%.2f".format(p)}", p in 0.1..0.45)
        }
        val others = Earcon.entries.filter { it != Earcon.THINKING }.minOf { peak(Earcons.render(it)) }
        assertTrue(peak(Earcons.render(Earcon.THINKING)) < others * 0.6)
    }

    @Test
    fun earconsStartAndEndInSilenceWithoutClicks() {
        for (e in Earcon.entries) {
            val pcm = Earcons.render(e)
            // 양 끝이 0 근처: 재생기가 켜고 끄며 딸깍 소리를 내지 않는다.
            assertTrue("$e 첫머리", pcm.take(3).all { abs(it.toInt()) < full * 0.01 })
            assertTrue("$e 끝", pcm.takeLast(3).all { abs(it.toInt()) < full * 0.01 })
            // 이웃한 표본 사이가 크게 뛰지 않는다(뚝 끊기는 자리가 없다).
            val jump = (1 until pcm.size).maxOf { abs(pcm[it] - pcm[it - 1]) } / full
            assertTrue("$e 최대 점프 ${"%.3f".format(jump)}", jump < 0.15)
            // 한쪽으로 치우치지 않는다(직류 성분 없음).
            assertTrue("$e 평균", abs(pcm.average()) < full * 0.01)
        }
    }

    @Test
    fun theStartAndSentCuesRiseAndTheEndAndErrorCuesFall() {
        fun rises(e: Earcon): Boolean {
            val pcm = Earcons.render(e)
            val third = pcm.size / 3
            return pitch(pcm, 0, third) < pitch(pcm, 2 * third, pcm.size)
        }
        assertTrue(rises(Earcon.LISTEN))
        assertTrue(rises(Earcon.SENT))
        assertTrue(!rises(Earcon.HEARD))
        assertTrue(!rises(Earcon.ERROR))
    }

    @Test
    fun theSameEarconIsAlwaysTheSameSound() {
        for (e in Earcon.entries) assertArrayEquals(Earcons.render(e), Earcons.render(e))
    }

    @Test
    fun aWavHeaderDescribesSixteenBitMonoAtTheEarconRate() {
        val pcm = Earcons.render(Earcon.SENT)
        val wav = Earcons.wav(pcm)
        val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals("WAVE", String(wav, 8, 4))
        assertEquals(1, b.getShort(22).toInt())
        assertEquals(Earcons.RATE, b.getInt(24))
        assertEquals(16, b.getShort(34).toInt())
        assertEquals(pcm.size * 2, b.getInt(40))
        assertEquals(44 + pcm.size * 2, wav.size)
    }

    /** 들어 볼 수 있게 `build/earcons/` 에 WAV 로 남긴다: 하나씩, 그리고 한 턴의 순서대로 이은 것. */
    @Test
    fun writeWavsToListenTo() {
        val dir = File("build/earcons").apply { mkdirs() }
        for (e in Earcon.entries) File(dir, "${e.name.lowercase()}.wav").writeBytes(Earcons.wav(Earcons.render(e)))
        val gap = ShortArray(Earcons.RATE * 7 / 10)
        val turn = listOf(Earcon.LISTEN, Earcon.HEARD, Earcon.SENT, Earcon.THINKING, Earcon.ERROR)
            .flatMap { listOf(Earcons.render(it), gap) }
        File(dir, "all.wav").writeBytes(Earcons.wav(ShortArray(turn.sumOf { it.size }).also { out ->
            var at = 0
            turn.forEach { it.copyInto(out, at); at += it.size }
        }))
        assertTrue(File(dir, "all.wav").length() > 44)
    }

    @Test
    fun 통화_길로_내는_신호음은_작아지되_길이는_그대로이고_들릴_만큼은_크다() {
        val full = Earcons.render(Earcon.LISTEN)
        val call = Earcons.scaled(full, Earcons.CALL_PATH_GAIN)
        assertEquals(full.size, call.size)
        assertEquals(Earcons.CALL_PATH_GAIN.toDouble(), peak(call).toDouble() / peak(full).toDouble(), 0.01)
        // 가장 작은 "생각 중" 소리의 절반보다는 크다: 달리는 차에서 묻히지 않게.
        assertTrue(peak(call).toDouble() > peak(Earcons.render(Earcon.THINKING)).toDouble() * 0.5)
    }

    private fun readyCue(p: A2dpSettleProfile) = Earcons.readyCue(p.cueLeadMs, p.cueStretch)
    private fun soundMs(pcm: ShortArray, leadMs: Int) = pcm.size * 1000 / Earcons.RATE - leadMs

    @Test
    fun 차에서는_준비_신호음을_1초_뒤에_더_길게_내고_크기는_이어폰과_같다() {
        val car = readyCue(A2dpSettleProfile.CAR)
        val ear = readyCue(A2dpSettleProfile.HEADSET)
        val silent = car.indexOfFirst { it.toInt() != 0 } * 1000 / Earcons.RATE
        assertTrue("차 앞 무음 $silent ms", silent in 1_000..1_010)
        assertEquals(1_000, A2dpSettleProfile.CAR.cueLeadMs)
        assertTrue("차 신호음 길이", soundMs(car, 1_000) in 240..300)
        assertEquals(peak(ear), peak(car), 0.002)
        // 늘여도 오르는 소리이고, 딸깍 소리가 없다.
        val tone = car.copyOfRange(1_000 * Earcons.RATE / 1000, car.size)
        assertTrue(pitch(tone, 0, tone.size / 3) < pitch(tone, 2 * tone.size / 3, tone.size))
        assertTrue(tone.takeLast(3).all { abs(it.toInt()) < full * 0.01 })
        assertTrue((1 until tone.size).maxOf { abs(tone[it] - tone[it - 1]) } / full < 0.15)
        File("build/earcons").apply { mkdirs() }.let { File(it, "ready-car.wav").writeBytes(Earcons.wav(car)) }
    }

    @Test
    fun 이어폰의_준비_신호음은_전과_똑같다() {
        val before = ShortArray(120 * Earcons.RATE / 1000) + Earcons.scaled(Earcons.render(Earcon.LISTEN), Earcons.CALL_PATH_GAIN)
        assertArrayEquals(before, readyCue(A2dpSettleProfile.HEADSET))
    }

    @Test
    fun 늦게_알린_차에서만_말을_기다리는_시간이_신호음_끝부터다() {
        val car = readyCue(A2dpSettleProfile.CAR).size * 1000 / Earcons.RATE
        val ear = readyCue(A2dpSettleProfile.HEADSET).size * 1000 / Earcons.RATE
        assertEquals(5_000L + car, Listener.noSpeechAfterCue(5_000L, car))
        assertEquals(5_000L, Listener.noSpeechAfterCue(5_000L, ear))
        assertEquals(5_000L, Listener.noSpeechAfterCue(5_000L, 0))
    }
}
