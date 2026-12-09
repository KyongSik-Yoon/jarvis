package com.ksyoon.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchShortcutTest {
    @Test
    fun 단축키_라벨에_현재_보고모드_상태가_드러나고_권장_길이를_지킨다() {
        val whenOn = WatchShortcutSpec.labels(watching = true)
        assertTrue("켜짐 상태 표시", whenOn.shortLabel.contains("켜짐"))
        assertTrue("끄기 동작 표시", whenOn.shortLabel.contains("끄기"))
        assertTrue("짧은 라벨 10자 이내", whenOn.shortLabel.length <= 10)
        assertTrue("긴 라벨 켜짐 표시", whenOn.longLabel.contains("켜짐"))
        assertTrue("긴 라벨 25자 이내", whenOn.longLabel.length <= 25)

        val whenOff = WatchShortcutSpec.labels(watching = false)
        assertTrue("꺼짐 상태 표시", whenOff.shortLabel.contains("꺼짐"))
        assertTrue("켜기 동작 표시", whenOff.shortLabel.contains("켜기"))
        assertTrue("짧은 라벨 10자 이내", whenOff.shortLabel.length <= 10)
        assertTrue("긴 라벨 꺼짐 표시", whenOff.longLabel.contains("꺼짐"))
        assertTrue("긴 라벨 25자 이내", whenOff.longLabel.length <= 25)
    }

    @Test
    fun 보고모드_토글_결과와_안내_문구를_정확히_판정한다() {
        val off = WatchShortcutSpec.toggleOutcome(wasOn = true, linked = true)
        assertEquals(WatchShortcutSpec.ToggleOutcome.TURNED_OFF, off)
        assertFalse(off.nowOn)
        assertTrue(off.toast.contains("껐습니다"))

        val offWithoutLink = WatchShortcutSpec.toggleOutcome(wasOn = true, linked = false)
        assertEquals(WatchShortcutSpec.ToggleOutcome.TURNED_OFF, offWithoutLink)

        val on = WatchShortcutSpec.toggleOutcome(wasOn = false, linked = true)
        assertEquals(WatchShortcutSpec.ToggleOutcome.TURNED_ON, on)
        assertTrue(on.nowOn)
        assertTrue(on.toast.contains("켰습니다"))

        val noLink = WatchShortcutSpec.toggleOutcome(wasOn = false, linked = false)
        assertEquals(WatchShortcutSpec.ToggleOutcome.NOT_LINKED, noLink)
        assertFalse(noLink.nowOn)
        assertTrue(noLink.toast.contains("연결"))
    }
}
