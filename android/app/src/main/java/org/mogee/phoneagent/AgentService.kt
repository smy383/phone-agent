package org.mogee.phoneagent

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONObject
import java.util.concurrent.Executors

/** 접근성 서비스 = 이 앱의 몸통. 켜져 있는 동안 서버에 붙어 명령을 받는다 */
class AgentService : AccessibilityService() {
    companion object {
        @Volatile var instance: AgentService? = null; private set
    }

    lateinit var overlay: Overlay; private set
    lateinit var cards: Cards; private set
    lateinit var link: Link; private set
    private lateinit var commands: Commands
    /** 명령은 한 번에 하나씩(제스처 겹침 방지) */
    private val worker = Executors.newSingleThreadExecutor()

    override fun onServiceConnected() {
        instance = this
        HwSound.open()
        overlay = Overlay(this)
        cards = Cards(this)
        commands = Commands(this)
        link = Link(this, ::onCommand, ::hello)
        link.start()
        ActionLog.add(this, tr("서비스 켜짐", "Service on"))
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        if (::link.isInitialized) link.stop()
        if (::overlay.isInitialized) overlay.remove()
        Capture.stop()
        WebTask.stop()
        Hw.shutdown(this)
        UsbAdb.close()
        Thread { HwSound.shutdown() }.start()   // 소리 쪽 잠금을 메인 스레드가 기다리지 않게
        NetPick.releaseCell()
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun hello(): JSONObject {
        val (w, h) = screenSize()
        return JSONObject()
            .put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("sdk", Build.VERSION.SDK_INT)
            .put("app", packageManager.getPackageInfo(packageName, 0).versionName)
            .put("screen", JSONObject().put("width", w).put("height", h).put("density", resources.displayMetrics.density))
    }

    private val queued = java.util.concurrent.atomic.AtomicInteger(0)
    /** 지금 실행 중인 명령이 받은 연결 세대 — 연결이 바뀌면 중간 단계(엔터 등)를 멈춘다 */
    @Volatile var currentGen = -1; private set

    private fun onCommand(gen: Int, msg: JSONObject) {
        if (msg.optString("type") == "task_status") { onTaskStatus(msg); return }
        val id = msg.optString("id")
        val cmd = msg.optString("cmd")
        if (id.isEmpty() || cmd.isEmpty()) return
        val args = msg.optJSONObject("args") ?: JSONObject()
        // 서버가 이미 포기했을 명령은 실행하지 않는다(늦게 꺼낸 명령이 엉뚱한 화면에 실행되는 것 방지)
        // 서버보다 먼저 포기한다(전송 지연만큼 여유 — 서버가 시간 초과를 낸 뒤 실행되지 않게)
        val expireAt = System.currentTimeMillis() + (msg.optLong("timeoutMs", 20_000).coerceIn(1000, 120_000) * 6 / 10)
        // 소리 멈춤·음악 상태는 줄 서지 않고 바로(음악을 받는 긴 명령 뒤에 막히지 않게)
        if (cmd == "hw" && args.optString("op") in setOf("stop_sound", "music_status")) {
            Thread { val reply = JSONObject().put("id", id)
                try { reply.put("ok", true).put("result", commands.run(cmd, args)) }
                catch (e: Exception) { reply.put("ok", false).put("error", e.message ?: e.javaClass.simpleName) }
                link.send(gen, reply) }.start()
            return
        }
        if (queued.incrementAndGet() > 8) {
            queued.decrementAndGet()
            link.send(gen, JSONObject().put("id", id).put("ok", false).put("error", "폰 명령 대기열이 가득 참"))
            return
        }
        worker.execute {
            queued.decrementAndGet()
            if (gen != link.generationNow() || System.currentTimeMillis() > expireAt) return@execute
            currentGen = gen
            val reply = JSONObject().put("id", id)
            try {
                if (!Prefs.isPaused(this) && TaskState.state != "running" && !cmd.startsWith("web") && cmd != "hw" && cmd != "usbadb") overlay.touch(cmd)
                // 화면을 읽거나 누르는 명령 전에는 지난 작업의 결과 카드를 치운다(탭이 카드에 걸리거나 스크린샷을 가리지 않게)
                if (cmd !in setOf("progress", "ask", "size", "apps", "foreground", "web", "web_clear", "hw", "usbadb")) cards.dismissResult()
                reply.put("ok", true).put("result", commands.run(cmd, args))
                ActionLog.add(this, "$cmd ${summary(cmd, args)} " + tr("성공", "ok"))
            } catch (e: Exception) {
                reply.put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
                ActionLog.add(this, "$cmd ${summary(cmd, args)} " + tr("실패: ", "failed: ") + e.message)
            }
            link.send(gen, reply)
        }
    }

    private fun onTaskStatus(m: JSONObject) {
        val state = m.optString("state"); val text = m.optString("text"); val tid = m.optString("taskId")
        // 작업 ID 없는 오류(예: '이미 작업 중')는 진행 중인 작업 상태를 덮지 않는다
        if (tid.isEmpty()) { cards.showResult(tr("⚠️ 시작 못 함", "⚠️ Could not start"), text); return }
        TaskState.state = state; TaskState.text = text; TaskState.id = tid
        if (state != "running") cards.cancelAsk()
        when (state) {
            "running" -> { cards.dismissResult(); if (!Prefs.isPaused(this)) overlay.touch(text.take(24)) }
            "done" -> { overlay.remove(); cards.showResult(tr("✅ AI 작업 완료", "✅ AI task done"), text, tid) }
            "error" -> { overlay.remove(); cards.showResult(tr("⚠️ AI 작업 실패", "⚠️ AI task failed"), text, tid) }
            "cancelled" -> { overlay.remove(); cards.showResult(tr("⏹ AI 작업 멈춤", "⏹ AI task stopped"), text, tid) }
        }
        if (state != "running") ActionLog.add(this, tr("작업", "Task") + " $tid $state")   // 결과 원문은 기록에 남기지 않음
    }

    /** 앱 화면에서 '시키기' */
    fun startTask(text: String): Boolean =
        link.sendNow(JSONObject().put("type", "task_start").put("text", text))

    fun cancelTask(): Boolean { cards.cancelAsk(); return link.sendNow(JSONObject().put("type", "task_cancel")) }

    private fun summary(cmd: String, a: JSONObject): String = when (cmd) {
        "type" -> "(${a.optString("text").length}자)"
        "tap", "double_tap", "long_press" -> "(${a.optInt("x")},${a.optInt("y")})"
        "hw" -> "(${a.optString("op")})"
        "usbadb" -> "(${a.optString("op")})"   // 셸 명령에는 토큰이 들어갈 수 있어 남기지 않는다   // 말할 글·클립보드·소리 파일은 남기지 않는다
        "web" -> "(${try { java.net.URI(a.optString("url")).host } catch (_: Exception) { "?" }})"   // 주소 전체·스크립트는 남기지 않는다
        else -> a.toString().take(80)
    }

    fun screenSize(): Pair<Int, Int> {
        val wm = getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT < 30) {
            val p = android.graphics.Point(); @Suppress("DEPRECATION") wm.defaultDisplay.getRealSize(p)
            return p.x to p.y
        }
        val b = wm.currentWindowMetrics.bounds
        return b.width() to b.height()
    }

