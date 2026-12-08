package com.ksyoon.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeakableTest {
    @Test
    fun plainSpeechPassesThrough() {
        val s = "이 폴더에는 아직 커밋되지 않은 자비스 규칙 파일, 클로드 엠디 하나만 있어요."
        assertEquals(s, Speakable.clean(s))
    }

    @Test
    fun stripsMarkdownTheEngineWouldReadAloud() {
        val md = "## 결과\n\n- **빌드**는 `gradlew` 로 통과\n- 자세한 건 [문서](https://example.com/a?b=1) 참고\n\n1. 첫째\n2. 둘째"
        assertEquals("결과 빌드는 gradlew 로 통과 자세한 건 문서 참고 첫째 둘째", Speakable.clean(md))
    }

    @Test
    fun dropsCodeBlocksAndBareLinksAndTableRules() {
        assertEquals("이렇게 고쳤어요. 코드 생략. 끝.", Speakable.clean("이렇게 고쳤어요.\n```kotlin\nval x = 1\n```\n끝."))
        assertEquals("닫히지 않은 코드 생략.", Speakable.clean("닫히지 않은\n```\nval x = 1"))
        assertEquals("주소는 링크 입니다", Speakable.clean("주소는 https://example.com/x 입니다"))
        assertEquals("이름 값 a 1", Speakable.clean("| 이름 | 값 |\n|---|---|\n| a | 1 |"))
    }

    @Test
    fun longRepliesAreCutAtASentenceEnd() {
        val long = "첫 문장입니다. ".repeat(100)
        val cut = Speakable.clean(long, 100)
        assertTrue(cut, cut.endsWith("첫 문장입니다. 이하 생략."))
        assertTrue(cut.length <= 100 + " 이하 생략.".length)
        assertEquals("가".repeat(100) + " 이하 생략.", Speakable.clean("가".repeat(300), 100))
    }
}
