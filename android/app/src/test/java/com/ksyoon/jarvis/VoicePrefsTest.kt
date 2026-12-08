package com.ksyoon.jarvis

import org.junit.Assert.assertEquals
import org.junit.Test

class VoicePrefsTest {
    @Test
    fun googleVoiceNamesAreShortenedAndTagged() {
        assertEquals("목소리 ISM · 기기 · 고음질", VoicePrefs.label("ko-kr-x-ism-local", network = false, high = true, current = false))
        assertEquals("목소리 KOB · 온라인(인터넷 필요) · 지금 쓰는 중", VoicePrefs.label("ko-kr-x-kob-network", network = true, high = false, current = true))
        // 언어 기본 음성의 별칭.
        assertEquals("엔진의 한국어 기본 음성 · 기기 · 지금 쓰는 중", VoicePrefs.label("ko-KR-language", network = false, high = false, current = true))
        // 다른 엔진의 이름은 그대로.
        assertEquals("Yuna · 기기", VoicePrefs.label("Yuna", network = false, high = false, current = false))
    }
}
