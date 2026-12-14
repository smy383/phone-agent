package org.mogee.phoneagent

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import org.json.JSONArray
import org.json.JSONObject

/** 서버 명령 하나를 실행하고 결과(JSON)를 돌려준다. 실패는 예외로 */
class Commands(private val svc: AgentService) {
    private val gestures = Gestures(svc) { during ->
        svc.overlay.passThrough(during)
        if (during) guardNow()   // 띠를 치운 직후, 손가락 내리기 바로 전에 한 번 더 확인
    }

    /** 멈춤·금지 화면을 '지금' 다시 확인(검사와 동작 사이에 화면이 바뀌는 경우 대비) */
    private fun guardNow() {
        if (Prefs.isPaused(svc)) throw IllegalStateException("사용자가 멈춤을 눌렀다 — 동작 취소")
        if (svc.currentGen != svc.link.generationNow()) throw IllegalStateException("서버 연결이 바뀌어 동작 취소")
        Wake.ensure(svc, ::pauseGenCheck)   // 꺼져 있으면 켠다(밀기 잠금은 걷고, 보안 잠금이면 거절)
        Guard.denyReasonAll(svc.foregroundPackage(), svc.visibleAppPackages())?.let { throw SecurityException(it) }
    }

    private fun pauseGenCheck() {
        if (Prefs.isPaused(svc)) throw IllegalStateException("사용자가 멈춤을 눌렀다 — 동작 취소")
        if (svc.currentGen != svc.link.generationNow()) throw IllegalStateException("서버 연결이 바뀌어 동작 취소")
    }

    /** 잠금 화면이 남아 있으면 앱을 열어도 안 보인다 → 성공이라 답하지 않는다 */
    private fun openReady() {
        Wake.onAndDismiss(svc, ::pauseGenCheck)
        if (svc.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked)
            throw IllegalStateException("잠금 화면이라 열 수 없음 — 사람이 잠금을 풀어야 함(비밀번호 잠금)")
    }

    /** 맨 앞이 어떤 앱이든 해도 되는 명령(빠져나오기·정보) */
    private val alwaysOk = setOf("size", "apps", "foreground", "launch", "open_url", "ask", "progress", "web", "web_clear", "new_ip", "update", "hw", "usbadb")

    fun run(cmd: String, a: JSONObject): Any {
        if (Prefs.isPaused(svc)) throw IllegalStateException("사용자가 폰에서 멈춤을 눌렀다 — 폰 앱에서 '다시 시작'해야 함")
        val escape = cmd == "button" && a.optString("button") in setOf("BACK", "HOME", "APP_SWITCH")
        if (cmd !in alwaysOk && !escape) guardNow()
        // 주소 바꾸는 동안(빠른 설정 패널이 열려 있음) 화면 조작은 받지 않는다 — 탭이 패널 타일에 떨어지지 않게
        if (IpCycle.running && cmd !in setOf("size", "apps", "foreground", "ask", "progress"))
            throw IllegalStateException("주소 바꾸는 중 — 끝나고(다시 연결된 뒤) 보낼 것")
        return when (cmd) {
            "size" -> svc.screenSize().let { JSONObject().put("width", it.first).put("height", it.second) }
            "foreground" -> JSONObject().put("package", svc.foregroundPackage() ?: JSONObject.NULL)
            "tree" -> tree()
            "tap" -> done(gestures.tap(x(a), y(a)), "탭")
            "double_tap" -> done(gestures.doubleTap(x(a), y(a)), "두 번 탭")
            "long_press" -> done(gestures.longPress(x(a), y(a), a.optLong("duration", 800).coerceIn(300, 5000)), "길게 누름")
            "swipe" -> swipe(a)
            "type" -> type(a.getString("text"), a.optBoolean("submit", false))
            "button" -> button(a.getString("button"))
            "launch" -> launch(a.getString("package"), a.optBoolean("fresh", false))
            "apps" -> apps()
            // 화면과 상관없는 앱 안 브라우저(보이지 않음) — 페이지를 열어 스크립트로 읽기
            "web" -> WebTask.run(svc, a)
            "web_clear" -> WebTask.clear(a)
            // LTE 바깥 주소 새로 받기(빠른 설정 타일 껐다 켜기) — 답은 '시작함', 연결은 곧 끊겼다 다시 붙는다
            "new_ip" -> IpCycle.start(svc, a)
            // USB 없이 앱 업데이트(우리 서버의 APK, 해시·서명 확인 후 설치 창 '설치'를 스스로 누름)
            "update" -> SelfUpdate.start(svc, a)
            // 화면과 상관없는 하드웨어 명령(손전등·진동·음량·말하기·센서…) — 화면이 꺼져 있어도 된다
            "hw" -> Hw.run(svc, a)
            // USB 로 꽂힌 다른 폰에 adb 명령(새 폰 등록용, 0.5.0) — 이 폰 화면은 USB 허락 창만 건드린다
            "usbadb" -> UsbAdb.run(svc, a)
            "open_url" -> openUrl(a.getString("url"))
            "ask" -> JSONObject().put("answer", svc.cards.ask(a.getString("question").take(500)))
            "progress" -> { svc.overlay.touch(a.optString("message").take(30)); "표시함" }
            "screenshot" -> Shot.take(svc) { guardNow() }
            else -> throw IllegalArgumentException("모르는 명령: $cmd")
        }
    }

