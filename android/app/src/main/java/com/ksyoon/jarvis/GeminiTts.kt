package com.ksyoon.jarvis

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.util.Base64

/** Gemini 가 거절했거나 소리를 주지 않았다. [brief] 는 로그에 남길 짧은 설명(키는 들어 있지 않다). */
class GeminiError(val status: Int, val brief: String) : IOException("$status $brief") {
    val isQuota: Boolean get() = status == 429
    val isDailyQuota: Boolean
        get() = status == 429 && (brief.contains("per_day", ignoreCase = true) || brief.contains("PerDay", ignoreCase = true))
    /** 다른 API 키로 바꾸면 즉시 해결될 수 있는 키·할당량 오류. */
    val isKeyFailure: Boolean get() = status == 429 || status == 400 || status == 401 || status == 403
}

/** Gemini TTS 요청을 보낼 API 경로. 키마다 소속 경로를 함께 보관해 AI Studio 와 Vertex AI 키를 한 풀에서 섞어 쓸 수 있다. */
enum class GeminiEndpoint(val id: String, val label: String) {
    AI_STUDIO("ai_studio", "AI Studio"),
    VERTEX_AI("vertex", "Vertex AI"),
    ;

    companion object {
        fun of(id: String?): GeminiEndpoint = entries.firstOrNull { it.id == id } ?: AI_STUDIO
    }
}

/** Gemini 음성 합성 모델 선택. */
enum class GeminiModel(val id: String, val label: String, val summary: String) {
    FLASH("gemini-3.8-flash-tts", "Flash", "표준 품질"),
    FLASH_LITE("gemini-3.8-flash-lite-tts", "Flash Lite", "빠름 · 저비용"),
    ;

    companion object {
        fun of(id: String?): GeminiModel = entries.firstOrNull { it.id == id } ?: FLASH
    }
}

/**
 * Gemini 목소리 프리셋 하나: API voiceName 또는 커스텀 보이스 ID(`voice_...`), 말투 지시([style]),
 * 필요 시 언어 코드([languageCode]), 다른 프로젝트 키에서 커스텀 ID 를 못 쓸 때 쓸 대체 보이스([fallbackVoice]).
 */
data class GeminiPreset(
    val id: String,
    val label: String,
    val summary: String,
    val voice: String,
    val style: String,
    val languageCode: String? = null,
    val fallbackVoice: String? = null,
    val defaultDsp: VoiceDspMode = VoiceDspMode.RAW,
) {
    /** `POST /v1beta/voices` 로 생성한 프로젝트 전용 커스텀 보이스 ID 여부. */
    val isCustomVoice: Boolean get() = voice.startsWith("voice_") || voice.startsWith("voicekey_")
}

/**
 * Gemini 음성 합성 API 의 요청과 응답(안드로이드와 상관없는 부분).
 * 모델 [MODEL], 고른 프리셋의 목소리·말투 지시(`speechMetadata.style`)를 AI Studio 와 같은 모양으로 보낸다
 * (지시를 글 앞에 붙이면 그것까지 읽거나 말투가 달라질 수 있다).
 */
object GeminiTts {
    const val MODEL = "gemini-3.8-flash-tts"
    const val VOICE = "Cruz"
    const val STYLE = "A calm, composed, courteous butler. Measured pace, understated, quietly confident."

    /** 한국어 발화 고정을 위한 BCP-47 언어 코드. */
    const val LANGUAGE = "ko-KR"