    /** 화면에 보이는 앱 창들의 패키지(분할화면·팝업창 포함) */
    fun visibleAppPackages(): List<String> = try {
        // 패키지를 못 읽은 창은 "" → Guard 가 '확인 불가'로 거부
        windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .map { it.root?.packageName?.toString().orEmpty() }
    } catch (_: Exception) { listOf("") }

    /** 활성 앱 창 id 와 화면상 위치(스크린샷을 이 창만 찍는다) */
    fun activeAppWindow(): Pair<Int, android.graphics.Rect>? = try {
        windows.firstOrNull { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            ?.let { w -> w.id to android.graphics.Rect().also { r -> w.getBoundsInScreen(r) } }
    } catch (_: Exception) { null }

    /** 맨 앞 앱 — 활성 창의 패키지(창 전환 이벤트만 믿으면 최근 앱에서 돌아온 경우를 놓친다) */
    fun foregroundPackage(): String? {
        try {
            windows.firstOrNull { it.isActive }?.let { w ->
                val pkg = w.root?.packageName?.toString()
                if (pkg != null) return pkg
            }
            // 알림창이 내려와 있으면 systemui 로 본다
            if (windows.any { it.type == AccessibilityWindowInfo.TYPE_SYSTEM && it.isFocused }) {
                return Guard.SYSTEM_UI
            }
        } catch (_: Exception) { }
        return rootInActiveWindow?.packageName?.toString()
    }
}
