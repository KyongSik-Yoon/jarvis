package com.ksyoon.jarvis

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.OverScroller
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** HUD 의 색. 얼음빛 청록이 기본이고, 확인이 필요한 것은 호박색. */
object HudColors {
    const val CYAN = 0xFF5FE3FF.toInt()
    const val ICE = 0xFFD8FAFF.toInt()
    const val AMBER = 0xFFFFB347.toInt()
    const val DIM = 0xFF7D97A0.toInt()
    const val BG = 0xFF03070A.toInt()

    fun alpha(c: Int, a: Float): Int = (c and 0x00FFFFFF) or ((a.coerceIn(0f, 1f) * 255f).toInt() shl 24)

    fun mix(a: Int, b: Int, t: Float): Int {
        fun ch(shift: Int) = (((a shr shift) and 0xFF) + (((b shr shift) and 0xFF) - ((a shr shift) and 0xFF)) * t).toInt() shl shift
        return (0xFF shl 24) or ch(16) or ch(8) or ch(0)
    }
}

/**
 * 가운데 코어. 겹겹의 고리가 단계에 따라 빨라지고, 듣는 동안은 안쪽 파형이 목소리 크기에 반응하고, 말하는 동안은 낱말마다
 * 파동이 퍼진다. 상태는 [Hud] 에서 매 장면 읽는다 — 화면에 보이는 동안만 그린다.
 *
 * 빛 번짐은 그린 것 위에 흐리게 한 사본을 더하는 것([RenderEffect])이라 고리 하나하나에 그림자를 따로 그리지 않는다.
 */
class HudView(context: Context, private val corners: Boolean = true) : View(context) {
    /** 모서리에 보일 연결·보고 상태. */
    var linked = false
    var watching = false

    /** 그릴 때마다 불린다: 자막처럼 시간에 따라 바뀌는 것을 같은 박자로 고친다. */
    var onFrame: ((Long) -> Unit)? = null

