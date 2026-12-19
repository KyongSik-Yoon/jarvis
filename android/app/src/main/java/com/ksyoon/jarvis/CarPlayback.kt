package com.ksyoon.jarvis

import android.content.Context
import android.content.Intent
import android.media.AudioFocusRequest
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent

/**
 * 차량 블루투스로 말하는 동안 차에 "재생 중"이라고 알린다.
 *
 * 폰의 블루투스(AVRCP)는 소리가 나가는지가 아니라 MediaSession 의 재생 상태를 차에 전한다. 자비스가 세션 없이
 * AudioTrack 만 틀고 포커스로 음악 앱까지 멈추면, 차에는 "일시정지"만 전해져 A2DP 로 소리가 가도 헤드유닛이
 * 내보내지 않을 수 있다(음악을 켜 둔 동안에만 답이 들리던 2026-12-09 증상).
 *
 * 오디오 포커스와 수명을 같이한다: [Speaker.acquireFocusResult] 가 [hold], [Speaker.releaseFocus] 가 [release].
 */
internal object CarPlayback {
    /** 말이 끝난 뒤 이만큼 더 알림을 유지한다: 블루투스에 남은 끝소리가 잘리지 않고, 이어지는 말마다 깜빡이지 않게. */
    private const val LINGER_MS = 1_000L

    private val main = Handler(Looper.getMainLooper())
    private val endTask = Runnable { end() }

    // 아래는 메인 스레드에서만 만진다.
    private val holders = HashSet<AudioFocusRequest>()
    private var session: MediaSession? = null

    fun hold(ctx: Context, req: AudioFocusRequest) {
        val app = ctx.applicationContext
        if (!Speaker.isCarA2dp(app)) return
        main.post {
            holders += req
            main.removeCallbacks(endTask)
            if (session == null) begin(app)
        }
    }

    fun release(req: AudioFocusRequest) {
        main.post {
            if (holders.remove(req) && holders.isEmpty()) main.postDelayed(endTask, LINGER_MS)
        }
    }

    private fun begin(app: Context) {
        runCatching {
            val s = create(app).also { session = it }
            s.setPlaybackState(state(PlaybackState.STATE_PLAYING, 1f))
            s.isActive = true
        }.onSuccess { Diagnostics.log(app, "· 차량에 재생 중 알림 켬") }
            .onFailure { Diagnostics.log(app, "· 차량 재생 중 알림 실패: ${it.javaClass.simpleName}: ${it.message}") }
    }

    /** 세션을 남겨 두면 차의 재생 버튼이 음악 앱 대신 자비스로 온다: 멈춤을 알린 뒤 없앤다. */
    private fun end() {
        val s = session ?: return
        session = null
        runCatching {
            s.setPlaybackState(state(PlaybackState.STATE_PAUSED, 0f))
            s.isActive = false
            s.release()
        }
    }

    private fun create(app: Context) = MediaSession(app, "JarvisCar").apply {
        // 차 화면에 보이는 제목. 답 내용은 싣지 않는다.
        setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, "자비스").build())
        setCallback(
            object : MediaSession.Callback() {
                // 차가 스스로 보내는 재생·정지 버튼에 말이 끊기지 않게 받아만 두고, 무엇을 보냈는지 남긴다.
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    @Suppress("DEPRECATION")
                    val event = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    if (event?.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        Diagnostics.log(app, "· 차량 버튼: ${KeyEvent.keyCodeToString(event.keyCode)}")
                    }
                    return true
                }
            },
            main,
        )
    }

    private fun state(state: Int, speed: Float): PlaybackState = PlaybackState.Builder()
        .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE)
        .setState(state, PlaybackState.PLAYBACK_POSITION_UNKNOWN, speed)
        .build()
}
