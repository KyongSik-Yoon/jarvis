package com.ksyoon.jarvis

import org.json.JSONObject

/** 폰이 먼저 알릴 일 하나: 세션이 끝났거나, 사람 확인을 기다리며 멈췄다. */
data class Notice(
    val id: String,
    val kind: Kind,
    /** 어느 공간인지(workspace 이름)와 세션 이름, 그리고 위쪽 타이틀(사용자/auto-title). 말할 때 세션을 가리키는 데 쓴다. */
    val where: String,
    val name: String,
    /** 자비스 세션인지. 그 세션의 말은 음성용이라 내용을 그대로 읽는다. */
    val jarvis: Boolean,
    /** 확인 필요면 무엇을 묻는지, 작업 완료면 마지막 응답 원문(요약 입력용; 자비스 세션은 그대로 읽는다). */
    val detail: String?,
    val title: String = "",
    /** 보고 요약이 이미 준비됐으면 그 문장(null 이면 아직 미요약, 빈 문자열이면 요약 없음 확정). */
    val summary: String? = null,
) {
    enum class Kind { DONE, BLOCKED }
}

/**
 * 사용자 차례·이어 듣기·말하기 중에 도착한 보고 알림을 순서대로 보관하는 큐.
 * 같은 세션([Notice.id])의 알림이 대기 중 여러 번 쌓이면 기존 항목을 최신 상태로 교체해 마지막 것만 남긴다.
 */
class NoticeQueue {
    private val items = LinkedHashMap<String, Notice>()
    private var anonymousSeq = 0

    val size: Int get() = items.size
    val isEmpty: Boolean get() = items.isEmpty()

    fun enqueue(notices: List<Notice>) {
        for (n in notices) enqueue(n)
    }

    fun enqueue(notice: Notice) {
        val key = if (notice.id.isNotBlank()) "id:${notice.id}" else "anon:${++anonymousSeq}"
        items[key] = notice
    }

    /** 가장 먼저 대기한 알림 하나를 꺼낸다. 비어 있으면 null. */
    fun poll(): Notice? {
        val it = items.entries.iterator()
        if (!it.hasNext()) return null
        val first = it.next().value
        it.remove()
        return first
    }

    /** 주어진 세션 ID([Notice.id])에 해당하는 대기 알림을 큐에서 제거하고 제거된 건수를 돌려준다. */
    fun removeByIds(ids: Set<String>): Int {
        if (ids.isEmpty() || items.isEmpty()) return 0
        var removed = 0
        for (id in ids) {
            if (id.isNotBlank() && items.remove("id:$id") != null) removed++
        }
        return removed
    }

    fun clear() {
        items.clear()
    }
}

/**
 * 이벤트 스트림의 프레임을 받아, 직전에 알던 상태와 견줘 알릴 것을 고른다. Agent World 의 푸시 알림과 같은 규칙이다
 * (`server/push.ts` 의 `observe`): 처음 본 스냅샷과 처음 보는 세션은 알리지 않고, 압축으로 끝난 것도 알리지 않는다.
 * 하나만 다르다 — `working → idle` 도 끝난 것으로 본다. PC 에 열어 둔 채 자리를 뜬 탭은 `done` 을 거치지 않는다.
 *
 * 상태는 연결이 끊겼다 붙어도 들고 있는다: 다시 붙어 받은 전체 스냅샷과 견주면 그사이 끝난 것이 나온다.
 */
