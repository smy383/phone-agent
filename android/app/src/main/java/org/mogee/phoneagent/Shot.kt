package org.mogee.phoneagent

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 화면 전체 스크린샷(상태바·알림 포함 — 차단 없음, 사용자 결정 12/5) → 긴 변 1280 JPEG */
object Shot {
    private val exec = Executors.newSingleThreadExecutor()

    fun take(svc: AgentService, recheck: () -> Unit): JSONObject {
        if (android.os.Build.VERSION.SDK_INT < 30) {   // 안드로이드 8~10 — 화면 녹화 권한으로
            recheck(); val b = Capture.take(svc); recheck(); return encode(b)
        }
        return takeModern(svc, recheck)
    }

    @android.annotation.TargetApi(30)
    private fun takeModern(svc: AccessibilityService, recheck: () -> Unit): JSONObject {
        repeat(3) { attempt ->
            recheck()
            val latch = CountDownLatch(1)
            var bmp: Bitmap? = null
            var err = 0
            svc.takeScreenshot(android.view.Display.DEFAULT_DISPLAY, exec, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                    val hw = Bitmap.wrapHardwareBuffer(r.hardwareBuffer, r.colorSpace)
                    bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                    hw?.recycle(); r.hardwareBuffer.close()
                    latch.countDown()
                }
                override fun onFailure(code: Int) { err = code; latch.countDown() }
            })
            latch.await(5, TimeUnit.SECONDS)
            val b = bmp
            if (b != null) { recheck(); return encode(b) }
            // 연속 촬영 간격 제한(약 1/3초)이면 잠깐 쉬고 다시
            if (err == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && attempt < 2) Thread.sleep(400)
            else throw IllegalStateException("스크린샷 실패(코드 $err)")
        }
        throw IllegalStateException("스크린샷 실패")
    }

    private fun encode(src: Bitmap): JSONObject {
        val long = maxOf(src.width, src.height)
        val scale = if (long > 1280) 1280f / long else 1f
        val b = if (scale < 1f) Bitmap.createScaledBitmap(src, (src.width * scale).toInt(), (src.height * scale).toInt(), true) else src
        val bos = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.JPEG, 70, bos)
        val res = JSONObject()
            .put("jpeg", Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP))
            .put("width", b.width).put("height", b.height)
            // 화면 좌표 = 창 왼쪽 위 + 이미지 좌표 × scale
            .put("left", 0).put("top", 0)
            .put("scale", src.width.toDouble() / b.width)
        if (b !== src) b.recycle()
        src.recycle()
        return res
    }
}
