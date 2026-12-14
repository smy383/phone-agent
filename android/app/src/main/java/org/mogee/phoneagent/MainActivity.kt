package org.mogee.phoneagent

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** 상태 보기·설정 화면(코드로 그린다 — 레이아웃 파일 없음) */
class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var pauseBtn: Button
    private lateinit var log: TextView
    private lateinit var taskView: TextView
    private val tick = object : Runnable { override fun run() { refresh(); main.postDelayed(this, 1000) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        fun text(s: String, size: Float = 15f) = TextView(this).apply { text = s; textSize = size; setTextColor(Color.BLACK) }
        fun button(s: String, on: () -> Unit) = Button(this).apply { text = s; setOnClickListener { on() } }

        status = text("", 16f)
        col.addView(text("폰 조작 AI", 22f))
        val ver = try { packageManager.getPackageInfo(packageName, 0).let { "${it.versionName} (${it.longVersionCode})" } } catch (_: Exception) { "?" }
        col.addView(text("버전 $ver", 12f).apply { setTextColor(Color.GRAY) })
        col.addView(status)

        // ── AI 에게 한 문장으로 시키기 ──
        col.addView(text("AI 에게 시킬 일", 16f).apply { setPadding(0, pad, 0, 0) })
        val ask = EditText(this).apply {
            hint = "예: 크롬에서 오늘 서울 날씨 찾아줘"; setTextColor(Color.BLACK); minLines = 2
        }
        col.addView(ask)
        col.addView(button("시키기") {
            val t = ask.text.toString().trim()
            val svc = AgentService.instance
            when {
                t.isEmpty() -> Toast.makeText(this, "할 일을 적어 주세요", Toast.LENGTH_SHORT).show()
                svc == null -> Toast.makeText(this, "접근성 서비스가 꺼져 있어요", Toast.LENGTH_SHORT).show()
                Prefs.isPaused(this) -> Toast.makeText(this, "멈춤 상태예요 — 먼저 '다시 시작'", Toast.LENGTH_SHORT).show()
                !svc.startTask(t) -> Toast.makeText(this, "서버에 연결돼 있지 않아요", Toast.LENGTH_SHORT).show()
                else -> { ask.setText(""); TaskState.state = "보냄"; TaskState.text = t; moveTaskToBack(true) }
            }
        })
        taskView = text("", 13f)
        col.addView(taskView)

        pauseBtn = button("") {
            val now = !Prefs.isPaused(this)
            Prefs.setPaused(this, now)
            if (now) Hw.quiet(this)
            if (now) AgentService.instance?.cancelTask()
            ActionLog.add(this, if (now) "앱에서 멈춤" else "앱에서 다시 시작")
            refresh()
        }
        col.addView(pauseBtn)
        col.addView(button("접근성 설정 열기(서비스 켜기)") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })
        if (android.os.Build.VERSION.SDK_INT < 30) col.addView(button("화면 캡처 허용(폰 켤 때마다 1번 — 스크린샷용)") {
            Capture.expect(60_000); startActivity(Intent(this, CaptureActivity::class.java))
        })
        col.addView(button("배터리 최적화 예외 요청") {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        })

        val cfg = Prefs.load(this)
        val url = EditText(this).apply { hint = "wss://phone.example.com/ws"; setText(cfg?.url ?: ""); setTextColor(Color.BLACK) }
        val token = EditText(this).apply {
            hint = if (cfg != null) "토큰(저장됨 — 바꿀 때만 입력)" else "토큰"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(Color.BLACK)
        }
        col.addView(text("서버 주소·토큰"))
        col.addView(url); col.addView(token)
        col.addView(button("저장하고 다시 연결") {
            val t = token.text.toString().trim().ifEmpty { cfg?.token.orEmpty() }
            val c = LinkConfig(url.text.toString().trim(), t)
            if (!c.valid || c.token.length < 32) { Toast.makeText(this, "wss:// 주소와 32자 이상 토큰 필요", Toast.LENGTH_SHORT).show(); return@button }
            Prefs.save(this, c); token.setText("")
            AgentService.instance?.link?.restart()
            Toast.makeText(this, "저장함", Toast.LENGTH_SHORT).show()
        })

        col.addView(text("최근 동작", 16f))
        log = text("", 12f)
        col.addView(log)
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; setBackgroundColor(Color.WHITE); addView(col) })
        // 작업 결과를 알림으로 받으려면 안드로이드 13+ 는 알림 허용이 필요(한 번만 물음)
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7)
    }

    override fun onResume() { super.onResume(); main.post(tick) }
    override fun onPause() { super.onPause(); main.removeCallbacks(tick) }

    private fun refresh() {
        val svc = AgentService.instance
        val pm = getSystemService(PowerManager::class.java)
        val paused = Prefs.isPaused(this)
        status.text = buildString {
            append("접근성 서비스: ").append(if (svc != null) "켜짐" else "꺼짐 — 접근성 설정에서 켜 주세요").append('\n')
            append("서버 연결: ").append(svc?.link?.status ?: "-").append('\n')
            append("결과 알림: ").append(if (ResultNotify.canPost(this@MainActivity)) "켜짐" else "꺼짐(화면 카드로 대신 보여 줌)").append('\n')
            append("배터리 예외: ").append(if (pm.isIgnoringBatteryOptimizations(packageName)) "됨" else "안 됨(화면 꺼지면 끊길 수 있음)").append('\n')
            if (android.os.Build.VERSION.SDK_INT < 30)
                append("화면 캡처: ").append(if (Capture.ready) "허용됨" else "아직(첫 스크린샷 때 자동 요청)").append('\n')
            append("상태: ").append(if (paused) "⏸ 멈춤 — AI 명령 전부 거부" else "▶ AI 명령 받는 중")
        }
        pauseBtn.text = if (paused) "다시 시작(AI 명령 허용)" else "멈춤(AI 명령 전부 거부)"
        log.text = ActionLog.last(30).joinToString("\n")
        taskView.text = if (TaskState.state == "-") "" else "작업 [${TaskState.state}] ${TaskState.text.take(300)}"
    }
}
