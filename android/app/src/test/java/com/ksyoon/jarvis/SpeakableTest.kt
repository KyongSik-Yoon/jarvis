package com.ksyoon.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test
    fun 맺음말_표시를_감지하고_소리와_화면용_텍스트에서_완전히_제거한다() {
        val basic = Speakable.parse("네, 보스. <!-- end -->")
        assertTrue(basic.closing)
        assertEquals("네, 보스.", basic.text)

        val newlineAndCase = Speakable.parse("알겠습니다.\n<!--END-->")
        assertTrue(newlineAndCase.closing)
        assertEquals("알겠습니다.", newlineAndCase.text)

        // clean() 단독 호출에서도 표시가 절대 남지 않아야 한다.
        assertEquals("네, 보스.", Speakable.clean("네, 보스. <!-- end -->"))

        // 표시가 없으면 기존처럼 closing=false(하위 호환).
        val normal = Speakable.parse("빌드가 끝났습니다.")
        assertFalse(normal.closing)
        assertEquals("빌드가 끝났습니다.", normal.text)

        // 최대 글자 수를 넘겨 잘리는 답 끝에 붙은 표시도 잘리기 전에 감지한다.
        val longClosing = Speakable.parse("첫 문장입니다. ".repeat(40) + "<!-- end -->", maxChars = 100)
        assertTrue(longClosing.closing)
        assertFalse(longClosing.text.contains("end"))

        // 표시만 단독으로 왔을 때 빈 문자열과 closing=true.
        val onlyMarker = Speakable.parse("   <!-- end --> ")
        assertTrue(onlyMarker.closing)
        assertEquals("", onlyMarker.text)
    }

    @Test
    fun stripsConversationIdTagWhilePreservingNormalBrackets() {
        assertEquals(
            "빌드가 끝났습니다, 보스.",
            Speakable.clean("빌드가 끝났습니다, 보스.\n[conversation_id=abc123-def456]"),
        )
        assertEquals(
            "빌드가 끝났습니다, 보스.",
            Speakable.clean("빌드가 끝났습니다, 보스.\n[conversation_id=c_5f1118a0b187b811 | model=4 Neon 모델 사용됨 | device=sam-p14s | tools=read_file,run_command]"),
        )
        assertEquals(
            "테스트가 모두 통과했습니다.",
            Speakable.clean("테스트가 모두 통과했습니다.\n`[conversation_id=c_5f1118a0b187b811 | model=4 Neon 모델 사용됨 | device=sam-p14s]`"),
        )
        val withClosing = Speakable.parse("알겠습니다, 보스. <!-- end -->\n[conversation_id=9f8e7d6c | device=sam-p14s]")
        assertTrue(withClosing.closing)
        assertEquals("알겠습니다, 보스.", withClosing.text)

        // 대괄호 없이 단독 줄로 붙는 /twin 메타데이터도 제거한다.
        assertEquals(
            "작업을 마쳤습니다.",
            Speakable.clean("작업을 마쳤습니다.\n`conversation_id=c_a28e2dabe547d87a` | `model=4 Neon` | `device=sam-p14s`"),
        )
        assertEquals(
            "릴리즈를 올렸습니다.",
            Speakable.clean("릴리즈를 올렸습니다.\n`conversation_id=c_d06ea6618d26e6ca` · `model=4 Neon` · `device=sam-p14s`"),
        )
        // 인용구(>) 접두사가 붙은 /twin·원격 메타데이터 줄도 제거한다.
        assertEquals(
            "질문 판별 조건을 보강해 드릴까요?",
            Speakable.clean("질문 판별 조건을 보강해 드릴까요?\n\n> `conversation_id=c_b674227dce7d170e` | `model=4 Neon High` | `device=sam-p14s`"),
        )
        assertEquals(
            "배포를 마쳤습니다.",
            Speakable.clean("배포를 마쳤습니다.\n\n> (remote: c_1234, 4 Neon High, sam-p14s)"),
        )

        // 일반 대괄호 문장과 본문 속 conversation_id 언급은 손대지 않는다.
        assertEquals("[참고] 테스트 [1/3] 통과했습니다.", Speakable.clean("[참고] 테스트 [1/3] 통과했습니다."))
        assertEquals("[완료] 배포 준비가 끝났습니다.", Speakable.clean("[완료] 배포 준비가 끝났습니다."))
        assertEquals("conversation id=123 값을 확인했습니다.", Speakable.clean("conversation_id=123 값을 확인했습니다."))
    }
}
