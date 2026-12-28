package com.ksyoon.jarvis

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/** 설정의 하위 메뉴. 첫 화면에는 이름과 지금 값 한 줄만 보인다. */
enum class SettingsPage(val code: String, val title: String) {
    WAKE("WAKE WORD", "호출어"),
    TALK("CONVERSATION", "대화 흐름"),
    BLUETOOTH("BLUETOOTH", "이어폰과 차"),
    VOICE("VOICE", "목소리"),
    WATCH("WATCH", "보고 모드"),
    LINK("LINK", "PC 연결"),
}

/** 첫 화면의 메뉴 아래에 보이는 지금 값 한 줄. 들어가 보지 않고도 켜졌는지 알 수 있게 한다. */
object SettingsSummary {
    fun wake(on: Boolean, model: WakeWordModel, mode: WakeWordMode, cleaning: Boolean): String =
        if (!on) "꺼짐"
        else listOfNotNull("켜짐", model.label, mode.label, if (cleaning && model.likesCleanSound) "잡소리 지움" else null).joinToString(" · ")

    fun talk(followUp: Boolean, voiceAck: Boolean, sendAck: Boolean, readBack: Boolean): String =
        listOfNotNull(
            if (followUp) "이어서 듣기" else null,
            if (voiceAck) "네, 보스" else null,
            if (sendAck) "전송 알림" else null,
            if (readBack) "되읽기" else null,
        ).joinToString(" · ").ifEmpty { "모두 꺼짐" }

    fun bluetooth(mic: Boolean, excluded: Int): String =
        (if (mic) "이어폰 마이크로 대기" else "폰 마이크로 대기") + if (excluded > 0) " · 제외 ${excluded}개" else ""

    fun voice(gemini: String?, focus: ResponseAudioFocusMode): String =
        "${gemini?.let { "Gemini $it" } ?: "기기 목소리"} · 다른 소리 ${focus.label}"

    fun watch(on: Boolean, summary: Boolean, followUp: Boolean, skipWorkerReports: Boolean = false): String =
        if (!on) "꺼짐"
        else listOfNotNull(
            "켜짐",
            if (skipWorkerReports) "반장·단독만" else null,
            if (summary) "요약" else null,
            if (followUp) "이어서 듣기" else null,
        ).joinToString(" · ")

    fun link(host: String?, target: String): String = if (host == null) "연결 안 됨" else "$target · $host"
}

/**
 * 설정. 첫 화면에는 준비 상태와 메뉴 목록만 두고, 설정은 주제별 하위 메뉴([SettingsPage])에 나눠 담는다.
 * HUD 의 SETUP 에서 연다. `askLink` 를 실어 열면 바로 연결 주소를 묻는다(HUD 의 준비 상태 줄에서).
 */
class SettingsActivity : Activity() {
    private lateinit var scroll: ScrollView
    private lateinit var holder: FrameLayout
    private lateinit var index: LinearLayout
    private val pages = LinkedHashMap<SettingsPage, LinearLayout>()
    private val summaries = LinkedHashMap<SettingsPage, TextView>()
    private var current: SettingsPage? = null
    private var indexScroll = 0
    /** 하위 메뉴에서 뒤로를 받는 [OnBackInvokedCallback]. 그 형은 Android 13 부터 있어 Any 로 든다. */
    private var backCallback: Any? = null
    private lateinit var readiness: LinearLayout
    private lateinit var linkDot: TextView
    private lateinit var linkStatus: TextView
    private lateinit var targetSessionStatus: TextView
    private lateinit var targetSessionButton: android.widget.Button
    private val twinEffortButtons = LinkedHashMap<String, TextView>()
    private lateinit var voiceStatus: TextView
    private val focusModeButtons = LinkedHashMap<ResponseAudioFocusMode, TextView>()
    private lateinit var wakeWord: Switch
    private lateinit var wakeBluetooth: Switch
    private lateinit var wakeBtExcludeStatus: TextView
    private lateinit var callPathButton: TextView
    private lateinit var callPathStatus: TextView
    private lateinit var callPathCopy: View
    private lateinit var wakeNote: TextView
    private lateinit var wakeModelNote: TextView
    private lateinit var wakeClean: Switch
    private lateinit var wakeCleanNote: TextView
    private val modelButtons = LinkedHashMap<WakeWordModel, TextView>()
    private val modeButtons = LinkedHashMap<WakeWordMode, TextView>()
    private lateinit var wakeThresholdLabel: TextView
    private lateinit var wakeThresholdBar: SeekBar
    private lateinit var wakeMeterRow: LinearLayout
    private lateinit var wakeMeterLabel: TextView
    private lateinit var micSampleButton: TextView
    private lateinit var wakeMeterFill: android.view.View
    private lateinit var followUp: Switch
    private lateinit var voiceAck: Switch
    private lateinit var sendAck: Switch
    private lateinit var readBack: Switch
    private lateinit var watch: Switch
    private lateinit var watchSummary: Switch
    private lateinit var watchFollowUp: Switch
    private lateinit var watchSkipWorkers: Switch
    private lateinit var keepHudAwake: Switch
    private var rendering = false
    private var peakScore = 0f
    private val dp by lazy { resources.displayMetrics.density }
    private val scoreListener: (Float) -> Unit = { score -> updateScoreMeter(score) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HudTheme.edgeToEdge(window)

        index = newColumn()
        index.addView(HudTheme.header(this, "SETUP", "설정"))
        holder = FrameLayout(this).apply { addView(index) }

        // 준비 상태: 빠진 것이 있으면 어느 메뉴보다 먼저 보여야 하므로 첫 화면에 둔다.
        readiness = HudTheme.card(this, padDp = 12)
        index.addView(readiness, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(14) })
        menu("LISTENING", "듣기", SettingsPage.WAKE, SettingsPage.TALK, SettingsPage.BLUETOOTH)
        menu("SPEAKING", "말하기", SettingsPage.VOICE, SettingsPage.WATCH)
        val appCard = menu("SYSTEM", "연결과 앱", SettingsPage.LINK)
        appCard.addView(rowDivider())
        appCard.addView(menuRow("진단과 시험 도구", TextView(this).apply { text = "로그, 부를 속삭, 마이크 점검" }) {
            startActivity(Intent(this, DiagnosticsActivity::class.java))
        })

        index.addView(HudTheme.sectionHeader(this, "DISPLAY", "화면"))
        val displayCard = HudTheme.card(this)
        keepHudAwake = switch("메인 화면 켜짐 유지") { on ->
            Hud.setAlwaysKeepScreenOn(this, on)
            Diagnostics.log(this, "· 메인 화면 켜짐 유지: ${if (on) "켬" else "끔"}")
        }.also(displayCard::addView)
        displayCard.addView(note().apply {
            text = "켜면 메인 HUD 화면이 떠 있는 동안에만 화면이 자동으로 꺼지지 않습니다. 앱을 내리거나 다른 앱으로 전환하면 즉시 원래대로 꺼지며, 메인 화면 상단 AWAKE 버튼에서도 바로 켜고 끌 수 있습니다."
        })
        index.addView(displayCard)

