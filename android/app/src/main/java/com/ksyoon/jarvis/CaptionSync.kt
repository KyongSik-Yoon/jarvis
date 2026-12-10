package com.ksyoon.jarvis

import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 한 조각의 글자별 발화 길이 가중치를 누적해 오디오 진행률(0..1)을 자연스러운 글자 위치로 변환한다.
 * 쉼표·마침표의 휴지기와 한글 음절·영문·공백의 발화 밀도 차이를 반영해 단순 선형 비례보다 싱크를 맞춘다.
 */
class CaptionTimeline(val text: String) {
    private val cumWeights = FloatArray(text.length + 1)
    val totalWeight: Float

    init {
        var acc = 0f
        for (i in text.indices) {
            acc += charWeight(text[i])
            cumWeights[i + 1] = acc
        }
        totalWeight = acc.coerceAtLeast(1f)
    }

    /** 오디오 진행률 [fraction] (0.0..1.0)에 대응하는 연속 글자 위치(0.0..text.length). */
    fun charPositionAt(fraction: Double): Double {
        if (text.isEmpty()) return 0.0
        val f = fraction.coerceIn(0.0, 1.0)
        if (f <= 0.0) return 0.0
        if (f >= 1.0) return text.length.toDouble()
        val target = (f * totalWeight).toFloat()
        var lo = 0
        var hi = text.length
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (cumWeights[mid] < target) lo = mid + 1 else hi = mid
        }
        val idx = lo.coerceIn(1, text.length)
        val prev = cumWeights[idx - 1]
        val cur = cumWeights[idx]
        val span = (cur - prev).coerceAtLeast(1e-4f)
        val sub = ((target - prev) / span).coerceIn(0f, 1f)
        return (idx - 1) + sub.toDouble()
    }

    companion object {
        fun charWeight(c: Char): Float = when {
            c in '\uAC00'..'\uD7A3' -> 1.0f // 한글 음절
            c.isWhitespace() -> 0.25f
            c == '.' || c == '?' || c == '!' || c == '…' || c == '。' -> 3.2f
            c == ',' || c == '·' || c == ';' || c == ':' -> 1.8f
            c in '0'..'9' -> 1.1f
            c in 'a'..'z' || c in 'A'..'Z' -> 0.55f
            c == '"' || c == '\'' || c == '“' || c == '”' || c == '(' || c == ')' || c == '[' || c == ']' -> 0.15f
            else -> 0.75f
        }
    }
}

/**
 * Gemini 스트리밍 중 실제 발화 속도(가중치당 ms)를 지수이동평균(EMA)으로 학습한다.
 * 목소리 프리셋·모델(Flash vs Lite)별 말하기 속도 차이를 점진적으로 따라잡아 스트리밍 추정 오차를 줄인다.
 */
class SpeechRateTracker(initialMsPerWeight: Double = DEFAULT_MS_PER_WEIGHT) {
    @Volatile
    var msPerWeight: Double = initialMsPerWeight.coerceIn(MIN_MS_PER_WEIGHT, MAX_MS_PER_WEIGHT)
        private set

    fun estimateFrames(timeline: CaptionTimeline, sampleRate: Int): Long {
        val ms = timeline.totalWeight * msPerWeight
        return (ms * sampleRate / 1_000.0).toLong().coerceAtLeast(1L)
    }

    /** 완료된 조각의 실측 길이로 평균 속도를 갱신한다. 너무 짧은 조각(감탄사·한 단어)은 노이즈라 제외한다. */
    fun record(timeline: CaptionTimeline, actualFrames: Long, sampleRate: Int) {
        if (sampleRate <= 0 || actualFrames <= 0L || timeline.totalWeight < MIN_LEARN_WEIGHT) return
        val actualMs = actualFrames * 1_000.0 / sampleRate
        val measured = (actualMs / timeline.totalWeight).coerceIn(MIN_MS_PER_WEIGHT, MAX_MS_PER_WEIGHT)
        msPerWeight = (msPerWeight * (1.0 - ALPHA) + measured * ALPHA).coerceIn(MIN_MS_PER_WEIGHT, MAX_MS_PER_WEIGHT)
    }

    companion object {
        const val DEFAULT_MS_PER_WEIGHT = 135.0
        const val MIN_MS_PER_WEIGHT = 75.0
        const val MAX_MS_PER_WEIGHT = 240.0
        private const val MIN_LEARN_WEIGHT = 8f
        private const val ALPHA = 0.30
    }
}

/**
 * 자막 하이라이트 커서를 단조 증가(절대 뒤로 가지 않음) + 부드러운 따라잡기(급점프 방지)로 보간한다.
 * 스트리밍 수신 완료 시 실제 프레임 수가 추정치와 달라져도 자막이 되감기거나 순간이동하지 않게 한다.
 */
class MonotonicCaptionCursor(private val maxChars: Int) {
    var position: Double = 0.0
        private set

    val currentInt: Int get() = position.toInt().coerceIn(0, maxChars)

