package org.mogee.phoneagent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings

/**
 * USB(adb)로 서버 주소·토큰 받기(0.5.0) — 다른 폰이 이 폰을 등록할 때 쓴다.
 * 매니페스트에서 android.permission.DUMP 를 요구한다: adb 셸(shell)은 이 권한이 있지만 일반 앱은 받을 수 없어,
 * 다른 앱이 몰래 주소를 바꿔 이 폰 조작권을 가로챌 수 없다. (화면 입력 외의 유일한 설정 통로)
 * 덧붙여 USB 디버깅이 켜져 있을 때만 받고, 이미 설정된 폰은 replace=true 일 때만 바꾼다(실수로 다른 이름에 덮어쓰기 방지).
 * 사용: am broadcast -n org.mogee.phoneagent/.EnrollReceiver -f 32 [--ez check true] | --es url … --es token … [--ez replace true]
 * 결과: 1=저장함(check 면 '설정 없음') · 4=이미 설정됨 · 2=형식 오류 · 3=저장 실패 · 5=USB 디버깅 꺼짐
 */
class EnrollReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        if (Settings.Global.getInt(ctx.contentResolver, Settings.Global.ADB_ENABLED, 0) != 1) { resultCode = 5; resultData = "adb-off"; return }
        val configured = Prefs.load(ctx) != null
        if (i.getBooleanExtra("check", false)) {
            resultCode = if (configured) 4 else 1; resultData = if (configured) "configured" else "empty"; return
        }
        if (configured && !i.getBooleanExtra("replace", false)) { resultCode = 4; resultData = "configured"; return }
        val c = LinkConfig(i.getStringExtra("url").orEmpty().trim(), i.getStringExtra("token").orEmpty().trim())
        if (!c.valid || c.token.length < 32) { resultCode = 2; resultData = "bad"; return }
        Prefs.save(ctx, c)
        if (Prefs.load(ctx) != c) { resultCode = 3; resultData = "save-failed"; return }
        AgentService.instance?.link?.restart()
        ActionLog.add(ctx, "USB 로 서버 설정 받음")
        resultCode = 1; resultData = "saved"
    }
}
