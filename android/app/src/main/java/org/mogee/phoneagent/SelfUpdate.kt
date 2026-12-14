package org.mogee.phoneagent

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * USB 없이 앱 업데이트(0.3.6) — {url, sha256, versionCode}
 * 우리 중계 서버(연결 주소와 같은 호스트)에서만 받고, 해시·버전·서명(지금 깔린 앱과 같은 키)을 확인한 뒤 설치를 시작한다.
 * 안드로이드가 띄우는 '설치' 확인 창은 접근성으로 직접 누른다(몰래 설치는 기기 관리자 앱만 가능).
 * 설치되면 이 앱은 다시 시작되므로 명령에는 '설치 시작'까지만 답한다.
 */
object SelfUpdate {
    private const val ACTION = "org.mogee.phoneagent.UPDATE_STATUS"
    private const val PERM = "org.mogee.phoneagent.permission.UPDATE_STATUS"
    private val INSTALLERS = setOf("com.android.packageinstaller", "com.google.android.packageinstaller", "com.samsung.android.packageinstaller")
    private val OK_WORDS = listOf("설치", "업데이트", "Install", "Update", "그래도 설치", "무시하고 설치", "Install anyway", "Directly install", "직접 설치")   // 레노버 ZUI 는 'DIRECTLY INSTALL' 두 번(12/12)
    @Volatile private var running = false

    fun start(svc: AgentService, a: JSONObject): JSONObject {
        val url = a.getString("url")
        val sha = a.getString("sha256").lowercase()
        val want = a.getLong("versionCode")
        require(Regex("^[0-9a-f]{64}$").matches(sha)) { "sha256 형식" }
        val cfg = Prefs.load(svc) ?: throw IllegalStateException("서버 설정 없음")
        val host = URL(cfg.url.replaceFirst("wss://", "https://")).host
        val u = URL(url)
        if (u.protocol != "https" || u.host != host || (u.port != -1 && u.port != 443) || u.path != "/apk/$sha.apk") throw SecurityException("우리 서버의 /apk/<sha>.apk 주소만")
        val cur = installedCode(svc)
        if (want <= cur) return JSONObject().put("skipped", "이미 같은 버전 이상($cur)")
        if (Build.VERSION.SDK_INT >= 26 && !svc.packageManager.canRequestPackageInstalls())
            throw IllegalStateException("이 앱의 '알 수 없는 앱 설치' 허용이 꺼져 있음 — 한 번만 켜 주세요(USB: appops set org.mogee.phoneagent REQUEST_INSTALL_PACKAGES allow)")
        if (running) throw IllegalStateException("이미 업데이트 중")
        running = true
        try {
            val f = File(svc.cacheDir, "update.apk")
            download(svc, u, cfg.token, f)
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { inp -> val b = ByteArray(64 * 1024); while (true) { val n = inp.read(b); if (n < 0) break; md.update(b, 0, n) } }
            val got = md.digest().joinToString("") { "%02x".format(it) }
            if (got != sha) { f.delete(); throw SecurityException("해시가 다름 — 설치 안 함") }
            checkArchive(svc, f, want)
            install(svc, f)
        } catch (e: Exception) { running = false; throw e }
        ActionLog.add(svc, "업데이트 시작 $cur→$want")
        return JSONObject().put("started", true).put("from", cur).put("to", want)
    }

    @Suppress("DEPRECATION")
    private fun installedCode(ctx: Context): Long {
        val p = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()
    }