    fun step(targetChars: Double, dtSec: Float, snapToEnd: Boolean = false): Int {
        val clamped = targetChars.coerceIn(0.0, maxChars.toDouble())
        if (snapToEnd) {
            if (clamped > position) position = clamped
            return currentInt
        }
        if (clamped <= position) return currentInt
        val gap = clamped - position
        val dt = dtSec.coerceIn(0.001f, 0.25f)
        // 차이가 작으면 즉각 따라가고, 스트림 완료 등으로 큰 간극이 생기면 부드럽게 가속해 따라잡는다.
        val rate = if (gap > 8.0) 10.0 else 16.0
        val alpha = 1.0 - exp(-dt * rate)
        val delta = gap * alpha
        position = min(clamped, position + delta)
        return currentInt
    }
}

/**
 * 재생 중인 16비트 모노 PCM의 20ms 단위 음량(RMS)을 프레임 위치별로 보관한다.
 * 재생 헤드([framePosition])에 해당하는 실제 목소리 세기를 0..1 로 돌려줘 HUD 코어 파형을 목소리에 맞춘다.
 */
class PcmEnvelopeTrack(val sampleRate: Int, bucketMs: Int = DEFAULT_BUCKET_MS) {
    private val framesPerBucket = (sampleRate * bucketMs / 1_000).coerceAtLeast(1)
    private val lock = Any()
    private var levels = FloatArray(256)
    private var count = 0

    /** [startFrame] 부터 시작하는 16비트 리틀엔디언 모노 PCM 청크의 RMS 버킷을 기록한다. */
    fun append(startFrame: Long, pcm: ByteArray) {
        val totalFrames = pcm.size / 2
        if (totalFrames <= 0 || startFrame < 0L) return
        val firstBucket = (startFrame / framesPerBucket).toInt()
        val lastBucket = ((startFrame + totalFrames - 1) / framesPerBucket).toInt()
        synchronized(lock) {
            ensureCapacity(lastBucket + 1)
            for (b in firstBucket..lastBucket) {
                val bStart = maxOf(startFrame, b.toLong() * framesPerBucket)
                val bEnd = minOf(startFrame + totalFrames, (b.toLong() + 1L) * framesPerBucket)
                val localStart = (bStart - startFrame).toInt()
                val localEnd = (bEnd - startFrame).toInt()
                val n = localEnd - localStart
                if (n <= 0) continue
                var sumSq = 0.0
                for (i in localStart until localEnd) {
                    val lo = pcm[i * 2].toInt() and 0xff
                    val hi = pcm[i * 2 + 1].toInt()
                    val sample = (hi shl 8) or lo
                    sumSq += sample.toDouble() * sample.toDouble()
                }
                val rms = sqrt(sumSq / n) / 32768.0
                // 사람 귀의 음량 감각에 맞게 비선형 곡선(sqrt)으로 정규화하고 무음 바닥(noise floor)을 걷어낸다.
                val norm = ((rms - NOISE_FLOOR) / (PEAK_RMS - NOISE_FLOOR)).coerceIn(0.0, 1.0)
                levels[b] = sqrt(norm).toFloat()
            }
            if (lastBucket + 1 > count) count = lastBucket + 1
        }
    }

    /** 현재 귀에 들리는 [framePosition] 의 정규화된 목소리 세기(0..1). 범위 밖이면 0. */
    fun levelAt(framePosition: Long): Float {
        if (framePosition < 0L) return 0f
        val idx = (framePosition / framesPerBucket).toInt()
        synchronized(lock) {
            if (idx !in 0 until count) return 0f
            return levels[idx]
        }
    }

    private fun ensureCapacity(needed: Int) {
        if (needed <= levels.size) return
        var cap = levels.size
        while (cap < needed) cap *= 2
        levels = levels.copyOf(cap)
    }

    companion object {
        const val DEFAULT_BUCKET_MS = 20
        private const val NOISE_FLOOR = 0.008
        private const val PEAK_RMS = 0.28
    }
}

object CaptionSync {
    /**
     * 공백이 정규화된 TTS 조각들([pieces])을 화면 표시용 원본 문자열([displayText])의 실제 구간(start until endExclusive)에 매핑한다.
     * 줄바꿈·연속 공백이 있어도 조각이 넘어갈 때 자막 인덱스가 어긋나지 않게 한다.
     */
    fun alignPieces(displayText: String, pieces: List<String>): List<IntRange> {
        if (pieces.isEmpty()) return emptyList()
        if (displayText.isEmpty()) return pieces.map { 0 until 0 }
        val result = ArrayList<IntRange>(pieces.size)
        var cursor = 0
        for (piece in pieces) {
            while (cursor < displayText.length && displayText[cursor].isWhitespace()) cursor++
            val start = cursor
            var p = 0
            while (p < piece.length && cursor < displayText.length) {
                if (piece[p].isWhitespace()) {
                    p++
                    while (cursor < displayText.length && displayText[cursor].isWhitespace()) cursor++
                } else if (displayText[cursor].isWhitespace()) {
                    cursor++
                } else if (displayText[cursor] == piece[p]) {
                    p++
                    cursor++
                } else {
                    // 예외적인 문자 불일치: 남은 길이만큼 근사 이동.
                    cursor = min(displayText.length, start + piece.length)
                    break
                }
            }
            val end = cursor.coerceIn(start, displayText.length)
            result += start until end
        }
        return result
    }
}