    val PRESETS: List<GeminiPreset> = listOf(
        GeminiPreset(
            id = "cruz",
            label = "Cruz · 차분한 집사",
            summary = "기본 목소리 · 차분하고 정중한 남성",
            voice = "Cruz",
            style = STYLE,
        ),
        GeminiPreset(
            id = "elio",
            label = "Elio · 스마트 AI 집사",
            summary = "지적이고 간결한 중음 · 침착한 AI 집사 느낌",
            voice = "Elio",
            style = "A refined, articulate AI butler. Crisp diction, poised, lightly dry-witted, calm and efficient.",
            languageCode = LANGUAGE,
        ),
        GeminiPreset(
            id = "storyteller4",
            label = "Storyteller 4 · 따뜻한 라디오 중음",
            summary = "서울 한국어 · 라디오처럼 따뜻하고 편안한 중음 여성",
            voice = "ko-kr-storyteller-4",
            style = "A warm, refined, engaging Korean female voice like a calm radio host. Natural conversational flow, crisp pronunciation, comforting while working.",
            languageCode = LANGUAGE,
        ),
        GeminiPreset(
            id = "concierge4",
            label = "Concierge 4 · 가볍고 산뜻한 컨시어지",
            summary = "서울 한국어 · 가볍고 산뜻하면서 정교한 여성",
            voice = "ko-kr-concierge-4",
            style = "A light, airy, poised Korean female concierge. Crisp articulation, neat and graceful tone, friendly without being noisy.",
            languageCode = LANGUAGE,
        ),
        GeminiPreset(
            id = "storyteller7",
            label = "Storyteller 7 · 고요하고 투명한 안정감",
            summary = "서울 한국어 · 고요하고 맑아 집중할 때 듣기 좋은 여성",
            voice = "ko-kr-storyteller-7",
            style = "A serene, clear, poised Korean female voice. Gentle clarity, calm pacing, crystal-clean articulation that never fatigues the ear.",
            languageCode = LANGUAGE,
        ),
        GeminiPreset(
            id = "sulafat",
            label = "Sulafat · 따뜻하고 포근한 비서",
            summary = "스튜디오 · 따뜻하고 포근한 음색의 중음 여성",
            voice = "Sulafat",
            style = "A warm, inviting, refined Korean-speaking female assistant. Soft and comforting timbre, clean articulation, calm and pleasant while working.",
            languageCode = LANGUAGE,
        ),
        GeminiPreset(
            id = "vindemiatrix",
            label = "Vindemiatrix · 온화한 저피로 비서",
            summary = "스튜디오 · 온화하고 부드러워 오래 듣기 편한 여성",
            voice = "Vindemiatrix",
            style = "A gentle, mild, calming Korean-speaking female assistant. Soft-spoken yet clear, delicate cadence, relaxing to hear during deep work.",
            languageCode = LANGUAGE,
        ),
        GeminiPreset(
            id = "erinome",
            label = "Erinome · 맑고 또렷한 브리핑",
            summary = "스튜디오 · 군더더기 없이 맑고 선명한 여성",
            voice = "Erinome",
            style = "A clear, articulate, graceful Korean-speaking female assistant. Crisp diction, neat and luminous tone, concise and pleasant.",
            languageCode = LANGUAGE,
        ),
        GeminiPreset(
            id = "zephyr",
            label = "Zephyr · 밝고 또렷한 비서",
            summary = "스튜디오 · 맑고 선명한 톤의 깔끔하고 단정한 여성",
            voice = "Zephyr",
            style = "A bright, clear, poised female assistant. Crisp articulation, light and friendly yet concise and professional.",
        ),
        GeminiPreset(
            id = "leda",
            label = "Leda · 상쾌한 비서",
            summary = "스튜디오 · 젊고 경쾌하며 자연스럽고 활기찬 여성",
            voice = "Leda",
            style = "A youthful, crisp, attentive female assistant. Natural conversational pace, light and lively without being overly casual.",
        ),
    )

    val DEFAULT_PRESET: GeminiPreset = PRESETS.first { it.id == "cruz" }

    private val CUSTOM_VOICE_ID_PATTERN = Regex("^(voice|voicekey)_[A-Za-z0-9_-]{4,64}$")

    fun preset(id: String?, custom: List<GeminiPreset> = emptyList()): GeminiPreset =
        custom.firstOrNull { it.id == id } ?: PRESETS.firstOrNull { it.id == id } ?: DEFAULT_PRESET

    /** 사용자가 `POST /v1beta/voices` 로 생성한 커스텀 보이스 ID 형식을 검증한다. */
    fun isValidCustomVoiceId(voiceId: String): Boolean = CUSTOM_VOICE_ID_PATTERN.matches(voiceId.trim())