    private val dp = resources.displayMetrics.density
    private val sp = resources.displayMetrics.scaledDensity
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        textSize = 9f * sp
        letterSpacing = 0.18f
    }
    private val value = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textSize = 12f * sp
        letterSpacing = 0.08f
    }
    private val voice = Path()
    private val voiceBack = Path()
    private val dashed = Path()
    private val hex = Path()
    private val dash = DashPathEffect(floatArrayOf(1.5f * dp, 5f * dp), 0f)
    private var minorTicks = FloatArray(0)
    private var majorTicks = FloatArray(0)
    private var cornerLines = FloatArray(0)
    private var cornerL = 0f
    private var cornerRt = 0f
    private var cornerTop = 0f
    private var cornerBottom = 0f
    private val hexX = FloatArray(6)
    private val hexY = FloatArray(6)
    private var lastDbInt = Int.MIN_VALUE
    private var cachedVox = "— dB"
    private var lastTenths = Long.MIN_VALUE
    private var cachedElapsed = "--:--.-"
    private val clockBuf = StringBuilder(8)
    private var glowCyan: Shader? = null
    private var glowAmber: Shader? = null
    private var cx = 0f
    private var cy = 0f
    private var r = 0f
    private val coreNode = RenderNode("jarvis-core")
    private val glowNode = RenderNode("jarvis-core-glow")
    private var coreHalf = 0f
    private var coreBox = 0
    private var glowBox = 0
    private var glowDirty = true
    private var frameCount = 0

    // 움직임의 상태. 속도는 적분해서 단계가 바뀌어도 고리가 튀지 않게 한다.
    private var lastFrame = 0L
    private var t = 0f
    private var spinTicks = 0f
    private var spinSegments = 0f
    private var spinDash = 0f
    private var spinHex = 0f
    private var comet = 0f
    private var cometAlpha = 0f
    private var energy = 0.15f
    private var level = 0f
    private var amp = 0f
    private var tint = 0f
    private var envelope = 0f
    private var lastRealLevel = 0f
    private var lastSpeakRipple = -99f
    private val ripples = FloatArray(10) { -99f }
    private var nextRipple = 0
    private var lastSpoken = -1
    private var wasAlert = false
    private var pumping = false
    private val pump = object : Runnable {
        override fun run() {
            if (!pumping || !isAttachedToWindow || windowVisibility != VISIBLE) {
                pumping = false
                return
            }
            invalidate()
            val calm = isCalm(Hud.state, SystemClock.elapsedRealtime())
            val delay = HudPerformancePolicy.coreFrameDelayMs(calm)
            // 대기 숨쉬기는 10fps(100ms)로 낮춰 GPU 블러·전력을 아낀다.
            if (delay > 0L) postDelayed(this, delay) else postOnAnimation(this)
        }
    }

    init {
        // 뷰 전체 대신 코어 영역만 0.5배 축소 RenderNode 에서 블러(4.5dp ≈ 원본 9dp)해 GPU 필레이트를 대폭 줄인다.
        val blur = RenderEffect.createBlurEffect(4.5f * dp, 4.5f * dp, Shader.TileMode.DECAL)
        val soft = RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(ColorMatrix().apply { setScale(1f, 1f, 1f, 0.90f) }), blur)
        glowNode.setRenderEffect(soft)
    }

    private fun isCalm(s: HudState, now: Long): Boolean =
        s.phase() == Phase.IDLE && !s.alert(now) && energy < 0.2f && ripples.all { t - it > RIPPLE_LIFE }

    /** 눌렀을 때의 반응: 파동 하나와 잠깐의 기운. */
    fun pulse() {
        spawnRipple()
        energy = max(energy, 0.7f)
        glowDirty = true
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        cx = w / 2f
        cy = h / 2f
        r = min(w, h) / 2f * (if (corners) 0.80f else 0.86f)
        val minor = ArrayList<Float>()
        val major = ArrayList<Float>()
        for (i in 0 until 120) {
            val a = (i * 3.0 * PI / 180.0)
            val big = i % 10 == 0
            val len = r * when { big -> 0.06f; i % 5 == 0 -> 0.035f; else -> 0.018f }
            val outer = r * 0.93f
            val pts = listOf(cx + cos(a).toFloat() * outer, cy + sin(a).toFloat() * outer,
                cx + cos(a).toFloat() * (outer - len), cy + sin(a).toFloat() * (outer - len))
            (if (big || i % 5 == 0) major else minor).addAll(pts)
        }
        minorTicks = minor.toFloatArray()
        majorTicks = major.toFloatArray()
        val stops = floatArrayOf(0f, 0.32f, 1f)
        glowCyan = RadialGradient(cx, cy, r * 0.55f, intArrayOf(HudColors.ICE, HudColors.alpha(HudColors.CYAN, 0.42f), 0), stops, Shader.TileMode.CLAMP)
        glowAmber = RadialGradient(cx, cy, r * 0.55f, intArrayOf(0xFFFFE6C2.toInt(), HudColors.alpha(HudColors.AMBER, 0.42f), 0), stops, Shader.TileMode.CLAMP)
        dashed.reset()
        dashed.addCircle(cx, cy, r * 0.78f, Path.Direction.CW)
        // 네 모서리 괄호 좌표는 크기가 바뀔 때 한 번만 계산해 매 프레임 배열 할당을 없앤다.
        val half = min(min(cx, cy), r * 1.2f)
        cornerL = cx - half + 4f * dp
        cornerRt = cx + half - 4f * dp
        cornerTop = cy - half + 4f * dp
        cornerBottom = cy + half - 4f * dp
        val arm = 14f * dp
        cornerLines = floatArrayOf(
            cornerL, cornerTop, cornerL + arm, cornerTop, cornerL, cornerTop, cornerL, cornerTop + arm,
            cornerRt, cornerTop, cornerRt - arm, cornerTop, cornerRt, cornerTop, cornerRt, cornerTop + arm,
            cornerL, cornerBottom, cornerL + arm, cornerBottom, cornerL, cornerBottom, cornerL, cornerBottom - arm,
            cornerRt, cornerBottom, cornerRt - arm, cornerBottom, cornerRt, cornerBottom, cornerRt, cornerBottom - arm,
        )
        // 코어+파동+블러 여백만 감싸는 정사각형 RenderNode 크기를 정해 빈 바깥 영역 블러를 피한다.
        coreHalf = ceil(r * 1.04f + 18f * dp)
        coreBox = (coreHalf * 2f).toInt().coerceAtLeast(1)
        glowBox = ((coreBox + 1) / 2).coerceAtLeast(1)
        coreNode.setPosition(0, 0, coreBox, coreBox)
        glowNode.setPosition(0, 0, glowBox, glowBox)
        glowDirty = true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startPump()
    }

    override fun onDetachedFromWindow() {
        stopPump()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) startPump() else stopPump()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) startPump() else stopPump()
    }

    /**
     * onDraw 내부의 자가 postInvalidateOnAnimation 체인은 첫 창 sync·부모 애니메이션과 겹치면 한 번 누락돼
     * 영구 정지할 수 있다. 독립 vsync 펌프로 돌리고, 화면에서 사라지면 즉시 멈춘다.
     */
    private fun startPump() {
        if (pumping || !isAttachedToWindow || windowVisibility != VISIBLE) return
        pumping = true
        removeCallbacks(pump)
        postOnAnimation(pump)
    }

    private fun stopPump() {
        pumping = false
        removeCallbacks(pump)
    }

    override fun onDraw(c: Canvas) {
        if (r <= 0f) return
        val now = SystemClock.elapsedRealtime()
        val dt = if (lastFrame == 0L) 0.016f else (now - lastFrame).coerceIn(0, 150) / 1000f
        lastFrame = now
        t += dt
        val s = Hud.state
        val phase = s.phase()
        val alert = s.alert(now)
        if (alert && !wasAlert) {
            spawnRipple()
            glowDirty = true
        }
        wasAlert = alert
        animate(s, phase, alert, now, dt)

        val calm = isCalm(s, now)
        val voiceStep = HudPerformancePolicy.coreVoiceStep(calm)
        val base = HudColors.mix(HudColors.CYAN, HudColors.AMBER, tint)
        // 중앙 부드러운 방사형 광원은 이미 그라디언트라 블러 패스를 거치지 않고 바로 그린다.
        drawGlow(c)
        if (!c.isHardwareAccelerated || coreBox <= 0) {
            drawCoreContent(c, base, s, phase, now, voiceStep)
        } else {
            val rec = coreNode.beginRecording(coreBox, coreBox)
            try {
                rec.translate(coreHalf - cx, coreHalf - cy)
                drawCoreContent(rec, base, s, phase, now, voiceStep)
            } finally {
                coreNode.endRecording()
            }
            if (HudPerformancePolicy.shouldRefreshCoreGlow(calm, frameCount, glowDirty || !glowNode.hasDisplayList())) {
                val gRec = glowNode.beginRecording(glowBox, glowBox)
                try {
                    gRec.scale(0.5f, 0.5f)
                    gRec.drawRenderNode(coreNode)
                } finally {
                    glowNode.endRecording()
                }
                glowDirty = false
            }
            frameCount++
            val ox = cx - coreHalf
            val oy = cy - coreHalf
            c.save()
            c.translate(ox, oy)
            c.scale(2f, 2f)
            c.drawRenderNode(glowNode)
            c.restore()
            c.save()
            c.translate(ox, oy)
            c.drawRenderNode(coreNode)
            c.restore()
        }
        if (corners) drawCorners(c, base, phase, now)

        onFrame?.invoke(now)
        if (!pumping && isAttachedToWindow && windowVisibility == VISIBLE) startPump()
    }

    private fun drawCoreContent(c: Canvas, base: Int, s: HudState, phase: Phase, now: Long, voiceStep: Int) {
        drawOuter(c, base)
        drawComets(c, base, phase)
        drawSegments(c, base)
        drawStatusRing(c, base, s, phase, now)
        drawVoice(c, base, voiceStep)
        drawRipples(c, base)
        drawHeart(c, base)
    }

    private fun animate(s: HudState, phase: Phase, alert: Boolean, now: Long, dt: Float) {
        val targetLevel = if (phase == Phase.LISTENING) Hud.level else 0f
        level += (targetLevel - level) * ease(dt, if (targetLevel > level) 20f else 6f)
        val targetEnergy = when (phase) {
            Phase.IDLE -> 0.12f
            Phase.LISTENING -> 0.45f + 0.55f * level
            Phase.CONFIRMING -> 0.55f
            Phase.SENDING -> 1f
            Phase.THINKING -> 0.8f
            Phase.SPEAKING -> 0.6f
        }
        energy += (targetEnergy - energy) * ease(dt, 3f)
        tint += ((if (alert) 1f else 0f) - tint) * ease(dt, 6f)
        cometAlpha += ((if (phase == Phase.SENDING || phase == Phase.THINKING) 1f else 0f) - cometAlpha) * ease(dt, 5f)

        // 말하는 동안: Gemini 스트리밍이면 실제 PCM 음량(RMS)에 맞춰 파형과 파동을 움직이고, 아니면 낱말·합성 파형으로 폴백한다.
        val realLevel = if (phase == Phase.SPEAKING) Hud.speakingLevel else -1f
        if (realLevel >= 0f) {
            val rate = if (realLevel > envelope) 24f else 9f
            envelope += (realLevel - envelope) * ease(dt, rate)
            if (realLevel > 0.45f && realLevel - lastRealLevel > 0.22f && t - lastSpeakRipple > 0.28f) {
                spawnRipple()
                lastSpeakRipple = t
            }
            lastRealLevel = realLevel
            lastSpoken = -1
        } else {
            lastRealLevel = 0f
            val text = s.speaking
            if (phase == Phase.SPEAKING && text != null) {
                val spoken = s.spokenChars(now)
                if (lastSpoken in 0 until spoken && text.substring(lastSpoken, spoken).any { it == ' ' || it == '.' || it == ',' }) {
                    spawnRipple()
                    envelope = 1f
                }
                lastSpoken = spoken
            } else lastSpoken = -1
            val speechBase = if (phase == Phase.SPEAKING) 0.35f + 0.25f * abs(sin(t * 9.5f)) * (0.6f + 0.4f * sin(t * 2.7f)) else 0f
            envelope = max(speechBase, envelope - dt * 2.5f)
        }

        val targetAmp = r * when (phase) {
            Phase.LISTENING -> 0.012f + 0.13f * level
            Phase.SPEAKING -> 0.014f + 0.07f * envelope
            Phase.SENDING -> 0.03f
            Phase.THINKING -> 0.02f
            Phase.CONFIRMING -> 0.016f
            Phase.IDLE -> 0.007f + 0.004f * sin(t * 1.3f)
        }
        amp += (targetAmp - amp) * ease(dt, 10f)

        val rush = when (phase) {
            Phase.SENDING -> 3.4f
            Phase.THINKING -> 2.2f
            else -> 1f
        }
        spinTicks += dt * (2.5f + 9f * energy) * rush
        spinSegments -= dt * (7f + 45f * energy) * rush
        spinDash += dt * (2f + 6f * energy)
        spinHex -= dt * (5f + 28f * energy) * rush
        comet += dt * if (phase == Phase.SENDING) 430f else 230f
    }

    private fun drawGlow(c: Canvas) {
        val g = (0.32f + 0.07f * sin(t * 1.6f) + 0.42f * energy + 0.2f * envelope + 0.25f * level).coerceIn(0f, 1f)
        glow.shader = glowCyan
        glow.alpha = (255 * g * (1f - tint)).toInt()
        c.drawCircle(cx, cy, r * 0.55f, glow)
        if (tint > 0.01f) {
            glow.shader = glowAmber
            glow.alpha = (255 * g * tint).toInt()
            c.drawCircle(cx, cy, r * 0.55f, glow)
        }
    }

    private fun drawOuter(c: Canvas, base: Int) {
        line.pathEffect = null
        line.strokeCap = Paint.Cap.BUTT
        line.strokeWidth = 1f * dp
        line.color = HudColors.alpha(base, 0.32f)
        val start = spinTicks * 0.3f
        for (q in 0 until 4) c.drawArc(cx - r, cy - r, cx + r, cy + r, start + q * 90f + 7f, 76f, false, line)
        // 바깥 고리의 네 군데 눈금: 방위처럼 보이게 굵게.
        line.strokeWidth = 2.5f * dp
        line.color = HudColors.alpha(base, 0.6f)
        for (q in 0 until 4) c.drawArc(cx - r, cy - r, cx + r, cy + r, start + q * 90f - 2.5f, 5f, false, line)

        c.save()
        c.rotate(spinTicks, cx, cy)
        line.strokeWidth = 1f * dp
        line.color = HudColors.alpha(base, 0.22f)
        c.drawLines(minorTicks, line)
        line.strokeWidth = 1.4f * dp
        line.color = HudColors.alpha(base, 0.55f)
        c.drawLines(majorTicks, line)
        c.restore()
    }

    /** 보내는 중·답을 기다리는 중: 눈금 고리를 도는 빛줄기. */
    private fun drawComets(c: Canvas, base: Int, phase: Phase) {
        if (cometAlpha < 0.02f) return
        val rr = r * 0.93f
        line.strokeCap = Paint.Cap.ROUND
        line.strokeWidth = 3f * dp
        val heads = if (phase == Phase.SENDING) 1 else 2
        for (h in 0 until heads) {
            val head = comet + h * 180f
            for (i in 0 until 10) {
                line.color = HudColors.alpha(if (i == 0) HudColors.ICE else base, cometAlpha * (1f - i / 10f) * 0.9f)
                c.drawArc(cx - rr, cy - rr, cx + rr, cy + rr, head - i * 7f - 7f, 7f, false, line)
            }
        }
    }

    private fun drawSegments(c: Canvas, base: Int) {
        val rr = r * 0.85f
        line.strokeCap = Paint.Cap.BUTT
        line.strokeWidth = 3.2f * dp
        line.color = HudColors.alpha(base, 0.35f + 0.5f * energy)
        for (i in SEGMENTS.indices step 2) {
            c.drawArc(cx - rr, cy - rr, cx + rr, cy + rr, spinSegments + SEGMENTS[i], SEGMENTS[i + 1], false, line)
        }
        c.save()
        c.rotate(spinDash, cx, cy)
        line.strokeWidth = 1f * dp
        line.pathEffect = dash
        line.color = HudColors.alpha(base, 0.4f)
        c.drawPath(dashed, line)
        line.pathEffect = null
        c.restore()
    }

    /** 단계의 계기판: 듣는 동안은 소리 크기, 전송 대기 중에는 전송까지 남은 시간, 말하는 동안은 목소리의 세기. */
    private fun drawStatusRing(c: Canvas, base: Int, s: HudState, phase: Phase, now: Long) {
        val rr = r * 0.71f
        line.strokeCap = Paint.Cap.BUTT
        line.strokeWidth = 1f * dp
        line.color = HudColors.alpha(base, 0.13f)
        c.drawCircle(cx, cy, rr, line)
        line.strokeCap = Paint.Cap.ROUND
        line.strokeWidth = 4f * dp
        when (phase) {
            Phase.LISTENING -> {
                val sweep = 10f + 330f * level
                line.color = HudColors.alpha(HudColors.ICE, 0.9f)
                c.drawArc(cx - rr, cy - rr, cx + rr, cy + rr, -90f - sweep / 2f, sweep, false, line)
            }
            Phase.CONFIRMING -> {
                val left = s.countdown(now)
                if (s.sendAt == 0L) {
                    line.color = HudColors.alpha(base, 0.45f + 0.3f * sin(t * 6f))
                    c.drawCircle(cx, cy, rr, line)
                } else {
                    line.color = HudColors.alpha(HudColors.ICE, 0.95f)
                    val sweep = 360f * left
                    c.drawArc(cx - rr, cy - rr, cx + rr, cy + rr, -90f, sweep, false, line)
                    val end = Math.toRadians((-90f + sweep).toDouble())
                    fill.color = HudColors.ICE
                    c.drawCircle(cx + cos(end).toFloat() * rr, cy + sin(end).toFloat() * rr, 4f * dp, fill)
                }
            }
            Phase.SPEAKING -> {
                line.strokeWidth = 2f * dp
                line.color = HudColors.alpha(base, 0.2f + 0.55f * envelope)
                c.drawCircle(cx, cy, rr, line)
            }
            else -> {}
        }
    }

    private fun drawVoice(c: Canvas, base: Int, step: Int) {
        val rv = r * 0.56f
        voice.reset()
        voiceBack.reset()
        val n = VOICE_STEPS
        val t19 = t * 1.9f
        val t27 = t * 2.7f
        val t53 = t * 5.3f
        val t15 = t * 1.5f
        val t31 = t * 3.1f
        val t60 = t * 6f
        for (i in 0..n step step) {
            val a = ANGLE_TABLE[i]
            val ca = COS_TABLE[i]
            val sa = SIN_TABLE[i]
            val w1 = 0.55f * sin(3f * a + t19) + 0.3f * sin(5f * a - t27 + 1.3f) + 0.15f * sin(11f * a + t53)
            val w2 = 0.5f * sin(4f * a - t15 + 2f) + 0.35f * sin(7f * a + t31) + 0.15f * sin(13f * a - t60)
            val r1 = rv + amp * w1
            val r2 = rv * 0.955f + amp * 0.8f * w2
            if (i == 0) {
                voice.moveTo(cx + ca * r1, cy + sa * r1)
                voiceBack.moveTo(cx + ca * r2, cy + sa * r2)
            } else {
                voice.lineTo(cx + ca * r1, cy + sa * r1)
                voiceBack.lineTo(cx + ca * r2, cy + sa * r2)
            }
        }
        line.strokeCap = Paint.Cap.ROUND
        line.strokeWidth = 1.2f * dp
        line.color = HudColors.alpha(base, 0.45f)
        c.drawPath(voiceBack, line)
        line.strokeWidth = 2f * dp
        line.color = HudColors.alpha(HudColors.mix(HudColors.ICE, HudColors.AMBER, tint), 0.95f)
        c.drawPath(voice, line)
    }

    private fun drawRipples(c: Canvas, base: Int) {
        line.strokeWidth = 1.5f * dp
        for (born in ripples) {
            val age = t - born
            if (age < 0f || age > RIPPLE_LIFE) continue
            val k = age / RIPPLE_LIFE
            line.color = HudColors.alpha(base, 0.6f * (1f - k) * (1f - k))
            c.drawCircle(cx, cy, r * (0.56f + 0.46f * k), line)
        }
    }

    /** 가운데: 천천히 도는 육각과 세 개의 짧은 호, 빛나는 점. */
    private fun drawHeart(c: Canvas, base: Int) {
        val rh = r * 0.2f
        hex.reset()
        for (i in 0 until 6) {
            val a = Math.toRadians((spinHex + i * 60f).toDouble())
            val x = cx + cos(a).toFloat() * rh
            val y = cy + sin(a).toFloat() * rh
            hexX[i] = x
            hexY[i] = y
            if (i == 0) hex.moveTo(x, y) else hex.lineTo(x, y)
        }
        hex.close()
        line.strokeCap = Paint.Cap.BUTT
        line.strokeWidth = 1.3f * dp
        line.color = HudColors.alpha(base, 0.6f)
        c.drawPath(hex, line)
        fill.color = HudColors.alpha(HudColors.ICE, 0.8f)
        for (i in 0 until 6) c.drawCircle(hexX[i], hexY[i], 1.6f * dp, fill)
        val ra = r * 0.31f
        line.strokeWidth = 2f * dp
        line.color = HudColors.alpha(base, 0.5f)
        for (i in 0 until 3) c.drawArc(cx - ra, cy - ra, cx + ra, cy + ra, -spinHex * 0.6f + i * 120f, 42f, false, line)
        line.strokeWidth = 1f * dp
        line.color = HudColors.alpha(base, 0.3f)
        c.drawCircle(cx, cy, r * 0.09f, line)
        fill.color = HudColors.alpha(HudColors.mix(HudColors.ICE, HudColors.AMBER, tint), 0.95f)
        c.drawCircle(cx, cy, r * (0.03f + 0.012f * energy), fill)
    }

    /** 네 모서리의 괄호와 읽음값: 목소리 크기, 이 단계에 든 뒤의 시간, 연결, 보고 모드. */
    private fun drawCorners(c: Canvas, base: Int, phase: Phase, now: Long) {
        line.strokeCap = Paint.Cap.BUTT
        line.strokeWidth = 1.2f * dp
        line.color = HudColors.alpha(base, 0.5f)
        c.drawLines(cornerLines, line)
        val pad = 8f * dp
        val vox = if (phase == Phase.LISTENING) {
            val dbInt = Hud.db.toInt()
            if (dbInt != lastDbInt) {
                lastDbInt = dbInt
                cachedVox = "$dbInt dB"
            }
            cachedVox
        } else "— dB"
        val elapsed = if (phase == Phase.IDLE) "--:--.-" else clock(now - Hud.since)
        reading(c, "VOX", vox, cornerL + pad, cornerTop + pad, left = true, down = true, hot = phase == Phase.LISTENING)
        reading(c, "T+", elapsed, cornerRt - pad, cornerTop + pad, left = false, down = true, hot = phase != Phase.IDLE)
        reading(c, "LINK", if (linked) "ONLINE" else "OFFLINE", cornerL + pad, cornerBottom - pad, left = true, down = false, hot = linked)
        reading(c, "WATCH", if (watching) "ON" else "OFF", cornerRt - pad, cornerBottom - pad, left = false, down = false, hot = watching)
    }

    private fun reading(c: Canvas, name: String, v: String, x: Float, y: Float, left: Boolean, down: Boolean, hot: Boolean) {
        val align = if (left) Paint.Align.LEFT else Paint.Align.RIGHT
        label.textAlign = align
        value.textAlign = align
        label.color = HudColors.alpha(HudColors.DIM, 0.9f)
        value.color = HudColors.alpha(if (hot) HudColors.ICE else HudColors.DIM, if (hot) 0.95f else 0.6f)
        val lh = label.textSize * 1.3f
        val vh = value.textSize * 1.25f
        if (down) {
            c.drawText(name, x, y + lh, label)
            c.drawText(v, x, y + lh + vh, value)
        } else {
            c.drawText(v, x, y, value)
            c.drawText(name, x, y - vh, label)
        }
    }

    private fun spawnRipple() {
        ripples[nextRipple] = t
        nextRipple = (nextRipple + 1) % ripples.size
    }

    private fun ease(dt: Float, rate: Float) = 1f - exp(-dt * rate)

    private fun clock(ms: Long): String {
        val tenths = (ms / 100).coerceAtLeast(0L)
        if (tenths == lastTenths) return cachedElapsed
        lastTenths = tenths
        val mins = (tenths / 600).toInt()
        val secs = ((tenths / 10) % 60).toInt()
        val d = (tenths % 10).toInt()
        clockBuf.setLength(0)
        if (mins < 10) clockBuf.append('0')
        clockBuf.append(mins).append(':')
        if (secs < 10) clockBuf.append('0')
        clockBuf.append(secs).append('.').append(d)
        cachedElapsed = clockBuf.toString()
        return cachedElapsed
    }

    companion object {
        private const val RIPPLE_LIFE = 1.4f
        private const val VOICE_STEPS = 160
        private val ANGLE_TABLE = FloatArray(VOICE_STEPS + 1) { (it.toFloat() / VOICE_STEPS) * 2f * PI.toFloat() }
        private val COS_TABLE = FloatArray(VOICE_STEPS + 1) { cos(ANGLE_TABLE[it]) }
        private val SIN_TABLE = FloatArray(VOICE_STEPS + 1) { sin(ANGLE_TABLE[it]) }

        /** 끊어진 고리의 조각들: (시작 각도, 길이)를 이어서. */
        private val SEGMENTS = floatArrayOf(0f, 62f, 76f, 38f, 128f, 96f, 238f, 22f, 274f, 70f)
    }
}

