package com.ksyoon.jarvis

import android.app.KeyguardManager
import android.app.role.RoleManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/** 듣기 한 번의 조건. 로그 한 줄의 앞머리가 된다. */
data class Cell(
    val trigger: String,
    val screenOn: Boolean,
    val locked: Boolean,
    val appVisible: Boolean,
    val micService: Boolean,
    val assistant: Boolean,
    /** 부를 속삭이 시스템의 기본 음성 인식기로 지정돼 있는지. 속삭이 화면 없이 마이크를 쓸 자격을 얻는 길의 하나다(다른 길은 속삭의 버블과 접근성). */
    val defaultRecognizer: Boolean,
    val target: String,
) {
    fun describe(): String =
        "trigger=$trigger screen=${if (screenOn) "on" else "off"} locked=${yn(locked)} " +
            "visible=${yn(appVisible)} micService=${yn(micService)} assistant=${yn(assistant)} " +
            "defaultRecognizer=${yn(defaultRecognizer)} target=${target.substringAfterLast("soksak").ifEmpty { "(main)" }}"

    private fun yn(b: Boolean) = if (b) "y" else "n"
}

/** 진단: 로그(화면·파일·logcat 세 곳에 같이 남는다)와 시험용 상태. */
object Diagnostics {
    const val TAG = "Jarvis"

    private const val MAX_LOG_BYTES = 256 * 1024
    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<() -> Unit>()
    private val ioLock = Any()
    private val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "jarvis-log").apply { isDaemon = true } }
    // 단일 직렬 워커 스레드에서만 쓰므로 스레드 안전하며 매 로그마다 포매터를 새로 만들지 않는다.
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    /** 자비스의 화면(HUD·설정·진단)이 보이는지. 화면 밖 마이크가 막히는지 가를 때 쓴다. */
    @Volatile var appVisible = false

    /**
     * 지금 사용자의 차례는 소리(신호음·말)를 내지 않는다. adb 로 조용히 시험할 때 쓴다(`--ez quiet true`).
     * 차례가 끝나면 [Conversation] 이 내린다.
     */
    @Volatile var quiet = false

    fun isAssistant(ctx: Context): Boolean =
        ctx.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true

    fun cell(ctx: Context, trigger: String): Cell = Cell(
        trigger = trigger,
        screenOn = ctx.getSystemService(PowerManager::class.java).isInteractive,
        locked = ctx.getSystemService(KeyguardManager::class.java).isKeyguardLocked,
        appVisible = appVisible,
        micService = ListenService.running,
        assistant = isAssistant(ctx),
        defaultRecognizer = Soksak.defaultRecognizer(ctx) == Soksak.component(Soksak.target(ctx)),
        target = Soksak.target(ctx),
    )

    fun log(ctx: Context, line: String) {
        Log.i(TAG, line)
        val app = ctx.applicationContext
        val at = System.currentTimeMillis()
        // 메인 스레드 디스크 I/O·로테이션으로 인한 프레임 끊김을 없애기 위해 백그라운드 직렬 큐에서 기록한다.
        ioExecutor.execute {
            val stamped = "${timeFormat.format(Date(at))} $line\n"
            synchronized(ioLock) {
                runCatching {
                    val file = file(app)
                    if (file.length() > MAX_LOG_BYTES) file.writeText(file.readText().takeLast(MAX_LOG_BYTES / 2))
                    file.appendText(stamped)
                }
            }
            if (listeners.isNotEmpty()) main.post { listeners.toList().forEach { it() } }
        }
    }

    fun read(ctx: Context): String = synchronized(ioLock) { runCatching { file(ctx).readText() }.getOrDefault("") }

    fun clear(ctx: Context) {
        val app = ctx.applicationContext
        ioExecutor.execute {
            synchronized(ioLock) { runCatching { file(app).delete() } }
            if (listeners.isNotEmpty()) main.post { listeners.toList().forEach { it() } }
        }
    }

    fun watch(listener: () -> Unit) { listeners += listener }
    fun unwatch(listener: () -> Unit) { listeners -= listener }

    /** 파일 이름은 앞선 판과 같게 둔다: 폰에 쌓인 로그를 이어 쓰고, 시험 명령도 그대로 읽는다. */
    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, "lab.log")
}
