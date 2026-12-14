package org.mogee.phoneagent

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 안드로이드 10 이하 스크린샷 — 접근성 takeScreenshot 이 11부터라 '화면 녹화 권한'(MediaProjection)으로 찍는다.
 * 권한은 폰을 켤 때마다 한 번 필요 → 없으면 투명 화면으로 요청하고 시스템 확인 창을 접근성으로 직접 눌러 받는다
 * ('다시 표시 안 함'도 체크 → 다음부터는 창 없이 바로 허용).
 */
object Capture {
    @Volatile private var projection: MediaProjection? = null
    private val thread = HandlerThread("capture").apply { start() }
    private val handler = Handler(thread.looper)

    val ready get() = projection != null

    /** 우리가 요청한 동안만 결과·확인 창 누르기를 받는다(늦게 온 승인·남의 창 방지) */
    @Volatile private var pendingUntil = 0L
    @Volatile var activityWaiting = false
    fun expect(ms: Long) { pendingUntil = System.currentTimeMillis() + ms }
    private fun pending() = System.currentTimeMillis() < pendingUntil

    fun stop() { projection?.stop(); projection = null }

    /** CaptureActivity 가 권한을 받으면 부른다 */
    fun granted(ctx: Context, code: Int, data: Intent) {
        if (!pending()) return
        pendingUntil = 0
        val mgr = ctx.getSystemService(MediaProjectionManager::class.java)
        val p = mgr.getMediaProjection(code, data) ?: return
        projection?.stop()
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { if (projection === p) projection = null }
        }, handler)
        projection = p
    }

    fun take(svc: AgentService): Bitmap {
        // 안드로이드 10 은 화면 녹화에 전용 포그라운드 서비스가 필요 — 안드로이드 8~9 만 지원
        if (android.os.Build.VERSION.SDK_INT == 29) throw IllegalStateException("안드로이드 10 은 스크린샷 미지원(화면 글자 읽기로 대신)")
        val p = projection ?: requestAndWait(svc)
        val size = Point().also { svc.getSystemService(WindowManager::class.java).defaultDisplay.getRealSize(it) }
        val w = size.x; val h = size.y
        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        val latch = CountDownLatch(1)
        var out: Bitmap? = null
        var closed = false   // handler 스레드에서만 읽고 씀 — 정리도 같은 스레드로 보내 충돌 방지
        reader.setOnImageAvailableListener({ r ->
            if (closed) return@setOnImageAvailableListener
            val img = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            try {
                if (out == null) {
                    val plane = img.planes[0]
                    val rowPx = plane.rowStride / plane.pixelStride
                    val full = Bitmap.createBitmap(rowPx, h, Bitmap.Config.ARGB_8888)
                    full.copyPixelsFromBuffer(plane.buffer)
                    out = if (rowPx == w) full else Bitmap.createBitmap(full, 0, 0, w, h).also { full.recycle() }
                    latch.countDown()
                }
            } catch (_: Exception) {
            } finally { try { img.close() } catch (_: Exception) { } }
        }, handler)
        var vd: android.hardware.display.VirtualDisplay? = null
        try {
            vd = p.createVirtualDisplay("phone-agent-shot", w, h, svc.resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, handler)
            if (!latch.await(4, TimeUnit.SECONDS)) throw IllegalStateException("스크린샷 실패(화면 녹화에서 그림이 안 옴)")
        } finally {
            val d = vd
            val cleaned = CountDownLatch(1)
            handler.post { closed = true; try { d?.release() } catch (_: Exception) { }; reader.close(); cleaned.countDown() }
            cleaned.await(2, TimeUnit.SECONDS)
        }
        return handlerRead { out } ?: throw IllegalStateException("스크린샷 실패")
    }

    private fun <T> handlerRead(f: () -> T): T? {
        var v: T? = null
        val l = CountDownLatch(1)
        handler.post { v = f(); l.countDown() }
        l.await(2, TimeUnit.SECONDS)
        return v
    }

    /** 권한 요청 화면을 띄우고 시스템 확인 창의 '지금 시작'을 누른다. 6초 안에 못 받으면 실패 */
    private fun requestAndWait(svc: AgentService): MediaProjection {
        expect(6000)
        svc.startActivity(Intent(svc, CaptureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
        val end = System.currentTimeMillis() + 6000
        var clicked = false
        while (System.currentTimeMillis() < end) {
            projection?.let { Thread.sleep(300); return it }   // 확인 창·투명 화면이 사라질 틈
            if (!clicked) clicked = clickConsent(svc)
            Thread.sleep(200)
        }
        throw IllegalStateException("화면 녹화 권한을 못 받음 — 폰 앱에서 '화면 캡처 허용'을 눌러 주세요(안드로이드 10 이하)")
    }

    private fun clickConsent(svc: AgentService): Boolean {
        // 우리 투명 화면이 결과를 기다리는 동안 뜬 창만 — 다른 앱의 화면 녹화 요청은 누르지 않는다
        if (!activityWaiting || !pending()) return false
        val roots = try { svc.windows.mapNotNull { it.root } } catch (_: Exception) { emptyList() }
        for (r in roots) {
            if (r.packageName?.toString() != "com.android.systemui") continue
            // 우리 앱 이름이 든 창(화면 녹화 확인 창)만 — 다른 시스템 창은 절대 누르지 않는다
            if (r.findAccessibilityNodeInfosByText(svc.getString(R.string.app_name)).isEmpty()) continue
            val ok = r.findAccessibilityNodeInfosByViewId("android:id/button1").firstOrNull() ?: continue
            // '다시 표시 안 함' 체크(있으면) → 다음부터 창 없이 허용
            findCheckable(r)?.let { if (!it.isChecked) it.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
            return ok.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        return false
    }

    private fun findCheckable(n: AccessibilityNodeInfo, depth: Int = 0): AccessibilityNodeInfo? {
        if (n.isCheckable) return n
        if (depth > 12) return null
        for (i in 0 until n.childCount) n.getChild(i)?.let { c -> findCheckable(c, depth + 1)?.let { return it } }
        return null
    }
}

/** 화면 녹화 권한만 받고 바로 닫히는 투명 화면 */
class CaptureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            Capture.activityWaiting = true
            startActivityForResult(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(), 1)
        }
    }

    override fun onDestroy() { Capture.activityWaiting = false; super.onDestroy() }

    @Deprecated("Activity 결과 API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        Capture.activityWaiting = false
        if (requestCode == 1 && resultCode == RESULT_OK && data != null) {
            try { Capture.granted(this, resultCode, data); ActionLog.add(this, tr("화면 캡처 권한 받음", "Screen capture allowed")) }
            catch (e: Exception) { ActionLog.add(this, tr("화면 캡처 권한 처리 실패: ", "Screen capture permission failed: ") + e.message) }
        }
        finish()
        overridePendingTransition(0, 0)
    }
}
