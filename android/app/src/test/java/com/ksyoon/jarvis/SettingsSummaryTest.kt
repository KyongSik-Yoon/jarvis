package com.ksyoon.jarvis

import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsSummaryTest {
    @Test
    fun 첫_화면에서_지금_값을_한_줄로_알_수_있다() {
        val ko = WakeWordModel.KOREAN
        val mode = WakeWordMode.SCREEN_OR_CHARGING
        assertEquals("꺼짐", SettingsSummary.wake(false, ko, mode, cleaning = true))
        assertEquals("켜짐 · ${ko.label} · ${mode.label} · 잡소리 지움", SettingsSummary.wake(true, ko, mode, cleaning = true))
        // 영어식에서는 잡소리 지우기가 켜져 있어도 쓰이지 않으니 켜진 것처럼 보이지 않는다.
        val en = WakeWordModel.entries.first { !it.likesCleanSound }
        assertEquals("켜짐 · ${en.label} · ${mode.label}", SettingsSummary.wake(true, en, mode, cleaning = true))

        assertEquals("모두 꺼짐", SettingsSummary.talk(false, false, false, false))
        assertEquals("이어서 듣기 · 되읽기", SettingsSummary.talk(true, false, false, true))
        assertEquals("폰 마이크로 대기", SettingsSummary.bluetooth(false, 0))
        assertEquals("이어폰 마이크로 대기 · 제외 2개", SettingsSummary.bluetooth(true, 2))
        assertEquals("꺼짐", SettingsSummary.watch(false, true, true))
        assertEquals("켜짐 · 요약 · 이어서 듣기", SettingsSummary.watch(true, true, true, skipWorkerReports = false))
        assertEquals("켜짐 · 반장·단독만 · 요약 · 이어서 듣기", SettingsSummary.watch(true, true, true, skipWorkerReports = true))
        assertEquals("연결 안 됨", SettingsSummary.link(null, "jarvis"))
    }
}
