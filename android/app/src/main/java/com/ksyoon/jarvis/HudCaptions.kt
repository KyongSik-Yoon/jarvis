package com.ksyoon.jarvis

import android.content.Context
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 단계 이름과 자막(들은 말, 자비스의 말). 앱 화면은 가운데 맞춘 큰 글로([compact] 아님), 길게 눌렀을 때의 오버레이는
 * 코어 옆에 왼쪽 맞춘 작은 글로 쓴다. [render] 는 매 장면 불러도 되고, 바뀐 것이 있을 때만 글을 다시 짠다.
 */
class HudCaptions(context: Context, private val compact: Boolean) {
    private val dp = context.resources.displayMetrics.density
    private val align = if (compact) Gravity.START else Gravity.CENTER_HORIZONTAL
    private val code = TextView(context).apply {
        textSize = if (compact) 9f else 10f
        typeface = Typeface.MONOSPACE
        letterSpacing = 0.35f
        includeFontPadding = false
        gravity = align
    }
    private val phase = TextView(context).apply {
        textSize = if (compact) 14f else 15f
        gravity = align
        setTextColor(HudColors.ICE)
        setPadding(0, px(2), 0, px(if (compact) 4 else 8))
    }
    private val heard = TextView(context).apply {
        textSize = if (compact) 13f else 14f
        gravity = align
        maxLines = if (compact) 1 else 2
        ellipsize = TextUtils.TruncateAt.END
        setPadding(0, 0, 0, px(if (compact) 3 else 6))
    }
    private val reply = TextView(context).apply {
        textSize = if (compact) 15f else 18f
        gravity = align
        maxLines = if (compact) 3 else 4
        ellipsize = TextUtils.TruncateAt.END
        typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        setLineSpacing(0f, 1.12f)
    }
    private val window = if (compact) 90 else 150
    // 매 프레임 문자열 결합 할당을 피하려고 직전 렌더 값을 필드로 비교한다.
    private var lastCode: String? = null
    private var lastPhase: String? = null
    private var lastAlert = false
    private var lastHeard = ""
    private var lastHeardSpoken = Int.MIN_VALUE
    private var lastSaid = ""
    private var lastSaidSpoken = Int.MIN_VALUE
    private var lastHudPhase: Phase? = null

    val view = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = align
        listOf(code, phase, heard, reply).forEach { addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
    }

    fun render(now: Long) {
        val s = Hud.state
        val alert = s.alert(now)
        val p = s.phase()
        val (c, k) = s.label(now)
        val heardSpoken = if (s.speaking != null && s.speaking == s.heard) s.spokenChars(now) else -1
        val said = s.speaking?.takeIf { it != s.heard } ?: s.reply
        val saidSpoken = if (s.speaking != null && s.speaking == said) s.spokenChars(now) else said.length
        if (lastCode == c && lastPhase == k && lastAlert == alert && lastHudPhase == p &&
            lastHeard == s.heard && lastHeardSpoken == heardSpoken && lastSaid == said && lastSaidSpoken == saidSpoken
        ) return
        lastCode = c
        lastPhase = k
        lastAlert = alert
        lastHudPhase = p
        lastHeard = s.heard
        lastHeardSpoken = heardSpoken
        lastSaid = said
        lastSaidSpoken = saidSpoken

        val accent = if (alert) HudColors.AMBER else HudColors.CYAN
        code.text = if (compact) "▸ $c" else "──   $c   ──"
        code.setTextColor(HudColors.alpha(accent, 0.85f))
        phase.text = if (compact && p == Phase.IDLE && !alert) "대기 중 · 코어를 눌러 듣기" else k
        phase.setTextColor(if (alert) HudColors.AMBER else HudColors.ICE)
        heard.visibility = if (s.heard.isBlank()) View.GONE else View.VISIBLE
        heard.text = if (s.heard.isBlank()) "" else progress("“${s.heard}”", if (heardSpoken < 0) -1 else heardSpoken + 1, HudColors.alpha(HudColors.DIM, 0.78f), HudColors.ICE)
        val lit = if (alert) HudColors.AMBER else HudColors.ICE
        reply.text = when {
            said.isNotBlank() -> {
                val w = captionWindow(said, saidSpoken, window)
                val head = if (w.first > 0) "…" else ""
                val tail = if (w.last < said.length - 1) "…" else ""
                progress(head + said.substring(w.first, w.last + 1) + tail, head.length + (saidSpoken - w.first), HudColors.alpha(lit, 0.48f), lit)
            }
            p == Phase.LISTENING -> hint(if (compact) "말씀하세요… · 코어 탭으로 취소" else "말씀하세요…")
            p == Phase.CONFIRMING -> hint(if (compact) "코어를 누르면 취소" else "코어를 한 번 더 누르면 전송이 취소됩니다")
            p == Phase.IDLE && !alert -> hint("무엇을 도와드릴까요, 보스?")
            else -> ""
        }
    }

    private fun hint(text: String): CharSequence = SpannableStringBuilder(text).apply {
        setSpan(ForegroundColorSpan(HudColors.alpha(HudColors.DIM, 0.55f)), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    /** 앞의 [upTo] 글자는 읽은 색, 나머지는 아직 읽지 않은 색. [upTo] 가 음수면 전부 [dim]. */
    private fun progress(text: String, upTo: Int, dim: Int, lit: Int): CharSequence {
        val b = SpannableStringBuilder(text)
        val n = upTo.coerceIn(-1, text.length)
        if (n > 0) b.setSpan(ForegroundColorSpan(lit), 0, n, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        b.setSpan(ForegroundColorSpan(dim), n.coerceAtLeast(0), text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return b
    }

    private fun px(v: Int) = (v * dp).toInt()
}
