package com.ksyoon.jarvis

import android.app.KeyguardManager
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * 한 턴의 흐름: 듣기 → 잠깐 기다림(그사이 다시 부르면 취소) → PC 의 자비스 세션에 전송 → 답 기다리기 → 답 읽기.
 * 들은 말은 기본으로 되읽지 않는다: 화면(HUD·오버레이)에 글로 보이고, 말이 끝났다는 신호음이 알아들었다는 표시다.
 * 설정에서 되읽기를 켜면([readBack]) 들은 말을 소리로 읽은 뒤 [READBACK_WINDOW_MS] 를 기다려 보낸다.
 *
 * 듣기를 시작시키는 모든 것(어시스턴트 호출, 이어폰 버튼, 알림, 화면 버튼)이 [trigger] 로 들어온다.
 *
 * 사용자의 차례(듣기·전송 대기·전송)와 답 기다리기는 따로 간다: 답을 기다리는 중에도 새로 말할 수 있고, 그사이에 온 답은
 * 사용자의 차례가 끝날 때까지 붙잡아 둔다([held]) — 말하는 사람 위로 말하지 않고, 전송 앞에 끼어들어 전송을 늦추지도 않는다.
 *
 * 상태는 메인 스레드에서만 바꾼다. 보낸 말마다 스레드 하나가 그 답을 기다린다.
 *
 * 소리 없는 시험(`--ez quiet true`)은 사용자의 차례 하나에만 걸린다: [Diagnostics.quiet] 는 차례가 끝날 때([release]) 내린다.
 * 차례가 끝난 뒤에 나는 그 턴의 소리(답, "생각 중", 멈춤 결과, 보고 켜고 끄기 확인)는 시작할 때 잡아 둔 값을 들고 간다 —
 * 답은 10분 뒤에도 올 수 있고, 그사이의 보고와 다음 실제 턴은 소리를 내야 한다.
 */
/** 사용자의 차례가 어디까지 왔는지. 듣는 중인지는 [Listener.listening] 이 안다. */
private typealias Mine = UserTurn

object Conversation {

    /**
     * 받아쓴 말이 온 뒤 전송까지 기다리는 시간. 이 안에 취소 버튼을 누르거나 다시 부르면 전송은 취소된다.
     */
    private const val CANCEL_WINDOW_MS = 2_000L

    /** 되읽기를 켰을 때: 다 읽은 뒤 전송까지 기다리는 시간(되읽기가 기본이던 때와 같다). */
    private const val READBACK_WINDOW_MS = 2_000L

    /** 직접 호출했을 때 뽕 소리 대신 말로 답하는 짧은 문구(캐시돼 지연·할당량 소모가 없다). */
    const val VOICE_ACK_TEXT = "네, 보스."

    /** Agent World 서버가 프롬프트를 정상 수신했을 때 짧게 알리는 문구(캐시돼 지연·할당량 소모가 없다). */
    const val SENT_ACK_TEXT = "전달했습니다."

    /** 전송 요청이 [SENDING_SLOW_CUE_MS] 이상 길어질 때 1회 알리는 지연 안내(캐시됨). */
    const val SENDING_SLOW_TEXT = "전송 중입니다, 잠시만요."

    /** 전송 응답이 이 시간 이상 늦어지면 지연 안내를 한 번 말한다. */
    private const val SENDING_SLOW_CUE_MS = 4_000L

    /** 호출 응답("네, 보스.")이 끝난 뒤 마이크를 열기까지의 짧은 여운(스피커/블루투스 잔향이 녹음에 섞이지 않게). */
    internal const val ACK_TO_LISTEN_MS = 120L

    private const val PREFS = "conversation"

    /** 이만큼 기다려도 턴이 안 끝나면 "아직 작업 중"이라고 하고 기다리기를 끝낸다. */
    private const val WAIT_LIMIT_MS = 10 * 60_000L

    /** 턴은 끝났다는데 로그의 마지막이 세션의 글이 아닐 때, 로그가 한 박자 늦은 것인지 이만큼 더 본다. */
    private const val SETTLE_MS = 3_000L
    private const val MAX_DROPS = 30

    /** 같은 말을 연달아 두 번 읽지 않는 간격: 두 턴이 한 답으로 끝나면 둘 다 그 답을 들고 온다. */
    private const val SAME_REPLY_MS = 10_000L

    /** 시험용으로 넣는 글이 이것이면 말로 치지 않고 보고 알림의 "끄기"를 누른다. */
    private const val PRESS_WATCH_OFF = "#watch-off-button"

    /** "멈춰" 직후 이만큼은 자비스 세션이 끝났다는 보고를 내지 않는다: 끊긴 턴이 남긴 중간 글이다. */
    private const val STOP_QUIET_MS = 15_000L

    /** 보낸 뒤 이만큼 답이 없으면 "생각 중" 소리를 한 번 낸다: 화면을 못 볼 때 멈춘 것과 기다리는 것을 가른다. */
    private const val THINKING_CUE_MS = 4_000L

    /** 답이 끝난 뒤 이어서 듣기를 시작하기까지의 짧은 텀: 스피커 잔향이 마이크에 들어가지 않게. */
    private const val FOLLOW_UP_DELAY_MS = 350L

    /** 보고가 알린 뒤 이 안에 보내는 말에는 무엇을 알렸는지 한 줄을 붙인다. */
    private const val ANNOUNCED_CONTEXT_MS = 2 * 60_000L

    /** 속삭(별도 프로세스) 종료 직후 잔여 `MODE_IN_COMMUNICATION`/SCO 정리를 기다리는 짧은 재확인 유예. */
    private const val POST_LISTEN_AUDIO_GRACE_MS = 350L

    private val main = Handler(Looper.getMainLooper())
    // 바뀔 때마다 HUD 에 알린다.
    private var mine = Mine.NONE
        set(v) {
            field = v
            Hud.userTurn(v)
        }
    private var confirming = 0
    private var turns = 0
    private var awaiting = 0
        set(v) {
            field = v
            Hud.awaiting(v)
        }

    /** 폰이 보낸 말의 답을 기다리거나 지금 전송 중인 턴이 있는지. */
    val waitingForReply: Boolean get() = awaiting > 0 || mine == Mine.SENDING
    private val held = ArrayList<Line>()
    /** 이어 듣기·사용자 차례·답 읽기 중에 도착한 보고 알림 큐(세션 id 기준 최신 1건 유지). */
    private val pendingAnnouncements = NoticeQueue()

    /** 보고 알림 단건의 비동기 요약 진행 상태·대상 세션 ID 및 세대(보고 모드 종료·세션 무효화 시 취소). */
    private var summarizingAnnouncement = false
    private var summarizingNoticeId: String? = null
    private var announceGen = 0
    /** HUD 하단 세션 직접 터치 낭독의 비동기 요약 상태 및 세대(재터치·취소 시 무효화). */
    private var summarizingSessionRead = false
    private var readSessionGen = 0

    /** 코어를 눌러 말을 끊은 시각([TurnPolicy.coreTapAction]). */
    private var speechCutAt = 0L

    /** 코어로 말을 끊어 조용히 대기하는 중. 사용자가 새로 말하거나 새 보고가 올 때까지 밀린 보고를 시작하지 않는다. */
    private var hushed = false
    private var postListenDrainScheduled = false

    /** 보내고 답을 기다리는 턴들. */
    private val open = HashSet<Int>()

    /** 할 말 하나. [silent] 면 소리 내지 않고 적기만 한다. [lead] 는 말 앞의 신호음, [followUp] 은 끝난 뒤 이어 들을지, [handsFree] 는 화면 없이 이어 들을지(이어폰·블루투스 턴), [closing] 은 상주 세션이 대화를 닫는 표시를 붙였는지, [fromAnnouncement] 는 보고 알림에서 시작된 말하기인지, [isQuestion] 은 원문이 질문·확인 요청인지. */
    private data class Line(
        val text: String,
        val silent: Boolean = false,
        val lead: Earcon? = null,
        val followUp: Boolean = false,
        val handsFree: Boolean = false,
        val closing: Boolean = false,
        val fromAnnouncement: Boolean = false,
        val isQuestion: Boolean = false,
    )
    private var lastSaid = ""
    private var lastSaidAt = 0L
    private var wakeLock: PowerManager.WakeLock? = null

    /** 방금 보내려던 말을 취소하고 다시 듣는 중이다. 이때 아무 말도 없으면 오류가 아니라 취소가 끝난 것이다. */
    private var cancelling = false

    /** 답이 끝나 자동으로 연 듣기인지. 이때 아무 말도 없으면 오류음 없이 조용히 대기로 돌아간다. */
    private var autoListening = false

    /** 현재 자동 이어 듣기가 질문·확인 보고에서 열렸는지(오버레이가 숨겨져도 듣기가 접히지 않게 보호하며, handsFreeTurn 전염은 막는다). */
    private var autoListeningFromAnnouncement = false

