package com.ksyoon.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class CaptionSyncTest {
    @Test
    fun timelineWeightsPunctuationPausesHigherThanWhitespace() {
        val text = "빌드는 끝났습니다, 보스. 다음 작업을 진행할까요?"
        val tl = CaptionTimeline(text)
        assertEquals(0.0, tl.charPositionAt(0.0), 1e-6)
        assertEquals(text.length.toDouble(), tl.charPositionAt(1.0), 1e-6)

        // 문장 부호 구간은 공백보다 훨씬 큰 가중치를 차지해 단조롭게 증가한다.
        var prev = 0.0
        for (step in 1..20) {
            val pos = tl.charPositionAt(step / 20.0)
            assertTrue("진행률 증가 시 글자 위치도 단조 증가해야 함 ($prev -> $pos)", pos >= prev)
            prev = pos
        }
        assertTrue(CaptionTimeline.charWeight('.') > CaptionTimeline.charWeight(','))
        assertTrue(CaptionTimeline.charWeight(',') > CaptionTimeline.charWeight('가'))
        assertTrue(CaptionTimeline.charWeight('가') > CaptionTimeline.charWeight(' '))
    }

    @Test
    fun alignPiecesMapsNormalizedPiecesBackToOriginalDisplaySpans() {
        val display = "  첫 번째 문장입니다.\n\n두   번째 문장입니다.  "
        val pieces = listOf("첫 번째 문장입니다.", "두 번째 문장입니다.")
        val spans = CaptionSync.alignPieces(display, pieces)
        assertEquals(2, spans.size)
        assertEquals("첫 번째 문장입니다.", display.substring(spans[0]))
        assertEquals("두   번째 문장입니다.", display.substring(spans[1]))
    }

    @Test
    fun monotonicCursorNeverRewindsAndSmoothsLargeJumps() {
        val cursor = MonotonicCaptionCursor(100)
        // 처음에 30글자까지 진행
        repeat(20) { cursor.step(30.0, 0.033f) }
        val reached = cursor.currentInt
        assertTrue("30 근처까지 도달해야 함: $reached", reached in 25..30)

        // 추정치 변경으로 목표가 15로 줄어도 절대 뒤로 가지 않는다.
        val afterShrink = cursor.step(15.0, 0.033f)
        assertEquals(reached, afterShrink)

        // 목표가 90으로 갑자기 뛰어도 1프레임에 순간이동하지 않고 부드럽게 가속한다.
        val oneFrame = cursor.step(90.0, 0.033f)
        assertTrue("1프레임에 급점프하면 안 됨: $reached -> $oneFrame", oneFrame in reached..(reached + 25))

        // 발화 종료 시에는 끝까지 딱 붙는다.
        assertEquals(100, cursor.step(100.0, 0.033f, snapToEnd = true))
    }

    @Test
    fun speechRateTrackerLearnsActualSpeedAndIgnoresVeryShortClips() {
        val tracker = SpeechRateTracker(initialMsPerWeight = 135.0)
        val shortTl = CaptionTimeline("네.")
        val before = tracker.msPerWeight
        // 너무 짧은 클립은 노이즈이므로 무시
        tracker.record(shortTl, actualFrames = 24_000L * 2, sampleRate = 24_000)
        assertEquals(before, tracker.msPerWeight, 1e-6)

        val longTl = CaptionTimeline("테스트 이백열두 개가 모두 통과했고 경고만 두 개 남았습니다.")
        // 실제 발화가 빠름(가중치당 ~90ms)
        val fastFrames = (longTl.totalWeight * 90.0 * 24_000 / 1_000.0).toLong()
        tracker.record(longTl, fastFrames, sampleRate = 24_000)
        assertTrue("빠른 발화 학습 후 추정치가 내려가야 함: ${tracker.msPerWeight}", tracker.msPerWeight < before)
    }

    @Test
    fun pcmEnvelopeTrackMeasuresSilenceAsZeroAndSpeechAsPositive() {
        val rate = 24_000
        val track = PcmEnvelopeTrack(rate, bucketMs = 20)
        // 앞 40ms 무음, 뒤 40ms 큰 사인파
        val silence = ByteArray(rate * 40 / 1_000 * 2)
        val toneFrames = rate * 40 / 1_000
        val tone = ByteArray(toneFrames * 2)
        for (i in 0 until toneFrames) {
            val s = (12_000.0 * sin(2.0 * PI * 440.0 * i / rate)).toInt()
            tone[i * 2] = (s and 0xff).toByte()
            tone[i * 2 + 1] = ((s shr 8) and 0xff).toByte()
        }
        track.append(0L, silence)
        track.append(toneFrames.toLong(), tone)

        assertEquals(0f, track.levelAt(100L), 0.01f)
        val loud = track.levelAt(toneFrames + 100L)
        assertTrue("음성 구간의 정규화 RMS 는 충분히 커야 함: $loud", loud > 0.6f)
        assertEquals(0f, track.levelAt(toneFrames * 10L), 0.001f)
    }
}
