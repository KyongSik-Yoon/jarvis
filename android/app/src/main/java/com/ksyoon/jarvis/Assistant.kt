package com.ksyoon.jarvis

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.RoundedCorner
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

/**
 * 디지털 어시스턴트 자리. 설정에서 이 앱을 어시스턴트로 고르면 시스템이 이 서비스를 묶어 두고, 어시스턴트를 부르는
 * 동작(전원·홈 길게 누르기, 모서리 쓸기)이 오면 [JarvisSession]을 띄운다.
 */
class JarvisInteractionService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        instance = this
        Diagnostics.log(this, "· assistant service ready")
    }

    /** 잠금화면에서 어시스턴트를 부른 경우. 세션 화면 없이 바로 듣는다. */
    override fun onCreate() {
        super.onCreate()
        // 시스템이 앱을 다시 띄웠다(재부팅, 프로세스가 죽었다 살아남). 켜 두었던 보고를 이어 간다.
        Watch.resume(this)
    }

    override fun onLaunchVoiceAssistFromKeyguard() {
        Diagnostics.log(this, "· assistant launched from keyguard")
        Conversation.trigger(this, "assist-keyguard")
    }

    override fun onShutdown() {
        if (instance === this) instance = null
        Diagnostics.log(this, "· assistant service shut down")
        super.onShutdown()
    }

    companion object {
        @Volatile private var instance: JarvisInteractionService? = null
        @Volatile private var activeSession: JarvisSession? = null

        internal fun setActiveSession(session: JarvisSession) {
            activeSession = session
        }

        internal fun clearActiveSession(session: JarvisSession): Boolean {
            if (activeSession === session) {
                activeSession = null
                return true
            }
            return false
        }

        /** 메인 HUD 가 포그라운드로 올라왔을 때 이미 떠 있는 하단 오버레이 카드를 즉시 내린다. */
        fun dismissOverlay() {
            activeSession?.dismissFromHost()
        }

        /** 호출어·이어폰 버튼 등으로 깨어났을 때 홈 길게 누르기와 같은 오버레이 카드를 띄운다. 서비스가 없으면 false. */
        fun showOverlay(trigger: String = "assist"): Boolean {
            val s = instance ?: return false
            val args = Bundle().apply { putString(EXTRA_TRIGGER, trigger) }
            return runCatching { s.showSession(args, VoiceInteractionSession.SHOW_WITH_ASSIST) }.isSuccess
        }

        /**
         * 화면이 켜진 상태에서 질문형·확인 대기(`BLOCKED`) 보고 알림을 읽을 때 듣기를 바로 시작하지 않고
         * 자막·코어 오버레이만 띄워 이어 듣기 준비를 시각적으로 알린다. 서비스가 없으면 false.
         */
        fun showPassiveOverlay(): Boolean {
            val s = instance ?: return false
            val args = Bundle().apply { putBoolean(EXTRA_PASSIVE, true) }
            return runCatching { s.showSession(args, VoiceInteractionSession.SHOW_WITH_ASSIST) }.isSuccess
        }

        internal const val EXTRA_TRIGGER = "trigger"
        internal const val EXTRA_PASSIVE = "passive"
    }
}

class JarvisSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = JarvisSession(this)
}

/**
 * 어시스턴트를 부를 때마다 뜨는 세션: 쓰던 앱 위로 아래에서 올라오는 작은 HUD 카드(코어와 자막). 한 턴이 끝날 때까지
 * (들은 말 → 전송 대기 → 보내기 → 답 읽기) 떠 있다가, 대기 상태가 [LINGER_MS] 이어지면 스스로 내려간다.
 *
 * - 카드 밖은 밑의 앱이 그대로 받는다([onComputeInsets]): 답을 오래 기다리는 동안에도 폰을 쓸 수 있게.
 * - 코어를 누르면 하던 것(듣기, 보내기 직전, 말하기)을 끊고 대기로 간다. 대기 중이면 듣기를 시작한다([Conversation.tapCore]).
 * - 카드의 다른 곳을 누르면 카드만 내려간다. 소리와 동작은 그대로 이어진다.
 */
