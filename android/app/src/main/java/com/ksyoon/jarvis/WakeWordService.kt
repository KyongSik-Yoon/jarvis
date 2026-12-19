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
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.BatteryManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock

/**
 * "자비스" 호출어 상시 감지 서비스(microWakeWord v2, 모델은 [WakeWordModel] 중에서 고른다).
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
    @Volatile private var model = WakeWordModel.ENGLISH
    @Volatile private var cleaning = false
    @Volatile private var bluetoothOption = false
    @Volatile private var excludedBluetoothDevices: Set<String> = emptySet()
    @Volatile private var bluetoothConnected = false
    @Volatile private var carExcluded = false

    /** 마지막으로 기록한 실제 마이크(바뀔 때만 진단에 남긴다). */
    private var loggedMic = ""
    @Volatile private var mediaActive = false
    @Volatile private var activeBluetoothRoute = false
    @Volatile private var commDeviceHeld = false
    @Volatile private var recorder: AudioRecord? = null
    private var audioManager: AudioManager? = null
    private var detector = WakeWordDetector()
    private var worker: Thread? = null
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
            refreshAudioState()
            syncState()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            if (!active) return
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
        model = WakeWord.model(this)
        cleaning = WakeWord.cleaning(this)
        detector.threshold = WakeWord.threshold(this)
        refreshAudioState()
        if (running) updateNotification()
    }

    private fun refreshAudioState() {
        val am = audioManager ?: return
        val btInput = findBluetoothInput(am)
        bluetoothConnected = btInput != null
        val carOnly = bluetoothOption && btInput == null && bluetoothInputs(am).any { isCarBluetooth(am, it) }
        if (carOnly && !carExcluded) Diagnostics.log(this, "· 차량 블루투스 감지 — 호출어는 폰 마이크로 대기")
        carExcluded = carOnly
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
            (!commDeviceHeld && m == AudioManager.MODE_IN_COMMUNICATION)
    }

    private fun isMediaPlaying(am: AudioManager, configs: List<AudioPlaybackConfiguration>?): Boolean {
        if (Speaker.busy) return false
        if (am.isMusicActive) return true
        return configs?.any { cfg ->
            val u = cfg.audioAttributes.usage
            u == AudioAttributes.USAGE_MEDIA || u == AudioAttributes.USAGE_GAME
        } == true
    }

    private fun shouldUseBluetooth(): Boolean = WakeWordPolicy.shouldUseBluetoothMic(
        bluetoothOption = bluetoothOption,
        bluetoothConnected = bluetoothConnected,
        mediaActive = mediaActive,
        inCall = isInCall(audioManager),
        hudIdle = Hud.state.phase() == Phase.IDLE,
        listening = Listener.listening,
        speakerBusy = Speaker.busy,
    )

    private fun shouldListen(): Boolean = WakeWordPolicy.shouldListenMic(
        mode = mode,
        screenOn = screenOn,
        charging = charging,
        hudIdle = Hud.state.phase() == Phase.IDLE,
        listening = Listener.listening,
        speakerBusy = Speaker.busy,
        bluetoothWakeActive = shouldUseBluetooth(),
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
            val needReroute = !paused && activeBluetoothRoute != btWant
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
        model = WakeWord.model(this)
        cleaning = WakeWord.cleaning(this)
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
            "· 호출어 대기 시작 (microWakeWord v2: ${model.key}+vad, 모드=${mode.label}, 임계값=${"%.2f".format(detector.threshold)}, 잡소리 지우기=${if (cleaning) "켬" else "끔"}, 이어폰=${if (bluetoothOption) "켬" else "끔"})",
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
        val title = if (bt) "자비스 호출어 대기 (이어폰)" else "자비스 호출어 대기 (${mode.label})"
        val sub = "“${model.phrase}” · ${if (bt) "음악이 시작되면 자동으로 일반 음질로 돌아갑니다" else mode.note}"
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
        if (paused == p) return
        paused = p
        micPaused = p
        if (p) {
            releaseRecorder()
            WakeWord.emitScore(0f)
        } else {
            synchronized(gateLock) { gateLock.notifyAll() }
        }
    }

    private fun clearCommDevice() {
        val had = synchronized(recorderLock) {
            val prev = commDeviceHeld
            commDeviceHeld = false
            prev
        }
        if (had) {
            Speaker.noteBluetoothScoReleased("wakeword-sco")
            runCatching { audioManager?.clearCommunicationDevice() }
        }
    }

    private fun releaseRecorder() {
        val r: AudioRecord?
        val hadComm: Boolean
        synchronized(recorderLock) {
            r = recorder
            recorder = null
            activeBluetoothRoute = false
            bluetoothActive = false
            hadComm = commDeviceHeld
            commDeviceHeld = false
        }
        if (r != null) {
            activeRecorderSessionId = AudioManager.AUDIO_SESSION_ID_GENERATE
            runCatching { r.stop() }
            runCatching { r.release() }
        }
        if (hadComm) {
            Speaker.noteBluetoothScoReleased("wakeword-sco")
            runCatching { audioManager?.clearCommunicationDevice() }
        }
    }

    /** [wanted] 모델을 연다. 한국어 모델이 열리지 않으면 호출어가 통째로 꺼지지 않게 기존 모델로 돌아간다. */
    private fun openEngine(app: Context, wanted: WakeWordModel, clean: Boolean): WakeWordScorer? = try {
        val wakeBytes = assets.open(wanted.asset).use { it.readBytes() }
        val vadBytes = runCatching { assets.open("wakeword/vad.tflite").use { it.readBytes() } }.getOrNull()
        (if (clean && vadBytes != null) openCleaningEngine(app, wakeBytes, vadBytes) else null)
            ?: WakeWordEngine(wakeModelBytes = wakeBytes, vadModelBytes = vadBytes)
    } catch (e: Exception) {
        Diagnostics.log(app, "· 호출어 모델 로드 실패 (${wanted.key}): ${e.javaClass.simpleName}: ${e.message}")
        if (wanted == WakeWordModel.ENGLISH) {
            main.post {
                WakeWord.setEnabled(app, false)
                stopSelf()
            }
            null
        } else {
            model = WakeWordModel.ENGLISH
            WakeWord.setModel(app, WakeWordModel.ENGLISH)
            openEngine(app, WakeWordModel.ENGLISH, clean = false)
        }
    }

    /** 잡소리를 지우고 듣는 엔진. 열리지 않으면 null 이고, 부른 쪽이 지우지 않고 듣는다. */
    private fun openCleaningEngine(app: Context, wakeBytes: ByteArray, vadBytes: ByteArray): WakeWordScorer? {
        val opened = mutableListOf<AutoCloseable>()
        return try {
            val cleaner = NativeSpeechCleaner(assets.open(NativeSpeechCleaner.ASSET).use { it.readBytes() }).also(opened::add)
            val gate = WakeWordEngine(wakeModelBytes = vadBytes).also(opened::add)
            val inner = WakeWordEngine(wakeModelBytes = wakeBytes, vadModelBytes = vadBytes, energyGate = false).also(opened::add)
            CleaningWakeWordEngine(gate, cleaner, inner)
        } catch (e: Exception) {
            opened.forEach { runCatching { it.close() } }
            Diagnostics.log(app, "· 잡소리 지우기를 켜지 못해 그냥 듣습니다: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    private fun loop() {
        val app = applicationContext
        var loadedCleaning = cleaning
        var eng = openEngine(app, model, loadedCleaning) ?: return
        var loaded = model
        val buf = ShortArray(WakeWordEngine.CHUNK_SAMPLES)
        val minBuf = AudioRecord.getMinBufferSize(
            WakeWordEngine.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(WakeWordEngine.SAMPLE_RATE * 2) // 1초: 잡소리를 지울 때 앞 소리를 한꺼번에 계산하는 동안 마이크 소리가 밀려도 잃지 않는다.

        while (active) {
            if (model != loaded || cleaning != loadedCleaning) {
                runCatching { eng.close() }
                loadedCleaning = cleaning
                eng = openEngine(app, model, loadedCleaning) ?: return
                loaded = model
                detector.reset()
                Diagnostics.log(app, "· 호출어 모델 바꿈: ${loaded.key}, 임계값=${"%.2f".format(detector.threshold)}, 잡소리 지우기=${if (loadedCleaning) "켬" else "끔"}")
            }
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
            val rec = openRecorder(minBuf, wantBt)
            if (rec == null) {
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
                    bluetoothActive = false
                }
                continue
            }
            eng.reset()
            detector.reset()
            if (running) main.post { if (running) updateNotification() }
            try {
                rec.startRecording()
                // 듣는 도중에 다른 앱이 마이크를 열거나 닫아 방식이 바뀌는 것도 남긴다.
                rec.registerAudioRecordingCallback(
                    mainExecutor,
                    object : AudioManager.AudioRecordingCallback() {
                        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                            if (active && recorder === rec) noteActualMic(app, rec)
                        }
                    },
                )
                var micChecked = false
                while (active && !paused && shouldListen() && model == loaded && cleaning == loadedCleaning && shouldUseBluetooth() == activeBluetoothRoute) {
                    val read = readFull(rec, buf)
                    if (read <= 0) break
                    val score = eng.process(buf)
                    if (!micChecked) {
                        micChecked = true
                        noteActualMic(app, rec)
                    }
                    WakeWord.emitScore(score, eng.lastPeak, eng.lastVadScore)
                    if (WakeWord.sample(buf, score)) continue
                    if (eng.inferenceUpdated && detector.feed(score, SystemClock.elapsedRealtime(), eng.vadPassed)) {
                        val fromBt = activeBluetoothRoute
                        Diagnostics.log(
                            app,
                            "▶ 호출어 감지 (${loaded.key}, score=${"%.2f".format(score)}, vad=${"%.2f".format(eng.lastVadScore)}, 임계값=${"%.2f".format(detector.threshold)}, mic=${if (fromBt) "bt" else "builtin"})",
                        )
                        // 속삭과 마이크·블루투스 통신 장치가 겹치지 않게 AudioRecord 와 SCO 를 먼저 완전히 해제한다.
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
            (eng as? CleaningWakeWordEngine)?.drainUsage(USAGE_LOG_SECONDS)?.let { Diagnostics.log(app, "· 잡소리 지우기: $it") }
        }
        runCatching { eng.close() }
    }

    /** 요청이 아니라 OS 가 실제로 이어 준 마이크와, 다른 앱 때문에 무음으로 막혔는지를 남긴다. */
    private fun noteActualMic(app: Context, rec: AudioRecord) {
        val type = runCatching { rec.routedDevice?.type }.getOrNull()
        val name = type?.let { SpeakerAudio.deviceTypeName(it) } ?: "알 수 없음"
        val own = runCatching { rec.activeRecordingConfiguration }.getOrNull()
        // 다른 앱이 마이크를 같이 쓰면 폰이 실제 녹음 방식(높이·소리 다듬기)을 그 앱에 맞춰 바꿀 수 있다.
        val effects = own?.effects.orEmpty().map { it.name }.ifEmpty { listOf("없음") }.joinToString("+")
        val others = runCatching { audioManager?.activeRecordingConfigurations }.getOrNull().orEmpty()
            .filter { it.clientAudioSessionId != rec.audioSessionId }
            .joinToString("+") { "source${it.clientAudioSource}${if (it.isClientSilenced) "(무음)" else ""}" }
        val text = name + (if (own?.isClientSilenced == true) ", 다른 앱 때문에 무음" else "") +
            (if (carExcluded) ", 차량 연결" else "") +
            ", 실제 녹음 ${own?.format?.sampleRate ?: 0}Hz ${own?.format?.channelCount ?: 0}채널, 소리 다듬기 $effects" +
            ", 같이 쓰는 앱 ${others.ifEmpty { "없음" }}, 모드 ${audioManager?.let { SpeakerAudio.audioModeName(it.mode) } ?: "-"}"
        if (text == loggedMic) return
        loggedMic = text
        Diagnostics.log(app, "· 호출어 실제 마이크: $text")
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

    private fun bluetoothInputs(am: AudioManager): List<AudioDeviceInfo> =
        runCatching { am.getDevices(AudioManager.GET_DEVICES_INPUTS) }.getOrNull().orEmpty().filter {
            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        }

    private fun isCarBluetooth(am: AudioManager, input: AudioDeviceInfo): Boolean = WakeWordPolicy.isCarBluetooth(
        productName = input.productName?.toString(),
        isCarUiMode = Speaker.isCarUiMode(this),
        carOutputConnected = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull().orEmpty().any {
            (it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) &&
                SpeakerAudio.isCarAudioDeviceName(it.productName?.toString())
        },
    )

    private fun findBluetoothInput(am: AudioManager): AudioDeviceInfo? {
        val excluded = excludedBluetoothDevices
        val allowed = bluetoothInputs(am).filter { d ->
            !WakeWordPolicy.isBluetoothDeviceExcluded(d.productName?.toString(), excluded) && !isCarBluetooth(am, d)
        }
        return allowed.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
            ?: allowed.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
    }

    /** 폰 본체 마이크. 여러 개면 입 쪽(bottom)을 고른다. */
    private fun builtinMic(am: AudioManager): AudioDeviceInfo? {
        val mics = runCatching { am.getDevices(AudioManager.GET_DEVICES_INPUTS) }.getOrNull().orEmpty()
            .filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        return mics.firstOrNull { it.address == "bottom" } ?: mics.firstOrNull()
    }

    private fun openRecorder(bufferBytes: Int, useBluetooth: Boolean): AudioRecord? = runCatching {
        val am = audioManager
        var btInput: AudioDeviceInfo? = null
        var btRouted = false
        if (useBluetooth && am != null) {
            btInput = findBluetoothInput(am)
            if (btInput != null) {
                val commTarget = runCatching {
                    am.availableCommunicationDevices.firstOrNull {
                        it.type == btInput.type && (btInput.address.isEmpty() || it.address == btInput.address)
                    } ?: am.availableCommunicationDevices.firstOrNull { it.type == btInput.type }
                }.getOrNull()
                if (commTarget != null && runCatching { am.setCommunicationDevice(commTarget) }.getOrDefault(false)) {
                    commDeviceHeld = true
                    btRouted = true
                }
            }
        } else {
            clearCommDevice()
        }
        val r = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            WakeWordEngine.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferBytes,
        )
        if (r.state == AudioRecord.STATE_INITIALIZED) {
            if (btRouted && btInput != null) {
                runCatching { r.setPreferredDevice(btInput) }
            } else if (carExcluded && am != null) {
                // 차가 연결돼 있어도 OS 의 선택에 맡기지 않고 폰 마이크로 못박는다.
                builtinMic(am)?.let { runCatching { r.setPreferredDevice(it) } }
            }
            activeBluetoothRoute = btRouted
            bluetoothActive = btRouted
            r
        } else {
            r.release()
            clearCommDevice()
            activeBluetoothRoute = false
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
        private const val RESUME_DELAY_MS = 450L
        private const val MEDIA_RESUME_DELAY_MS = 1_500L
        private const val MEDIA_POLL_MS = 2_000L
        private const val USAGE_LOG_SECONDS = 60
        private const val WAKE_LOCK_MS = 8 * 60 * 60_000L

        @Volatile var running = false
            private set

        @Volatile var micPaused = false
            private set

        @Volatile var bluetoothActive = false
            private set

        /** 현재 호출어 감지용 AudioRecord 의 오디오 세션 ID(타 앱 마이크 녹음 판별 시 자비스 자신을 제외). */
        @Volatile var activeRecorderSessionId: Int = AudioManager.AUDIO_SESSION_ID_GENERATE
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

/** 호출어 대기 설정(기본 끔, 기본 대기 조건: 화면·충전, 기본 모델: 영어식) 및 실시간 점수 관찰. */
object WakeWord {
    private const val PREFS = "wakeword"
    private val main = Handler(Looper.getMainLooper())
    private val scoreWatchers = mutableSetOf<(Float) -> Unit>()

    @Volatile var lastScore = 0f
        private set

    /** 마이크에 들어온 소리 크기(0..32768)와 사람 말일 확률(0..1). */
    @Volatile var lastPeak = 0
        private set

    @Volatile var lastVad = 0f
        private set

    private val meter = WakeWordMeter()

    /** 점수판을 보는 동안 마이크에 들어온 것의 요약(없으면 null). 부르면 비워진다. */
    fun drainMeter(): String? = meter.drain()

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

    fun model(ctx: Context): WakeWordModel = WakeWordModel.fromKey(prefs(ctx).getString("model", null))

    fun setModel(ctx: Context, m: WakeWordModel) {
        prefs(ctx).edit().putString("model", m.key).apply()
        WakeWordService.applySettings(ctx)
    }

    /** 사람 말이 들릴 때 잡소리를 지우고 들을지(기본 끔). 지운 소리를 더 잘 듣는 모델에서만 켜진다. */
    fun cleaning(ctx: Context): Boolean = model(ctx).likesCleanSound && prefs(ctx).getBoolean("clean_sound", false)

    fun setCleaning(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("clean_sound", on).apply()
        WakeWordService.applySettings(ctx)
    }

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

    /** 지금 고른 모델의 임계값. 구 openWakeWord 임계값("threshold", 0.50)과는 분리해 둔다. */
    fun threshold(ctx: Context): Float = model(ctx).let { prefs(ctx).getFloat(it.thresholdPref, it.defaultThreshold) }
        .coerceIn(WakeWordDetector.MIN_THRESHOLD, WakeWordDetector.MAX_THRESHOLD)

    fun setThreshold(ctx: Context, v: Float) {
        val clamped = v.coerceIn(WakeWordDetector.MIN_THRESHOLD, WakeWordDetector.MAX_THRESHOLD)
        prefs(ctx).edit().putFloat(model(ctx).thresholdPref, clamped).apply()
        WakeWordService.applySettings(ctx)
    }

    private val sampleLock = Any()
    private var sample: MicSample? = null
    private var onSample: ((MicSample) -> Unit)? = null

    /** 감지기가 듣는 소리를 [MicSample.SECONDS]초 모은다. 모으는 동안은 호출어가 들려도 깨우지 않는다. */
    fun startSample(done: (MicSample) -> Unit) = synchronized(sampleLock) {
        sample = MicSample()
        onSample = done
    }

    fun cancelSample() = synchronized(sampleLock) {
        sample = null
        onSample = null
    }

    /** 모으는 중이면 이 소리를 넣고 true. */
    internal fun sample(chunk: ShortArray, score: Float): Boolean = synchronized(sampleLock) {
        val s = sample ?: return false
        if (s.add(chunk, score)) {
            val done = onSample
            sample = null
            onSample = null
            if (done != null) main.post { done(s) }
        }
        true
    }

    fun watchScore(w: (Float) -> Unit) {
        synchronized(scoreWatchers) { scoreWatchers += w }
    }

    fun unwatchScore(w: (Float) -> Unit) {
        synchronized(scoreWatchers) { scoreWatchers -= w }
    }

    /** [peak] 이 음수면 마이크를 읽은 것이 아니라 막대만 비우는 것이다. 막힌 마이크(0)는 요약에 들어가야 한다. */
    internal fun emitScore(score: Float, peak: Int = -1, vad: Float = 0f) {
        lastScore = score
        lastPeak = peak.coerceAtLeast(0)
        lastVad = vad
        val copy = synchronized(scoreWatchers) {
            if (scoreWatchers.isEmpty()) return
            scoreWatchers.toList()
        }
        if (peak >= 0) meter.add(score, peak, vad)
        main.post { copy.forEach { it(score) } }
    }

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
