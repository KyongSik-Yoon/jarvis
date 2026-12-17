package com.ksyoon.jarvis

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 보고 모드에서 다른 세션의 응답이 도착했을 때 마지막 응답을 귀로 듣기 좋은 1~2문장으로 요약한다.
 * - 아주 짧은 평문 응답은 API 호출 없이 바로 사용한다.
 * - 그 외에는 Gemini Flash Lite 로 요약하고, 키 미설정·타임아웃·오류 시 온디바이스 발췌로 폴백한다.
 */
object NoticeSummary {
    /** 1순위 최신 Flash Lite 모델, 프로젝트/엔드포인트 미지원(404) 시 2순위로 폴백한다. */
    val MODELS: List<String> = listOf("gemini-3.5-flash-lite", "gemini-2.5-flash-lite")

    const val SUMMARY_MAX_CHARS = 140
    const val FALLBACK_MAX_CHARS = 100
    const val DIRECT_MAX_CHARS = 65
    const val BLOCKED_DIRECT_MAX_CHARS = 110

    private const val INPUT_MAX_CHARS = 2_400
    private const val CONNECT_MS = 2_500
    internal const val READ_MS = 5_000

    private val SENTENCE_SPLIT = Regex("(?<=[.?!…。])\\s+")
    private val OPTIONS_MARKER = Regex("""(?:^|\s)(선택지는\s+.+)$""")

    enum class Source { DIRECT, GEMINI, FALLBACK }

    data class Result(val text: String?, val source: Source, val model: String? = null, val note: String? = null)

    fun endpoint(endpoint: GeminiEndpoint, model: String = MODELS.first()): String = when (endpoint) {
        GeminiEndpoint.AI_STUDIO -> "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
        GeminiEndpoint.VERTEX_AI -> "https://aiplatform.googleapis.com/v1/publishers/google/models/$model:generateContent"
    }

    /**
     * 이미 짧고 기호 치환(코드 생략·링크)이 없는 평문 응답이면 네트워크 호출 없이 그대로 돌려준다.
     * 요약이 필요하면 null.
     */
    fun shortDirectSummary(rawReply: String, isBlocked: Boolean = false): String? {
        val limit = if (isBlocked) BLOCKED_DIRECT_MAX_CHARS else DIRECT_MAX_CHARS
        val cleaned = Speakable.clean(rawReply, maxChars = limit + 10)
        if (cleaned.isBlank() || cleaned.length > limit) return null
        if (cleaned.contains("코드 생략") || cleaned.contains("링크") || cleaned.contains("이하 생략")) return null
        return cleaned
    }

    /**
     * Gemini 호출이 불가능하거나 실패했을 때 쓰는 온디바이스 발췌.
     * 마크다운·코드 블록을 제거한 뒤 앞 1~2문장을 [FALLBACK_MAX_CHARS] 자 이내로 자른다.
     * 원문 마지막 문장이 질문·확인 요청이면 발췌 끝에도 그 질문을 보존한다.
     */
    fun fallbackExcerpt(rawReply: String): String? {
        val cleaned = Speakable.clean(rawReply, maxChars = 600)
        val meaningful = cleaned.replace("코드 생략.", "").replace("링크", "").trim()
        val base = when {
            cleaned.isBlank() || meaningful.length < 4 -> null
            cleaned.length <= FALLBACK_MAX_CHARS -> cleaned
            else -> {
                val sentences = cleaned.split(SENTENCE_SPLIT).map { it.trim() }.filter { it.isNotEmpty() }
                val picked = StringBuilder()
                for (s in sentences) {
                    val cand = if (picked.isEmpty()) s else "$picked $s"
                    if (cand.length <= FALLBACK_MAX_CHARS) {
                        picked.clear()
                        picked.append(cand)
                    } else {
                        break
                    }
                    if (picked.length >= FALLBACK_MAX_CHARS / 2) break
                }
                if (picked.isNotEmpty()) picked.toString() else Speakable.clean(cleaned, maxChars = FALLBACK_MAX_CHARS)
            }
        }
        return ensureTrailingQuestion(base, rawReply, maxChars = SUMMARY_MAX_CHARS)
    }

