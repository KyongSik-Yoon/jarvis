package com.ksyoon.jarvis

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject

/** 사용자의 차례가 어디까지 왔는지. 듣는 중인지는 따로 든다([HudState.listening]). */
enum class UserTurn { NONE, CONFIRMING, SENDING }

/** 화면에 보이는 단계. 여럿이 함께 일어나면 위에 있는 것이 보인다 — [HudState.phase]. */
enum class Phase(val code: String, val ko: String) {
    LISTENING("LISTENING", "듣는 중"),
    CONFIRMING("CONFIRM", "곧 보냅니다 · 누르면 취소"),
    SENDING("TRANSMIT", "보내는 중"),
    SPEAKING("VOICE", "말하는 중"),
    THINKING("PROCESSING", "답을 기다리는 중"),
    IDLE("STANDBY", "대기 중"),
}

/**
 * HUD 가 그리는 것 한 벌. 대화의 각 부분(듣기, 전송 대기·전송, 답 기다리기, 말하기)이 자기 몫만 고치고,
 * 화면은 여기서 단계를 이끌어 낸다. 시각은 모두 [SystemClock.elapsedRealtime].
 */
data class HudState(
    val listening: Boolean = false,
    /** 듣기를 시작했지만 마이크가 아직 열리지 않았는지(차·이어폰 마이크는 통화 길로 바뀌는 데 1초 안팎이 걸린다). */
    val micOpening: Boolean = false,
    /** 답이 끝난 뒤 이어 듣기 마이크를 열기까지 짧은 대기 중인지(화면 꺼짐 방지 동기화용; phase 는 바꾸지 않는다). */
    val followUpPending: Boolean = false,
    val user: UserTurn = UserTurn.NONE,
    /** 전송을 기다리기 시작한 시각과 보낼 시각. 시계를 걸기 전에는 0. */
    val sendFrom: Long = 0L,
    val sendAt: Long = 0L,
    /** 폰이 보낸 말 중 답을 기다리는 것의 수. */
    val awaiting: Int = 0,
    /** 지금 소리로 읽고 있는 글과 읽기 시작한 시각, 엔진이 알려 준 읽은 위치(모르면 -1). */
    val speaking: String? = null,
    val speakingFrom: Long = 0L,
    val spokenTo: Int = -1,
    /** 외부(AudioTrack 재생 헤드)가 [spokenTo] 를 직접 갱신하는지. true 이면 첫 프레임 도달 전 시간 추정을 쓰지 않는다. */
    val externalSync: Boolean = false,
    /** 기기 TTS 폴백 시 시간 추정에 반영할 말하기 배속. */
    val speechRate: Float = 1f,
    /** "네, 보스."·"전달했습니다." 같은 짧은 시스템 확인 멘트인지(직전 실제 답변 [reply] 를 덮어쓰지 않는다). */
    val speakingTransient: Boolean = false,
    /** 사용자가 한 말(받아쓴 것)과 자비스가 한 마지막 말. 다음에 듣기 시작할 때까지 남는다. */
    val heard: String = "",
    val reply: String = "",
    /** 문제가 생겼다는 표시(호박색)가 이 시각까지. */
    val alertUntil: Long = 0L,
) {
    fun phase(): Phase = when {
        listening -> Phase.LISTENING
        user == UserTurn.CONFIRMING -> Phase.CONFIRMING
        user == UserTurn.SENDING -> Phase.SENDING
        speaking != null -> Phase.SPEAKING
        awaiting > 0 -> Phase.THINKING
        else -> Phase.IDLE
    }

    fun alert(now: Long): Boolean = alertUntil > now

    /** 화면이 보이는 창에서 활성 대화 진행 중이거나 상시 유지([alwaysOn]) 옵션이 켜져 있으면 화면 자동 꺼짐을 막는다. */
    fun keepScreenOn(alwaysOn: Boolean = false): Boolean = TurnPolicy.shouldKeepScreenOn(
        listening = listening,
        followUpPending = followUpPending,
        speaking = speaking != null,
        userTurn = user,
        awaiting = awaiting,
        alwaysOn = alwaysOn,
    )

    /** 전송까지 남은 몫(1 → 0). 시계를 걸기 전이면 1, 전송 대기가 아니면 0. */
    fun countdown(now: Long): Float = when {
        user != UserTurn.CONFIRMING -> 0f
        sendAt == 0L -> 1f
        else -> ((sendAt - now).toFloat() / (sendAt - sendFrom).coerceAtLeast(1)).coerceIn(0f, 1f)
    }

    /** 지금까지 읽은 글자 수. 엔진이 위치를 알려 주면 그것을, 아니면 시간으로 어림한다(외부 동기화 대기 중에는 0). */
    fun spokenChars(now: Long): Int {
        val text = speaking ?: return 0
        if (spokenTo >= 0) return spokenTo.coerceAtMost(text.length)
        if (externalSync) return 0
        val rate = speechRate.coerceIn(VoicePrefs.RATE_MIN, VoicePrefs.RATE_MAX)
        return ((now - speakingFrom).coerceAtLeast(0) * CHARS_PER_SECOND * rate / 1000f).toInt().coerceAtMost(text.length)
    }

    /** 단계 이름 두 줄: 작은 영문 표지와 한국어 설명. */
    fun label(now: Long): Pair<String, String> {
        val p = phase()
        return when {
            alert(now) && p != Phase.LISTENING -> "ALERT" to "확인이 필요합니다"
            p == Phase.LISTENING && micOpening -> "LINKING" to "마이크 여는 중"
            else -> p.code to p.ko
        }
    }

    /** 소리로 읽기 시작한다. 들은 말을 그대로 읽는 것과 짧은 시스템 확인 멘트는 자비스의 답([reply])으로 치지 않는다. 경고 중에 읽는 말은 그 경고의 설명이라 다 읽을 때까지 경고를 둔다. */
    fun startSpeaking(
        text: String,
        now: Long,
        externalSync: Boolean = false,
        speechRate: Float = 1f,
        transient: Boolean = false,
    ) = copy(
        speaking = text,
        speakingFrom = now,
        spokenTo = -1,
        externalSync = externalSync,
        speechRate = speechRate,
        speakingTransient = transient,
        reply = if (text == heard || transient) reply else text,
        alertUntil = if (alert(now)) now + ALERT_WHILE_SPEAKING_MS else alertUntil,
    )

    /** 다 읽었다. 경고 중이었으면 조금 더 둔다. */
    fun stopSpeaking(now: Long) = if (speaking == null) this else copy(
        speaking = null,
        externalSync = false,
        speakingTransient = false,
        alertUntil = if (alert(now)) now + ALERT_AFTER_MS else alertUntil,
    )

    fun raiseAlert(now: Long) = copy(alertUntil = now + ALERT_MS)

    companion object {
        /** 문제가 생겼다는 표시를 두는 시간. 그 설명을 읽기 시작하면 다 읽을 때까지(최대 1분), 다 읽은 뒤로는 조금 더. */
        const val ALERT_MS = 6_000L
        const val ALERT_WHILE_SPEAKING_MS = 60_000L
        const val ALERT_AFTER_MS = 2_500L

        /** 한국어 TTS 가 1배속으로 읽는 빠르기(공백 포함 글자/초)의 어림. 엔진이 위치를 알려 주지 않을 때만 쓴다. */
        const val CHARS_PER_SECOND = 7.5f

        /** 속삭이 알리는 최대 음량(dBFS, -90~0)을 0~1 로. 방 소음(-55 쯤)은 0, 가까이서 크게 말하면(-10) 1. */
        fun levelOf(db: Float): Float = ((db + 55f) / 45f).coerceIn(0f, 1f)
    }
}

