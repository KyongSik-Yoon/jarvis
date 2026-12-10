package com.ksyoon.jarvis

import android.content.Context
import android.graphics.Typeface
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 단계 이름과 자막(들은 말, 자비스의 말). 앱 화면은 가운데 맞춘 큰 글로([compact] 아님), 길게 눌렀을 때의 오버레이는
 * 코어 옆에 왼쪽 맞춘 작은 글로 쓴다. [render] 는 매 장면 불러도 되고, 바뀐 것이 있을 때만 글을 다시 짠다.
 *
 * 긴 답변도 `…`로 자르지 않고 페이드 엣지 스크롤 영역에 전문을 유지하며, 말하는 동안 현재 읽는 줄을
 * 가사 자막처럼 부드럽게 따라가도록 자동 스크롤한다. 사용자가 직접 스크롤하면 잠시 자동 스크롤을 양보한다.
 */
class HudCaptions(context: Context, private val compact: Boolean) {
    /** 사용자가 자막 영역을 터치·스크롤했을 때 알린다(오버레이 자동 닫기 유예 등에 사용). */
    var onUserInteract: (() -> Unit)? = null

    /** 사용자가 스크롤 없이 자막 영역을 단순 탭했을 때 알린다(오버레이 카드 닫기 전달용). */
    var onTap: (() -> Unit)? = null

