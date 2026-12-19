package com.ksyoon.jarvis

/** 소리에서 사람 말이 아닌 것을 지운다. */
interface SoundCleaner : AutoCloseable {
    /** [pcm] 을 지워 같은 길이로 [out] 에 담는다. 앞서 넣은 소리에 이어서 본다. */
    fun process(pcm: ShortArray, out: ShortArray)
    fun reset()
}

/** 잡음 제거 모델 GTCRN(C++). [weights] 는 scripts/wakeword-train/export_gtcrn.py 가 뽑은 숫자 파일이다. */
class NativeSpeechCleaner(weights: ByteArray) : SoundCleaner {
    private var handle: Long = nativeCreate(weights)

    init {
        check(handle != 0L) { "잡음 제거 모델 파일이 맞지 않습니다 (${weights.size}바이트)" }
    }

    override fun process(pcm: ShortArray, out: ShortArray) = nativeProcess(handle, pcm, out)

    override fun reset() = nativeReset(handle)

    override fun close() {
        val h = handle
        handle = 0L
        if (h != 0L) nativeDestroy(h)
    }

    companion object {
        const val ASSET = "denoise/gtcrn.bin"

        init {
            System.loadLibrary("micro_frontend")
        }

        @JvmStatic private external fun nativeCreate(weights: ByteArray): Long
        @JvmStatic private external fun nativeReset(handle: Long)
        @JvmStatic private external fun nativeDestroy(handle: Long)
        @JvmStatic private external fun nativeProcess(handle: Long, pcm: ShortArray, out: ShortArray)
    }
}

/**
 * 사람 말이 들리는 동안만 잡소리를 지워서 호출어 모델에 넘긴다.
 *
 * 평소에는 말소리 판정([gate], 점수 = 사람 말일 확률)만 돌린다. 말이 들리면 아직 안 넘긴 소리를 [PREROLL_CHUNKS] 앞부터
 * 넘기고, 말이 [HOLD_CHUNKS] 동안 끊기면 다시 쉰다. 쉬었다 이어 갈 때 지우개와 모델의 상태는 비우지 않는다. 비우면
 * 막 시작한 모델이 시끄러운 곳에서 아무 말에나 높은 점수를 냈다(비우지 않으면 늘 지우는 것과 성적이 같다).
 */
class CleaningWakeWordEngine(
    private val gate: WakeWordEngine,
    private val cleaner: SoundCleaner,
    private val inner: WakeWordEngine,
    private val nanoTime: () -> Long = System::nanoTime,
) : WakeWordScorer {
    private val past = Array(PREROLL_CHUNKS) { ShortArray(WakeWordEngine.CHUNK_SAMPLES) }
    private var pastCount = 0 // 아직 안 넘긴 개수
    private var pastNext = 0
    private val cleaned = ShortArray(WakeWordEngine.CHUNK_SAMPLES)
    private var hold = 0
    private var fedSinceReset = 0

    private var heardChunks = 0L
    private var cleanedChunks = 0L
    private var cleaningNanos = 0L

    override var inferenceUpdated = false
        private set
    override val lastPeak: Int get() = gate.lastPeak
    override var lastVadScore = 0f
        private set
    override var vadPassed = false
        private set

    override fun process(pcm: ShortArray): Float {
        heardChunks++
        pcm.copyInto(past[pastNext])
        pastNext = (pastNext + 1) % PREROLL_CHUNKS
        if (pastCount < PREROLL_CHUNKS) pastCount++

        val speech = gate.process(pcm)
        lastVadScore = speech
        inferenceUpdated = false
        vadPassed = false
        if (speech > WakeWordDetector.VAD_THRESHOLD) hold = HOLD_CHUNKS else if (hold > 0) hold--
        if (hold == 0) return 0f

        val started = nanoTime()
        var best = 0f
        while (pastCount > 0) {
            best = maxOf(best, feed(past[(pastNext - pastCount + PREROLL_CHUNKS) % PREROLL_CHUNKS]))
            pastCount--
        }
        cleaningNanos += nanoTime() - started
        return best
    }

    /** 지운 소리에서도 사람 말일 때의 점수만 낸다. */
    private fun feed(pcm: ShortArray): Float {
        cleanedChunks++
        cleaner.process(pcm, cleaned)
        val score = inner.process(cleaned)
        if (fedSinceReset < SETTLE_CHUNKS) {
            fedSinceReset++
            return 0f
        }
        if (!inner.inferenceUpdated) return 0f
        inferenceUpdated = true
        if (!inner.vadPassed) return 0f
        vadPassed = true
        return score
    }

    override fun reset() {
        gate.reset()
        cleaner.reset()
        inner.reset()
        pastCount = 0
        pastNext = 0
        hold = 0
        fedSinceReset = 0
        inferenceUpdated = false
        vadPassed = false
        lastVadScore = 0f
    }

    /** 얼마나 자주, 얼마나 무겁게 돌았는지(배터리 부담 확인용). [minSeconds] 보다 짧게 들었으면 null 이고, 돌려주면 비운다. */
    fun drainUsage(minSeconds: Int): String? {
        val perSecond = WakeWordEngine.SAMPLE_RATE / WakeWordEngine.CHUNK_SAMPLES.toFloat()
        if (heardChunks < minSeconds * perSecond) return null
        val text = "%.0f초 듣는 동안 %.0f초 치를 지움, 계산 %.1f초".format(heardChunks / perSecond, cleanedChunks / perSecond, cleaningNanos / 1e9)
        heardChunks = 0
        cleanedChunks = 0
        cleaningNanos = 0
        return text
    }

    override fun close() {
        runCatching { inner.close() }
        runCatching { cleaner.close() }
        runCatching { gate.close() }
    }

    companion object {
        /** 말이 들리기 1.2초 전부터 넘긴다. 시끄러우면 말소리 판정이 늦어 호출어 앞부분을 놓칠 수 있다. */
        const val PREROLL_CHUNKS = 40

        /** 처음 넘기기 시작한 뒤 1초 동안의 점수는 믿지 않는다. */
        const val SETTLE_CHUNKS = 33

        /** 말이 0.5초 끊기면 쉰다. */
        const val HOLD_CHUNKS = 17
    }
}