    /** 현재 진행 중인 사용자 차례가 핸즈프리 호출(블루투스 오디오 연결 중 터치·이어폰·호출어 등)인지. */
    private var handsFreeTurn = false

    /** 답 종료 뒤 [FOLLOW_UP_DELAY_MS] 대기 중인지(화면이 꺼진 핸즈프리 턴에서도 CPU 가 잠들지 않게 유지). */
    private var followUpPending = false

    private fun setFollowUpPending(on: Boolean, syncHud: Boolean = true) {
        if (followUpPending != on) followUpPending = on
        if (syncHud) Hud.followUpPending(on)
    }

    /** 예약된 이어 듣기가 핸즈프리 턴인지(화면 이탈 시 화면 기반 예약만 취소하기 위해 구분한다). */
    private var followUpPendingHandsFree = false
    /** 예약된 이어 듣기가 질문·확인 보고에서 온 것인지(유예 350ms 중 화면이 꺼졌을 때 핸즈프리 승격 판별용). */
    private var followUpPendingAnnouncementQuestion = false

    /** 이어 듣기 예약 세대: 새 호출이나 화면 이탈이 오면 올려서 직전 예약을 무효화한다. */
    private var followUpGen = 0

    /** 호출 음성 응답("네, 보스.") 재생·전환 세대와 대기 상태. */
    private var ackGen = 0
    private var ackPending = false

    /** 대화 화면(오버레이 카드 또는 앱 HUD)이 지금 보이는지. 보일 때만 답 뒤 자동 이어 듣기를 연다. */
    @Volatile private var overlayVisible = false
    @Volatile private var hudVisible = false
    private val uiVisible: Boolean get() = overlayVisible || hudVisible

    /** 자비스 메인 화면(HUD)이 현재 포그라운드에 열려 있는지. 중복 오버레이 표시를 막는 단일 기준으로 쓴다. */
    val isHudVisible: Boolean get() = hudVisible

    /** "멈춰"로 세션을 끊을 때마다 오른다. 그 전에 보낸 말의 답(끊긴 턴의 중간 글)은 읽지 않는다. */
    private var stops = 0
    private var stoppedAt = 0L

    /** 보고 모드가 마지막으로 알린 말과 그 시각. 바로 뒤에 "그거 뭐래?"라고 물으면 세션이 "그거"를 알 수 있게 실어 보낸다. */
    private var announced = ""
    private var announcedAt = 0L

    /**
     * 부르는 동작은 하나뿐이고(어시스턴트 호출은 전원 키를 길게 누르는 것 — 짧게 누르면 화면이 잠길 뿐 앱에는 오지 않는다),
     * 뜻도 하나다: **하던 말을 멈추고 내 말을 들어라.** 보내기 직전이면 그 전송은 취소된다 — 잘못 들었으면 다시 말하고,
     * 그만두려면 아무 말도 하지 않는다. 이미 듣는 중이면 그만 듣고 받아쓴다.
     */
    fun trigger(ctx: Context, trigger: String, quiet: Boolean = false) {
        val app = ctx.applicationContext
        followUpGen++
        readSessionGen++
        summarizingSessionRead = false
        setFollowUpPending(false)
        followUpPendingHandsFree = false
        followUpPendingAnnouncementQuestion = false
        if (Listener.listening) return Listener.toggle(app, trigger, quiet)
        // 이미 세션으로 가는 중이라 되돌릴 수 없다. 닿았는지 알게 된 뒤에 다시 부르게 한다.
        if (mine == Mine.SENDING) return Diagnostics.log(app, "· 보내는 중 — 기다리세요 (trigger=$trigger)")
        val wasAckPending = ackPending
        if (wasAckPending) {
            ackGen++
            ackPending = false
        }
        var cancelledConfirm = false
        if (mine == Mine.CONFIRMING) {
            confirming++
            mine = Mine.NONE
            cancelling = true
            cancelledConfirm = true
            Diagnostics.log(app, "· 전송 취소, 다시 듣기 (trigger=$trigger)")
        }
        autoListening = false
        autoListeningFromAnnouncement = false
        val btAudio = bluetoothAudioConnected(app)
        handsFreeTurn = TurnPolicy.isHandsFreeTrigger(trigger, btAudio)
        Speaker.stop()
        // 직접 부른 호출이고 음성 응답이 켜져 있으면 "네, 보스."를 먼저 말한 뒤 마이크를 연다(에코·자기 인식 방지).
        if (!quiet && !cancelledConfirm && !wasAckPending && voiceAck(app)) {
            val gen = ++ackGen
            ackPending = true
            keepAwake(app)
            Diagnostics.log(app, "· 호출 응답: \"$VOICE_ACK_TEXT\" (trigger=$trigger)")
            Speaker.say(app, VOICE_ACK_TEXT, transient = true) { completed ->
                if (gen != ackGen) return@say
                if (!completed) {
                    ackPending = false
                    keepAwake(app)
                    return@say
                }
                main.postDelayed({
                    if (gen != ackGen) return@postDelayed
                    ackPending = false
                    Listener.toggle(app, trigger, quiet = false, silentReady = true)
                    keepAwake(app)
                }, ACK_TO_LISTEN_MS)
            }
            return
        }
        Listener.toggle(app, trigger, quiet)
        keepAwake(app)
    }

    /**
     * 화면(HUD·오버레이)의 코어를 터치했을 때의 동작.
     * 듣기·호출 응답·전송 대기·말하기 중이면 별도 버튼 없이 코어 재터치로 즉시 취소하고(true 반환),
     * 말을 끊은 직후 남은 소리를 듣고 또 누른 것은 이미 끊은 것으로 친다(true 반환).
     * 대기 중이거나 답을 기다리는 중이면 듣기를 시작한다(false 반환).
     */
    fun tapCore(ctx: Context, source: String): Boolean {
        val app = ctx.applicationContext
        val now = SystemClock.elapsedRealtime()
        val sinceCut = if (speechCutAt > 0L) now - speechCutAt else -1L
        val speaking = Speaker.busy
        return when (TurnPolicy.coreTapAction(Listener.listening, ackPending, mine, speaking, sinceCut, bluetoothAudioConnected(app))) {
            TurnPolicy.CoreTapAction.CANCEL -> {
                if (speaking) speechCutAt = now
                // 안내나 답을 그만 듣겠다는 뜻이다: 밀린 다음 안내를 이어 읽지 않고 대기로 간다.
                if (speaking && !ackPending && !Listener.listening && mine == Mine.NONE) hushed = true
                cancel(app, "$source-core-cancel")
                true
            }
            TurnPolicy.CoreTapAction.ALREADY_STOPPED -> {
                Diagnostics.log(app, "· 방금 말을 끊음 — 대기 유지 (trigger=$source, $sinceCut ms)")
                true
            }
            TurnPolicy.CoreTapAction.IGNORE -> {
                Diagnostics.log(app, "· 보내는 중 — 기다리세요 (trigger=$source)")
                false
            }
            TurnPolicy.CoreTapAction.START -> {
                trigger(app, source)
                false
            }
        }
    }

    /** 진행 중인 듣기·호출 응답·전송 대기·말하기를 즉시 완전히 취소한다(받아쓰기나 전송으로 넘어가지 않는다). */
    fun cancel(ctx: Context, reason: String = "user") {
        val app = ctx.applicationContext
        val wasUserAction = Listener.listening || ackPending || mine == Mine.CONFIRMING
        followUpGen++
        readSessionGen++
        summarizingSessionRead = false
        setFollowUpPending(false)
        followUpPendingHandsFree = false
        followUpPendingAnnouncementQuestion = false
        ackGen++
        ackPending = false
        cancelling = false
        autoListening = false
        autoListeningFromAnnouncement = false
        handsFreeTurn = false
        var changed = false
        if (mine == Mine.CONFIRMING) {
            confirming++
            mine = Mine.NONE
            changed = true
        }
        if (Listener.listening) {
            Listener.cancel(app)
            changed = true
        }
        if (Speaker.busy) {
            Speaker.stop()
            changed = true
        }
        Diagnostics.log(app, "· 취소 ($reason)")
        if (changed && mine == Mine.NONE) {
            release(app)
        } else {
            keepAwake(app)
            if (wasUserAction) drainAnnouncements(app)
        }
    }

    /** 오버레이 카드가 보이거나 내려갔다. 둘 다 보이지 않으면 화면 기반 자동 이어 듣기를 조용히 접는다. */
    fun setOverlayVisible(ctx: Context, visible: Boolean) {
        overlayVisible = visible
        if (!visible && !uiVisible) cancelScreenAutoListen(ctx)
    }

