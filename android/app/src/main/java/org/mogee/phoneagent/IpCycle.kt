package org.mogee.phoneagent

import android.accessibilityservice.AccessibilityService
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONObject

/**
 * LTE 바깥 주소 새로 받기 — 빠른 설정 패널의 '모바일 데이터'(기본) 또는 '비행기 탑승 모드' 타일을
 * 접근성으로 눌러 껐다 켠다. 앱이 직접 데이터·비행기 모드를 바꾸는 건 안드로이드가 막아서 화면을 누른다.
 *
 * 끄는 순간 서버 연결이 끊기므로 명령에는 '시작함'만 먼저 답하고, 실제 동작은 별도 스레드에서 한다.
 * 🔴 원격 폰이라 '다시 켜기'를 못 하면 폰이 끊긴 채 남는다 → 켜질 때까지 패널을 다시 열어 반복(최대 약 10분)
 */
object IpCycle {
    @Volatile var running = false; private set

    private val TILE = mapOf(
        "data" to listOf("모바일,데이터", "모바일 데이터", "Mobile data", "Mobile,data"),
        "airplane" to listOf("비행기", "Airplane", "Flight mode"),
    )

    fun start(svc: AgentService, a: JSONObject): JSONObject {
        val mode = a.optString("mode", "data").ifEmpty { "data" }
        require(mode in TILE) { "mode 는 data 또는 airplane" }
        val offMs = a.optLong("offMs", 4000).coerceIn(1500, 20_000)
        if (running) throw IllegalStateException("이미 주소 바꾸는 중")
        Wake.ensure(svc)   // 꺼져 있으면 켠다(빠른 설정을 눌러야 해서)
        // 실제로 누를 타일이 있는지 '끄기 전에' 확인 — 못 찾으면 아무것도 안 바꾸고 실패
        openPanel(svc)
        val tile = findTile(svc, mode)
        if (tile == null) { close(svc); throw IllegalStateException("빠른 설정에서 '$mode' 타일을 못 찾음(편집으로 첫 쪽에 두어야 함)") }
        if (isOn(svc, mode) != (mode == "data")) { close(svc); throw IllegalStateException(
            if (mode == "data") "모바일 데이터가 이미 꺼져 있다" else "비행기 모드가 이미 켜져 있다") }
        running = true
        Thread({ cycle(svc, mode, offMs) }, "ip-cycle").start()
        return JSONObject().put("started", true).put("mode", mode).put("offMs", offMs)
            .put("note", "곧 연결이 끊겼다가 다시 붙는다(보통 10~40초)")
    }

    /** data: 켜져 있으면 true / airplane: 켜져 있으면 true. 비행기는 시스템 설정값, 데이터는 패널 타일 글자를 먼저 믿는다
     *  (듀얼 유심 폰은 mobile_data 값이 따로 있어 설정값만 보면 틀릴 수 있음) */
    private fun isOn(svc: AgentService, mode: String): Boolean {
        if (mode == "airplane") return Settings.Global.getInt(svc.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1
        findTile(svc, mode)?.let { t -> tileState(t.contentDescription?.toString().orEmpty())?.let { return it } }
        return Settings.Global.getInt(svc.contentResolver, "mobile_data", 1) == 1
    }

    /** '모바일,데이터,사용,버튼' → true / '…,사용 안함,…' → false / 모르면 null */
    private fun tileState(d: String): Boolean? {
        val parts = d.split(',').map { it.trim().lowercase() }
        return when {
            parts.any { it == "사용 안함" || it == "사용 안 함" || it == "off" || it == "꺼짐" } -> false
            parts.any { it == "사용" || it == "on" || it == "켜짐" } -> true
            else -> null
        }
    }

    private fun cycle(svc: AgentService, mode: String, offMs: Long) {
        val normal = mode == "data"   // data 는 켜진 게 정상, airplane 은 꺼진 게 정상
        // 도는 동안 화면을 켜 둔다(화면이 꺼지면 패널을 못 열어 되돌리기를 못 함)
        @Suppress("DEPRECATION")
        val wl = svc.getSystemService(android.os.PowerManager::class.java)
            .newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "phoneagent:ipcycle")
        try {
            wl.acquire(12 * 60_000L)
            Thread.sleep(600)   // '시작함' 답이 먼저 나가게
            ActionLog.add(svc, "주소 바꾸기 시작($mode)")
            try {
                if (!toggleTo(svc, mode, !normal, 3)) ActionLog.add(svc, "주소 바꾸기: 끄기 확인 못 함")
                close(svc)
                Thread.sleep(offMs)
            } catch (e: Exception) { ActionLog.add(svc, "주소 바꾸기 오류(끄기 단계): ${e.message}") }
            // 되돌리기 — 위에서 무슨 일이 있었든 반드시. 원격 폰이라 성공할 때까지 반복(약 10분)
            for (i in 0 until 20) {
                val ok = try { toggleTo(svc, mode, normal, 3) } catch (e: Exception) { ActionLog.add(svc, "되돌리기 오류: ${e.message}"); false }
                try { close(svc) } catch (_: Exception) { }
                if (ok) { ActionLog.add(svc, "주소 바꾸기 완료($mode)"); return }
                Thread.sleep(30_000)
            }
            ActionLog.add(svc, "🔴 주소 바꾸기: 되돌리기 실패 — 사람이 확인 필요")
        } catch (e: Exception) {
            ActionLog.add(svc, "주소 바꾸기 오류: ${e.message}")
        } finally {
            running = false
            try { if (wl.isHeld) wl.release() } catch (_: Exception) { }
        }
    }

