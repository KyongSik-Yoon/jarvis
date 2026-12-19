package com.ksyoon.jarvis

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView

/**
 * 자비스 공통 다크 시안 HUD 스타일. 설정·진단·목소리 창이 메인 HUD 와 한 앱처럼 이어지게 한다.
 */
object HudTheme {
    const val SURFACE = 0xFF081219.toInt()
    const val SURFACE_ALT = 0xFF0C1A24.toInt()
    const val DIALOG_BG = 0xFF071118.toInt()
    const val TERMINAL_BG = 0xFF040A0E.toInt()
    const val SWITCH_OFF_TRACK = 0xFF1F303B.toInt()
    const val SWITCH_OFF_THUMB = 0xFF7D97A0.toInt()

    /** 상태바·내비바를 투명하게 하고 어두운 바탕에 맞는 밝은 아이콘을 쓴다. */
    fun edgeToEdge(window: Window) {
        // setContentView 전에는 DecorView 가 아직 없어 getInsetsController() 가 NPE 를 낸다. 먼저 확보한다.
        window.decorView
        @Suppress("DEPRECATION")
        window.setDecorFitsSystemWindows(false)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        window.isNavigationBarContrastEnforced = false
        window.insetsController?.setSystemBarsAppearance(
            0,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
        )
    }

    /**
     * 활성 대화 진행 중(듣기·전송 대기·전송 중·답 기다림·낭독·이어 듣기 대기)에 화면 자동 꺼짐을 막기 위해 창에 [WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON] 을 동기화한다.
     * 창이 화면에 보일 때만 효력이 있고 숨겨지면 시스템이 즉시 푼다(꺼진 화면을 강제로 켜지 않는다).
     */
    fun setKeepScreenOn(window: Window?, on: Boolean) {
        val w = window ?: return
        val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        val has = (w.attributes.flags and flag) != 0
        if (has == on) return
        if (on) w.addFlags(flag) else w.clearFlags(flag)
    }

