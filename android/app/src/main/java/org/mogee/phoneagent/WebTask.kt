package org.mogee.phoneagent

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 앱 안의 보이지 않는 브라우저(웹뷰) — 화면을 건드리지 않고 웹페이지를 열어 스크립트로 내용을 읽는다.
 * adb+크롬 디버깅(CDP) 없이 검색 결과 같은 페이지 데이터를 통째로 읽으려고.
 * 쿠키는 크롬과 따로인 이 앱 전용. 자바스크립트 다리(addJavascriptInterface)·파일 접근은 열지 않는다.
 * script·ready 는 '식'이어야 한다(문장 여러 개면 즉시 실행 함수로 감쌀 것).
 */
object WebTask {
    private val main = Handler(Looper.getMainLooper())
    @SuppressLint("StaticFieldLeak") @Volatile private var view: WebView? = null
    /** 메인 프레임 이동 번호 — 이번 요청으로 시작된 페이지인지 확인(이전 페이지를 읽는 것 방지, 12/9 실측) */
    @Volatile private var navSeq = 0
    @Volatile private var startedSeq = -1
    @Volatile private var finishedSeq = -1
    @Volatile private var loadError: String? = null

    /** 크롬 모바일과 같은 UA(웹뷰 표시 '; wv'·'Version/4.0' 을 뺀다) */
    private fun chromeUa(ua: String) = ua.replace("; wv", "").replace(Regex("Version/\\d+\\.\\d+ "), "")

