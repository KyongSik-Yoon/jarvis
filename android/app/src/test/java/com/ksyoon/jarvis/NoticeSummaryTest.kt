package com.ksyoon.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException

class NoticeSummaryTest {
    @Test
    fun 짧은_평문_응답은_API_호출_없이_바로_사용한다() {
        var called = 0
        val res = NoticeSummary.summarize(
            rawReply = "빌드와 테스트가 모두 통과했습니다.",
            credentials = listOf(GeminiEndpoint.AI_STUDIO to "test-key"),
        ) { _, _, _, _ ->
            called++
            "불리면 안 됨"
        }
        assertEquals(0, called)
        assertEquals(NoticeSummary.Source.DIRECT, res.source)
        assertEquals("빌드와 테스트가 모두 통과했습니다.", res.text)
    }

    @Test
    fun 긴_마크다운_응답은_Gemini_요약을_사용하고_404시_다음_모델로_폴백한다() {
        val attempts = ArrayList<String>()
        val longReply = "## 변경 요약\n" + "- 테스트와 빌드 검증을 마치고 커밋했습니다. ".repeat(6)
        val res = NoticeSummary.summarize(
            rawReply = longReply,
            credentials = listOf(GeminiEndpoint.AI_STUDIO to "k1"),
        ) { _, _, model, _ ->
            attempts += model
            if (model == NoticeSummary.MODELS.first()) throw GeminiError(404, "NOT_FOUND")
            "변경 사항을 검증하고 커밋을 마쳤습니다."
        }
        assertEquals(NoticeSummary.MODELS, attempts)
        assertEquals(NoticeSummary.Source.GEMINI, res.source)
        assertEquals("gemini-2.5-flash-lite", res.model)
        assertEquals("변경 사항을 검증하고 커밋을 마쳤습니다.", res.text)
    }

    @Test
    fun 키_한도_오류시_다음_키로_전환한다() {
        val usedKeys = ArrayList<String>()
        val longReply = "작업 보고: ".repeat(20)
        val res = NoticeSummary.summarize(
            rawReply = longReply,
            credentials = listOf(GeminiEndpoint.AI_STUDIO to "k1", GeminiEndpoint.VERTEX_AI to "k2"),
        ) { key, _, _, _ ->
            usedKeys += key
            if (key == "k1") throw GeminiError(429, "RESOURCE_EXHAUSTED")
            "두 번째 키로 요약을 마쳤습니다."
        }
        assertEquals(listOf("k1", "k2"), usedKeys)
        assertEquals(NoticeSummary.Source.GEMINI, res.source)
        assertEquals("두 번째 키로 요약을 마쳤습니다.", res.text)
    }

    @Test
    fun 키가_없거나_타임아웃이면_온디바이스_발췌로_폴백한다() {
        val longReply = "화면 자동 꺼짐 방지 기능을 적용했습니다. 전체 단위 테스트와 릴리즈 APK 빌드까지 모두 통과했습니다. " +
            "자세한 변경 파일 목록과 세부 구현 설명, 그리고 각 창별 플래그 해제 시점에 대한 추가 안내가 아래에 계속 이어집니다."

        val noKey = NoticeSummary.summarize(longReply, emptyList())
        assertEquals(NoticeSummary.Source.FALLBACK, noKey.source)
        assertEquals("화면 자동 꺼짐 방지 기능을 적용했습니다. 전체 단위 테스트와 릴리즈 APK 빌드까지 모두 통과했습니다.", noKey.text)

        val timeout = NoticeSummary.summarize(
            longReply,
            listOf(GeminiEndpoint.AI_STUDIO to "k1"),
        ) { _, _, _, _ -> throw SocketTimeoutException("read timed out") }
        assertEquals(NoticeSummary.Source.FALLBACK, timeout.source)
        assertTrue(timeout.text!!.length <= NoticeSummary.FALLBACK_MAX_CHARS + 10)
    }

    @Test
    fun 코드블록만_있는_응답은_온디바이스_발췌에서_무의미한_문구를_버린다() {
        assertNull(NoticeSummary.fallbackExcerpt("```kotlin\nfun main() {}\n```"))
    }

    @Test
    fun Gemini_응답_파싱은_thought_파트를_제외하고_마크다운을_정리한다() {
        val json = """
            {
              "candidates": [{
                "content": {
                  "parts": [
                    { "thought": true, "text": "내부 생각 과정입니다." },
                    { "text": "**빌드**와 테스트를 모두 통과하고 커밋을 마쳤습니다." }
                  ]
                }
              }]
            }
        """.trimIndent()
        assertEquals("빌드와 테스트를 모두 통과하고 커밋을 마쳤습니다.", NoticeSummary.parseResponse(json))
    }

    @Test
    fun AI_Studio와_Vertex_AI_엔드포인트_주소가_올바르다() {
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent",
            NoticeSummary.endpoint(GeminiEndpoint.AI_STUDIO, "gemini-3.5-flash-lite"),
        )
        assertEquals(
            "https://aiplatform.googleapis.com/v1/publishers/google/models/gemini-3.5-flash-lite:generateContent",
            NoticeSummary.endpoint(GeminiEndpoint.VERTEX_AI, "gemini-3.5-flash-lite"),
        )
    }

    @Test
    fun 매우_긴_입력은_앞부분과_뒷부분을_모두_남겨_자른다() {
        val raw = "머리말_START_" + "중간내용".repeat(900) + "_결론_END"
        val trimmed = NoticeSummary.trimInput(raw)
        assertTrue(trimmed.startsWith("머리말_START_"))
        assertTrue(trimmed.endsWith("_결론_END"))
        assertTrue(trimmed.contains("\n...\n"))
    }
}