        buildWakePage()
        buildTalkPage()
        buildBluetoothPage()
        buildVoicePage()
        buildWatchPage()
        buildLinkPage()

        index.addView(TextView(this).apply {
            val ver = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?"
            text = "JARVIS  v$ver"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.2f
            gravity = Gravity.CENTER
            setTextColor(HudColors.alpha(HudColors.DIM, 0.7f))
            setPadding(0, px(22), 0, px(4))
        })

        scroll = ScrollView(this).apply {
            addView(holder)
            clipToPadding = false
            isVerticalScrollBarEnabled = false
        }
        val root = FrameLayout(this).apply {
            background = HudBackdrop(dp)
            addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            setOnApplyWindowInsetsListener { _, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                scroll.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        setContentView(root)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) backCallback = OnBackInvokedCallback { show(null) }
        show(savedInstanceState?.getString(PAGE)?.let { name -> SettingsPage.entries.firstOrNull { it.name == name } })
        if (savedInstanceState == null && intent.getBooleanExtra(ASK_LINK, false)) askLink()
    }

    private fun buildWakePage() {
        val wakeCard = card(SettingsPage.WAKE)
        wakeWord = switch("호출어로 깨우기") { on ->
            if (on) {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    Readiness.fix(this, Need.MIC) {}
                    render()
                    return@switch
                }
                WakeWord.setEnabled(this, true)
                WakeWordService.start(this)
            } else {
                WakeWord.setEnabled(this, false)
                WakeWordService.stop(this)
            }
            render()
        }.also(wakeCard::addView)
        wakeNote = note().also(wakeCard::addView)

        // 호출어 모델 선택(영어식 / 한국어식)
        wakeCard.addView(note(color = HudColors.ICE, size = 12f).apply {
            text = "알아들을 발음"
            setPadding(0, px(10), 0, px(6))
        })
        wakeCard.addView(tabRow(WakeWordModel.entries, modelButtons, { it.label }) { m ->
            if (m == WakeWord.model(this)) return@tabRow
            WakeWord.setModel(this, m)
            peakScore = 0f
            Diagnostics.log(this, "· 호출어 모델 고름: ${m.label}")
            render()
        })
        wakeModelNote = note().also(wakeCard::addView)
        wakeCard.addView(HudTheme.divider(this))
        wakeClean = switch("잡소리 지우고 듣기") { on ->
            WakeWord.setCleaning(this, on)
            Diagnostics.log(this, "· 잡소리 지우고 듣기: ${if (on) "켬" else "끔"}")
            render()
        }.also(wakeCard::addView)
        wakeCleanNote = note().also(wakeCard::addView)
        wakeCard.addView(HudTheme.divider(this))
        // 대기 조건 3단 선택(화면·충전 / 충전 중만 / 항상)
        wakeCard.addView(note(color = HudColors.ICE, size = 12f).apply {
            text = "언제 기다릴지"
            setPadding(0, 0, 0, px(6))
        })
        wakeCard.addView(tabRow(WakeWordMode.entries, modeButtons, { it.label }) { m ->
            WakeWord.setMode(this, m)
            Diagnostics.log(this, "· 호출어 대기 조건: ${m.label}")
            render()
        })

