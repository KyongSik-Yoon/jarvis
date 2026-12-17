package com.ksyoon.jarvis

import org.json.JSONObject

/** 세션이 한 일 하나(Agent World 의 `Activity`): 사용자 말(user), 도구 호출(tool), 세션이 쓴 글(text). */
data class Act(val kind: String, val text: String, val at: String = "")

/** 자비스 세션의 지금 모습. Agent World 스냅샷의 `AgentView` 에서 필요한 것만. */
data class SessionView(
    val id: String,
    val status: String,
    val lastPrompt: String?,
    val lastReply: String?,
    val logUpdatedAt: Double?,
    val recent: List<Act>,
    /** 세션이 사용자 답을 기다리며 멈춰 있을 때 그 질문이나 요청. */
    val pending: String?,
    /** 로그의 마지막 사건이 컴팩션(대화 요약)인지. 이때 `lastReply` 는 직전 응답 그대로다. */
    val compacted: Boolean = false,
) {
    companion object {
        fun from(a: JSONObject): SessionView {
            val recent = a.optJSONArray("recent")
            val acts = (0 until (recent?.length() ?: 0)).map { i ->
                recent!!.getJSONObject(i).let { Act(it.optString("kind"), it.optString("text"), it.optString("at")) }
            }
            return SessionView(
                id = a.getString("id"),
                status = a.optString("status"),
                lastPrompt = a.optString("lastPrompt").ifEmpty { null },
                lastReply = a.optString("lastReply").ifEmpty { null },
                logUpdatedAt = if (a.has("logUpdatedAt") && !a.isNull("logUpdatedAt")) a.getDouble("logUpdatedAt") else null,
                recent = acts,
                pending = extractPendingPrompt(a),
                compacted = a.optBoolean("compacted") || a.optBoolean("summarized") || acts.lastOrNull()?.kind == "compact",
            )
        }

        /** Claude 의 `pending` 과 Antigravity(`agy`) 의 `ask` 카드 질문 중 사용자 확인 문구를 뽑는다. */
        internal fun extractPendingPrompt(a: JSONObject): String? {
            val askQuestion = a.optJSONObject("ask")
                ?.optJSONArray("questions")
                ?.optJSONObject(0)
                ?.optString("question")
                ?.ifBlank { null }
            if (askQuestion != null) return askQuestion
            val pending = a.optJSONObject("pending") ?: return null
            val pendingQuestion = pending.optJSONArray("questions")
                ?.optJSONObject(0)
                ?.optString("question")
                ?.ifBlank { null }
            return pendingQuestion ?: pending.optString("detail").ifBlank { null }
        }
    }
}

/** 보내기 직전에 잡아 둔 기준: 무엇을 보냈고, 그때 세션 로그·직전 응답이 어디까지였는지. */
data class Baseline(
    val sent: String,
    val logUpdatedAt: Double?,
    val previousReply: String? = null,
    val previousLastTextAt: String? = null,
    val previousRecent: List<Act> = emptyList(),
) {
    companion object {
        fun from(sent: String, session: SessionView): Baseline = Baseline(
            sent = sent,
            logUpdatedAt = session.logUpdatedAt,
            previousReply = session.lastReply?.ifBlank { null },
            previousLastTextAt = session.recent.lastOrNull { it.kind == "text" }?.at?.ifBlank { null },
            previousRecent = session.recent,
        )
    }
}

sealed interface Outcome {
    /** 아직 일하는 중이거나, 보낸 말이 아직 세션에 닿지 않았다. */
    data object Waiting : Outcome

    /** 턴이 끝났고 세션이 쓴 글이 있다. */
    data class Reply(val text: String) : Outcome

    /**
     * 턴은 끝났다는데 로그의 마지막이 세션의 글이 아니다 — 상태가 로그보다 한 박자 먼저 온 것일 수 있다. 잠깐 더 본 뒤에도
     * 그대로면, 이 턴에서 쓴 글이 있었으면 그것([fallback])을, 없었으면 [NoText] 를 낸다.
     */
    data class Unsettled(val fallback: String?) : Outcome

    /** 턴이 끝났고 세션이 쓴 글이 없다. */
    data object NoText : Outcome

    /** 세션이 사용자 답을 기다리며 멈췄다(질문, 권한 확인). */
    data class NeedsInput(val what: String?) : Outcome

    /** 세션이 사라졌다. */
    data object Gone : Outcome