class JarvisSession(context: Context) : VoiceInteractionSession(context) {
    private val main = Handler(Looper.getMainLooper())
    private val dp = context.resources.displayMetrics.density
    private var card: View? = null
    private var core: HudView? = null
    private var captions: HudCaptions? = null
    private var shown = false
    private var pendingSlide = false
    private var closing = false
    private val autoDismiss = Runnable { checkDismiss() }
    private val changed: () -> Unit = {
        captions?.render(SystemClock.elapsedRealtime())
        core?.invalidate()
        syncKeepScreenOn()
        scheduleDismiss()
    }

    private fun syncKeepScreenOn(on: Boolean = shown && !closing && (Hud.state.keepScreenOn() || Speaker.busy)) {
        HudTheme.setKeepScreenOn(window.window, on)
    }

    /** 200ms 폴링 대신 상태 변화 시점에만 정확한 시각으로 자동 닫기를 1회 예약한다. */
    private fun scheduleDismiss(lingerMs: Long = LINGER_MS) {
        main.removeCallbacks(autoDismiss)
        if (closing || !shown) return
        val now = SystemClock.elapsedRealtime()
        val s = Hud.state
        if (s.phase() != Phase.IDLE || s.followUpPending) return
        if (Speaker.busy) {
            main.postDelayed(autoDismiss, 1_000L)
            return
        }
        val wait = if (s.alert(now)) (s.alertUntil - now) + lingerMs else lingerMs
        main.postDelayed(autoDismiss, wait.coerceAtLeast(50L))
    }

    /** 사용자가 자막을 스크롤·터치하면 자동 닫기 시계를 여유 있게 미룬다. */
    private fun extendDismiss() {
        if (closing || !shown) return
        if (Hud.state.phase() == Phase.IDLE && !Hud.state.followUpPending) scheduleDismiss(INTERACT_LINGER_MS)
    }

    private fun checkDismiss() {
        if (closing || !shown) return
        val now = SystemClock.elapsedRealtime()
        val s = Hud.state
        if (s.phase() != Phase.IDLE || s.followUpPending) return
        if (Speaker.busy) {
            main.postDelayed(autoDismiss, 1_000L)
            return
        }
        syncKeepScreenOn()
        if (s.alert(now)) main.postDelayed(autoDismiss, (s.alertUntil - now) + LINGER_MS)
        else dismiss("auto-dismiss")
    }

    override fun onCreate() {
        super.onCreate()
        configureWindow()
    }

