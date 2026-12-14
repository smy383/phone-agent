package org.mogee.phoneagent

import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 작업 상태(앱 화면에서 보여 주기용) */
object TaskState {
    @Volatile var state: String = "-"
    @Volatile var text: String = ""
    @Volatile var id: String = ""
}

/**
 * 화면 위 카드 두 가지(접근성 오버레이 — 권한 불필요)
 *  - 묻기: AI 가 되돌릴 수 없는 동작 전에 '승인/거절'을 받는다
 *  - 결과: 알림을 못 쓰는 기기에서만 — 결과를 보여 주고, 누르면 닫힌다(보통은 ResultNotify 알림)
 */
class Cards(private val svc: AgentService) {
    private val main = Handler(Looper.getMainLooper())
    private val wm = svc.getSystemService(WindowManager::class.java)
    @Volatile private var resultView: View? = null
    @Volatile private var pendingAsk: CountDownLatch? = null
    @Volatile private var cancelledAsk = false

    /** 작업이 취소·종료되면 떠 있는 묻기 창을 '거절'로 닫는다 */
    fun cancelAsk() { cancelledAsk = true; pendingAsk?.countDown() }

    private fun dp(v: Int) = (v * svc.resources.displayMetrics.density).toInt()

    private fun card(): LinearLayout = LinearLayout(svc).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(16), dp(18), dp(14))
        background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(Color.argb(240, 25, 25, 30)) }
    }

    private fun text(s: String, size: Float) = TextView(svc).apply { text = s; textSize = size; setTextColor(Color.WHITE) }

    private fun button(s: String, color: Int, on: () -> Unit) = TextView(svc).apply {
        text = s; textSize = 15f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        setPadding(dp(18), dp(10), dp(18), dp(10))
        background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(color) }
        setOnClickListener { on() }
    }

    private fun params(gravity: Int) = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply { this.gravity = gravity; x = 0; y = dp(120); horizontalMargin = 0.04f }

    /** 명령 스레드에서 호출 — 사람이 누를 때까지(최대 3분) 기다린다 */
    fun ask(question: String): String {
        val latch = CountDownLatch(1)
        pendingAsk = latch; cancelledAsk = false
        var answer = "시간 초과(3분 동안 응답 없음) — 거절로 볼 것"
        var view: View? = null
        main.post {
            val c = card()
            c.addView(text(tr("🤖 AI 가 확인을 요청해요", "🤖 The AI asks for your approval"), 13f))
            c.addView(text(question, 17f).apply { setPadding(0, dp(8), 0, dp(14)) })
            val row = LinearLayout(svc).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
            row.addView(button(tr("거절", "Deny"), Color.rgb(90, 90, 95)) { answer = "거절"; latch.countDown() })
            row.addView(View(svc), LinearLayout.LayoutParams(dp(12), 1))   // 크기를 꼭 정해야 함(안 정하면 빈칸이 화면을 다 차지해 승인 버튼이 밀려남, 12/5)
            row.addView(button(tr("승인", "Approve"), Color.rgb(40, 120, 230)) { answer = "승인"; latch.countDown() })
            c.addView(row)
            try { wm.addView(c, params(Gravity.TOP)); view = c } catch (_: Exception) { latch.countDown() }
        }
        latch.await(170, TimeUnit.SECONDS)
        pendingAsk = null
        if (cancelledAsk) answer = "거절(작업이 취소됨)"
        main.post { view?.let { try { wm.removeView(it) } catch (_: Exception) { } } }
        ActionLog.add(svc, tr("묻기 → ", "Asked → ") + answer)
        return answer
    }

    /**
     * 결과 카드 치우기 — 다음 작업이 화면을 읽거나 누르기 전에 부른다.
     * (12/9 실사고: 앞 작업의 결과 카드가 남아 있어 탭이 카드에 걸리고 스크린샷도 가려졌다)
     * 메인 스레드에서 실제로 떼어질 때까지 잠깐 기다린다.
     */
    fun dismissResult() {
        if (resultView == null) return
        if (Looper.myLooper() == Looper.getMainLooper()) {   // 메인 스레드에서 부르면 바로(기다리면 교착)
            resultView?.let { try { wm.removeViewImmediate(it) } catch (_: Exception) { } }
            resultView = null
            return
        }
        val latch = CountDownLatch(1)
        main.post {
            resultView?.let { try { wm.removeViewImmediate(it) } catch (_: Exception) { } }
            resultView = null
            latch.countDown()
        }
        latch.await(1, TimeUnit.SECONDS)
        Thread.sleep(80)   // 입력·화면 합성에 반영될 시간
    }

    /** 작업 결과 카드 — 누르면 닫힘, 60초 뒤 자동으로 닫힘 */
    fun showResult(title: String, body: String, key: String = "misc") {
        // 기본은 기기 알림(12/12 사용자 결정). 알림을 못 쓰는 기기만 예전처럼 카드로
        if (ResultNotify.post(svc, key, title, body)) { dismissResult(); return }
        showCard(title, body)
    }

    private fun showCard(title: String, body: String) = main.post {
        resultView?.let { try { wm.removeView(it) } catch (_: Exception) { } }
        val c = card()
        c.addView(text(title, 15f))
        c.addView(text(body.take(600), 14f).apply { setPadding(0, dp(8), 0, dp(6)) })
        c.addView(text(tr("(누르면 닫힘)", "(tap to close)"), 11f).apply { setTextColor(Color.GRAY) })
        c.setOnClickListener { try { wm.removeView(c) } catch (_: Exception) { }; resultView = null }
        try { wm.addView(c, params(Gravity.TOP)); resultView = c } catch (_: Exception) { }
        main.postDelayed({ if (resultView === c) { try { wm.removeView(c) } catch (_: Exception) { }; resultView = null } }, 60_000)
    }
}