    /**
     * 확인 대기(`BLOCKED`) 질문의 온디바이스 폴백 발췌.
     * 앞부분 배경 설명을 자르고 `" 이하 생략."`으로 끝내는 대신, 핵심 끝 질문과 선택지(`선택지는 ...`)를
     * [maxChars] 안에서 우선 보존한다.
     */
    fun fallbackBlockedExcerpt(rawDetail: String, maxChars: Int = SUMMARY_MAX_CHARS): String? {
        val cleaned = Speakable.clean(rawDetail, maxChars = 1_200).removeSuffix(" 이하 생략.").trim()
        val meaningful = cleaned.replace("코드 생략.", "").replace("링크", "").trim()
        if (cleaned.isBlank() || meaningful.length < 2) return null
        if (cleaned.length <= maxChars) return cleaned

        val (body, optionsPart) = splitBlockedOptions(cleaned)
        val coreQuestion = TurnPolicy.extractTrailingQuestion(body)
            ?: TurnPolicy.extractTrailingSentence(body)
            ?: body
        val cleanQuestion = Speakable.clean(coreQuestion, maxChars = maxChars).removeSuffix(" 이하 생략.").trim()

        if (optionsPart.isNullOrBlank()) {
            return trimQuestionToMax(cleanQuestion, maxChars)
        }
        val cleanOptions = optionsPart.trim()
        appendQuestion(cleanQuestion, cleanOptions, maxChars)?.let { return it }

        // 질문과 선택지를 합치면 상한을 넘길 때: 선택지를 우선 보존하고 남은 예산에 질문 끝부분을 맞춘다.
        val trimmedOptions = if (cleanOptions.length <= maxChars) cleanOptions else cleanOptions.take(maxChars).trimEnd()
        val budgetForQuestion = maxChars - trimmedOptions.length - 1
        if (budgetForQuestion >= 16) {
            val shortQ = trimQuestionToMax(cleanQuestion, budgetForQuestion)
            if (shortQ.isNotEmpty()) return "$shortQ $trimmedOptions"
        }
        return trimmedOptions
    }

    /** `BLOCKED` 요약 결과에 선택지가 누락됐으면 원문의 선택지 문구를 [maxChars] 안에서 보강한다. */
    internal fun ensureBlockedOptions(
        summary: String?,
        rawDetail: String,
        maxChars: Int = SUMMARY_MAX_CHARS,
    ): String? {
        val cleanSummary = summary?.trim().orEmpty()
        val (_, optionsPart) = splitBlockedOptions(Speakable.clean(rawDetail, maxChars = 1_200).removeSuffix(" 이하 생략.").trim())
        if (optionsPart.isNullOrBlank()) return cleanSummary.ifBlank { fallbackBlockedExcerpt(rawDetail, maxChars) }
        if (cleanSummary.isBlank()) return fallbackBlockedExcerpt(rawDetail, maxChars)
        // 요약이 이미 선택지 번호나 선택지 안내를 담고 있으면 그대로 유지한다.
        if (cleanSummary.contains("1번") || cleanSummary.contains("선택지")) {
            return if (cleanSummary.length <= maxChars) cleanSummary else trimQuestionToMax(cleanSummary, maxChars)
        }
        appendQuestion(cleanSummary.removeSuffix(" 이하 생략.").trimEnd(), optionsPart, maxChars)?.let { return it }
        return fallbackBlockedExcerpt(rawDetail, maxChars)
    }

    private fun splitBlockedOptions(cleaned: String): Pair<String, String?> {
        val m = OPTIONS_MARKER.find(cleaned) ?: return cleaned to null
        val body = cleaned.substring(0, m.range.first).trim()
        val options = m.groupValues[1].trim()
        return body to options.ifBlank { null }
    }