/** PC 의 세션들: 상태 점, 이름, 공간, 상태. 헤더 아래 목록은 세로 스크롤로 전체 노출되고, 행을 탭하면 마지막 응답을 읽는다. */
class SessionsView(context: Context) : View(context) {
    private data class RowLayout(
        val fittedName: String,
        val fittedWhere: String,
        val whereX: Float,
    )

    private var headerCount = "--"
    private var scrollOffset = 0f
    private val scroller = OverScroller(context)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var isDragging = false
    private var pendingSessions: List<HudSession>? = null
    private var pressedIndex = -1
    private var downX = 0f
    private var downY = 0f
    private var downStoppedFling = false
    private var movedBeyondSlop = false
    private var rowLayouts: List<RowLayout> = emptyList()
    private var layoutWidth = -1
    private var layoutHasBar = false
    private var layoutDirty = true
    private val staticNode = RenderNode("jarvis-sessions-static")
    private var staticDirty = true
    private var lastScrollbarHot = false
    private val dotTicker = Runnable {
        if (isAttachedToWindow && windowVisibility == VISIBLE) invalidate()
    }

    /** 사용자가 특정 세션 행을 탭했을 때 호출된다(스크롤·플링 중 터치는 무시). */
    var onSessionTap: ((HudSession) -> Unit)? = null

