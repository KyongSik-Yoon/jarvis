package com.ksyoon.jarvis

import android.content.Context

/** 고른 목소리. 처음에는 아무것도 고르지 않은 상태 — 엔진이 고른 한국어 음성을 1배 빠르기·기본 높낮이로 쓴다(예전 그대로). */
object VoicePrefs {
    /** [voice] 는 엔진의 음성 이름(예: ko-kr-x-ism-local), 고르지 않았으면 null. */
    data class Choice(val voice: String? = null, val rate: Float = 1f, val pitch: Float = 1f)

    const val RATE_MIN = 0.6f
    const val RATE_MAX = 1.6f
    const val PITCH_MIN = 0.6f
    const val PITCH_MAX = 1.4f
    const val STEP = 0.05f

    fun load(ctx: Context): Choice = prefs(ctx).run {
        Choice(getString("voice", null), getFloat("rate", 1f), getFloat("pitch", 1f))
    }

    fun save(ctx: Context, c: Choice) = prefs(ctx).edit()
        .putString("voice", c.voice).putFloat("rate", c.rate).putFloat("pitch", c.pitch).apply()

    /**
     * 목록에 보일 이름. Google 엔진은 `ko-kr-x-ism-local` 처럼 이름 짓는다: 가운데의 세 글자가 목소리,
     * 끝이 기기(local)·온라인(network)이다. `ko-KR-language` 는 그 언어의 기본 음성을 가리키는 별칭이다. 그 밖의 모양은 이름 그대로.
     */
    fun label(name: String, network: Boolean, high: Boolean, current: Boolean): String {
        val voice = Regex("^[a-z]{2}-[a-z]{2}-x-([a-z0-9]+)-(local|network)$").find(name)?.groupValues?.get(1)
        val alias = Regex("^[a-z]{2}-[A-Za-z]{2}-language$").matches(name)
        return listOfNotNull(
            when {
                alias -> "엔진의 한국어 기본 음성"
                voice != null -> "목소리 ${voice.uppercase()}"
                else -> name
            },
            if (network) "온라인(인터넷 필요)" else "기기",
            "고음질".takeIf { high },
            "지금 쓰는 중".takeIf { current },
        ).joinToString(" · ")
    }

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
}
