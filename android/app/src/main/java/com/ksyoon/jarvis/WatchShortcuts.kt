package com.ksyoon.jarvis

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Bundle
import android.widget.Toast

/** App Shortcut 표시 문구와 토글 결과의 순수 규칙(JVM 단위 테스트 대상). */
object WatchShortcutSpec {
    const val SHORTCUT_ID = "toggle_watch"
    const val WAKE_SHORTCUT_ID = "toggle_wake_word"
    const val ACTION_TOGGLE_WATCH = "com.ksyoon.jarvis.ACTION_TOGGLE_WATCH"
    const val ACTION_TOGGLE_WAKE_WORD = "com.ksyoon.jarvis.ACTION_TOGGLE_WAKE_WORD"

    data class Labels(val shortLabel: String, val longLabel: String)

    enum class ToggleOutcome(val toast: String, val nowOn: Boolean) {
        TURNED_OFF("보고 모드를 껐습니다", false),
        TURNED_ON("보고 모드를 켰습니다", true),
        NOT_LINKED("Agent World 연결이 필요합니다", false),
    }

    enum class WakeToggleOutcome(val toast: String, val nowOn: Boolean) {
        TURNED_OFF("호출 대기를 껐습니다", false),
        TURNED_ON("호출 대기를 켰습니다", true),
        NO_MIC_PERMISSION("마이크 권한이 필요합니다", false),
    }

    /** 현재 보고 모드 상태([watching])가 메뉴 이름에 직관적으로 드러나도록 라벨을 만든다. */
    fun labels(watching: Boolean): Labels = if (watching) {
        Labels(shortLabel = "보고 (켜짐)", longLabel = "보고 모드 (켜짐)")
    } else {
        Labels(shortLabel = "보고 (꺼짐)", longLabel = "보고 모드 (꺼짐)")
    }

    /** 현재 호출어 대기 상태([enabled])가 메뉴 이름에 직관적으로 드러나도록 라벨을 만든다. */
    fun wakeLabels(enabled: Boolean): Labels = if (enabled) {
        Labels(shortLabel = "호출 대기 (켜짐)", longLabel = "호출어 대기 (켜짐)")
    } else {
        Labels(shortLabel = "호출 대기 (꺼짐)", longLabel = "호출어 대기 (꺼짐)")
    }

    /** 보고 모드 토글 시점의 현재 상태([wasOn])와 서버 연결 여부([linked])로 결과를 결정한다. */
    fun toggleOutcome(wasOn: Boolean, linked: Boolean): ToggleOutcome = when {
        wasOn -> ToggleOutcome.TURNED_OFF
        linked -> ToggleOutcome.TURNED_ON
        else -> ToggleOutcome.NOT_LINKED
    }

    /** 호출 대기 토글 시점의 현재 상태([wasOn])와 마이크 권한 여부([hasMicPermission])로 결과를 결정한다. */
    fun wakeToggleOutcome(wasOn: Boolean, hasMicPermission: Boolean): WakeToggleOutcome = when {
        wasOn -> WakeToggleOutcome.TURNED_OFF
        hasMicPermission -> WakeToggleOutcome.TURNED_ON
        else -> WakeToggleOutcome.NO_MIC_PERMISSION
    }
}

/**
 * 안드로이드 앱 아이콘 롱프레스 메뉴(App Shortcuts)에 보고 모드·호출 대기 토글 단축키를 등록·동기화한다.
 * 상태가 바뀔 때마다 라벨과 아이콘을 갱신해 현재 켜짐/꺼짐 상태가 메뉴에 바로 드러나게 한다.
 */
