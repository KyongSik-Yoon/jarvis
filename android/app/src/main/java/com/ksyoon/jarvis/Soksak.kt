package com.ksyoon.jarvis

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings

/** 받아쓰기를 맡기는 속삭: 어느 것을 부를지와, 부를 수 있는 상태인지. */
object Soksak {
    /** 폰에 쓰는 속삭과, 그 옆에 따로 깐 시험용 속삭(`-Psoksak.idSuffix=.lab`). */
    const val MAIN = "io.github.kyongsikyoon.soksak"
    const val LAB = "io.github.kyongsikyoon.soksak.lab"
    const val SERVICE = "com.voicerewriter.SoksakRecognitionService"

    /** 저장 이름은 앞선 판과 같게 둔다: 바꾸면 폰에 고른 값이 사라진다. */
    private const val PREFS = "lab"

    /**
     * 부를 속삭. 고른 것이 없으면 인식 서비스가 보이는 것 중 폰에 쓰는 속삭을 먼저 쓴다.
     * 속삭은 그 서비스를 꺼 둔 채로 깔린다: 속삭 설정의 "다른 앱에서 받아쓰기"를 켜야 여기서 보인다.
     */
    fun target(ctx: Context): String =
        prefs(ctx).getString("target", null)?.takeIf { installed(ctx, it) }
            ?: listOf(MAIN, LAB).firstOrNull { installed(ctx, it) }
            ?: MAIN

    fun setTarget(ctx: Context, pkg: String) = prefs(ctx).edit().putString("target", pkg).apply()

    fun component(pkg: String) = ComponentName(pkg, SERVICE)

    /** 그 속삭의 인식 서비스가 보이는지(깔려 있고, 속삭 설정에서 켜져 있는지). */
    fun installed(ctx: Context, pkg: String): Boolean =
        ctx.packageManager.resolveService(Intent("android.speech.RecognitionService").setComponent(component(pkg)), 0) != null

    /** 시스템의 기본 음성 인식기(설정값). 읽지 못하면 null. */
    fun defaultRecognizer(ctx: Context): ComponentName? = runCatching {
        Settings.Secure.getString(ctx.contentResolver, "voice_recognition_service")?.let(ComponentName::unflattenFromString)
    }.getOrNull()

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