    private val client = object : WebViewClient() {
        // https 가 아닌 곳으로는 이동하지 않는다(리다이렉트로 평문 http 로 떨어지는 것 방지)
        @Deprecated("API 24 미만용") override fun shouldOverrideUrlLoading(v: WebView, url: String) = !url.startsWith("https://")
        override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest) = !r.url.toString().startsWith("https://")
        override fun onPageStarted(v: WebView, url: String?, favicon: Bitmap?) { startedSeq = navSeq }
        override fun onPageFinished(v: WebView, url: String?) { if (startedSeq == navSeq) finishedSeq = navSeq }
        @Deprecated("옛 API") override fun onReceivedError(v: WebView, code: Int, desc: String?, url: String?) { loadError = "$code $desc" }
        // 렌더러가 죽어도 앱 전체가 죽지 않게 — 웹뷰를 버리고 다음 명령 때 새로 만든다
        override fun onRenderProcessGone(v: WebView, d: RenderProcessGoneDetail?): Boolean {
            if (view === v) view = null
            try { v.destroy() } catch (_: Exception) { }
            loadError = "웹뷰 렌더러 종료"
            return true
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun webView(ctx: Context): WebView = view ?: WebView(ctx.applicationContext).also { w ->
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.settings.allowFileAccess = false
        w.settings.allowContentAccess = false
        w.settings.userAgentString = chromeUa(w.settings.userAgentString)
        w.webViewClient = client
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
        // 화면에 붙이지 않아도 페이지가 제 크기로 그려지게(지연 로딩·레이아웃용)
        w.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2340, View.MeasureSpec.EXACTLY))
        w.layout(0, 0, 1080, 2340)
        w.onResume(); w.resumeTimers()
        view = w
    }

    private fun <T> onMain(timeoutMs: Long, f: (done: (T) -> Unit) -> Unit): T? {
        var out: T? = null
        val latch = CountDownLatch(1)
        main.post { try { f { out = it; latch.countDown() } } catch (_: Exception) { latch.countDown() } }
        latch.await(timeoutMs.coerceAtLeast(1), TimeUnit.MILLISECONDS)
        return out
    }

    private fun eval(js: String, timeoutMs: Long): String? =
        onMain<String>(timeoutMs) { done -> val v = view; if (v == null) done("null") else v.evaluateJavascript(js) { done(it ?: "null") } }

    private fun parse(raw: String?): Any = try { JSONTokener(raw ?: "null").nextValue() ?: JSONObject.NULL } catch (_: Exception) { raw ?: JSONObject.NULL }

    private fun checkPause(ctx: Context) { if (Prefs.isPaused(ctx)) { stop(); throw IllegalStateException("사용자가 멈춤을 눌렀다 — 웹 읽기 취소") } }

    /**
     * {url, script, ready?, timeoutMs?} — url 을 열고(이번 이동이 시작된 뒤) ready 식이 참이 될 때까지 기다린 뒤 script 결과를 돌려준다.
     * 결과의 url 은 script 와 같은 순간에 읽은 주소. ready 가 끝내 거짓이면 ready:false 로 그대로 돌려준다(판단은 부른 쪽).
     */
    fun run(ctx: Context, a: JSONObject): JSONObject {
        // url 을 빼면 '이어 하기' — 지금 열린 페이지에서 action(검색창 입력·누르기 등)을 실행하고 그 결과 페이지를 읽는다(사람처럼 들어가기, 0.3.5)
        val url = a.optString("url", "")
        if (url.isNotEmpty() && !url.startsWith("https://")) throw IllegalArgumentException("https 주소만")
        val total = a.optLong("timeoutMs", 20_000).coerceIn(3_000, 45_000)
        val deadline = System.currentTimeMillis() + total
        checkPause(ctx)
        // 나갈 망 고르기(lte·wifi·auto) — 망이 바뀌면 이 브라우저의 쿠키·저장소를 비운다(같은 쿠키로 주소만 바뀌면 봇 의심)
        val net = a.optString("net", "auto")
        val switched = NetPick.bind(ctx, net)
        try {
            // 이어 하기는 같은 망에서만(망이 바뀌면 쿠키를 지워야 하는데 그러면 이어 할 페이지가 의미 없음) — 아무것도 지우기 전에 거절
            if (url.isEmpty() && switched) throw IllegalStateException("망이 바뀌어 이어 할 수 없음 — url 로 새로 열 것")
            if (switched) {
                onMain<Boolean>(5_000) { done ->
                    WebStorage.getInstance().deleteAllData()
                    CookieManager.getInstance().removeAllCookies { done(true) }
                } ?: throw IllegalStateException("망이 바뀌어 쿠키를 지우려 했지만 끝나지 않음 — 다시 시도")
            }
            NetPick.commit(net)
            val r = if (url.isEmpty()) cont(ctx, a, deadline) else load(ctx, a, url, deadline)
            return r.put("net", net).put("netSwitched", switched)
        } finally {
            NetPick.unbind(ctx, net)
        }
    }

    private fun load(ctx: Context, a: JSONObject, url: String, deadline: Long): JSONObject {
        val script = a.getString("script")
        val ready = a.optString("ready", "")
        val total = deadline - System.currentTimeMillis()
        fun left() = (deadline - System.currentTimeMillis()).coerceAtLeast(500)
        // 먼저 빈 페이지로 비운다 — 막힌 화면이 스스로 다시 불러오는 동작을 이번 이동으로 착각하지 않게
        onMain<Boolean>(5_000) { done -> val w = webView(ctx); w.stopLoading(); w.loadUrl("about:blank"); done(true) }
            ?: throw IllegalStateException("웹뷰를 못 열었다")
        while (System.currentTimeMillis() < deadline && parse(eval("location.href", 2_000)) != "about:blank") { checkPause(ctx); Thread.sleep(100) }
        if (parse(eval("location.href", 2_000)) != "about:blank") throw IllegalStateException("이전 페이지를 비우지 못함")
        val seq = onMain<Int>(5_000) { done ->
            val w = webView(ctx)
            val s = ++navSeq; loadError = null
            w.loadUrl(url); done(s)
        } ?: throw IllegalStateException("웹뷰를 못 열었다")
        // 이번 이동이 시작될 때까지(이전 페이지에서 ready·script 를 돌리지 않게)
        fun onTarget() = startedSeq == seq && (parse(eval("location.href", 2_000)) as? String)?.startsWith("https://") == true
        while (!onTarget() && System.currentTimeMillis() < deadline) { checkPause(ctx); Thread.sleep(200) }
        if (!onTarget()) throw IllegalStateException("페이지 이동이 시작되지 않음${loadError?.let { " ($it)" } ?: ""}")
        var readyOk = false
        while (System.currentTimeMillis() < deadline) {
            checkPause(ctx)
            if (startedSeq == seq) {
                readyOk = if (ready.isEmpty()) finishedSeq == seq else eval("!!($ready)", left()) == "true"
                if (readyOk) break
            }
            Thread.sleep(500)
        }
        checkPause(ctx)
        if (startedSeq != seq) throw IllegalStateException("다른 페이지로 바뀜")
        val raw = eval("(()=>{let v;try{v=($script)}catch(e){v={error:String(e)}};return {u:location.href,v:v}})()", left())
        val res = parse(raw) as? JSONObject ?: JSONObject().put("v", JSONObject.NULL)
        return JSONObject().put("ready", readyOk).put("url", res.opt("u")).put("ms", total - (deadline - System.currentTimeMillis()))
            .put("result", res.opt("v") ?: JSONObject.NULL).apply { loadError?.let { put("loadError", it) } }
    }

    /**
     * 이어 하기 {action?, waitNav?, ready?, script} — 새로 열지 않고 지금 페이지에서 action 식을 실행한 뒤,
     * waitNav=true 면 그로 인해 새 페이지 이동이 시작될 때까지 기다리고, ready 가 참이 되면 script 결과를 돌려준다.
     */
    private fun cont(ctx: Context, a: JSONObject, deadline: Long): JSONObject {
        val script = a.getString("script")
        val action = a.optString("action", "")
        val ready = a.optString("ready", "")
        val waitNav = a.optBoolean("waitNav", false)
        val total = deadline - System.currentTimeMillis()
        fun left() = (deadline - System.currentTimeMillis()).coerceAtLeast(500)
        if (view == null) throw IllegalStateException("열린 페이지가 없음 — 먼저 url 로 열 것")
        val href = parse(eval("location.href", 2_000)) as? String
        if (href == null || !href.startsWith("https://")) throw IllegalStateException("이어 할 https 페이지가 없음($href)")
        // 이동 번호를 먼저 올려 두고 action 을 실행 — 그 뒤 시작된 이동만 '이번 이동'으로 본다
        val seq = onMain<Int>(5_000) { done -> val s = ++navSeq; loadError = null; done(s) } ?: throw IllegalStateException("웹뷰 응답 없음")
        // 지금 문서에 표시를 남긴다 — waitNav 면 표시가 없는 '새 문서'에서만 ready·script 를 돌린다(이전 결과를 새 결과로 오판 방지)
        val mark = "__paMark$seq"
        if (waitNav) eval("window.$mark=1", 2_000)
        var actionResult: Any = JSONObject.NULL
        if (action.isNotEmpty()) {
            checkPause(ctx)
            actionResult = parse(eval("(()=>{try{return {v:($action)}}catch(e){return {error:String(e)}}})()", left()))
            (actionResult as? JSONObject)?.optString("error")?.takeIf { it.isNotEmpty() }?.let { throw IllegalStateException("action 오류: $it") }
        }
        if (waitNav) {
            while (startedSeq != seq && System.currentTimeMillis() < deadline) { checkPause(ctx); Thread.sleep(200) }
            if (startedSeq != seq) throw IllegalStateException("action 뒤 페이지 이동이 시작되지 않음${loadError?.let { " ($it)" } ?: ""}")
        }
        var readyOk = false
        while (System.currentTimeMillis() < deadline) {
            checkPause(ctx)
            val fresh = !waitNav || eval("typeof window.$mark==='undefined'", 2_000) == "true"
            readyOk = fresh && when {
                ready.isNotEmpty() -> eval("!!($ready)", left()) == "true"
                waitNav -> finishedSeq == seq
                else -> true
            }
            if (readyOk) break
            Thread.sleep(500)
        }
        checkPause(ctx)
        val raw = eval("(()=>{let v;try{v=($script)}catch(e){v={error:String(e)}};return {u:location.href,v:v}})()", left())
        val res = parse(raw) as? JSONObject ?: JSONObject().put("v", JSONObject.NULL)
        return JSONObject().put("ready", readyOk).put("url", res.opt("u")).put("ms", total - (deadline - System.currentTimeMillis()))
            .put("action", (actionResult as? JSONObject)?.opt("v") ?: JSONObject.NULL)
            .put("result", res.opt("v") ?: JSONObject.NULL).apply { loadError?.let { put("loadError", it) } }
    }

    /**
     * {domain:"example.com", origins?:[...]} — 그 도메인(과 하위 도메인) 쿠키와 해당 출처 저장소만 지운다(다른 사이트는 그대로).
     * Secure 쿠키는 Secure 를 붙여야 덮어써진다(12/9 실측: 안 붙이면 '지웠다'고 나와도 그대로 남아 계속 차단됨).
     */
    fun clear(a: JSONObject): JSONObject {
        val domain = a.getString("domain").trimStart('.').lowercase()
        if (!Regex("^[a-z0-9-]+(\\.[a-z0-9-]+)+$").matches(domain)) throw IllegalArgumentException("domain 형식")
        val origins = (a.optJSONArray("origins") ?: JSONArray().put("https://www.$domain").put("https://m.$domain").put("https://$domain"))
        val list = (0 until origins.length()).map { origins.getString(it) }
        for (o in list) {
            val host = java.net.URI(o).host?.lowercase() ?: throw IllegalArgumentException("origin 형식: $o")
            if (!o.startsWith("https://") || (host != domain && !host.endsWith(".$domain"))) throw IllegalArgumentException("이 도메인 밖의 origin: $o")
        }
        val cm = CookieManager.getInstance()
        var before = 0; var after = 0
        // 쿠키 조회·쓰기는 메인 밖(워커)에서 — 메인을 막지 않게
        for (o in list) {
            val host = java.net.URI(o).host
            val names = cm.getCookie(o)?.split(";")?.map { it.substringBefore("=").trim() }?.filter { it.isNotEmpty() }.orEmpty()
            before += names.size
            for (name in names) {
                for (d in listOf(".$domain", domain, host)) cm.setCookie(o, "$name=; Max-Age=0; Path=/; Domain=$d; Secure")
                cm.setCookie(o, "$name=; Max-Age=0; Path=/; Secure")   // host-only
                cm.setCookie(o, "$name=; Max-Age=0; Path=/")
            }
        }
        cm.flush()
        for (o in list) after += cm.getCookie(o)?.split(";")?.count { it.isNotBlank() } ?: 0
        // localStorage 는 deleteOrigin 으로 안 지워진다 → 지금 열린 페이지가 이 도메인이면 직접 비운다
        onMain<Boolean>(5_000) { done ->
            for (o in list) WebStorage.getInstance().deleteOrigin(o)
            val v = view
            if (v == null) done(true)
            else v.evaluateJavascript("(()=>{try{if(location.hostname===${JSONObject.quote(domain)}||location.hostname.endsWith(${JSONObject.quote(".$domain")})){localStorage.clear();sessionStorage.clear();return 1}}catch(e){}return 0})()") { done(true) }
        }
        return JSONObject().put("before", before).put("left", after)
    }

    /** 서비스 종료·멈춤 때 — 숨은 페이지의 타이머·요청을 끝낸다 */
    fun stop() {
        main.post { view?.let { try { it.stopLoading(); it.destroy() } catch (_: Exception) { } }; view = null }
    }
}
