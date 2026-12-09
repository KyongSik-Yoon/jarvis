package com.ksyoon.jarvis

/** 저장된 Gemini API 키 하나의 공개 메타데이터(평문 키는 절대 담지 않는다). */
data class GeminiKeyMeta(
    val id: String,
    val tail: String,
    val endpoint: GeminiEndpoint = GeminiEndpoint.AI_STUDIO,
)

/** UI·진단 표시용 키 상태 스냅샷. */
data class GeminiKeyState(
    val id: String,
    val tail: String,
    val active: Boolean,
    val coolingMs: Long,
    val reason: String?,
    val endpoint: GeminiEndpoint = GeminiEndpoint.AI_STUDIO,
)

/**
 * 다중 Gemini API 키 풀의 선택·자동 전환·쿨다운 상태(안드로이드와 무관한 순수 로직).
 * 한 키가 429(할당량 초과)나 인증 오류를 만나면 즉시 쿨다운을 걸고 다음 가용 키로 전환한다.
 */
class GeminiKeyPool {
    private class Slot(
        val meta: GeminiKeyMeta,
        var coolUntilMs: Long = 0L,
        var reason: String? = null,
    )

    private val slots = ArrayList<Slot>()
    private var activeIndex = 0

    @Synchronized
    fun replaceAll(keys: List<GeminiKeyMeta>) {
        val prevCool = slots.associate { it.meta.id to (it.coolUntilMs to it.reason) }
        val prevActiveId = slots.getOrNull(activeIndex)?.meta?.id
        slots.clear()
        for (k in keys) {
            val prev = prevCool[k.id]
            slots += Slot(k, prev?.first ?: 0L, prev?.second)
        }
        activeIndex = if (slots.isEmpty()) 0
        else slots.indexOfFirst { it.meta.id == prevActiveId }.takeIf { it >= 0 } ?: 0
    }

    @Synchronized
    fun size(): Int = slots.size

    @Synchronized
    fun isEmpty(): Boolean = slots.isEmpty()

    @Synchronized
    fun activeMeta(): GeminiKeyMeta? = slots.getOrNull(activeIndex)?.meta

    @Synchronized
    fun hasAvailable(nowMs: Long): Boolean = slots.any { nowMs >= it.coolUntilMs }

    /** 현재 활성 키부터 순회하며 [exclude] 에 없고 쿨다운이 끝난 첫 키의 메타를 돌려준다. */
    @Synchronized
    fun selectAvailable(nowMs: Long, exclude: Set<String> = emptySet()): GeminiKeyMeta? {
        if (slots.isEmpty()) return null
        val n = slots.size
        val start = activeIndex.coerceIn(0, n - 1)
        for (offset in 0 until n) {
            val idx = (start + offset) % n
            val slot = slots[idx]
            if (slot.meta.id in exclude) continue
            if (nowMs >= slot.coolUntilMs) {
                slot.reason = null
                activeIndex = idx
                return slot.meta
            }
        }
        return null
    }

    /**
     * [id] 키에 [cooldownMs] 동안 쿨다운을 걸고, 다른 가용 키가 있으면 활성 키를 그쪽으로 즉시 전환해 돌려준다.
     * 모든 키가 쿨다운이면 null.
     */
    @Synchronized
    fun markFailed(id: String, cooldownMs: Long, reason: String, nowMs: Long): GeminiKeyMeta? {
        val idx = slots.indexOfFirst { it.meta.id == id }
        if (idx >= 0) {
            val slot = slots[idx]
            slot.coolUntilMs = maxOf(slot.coolUntilMs, nowMs + cooldownMs)
            slot.reason = reason
        }
        if (slots.isEmpty()) return null
        val n = slots.size
        val start = if (idx >= 0) (idx + 1) % n else activeIndex.coerceIn(0, n - 1)
        for (offset in 0 until n) {
            val cand = (start + offset) % n
            val slot = slots[cand]
            if (slot.meta.id != id && nowMs >= slot.coolUntilMs) {
                slot.reason = null
                activeIndex = cand
                return slot.meta
            }
        }
        return null
    }

    /** 사용자가 특정 키를 먼저 쓰겠다고 골랐다: 맨 앞으로 올리고 활성 키로 지정하며 그 키의 쿨다운을 푼다. */
    @Synchronized
    fun prioritize(id: String): Boolean {
        val idx = slots.indexOfFirst { it.meta.id == id }
        if (idx < 0) return false
        val slot = slots.removeAt(idx)
        slot.coolUntilMs = 0L
        slot.reason = null
        slots.add(0, slot)
        activeIndex = 0
        return true
    }

    /** 현재 우선순위 순서대로 키 메타 목록을 돌려준다(영구 저장용). */
    @Synchronized
    fun orderedMetas(): List<GeminiKeyMeta> = slots.map { it.meta }

    /** 모든 키의 쿨다운을 푼다(사용자가 직접 들어 보기를 눌렀을 때). */
    @Synchronized
    fun clearCooldowns() {
        slots.forEach {
            it.coolUntilMs = 0L
            it.reason = null
        }
    }

    @Synchronized
    fun states(nowMs: Long): List<GeminiKeyState> = slots.mapIndexed { idx, slot ->
        val remain = (slot.coolUntilMs - nowMs).coerceAtLeast(0L)
        GeminiKeyState(
            id = slot.meta.id,
            tail = slot.meta.tail,
            active = idx == activeIndex,
            coolingMs = remain,
            reason = if (remain > 0L) slot.reason else null,
            endpoint = slot.meta.endpoint,
        )
    }

    companion object {
        /** 일일 한도(per_day 429)는 60초마다 재시도하면 한 문장 중간에 목소리가 섞이므로 15분 쉰다. */
        const val DAILY_QUOTA_COOL_MS = 15 * 60_000L

        /** 분당 한도(RPM 429) 등 일시 한도는 60초 쉰다. */
        const val RPM_QUOTA_COOL_MS = 60_000L

        /** 잘못된 키·권한 오류(400/401/403)는 30분 쉰다. */
        const val AUTH_ERROR_COOL_MS = 30 * 60_000L

        /** 키 끝 4자리(로그·UI 식별용). */
        fun tailOf(key: String): String {
            val trimmed = key.trim()
            return if (trimmed.length <= 4) trimmed else trimmed.takeLast(4)
        }

        /**
         * 사용자 입력에서 하나 이상의 API 키를 뽑는다(줄바꿈·쉼표·세미콜론·공백 구분).
         * 유효하지 않은 토큰은 [ParsedKeys.invalid] 개수로 센다.
         */
        fun parseInput(raw: String): ParsedKeys {
            val tokens = raw.split(Regex("[\\s,;]+")).map { it.trim() }.filter { it.isNotEmpty() }
            val valid = LinkedHashSet<String>()
            var invalid = 0
            for (t in tokens) {
                if (t.length >= 20 && t.none { it.isWhitespace() }) valid += t
                else invalid++
            }
            return ParsedKeys(valid.toList(), invalid)
        }

        fun cooldownFor(err: GeminiError): Pair<Long, String> = when {
            err.isDailyQuota -> DAILY_QUOTA_COOL_MS to "일일 한도(429)"
            err.isQuota -> RPM_QUOTA_COOL_MS to "분당 한도(429)"
            else -> AUTH_ERROR_COOL_MS to "키 오류(${err.status})"
        }
    }
}

data class ParsedKeys(val valid: List<String>, val invalid: Int)