/** HUD 둘레에 보이는 PC 세션 하나. [updatedAt] 은 세션 로그가 마지막으로 바뀐 시각(ms, 모르면 0). */
data class HudSession(
    val id: String,
    val where: String,
    val name: String,
    val status: Status,
    val updatedAt: Double = 0.0,
    val title: String = "",
    val lastReply: String? = null,
    val waitingFor: String? = null,
) {
    enum class Status(val code: String, val ko: String) {
        BLOCKED("HOLD", "확인 필요"),
        WORKING("ACTIVE", "작업 중"),
        DONE("DONE", "끝남"),
        IDLE("IDLE", "대기"),
    }

    companion object {
        /** Agent World 단일 에이전트 JSON 을 [HudSession] 으로 변환한다. */
        fun fromAgent(a: JSONObject): HudSession {
            val status = when (a.optString("status")) {
                "blocked" -> Status.BLOCKED
                "working" -> Status.WORKING
                "done" -> Status.DONE
                else -> Status.IDLE
            }
            return HudSession(
                id = a.optString("id"),
                where = a.optString("workspaceLabel"),
                name = a.optString("name"),
                status = status,
                updatedAt = a.optDouble("logUpdatedAt", 0.0).takeUnless { it.isNaN() } ?: 0.0,
                title = a.optString("title").trim(),
                lastReply = a.optString("lastReply").ifBlank { null },
                waitingFor = Announcer.waitingFor(a.optJSONObject("pending"), a.optJSONObject("ask")),
            )
        }

        fun sorted(items: Collection<HudSession>): List<HudSession> =
            items.sortedWith(compareBy<HudSession> { it.status.ordinal }.thenByDescending { it.updatedAt })

        /**
         * Agent World 스냅샷의 세션들. 확인이 필요한 것, 일하는 것, 끝난 것, 쉬는 것 순으로, 같은 상태끼리는 로그가 최근에 바뀐 것부터
         * (끝난 것이 여럿이면 방금 끝난 것이 위로 온다). 시각을 모르면 스냅샷 순서대로 뒤에.
         */
        fun list(snapshot: JSONObject): List<HudSession> {
            val agents = snapshot.optJSONArray("agents") ?: return emptyList()
            return sorted((0 until agents.length()).map { i -> fromAgent(agents.getJSONObject(i)) })
        }
    }
}

