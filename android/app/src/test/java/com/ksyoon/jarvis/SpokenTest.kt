package com.ksyoon.jarvis

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpokenTest {
    @Test
    fun aBareStopWordIsAStop() {
        listOf("멈춰", "멈춰.", " 그만! ", "그만 해", "중단해 줘.", "Stop.", "스톱").forEach { assertTrue(it, Spoken.isStop(it)) }
        assertFalse(Spoken.isStop("취소"))
    }

    @Test
    fun 자연스러운_취소_표현은_세션_중단이_아닌_입력_취소로_분류된다() {
        listOf("취소", "취소해 줘.", "아 취소", "아니 취소해", "그냥 취소", "아니야", "됐어!", "안 할게", "cancel").forEach {
            assertTrue(it, Spoken.isCancel(it))
            assertFalse(it, Spoken.isStop(it))
        }
        listOf("방금 거 취소하고 다시 해줘", "아니야 그건 맞는데 이거 해줘", "취소 정책 알려줘", "").forEach {
            assertFalse(it, Spoken.isCancel(it))
        }
    }

    @Test
    fun watchModeIsSwitchedByABarePhrase() {
        listOf("보고 시작", "보고 시작해 줘.", "지켜봐", "보고 모드 켜").forEach { assertTrue(it, Spoken.watch(it) == true) }
        listOf("보고 그만", "보고 꺼 줘.", "조용히 해").forEach { assertTrue(it, Spoken.watch(it) == false) }
        listOf("보고서 작성해줘", "어제 보고 시작한 작업 알려줘", "멈춰", "").forEach { assertTrue(it, Spoken.watch(it) == null) }
    }

    @Test
    fun aSentenceThatMerelyContainsOneIsAnInstructionForTheSession() {
        listOf("그만 좀 헷갈리게 해", "서버를 중단해줘", "방금 거 취소하고 다시 해줘", "멈춰 있는 세션 알려줘", "").forEach { assertFalse(it, Spoken.isStop(it)) }
    }
}
