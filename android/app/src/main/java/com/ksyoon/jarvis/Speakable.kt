package com.ksyoon.jarvis

/** 세션이 쓴 글을 소리로 읽을 수 있는 글로 다듬는다. 읽는 엔진은 기호를 그대로 읽는다. */
object Speakable {
    const val MAX_CHARS = 500
    private const val CUT = " 이하 생략."

    fun clean(text: String, maxChars: Int = MAX_CHARS): String {
        var s = text
        s = s.replace(Regex("```.*?(```|\\z)", RegexOption.DOT_MATCHES_ALL), " 코드 생략. ")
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
