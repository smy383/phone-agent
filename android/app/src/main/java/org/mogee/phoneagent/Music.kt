package org.mogee.phoneagent

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.PowerManager
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * 유튜브 음악 바로 틀기(0.6.0) — `hw {op:"music", query}` · `music_next` · `music_status` · 멈춤은 `stop_sound`
 * 유튜브 앱을 쓰지 않는다: 앱이 뒤에서 검색 → 음원만 받아 → 자기 재생기로 튼다(화면 안 건드림, 광고 없음).
 * 검색 결과 위에서부터 차례로 이어 튼다(최대 10곡).
 */
object Music {
    private const val MAX_TRACKS = 10
    private const val SHORT_SEC = 20 * 60            // 보통 곡은 20분까지 — 이런 곡이 있으면 이것만 튼다
    private const val LONG_SEC = 2 * 60 * 60         // 분위기 검색(모음 영상만 나옴)은 2시간까지, 낮은 음질로
    private const val LONG_KBPS = 70                 // 긴 영상은 이 이하 음질(1시간 ≈ 25MB)
    private const val MAX_BYTES = 70L * 1024 * 1024
    private const val CHUNK = 4L * 1024 * 1024       // 유튜브는 큰 덩어리를 느리게 주므로 나눠 받는다
    private const val START_BUDGET_MS = 25_000L      // 한 번 틀기에 쓰는 최대 시간(서버 대기 30초 안)

    data class Track(val url: String, val title: String, val artist: String, val sec: Long)

    private val lock = Any()
    private val gen = AtomicLong(0)                  // 새 명령이 오면 올라감 → 옛 받기·이어 틀기는 스스로 멈춤
    private var queue: List<Track> = emptyList()
    private var idx = -1
    private var query = ""
    private var player: MediaPlayer? = null
    private var file: File? = null
    @Volatile private var inited = false
    private var current: okhttp3.Call? = null        // 받는 중인 요청(멈춤 때 바로 끊으려고)

    private fun init() {
        if (inited) return
        synchronized(this) {
            if (!inited) { NewPipe.init(YtDownloader, Localization("ko", "KR"), ContentCountry("KR")); inited = true }
        }
    }

    fun run(svc: AgentService, op: String, a: JSONObject): Any = when (op) {
        "music" -> play(svc, a)
        "music_next" -> next(svc)
        "music_status" -> status()
        else -> throw IllegalArgumentException("모르는 음악 명령: $op")
    }

    /** {query, volume?} — 검색해서 첫 곡부터 튼다. 곡을 받아 재생을 시작한 뒤 답한다 */
    fun play(svc: AgentService, a: JSONObject): JSONObject {
        val q = a.getString("query").trim()
        require(q.length in 1..200) { "query 는 1~200자" }
        if (Prefs.isPaused(svc)) throw IllegalStateException("사용자가 멈춤을 눌렀다")
        HwSound.stopOthers()
        val g = synchronized(lock) { releaseLocked(); queue = emptyList(); idx = -1; query = q; gen.incrementAndGet() }
        init()
        val t0 = System.currentTimeMillis()
        val found = try { search(q) } catch (e: Exception) { throw IllegalStateException("유튜브 검색 실패: ${e.javaClass.simpleName} ${e.message?.take(160)}") }
        if (found.isEmpty()) throw IllegalStateException("유튜브에서 '$q' 곡을 못 찾음")
        synchronized(lock) { if (gen.get() != g) throw IllegalStateException("다른 명령이 와서 취소"); queue = found; idx = -1; query = q }
        if (a.has("volume") && !a.isNull("volume")) Hw.setVolume(svc, AudioManager.STREAM_MUSIC, a.getInt("volume"))
        return startFrom(svc, 0, g, t0)
    }

    fun next(svc: AgentService): JSONObject {
        HwSound.stopOthers()
        // 다음 곡 번호 읽기와 세대 올리기를 한 번에 — 자동 넘김과 겹쳐도 같은 곡을 두 번 틀지 않게
        val (from, g) = synchronized(lock) {
            if (queue.isEmpty()) throw IllegalStateException("틀고 있는 음악 목록이 없음 — music 으로 먼저 틀 것")
            releaseLocked(); (idx + 1) to gen.incrementAndGet()
        }
        return startFrom(svc, from, g, System.currentTimeMillis())
    }