    /** 뒤로 버튼과 영문 코드·한글 제목이 놓인 상단 헤더 바. 뒤로를 누르면 [onBack](기본은 화면 닫기). */
    fun header(activity: Activity, code: String, title: String, onBack: () -> Unit = { activity.finish() }): View {
        val dp = activity.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, px(4), 0, px(12))
        }
        val back = TextView(activity).apply {
            text = "←"
            textSize = 18f
            setTextColor(HudColors.CYAN)
            gravity = Gravity.CENTER
            background = rippleRounded(dp, HudColors.alpha(HudColors.CYAN, 0.08f), HudColors.alpha(HudColors.CYAN, 0.35f), 10f)
            contentDescription = "뒤로"
            isClickable = true
            setOnClickListener { onBack() }
        }
        bar.addView(back, LinearLayout.LayoutParams(px(40), px(40)))
        val titles = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(12), 0, 0, 0)
        }
        titles.addView(TextView(activity).apply {
            text = "JARVIS  /  $code"
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.28f
            setTextColor(HudColors.alpha(HudColors.CYAN, 0.78f))
            includeFontPadding = false
        })
        titles.addView(TextView(activity).apply {
            text = title
            textSize = 20f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(HudColors.ICE)
            setPadding(0, px(2), 0, 0)
            includeFontPadding = false
        })
        bar.addView(titles, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(accentRule(activity))
        }
    }

    /** 메인 HUD 의 PC SESSIONS 선과 같은 2단 시안 구분선. */
    fun accentRule(ctx: Context): View {
        val dp = ctx.resources.displayMetrics.density
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(View(ctx).apply { setBackgroundColor(HudColors.alpha(HudColors.CYAN, 0.85f)) },
                LinearLayout.LayoutParams((28 * dp).toInt(), (2 * dp).toInt()))
            addView(View(ctx).apply { setBackgroundColor(HudColors.alpha(HudColors.CYAN, 0.16f)) },
                LinearLayout.LayoutParams(0, (1 * dp).toInt(), 1f).apply { gravity = Gravity.CENTER_VERTICAL })
        }
    }

    /** 영문 태그 + 한글 제목으로 이뤄진 섹션 머리말. */
    fun sectionHeader(ctx: Context, code: String, label: String): View {
        val dp = ctx.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(2), px(18), px(2), px(8))
            addView(TextView(ctx).apply {
                text = code
                textSize = 9.5f
                typeface = Typeface.MONOSPACE
                letterSpacing = 0.24f
                setTextColor(HudColors.alpha(HudColors.CYAN, 0.8f))
                includeFontPadding = false
            })
            addView(TextView(ctx).apply {
                text = "  ·  $label"
                textSize = 13f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(HudColors.ICE)
                includeFontPadding = false
            })
        }
    }

    /** 둥근 다크 시안 테두리 카드. */
    fun card(ctx: Context, padDp: Int = 14): LinearLayout {
        val dp = ctx.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(SURFACE)
                cornerRadius = 14 * dp
                setStroke((1 * dp).toInt(), HudColors.alpha(HudColors.CYAN, 0.22f))
            }
            setPadding(px(padDp), px(padDp), px(padDp), px(padDp))
        }
    }

    /** 카드 안의 은은한 구분선. */
    fun divider(ctx: Context, verticalMarginDp: Int = 12): View {
        val dp = ctx.resources.displayMetrics.density
        return View(ctx).apply {
            setBackgroundColor(HudColors.alpha(HudColors.CYAN, 0.12f))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, (1 * dp).toInt()).apply {
                topMargin = (verticalMarginDp * dp).toInt()
                bottomMargin = (verticalMarginDp * dp).toInt()
            }
        }
    }

    /** HUD 톤의 둥근 버튼. [primary] 는 시안 틴트 강조, false 는 어두운 보조 버튼. */
    fun button(ctx: Context, label: String, primary: Boolean = false, compact: Boolean = false, onClick: () -> Unit): Button {
        val dp = ctx.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val fill = if (primary) HudColors.alpha(HudColors.CYAN, 0.14f) else SURFACE_ALT
        val stroke = if (primary) HudColors.alpha(HudColors.CYAN, 0.55f) else HudColors.alpha(HudColors.CYAN, 0.24f)
        return Button(ctx).apply {
            text = label
            isAllCaps = false
            textSize = if (compact) 12.5f else 13.5f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(if (primary) HudColors.ICE else HudColors.alpha(HudColors.ICE, 0.9f))
            background = rippleRounded(dp, fill, stroke, 10f)
            stateListAnimator = null
            minHeight = px(if (compact) 38 else 44)
            minimumHeight = px(if (compact) 38 else 44)
            setPadding(px(12), px(if (compact) 6 else 10), px(12), px(if (compact) 6 else 10))
            setOnClickListener { onClick() }
        }
    }

    /** 버튼 둘을 같은 너비로 나란히 둔다(사이에 여백). */
    fun buttonRow(ctx: Context, left: View, right: View, topMarginDp: Int = 10): LinearLayout {
        val dp = ctx.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(topMarginDp) }
            addView(left, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = px(5) })
            addView(right, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = px(5) })
        }
    }

    /** 시안 틴트 스위치. 켬=청록, 끔=어두운 슬레이트로 테마를 맞춘다. */
    fun styleSwitch(sw: Switch) {
        sw.setTextColor(HudColors.ICE)
        sw.thumbTintList = ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(HudColors.alpha(HudColors.DIM, 0.4f), HudColors.ICE, SWITCH_OFF_THUMB),
        )
        sw.trackTintList = ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(HudColors.alpha(SWITCH_OFF_TRACK, 0.5f), HudColors.alpha(HudColors.CYAN, 0.72f), SWITCH_OFF_TRACK),
        )
    }

    fun styleSeekBar(bar: SeekBar) {
        val cyan = ColorStateList.valueOf(HudColors.CYAN)
        bar.thumbTintList = ColorStateList.valueOf(HudColors.ICE)
        bar.progressTintList = cyan
        bar.progressBackgroundTintList = ColorStateList.valueOf(SWITCH_OFF_TRACK)
    }

    fun styleRadio(rb: RadioButton) {
        rb.setTextColor(HudColors.ICE)
        rb.buttonTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(HudColors.CYAN, HudColors.DIM),
        )
    }

    fun styleInput(ctx: Context, edit: EditText) {
        val dp = ctx.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        edit.setTextColor(HudColors.ICE)
        edit.setHintTextColor(HudColors.alpha(HudColors.DIM, 0.7f))
        edit.textSize = 14f
        edit.typeface = Typeface.MONOSPACE
        edit.background = GradientDrawable().apply {
            setColor(TERMINAL_BG)
            cornerRadius = 10 * dp
            setStroke((1 * dp).toInt(), HudColors.alpha(HudColors.CYAN, 0.4f))
        }
        edit.setPadding(px(12), px(10), px(12), px(10))
    }

    /** AlertDialog 에 다크 시안 패널과 버튼 색을 입힌다. */
    fun styleDialog(ctx: Context, dialog: AlertDialog) {
        val dp = ctx.resources.displayMetrics.density
        dialog.window?.setBackgroundDrawable(GradientDrawable().apply {
            setColor(DIALOG_BG)
            cornerRadius = 18 * dp
            setStroke((1 * dp).toInt(), HudColors.alpha(HudColors.CYAN, 0.35f))
        })
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(HudColors.CYAN)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(HudColors.DIM)
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(HudColors.AMBER)
    }

    fun rippleRounded(dp: Float, fill: Int, stroke: Int, radiusDp: Float): RippleDrawable {
        val content = GradientDrawable().apply {
            setColor(fill)
            cornerRadius = radiusDp * dp
            setStroke((1 * dp).toInt(), stroke)
        }
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = radiusDp * dp
        }
        return RippleDrawable(ColorStateList.valueOf(HudColors.alpha(HudColors.CYAN, 0.25f)), content, mask)
    }
}
