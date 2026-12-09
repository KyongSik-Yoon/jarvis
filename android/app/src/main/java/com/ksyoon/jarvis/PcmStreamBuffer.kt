package com.ksyoon.jarvis

import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.concurrent.TimeoutException

/**
 * 실시간 TTS 스트리밍 1조각의 생산자(HTTP SSE 수신)와 소비자(AudioTrack 재생) 사이를 잇는 스레드 안전 PCM 버퍼.
 *
 * - 첫 오디오 도착 후 [prebufferMs] 분량(또는 스트림 완료)이 모이면 즉시 소비를 시작해 긴 답변의 첫 소리 대기 시간을 줄인다.
 * - 16비트 모노 PCM(2바이트/샘플) 경계에 어긋나는 홀수 바이트 청크가 들어와도 다음 청크와 이어 붙여 프레임 정렬을 보장한다.
 * - 첫 청크 송출 전 오류는 [awaitStart] 에서 그대로 전파되어 호출자가 기기 TTS 로 깔끔히 폴백할 수 있고,
 *   이미 재생이 시작된 뒤([hasConsumed]) 발생한 중간 끊김은 [nextChunk] 에서 구분해 전파한다.
 */
class PcmStreamBuffer(
    private val prebufferMs: Int = DEFAULT_PREBUFFER_MS,
    private val collectForCache: Boolean = false,
) {
    data class Header(
        val sampleRate: Int,
        val firstMs: Long,
        val endpoint: GeminiEndpoint?,
        val saved: Boolean,
        val fallback: Boolean,
    )

    private val lock = Object()
    private val queue = ArrayDeque<ByteArray>()
    private val cacheOut = if (collectForCache) ByteArrayOutputStream() else null
    private var header: Header? = null
    private var queuedBytes = 0
    private var totalPushedBytes = 0L
    private var hasCarry = false
    private var carryByte: Byte = 0
    private var finished = false
    private var cancelled = false
    private var error: Throwable? = null
    private var consumed = false
    private var finishedTotalMs = 0L

    val isFinished: Boolean get() = synchronized(lock) { finished }
    val hasConsumed: Boolean get() = synchronized(lock) { consumed }
    val totalMs: Long get() = synchronized(lock) { finishedTotalMs }
    val sampleRate: Int get() = synchronized(lock) { header?.sampleRate ?: GeminiTts.DEFAULT_RATE }

    /**
     * 수신한 원시 PCM 청크를 버퍼에 밀어 넣는다.
     * [firstMs] 는 최초 청크에서만 기록되며, 홀수 바이트 잔여분은 다음 청크 앞에 이어 붙인다.
     */
    fun push(
        pcm: ByteArray,
        sampleRate: Int,
        firstMs: Long,
        endpoint: GeminiEndpoint? = null,
        saved: Boolean = false,
        fallback: Boolean = false,
    ) {
        if (pcm.isEmpty()) return
        synchronized(lock) {
            if (cancelled || finished || error != null) return
            if (header == null) {
                header = Header(
                    sampleRate = sampleRate.coerceAtLeast(1),
                    firstMs = firstMs,
                    endpoint = endpoint,
                    saved = saved,
                    fallback = fallback,
                )
            }
            val aligned: ByteArray
            if (hasCarry) {
                aligned = ByteArray(pcm.size + 1)
                aligned[0] = carryByte
                System.arraycopy(pcm, 0, aligned, 1, pcm.size)
                hasCarry = false
            } else {
                aligned = pcm
            }
            val usable = aligned.size and 1.inv()
            if (usable < aligned.size) {
                carryByte = aligned[aligned.size - 1]
                hasCarry = true
            }
            if (usable > 0) {
                val piece = if (usable == aligned.size) aligned else aligned.copyOf(usable)
                queue.addLast(piece)
                queuedBytes += usable
                totalPushedBytes += usable
                if (cacheOut != null && !fallback) cacheOut.write(piece)
                lock.notifyAll()
            }
        }
    }

    /** 스트림이 끝까지 정상 수신되었음을 알린다. */
    fun finish(totalMs: Long) {
        synchronized(lock) {
            if (cancelled || finished || error != null) return
            finished = true
            finishedTotalMs = totalMs
            lock.notifyAll()
        }
    }

    /** 스트림 수신 중 오류가 났음을 알린다. */
    fun fail(cause: Throwable) {
        synchronized(lock) {
            if (cancelled || finished || error != null) return
            error = cause
            lock.notifyAll()
        }
    }

    /** 재생 취소: 대기 중인 소비자를 즉시 깨운다. */
    fun cancel() {
        synchronized(lock) {
            if (cancelled) return
            cancelled = true
            queue.clear()
            queuedBytes = 0
            lock.notifyAll()
        }
    }

    /**
     * 재생을 시작할 준비(초기 프리버퍼 충족 또는 스트림 완료)가 될 때까지 기다렸다가 [Header] 를 돌려준다.
     * 오디오를 한 바이트도 받기 전에 실패하면 원 예외를 그대로 던진다.
     */
    fun awaitStart(timeoutMs: Long): Header {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        synchronized(lock) {
            while (true) {
                if (cancelled) throw InterruptedException("스트림 취소됨")
                val h = header
                val err = error
                if (h == null) {
                    if (err != null) throw err
                    if (finished) throw GeminiError(200, "소리가 오지 않음")
                } else {
                    val targetBytes = prebufferBytes(h.sampleRate)
                    if (queuedBytes >= targetBytes || finished) return h
                    if (err != null) {
                        // 첫 청크가 온 직후 프리버퍼도 못 채우고 끊겼으면 재생 시작 전이므로 폴백할 수 있게 오류 전파.
                        throw err
                    }
                }
                val remMs = (deadline - System.nanoTime()) / 1_000_000L
                if (remMs <= 0L) throw TimeoutException("스트림 시작 대기 시간 초과 (${timeoutMs}ms)")
                lock.wait(minOf(remMs, POLL_MS))
            }
        }
    }

    /**
     * 다음 PCM 청크를 꺼낸다. 정상 종료면 null, 취소면 [InterruptedException],
     * 중간 끊김이면 원 예외, 수신 무응답 초과면 [TimeoutException] 을 던진다.
     */
    fun nextChunk(timeoutMs: Long): ByteArray? {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        synchronized(lock) {
            while (true) {
                if (cancelled) throw InterruptedException("스트림 취소됨")
                val next = queue.pollFirst()
                if (next != null) {
                    queuedBytes -= next.size
                    consumed = true
                    return next
                }
                if (finished) return null
                error?.let { throw it }
                val remMs = (deadline - System.nanoTime()) / 1_000_000L
                if (remMs <= 0L) throw TimeoutException("스트림 청크 대기 시간 초과 (${timeoutMs}ms)")
                lock.wait(minOf(remMs, POLL_MS))
            }
        }
    }

    /** 캐시 저장용 전체 PCM 을 돌려준다(정상 완료 · 비폴백 · 수집 활성일 때만). */
    fun collectedPcm(): ByteArray? = synchronized(lock) {
        val h = header
        if (!collectForCache || !finished || cancelled || error != null || h == null || h.fallback) return null
        cacheOut?.toByteArray()?.takeIf { it.isNotEmpty() }
    }

    private fun prebufferBytes(sampleRate: Int): Int {
        if (prebufferMs <= 0) return 2
        val bytes = (sampleRate.toLong() * prebufferMs / 1_000L * 2L).toInt()
        return (bytes and 1.inv()).coerceAtLeast(2)
    }

    companion object {
        /** 초기 지터·첫 SSE 버스트 간격 흡수용 프리버퍼 길이(ms). */
        const val DEFAULT_PREBUFFER_MS = 450
        private const val POLL_MS = 200L
    }
}