    /**
     * 원문 마지막 문장이 질문·확인 요청일 때 요약 결과도 반드시 질문으로 끝나도록 보정한다.
     * - 원문이 질문으로 끝나지 않으면 [summary] 를 그대로 돌려준다.
     * - [summary] 가 이미 질문·확인으로 끝나면 그대로 유지한다.
     * - 모델이 질문을 평서문으로 바꿨거나 앞부분 발췌로 질문을 놓쳤으면 [maxChars] 안에서
     *   원문 마지막 질문을 덧붙이고, 길이가 넘치면 첫 문장 + 질문 또는 원문 질문 단독으로 대체한다.
     */
    fun ensureTrailingQuestion(
        summary: String?,
        rawReply: String,
        maxChars: Int = SUMMARY_MAX_CHARS,
    ): String? {
        val rawQuestion = TurnPolicy.extractTrailingQuestion(rawReply) ?: return summary
        val cleanSummary = summary?.trim().orEmpty()
        if (cleanSummary.isNotEmpty() && TurnPolicy.looksLikeQuestion(cleanSummary)) {
            return if (cleanSummary.length <= maxChars) cleanSummary else trimQuestionToMax(cleanSummary, maxChars)
        }
        val question = trimQuestionToMax(rawQuestion, maxChars)
        if (cleanSummary.isEmpty()) return question

        val base = cleanSummary.removeSuffix(" 이하 생략.").trimEnd()
        if (base.isEmpty()) return question

        appendQuestion(base, question, maxChars)?.let { return it }
        val firstSentence = base.split(SENTENCE_SPLIT).firstOrNull()?.trim().orEmpty()
        if (firstSentence.isNotEmpty() && firstSentence != base) {
            appendQuestion(firstSentence, question, maxChars)?.let { return it }
        }
        return question
    }

    private fun appendQuestion(prefix: String, question: String, maxChars: Int): String? {
        val hasEndPunct = prefix.endsWith('.') || prefix.endsWith('?') || prefix.endsWith('？') || prefix.endsWith('!') || prefix.endsWith('…') || prefix.endsWith('。')
        val sep = if (hasEndPunct) " " else ". "
        val withSep = "$prefix$sep$question"
        if (withSep.length <= maxChars) return withSep
        if (!hasEndPunct) {
            val withSpace = "$prefix $question"
            if (withSpace.length <= maxChars) return withSpace
        }
        return null
    }

    private fun trimQuestionToMax(question: String, maxChars: Int): String {
        if (question.length <= maxChars) return question
        val tail = question.takeLast(maxChars)
        val space = tail.indexOf(' ')
        return if (space in 1 until tail.length - 10) tail.substring(space + 1).trimStart() else tail.trimStart()
    }

    /**
     * 원문이 질문으로 끝나지 않는데도 요약 모델이 의문문으로 바꿔 버렸을 때 쓰는 평서문 폴백.
     * 온디바이스 발췌가 평서문이면 그대로 쓰고, 앞부분 수사적 질문에서 잘렸으면 원문 마지막 평서문 문장을 사용한다.
     */
    internal fun nonQuestionFallback(rawReply: String): String? {
        val excerpt = fallbackExcerpt(rawReply)
        if (excerpt != null && !TurnPolicy.looksLikeQuestion(excerpt)) return excerpt
        val tail = TurnPolicy.extractTrailingSentence(rawReply) ?: return null
        if (TurnPolicy.looksLikeQuestion(tail)) return null
        val meaningful = tail.replace("코드 생략.", "").replace("링크", "").trim()
        if (meaningful.length < 4) return null
        return Speakable.clean(tail, maxChars = SUMMARY_MAX_CHARS).ifBlank { null }
    }

    /** 긴 응답은 앞부분(요약/개요)과 끝부분(결론)을 균형 있게 담아 토큰과 지연을 줄인다. */
    internal fun trimInput(rawReply: String): String {
        val trimmed = rawReply.trim()
        if (trimmed.length <= INPUT_MAX_CHARS) return trimmed
        val half = INPUT_MAX_CHARS / 2
        return trimmed.take(half).trimEnd() + "\n...\n" + trimmed.takeLast(half).trimStart()
    }

