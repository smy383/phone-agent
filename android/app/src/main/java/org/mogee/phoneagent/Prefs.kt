package org.mogee.phoneagent

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * 접속 설정(서버 주소·토큰)은 files/config.json 에 둔다.
 * 다른 앱이 인텐트로 주소를 바꿔 이 폰 조작권을 가로채지 못하게, 외부 입력(인텐트 extras)은 받지 않는다.
 * 예외: EnrollReceiver(adb 셸만 보낼 수 있는 DUMP 권한 요구) — 다른 폰이 USB 로 등록할 때.
 * 개발 중엔 맥에서 `adb shell run-as` 로 파일을 써 넣고, 폰 화면에서도 직접 입력할 수 있다.
 */
data class LinkConfig(val url: String, val token: String) {
    val valid: Boolean get() {
        val u = android.net.Uri.parse(url)
        return u.scheme == "wss" && !u.host.isNullOrBlank() && u.path == "/ws"
    }
}

object Prefs {
    private fun file(ctx: Context) = File(ctx.filesDir, "config.json")

    fun load(ctx: Context): LinkConfig? = try {
        val j = JSONObject(file(ctx).readText())
        LinkConfig(j.getString("url").trim(), j.getString("token").trim()).takeIf { it.valid && it.token.length >= 32 }
    } catch (_: Exception) { null }

    fun save(ctx: Context, cfg: LinkConfig) {
        val f = file(ctx)
        val tmp = File(f.parentFile, "config.json.tmp")
        tmp.writeText(JSONObject().put("url", cfg.url).put("token", cfg.token).toString())
        tmp.renameTo(f)
    }

    private fun sp(ctx: Context) = ctx.getSharedPreferences("agent", Context.MODE_PRIVATE)

    /** 사용자가 멈춤 버튼을 눌렀는지 — 재부팅해도 유지(앱 화면에서만 풀 수 있다) */
    fun isPaused(ctx: Context) = sp(ctx).getBoolean("paused", false)
    fun setPaused(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("paused", v).apply()
}
