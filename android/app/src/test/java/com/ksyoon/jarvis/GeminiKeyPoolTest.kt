package com.ksyoon.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiKeyPoolTest {
    private val k1 = GeminiKeyMeta("k1", "R4EA")
    private val k2 = GeminiKeyMeta("k2", "B9K2")
    private val k3 = GeminiKeyMeta("k3", "Z7M1")

    @Test
    fun 줄바꿈과_쉼표로_붙여넣은_여러_키를_중복과_오류를_걸러_추출한다() {
        val raw = """
            AIzaSyDummyKeyOne1234567890R4EA
            short_key, AIzaSyDummyKeyTwo1234567890B9K2;
            AIzaSyDummyKeyOne1234567890R4EA   AQ.Ab8DummyKeyThree1234567890Z7M1
        """.trimIndent()
        val parsed = GeminiKeyPool.parseInput(raw)
        assertEquals(3, parsed.valid.size)
        assertEquals(1, parsed.invalid)
        assertEquals("R4EA", GeminiKeyPool.tailOf(parsed.valid[0]))
        assertEquals("B9K2", GeminiKeyPool.tailOf(parsed.valid[1]))
        assertEquals("Z7M1", GeminiKeyPool.tailOf(parsed.valid[2]))
    }

    @Test
    fun 할당량_초과_시_다음_가용_키로_즉시_전환하고_모두_소진되면_중단한다() {
        val pool = GeminiKeyPool().apply { replaceAll(listOf(k1, k2, k3)) }
        val t0 = 10_000L

        assertEquals(k1, pool.selectAvailable(t0))
        assertTrue(pool.hasAvailable(t0))

        // 키 1 일일 한도 초과 -> 즉시 키 2로 전환
        val next1 = pool.markFailed("k1", GeminiKeyPool.DAILY_QUOTA_COOL_MS, "일일 한도(429)", t0)
        assertEquals(k2, next1)
        assertEquals(k2, pool.activeMeta())
        assertEquals(k2, pool.selectAvailable(t0 + 1_000L))

        // 키 2 분당 한도 초과 -> 즉시 키 3으로 전환
        val next2 = pool.markFailed("k2", GeminiKeyPool.RPM_QUOTA_COOL_MS, "분당 한도(429)", t0 + 1_000L)
        assertEquals(k3, next2)
        assertEquals(k3, pool.selectAvailable(t0 + 2_000L))

        // 키 3도 한도 초과 -> 가용 키 없음
        val next3 = pool.markFailed("k3", GeminiKeyPool.DAILY_QUOTA_COOL_MS, "일일 한도(429)", t0 + 2_000L)
        assertNull(next3)
        assertFalse(pool.hasAvailable(t0 + 3_000L))
        assertNull(pool.selectAvailable(t0 + 3_000L))

        // 키 2의 60초 쿨다운이 끝나면 키 2가 다시 자동 선택된다.
        val afterRpm = t0 + 1_000L + GeminiKeyPool.RPM_QUOTA_COOL_MS
        assertTrue(pool.hasAvailable(afterRpm))
        assertEquals(k2, pool.selectAvailable(afterRpm))
    }

    @Test
    fun 우선_사용_지정과_쿨다운_초기화와_목록_갱신_시_상태를_보존한다() {
        val pool = GeminiKeyPool().apply { replaceAll(listOf(k1, k2)) }
        val t0 = 5_000L
        pool.markFailed("k1", GeminiKeyPool.DAILY_QUOTA_COOL_MS, "일일 한도(429)", t0)
        assertEquals(k2, pool.activeMeta())

        // 키 3 추가 시 기존 키 1의 쿨다운과 키 2 활성 상태가 유지된다.
        pool.replaceAll(listOf(k1, k2, k3))
        val states = pool.states(t0 + 1_000L)
        assertEquals(3, states.size)
        assertTrue(states[0].coolingMs > 0L)
        assertEquals("일일 한도(429)", states[0].reason)
        assertTrue(states[1].active)

        // 키 1을 우선 사용으로 지정하면 쿨다운이 풀리고 활성 키가 된다.
        assertTrue(pool.prioritize("k1"))
        assertEquals(k1, pool.activeMeta())
        assertEquals(0L, pool.states(t0 + 1_000L)[0].coolingMs)

        // clearCooldowns 는 모든 키를 즉시 가용 상태로 돌린다.
        pool.markFailed("k1", GeminiKeyPool.DAILY_QUOTA_COOL_MS, "일일 한도(429)", t0 + 2_000L)
        pool.markFailed("k2", GeminiKeyPool.DAILY_QUOTA_COOL_MS, "일일 한도(429)", t0 + 2_000L)
        pool.markFailed("k3", GeminiKeyPool.DAILY_QUOTA_COOL_MS, "일일 한도(429)", t0 + 2_000L)
        assertFalse(pool.hasAvailable(t0 + 3_000L))
        pool.clearCooldowns()
        assertTrue(pool.hasAvailable(t0 + 3_000L))
    }

    @Test
    fun Vertex와_AI_Studio_키가_섞여도_각_키의_엔드포인트가_보존되고_전환된다() {
        val vertex = GeminiKeyMeta("kv", "V9X1", GeminiEndpoint.VERTEX_AI)
        val studio = GeminiKeyMeta("ks", "A3K2", GeminiEndpoint.AI_STUDIO)
        val pool = GeminiKeyPool().apply { replaceAll(listOf(vertex, studio)) }
        val t0 = 20_000L

        assertEquals(GeminiEndpoint.VERTEX_AI, pool.selectAvailable(t0)?.endpoint)
        val states = pool.states(t0)
        assertEquals(GeminiEndpoint.VERTEX_AI, states[0].endpoint)
        assertEquals(GeminiEndpoint.AI_STUDIO, states[1].endpoint)

        // Vertex 키가 일시 한도(RPM)에 걸리면 AI Studio 키로 자동 전환된다.
        val next = pool.markFailed("kv", GeminiKeyPool.RPM_QUOTA_COOL_MS, "분당 한도(429)", t0)
        assertEquals(studio, next)
        assertEquals(GeminiEndpoint.AI_STUDIO, pool.activeMeta()?.endpoint)

        // Vertex 키를 우선 사용으로 지정하면 맨 앞으로 올라가 재시작 후에도 1순위가 유지된다.
        assertTrue(pool.prioritize("kv"))
        assertEquals(listOf(vertex, studio), pool.orderedMetas())
        val reloaded = GeminiKeyPool().apply { replaceAll(pool.orderedMetas()) }
        assertEquals(vertex, reloaded.activeMeta())
        assertEquals(GeminiEndpoint.VERTEX_AI, reloaded.selectAvailable(t0)?.endpoint)
    }
}
