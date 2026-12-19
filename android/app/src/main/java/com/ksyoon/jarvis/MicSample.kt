package com.ksyoon.jarvis

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import java.io.ByteArrayOutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 호출어 감지기가 실제로 들은 소리를 그대로 모은 짧은 녹음. 사용자가 설정에서 누를 때만 모은다.
 * 크기는 충분한데 호출어로 안 들리는 경우, 소리가 뭉개져(높은 소리가 깎여) 들어오는지 가린다.
 */
class MicSample(seconds: Int = SECONDS) {
    private val pcm = ShortArray(seconds * WakeWordEngine.SAMPLE_RATE)
    private var size = 0
    private var maxScore = 0f

    /** 다 모였으면 true. */
    fun add(chunk: ShortArray, score: Float): Boolean {
        val n = minOf(chunk.size, pcm.size - size)
        chunk.copyInto(pcm, size, 0, n)
        size += n
        if (score > maxScore) maxScore = score
        return size >= pcm.size
    }

    fun summary(): String {
        val db = bands(pcm, size)
        return "점수 최고 %.2f, 소리 높이별 크기(dB) ".format(maxScore) +
            BANDS.indices.joinToString(" · ") { "${BANDS[it].first}~${BANDS[it].second}Hz %.0f".format(db[it]) }
    }

    /** 다운로드 폴더에 WAV 로 저장하고 그 주소를 돌려준다. */
    fun save(ctx: Context): Uri? {
        val name = "jarvis-mic-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("MMdd-HHmmss")) + ".wav"
        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "audio/x-wav")
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        resolver.openOutputStream(uri)?.use { it.write(wav(pcm, size)) } ?: return null
        return uri
    }

    companion object {
        const val SECONDS = 12
        val BANDS = listOf(100 to 1_000, 1_000 to 2_000, 2_000 to 4_000, 4_000 to 7_500)
        private const val N = 512

        /** 큰 소리가 난 구간(상위 1/4)만 골라 높이별 평균 크기를 dB 로 잰다. */
        fun bands(pcm: ShortArray, size: Int): DoubleArray {
            val frames = size / N
            val out = DoubleArray(BANDS.size) { -99.0 }
            if (frames == 0) return out
            val loud = (0 until frames).sortedByDescending { f -> (0 until N).sumOf { pcm[f * N + it].toDouble() * pcm[f * N + it] } }
                .take((frames / 4).coerceAtLeast(1))
            val sums = DoubleArray(BANDS.size)
            val re = DoubleArray(N)
            val im = DoubleArray(N)
            for (f in loud) {
                for (i in 0 until N) {
                    re[i] = pcm[f * N + i] * (0.5 - 0.5 * cos(2 * PI * i / N))
                    im[i] = 0.0
                }
                fft(re, im)
                for (k in 1 until N / 2) {
                    val hz = k * WakeWordEngine.SAMPLE_RATE / N
                    val b = BANDS.indexOfFirst { hz >= it.first && hz < it.second }
                    if (b >= 0) sums[b] += re[k] * re[k] + im[k] * im[k]
                }
            }
            for (b in out.indices) out[b] = 20 * log10(sqrt(sums[b] / loud.size) / N + 1e-3)
            return out
        }

        private fun fft(re: DoubleArray, im: DoubleArray) {
            var j = 0
            for (i in 1 until N) {
                var bit = N shr 1
                while (j and bit != 0) {
                    j = j xor bit
                    bit = bit shr 1
                }
                j = j or bit
                if (i < j) {
                    re[i] = re[j].also { re[j] = re[i] }
                    im[i] = im[j].also { im[j] = im[i] }
                }
            }
            var len = 2
            while (len <= N) {
                for (i in 0 until N step len) {
                    for (k in 0 until len / 2) {
                        val a = -2 * PI * k / len
                        val p = i + k
                        val q = p + len / 2
                        val tr = re[q] * cos(a) - im[q] * sin(a)
                        val ti = re[q] * sin(a) + im[q] * cos(a)
                        re[q] = re[p] - tr
                        im[q] = im[p] - ti
                        re[p] += tr
                        im[p] += ti
                    }
                }
                len = len shl 1
            }
        }

        fun wav(pcm: ShortArray, size: Int): ByteArray {
            val rate = WakeWordEngine.SAMPLE_RATE
            val out = ByteArrayOutputStream(44 + size * 2)
            fun le(v: Int, n: Int) = repeat(n) { out.write(v shr (8 * it)) }
            out.write("RIFF".toByteArray()); le(36 + size * 2, 4); out.write("WAVEfmt ".toByteArray())
            le(16, 4); le(1, 2); le(1, 2); le(rate, 4); le(rate * 2, 4); le(2, 2); le(16, 2)
            out.write("data".toByteArray()); le(size * 2, 4)
            for (i in 0 until size) le(pcm[i].toInt(), 2)
            return out.toByteArray()
        }
    }
}