    private val dp = context.resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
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
        maxLines = if (compact) 2 else 3
        ellipsize = TextUtils.TruncateAt.END
        setPadding(0, 0, 0, px(if (compact) 3 else 6))
    }
    private val reply = TextView(context).apply {
        textSize = if (compact) 15f else 18f
        gravity = align
        typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        setLineSpacing(0f, 1.15f)
        setPadding(0, px(2), 0, px(4))
    }

    private var userScrolledUntil = 0L
    private var lastScrollTarget = -1
    private var downX = 0f
    private var downY = 0f
    private var dragged = false

    private val replyScroll: ScrollView = MaxHeightScrollView(context, if (compact) px(92) else Int.MAX_VALUE).apply {
        isVerticalScrollBarEnabled = false
        isVerticalFadingEdgeEnabled = true
        setFadingEdgeLength(px(if (compact) 16 else 24))
        overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        isFillViewport = false
        addView(reply, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    dragged = false
                    userScrolledUntil = SystemClock.elapsedRealtime() + USER_SCROLL_HOLD_MS
                    onUserInteract?.invoke()
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragged && hypot((ev.x - downX).toDouble(), (ev.y - downY).toDouble()) > touchSlop) {
                        dragged = true
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    userScrolledUntil = SystemClock.elapsedRealtime() + USER_SCROLL_HOLD_MS
                    onUserInteract?.invoke()
                }
                MotionEvent.ACTION_UP -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    if (!dragged) {
                        onTap?.invoke()
                    } else {
                        userScrolledUntil = SystemClock.elapsedRealtime() + USER_SCROLL_HOLD_MS
                        onUserInteract?.invoke()
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            false
        }
    }

    // 매 프레임 문자열 결합 할당을 피하려고 직전 렌더 값을 필드로 비교한다.
    private var lastCode: String? = null
    private var lastPhase: String? = null
    private var lastAlert = false
    private var lastHeard = ""
    private var lastHeardSpoken = Int.MIN_VALUE
    private var lastSaid = ""
    private var lastSaidSpoken = Int.MIN_VALUE
    private var lastTransient: String? = null
    private var lastHudPhase: Phase? = null

    val view = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = align
        addView(code, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(phase, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(heard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val scrollLp = if (compact) {
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        } else {
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)
        }
        addView(replyScroll, scrollLp)
    }

    fun render(now: Long) {
        val s = Hud.state
        val alert = s.alert(now)
        val p = s.phase()
        val (c, k) = s.label(now)
        val heardSpoken = if (s.speaking != null && !s.speakingTransient && s.speaking == s.heard) s.spokenChars(now) else -1
        val transientText = if (s.speakingTransient && !s.speaking.isNullOrBlank()) s.speaking else null
        val said = when {
            s.speaking != null && !s.speakingTransient && s.speaking != s.heard -> s.speaking
            else -> s.reply
        }
        val speakingSaid = s.speaking != null && !s.speakingTransient && s.speaking == said
        val saidSpoken = if (speakingSaid) s.spokenChars(now) else said.length

        if (lastCode == c && lastPhase == k && lastAlert == alert && lastHudPhase == p &&
            lastHeard == s.heard && lastHeardSpoken == heardSpoken &&
            lastSaid == said && lastSaidSpoken == saidSpoken && lastTransient == transientText
        ) return

        val saidChanged = lastSaid != said
        lastCode = c
        lastPhase = k
        lastAlert = alert
        lastHudPhase = p
        lastHeard = s.heard
        lastHeardSpoken = heardSpoken
        lastSaid = said
        lastSaidSpoken = saidSpoken
        lastTransient = transientText

        val accent = if (alert) HudColors.AMBER else HudColors.CYAN
        code.text = if (compact) "▸ $c" else "──   $c   ──"
        code.setTextColor(HudColors.alpha(accent, 0.85f))
        phase.text = when {
            transientText != null && !alert -> transientText
            compact && p == Phase.IDLE && !alert -> "대기 중 · 코어를 눌러 듣기"
            else -> k
        }
        phase.setTextColor(if (alert) HudColors.AMBER else HudColors.ICE)
        heard.visibility = if (s.heard.isBlank()) View.GONE else View.VISIBLE
        heard.text = if (s.heard.isBlank()) "" else progress("“${s.heard}”", if (heardSpoken < 0) -1 else heardSpoken + 1, HudColors.alpha(HudColors.DIM, 0.78f), HudColors.ICE)
        val lit = if (alert) HudColors.AMBER else HudColors.ICE
        reply.text = when {
            said.isNotBlank() -> progress(said, saidSpoken, HudColors.alpha(lit, 0.45f), lit)
            transientText != null -> hint(transientText)
            p == Phase.LISTENING -> hint(if (compact) "말씀하세요… · 코어 탭으로 취소" else "말씀하세요…")
            p == Phase.CONFIRMING -> hint(if (compact) "코어를 누르면 취소" else "코어를 한 번 더 누르면 전송이 취소됩니다")
            p == Phase.IDLE && !alert -> hint("무엇을 도와드릴까요, 보스?")
            else -> ""
        }

        if (saidChanged) {
            userScrolledUntil = 0L
            lastScrollTarget = 0
            replyScroll.scrollTo(0, 0)
        }
        if (speakingSaid && now >= userScrolledUntil) {
            followScroll(saidSpoken.coerceIn(0, said.length))
        }
    }

    /** 현재 읽고 있는 글자 오프셋이 뷰포트 중앙 부근에 오도록 부드럽게 스크롤한다. */
    private fun followScroll(offset: Int) {
        val layout = reply.layout ?: return
        val viewport = replyScroll.height
        if (viewport <= 0) return
        val contentHeight = reply.height
        val maxScroll = (contentHeight - viewport).coerceAtLeast(0)
        if (maxScroll == 0) return
        val line = layout.getLineForOffset(offset.coerceIn(0, reply.length()))
        val lineCenter = (layout.getLineTop(line) + layout.getLineBottom(line)) / 2
        val target = (lineCenter - (viewport * 0.42f).toInt()).coerceIn(0, maxScroll)
        if (lastScrollTarget < 0 || abs(target - lastScrollTarget) >= px(6)) {
            lastScrollTarget = target
            replyScroll.smoothScrollTo(0, target)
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

    private class MaxHeightScrollView(context: Context, private val maxHeightPx: Int) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val capped = if (maxHeightPx < Int.MAX_VALUE) {
                val mode = MeasureSpec.getMode(heightMeasureSpec)
                val size = MeasureSpec.getSize(heightMeasureSpec)
                when (mode) {
                    MeasureSpec.EXACTLY -> MeasureSpec.makeMeasureSpec(minOf(size, maxHeightPx), MeasureSpec.EXACTLY)
                    MeasureSpec.AT_MOST -> MeasureSpec.makeMeasureSpec(minOf(size, maxHeightPx), MeasureSpec.AT_MOST)
                    else -> MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
                }
            } else heightMeasureSpec
            super.onMeasure(widthMeasureSpec, capped)
        }
    }

    private companion object {
        const val USER_SCROLL_HOLD_MS = 4_000L
    }
}
