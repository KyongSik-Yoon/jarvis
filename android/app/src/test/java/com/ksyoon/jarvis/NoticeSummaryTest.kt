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

    @Test
    fun 원문이_질문으로_끝나는데_Gemini가_평서문으로_바꾸면_원문_질문을_덧붙여_보존한다() {
        val rawReply = buildString {
            append("## clara-apm-dispatcher 전수 조사 요약\n")
            append("- 호출 경로와 예외 처리 12건을 점검했습니다.\n")
            append("- 1단계 검증 대상 목록을 표로 정리해 두었습니다.\n\n")
            append("1단계 검증 착수를 진행할까요?")
        }
        val res = NoticeSummary.summarize(
            rawReply = rawReply,
            credentials = listOf(GeminiEndpoint.AI_STUDIO to "k1"),
        ) { _, _, _, _ ->
            "전수 조사가 끝나는 대로 결과를 정리해 드릴게요"
        }
        assertEquals(NoticeSummary.Source.GEMINI, res.source)
        assertEquals("원문 질문 보강", res.note)
        assertEquals(
            "전수 조사가 끝나는 대로 결과를 정리해 드릴게요. 1단계 검증 착수를 진행할까요?",
            res.text,
        )
        assertTrue(TurnPolicy.looksLikeQuestion(res.text!!))
        assertTrue(res.text!!.length <= NoticeSummary.SUMMARY_MAX_CHARS)
    }

    @Test
    fun Gemini_요약이_이미_질문으로_끝나면_원문_질문을_중복해_붙이지_않는다() {
        val rawReply = "## 변경 내역\n" +
            "- 보고 요약 프롬프트와 질문 보존 안전장치를 구현하고 단위 테스트를 모두 추가했습니다.\n" +
            "- 릴리즈 APK 빌드와 전체 검증을 마쳤습니다.\n\n" +
            "커밋하고 origin/main에 푸시할까요?"
        val res = NoticeSummary.summarize(
            rawReply = rawReply,
            credentials = listOf(GeminiEndpoint.AI_STUDIO to "k1"),
        ) { _, _, _, _ ->
            "테스트와 릴리즈 빌드를 마쳤습니다. 커밋하고 푸시할까요?"
        }
        assertEquals(NoticeSummary.Source.GEMINI, res.source)
        assertNull(res.note)
        assertEquals("테스트와 릴리즈 빌드를 마쳤습니다. 커밋하고 푸시할까요?", res.text)
    }

    @Test
    fun 긴_평서문_요약에_원문_질문을_덧붙이면_상한을_넘기므로_첫_문장만_남기거나_원문_질문으로_대체한다() {
        val rawReply = "긴 조사 보고서 내용입니다. ".repeat(10) + "1단계 검증 착수를 진행할까요?"

        // 두 문장 요약이 길면 첫 문장 + 원문 질문으로 줄인다.
        val twoSentenceSummary = "전수 조사 대상 12개 모듈의 의존성과 호출 경로를 모두 확인했습니다. " +
            "세부 항목별 리스크와 단계별 검증 계획 문서까지 정리해 두었으니 편하실 때 살펴보시면 됩니다."
        val trimmed = NoticeSummary.ensureTrailingQuestion(twoSentenceSummary, rawReply)!!
        assertTrue(trimmed.endsWith("1단계 검증 착수를 진행할까요?"))
        assertTrue(trimmed.startsWith("전수 조사 대상 12개 모듈의"))
        assertTrue(trimmed.length <= NoticeSummary.SUMMARY_MAX_CHARS)

        // 단일 문장 자체가 너무 길어 원문 질문을 못 붙이면 원문 마지막 질문으로 대체한다.
        val giantSingleSentence = "가".repeat(132)
        val replaced = NoticeSummary.ensureTrailingQuestion(giantSingleSentence, rawReply)!!
        assertEquals("1단계 검증 착수를 진행할까요?", replaced)
        assertTrue(replaced.length <= NoticeSummary.SUMMARY_MAX_CHARS)
    }

    @Test
    fun 온디바이스_발췌_폴백에서도_긴_원문_끝의_질문을_놓치지_않는다() {
        val longReply = "전수 조사 결과를 모두 정리했습니다. ".repeat(30) + "\n\n1단계 검증 착수를 진행할까요?"
        val res = NoticeSummary.summarize(longReply, emptyList())
        assertEquals(NoticeSummary.Source.FALLBACK, res.source)
        assertTrue(res.text!!.endsWith("1단계 검증 착수를 진행할까요?"))
        assertTrue(TurnPolicy.looksLikeQuestion(res.text!!))
        assertTrue(res.text!!.length <= NoticeSummary.SUMMARY_MAX_CHARS)
    }

    @Test
    fun 요청_프롬프트는_원문_끝_질문_유무에_따라_질문_보존과_평서문_유지_지침을_분리한다() {
        val questionRaw = "## 조사 완료\n- 항목 3건 확인\n\n1단계 검증 착수를 진행할까요?"
        val questionBody = NoticeSummary.requestBody(questionRaw)
        assertTrue(questionBody.contains("절대 평서문으로 바꾸지 말고"))
        assertTrue(questionBody.contains("1단계 검증 착수를 진행할까요?"))
        assertTrue(questionBody.contains("이 응답은 사용자에게 묻는 질문"))
        assertTrue(!questionBody.contains("이 응답은 질문이 아닌 완료·안내 보고입니다"))

        val statementRaw = "## MR 4 생성 완료\n- 테스트와 빌드를 통과했습니다.\n\n!1273 확인·머지 후 말씀해 주시면 MR 5(후속 정리)로 이어서 진행하겠습니다."
        val statementBody = NoticeSummary.requestBody(statementRaw)
        assertTrue(statementBody.contains("중간 안내, 질문 등일 수 있습니다"))
        assertTrue(statementBody.contains("과장해 바꾸지 마세요"))
        assertTrue(statementBody.contains("이 응답은 질문이 아닌 완료·안내 보고입니다"))
        assertTrue(statementBody.contains("조건부 안내나 다음 단계 예고는 질문이 아니므로 평서문 그대로 요약하세요"))
        assertTrue(!statementBody.contains("절대 평서문으로 바꾸지 말고"))
        assertTrue(!statementBody.contains("이 응답은 사용자에게 묻는 질문"))
    }

    @Test
    fun 다음_단계_예고처럼_질문이_아닌_원문을_Gemini가_질문형으로_바꾸면_평서문_폴백으로_대체한다() {
        val rawReply = "## MR 4 (!1273) 작업 완료\n" +
            "- 핵심 로직 수정과 단위 테스트 검증을 마치고 MR을 올렸습니다.\n\n" +
            "!1273 확인·머지 후 말씀해 주시면 MR 5(후속 정리)로 이어서 진행하겠습니다."
        val res = NoticeSummary.summarize(
            rawReply = rawReply,
            credentials = listOf(GeminiEndpoint.AI_STUDIO to "k1"),
        ) { _, _, _, _ ->
            "1273 확인과 머지 후 MR 5로 이어서 진행할까요?"
        }
        assertEquals(NoticeSummary.Source.FALLBACK, res.source)
        assertEquals("비질문 원문에 질문형 요약 대체", res.note)
        assertTrue(!res.text.isNullOrBlank())
        assertTrue(!TurnPolicy.looksLikeQuestion(res.text!!))
    }

    @Test
    fun 앞부분에_수사적_질문이_있고_평서문으로_끝나는_원문을_모델이_질문으로_오변환해도_평서문_결론으로_복구한다() {
        val rawReply = "왜 이 구간에서 캐시 미스가 반복해서 발생했을까요? " +
            "조사 결과를 정리해 두었습니다. ".repeat(10) +
            "!1273 확인·머지 후 말씀해 주시면 MR 5로 이어서 진행하겠습니다."
        val res = NoticeSummary.summarize(
            rawReply = rawReply,
            credentials = listOf(GeminiEndpoint.AI_STUDIO to "k1"),
        ) { _, _, _, _ ->
            "1273 확인 후 MR 5로 진행할까요?"
        }
        assertEquals(NoticeSummary.Source.FALLBACK, res.source)
        assertTrue(!res.text.isNullOrBlank())
        assertTrue(!TurnPolicy.looksLikeQuestion(res.text!!))
    }

    @Test
    fun twin_메타데이터나_부연_문장이_뒤에_붙은_질문_원문도_질문_보존_경로로_요약한다() {
        val twinRaw = "## 성능 분석 완료\n" +
            "- Namespace·Cluster 조회 시 NATS KV 순차 왕복이 늘어날 수 있습니다.\n" +
            "- ProfileStore Step 3 중복 스캔도 제거할 수 있습니다.\n\n" +
            "이 두 가지까지 이번 `!1285`에 이어서 반영할까요?\n\n" +
            "`[conversation_id=c_f57f1b46f4e5cf38 | model=4 Neon | device=sam-p14s]`"
        assertTrue(NoticeSummary.requestBody(twinRaw).contains("절대 평서문으로 바꾸지 말고"))
        val twinRes = NoticeSummary.summarize(
            rawReply = twinRaw,
            credentials = listOf(GeminiEndpoint.VERTEX_AI to "k1"),
        ) { _, _, _, _ ->
            "NATS KV 호출 최적화와 ProfileStore 중복 스캔 제거가 가능합니다."
        }
        assertEquals(NoticeSummary.Source.GEMINI, twinRes.source)
        assertEquals("원문 질문 보강", twinRes.note)
        assertTrue(TurnPolicy.looksLikeQuestion(twinRes.text!!))

        val trailingNoteRaw = "## 조사 결과\n" +
            "- aries 에이전트가 직접 에러 레코드를 보내며 가짜 에이전트만 누락돼 있었습니다.\n\n" +
            "이 바뀐 계획으로 워커 수정을 새 브랜치에서 시작할까요? 내용은 워커 수정, 가짜 에이전트 수정, 그 뒤 1284 닫기입니다."
        assertTrue(NoticeSummary.requestBody(trailingNoteRaw).contains("절대 평서문으로 바꾸지 말고"))
        val noteRes = NoticeSummary.summarize(
            rawReply = trailingNoteRaw,
            credentials = listOf(GeminiEndpoint.VERTEX_AI to "k1"),
        ) { _, _, _, _ ->
            "워커 수정과 가짜 에이전트 수정 뒤 1284를 닫는 계획입니다."
        }
        assertEquals(NoticeSummary.Source.GEMINI, noteRes.source)
        assertEquals("원문 질문 보강", noteRes.note)
        assertTrue(TurnPolicy.looksLikeQuestion(noteRes.text!!))

        assertEquals(5_000, NoticeSummary.READ_MS)
    }

    @Test
    fun BLOCKED_긴_질문은_요약하고_선택지가_빠지면_보강하며_폴백에서도_이하_생략_없이_질문과_선택지를_보존한다() {
        // 110자 이내 짧은 BLOCKED 질문+선택지는 API 호출 없이 바로 사용
        var called = 0
        val shortBlocked = "어느 방식으로 진행할까요? 선택지는 1번 테일넷 전용, 2번 전체 공개입니다."
        val directRes = NoticeSummary.summarize(
            rawReply = shortBlocked,
            credentials = listOf(GeminiEndpoint.AI_STUDIO to "k1"),
            isBlocked = true,
        ) { _, _, _, _ ->
            called++
            "불리면 안 됨"
        }
        assertEquals(0, called)
        assertEquals(NoticeSummary.Source.DIRECT, directRes.source)
        assertEquals(shortBlocked, directRes.text)

        // 긴 BLOCKED 질문은 BLOCKED 전용 프롬프트로 요약하고, 모델이 선택지를 빠뜨리면 원문 선택지를 보강한다.
        val longBlocked = "현재 저장소의 CI 캐시가 3일 만에 43GB가 쌓여서 디스크가 가득 찼습니다. " +
            "크론탭은 일요일마다 정상 동작하지만 그 사이에 빌드 산출물이 누적되고 있습니다. " +
            "이 문제를 어떤 방향으로 해결할까요? 선택지는 1번 크론 주기 단축, 2번 캐시 대상 축소입니다."
        assertTrue(NoticeSummary.requestBody(longBlocked, isBlocked = true).contains("선택지 라벨"))

        val reinforced = NoticeSummary.summarize(
            rawReply = longBlocked,
            credentials = listOf(GeminiEndpoint.AI_STUDIO to "k1"),
            isBlocked = true,
        ) { _, _, _, _ ->
            "디스크가 가득 찼는데 어떤 방향으로 해결할까요?"
        }
        assertEquals(NoticeSummary.Source.GEMINI, reinforced.source)
        assertEquals("선택지 보강", reinforced.note)
        assertTrue(reinforced.text!!.contains("1번 크론 주기 단축"))
        assertTrue(reinforced.text!!.contains("2번 캐시 대상 축소"))
        assertTrue(reinforced.text!!.length <= NoticeSummary.SUMMARY_MAX_CHARS)

        // 키가 없거나 실패해도 온디바이스 폴백이 "이하 생략" 없이 끝 질문과 선택지를 보존한다.
        val fallback = NoticeSummary.summarize(longBlocked, emptyList(), isBlocked = true)
        assertEquals(NoticeSummary.Source.FALLBACK, fallback.source)
        assertTrue(!fallback.text!!.contains("이하 생략"))
        assertTrue(fallback.text!!.contains("어떤 방향으로 해결할까요?"))
        assertTrue(fallback.text!!.contains("1번 크론 주기 단축"))
        assertTrue(fallback.text!!.contains("2번 캐시 대상 축소"))
        assertTrue(fallback.text!!.length <= NoticeSummary.SUMMARY_MAX_CHARS)
    }
}