    /** 이 말이 세션에 닿은 뒤, 턴이 끝나기 전에 다른 말이 마지막 지시가 됐다. 답은 그 말의 턴에 합쳐져 나온다. */
    data object Superseded : Outcome
}

/**
 * 보낸 말에 대한 턴이 끝났는지를 **기준과 지금 모습만으로** 가린다. 이벤트가 온 순서에 기대지 않는다 —
 * 스트림이 끊겼다 붙으면 중간이 빠진 전체 스냅샷이 다시 오기 때문이다.
 *
 * 실제 스트림(2026-12-07)에서 본 함정 둘을 피한다:
 * - 프롬프트가 닿는 순간 Agent World 가 직전 턴을 "봤음"으로 바꾸면서 `idle` 이 한 번 온다. 이때 `lastReply` 는
 *   아직 **직전** 답이고 상태가 바뀐 시각도 새것이다. 로그는 그대로이므로 로그가 움직였는지로 거른다.
 * - `lastReply` 는 새 프롬프트에 지워지지 않고, 일하는 중에는 중간 글로 덮인다. 턴이 끝난 뒤에만 읽는다.
 *
 * 같이 확인한 것: 도구를 여러 번 쓰는 긴 턴에서도 중간에 `done`·`idle` 은 오지 않았고, 세션이 일하는 중에 보낸 말은
 * 줄을 섰다가(`queued`) 받아들여질 때 `lastPrompt` 가 그 말로 바뀌었다.
 */
object Turn {
    const val NAME = "jarvis"

    /** 설정 화면에서 고를 수 있는 상주 대상 세션 후보(이름 기준 중복 개수 포함). */
    data class TargetCandidate(
        val name: String,
        val vendor: String,
        val where: String,
        val title: String,
        val status: String,
        val count: Int = 1,
        val twin: Boolean = false,
    )

    sealed interface Pick {
        data class Found(val agent: JSONObject) : Pick
        data object None : Pick
        data class Many(val count: Int) : Pick
    }

    /** 사용자가 입력·저장한 대상 세션 이름을 정리한다(비어 있으면 기본값 `jarvis`). */
    fun normalizeName(raw: String?): String = raw?.trim().orEmpty().ifEmpty { NAME }

    /** 스냅샷의 세션들 중 대상 상주 세션([targetName]). 이름으로 찾고, 없거나 여럿이면 고르지 않는다. */
    fun pick(agents: List<JSONObject>, targetName: String = NAME): Pick {
        val target = normalizeName(targetName)
        val named = agents.filter { it.optString("name") == target }
        return when (named.size) {
            0 -> Pick.None
            1 -> Pick.Found(named[0])
            else -> Pick.Many(named.size)
        }
    }

    /**
     * 스냅샷에서 이름이 있는 세션들을 상주 대상 후보 목록으로 정리한다.
     * 현재 선택된 세션 → `jarvis` 접두사 세션 → 최근 갱신 순으로 정렬하며, 같은 이름이 여럿이면 개수([TargetCandidate.count])를 함께 남긴다.
     */
    fun candidates(agents: List<JSONObject>, currentTarget: String = NAME): List<TargetCandidate> {
        val target = normalizeName(currentTarget)
        val grouped = LinkedHashMap<String, MutableList<JSONObject>>()
        for (a in agents) {
            val name = a.optString("name").trim()
            if (name.isEmpty()) continue
            grouped.getOrPut(name) { ArrayList() } += a
        }
        return grouped.entries.map { (name, list) ->
            val rep = list.maxByOrNull { it.optDouble("logUpdatedAt", 0.0).takeUnless(Double::isNaN) ?: 0.0 } ?: list[0]
            TargetCandidate(
                name = name,
                vendor = rep.optString("vendor").trim(),
                where = rep.optString("workspaceLabel").trim(),
                title = rep.optString("title").trim(),
                status = rep.optString("status").trim(),
                count = list.size,
                twin = rep.optBoolean("twin", false),
            ) to (rep.optDouble("logUpdatedAt", 0.0).takeUnless(Double::isNaN) ?: 0.0)
        }.sortedWith(
            compareBy<Pair<TargetCandidate, Double>>(
                { if (it.first.name == target) 0 else 1 },
                { if (it.first.name.startsWith(NAME, ignoreCase = true)) 0 else 1 },
            ).thenByDescending { it.second }.thenBy { it.first.name },
        ).map { it.first }
    }