/**
 * Agent World SSE 이벤트 스트림(`snapshot`/`patch`)으로부터 HUD 세션 목록을 증분 유지한다.
 * 보고 모드(`Watch`)가 켜져 있는 동안 메인 화면은 별도 HTTP 폴링 없이 이 상태를 그대로 구독한다.
 */
class HudSessionStore {
    private val byId = LinkedHashMap<String, HudSession>()
    private var cached: List<HudSession> = emptyList()

    fun sessions(): List<HudSession> = cached

    fun clear() {
        byId.clear()
        cached = emptyList()
    }

    /** [kind] 는 "snapshot"(전체) 또는 "patch"(변경된 세션 + 전체 `order`). 목록이 바뀌었으면 true. */
    fun feed(kind: String, frame: JSONObject): Boolean {
        val agents = frame.optJSONArray("agents")
        val seen = HashSet<String>()
        if (kind == "snapshot") byId.clear()
        for (i in 0 until (agents?.length() ?: 0)) {
            val a = agents!!.getJSONObject(i)
            val session = HudSession.fromAgent(a)
            if (session.id.isNotBlank()) {
                byId[session.id] = session
                seen += session.id
            }
        }
        val present = frame.optJSONArray("order")?.let { o -> (0 until o.length()).map(o::optString).toSet() }
            ?: seen.takeIf { kind == "snapshot" }
        present?.let(byId.keys::retainAll)
        val next = HudSession.sorted(byId.values)
        if (next == cached) return false
        cached = next
        return true
    }
}

/** 포그라운드 HUD 의 프레임 속도·글로우 갱신·폴백 폴링 주기를 결정하는 순수 정책. */
object HudPerformancePolicy {
    const val CORE_IDLE_FRAME_MS = 100L
    const val CORE_IDLE_GLOW_STRIDE = 2
    const val SESSIONS_WORKING_FRAME_MS = 66L
    const val SESSIONS_BLOCKED_FRAME_MS = 125L
    const val POLL_ACTIVE_MS = 15_000L
    const val POLL_IDLE_MS = 30_000L
    const val POLL_OFFLINE_MS = 15_000L

    /** 코어 대기 숨쉬기는 10fps(100ms)로 낮추고, 활성 단계는 vsync(0ms)로 부드럽게 그린다. */
    fun coreFrameDelayMs(calm: Boolean): Long = if (calm) CORE_IDLE_FRAME_MS else 0L

    /** 대기 상태의 미세 파형은 꼭짓점 간격을 2배(80스텝)로 줄여 삼각함수 계산을 절반으로 낮춘다. */
    fun coreVoiceStep(calm: Boolean): Int = if (calm) 2 else 1

    /** 대기 상태에서는 2프레임마다(5fps) 반해상도 블러 글로우를 갱신한다. 활성·강제 갱신 시에는 매 프레임. */
    fun shouldRefreshCoreGlow(calm: Boolean, frameIndex: Int, force: Boolean): Boolean =
        force || !calm || (frameIndex % CORE_IDLE_GLOW_STRIDE == 0)

