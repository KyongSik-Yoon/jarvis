package com.ksyoon.jarvis

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.io.IOException
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * 보고 모드: 켜져 있는 동안 Agent World 의 이벤트 스트림을 열어 두고, 세션이 끝나거나 확인을 기다리며 멈추면 알린다.
 *
 * 꺼진 채로 시작하고 사용자가 켰을 때만 돈다 — 조용해야 하는 곳에서 폰이 먼저 말하면 안 된다. 켜져 있는 동안에는
 * 알림창에 떠 있고 거기서 끌 수 있다(받아쓰기가 틀려도 끌 수 있어야 한다). 켠 것을 잊어도 [MAX_ON_MS] 뒤에는 스스로 꺼진다.
 *
 * CPU 를 깨워 두지 않는다: 스트림에 글이 오면 폰이 깨어나 읽는다. 알릴 것이 생겼을 때만 말할 동안 잠깐 깨워 둔다.
 */
/** 보고 모드 SSE 스트림이 메인 화면(HUD)에 공유하는 현재 연결·세션 상태. */
data class WatchSessionState(
    val running: Boolean = false,
    val connected: Boolean = false,
    val dropped: Boolean = false,
    val sessions: List<HudSession>? = null,
)

object Watch {
    private const val PREFS = "watch"
    private const val PREF_SKIP_WORKER_REPORTS = "skipWorkerReports"
    private const val CHANNEL = "watch"
    private const val NOTIFICATION = 2
    const val ACTION_OFF = "com.ksyoon.jarvis.WATCH_OFF"
    private const val MAX_ON_MS = 8 * 60 * 60_000L
    private const val SUMMARY_EVERY_MS = 10 * 60_000L
    private const val MAX_BACKOFF_MS = 30_000L
    /** 망 전환 감지 직후 불필요한 연쇄 재연결을 막기 위한 최소 간격. */
    private const val NETWORK_SWITCH_DEBOUNCE_MS = 3_000L

    /** 몇 초 사이에 여럿이 끝나면 한 번에 묶어 말한다. 다시 붙어 받은 스냅샷에서는 한꺼번에 나온다. */
    private const val GATHER_MS = 1_500L
    private const val SPEAK_AWAKE_MS = 20_000L

    private val main = Handler(Looper.getMainLooper())
    private val gathered = ArrayList<Notice>()
    private var announceLock: PowerManager.WakeLock? = null
    @Volatile private var activeConnection: HttpURLConnection? = null
    @Volatile private var generation = 0
    @Volatile private var running = false
    @Volatile private var skipWorkerReportsCache: Boolean? = null
    @Volatile private var sessionState = WatchSessionState()
    private val sessionListeners = LinkedHashSet<(WatchSessionState) -> Unit>()

    /** 현재 SSE 스트림이 알고 있는 최신 세션 스냅샷 상태(스레드 안전). */
    fun liveSessionState(): WatchSessionState = sessionState

    /** 보고 모드 SSE 세션 스트림을 구독한다. 등록 즉시 현재 상태를 메인 스레드에서 전달한다. */
    fun addSessionListener(listener: (WatchSessionState) -> Unit) {
        main.post {
            sessionListeners += listener
            listener(sessionState)
        }
    }

    fun removeSessionListener(listener: (WatchSessionState) -> Unit) {
        main.post { sessionListeners -= listener }
    }

    private fun publishSessionState(next: WatchSessionState) {
        sessionState = next
        main.post {
            val snap = sessionState
            sessionListeners.toList().forEach { it(snap) }
        }
    }

    fun isOn(ctx: Context): Boolean {
        val since = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("since", 0)
        return since > 0 && System.currentTimeMillis() - since < MAX_ON_MS
    }

    /** 소리 없이 시험하는 중인지: 알릴 것을 고르고 적기까지만 하고 말하지 않는다. */
    fun silent(ctx: Context): Boolean =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("silent", false)

    /** 다른 세션이 작업을 마쳤을 때 마지막 응답을 1~2문장으로 요약해 함께 읽을지. 기본은 켬. */
    fun summary(ctx: Context): Boolean =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("summary", true)

    fun setSummary(ctx: Context, on: Boolean) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("summary", on).apply()

    /** 보고 알림이 질문·확인으로 끝나거나 확인 대기(BLOCKED)일 때 읽은 뒤 이어 듣기를 열지. 기본은 켬. */
    fun followUpOnQuestion(ctx: Context): Boolean =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("followUpOnQuestion", true)

