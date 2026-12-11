package com.ksyoon.jarvis

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.speech.tts.Voice
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * 목소리: 위는 Gemini 목소리(온라인 — 켜고 끄기, API 키), 아래는 기기 목소리(인터넷이 없을 때 쓰는 것 — 폰에 받아 둔
 * 한국어 음성 가운데 하나와 빠르기·높낮이, 고르거나 움직이면 곧바로 들려 준다). 기기 목소리는 "저장"을 눌러야 남고
 * "취소"면 원래대로 돌아간다. Gemini 의 켜고 끄기와 키는 누르는 즉시 남는다. 신호음도 여기서 차례로 들어 볼 수 있다.
 */
/** [closed] 는 창이 닫힐 때(저장·취소 모두) 불린다: 부른 화면이 목소리 상태를 다시 그리게. */
class VoicePicker(private val activity: Activity, private val closed: () -> Unit = {}) {
    private val main = Handler(Looper.getMainLooper())
    private val dp = activity.resources.displayMetrics.density

    fun show() {
        Speaker.koreanVoices(activity) { voices, current -> build(voices, current) }
    }

    private fun build(voices: List<Voice>, current: String?) {
        if (activity.isFinishing) return
        val saved = VoicePrefs.load(activity)
        var choice = saved
        Diagnostics.log(activity, "· 목소리 고르기: 한국어 음성 ${voices.size}개, 지금 ${current ?: "없음"}")

        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(18), px(8), px(18), px(4))
        }
        var dialog: AlertDialog? = null
        var unwatchGemini: (() -> Unit)? = null
        unwatchGemini = gemini(column) { dialog?.dismiss(); show() }

        column.addView(HudTheme.divider(activity, verticalMarginDp = 14))
        column.addView(heading("OFFLINE", "기기 목소리 — 인터넷이 없을 때"))
        column.addView(TextView(activity).apply {
            text = if (voices.isEmpty()) "한국어 음성을 찾지 못했습니다. 폰의 설정 → 텍스트 음성 변환에서 한국어 음성을 받아 주세요."
            else "폰에 받아 둔 한국어 음성입니다. 고르면 바로 들려 드립니다. 남성·여성 구분은 엔진이 알려 주지 않아 들어 보고 고르셔야 합니다."
            textSize = 12.5f
            setTextColor(HudColors.DIM)
            setLineSpacing(0f, 1.22f)
            setPadding(0, 0, 0, px(8))
        })
        val group = RadioGroup(activity)
        val ids = HashMap<Int, String?>()
        fun option(label: String, name: String?) = RadioButton(activity).apply {
            id = View.generateViewId()
            text = label
            textSize = 13.5f
            HudTheme.styleRadio(this)
            ids[id] = name
            group.addView(this)
            if (name == saved.voice) group.check(id)
        }
        option("기본 (엔진이 고른 한국어 음성)", null)
        voices.forEach { v ->
            option(VoicePrefs.label(v.name, v.isNetworkConnectionRequired, v.quality >= Voice.QUALITY_HIGH, v.name == current), v.name)
        }
        column.addView(group)

        fun preview() {
            Speaker.use(activity, choice)
            Speaker.stop()
            Speaker.say(activity, SAMPLE, cloud = false)
        }
        group.setOnCheckedChangeListener { _, id ->
            choice = choice.copy(voice = ids[id])
            preview()
        }

        column.addView(slider("빠르기", "%.2f배", choice.rate, VoicePrefs.RATE_MIN, VoicePrefs.RATE_MAX) {
            choice = choice.copy(rate = it)
            preview()
        })
        column.addView(slider("높낮이", "%.2f", choice.pitch, VoicePrefs.PITCH_MIN, VoicePrefs.PITCH_MAX) {
            choice = choice.copy(pitch = it)
            preview()
        })
        column.addView(HudTheme.buttonRow(
            activity,
            HudTheme.button(activity, "미리 듣기", compact = true) { preview() },
            HudTheme.button(activity, "신호음 듣기", compact = true) { earcons() },
            topMarginDp = 12,
        ))

        dialog = AlertDialog.Builder(activity)
            .setTitle("목소리와 신호음")
            .setView(ScrollView(activity).apply { addView(column) })
            .setPositiveButton("저장") { _, _ ->
                VoicePrefs.save(activity, choice)
                Speaker.use(activity, choice)
                Diagnostics.log(activity, "· 목소리 저장: ${choice.voice ?: "기본"}, 빠르기 ${choice.rate}, 높낮이 ${choice.pitch}")
            }
            .setNegativeButton("취소") { _, _ -> Speaker.use(activity, saved) }
            .setNeutralButton("처음대로") { _, _ ->
                VoicePrefs.save(activity, VoicePrefs.Choice())
                Speaker.use(activity, VoicePrefs.Choice())
                Diagnostics.log(activity, "· 목소리를 처음대로")
            }
            .setOnCancelListener { Speaker.use(activity, saved) }
            .setOnDismissListener {
                // 예약된 신호음 미리 듣기가 닫힌 뒤에도 울리지 않게 정리한다.
                main.removeCallbacksAndMessages(null)
                unwatchGemini?.invoke()
                closed()
            }
            .show()
        HudTheme.styleDialog(activity, dialog)
    }

    /** Gemini 목소리 칸: 상태, 켜고 끄기, 다중 API 키 관리, 들어 보기. 키를 추가·삭제하면 [reopen] 으로 창을 새로 연다. */
    private fun gemini(column: LinearLayout, reopen: () -> Unit): () -> Unit {
        val hasKey = GeminiVoice.hasKey(activity)
        column.addView(heading("ONLINE", "Gemini 목소리"))
        val status = TextView(activity).apply {
            textSize = 12.5f
            setTextColor(HudColors.DIM)
            setLineSpacing(0f, 1.22f)
            setPadding(0, 0, 0, px(6))
        }
        val keyListBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, px(6), 0, px(2))
        }
        fun renderKeys() {
            keyListBox.removeAllViews()
            val states = GeminiVoice.keyStates(activity)
            if (states.isEmpty()) return
            keyListBox.addView(TextView(activity).apply {
                text = "등록된 API 키 (${states.size}개) — 한도가 차면 다음 키로 자동 전환 · 탭하여 관리"
                textSize = 11.5f
                setTextColor(HudColors.DIM)
                setPadding(0, 0, 0, px(4))
            })
            states.forEachIndexed { idx, ks ->
                val coolText = when {
                    ks.coolingMs > 0L -> {
                        val mins = ((ks.coolingMs + 59_999L) / 60_000L).coerceAtLeast(1L)
                        val reason = ks.reason ?: "쉬는 중"
                        "$reason · ${mins}분 쉼"
                    }
                    ks.active -> "사용 중"
                    else -> "대기"
                }
                val dot = when {
                    ks.coolingMs > 0L -> "▲"
                    ks.active -> "●"
                    else -> "○"
                }
                val color = when {
                    ks.coolingMs > 0L -> HudColors.AMBER
                    ks.active -> HudColors.CYAN
                    else -> HudColors.ICE
                }
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(px(10), px(7), px(10), px(7))
                    background = HudTheme.rippleRounded(
                        dp,
                        fill = if (ks.active && ks.coolingMs == 0L) HudColors.alpha(HudColors.CYAN, 0.10f) else HudTheme.TERMINAL_BG,
                        stroke = HudColors.alpha(color, 0.38f),
                        radiusDp = 8f,
                    )
                    isClickable = true
                    setOnClickListener { manageKey(ks, idx + 1, reopen) }
                }
                row.addView(TextView(activity).apply {
                    text = "$dot  키 #${idx + 1}  …${ks.tail}  ·  ${ks.endpoint.label}"
                    textSize = 12.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(color)
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                row.addView(TextView(activity).apply {
                    text = coolText
                    textSize = 11.5f
                    setTextColor(if (ks.coolingMs > 0L) HudColors.AMBER else HudColors.DIM)
                })
                keyListBox.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    if (idx > 0) topMargin = px(5)
                })
            }
        }
        val modelButtons = LinkedHashMap<GeminiModel, TextView>()
        fun renderModelTabs() {
            val cur = GeminiVoice.model(activity)
            modelButtons.forEach { (m, tab) ->
                val selected = m == cur
                tab.setTextColor(if (selected) HudColors.ICE else HudColors.DIM)
                tab.background = HudTheme.rippleRounded(
                    dp,
                    fill = if (selected) HudColors.alpha(HudColors.CYAN, 0.18f) else HudTheme.TERMINAL_BG,
                    stroke = if (selected) HudColors.alpha(HudColors.CYAN, 0.7f) else HudColors.alpha(HudColors.CYAN, 0.2f),
                    radiusDp = 8f,
                )
            }
        }
        val dspButtons = LinkedHashMap<VoiceDspMode, TextView>()
        fun renderDspTabs() {
            val cur = GeminiVoice.dspMode(activity)
            dspButtons.forEach { (m, tab) ->
                val selected = m == cur
                tab.setTextColor(if (selected) HudColors.ICE else HudColors.DIM)
                tab.background = HudTheme.rippleRounded(
                    dp,
                    fill = if (selected) HudColors.alpha(HudColors.CYAN, 0.18f) else HudTheme.TERMINAL_BG,
                    stroke = if (selected) HudColors.alpha(HudColors.CYAN, 0.7f) else HudColors.alpha(HudColors.CYAN, 0.2f),
                    radiusDp = 8f,
                )
            }
        }
        fun render() {
            val p = GeminiVoice.preset(activity)
            val fallback = GeminiVoice.lastFallback
            val count = GeminiVoice.keyCount(activity)
            val tail = GeminiVoice.activeKeyTail(activity)
            val endpoint = GeminiVoice.activeKeyEndpoint(activity)
            val model = GeminiVoice.model(activity)
            val dsp = GeminiVoice.dspMode(activity)
            val temp = GeminiVoice.temperature(activity)
            val modelTag = if (model == GeminiModel.FLASH) "" else " · ${model.label}"
            val endpointTag = endpoint?.let { " · ${it.label}" }.orEmpty()
            val dspTag = if (dsp == VoiceDspMode.RAW) "" else " · ${dsp.label}"
            val tempTag = if (temp == GeminiTts.TEMPERATURE_DEFAULT) "" else " · 온도 ${GeminiTts.formatTemperature(temp)}"
            status.setTextColor(if (fallback != null && GeminiVoice.isOn(activity)) HudColors.AMBER else HudColors.DIM)
            status.text = when {
                !hasKey -> "API 키가 없습니다. 키를 1개 이상 넣으면 고른 Gemini 목소리로 말합니다."
                GeminiVoice.isOn(activity) && fallback != null -> "▲ $fallback (${p.label})"
                GeminiVoice.isOn(activity) -> "켜짐 — ${p.label}$modelTag$dspTag$tempTag$endpointTag · 키 ${count}개 (…${tail ?: "????"} 사용 중). " +
                    "한도가 차면 다음 키로 자동 전환되며, 모두 소진되면 기기 목소리로 말합니다."
                else -> "꺼짐 — 아래 기기 목소리로 말합니다."
            }
            renderModelTabs()
            renderDspTabs()
            renderKeys()
        }
        render()
        val statusListener: () -> Unit = { if (!activity.isFinishing) render() }
        GeminiVoice.watchStatus(statusListener)
        column.addView(status)
        column.addView(Switch(activity).apply {
            text = "Gemini 목소리로 말하기"
            textSize = 14f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            HudTheme.styleSwitch(this)
            isChecked = GeminiVoice.isOn(activity)
            isEnabled = hasKey
            setOnCheckedChangeListener { _, on ->
                GeminiVoice.setOn(activity, on)
                Diagnostics.log(activity, "· Gemini 목소리: ${if (on) "켬" else "끔"}")
                render()
            }
        })
        val presetGroup = RadioGroup(activity).apply { setPadding(0, px(6), 0, px(2)) }
        val presetIds = HashMap<Int, GeminiPreset>()
        var lastPresetId = GeminiVoice.preset(activity).id
        var building = true
        GeminiVoice.allPresets(activity).forEach { p ->
            val rb = RadioButton(activity).apply {
                id = View.generateViewId()
                text = "${p.label}\n${p.summary}"
                textSize = 13f
                setLineSpacing(0f, 1.18f)
                setPadding(px(4), px(6), 0, px(6))
                HudTheme.styleRadio(this)
                isEnabled = hasKey
                alpha = if (hasKey) 1f else 0.55f
            }
            presetIds[rb.id] = p
            presetGroup.addView(rb)
            if (p.id == lastPresetId) presetGroup.check(rb.id)
        }
        building = false
        presetGroup.setOnCheckedChangeListener { _, id ->
            if (building) return@setOnCheckedChangeListener
            val p = presetIds[id] ?: return@setOnCheckedChangeListener
            // RadioGroup 체크 전환 시 중복 콜백이 들어와 미리듣기를 2번 요청하는 것을 막는다.
            if (p.id == lastPresetId) return@setOnCheckedChangeListener
            lastPresetId = p.id
            GeminiVoice.setPreset(activity, p.id)
            Diagnostics.log(activity, "· Gemini 목소리 변경: ${p.voice} (${p.id})")
            render()
            if (GeminiVoice.isOn(activity)) {
                GeminiVoice.retryNow()
                Speaker.stop()
                Speaker.say(activity, SAMPLE)
            }
        }
        column.addView(presetGroup)
        val customPresets = GeminiVoice.customPresets(activity)
        column.addView(HudTheme.buttonRow(
            activity,
            HudTheme.button(activity, "커스텀 보이스 추가", compact = true) { askCustomVoice(reopen) }.apply {
                isEnabled = hasKey
                alpha = if (hasKey) 1f else 0.45f
            },
            HudTheme.button(activity, "커스텀 삭제 (${customPresets.size})", compact = true) { manageCustomVoices(reopen) }.apply {
                isEnabled = hasKey && customPresets.isNotEmpty()
                alpha = if (hasKey && customPresets.isNotEmpty()) 1f else 0.45f
            },
            topMarginDp = 6,
        ))
        // 합성 모델 2단 탭 (Flash / Flash Lite)
        column.addView(TextView(activity).apply {
            text = "합성 모델 — Flash Lite 는 더 빠르고 비용이 적습니다"
            textSize = 11.5f
            setTextColor(HudColors.DIM)
            setPadding(0, px(8), 0, px(5))
        })
        val modelRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        GeminiModel.entries.forEachIndexed { idx, m ->
            val tab = TextView(activity).apply {
                text = "${m.label} · ${m.summary}"
                textSize = 11.5f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(px(6), px(7), px(6), px(7))
                isClickable = hasKey
                alpha = if (hasKey) 1f else 0.45f
                setOnClickListener {
                    if (!hasKey) return@setOnClickListener
                    GeminiVoice.setModel(activity, m)
                    Diagnostics.log(activity, "· Gemini 모델 변경: ${m.id}")
                    render()
                    if (GeminiVoice.isOn(activity)) {
                        GeminiVoice.retryNow()
                        Speaker.stop()
                        Speaker.say(activity, SAMPLE)
                    }
                }
            }
            modelButtons[m] = tab
            modelRow.addView(tab, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (idx > 0) leftMargin = px(6)
            })
        }
        renderModelTabs()
        column.addView(modelRow)
        // 음향 효과(DSP) 3단 탭 — 캐시된 원음 PCM 에 실시간 적용하므로 전환 시 할당량 소모가 없다.
        column.addView(TextView(activity).apply {
            text = "음향 효과 (DSP) — 원음에 실시간 적용 (할당량 추가 소모 없음)"
            textSize = 11.5f
            setTextColor(HudColors.DIM)
            setPadding(0, px(8), 0, px(5))
        })
        val dspRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        VoiceDspMode.entries.forEachIndexed { idx, mode ->
            val tab = TextView(activity).apply {
                text = mode.label
                textSize = 11.5f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(px(6), px(7), px(6), px(7))
                isClickable = hasKey
                alpha = if (hasKey) 1f else 0.45f
                setOnClickListener {
                    if (!hasKey) return@setOnClickListener
                    GeminiVoice.setDspMode(activity, mode)
                    Diagnostics.log(activity, "· Gemini DSP 변경: ${mode.label} (${mode.id})")
                    render()
                    if (GeminiVoice.isOn(activity)) {
                        Speaker.stop()
                        Speaker.say(activity, SAMPLE)
                    }
                }
            }
            dspButtons[mode] = tab
            dspRow.addView(tab, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (idx > 0) leftMargin = px(6)
            })
        }
        renderDspTabs()
        column.addView(dspRow)
        // 샘플링 온도(Temperature) 슬라이더 — 기본값(1.0) 유지, 낮출수록 높낮이·억양 편차가 줄어든다.
        val tempSteps = ((GeminiTts.TEMPERATURE_MAX - GeminiTts.TEMPERATURE_MIN) / GeminiTts.TEMPERATURE_STEP).roundToInt()
        fun tempAt(progress: Int) = GeminiTts.clampTemperature(GeminiTts.TEMPERATURE_MIN + progress * GeminiTts.TEMPERATURE_STEP)
        fun tempLabelText(v: Float): String {
            val curStr = GeminiTts.formatTemperature(v)
            val defStr = GeminiTts.formatTemperature(GeminiTts.TEMPERATURE_DEFAULT)
            return if (v == GeminiTts.TEMPERATURE_DEFAULT) "온도 $curStr (기본값)" else "온도 $curStr (기본값 $defStr)"
        }
        val tempLabel = TextView(activity).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(HudColors.ICE)
            alpha = if (hasKey) 1f else 0.45f
        }
        val tempReset = TextView(activity).apply {
            text = "기본값 ${GeminiTts.formatTemperature(GeminiTts.TEMPERATURE_DEFAULT)}"
            textSize = 11f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(px(8), px(3), px(8), px(3))
        }
        lateinit var tempBar: SeekBar
        fun renderTemperature(v: Float) {
            tempLabel.text = tempLabelText(v)
            val isDefault = v == GeminiTts.TEMPERATURE_DEFAULT
            tempReset.isClickable = hasKey && !isDefault
            tempReset.alpha = if (!hasKey) 0.35f else if (isDefault) 0.45f else 1f
            tempReset.setTextColor(if (isDefault) HudColors.DIM else HudColors.CYAN)
            tempReset.background = HudTheme.rippleRounded(
                dp,
                fill = if (isDefault) HudTheme.TERMINAL_BG else HudColors.alpha(HudColors.CYAN, 0.12f),
                stroke = HudColors.alpha(if (isDefault) HudColors.DIM else HudColors.CYAN, if (isDefault) 0.25f else 0.55f),
                radiusDp = 7f,
            )
        }
        fun applyTemperature(value: Float) {
            val saved = GeminiVoice.setTemperature(activity, value)
            renderTemperature(saved)
            Diagnostics.log(
                activity,
                "· Gemini 온도 변경: ${GeminiTts.formatTemperature(saved)} (기본값 ${GeminiTts.formatTemperature(GeminiTts.TEMPERATURE_DEFAULT)})",
            )
            render()
            if (GeminiVoice.isOn(activity)) {
                GeminiVoice.retryNow()
                Speaker.stop()
                Speaker.say(activity, SAMPLE)
            }
        }
        val initialTemp = GeminiVoice.temperature(activity)
        tempBar = SeekBar(activity).apply {
            max = tempSteps
            progress = ((initialTemp - GeminiTts.TEMPERATURE_MIN) / GeminiTts.TEMPERATURE_STEP).roundToInt().coerceIn(0, tempSteps)
            HudTheme.styleSeekBar(this)
            isEnabled = hasKey
            alpha = if (hasKey) 1f else 0.45f
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    renderTemperature(tempAt(p))
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {
                    if (!hasKey) return
                    applyTemperature(tempAt(s.progress))
                }
            })
        }
        tempReset.setOnClickListener {
            if (!hasKey) return@setOnClickListener
            val def = GeminiTts.TEMPERATURE_DEFAULT
            tempBar.progress = ((def - GeminiTts.TEMPERATURE_MIN) / GeminiTts.TEMPERATURE_STEP).roundToInt().coerceIn(0, tempSteps)
            applyTemperature(def)
        }
        renderTemperature(initialTemp)
        column.addView(TextView(activity).apply {
            text = "표현력 (Temperature) — 기본값 ${GeminiTts.formatTemperature(GeminiTts.TEMPERATURE_DEFAULT)} · 낮출수록 높낮이·억양이 안정됩니다"
            textSize = 11.5f
            setTextColor(HudColors.DIM)
            setPadding(0, px(10), 0, px(4))
        })
        column.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(tempLabel, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(tempReset, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        })
        column.addView(tempBar)
        column.addView(keyListBox)
        column.addView(HudTheme.buttonRow(
            activity,
            HudTheme.button(activity, if (hasKey) "키 추가" else "키 넣기", primary = !hasKey, compact = true) { askKey(reopen) },
            HudTheme.button(activity, "들어 보기", primary = hasKey, compact = true) {
                if (!GeminiVoice.isOn(activity)) return@button Diagnostics.log(activity, "· Gemini 목소리가 꺼져 있음")
                GeminiVoice.retryNow()
                Speaker.stop()
                Speaker.say(activity, SAMPLE)
            }.apply { isEnabled = hasKey; alpha = if (hasKey) 1f else 0.45f },
            topMarginDp = 10,
        ))
        return { GeminiVoice.unwatchStatus(statusListener) }
    }

    /** 본인 프로젝트에서 만든 Gemini 커스텀 보이스 ID(`voice_...`)를 등록한다. */
    private fun askCustomVoice(reopen: () -> Unit) {
        val voiceInput = EditText(activity).apply {
            hint = "voice_xxxxxxxxxxxx"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        HudTheme.styleInput(activity, voiceInput)
        val labelInput = EditText(activity).apply {
            hint = "표시 이름 (비우면 보이스 ID 사용)"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        HudTheme.styleInput(activity, labelInput)
        var selectedDsp = VoiceDspMode.RAW
        val dspGroup = RadioGroup(activity).apply { orientation = RadioGroup.HORIZONTAL }
        val dspMap = HashMap<Int, VoiceDspMode>()
        VoiceDspMode.entries.forEach { mode ->
            val rb = RadioButton(activity).apply {
                id = View.generateViewId()
                text = mode.label
                textSize = 12.5f
                HudTheme.styleRadio(this)
                setPadding(px(2), px(4), px(10), px(4))
            }
            dspMap[rb.id] = mode
            dspGroup.addView(rb)
            if (mode == selectedDsp) dspGroup.check(rb.id)
        }
        dspGroup.setOnCheckedChangeListener { _, checkedId ->
            dspMap[checkedId]?.let { selectedDsp = it }
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(8), px(20), px(4))
            addView(voiceInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(labelInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(8) })
            addView(TextView(activity).apply {
                text = "기본 음향 효과 (DSP)"
                textSize = 11.5f
                setTextColor(HudColors.DIM)
                setPadding(0, px(10), 0, px(2))
            })
            addView(dspGroup)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("커스텀 보이스 추가")
            .setMessage("본인 프로젝트의 Gemini Voice Design API(POST /v1beta/voices)로 만든 voice_... ID를 입력하세요. 다른 프로젝트 키로 전환되면 기본 목소리(Cruz)로 자동 대체됩니다.")
            .setView(box)
            .setPositiveButton("저장") { _, _ ->
                val added = GeminiVoice.addCustomPreset(activity, voiceInput.text.toString(), labelInput.text.toString(), selectedDsp)
                if (added != null) {
                    Diagnostics.log(activity, "· Gemini 커스텀 보이스 추가: ${added.label} (${added.voice}, ${added.defaultDsp.label})")
                } else {
                    Diagnostics.log(activity, "· Gemini 커스텀 보이스: voice_... 형식이 맞지 않아 저장하지 않음")
                }
                reopen()
            }
            .setNegativeButton("취소", null)
            .show()
        HudTheme.styleDialog(activity, dialog)
    }

    /** 등록해 둔 커스텀 보이스 중 하나를 골라 삭제한다. */
    private fun manageCustomVoices(reopen: () -> Unit) {
        val list = GeminiVoice.customPresets(activity)
        if (list.isEmpty()) return
        val items = list.map { "${it.label} (${it.voice})" }.toTypedArray()
        val dialog = AlertDialog.Builder(activity)
            .setTitle("삭제할 커스텀 보이스 선택")
            .setItems(items) { _, which ->
                val target = list[which]
                if (GeminiVoice.removeCustomPreset(activity, target.id)) {
                    Diagnostics.log(activity, "· Gemini 커스텀 보이스 삭제: ${target.voice}")
                }
                reopen()
            }
            .setNegativeButton("취소", null)
            .show()
        HudTheme.styleDialog(activity, dialog)
    }

    /** 등록된 키 하나를 우선 사용하거나 API 경로를 전환하거나 지운다. */
    private fun manageKey(ks: GeminiKeyState, number: Int, reopen: () -> Unit) {
        val other = if (ks.endpoint == GeminiEndpoint.VERTEX_AI) GeminiEndpoint.AI_STUDIO else GeminiEndpoint.VERTEX_AI
        val items = arrayOf(
            "먼저 쓰기",
            "${other.label} 경로로 전환",
            "삭제",
        )
        val dialog = AlertDialog.Builder(activity)
            .setTitle("키 #$number (…${ks.tail} · ${ks.endpoint.label})")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        GeminiVoice.prioritizeKey(activity, ks.id)
                        Diagnostics.log(activity, "· Gemini 키: …${ks.tail} [${ks.endpoint.label}] 우선 사용으로 지정")
                    }
                    1 -> {
                        if (GeminiVoice.setKeyEndpoint(activity, ks.id, other)) {
                            Diagnostics.log(activity, "· Gemini 키: …${ks.tail} 경로 변경 (${ks.endpoint.label} → ${other.label})")
                        }
                    }
                    2 -> {
                        val removed = GeminiVoice.removeKey(activity, ks.id)
                        if (removed != null) Diagnostics.log(activity, "· Gemini 키 삭제: …$removed (남은 ${GeminiVoice.keyCount(activity)}개)")
                    }
                }
                reopen()
            }
            .setNegativeButton("취소", null)
            .show()
        HudTheme.styleDialog(activity, dialog)
    }

    /** 키는 사용자가 직접 붙여넣는다(줄바꿈·쉼표로 여러 개 한 번에 추가 가능). 원문은 로그에 남기지 않는다. */
    private fun askKey(reopen: () -> Unit) {
        val hasKey = GeminiVoice.hasKey(activity)
        var selectedEndpoint = GeminiEndpoint.VERTEX_AI
        val endpointGroup = RadioGroup(activity).apply { orientation = RadioGroup.VERTICAL }
        val endpointIds = HashMap<Int, GeminiEndpoint>()
        val endpointOptions = listOf(
            GeminiEndpoint.VERTEX_AI to "Vertex AI (권장 · 일일 횟수 제한 없음, 서비스 계정 AQ. 키)",
            GeminiEndpoint.AI_STUDIO to "AI Studio (일일 100회 한도 · 커스텀 보이스 지원)",
        )
        endpointOptions.forEach { (ep, label) ->
            val rb = RadioButton(activity).apply {
                id = View.generateViewId()
                text = label
                textSize = 12.5f
                HudTheme.styleRadio(this)
                setPadding(px(2), px(4), px(4), px(4))
            }
            endpointIds[rb.id] = ep
            endpointGroup.addView(rb)
            if (ep == selectedEndpoint) endpointGroup.check(rb.id)
        }
        endpointGroup.setOnCheckedChangeListener { _, checkedId ->
            endpointIds[checkedId]?.let { selectedEndpoint = it }
        }
        val input = EditText(activity).apply {
            hint = "API 키 붙여넣기 (줄바꿈으로 여러 개 가능)"
            minLines = 2
            maxLines = 5
            // 자판이 이 글을 배우거나 추천에 띄우지 않게 한다.
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        HudTheme.styleInput(activity, input)
        val wrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(8), px(20), px(4))
            addView(endpointGroup, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(input, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(8) })
        }
        val builder = AlertDialog.Builder(activity)
            .setTitle(if (hasKey) "Gemini API 키 추가" else "Gemini API 키")
            .setMessage("키가 소속된 API 경로를 고른 뒤 붙여넣으세요. 여러 키를 함께 등록하면 할당량 초과 시 자동으로 다음 키로 넘어갑니다.")
            .setView(wrap)
            .setPositiveButton("추가") { _, _ ->
                val res = GeminiVoice.addKeys(activity, input.text.toString(), selectedEndpoint)
                when {
                    res.addedTails.isNotEmpty() -> {
                        val tails = res.addedTails.joinToString(", ") { "…$it" }
                        Diagnostics.log(activity, "· Gemini 키 추가 [${selectedEndpoint.label}]: ${res.addedTails.size}개 ($tails), 총 ${GeminiVoice.keyCount(activity)}개")
                    }
                    res.duplicated > 0 -> Diagnostics.log(activity, "· Gemini 키: 이미 등록된 키(${res.duplicated}개)라 건너뜀")
                    else -> Diagnostics.log(activity, "· Gemini 키: 모양이 맞지 않아 저장하지 않음")
                }
                reopen()
            }
            .setNegativeButton("취소", null)
        if (hasKey) {
            builder.setNeutralButton("모두 지우기") { _, _ ->
                GeminiVoice.forgetKey(activity)
                Diagnostics.log(activity, "· Gemini 키: 모두 지움")
                reopen()
            }
        }
        val dialog = builder.show()
        HudTheme.styleDialog(activity, dialog)
    }

    private fun heading(code: String, label: String) = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, px(6), 0, px(6))
        addView(TextView(activity).apply {
            text = code
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.22f
            setTextColor(HudColors.alpha(HudColors.CYAN, 0.85f))
        })
        addView(TextView(activity).apply {
            text = "  ·  $label"
            textSize = 14f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(HudColors.ICE)
        })
    }

    /** 한 턴에서 들리는 순서대로: 듣기 시작 → 알아들음 → 보냄 → 생각 중 → 오류. */
    private fun earcons() {
        main.removeCallbacksAndMessages(null)
        listOf(Earcon.LISTEN, Earcon.HEARD, Earcon.SENT, Earcon.THINKING, Earcon.ERROR).forEachIndexed { i, e ->
            main.postDelayed({ Speaker.earcon(activity, e) }, i * 900L)
        }
    }

    /** 이름과 값이 보이는 막대. 손을 뗄 때 [changed] 를 부른다(움직이는 내내 말하지 않게). */
    private fun slider(name: String, format: String, value: Float, min: Float, max: Float, changed: (Float) -> Unit): View {
        val steps = ((max - min) / VoicePrefs.STEP).roundToInt()
        fun valueAt(p: Int) = ((min + p * VoicePrefs.STEP) * 100).roundToInt() / 100f
        val label = TextView(activity).apply {
            textSize = 12.5f
            setTextColor(HudColors.ICE)
            typeface = Typeface.MONOSPACE
            setPadding(0, px(10), 0, px(2))
            text = "$name  ${format.format(value)}"
        }
        val bar = SeekBar(activity).apply {
            this.max = steps
            progress = ((value - min) / VoicePrefs.STEP).roundToInt().coerceIn(0, steps)
            HudTheme.styleSeekBar(this)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    label.text = "$name  ${format.format(valueAt(p))}"
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) = changed(valueAt(s.progress))
            })
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(label)
            addView(bar)
        }
    }

    private fun px(v: Int) = (v * dp).toInt()

    private companion object {
        const val SAMPLE = "빌드는 끝났습니다, 보스. 테스트 이백열두 개가 모두 통과했습니다."
    }
}