    /** from 번째 곡부터 받아지는 곡을 찾아 튼다(실패한 곡은 건너뜀) */
    private fun startFrom(svc: AgentService, from: Int, g: Long, t0: Long): JSONObject {
        val list = synchronized(lock) { queue }
        var last: Exception? = null
        var skipped = 0
        for (i in from until list.size) {
            if (gen.get() != g) throw IllegalStateException("다른 명령이 와서 취소")
            if (System.currentTimeMillis() - t0 > START_BUDGET_MS) break
            try {
                val f = fetch(svc, list[i], g, t0 + START_BUDGET_MS)
                start(svc, f, i, g)
                return JSONObject().put("playing", true).put("title", list[i].title).put("artist", list[i].artist)
                    .put("sec", list[i].sec).put("index", i + 1).put("queue", list.size)
                    .put("skipped", skipped).put("ms", System.currentTimeMillis() - t0)
            } catch (e: Exception) {
                if (gen.get() != g) throw IllegalStateException("다른 명령이 와서 취소")
                last = e; skipped++
            }
        }
        if (from >= list.size) throw IllegalStateException("목록의 마지막 곡이었음")
        throw IllegalStateException("곡을 못 받음: ${last?.message ?: "시간 초과"}")
    }

    private fun search(q: String): List<Track> {
        fun run(filter: String): List<Track> {
            val ex = ServiceList.YouTube.getSearchExtractor(q, listOf(filter), "")
            ex.fetchPage()   // getInfo 는 받아 오지 않는다 — 먼저 받아야 함
            val info = SearchInfo.getInfo(ex)
            // 검색기는 실패를 던지지 않고 errors 에 모아 둔다 — 결과가 비었으면 그 이유를 올린다
            if (info.relatedItems.isEmpty() && info.errors.isNotEmpty()) throw info.errors.first()
            return info.relatedItems.filterIsInstance<StreamInfoItem>()
                .filter { it.streamType != StreamType.LIVE_STREAM && it.streamType != StreamType.AUDIO_LIVE_STREAM }
                .filter { it.duration <= 0 || it.duration in 30..LONG_SEC }
                .map { Track(it.url, it.name ?: "", it.uploaderName ?: "", it.duration) }
        }
        // 일반 영상 검색(12/13 실측: 유튜브 뮤직 '노래' 검색은 결과 0개라 안 씀)
        val all = run(YoutubeSearchQueryHandlerFactory.VIDEOS)
        val short = all.filter { it.sec <= SHORT_SEC }
        return (short.ifEmpty { all }).take(MAX_TRACKS)
    }

    private fun pickAudio(list: List<AudioStream>, long: Boolean): AudioStream {
        val ok0 = list.filter { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && !it.content.isNullOrEmpty() }
        // 긴 영상은 낮은 음질만(받는 시간·용량) — 해당 음질이 없으면 가장 낮은 것
        val ok = if (!long) ok0 else ok0.filter { it.averageBitrate in 1..LONG_KBPS }.ifEmpty { listOfNotNull(ok0.minByOrNull { it.averageBitrate }) }
        return ok.filter { it.format == MediaFormat.M4A }.maxByOrNull { it.averageBitrate }
            ?: ok.maxByOrNull { it.averageBitrate }
            ?: throw IllegalStateException("받을 수 있는 음원이 없음")
    }

    /** 곡의 음원을 폰 캐시에 받는다 — 유튜브 규칙대로 range 를 나눠 요청. 실패하면 받던 파일을 지운다 */
    private fun fetch(svc: AgentService, t: Track, g: Long, deadline: Long): File {
        val info = StreamInfo.getInfo(ServiceList.YouTube, t.url)
        alive(g, deadline)
        val s = pickAudio(info.audioStreams, t.sec > SHORT_SEC || info.duration > SHORT_SEC)
        val url = s.content
        val total = s.itagItem?.contentLength ?: -1L
        if (total > MAX_BYTES) throw IllegalStateException("음원이 너무 큼")
        val web = YoutubeParsingHelper.isWebStreamingUrl(url)
        val ua = if (YoutubeParsingHelper.isVisionOsStreamingUrl(url)) YoutubeParsingHelper.getVisionOsUserAgent(Localization("ko", "KR")) else YtDownloader.UA
        val f = File(svc.cacheDir, "music-$g.bin")
        var ok = false
        try {
            var pos = 0L
            var n = 0
            val buf = ByteArray(64 * 1024)
            f.outputStream().use { out ->
                while (true) {
                    alive(g, deadline)
                    val end = if (total > 0) minOf(pos + CHUNK, total) - 1 else pos + CHUNK - 1
                    val want = end - pos + 1
                    val rb = Request.Builder().url("$url&range=$pos-$end&rn=${n++}").header("User-Agent", ua)
                    if (web) rb.post(byteArrayOf(0x78, 0).toRequestBody()) else rb.get()
                    val call = YtDownloader.http.newCall(rb.build())
                    synchronized(lock) { if (gen.get() != g) throw IllegalStateException("취소"); current = call }
                    var got = 0L
                    try {
                        call.execute().use { r ->
                            // 전체 길이를 모를 때만 416 을 '끝'으로 본다(아는데 416 이면 잘린 것 → 실패)
                            if (r.code == 416 && pos > 0 && total <= 0) return@use
                            if (!r.isSuccessful) throw IllegalStateException("유튜브 음원 응답 ${r.code}")
                            val inp = (r.body ?: throw IllegalStateException("빈 응답")).byteStream()
                            while (true) {
                                val k = inp.read(buf)
                                if (k < 0) break
                                got += k
                                if (got > want || pos + got > MAX_BYTES) throw IllegalStateException("음원이 너무 큼(요청보다 많이 옴)")
                                out.write(buf, 0, k)
                                if (gen.get() != g) throw IllegalStateException("취소")
                            }
                        }
                    } finally { synchronized(lock) { if (current === call) current = null } }
                    pos += got
                    if (total > 0) { if (pos >= total) break; if (got == 0L) throw IllegalStateException("음원이 중간에 끊김") }
                    else if (got < want) break
                }
            }
            if (total > 0 && pos != total) throw IllegalStateException("음원이 덜 받아짐($pos/$total)")
            if (pos < 10_000) throw IllegalStateException("음원이 비어 있음")
            ok = true
            return f
        } finally { if (!ok) f.delete() }
    }

