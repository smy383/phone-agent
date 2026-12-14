package org.mogee.phoneagent

import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * AI 가 조작하는 동안 화면 위에 '🤖 AI 조작 중 [멈춤]' 띠를 띄운다(접근성 오버레이라 권한 불필요).
 * 멈춤을 누르면 모든 명령이 거부되고, 폰 앱 화면에서만 다시 켤 수 있다.
 */
class Overlay(private val svc: AgentService) {
    private val main = Handler(Looper.getMainLooper())
    private val wm = svc.getSystemService(WindowManager::class.java)
    private var view: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var attached = false
    // 작업이 도는 동안엔 띠(멈춤 버튼)를 계속 보이게
    private val hide: Runnable = object : Runnable {
        override fun run() { if (TaskState.state == "running") main.postDelayed(this, 3000) else remove() }
    }

    private fun dp(v: Int) = (v * svc.resources.displayMetrics.density).toInt()

    /** 명령이 올 때마다 호출 — 띠를 보이고 6초 뒤 숨김 */
    fun touch(label: String) = main.post {
        if (view == null) add()
        (view?.getChildAt(0) as? TextView)?.text = tr("🤖 AI 조작 중", "🤖 AI is operating") + " · $label"
        main.removeCallbacks(hide)
        main.postDelayed(hide, 6000)
    }

    /**
     * 제스처 하는 동안 띠를 화면에서 아예 떼어 둔다(12/5 실측: 터치 통과 플래그만으론 늦게 반영돼
     * 띠 아래 '옮기기' 버튼 첫 탭이 막힘). 뗀 뒤 잠깐 기다려 입력 시스템에 반영되게 한다.
     */
    fun passThrough(on: Boolean) {
        val latch = CountDownLatch(1)
        var changed = false
        main.post {
            val v = view; val p = params
            if (v != null && p != null) {
                try {
                    if (on && attached) { wm.removeViewImmediate(v); attached = false; changed = true }
                    else if (!on && !attached) { wm.addView(v, p); attached = true }
                } catch (_: Exception) { }
            }
            latch.countDown()
        }
        latch.await(1, TimeUnit.SECONDS)
        if (changed) Thread.sleep(80)
    }

    private fun add() {
        val bg = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(Color.argb(220, 20, 20, 20)) }
        val label = TextView(svc).apply {
            setTextColor(Color.WHITE); textSize = 11f; setPadding(dp(10), dp(3), dp(6), dp(3))
            // 글이 길어도 '멈춤' 버튼이 밀려나지 않게 한 줄 + 말줄임(12/5 실측: 긴 질문 글에 버튼이 잘림)
            maxWidth = dp(120); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val stop = TextView(svc).apply {
            text = tr("멈춤", "Stop"); setTextColor(Color.WHITE); textSize = 11f
            setPadding(dp(10), dp(3), dp(10), dp(3))
            background = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(Color.rgb(220, 50, 50)) }
            setOnClickListener {
                Prefs.setPaused(svc, true)
                Hw.quiet(svc)
                svc.cancelTask()
                ActionLog.add(svc, tr("사용자 멈춤", "Stopped by user"))
                remove()
            }
        }
        val row = LinearLayout(svc).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = bg; addView(label); addView(stop)
        }
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            // 상태 표시줄(시계·아이콘 줄) 왼쪽에 — 앱 버튼을 가리지 않게(가운데 카메라 구멍은 피함)
            gravity = Gravity.TOP or Gravity.START; x = dp(6)
            val id = svc.resources.getIdentifier("status_bar_height", "dimen", "android")
            val sb = if (id > 0) svc.resources.getDimensionPixelSize(id) else dp(32)
            y = ((sb - dp(24)) / 2).coerceAtLeast(0)
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                fitInsetsTypes = 0   // 상태 표시줄 아래로 밀리지 않게(12/5 실측: 안 하면 앱 제목 줄을 가림)
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        try { wm.addView(row, p); view = row; params = p; attached = true } catch (_: Exception) { }
    }

    fun remove() {
        main.removeCallbacks(hide)
        view?.let { if (attached) try { wm.removeView(it) } catch (_: Exception) { } }
        view = null; params = null; attached = false
    }
}
