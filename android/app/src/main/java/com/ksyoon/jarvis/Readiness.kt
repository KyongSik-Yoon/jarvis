package com.ksyoon.jarvis

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings

/** 자비스가 제대로 돌려면 갖춰야 하는 것 하나. [say] 는 빠졌을 때 보일 한 줄. */
enum class Need(val label: String, val say: String) {
    SOKSAK_APP("속삭", "속삭이 깔려 있지 않습니다 — 받아쓰기를 맡길 곳이 없습니다"),
    SOKSAK_SERVICE("속삭의 다른 앱에서 받아쓰기", "속삭의 \"다른 앱에서 받아쓰기\"가 꺼져 있습니다 — 누르면 속삭을 엽니다"),
    MIC("마이크 권한", "마이크 권한이 없습니다 — 누르면 허락을 묻습니다"),
    ASSISTANT("디지털 어시스턴트", "디지털 어시스턴트로 지정되지 않았습니다 — 누르면 설정을 엽니다"),
    LINK("Agent World 연결", "Agent World 가 연결되지 않았습니다 — 누르면 주소를 넣습니다"),
    NOTIFY("알림", "알림이 꺼져 있습니다 — 보고 모드와 마이크 대기 알림에 씁니다"),
}

/** 지금 폰의 상태. [missing] 이 무엇이 빠졌는지 가른다. */
data class Facts(
    val soksakApp: Boolean,
    val soksakService: Boolean,
    val mic: Boolean,
    val assistant: Boolean,
    val linked: Boolean,
    val notifications: Boolean,
)

/**
 * 준비 상태 점검: 처음 열 때(HUD 의 위쪽 줄)와 설정 화면에서 보인다. 빠진 것만 한 줄씩, 누르면 그것을 고치는 곳으로 간다.
 * 순서는 막히는 정도: 속삭이 없으면 아무것도 받아쓰지 못하고, 알림이 없어도 말은 오간다.
 */
object Readiness {
    private const val PREFS = "setup"
    const val PERMISSION_REQUEST = 7
    const val BLUETOOTH_PERMISSION_REQUEST = 8

    fun missing(f: Facts): List<Need> = buildList {
        // 속삭이 아예 없으면 "받아쓰기를 켜라"는 말은 소용없다.
        if (!f.soksakApp) add(Need.SOKSAK_APP) else if (!f.soksakService) add(Need.SOKSAK_SERVICE)
        if (!f.mic) add(Need.MIC)
        if (!f.assistant) add(Need.ASSISTANT)
        if (!f.linked) add(Need.LINK)
        if (!f.notifications) add(Need.NOTIFY)
    }

    fun facts(ctx: Context): Facts {
        val app = ctx.applicationContext
        return Facts(
            soksakApp = listOf(Soksak.MAIN, Soksak.LAB).any { packageInstalled(app, it) },
            soksakService = Soksak.installed(app, Soksak.target(app)),
            mic = app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
            assistant = Diagnostics.isAssistant(app),
            linked = AgentWorld.load(app) != null,
            notifications = app.getSystemService(NotificationManager::class.java).areNotificationsEnabled(),
        )
    }

    fun missing(ctx: Context) = missing(facts(ctx))

    /** [need] 를 고치러 간다. Agent World 연결은 화면마다 다르게 열므로 [link] 로 받는다. */
    fun fix(activity: Activity, need: Need, link: () -> Unit) {
        Diagnostics.log(activity, "· 준비: ${need.label} 고치러 감")
        when (need) {
            // 속삭을 깔아 달라는 것밖에 할 수 없다.
            Need.SOKSAK_APP -> Unit
            Need.SOKSAK_SERVICE -> {
                val pkg = listOf(Soksak.target(activity), Soksak.MAIN, Soksak.LAB).firstOrNull { packageInstalled(activity, it) }
                val open = pkg?.let { activity.packageManager.getLaunchIntentForPackage(it) }
                if (open != null) activity.startActivity(open) else Diagnostics.log(activity, "· 준비: 속삭을 열지 못함")
            }
            Need.MIC -> ask(activity, Manifest.permission.RECORD_AUDIO)
            Need.NOTIFY -> ask(activity, Manifest.permission.POST_NOTIFICATIONS)
            // 어시스턴트 자리는 앱이 직접 청할 수 없다: 시스템 설정에서 사용자가 고른다.
            Need.ASSISTANT -> runCatching { activity.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) }
                .recoverCatching { activity.startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
                .onFailure { Diagnostics.log(activity, "· 설정 화면을 열지 못함: ${it.message}") }
            Need.LINK -> link()
        }
    }

    /** 처음 열 때 한 번: 빠진 권한을 한꺼번에 묻는다. */
    fun askOnce(activity: Activity) {
        val missing = listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
            .filter { activity.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED && !asked(activity, it) }
        if (missing.isEmpty()) return
        missing.forEach { markAsked(activity, it) }
        activity.requestPermissions(missing.toTypedArray(), PERMISSION_REQUEST)
    }

    /**
     * 권한을 묻는다. 두 번 거절하면 시스템이 더는 묻는 창을 띄우지 않으므로, 그때는 앱 정보 화면을 연다
     * (한 번도 묻지 않았거나, 시스템이 이유를 보이라고 하는 동안은 아직 물을 수 있다).
     */
    private fun ask(activity: Activity, permission: String) {
        if (!asked(activity, permission) || activity.shouldShowRequestPermissionRationale(permission)) {
            markAsked(activity, permission)
            activity.requestPermissions(arrayOf(permission), PERMISSION_REQUEST)
        } else {
            activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null)))
        }
    }

    /** 블루투스 이어폰 호출어 대기를 켤 때 근처 기기(BLUETOOTH_CONNECT) 권한을 요청한다. */
    fun askBluetoothConnect(activity: Activity) {
        val perm = Manifest.permission.BLUETOOTH_CONNECT
        if (!asked(activity, perm) || activity.shouldShowRequestPermissionRationale(perm)) {
            markAsked(activity, perm)
            activity.requestPermissions(arrayOf(perm), BLUETOOTH_PERMISSION_REQUEST)
        } else {
            activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null)))
        }
    }

    private fun asked(ctx: Context, permission: String) = prefs(ctx).getBoolean("asked:$permission", false)
    private fun markAsked(ctx: Context, permission: String) = prefs(ctx).edit().putBoolean("asked:$permission", true).apply()

    /** 매니페스트의 `<queries>` 에 속삭 패키지를 적어 두어야 보인다(속삭의 인식 서비스가 꺼져 있을 때도). */
    private fun packageInstalled(ctx: Context, pkg: String): Boolean =
        runCatching { ctx.packageManager.getPackageInfo(pkg, 0) }.isSuccess

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
