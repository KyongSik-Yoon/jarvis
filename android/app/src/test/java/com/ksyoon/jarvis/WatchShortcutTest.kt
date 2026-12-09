package com.ksyoon.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchShortcutTest {
    @Test
    fun 보고_단축키_라벨에_현재_상태가_직관적으로_드러나고_권장_길이를_지킨다() {
        val whenOn = WatchShortcutSpec.labels(watching = true)
        assertEquals("보고 (켜짐)", whenOn.shortLabel)
        assertEquals("보고 모드 (켜짐)", whenOn.longLabel)
        assertTrue("짧은 라벨 10자 이내", whenOn.shortLabel.length <= 10)
        assertTrue("긴 라벨 25자 이내", whenOn.longLabel.length <= 25)

        val whenOff = WatchShortcutSpec.labels(watching = false)
        assertEquals("보고 (꺼짐)", whenOff.shortLabel)
        assertEquals("보고 모드 (꺼짐)", whenOff.longLabel)
        assertTrue("짧은 라벨 10자 이내", whenOff.shortLabel.length <= 10)
        assertTrue("긴 라벨 25자 이내", whenOff.longLabel.length <= 25)
    }

    @Test
    fun 호출_대기_단축키_라벨에_현재_상태가_직관적으로_드러나고_권장_길이를_지킨다() {
        val whenOn = WatchShortcutSpec.wakeLabels(enabled = true)
        assertEquals("호출 대기 (켜짐)", whenOn.shortLabel)
        assertEquals("호출어 대기 (켜짐)", whenOn.longLabel)
        assertTrue("짧은 라벨 10자 이내", whenOn.shortLabel.length <= 10)
        assertTrue("긴 라벨 25자 이내", whenOn.longLabel.length <= 25)

        val whenOff = WatchShortcutSpec.wakeLabels(enabled = false)
        assertEquals("호출 대기 (꺼짐)", whenOff.shortLabel)
        assertEquals("호출어 대기 (꺼짐)", whenOff.longLabel)
        assertTrue("짧은 라벨 10자 이내", whenOff.shortLabel.length <= 10)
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

    @Test
    fun 호출_대기_토글_결과와_마이크_권한_여부를_정확히_판정한다() {
        val off = WatchShortcutSpec.wakeToggleOutcome(wasOn = true, hasMicPermission = true)
        assertEquals(WatchShortcutSpec.WakeToggleOutcome.TURNED_OFF, off)
        assertFalse(off.nowOn)
        assertTrue(off.toast.contains("껐습니다"))

        val offWithoutMic = WatchShortcutSpec.wakeToggleOutcome(wasOn = true, hasMicPermission = false)
        assertEquals(WatchShortcutSpec.WakeToggleOutcome.TURNED_OFF, offWithoutMic)

        val on = WatchShortcutSpec.wakeToggleOutcome(wasOn = false, hasMicPermission = true)
        assertEquals(WatchShortcutSpec.WakeToggleOutcome.TURNED_ON, on)
        assertTrue(on.nowOn)
        assertTrue(on.toast.contains("켰습니다"))

        val noMic = WatchShortcutSpec.wakeToggleOutcome(wasOn = false, hasMicPermission = false)
        assertEquals(WatchShortcutSpec.WakeToggleOutcome.NO_MIC_PERMISSION, noMic)
        assertFalse(noMic.nowOn)
        assertTrue(noMic.toast.contains("권한"))
    }
}
