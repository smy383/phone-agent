package org.mogee.phoneagent

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 폰 → 중계 서버로 먼저 거는 상시 웹소켓. 바깥 방향 연결이라 LTE·남의 와이파이에서도 된다.
 * 끊기면 1초부터 최대 60초까지 늘려 가며 다시 붙고, 네트워크가 새로 잡히면 바로 붙는다.
 */
class Link(
    private val ctx: Context,
    private val onCommand: (Int, JSONObject) -> Unit,
    private val hello: () -> JSONObject,
) {
    @Volatile var status: String = tr("꺼짐", "off"); private set
    private val connecting = tr("연결 중…", "Connecting…")
    @Volatile private var generation = 0
    private val main = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false)   // 토큰이 다른 경로·주소로 새지 않게
        .build()
    private var ws: WebSocket? = null
    private var backoffMs = 1000L
    private var stopped = true
    private val retry = Runnable { connect() }

    private val netCb = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            main.post { if (!stopped && ws == null) { backoffMs = 1000L; main.removeCallbacks(retry); connect() } }
        }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return
            // 기본 망(와이파이)에 인터넷이 돌아왔다 → LTE 로 붙어 있던 연결을 기본 망으로 옮기고 LTE 요청을 놓는다
            main.post {
                if (stopped || boundNet == null) return@post
                releaseCell()
                ws?.cancel()
            }
        }
    }

    /**
     * 인터넷 없는 와이파이(내부 장비용)에 붙어 있으면 기본 망으로는 서버에 못 간다.
     * 그때만 LTE 데이터를 따로 요청해 그쪽으로 붙는다(와이파이 연결 중엔 폰이 LTE 데이터를 꺼 두기 때문).
     * 콜백은 바인더 스레드에서 오므로 상태는 전부 main 에서만 바꾼다.
     */
    private var cellNet: Network? = null        // 인터넷 확인된 LTE 망(main 전용)
    private var boundNet: Network? = null       // 지금 연결 시도/연결이 묶인 망(null = 기본 망)
    private var cellRequested = false
    private val cellCb = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val ok = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            main.post {
                if (stopped || !cellRequested) return@post
                if (!ok) { if (cellNet == network) cellNet = null; return@post }
                if (cellNet == network) return@post
                cellNet = network
                // 기본 망으로 붙으려다 매달린 시도가 있고, 기본 망이 여전히 인터넷 없음 → 끊고 LTE 로 바로 다시
                if (ws != null && boundNet == null && status == connecting && !defaultValidated()) ws?.cancel()
                else if (ws == null) { main.removeCallbacks(retry); connect() }
            }
        }
        override fun onLost(network: Network) {
            main.post {
                if (cellNet == network) cellNet = null
                if (boundNet == network) ws?.cancel()   // 묶여 있던 LTE 가 끊김 → 바로 다시 고르기
            }
        }
    }

    private fun cm() = ctx.getSystemService(ConnectivityManager::class.java)

    private fun defaultValidated(): Boolean =
        cm().activeNetwork?.let { cm().getNetworkCapabilities(it) }?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true

    private fun releaseCell() {
        if (cellRequested) { try { cm().unregisterNetworkCallback(cellCb) } catch (_: Exception) { } }
        cellRequested = false; cellNet = null
    }

    /** 기본 망이 인터넷 확인됐으면 null(평소대로). 아니면 LTE(없으면 요청하고 이번엔 기본 망으로 시도) */
    private fun pickNetwork(): Network? {
        val def = cm().activeNetwork
        if (def == null || defaultValidated()) { releaseCell(); return null }
        if (!cellRequested) {
            cellRequested = true
            try {
                cm().requestNetwork(NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cellCb)
            } catch (_: Exception) { cellRequested = false }
        }
        return cellNet
    }

    private fun clientFor(n: Network?): OkHttpClient = if (n == null) client else client.newBuilder()
        .socketFactory(n.socketFactory)
        .dns(object : okhttp3.Dns { override fun lookup(hostname: String) = n.getAllByName(hostname).toList() })
        .build()

    fun start() {
        main.post {
            if (!stopped) return@post
            stopped = false
            cm().registerDefaultNetworkCallback(netCb)
            connect()
        }
    }

    fun stop() {
        main.post {
            stopped = true
            main.removeCallbacks(retry)
            try { ctx.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(netCb) } catch (_: Exception) { }
            releaseCell(); boundNet = null
            ws?.close(1000, "stop"); ws = null
            generation++
            status = tr("꺼짐", "off")
        }
    }

    /** 설정이 바뀌었을 때 */
    fun restart() { stop(); start() }

    /** 명령을 받은 바로 그 연결에만 답한다(재연결 뒤 옛 명령의 답이 새 연결로 가지 않게) */
    fun send(gen: Int, json: JSONObject): Boolean = if (gen == generation) ws?.send(json.toString()) ?: false else false

    fun generationNow() = generation

    /** 폰이 먼저 보내는 메시지(작업 시작·취소) */
    fun sendNow(json: JSONObject): Boolean = ws?.send(json.toString()) ?: false

    private fun connect() {
        if (stopped || ws != null) return
        val cfg = Prefs.load(ctx)
        if (cfg == null) { status = tr("설정 없음(서버 주소·토큰)", "not set (server URL & token)"); return }
        status = connecting
        val gen = ++generation
        val req = try {
            Request.Builder().url(cfg.url).header("Authorization", "Bearer ${cfg.token}").build()
        } catch (e: Exception) { status = tr("서버 주소 오류: ", "Bad server URL: ") + e.message; return }
        // 연결 시도가 30초 넘게 매달리면(DNS·약한 와이파이) 끊고 다시 — 12/5 '연결 중'에서 멈춘 채 2분 넘게 있었음
        main.postDelayed({
            if (gen == generation && status.startsWith(connecting)) ws?.cancel()
        }, 30_000)
        val via = pickNetwork()
        boundNet = via
        if (via != null) status = connecting + tr("(와이파이에 인터넷 없음 → LTE 로)", " (Wi-Fi has no internet → mobile data)")
        ws = clientFor(via).newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                main.post {
                    if (gen != generation) { webSocket.close(1000, "old"); return@post }
                    backoffMs = 1000L
                    status = tr("연결됨", "connected")
                    webSocket.send(hello().put("type", "hello").toString())
                    ActionLog.add(ctx, tr("연결됨", "Connected"))
                }
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (gen != generation) return
                try { onCommand(gen, JSONObject(text)) } catch (_: Exception) { }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { lost(gen, "닫힘 $code") }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val why = if (response?.code == 401) "토큰 거부(401)" else (t.message ?: t.javaClass.simpleName)
                lost(gen, why)
            }
        })
    }

    private fun lost(gen: Int, why: String) {
        main.post {
            if (gen != generation) return@post
            ws = null
            generation++   // 끊긴 연결로 받은 명령은 더 실행·답하지 않는다
            if (stopped) return@post
            status = tr("끊김: $why — ${backoffMs / 1000}초 뒤 재시도", "Disconnected: $why — retry in ${backoffMs / 1000}s")
            ActionLog.add(ctx, tr("끊김: ", "Disconnected: ") + why)
            main.removeCallbacks(retry)
            main.postDelayed(retry, backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
        }
    }
}
