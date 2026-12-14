package org.mogee.phoneagent.adb

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** USB(또는 다른 통로) 한 줄 — 한 번 쓰기·한 번 읽기만 알면 된다 */
interface AdbTransport : Closeable {
    /** 패킷 최대 크기(이 배수로 딱 떨어지는 쓰기 뒤엔 빈 패킷을 보내야 상대가 끝을 안다) */
    val maxPacket: Int
    /** 다 보내거나 예외 */
    fun write(b: ByteArray, off: Int, len: Int)
    /** 빈 패킷(ZLP) */
    fun writeZlp()
    /** b[off..] 에 최대 len 바이트 받기. 이번엔 없으면 0, 통로가 끊겼으면 예외 */
    fun read(b: ByteArray, off: Int, len: Int, timeoutMs: Int): Int
}

class AdbMessage(val cmd: Int, val arg0: Int, val arg1: Int, val data: ByteArray)

/**
 * adb 프로토콜(컴퓨터 쪽) — 연결·인증·서비스 열기·출력 받기·파일 보내기.
 * 한 번에 스트림 하나만 쓴다(명령은 하나씩) → 받는 쪽도 순서대로 처리하면 된다.
 * 참고: AOSP system/core/adb/protocol.txt, SYNC.TXT
 */
class AdbConnection(private val t: AdbTransport, private val key: AdbKey, private val keyName: String) : Closeable {
    companion object {
        const val CNXN = 0x4e584e43; const val AUTH = 0x48545541; const val OPEN = 0x4e45504f
        const val OKAY = 0x59414b4f; const val CLSE = 0x45534c43; const val WRTE = 0x45545257; const val STLS = 0x534c5453
        const val VERSION = 0x01000001
        const val MAX_DATA = 256 * 1024
        private const val AUTH_TOKEN = 1; private const val AUTH_SIGNATURE = 2; private const val AUTH_RSAPUBLICKEY = 3
        /** 우리가 한 메시지에 싣는 최대 크기(안드로이드 9 미만 USB 쓰기 한도 16KB 안쪽) */
        private const val OUT_CHUNK = 16000

        fun header(cmd: Int, a0: Int, a1: Int, data: ByteArray): ByteArray {
            var sum = 0
            for (x in data) sum += x.toInt() and 0xff
            return ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(cmd).putInt(a0).putInt(a1).putInt(data.size).putInt(sum).putInt(cmd.inv()).array()
        }
    }

    var banner = ""; private set
    private var peerMax = 4096
    private var nextLocal = 1
    /** 보내는 도중 상대가 먼저 보낸 글(sync 오류 FAIL 등) */
    private var early = ByteArray(0)

    // ── 보내기·받기 ──
    private fun send(cmd: Int, a0: Int, a1: Int, data: ByteArray = ByteArray(0)) {
        val h = header(cmd, a0, a1, data)
        t.write(h, 0, h.size)
        if (data.isNotEmpty()) {
            t.write(data, 0, data.size)
            if (data.size % t.maxPacket == 0) t.writeZlp()
        }
    }