    /** 새 명령이 왔거나 시간이 다 됐으면 그만둔다(서버가 실패라고 답한 뒤에 곡이 시작되지 않게) */
    private fun alive(g: Long, deadline: Long) {
        if (gen.get() != g) throw IllegalStateException("취소")
        if (System.currentTimeMillis() > deadline) throw IllegalStateException("시간 초과")
    }

    private fun attrs() = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()

    private fun start(svc: AgentService, f: File, i: Int, g: Long) {
        // 준비(prepare)는 잠금 밖에서 — 그동안 멈춤·새 명령이 막히지 않게. 준비 뒤 다시 확인하고 시작
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(attrs())
            mp.setWakeMode(svc.applicationContext, PowerManager.PARTIAL_WAKE_LOCK)   // 화면이 꺼져도 끊기지 않게
            mp.setDataSource(f.absolutePath)
            mp.setOnCompletionListener { onEnd(svc.applicationContext, it, g) }
            mp.setOnErrorListener { p, _, _ -> onEnd(svc.applicationContext, p, g); true }
            mp.prepare()
        } catch (e: Exception) {
            try { mp.release() } catch (_: Exception) { }
            f.delete()
            throw IllegalStateException("재생 못 함(${e.javaClass.simpleName})")
        }
        synchronized(lock) {
            val why = if (gen.get() != g) "다른 명령이 와서 취소" else if (Prefs.isPaused(svc)) "사용자가 멈춤을 눌렀다" else null
            if (why != null) { try { mp.release() } catch (_: Exception) { }; f.delete(); throw IllegalStateException(why) }
            releaseLocked()
            try { mp.start() } catch (e: Exception) { try { mp.release() } catch (_: Exception) { }; f.delete(); throw IllegalStateException("재생 못 함(${e.javaClass.simpleName})") }
            player = mp; file = f; idx = i
        }
    }

    /** 한 곡이 끝나면 다음 곡(같은 명령 세대일 때만) */
    private fun onEnd(ctx: Context, p: MediaPlayer, g: Long) {
        synchronized(lock) { if (player !== p) return; releaseLocked() }
        if (gen.get() != g || Prefs.isPaused(ctx)) return
        val svc = AgentService.instance ?: return
        Thread {
            try { startFrom(svc, synchronized(lock) { idx + 1 }, g, System.currentTimeMillis()) } catch (_: Exception) { }
        }.start()
    }

    private fun releaseLocked() {
        player?.let { try { it.stop() } catch (_: Exception) { }; try { it.release() } catch (_: Exception) { } }
        player = null
        file?.delete(); file = null
    }

    /** stop_sound·멈춤 버튼·서비스 꺼짐 — 목록도 비운다 */
    fun stop() {
        val c = synchronized(lock) { releaseLocked(); gen.incrementAndGet(); queue = emptyList(); idx = -1; current.also { current = null } }
        try { c?.cancel() } catch (_: Exception) { }   // 받는 중이던 요청도 바로 끊는다
    }

    fun playing(): Boolean = synchronized(lock) { try { player?.isPlaying == true } catch (_: Exception) { false } }

    fun status(): JSONObject = synchronized(lock) {
        val cur = queue.getOrNull(idx)
        val o = JSONObject().put("playing", try { player?.isPlaying == true } catch (_: Exception) { false })
            .put("query", query).put("index", if (cur != null) idx + 1 else 0).put("queue", queue.size)
        if (cur != null) o.put("title", cur.title).put("artist", cur.artist).put("sec", cur.sec)
        player?.let { try { o.put("positionSec", it.currentPosition / 1000) } catch (_: Exception) { } }
        o.put("upNext", JSONArray(queue.drop(idx + 1).take(3).map { it.title }))
    }
}