    var sessions: List<HudSession> = emptyList()
        set(v) {
            if (isDragging) {
                pendingSessions = v
                return
            }
            if (field == v) return
            field = v
            headerCount = if (v.isEmpty()) "--" else "%02d ACTIVE / %02d".format(v.count { it.status == HudSession.Status.WORKING }, v.size)
            clampScroll()
            markStaticDirty(layoutChanged = true)
            invalidate()
        }

    /** 세션을 보일 수 없을 때 그 사유(연결 안 됨, PC 에 닿지 않음). */
    var note: String? = null
        set(v) {
            if (field == v) return
            field = v
            markStaticDirty()
            invalidate()
        }

    private val dp = resources.displayMetrics.density
    private val sp = resources.displayMetrics.scaledDensity
    private val head = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        textSize = 9.5f * sp
        letterSpacing = 0.3f
    }
    private val name = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 15f * sp }
    private val where = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12f * sp }
    private val state = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 12f * sp
        textAlign = Paint.Align.RIGHT
    }
    private val code = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        textSize = 8.5f * sp
        letterSpacing = 0.2f
        textAlign = Paint.Align.RIGHT
    }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stateWidths = FloatArray(HudSession.Status.entries.size) { i ->
        val s = HudSession.Status.entries[i]
        max(state.measureText(s.ko), code.measureText(s.code))
    }

    private fun markStaticDirty(layoutChanged: Boolean = false) {
        if (layoutChanged) layoutDirty = true
        staticDirty = true
    }

    private fun listTop(): Float = 28f * dp
    private fun rowHeight(): Float = 34f * dp
    private fun maxScroll(): Float = max(0f, sessions.size * rowHeight() - (height - listTop()).coerceAtLeast(0f))
    private fun clampScroll() { scrollOffset = scrollOffset.coerceIn(0f, maxScroll()) }

    private fun rowIndexAt(y: Float): Int {
        val top = listTop()
        if (y < top || sessions.isEmpty()) return -1
        val idx = ((y - top + scrollOffset) / rowHeight()).toInt()
        return if (idx in sessions.indices) idx else -1
    }

    private fun ensureRowLayouts(contentRight: Float, hasBar: Boolean) {
        val wInt = width
        if (!layoutDirty && layoutWidth == wInt && layoutHasBar == hasBar && rowLayouts.size == sessions.size) return
        val x = 24f * dp
        rowLayouts = sessions.map { s ->
            val right = contentRight - stateWidths[s.status.ordinal]
            val room = right - x - 12f * dp
            val fittedName = fit(s.name.ifBlank { s.id }, name, room)
            val used = name.measureText(fittedName)
            val fittedWhere = if (s.where.isNotBlank() && used + 30f * dp < room) {
                fit("  ·  ${s.where}", where, room - used)
            } else ""
            RowLayout(fittedName, fittedWhere, x + used)
        }
        layoutWidth = wInt
        layoutHasBar = hasBar
        layoutDirty = false
    }

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                val max = maxScroll()
                if (max <= 0f) return false
                isDragging = true
                pressedIndex = -1
                scrollOffset = (scrollOffset + distanceY).coerceIn(0f, max)
                markStaticDirty()
                invalidate()
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                val max = maxScroll()
                if (max <= 0f) return false
                scroller.fling(0, scrollOffset.roundToInt(), 0, (-velocityY).roundToInt(), 0, 0, 0, max.roundToInt())
                markStaticDirty()
                postInvalidateOnAnimation()
                return true
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (downStoppedFling || movedBeyondSlop) return false
                val idx = rowIndexAt(e.y)
                if (idx !in sessions.indices) return false
                performClick()
                onSessionTap?.invoke(sessions[idx])
                return true
            }
        },
    )

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downStoppedFling = !scroller.isFinished
                if (downStoppedFling) {
                    scroller.abortAnimation()
                    markStaticDirty()
                }
                downX = event.x
                downY = event.y
                movedBeyondSlop = false
                pressedIndex = if (!downStoppedFling) rowIndexAt(event.y) else -1
                if (pressedIndex >= 0) {
                    markStaticDirty()
                    invalidate()
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!movedBeyondSlop && hypot(event.x - downX, event.y - downY) > touchSlop) {
                    movedBeyondSlop = true
                    if (pressedIndex != -1) {
                        pressedIndex = -1
                        markStaticDirty()
                        invalidate()
                    }
                }
            }
        }
        gestureDetector.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            val hadPressed = pressedIndex != -1
            val wasDragging = isDragging
            pressedIndex = -1
            if (isDragging) {
                isDragging = false
                pendingSessions?.let {
                    pendingSessions = null
                    sessions = it
                }
            }
            if (hadPressed || wasDragging) {
                markStaticDirty()
                invalidate()
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollOffset = scroller.currY.toFloat().coerceIn(0f, maxScroll())
            markStaticDirty()
            postInvalidateOnAnimation()
        } else if (lastScrollbarHot && !isDragging) {
            markStaticDirty()
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        clampScroll()
        if (w > 0 && h > 0) staticNode.setPosition(0, 0, w, h)
        markStaticDirty(layoutChanged = true)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(dotTicker)
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) invalidate() else removeCallbacks(dotTicker)
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) invalidate() else removeCallbacks(dotTicker)
    }

    override fun onDraw(c: Canvas) {
        val wInt = width
        val hInt = height
        if (wInt <= 0 || hInt <= 0) return
        val w = wInt.toFloat()
        val top = listTop()
        val rowH = rowHeight()
        clampScroll()
        val max = maxScroll()
        val hasBar = max > 0f
        val barSpace = if (hasBar) 7f * dp else 0f
        val contentRight = w - barSpace
        val scrollbarHot = isDragging || !scroller.isFinished
        if (scrollbarHot != lastScrollbarHot) {
            lastScrollbarHot = scrollbarHot
            staticDirty = true
        }
        val first = if (sessions.isEmpty()) 0 else (scrollOffset / rowH).toInt().coerceAtLeast(0)
        val last = if (sessions.isEmpty()) -1 else ((scrollOffset + (hInt - top).coerceAtLeast(0f)) / rowH).toInt().coerceAtMost(sessions.lastIndex)
        ensureRowLayouts(contentRight, hasBar)

        // 헤더·행 텍스트·구분선·정적 점은 RenderNode 에 캐시해 두고, 애니메이션 프레임에는 움직이는 점 열만 덧그린다.
        if (!c.isHardwareAccelerated) {
            drawStaticContent(c, w, top, rowH, max, contentRight, first, last, scrollbarHot)
        } else {
            if (staticDirty || !staticNode.hasDisplayList()) {
                staticNode.setPosition(0, 0, wInt, hInt)
                val rec = staticNode.beginRecording(wInt, hInt)
                try {
                    drawStaticContent(rec, w, top, rowH, max, contentRight, first, last, scrollbarHot)
                } finally {
                    staticNode.endRecording()
                }
                staticDirty = false
            }
            c.drawRenderNode(staticNode)
        }

        var hasWorking = false
        var hasBlocked = false
        if (first <= last) {
            val t = SystemClock.elapsedRealtime() / 1000f
            var clipped = false
            for (i in first..last) {
                val st = sessions[i].status
                if (st != HudSession.Status.WORKING && st != HudSession.Status.BLOCKED) continue
                if (!clipped) {
                    c.save()
                    c.clipRect(0f, top, 20f * dp, hInt.toFloat())
                    clipped = true
                }
                val mid = top + i * rowH - scrollOffset + rowH / 2f
                drawDot(c, st, 7f * dp, mid, t)
                if (st == HudSession.Status.WORKING) hasWorking = true else hasBlocked = true
            }
            if (clipped) c.restore()
        }

        removeCallbacks(dotTicker)
        val delay = HudPerformancePolicy.sessionsFrameDelayMs(hasWorking, hasBlocked)
        if (delay > 0L && isAttachedToWindow && windowVisibility == VISIBLE) postDelayed(dotTicker, delay)
    }

    private fun drawStaticContent(
        c: Canvas,
        w: Float,
        top: Float,
        rowH: Float,
        max: Float,
        contentRight: Float,
        first: Int,
        last: Int,
        scrollbarHot: Boolean,
    ) {
        val headY = 14f * dp
        head.color = HudColors.alpha(HudColors.CYAN, 0.75f)
        head.textAlign = Paint.Align.LEFT
        c.drawText("PC SESSIONS", 0f, headY, head)
        head.textAlign = Paint.Align.RIGHT
        head.color = HudColors.alpha(HudColors.DIM, 0.9f)
        c.drawText(headerCount, w, headY, head)
        line.strokeWidth = 1f * dp
        line.color = HudColors.alpha(HudColors.CYAN, 0.16f)
        c.drawLine(0f, headY + 7f * dp, w, headY + 7f * dp, line)
        line.color = HudColors.alpha(HudColors.CYAN, 0.8f)
        line.strokeWidth = 2f * dp
        c.drawLine(0f, headY + 7f * dp, 28f * dp, headY + 7f * dp, line)

        note?.let {
            if (sessions.isEmpty()) {
                where.color = HudColors.alpha(HudColors.DIM, 0.9f)
                c.drawText(it, 0f, top + rowH * 0.6f, where)
                return
            }
        }
        if (first > last) return

        c.save()
        c.clipRect(0f, top, w, height.toFloat())
        val x = 24f * dp
        for (i in first..last) {
            val s = sessions[i]
            val layout = rowLayouts[i]
            val y = top + i * rowH - scrollOffset
            val mid = y + rowH / 2f
            if (i == pressedIndex) {
                fill.color = HudColors.alpha(HudColors.CYAN, 0.14f)
                c.drawRoundRect(0f, y + 1f * dp, contentRight, y + rowH - 1f * dp, 4f * dp, 4f * dp, fill)
            }
            if (s.status == HudSession.Status.DONE || s.status == HudSession.Status.IDLE) {
                drawDot(c, s.status, 7f * dp, mid, 0f)
            }
            drawState(c, s.status, contentRight, mid)
            name.color = HudColors.alpha(HudColors.ICE, 0.92f)
            c.drawText(layout.fittedName, x, mid + name.textSize * 0.35f, name)
            if (layout.fittedWhere.isNotEmpty()) {
                where.color = HudColors.alpha(HudColors.DIM, 0.85f)
                c.drawText(layout.fittedWhere, layout.whereX, mid + name.textSize * 0.35f, where)
            }
            line.strokeWidth = 1f
            line.color = HudColors.alpha(HudColors.CYAN, 0.07f)
            c.drawLine(x, y + rowH, contentRight, y + rowH, line)
        }
        if (max > 0f) {
            val viewH = (height - top).coerceAtLeast(1f)
            val contentH = sessions.size * rowH
            val thumbH = (viewH * (viewH / contentH)).coerceIn(18f * dp, viewH)
            val thumbY = top + (scrollOffset / max) * (viewH - thumbH)
            val barW = 2.5f * dp
            fill.color = HudColors.alpha(HudColors.CYAN, if (scrollbarHot) 0.55f else 0.25f)
            c.drawRoundRect(w - barW, thumbY, w, thumbY + thumbH, barW / 2f, barW / 2f, fill)
        }
        c.restore()
    }

    /** 상태 점. 움직이는 것이면 true. */
    private fun drawDot(c: Canvas, s: HudSession.Status, x: Float, y: Float, t: Float): Boolean {
        val ring = 7f * dp
        line.strokeWidth = 1.3f * dp
        when (s) {
            HudSession.Status.WORKING -> {
                fill.color = HudColors.alpha(HudColors.CYAN, 0.75f + 0.25f * sin(t * 5f))
                c.drawCircle(x, y, 3f * dp, fill)
                line.color = HudColors.alpha(HudColors.ICE, 0.8f)
                c.drawArc(x - ring, y - ring, x + ring, y + ring, (t * 300f) % 360f, 110f, false, line)
                return true
            }
            HudSession.Status.BLOCKED -> {
                val on = sin(t * 7f) > -0.2f
                fill.color = HudColors.alpha(HudColors.AMBER, if (on) 1f else 0.3f)
                c.drawCircle(x, y, 3.2f * dp, fill)
                line.color = HudColors.alpha(HudColors.AMBER, 0.45f)
                c.drawCircle(x, y, ring, line)
                return true
            }
            HudSession.Status.DONE -> {
                fill.color = HudColors.alpha(HudColors.CYAN, 0.8f)
                c.drawCircle(x, y, 3f * dp, fill)
                line.color = HudColors.alpha(HudColors.CYAN, 0.25f)
                c.drawCircle(x, y, ring, line)
            }
            HudSession.Status.IDLE -> {
                line.color = HudColors.alpha(HudColors.DIM, 0.6f)
                c.drawCircle(x, y, 3f * dp, line)
            }
        }
        return false
    }

    /** 오른쪽 끝의 상태 글. */
    private fun drawState(c: Canvas, s: HudSession.Status, right: Float, mid: Float) {
        val color = when (s) {
            HudSession.Status.BLOCKED -> HudColors.AMBER
            HudSession.Status.WORKING -> HudColors.ICE
            HudSession.Status.DONE -> HudColors.CYAN
            HudSession.Status.IDLE -> HudColors.DIM
        }
        state.color = HudColors.alpha(color, 0.95f)
        code.color = HudColors.alpha(color, 0.55f)
        c.drawText(s.ko, right, mid + state.textSize * 0.15f, state)
        c.drawText(s.code, right, mid + state.textSize * 0.15f + code.textSize * 1.4f, code)
    }

    private fun fit(text: String, paint: Paint, room: Float): String {
        if (room <= 0f) return ""
        if (paint.measureText(text) <= room) return text
        val n = paint.breakText(text, true, room - paint.measureText("…"), null)
        return text.take(n.coerceAtLeast(0)) + "…"
    }
}

