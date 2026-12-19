package com.ksyoon.jarvis

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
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
 * 사용자 발화([heard])와 자비스 답변([reply]) 모두 `…`로 자르지 않고 페이드 엣지 스크롤 영역에 전문을 유지한다.
 * - 사용자 발화는 답이 오기 전(전송 대기·전송·응답 대기)에 밝은 시안 톤과 확장 높이로 강조하며,
 *   긴 문장이 들어오면 최신 끝부분이 바로 보이도록 자동 스크롤한다(되읽기 중에는 읽는 줄을 따라간다).
 * - 자비스 답변은 말하는 동안 현재 읽는 줄을 가사 자막처럼 부드럽게 따라가며, 사용자가 직접 스크롤하면 잠시 양보한다.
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
    private val heardBg = GradientDrawable().apply {
        cornerRadius = (if (compact) 8f else 10f) * dp
    }
    private val heard = TextView(context).apply {
        textSize = if (compact) 13f else 14f
        gravity = align
        setLineSpacing(0f, 1.15f)
        setPadding(px(if (compact) 8 else 12), px(if (compact) 4 else 6), px(if (compact) 8 else 12), px(if (compact) 4 else 6))
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (pendingHeardScrollToEnd) flushPendingHeardScroll()
        }
    }
    private val reply = TextView(context).apply {
        textSize = if (compact) 15f else 18f
        gravity = align
        typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        setLineSpacing(0f, 1.15f)
        setPadding(0, px(2), 0, px(4))
    }

    private var heardUserScrolledUntil = 0L
    private var lastHeardScrollTarget = -1
    private var pendingHeardScrollToEnd = false
    private var pendingHeardScrollSmooth = false

    private var userScrolledUntil = 0L
    private var lastScrollTarget = -1

    private val heardScroll: MaxHeightScrollView = MaxHeightScrollView(
        context,
        px(HudCaptionPolicy.heardMaxHeightDp(compact, heardPrimary = true)),
    ).apply {
        background = heardBg
        isVerticalScrollBarEnabled = false
        isVerticalFadingEdgeEnabled = true
        setFadingEdgeLength(px(if (compact) 12 else 18))
        overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        isFillViewport = false
        addView(heard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        attachCaptionTouch(this) { until -> heardUserScrolledUntil = until }
    }

    private val replyScroll: MaxHeightScrollView = MaxHeightScrollView(
        context,
        if (compact) px(92) else Int.MAX_VALUE,
    ).apply {
        isVerticalScrollBarEnabled = false
        isVerticalFadingEdgeEnabled = true
        setFadingEdgeLength(px(if (compact) 16 else 24))
        overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        isFillViewport = false
        addView(reply, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        attachCaptionTouch(this) { until -> userScrolledUntil = until }
    }

    // 매 프레임 문자열 결합 할당을 피하려고 직전 렌더 값을 필드로 비교한다.
    private var lastCode: String? = null
    private var lastPhase: String? = null
    private var lastAlert = false
    private var lastHeard = ""
    private var lastHeardSpoken = Int.MIN_VALUE
    private var lastHeardPrimary: Boolean? = null
    private var lastSaid = ""
    private var lastSaidSpoken = Int.MIN_VALUE
    private var lastTransient: String? = null
    private var lastHudPhase: Phase? = null

    val view = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = align
        addView(code, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(phase, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(
            heardScroll,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = px(if (compact) 4 else 6)
            },
        )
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
        val heardPrimary = HudCaptionPolicy.isHeardPrimary(s.heard, said, p)

        if (lastCode == c && lastPhase == k && lastAlert == alert && lastHudPhase == p &&
            lastHeard == s.heard && lastHeardSpoken == heardSpoken && lastHeardPrimary == heardPrimary &&
            lastSaid == said && lastSaidSpoken == saidSpoken && lastTransient == transientText
        ) return

        val prevHeard = lastHeard
        val heardChanged = prevHeard != s.heard
        val saidChanged = lastSaid != said
        lastCode = c
        lastPhase = k
        lastAlert = alert
        lastHudPhase = p
        lastHeard = s.heard
        lastHeardSpoken = heardSpoken
        lastHeardPrimary = heardPrimary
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

        val hasHeard = s.heard.isNotBlank()
        heardScroll.visibility = if (hasHeard) View.VISIBLE else View.GONE
        if (hasHeard) {
            heardScroll.updateMaxHeight(px(HudCaptionPolicy.heardMaxHeightDp(compact, heardPrimary)))
            heardBg.setColor(HudColors.alpha(HudColors.CYAN, if (heardPrimary) 0.10f else 0.04f))
            heardBg.setStroke(px(1).coerceAtLeast(1), HudColors.alpha(HudColors.CYAN, if (heardPrimary) 0.34f else 0.14f))
            heard.textSize = when {
                compact && heardPrimary -> 14f
                compact -> 12.5f
                heardPrimary -> 15.5f
                else -> 13.5f
            }
            val heardColor = if (heardPrimary) USER_HEARD_PRIMARY_COLOR else HudColors.alpha(HudColors.ICE, 0.78f)
            val heardDimColor = if (heardPrimary) HudColors.alpha(HudColors.CYAN, 0.52f) else HudColors.alpha(HudColors.DIM, 0.82f)
            heard.text = if (heardSpoken >= 0) {
                progress("“${s.heard}”", heardSpoken + 1, heardDimColor, HudColors.ICE)
            } else {
                progress("“${s.heard}”", -1, heardColor, HudColors.ICE)
            }
            if (heardChanged) {
                heardUserScrolledUntil = 0L
                lastHeardScrollTarget = -1
                if (HudCaptionPolicy.shouldAutoScrollHeardToEnd(s.heard, heardSpoken)) {
                    pendingHeardScrollToEnd = true
                    pendingHeardScrollSmooth = prevHeard.isNotBlank() && s.heard.startsWith(prevHeard)
                    heardScroll.post { flushPendingHeardScroll() }
                } else {
                    pendingHeardScrollToEnd = false
                    heardScroll.scrollTo(0, 0)
                }
            }
            if (heardSpoken >= 0 && now >= heardUserScrolledUntil) {
                pendingHeardScrollToEnd = false
                followScroll(heard, heardScroll, (heardSpoken + 1).coerceIn(0, heard.length()), isHeard = true)
            }
        } else {
            heard.text = ""
            pendingHeardScrollToEnd = false
            heardUserScrolledUntil = 0L
            lastHeardScrollTarget = -1
            heardScroll.scrollTo(0, 0)
        }

        val lit = if (alert) HudColors.AMBER else HudColors.ICE
        val replyText: CharSequence = when {
            said.isNotBlank() -> progress(said, saidSpoken, HudColors.alpha(lit, 0.45f), lit)
            transientText != null -> hint(transientText)
            p == Phase.LISTENING && s.micOpening -> hint(if (compact) "마이크를 여는 중… · 코어 탭으로 취소" else "마이크를 여는 중…")
            p == Phase.LISTENING -> hint(if (compact) "말씀하세요… · 코어 탭으로 취소" else "말씀하세요…")
            p == Phase.CONFIRMING -> hint(if (compact) "코어를 누르면 취소" else "코어를 한 번 더 누르면 전송이 취소됩니다")
            p == Phase.IDLE && !alert -> hint("무엇을 도와드릴까요, 보스?")
            else -> ""
        }
        reply.text = replyText
        if (compact) {
            replyScroll.visibility = if (replyText.isEmpty()) View.GONE else View.VISIBLE
        }

        if (saidChanged) {
            userScrolledUntil = 0L
            lastScrollTarget = 0
            replyScroll.scrollTo(0, 0)
        }
        if (speakingSaid && now >= userScrolledUntil) {
            followScroll(reply, replyScroll, saidSpoken.coerceIn(0, said.length), isHeard = false)
        }
    }

    /** 드래그 스크롤 시 자동 스크롤 유예·부모 인터셉트 차단을 적용하고, 단순 탭은 카드 닫기로 넘긴다. */
    private fun attachCaptionTouch(scroll: ScrollView, onHoldUntil: (Long) -> Unit) {
        var downX = 0f
        var downY = 0f
        var dragged = false
        scroll.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    dragged = false
                    onHoldUntil(SystemClock.elapsedRealtime() + USER_SCROLL_HOLD_MS)
                    onUserInteract?.invoke()
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragged && hypot((ev.x - downX).toDouble(), (ev.y - downY).toDouble()) > touchSlop) {
                        dragged = true
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    onHoldUntil(SystemClock.elapsedRealtime() + USER_SCROLL_HOLD_MS)
                    onUserInteract?.invoke()
                }
                MotionEvent.ACTION_UP -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    if (!dragged) {
                        onTap?.invoke()
                    } else {
                        onHoldUntil(SystemClock.elapsedRealtime() + USER_SCROLL_HOLD_MS)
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

    /** 새 사용자 발화가 레이아웃을 마치면 최신 끝부분이 바로 보이도록 스크롤한다. */
    private fun flushPendingHeardScroll() {
        if (!pendingHeardScrollToEnd) return
        val viewport = heardScroll.height
        if (viewport <= 0) return
        pendingHeardScrollToEnd = false
        if (SystemClock.elapsedRealtime() < heardUserScrolledUntil) return
        val maxScroll = (heard.height - viewport).coerceAtLeast(0)
        lastHeardScrollTarget = maxScroll
        if (pendingHeardScrollSmooth && maxScroll > 0) {
            heardScroll.smoothScrollTo(0, maxScroll)
        } else {
            heardScroll.scrollTo(0, maxScroll)
        }
    }

    /** 현재 읽고 있는 글자 오프셋이 뷰포트 중앙 부근에 오도록 부드럽게 스크롤한다. */
    private fun followScroll(textView: TextView, scrollView: ScrollView, offset: Int, isHeard: Boolean) {
        val layout = textView.layout ?: return
        val viewport = scrollView.height
        if (viewport <= 0) return
        val contentHeight = textView.height
        val maxScroll = (contentHeight - viewport).coerceAtLeast(0)
        if (maxScroll == 0) return
        val line = layout.getLineForOffset(offset.coerceIn(0, textView.length()))
        val lineCenter = (layout.getLineTop(line) + layout.getLineBottom(line)) / 2
        val target = (lineCenter - (viewport * 0.42f).toInt()).coerceIn(0, maxScroll)
        val prev = if (isHeard) lastHeardScrollTarget else lastScrollTarget
        if (prev < 0 || abs(target - prev) >= px(6)) {
            if (isHeard) lastHeardScrollTarget = target else lastScrollTarget = target
            scrollView.smoothScrollTo(0, target)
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

    private class MaxHeightScrollView(context: Context, private var maxHeightPx: Int) : ScrollView(context) {
        fun updateMaxHeight(nextPx: Int) {
            if (maxHeightPx == nextPx) return
            maxHeightPx = nextPx
            requestLayout()
        }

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

        /** 전송 대기·응답 대기 중 사용자 발화를 또렷하게 강조하는 밝은 아쿠아 시안 톤. */
        val USER_HEARD_PRIMARY_COLOR = HudColors.mix(HudColors.CYAN, HudColors.ICE, 0.45f)
    }
}