    /** Gemini `generateContent` 요청 JSON 본문을 만든다. */
    fun requestBody(rawReply: String, isBlocked: Boolean = false): String {
        val prompt = if (isBlocked) {
            buildString {
                append("다음은 코딩 AI 에이전트가 사용자의 확인이나 선택을 기다리며 보낸 질문입니다. ")
                append("사용자가 화면을 보지 않고 귀로 듣고 바로 답할 수 있게 핵심 질문과 선택지(번호 포함)만 한국어 1~2문장(공백 포함 130자 이내)으로 요약하세요.\n")
                append("규칙:\n")
                append("- 마크다운, 코드, 파일 경로, URL, 목록 기호 없이 자연스러운 한국어 구어체(정중한 합쇼체/해요체)로만 답하세요.\n")
                append("- 세션 이름과 '확인을 기다립니다' 문구는 이미 앞에서 말하므로 반복하지 마세요.\n")
                append("- 앞부분의 긴 배경 설명은 과감히 줄이되, 사용자에게 묻는 핵심 질문과 선택지 라벨(예: 1번 ~, 2번 ~)은 절대 생략하지 말고 반드시 포함하세요.\n")
                append("- 마지막은 사용자가 바로 답할 수 있게 의문문(?로 끝남) 또는 선택 요청으로 마무리하세요.\n")
                append("\n[질문]\n")
                append(trimInput(rawReply))
            }
        } else {
            val trailingQuestion = TurnPolicy.extractTrailingQuestion(rawReply)
            buildString {
                append("다음은 코딩 AI 에이전트의 마지막 응답입니다(작업 완료, 중간 안내, 질문 등일 수 있습니다). ")
                append("사용자가 화면을 보지 않고 귀로 들을 수 있게 핵심 내용만 한국어 1~2문장(공백 포함 110자 이내)으로 요약하세요.\n")
                append("규칙:\n")
                append("- 마크다운, 코드, 파일 경로, URL, 목록 기호 없이 자연스러운 한국어 구어체(정중한 합쇼체/해요체)로만 답하세요.\n")
                append("- 세션 이름은 이미 앞에서 말하므로 반복하지 말고, 불필요한 도입 문구 없이 핵심 내용(완료·진행 상황·안내·질문)을 바로 말하세요.\n")
                append("- 작업 완료가 아닌 중간 보고·대기 안내를 '작업을 마쳤습니다'처럼 과장해 바꾸지 마세요.\n")
                append("- 원문에 없는 향후 진행 약속('정리해 드릴게요' 등)을 임의로 지어내지 마세요.\n")
                if (trailingQuestion != null) {
                    append("- 원문이 사용자에게 질문하거나 승인·확인·선택을 요청하며 끝나면 절대 평서문으로 바꾸지 말고, 핵심 맥락 뒤에 그 질문을 반드시 그대로 살려 물음표(?)로 끝내세요.\n")
                    append("- 중요: 이 응답은 사용자에게 묻는 질문(\"")
                    append(trimQuestionToMax(trailingQuestion, 100))
                    append("\")으로 끝납니다. 요약의 마지막 문장도 반드시 이 질문의 뜻을 보존한 의문문(?로 끝남)으로 마무리하세요.\n")
                } else {
                    append("- 중요: 이 응답은 질문이 아닌 완료·안내 보고입니다. '~할까요?', '~하시겠어요?' 같은 의문문이나 물음표(?)로 절대 바꾸지 말고 반드시 평서문으로 끝내세요.\n")
                    append("- '~확인 후 말씀해 주시면 ~진행하겠습니다' 같은 조건부 안내나 다음 단계 예고는 질문이 아니므로 평서문 그대로 요약하세요.\n")
                }
                append("\n[응답]\n")
                append(trimInput(rawReply))
            }
        }
        return JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", prompt))),
                ),
            )
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.2)
                    .put("maxOutputTokens", 180),
            )
            .toString()
    }

    /** Gemini `generateContent` JSON 응답에서 요약 문장을 뽑아 음성용으로 정제한다. */
    fun parseResponse(json: String): String? {
        val root = JSONObject(json)
        root.optJSONObject("error")?.let { throw GeminiError(it.optInt("code"), GeminiTts.describe(it.optInt("code"), json)) }
        val parts = root.optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?: return null
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            if (part.optBoolean("thought", false)) continue
            val t = part.optString("text")
            if (t.isNotBlank()) {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(t.trim())
            }
        }
        val cleaned = Speakable.clean(sb.toString(), maxChars = SUMMARY_MAX_CHARS)
        return cleaned.ifBlank { null }
    }

    /** 단일 키·모델로 동기 HTTP 요약 요청을 보낸다(네트워크 스레드 전용). */
    fun fetch(key: String, endpoint: GeminiEndpoint, model: String, rawReply: String, isBlocked: Boolean = false): String? {
        val conn = URL(endpoint(endpoint, model)).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = CONNECT_MS
            conn.readTimeout = READ_MS
            conn.requestMethod = "POST"
            conn.setRequestProperty("x-goog-api-key", key)
            conn.setRequestProperty("content-type", "application/json")
            conn.doOutput = true
            conn.outputStream.use { it.write(requestBody(rawReply, isBlocked = isBlocked).toByteArray()) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw GeminiError(code, GeminiTts.describe(code, body))
            return parseResponse(body)
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 가용한 키 목록과 모델 폴백으로 요약을 시도하고, 불가능하거나 실패하면 온디바이스 발췌로 폴백한다.
     * [invoke] 를 주입할 수 있어 단위 테스트에서 네트워크 없이 전체 폴백 경로를 검증할 수 있다.
     */
    fun summarize(
        rawReply: String,
        credentials: List<Pair<GeminiEndpoint, String>>,
        isBlocked: Boolean = false,
        invoke: (key: String, endpoint: GeminiEndpoint, model: String, rawReply: String) -> String? = { k, ep, m, r -> fetch(k, ep, m, r, isBlocked) },
    ): Result {
        if (rawReply.isBlank()) return Result(null, Source.DIRECT)
        shortDirectSummary(rawReply, isBlocked = isBlocked)?.let { return Result(it, Source.DIRECT) }
        val fallback: () -> String? = { if (isBlocked) fallbackBlockedExcerpt(rawReply) else fallbackExcerpt(rawReply) }
        if (credentials.isEmpty()) {
            return Result(fallback(), Source.FALLBACK, note = "키 없음")
        }
        var lastError: String? = null
        for ((ep, key) in credentials) {
            for (model in MODELS) {
                try {
                    val out = invoke(key, ep, model, rawReply)
                    if (!out.isNullOrBlank()) {
                        if (isBlocked) {
                            val secured = ensureBlockedOptions(out, rawReply)
                            val note = if (secured != out.trim()) "선택지 보강" else null
                            return Result(secured, Source.GEMINI, model = model, note = note)
                        }
                        val rawQuestion = TurnPolicy.extractTrailingQuestion(rawReply)
                        if (rawQuestion == null && TurnPolicy.looksLikeQuestion(out)) {
                            return Result(
                                nonQuestionFallback(rawReply),
                                Source.FALLBACK,
                                model = model,
                                note = "비질문 원문에 질문형 요약 대체",
                            )
                        }
                        val secured = ensureTrailingQuestion(out, rawReply)
                        val note = if (secured != out.trim()) "원문 질문 보강" else null
                        return Result(secured, Source.GEMINI, model = model, note = note)
                    }
                    lastError = "빈 응답"
                    break
                } catch (e: GeminiError) {
                    lastError = "${e.status} ${e.brief}".take(100)
                    // 404(모델 미지원)이면 같은 키로 다음 모델 시도, 키 오류(401/403/429)면 다음 키로 이동.
                    if (e.status == 404) continue
                    if (e.isKeyFailure) break
                    return Result(fallback(), Source.FALLBACK, note = lastError)
                } catch (e: IOException) {
                    lastError = e.javaClass.simpleName
                    return Result(fallback(), Source.FALLBACK, note = lastError)
                } catch (e: Exception) {
                    lastError = e.javaClass.simpleName
                    return Result(fallback(), Source.FALLBACK, note = lastError)
                }
            }
        }
        return Result(fallback(), Source.FALLBACK, note = lastError ?: "요약 실패")
    }
}