/**
 * 화면 바탕: 거의 검은 바탕에 코어 쪽으로 번지는 청록 빛, 옅은 점 격자, 가장자리의 어둠.
 * 크기가 바뀔 때만 [RenderNode] 에 한 번 녹화해 매 프레임 수백 번의 drawCircle·RadialGradient 할당을 없앤다.
 */
class HudBackdrop(private val dp: Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val node = RenderNode("jarvis-backdrop")
    private var recordedW = 0
    private var recordedH = 0

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        recordedW = 0
        recordedH = 0
    }

    override fun draw(c: Canvas) {
        val b = bounds
        val w = b.width()
        val h = b.height()
        if (w <= 0 || h <= 0) return
        if (!c.isHardwareAccelerated) {
            drawContent(c, b)
            return
        }
        if (recordedW != w || recordedH != h || !node.hasDisplayList()) {
            node.setPosition(b.left, b.top, b.right, b.bottom)
            val rec = node.beginRecording(w, h)
            try {
                drawContent(rec, Rect(0, 0, w, h))
            } finally {
                node.endRecording()
            }
            recordedW = w
            recordedH = h
        }
        c.drawRenderNode(node)
    }

    private fun drawContent(c: Canvas, b: Rect) {
        c.drawColor(HudColors.BG)
        val cx = b.exactCenterX()
        val cy = b.top + b.height() * 0.36f
        paint.shader = RadialGradient(cx, cy, b.height() * 0.6f,
            intArrayOf(0xFF0B2833.toInt(), 0x9906151C.toInt(), 0x00000000), floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(b, paint)
        paint.shader = null
        val step = 22f * dp
        val far = hypot(b.width().toFloat(), b.height().toFloat()) * 0.6f
        var y = b.top + step / 2f
        while (y < b.bottom) {
            var x = b.left + step / 2f
            while (x < b.right) {
                val k = 1f - (hypot(x - cx, y - cy) / far).coerceIn(0f, 1f)
                paint.color = HudColors.alpha(HudColors.CYAN, 0.02f + 0.07f * k * k)
                c.drawCircle(x, y, 0.9f * dp, paint)
                x += step
            }
            y += step
        }
        paint.shader = RadialGradient(cx, b.exactCenterY(), max(b.width(), b.height()) * 0.75f,
            intArrayOf(0x00000000, 0x00000000, 0xB0000000.toInt()), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(b, paint)
        paint.shader = null
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}