    /** 앱 첫 화면(HUD)이 보이거나 가려졌다. 보이면 중복 오버레이를 닫고, 둘 다 보이지 않으면 화면 기반 자동 이어 듣기를 접는다. */
    fun setHudVisible(ctx: Context, visible: Boolean) {
        hudVisible = visible
        if (visible) {
            // hudVisible = true 를 먼저 반영했으므로 오버레이가 내려가도 uiVisible 이 유지되어 이어 듣기가 끊기지 않는다.
            JarvisInteractionService.dismissOverlay()
        } else if (!uiVisible) {
            cancelScreenAutoListen(ctx)
        }
    }

    /**
     * 화면 기반으로 예약됐거나 말소리 시작 전인 자동 이어 듣기만 조용히 취소한다.
     * 답을 읽는 도중 화면이 내려가더라도 `followUpGen`을 미리 올리지 않는다 — 답이 끝날 때
     * [TurnPolicy.followUpBlockReason]이 `uiVisible || handsFree`를 평가하므로 핸즈프리 턴이 취소되는 레이스를 막는다.
     */
    private fun cancelScreenAutoListen(ctx: Context) {
        if (followUpPending && !followUpPendingHandsFree) {
            val promoteHandsFree = followUpPendingAnnouncementQuestion
            if (promoteHandsFree) {
                followUpPendingHandsFree = true
            } else {
                followUpGen++
                setFollowUpPending(false)
                followUpPendingHandsFree = false
                followUpPendingAnnouncementQuestion = false
            }
        }
        if (autoListening && !handsFreeTurn && !autoListeningFromAnnouncement && Listener.listening && !Listener.spoke) {
            autoListening = false
            autoListeningFromAnnouncement = false
            handsFreeTurn = false
            Listener.cancel(ctx.applicationContext)
        }
        keepAwake(ctx.applicationContext)
        drainAnnouncements(ctx.applicationContext)
    }

    /** 차량 블루투스·블루투스 이어폰 등 블루투스 오디오 출력 장치가 연결되어 있는지(추가 권한 불필요). */
    private fun bluetoothAudioConnected(app: Context): Boolean = runCatching {
        val am = app.getSystemService(AudioManager::class.java) ?: return false
        am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { d ->
            when (d.type) {
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER,
                AudioDeviceInfo.TYPE_HEARING_AID,
                -> true
                else -> false
            }
        }
    }.getOrDefault(false)

    /** 폰 화면이 켜져 있고 잠금이 풀려 사용자가 화면을 보고 있는 상태인지. */
    internal fun screenInteractiveUnlocked(app: Context): Boolean = runCatching {
        val pm = app.getSystemService(PowerManager::class.java) ?: return false
        if (!pm.isInteractive) return false
        val km = app.getSystemService(KeyguardManager::class.java)
        km?.isKeyguardLocked != true
    }.getOrDefault(false)

    /**
     * 질문형·확인 대기 보고 알림을 읽을 때 이어 듣기 경로를 준비하고 `handsFree` 플래그를 돌려준다.
     * - 블루투스 오디오 연결 시: 핸즈프리(`true`)로 바로 허용.
     * - 내장 스피커 + 화면 꺼짐/잠금 시: 이미 소리로 질문·확인 보고를 들은 사용자가 바로 답할 수 있게 핸즈프리(`true`) 허용.
     * - 내장 스피커 + 화면 켜짐·잠금 해제 + HUD/오버레이 미표시 시: 수동 오버레이를 띄워
     *   사용자에게 마이크 준비를 시각적으로 알리고 화면 기반(`uiVisible`)으로 이어 듣기를 연다.
     *   어시스턴트 서비스가 없어 오버레이를 못 띄웠을 때만 `handsFree=true`로 폴백 허용한다.
     */
    private fun prepareAnnouncementFollowUpHandsFree(app: Context, candidateFollowUp: Boolean): Boolean {
        if (!candidateFollowUp) return false
        val btAudio = bluetoothAudioConnected(app)
        if (btAudio) return true
        val screenUnlocked = screenInteractiveUnlocked(app)
        var passiveOverlayShown = false
        if (TurnPolicy.shouldShowPassiveOverlayForAnnouncement(candidateFollowUp, uiVisible, btAudio, screenUnlocked)) {
            passiveOverlayShown = JarvisInteractionService.showPassiveOverlay()
            Diagnostics.log(app, if (passiveOverlayShown) "· 보고 알림용 오버레이 표시 요청" else "· 보고 알림용 오버레이 미지원 — 핸즈프리 이어 듣기로 진행")
        }
        return TurnPolicy.shouldHandsFreeFollowUpAnnouncement(
            candidateFollowUp = candidateFollowUp,
            uiVisible = uiVisible,
            bluetoothAudioConnected = btAudio,
            screenInteractiveUnlocked = screenUnlocked,
            passiveOverlayRequested = passiveOverlayShown,
        )
    }

    /** 속삭이 받아쓴 말이 왔다. */
    fun heard(ctx: Context, text: String) {
        hushed = false
        val app = ctx.applicationContext
        val link = AgentWorld.load(app)
        val quiet = Diagnostics.quiet
        val cancelled = cancelling
        cancelling = false
        autoListening = false
        autoListeningFromAnnouncement = false
        Hud.heard(text)
        Spoken.watch(text)?.let { on ->
            val said = when {
                !on -> "보고를 끄겠습니다.".also { Watch.stop(app) }
                Watch.start(app, silent = quiet) -> "보고를 시작합니다, 보스. 세션이 끝나면 알려 드리겠습니다."
                else -> "Agent World 연결이 아직 없습니다. 설정에서 연결해 주세요."
            }
            release(app)
            say(app, said, silent = quiet)
            return
        }
        if (link == null) {
            release(app)
            say(app, "연결이 없어 보내지 않았습니다. 들은 말은, $text")
            return
        }
        if (Spoken.isCancel(text)) {
            Diagnostics.log(app, "· 말로 취소: $text")
            release(app)
            say(app, "취소했습니다.")
            return
        }
        if (Spoken.isStop(text)) {
            // 방금 취소한 전송을 두고 "그만"이라고 한 것이면 더 할 일이 없다. 세션이 하던 일까지 끊지는 않는다.
            if (cancelled) {
                release(app)
                say(app, "취소했습니다.")
            } else stop(app, link)
            return
        }
        val id = ++confirming
        mine = Mine.CONFIRMING
        keepAwake(app)
        val still = { confirming == id && mine == Mine.CONFIRMING }
        // 시계는 mine 을 바꾼 뒤에 건다(바꾸면 HUD 의 전송 시각이 지워진다).
        fun countdown(ms: Long) {
            Hud.countdown(ms)
            main.postDelayed({ if (still()) send(app, link, text) }, ms)
        }
        if (!readBack(app)) return countdown(CANCEL_WINDOW_MS)
        // 되읽기: 기기 목소리로 곧바로 읽는다 — 보낼 때마다 거치는 단계라 네트워크를 기다리지 않는다.
        // 읽는 동안 다시 부르면 Speaker.stop 이 끊고, 그 뒤에는 still() 이 거짓이라 보내지 않는다.
        Diagnostics.log(app, "· 되읽기 ${text.length} chars")
        Speaker.say(app, text, cloud = false) { if (still()) countdown(READBACK_WINDOW_MS) }
    }

    /** 보내기 전에 들은 말을 소리로 읽어 줄지. 기본은 끔. */
    fun readBack(ctx: Context): Boolean = prefs(ctx).getBoolean("readBack", false)