    private fun configureWindow() {
        window.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            // 내비게이션 바 자리에 시스템이 까는 반투명 띠를 끈다: 카드가 화면 끝까지 한 장으로 보이게.
            isNavigationBarContrastEnforced = false
        }
    }

    override fun onCreateContentView(): View {
        configureWindow()
        syncKeepScreenOn()
        val cap = HudCaptions(context, compact = true).apply {
            onUserInteract = { extendDismiss() }
            onTap = { dismiss("tap-caption") }
        }
        val cView = HudView(context, corners = false).apply {
            isClickable = true
            contentDescription = "자비스 코어. 누르면 듣기를 시작하고, 진행 중 다시 누르면 취소합니다"
            onFrame = cap::render
            setOnClickListener {
                pulse()
                Conversation.tapCore(context, "overlay")
            }
        }
        captions = cap
        core = cView
        val pad = (14 * dp).toInt()
        val side = (10 * dp).toInt()
        val bg = GradientDrawable().apply {
            // 완전히 불투명하게: 어두운 바탕에서는 밑의 밝은 앱이 조금만 비쳐도 글자가 보인다.
            setColor(0xFF05090D.toInt())
            cornerRadius = 24 * dp
            setStroke((1 * dp).toInt(), HudColors.alpha(HudColors.CYAN, 0.3f))
        }
        val c = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = (144 * dp).toInt()
            background = bg
            isClickable = true
            contentDescription = "자비스. 누르면 이 창만 내려갑니다"
            setOnClickListener { dismiss("tap-card") }
            addView(cView, LinearLayout.LayoutParams((120 * dp).toInt(), (120 * dp).toInt()))
            addView(cap.view, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = (8 * dp).toInt() })
            setPadding(pad, pad, pad, pad)
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                val gesture = insets.getInsets(WindowInsets.Type.mandatorySystemGestures())
                // 하단 라운드·제스처 바와 겹치지 않게 카드를 살짝 띄우고, 기기 모서리 반지름에 맞춰 동심원으로 깎는다.
                val bottom = maxOf(bars.bottom + (8 * dp).toInt(), (gesture.bottom * 0.65f).toInt(), (18 * dp).toInt())
                val lp = v.layoutParams as? ViewGroup.MarginLayoutParams
                if (lp != null) {
                    val left = bars.left + side
                    val right = bars.right + side
                    if (lp.leftMargin != left || lp.rightMargin != right || lp.bottomMargin != bottom) {
                        lp.setMargins(left, 0, right, bottom)
                        v.layoutParams = lp
                    }
                }
                val screenCorner = insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)?.radius?.toFloat()
                if (screenCorner != null && screenCorner > 0f) {
                    bg.cornerRadius = (screenCorner - side).coerceIn(18 * dp, 28 * dp)
                }
                insets
            }
            // 높이나 위치가 처음 잡히거나 바뀌면 터치 영역(onComputeInsets)을 다시 계산하게 한다.
            addOnLayoutChangeListener { v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom) v.post { v.requestApplyInsets() }
            }
        }
        card = c
        cap.render(SystemClock.elapsedRealtime())
        if (pendingSlide) {
            pendingSlide = false
            // 창에 붙기 전에 ViewPropertyAnimator 를 시작하면 translationY 가 화면 밖 값에 갇혀 카드가 안 뜬다.
            // 붙은 뒤 첫 프레임에서 카드가 화면 안에 걸친 작은 거리(40dp)만 부드럽게 올려 항상 그려지게 한다.
            c.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    v.removeOnAttachStateChangeListener(this)
                    v.post { if (v.isAttachedToWindow && !closing) slideIn(v) }
                }
                override fun onViewDetachedFromWindow(v: View) {}
            })
        }
        return FrameLayout(context).apply {
            val lp = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
                setMargins(side, 0, side, (18 * dp).toInt())
            }
            addView(c, lp)
        }
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        val passive = args?.getBoolean(JarvisInteractionService.EXTRA_PASSIVE, false) == true
        val trigger = args?.getString(JarvisInteractionService.EXTRA_TRIGGER) ?: "assist"
        val passiveTag = if (passive) ", passive" else ""
        // 메인 앱 HUD 가 이미 포그라운드에 열려 있으면 하단 오버레이를 중복으로 띄우지 않고 동작만 전달한다.
        if (Conversation.isHudVisible) {
            Diagnostics.log(context, "· 메인 HUD 표시 중 — 어시스턴트 오버레이 생략 (trigger=$trigger$passiveTag)")
            closing = true
            shown = false
            main.removeCallbacks(autoDismiss)
            Hud.unwatch(changed)
            if (JarvisInteractionService.clearActiveSession(this)) {
                Conversation.setOverlayVisible(context, false)
            }
            syncKeepScreenOn(false)
            card?.let {
                it.animate().cancel()
                it.visibility = View.GONE
            }
            setUiEnabled(false)
            if (!passive) Conversation.trigger(context, trigger)
            main.post { if (closing && !shown) runCatching { finish() } }
            return
        }
        closing = false
        setUiEnabled(true)
        configureWindow()
        Diagnostics.log(context, "· assistant session shown (flags $showFlags$passiveTag)")
        JarvisInteractionService.setActiveSession(this)
        Conversation.setOverlayVisible(context, true)
        if (!passive) {
            // 떠 있는 동안 다시 불러도 여기로 온다: 뜻은 측면 버튼과 같다([Conversation.trigger]).
            Conversation.trigger(context, trigger)
        }
        Hud.watch(changed)
        captions?.render(SystemClock.elapsedRealtime())
        core?.invalidate()
        val c = card
        if (c == null) {
            // 최초 호출에서는 onShow 뒤에 onCreateContentView 가 불린다.
            pendingSlide = true
        } else if (shown) {
            c.animate().cancel()
            c.visibility = View.VISIBLE
            c.translationY = 0f
        } else {
            slideIn(c)
        }
        shown = true
        syncKeepScreenOn()
        scheduleDismiss()
    }

    override fun onHide() {
        main.removeCallbacks(autoDismiss)
        Hud.unwatch(changed)
        if (JarvisInteractionService.clearActiveSession(this)) {
            Conversation.setOverlayVisible(context, false)
        }
        shown = false
        syncKeepScreenOn(false)
        card?.let {
            it.animate().cancel()
            it.translationY = 0f
        }
        super.onHide()
        // hide() 로만 두면 다음 어시스턴트 호출 때 숨겨진 세션이 재사용되며 창이 안 뜨는 기기가 있다.
        // doHide 가 끝난 뒤 세션을 깨끗이 끝내 다음 호출이 항상 새 창을 띄우게 한다(대화와 소리는 앱 싱글톤이라 이어진다).
        if (!closing) {
            closing = true
            Diagnostics.log(context, "· assistant session hidden (system-hide)")
            main.post { if (closing && !shown) runCatching { finish() } }
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(autoDismiss)
        Hud.unwatch(changed)
        if (JarvisInteractionService.clearActiveSession(this)) {
            Conversation.setOverlayVisible(context, false)
        }
        syncKeepScreenOn(false)
        super.onDestroy()
    }

    private fun slideIn(c: View) {
        c.animate().cancel()
        c.visibility = View.VISIBLE
        if (!c.isAttachedToWindow) {
            c.translationY = 0f
            return
        }
        // 카드 높이(150dp+)보다 훨씬 작은 거리만 밀어 첫 프레임부터 화면 안에 걸리게 한다(클리핑으로 onDraw 가 멈추지 않게).
        c.translationY = 40 * dp
        c.animate()
            .translationY(0f)
            .setDuration(180)
            .setInterpolator(DecelerateInterpolator(2f))
            .withEndAction {
                c.translationY = 0f
                c.requestApplyInsets()
                core?.invalidate()
            }
            .start()
    }

    internal fun dismissFromHost() {
        main.post { dismiss("host-hud") }
    }

    private fun dismiss(reason: String = "user") {
        if (closing) return
        closing = true
        Diagnostics.log(context, "· assistant session hidden ($reason)")
        main.removeCallbacks(autoDismiss)
        Hud.unwatch(changed)
        if (JarvisInteractionService.clearActiveSession(this)) {
            Conversation.setOverlayVisible(context, false)
        }
        shown = false
        syncKeepScreenOn(false)
        card?.animate()?.cancel()
        runCatching { finish() }
    }

    /** 카드만 터치를 받는다. 그 밖은 밑의 앱으로 간다. */
    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        val c = card ?: return
        if (c.height == 0) return
        val at = IntArray(2)
        c.getLocationInWindow(at)
        // 올라오는 애니메이션(translationY) 중에는 화면 밖 좌표가 나오므로, 이동량을 빼 최종 안착 자리를 잡는다.
        val left = at[0] - c.translationX.toInt()
        val top = at[1] - c.translationY.toInt()
        outInsets.contentInsets.top = top
        outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
        outInsets.touchableRegion.set(left, top, left + c.width, top + c.height)
    }

    private companion object {
        /** 턴이 끝나 대기 상태가 된 뒤 이만큼 더 보이고 내려간다: 마지막 답을 눈으로 다시 볼 틈. */
        const val LINGER_MS = 4_000L

        /** 사용자가 자막을 스크롤·터치했을 때 추가로 부여하는 닫기 유예 시간. */
        const val INTERACT_LINGER_MS = 6_000L
    }
}

