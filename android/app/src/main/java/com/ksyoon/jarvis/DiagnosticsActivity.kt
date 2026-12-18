package com.ksyoon.jarvis

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 진단: 시험 도구와 로그. 부를 속삭을 고르고, 듣기와 마이크 서비스를 직접 돌려 보고, 결과 로그를 본다.
 * 설정 화면의 맨 아래에서 연다. 연결·목소리·보고 모드는 설정에 있다.
 */
class DiagnosticsActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var targetButton: Button
    private lateinit var serviceButton: Button
    private lateinit var log: TextView
    private lateinit var scroll: ScrollView
    private val dp by lazy { resources.displayMetrics.density }
    private val refresh: () -> Unit = { render() }
    private val hudChanged: () -> Unit = { syncKeepScreenOn() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HudTheme.edgeToEdge(window)

        // 버튼은 위에 고정하고 로그만 스크롤한다: 로그가 쌓여도 버튼이 밀려나지 않게.
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(6), px(16), px(14))
        }
        column.addView(HudTheme.header(this, "DIAGNOSTICS", "진단"))

        val statusCard = HudTheme.card(this, padDp = 12).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(12) }
        }
        status = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(HudColors.ICE)
            setLineSpacing(0f, 1.3f)
        }
        statusCard.addView(status)
        column.addView(statusCard)

        targetButton = HudTheme.button(this, "", compact = true) { cycleTarget() }.apply {
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(10) }
        }
        column.addView(targetButton)
        column.addView(HudTheme.buttonRow(
            this,
            HudTheme.button(this, "권한 요청 (마이크·알림)", compact = true) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS), 1)
            },
            HudTheme.button(this, "지금 듣기 / 그만 듣기", primary = true, compact = true) { Conversation.trigger(this, "button") },
            topMarginDp = 8,
        ))
        serviceButton = HudTheme.button(this, "", compact = true) { toggleService() }
        column.addView(HudTheme.buttonRow(
            this,
            serviceButton,
            HudTheme.button(this, "${ListenService.DELAY_MS / 1000}초 뒤 듣기", compact = true) {
                if (startMicService()) startService(ListenService.intent(this, ListenService.ACTION_LISTEN_LATER))
            },
            topMarginDp = 8,
        ))
        column.addView(HudTheme.buttonRow(
            this,
            HudTheme.button(this, "로그 복사", compact = true) {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("jarvis log", Diagnostics.read(this)))
            },
            HudTheme.button(this, "로그 지우기", compact = true) { Diagnostics.clear(this) },
            topMarginDp = 8,
        ))

        log = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(HudColors.alpha(HudColors.ICE, 0.88f))
            setLineSpacing(0f, 1.22f)
            setTextIsSelectable(true)
            setPadding(px(12), px(10), px(12), px(10))
        }
        scroll = ScrollView(this).apply {
            addView(log)
            background = GradientDrawable().apply {
                setColor(HudTheme.TERMINAL_BG)
                cornerRadius = 12 * dp
                setStroke(px(1), HudColors.alpha(HudColors.CYAN, 0.22f))
            }
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = px(12) }
        }
        column.addView(scroll)

        val root = FrameLayout(this).apply {
            background = HudBackdrop(dp)
            addView(column, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            setOnApplyWindowInsetsListener { _, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                column.setPadding(px(16) + bars.left, px(6) + bars.top, px(16) + bars.right, px(14) + bars.bottom)
                insets
            }
        }
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        Diagnostics.appVisible = true
        Diagnostics.watch(refresh)
        Hud.watch(hudChanged)
        syncKeepScreenOn()
        render()
    }

    override fun onPause() {
        Diagnostics.appVisible = false
        Diagnostics.unwatch(refresh)
        Hud.unwatch(hudChanged)
        HudTheme.setKeepScreenOn(window, false)
        super.onPause()
    }

    private fun syncKeepScreenOn() {
        HudTheme.setKeepScreenOn(window, Hud.state.keepScreenOn())
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        render()
    }

    private fun render() {
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        status.text = buildString {
            // 속삭 설정의 "다른 앱에서 받아쓰기"가 켜져 있어야 보인다.
            append("속삭 서비스: ${mark(Soksak.installed(this@DiagnosticsActivity, Soksak.MAIN))}   ")
            append("시험판: ${mark(Soksak.installed(this@DiagnosticsActivity, Soksak.LAB))}\n")
            append("마이크 권한: ${mark(mic)}   어시스턴트: ${mark(Diagnostics.isAssistant(this@DiagnosticsActivity))}")
            append("\nAgent World: ${AgentWorld.load(this@DiagnosticsActivity)?.host ?: "연결 안 됨"}")
            append("   보고: ${if (Watch.isOn(this@DiagnosticsActivity)) "켜짐" else "꺼짐"}")
            append("\n목소리: ${when {
                GeminiVoice.isOn(this@DiagnosticsActivity) -> {
                    val count = GeminiVoice.keyCount(this@DiagnosticsActivity)
                    val tail = GeminiVoice.activeKeyTail(this@DiagnosticsActivity)
                    val endpoint = GeminiVoice.activeKeyEndpoint(this@DiagnosticsActivity)?.label?.let { ", $it" }.orEmpty()
                    val model = GeminiVoice.model(this@DiagnosticsActivity)
                    val modelTag = if (model == GeminiModel.FLASH) "" else ", ${model.label}"
                    "Gemini (${GeminiVoice.preset(this@DiagnosticsActivity).voice}$modelTag$endpoint, 키 ${count}개${tail?.let { ", …$it" }.orEmpty()})"
                }
                GeminiVoice.hasKey(this@DiagnosticsActivity) -> "기기 (Gemini 꺼짐 · 키 ${GeminiVoice.keyCount(this@DiagnosticsActivity)}개)"
                else -> "기기 (Gemini 키 없음)"
            }}\n호출어: ${when {
                !WakeWordService.running -> "꺼짐"
                WakeWordService.micPaused -> "일시중지"
                WakeWordService.routedDeviceLabel.isNotEmpty() -> "대기 중 (${WakeWordService.routedDeviceLabel}, 기준 ${"%.2f".format(WakeWordService.effectiveThreshold)})"
                else -> "대기 중"
            }}   이어듣기: ${if (Conversation.followUp(this@DiagnosticsActivity)) "켜짐" else "꺼짐"}   되읽기: ${if (Conversation.readBack(this@DiagnosticsActivity)) "켜짐" else "꺼짐"}")
        }
        targetButton.text = "부를 속삭: ${Soksak.target(this)}"
        serviceButton.text = if (ListenService.running) "마이크 서비스 끄기" else "마이크 서비스 시작"
        // 로그가 아주 길어져도 UI 렌더링을 막지 않게 최근 16KB 만 화면에 보인다(복사는 전체).
        val full = Diagnostics.read(this)
        log.text = if (full.length > DISPLAY_LOG_CHARS) "…(이전 로그 생략, 복사로 전체 확인)\n" + full.takeLast(DISPLAY_LOG_CHARS) else full
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun cycleTarget() {
        Soksak.setTarget(this, if (Soksak.target(this) == Soksak.MAIN) Soksak.LAB else Soksak.MAIN)
        render()
    }

    private fun toggleService() {
        if (ListenService.running) stopService(ListenService.intent(this)) else startMicService()
        status.postDelayed({ render() }, 300)
    }

    /** 마이크 권한 없이 마이크 종류의 포그라운드 서비스를 올리면 시스템이 앱을 죽인다. */
    private fun startMicService(): Boolean {
        if (ListenService.running) return true
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Diagnostics.log(this, "· 마이크 권한이 없어 마이크 서비스를 시작하지 않음 — 먼저 권한 요청을 누르세요")
            return false
        }
        startForegroundService(ListenService.intent(this))
        return true
    }

    private fun mark(ok: Boolean) = if (ok) "있음" else "없음"
    private fun px(v: Int) = (v * dp).toInt()

    private companion object {
        const val DISPLAY_LOG_CHARS = 16 * 1024
    }
}