    /** 인터넷 확인된 망으로 받는다(힌트폰 와이파이처럼 인터넷 없는 기본 망 대비) */
    internal fun download(ctx: Context, u: URL, token: String, f: File) {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        fun ok(n: android.net.Network) = cm.getNetworkCapabilities(n)?.let {
            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) } == true
        val net = cm.activeNetwork?.takeIf(::ok) ?: cm.allNetworks.firstOrNull(::ok) ?: throw IllegalStateException("인터넷 되는 망이 없음")
        val c = net.openConnection(u) as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 30_000
        c.setRequestProperty("Authorization", "Bearer $token")
        try {
            if (c.responseCode != 200) throw IllegalStateException("내려받기 실패 ${c.responseCode}")
            val max = 60_000_000L
            if (c.contentLengthLong > max) throw IllegalStateException("파일이 너무 큼")
            val deadline = System.currentTimeMillis() + 60_000
            c.inputStream.use { inp -> f.outputStream().use { out ->
                val buf = ByteArray(64 * 1024); var total = 0L
                while (true) {
                    val n = inp.read(buf); if (n < 0) break
                    total += n
                    if (total > max) throw IllegalStateException("파일이 너무 큼")
                    if (System.currentTimeMillis() > deadline) throw IllegalStateException("내려받기 60초 초과")
                    out.write(buf, 0, n)
                }
            } }
        } finally { c.disconnect() }
    }

    /** 같은 패키지·더 높은 버전·지금 앱과 같은 서명인지(안드로이드도 서명이 다르면 덮어 설치를 거부하지만 미리 확인) */
    @Suppress("DEPRECATION")
    private fun checkArchive(ctx: Context, f: File, want: Long) {
        val pm = ctx.packageManager
        val arc = pm.getPackageArchiveInfo(f.path, PackageManager.GET_SIGNATURES) ?: throw SecurityException("APK 를 못 읽음")
        if (arc.packageName != ctx.packageName) throw SecurityException("다른 앱의 APK")
        val code = if (Build.VERSION.SDK_INT >= 28) arc.longVersionCode else arc.versionCode.toLong()
        if (code != want) throw SecurityException("버전이 다름($code≠$want)")
        val mine = pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNATURES).signatures?.map { it.toCharsString() }?.toSet()
        val theirs = arc.signatures?.map { it.toCharsString() }?.toSet()
        if (mine.isNullOrEmpty() || mine != theirs) throw SecurityException("서명이 다름 — 설치 안 함")
    }

    private fun install(svc: AgentService, f: File) {
        val pi = svc.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(svc.packageName) }
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            f.inputStream().use { inp -> s.openWrite("app.apk", 0, f.length()).use { out -> inp.copyTo(out); s.fsync(out) } }
            lateinit var rx: BroadcastReceiver
            fun finish(msg: String?) {
                running = false
                try { svc.unregisterReceiver(rx) } catch (_: Exception) { }
                msg?.let { ActionLog.add(svc, it) }
            }
            rx = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    // 이번 설치 세션의 소식만(다른 앱이 가짜 소식을 보내 임의 화면을 띄우지 못하게 — 수신 권한 + 세션 번호 + 설치 앱 확인)
                    if (i.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != id) return
                    when (val st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)) {
                        PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                            @Suppress("DEPRECATION") val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                            val target = confirm.resolveActivity(c.packageManager)?.packageName
                            if (target !in INSTALLERS) { abandon(svc, id); finish("업데이트 확인 창이 설치 앱이 아님($target) — 중단"); return }
                            // 잠긴 폰이면 확인 창을 못 누르니 세션을 버린다(설치 대기로 남지 않게)
                            try { Wake.ensure(c) } catch (e: Exception) { abandon(svc, id); finish("업데이트 취소: ${e.message}"); return }
                            confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            c.startActivity(confirm)
                            Thread({ val ok = try { autoConfirm(svc) } catch (_: Exception) { false }; if (!ok) { abandon(svc, id); finish("업데이트: 설치 확인을 못 누름 — 세션 버림") } }, "update-confirm").start()
                        }
                        PackageInstaller.STATUS_SUCCESS -> finish(null)   // 보통 이 전에 앱이 다시 시작됨
                        else -> finish("업데이트 실패($st): ${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
                    }
                }
            }
            val filter = IntentFilter(ACTION)
            // 서명 권한을 가진 쪽(=우리 앱 PendingIntent 로 보낸 시스템)만 보낼 수 있게
            if (Build.VERSION.SDK_INT >= 33) svc.registerReceiver(rx, filter, PERM, null, Context.RECEIVER_NOT_EXPORTED)
            else @Suppress("UnspecifiedRegisterReceiverFlag") svc.registerReceiver(rx, filter, PERM, null)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pending = PendingIntent.getBroadcast(svc, id, Intent(ACTION).setPackage(svc.packageName), flags)
            try { s.commit(pending.intentSender) } catch (e: Exception) { finish(null); throw e }
        }
    }

    private fun abandon(svc: AgentService, id: Int) { try { svc.packageManager.packageInstaller.abandonSession(id) } catch (_: Exception) { } }

    /** 설치 확인 창에서 '설치/업데이트' 를 누른다 — 설치 앱 창이면서 이 앱 이름이 보이는 창만, 60초, 멈춤이면 그만 */
    private fun autoConfirm(svc: AgentService): Boolean {
        val label = svc.applicationInfo.loadLabel(svc.packageManager).toString()
        val until = System.currentTimeMillis() + 60_000
        var clicked = false
        val protect = PlayProtect.State()
        while (System.currentTimeMillis() < until) {
            Thread.sleep(700)
            if (Prefs.isPaused(svc)) return clicked
            for (w in try { svc.windows } catch (_: Exception) { emptyList() }) {
                val r = w.root ?: continue
                // 설치 뒤 플레이 프로텍트 '앱 검사 권장됨' 창(우리 앱 이름이 보일 때만) — 세부정보 더보기 → 검사 없이 설치
                if (r.packageName?.toString() == PlayProtect.PKG) {
                    if (System.currentTimeMillis() < until && PlayProtect.handle(svc, r, label, protect)) { clicked = true; Thread.sleep(1500) }
                    continue
                }
                if (r.packageName?.toString() !in INSTALLERS) continue
                if (!hasText(r, label)) continue   // 다른 APK 의 설치 창은 누르지 않는다
                val b = find(r) ?: continue
                if (b.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { clicked = true; ActionLog.add(svc, "설치 확인 누름: ${b.text}"); Thread.sleep(1500) }
            }
        }
        return clicked
    }

    private fun hasText(n: AccessibilityNodeInfo?, s: String, depth: Int = 0): Boolean {
        if (n == null || depth > 25) return false
        if ((n.text?.toString() ?: "").contains(s)) return true
        for (i in 0 until n.childCount) if (hasText(n.getChild(i), s, depth + 1)) return true
        return false
    }

    private fun find(n: AccessibilityNodeInfo?, depth: Int = 0): AccessibilityNodeInfo? {
        if (n == null || depth > 25) return null
        val t = n.text?.toString()?.trim().orEmpty()
        if (n.isClickable && n.isEnabled && OK_WORDS.any { t.equals(it, true) }) return n
        for (i in 0 until n.childCount) find(n.getChild(i), depth + 1)?.let { return it }
        return null
    }
}