    private fun x(a: JSONObject) = a.getDouble("x").toFloat().also { check(it >= 0 && it <= svc.screenSize().first) { "x 가 화면 밖" } }
    private fun y(a: JSONObject) = a.getDouble("y").toFloat().also { check(it >= 0 && it <= svc.screenSize().second) { "y 가 화면 밖" } }

    private fun done(ok: Boolean, what: String): String {
        if (!ok) throw IllegalStateException("$what 실패(제스처 취소됨)")
        Thread.sleep(250) // 화면이 바뀔 틈
        return "$what 완료 · 맨 앞 ${svc.foregroundPackage()}"
    }

    private fun root(): AccessibilityNodeInfo =
        svc.rootInActiveWindow ?: throw IllegalStateException("화면 정보를 못 읽음(잠금화면이거나 전환 중)")

    private fun tree(): JSONObject {
        val (w, h) = svc.screenSize()
        val r = root()
        // 읽는 사이 맨 앞이 바뀌었으면(금지 앱으로) 결과를 버린다
        Guard.denyReason(r.packageName?.toString())?.let { throw SecurityException(it) }
        val (els, cut) = Tree.dump(r, w, h)
        return JSONObject().put("package", r.packageName).put("screen", JSONArray(listOf(w, h)))
            .put("elements", els).apply { if (cut) put("truncated", "요소가 너무 많아 일부만 — 필요하면 스크린샷") }
    }

    private fun swipe(a: JSONObject): String {
        val (w, h) = svc.screenSize()
        val dir = a.getString("direction")
        val sx = if (a.has("x") && !a.isNull("x")) a.getDouble("x").toFloat() else w / 2f
        val sy = if (a.has("y") && !a.isNull("y")) a.getDouble("y").toFloat() else h / 2f
        val horiz = dir == "left" || dir == "right"
        val d = if (a.has("distance") && !a.isNull("distance")) a.getDouble("distance").toFloat()
                else (if (horiz) w else h) * 0.4f
        val (ex, ey) = when (dir) {
            "up" -> sx to sy - d
            "down" -> sx to sy + d
            "left" -> sx - d to sy
            "right" -> sx + d to sy
            else -> throw IllegalArgumentException("direction")
        }
        return done(gestures.swipe(sx, sy, ex.coerceIn(1f, w - 1f), ey.coerceIn(1f, h - 1f)), "밀기($dir)")
    }

