package org.mogee.phoneagent

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager

/**
 * 화면이 꺼져 있으면 켠다(0.3.6) — 잠금이 없는 폰은 켜자마자 조작할 수 있다.
 * 잠금이 걸린 폰(메인폰 등)은 켜도 잠금 화면에서 멈추므로 사람에게 풀어 달라고 거절한다.
 */
object Wake {
    @Suppress("DEPRECATION")
    fun ensure(ctx: Context, stillOk: (() -> Unit)? = null) {
        onAndDismiss(ctx, stillOk)
        if (ctx.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
            throw IllegalStateException("잠금 화면이라 조작 못 함 — 사람이 잠금을 풀어야 함")
    }

    /** 화면을 켜고, 밀기(슬라이드)만 하는 잠금이면 걷어 낸다(0.5.5). 비밀번호·PIN·패턴 잠금은 그대로 둔다(거절은 부르는 쪽이) */
    fun onAndDismiss(ctx: Context, stillOk: (() -> Unit)? = null) {
        on(ctx)
        val km = ctx.getSystemService(KeyguardManager::class.java)
        if (!km.isKeyguardLocked || km.isKeyguardSecure) return
        // 메인 스레드(업데이트 수신기)에서 기다리면 투명 화면이 못 떠서 그대로 막힌다 → 거기선 걷지 않는다
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return
        // 1) 정식 해제 요청 — 잠금 위에 뜨는 투명 화면에서 requestDismissKeyguard
        WakeActivity.requestedAt = System.currentTimeMillis()
        ctx.startActivity(android.content.Intent(ctx, WakeActivity::class.java)
            .putExtra(WakeActivity.EXTRA_DISMISS, true)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION))
        var i = 0
        while (km.isKeyguardLocked && i++ < 30) Thread.sleep(100)
        // 투명 화면이 닫힐 때까지 먼저 기다린다(밀기가 그 화면·늦게 걷힌 홈에 떨어지지 않게)
        i = 0
        while (WakeActivity.showing && i++ < 30) Thread.sleep(100)
        // 2) 안 걷혔으면 화면 아래에서 위로 밀기 — 바로 전에 다시 확인: 여전히 잠김·비보안·맨 앞이 잠금 화면(systemui)·멈춤/연결 그대로
        if (km.isKeyguardLocked && !km.isKeyguardSecure && ctx is AgentService
            && ctx.foregroundPackage() == Guard.SYSTEM_UI) {
            stillOk?.invoke()
            swipeUp(ctx)
        }
        i = 0
        while (km.isKeyguardLocked && i++ < 20) Thread.sleep(100)
        // 투명 화면이 닫힐 때까지(이 앱 화면이 맨 앞이면 조작 명령이 거부된다)
        i = 0
        while (WakeActivity.showing && i++ < 30) Thread.sleep(100)
        Thread.sleep(300)
        if (!km.isKeyguardLocked) ActionLog.add(ctx, tr("밀기 잠금 풂", "Swipe lock dismissed"))
    }

    private fun swipeUp(svc: android.accessibilityservice.AccessibilityService) {
        val m = svc.resources.displayMetrics
        val path = android.graphics.Path().apply {
            moveTo(m.widthPixels / 2f, m.heightPixels * 0.85f); lineTo(m.widthPixels / 2f, m.heightPixels * 0.25f)
        }
        val g = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 300)).build()
        svc.dispatchGesture(g, null, null)
        Thread.sleep(700)
    }

    /** 화면만 켠다(잠금은 따지지 않음) */
    @Suppress("DEPRECATION")
    fun on(ctx: Context) {
        val pm = ctx.getSystemService(PowerManager::class.java)
        if (!pm.isInteractive) {
            val wl = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE, "phoneagent:wake")
            wl.acquire(10_000)   // 켜는 신호만 — 그 뒤는 폰의 화면 꺼짐 시간 설정대로
            var i = 0
            while (!pm.isInteractive && i++ < 20) Thread.sleep(100)
            Thread.sleep(400)   // 화면이 그려질 틈
            if (wl.isHeld) wl.release()
            if (!pm.isInteractive) {
                // 13+ 는 웨이크락이 화면을 못 켠다 → 화면을 켜는 투명 화면을 잠깐 띄운다
                WakeActivity.requestedAt = System.currentTimeMillis()
                ctx.startActivity(android.content.Intent(ctx, WakeActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION))
                i = 0
                while (!pm.isInteractive && i++ < 30) Thread.sleep(100)
                // 투명 화면이 닫힐 때까지(이 앱 화면이 맨 앞이면 조작 명령이 거부된다) + 원래 화면이 돌아올 틈
                i = 0
                Thread.sleep(300)
                while (WakeActivity.showing && i++ < 40) Thread.sleep(100)
                Thread.sleep(400)
                if (pm.isInteractive && WakeActivity.showing) throw IllegalStateException("화면을 켜는 중 — 잠시 뒤 다시 보낼 것")
            }
            if (!pm.isInteractive) throw IllegalStateException("화면을 켜지 못함")
            ActionLog.add(ctx, tr("화면 켬", "Screen on"))
        }
    }
}
