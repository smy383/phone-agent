package org.mogee.phoneagent

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import org.mogee.phoneagent.adb.AdbConnection
import org.mogee.phoneagent.adb.AdbKey
import org.mogee.phoneagent.adb.AdbTransport
import java.io.File
import java.net.URL
import java.security.MessageDigest

/**
 * USB 로 꽂힌 다른 안드로이드 폰에 adb 명령 보내기(0.5.0) — 이 폰이 '컴퓨터' 역할.
 * 상대 폰은 개발자 옵션의 USB 디버깅이 켜져 있어야 하고, 처음 한 번 상대 화면에서 '허용'을 눌러야 한다.
 * 명령 {op}: list · connect · shell{cmd} · install{url,sha256} · close
 * 새 폰 등록 순서(설치·권한·토큰)는 서버가 이 명령들을 차례로 보내 지휘한다(enroll.ts).
 */
object UsbAdb {
    private const val PERM_ACTION = "org.mogee.phoneagent.USB_PERMISSION"
    private const val TMP_APK = "/data/local/tmp/phone-agent-enroll.apk"
    private var conn: AdbConnection? = null
    private var devName: String? = null
    /** 연결마다 새 번호 — 명령은 이 번호를 같이 보내야 한다(취소된 옛 작업의 명령이 새 연결을 건드리지 않게) */
    private var connId = ""

    @Synchronized
    fun run(svc: AgentService, a: JSONObject): Any {
        val op = a.getString("op")
        if (op in setOf("shell", "install", "close") && a.optString("conn") != connId)
            return if (op == "close") "이미 다른 연결" else throw IllegalStateException("연결 번호가 다름(다시 connect)")
        return when (op) {
            "list" -> list(svc)
            "connect" -> connect(svc, a.optLong("timeoutMs", 90_000).coerceIn(5_000, 110_000))
            "shell" -> shell(svc, a.getString("cmd"), a.optLong("timeoutMs", 30_000).coerceIn(1_000, 110_000))
            "install" -> install(svc, a)
            "close" -> { close(); "닫음" }
            else -> throw IllegalArgumentException("모르는 usbadb op: $op")
        }
    }

    private fun usb(ctx: Context) = ctx.getSystemService(UsbManager::class.java) ?: throw IllegalStateException("이 폰은 USB 호스트를 지원하지 않음")

    /** adb 인터페이스(클래스 FF·서브 42·프로토콜 01)와 그 안의 입출력 통로 */
    private fun adbIface(d: UsbDevice): Triple<UsbInterface, UsbEndpoint, UsbEndpoint>? {
        for (i in 0 until d.interfaceCount) {
            val f = d.getInterface(i)
            if (f.interfaceClass != 0xff || f.interfaceSubclass != 0x42 || f.interfaceProtocol != 1 || f.endpointCount < 2) continue
            var inEp: UsbEndpoint? = null; var outEp: UsbEndpoint? = null
            for (e in 0 until f.endpointCount) {
                val ep = f.getEndpoint(e)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep else outEp = ep
            }
            if (inEp != null && outEp != null) return Triple(f, inEp, outEp)
        }
        return null
    }

    private fun list(svc: AgentService): JSONArray {
        val m = usb(svc)
        val out = JSONArray()
        for (d in m.deviceList.values) out.put(JSONObject()
            .put("name", d.deviceName).put("vendor", d.vendorId).put("product", d.productId)
            .put("label", (d.manufacturerName ?: "") + " " + (d.productName ?: ""))
            .put("adb", adbIface(d) != null).put("permission", m.hasPermission(d)))
        return out
    }

