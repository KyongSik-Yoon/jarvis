package com.ksyoon.jarvis

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.BatteryManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * "헤이 자비스" 호출어 상시 감지 서비스(microWakeWord v2).
 *
 * - 사용자가 설정에서 켰을 때만 마이크 포그라운드 서비스로 동작한다(알림창에서 즉시 끌 수 있다).
 * - 대기 모드([WakeWordMode])에 따라 화면 꺼짐·배터리 상태에서 AudioRecord 와 WakeLock 을 즉시 놓아 대기 소모를 0 으로 줄인다.
 * - 호출어를 감지하거나 다른 경로로 듣기·말하기가 시작되면 AudioRecord 를 즉시 해제해 속삭과 마이크 경합을 막고,
 *   대화가 끝나 대기 상태가 되면 자동으로 복귀한다.
 * - 끌 때는 LiteRT 인터프리터와 C++ micro_frontend 핸들을 즉시 close() 해 네이티브 메모리를 0으로 돌려놓는다.
 */
class WakeWordService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val gateLock = Object()
    private val recorderLock = Any()
    @Volatile private var active = false
    @Volatile private var paused = false
    @Volatile private var screenOn = true
    @Volatile private var charging = false
    @Volatile private var mode = WakeWordMode.SCREEN_OR_CHARGING
    @Volatile private var bluetoothOption = false
    @Volatile private var excludedBluetoothDevices: Set<String> = emptySet()
    @Volatile private var bluetoothConnected = false
    @Volatile private var carAudioExcluded = false
    @Volatile private var wiredExternalDeviceId = -1
    @Volatile private var mediaActive = false
    @Volatile private var activeBluetoothRoute = false
    @Volatile private var activeRoutedBt = false
    @Volatile private var activeWiredDeviceId = -1
    @Volatile private var commDeviceHeld = false
    @Volatile private var previousAudioMode: Int? = null
    @Volatile private var btPermWarned = false
    @Volatile private var btCommRetryAfterMs = 0L
    @Volatile private var handoffUntilMs = 0L
    @Volatile private var pendingCommLatch: CountDownLatch? = null
    @Volatile private var recorder: AudioRecord? = null
    private var audioManager: AudioManager? = null
    private var detector = WakeWordDetector()
    private var worker: Thread? = null
    private var engine: WakeWordEngine? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var receiverRegistered = false
    private var audioCallbacksRegistered = false
    private val mediaIdleTask: Runnable = object : Runnable {
        override fun run() {
            if (!active) return
            val am = audioManager ?: return
            val playing = isMediaPlaying(am, runCatching { am.activePlaybackConfigurations }.getOrNull())
            if (playing) {
                if (bluetoothOption && bluetoothConnected) main.postDelayed(this, MEDIA_POLL_MS)
            } else if (mediaActive) {
                mediaActive = false
                syncState()
            }
        }
    }
    private val resumeTask: Runnable = object : Runnable {
        override fun run() {
            if (!active) return
            refreshAudioState()
            syncState()
            if (!shouldListen() && Hud.state.phase() == Phase.IDLE && (Listener.listening || Speaker.busy)) {
                // Hud 가 먼저 IDLE 이 되고 Speaker/Listener 정리가 한 박자 늦은 경우 영구 일시중지에 빠지지 않게 다시 본다.
                main.postDelayed(this, 300L)
            }
        }
    }
    private val hudChanged: () -> Unit = { onHudChanged() }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            if (!active || !bluetoothOption) return
            val am = audioManager ?: return
            val playing = isMediaPlaying(am, configs)
            if (playing) {
                main.removeCallbacks(mediaIdleTask)
                val changed = !mediaActive
                mediaActive = true
                if (changed) syncState()
                if (bluetoothConnected) main.postDelayed(mediaIdleTask, MEDIA_POLL_MS)
            } else if (mediaActive) {
                main.removeCallbacks(mediaIdleTask)
                main.postDelayed(mediaIdleTask, MEDIA_RESUME_DELAY_MS)
            }
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            if (!active) return
            // 새 오디오 기기가 연결되면 블루투스 통신 재시도 쿨다운을 즉시 풀어 다시 라우팅한다.
            btCommRetryAfterMs = 0L
            refreshAudioState()
            syncState()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            if (!active) return
            btCommRetryAfterMs = 0L
            refreshAudioState()
            syncState()
        }
    }

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> screenOn = true
                Intent.ACTION_SCREEN_OFF -> screenOn = false
                Intent.ACTION_POWER_CONNECTED -> charging = true
                Intent.ACTION_POWER_DISCONNECTED -> charging = false
            }
            syncState()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                WakeWord.setEnabled(this, false)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                main.removeCallbacks(resumeTask)
                setPaused(true)
            }
            ACTION_RESUME -> {
                main.removeCallbacks(resumeTask)
                main.postDelayed(resumeTask, RESUME_DELAY_MS)
            }
            ACTION_REFRESH -> {
                reloadPrefs()
                syncState()
            }
            else -> enterForeground()
        }
        return START_STICKY
    }

    private fun reloadPrefs() {
        mode = WakeWord.mode(this)
        bluetoothOption = WakeWord.bluetoothMic(this)
        excludedBluetoothDevices = WakeWord.bluetoothExcludedDeviceSet(this)
        detector.threshold = WakeWord.threshold(this)
        btCommRetryAfterMs = 0L
        btPermWarned = false
        refreshAudioState()
        if (running) updateNotification()
    }

    private fun refreshAudioState() {
        val am = audioManager ?: return
        bluetoothConnected = findBluetoothInput(am) != null
        wiredExternalDeviceId = findWiredExternalInput(am)?.id ?: -1
        val playing = isMediaPlaying(am, runCatching { am.activePlaybackConfigurations }.getOrNull())
        mediaActive = playing
        main.removeCallbacks(mediaIdleTask)
        if (bluetoothOption && bluetoothConnected && playing) {
            main.postDelayed(mediaIdleTask, MEDIA_POLL_MS)
        }
    }

    private fun isInCall(am: AudioManager?): Boolean {
        if (am == null) return false
        val m = am.mode
        return m == AudioManager.MODE_IN_CALL ||
            m == AudioManager.MODE_RINGTONE ||
            (!holdingCommMode && !commDeviceHeld && m == AudioManager.MODE_IN_COMMUNICATION)
    }

    private fun isMediaPlaying(am: AudioManager, configs: List<AudioPlaybackConfiguration>?): Boolean {
        if (Speaker.busy) return false
        if (am.isMusicActive) return true
        return configs?.any { cfg ->
            val u = cfg.audioAttributes.usage
            u == AudioAttributes.USAGE_MEDIA || u == AudioAttributes.USAGE_GAME
        } == true
    }

    private fun isConversationOrHandoffBusy(): Boolean =
        Conversation.busyForWakeWord || SystemClock.elapsedRealtime() < handoffUntilMs

    private fun isBtCommCoolingDown(): Boolean =
        SystemClock.elapsedRealtime() < btCommRetryAfterMs

    private fun shouldUseBluetooth(): Boolean = WakeWordPolicy.shouldUseBluetoothMic(
        bluetoothOption = bluetoothOption,
        bluetoothConnected = bluetoothConnected,
        mediaActive = mediaActive,
        inCall = isInCall(audioManager),
        hudIdle = Hud.state.phase() == Phase.IDLE,
        listening = Listener.listening,
        speakerBusy = Speaker.busy,
        hasBluetoothPermission = WakeWord.hasBluetoothConnectPermission(this),
        btCommCoolingDown = isBtCommCoolingDown(),
        conversationBusy = isConversationOrHandoffBusy(),
    )

    private fun shouldListen(): Boolean = WakeWordPolicy.shouldListenMic(
        mode = mode,
        screenOn = screenOn,
        charging = charging,
        hudIdle = Hud.state.phase() == Phase.IDLE,
        listening = Listener.listening,
        speakerBusy = Speaker.busy,
        bluetoothWakeActive = shouldUseBluetooth(),
        conversationBusy = isConversationOrHandoffBusy(),
    )

    private fun onHudChanged() {
        if (!active) return
        if (Hud.state.phase() == Phase.IDLE) {
            main.removeCallbacks(resumeTask)
            main.postDelayed(resumeTask, RESUME_DELAY_MS)
        } else {
            main.removeCallbacks(resumeTask)
            setPaused(true)
        }
    }

    private fun syncState() {
        if (!active) return
        val btWant = shouldUseBluetooth()
        mediaYielding = bluetoothOption && bluetoothConnected && mediaActive
        syncWakeLock(btWant)
        val listen = shouldListen()
        if (!listen) {
            setPaused(true)
        } else {
            val wantWiredId = if (btWant) -1 else wiredExternalDeviceId
            val needReroute = !paused && (activeBluetoothRoute != btWant || activeWiredDeviceId != wantWiredId)
            if (needReroute) {
                releaseRecorder()
                synchronized(gateLock) { gateLock.notifyAll() }
            }
            setPaused(false)
        }
        if (running) updateNotification()
    }

    private fun syncWakeLock(btWant: Boolean = shouldUseBluetooth()) {
        val need = WakeWordPolicy.shouldHoldWakeLock(mode, screenOn, charging, btWant)
        val held = wakeLock?.isHeld == true
        if (need && !held) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:wakeword").apply { acquire(WAKE_LOCK_MS) }
        } else if (!need && held) {
            runCatching { wakeLock?.release() }
            wakeLock = null
        }
    }

    private fun enterForeground() {
        if (running) {
            reloadPrefs()
            syncState()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Diagnostics.log(this, "· 호출어 대기 시작 실패: 마이크 권한 없음")
            WakeWord.setEnabled(this, false)
            stopSelf()
            return
        }
        mode = WakeWord.mode(this)
        bluetoothOption = WakeWord.bluetoothMic(this)
        excludedBluetoothDevices = WakeWord.bluetoothExcludedDeviceSet(this)
        detector = WakeWordDetector(threshold = WakeWord.threshold(this))
        audioManager = getSystemService(AudioManager::class.java)
        screenOn = getSystemService(PowerManager::class.java).isInteractive
        charging = readCharging()
        refreshAudioState()

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "자비스 호출어 대기", NotificationManager.IMPORTANCE_LOW))
        try {
            startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: Exception) {
            Diagnostics.log(this, "· 호출어 서비스 시작 실패: ${e.javaClass.simpleName}: ${e.message}")
            WakeWord.setEnabled(this, false)
            stopSelf()
            return
        }
        running = true
        active = true
        instance = this
        paused = !shouldListen()
        micPaused = paused
        mediaYielding = bluetoothOption && bluetoothConnected && mediaActive
        syncWakeLock()
        Hud.watch(hudChanged)
        registerReceiver(
            powerReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
            },
        )
        receiverRegistered = true
        audioManager?.let { am ->
            runCatching { am.registerAudioPlaybackCallback(playbackCallback, main) }
            runCatching { am.registerAudioDeviceCallback(deviceCallback, main) }
            audioCallbacksRegistered = true
        }
        Diagnostics.log(
            this,
            "· 호출어 대기 시작 (microWakeWord v2: hey_jarvis+vad, 모드=${mode.label}, 임계값=${"%.2f".format(detector.threshold)}, 이어폰=${if (bluetoothOption) "켬" else "끔"})",
        )
        worker = Thread({ loop() }, "jarvis-wakeword").apply {
            isDaemon = true
            start()
        }
    }

    private fun readCharging(): Boolean {
        val status = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    }

    private fun buildNotification(): Notification {
        val bt = bluetoothActive
        val wired = !bt && activeWiredDeviceId >= 0
        val title = when {
            bt -> "자비스 호출어 대기 (블루투스 이어폰)"
            wired -> "자비스 호출어 대기 (유선 이어폰)"
            else -> "자비스 호출어 대기 (${mode.label})"
        }
        val sub = when {
            bt -> "“헤이 자비스” · 음악이 시작되면 자동으로 일반 음질로 돌아갑니다"
            wired -> "“헤이 자비스” · ${routedDeviceLabel.ifEmpty { "유선 이어폰" }}"
            else -> "“헤이 자비스” · ${mode.note}"
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_jarvis)
            .setContentTitle(title)
            .setContentText(sub)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    null,
                    "끄기",
                    PendingIntent.getService(
                        this, 10, Intent(this, WakeWordService::class.java).setAction(ACTION_STOP),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    ),
                ).build(),
            )
            .build()
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
    }

    private fun setPaused(p: Boolean) {
        val changed = paused != p
        paused = p
        micPaused = p
        if (p) {
            // prepareBluetoothComm() 대기 중이면 즉시 깨워 재생·듣기 중 MODE_IN_COMMUNICATION 탈취를 막는다.
            pendingCommLatch?.countDown()
            if (changed || recorder != null || commDeviceHeld || holdingCommMode) {
                releaseRecorder()
                WakeWord.emitScore(0f)
            }
        } else if (changed) {
            synchronized(gateLock) { gateLock.notifyAll() }
        }
    }

    private fun clearCommDevice() {
        val hadComm: Boolean
        val prevMode: Int?
        synchronized(recorderLock) {
            hadComm = commDeviceHeld
            commDeviceHeld = false
            prevMode = previousAudioMode
            previousAudioMode = null
            holdingCommMode = false
        }
        releaseCommPlatform(hadComm, prevMode)
    }

    private fun releaseCommPlatform(hadComm: Boolean, prevMode: Int?) {
        // MODE_IN_COMMUNICATION 또는 통신 장치 어느 쪽이든 해제되면 A2DP 복귀 대기를 반드시 알린다.
        if (hadComm || prevMode != null) {
            lastCommReleasedAtMs = SystemClock.elapsedRealtime()
            Speaker.noteBluetoothScoReleased("wakeword-sco")
        }
        if (hadComm) {
            runCatching { audioManager?.clearCommunicationDevice() }
        }
        if (prevMode != null) {
            runCatching { audioManager?.mode = prevMode }
        }
    }

    private fun releaseRecorder() {
        val r: AudioRecord?
        val hadComm: Boolean
        val prevMode: Int?
        synchronized(recorderLock) {
            r = recorder
            recorder = null
            activeBluetoothRoute = false
            activeRoutedBt = false
            activeWiredDeviceId = -1
            bluetoothActive = false
            routedDeviceLabel = ""
            hadComm = commDeviceHeld
            commDeviceHeld = false
            prevMode = previousAudioMode
            previousAudioMode = null
            holdingCommMode = false
        }
        if (r != null) {
            val prevSessionId = activeRecorderSessionId
            if (prevSessionId > 0) {
                lastReleasedSessionId = prevSessionId
                lastReleasedAtMs = SystemClock.elapsedRealtime()
            }
            activeRecorderSessionId = AudioManager.AUDIO_SESSION_ID_GENERATE
            runCatching { r.stop() }
            runCatching { r.release() }
        }
        releaseCommPlatform(hadComm, prevMode)
    }

    private fun loop() {
        val app = applicationContext
        val eng = try {
            val wakeBytes = assets.open("wakeword/hey_jarvis.tflite").use { it.readBytes() }
            val vadBytes = runCatching { assets.open("wakeword/vad.tflite").use { it.readBytes() } }.getOrNull()
            WakeWordEngine(
                wakeModelBytes = wakeBytes,
                vadModelBytes = vadBytes,
            )
        } catch (e: Exception) {
            Diagnostics.log(app, "· 호출어 모델 로드 실패: ${e.javaClass.simpleName}: ${e.message}")
            main.post {
                WakeWord.setEnabled(app, false)
                stopSelf()
            }
            return
        }
        engine = eng
        val buf = ShortArray(WakeWordEngine.CHUNK_SAMPLES)
        val minBuf = AudioRecord.getMinBufferSize(
            WakeWordEngine.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(WakeWordEngine.CHUNK_SAMPLES * 4)

        while (active) {
            if (paused || !shouldListen()) {
                releaseRecorder()
                eng.reset()
                detector.reset()
                // 일시중지 동안은 150ms 폴링 대신 이벤트로 깨어날 때까지 완전히 잠들어 CPU 를 0% 로 둔다.
                synchronized(gateLock) {
                    if (active && (paused || !shouldListen())) {
                        try {
                            gateLock.wait(2_000)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
                continue
            }

            val wantBt = shouldUseBluetooth()
            val opened = openRecorder(minBuf, wantBt)
            if (opened == null) {
                // 다른 앱(통화·카메라·녹음)이 마이크를 쓰고 있을 수 있다: 잠깐 양보하고 다시 시도.
                synchronized(gateLock) {
                    try {
                        gateLock.wait(2_000)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                continue
            }
            val rec = opened.record
            val accepted = synchronized(recorderLock) {
                if (!active || paused || !shouldListen()) {
                    false
                } else {
                    recorder = rec
                    activeRecorderSessionId = rec.audioSessionId
                    true
                }
            }
            if (!accepted) {
                runCatching { rec.release() }
                clearCommDevice()
                synchronized(recorderLock) {
                    activeBluetoothRoute = false
                    activeRoutedBt = false
                    activeWiredDeviceId = -1
                    bluetoothActive = false
                    routedDeviceLabel = ""
                }
                continue
            }
            eng.reset()
            detector.reset()
            try {
                rec.startRecording()
                val routedDev = awaitRoutedDevice(rec, expectExternal = opened.expectedExternal)
                val routedLabel = WakeWordPolicy.formatDevice(routedDev?.type, routedDev?.productName?.toString())
                val routedBt = routedDev != null && WakeWordPolicy.isBluetoothInputType(routedDev.type)
                if (opened.btCommRequested && !routedBt) {
                    // 블루투스 통신 모드를 잡았는데 OS가 내장 마이크로 폴백했다면, MODE_IN_COMMUNICATION을 즉시 풀어
                    // A2DP 오디오 무음/저음질 고착을 막고 쿨다운 뒤 일반 내장 마이크로 안전하게 재오픈한다.
                    Diagnostics.log(app, "· 호출어 입력 라우팅: $routedLabel — 블루투스 폴백 감지로 통신 모드 해제 후 일반 모드로 전환")
                    btCommRetryAfterMs = SystemClock.elapsedRealtime() + BT_COMM_RETRY_COOLDOWN_MS
                    continue
                }
                val effVad = WakeWordPolicy.effectiveVadCutoff(WakeWordDetector.VAD_THRESHOLD, routedBt)
                val effPeak = WakeWordPolicy.effectiveSilencePeak(routedBt)
                val effTh = WakeWordPolicy.effectiveThreshold(detector.threshold, routedBt)
                activeRoutedBt = routedBt
                bluetoothActive = routedBt
                routedDeviceLabel = routedLabel
                effectiveThreshold = effTh
                eng.vadCutoff = effVad
                eng.silencePeak = effPeak
                if (running) main.post { if (running) updateNotification() }
                val srcTag = if (opened.audioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION) "VOICE_COMMUNICATION" else "VOICE_RECOGNITION"
                val btSkipTag = if (!routedBt && bluetoothOption) {
                    val why = when {
                        !WakeWord.hasBluetoothConnectPermission(this) -> "no-bt-perm"
                        !bluetoothConnected && carAudioExcluded -> "car-audio"
                        !bluetoothConnected -> "no-bt"
                        mediaActive -> "media-playing"
                        isInCall(audioManager) -> "in-call"
                        isBtCommCoolingDown() -> "bt-cooldown"
                        else -> "other"
                    }
                    ", btSkip=$why"
                } else ""
                Diagnostics.log(
                    app,
                    "· 호출어 입력 라우팅: $routedLabel (source=$srcTag, 기준=${"%.2f".format(effTh)}, vad=${"%.2f".format(effVad)}, peak=$effPeak$btSkipTag)",
                )
                while (active && !paused && shouldListen() && shouldUseBluetooth() == activeBluetoothRoute) {
                    val curWiredWant = if (activeBluetoothRoute) -1 else wiredExternalDeviceId
                    if (activeWiredDeviceId != curWiredWant) break
                    val read = readFull(rec, buf)
                    if (read <= 0) break
                    val score = eng.process(buf)
                    val curEffTh = WakeWordPolicy.effectiveThreshold(detector.threshold, activeRoutedBt)
                    effectiveThreshold = curEffTh
                    WakeWord.emitScore(score)
                    if (eng.inferenceUpdated && detector.feed(score, SystemClock.elapsedRealtime(), eng.vadPassed, effectiveThreshold = curEffTh)) {
                        val fromBt = activeRoutedBt
                        Diagnostics.log(
                            app,
                            "▶ 호출어 감지 (hey_jarvis, score=${"%.2f".format(score)}, vad=${"%.2f".format(eng.lastVadScore)}, 기준=${"%.2f".format(curEffTh)}, peak=${eng.lastInputPeak}, mic=${routedDeviceLabel.ifEmpty { if (fromBt) "bt" else "builtin" }})",
                        )
                        // 핸드오프 보호 창을 먼저 걸어 releaseRecorder() 직후 deviceCallback/playbackCallback 이 SCO 를 즉시 재탈취하지 못하게 막는다.
                        handoffUntilMs = SystemClock.elapsedRealtime() + HANDOFF_GUARD_MS
                        paused = true
                        micPaused = true
                        releaseRecorder()
                        eng.reset()
                        main.postDelayed({ wakeAssistant(app, fromBt) }, HANDOFF_DELAY_MS)
                        break
                    }
                }
            } catch (e: Exception) {
                if (active && !paused) Diagnostics.log(app, "· 호출어 읽기 중단: ${e.javaClass.simpleName}")
            } finally {
                releaseRecorder()
            }
        }
        runCatching { eng.close() }
        engine = null
    }

    /** 호출어 감지 뒤 어시스턴트를 깨운다: 블루투스 이어폰 호출이면 핸즈프리 턴으로 바로 듣고, 일반 호출은 메인 HUD가 보이지 않고 화면이 켜져 잠금 해제된 상태일 때만 오버레이 카드로 연다. */
    private fun wakeAssistant(app: Context, fromBluetooth: Boolean) {
        if (fromBluetooth) {
            Conversation.trigger(app, "wake-word-bt")
            return
        }
        val screenUnlocked = Conversation.screenInteractiveUnlocked(app)
        if (TurnPolicy.shouldShowAssistantOverlay(screenUnlocked, hudVisible = Conversation.isHudVisible) &&
            JarvisInteractionService.showOverlay(trigger = "wake-word")
        ) {
            return
        }
        Conversation.trigger(app, "wake-word")
    }

    private data class OpenedRecorder(
        val record: AudioRecord,
        val audioSource: Int,
        val expectedExternal: Boolean,
        val btCommRequested: Boolean,
    )

    private fun hasCarBluetoothOutput(am: AudioManager): Boolean = runCatching {
        am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { d ->
            (d.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                d.type == AudioDeviceInfo.TYPE_BLE_HEADSET) &&
                SpeakerAudio.isCarAudioDeviceName(d.productName?.toString())
        }
    }.getOrDefault(false)

    private fun findBluetoothInput(am: AudioManager): AudioDeviceInfo? {
        val inputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_INPUTS) }.getOrNull() ?: run {
            carAudioExcluded = false
            return null
        }
        val excluded = excludedBluetoothDevices
        val isCarUi = Speaker.isCarUiMode(this)
        val carOutput = hasCarBluetoothOutput(am)
        val btInputs = inputs.filter { WakeWordPolicy.isBluetoothInputType(it.type) }
        val allowed = btInputs.filter { d ->
            !WakeWordPolicy.shouldExcludeBluetoothDevice(
                productName = d.productName?.toString(),
                excludedTokens = excluded,
                isCarUiMode = isCarUi,
                carOutputConnected = carOutput,
            )
        }
        carAudioExcluded = allowed.isEmpty() && btInputs.any { d ->
            WakeWordPolicy.isCarBluetoothAutoExcluded(
                productName = d.productName?.toString(),
                isCarUiMode = isCarUi,
                carOutputConnected = carOutput,
            )
        }
        return allowed.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
            ?: allowed.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
    }

    /** USB-C·유선 헤드셋 입력 장치를 찾는다(통신 모드 전환 없이 바로 라우팅 가능). */
    private fun findWiredExternalInput(am: AudioManager): AudioDeviceInfo? {
        val inputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_INPUTS) }.getOrNull() ?: return null
        val excluded = excludedBluetoothDevices
        val allowed = inputs.filter { d ->
            WakeWordPolicy.isWiredExternalInputType(d.type) &&
                !WakeWordPolicy.isBluetoothDeviceExcluded(d.productName?.toString(), excluded)
        }
        return allowed.firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_HEADSET }
            ?: allowed.firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_DEVICE }
            ?: allowed.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }
    }

    /**
     * 블루투스(SCO/BLE) 통신 모드와 통신 장치를 열고 실제 링크 성립까지 최대 [BT_COMM_CONNECT_TIMEOUT_MS] 대기한다(openWispr 패턴).
     */
    private fun prepareBluetoothComm(am: AudioManager, btInput: AudioDeviceInfo): Boolean {
        if (!active || paused || !shouldUseBluetooth()) return false
        if (!WakeWord.hasBluetoothConnectPermission(this)) {
            if (!btPermWarned) {
                btPermWarned = true
                Diagnostics.log(this, "· 블루투스 호출어 대기: 근처 기기(BLUETOOTH_CONNECT) 권한 없음 — 설정에서 이어폰 옵션을 다시 켜 허용하세요")
            }
            return false
        }
        btPermWarned = false
        val savedMode = runCatching { am.mode }.getOrNull()
        val restoreMode = WakeWordPolicy.restoreAudioModeFor(savedMode)
        var touchedMode = false
        var commSet = false
        try {
            if (!active || paused || !shouldUseBluetooth()) return false
            if (restoreMode != null) {
                if (savedMode != AudioManager.MODE_IN_COMMUNICATION) {
                    am.mode = AudioManager.MODE_IN_COMMUNICATION
                }
                touchedMode = true
                synchronized(recorderLock) {
                    previousAudioMode = restoreMode
                    holdingCommMode = true
                }
            }
            if (!active || paused || !shouldUseBluetooth()) {
                clearCommDevice()
                return false
            }
            val commTarget = runCatching {
                am.availableCommunicationDevices.firstOrNull {
                    it.type == btInput.type && (btInput.address.isEmpty() || it.address == btInput.address)
                } ?: am.availableCommunicationDevices.firstOrNull { it.type == btInput.type }
            }.getOrNull()
            if (commTarget == null) {
                Diagnostics.log(this, "· 블루투스 통신 장치 없음: ${WakeWordPolicy.formatDevice(btInput.type, btInput.productName?.toString())}")
                btCommRetryAfterMs = SystemClock.elapsedRealtime() + BT_COMM_RETRY_COOLDOWN_MS
                clearCommDevice()
                return false
            }
            val latch = CountDownLatch(1)
            pendingCommLatch = latch
            val listener = AudioManager.OnCommunicationDeviceChangedListener { activeDev ->
                if (activeDev != null && activeDev.type == commTarget.type) {
                    latch.countDown()
                }
            }
            am.addOnCommunicationDeviceChangedListener(Runnable::run, listener)
            try {
                if (!active || paused || !shouldUseBluetooth()) {
                    clearCommDevice()
                    return false
                }
                val accepted = am.setCommunicationDevice(commTarget)
                if (!accepted) {
                    Diagnostics.log(this, "· 블루투스 통신 장치 지정 거절: ${WakeWordPolicy.formatDevice(commTarget.type, commTarget.productName?.toString())}")
                    btCommRetryAfterMs = SystemClock.elapsedRealtime() + BT_COMM_RETRY_COOLDOWN_MS
                    clearCommDevice()
                    return false
                }
                commSet = true
                synchronized(recorderLock) { commDeviceHeld = true }
                if (am.communicationDevice?.type != commTarget.type && active && !paused) {
                    latch.await(BT_COMM_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
            } finally {
                if (pendingCommLatch === latch) pendingCommLatch = null
                runCatching { am.removeOnCommunicationDeviceChangedListener(listener) }
            }
            if (!active || paused || !shouldUseBluetooth()) {
                clearCommDevice()
                return false
            }
            val activeType = runCatching { am.communicationDevice?.type }.getOrNull()
            if (activeType != commTarget.type) {
                Diagnostics.log(this, "· 블루투스 링크 성립 시간 초과(${BT_COMM_CONNECT_TIMEOUT_MS}ms, active=$activeType, want=${commTarget.type})")
                btCommRetryAfterMs = SystemClock.elapsedRealtime() + BT_COMM_RETRY_COOLDOWN_MS
                clearCommDevice()
                return false
            }
            return true
        } catch (e: Exception) {
            Diagnostics.log(this, "· 블루투스 통신 장치 준비 실패: ${e.javaClass.simpleName}: ${e.message}")
            btCommRetryAfterMs = SystemClock.elapsedRealtime() + BT_COMM_RETRY_COOLDOWN_MS
            if (commSet || touchedMode) clearCommDevice()
            return false
        }
    }

    /** `startRecording()` 직후 OS 의 실제 입력 라우팅 장치를 확인한다(블루투스 링크 직후 짧은 반영 지연 흡수). */
    private fun awaitRoutedDevice(rec: AudioRecord, expectExternal: Boolean): AudioDeviceInfo? {
        var dev = runCatching { rec.routedDevice }.getOrNull()
        if (!expectExternal || (dev != null && WakeWordPolicy.isExternalInputType(dev.type))) return dev
        repeat(10) {
            if (!active || paused) return dev
            try {
                Thread.sleep(30)
            } catch (_: InterruptedException) {
                return dev
            }
            val next = runCatching { rec.routedDevice }.getOrNull()
            if (next != null) dev = next
            if (dev != null && WakeWordPolicy.isExternalInputType(dev.type)) return dev
        }
        return dev
    }

    private fun openRecorder(bufferBytes: Int, useBluetooth: Boolean): OpenedRecorder? = runCatching {
        val am = audioManager
        var targetDevice: AudioDeviceInfo? = null
        var btCommActive = false
        var wiredId = -1
        if (useBluetooth && am != null) {
            val btInput = findBluetoothInput(am)
            if (btInput != null && prepareBluetoothComm(am, btInput)) {
                targetDevice = btInput
                btCommActive = true
            }
        } else {
            clearCommDevice()
        }
        if (!btCommActive && am != null) {
            val wiredInput = findWiredExternalInput(am)
            if (wiredInput != null) {
                targetDevice = wiredInput
                wiredId = wiredInput.id
            }
        }
        if (!active || paused) {
            if (btCommActive) clearCommDevice()
            return@runCatching null
        }
        val audioSource = WakeWordPolicy.audioSourceForInput(targetDevice?.type, btCommActive)
        val r = AudioRecord(
            audioSource,
            WakeWordEngine.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferBytes,
        )
        if (r.state == AudioRecord.STATE_INITIALIZED) {
            if (targetDevice != null) {
                runCatching { r.setPreferredDevice(targetDevice) }
            }
            activeBluetoothRoute = btCommActive
            activeWiredDeviceId = wiredId
            bluetoothActive = btCommActive
            OpenedRecorder(
                record = r,
                audioSource = audioSource,
                expectedExternal = targetDevice != null,
                btCommRequested = useBluetooth && btCommActive,
            )
        } else {
            r.release()
            clearCommDevice()
            activeBluetoothRoute = false
            activeRoutedBt = false
            activeWiredDeviceId = -1
            bluetoothActive = false
            null
        }
    }.getOrNull()

    /** 정확히 480샘플(30ms)이 찰 때까지 읽는다. 오류나 중단이면 <= 0. */
    private fun readFull(rec: AudioRecord, dst: ShortArray): Int {
        var got = 0
        while (got < dst.size && active && !paused) {
            val n = rec.read(dst, got, dst.size - got, AudioRecord.READ_BLOCKING)
            if (n <= 0) return n
            got += n
        }
        return if (got == dst.size) got else 0
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        Hud.unwatch(hudChanged)
        if (receiverRegistered) {
            runCatching { unregisterReceiver(powerReceiver) }
            receiverRegistered = false
        }
        if (audioCallbacksRegistered) {
            audioManager?.let { am ->
                runCatching { am.unregisterAudioPlaybackCallback(playbackCallback) }
                runCatching { am.unregisterAudioDeviceCallback(deviceCallback) }
            }
            audioCallbacksRegistered = false
        }
        if (instance === this) instance = null
        active = false
        paused = true
        micPaused = false
        bluetoothActive = false
        mediaYielding = false
        WakeWord.emitScore(0f)
        releaseRecorder()
        synchronized(gateLock) { gateLock.notifyAll() }
        worker?.interrupt()
        worker = null
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        if (running) Diagnostics.log(this, "· 호출어 대기 꺼짐")
        running = false
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "wakeword"
        private const val NOTIFICATION_ID = 3
        private const val ACTION_STOP = "com.ksyoon.jarvis.WAKEWORD_STOP"
        private const val ACTION_PAUSE = "com.ksyoon.jarvis.WAKEWORD_PAUSE"
        private const val ACTION_RESUME = "com.ksyoon.jarvis.WAKEWORD_RESUME"
        private const val ACTION_REFRESH = "com.ksyoon.jarvis.WAKEWORD_REFRESH"
        private const val HANDOFF_DELAY_MS = 60L
        private const val HANDOFF_GUARD_MS = 2_000L
        private const val BT_COMM_RETRY_COOLDOWN_MS = 10_000L
        private const val RESUME_DELAY_MS = 450L
        private const val MEDIA_RESUME_DELAY_MS = 1_500L
        private const val MEDIA_POLL_MS = 2_000L
        private const val BT_COMM_CONNECT_TIMEOUT_MS = 1_500L
        private const val WAKE_LOCK_MS = 8 * 60 * 60_000L

        @Volatile var running = false
            private set

        @Volatile var micPaused = false
            private set

        @Volatile var bluetoothActive = false
            private set

        /** 자비스 호출어 대기가 블루투스 SCO/BLE 라우팅을 위해 `MODE_IN_COMMUNICATION`을 직접 잡고 있는지([ExternalAudio] 예외 판별용). */
        @Volatile var holdingCommMode = false
            private set

        /** 현재 실제로 라우팅된 입력 장치 표시명(예: `bt_sco(Anker C50i)`, `usb_headset`, `builtin_mic`). */
        @Volatile var routedDeviceLabel: String = ""
            private set

        /** 현재 라우팅에 실제 적용 중인 호출어 감지 임계값(블루투스 SCO 시 완화 보정 반영). */
        @Volatile var effectiveThreshold: Float = WakeWordDetector.DEFAULT_THRESHOLD
            private set

        /** 현재 호출어 감지용 AudioRecord 의 오디오 세션 ID(타 앱 마이크 녹음 판별 시 자비스 자신을 제외). */
        @Volatile var activeRecorderSessionId: Int = AudioManager.AUDIO_SESSION_ID_GENERATE
            private set

        /** 방금 해제한 호출어 감지용 AudioRecord 세션 ID와 해제 시각(OS 비동기 정리 중 타 앱 오탐 방지). */
        @Volatile var lastReleasedSessionId: Int = AudioManager.AUDIO_SESSION_ID_GENERATE
            private set

        @Volatile var lastReleasedAtMs: Long = 0L
            private set

        /** 방금 호출어 대기가 `MODE_IN_COMMUNICATION`/SCO 를 해제한 시각(OS 모드 원복 직후 타 앱 오탐 방지). */
        @Volatile var lastCommReleasedAtMs: Long = 0L
            private set

        @Volatile var mediaYielding = false
            private set

        @Volatile private var instance: WakeWordService? = null

        fun start(ctx: Context) {
            ctx.applicationContext.startForegroundService(Intent(ctx.applicationContext, WakeWordService::class.java))
        }

        /** 설정은 켜져 있는데 앱 재시작·업데이트로 서비스가 멈춰 있으면 포그라운드 진입 시 자동 복구한다. */
        fun resumeIfEnabled(ctx: Context) {
            if (!WakeWord.isEnabled(ctx) || running) return
            if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
            runCatching { start(ctx) }
        }

        fun stop(ctx: Context) {
            ctx.applicationContext.stopService(Intent(ctx.applicationContext, WakeWordService::class.java))
        }

        /** 설정(대기 조건·민감도)을 실행 중인 서비스에 즉시 반영한다. */
        fun applySettings(ctx: Context) {
            if (!running) return
            val s = instance
            if (s != null) {
                s.main.post { s.reloadPrefs(); s.syncState() }
            } else {
                runCatching { ctx.applicationContext.startService(Intent(ctx.applicationContext, WakeWordService::class.java).setAction(ACTION_REFRESH)) }
            }
        }

        /** 속삭이 마이크를 열기 직전에 AudioRecord 를 동기적으로 바로 해제해 경합을 막는다. */
        fun suspendMicNow() {
            val s = instance ?: return
            s.main.removeCallbacks(s.resumeTask)
            s.setPaused(true)
        }

        /** 듣기나 말하기가 시작될 때 마이크를 즉시 양보한다. */
        fun suspendMic(ctx: Context) {
            suspendMicNow()
            if (!running) return
            runCatching { ctx.applicationContext.startService(Intent(ctx.applicationContext, WakeWordService::class.java).setAction(ACTION_PAUSE)) }
        }

        /** 대화가 대기로 돌아오면 호출어 대기를 재개한다. */
        fun resumeMic(ctx: Context) {
            if (!running) return
            runCatching { ctx.applicationContext.startService(Intent(ctx.applicationContext, WakeWordService::class.java).setAction(ACTION_RESUME)) }
        }
    }
}

/** 호출어 대기 설정(기본 끔, 기본 대기 조건: 화면·충전, 기본 임계값: 0.97) 및 실시간 점수 관찰. */
object WakeWord {
    private const val PREFS = "wakeword"
    private val main = Handler(Looper.getMainLooper())
    private val scoreWatchers = mutableSetOf<(Float) -> Unit>()

    @Volatile var lastScore = 0f
        private set

    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean("on", false)

    fun setEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("on", on).apply()
        WatchShortcuts.sync(ctx)
    }

    fun mode(ctx: Context): WakeWordMode = WakeWordMode.fromKey(prefs(ctx).getString("mode", null))

    fun setMode(ctx: Context, m: WakeWordMode) {
        prefs(ctx).edit().putString("mode", m.key).apply()
        WakeWordService.applySettings(ctx)
    }

    /** Android 12+ 블루투스 마이크 라우팅에 필요한 BLUETOOTH_CONNECT 권한 보유 여부. */
    fun hasBluetoothConnectPermission(ctx: Context): Boolean =
        ctx.applicationContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    /** 블루투스 이어폰이 연결되고 음악이 꺼져 있을 때 이어폰 마이크로 호출어를 대기할지(기본 끔). */
    fun bluetoothMic(ctx: Context): Boolean = prefs(ctx).getBoolean("bluetooth_mic", false)

    fun setBluetoothMic(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("bluetooth_mic", on).apply()
        WakeWordService.applySettings(ctx)
    }

    /** 이어폰 호출어 대기에서 마이크(SCO/통신 장치)를 잡지 않을 블루투스 기기 목록(쉼표·줄바꿈 구분, 기본 비어 있음). */
    fun bluetoothExcludedDevices(ctx: Context): String = prefs(ctx).getString("bluetooth_excluded_devices", "").orEmpty()

    fun bluetoothExcludedDeviceSet(ctx: Context): Set<String> =
        WakeWordPolicy.parseExcludedBluetoothDevices(bluetoothExcludedDevices(ctx))

    fun setBluetoothExcludedDevices(ctx: Context, raw: String) {
        val normalized = WakeWordPolicy.parseExcludedBluetoothDevices(raw).joinToString(", ")
        prefs(ctx).edit().putString("bluetooth_excluded_devices", normalized).apply()
        WakeWordService.applySettings(ctx)
    }

    /** 현재 연결된 블루투스 입력 기기 이름(제외 목록 원터치 추가 UI 용, 없으면 null). */
    fun connectedBluetoothMicName(ctx: Context): String? = runCatching {
        val am = ctx.applicationContext.getSystemService(AudioManager::class.java) ?: return null
        val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val dev = inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
            ?: inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        dev?.productName?.toString()?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    // 구 openWakeWord 임계값("threshold", 0.50)과 분리해 microWakeWord v2 기본값(0.97)이 깨지지 않게 한다.
    fun threshold(ctx: Context): Float =
        prefs(ctx).getFloat("mww_threshold", WakeWordDetector.DEFAULT_THRESHOLD)
            .coerceIn(WakeWordDetector.MIN_THRESHOLD, WakeWordDetector.MAX_THRESHOLD)

    fun setThreshold(ctx: Context, v: Float) {
        val clamped = v.coerceIn(WakeWordDetector.MIN_THRESHOLD, WakeWordDetector.MAX_THRESHOLD)
        prefs(ctx).edit().putFloat("mww_threshold", clamped).apply()
        WakeWordService.applySettings(ctx)
    }

    fun watchScore(w: (Float) -> Unit) {
        synchronized(scoreWatchers) { scoreWatchers += w }
    }

    fun unwatchScore(w: (Float) -> Unit) {
        synchronized(scoreWatchers) { scoreWatchers -= w }
    }

    internal fun emitScore(score: Float) {
        lastScore = score
        val copy = synchronized(scoreWatchers) {
            if (scoreWatchers.isEmpty()) return
            scoreWatchers.toList()
        }
        main.post { copy.forEach { it(score) } }
    }

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
