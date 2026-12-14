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
        col.addView(text(getString(R.string.app_name), 22f))
        val ver = try { packageManager.getPackageInfo(packageName, 0).let { "${it.versionName} (${it.longVersionCode})" } } catch (_: Exception) { "?" }
        col.addView(text(tr("버전 $ver", "Version $ver"), 12f).apply { setTextColor(Color.GRAY) })
        col.addView(status)

        // ── AI 에게 한 문장으로 시키기 ──
        col.addView(text(tr("AI 에게 시킬 일", "Ask the AI"), 16f).apply { setPadding(0, pad, 0, 0) })
        val ask = EditText(this).apply {
            hint = tr("예: 크롬에서 오늘 서울 날씨 찾아줘", "e.g. open Chrome and find today's weather"); setTextColor(Color.BLACK); minLines = 2
        }
        col.addView(ask)
        col.addView(button(tr("시키기", "Send")) {
            val t = ask.text.toString().trim()
            val svc = AgentService.instance
            when {
                t.isEmpty() -> Toast.makeText(this, tr("할 일을 적어 주세요", "Type a task first"), Toast.LENGTH_SHORT).show()
                svc == null -> Toast.makeText(this, tr("접근성 서비스가 꺼져 있어요", "Accessibility service is off"), Toast.LENGTH_SHORT).show()
                Prefs.isPaused(this) -> Toast.makeText(this, tr("멈춤 상태예요 — 먼저 '다시 시작'", "Paused — tap Resume first"), Toast.LENGTH_SHORT).show()
                !svc.startTask(t) -> Toast.makeText(this, tr("서버에 연결돼 있지 않아요", "Not connected to the server"), Toast.LENGTH_SHORT).show()
                else -> { ask.setText(""); TaskState.state = tr("보냄", "sent"); TaskState.text = t; moveTaskToBack(true) }
            }
        })
        taskView = text("", 13f)
        col.addView(taskView)

        pauseBtn = button("") {
            val now = !Prefs.isPaused(this)
            Prefs.setPaused(this, now)
            if (now) Hw.quiet(this)
            if (now) AgentService.instance?.cancelTask()
            ActionLog.add(this, if (now) tr("앱에서 멈춤", "Paused in app") else tr("앱에서 다시 시작", "Resumed in app"))
            refresh()
        }
        col.addView(pauseBtn)
        col.addView(button(tr("접근성 설정 열기(서비스 켜기)", "Open accessibility settings (turn on the service)")) { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })
        if (android.os.Build.VERSION.SDK_INT < 30) col.addView(button(tr("화면 캡처 허용(폰 켤 때마다 1번 — 스크린샷용)", "Allow screen capture (once per reboot — for screenshots)")) {
            Capture.expect(60_000); startActivity(Intent(this, CaptureActivity::class.java))
        })
        col.addView(button(tr("배터리 최적화 예외 요청", "Request battery optimization exemption")) {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        })

        val cfg = Prefs.load(this)
        val url = EditText(this).apply { hint = "wss://phone.example.com/ws"; setText(cfg?.url ?: ""); setTextColor(Color.BLACK) }
        val token = EditText(this).apply {
            hint = if (cfg != null) tr("토큰(저장됨 — 바꿀 때만 입력)", "Token (saved — enter only to change)") else tr("토큰", "Token")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(Color.BLACK)
        }
        col.addView(text(tr("서버 주소·토큰", "Server URL & token")))
        col.addView(url); col.addView(token)
        col.addView(button(tr("저장하고 다시 연결", "Save & reconnect")) {
            val t = token.text.toString().trim().ifEmpty { cfg?.token.orEmpty() }
            val c = LinkConfig(url.text.toString().trim(), t)
            if (!c.valid || c.token.length < 32) { Toast.makeText(this, tr("wss:// 주소와 32자 이상 토큰 필요", "Need a wss:// URL and a token of 32+ chars"), Toast.LENGTH_SHORT).show(); return@button }
            Prefs.save(this, c); token.setText("")
            AgentService.instance?.link?.restart()
            Toast.makeText(this, tr("저장함", "Saved"), Toast.LENGTH_SHORT).show()
        })

        col.addView(text(tr("최근 동작", "Recent activity"), 16f))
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
            append(tr("접근성 서비스: ", "Accessibility service: ")).append(if (svc != null) tr("켜짐", "on") else tr("꺼짐 — 접근성 설정에서 켜 주세요", "off — turn it on in accessibility settings")).append('\n')
            append(tr("서버 연결: ", "Server: ")).append(svc?.link?.status ?: "-").append('\n')
            append(tr("결과 알림: ", "Result notifications: ")).append(if (ResultNotify.canPost(this@MainActivity)) tr("켜짐", "on") else tr("꺼짐(화면 카드로 대신 보여 줌)", "off (shown as on-screen cards)")).append('\n')
            append(tr("배터리 예외: ", "Battery exemption: ")).append(if (pm.isIgnoringBatteryOptimizations(packageName)) tr("됨", "yes") else tr("안 됨(화면 꺼지면 끊길 수 있음)", "no (may disconnect when the screen is off)")).append('\n')
            if (android.os.Build.VERSION.SDK_INT < 30)
                append(tr("화면 캡처: ", "Screen capture: ")).append(if (Capture.ready) tr("허용됨", "allowed") else tr("아직(첫 스크린샷 때 자동 요청)", "not yet (asked on first screenshot)")).append('\n')
            append(tr("상태: ", "State: ")).append(if (paused) tr("⏸ 멈춤 — AI 명령 전부 거부", "⏸ Paused — all AI commands refused") else tr("▶ AI 명령 받는 중", "▶ Accepting AI commands"))
        }
        pauseBtn.text = if (paused) tr("다시 시작(AI 명령 허용)", "Resume (allow AI commands)") else tr("멈춤(AI 명령 전부 거부)", "Stop (refuse all AI commands)")
        log.text = ActionLog.last(30).joinToString("\n")
        taskView.text = if (TaskState.state == "-") "" else tr("작업", "Task") + " [${TaskState.state}] ${TaskState.text.take(300)}"
    }
}
