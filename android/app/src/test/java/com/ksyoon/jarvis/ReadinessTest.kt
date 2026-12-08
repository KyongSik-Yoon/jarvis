package com.ksyoon.jarvis

import org.junit.Assert.assertEquals
import org.junit.Test

class ReadinessTest {
    private val ready = Facts(soksakApp = true, soksakService = true, mic = true, assistant = true, linked = true, notifications = true)

    @Test
    fun nothingIsMissingWhenAllIsSet() {
        assertEquals(emptyList<Need>(), Readiness.missing(ready))
    }

    @Test
    fun eachGapShowsOnItsOwn() {
        assertEquals(listOf(Need.SOKSAK_SERVICE), Readiness.missing(ready.copy(soksakService = false)))
        assertEquals(listOf(Need.MIC), Readiness.missing(ready.copy(mic = false)))
        assertEquals(listOf(Need.ASSISTANT), Readiness.missing(ready.copy(assistant = false)))
        assertEquals(listOf(Need.LINK), Readiness.missing(ready.copy(linked = false)))
        assertEquals(listOf(Need.NOTIFY), Readiness.missing(ready.copy(notifications = false)))
    }

    @Test
    fun withoutSoksakTheServiceLineIsNotShown() {
        // 속삭이 없으면 "받아쓰기를 켜라"는 말은 소용없다.
        assertEquals(listOf(Need.SOKSAK_APP), Readiness.missing(ready.copy(soksakApp = false, soksakService = false)))
    }

    @Test
    fun gapsAreOrderedByHowMuchTheyBlock() {
        val none = Facts(soksakApp = true, soksakService = false, mic = false, assistant = false, linked = false, notifications = false)
        assertEquals(
            listOf(Need.SOKSAK_SERVICE, Need.MIC, Need.ASSISTANT, Need.LINK, Need.NOTIFY),
            Readiness.missing(none),
        )
    }
}
