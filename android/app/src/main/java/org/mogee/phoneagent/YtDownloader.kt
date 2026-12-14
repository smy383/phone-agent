package org.mogee.phoneagent

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import java.util.concurrent.TimeUnit

/** NewPipe Extractor 가 유튜브에 묻는 통로(OkHttp). 음악 재생(Music)에서만 쓴다 */
object YtDownloader : Downloader() {
    const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    override fun execute(request: org.schabi.newpipe.extractor.downloader.Request): Response {
        val data = request.dataToSend()
        val b = Request.Builder().url(request.url())
            .method(request.httpMethod(), data?.toRequestBody())
            .header("User-Agent", UA)
        // 같은 이름 머리글이 여러 개일 수 있다 — 처음 것은 덮어쓰고 나머지는 더한다
        for ((name, values) in request.headers()) {
            values.forEachIndexed { i, v -> if (i == 0) b.header(name, v) else b.addHeader(name, v) }
        }
        http.newCall(b.build()).execute().use { r ->
            if (r.code == 429) throw ReCaptchaException("유튜브가 잠시 막음(429)", request.url())
            return Response(r.code, r.message, r.headers.toMultimap(), r.body?.string(), r.request.url.toString())
        }
    }
}