    /**
     * Twin 모드(`twin == true`) 세션에 보낼 프롬프트를 `/twin` 형식으로 감싼다.
     * 이미 `/`나 `!`로 시작하는 명령·슬래시 프롬프트는 그대로 돌려준다.
     */
    fun formatTwinPrompt(prompt: String, effort: String?): String {
        val trimmed = prompt.trimStart()
        if (trimmed.isEmpty() || trimmed.startsWith("/") || trimmed.startsWith("!")) return prompt
        return when (val level = effort?.trim()?.lowercase()) {
            "low", "medium", "high" -> "/twin -t $level $prompt"
            else -> "/twin $prompt"
        }
    }

    fun judge(base: Baseline, now: SessionView?): Outcome {
        if (now == null) return Outcome.Gone
        if (now.status == "blocked") return Outcome.NeedsInput(now.pending)
        if (now.status != "done" && now.status != "idle") return Outcome.Waiting
        if (now.compacted || now.recent.lastOrNull()?.kind == "compact") return Outcome.Waiting
        if (!landed(base, now)) return Outcome.Waiting
        val reply = now.lastReply?.ifBlank { null }
        if (reply != null && isStaleReply(base, now, reply)) {
            // 직전 턴의 응답이 그대로 남아 있다. 새 프롬프트가 recent 에 아직 없거나 직전 text 가 끝이면 아직 진행 전이다.
            if (!hasPromptInRecent(base, now) || now.recent.lastOrNull()?.kind == "text") return Outcome.Waiting
            return Outcome.Unsettled(null)
        }
        return if (reply != null && now.recent.lastOrNull()?.kind == "text") Outcome.Reply(reply)
        else Outcome.Unsettled(reply.takeIf { wroteAfterPrompt(now.recent) })
    }

    /** 지금 보이는 [reply] 가 요청을 보내기 전(직전 턴)에 쓰였던 묵은 응답인지 판별한다. */
    private fun isStaleReply(base: Baseline, now: SessionView, reply: String): Boolean {
        val nowLastTextAt = now.recent.lastOrNull { it.kind == "text" }?.at?.ifBlank { null }
        if (base.previousLastTextAt != null && nowLastTextAt != null && nowLastTextAt <= base.previousLastTextAt) {
            return true
        }
        if (base.previousReply != null && reply == base.previousReply) {
            if (base.previousRecent.isNotEmpty() && now.recent == base.previousRecent) return true
            if (now.recent.any { it.kind == "user" } && !hasPromptInRecent(base, now)) return true
        }
        return false
    }

    private fun hasPromptInRecent(base: Baseline, now: SessionView): Boolean {
        val lastUser = now.recent.lastOrNull { it.kind == "user" } ?: return false
        return samePrompt(lastUser.text, base.sent)
    }

    /** 보낸 말이 세션에 닿아 지금의 마지막 지시인지: 로그가 기준보다 움직였고 마지막 지시가 그 말이다. */
    fun landed(base: Baseline, now: SessionView): Boolean {
        val logMoved = now.logUpdatedAt != null && (base.logUpdatedAt == null || now.logUpdatedAt > base.logUpdatedAt)
        return logMoved && samePrompt(now.lastPrompt, base.sent)
    }

    /** 마지막 사용자 말 뒤에 세션이 쓴 글이 있는지. 최근 활동은 16개만 오므로 사용자 말이 밀려나 없을 수도 있다. */
    internal fun wroteAfterPrompt(recent: List<Act>): Boolean {
        for (act in recent.asReversed()) {
            if (act.kind == "text") return true
            if (act.kind == "user") return false
        }
        return false
    }

    /**
     * 세션의 마지막 지시가 보낸 말인지. Agent World 가 스스로 견주는 방식과 같게 본다: 공백을 다 빼고 앞 40자 —
     * 세션 로그에는 줄바꿈이 사라지거나 뒤가 잘려 "…" 가 붙은 꼴로 적히기도 한다.
     * 기존 비교가 일치하지 않을 때만 `/twin` 접두사와 인라인 옵션을 떼고 다시 비교한다.
     * `agent-world` 가 `/twin` 만 먼저 떼고 옵션(`-t low` 등)을 남긴 경우에도 `sent` 가 `/twin` 으로 시작할 때에 한해
     * `last` 앞의 Twin 옵션 토큰을 함께 벗겨 비교한다.
     */
    internal fun samePrompt(last: String?, sent: String): Boolean {
        if (last == null) return false
        val cleanLast = last.removeSuffix("…")
        if (head(cleanLast) == head(sent)) return true
        val strippedSent = stripTwinPrefix(sent)
        val sentWasTwin = strippedSent != sent
        val strippedLast = stripTwinPrefix(cleanLast).let {
            if (it == cleanLast && sentWasTwin) stripTwinOptions(cleanLast) else it
        }
        return (strippedLast != cleanLast || sentWasTwin) &&
            strippedSent.isNotEmpty() &&
            head(strippedLast) == head(strippedSent)
    }

