package com.ksyoon.jarvis

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.view.KeyEvent

/**
 * 화면이 꺼진 동안의 시험대. 앱 화면이 보일 때 마이크 종류의 포그라운드 서비스로 올라가 마이크 자격을 쥐고,
 * 그 뒤에는 화면 없이 듣기를 시작시킬 수 있는 세 가지 길을 연다: 알림의 버튼, "N초 뒤 듣기", 이어폰 버튼.
 */
class ListenService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var session: MediaSession? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_LISTEN -> Conversation.trigger(this, "notification")
            ACTION_LISTEN_LATER -> {
                Diagnostics.log(this, "· ${DELAY_MS / 1000}초 뒤에 듣기 시작 — 지금 화면을 끄세요")
                handler.postDelayed({ Conversation.trigger(this, "timer") }, DELAY_MS)
            }
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            else -> enterForeground()
        }
        return START_NOT_STICKY
    }

    private fun enterForeground() {
        if (running) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "자비스 마이크", NotificationManager.IMPORTANCE_LOW))
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_jarvis)
            .setContentTitle("자비스 마이크 대기")
            .setContentText("화면이 꺼져도 듣기를 시작할 수 있습니다")
            .setOngoing(true)
            .addAction(action("듣기", ACTION_LISTEN, 1))
            .addAction(action("${DELAY_MS / 1000}초 뒤 듣기", ACTION_LISTEN_LATER, 2))
            .addAction(action("끄기", ACTION_STOP, 3))
            .build()
        try {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: Exception) {
            // 앱 화면이 안 보일 때 시작하면 Android 14+ 는 마이크 종류 서비스를 거절한다.
            Diagnostics.log(this, "· 마이크 서비스 시작 실패: ${e.javaClass.simpleName}: ${e.message}")
            stopSelf()
            return
        }
        running = true
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:mic").apply { acquire(WAKE_LOCK_MS) }
        claimMediaButtons()
        Diagnostics.log(this, "· 마이크 서비스 시작됨")
    }

    /**
     * 이어폰의 재생 버튼을 받는다. 시스템은 가장 최근에 소리를 낸 앱의 세션에 버튼을 보내므로, 무음을 잠깐 재생해
     * 그 자리를 얻는다. 다른 앱이 음악을 틀면 버튼은 그 앱으로 간다.
     */
    private fun claimMediaButtons() {
        session = MediaSession(this, "Jarvis").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    @Suppress("DEPRECATION")
                    val event = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        Diagnostics.log(this@ListenService, "· media button ${KeyEvent.keyCodeToString(event.keyCode)}")
                        Conversation.trigger(this@ListenService, "headset")
                    }
                    return true
                }
            })
            setPlaybackState(
                PlaybackState.Builder()
                    .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE)
                    .setState(PlaybackState.STATE_PLAYING, 0L, 1f)
                    .build(),
            )
            isActive = true
        }
        runCatching {
            val rate = 16_000
            val silence = ShortArray(rate / 2)
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(silence.size * 2)
                .build()
            track.write(silence, 0, silence.size)
            track.play()
            handler.postDelayed({ runCatching { track.release() } }, 1500)
        }.onFailure { Diagnostics.log(this, "· 무음 재생 실패(이어폰 버튼이 안 올 수 있음): ${it.message}") }
    }

    private fun action(title: String, action: String, request: Int): Notification.Action =
        Notification.Action.Builder(
            null,
            title,
            PendingIntent.getService(
                this, request, intent(this, action),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        ).build()

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        session?.run {
            isActive = false
            release()
        }
        session = null
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        if (running) Diagnostics.log(this, "· 마이크 서비스 꺼짐")
        running = false
        super.onDestroy()
    }

    companion object {
        const val ACTION_LISTEN = "com.ksyoon.jarvis.LISTEN"
        const val ACTION_LISTEN_LATER = "com.ksyoon.jarvis.LISTEN_LATER"
        const val ACTION_STOP = "com.ksyoon.jarvis.STOP"
        const val DELAY_MS = 10_000L
        // 채널 id 는 앞선 판과 같게 둔다: 바꾸면 사용자가 고친 알림 설정이 새 채널에서 처음으로 돌아간다.
        private const val CHANNEL = "lab"
        private const val NOTIFICATION_ID = 1
        private const val WAKE_LOCK_MS = 60 * 60 * 1000L

        @Volatile var running = false
            private set

        fun intent(ctx: Context, action: String? = null): Intent =
            Intent(ctx, ListenService::class.java).setAction(action)
    }
}
