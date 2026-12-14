package com.ksyoon.jarvis

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 첫 화면: HUD. 가운데 코어를 누르면 듣고(측면 버튼을 길게 누른 것과 같다), 아래에 들은 말과 자비스의 말이 자막으로,
 * 그 아래에 PC 의 세션들이 보인다. 연결·목소리·보고 모드는 SETUP(설정)에, 시험 도구는 그 안의 진단에 있다.
 * 쓰기 전에 갖출 것(속삭, 권한, 어시스턴트 지정, 연결)이 빠져 있으면 맨 위에 한 줄씩 보이고, 누르면 고치러 간다.
 *
 * 시험용: `--ez demo true` 로 열면 가짜 대화로 단계를 차례로 보이고, `--es demoPhase SPEAKING` 처럼 주면 그 장면에 멈춘다.
 */
class MainActivity : Activity() {
    private lateinit var core: HudView
    private lateinit var captions: HudCaptions
    private lateinit var sessions: SessionsView
    private lateinit var clock: TextView
    private lateinit var awakeChip: TextView
    private lateinit var readiness: LinearLayout
    private lateinit var footerHint: TextView
    private val main = Handler(Looper.getMainLooper())
    private var demo: HudDemo? = null
    private var polls = 0
    private var polling = false
    private var watchSessionActive = false
    private var lastAwaiting = 0
    private val watchSessionListener: (WatchSessionState) -> Unit = { state ->
        if (demo == null) applyWatchSessions(state)
    }
    private val changed: () -> Unit = {
        captions.render(SystemClock.elapsedRealtime())
        updateFooterHint()
        syncKeepScreenOn()
        val awaiting = Hud.state.awaiting
        if (demo == null && !watchSessionActive && lastAwaiting > 0 && awaiting == 0) {
            startPolling()
        }
        lastAwaiting = awaiting
    }
    private val dp by lazy { resources.displayMetrics.density }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HudTheme.edgeToEdge(window)
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(topBar(), LinearLayout.LayoutParams(MATCH_PARENT, px(44)))
        readiness = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(readiness, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        captions = HudCaptions(this, compact = false)
        core = HudView(this).apply {
            isClickable = true
            contentDescription = "자비스 코어. 누르면 듣고, 진행 중 다시 누르면 취소합니다"
            setOnClickListener { tap() }
            onFrame = captions::render
        }
        column.addView(core, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        column.addView(captions.view, LinearLayout.LayoutParams(MATCH_PARENT, px(192)))
        sessions = SessionsView(this).apply {
            onSessionTap = { s -> if (demo == null) Conversation.readSession(this@MainActivity, s) }
        }
        column.addView(sessions, LinearLayout.LayoutParams(MATCH_PARENT, px(206)).apply { topMargin = px(4) })
        footerHint = mono("코어를 누르거나 측면 버튼을 길게 눌러 말하세요", 11f, HudColors.alpha(HudColors.DIM, 0.8f), 0.02f).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT
        }
        column.addView(footerHint, LinearLayout.LayoutParams(MATCH_PARENT, px(28)))

        val root = FrameLayout(this).apply {
            background = HudBackdrop(dp)
            addView(column, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            setOnApplyWindowInsetsListener { _, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                column.setPadding(px(20) + bars.left, bars.top + px(4), px(20) + bars.right, bars.bottom + px(6))
                insets
            }
        }
        setContentView(root)
        if (intent.getBooleanExtra("demo", false)) demo = HudDemo(intent.getStringExtra("demoPhase"))
    }

    override fun onResume() {
        super.onResume()
        Diagnostics.appVisible = true
        Conversation.setHudVisible(this, true)
        WakeWordService.resumeIfEnabled(this)
        WatchShortcuts.sync(this)
        Hud.watch(changed)
        demo?.let { d ->
            d.onSessions = { sessions.note = null; sessions.sessions = it }
            core.linked = true
            core.watching = true
            d.start()
        } ?: run {
            lastAwaiting = Hud.state.awaiting
            Watch.resume(this)
            Watch.addSessionListener(watchSessionListener)
        }
        tickClock()
        captions.render(SystemClock.elapsedRealtime())
        updateFooterHint()
        updateAwakeChip()
        syncKeepScreenOn()
        if (demo == null) Readiness.askOnce(this)
        showReadiness()
    }

    private fun updateFooterHint() {
        val phase = Hud.state.phase()
        val cancellable = demo == null && (phase == Phase.LISTENING || phase == Phase.CONFIRMING || phase == Phase.SPEAKING)
        if (cancellable) {
            footerHint.text = "코어를 한 번 더 누르면 취소됩니다"
            footerHint.setTextColor(HudColors.alpha(HudColors.AMBER, 0.85f))
        } else {
            footerHint.text = "코어를 누르거나 측면 버튼을 길게 눌러 말하세요"
            footerHint.setTextColor(HudColors.alpha(HudColors.DIM, 0.8f))
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        showReadiness()
    }

    /** 빠진 것만 한 줄씩. 다 갖췄으면 아무것도 보이지 않는다. 연출 모드에서는 숨긴다(캡처에 섞이지 않게). */
    private fun showReadiness() {
        readiness.removeAllViews()
        if (demo != null) return
        Readiness.missing(this).forEach { need ->
            readiness.addView(mono("▲ ${need.say}", 12f, HudColors.AMBER, 0.01f).apply {
                typeface = Typeface.DEFAULT
                setPadding(px(10), px(7), px(10), px(7))
                background = GradientDrawable().apply {
                    setColor(HudColors.alpha(HudColors.AMBER, 0.08f))
                    setStroke(px(1), HudColors.alpha(HudColors.AMBER, 0.35f))
                    cornerRadius = px(3).toFloat()
                }
                if (need != Need.SOKSAK_APP) {
                    isClickable = true
                    setOnClickListener { Readiness.fix(this@MainActivity, need) { SettingsActivity.open(this@MainActivity, askLink = true) } }
                }
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(4) })
        }
    }

    override fun onPause() {
        Diagnostics.appVisible = false
        Conversation.setHudVisible(this, false)
        Hud.unwatch(changed)
        Watch.removeSessionListener(watchSessionListener)
        watchSessionActive = false
        HudTheme.setKeepScreenOn(window, false)
        demo?.stop()
        stopPolling()
        main.removeCallbacksAndMessages(null)
        super.onPause()
    }

    private fun syncKeepScreenOn() {
        val alwaysOn = demo == null && Hud.alwaysKeepScreenOn(this)
        HudTheme.setKeepScreenOn(window, demo == null && Hud.state.keepScreenOn(alwaysOn = alwaysOn))
    }

    private fun toggleAwake() {
        val next = !Hud.alwaysKeepScreenOn(this)
        Hud.setAlwaysKeepScreenOn(this, next)
        Diagnostics.log(this, "· 메인 화면 켜짐 유지: ${if (next) "켬" else "끔"}")
        updateAwakeChip()
        syncKeepScreenOn()
    }

    private fun updateAwakeChip() {
        val on = Hud.alwaysKeepScreenOn(this)
        awakeChip.setTextColor(if (on) HudColors.CYAN else HudColors.alpha(HudColors.DIM, 0.85f))
        awakeChip.typeface = Typeface.create(Typeface.MONOSPACE, if (on) Typeface.BOLD else Typeface.NORMAL)
        awakeChip.background = HudTheme.rippleRounded(
            dp,
            fill = if (on) HudColors.alpha(HudColors.CYAN, 0.20f) else HudColors.alpha(HudColors.DIM, 0.06f),
            stroke = if (on) HudColors.alpha(HudColors.CYAN, 0.85f) else HudColors.alpha(HudColors.DIM, 0.35f),
            radiusDp = 6f,
        )
        awakeChip.contentDescription = if (on) {
            "화면 꺼짐 방지 켜짐. 누르면 끕니다"
        } else {
            "화면 꺼짐 방지 꺼짐. 누르면 켭니다"
        }
    }

    /** 코어를 누름: 대기 중이면 듣기를 시작하고, 듣기·전송 대기·말하기 중이면 한 번 더 눌러 즉시 취소한다. */
    private fun tap() {
        core.pulse()
        if (demo != null) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Readiness.fix(this, Need.MIC) {}
            return
        }
        Conversation.tapCore(this, "hud")
    }

    /** 보고 모드 SSE 가 켜져 있으면 폴링을 끄고 스트림을 그대로 구독한다. 꺼지면 적응형 폴링으로 전환한다. */
    private fun applyWatchSessions(state: WatchSessionState) {
        core.watching = state.running || Watch.isOn(this)
        val link = AgentWorld.load(this)
        if (link == null) {
            watchSessionActive = false
            stopPolling()
            core.linked = false
            sessions.sessions = emptyList()
            sessions.note = "연결 안 됨 — SETUP 에서 Agent World 를 연결하세요"
            return
        }
        if (state.running) {
            watchSessionActive = true
            stopPolling()
            when {
                state.connected && state.sessions != null -> {
                    core.linked = true
                    sessions.note = if (state.sessions.isEmpty()) "PC 에 세션이 없습니다" else null
                    sessions.sessions = state.sessions
                }
                state.dropped -> {
                    core.linked = false
                    sessions.sessions = emptyList()
                    sessions.note = "신호 없음 — PC 에 닿지 않습니다"
                }
            }
        } else {
            val wasUsingWatch = watchSessionActive
            watchSessionActive = false
            if (wasUsingWatch || !polling) startPolling()
        }
    }

    private fun stopPolling() {
        polling = false
        polls++
    }

    /** 보고 모드가 꺼져 있을 때만 화면이 보이는 동안 적응형 주기(활성 15초·대기 30초)로 스냅샷을 받아 온다. */
    private fun startPolling() {
        polling = true
        val mine = ++polls
        fun poll() {
            if (polls != mine || watchSessionActive) return
            core.watching = Watch.isOn(this)
            val link = AgentWorld.load(this)
            if (link == null) {
                core.linked = false
                sessions.sessions = emptyList()
                sessions.note = "연결 안 됨 — SETUP 에서 Agent World 를 연결하세요"
                main.postDelayed(::poll, HudPerformancePolicy.POLL_OFFLINE_MS)
                return
            }
            pollExecutor.execute {
                val result = runCatching { HudSession.list(AgentWorld.snapshot(link)) }
                main.post {
                    if (polls != mine || watchSessionActive) return@post
                    var nextDelay = HudPerformancePolicy.POLL_OFFLINE_MS
                    result.onSuccess {
                        core.linked = true
                        sessions.note = if (it.isEmpty()) "PC 에 세션이 없습니다" else null
                        sessions.sessions = it
                        nextDelay = HudPerformancePolicy.fallbackPollDelayMs(it, connected = true)
                    }.onFailure {
                        core.linked = false
                        sessions.sessions = emptyList()
                        sessions.note = "신호 없음 — PC 에 닿지 않습니다"
                        nextDelay = HudPerformancePolicy.fallbackPollDelayMs(emptyList(), connected = false)
                    }
                    main.postDelayed(::poll, nextDelay)
                }
            }
        }
        poll()
    }

    private fun tickClock() {
        clock.text = SimpleDateFormat("HH:mm", Locale.US).format(Date())
        main.postDelayed(::tickClock, 15_000)
    }

    private fun topBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(mono("JARVIS", 14f, HudColors.CYAN, 0.55f).apply {
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            maxLines = 1
        })
        addView(
            mono("VOICE LINK", 9f, HudColors.alpha(HudColors.DIM, 0.9f), 0.3f).apply {
                setPadding(px(8), px(3), px(6), 0)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        clock = mono("--:--", 13f, HudColors.ICE, 0.12f).apply {
            setPadding(0, 0, px(8), 0)
            maxLines = 1
        }
        addView(clock)
        awakeChip = mono("AWAKE", 9.5f, HudColors.alpha(HudColors.DIM, 0.85f), 0.16f).apply {
            setPadding(px(8), px(7), px(8), px(7))
            maxLines = 1
            isClickable = true
            setOnClickListener { toggleAwake() }
        }
        addView(awakeChip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = px(6) })
        updateAwakeChip()
        addView(mono("SETUP", 10f, HudColors.CYAN, 0.3f).apply {
            setPadding(px(10), px(7), px(10), px(7))
            maxLines = 1
            background = HudTheme.rippleRounded(dp, HudColors.alpha(HudColors.CYAN, 0.08f), HudColors.alpha(HudColors.CYAN, 0.48f), 6f)
            isClickable = true
            contentDescription = "설정"
            setOnClickListener { SettingsActivity.open(this@MainActivity) }
        })
    }

    private fun mono(text: String, size: Float, color: Int, spacing: Float) = TextView(this).apply {
        this.text = text
        textSize = size
        typeface = Typeface.MONOSPACE
        letterSpacing = spacing
        setTextColor(color)
        includeFontPadding = false
    }

    private fun px(v: Int) = (v * dp).toInt()

    private companion object {
        /** OS 스레드를 새로 만들지 않고 단일 데몬 스레드를 재사용한다. */
        val pollExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "jarvis-hud-poll").apply { isDaemon = true } }
    }
}