    private val TWIN_PREFIX_REGEX = Regex("""^/twin(?:\s+|$)""", RegexOption.IGNORE_CASE)
    private val TWIN_VALUE_OPTION_REGEX = Regex("""^(?:-t|--thinking|-m|--model|-c|--conv|-d|--device|--wait)(?:=\S+|\s+\S+)(?:\s+|$)""")
    private val TWIN_FLAG_OPTION_REGEX = Regex("""^(?:--temp|--no-agent)(?:\s+|$)""")

    private fun stripTwinPrefix(s: String): String {
        val trimmed = s.trimStart()
        val match = TWIN_PREFIX_REGEX.find(trimmed) ?: return s
        return stripTwinOptions(trimmed.substring(match.range.last + 1))
    }

    private fun stripTwinOptions(s: String): String {
        var rest = s.trimStart()
        while (rest.isNotEmpty()) {
            val opt = TWIN_VALUE_OPTION_REGEX.find(rest) ?: TWIN_FLAG_OPTION_REGEX.find(rest) ?: break
            rest = rest.substring(opt.range.last + 1).trimStart()
        }
        return rest
    }

    private fun head(s: String) = s.replace(Regex("\\s+"), "").take(40)
}

/**
 * 이벤트 스트림의 프레임을 받아 자비스 세션의 지금 모습을 따라가고, 턴이 끝나면 그 결과를 낸다.
 * 스트림이 끊겼다 다시 붙으면 [reconnected] 를 부른다 — 첫 프레임이 전체 스냅샷으로 다시 온다.
 */
class Follower(private val base: Baseline, private val paneId: String, private val settleMs: Long) {
    private var known = false
    private var current: JSONObject? = null
    private var unsettledSince = -1L
    private var landed = false
    var frames = 0
        private set

    fun reconnected() {
        known = false
    }

    /** [kind] 는 "snapshot"(전체), "patch"(바뀐 세션만), "keepalive". 턴이 끝났으면 결과, 아니면 null. */
    fun feed(kind: String, frame: JSONObject, nowMs: Long): Outcome? {
        if (kind != "keepalive") {
            frames++
            val mine = find(frame)
            when {
                kind == "snapshot" -> {
                    known = true
                    current = mine
                }
                mine != null -> current = mine
                // 패치의 `order` 는 지금 있는 세션 전부다. 거기 없으면 사라진 것.
                absent(frame) -> current = null
            }
        }
        // 전체 스냅샷을 받기 전에는 세션이 없는 것인지 아직 못 본 것인지 모른다.
        if (!known) return null
        val view = current?.let(SessionView::from)
        // 일하는 중에 뒤따라 보낸 말은 줄을 섰다가 같은 턴 안에서 받아들여진다. 그러면 이 말의 답은 따로 나오지 않는다.
        if (view != null) {
            if (Turn.landed(base, view)) landed = true else if (landed) return Outcome.Superseded
        }
        return when (val outcome = Turn.judge(base, view)) {
            is Outcome.Unsettled -> {
                if (unsettledSince < 0) unsettledSince = nowMs
                if (nowMs - unsettledSince < settleMs) null else outcome.fallback?.let(Outcome::Reply) ?: Outcome.NoText
            }
            else -> outcome.takeIf { it != Outcome.Waiting }.also { unsettledSince = -1L }
        }
    }

    private fun find(frame: JSONObject): JSONObject? {
        val agents = frame.optJSONArray("agents") ?: return null
        for (i in 0 until agents.length()) agents.getJSONObject(i).let { if (it.optString("id") == paneId) return it }
        return null
    }

    private fun absent(patch: JSONObject): Boolean {
        val order = patch.optJSONArray("order") ?: return false
        for (i in 0 until order.length()) if (order.optString(i) == paneId) return false
        return true
    }
}