    fun setFollowUpOnQuestion(ctx: Context, on: Boolean) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("followUpOnQuestion", on).apply()

    /** 프로젝트 소속 워커 세션의 일반 완료(DONE) 보고를 건너뛰고 반장·단독 세션 보고만 받을지. 기본은 끔. */
    fun skipWorkerReports(ctx: Context): Boolean = skipWorkerReportsCache ?: ctx.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .getBoolean(PREF_SKIP_WORKER_REPORTS, false)
        .also { skipWorkerReportsCache = it }

    fun setSkipWorkerReports(ctx: Context, on: Boolean) {
        skipWorkerReportsCache = on
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(PREF_SKIP_WORKER_REPORTS, on).apply()
    }

    /** 켠다. 연결이 설정돼 있지 않으면 켜지 않고 false. [silent] 는 시험용이다. */
    fun start(ctx: Context, silent: Boolean = false): Boolean {
        val app = ctx.applicationContext
        AgentWorld.load(app) ?: return false
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong("since", System.currentTimeMillis()).putBoolean("silent", silent).apply()
        run(app)
        WatchShortcuts.sync(app)
        return true
    }

    fun stop(ctx: Context) {
        val app = ctx.applicationContext
        // 요약(summary)·질문 보고 이어 듣기(followUpOnQuestion)·워커 완료 보고 건너뛰기(skipWorkerReports) 설정은 보고 모드를 껐다 켜도 유지한다.
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("since").remove("silent").apply()
        generation++
        running = false
        runCatching { activeConnection?.disconnect() }
        activeConnection = null
        publishSessionState(WatchSessionState())
        main.post {
            gathered.clear()
            Conversation.clearPendingAnnouncements(app)
        }
        releaseAnnounceLock()
        app.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
        WatchShortcuts.sync(app)
        Diagnostics.log(app, "· watch off")
    }

    /** 앱이 다시 떴을 때: 켜져 있었으면 이어 간다. */
    fun resume(ctx: Context) {
        if (isOn(ctx) && !running) run(ctx.applicationContext)
        WatchShortcuts.sync(ctx)
    }

