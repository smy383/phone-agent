package org.mogee.phoneagent

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.app.Notification

/**
 * 작업 결과를 이 기기의 알림으로 보여 준다(12/12 사용자 결정 — 화면 위 카드 대신).
 * 알림을 못 쓰면(권한 없음·꺼 둠) false 를 돌려 주고, 부른 쪽이 카드로 대신 보여 준다.
 */
object ResultNotify {
    private const val CHANNEL = "task_result"

    fun canPost(ctx: Context): Boolean {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return false
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        if (!nm.areNotificationsEnabled()) return false
        ensureChannel(nm)
        return nm.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun ensureChannel(nm: NotificationManager) {
        if (nm.getNotificationChannel(CHANNEL) != null) return
        nm.createNotificationChannel(NotificationChannel(CHANNEL, tr("AI 작업 결과", "AI task results"), NotificationManager.IMPORTANCE_DEFAULT)
            .apply { description = tr("AI 에게 시킨 일이 끝나면 결과를 알려 줘요", "Tells you the result when an AI task finishes") })
    }

    /** 성공하면 true. key 가 같으면 같은 알림을 바꿔 쓴다(작업마다 하나). */
    fun post(ctx: Context, key: String, title: String, body: String): Boolean = try {
        if (!canPost(ctx)) false else {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            val open = PendingIntent.getActivity(ctx, 0,
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val text = body.take(1500)
            val n = Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(text.lineSequence().firstOrNull { it.isNotBlank() } ?: "")
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setAutoCancel(true)
                .setShowWhen(true)
                .build()
            nm.notify("result", key.hashCode(), n)
            true
        }
    } catch (_: Exception) { false }
}
