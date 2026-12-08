package com.ksyoon.jarvis

/** 받아쓴 말 가운데 세션에 보내지 않고 폰이 직접 알아듣는 것. */
object Spoken {
    /** 현재 듣기·전송만 취소한다(PC 세션이 하던 작업은 건드리지 않는다). */
    private val CANCEL = setOf(
        "취소", "취소해", "취소해줘", "취소할게", "취소해요", "취소하세요",
        "아취소", "아니취소", "아니취소해", "아니취소해줘", "그냥취소", "취소취소",
        "아니야", "아니다", "안할게", "됐어", "됐어요", "없던걸로", "cancel",
    )

    /** PC 자비스 세션이 진행 중인 작업을 중단시킨다. */
    private val STOP = setOf(
        "멈춰", "멈춰줘", "멈춰라", "멈춰요", "멈추세요", "그만", "그만해", "그만해줘", "그만해요", "그만하세요",
        "중단", "중단해", "중단해줘", "중지", "중지해", "정지", "정지해", "스톱", "stop",
    )

    private val WATCH_ON = setOf("보고시작", "보고시작해", "보고시작해줘", "보고켜", "보고켜줘", "보고해", "보고해줘", "보고모드", "보고모드켜", "지켜봐", "지켜봐줘")
    private val WATCH_OFF = setOf("보고그만", "보고그만해", "보고꺼", "보고꺼줘", "보고중지", "보고끝", "보고모드꺼", "조용히", "조용히해", "조용히해줘")

    /** 보고 모드를 켜라는 말이면 true, 끄라는 말이면 false, 둘 다 아니면 null. [isStop] 처럼 말 전체가 그 한마디일 때만이다. */
    fun watch(text: String): Boolean? = when (bare(text)) {
        in WATCH_ON -> true
        in WATCH_OFF -> false
        else -> null
    }

    /** 방금 부른 듣기·전송을 취소하는 짧은 말인지. */
    fun isCancel(text: String): Boolean = bare(text) in CANCEL

    /**
     * "멈춰" 한마디인지. 말 전체가 그 한마디일 때만이다 — "그만 좀 헷갈리게 해"나 "서버를 중단해줘"는 세션에 갈 지시다.
     * 받아쓰기가 붙이는 마침표·느낌표와 띄어쓰기는 뺀다.
     */
    fun isStop(text: String): Boolean = bare(text) in STOP

    private fun bare(text: String) = text.lowercase().filter { it.isLetterOrDigit() }
}