    private fun connect(svc: AgentService, timeoutMs: Long): JSONObject {
        close()
        val m = usb(svc)
        val all = m.deviceList.values.filter { adbIface(it) != null }
        val d = when (all.size) {
            0 -> throw IllegalStateException("USB 로 꽂힌 폰을 못 찾음 — 상대 폰의 'USB 디버깅'이 켜져 있는지, 이 폰이 주인(호스트) 쪽인지 확인(선을 바꿔 꽂거나 OTG 젠더)")
            1 -> all[0]
            else -> throw IllegalStateException("adb 폰이 ${all.size}대 꽂혀 있음 — 하나만 꽂아 주세요")
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        if (!m.hasPermission(d)) askPermission(svc, m, d, deadline)
        val (iface, inEp, outEp) = adbIface(d)!!
        val c = m.openDevice(d) ?: throw IllegalStateException("USB 장치를 열 수 없음")
        if (!c.claimInterface(iface, true)) { c.close(); throw IllegalStateException("USB 인터페이스를 잡을 수 없음") }
        val t = UsbTransport(m, d, c, iface, inEp, outEp)
        val key = AdbKey.loadOrCreate(svc.filesDir)
        val a = AdbConnection(t, key, "phone-agent@" + Build.MODEL)
        try {
            a.connect((deadline - System.currentTimeMillis()).coerceAtLeast(3_000)) {
                svc.overlay.touch("상대 폰 USB디버깅 허용")
                ActionLog.add(svc, "USB adb: 상대 폰에 허용 요청")
            }
        } catch (e: Exception) { a.close(); throw e }
        conn = a; devName = d.deviceName; connId = java.util.UUID.randomUUID().toString().take(8)
        ActionLog.add(svc, "USB adb 연결 ${d.productName ?: d.deviceName}")
        return JSONObject().put("conn", connId).put("banner", a.banner).put("usb", d.deviceName)
            .put("label", (d.manufacturerName ?: "") + " " + (d.productName ?: ""))
    }

    /** USB 사용 허락 창 — 이 앱 이름이 적힌 시스템 창의 '확인'만 접근성으로 누른다(못 누르면 사람이 누르면 됨) */
    private fun askPermission(svc: AgentService, m: UsbManager, d: UsbDevice, deadline: Long) {
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(svc, 0, Intent(PERM_ACTION).setPackage(svc.packageName), flags)
        m.requestPermission(d, pi)
        val label = svc.getString(R.string.app_name)
        val until = minOf(deadline, System.currentTimeMillis() + 40_000)
        while (System.currentTimeMillis() < until) {
            Thread.sleep(400)
            if (m.hasPermission(d)) return
            runCatching {
                for (w in svc.windows) {
                    val r = w.root ?: continue
                    if (r.packageName?.toString() != "com.android.systemui") continue
                    if (r.findAccessibilityNodeInfosByText(label).isEmpty()) continue
                    r.findAccessibilityNodeInfosByViewId("android:id/button1").firstOrNull()
                        ?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
            }
        }
        if (!m.hasPermission(d)) throw IllegalStateException("이 폰 화면의 'USB 장치 사용 허용' 창에서 확인을 눌러 주세요(시간 초과)")
    }

    private fun need(svc: Context): AdbConnection {
        val c = conn ?: throw IllegalStateException("먼저 connect")
        if (devName !in usb(svc).deviceList.keys) { close(); throw IllegalStateException("상대 폰 USB 가 빠졌음") }
        return c
    }

    private fun shell(svc: Context, cmd: String, timeoutMs: Long): JSONObject {
        require(cmd.isNotBlank() && cmd.length <= 4000) { "cmd 1~4000자" }
        val (out, cut) = need(svc).run("exec:$cmd", timeoutMs)
        return JSONObject().put("out", String(out, Charsets.UTF_8)).apply { if (cut) put("truncated", true) }
    }

    /** 우리 서버의 APK 를 받아(해시 확인) 상대 폰에 보내고 pm install */
    private fun install(svc: AgentService, a: JSONObject): JSONObject {
        val sha = a.getString("sha256").lowercase()
        require(Regex("^[0-9a-f]{64}$").matches(sha)) { "sha256 형식" }
        val cfg = Prefs.load(svc) ?: throw IllegalStateException("서버 설정 없음")
        val host = URL(cfg.url.replaceFirst("wss://", "https://")).host
        val u = URL(a.getString("url"))
        if (u.protocol != "https" || u.host != host || (u.port != -1 && u.port != 443) || u.path != "/apk/$sha.apk")
            throw SecurityException("우리 서버의 /apk/<sha>.apk 주소만")
        val c = need(svc)
        val f = File(svc.cacheDir, "enroll.apk")
        try {
            SelfUpdate.download(svc, u, cfg.token, f)
            val bytes = f.readBytes()
            val got = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            if (got != sha) throw SecurityException("해시가 다름 — 설치 안 함")
            val t0 = System.currentTimeMillis()
            c.push(bytes, TMP_APK, 33188 /* 0100644 */, 60_000)
            val (out, _) = c.run("exec:pm install -r $TMP_APK", 90_000, 16 * 1024)
            runCatching { c.run("exec:rm -f $TMP_APK", 10_000) }
            val text = String(out, Charsets.UTF_8).trim()
            if (!text.contains("Success")) throw IllegalStateException("설치 실패: ${text.take(300)}")
            return JSONObject().put("installed", true).put("bytes", bytes.size).put("ms", System.currentTimeMillis() - t0)
        } finally { f.delete() }
    }

    fun close() {
        conn?.close(); conn = null; devName = null; connId = ""
    }

    /** USB 한 줄 — 읽기 실패(-1)는 '아직 없음' 또는 끊김이라 장치 목록으로 끊김을 가린다 */
    private class UsbTransport(
        private val m: UsbManager, private val d: UsbDevice, private val c: UsbDeviceConnection,
        private val iface: UsbInterface, private val inEp: UsbEndpoint, private val outEp: UsbEndpoint,
    ) : AdbTransport {
        override val maxPacket: Int = outEp.maxPacketSize.coerceAtLeast(64)

        override fun write(b: ByteArray, off: Int, len: Int) {
            var p = off
            val end = off + len
            while (p < end) {
                val n = minOf(16 * 1024, end - p)
                val w = c.bulkTransfer(outEp, b, p, n, 5_000)
                if (w <= 0) throw IllegalStateException("USB 쓰기 실패(상대 폰이 빠졌거나 응답 없음)")
                p += w
            }
        }

        override fun writeZlp() {
            if (c.bulkTransfer(outEp, ByteArray(0), 0, 1_000) < 0) throw IllegalStateException("USB 빈 패킷 쓰기 실패")
        }

        override fun read(b: ByteArray, off: Int, len: Int, timeoutMs: Int): Int {
            val n = c.bulkTransfer(inEp, b, off, len, timeoutMs.coerceIn(50, 10_000))
            if (n > 0) return n
            if (d.deviceName !in m.deviceList.keys) throw IllegalStateException("상대 폰 USB 가 빠졌음")
            return 0
        }

        override fun close() {
            runCatching { c.releaseInterface(iface) }
            runCatching { c.close() }
        }
    }
}
