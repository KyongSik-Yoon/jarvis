package com.ksyoon.jarvis

/** 세션이 쓴 글을 소리로 읽을 수 있는 글로 다듬는다. 읽는 엔진은 기호를 그대로 읽는다. */
object Speakable {
    const val MAX_CHARS = 500
    /** 상주 세션이 대화를 닫는 맺음말 답 끝에 붙이는 비발화 표시. */
    const val CLOSING_MARKER = "<!-- end -->"
    private val CLOSING_MARKER_REGEX = Regex("""<!--\s*end\s*-->""", RegexOption.IGNORE_CASE)
    internal val CONVERSATION_ID_REGEX = Regex("""\[\s*conversation_id\s*=[^\]]*]""", RegexOption.IGNORE_CASE)
    /** `/twin` 응답 끝에 단독 줄로 붙는 `conversation_id=...` 메타데이터 줄(인용구 `>`·대괄호 유무·백틱·`|`/`·` 구분자 허용). */
    internal val CONVERSATION_META_LINE_REGEX = Regex(
        """(?mi)^\s*(?:>\s*)*[`*_~\[\s]*conversation_id\s*=\s*[\w-]+[`*_~\]\s]*(?:[|·•,]\s*[`*_~\s]*[a-z_]+\s*=[^|\n·•]*[`*_~\]\s]*)*\s*$""",
    )
    /** 원격 세션 응답 끝에 단독 줄로 붙는 `(remote: c_..., 모델, 호스트)` 메타데이터 줄(인용구 `>` 허용). */
    internal val REMOTE_META_LINE_REGEX = Regex(
        """(?mi)^\s*(?:>\s*)*[`*_~\s]*(?:\(\s*remote\s*:[^)\n]+\)|\[\s*remote\s*:[^\]\n]+\])[`*_~\s]*$""",
    )
    private const val CUT = " 이하 생략."

    /** 소리로 읽을 글([text])과 대화를 닫는 맺음말 표시 여부([closing]). */
    data class Parsed(val text: String, val closing: Boolean)

    /**
     * 원본 답에서 맺음말 표시([CLOSING_MARKER])를 잘리기 전에 먼저 감지·제거하고,
     * 소리로 읽을 수 있게 다듬은 글과 함께 돌려준다.
     */
    fun parse(text: String, maxChars: Int = MAX_CHARS): Parsed {
        val closing = CLOSING_MARKER_REGEX.containsMatchIn(text)
        return Parsed(clean(text, maxChars), closing)
    }

    fun clean(text: String, maxChars: Int = MAX_CHARS): String {
        var s = text.replace(CLOSING_MARKER_REGEX, " ")
        s = s.replace(Regex("```.*?(```|\\z)", RegexOption.DOT_MATCHES_ALL), " 코드 생략. ")
        s = s.replace(CONVERSATION_META_LINE_REGEX, " ")
        s = s.replace(REMOTE_META_LINE_REGEX, " ")
        s = s.replace(CONVERSATION_ID_REGEX, " ")
        s = s.replace(Regex("!?\\[([^\\]]*)]\\([^)]*\\)"), "$1")
        s = s.replace(Regex("https?://\\S+"), "링크")
        s = s.replace(Regex("(?m)^\\s{0,3}(#{1,6}|>|[-*+]|\\d+\\.)\\s+"), "")
        s = s.replace(Regex("(?m)^\\s*\\|?[\\s:|-]{3,}\\|?\\s*$"), "")
        // 강조 표시는 낱말에 붙어 있다("**빌드**는"): 빈칸으로 바꾸면 조사가 떨어져 읽힌다. 지운다.
        s = s.replace(Regex("[`*~]"), "")
        s = s.replace(Regex("[_|]"), " ")
        s = s.replace(Regex("\\s+"), " ").trim()
        return if (s.length <= maxChars) s else cut(s, maxChars)
    }

    /** 문장 끝에서 자른다. 상한 안에 문장 끝이 없으면 그 자리에서 자른다. */
    private fun cut(s: String, maxChars: Int): String {
        val head = s.take(maxChars)
        val end = head.indexOfLast { it == '.' || it == '?' || it == '!' || it == '。' }
        return (if (end >= maxChars / 2) head.take(end + 1) else head.trimEnd()) + CUT
    }
}
