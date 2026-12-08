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
    private lateinit var readiness: LinearLayout
    private lateinit var cancelBtn: TextView
    private val main = Handler(Looper.getMainLooper())
    private var demo: HudDemo? = null
    private var polls = 0
    private val changed: () -> Unit = {
        captions.render(SystemClock.elapsedRealtime())
        updateCancelButton()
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
            contentDescription = "자비스 코어. 누르면 듣습니다"
            setOnClickListener { tap() }
            onFrame = captions::render
        }
        column.addView(core, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        cancelBtn = TextView(this).apply {
            text = "취소"
            textSize = 13f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(HudColors.AMBER)
            gravity = Gravity.CENTER
            setPadding(px(22), px(7), px(22), px(7))
            background = HudTheme.rippleRounded(dp, HudColors.alpha(HudColors.AMBER, 0.12f), HudColors.alpha(HudColors.AMBER, 0.55f), 10f)
            isClickable = true
            visibility = View.GONE
            contentDescription = "듣기 또는 전송 취소"
            setOnClickListener { Conversation.cancel(this@MainActivity, "hud-cancel") }
        }
        column.addView(cancelBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = px(4)
        })
        column.addView(captions.view, LinearLayout.LayoutParams(MATCH_PARENT, px(192)))
        sessions = SessionsView(this)
        column.addView(sessions, LinearLayout.LayoutParams(MATCH_PARENT, px(206)).apply { topMargin = px(4) })
        column.addView(mono("코어를 누르거나 측면 버튼을 길게 눌러 말하세요", 11f, HudColors.alpha(HudColors.DIM, 0.8f), 0.02f).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT
        }, LinearLayout.LayoutParams(MATCH_PARENT, px(28)))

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
        Hud.watch(changed)
        demo?.let { d ->
            d.onSessions = { sessions.note = null; sessions.sessions = it }
            core.linked = true
            core.watching = true
            d.start()
        } ?: startPolling()
        tickClock()
        captions.render(SystemClock.elapsedRealtime())
        updateCancelButton()
        if (demo == null) Readiness.askOnce(this)
        showReadiness()
    }

    private fun updateCancelButton() {
        val phase = Hud.state.phase()
        val show = demo == null && (phase == Phase.LISTENING || phase == Phase.CONFIRMING || phase == Phase.SPEAKING)
        cancelBtn.visibility = if (show) View.VISIBLE else View.GONE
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
        demo?.stop()
        polls++
        main.removeCallbacksAndMessages(null)
        super.onPause()
    }

    /** 코어를 누름: 듣기를 시작하거나(듣는 중이면 끝내거나), 보내기 직전이면 그 전송을 취소하고 다시 듣는다. */
    private fun tap() {
        core.pulse()
        if (demo != null) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Readiness.fix(this, Need.MIC) {}
            return
        }
        Conversation.trigger(this, "hud")
    }

    /** 화면이 보이는 동안 PC 의 세션들을 몇 초마다 받아 온다. 화면을 떠나면 멈춘다. */
    private fun startPolling() {
        val mine = ++polls
        fun poll() {
            if (polls != mine) return
            core.watching = Watch.isOn(this)
            val link = AgentWorld.load(this)
            if (link == null) {
                core.linked = false
                sessions.sessions = emptyList()
                sessions.note = "연결 안 됨 — SETUP 에서 Agent World 를 연결하세요"
                main.postDelayed(::poll, POLL_MS)
                return
            }
            pollExecutor.execute {
                val result = runCatching { HudSession.list(AgentWorld.snapshot(link)) }
                main.post {
                    if (polls != mine) return@post
                    result.onSuccess {
                        core.linked = true
                        sessions.note = if (it.isEmpty()) "PC 에 세션이 없습니다" else null
                        sessions.sessions = it
                    }.onFailure {
                        core.linked = false
                        sessions.sessions = emptyList()
                        sessions.note = "신호 없음 — PC 에 닿지 않습니다"
                    }
                    main.postDelayed(::poll, POLL_MS)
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
        addView(mono("JARVIS", 14f, HudColors.CYAN, 0.55f).apply { typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) })
        addView(mono("VOICE LINK", 9f, HudColors.alpha(HudColors.DIM, 0.9f), 0.3f).apply { setPadding(px(10), px(3), 0, 0) })
        addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        clock = mono("--:--", 13f, HudColors.ICE, 0.12f).apply { setPadding(0, 0, px(14), 0) }
        addView(clock)
        addView(mono("SETUP", 10f, HudColors.CYAN, 0.3f).apply {
            setPadding(px(12), px(7), px(12), px(7))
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
        const val POLL_MS = 5_000L

        /** 5초마다 OS 스레드를 새로 만들지 않고 단일 데몬 스레드를 재사용한다. */
        val pollExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "jarvis-hud-poll").apply { isDaemon = true } }
    }
}