/**
 * 어시스턴트 선언(voice_interaction_service.xml)이 인식 서비스를 요구해서 두는 자리. 시스템 기본 인식기로는
 * 고를 수 없게 해 두었고, 누가 직접 부르면 오류로 답한다.
 */
class StubRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent, listener: Callback) {
        runCatching { listener.error(SpeechRecognizer.ERROR_CLIENT) }
    }

    override fun onStopListening(listener: Callback) {}
    override fun onCancel(listener: Callback) {}
}

/** 이어폰 버튼 길게 누르기 등이 보내는 VOICE_COMMAND / VOICE_SEARCH_HANDS_FREE 를 받아 듣기만 시키고 닫힌다. */
class VoiceCommandActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 화면 꺼짐·잠금 상태에서 finish() 직후 CPU 가 다시 잠들어 듣기 시작이 씹히지 않도록 짧은 WakeLock 을 먼저 잡는다.
        val pm = getSystemService(PowerManager::class.java)
        val lock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:voice-cmd")?.apply { acquire(10_000L) }
        try {
            val actionName = intent?.action?.substringAfterLast('.') ?: "VOICE_COMMAND"
            Diagnostics.log(this, "· $actionName received")
            // `am start ... --ez quiet true`: 소리 없이 시험한다.
            val quiet = intent.getBooleanExtra("quiet", false)
            val injected = injectedText()
            when {
                // `--ez probe true`: 마이크가 막히는지만 본다. 받아쓰지도 보내지도 않는다.
                intent.getBooleanExtra("probe", false) -> Listener.probe(this)
                // `--ez geminiProbe true`: 소리 없이 Gemini 로 정해 둔 문장을 만들어 보고 걸린 시간만 적는다(시험판에서만).
                // 시험판이 아니면 아무것도 하지 않는다 — 듣기로 넘어가지 않게.
                intent.getBooleanExtra("geminiProbe", false) -> if (debuggable()) GeminiVoice.measure(this, GEMINI_PROBE)
                injected != null -> Conversation.inject(this, injected, quiet)
                else -> {
                    val screenUnlocked = Conversation.screenInteractiveUnlocked(this)
                    // 화면이 켜져 있고 잠금 해제 상태이며 메인 앱 HUD 가 안 떠 있으면 하단 어시스트 HUD 카드로 띄운다.
                    val shownOverlay = TurnPolicy.shouldShowAssistantOverlay(
                        screenInteractiveUnlocked = screenUnlocked,
                        hudVisible = Conversation.isHudVisible,
                        quiet = quiet,
                    ) && JarvisInteractionService.showOverlay(trigger = "voice-command")
                    if (!shownOverlay) Conversation.trigger(this, "voice-command", quiet)
                }
            }
        } finally {
            lock?.takeIf { it.isHeld }?.release()
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    /**
     * 시험용: 듣는 대신 보낼 글. 앱 전용 폴더의 파일에서만 읽는다 — 이 액티비티는 다른 앱도 띄울 수 있어서,
     * 인텐트로 글을 받으면 아무 앱이나 PC 의 세션에 명령을 넣을 수 있게 된다. 그 파일은 디버그 빌드에서 adb 로만 쓸 수 있다.
     */
    private fun debuggable() = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    private fun injectedText(): String? {
        if (!debuggable()) return null
        val file = File(filesDir, "inject.txt")
        if (!file.isFile) return null
        return runCatching { file.readText().trim() }.getOrNull().also { file.delete() }?.ifBlank { null }
    }

    private companion object {
        /** 진단용 문장: 문장 네 개라 문장 사이 기다림도 잰다. 실제 이름은 넣지 않는다(Google 로 간다). */
        const val GEMINI_PROBE = "빌드는 끝났습니다, 보스. 테스트 이백열두 개가 모두 통과했습니다. " +
            "저장소에는 그런 이름의 브랜치가 없습니다. 원격에도 없습니다."
    }
}