class Announcer(
    private val skipWorkerDone: () -> Boolean = { false },
    private val targetName: () -> String = { Turn.NAME },
) {
    /**
     * 한 프레임에서 새로 알릴 항목([notices]), 이전 보류 알림·요약을 즉시 폐기해야 하는 세션 ID([invalidatedIds]),
     * 그리고 프로젝트 워커 완료 보고 건너뛰기 옵션으로 생략된 세션 ID([skippedWorkerIds]).
     * 세션이 다시 작업 중(`working`)으로 돌아가거나, 목록에서 사라졌거나, 확인 대기(`blocked`)가 취소(`idle`)된 경우 무효화한다.
     */
    data class Observation(
        val notices: List<Notice>,
        val invalidatedIds: Set<String>,
        val skippedWorkerIds: Set<String> = emptySet(),
    )

    private data class ReplyMark(
        val reply: String,
        val lastTextAt: String?,
        val logUpdatedAt: Double?,
    )

    private val statuses = HashMap<String, String>()
    private val replyMarks = HashMap<String, ReplyMark>()
    /** 최상위 `projects` 배열이 실린 프레임(`mode=full` 등)에서 추출한 세션별 프로젝트 역할 캐시. */
    private val projectRoles = HashMap<String, String>()
    private var primed = false

    /** [kind] 는 "snapshot"(전체) 또는 "patch"(바뀐 세션만). */
    fun feed(kind: String, frame: JSONObject): List<Notice> = observe(kind, frame).notices

    /** [kind] 는 "snapshot"(전체) 또는 "patch"(바뀐 세션만). 새 알림과 보류 알림 무효화 대상 세션 ID를 함께 반환한다. */
    fun observe(kind: String, frame: JSONObject): Observation {
        updateProjectRoles(kind, frame)
        val out = ArrayList<Notice>()
        val invalidated = LinkedHashSet<String>()
        var skippedWorkers: LinkedHashSet<String>? = null
        val agents = frame.optJSONArray("agents")
        val seen = HashSet<String>()
        for (i in 0 until (agents?.length() ?: 0)) {
            val a = agents!!.getJSONObject(i)
            val id = a.optString("id")
            val status = a.optString("status")
            seen += id
            val before = statuses.put(id, status)
            val currentReply = extractReplyMark(a)
            val prevReply = replyMarks[id]
            // `working`·`blocked` 중에는 최종 응답이 상태 전환보다 먼저 로그에 적힐 수 있으므로 확정 응답 흔적을 덮어쓰지 않는다.
            if (status == "done" || status == "idle") {
                if (currentReply != null) replyMarks[id] = currentReply else replyMarks.remove(id)
            }
            if (primed && id.isNotBlank()) {
                // 이미 새 턴 작업에 돌입했거나 확인 대기 창이 닫혔으면 이전 턴의 보류 알림은 더 이상 유효하지 않다.
                if (status == "working" || (before == "blocked" && status == "idle")) {
                    invalidated += id
                }
            }
            if (!primed || before == null || before == status || a.optBoolean("compacted")) continue
            val what = when {
                status == "blocked" -> Notice.Kind.BLOCKED
                (status == "done" || (status == "idle" && before == "working")) &&
                    !isCompacted(a) &&
                    !isStaleReply(prevReply, currentReply) -> Notice.Kind.DONE
                else -> continue
            }
            val n = notice(a, what)
            // 프로젝트 소속 워커의 일반 완료(DONE)만 건너뛰며, 확인 대기(BLOCKED)·반장(leader)·단독·상주 자비스 세션은 그대로 알린다.
            if (what == Notice.Kind.DONE && !n.jarvis && skipWorkerDone() && isProjectWorker(a, id)) {
                if (id.isNotBlank()) {
                    if (skippedWorkers == null) skippedWorkers = LinkedHashSet()
                    skippedWorkers.add(id)
                }
                continue
            }
            out += n
        }
        // 사라진 세션은 잊고 보류 알림도 무효화한다. 패치는 지금 있는 세션 전부를 `order` 로 싣고, 스냅샷은 세션을 다 싣는다.
        val present = frame.optJSONArray("order")?.let { o -> (0 until o.length()).map(o::optString).toSet() }
            ?: seen.takeIf { kind == "snapshot" }
        if (present != null) {
            if (primed) {
                for (id in statuses.keys) {
                    if (id.isNotBlank() && id !in present) invalidated += id
                }
            }
            statuses.keys.retainAll(present)
            replyMarks.keys.retainAll(present)
        }
        if (kind == "snapshot") primed = true
        return Observation(out, invalidated, skippedWorkers ?: emptySet())
    }

    /** 최상위 `projects` 배열이 포함된 프레임에서만 O(프로젝트+멤버)로 역할 캐시를 갱신한다(`mode=watch` 패치는 즉시 통과). */
    private fun updateProjectRoles(kind: String, frame: JSONObject) {
        if (frame.has("projects")) {
            projectRoles.clear()
            val projects = frame.optJSONArray("projects") ?: return
            for (i in 0 until projects.length()) {
                val p = projects.optJSONObject(i) ?: continue
                val coord = p.optString("coordinatorPaneId").trim()
                if (coord.isNotEmpty()) projectRoles[coord] = ROLE_LEADER
                val members = p.optJSONArray("members") ?: continue
                for (j in 0 until members.length()) {
                    val memberId = members.optJSONObject(j)?.optString("paneId")?.trim().orEmpty()
                    if (memberId.isNotEmpty() && projectRoles[memberId] != ROLE_LEADER) {
                        projectRoles[memberId] = ROLE_WORKER
                    }
                }
            }
        } else if (kind == "snapshot") {
            projectRoles.clear()
        }
    }

    /** `mode=watch` 의 `projectRole` 필드를 우선 판별하고, 없으면 `projects` 캐시로 프로젝트 워커 여부를 O(1) 확인한다. */
    private fun isProjectWorker(a: JSONObject, id: String): Boolean {
        val inlineRole = a.optString("projectRole").trim().lowercase()
        if (inlineRole == ROLE_WORKER) return true
        if (inlineRole == ROLE_LEADER) return false
        return id.isNotBlank() && projectRoles[id] == ROLE_WORKER
    }

    /**
     * 자동·수동 컴팩션 직후의 완료/대기 전이인지 판별한다.
     * `agent-world` 는 이미 확인된(`idle`) 세션이나 PC 탭이 열린 세션의 컴팩션에서 `compacted` 대신
     * `summarized=true` 만 싣고 `working → idle` 로 내려보내며, Claude 의 `compact_boundary` 직후에는
     * `recent` 끝 항목이 `compact` 로 먼저 적힌다. 이때 `lastReply` 는 직전 응답 그대로이므로 다시 읽으면 안 된다.
     */
    private fun isCompacted(a: JSONObject): Boolean {
        if (a.optBoolean("compacted") || a.optBoolean("summarized") || a.optBoolean("lastCompact")) return true
        val recent = a.optJSONArray("recent") ?: return false
        if (recent.length() == 0) return false
        return recent.optJSONObject(recent.length() - 1)?.optString("kind") == "compact"
    }

    private fun extractReplyMark(a: JSONObject): ReplyMark? {
        val reply = a.optString("lastReply").ifBlank { null } ?: return null
        var lastTextAt = a.optString("lastTextAt").ifBlank { null }
        if (lastTextAt == null) {
            val recent = a.optJSONArray("recent")
            if (recent != null) {
                for (i in recent.length() - 1 downTo 0) {
                    val item = recent.optJSONObject(i) ?: continue
                    if (item.optString("kind") == "text") {
                        lastTextAt = item.optString("at").ifBlank { null }
                        break
                    }
                }
            }
        }
        val logUpdatedAt = if (a.has("logUpdatedAt") && !a.isNull("logUpdatedAt")) {
            a.optDouble("logUpdatedAt").takeUnless(Double::isNaN)
        } else {
            null
        }
        return ReplyMark(reply, lastTextAt, logUpdatedAt)
    }

    /**
     * PC 재시작·세션 복원 등으로 `state_change_seq` 가 초기화되어 `idle → done` 또는 `working → done` 전이가
     * 다시 발생하더라도, 이미 본 `lastReply` 와 마지막 `text` 시각(또는 `logUpdatedAt`)이 그대로라면 묵은 응답이다.
     */
    private fun isStaleReply(prev: ReplyMark?, now: ReplyMark?): Boolean {
        if (prev == null || now == null || prev.reply != now.reply) return false
        if (prev.lastTextAt != null && now.lastTextAt != null) {
            return now.lastTextAt <= prev.lastTextAt
        }
        if (prev.logUpdatedAt != null && now.logUpdatedAt != null) {
            return now.logUpdatedAt <= prev.logUpdatedAt
        }
        return false
    }

    private fun notice(a: JSONObject, kind: Notice.Kind): Notice {
        val jarvis = a.optString("name") == Turn.normalizeName(targetName())
        val detail = when {
            kind == Notice.Kind.BLOCKED -> waitingFor(a.optJSONObject("pending"), a.optJSONObject("ask"))
            else -> a.optString("lastReply").ifBlank { null }
        }
        return Notice(
            id = a.optString("id"),
            kind = kind,
            where = a.optString("workspaceLabel"),
            name = a.optString("name"),
            jarvis = jarvis,
            detail = detail,
            title = a.optString("title"),
        )
    }

    companion object {
        private const val LIST_UP_TO = 3
        private const val TITLE_CHARS = 48
        private const val MAX_OPTIONS_TO_READ = 5
        private const val ROLE_LEADER = "leader"
        private const val ROLE_WORKER = "worker"

        /** 사람에게 묻는 것이면 그 질문과 선택지(Claude `pending` · AGY `ask` 모두 지원), 도구 실행 허락이면 어떤 도구인지. 명령 줄 자체는 소리로 읽을 글이 아니다. */
        internal fun waitingFor(pending: JSONObject?, ask: JSONObject? = null): String? {
            formatQuestions(ask?.optJSONArray("questions"))?.let { return it }
            pending ?: return null
            formatQuestions(pending.optJSONArray("questions"))?.let { return it }
            if (pending.optBoolean("asksUser")) return pending.optString("detail").ifBlank { null }
            return pending.optString("tool").ifBlank { null }?.let { "$it 실행을 허락할지 기다립니다" }
        }

        /** `questions` 배열에서 첫 질문과 선택지 라벨, 추가 질문 건수를 음성용 원문으로 조합한다. */
        internal fun formatQuestions(questions: org.json.JSONArray?): String? {
            if (questions == null || questions.length() == 0) return null
            var first: JSONObject? = null
            var questionText: String? = null
            var validCount = 0
            for (i in 0 until questions.length()) {
                val item = questions.optJSONObject(i) ?: continue
                val q = item.optString("question").trim()
                if (q.isNotEmpty()) {
                    validCount++
                    if (first == null) {
                        first = item
                        questionText = q
                    }
                }
            }
            val qText = questionText ?: return null
            val labels = ArrayList<String>()
            val opts = first?.optJSONArray("options")
            if (opts != null) {
                for (i in 0 until opts.length()) {
                    val label = opts.optJSONObject(i)?.optString("label")?.trim().orEmpty()
                    if (label.isNotEmpty()) labels += label
                }
            }
            val sb = StringBuilder(qText)
            if (labels.isNotEmpty()) {
                val hasEnd = qText.last() in charArrayOf('.', '?', '？', '!', '…', '。')
                sb.append(if (hasEnd) " " else ". ")
                val shown = labels.take(MAX_OPTIONS_TO_READ)
                val listed = shown.mapIndexed { idx, label -> "${idx + 1}번 $label" }.joinToString(", ")
                sb.append("선택지는 ").append(listed)
                val extraOpts = labels.size - shown.size
                if (extraOpts > 0) sb.append(" 외 ${extraOpts}개")
                sb.append("입니다.")
            }
            if (validCount > 1) {
                val hasEnd = sb.last() in charArrayOf('.', '?', '？', '!', '…', '。')
                sb.append(if (hasEnd) " " else ". ")
                sb.append("외 질문 ${validCount - 1}건이 더 있습니다.")
            }
            return sb.toString()
        }

        /**
         * 한꺼번에 알릴 것들을 한 번에 말할 글로. 자비스 세션의 것은 여기 넣지 않는다(그 답을 그대로 읽는다).
         * 다른 세션의 원문([Notice.detail])은 그대로 읽지 않고, 단건 응답에 [summary](또는 [Notice.summary])가
         * 준비된 경우 세션 이름 뒤에 바로 이어 읽으며, 요약이 없을 때만 응답 도착 안내를 덧붙인다.
         */
        fun phrase(notices: List<Notice>, summary: String? = null): String {
            val blocked = notices.filter { it.kind == Notice.Kind.BLOCKED }
            val done = notices.filter { it.kind == Notice.Kind.DONE }
            val parts = ArrayList<String>()
            when {
                blocked.size == 1 -> {
                    val sum = (summary ?: blocked[0].summary)
                        ?.let { Speakable.clean(it, NoticeSummary.SUMMARY_MAX_CHARS) }
                        ?.ifBlank { null }
                    val detail = sum ?: blocked[0].detail?.let { NoticeSummary.fallbackBlockedExcerpt(it) }?.ifBlank { null }
                    parts += listOfNotNull(
                        "${who(blocked[0])}, 확인을 기다립니다.",
                        detail,
                    ).joinToString(" ")
                }
                blocked.size in 2..LIST_UP_TO -> parts += "확인을 기다리는 세션이 ${blocked.size}개 있습니다. ${blocked.joinToString(". ") { who(it) }}."
                blocked.size > LIST_UP_TO -> parts += "확인을 기다리는 세션이 ${blocked.size}개 있습니다."
            }
            when {
                done.size == 1 -> {
                    val sum = (summary ?: done[0].summary)
                        ?.let { Speakable.clean(it, NoticeSummary.SUMMARY_MAX_CHARS) }
                        ?.ifBlank { null }
                    parts += if (sum != null) "${who(done[0])}, $sum" else "${who(done[0])}, 응답이 도착했습니다."
                }
                done.size in 2..LIST_UP_TO -> parts += "세션 ${done.size}개에서 응답이 왔습니다. ${done.joinToString(". ") { who(it) }}."
                done.size > LIST_UP_TO -> parts += "세션 ${done.size}개에서 응답이 왔습니다."
            }
            return parts.joinToString(" ")
        }

        /**
         * 세션을 부를 이름. 사용자가 붙이거나 auto-title 플러그인이 만든 위쪽 `title` 이 있으면 우선 쓰고,
         * 없거나 기본 세션 이름(`agy-5` 등)과 똑같으면 `"공간의 세션"`으로 구분한다.
         * 이름은 영문·숫자가 섞인 아무 글이라 받침에 따라 갈리는 조사(이/가)를 붙이지 않고 뒤를 쉼표로 끊는다.
         */
        /** HUD 하단 세션 목록에서 사용자가 특정 세션을 직접 터치했을 때 읽어 줄 문구를 만든다. */
        fun sessionReadPhrase(session: HudSession, summary: String? = null): String {
            val label = sessionLabel(session.where, session.name, session.title)
            val isBlocked = session.status == HudSession.Status.BLOCKED || !session.waitingFor.isNullOrBlank()
            if (isBlocked) {
                val sum = summary?.let { Speakable.clean(it, NoticeSummary.SUMMARY_MAX_CHARS) }?.ifBlank { null }
                val detail = sum ?: session.waitingFor?.let { NoticeSummary.fallbackBlockedExcerpt(it) }?.ifBlank { null }
                return listOfNotNull("$label, 확인을 기다립니다.", detail).joinToString(" ")
            }
            val sum = summary?.let { Speakable.clean(it, NoticeSummary.SUMMARY_MAX_CHARS) }?.ifBlank { null }
            if (sum != null) {
                return if (session.status == HudSession.Status.WORKING) {
                    "$label, 현재 작업 중입니다. 마지막 응답은, $sum"
                } else {
                    "$label, $sum"
                }
            }
            return if (session.status == HudSession.Status.WORKING) {
                "$label, 현재 작업 중입니다. 아직 읽을 응답이 없습니다."
            } else {
                "$label, 아직 읽을 응답이 없습니다."
            }
        }

        private fun who(n: Notice): String = sessionLabel(n.where, n.name, n.title)

        private fun sessionLabel(where: String, name: String, title: String): String {
            val cleanTitle = title.trim().replace(Regex("\\s+"), " ")
            if (cleanTitle.isNotBlank() && !cleanTitle.equals(name, ignoreCase = true)) {
                return cleanTitle.take(TITLE_CHARS).trimEnd()
            }
            return when {
                where.isNotBlank() && name.isNotBlank() -> "${where}의 $name"
                else -> where.ifBlank { name }.ifBlank { "이름 없는 세션" }
            }
        }
    }
}