    private fun run(app: Context) {
        val link = AgentWorld.load(app) ?: return
        val mine = ++generation
        running = true
        publishSessionState(WatchSessionState(running = true, connected = false, dropped = false, sessions = null))
        show(app)
        Diagnostics.log(app, "· watch on${if (silent(app)) " (소리 없이)" else ""}")
        thread(name = "jarvis-watch-$mine") {
            val announcer = Announcer(
                targetName = { AgentWorld.targetSession(app) },
                skipWorkerDone = { skipWorkerReports(app) },
            )
            val sessionStore = HudSessionStore()
            var drops = 0
            var frames = 0
            var keepalives = 0
            var longestGap = 0L
            var summaryAt = SystemClock.elapsedRealtime() + SUMMARY_EVERY_MS
            var backoff = 2_000L
            fun alive() = generation == mine && isOn(app)
            val currentCellular = AtomicReference<Boolean?>(null)
            val connectedAtMs = AtomicLong(0L)
            val networkSwitchRequested = AtomicBoolean(false)
            val cm = runCatching { app.getSystemService(ConnectivityManager::class.java) }.getOrNull()
            val netCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    val prev = currentCellular.get() ?: return
                    val nowCellular = isCellularCapabilities(caps)
                    if (nowCellular == prev) return
                    if (SystemClock.elapsedRealtime() - connectedAtMs.get() < NETWORK_SWITCH_DEBOUNCE_MS) return
                    networkSwitchRequested.set(true)
                    Diagnostics.log(app, "· watch 망 전환 감지 (${if (nowCellular) "mobile" else "wifi"}) — 경량 스트림 재연결")
                    runCatching { activeConnection?.disconnect() }
                }
            }
            val registeredNetCallback = cm != null && runCatching {
                cm.registerDefaultNetworkCallback(netCallback)
            }.isSuccess
            try {
                while (alive()) {
                    val cellular = isCellularNetwork(cm)
                    val keepaliveSec = AgentWorld.watchKeepaliveSec(cellular)
                    val longGapMs = (keepaliveSec + 15) * 1_000L
                    currentCellular.set(cellular)
                    networkSwitchRequested.set(false)
                    try {
                        var lastAt = 0L
                        var connectedThisRun = false
                        AgentWorld.events(
                            link,
                            keepaliveSec = keepaliveSec,
                            mode = AgentWorld.STREAM_MODE_WATCH,
                            onConnectionOpen = { conn ->
                                activeConnection = conn
                                connectedAtMs.set(SystemClock.elapsedRealtime())
                            },
                        ) { kind, frame ->
                            val now = SystemClock.elapsedRealtime()
                            if (lastAt == 0L) {
                                Diagnostics.log(app, "· watch connected (watch, ${keepaliveSec}s, ${if (cellular) "mobile" else "wifi"})")
                            }
                            val gap = if (lastAt == 0L) 0L else now - lastAt
                            lastAt = now
                            longestGap = maxOf(longestGap, gap)
                            if (gap > longGapMs) Diagnostics.log(app, "· watch gap ${gap / 1000}s")
                            backoff = 2_000L
                            if (kind == "keepalive") keepalives++ else {
                                frames++
                                val listChanged = sessionStore.feed(kind, frame)
                                if (generation == mine && (listChanged || !connectedThisRun || kind == "snapshot")) {
                                    connectedThisRun = true
                                    publishSessionState(
                                        WatchSessionState(
                                            running = true,
                                            connected = true,
                                            dropped = false,
                                            sessions = sessionStore.sessions(),
                                        ),
                                    )
                                }
                                val obs = announcer.observe(kind, frame)
                                if (generation == mine) {
                                    if (obs.invalidatedIds.isNotEmpty()) invalidate(app, obs.invalidatedIds)
                                    if (obs.skippedWorkerIds.isNotEmpty()) {
                                        obs.skippedWorkerIds.forEach { Diagnostics.log(app, "· watch $it DONE (워커 보고 건너뜀)") }
                                    }
                                    if (obs.notices.isNotEmpty()) gather(app, obs.notices)
                                }
                            }
                            if (now >= summaryAt) {
                                summaryAt = now + SUMMARY_EVERY_MS
                                Diagnostics.log(app, "· watch so far: $frames frames, $keepalives keepalives, $drops drops, longest gap ${longestGap / 1000}s")
                            }
                            alive()
                        }
                    } catch (e: IOException) {
                        // 열쇠가 틀렸거나(401) 서버가 이 폰을 받지 않는다(403): 다시 붙어도 그대로라 그만둔다.
                        // 그 밖의 거절(서버가 다시 뜨는 동안의 502 같은 것)은 끊긴 것과 같이 다시 붙는다.
                        if (e is AgentWorldError && (e.status == 401 || e.status == 403)) {
                            Diagnostics.log(app, "· watch refused: ${e.status} ${e.code ?: ""}")
                            if (generation == mine) {
                                publishSessionState(WatchSessionState(running = false, connected = false, dropped = true, sessions = null))
                            }
                            break
                        }
                        if (!alive()) break
                        if (networkSwitchRequested.get()) {
                            backoff = 2_000L
                            Thread.sleep(300)
                            continue
                        }
                        drops++
                        if (generation == mine) {
                            publishSessionState(WatchSessionState(running = true, connected = false, dropped = true, sessions = null))
                        }
                        // 사유의 글에는 서버 주소가 들어 있을 수 있어 종류만 적는다.
                        Diagnostics.log(app, "· watch dropped ($drops): ${if (e is AgentWorldError) "HTTP ${e.status}" else e.javaClass.simpleName}")
                        Thread.sleep(backoff)
                        backoff = minOf(backoff * 2, MAX_BACKOFF_MS)
                    } finally {
                        activeConnection = null
                    }
                }
            } finally {
                if (registeredNetCallback) runCatching { cm?.unregisterNetworkCallback(netCallback) }
                activeConnection = null
            }
            Diagnostics.log(app, "· watch ended: $frames frames, $keepalives keepalives, $drops drops, longest gap ${longestGap / 1000}s")
            if (generation == mine) {
                // 스스로 끝났다(8시간이 지났거나 서버가 거절했다): 켜진 것처럼 남아 있지 않게 치운다.
                running = false
                publishSessionState(WatchSessionState())
                main.post { if (generation == mine) stop(app) }
            }
        }
    }

    private fun isCellularNetwork(cm: ConnectivityManager?): Boolean = runCatching {
        val net = cm?.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        isCellularCapabilities(caps)
    }.getOrDefault(false)

    private fun isCellularCapabilities(caps: NetworkCapabilities): Boolean {
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        ) {
            return false
        }
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
    }

    /** 세션이 새 작업(`working`)으로 돌아가거나 사라졌으면 아직 전달 전인 모음 버퍼와 보류 큐·요약에서 즉시 폐기한다. */
    private fun invalidate(app: Context, sessionIds: Set<String>) {
        main.post {
            if (gathered.isNotEmpty()) {
                val before = gathered.size
                gathered.removeAll { it.id in sessionIds }
                val dropped = before - gathered.size
                if (dropped > 0) {
                    Diagnostics.log(app, "· 모음 중 보고 알림 폐기 (${dropped}건, ${sessionIds.joinToString(",")})")
                }
            }
            Conversation.invalidateAnnouncements(app, sessionIds)
        }
    }

    /** 알릴 것을 잠깐 모았다가 한 번에 낸다. 모아 넘기는 동안([GATHER_MS])만 CPU 를 깨워 두고 바로 놓는다. */
    private fun gather(app: Context, notices: List<Notice>) {
        // 로그에는 어느 세션이 어떻게 됐는지만 남긴다. 다른 세션의 이름·내용은 남기지 않는다.
        notices.forEach { Diagnostics.log(app, "· watch ${it.id} ${it.kind}${if (it.jarvis) " (jarvis)" else ""}") }
        main.post {
            val first = gathered.isEmpty()
            gathered += notices
            if (first) {
                acquireAnnounceLock(app)
                main.postDelayed({
                    val batch = gathered.toList()
                    gathered.clear()
                    try {
                        if (!isOn(app)) return@postDelayed
                        batch.filter { it.jarvis && it.kind == Notice.Kind.DONE }.forEach { n -> n.detail?.let { Conversation.jarvisSpoke(app, it) } }
                        // 자비스 세션이 폰이 보낸 말의 턴에서 멈춘 것은 그 턴이 알린다. 여기서 또 알리면 같은 일을 두 번 말한다.
                        val others = batch.filterNot { it.jarvis && (it.kind == Notice.Kind.DONE || Conversation.waitingForReply) }
                        if (others.isNotEmpty()) Conversation.announceNotices(app, others)
                    } finally {
                        // 말하기에 넘긴 뒤에는 Speaker/GeminiVoice 가 자기 WakeLock 을 잡으므로 즉시 해제한다.
                        releaseAnnounceLock()
                    }
                }, GATHER_MS)
            }
        }
    }

    private fun acquireAnnounceLock(app: Context) {
        if (announceLock?.isHeld == true) return
        announceLock = app.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:announce").apply { acquire(SPEAK_AWAKE_MS) }
    }

    private fun releaseAnnounceLock() {
        runCatching { announceLock?.takeIf { it.isHeld }?.release() }
        announceLock = null
    }

    /** 알림창 "끄기"가 보내는 것. 받는 쪽은 밖에 열려 있지 않으므로 받을 클래스를 짚어 보낸다(행동 이름만으로는 닿지 않는다). */
    private fun offButton(app: Context): PendingIntent = PendingIntent.getBroadcast(
        app, 0, Intent(app, WatchReceiver::class.java).setAction(ACTION_OFF),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** 시험용: 알림창의 "끄기"를 누른 것과 같은 것을 보낸다. */
    fun pressOff(ctx: Context) {
        Diagnostics.log(ctx.applicationContext, "▶ notification off button")
        offButton(ctx.applicationContext).send()
    }

    private fun show(app: Context) {
        val nm = app.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "보고 모드", NotificationManager.IMPORTANCE_LOW))
        nm.notify(
            NOTIFICATION,
            Notification.Builder(app, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_jarvis)
                .setContentTitle(if (silent(app)) "자비스 보고 중 (소리 없이 시험)" else "자비스 보고 중")
                .setContentText("세션이 끝나거나 확인을 기다리면 소리로 알립니다")
                .setOngoing(true)
                .addAction(Notification.Action.Builder(null, "끄기", offButton(app)).build())
                .build(),
        )
    }
}

/** 알림창의 "끄기". 받아쓰기가 "보고 그만"을 못 알아들어도 끌 수 있는 길이다. */
class WatchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Watch.ACTION_OFF) Watch.stop(context)
    }
}
