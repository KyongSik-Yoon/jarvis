package com.ksyoon.jarvis

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedReader
import java.io.StringReader
import java.util.Base64

class GeminiTtsTest {
    private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    private fun audioEvent(bytes: ByteArray, mime: String = "audio/L16;codec=pcm;rate=24000") =
        """{"candidates":[{"content":{"role":"model","parts":[{"inlineData":{"mimeType":"$mime","data":"${b64(bytes)}"}}]}}]}"""

    private fun read(body: String): List<Pair<ByteArray, Int>> {
        val got = ArrayList<Pair<ByteArray, Int>>()
        GeminiTts.readAudio(BufferedReader(StringReader(body))) { pcm, rate -> got += pcm to rate }
        return got
    }

    @Test
    fun theRequestCarriesTheChosenVoiceAndTheButlerStyleOnTheTextPart() {
        val body = JSONObject(GeminiTts.body("빌드는 끝났습니다, 보스."))
        val part = body.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0)
        // 지시는 글에 섞지 않는다: 글은 읽을 말 그대로.
        assertEquals("빌드는 끝났습니다, 보스.", part.getString("text"))
        assertEquals(GeminiTts.STYLE, part.getJSONObject("speechMetadata").getString("style"))
        val config = body.getJSONObject("generationConfig")
        assertEquals("AUDIO", config.getJSONArray("responseModalities").getString(0))
        assertEquals("Cruz", config.getJSONObject("speechConfig").getJSONObject("voiceConfig")
            .getJSONObject("prebuiltVoiceConfig").getString("voiceName"))
    }

    @Test
    fun 선택한_프리셋의_목소리와_말투가_요청에_실린다() {
        assertEquals(10, GeminiTts.PRESETS.size)
        assertEquals(GeminiTts.PRESETS.size, GeminiTts.PRESETS.map { it.id }.toSet().size)
        assertEquals("cruz", GeminiTts.preset(null).id)
        assertEquals("cruz", GeminiTts.preset("unknown").id)
        assertEquals("ko-kr-storyteller-4", GeminiTts.preset("storyteller4").voice)
        assertEquals("ko-kr-concierge-4", GeminiTts.preset("concierge4").voice)
        assertEquals("ko-kr-storyteller-7", GeminiTts.preset("storyteller7").voice)
        assertEquals("Sulafat", GeminiTts.preset("sulafat").voice)
        assertEquals("Vindemiatrix", GeminiTts.preset("vindemiatrix").voice)
        assertEquals("Erinome", GeminiTts.preset("erinome").voice)

        for (p in GeminiTts.PRESETS) {
            assertFalse("공개 기본 프리셋에는 개인 커스텀 보이스 ID 가 없어야 한다", p.isCustomVoice)
            val body = JSONObject(GeminiTts.body("테스트입니다.", p))
            val part = body.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0)
            assertEquals(p.style, part.getJSONObject("speechMetadata").getString("style"))
            val speechConfig = body.getJSONObject("generationConfig").getJSONObject("speechConfig")
            val voiceConfig = speechConfig.getJSONObject("voiceConfig")
            assertEquals(p.voice, voiceConfig.getJSONObject("prebuiltVoiceConfig").getString("voiceName"))
            assertFalse(voiceConfig.has("voice"))
            if (p.languageCode != null) {
                assertEquals(p.languageCode, speechConfig.getString("languageCode"))
            } else {
                assertFalse(speechConfig.has("languageCode"))
            }
            // 한국어 발화에 외국인 억양·영어 전환을 유발하는 국적/억양 지시는 넣지 않는다.
            assertFalse(p.style.contains("British", ignoreCase = true))
            assertFalse(p.style.contains("accent", ignoreCase = true))
        }
    }

    @Test
    fun 사용자_커스텀_보이스_ID를_검증하고_요청_본문과_직렬화에_반영한다() {
        assertTrue(GeminiTts.isValidCustomVoiceId("voice_demo123456"))
        assertTrue(GeminiTts.isValidCustomVoiceId("voicekey_demo_01"))
        assertFalse(GeminiTts.isValidCustomVoiceId("Cruz"))
        assertFalse(GeminiTts.isValidCustomVoiceId("voice_"))
        assertFalse(GeminiTts.isValidCustomVoiceId("voice_has space"))
        assertEquals(null, GeminiTts.customPreset("invalid-id", "테스트"))

        val custom = GeminiTts.customPreset("voice_demo123456", "내 비서", VoiceDspMode.JARVIS)!!
        assertTrue(custom.isCustomVoice)
        assertEquals("custom:voice_demo123456", custom.id)
        assertEquals("내 비서 (커스텀)", custom.label)
        assertEquals(VoiceDspMode.JARVIS, custom.defaultDsp)
        assertEquals("Cruz", custom.fallbackVoice)
        assertEquals(custom, GeminiTts.preset(custom.id, listOf(custom)))

        val body = JSONObject(GeminiTts.body("테스트입니다.", custom))
        val voiceConfig = body.getJSONObject("generationConfig").getJSONObject("speechConfig").getJSONObject("voiceConfig")
        assertEquals("voice_demo123456", voiceConfig.getString("voice"))
        assertFalse(voiceConfig.has("prebuiltVoiceConfig"))

        val roundTrip = GeminiTts.parseCustomPresets(GeminiTts.serializeCustomPresets(listOf(custom)))
        assertEquals(listOf(custom), roundTrip)

        // v2 캐시 시드는 커스텀 보이스와 기본 보이스를 명확히 구분하며 구버전(v1) 오염 캐시를 자동 무효화한다.
        val customSeed = GeminiTts.cacheKeySeed("네, 보스.", custom)
        val cruzSeed = GeminiTts.cacheKeySeed("네, 보스.", GeminiTts.DEFAULT_PRESET)
        assertTrue(customSeed.startsWith("v2|"))
        assertFalse(customSeed == cruzSeed)
    }

    @Test
    fun theKeyNeverGoesInTheAddress() {
        assertTrue(GeminiTts.ENDPOINT.startsWith("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash-tts:"))
        assertTrue(GeminiTts.ENDPOINT.endsWith(":streamGenerateContent?alt=sse"))
        assertFalse(GeminiTts.ENDPOINT.contains("key="))
    }

    @Test
    fun 백엔드와_모델_조합별_엔드포인트와_캐시_키를_정확히_생성한다() {
        val aiStudioFlash = GeminiTts.endpoint(GeminiEndpoint.AI_STUDIO, GeminiModel.FLASH)
        assertEquals(GeminiTts.ENDPOINT, aiStudioFlash)

        val vertexFlash = GeminiTts.endpoint(GeminiEndpoint.VERTEX_AI, GeminiModel.FLASH)
        assertEquals(
            "https://aiplatform.googleapis.com/v1/publishers/google/models/gemini-3.8-flash-tts:streamGenerateContent?alt=sse",
            vertexFlash,
        )
        assertFalse(vertexFlash.contains("key="))

        val vertexLite = GeminiTts.endpoint(GeminiEndpoint.VERTEX_AI, GeminiModel.FLASH_LITE)
        assertEquals(
            "https://aiplatform.googleapis.com/v1/publishers/google/models/gemini-3.8-flash-lite-tts:streamGenerateContent?alt=sse",
            vertexLite,
        )

        assertEquals(GeminiEndpoint.AI_STUDIO, GeminiEndpoint.of(null))
        assertEquals(GeminiEndpoint.AI_STUDIO, GeminiEndpoint.of("unknown"))
        assertEquals(GeminiEndpoint.VERTEX_AI, GeminiEndpoint.of("vertex"))

        assertEquals(GeminiModel.FLASH, GeminiModel.of(null))
        assertEquals(GeminiModel.FLASH, GeminiModel.of("unknown"))
        assertEquals(GeminiModel.FLASH_LITE, GeminiModel.of("gemini-3.8-flash-lite-tts"))

        val flashSeed = GeminiTts.cacheKeySeed("네, 보스.", GeminiTts.DEFAULT_PRESET, GeminiModel.FLASH)
        val liteSeed = GeminiTts.cacheKeySeed("네, 보스.", GeminiTts.DEFAULT_PRESET, GeminiModel.FLASH_LITE)
        assertTrue(flashSeed.startsWith("v2|gemini-3.8-flash-tts|"))
        assertTrue(liteSeed.startsWith("v2|gemini-3.8-flash-lite-tts|"))
        assertFalse(flashSeed == liteSeed)
    }

    @Test
    fun 온도_설정은_기본값_1_0을_유지하고_요청_본문과_캐시_키에_정확히_반영된다() {
        assertEquals(1.0f, GeminiTts.TEMPERATURE_DEFAULT)
        assertEquals(0.0f, GeminiTts.clampTemperature(-0.5f))
        assertEquals(2.0f, GeminiTts.clampTemperature(3.5f))
        assertEquals(0.3f, GeminiTts.clampTemperature(0.34f))
        assertEquals(1.0f, GeminiTts.clampTemperature(Float.NaN))
        assertEquals("0.3", GeminiTts.formatTemperature(0.3f))
        assertEquals("1.0", GeminiTts.formatTemperature(1.0f))

        val defaultBody = JSONObject(GeminiTts.body("테스트입니다."))
        assertEquals(1.0, defaultBody.getJSONObject("generationConfig").getDouble("temperature"), 0.0001)

        val lowBody = JSONObject(GeminiTts.body("테스트입니다.", GeminiTts.DEFAULT_PRESET, 0.3f))
        assertEquals(0.3, lowBody.getJSONObject("generationConfig").getDouble("temperature"), 0.0001)

        // 기본 온도(1.0)는 기존 v2 캐시 키를 유지하고, 비기본 온도는 별도 캐시 키로 분리된다.
        val defaultSeed = GeminiTts.cacheKeySeed("네, 보스.", GeminiTts.DEFAULT_PRESET, GeminiModel.FLASH, 1.0f)
        val lowSeed = GeminiTts.cacheKeySeed("네, 보스.", GeminiTts.DEFAULT_PRESET, GeminiModel.FLASH, 0.3f)
        val highSeed = GeminiTts.cacheKeySeed("네, 보스.", GeminiTts.DEFAULT_PRESET, GeminiModel.FLASH, 1.4f)
        assertFalse(defaultSeed.contains("|t="))
        assertTrue(lowSeed.contains("|t=0.3|"))
        assertTrue(highSeed.contains("|t=1.4|"))
        assertFalse(defaultSeed == lowSeed)
        assertFalse(lowSeed == highSeed)
    }

    @Test
    fun 이백육십자_이하_일반_답변은_한_조각으로_묶어_할당량을_아낀다() {
        assertEquals(
            listOf("빌드는 끝났습니다, 보스. 테스트 이백열두 개가 모두 통과했습니다."),
            GeminiTts.pieces("빌드는 끝났습니다, 보스. 테스트 이백열두 개가 모두 통과했습니다."),
        )
        val medium = (1..7).joinToString(" ") { "문장 ${it}번 작업 결과를 정리해서 말씀드립니다." }
        assertTrue(medium.length in 150..GeminiTts.SINGLE_PIECE_MAX)
        assertEquals(listOf(medium), GeminiTts.pieces(medium))
        assertEquals(
            listOf("그런 브랜치는 없습니다. 브랜치 이름을 다 불러 드릴까요?"),
            GeminiTts.pieces("그런 브랜치는 없습니다.\n브랜치 이름을 다 불러 드릴까요?"),
        )
        assertEquals(listOf("취소했습니다."), GeminiTts.pieces("취소했습니다."))
        assertEquals(emptyList<String>(), GeminiTts.pieces("   "))
    }

    @Test
    fun 긴_답은_문장_단위로_묶어_최대_세_조각까지만_나눈다() {
        val text = (1..24).joinToString(" ") { "문장 번호 ${it}번의 작업 결과를 정리해서 말씀드립니다." }
        assertTrue(text.length > 500)
        val pieces = GeminiTts.pieces(text)
        assertEquals(3, pieces.size)
        assertEquals(text, pieces.joinToString(" "))
    }

    @Test
    fun 오류_유형별로_일일_할당량과_키_전환_대상을_정확히_판별한다() {
        val daily = GeminiError(429, "RESOURCE_EXHAUSTED: Quota exceeded for metric: generate_requests_per_model_per_day, limit: 100")
        assertTrue(daily.isQuota)
        assertTrue(daily.isDailyQuota)
        assertTrue(daily.isKeyFailure)

        val rpm = GeminiError(429, "RESOURCE_EXHAUSTED: Requests per minute exceeded")
        assertTrue(rpm.isQuota)
        assertFalse(rpm.isDailyQuota)
        assertTrue(rpm.isKeyFailure)

        val forbidden = GeminiError(403, "PERMISSION_DENIED")
        assertFalse(forbidden.isQuota)
        assertTrue(forbidden.isKeyFailure)

        val server = GeminiError(503, "UNAVAILABLE")
        assertFalse(server.isKeyFailure)
    }

    @Test
    fun 워밍업_리드인은_비가청_비영_파형과_무클릭_경계를_만든다() {
        val pcm = GeminiTts.warmUpPcm(rate = 24_000, durationMs = 500)
        assertEquals(24_000 * 500 / 1_000 * 2, pcm.size)
        val samples = ShortArray(pcm.size / 2) { i ->
            ((pcm[i * 2].toInt() and 0xff) or (pcm[i * 2 + 1].toInt() shl 8)).toShort()
        }
        // 양 끝은 0 으로 시작·종료해 팝/클릭 노이즈가 없어야 한다.
        assertEquals(0, samples.first().toInt())
        assertEquals(0, samples.last().toInt())
        // 완전 0 무음이 아니면서(노이즈 게이트/A2DP 깨우기), 비가청 저역(-50 dBFS 이하) 진폭을 유지한다.
        val peak = samples.maxOf { kotlin.math.abs(it.toInt()) }
        assertTrue("워밍업 파형이 노이즈 게이트를 깨울 유효 범위에 있어야 한다: peak=$peak", peak in 50..100)
        assertEquals(0, GeminiTts.warmUpPcm(24_000, 0).size)
    }

    @Test
    fun theSampleRateComesFromTheMimeType() {
        assertEquals(24_000, GeminiTts.rateOf("audio/L16;codec=pcm;rate=24000"))
        assertEquals(16_000, GeminiTts.rateOf("audio/L16;rate=16000"))
        assertEquals(GeminiTts.DEFAULT_RATE, GeminiTts.rateOf("audio/L16"))
        assertEquals(GeminiTts.DEFAULT_RATE, GeminiTts.rateOf(null))
    }

    @Test
    fun streamedAudioArrivesInOrder() {
        val a = byteArrayOf(1, 2, 3, 4)
        val b = byteArrayOf(5, 6)
        val body = "data: ${audioEvent(a)}\r\n\r\ndata: ${audioEvent(b)}\r\n\r\n" +
            // 마지막 사건에는 소리 없이 끝맺음과 사용량만 온다.
            """data: {"candidates":[{"finishReason":"STOP"}],"usageMetadata":{"totalTokenCount":42}}""" + "\r\n\r\n"
        val got = read(body)
        assertEquals(2, got.size)
        assertArrayEquals(a, got[0].first)
        assertArrayEquals(b, got[1].first)
        assertEquals(24_000, got[0].second)
    }

    @Test
    fun aWavHeaderIsStrippedAndItsRateUsed() {
        val wav = Earcons.wav(ShortArray(5) { (it * 300).toShort() }, rate = 16_000)
        val got = read("data: ${audioEvent(wav, mime = "audio/wav")}\n\n")
        assertEquals(16_000, got.single().second)
        assertEquals(wav.size - 44, got.single().first.size)
    }

    @Test
    fun aPlainJsonBodyIsReadToo() {
        val a = byteArrayOf(7, 8)
        val got = read("[${audioEvent(a)}]")
        assertArrayEquals(a, got.single().first)
    }

    @Test
    fun anErrorInTheStreamBecomesAGeminiError() {
        try {
            read("""data: {"error":{"code":429,"message":"Resource has been exhausted (e.g. check quota).","status":"RESOURCE_EXHAUSTED"}}""" + "\n\n")
            fail("오류가 지나갔다")
        } catch (e: GeminiError) {
            assertEquals(429, e.status)
            assertTrue(e.brief, e.brief.startsWith("RESOURCE_EXHAUSTED: Resource has been exhausted"))
        }
    }

    @Test
    fun anErrorResponseIsDescribedBriefly() {
        val body = """{"error":{"code":400,"message":"API key not valid. Please pass a valid API key.","status":"INVALID_ARGUMENT"}}"""
        assertEquals("INVALID_ARGUMENT: API key not valid. Please pass a valid API key.", GeminiTts.describe(400, body))
        assertEquals("HTTP 502", GeminiTts.describe(502, "<html>bad gateway</html>"))
        assertEquals("HTTP 500", GeminiTts.describe(500, null))
    }
}