    /** 세션 목록 상태 점 애니메이션 주기: WORKING=15fps, BLOCKED 단독=8fps, 그 외 정지(0). */
    fun sessionsFrameDelayMs(hasWorking: Boolean, hasBlocked: Boolean): Long = when {
        hasWorking -> SESSIONS_WORKING_FRAME_MS
        hasBlocked -> SESSIONS_BLOCKED_FRAME_MS
        else -> 0L
    }

    /** 보고 모드(SSE)가 꺼져 있을 때의 적응형 스냅샷 폴링 주기. */
    fun fallbackPollDelayMs(sessions: List<HudSession>, connected: Boolean): Long {
        if (!connected) return POLL_OFFLINE_MS
        val active = sessions.any { it.status == HudSession.Status.WORKING || it.status == HudSession.Status.BLOCKED }
        return if (active) POLL_ACTIVE_MS else POLL_IDLE_MS
    }
}

/** 자막 영역(사용자 발화·자비스 답변)의 강조 여부, 최대 높이(dp), 자동 스크롤 목표를 결정하는 순수 정책. */
object HudCaptionPolicy {
    const val HEARD_PRIMARY_MAX_DP = 116
    const val HEARD_SECONDARY_MAX_DP = 56
    const val COMPACT_HEARD_PRIMARY_MAX_DP = 88
    const val COMPACT_HEARD_SECONDARY_MAX_DP = 42

    /** 자비스 답이 아직 없거나 전송 대기·전송 중이면 사용자 발화를 주 영역으로 강조한다. */
    fun isHeardPrimary(heard: String, said: String, phase: Phase): Boolean =
        heard.isNotBlank() && (said.isBlank() || phase == Phase.CONFIRMING || phase == Phase.SENDING)

    /** 사용자 발화 스크롤 영역의 최대 높이(dp). 주 영역일 때 확장해 긴 문장을 한눈에 보여 준다. */
    fun heardMaxHeightDp(compact: Boolean, heardPrimary: Boolean): Int = when {
        compact && heardPrimary -> COMPACT_HEARD_PRIMARY_MAX_DP
        compact -> COMPACT_HEARD_SECONDARY_MAX_DP
        heardPrimary -> HEARD_PRIMARY_MAX_DP
        else -> HEARD_SECONDARY_MAX_DP
    }

    /** 사용자 발화가 새로 들어왔을 때 끝부분 자동 추적 스크롤을 수행할지(되읽기 중에는 읽는 줄 추적 우선). */
    fun shouldAutoScrollHeardToEnd(heard: String, heardSpoken: Int): Boolean =
        heard.isNotBlank() && heardSpoken < 0
}

/** 긴 답을 읽을 때 읽는 자리가 보이게 잘라 낼 범위(시작, 끝). 시작은 낱말 머리에 맞춘다. */
fun captionWindow(text: String, spoken: Int, maxChars: Int): IntRange {
    if (text.length <= maxChars) return text.indices
    var start = (spoken - maxChars / 3).coerceIn(0, text.length - maxChars)
    if (start > 0) {
        val space = text.indexOf(' ', start)
        if (space in start until start + 12) start = space + 1
    }
    return start until minOf(text.length, start + maxChars)
}

/**
 * HUD 상태를 들고 있는 곳. 고치는 쪽은 어느 스레드에서 불러도 되고(메인 스레드로 넘겨 고친다), 보는 쪽은 [watch] 로
 * 바뀔 때마다 메인 스레드에서 듣는다. 마이크 소리 크기는 초에 수십 번 오므로 상태와 따로 [level] 에 둔다.
 */
object Hud {
    private const val PREFS = "hud"
    private const val PREF_ALWAYS_KEEP_SCREEN_ON = "always_keep_screen_on"
    private val main = Handler(Looper.getMainLooper())
    private val watchers = mutableSetOf<() -> Unit>()