    /** 사용자가 입력한 커스텀 보이스 ID 로 프리셋을 만든다. 형식이 맞지 않으면 null. */
    fun customPreset(
        voiceId: String,
        label: String? = null,
        defaultDsp: VoiceDspMode = VoiceDspMode.RAW,
        fallbackVoice: String = VOICE,
    ): GeminiPreset? {
        val cleanId = voiceId.trim()
        if (!isValidCustomVoiceId(cleanId)) return null
        val cleanLabel = label?.trim().orEmpty().ifEmpty { cleanId }
        val dspNote = if (defaultDsp == VoiceDspMode.RAW) "원음" else "${defaultDsp.label} 기본 적용"
        return GeminiPreset(
            id = "custom:$cleanId",
            label = "$cleanLabel (커스텀)",
            summary = "사용자 커스텀 보이스 · $cleanId · $dspNote",
            voice = cleanId,
            style = STYLE,
            languageCode = LANGUAGE,
            fallbackVoice = fallbackVoice.ifBlank { VOICE },
            defaultDsp = defaultDsp,
        )
    }

    /** 저장된 커스텀 프리셋 목록(JSON 배열 문자열)을 복원한다. */
    fun parseCustomPresets(raw: String?): List<GeminiPreset> {
        if (raw.isNullOrBlank()) return emptyList()
        val out = ArrayList<GeminiPreset>()
        val seen = HashSet<String>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val voiceId = obj.optString("voice").trim()
                if (!isValidCustomVoiceId(voiceId) || !seen.add(voiceId)) continue
                val label = obj.optString("label").trim().ifEmpty { null }
                val dsp = VoiceDspMode.of(obj.optString("dsp").ifEmpty { null })
                val fallback = obj.optString("fallback").trim().ifEmpty { VOICE }
                customPreset(voiceId, label, dsp, fallback)?.let { out += it }
            }
        }
        return out
    }

    /** 커스텀 프리셋 목록을 SharedPreferences 저장용 JSON 배열 문자열로 직렬화한다. */
    fun serializeCustomPresets(presets: List<GeminiPreset>): String {
        val arr = JSONArray()
        for (p in presets) {
            if (!isValidCustomVoiceId(p.voice)) continue
            val plainLabel = p.label.removeSuffix(" (커스텀)").trim()
            arr.put(
                JSONObject()
                    .put("voice", p.voice)
                    .put("label", plainLabel)
                    .put("dsp", p.defaultDsp.id)
                    .put("fallback", p.fallbackVoice ?: VOICE),
            )
        }
        return arr.toString()
    }

    /** Gemini TTS 샘플링 온도(기본 1.0, 0.0~2.0 범위, 0.1 단위). 낮을수록 음정·억양이 안정되고 높을수록 표현력이 커진다. */
    const val TEMPERATURE_DEFAULT = 1.0f
    const val TEMPERATURE_MIN = 0.0f
    const val TEMPERATURE_MAX = 2.0f
    const val TEMPERATURE_STEP = 0.1f

    fun clampTemperature(value: Float): Float {
        if (value.isNaN() || value.isInfinite()) return TEMPERATURE_DEFAULT
        val clamped = value.coerceIn(TEMPERATURE_MIN, TEMPERATURE_MAX)
        return kotlin.math.round(clamped * 10f) / 10f
    }

    fun formatTemperature(value: Float): String = "%.1f".format(java.util.Locale.US, clampTemperature(value))

    /** 캐시 파일명용 안정 키 문자열(v2: 폴백 오저장 방지 이후 구 캐시 무효화, 모델·온도별 분리). */
    fun cacheKeySeed(
        text: String,
        preset: GeminiPreset,
        model: GeminiModel = GeminiModel.FLASH,
        temperature: Float = TEMPERATURE_DEFAULT,
    ): String {
        val temp = clampTemperature(temperature)
        val tempTag = if (temp == TEMPERATURE_DEFAULT) "" else "|t=${formatTemperature(temp)}"
        return "v2|${model.id}|${preset.languageCode.orEmpty()}|${preset.voice}|${preset.style}$tempTag|$text"
    }

    /** 키는 주소가 아니라 머리글(`x-goog-api-key`)로 보낸다: 주소는 로그나 오류에 찍히기 쉽다. */
    const val ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/models/$MODEL:streamGenerateContent?alt=sse"

    /** 선택한 백엔드([endpoint])와 모델([model])에 맞는 스트리밍 합성 주소를 돌려준다. */
    fun endpoint(endpoint: GeminiEndpoint = GeminiEndpoint.AI_STUDIO, model: GeminiModel = GeminiModel.FLASH): String =
        when (endpoint) {
            GeminiEndpoint.AI_STUDIO -> "https://generativelanguage.googleapis.com/v1beta/models/${model.id}:streamGenerateContent?alt=sse"
            GeminiEndpoint.VERTEX_AI -> "https://aiplatform.googleapis.com/v1/publishers/google/models/${model.id}:streamGenerateContent?alt=sse"
        }

    /** 엔진이 소리의 높이를 알려 주지 않으면 이것(문서의 기본값). */
    const val DEFAULT_RATE = 24_000

    /** 이 길이 이하의 말(미리듣기·보고 알림·일반 답변 대부분)은 나누지 않고 한 번에 요청해 RPD 할당량을 아낀다. */
    const val SINGLE_PIECE_MAX = 260

    /** 긴 답을 나눌 때 한 조각의 최소 길이: 짧은 문장을 넉넉히 묶어 요청 수를 줄인다. */
    private const val MIN_PIECE = 160

    /** 아무리 긴 답도 이보다 많이 나누지 않는다(나머지는 마지막 조각에 붙인다): 일일 요청 한도(RPD)를 아낀다. */
    private const val MAX_PIECES = 3

    fun body(
        text: String,
        preset: GeminiPreset = DEFAULT_PRESET,
        temperature: Float = TEMPERATURE_DEFAULT,
    ): String {
        val voiceConfig = if (preset.isCustomVoice) {
            JSONObject().put("voice", preset.voice)
        } else {
            JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", preset.voice))
        }
        val speechConfig = JSONObject().put("voiceConfig", voiceConfig)
        preset.languageCode?.let { speechConfig.put("languageCode", it) }
        val temp = kotlin.math.round(clampTemperature(temperature).toDouble() * 10.0) / 10.0
        return JSONObject()
            .put("contents", JSONArray().put(JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject()
                    .put("text", text)
                    .put("speechMetadata", JSONObject().put("style", preset.style))))))
            .put("generationConfig", JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put("temperature", temp)
                .put("speechConfig", speechConfig))
            .toString()
    }

    /**
     * 말을 요청 조각으로 나눈다.
     * [SINGLE_PIECE_MAX] 이하는 나누지 않고 한 번에 보내 일일 할당량(RPD) 소모와 조각 간 목소리 튐을 막는다.
     * 그보다 긴 답만 문장 끝(. ? ! … 。) 뒤 공백이나 줄바꿈에서 자르고, [MIN_PIECE] 보다 짧은 조각은 이웃과 묶는다.
     */
    fun pieces(text: String): List<String> {
        val normalized = text.trim().replace(Regex("\\s+"), " ")
        if (normalized.isEmpty()) return emptyList()
        if (normalized.length <= SINGLE_PIECE_MAX) return listOf(normalized)
        val raw = text.trim().split(Regex("(?<=[.?!…。])\\s+|\\s*\\n+\\s*"))
            .map { it.trim().replace(Regex("\\s+"), " ") }
            .filter { it.isNotEmpty() }
        val merged = ArrayList<String>()
        var carry = ""
        for (p in raw) {
            val piece = if (carry.isEmpty()) p else "$carry $p"
            if (piece.length < MIN_PIECE) carry = piece else { merged += piece; carry = "" }
        }
        if (carry.isNotEmpty()) {
            if (merged.isEmpty()) merged += carry else merged[merged.lastIndex] = merged.last() + " " + carry
        }
        if (merged.size > MAX_PIECES) {
            val tail = merged.subList(MAX_PIECES - 1, merged.size).joinToString(" ")
            return merged.take(MAX_PIECES - 1) + tail
        }
        return merged
    }

    /** `audio/L16;codec=pcm;rate=24000` 같은 형식 이름에서 높이를 읽는다. */
    fun rateOf(mime: String?): Int =
        mime?.let { Regex("rate=(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() } ?: DEFAULT_RATE

    /**
     * 새 AudioTrack 재생 직전 유휴 오디오 HAL·블루투스 A2DP·이어폰 노이즈 게이트를 깨우기 위한 비가청 워밍업 PCM(16비트 모노).
     * 완전 0(0x0000) 디지털 무음이나 -60 dBFS 이하 초저레벨은 일부 A2DP 코덱·이어폰 노이즈 게이트가 절전을 풀지 않아
     * 첫 음절을 자르므로, 등청감상 귀에 들리지 않는 저역 75Hz -53 dBFS(±72) 사인파를 양 끝 20ms 코사인 페이드로 감싸 보낸다.
     */
    fun warmUpPcm(rate: Int, durationMs: Int): ByteArray {
        val frames = rate * durationMs / 1_000
        if (frames <= 0) return ByteArray(0)
        val out = ByteArray(frames * 2)
        val amp = 72.0
        val freq = 75.0
        val fade = minOf(rate * 20 / 1_000, frames / 2).coerceAtLeast(1)
        for (i in 0 until frames) {
            val env = when {
                i < fade -> 0.5 - 0.5 * kotlin.math.cos(Math.PI * i / fade)
                i >= frames - fade -> 0.5 - 0.5 * kotlin.math.cos(Math.PI * (frames - 1 - i) / fade)
                else -> 1.0
            }
            val sample = (amp * env * kotlin.math.sin(2.0 * Math.PI * freq * i / rate))
                .toInt().coerceIn(-32768, 32767)
            out[i * 2] = (sample and 0xff).toByte()
            out[i * 2 + 1] = ((sample shr 8) and 0xff).toByte()
        }
        return out
    }

    /**
     * 응답을 읽어 소리 조각마다 [onAudio] 를 부른다(16비트 모노 PCM, 리틀 엔디언, 높이). `alt=sse` 면 `data:` 줄마다 JSON 하나,
     * 아니면 본문 전체가 JSON 배열이나 객체다. 응답에 오류가 실려 오면 [GeminiError].
     */
    fun readAudio(reader: BufferedReader, onAudio: (pcm: ByteArray, rate: Int) -> Unit) {
        val whole = StringBuilder()
        var sse = false
        while (true) {
            val line = reader.readLine() ?: break
            when {
                line.startsWith("data:") -> {
                    sse = true
                    val data = line.substring(5).trim()
                    if (data.isNotEmpty() && data != "[DONE]") chunk(JSONObject(data), onAudio)
                }
                !sse -> whole.append(line).append('\n')
            }
        }
        val rest = whole.toString().trim()
        if (sse || rest.isEmpty()) return
        if (rest.startsWith("[")) JSONArray(rest).let { a -> for (i in 0 until a.length()) chunk(a.getJSONObject(i), onAudio) }
        else chunk(JSONObject(rest), onAudio)
    }

    private fun chunk(obj: JSONObject, onAudio: (ByteArray, Int) -> Unit) {
        obj.optJSONObject("error")?.let { throw GeminiError(it.optInt("code"), brief(it)) }
        val parts = obj.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts") ?: return
        for (i in 0 until parts.length()) {
            val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
            val data = inline.optString("data").takeIf { it.isNotEmpty() } ?: continue
            var bytes = Base64.getDecoder().decode(data)
            var rate = rateOf(inline.optString("mimeType"))
            // WAV 로 올 때(머리글 44바이트): 머리글의 높이를 쓰고 떼어 낸다.
            if (bytes.size > 44 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF") {
                rate = (bytes[24].toInt() and 0xff) or ((bytes[25].toInt() and 0xff) shl 8) or
                    ((bytes[26].toInt() and 0xff) shl 16) or ((bytes[27].toInt() and 0xff) shl 24)
                bytes = bytes.copyOfRange(44, bytes.size)
            }
            if (bytes.isNotEmpty()) onAudio(bytes, rate)
        }
    }

    /** 오류 응답 본문(`{"error": {...}}`)을 짧게: 상태 이름과 설명 앞부분. */
    fun describe(status: Int, body: String?): String {
        val err = runCatching { JSONObject(body.orEmpty()).optJSONObject("error") }.getOrNull()
        return if (err == null) "HTTP $status" else brief(err)
    }

    private fun brief(err: JSONObject): String {
        val state = err.optString("status").ifEmpty { "code ${err.optInt("code")}" }
        val message = err.optString("message").replace(Regex("\\s+"), " ").take(360)
        return if (message.isEmpty()) state else "$state: $message"
    }
}