object WatchShortcuts {
    fun sync(ctx: Context) {
        val app = ctx.applicationContext
        val sm = app.getSystemService(ShortcutManager::class.java) ?: return

        val watching = Watch.isOn(app)
        val watchLabels = WatchShortcutSpec.labels(watching)
        val watchIcon = if (watching) R.drawable.ic_shortcut_watch_on else R.drawable.ic_shortcut_watch_off
        val watchInfo = buildShortcut(
            app = app,
            id = WatchShortcutSpec.SHORTCUT_ID,
            labels = watchLabels,
            iconRes = watchIcon,
            action = WatchShortcutSpec.ACTION_TOGGLE_WATCH,
        )

        val waking = WakeWord.isEnabled(app)
        val wakeLabels = WatchShortcutSpec.wakeLabels(waking)
        val wakeIcon = if (waking) R.drawable.ic_shortcut_wake_on else R.drawable.ic_shortcut_wake_off
        val wakeInfo = buildShortcut(
            app = app,
            id = WatchShortcutSpec.WAKE_SHORTCUT_ID,
            labels = wakeLabels,
            iconRes = wakeIcon,
            action = WatchShortcutSpec.ACTION_TOGGLE_WAKE_WORD,
        )

        val all = listOf(watchInfo, wakeInfo)
        runCatching {
            sm.setDynamicShortcuts(all)
            // 사용자가 홈 화면에 단축키를 고정(pinned)해 둔 경우에도 상태 라벨·아이콘을 함께 갱신한다.
            val pinnedIds = sm.pinnedShortcuts.mapTo(HashSet()) { it.id }
            val pinnedUpdates = all.filter { it.id in pinnedIds }
            if (pinnedUpdates.isNotEmpty()) {
                sm.updateShortcuts(pinnedUpdates)
            }
        }
    }

    private fun buildShortcut(
        app: Context,
        id: String,
        labels: WatchShortcutSpec.Labels,
        iconRes: Int,
        action: String,
    ): ShortcutInfo {
        val intent = Intent(app, WatchToggleActivity::class.java).apply {
            this.action = action
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return ShortcutInfo.Builder(app, id)
            .setShortLabel(labels.shortLabel)
            .setLongLabel(labels.longLabel)
            .setIcon(Icon.createWithResource(app, iconRes))
            .setIntent(intent)
            .build()
    }
}

/**
 * 앱 아이콘 롱프레스 단축키에서 호출되는 무화면 액티비티.
 * 본체 화면을 띄우지 않고 보고 모드 또는 호출 대기를 조용히 토글한 뒤 짧은 Toast 로 결과를 알리고 즉시 종료한다.
 */
class WatchToggleActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = applicationContext
        when (intent?.action) {
            WatchShortcutSpec.ACTION_TOGGLE_WATCH -> {
                val wasOn = Watch.isOn(app)
                val outcome = WatchShortcutSpec.toggleOutcome(wasOn = wasOn, linked = AgentWorld.load(app) != null)
                when (outcome) {
                    WatchShortcutSpec.ToggleOutcome.TURNED_OFF -> Watch.stop(app)
                    WatchShortcutSpec.ToggleOutcome.TURNED_ON -> Watch.start(app)
                    WatchShortcutSpec.ToggleOutcome.NOT_LINKED -> WatchShortcuts.sync(app)
                }
                Diagnostics.log(app, "▶ shortcut watch toggle: $outcome")
                Toast.makeText(app, outcome.toast, Toast.LENGTH_SHORT).show()
            }
            WatchShortcutSpec.ACTION_TOGGLE_WAKE_WORD -> {
                val wasOn = WakeWord.isEnabled(app)
                val hasMic = app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                val outcome = WatchShortcutSpec.wakeToggleOutcome(wasOn = wasOn, hasMicPermission = hasMic)
                when (outcome) {
                    WatchShortcutSpec.WakeToggleOutcome.TURNED_OFF -> {
                        WakeWord.setEnabled(app, false)
                        WakeWordService.stop(app)
                    }
                    WatchShortcutSpec.WakeToggleOutcome.TURNED_ON -> {
                        WakeWord.setEnabled(app, true)
                        WakeWordService.start(app)
                    }
                    WatchShortcutSpec.WakeToggleOutcome.NO_MIC_PERMISSION -> WatchShortcuts.sync(app)
                }
                Diagnostics.log(app, "▶ shortcut wakeword toggle: $outcome")
                Toast.makeText(app, outcome.toast, Toast.LENGTH_SHORT).show()
            }
        }
        finish()
    }
}