    /** 원하는 상태(want = isOn 값)가 될 때까지 패널 열고 타일 누르기 */
    private fun toggleTo(svc: AgentService, mode: String, want: Boolean, tries: Int): Boolean {
        repeat(tries) {
            if (mode == "data") openPanel(svc)   // 데이터 상태는 타일 글자로 읽는다(듀얼 유심 폰은 설정값이 틀릴 수 있음)
            if (isOn(svc, mode) == want) return true
            if (Prefs.isPaused(svc)) { Thread.sleep(2000); return@repeat }   // 멈춤 중엔 기다림(되돌리기는 계속 시도)
            openPanel(svc)
            val t = findTile(svc, mode)
            val c = t?.let(::clickable)
            val clicked = c?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            ActionLog.add(svc, "주소 바꾸기 시도($mode→${if (want) "켜기" else "끄기"}): 타일 ${if (t == null) "없음" else "'" + t.contentDescription + "'"}, 누름 $clicked")
            if (clicked) {
                Thread.sleep(800)
                confirmDialog(svc, mode)
                for (k in 0 until 10) { if (isOn(svc, mode) == want) return true; Thread.sleep(500) }
            }
        }
        return isOn(svc, mode) == want
    }

    private fun openPanel(svc: AgentService) {
        if (findTile(svc, "data") != null || findTile(svc, "airplane") != null) return
        svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
        Thread.sleep(900)
    }

    private fun close(svc: AgentService) {
        if (findTile(svc, "data") != null || findTile(svc, "airplane") != null)
            svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        Thread.sleep(400)
    }

    /** 타일의 '아이콘 버튼'(설명이 '이름,상태,버튼') — '버튼 라벨'(상세 화면 열기)은 제외 */
    private fun findTile(svc: AgentService, mode: String): AccessibilityNodeInfo? {
        val names = TILE.getValue(mode)
        for (w in svc.windows) {
            if (w.type != AccessibilityWindowInfo.TYPE_SYSTEM) continue
            val r = w.root ?: continue
            if (r.packageName?.toString() != Guard.SYSTEM_UI) continue
            // 상태가 적힌 타일만('이름,상태,버튼') — 상태바의 '비행기 탑승 모드' 아이콘 같은 건 제외(12/9 실측: 그걸 타일로 오인해 패널을 안 열고 되돌리기 실패)
            findNode(r) { n ->
                val d = n.contentDescription?.toString().orEmpty()
                names.any { d.startsWith(it, true) } && !d.contains("라벨") && !d.contains("label", true) &&
                    tileState(d) != null && clickable(n) != null
            }?.let { return it }
        }
        return null
    }

    private fun clickable(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var c: AccessibilityNodeInfo? = n
        var depth = 0
        while (c != null && depth++ < 4) { if (c.isClickable) return c; c = c.parent }
        return null
    }

    /** 끄기 확인 창이 뜨는 폰 대비 — '확인·끄기·사용 안 함·OK' 버튼만(취소 제외) */
    private fun confirmDialog(svc: AgentService, mode: String) {
        val topic = if (mode == "data") listOf("데이터", "data") else listOf("비행기", "airplane", "flight")
        val ok = listOf("확인", "끄기", "사용 안 함", "사용 안함", "OK", "Turn off")
        for (w in svc.windows) {
            val r = w.root ?: continue
            val p = r.packageName?.toString() ?: continue
            if (p != Guard.SYSTEM_UI && p != "com.android.settings" && p != "com.android.phone") continue
            if (find(r) { d -> topic.any { d.contains(it, true) } } == null) continue
            val b = findText(r) { t -> ok.any { t.equals(it, true) } } ?: continue
            clickable(b)?.performAction(AccessibilityNodeInfo.ACTION_CLICK); Thread.sleep(600); return
        }
    }

    private fun find(n: AccessibilityNodeInfo?, depth: Int = 0, ok: (String) -> Boolean): AccessibilityNodeInfo? {
        if (n == null || depth > 30) return null
        val d = (n.contentDescription ?: n.text)?.toString().orEmpty()
        if (d.isNotEmpty() && ok(d)) return n
        for (i in 0 until n.childCount) find(n.getChild(i), depth + 1, ok)?.let { return it }
        return null
    }

    private fun findNode(n: AccessibilityNodeInfo?, depth: Int = 0, ok: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (n == null || depth > 30) return null
        if (ok(n)) return n
        for (i in 0 until n.childCount) findNode(n.getChild(i), depth + 1, ok)?.let { return it }
        return null
    }

    private fun findText(n: AccessibilityNodeInfo?, depth: Int = 0, ok: (String) -> Boolean): AccessibilityNodeInfo? {
        if (n == null || depth > 30) return null
        val t = n.text?.toString().orEmpty()
        if (t.isNotEmpty() && ok(t.trim())) return n
        for (i in 0 until n.childCount) findText(n.getChild(i), depth + 1, ok)?.let { return it }
        return null
    }
}
