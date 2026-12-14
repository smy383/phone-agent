package org.mogee.phoneagent

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager

/**
 * 화면을 켜기만 하고 바로 닫히는 투명 화면(0.4.0).
 * 안드로이드 13+ 는 '화면 켜기' 특별 허용이 없으면 웨이크락으로 화면이 안 켜진다(플립3·15 실측) → 화면을 켜는 액티비티는 허용 없이 된다.
 */
class WakeActivity : Activity() {
    companion object {
        @Volatile var showing = false
        /** 켜 달라고 한 시각 — 한참 뒤에야 뜬 화면은 바로 닫는다(다음 탭의 맨 앞을 가로채지 않게) */
        @Volatile var requestedAt = 0L
        /** 밀기 잠금 걷어 내기도 할지(0.5.5) */
        const val EXTRA_DISMISS = "dismiss"
    }

    override fun onDestroy() { showing = false; super.onDestroy() }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (System.currentTimeMillis() - requestedAt > 4000) { finish(); return }
        showing = true
        if (Build.VERSION.SDK_INT >= 27) { setTurnScreenOn(true); setShowWhenLocked(true) }
        else window.addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        val dismiss = intent?.getBooleanExtra(EXTRA_DISMISS, false) == true
        val km = getSystemService(android.app.KeyguardManager::class.java)
        if (dismiss && km.isKeyguardLocked && !km.isKeyguardSecure) {
            // 비밀번호 없는 잠금만 — 보안 잠금이면 이 요청이 비밀번호 창을 띄우므로 부르지 않는다
            km.requestDismissKeyguard(this, object : android.app.KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() { if (!isFinishing) finish() }
                override fun onDismissError() { if (!isFinishing) finish() }
                override fun onDismissCancelled() { if (!isFinishing) finish() }
            })
            Handler(Looper.getMainLooper()).postDelayed({ if (!isFinishing) finish() }, 2500)
            return
        }
        Handler(Looper.getMainLooper()).postDelayed({ if (!isFinishing) finish() }, 1200)
    }
}
