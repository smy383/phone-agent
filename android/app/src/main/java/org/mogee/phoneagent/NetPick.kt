package org.mogee.phoneagent

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 앱 안 브라우저(WebTask)가 나갈 망 고르기 — "lte"(와이파이가 켜져 있어도 LTE) · "wifi"(인터넷 되는 와이파이) · "auto"(폰 기본).
 * 와이파이 주소(IP)가 막히는 사이트를 모바일 데이터 주소로 읽으려고.
 * 앱 프로세스를 그 망에 묶는다(bindProcessToNetwork) — 명령이 끝나면 풀어서 다른 연결엔 영향 없게.
 * LTE 요청은 마지막 사용 5분 뒤 놓는다(매번 다시 잡으면 1~3초 더 걸림).
 */
object NetPick {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var cell: Network? = null
    @Volatile private var requested = false
    private var cm: ConnectivityManager? = null
    private val release = Runnable { releaseCell() }
    /** 마지막으로 쓴 망 종류 — 바뀌면 쿠키를 지우게 알려 준다(같은 쿠키로 주소만 바뀌면 봇 의심) */
    @Volatile var lastKind: String? = null; private set

    private val cb = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) { cell = n }
        override fun onLost(n: Network) { if (cell == n) cell = null }
    }

    private fun internetOk(c: ConnectivityManager, n: Network) = c.getNetworkCapabilities(n)?.let {
        it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    } == true

    @Synchronized private fun register(c: ConnectivityManager) {
        if (requested) return
        c.requestNetwork(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb)
        requested = true
    }

    private fun cellNow(ctx: Context, waitMs: Long): Network {
        val c = ctx.getSystemService(ConnectivityManager::class.java); cm = c
        main.removeCallbacks(release)
        try { register(c) } catch (e: Exception) { throw IllegalStateException("LTE 요청 실패: ${e.message}") }
        val end = System.currentTimeMillis() + waitMs
        while (System.currentTimeMillis() < end) {
            cell?.let { if (internetOk(c, it)) return it }
            Thread.sleep(200)
        }
        releaseCell()   // 못 잡았으면 요청을 남겨 두지 않는다
        throw IllegalStateException("LTE 를 못 잡음(유심·데이터 꺼짐·신호 확인)")
    }

    private fun wifiNow(ctx: Context): Network {
        val c = ctx.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        return c.allNetworks.firstOrNull { n ->
            c.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true && internetOk(c, n)
        } ?: throw IllegalStateException("인터넷 되는 와이파이가 없음")
    }

    /** 망을 골라 프로세스를 묶고, 지난번과 종류가 바뀌었는지(쿠키 지울지) 돌려준다. kind = auto|lte|wifi · 쿠키를 다 지운 뒤 commit(kind) */
    fun bind(ctx: Context, kind: String, waitMs: Long = 10_000): Boolean {
        val c = ctx.getSystemService(ConnectivityManager::class.java)
        val n = when (kind) {
            "lte" -> cellNow(ctx, waitMs)
            "wifi" -> wifiNow(ctx)
            "auto", "" -> null
            else -> throw IllegalArgumentException("net 은 auto·lte·wifi 중 하나")
        }
        if (!c.bindProcessToNetwork(n)) { if (kind == "lte") scheduleRelease(); throw IllegalStateException("망 묶기 실패") }
        return lastKind != null && lastKind != kind
    }

    /** 망이 바뀐 경우 쿠키·저장소를 다 지운 뒤에만 부른다(지우기 실패면 다음에 다시 지우게) */
    fun commit(kind: String) { lastKind = kind }

    private fun scheduleRelease() { main.removeCallbacks(release); main.postDelayed(release, 5 * 60_000L) }

    /** 명령이 끝나면 프로세스 묶음을 풀고, LTE 는 5분 뒤 놓는다 */
    fun unbind(ctx: Context, kind: String) {
        try { ctx.getSystemService(ConnectivityManager::class.java).bindProcessToNetwork(null) } catch (_: Exception) { }
        if (kind == "lte" && requested) scheduleRelease()   // LTE 를 쓴 명령만 5분 연장
    }

    @Synchronized fun releaseCell() {
        main.removeCallbacks(release)
        if (requested) { try { cm?.unregisterNetworkCallback(cb) } catch (_: Exception) { } }
        requested = false; cell = null
    }
}