    /**
     * 정확히 n 바이트 읽기 — 진짜 adb 호스트처럼 머리(24)·내용을 '딱 그 길이'로 요청한다.
     * 더 크게 요청하면 상대가 빈 패킷(ZLP)을 안 보낼 때 USB 읽기가 안 끝나고, 시간 초과로 받은 조각이 버려진다.
     * 머리를 기다릴 땐 짧게 끊어 기다리고(deadline 까지), 내용은 머리가 온 뒤라 곧 온다.
     */
    private fun readExact(n: Int, deadline: Long, header: Boolean): ByteArray? {
        val out = ByteArray(n)
        var got = 0
        while (got < n) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) { if (header && got == 0) return null; throw IllegalStateException("adb 읽기 중 시간 초과") }
            val want = minOf(16 * 1024, n - got)
            val r = t.read(out, got, want, if (header && got == 0) left.coerceAtMost(1000).toInt() else 5_000)
            got += r
        }
        return out
    }

    /** 메시지 하나 받기(바이트 흐름에서 머리 24 + 내용) — 시간 안에 못 받으면 null */
    private fun recv(deadline: Long): AdbMessage? {
        val h = readExact(24, deadline, header = true) ?: return null
        val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = b.int; val a0 = b.int; val a1 = b.int; val len = b.int; b.int; val magic = b.int
        if (magic != cmd.inv() || len < 0 || len > 1024 * 1024) throw IllegalStateException("adb 메시지가 깨짐")
        val data = if (len == 0) ByteArray(0) else readExact(len, maxOf(deadline, System.currentTimeMillis() + 10_000), header = false)!!
        return AdbMessage(cmd, a0, a1, data)
    }

    private fun need(deadline: Long, what: String): AdbMessage =
        recv(deadline) ?: throw IllegalStateException("$what — 시간 초과")

    // ── 연결 ──
    /** 연결·인증. 상대 폰이 처음 보는 키면 화면에 '허용' 창이 뜨고, 사람이 누를 때까지 기다린다 */
    fun connect(timeoutMs: Long, onAskUser: () -> Unit) {
        val deadline = System.currentTimeMillis() + timeoutMs
        send(CNXN, VERSION, MAX_DATA, "host::\u0000".toByteArray())
        var sentSig = false; var sentPub = false
        while (true) {
            val m = recv(deadline) ?: throw IllegalStateException(
                if (sentPub) "상대 폰에서 'USB 디버깅 허용'을 누르지 않았거나 거부됨(시간 초과)" else "상대 폰이 응답하지 않음(USB 디버깅이 켜져 있나요?)")
            when (m.cmd) {
                CNXN -> {
                    peerMax = m.arg1.coerceIn(4096, MAX_DATA)
                    banner = String(m.data).trimEnd('\u0000')
                    return
                }
                AUTH -> if (m.arg0 == AUTH_TOKEN) {
                    if (!sentSig) { send(AUTH, AUTH_SIGNATURE, 0, key.sign(m.data)); sentSig = true }
                    else if (!sentPub) { send(AUTH, AUTH_RSAPUBLICKEY, 0, key.publicKeyPayload(keyName)); sentPub = true; onAskUser() }
                }
                STLS -> throw IllegalStateException("상대 폰이 암호화 연결(TLS)을 요구함 — 지원 안 함")
                // 그 밖의 메시지는 무시
            }
        }
    }

    // ── 스트림 ──
    private fun open(service: String, deadline: Long): Pair<Int, Int> {
        val local = nextLocal++
        send(OPEN, local, 0, (service + "\u0000").toByteArray())
        while (true) {
            val m = need(deadline, "서비스 열기")
            if (m.arg1 != local) continue
            if (m.cmd == OKAY) return local to m.arg0
            if (m.cmd == CLSE) throw IllegalStateException("상대 폰이 '${service.substringBefore(':')}' 를 거부함")
        }
    }

    /** 우리 → 상대 쓰기(한 조각마다 OKAY 를 받아야 다음 조각) */
    private fun write(local: Int, remote: Int, data: ByteArray, deadline: Long) {
        val chunk = minOf(OUT_CHUNK, peerMax)
        var off = 0
        while (off < data.size) {
            val n = minOf(chunk, data.size - off)
            send(WRTE, local, remote, data.copyOfRange(off, off + n))
            off += n
            while (true) {
                val m = need(deadline, "보내기")
                if (m.arg1 != local) continue
                if (m.cmd == OKAY) break
                if (m.cmd == CLSE) throw IllegalStateException("보내는 중 상대가 닫음" + syncFail(early)?.let { ": $it" }.orEmpty())
                if (m.cmd == WRTE) {   // 상대가 먼저 보낸 글(대개 sync 오류 FAIL)은 모아 두고, 완성된 FAIL 이면 바로 멈춘다
                    early += m.data; send(OKAY, local, remote)
                    syncFail(early)?.let { if (early.size >= 8 + it.length) throw IllegalStateException("파일 보내기 실패: $it") }
                }
            }
        }
    }

    /** 서비스(예: exec:명령)를 열고 끝날 때까지 출력 모으기. limit 넘는 출력은 버린다 */
    fun run(service: String, timeoutMs: Long, limit: Int = 256 * 1024): Pair<ByteArray, Boolean> {
        val deadline = System.currentTimeMillis() + timeoutMs
        val (local, remote) = open(service, deadline)
        val out = ByteArrayOutputStream()
        var cut = false
        while (true) {
            val m = need(deadline, "명령 실행")
            if (m.arg1 != local) continue
            when (m.cmd) {
                WRTE -> {
                    val room = limit - out.size()
                    if (m.data.size > room) cut = true
                    if (room > 0) out.write(m.data, 0, minOf(room, m.data.size))
                    send(OKAY, local, remote)
                }
                CLSE -> { send(CLSE, local, remote); return out.toByteArray() to cut }
            }
        }
    }

    /** 파일 보내기(sync: SEND → DATA… → DONE → OKAY/FAIL) */
    fun push(bytes: ByteArray, path: String, mode: Int, timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        val (local, remote) = open("sync:", deadline)
        val s = ByteArrayOutputStream(bytes.size + 1024)
        fun pkt(id: String, n: Int) { s.write(id.toByteArray()); s.write(le32(n)) }
        val spec = "$path,$mode".toByteArray()
        pkt("SEND", spec.size); s.write(spec)
        var off = 0
        while (off < bytes.size) {
            val n = minOf(64 * 1024, bytes.size - off)
            pkt("DATA", n); s.write(bytes, off, n); off += n
        }
        pkt("DONE", (System.currentTimeMillis() / 1000).toInt())
        early = ByteArray(0)
        write(local, remote, s.toByteArray(), deadline)
        // 답: OKAY(0) 또는 FAIL(길이+이유) — 여러 조각으로 올 수 있고, 보내는 도중 이미 왔을 수도 있다
        var reply = early
        fun complete() = reply.size >= 8 && (String(reply, 0, 4) != "FAIL" ||
            reply.size >= 8 + ByteBuffer.wrap(reply, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.coerceIn(0, 4096))
        while (!complete()) {
            val m = need(deadline, "파일 보내기 확인")
            if (m.arg1 != local) continue
            if (m.cmd == CLSE) throw IllegalStateException("파일 보내기 중 상대가 닫음" + syncFail(reply)?.let { ": $it" }.orEmpty())
            if (m.cmd == WRTE) { reply += m.data; send(OKAY, local, remote) }
        }
        syncFail(reply)?.let { throw IllegalStateException("파일 보내기 실패: $it") }
        val id = String(reply, 0, 4)
        if (id != "OKAY") throw IllegalStateException("파일 보내기 답이 이상함: $id")
        runCatching {
            write(local, remote, "QUIT".toByteArray() + le32(0), deadline)
            send(CLSE, local, remote)
        }
    }

    /** sync 답이 FAIL 이면 이유 글 */
    private fun syncFail(r: ByteArray): String? {
        if (r.size < 8 || String(r, 0, 4) != "FAIL") return null
        val len = ByteBuffer.wrap(r, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.coerceIn(0, r.size - 8)
        return String(r, 8, len)
    }

    private fun le32(v: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()

    override fun close() { runCatching { t.close() } }
}