    /** 메인 HUD 화면이 포그라운드에 떠 있는 동안 화면이 자동으로 꺼지지 않게 유지할지(기본값 끔). */
    fun alwaysKeepScreenOn(ctx: Context): Boolean =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PREF_ALWAYS_KEEP_SCREEN_ON, false)

    fun setAlwaysKeepScreenOn(ctx: Context, on: Boolean) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(PREF_ALWAYS_KEEP_SCREEN_ON, on)
            .apply()
    }

    @Volatile var state = HudState()
        private set

    /** 마이크 소리 크기 0~1. 듣지 않을 때는 0. */
    @Volatile var level = 0f
        private set

    /** 속삭이 알린 그대로의 소리 크기(dBFS). 화면의 읽음값에 쓴다. */
    @Volatile var db = -90f
        private set

    /** 자비스가 말하는 동안 실제 재생 PCM 의 실시간 음량(0~1). 기기 TTS·데모 등 PCM 이 없으면 음수(-1f). */
    @Volatile var speakingLevel = -1f
        private set

    /** 지금 단계에 들어온 시각. 기다린 시간 같은 것을 여기서 잰다. */
    @Volatile var since = SystemClock.elapsedRealtime()
        private set

    /** 연출 모드가 돌고 있으면 실제 대화는 화면을 바꾸지 않는다. */
    @Volatile var demo = false

    fun watch(w: () -> Unit) { watchers += w }
    fun unwatch(w: () -> Unit) { watchers -= w }

    fun listening(on: Boolean) = update {
        if (on) {
            it.copy(listening = true, micOpening = true, heard = "", reply = "", alertUntil = 0L)
        } else {
            it.copy(listening = false, micOpening = false)
        }
    }.also {
        if (!demo) {
            if (on) speakingLevel = -1f
            if (!on) {
                level = 0f
                db = -90f
            }
        }
    }

    /** 마이크가 실제로 열렸다: 이제 말해도 된다고 보여 준다. */
    fun micReady() = update { if (it.micOpening) it.copy(micOpening = false) else it }

    fun followUpPending(on: Boolean) = update { if (it.followUpPending == on) it else it.copy(followUpPending = on) }

    fun level(rmsDb: Float) {
        if (demo) return
        db = rmsDb
        level = HudState.levelOf(rmsDb)
    }

    fun speakingLevel(lvl: Float) {
        if (demo) return
        speakingLevel = if (lvl < 0f) -1f else lvl.coerceIn(0f, 1f)
    }

    fun userTurn(t: UserTurn) = update { it.copy(user = t, sendFrom = 0L, sendAt = 0L) }

    /** 받아쓴 말이 왔다: [ms] 뒤에 보낸다. */
    fun countdown(ms: Long) = update {
        val now = SystemClock.elapsedRealtime()
        it.copy(sendFrom = now, sendAt = now + ms)
    }

    fun awaiting(n: Int) = update { it.copy(awaiting = n) }
    fun heard(text: String) = update { it.copy(heard = text) }

    /** 소리로 읽기 시작했다. 들은 말을 그대로 읽는 것(연결이 없을 때)과 짧은 시스템 확인 멘트는 자비스의 답([reply])으로 치지 않는다. */
    fun speaking(
        text: String,
        externalSync: Boolean = false,
        speechRate: Float = 1f,
        transient: Boolean = false,
    ) = update {
        it.startSpeaking(text, SystemClock.elapsedRealtime(), externalSync = externalSync, speechRate = speechRate, transient = transient)
    }

    fun spoken(end: Int) = update { if (it.speaking == null || it.spokenTo == end) it else it.copy(spokenTo = end) }
    fun silent() {
        if (!demo) speakingLevel = -1f
        update { it.stopSpeaking(SystemClock.elapsedRealtime()) }
    }

    /** 소리 없이 한 말(시험용 조용한 모드): 글로만 남긴다. */
    fun said(text: String) = update { if (text == it.heard) it else it.copy(reply = text) }

    fun alert() = update { it.raiseAlert(SystemClock.elapsedRealtime()) }

    /** 연출 모드가 상태를 통째로 바꾼다. */
    internal fun show(s: HudState, lvl: Float = level) {
        onMain {
            level = lvl
            db = lvl * 45f - 55f
            apply(s)
        }
    }

    internal fun showLevel(lvl: Float) { level = lvl }

    private fun update(change: (HudState) -> HudState) {
        if (demo) return
        onMain { apply(change(state)) }
    }

    private fun apply(next: HudState) {
        val before = state.phase()
        state = next
        if (next.phase() != before) since = SystemClock.elapsedRealtime()
        watchers.toList().forEach { it() }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }
}