        wakeCard.addView(HudTheme.divider(this))
        // 민감도 슬라이더 (0.50 ~ 0.99, 낮을수록 예민, 모델마다 따로 기억)
        val steps = ((WakeWordDetector.MAX_THRESHOLD - WakeWordDetector.MIN_THRESHOLD) / WakeWordDetector.THRESHOLD_STEP).roundToInt()
        wakeThresholdLabel = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(HudColors.ICE)
            setPadding(0, 0, 0, px(2))
        }
        wakeThresholdBar = SeekBar(this).apply {
            max = steps
            HudTheme.styleSeekBar(this)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    val v = thresholdAt(p)
                    wakeThresholdLabel.text = thresholdText(v)
                    if (fromUser && !rendering) WakeWord.setThreshold(this@SettingsActivity, v)
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {
                    val v = thresholdAt(s.progress)
                    Diagnostics.log(this@SettingsActivity, "· 호출어 임계값: ${"%.2f".format(v)}")
                }
            })
        }
        wakeCard.addView(wakeThresholdLabel)
        wakeCard.addView(wakeThresholdBar)

        // 실시간 점수 확인 막대(호출어 대기 켜졌을 때만 보임)
        wakeMeterLabel = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(HudColors.DIM)
            setPadding(0, px(6), 0, px(4))
        }
        wakeMeterFill = android.view.View(this).apply {
            background = GradientDrawable().apply {
                setColor(HudColors.CYAN)
                cornerRadius = 3 * dp
            }
        }
        val meterTrack = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(HudTheme.SWITCH_OFF_TRACK)
                cornerRadius = 3 * dp
            }
            addView(wakeMeterFill, FrameLayout.LayoutParams(0, MATCH_PARENT))
        }
        wakeMeterRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(wakeMeterLabel)
            addView(meterTrack, LinearLayout.LayoutParams(MATCH_PARENT, px(6)))
            micSampleButton = HudTheme.button(this@SettingsActivity, MIC_SAMPLE_LABEL, compact = true) { recordMicSample() }.apply {
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(10) }
            }
            addView(micSampleButton)
        }
        wakeCard.addView(wakeMeterRow)
    }

    private fun buildTalkPage() {
        val talkCard = card(SettingsPage.TALK)
        followUp = switch("답이 끝나면 이어서 듣기") { on ->
            Conversation.setFollowUp(this, on)
            Diagnostics.log(this, "· 이어 듣기: ${if (on) "켬" else "끔"}")
            render()
        }.also(talkCard::addView)
        talkCard.addView(note().apply {
            text = "카드·HUD 화면이 떠 있거나 블루투스 오디오·이어폰으로 부른 대화에서 답이 끝난 뒤 5초 동안 자동으로 이어서 듣습니다(직접 호출은 8초 대기). 이 옵션이나 호출어 대기가 꺼져 있어도 질문·확인 응답 뒤에는 자동으로 이어 듣고, 아무 말도 없으면 조용히 대기로 돌아갑니다."
        })
        talkCard.addView(HudTheme.divider(this))
        voiceAck = switch("불렀을 때 말로 응답 (네, 보스.)") { on ->
            Conversation.setVoiceAck(this, on)
            Diagnostics.log(this, "· 호출 음성 응답: ${if (on) "켬" else "끔"}")
            render()
        }.also(talkCard::addView)
        talkCard.addView(note().apply {
            text = "켜면 직접 불렀을 때 뽕 소리 대신 “${Conversation.VOICE_ACK_TEXT}”라고 짧게 답한 뒤 듣습니다(한 번 저장되면 지연·할당량 소모 없음). 끄면 짧은 신호음으로 알립니다. 차·이어폰 마이크는 열리는 데 1초쯤 걸려, 열리면 신호음을 따로 냅니다."
        })
        talkCard.addView(HudTheme.divider(this))
        sendAck = switch("전송 확인 말로 알리기 (전달했습니다.)") { on ->
            Conversation.setSendAck(this, on)
            Diagnostics.log(this, "· 전송 확인 음성: ${if (on) "켬" else "끔"}")
            render()
        }.also(talkCard::addView)
        talkCard.addView(note().apply {
            text = "켜면 PC 서버 수신이 확인될 때 “${Conversation.SENT_ACK_TEXT}”라고 짧게 알립니다(전송이 4초 이상 지연되면 별도 안내). 끄면 짧은 확인음만 울립니다."
        })
        talkCard.addView(HudTheme.divider(this))
        readBack = switch("보내기 전에 들은 말을 읽어 주기") { on ->
            Conversation.setReadBack(this, on)
            Diagnostics.log(this, "· 되읽기: ${if (on) "켬" else "끔"}")
            render()
        }.also(talkCard::addView)
        talkCard.addView(note().apply {
            text = "끄면 들은 말은 화면에만 보이고 2초 뒤에 보냅니다. 켜면 기기 목소리로 읽어 드린 뒤 2초 뒤에 보냅니다. " +
                "보내기 전에 코어를 한 번 더 누르거나 측면 버튼을 누르면 전송을 취소합니다."
        })
    }

    private fun buildBluetoothPage() {
        val btCard = card(SettingsPage.BLUETOOTH)
        // 블루투스 이어폰 호출어 대기(옵션, 기본 끔)
        wakeBluetooth = switch("이어폰 마이크로 호출어 대기") { on ->
            WakeWord.setBluetoothMic(this, on)
            Diagnostics.log(this, "· 이어폰 호출어 대기: ${if (on) "켬" else "끔"}")
            render()
        }.also(btCard::addView)
        btCard.addView(note().apply {
            text = "블루투스 이어폰이 연결되고 음악·영상이 꺼져 있을 때만 이어폰 마이크로 호출어를 기다립니다. " +
                "음악을 틀면 즉시 일반 음질로 돌려주며, 통화 프로파일 특성상 이어폰 배터리가 더 닳을 수 있습니다."
        })
        wakeBtExcludeStatus = note(color = HudColors.DIM, size = 12f).apply {
            setPadding(0, px(8), 0, px(4))
        }
        btCard.addView(wakeBtExcludeStatus)
        btCard.addView(
            HudTheme.button(this, "블루투스 제외 기기 설정", compact = true) { askBluetoothExcludedDevices() },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(2) },
        )
        btCard.addView(HudTheme.divider(this))
        callPathButton = HudTheme.button(this, CALL_PATH_LABEL, primary = true) { toggleCallPathTest() }
        btCard.addView(callPathButton, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        btCard.addView(note().apply {
            text = "차를 세우고, 폰을 차에 연결한 채로 누르세요. “${Conversation.VOICE_ACK_TEXT}” 뒤에 차 스피커로 하나부터 여덟까지 세고 “뿅”을 냅니다. " +
                "처음 또렷하게 들린 숫자를 기억했다가 고르면 됩니다. 그때그때 다를 수 있으니 다섯 번쯤 해 주세요."
        })
        callPathStatus = note(color = HudColors.ICE, size = 13f).also(btCard::addView)
        callPathCopy = HudTheme.button(this, "시험 결과 복사", compact = true) {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("jarvis call path", callPathText()))
        }
        btCard.addView(callPathCopy, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(6) })
        renderCallPath()
    }

    private fun toggleCallPathTest() {
        if (CallPathTest.running) {
            CallPathTest.stop(this)
            return renderCallPath()
        }
        CallPathTest.start(this) { outcome ->
            if (isFinishing || isDestroyed) return@start
            renderCallPath(outcome.error)
            // 중간에 닫혔어도 숫자가 나갔으면 어디서부터 들렸는지는 쓸모가 있다.
            if (outcome.playedMs > 0) askFirstHeard()
        }
        if (CallPathTest.running) renderCallPath("듣고 계세요…")
    }

    private fun askFirstHeard() {
        val choices = CallPathTest.NUMBERS.mapIndexed { i, word -> word to FirstHeard(i + 1) } +
            listOf("숫자는 안 들리고 뿅만" to FirstHeard(0), "아무것도 안 들렸어요" to FirstHeard(-1))
        ask("처음 또렷하게 들린 숫자는?", choices.map { it.first }) { i ->
            val first = choices[i].second
            if (first.number < 0) return@ask recordCallPath(first, null)
            ask("마지막 “뿅”은 어땠나요?", CueHeard.entries.map { it.answer }) { recordCallPath(first, CueHeard.entries[it]) }
        }
    }

    private fun ask(title: String, choices: List<String>, picked: (Int) -> Unit) {
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(choices.toTypedArray()) { _, i -> picked(i) }
            .setNegativeButton("취소", null)
            .show()
        HudTheme.styleDialog(this, dialog)
    }

    private fun recordCallPath(first: FirstHeard, cue: CueHeard?) {
        CallPathTest.record(this, first, cue)
        renderCallPath()
    }

    private fun callPathText() = CallPathTest.history.mapIndexed { i, line -> "${i + 1}번: $line" }.joinToString("\n")

    private fun renderCallPath(message: String? = null) {
        callPathButton.text = if (CallPathTest.running) "그만하기" else CALL_PATH_LABEL
        callPathStatus.text = listOfNotNull(message, callPathText().ifEmpty { null }).joinToString("\n")
        callPathStatus.visibility = if (callPathStatus.text.isEmpty()) View.GONE else View.VISIBLE
        callPathCopy.visibility = if (CallPathTest.history.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun buildVoicePage() {
        val voiceCard = card(SettingsPage.VOICE)
        voiceStatus = note(color = HudColors.ICE, size = 13.5f).also(voiceCard::addView)
        // 창 안에서 Gemini 키를 넣거나 끄면 이 화면은 멈추지 않으므로 onResume 이 오지 않는다: 닫힐 때 다시 그린다.
        voiceCard.addView(
            HudTheme.button(this, "목소리와 신호음", primary = true) { VoicePicker(this) { render() }.show() },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(10) },
        )
        voiceCard.addView(HudTheme.divider(this))
        voiceCard.addView(note(color = HudColors.ICE, size = 12f).apply {
            text = "답·보고 낭독 중 다른 앱 소리"
            setPadding(0, 0, 0, px(6))
        })
        val focusRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        ResponseAudioFocusMode.entries.forEachIndexed { idx, m ->
            val tab = TextView(this).apply {
                text = m.label
                textSize = 12f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(px(6), px(8), px(6), px(8))
                isClickable = true
                setOnClickListener {
                    Speaker.setAudioFocusMode(this@SettingsActivity, m)
                    Diagnostics.log(this@SettingsActivity, "· 낭독 중 다른 앱 소리: ${m.label}")
                    render()
                }
            }
            focusModeButtons[m] = tab
            focusRow.addView(tab, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (idx > 0) leftMargin = px(6)
            })
        }
        voiceCard.addView(focusRow)
        voiceCard.addView(note().apply {
            text = "자비스가 답이나 보고를 읽는 동안 다른 앱(영어 학습·팟캐스트·음악 등) 재생을 잠시 멈출지, 음량만 작게 줄일지 고릅니다. 통화나 다른 앱이 마이크를 쓰는 중에는 기존처럼 낭독을 미룹니다."
        })
    }

    private fun buildWatchPage() {
        val watchCard = card(SettingsPage.WATCH)
        watch = switch("세션이 끝나면 소리로 알리기") { on ->
            if (!on) Watch.stop(this)
            else if (!Watch.start(this)) Diagnostics.log(this, "· 보고 모드: 연결이 설정되지 않음")
            render()
        }.also(watchCard::addView)
        watchCard.addView(note().apply { text = "PC 의 세션이 일을 마치거나 확인을 기다리면 알려 드립니다. 알림창에서도 끌 수 있습니다." })
        watchCard.addView(HudTheme.divider(this))
        watchSummary = switch("완료 시 마지막 응답 요약해 읽기") { on ->
            Watch.setSummary(this, on)
            Diagnostics.log(this, "· 보고 완료 요약: ${if (on) "켬" else "끔"}")
            render()
        }.also(watchCard::addView)
        watchCard.addView(note().apply {
            text = "켜면 다른 세션에서 응답이 왔을 때 세션 이름에 이어 마지막 응답을 Gemini Flash Lite 로 1~2문장 요약해 읽어 드립니다(키가 없거나 실패하면 앞부분만 짧게 발췌). 끄면 응답 도착 여부만 알립니다."
        })
        watchCard.addView(HudTheme.divider(this))
        watchFollowUp = switch("질문·확인 보고 뒤 이어서 듣기") { on ->
            Watch.setFollowUpOnQuestion(this, on)
            Diagnostics.log(this, "· 보고 질문 이어 듣기: ${if (on) "켬" else "끔"}")
            render()
        }.also(watchCard::addView)
        watchCard.addView(note().apply {
            text = "켜면 보고 알림이 질문·확인으로 끝나거나 세션이 확인을 기다릴 때, 대기 중인 다른 보고보다 먼저 5초 동안 자동으로 이어서 듣습니다(화면이 꺼져 있거나 블루투스 연결 시에도 동작하며, ‘답이 끝나면 이어서 듣기’와 독립적으로 동작)."
        })
        watchCard.addView(HudTheme.divider(this))
        watchSkipWorkers = switch("프로젝트 워커 완료 보고 건너뛰기") { on ->
            Watch.setSkipWorkerReports(this, on)
            Diagnostics.log(this, "· 워커 완료 보고 건너뛰기: ${if (on) "켬" else "끔"}")
            render()
        }.also(watchCard::addView)
        watchCard.addView(note().apply {
            text = "켜면 Agent World 프로젝트에 속한 워커 세션의 일반 완료 보고는 건너뛰고, 반장(리더) 세션과 단독 세션의 보고만 받습니다. 워커가 질문·권한 승인을 기다릴 때는 계속 알려 드립니다."
        })
    }

    private fun buildLinkPage() {
        val linkCard = card(SettingsPage.LINK)
        val linkRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        linkDot = TextView(this).apply {
            text = "●"
            textSize = 11f
            setPadding(0, 0, px(8), 0)
        }
        linkStatus = TextView(this).apply {
            textSize = 13.5f
            setTextColor(HudColors.ICE)
            typeface = Typeface.MONOSPACE
        }
        linkRow.addView(linkDot)
        linkRow.addView(linkStatus, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        linkCard.addView(linkRow)
        linkCard.addView(HudTheme.buttonRow(
            this,
            HudTheme.button(this, "주소 넣기", primary = true) { askLink() },
            HudTheme.button(this, "연결 시험") { testLink() },
            topMarginDp = 12,
        ))
        linkCard.addView(HudTheme.divider(this))
        targetSessionStatus = note(color = HudColors.ICE, size = 13f).also(linkCard::addView)
        linkCard.addView(note().apply {
            text = "Claude Code·Antigravity(agy)·Codex 중 PC에 띄워 둔 아무 세션이나 이름으로 고를 수 있습니다. " +
                "선택한 세션 작업 폴더에 resident/AGENTS.md(CLAUDE.md·GEMINI.md 포함)를 두면 동일한 자비스 규칙이 적용됩니다."
        })
        targetSessionButton = HudTheme.button(this, "대상 세션 고르기", compact = true) { pickTargetSession() }.also {
            linkCard.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(8) })
        }
        linkCard.addView(HudTheme.divider(this))
        linkCard.addView(note(color = HudColors.ICE, size = 12f).apply {
            text = "Twin 사고 수준 (기본값 low)"
            setPadding(0, 0, 0, px(6))
        })
        val twinEffortRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        TWIN_EFFORT_OPTIONS.forEachIndexed { idx, (value, label) ->
            val tab = TextView(this).apply {
                text = label
                textSize = 12f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(px(4), px(8), px(4), px(8))
                isClickable = true
                setOnClickListener {
                    AgentWorld.setTwinEffort(this@SettingsActivity, value)
                    Diagnostics.log(this@SettingsActivity, "· Twin 사고 수준: $label")
                    render()
                }
            }
            twinEffortButtons[value] = tab
            twinEffortRow.addView(tab, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (idx > 0) leftMargin = px(6)
            })
        }
        linkCard.addView(twinEffortRow)
        linkCard.addView(note().apply {
            text = "Twin 모드 세션에만 적용되며 일반 세션에는 영향 없음. low·medium·high는 /twin -t 옵션으로 보내고, 기본(미지정)은 /twin만 붙입니다."
        })
    }

    private fun newColumn() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(px(18), px(6), px(18), px(28))
    }

    /** 하위 메뉴 한 장을 만들고 설정을 담을 카드를 돌려준다. */
    private fun card(page: SettingsPage): LinearLayout {
        val column = newColumn().apply { visibility = View.GONE }
        column.addView(HudTheme.header(this, page.code, page.title) { show(null) })
        val card = HudTheme.card(this)
        column.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(14) })
        pages[page] = column
        holder.addView(column)
        return card
    }

    /** 첫 화면의 묶음 하나: 메뉴마다 이름과 지금 값 한 줄([SettingsSummary]). */
    private fun menu(code: String, label: String, vararg items: SettingsPage): LinearLayout {
        index.addView(HudTheme.sectionHeader(this, code, label))
        val card = HudTheme.card(this, padDp = 4)
        items.forEachIndexed { i, page ->
            if (i > 0) card.addView(rowDivider())
            val now = TextView(this).also { summaries[page] = it }
            card.addView(menuRow(page.title, now) { show(page) })
        }
        index.addView(card)
        return card
    }

    private fun rowDivider() = HudTheme.divider(this, verticalMarginDp = 0)

    private fun menuRow(title: String, now: TextView, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(px(12), px(12), px(10), px(12))
        background = HudTheme.rippleRounded(dp, Color.TRANSPARENT, Color.TRANSPARENT, 10f)
        isClickable = true
        setOnClickListener { onClick() }
        val texts = LinearLayout(this@SettingsActivity).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this@SettingsActivity).apply {
            text = title
            textSize = 15f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(HudColors.ICE)
        })
        texts.addView(now.apply {
            textSize = 12.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(HudColors.DIM)
            setPadding(0, px(2), 0, 0)
        })
        addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(TextView(this@SettingsActivity).apply {
            text = "›"
            textSize = 20f
            setTextColor(HudColors.alpha(HudColors.CYAN, 0.8f))
            setPadding(px(10), 0, px(2), 0)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
    }

    /** [page] 를 연다. null 이면 첫 화면으로 — 보던 자리 그대로. */
    private fun show(page: SettingsPage?) {
        if (current == null && page != null) indexScroll = scroll.scrollY
        current = page
        index.visibility = if (page == null) View.VISIBLE else View.GONE
        pages.forEach { (p, column) -> column.visibility = if (p == page) View.VISIBLE else View.GONE }
        val y = if (page == null) indexScroll else 0
        scroll.post { scroll.scrollTo(0, y) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // 첫 화면에서는 걸어 두지 않는다: 뒤로가 시스템 몫(화면 닫기)이 된다.
            backCallback?.let {
                val callback = it as OnBackInvokedCallback
                onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback)
                if (page != null) onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
            }
        }
    }

    /** Android 15 까지의 뒤로. 16 부터는 [backCallback] 으로만 온다. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        @Suppress("DEPRECATION")
        if (current != null) show(null) else super.onBackPressed()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        current?.let { outState.putString(PAGE, it.name) }
    }

    override fun onResume() {
        super.onResume()
        Diagnostics.appVisible = true
        WakeWordService.resumeIfEnabled(this)
        peakScore = 0f
        WakeWord.watchScore(scoreListener)
        render()
    }

    override fun onPause() {
        WakeWord.unwatchScore(scoreListener)
        WakeWord.cancelSample()
        micSampleButton.text = MIC_SAMPLE_LABEL
        CallPathTest.stop(this)
        renderCallPath()
        WakeWord.drainMeter()?.let { Diagnostics.log(this, "· 호출어 점수판: $it") }
        Diagnostics.appVisible = false
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        render()
    }

    private fun render() {
        rendering = true
        readiness.removeAllViews()
        val facts = Readiness.facts(this)
        val missing = Readiness.missing(facts)
        if (missing.isEmpty()) {
            readiness.addView(TextView(this).apply {
                text = "✓  모두 준비됐습니다"
                textSize = 14f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(HudColors.CYAN)
                setPadding(px(4), px(4), px(4), px(4))
            })
        } else {
            missing.forEachIndexed { idx, need ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(px(10), px(10), px(10), px(10))
                    background = if (need != Need.SOKSAK_APP) {
                        HudTheme.rippleRounded(dp, HudColors.alpha(HudColors.AMBER, 0.09f), HudColors.alpha(HudColors.AMBER, 0.35f), 10f)
                    } else {
                        GradientDrawable().apply {
                            setColor(HudColors.alpha(HudColors.AMBER, 0.08f))
                            cornerRadius = 10 * dp
                            setStroke(px(1), HudColors.alpha(HudColors.AMBER, 0.3f))
                        }
                    }
                    if (need != Need.SOKSAK_APP) {
                        isClickable = true
                        setOnClickListener { Readiness.fix(this@SettingsActivity, need) { askLink() } }
                    }
                }
                row.addView(TextView(this).apply {
                    text = "▲  ${need.say}"
                    textSize = 13f
                    setTextColor(HudColors.AMBER)
                    setLineSpacing(0f, 1.2f)
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                if (need != Need.SOKSAK_APP) {
                    row.addView(TextView(this).apply {
                        text = "›"
                        textSize = 18f
                        setTextColor(HudColors.alpha(HudColors.AMBER, 0.85f))
                        setPadding(px(8), 0, px(2), 0)
                    })
                }
                readiness.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    if (idx > 0) topMargin = px(8)
                })
            }
        }
        val link = AgentWorld.load(this)
        if (link != null) {
            linkDot.setTextColor(HudColors.CYAN)
            linkStatus.text = link.host
            linkStatus.setTextColor(HudColors.ICE)
        } else {
            linkDot.setTextColor(HudColors.AMBER)
            linkStatus.text = "연결 안 됨 — 들은 말을 보내지 못합니다"
            linkStatus.setTextColor(HudColors.DIM)
        }
        val target = AgentWorld.targetSession(this)
        targetSessionStatus.text = if (target == Turn.NAME) {
            "상주 대상 세션: $target (기본값)"
        } else {
            "상주 대상 세션: $target (기본값 ${Turn.NAME})"
        }
        targetSessionButton.isEnabled = true
        targetSessionButton.alpha = 1f
        val curTwinEffort = AgentWorld.twinEffort(this)
        twinEffortButtons.forEach { (value, tab) ->
            val selected = value == curTwinEffort
            tab.setTextColor(if (selected) HudColors.ICE else HudColors.DIM)
            tab.background = HudTheme.rippleRounded(
                dp,
                fill = if (selected) HudColors.alpha(HudColors.CYAN, 0.18f) else HudTheme.TERMINAL_BG,
                stroke = if (selected) HudColors.alpha(HudColors.CYAN, 0.7f) else HudColors.alpha(HudColors.CYAN, 0.2f),
                radiusDp = 8f,
            )
        }
        voiceStatus.text = when {
            GeminiVoice.isOn(this) -> {
                val count = GeminiVoice.keyCount(this)
                val tail = GeminiVoice.activeKeyTail(this)
                val endpoint = GeminiVoice.activeKeyEndpoint(this)
                val model = GeminiVoice.model(this)
                val dsp = GeminiVoice.dspMode(this)
                val temp = GeminiVoice.temperature(this)
                val modelTag = if (model == GeminiModel.FLASH) "" else " · ${model.label}"
                val dspTag = if (dsp == VoiceDspMode.RAW) "" else " · ${dsp.label}"
                val tempTag = if (temp == GeminiTts.TEMPERATURE_DEFAULT) "" else " · 온도 ${GeminiTts.formatTemperature(temp)}"
                val endpointTag = endpoint?.let { " · ${it.label}" }.orEmpty()
                val keyInfo = if (tail != null) " · 키 ${count}개, …$tail" else ""
                "Gemini (${GeminiVoice.preset(this).label}$modelTag$dspTag$tempTag$endpointTag$keyInfo) — 한도·오프라인 시 기기 목소리"
            }
            GeminiVoice.hasKey(this) -> "기기 목소리 (Gemini 꺼짐 · 키 ${GeminiVoice.keyCount(this)}개)"
            else -> "기기 목소리 (Gemini 키 없음)"
        }
        val curFocus = Speaker.audioFocusMode(this)
        focusModeButtons.forEach { (m, tab) ->
            val selected = m == curFocus
            tab.setTextColor(if (selected) HudColors.ICE else HudColors.DIM)
            tab.background = HudTheme.rippleRounded(
                dp,
                fill = if (selected) HudColors.alpha(HudColors.CYAN, 0.18f) else HudTheme.TERMINAL_BG,
                stroke = if (selected) HudColors.alpha(HudColors.CYAN, 0.7f) else HudColors.alpha(HudColors.CYAN, 0.2f),
                radiusDp = 8f,
            )
        }
        wakeWord.isChecked = WakeWord.isEnabled(this)
        wakeBluetooth.isChecked = WakeWord.bluetoothMic(this)
        val excluded = WakeWord.bluetoothExcludedDeviceSet(this)
        wakeBtExcludeStatus.text = if (excluded.isEmpty()) {
            "호출어 블루투스 제외 기기: 없음 (차량 블루투스는 자동으로 제외됩니다)"
        } else {
            "호출어 블루투스 제외 기기 (${excluded.size}개): ${excluded.joinToString(", ")}"
        }
        val model = WakeWord.model(this)
        wakeNote.text = "앱 밖에서도 “${model.phrase}”라고 부르면 자동으로 깨어납니다(온디바이스 microWakeWord v2). " +
            "켜 둔 동안 알림창에 표시되며 거기서 바로 끌 수 있습니다."
        wakeModelNote.text = model.note
        wakeClean.isEnabled = model.likesCleanSound
        wakeClean.isChecked = WakeWord.cleaning(this)
        wakeCleanNote.text = if (model.likesCleanSound) {
            "달리는 차처럼 시끄러운 곳에서 켜세요. 사람 말이 들릴 때만 잡소리를 지운 뒤 호출어를 찾습니다. 배터리를 조금 더 씁니다."
        } else {
            "“${WakeWordModel.KOREAN.label}”를 골랐을 때만 쓸 수 있습니다."
        }
        markTab(modelButtons, model)
        markTab(modeButtons, WakeWord.mode(this))
        val th = WakeWord.threshold(this)
        wakeThresholdLabel.text = thresholdText(th)
        wakeThresholdBar.progress = ((th - WakeWordDetector.MIN_THRESHOLD) / WakeWordDetector.THRESHOLD_STEP).roundToInt().coerceIn(0, wakeThresholdBar.max)
        wakeMeterRow.visibility = if (WakeWord.isEnabled(this)) View.VISIBLE else View.GONE
        if (WakeWord.isEnabled(this)) updateScoreMeter(WakeWord.lastScore)
        followUp.isChecked = Conversation.followUp(this)
        voiceAck.isChecked = Conversation.voiceAck(this)
        sendAck.isChecked = Conversation.sendAck(this)
        readBack.isChecked = Conversation.readBack(this)
        watch.isChecked = Watch.isOn(this)
        watch.isEnabled = facts.linked || Watch.isOn(this)
        watchSummary.isChecked = Watch.summary(this)
        watchFollowUp.isChecked = Watch.followUpOnQuestion(this)
        watchSkipWorkers.isChecked = Watch.skipWorkerReports(this)
        keepHudAwake.isChecked = Hud.alwaysKeepScreenOn(this)
        renderSummaries()
        rendering = false
    }

    private fun renderSummaries() {
        fun now(page: SettingsPage, text: String) { summaries[page]?.text = text }
        now(SettingsPage.WAKE, SettingsSummary.wake(WakeWord.isEnabled(this), WakeWord.model(this), WakeWord.mode(this), WakeWord.cleaning(this)))
        now(SettingsPage.TALK, SettingsSummary.talk(Conversation.followUp(this), Conversation.voiceAck(this), Conversation.sendAck(this), Conversation.readBack(this)))
        now(SettingsPage.BLUETOOTH, SettingsSummary.bluetooth(WakeWord.bluetoothMic(this), WakeWord.bluetoothExcludedDeviceSet(this).size))
        now(SettingsPage.VOICE, SettingsSummary.voice(if (GeminiVoice.isOn(this)) GeminiVoice.preset(this).label else null, Speaker.audioFocusMode(this)))
        now(SettingsPage.WATCH, SettingsSummary.watch(Watch.isOn(this), Watch.summary(this), Watch.followUpOnQuestion(this), Watch.skipWorkerReports(this)))
        now(SettingsPage.LINK, SettingsSummary.link(AgentWorld.load(this)?.host, AgentWorld.targetSession(this)))
    }

    /** 이어폰 호출어 대기에서 SCO 마이크를 잡지 않을 블루투스 기기 목록을 편집한다(예: EV6 등 차량 블루투스). */
    private fun askBluetoothExcludedDevices() {
        val current = WakeWord.bluetoothExcludedDevices(this)
        val connected = WakeWord.connectedBluetoothMicName(this)
        val input = EditText(this).apply {
            setText(current)
            setSelection(text.length)
            hint = "예: EV6, KIA (쉼표 또는 줄바꿈으로 구분)"
            minLines = 2
            maxLines = 4
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        HudTheme.styleInput(this, input)
        val wrap = FrameLayout(this).apply {
            setPadding(px(20), px(8), px(20), px(4))
            addView(input, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val builder = AlertDialog.Builder(this)
            .setTitle("호출어 블루투스 제외 기기")
            .setMessage("차량 블루투스는 자동으로 제외됩니다. 여기에 넣은 이름(부분 일치)과 맞는 블루투스 기기도 이어폰 호출어 대기 중 마이크(SCO)를 잡지 않습니다.")
            .setView(wrap)
            .setPositiveButton("저장") { _, _ ->
                WakeWord.setBluetoothExcludedDevices(this, input.text.toString())
                val count = WakeWord.bluetoothExcludedDeviceSet(this).size
                Diagnostics.log(this, "· 호출어 블루투스 제외 기기 저장 (${count}개)")
                render()
            }
            .setNegativeButton("취소", null)
        if (connected != null && !WakeWordPolicy.isBluetoothDeviceExcluded(connected, WakeWord.bluetoothExcludedDeviceSet(this))) {
            builder.setNeutralButton("현재 기기 제외 ($connected)") { _, _ ->
                val updated = WakeWordPolicy.appendExcludedBluetoothDevice(current, connected)
                WakeWord.setBluetoothExcludedDevices(this, updated)
                val count = WakeWord.bluetoothExcludedDeviceSet(this).size
                Diagnostics.log(this, "· 호출어 블루투스 제외 기기 추가 (총 ${count}개)")
                render()
            }
        }
        val dialog = builder.show()
        HudTheme.styleDialog(this, dialog)
    }

    /** 열쇠가 붙은 주소를 사용자가 직접 붙여넣는다. 열쇠는 로그에 남기지 않는다. */
    private fun askLink() {
        // 저장한 뒤 시험 결과가 보이는 곳에서 묻는다.
        show(SettingsPage.LINK)
        val input = EditText(this).apply {
            hint = "https://…:4780/#k=…"
            // 자판이 이 글을 배우거나 추천에 띄우지 않게 한다.
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        HudTheme.styleInput(this, input)
        val wrap = FrameLayout(this).apply {
            setPadding(px(20), px(8), px(20), px(4))
            addView(input, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Agent World 주소")
            .setMessage("열쇠가 붙은 주소를 붙여넣으세요. 이 열쇠는 PC의 모든 세션을 조종합니다.")
            .setView(wrap)
            .setPositiveButton("저장") { _, _ ->
                val link = Link.parse(input.text.toString())
                if (link == null) {
                    linkDot.setTextColor(HudColors.AMBER)
                    linkStatus.text = "주소를 읽지 못했습니다 — https 주소와 #k= 열쇠가 있어야 합니다"
                } else {
                    AgentWorld.save(this, link)
                    Diagnostics.log(this, "· 연결 설정: 저장함")
                    render()
                    testLink()
                }
            }
            .setNeutralButton("연결 지우기") { _, _ ->
                AgentWorld.forget(this)
                Diagnostics.log(this, "· 연결 설정: 지움")
                render()
            }
            .setNegativeButton("취소", null)
            .show()
        HudTheme.styleDialog(this, dialog)
    }

    /** PC 에서 열려 있는 세션 목록을 받아 상주 대상 세션을 고르거나 직접 이름을 입력한다. */
    private fun pickTargetSession() {
        val link = AgentWorld.load(this)
        if (link == null) {
            askTargetSessionName()
            return
        }
        val current = AgentWorld.targetSession(this)
        targetSessionStatus.text = "열린 세션 불러오는 중…"
        val app = applicationContext
        thread(name = "jarvis-target-list") {
            val result = runCatching {
                val agents = AgentWorld.snapshot(link).getJSONArray("agents")
                Turn.candidates((0 until agents.length()).map(agents::getJSONObject), current)
            }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                render()
                result.onSuccess { list ->
                    if (list.isEmpty()) {
                        askTargetSessionName("PC에서 이름 붙은 열린 세션을 찾지 못했습니다. 대상 세션 이름을 직접 입력하세요.")
                        return@onSuccess
                    }
                    val labels = list.map { c ->
                        val mark = if (c.name == current) "●" else "○"
                        val meta = listOfNotNull(
                            c.vendor.ifBlank { null },
                            if (c.twin) "twin" else null,
                            c.where.ifBlank { null },
                            c.status.ifBlank { null },
                            if (c.count > 1) "중복 ${c.count}개" else null,
                        ).joinToString(" · ")
                        val titleTag = if (c.title.isNotBlank() && !c.title.equals(c.name, ignoreCase = true) && !c.title.equals(c.where, ignoreCase = true)) {
                            " — ${c.title.take(28)}"
                        } else ""
                        "$mark ${c.name}$titleTag\n   [$meta]"
                    }.toMutableList()
                    labels += "직접 이름 입력…"
                    val builder = AlertDialog.Builder(this)
                        .setTitle("상주 대상 세션 선택 (현재: $current)")
                        .setItems(labels.toTypedArray()) { _, which ->
                            if (which == list.size) {
                                askTargetSessionName()
                            } else {
                                applyTargetSession(list[which].name)
                            }
                        }
                        .setNegativeButton("취소", null)
                    if (current != Turn.NAME) {
                        builder.setNeutralButton("기본값 (${Turn.NAME})") { _, _ -> applyTargetSession(Turn.NAME) }
                    }
                    val dialog = builder.show()
                    HudTheme.styleDialog(this, dialog)
                }.onFailure { e ->
                    Diagnostics.log(app, "· 대상 세션 목록 조회 실패: ${e.javaClass.simpleName}")
                    askTargetSessionName("PC 스냅샷을 불러오지 못해 직접 입력합니다 (${e.javaClass.simpleName}).")
                }
            }
        }
    }

    private fun askTargetSessionName(message: String? = null) {
        val current = AgentWorld.targetSession(this)
        val input = EditText(this).apply {
            hint = Turn.NAME
            setText(current)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setSelection(text.length)
        }
        HudTheme.styleInput(this, input)
        val wrap = FrameLayout(this).apply {
            setPadding(px(20), px(8), px(20), px(4))
            addView(input, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("상주 대상 세션 이름")
            .setMessage(message ?: "herdr에서 띄운 대상 세션 이름을 입력하세요(비우면 기본값 ${Turn.NAME}). Claude·AGY·Codex 어느 에이전트든 사용할 수 있습니다.")
            .setView(wrap)
            .setPositiveButton("저장") { _, _ -> applyTargetSession(input.text.toString()) }
            .setNeutralButton("기본값 (${Turn.NAME})") { _, _ -> applyTargetSession(Turn.NAME) }
            .setNegativeButton("취소", null)
            .show()
        HudTheme.styleDialog(this, dialog)
    }

    private fun applyTargetSession(name: String) {
        val saved = AgentWorld.setTargetSession(this, name)
        Diagnostics.log(this, "· 상주 대상 세션 변경: $saved")
        render()
        if (AgentWorld.load(this) != null) testLink()
    }

    /** 스냅샷을 한 번 받아 본다: 테일넷 주소로 닿는지, 선택한 상주 대상 세션이 있는지. 결과는 화면과 로그에. */
    private fun testLink() {
        val link = AgentWorld.load(this) ?: run {
            linkDot.setTextColor(HudColors.AMBER)
            linkStatus.text = "연결이 설정되지 않았습니다"
            return
        }
        linkDot.setTextColor(HudColors.DIM)
        linkStatus.text = "시험 중…"
        val app = applicationContext
        val target = AgentWorld.targetSession(app)
        thread(name = "jarvis-link-test") {
            val startedAt = SystemClock.elapsedRealtime()
            val (ok, result) = try {
                val agents = AgentWorld.snapshot(link).getJSONArray("agents")
                val found = when (val pick = Turn.pick((0 until agents.length()).map(agents::getJSONObject), target)) {
                    is Turn.Pick.Found -> {
                        val vendor = pick.agent.optString("vendor").ifBlank { null }
                        val twin = pick.agent.optBoolean("twin", false)
                        val tag = listOfNotNull(target, vendor, if (twin) "twin" else null).joinToString(" · ")
                        "대상($tag) ${pick.agent.optString("status")}"
                    }
                    is Turn.Pick.Many -> "대상($target)이 ${pick.count}개 — 하나만 두세요"
                    Turn.Pick.None -> "대상($target) 없음 — PC 에서 $target 세션을 띄우세요"
                }
                true to "닿음 — 세션 ${agents.length()}개, $found"
            } catch (e: AgentWorldError) {
                false to "실패 — ${e.say}"
            } catch (e: Exception) {
                false to "실패 — PC 에 닿지 못했습니다 (${e.javaClass.simpleName})"
            }
            val ms = SystemClock.elapsedRealtime() - startedAt
            Diagnostics.log(app, "· 연결 시험: ${if (ok) "OK" else "FAIL"} $result ($ms ms)")
            runOnUiThread {
                if (!isFinishing) {
                    linkDot.setTextColor(if (ok) HudColors.CYAN else HudColors.AMBER)
                    linkStatus.text = "$result (${ms} ms)"
                }
            }
        }
    }

    private fun note(color: Int = HudColors.DIM, size: Float = 12.5f) = TextView(this).apply {
        textSize = size
        setTextColor(color)
        setLineSpacing(0f, 1.25f)
        setPadding(0, px(4), 0, 0)
    }

    private fun switch(label: String, changed: (Boolean) -> Unit) = Switch(this).apply {
        text = label
        textSize = 14.5f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        HudTheme.styleSwitch(this)
        setPadding(0, px(2), 0, px(2))
        setOnCheckedChangeListener { _, on -> if (!rendering) changed(on) }
    }

    /** 여럿 중 하나를 고르는 버튼 줄. 고른 표시는 [markTab] 이 한다. */
    private fun <T> tabRow(items: List<T>, into: MutableMap<T, TextView>, label: (T) -> String, picked: (T) -> Unit) =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            items.forEachIndexed { idx, item ->
                val tab = TextView(this@SettingsActivity).apply {
                    text = label(item)
                    textSize = 12f
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setPadding(px(6), px(8), px(6), px(8))
                    isClickable = true
                    setOnClickListener { picked(item) }
                }
                into[item] = tab
                addView(tab, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                    if (idx > 0) leftMargin = px(6)
                })
            }
        }

    private fun <T> markTab(tabs: Map<T, TextView>, current: T) = tabs.forEach { (item, tab) ->
        val selected = item == current
        tab.isSelected = selected
        tab.setTextColor(if (selected) HudColors.ICE else HudColors.DIM)
        tab.background = HudTheme.rippleRounded(
            dp,
            fill = if (selected) HudColors.alpha(HudColors.CYAN, 0.18f) else HudTheme.TERMINAL_BG,
            stroke = if (selected) HudColors.alpha(HudColors.CYAN, 0.7f) else HudColors.alpha(HudColors.CYAN, 0.2f),
            radiusDp = 8f,
        )
    }

    private fun thresholdAt(progress: Int): Float =
        ((WakeWordDetector.MIN_THRESHOLD + progress * WakeWordDetector.THRESHOLD_STEP) * 100).roundToInt() / 100f

    private fun thresholdText(v: Float): String =
        "감지 임계값  ${"%.2f".format(v)}  (낮을수록 예민 · 높을수록 엄격)"

    /** 감지기가 실제로 듣는 소리를 짧게 녹음해 다운로드 폴더에 저장하고, 원하면 바로 보낼 수 있게 연다. */
    private fun recordMicSample() {
        micSampleButton.text = "녹음 중… “${WakeWord.model(this).phrase}”를 세 번 말해 주세요"
        WakeWord.startSample { sample ->
            micSampleButton.text = MIC_SAMPLE_LABEL
            Diagnostics.log(this, "· 마이크 소리 점검 (${WakeWord.model(this).key}): ${sample.summary()}")
            val uri = runCatching { sample.save(this) }
                .onFailure { Diagnostics.log(this, "· 마이크 녹음 저장 실패: ${it.javaClass.simpleName}: ${it.message}") }
                .getOrNull()
            if (uri == null) {
                Toast.makeText(this, "녹음을 저장하지 못했습니다", Toast.LENGTH_LONG).show()
                return@startSample
            }
            Toast.makeText(this, "다운로드 폴더에 저장했습니다", Toast.LENGTH_LONG).show()
            val send = Intent(Intent.ACTION_SEND).setType("audio/x-wav").putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(send, "마이크 녹음 보내기"))
        }
    }

    private fun updateScoreMeter(score: Float) {
        if (score > peakScore) peakScore = score
        val th = WakeWord.threshold(this)
        val stateTag = when {
            !WakeWordService.running -> "시작 중…"
            WakeWordService.bluetoothActive -> "이어폰 대기"
            WakeWordService.micPaused && WakeWordService.mediaYielding -> "음악 재생 중"
            WakeWordService.micPaused -> "일시중지"
            else -> "대기 중"
        }
        wakeMeterLabel.text = "[$stateTag]  점수 ${"%.2f".format(score)}  (최고 ${"%.2f".format(peakScore)})\n" +
            "들리는 소리 ${WakeWord.lastPeak}  ·  사람 말 ${(WakeWord.lastVad * 100).roundToInt()}%"
        wakeMeterLabel.setTextColor(if (score >= th) HudColors.CYAN else HudColors.DIM)
        val track = wakeMeterFill.parent as? android.view.View ?: return
        val full = track.width
        if (full > 0) {
            val lp = wakeMeterFill.layoutParams
            lp.width = (full * score.coerceIn(0f, 1f)).toInt()
            wakeMeterFill.layoutParams = lp
        }
    }

    private fun px(v: Int) = (v * dp).toInt()

    companion object {
        const val ASK_LINK = "askLink"
        private const val PAGE = "page"
        private const val CALL_PATH_LABEL = "차 소리 시험"
        private const val MIC_SAMPLE_LABEL = "마이크 소리 녹음해 보기 (${MicSample.SECONDS}초)"
        private val TWIN_EFFORT_OPTIONS = listOf(
            "low" to "low",
            "medium" to "medium",
            "high" to "high",
            "default" to "기본(미지정)",
        )

        fun open(ctx: Context, askLink: Boolean = false) =
            ctx.startActivity(Intent(ctx, SettingsActivity::class.java).putExtra(ASK_LINK, askLink))
    }
}
