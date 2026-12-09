package com.ksyoon.jarvis

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Bundle
import android.widget.Toast

/** App Shortcut 표시 문구와 토글 결과의 순수 규칙(JVM 단위 테스트 대상). */
object WatchShortcutSpec {
    const val SHORTCUT_ID = "toggle_watch"
    const val ACTION_TOGGLE_WATCH = "com.ksyoon.jarvis.ACTION_TOGGLE_WATCH"

    data class Labels(val shortLabel: String, val longLabel: String)

    enum class ToggleOutcome(val toast: String, val nowOn: Boolean) {
        TURNED_OFF("보고 모드를 껐습니다", false),
        TURNED_ON("보고 모드를 켰습니다", true),
        NOT_LINKED("Agent World 연결이 필요합니다", false),
    }

    /** 현재 보고 모드 상태([watching])가 메뉴 이름에 드러나도록 짧은/긴 라벨을 만든다. */
    fun labels(watching: Boolean): Labels = if (watching) {
        Labels(shortLabel = "보고 끄기 (켜짐)", longLabel = "보고 모드 끄기 · 현재 켜짐")
    } else {
        Labels(shortLabel = "보고 켜기 (꺼짐)", longLabel = "보고 모드 켜기 · 현재 꺼짐")
    }

    /** 토글 시점의 현재 상태([wasOn])와 서버 연결 여부([linked])로 결과를 결정한다. */
    fun toggleOutcome(wasOn: Boolean, linked: Boolean): ToggleOutcome = when {
        wasOn -> ToggleOutcome.TURNED_OFF
        linked -> ToggleOutcome.TURNED_ON
        else -> ToggleOutcome.NOT_LINKED
    }
}

/**
 * 안드로이드 앱 아이콘 롱프레스 메뉴(App Shortcuts)에 보고 모드 토글 단축키를 등록·동기화한다.
 * 보고 모드가 켜지거나 꺼질 때마다 라벨과 아이콘을 갱신해 현재 상태가 메뉴에 바로 드러나게 한다.
 */
object WatchShortcuts {
    fun sync(ctx: Context) {
        val app = ctx.applicationContext
        val sm = app.getSystemService(ShortcutManager::class.java) ?: return
        val watching = Watch.isOn(app)
        val labels = WatchShortcutSpec.labels(watching)
        val iconRes = if (watching) R.drawable.ic_shortcut_watch_on else R.drawable.ic_shortcut_watch_off
        val intent = Intent(app, WatchToggleActivity::class.java).apply {
            action = WatchShortcutSpec.ACTION_TOGGLE_WATCH
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val info = ShortcutInfo.Builder(app, WatchShortcutSpec.SHORTCUT_ID)
            .setShortLabel(labels.shortLabel)
            .setLongLabel(labels.longLabel)
            .setIcon(Icon.createWithResource(app, iconRes))
            .setIntent(intent)
            .build()
        runCatching {
            sm.setDynamicShortcuts(listOf(info))
            // 사용자가 홈 화면에 단축키를 고정(pinned)해 둔 경우에도 상태 라벨·아이콘을 함께 갱신한다.
            if (sm.pinnedShortcuts.any { it.id == WatchShortcutSpec.SHORTCUT_ID }) {
                sm.updateShortcuts(listOf(info))
            }
        }
    }
}

/**
 * 앱 아이콘 롱프레스 단축키에서 호출되는 무화면 액티비티.
 * 본체 화면을 띄우지 않고 보고 모드만 조용히 토글한 뒤 짧은 Toast 로 결과를 알리고 즉시 종료한다.
 */
class WatchToggleActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = applicationContext
        if (intent?.action == WatchShortcutSpec.ACTION_TOGGLE_WATCH) {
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
        finish()
    }
}