    private fun type(text: String, submit: Boolean): String {
        val node = Tree.focusedInput(root()) ?: throw IllegalStateException("포커스된 입력칸이 없다 — 입력칸을 먼저 탭할 것")
        Guard.denyReason(node.packageName?.toString())?.let { throw SecurityException(it) }
        guardNow()
        val cur = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        val next = cur + text
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next) }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) throw IllegalStateException("글자 넣기 실패")
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, next.length)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, next.length)
        })
        if (submit) {
            Thread.sleep(150)
            guardNow()
            if (!imeEnter(node)) throw IllegalStateException("입력은 됐지만 엔터 실패")
            Thread.sleep(300)
        }
        return "입력 ${text.length}자" + if (submit) " + 엔터" else ""
    }

    /** 엔터 — 11+ 는 IME 동작, 10 이하는 키보드 창의 엔터(검색·완료·이동…) 키를 찾아 누른다 */
    private fun imeEnter(node: AccessibilityNodeInfo): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= 30) return node.performAction(AccessibilityAction.ACTION_IME_ENTER.id)
        val imeWins = svc.windows.filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        val imes = imeWins.mapNotNull { it.root }
        val key = imes.firstNotNullOfOrNull { Tree.findEnterKey(it) }
        if (key == null) {
            // 삼성 키보드는 글쇠를 접근성 노드로 안 내놓는다(툴바·추천어만, 12/9 J7 실측) → 키보드 창 오른쪽 아래(엔터 자리)를 누른다
            val sam = imeWins.firstOrNull { it.root?.packageName?.toString() == "com.sec.android.inputmethod" }
            if (sam != null) {
                if (!node.refresh() || !node.isFocused) throw IllegalStateException("입력칸 포커스가 바뀌어 엔터 취소")
                val r = android.graphics.Rect().also { sam.getBoundsInScreen(it) }
                val (sw, sh) = svc.screenSize()
                // 세로 화면 + 화면 폭을 꽉 채운 기본 배치에서만(한 손·플로팅·분할·가로는 엔터 자리가 달라 누르지 않는다)
                if (sh > sw && r.width() >= sw * 0.95f && r.bottom >= sh * 0.9f && r.height() > sh * 0.25f)
                    return gestures.tap(r.right - r.width() * 0.088f, r.bottom - r.height() * 0.085f)
            }
        }
        key ?: throw IllegalStateException("이 폰(안드로이드 ${android.os.Build.VERSION.RELEASE})은 엔터를 직접 못 보냄 — 키보드가 안 보이거나 엔터 키를 못 찾음. 화면의 검색·전송 버튼을 눌러 주세요" +
                " [키보드 창 ${imes.size}개]")
        // 키보드 엔터는 '지금 포커스된 칸'에 간다 — 그사이 포커스가 다른 칸으로 옮겨졌으면 누르지 않는다
        if (!node.refresh() || !node.isFocused) throw IllegalStateException("입력칸 포커스가 바뀌어 엔터 취소")
        val r = android.graphics.Rect().also { key.getBoundsInScreen(it) }
        return gestures.tap(r.exactCenterX(), r.exactCenterY())
    }

    private fun button(b: String): String {
        val ok = when (b) {
            "BACK" -> svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            "HOME" -> svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            "APP_SWITCH" -> svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
            "ENTER" -> {
                val n = Tree.focusedInput(root()) ?: throw IllegalStateException("포커스된 입력칸 없음")
                Guard.denyReason(n.packageName?.toString())?.let { throw SecurityException(it) }
                imeEnter(n)
            }
            "VOLUME_UP", "VOLUME_DOWN" -> {
                val am = svc.getSystemService(AudioManager::class.java)
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    if (b == "VOLUME_UP") AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                true
            }
            else -> throw IllegalArgumentException("모르는 버튼: $b")
        }
        return done(ok, b)
    }

    /** fresh = 앱을 첫 화면부터 새로 연다(루틴 재생 — 지난번 보던 하위 화면이 그대로 뜨지 않게) */
    private fun launch(pkg: String, fresh: Boolean = false): String {
        if (Guard.isBlocked(pkg)) throw SecurityException("폰 조작 AI 앱 자체는 실행하지 않는다")
        val i = svc.packageManager.getLaunchIntentForPackage(pkg) ?: throw IllegalArgumentException("실행할 수 없는 앱: $pkg")
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        openReady()   // 밀기 잠금도 걷음 · 화면이 꺼진 채 열면 앱이 앞에 안 오고 창 읽기가 수십 초 막힌다(레노버 tab 12/12)
        if (fresh) i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
        svc.startActivity(i)
        Thread.sleep(1200)
        return "실행 $pkg · 맨 앞 ${svc.foregroundPackage()}"
    }

    private fun apps(): JSONArray {
        val pm = svc.packageManager
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val out = JSONArray()
        pm.queryIntentActivities(i, 0).map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .distinctBy { it.first }.sortedBy { it.second }
            .forEach { (p, l) -> out.put(JSONObject().put("name", l).put("package", p).apply { if (Guard.isBlocked(p)) put("blocked", true) }) }
        return out
    }

    private fun openUrl(url: String): String {
        val u = Uri.parse(url)
        if (u.scheme != "https" && u.scheme != "http") throw IllegalArgumentException("http/https 만")
        val i = Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // 링크가 금지 앱(토스 등)으로 열리면 거부
        val target = svc.packageManager.resolveActivity(i, 0)?.activityInfo?.packageName
        if (Guard.isBlocked(target)) throw SecurityException("이 주소는 폰 조작 AI 앱으로 열려 거부")
        openReady()   // 밀기 잠금도 걷음 · 화면 꺼진 채 열면 응답이 30초 넘게 멈췄다(레노버 tab 12/12) — 먼저 켠다
        svc.startActivity(i)
        Thread.sleep(1500)
        val fg = svc.foregroundPackage()
        return "열기 완료 · 맨 앞 $fg"
    }
}