    fun setReadBack(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("readBack", on).apply()

    /** 답이 끝난 뒤 카드나 HUD 화면이 떠 있으면 자동으로 이어서 들을지. 기본은 켬. */
    fun followUp(ctx: Context): Boolean = prefs(ctx).getBoolean("followUp", true)

    fun setFollowUp(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("followUp", on).apply()

    /** 직접 불렀을 때 뽕 소리 대신 "네, 보스."라고 말하고 들을지. 기본은 켬. */
    fun voiceAck(ctx: Context): Boolean = prefs(ctx).getBoolean("voiceAck", true)

    fun setVoiceAck(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("voiceAck", on).apply()

    /** PC 전송이 확인됐을 때 "전달했습니다."라고 짧게 말로 알려 줄지. 끄면 신호음만 울린다. 기본은 켬. */
    fun sendAck(ctx: Context): Boolean = prefs(ctx).getBoolean("sendAck", true)

    fun setSendAck(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("sendAck", on).apply()

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * 듣기가 받아쓴 말 없이 끝났다. [error] 는 그 사유, [nothingSaid] 는 아무 말도 없었다는 뜻(오류가 아니라).
     * 붙잡아 둔 답이 있으면 이제 읽는다.
     */
    fun notHeard(ctx: Context, error: String, nothingSaid: Boolean) {
        val app = ctx.applicationContext
        val cancelled = cancelling
        val auto = autoListening
        cancelling = false
        autoListening = false
        autoListeningFromAnnouncement = false
        handsFreeTurn = false
        when (TurnPolicy.notHeardAction(cancelled, auto, nothingSaid)) {
            TurnPolicy.NotHeardAction.CANCELLED -> {
                Diagnostics.log(app, "· 취소 끝 — 아무것도 보내지 않음")
                say(app, "취소했습니다.")
            }
            TurnPolicy.NotHeardAction.SILENT -> {
                Diagnostics.log(app, "· 이어 듣기 끝 — 말씀 없어 대기로 돌아감")
            }
            TurnPolicy.NotHeardAction.ERROR -> {
                Hud.alert()
                say(app, error, lead = Earcon.ERROR)
            }
        }
        if (mine == Mine.NONE) release(app) else drainAnnouncements(app)
    }

    /**
     * 보고 모드: 다른 세션의 알림들을 큐에 넣고, 대화·이어 듣기가 한가할 때 하나씩 순서대로 읽는다.
     * 같은 세션([Notice.id]) 알림이 대기 중 중복 도착하면 최신 것만 남긴다.
     */
    fun announceNotices(ctx: Context, notices: List<Notice>) {
        if (notices.isEmpty()) return
        val app = ctx.applicationContext
        hushed = false
        val before = pendingAnnouncements.size
        pendingAnnouncements.enqueue(notices)
        val defer = shouldDeferAnnouncement()
        if (defer) {
            Diagnostics.log(app, "· 보고 알림 ${notices.size}건 보류 (큐 ${pendingAnnouncements.size}건, 이전 ${before}건)")
            keepAwake(app)
            return
        }
        drainAnnouncements(app)
    }

    /** 보고 모드가 꺼지면 아직 읽지 않은 대기 보고 알림 큐와 진행 중인 요약을 비운다. */
    fun clearPendingAnnouncements(ctx: Context) {
        val app = ctx.applicationContext
        announceGen++
        summarizingAnnouncement = false
        summarizingNoticeId = null
        pendingAnnouncements.clear()
        if (held.isEmpty()) ExternalAudio.stopWatching(app)
        keepAwake(app)
    }

    /**
     * 세션이 다시 작업 중(`working`)으로 돌아가거나 종료·확인 해제됐을 때,
     * 아직 읽지 않은 해당 세션의 보류 알림과 진행 중인 요약을 즉시 폐기한다.
     */
    fun invalidateAnnouncements(ctx: Context, sessionIds: Set<String>) {
        if (sessionIds.isEmpty()) return
        val app = ctx.applicationContext
        val dropped = pendingAnnouncements.removeByIds(sessionIds)
        if (dropped > 0) {
            Diagnostics.log(app, "· 보류 보고 알림 폐기 (${dropped}건, ${sessionIds.joinToString(",")}, 남은 큐 ${pendingAnnouncements.size}건)")
        }
        val activeId = summarizingNoticeId
        if (summarizingAnnouncement && activeId != null && activeId in sessionIds) {
            announceGen++
            summarizingAnnouncement = false
            summarizingNoticeId = null
            Diagnostics.log(app, "· 진행 중 보고 요약 취소 ($activeId: 세션 작업 재개/종료)")
            drainAnnouncements(app)
            return
        }
        if (dropped > 0) {
            if (held.isEmpty() && pendingAnnouncements.isEmpty && !summarizingAnnouncement) {
                ExternalAudio.stopWatching(app)
            }
            keepAwake(app)
        }
    }

    /** 현재 Watch 라이브 세션 스냅샷을 기준으로 [notice] 가 이미 묵은 알림인지 확인한다. 유효하면 null. */
    private fun staleAnnouncementReason(notice: Notice): String? {
        if (notice.id.isBlank()) return null
        val state = Watch.liveSessionState()
        val liveSessions = state.sessions
        val liveKnown = state.running && state.connected && liveSessions != null
        val liveSession = liveSessions?.firstOrNull { it.id == notice.id }
        return TurnPolicy.staleAnnouncementReason(
            kind = notice.kind,
            liveStatus = liveSession?.status,
            sessionPresent = liveSession != null,
            liveStateKnown = liveKnown,
        )
    }

    /** 보고 모드 단일 문구 알림(호환용). */
    fun announce(ctx: Context, text: String) {
        val app = ctx.applicationContext
        announced = text
        announcedAt = SystemClock.elapsedRealtime()
        // 무엇을 알렸는지는 적지 않는다(다른 세션의 이름이 들어 있다). 어느 세션인지는 Watch 가 id 로 적는다.
        Diagnostics.log(app, "· announce ${text.length} chars")
        deliver(app, text, Watch.silent(app))
    }

    private fun shouldDeferAnnouncement(): Boolean = TurnPolicy.shouldDeferAnnouncement(
        listening = Listener.listening,
        ackPending = ackPending,
        userTurn = mine,
        awaiting = awaiting,
        followUpPending = followUpPending,
        speakerBusy = Speaker.busy,
    )

    /** 대화·이어 듣기·말하기·외부 오디오 점유가 모두 끝난 유휴 상태일 때 대기 중인 보고 알림을 큐에서 한 건 꺼내(필요 시 요약 후) 읽는다. */
    private fun drainAnnouncements(app: Context) {
        if (summarizingAnnouncement || pendingAnnouncements.isEmpty) {
            keepAwake(app)
            return
        }
        if (hushed) {
            Diagnostics.log(app, "· 말을 끊어 밀린 보고 ${pendingAnnouncements.size}건은 다음 차례에 읽음")
            keepAwake(app)
            return
        }
        if (shouldDeferAnnouncement()) {
            keepAwake(app)
            return
        }
        val silent = Watch.silent(app)
        if (!silent) {
            ExternalAudio.busyReason(app)?.let { reason ->
                val sinceListenEnd = if (Listener.lastEndedAt > 0L) SystemClock.elapsedRealtime() - Listener.lastEndedAt else -1L
                if (ExternalAudioPolicy.isWithinPostListenGrace(sinceListenEnd, POST_LISTEN_AUDIO_GRACE_MS)) {
                    if (!postListenDrainScheduled) {
                        postListenDrainScheduled = true
                        val delay = (POST_LISTEN_AUDIO_GRACE_MS - sinceListenEnd).coerceAtLeast(50L)
                        main.postDelayed({
                            postListenDrainScheduled = false
                            drainAnnouncements(app)
                        }, delay)
                    }
                    keepAwake(app)
                    return
                }
                Diagnostics.log(app, "· 보고 알림 보류 (외부 오디오: $reason, 큐 ${pendingAnnouncements.size}건)")
                ExternalAudio.watchUntilClear(app) { flushExternalDeferred(app) }
                keepAwake(app)
                return
            }
        }
        var next: Notice? = null
        while (true) {
            val candidate = pendingAnnouncements.poll() ?: break
            val staleReason = staleAnnouncementReason(candidate)
            if (staleReason != null) {
                Diagnostics.log(app, "· 보고 알림 폐기 (${candidate.id}: $staleReason, 남은 큐 ${pendingAnnouncements.size}건)")
                continue
            }
            next = candidate
            break
        }
        if (next == null) {
            if (held.isEmpty() && pendingAnnouncements.isEmpty) ExternalAudio.stopWatching(app)
            keepAwake(app)
            return
        }
        val rawDetail = next.detail
        val isBlocked = next.kind == Notice.Kind.BLOCKED
        val needSummary = !next.jarvis &&
            !silent &&
            (isBlocked || Watch.summary(app)) &&
            !rawDetail.isNullOrBlank() &&
            next.summary == null
        if (needSummary) {
            val direct = NoticeSummary.shortDirectSummary(rawDetail!!, isBlocked = isBlocked)
            if (direct != null) {
                speakAnnouncement(app, next.copy(summary = direct), silent = false)
                return
            }
            if (isBlocked && !Watch.summary(app)) {
                val excerpt = NoticeSummary.fallbackBlockedExcerpt(rawDetail).orEmpty()
                speakAnnouncement(app, next.copy(summary = excerpt), silent = false)
                return
            }
            val gen = ++announceGen
            summarizingAnnouncement = true
            summarizingNoticeId = next.id.ifBlank { null }
            keepAwake(app)
            val startedAt = SystemClock.elapsedRealtime()
            thread(name = "jarvis-watch-summary") {
                val result = runCatching {
                    NoticeSummary.summarize(rawDetail, GeminiVoice.availableCredentials(app), isBlocked = isBlocked)
                }.getOrElse {
                    val fb = if (isBlocked) NoticeSummary.fallbackBlockedExcerpt(rawDetail) else NoticeSummary.fallbackExcerpt(rawDetail)
                    NoticeSummary.Result(fb, NoticeSummary.Source.FALLBACK, note = it.javaClass.simpleName)
                }
                val elapsedMs = SystemClock.elapsedRealtime() - startedAt
                main.post {
                    if (gen != announceGen) {
                        keepAwake(app)
                        return@post
                    }
                    summarizingAnnouncement = false
                    summarizingNoticeId = null
                    val staleAfterSummary = staleAnnouncementReason(next)
                    if (staleAfterSummary != null) {
                        Diagnostics.log(app, "· 요약 완료됐으나 묵은 알림 폐기 (${next.id}: $staleAfterSummary, 남은 큐 ${pendingAnnouncements.size}건)")
                        drainAnnouncements(app)
                        return@post
                    }
                    val len = result.text?.length ?: 0
                    val tag = when (result.source) {
                        NoticeSummary.Source.GEMINI -> "Gemini ${result.model ?: ""}, ${len}자, ${elapsedMs} ms${result.note?.let { " ($it)" }.orEmpty()}"
                        NoticeSummary.Source.DIRECT -> "직접 사용, ${len}자"
                        NoticeSummary.Source.FALLBACK -> "온디바이스 발췌, ${len}자, ${elapsedMs} ms${result.note?.let { " ($it)" }.orEmpty()}"
                    }
                    Diagnostics.log(app, "· 보고 요약 ${next.id.ifBlank { "-" }} ($tag)")
                    // 빈 문자열("")은 요약 없음 확정 표시 — 재큐잉 시 다시 API 를 부르지 않게 한다.
                    val prepared = next.copy(summary = result.text.orEmpty())
                    val nowSilent = Watch.silent(app)
                    val extReason = if (nowSilent) null else ExternalAudio.busyReason(app)
                    if (shouldDeferAnnouncement() || extReason != null) {
                        pendingAnnouncements.enqueue(prepared)
                        val why = extReason?.let { "외부 오디오: $it" } ?: "사용자 차례"
                        Diagnostics.log(app, "· 요약 완료됐으나 $why 라 다시 보류 (큐 ${pendingAnnouncements.size}건)")
                        if (extReason != null) ExternalAudio.watchUntilClear(app) { flushExternalDeferred(app) }
                        keepAwake(app)
                        return@post
                    }
                    speakAnnouncement(app, prepared, silent = nowSilent)
                }
            }
            return
        }
        speakAnnouncement(app, next, silent)
    }

    /**
     * HUD 하단 세션 목록에서 사용자가 특정 세션을 직접 터치했을 때 마지막 응답(또는 확인 대기 질문)을 읽어 준다.
     * - 전송 중(`SENDING`)이면 무시한다.
     * - 말하기·듣기·전송 대기 중이면 기존 동작을 취소하고 새로 터치한 세션으로 즉시 교체한다.
     * - `BLOCKED`(또는 `waitingFor` 존재)이거나 원문 `lastReply`가 질문형이면 낭독 뒤 이어 듣기를 연다.
     */
    fun readSession(ctx: Context, session: HudSession) {
        val app = ctx.applicationContext
        if (mine == Mine.SENDING) {
            Diagnostics.log(app, "· 보내는 중 — 세션 읽기 무시 (${session.id})")
            return
        }
        followUpGen++
        setFollowUpPending(false)
        followUpPendingHandsFree = false
        followUpPendingAnnouncementQuestion = false
        ackGen++
        ackPending = false
        cancelling = false
        autoListening = false
        autoListeningFromAnnouncement = false
        handsFreeTurn = false
        if (mine == Mine.CONFIRMING) {
            confirming++
            mine = Mine.NONE
        }
        if (Listener.listening) Listener.cancel(app)
        if (Speaker.busy) Speaker.stop()
        val gen = ++readSessionGen
        summarizingSessionRead = false
        val isBlocked = session.status == HudSession.Status.BLOCKED || !session.waitingFor.isNullOrBlank()
        val rawDetail = if (isBlocked) session.waitingFor?.trim()?.ifBlank { null } else session.lastReply?.trim()?.ifBlank { null }
        val kind = if (isBlocked) Notice.Kind.BLOCKED else Notice.Kind.DONE
        Diagnostics.log(app, "▶ 세션 터치 읽기: ${session.id.ifBlank { session.name }} (${session.status})")
        if (rawDetail == null) {
            val text = Announcer.sessionReadPhrase(session)
            if (isBlocked) {
                speakTappedSession(app, text, kind = Notice.Kind.BLOCKED, rawDetail = null)
            } else {
                say(app, text, silent = false, lead = null, followUp = false, allowDuplicate = true)
                keepAwake(app)
            }
            return
        }
        val direct = NoticeSummary.shortDirectSummary(rawDetail, isBlocked = isBlocked)
        if (direct != null) {
            val text = Announcer.sessionReadPhrase(session, direct)
            speakTappedSession(app, text, kind = kind, rawDetail = rawDetail)
            return
        }
        summarizingSessionRead = true
        keepAwake(app)
        val startedAt = SystemClock.elapsedRealtime()
        thread(name = "jarvis-session-read-summary") {
            val result = runCatching {
                NoticeSummary.summarize(rawDetail, GeminiVoice.availableCredentials(app), isBlocked = isBlocked)
            }.getOrElse {
                val fb = if (isBlocked) NoticeSummary.fallbackBlockedExcerpt(rawDetail) else NoticeSummary.fallbackExcerpt(rawDetail)
                NoticeSummary.Result(fb, NoticeSummary.Source.FALLBACK, note = it.javaClass.simpleName)
            }
            val elapsedMs = SystemClock.elapsedRealtime() - startedAt
            main.post {
                if (gen != readSessionGen) {
                    keepAwake(app)
                    return@post
                }
                summarizingSessionRead = false
                if (mine != Mine.NONE || Listener.listening || ackPending) {
                    keepAwake(app)
                    return@post
                }
                val len = result.text?.length ?: 0
                val tag = when (result.source) {
                    NoticeSummary.Source.GEMINI -> "Gemini ${result.model ?: ""}, ${len}자, ${elapsedMs} ms${result.note?.let { " ($it)" }.orEmpty()}"
                    NoticeSummary.Source.DIRECT -> "직접 사용, ${len}자"
                    NoticeSummary.Source.FALLBACK -> "온디바이스 발췌, ${len}자, ${elapsedMs} ms${result.note?.let { " ($it)" }.orEmpty()}"
                }
                Diagnostics.log(app, "· 세션 터치 요약 ${session.id.ifBlank { "-" }} ($tag)")
                val text = Announcer.sessionReadPhrase(session, result.text)
                speakTappedSession(app, text, kind = kind, rawDetail = rawDetail)
            }
        }
    }

    private fun speakTappedSession(app: Context, text: String, kind: Notice.Kind, rawDetail: String?) {
        if (text.isBlank()) return
        announced = text
        announcedAt = SystemClock.elapsedRealtime()
        val candidateFollowUp = TurnPolicy.shouldFollowUpAnnouncement(
            optionEnabled = Watch.followUpOnQuestion(app),
            silent = false,
            kind = kind,
            spokenText = text,
            rawDetail = rawDetail,
        )
        say(
            app,
            text,
            silent = false,
            lead = null,
            followUp = candidateFollowUp,
            handsFree = candidateFollowUp,
            fromAnnouncement = true,
            isQuestion = candidateFollowUp,
            allowDuplicate = true,
        )
        keepAwake(app)
    }

    private fun speakAnnouncement(app: Context, next: Notice, silent: Boolean) {
        staleAnnouncementReason(next)?.let { staleReason ->
            Diagnostics.log(app, "· 보고 알림 폐기 (${next.id}: $staleReason, 남은 큐 ${pendingAnnouncements.size}건)")
            drainAnnouncements(app)
            return
        }
        val text = Announcer.phrase(listOf(next))
        if (text.isBlank()) {
            drainAnnouncements(app)
            return
        }
        val now = SystemClock.elapsedRealtime()
        val prevAnnounced = announced
        val prevAnnouncedAt = announcedAt
        announced = text
        announcedAt = now
        Diagnostics.log(app, "· announce ${next.id.ifBlank { "-" }} (${text.length} chars, 남은 큐 ${pendingAnnouncements.size}건)")
        if (silent) {
            Hud.said(text)
            Diagnostics.log(app, "· (소리 없이) ${text.length} chars")
            drainAnnouncements(app)
        } else {
            val candidateFollowUp = TurnPolicy.shouldFollowUpAnnouncement(
                optionEnabled = Watch.followUpOnQuestion(app),
                silent = false,
                kind = next.kind,
                spokenText = text,
                rawDetail = next.detail,
            )
            val handsFree = prepareAnnouncementFollowUpHandsFree(app, candidateFollowUp)
            say(
                app,
                text,
                silent = false,
                lead = null,
                followUp = candidateFollowUp,
                handsFree = handsFree,
                fromAnnouncement = true,
                isQuestion = candidateFollowUp,
                deferOnFocusBusy = true,
                onFocusDeferred = { delayedReq ->
                    // 아직 읽지 않고 큐에 되돌리므로 직전 보고 맥락을 복원한다.
                    announced = prevAnnounced
                    announcedAt = prevAnnouncedAt
                    val staleOnDefer = staleAnnouncementReason(next)
                    if (staleOnDefer != null) {
                        Diagnostics.log(app, "· 보류 직전 묵은 보고 알림 폐기 (${next.id}: $staleOnDefer, 남은 큐 ${pendingAnnouncements.size}건)")
                        keepAwake(app)
                        return@say
                    }
                    pendingAnnouncements.enqueue(next)
                    val tag = when {
                        delayedReq != null -> "오디오 포커스 지연"
                        else -> ExternalAudio.busyReason(app)?.let { "외부 오디오: $it" } ?: "오디오 포커스 거절"
                    }
                    Diagnostics.log(app, "· 보고 알림 보류 ($tag, 큐 ${pendingAnnouncements.size}건)")
                    ExternalAudio.watchUntilClear(app, delayedReq) { flushExternalDeferred(app) }
                    keepAwake(app)
                },
            )
        }
        keepAwake(app)
    }

    /** 외부 오디오 점유(통화·타 앱 마이크·독점 포커스)가 풀린 뒤 보류해 둔 답과 보고 알림을 차례대로 재생한다. */
    private fun flushExternalDeferred(app: Context) {
        if (!Listener.listening && mine == Mine.NONE && !ackPending && !followUpPending) {
            flushHeld(app)
        }
        drainAnnouncements(app)
        keepAwake(app)
    }

    private fun flushHeld(app: Context) {
        if (held.isEmpty()) return
        val nonSilent = held.any { !it.silent }
        if (nonSilent) {
            ExternalAudio.busyReason(app)?.let { reason ->
                Diagnostics.log(app, "· 붙잡아 둔 답 ${held.size}건 계속 보류 (외부 오디오: $reason)")
                ExternalAudio.watchUntilClear(app) { flushExternalDeferred(app) }
                return
            }
        }
        val waiting = held.toList()
        held.clear()
        Diagnostics.log(app, "· 붙잡아 둔 답 ${waiting.size}개를 읽음")
        waiting.forEach { line ->
            say(
                app,
                line.text,
                line.silent,
                line.lead,
                line.followUp,
                line.handsFree,
                line.closing,
                line.fromAnnouncement,
                line.isQuestion,
                deferOnFocusBusy = !line.silent && line.lead != Earcon.ERROR,
                onFocusDeferred = { delayedReq ->
                    held += line
                    val tag = when {
                        delayedReq != null -> "오디오 포커스 지연"
                        else -> ExternalAudio.busyReason(app)?.let { "외부 오디오: $it" } ?: "오디오 포커스 거절"
                    }
                    Diagnostics.log(app, "· 답 보류 ($tag, 대기 ${held.size}건)")
                    ExternalAudio.watchUntilClear(app, delayedReq) { flushExternalDeferred(app) }
                    keepAwake(app)
                },
            )
        }
    }

    /**
     * 보고 모드: 자비스 세션의 턴이 끝났다. 폰이 보낸 말의 답은 그 턴이 읽으므로([awaiting]) 여기서는 읽지 않는다 —
     * 세션이 스스로 한 말(백그라운드 작업이 끝나 덧붙인 말, PC 에서 시킨 일의 답)만 읽는다.
     */
    fun jarvisSpoke(ctx: Context, reply: String) {
        val app = ctx.applicationContext
        val parsed = Speakable.parse(reply)
        val text = parsed.text
        val justStopped = stoppedAt > 0 && SystemClock.elapsedRealtime() - stoppedAt < STOP_QUIET_MS
        val skip = when {
            awaiting > 0 || mine == Mine.SENDING -> "its turn will read it"
            justStopped -> "just stopped"
            text.isBlank() -> "nothing to read"
            // 폰이 보낸 말의 턴이 방금 읽었거나 읽으려고 붙잡아 둔 글이다. 한참 뒤에 같은 말을 또 한 것은 새 말이다.
            (text == lastSaid && SystemClock.elapsedRealtime() - lastSaidAt < SAME_REPLY_MS) || held.any { it.text == text } -> "already read"
            else -> null
        }
        Diagnostics.log(app, "· jarvis finished on its own: ${skip?.let { "skipped ($it)" } ?: "reading ${text.length} chars"}")
        if (skip == null) {
            val silent = Watch.silent(app)
            val askFollowUp = !silent &&
                !parsed.closing &&
                Watch.followUpOnQuestion(app) &&
                TurnPolicy.extractTrailingQuestion(reply) != null
            deliver(
                app,
                text,
                silent = silent,
                followUp = askFollowUp,
                handsFree = prepareAnnouncementFollowUpHandsFree(app, askFollowUp),
                closing = parsed.closing,
                fromAnnouncement = askFollowUp,
                isQuestion = askFollowUp,
            )
        }
    }

    /** 시험용: 들은 것으로 치고 [text] 를 같은 흐름에 넣는다. */
    fun inject(ctx: Context, text: String, quiet: Boolean) {
        val app = ctx.applicationContext
        // 알림의 "끄기"를 누르는 것은 차례가 아니다: 표시를 걸면 내릴 자리가 없다.
        if (text == PRESS_WATCH_OFF) return Watch.pressOff(app)
        followUpGen++
        setFollowUpPending(false)
        followUpPendingHandsFree = false
        followUpPendingAnnouncementQuestion = false
        autoListening = false
        autoListeningFromAnnouncement = false
        handsFreeTurn = false
        Diagnostics.quiet = quiet
        Diagnostics.log(app, "▶ injected ${text.length} chars (quiet=$quiet)")
        Speaker.stop()
        heard(app, text)
    }

    /** "멈춰": 기다리지 않고 바로 세션이 하던 일을 끊는다. 잘못 들어 끊겨도 다시 시키면 되지만, 늦게 끊기면 되돌릴 수 없다. */
    private fun stop(app: Context, link: Link) {
        val quiet = Diagnostics.quiet
        mine = Mine.SENDING
        keepAwake(app)
        thread(name = "jarvis-stop") {
            val target = AgentWorld.targetSession(app)
            val result = try {
                val agents = AgentWorld.snapshot(link).getJSONArray("agents")
                when (val pick = Turn.pick((0 until agents.length()).map(agents::getJSONObject), target)) {
                    is Turn.Pick.Found -> {
                        AgentWorld.stop(link, pick.agent.getString("id"))
                        Result("OK stopped", "멈췄습니다.")
                    }
                    is Turn.Pick.None -> Result("FAIL no session named $target", noSession(target))
                    is Turn.Pick.Many -> Result("FAIL ${pick.count} sessions named $target", "${many(target, pick.count)} 멈추지 않았습니다.")
                }
            } catch (e: AgentWorldError) {
                Result("FAIL ${e.status} ${e.code ?: ""}".trim(), e.say)
            } catch (e: Exception) {
                Result("FAIL ${e.javaClass.simpleName}: ${e.message}", UNREACHABLE)
            }
            main.post {
                Diagnostics.log(app, "■ stop ${result.log}")
                if (result.log.startsWith("OK")) {
                    stops++
                    stoppedAt = SystemClock.elapsedRealtime()
                } else Hud.alert()
                release(app)
                result.say?.let { say(app, it, silent = quiet, lead = if (result.log.startsWith("OK")) null else Earcon.ERROR) }
            }
        }
    }

    private fun send(app: Context, link: Link, text: String) {
        mine = Mine.SENDING
        val quiet = Diagnostics.quiet
        val handsFree = handsFreeTurn
        handsFreeTurn = false
        val turn = ++turns
        val stopsAtSend = stops
        // 화면에 보인 것은 들은 말뿐이다. 세션에는 "방금 그거"가 무엇인지 알 수 있게 한 줄을 덧붙여 보낸다.
        val wire = if (announcedAt > 0 && startedAtNow() - announcedAt < ANNOUNCED_CONTEXT_MS) {
            announcedAt = 0
            "$text\n\n(참고: 폰의 보고 기능이 방금 사용자에게 이렇게 알렸음 — \"$announced\")"
        } else text
        val startedAt = SystemClock.elapsedRealtime()
        val sendFinished = AtomicBoolean(false)
        val slowCue = Runnable {
            val shouldSpeak = TurnPolicy.shouldSpeakSlowSend(
                sending = mine == Mine.SENDING,
                sent = sendFinished.get(),
                stopped = stops != stopsAtSend,
                quiet = quiet,
            )
            if (shouldSpeak) {
                Diagnostics.log(app, "· turn $turn 전송 지연 안내 (${SENDING_SLOW_CUE_MS / 1000}초 경과)")
                Speaker.say(app, SENDING_SLOW_TEXT, transient = true)
            }
        }
        main.postDelayed(slowCue, SENDING_SLOW_CUE_MS)
        thread(name = "jarvis-turn-$turn") {
            var sent = false
            val target = AgentWorld.targetSession(app)
            val result = try {
                val agents = AgentWorld.snapshot(link).getJSONArray("agents")
                when (val pick = Turn.pick((0 until agents.length()).map(agents::getJSONObject), target)) {
                    is Turn.Pick.None -> Result("FAIL no session named $target", noSession(target))
                    is Turn.Pick.Many -> Result("FAIL ${pick.count} sessions named $target", "${many(target, pick.count)} 보내지 않았습니다.")
                    is Turn.Pick.Found -> {
                        val session = SessionView.from(pick.agent)
                        val outbound = if (pick.agent.optBoolean("twin", false)) {
                            Turn.formatTwinPrompt(wire, AgentWorld.twinEffort(app))
                        } else {
                            wire
                        }
                        AgentWorld.prompt(link, session.id, outbound)
                        sent = true
                        sendFinished.set(true)
                        val sentMs = SystemClock.elapsedRealtime() - startedAt
                        main.post {
                            main.removeCallbacks(slowCue)
                            awaiting++
                            open += turn
                            if (!quiet && sendAck(app)) {
                                // 캐시된 짧은 확인 말을 비차단으로 재생: 백그라운드 await() 는 이미 동시에 답을 기다린다.
                                Speaker.say(app, SENT_ACK_TEXT, transient = true)
                            } else {
                                Speaker.earcon(app, Earcon.SENT, quiet)
                            }
                            Diagnostics.log(app, "· turn $turn sent in $sentMs ms")
                            release(app)
                            main.postDelayed({ thinking(app, turn, quiet) }, THINKING_CUE_MS)
                        }
                        await(app, link, session.id, target, Baseline.from(outbound, session), startedAt)
                    }
                }
            } catch (e: AgentWorldError) {
                Result("FAIL ${e.status} ${e.code ?: ""}".trim(), e.say)
            } catch (e: SocketTimeoutException) {
                Result("FAIL SocketTimeoutException: ${e.message}", TurnPolicy.sendFailureMessage(timeout = true, ioFailure = true))
            } catch (e: IOException) {
                Result("FAIL ${e.javaClass.simpleName}: ${e.message}", TurnPolicy.sendFailureMessage(timeout = false, ioFailure = true))
            } catch (e: Exception) {
                Result("FAIL ${e.javaClass.simpleName}: ${e.message}", TurnPolicy.sendFailureMessage(timeout = false, ioFailure = false))
            } finally {
                sendFinished.set(true)
                main.removeCallbacks(slowCue)
            }
            val wasSent = sent
            main.post {
                val stopped = stops != stopsAtSend
                Diagnostics.log(app, "■ turn $turn ${result.log}${if (stopped) " — 멈춘 턴이라 읽지 않음" else ""}")
                if (wasSent) awaiting-- else release(app)
                open -= turn
                val failed = !result.log.startsWith("OK") && !result.log.startsWith("MERGED")
                if (!stopped && failed) Hud.alert()
                if (!stopped) {
                    val replyText = result.say
                    if (replyText != null) {
                        deliver(
                            app,
                            replyText,
                            silent = quiet,
                            lead = if (failed) Earcon.ERROR else null,
                            followUp = !failed,
                            handsFree = handsFree,
                            closing = result.closing,
                            isQuestion = result.isQuestion,
                        )
                    } else if (result.closing) {
                        Diagnostics.log(app, "· 이어 듣기 건너뜀 (closing marker)")
                    }
                }
                drainAnnouncements(app)
                keepAwake(app)
            }
        }
    }

    private fun startedAtNow() = SystemClock.elapsedRealtime()

    /** 보낸 턴의 답이 아직 없으면 "생각 중" 소리를 한 번. 사용자가 말하는 중이거나 다른 말을 읽는 중이면 내지 않는다. */
    private fun thinking(app: Context, turn: Int, quiet: Boolean) {
        if (turn !in open || Listener.listening || mine != Mine.NONE || Speaker.busy) return
        Speaker.earcon(app, Earcon.THINKING, quiet)
    }

    private const val UNREACHABLE = "PC에 닿지 못했습니다."
    private fun sessionLabel(target: String) = if (target == Turn.NAME) "자비스" else target
    private fun noSession(target: String) = "PC에서 ${sessionLabel(target)} 세션을 찾지 못했습니다."
    private fun many(target: String, n: Int) = "${sessionLabel(target)}라는 이름의 세션이 ${n}개라 어느 쪽인지 알 수 없어"

    /** 로그에 남길 말과 소리로 할 말. 할 말이 없는 끝도 있다(뒤에 보낸 말에 합쳐진 턴). */
    private class Result(val log: String, val say: String?, val closing: Boolean = false, val isQuestion: Boolean = false)

    private fun await(app: Context, link: Link, paneId: String, target: String, base: Baseline, startedAt: Long): Result {
        val deadline = startedAt + WAIT_LIMIT_MS
        val follower = Follower(base, paneId, SETTLE_MS)
        var outcome: Outcome? = null
        var drops = 0
        var longestGap = 0L
        while (outcome == null && SystemClock.elapsedRealtime() < deadline) {
            try {
                follower.reconnected()
                var lastAt = SystemClock.elapsedRealtime()
                AgentWorld.events(link) { kind, frame ->
                    val now = SystemClock.elapsedRealtime()
                    longestGap = maxOf(longestGap, now - lastAt)
                    lastAt = now
                    outcome = follower.feed(kind, frame, now)
                    outcome == null && now < deadline
                }
            } catch (e: IOException) {
                // 못 받는 사유(열쇠, 거절)는 다시 붙어도 그대로다.
                if (e is AgentWorldError) throw e
                drops++
                Diagnostics.log(app, "· stream dropped ($drops): ${e.javaClass.simpleName} ${e.message}")
                if (drops >= MAX_DROPS) return Result("FAIL stream dropped $drops times", "PC와의 연결이 계속 끊깁니다.")
                Thread.sleep(2_000)
            }
        }
        val stats = "${(SystemClock.elapsedRealtime() - startedAt) / 1000}s, ${follower.frames} frames, $drops drops, longest gap ${longestGap / 1000}s"
        return when (val o = outcome) {
            is Outcome.Reply -> {
                val parsed = Speakable.parse(o.text)
                val closingTag = if (parsed.closing) ", closing" else ""
                val isQuestion = TurnPolicy.extractTrailingQuestion(o.text) != null
                Result(
                    log = "OK reply ${parsed.text.length} chars ($stats$closingTag): ${parsed.text.take(80)}",
                    say = parsed.text.ifBlank { null },
                    closing = parsed.closing,
                    isQuestion = isQuestion,
                )
            }
            is Outcome.NeedsInput -> Result(
                "BLOCKED ($stats)",
                "PC의 ${sessionLabel(target)} 세션이 확인을 기다립니다. ${Speakable.clean(o.what.orEmpty(), 200)} 이건 PC에서 답해 주셔야 합니다.",
            )
            Outcome.NoText -> Result("OK no text ($stats)", "끝냈습니다. 따로 드릴 말씀은 없습니다.")
            Outcome.Gone -> Result("FAIL session gone ($stats)", "PC의 ${sessionLabel(target)} 세션이 닫혔습니다.")
            // 답은 뒤에 보낸 말의 턴이 들고 온다.
            Outcome.Superseded -> Result("MERGED into a later prompt ($stats)", null)
            else -> Result("TIMEOUT ($stats)", "${WAIT_LIMIT_MS / 60_000}분이 지났지만 아직 작업 중입니다.")
        }
    }

    /** 사용자의 차례가 끝났다(보냈든, 못 보냈든, 아무 말도 안 했든): 그동안 붙잡아 둔 답을 읽는다. */
    private fun release(app: Context) {
        mine = Mine.NONE
        if (Diagnostics.quiet) {
            Diagnostics.quiet = false
            Diagnostics.log(app, "· 소리 없는 시험 차례 끝")
        }
        flushHeld(app)
        drainAnnouncements(app)
        keepAwake(app)
    }

    private fun deliver(
        app: Context,
        text: String,
        silent: Boolean = false,
        lead: Earcon? = null,
        followUp: Boolean = false,
        handsFree: Boolean = false,
        closing: Boolean = false,
        fromAnnouncement: Boolean = false,
        isQuestion: Boolean = false,
    ) {
        val line = Line(text, silent, lead, followUp, handsFree, closing, fromAnnouncement, isQuestion)
        if (Listener.listening || mine != Mine.NONE || ackPending || followUpPending) {
            held += line
            Diagnostics.log(app, "· 사용자 차례라 답을 붙잡아 둠 (${if (Listener.listening) "듣는 중" else if (ackPending) "호출 응답" else if (followUpPending) "이어 듣기 대기" else mine.name})")
            return
        }
        val extReason = if (!silent && lead != Earcon.ERROR) ExternalAudio.busyReason(app) else null
        if (extReason != null) {
            held += line
            Diagnostics.log(app, "· 답 보류 (외부 오디오: $extReason, 대기 ${held.size}건)")
            ExternalAudio.watchUntilClear(app) { flushExternalDeferred(app) }
            keepAwake(app)
            return
        }
        say(
            app,
            text,
            silent,
            lead,
            followUp,
            handsFree,
            closing,
            fromAnnouncement,
            isQuestion,
            deferOnFocusBusy = !silent && lead != Earcon.ERROR,
            onFocusDeferred = { delayedReq ->
                held += line
                val tag = when {
                    delayedReq != null -> "오디오 포커스 지연"
                    else -> ExternalAudio.busyReason(app)?.let { "외부 오디오: $it" } ?: "오디오 포커스 거절"
                }
                Diagnostics.log(app, "· 답 보류 ($tag, 대기 ${held.size}건)")
                ExternalAudio.watchUntilClear(app, delayedReq) { flushExternalDeferred(app) }
                keepAwake(app)
            },
        )
    }

    private fun say(
        app: Context,
        text: String,
        silent: Boolean = false,
        lead: Earcon? = null,
        followUp: Boolean = false,
        handsFree: Boolean = false,
        closing: Boolean = false,
        fromAnnouncement: Boolean = false,
        isQuestion: Boolean = false,
        deferOnFocusBusy: Boolean = false,
        onFocusDeferred: ((android.media.AudioFocusRequest?) -> Unit)? = null,
        allowDuplicate: Boolean = false,
    ) {
        val now = SystemClock.elapsedRealtime()
        val isError = lead == Earcon.ERROR
        if (!allowDuplicate && !closing && TurnPolicy.shouldSuppressDuplicate(text, lastSaid, now - lastSaidAt, SAME_REPLY_MS, isError)) {
            drainAnnouncements(app)
            return
        }
        if (!isError) {
            lastSaid = text
            lastSaidAt = now
        }
        if (silent) {
            Hud.said(text)
            Diagnostics.log(app, "· (소리 없이) ${text.length} chars")
            drainAnnouncements(app)
        } else {
            val gen = followUpGen
            Speaker.say(
                app,
                text,
                lead,
                deferOnFocusBusy = deferOnFocusBusy,
                onDeferred = { delayedReq ->
                    // 재생하지 않고 보류됐으므로 직후 재개 시 중복 억제(10초)에 걸리지 않게 되돌린다.
                    if (lastSaid == text) {
                        lastSaid = ""
                        lastSaidAt = 0L
                    }
                    onFocusDeferred?.invoke(delayedReq)
                },
            ) { completed ->
                if (!followUp) {
                    if (completed) drainAnnouncements(app)
                    return@say
                }
                if (fromAnnouncement) {
                    if (!completed) return@say
                    if (!Watch.followUpOnQuestion(app)) {
                        drainAnnouncements(app)
                        return@say
                    }
                }
                if (gen != followUpGen) {
                    Diagnostics.log(app, "· 이어 듣기 건너뜀 (다른 호출로 취소됨)")
                    drainAnnouncements(app)
                    return@say
                }
                scheduleFollowUp(app, completed, handsFree, closing, fromAnnouncement, isQuestion)
            }
        }
    }

    /** 답이나 질문형 보고를 다 말한 뒤 잠깐 쉬고 이어서 듣는다(스피커 잔향과 화면 이탈을 거른다). */
    private fun scheduleFollowUp(
        app: Context,
        completed: Boolean,
        handsFree: Boolean,
        closing: Boolean = false,
        fromAnnouncement: Boolean = false,
        isQuestion: Boolean = false,
    ) {
        val effectiveHandsFree = TurnPolicy.resolveFollowUpHandsFree(
            initialHandsFree = handsFree,
            fromAnnouncement = fromAnnouncement,
            isQuestion = isQuestion,
            bluetoothAudioConnected = bluetoothAudioConnected(app),
            screenInteractiveUnlocked = screenInteractiveUnlocked(app),
        )
        followUpBlockReason(app, completed, effectiveHandsFree, closing, fromAnnouncement, isQuestion)?.let { reason ->
            Diagnostics.log(app, "· 이어 듣기 건너뜀 ($reason)")
            drainAnnouncements(app)
            return
        }
        val gen = ++followUpGen
        setFollowUpPending(true)
        followUpPendingHandsFree = effectiveHandsFree
        followUpPendingAnnouncementQuestion = fromAnnouncement && isQuestion
        keepAwake(app)
        main.postDelayed({
            val promotedHandsFree = followUpPendingHandsFree
            followUpPendingHandsFree = false
            followUpPendingAnnouncementQuestion = false
            if (gen != followUpGen) {
                setFollowUpPending(false)
                Diagnostics.log(app, "· 이어 듣기 건너뜀 (대기 중 취소됨)")
                drainAnnouncements(app)
                keepAwake(app)
                return@postDelayed
            }
            val finalHandsFree = TurnPolicy.resolveFollowUpHandsFree(
                initialHandsFree = effectiveHandsFree || promotedHandsFree,
                fromAnnouncement = fromAnnouncement,
                isQuestion = isQuestion,
                bluetoothAudioConnected = bluetoothAudioConnected(app),
                screenInteractiveUnlocked = screenInteractiveUnlocked(app),
            )
            followUpBlockReason(app, completed = true, handsFree = finalHandsFree, closing = closing, fromAnnouncement = fromAnnouncement, isQuestion = isQuestion)?.let { reason ->
                setFollowUpPending(false)
                Diagnostics.log(app, "· 이어 듣기 건너뜀 ($reason)")
                drainAnnouncements(app)
                keepAwake(app)
                return@postDelayed
            }
            // Listener.toggle 이 동기적으로 Hud.listening(true) 을 켠 뒤에 Hud 의 followUpPending 을 내려
            // 전환 순간에 FLAG_KEEP_SCREEN_ON 이 잠깐 풀리지 않게 한다(내부 상태는 먼저 내려 보고 보류 판정을 정확히 유지).
            setFollowUpPending(false, syncHud = false)
            autoListening = true
            autoListeningFromAnnouncement = fromAnnouncement
            handsFreeTurn = if (fromAnnouncement) {
                bluetoothAudioConnected(app) || !screenInteractiveUnlocked(app)
            } else {
                finalHandsFree
            }
            val prefix = if (fromAnnouncement) "보고 끝" else "답 끝"
            Diagnostics.log(app, if (finalHandsFree) "· $prefix — 핸즈프리 이어서 듣기" else "· $prefix — 이어서 듣기")
            try {
                Listener.toggle(app, "follow-up")
            } finally {
                Hud.followUpPending(false)
            }
            keepAwake(app)
        }, FOLLOW_UP_DELAY_MS)
    }

    private fun followUpBlockReason(
        app: Context,
        completed: Boolean,
        handsFree: Boolean,
        closing: Boolean = false,
        fromAnnouncement: Boolean = false,
        isQuestion: Boolean = false,
    ): String? = TurnPolicy.followUpBlockReason(
        enabled = if (fromAnnouncement) Watch.followUpOnQuestion(app) else followUp(app),
        uiVisible = uiVisible,
        isReply = true,
        silent = Diagnostics.quiet,
        completed = completed,
        listening = Listener.listening,
        userTurn = mine,
        awaiting = awaiting,
        speakerBusy = Speaker.busy,
        handsFree = handsFree,
        closing = closing,
        requireQuestion = !fromAnnouncement && followUp(app) && !WakeWord.isEnabled(app),
        isQuestion = isQuestion,
        allowQuestionWhenDisabled = !fromAnnouncement,
    )

    // 화면이 꺼지면 CPU 가 잠들어 전송 대기 뒤의 전송도, 답을 기다리는 스트림도 멎는다. 할 일이 남은 동안만 깨워 둔다.
    // 외부 통화·타 앱 마이크 대기 중에는 장시간 WakeLock 을 쥐지 않고 AudioManager 콜백이 왔을 때 다시 깨운다.
    private fun keepAwake(app: Context) {
        val hasPendingNotWaitingExternal = !pendingAnnouncements.isEmpty && !ExternalAudio.watching
        val busy = Listener.listening || mine != Mine.NONE || awaiting > 0 || followUpPending || ackPending || summarizingAnnouncement || summarizingSessionRead || hasPendingNotWaitingExternal
        if (busy && wakeLock?.isHeld != true) {
            wakeLock = app.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:turn").apply { acquire(WAIT_LIMIT_MS + 120_000L) }
        } else if (!busy) {
            wakeLock?.takeIf { it.isHeld }?.release()
            wakeLock = null
        }
    }
}
