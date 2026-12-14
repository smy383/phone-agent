package org.mogee.phoneagent

import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 폰 스피커로 소리 내기 — say(폰 내장 음성) · play(보내 준 소리 파일) · stop */
object HwSound {
    private const val MAX_AUDIO = 8 * 1024 * 1024
    @Volatile private var tts: TextToSpeech? = null
    private var player: MediaPlayer? = null
    private var file: File? = null
    private val lock = Any()        // player·file 보호(짧게만 쥔다)
    private val initLock = Any()    // 음성 엔진 켜기 — 메인 스레드를 기다리므로 lock 과 따로
    @Volatile private var closed = false
    /** 말하기가 끝나기를 기다리는 쪽에 알림(발화 id → 끝남 신호) */
    private val waiters = java.util.concurrent.ConcurrentHashMap<String, CountDownLatch>()
    /** 발화 id → 어떻게 끝났나(done·error·stopped) */
    private val ends = java.util.concurrent.ConcurrentHashMap<String, String>()
    private fun end(id: String?, how: String) { if (id == null) return; waiters.remove(id)?.let { ends[id] = how; it.countDown() } }

    /** 서비스가 켜질 때 */
    fun open() { closed = false }

    private fun attrs() = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

    private fun volumeArg(svc: AgentService, a: JSONObject) {
        if (a.has("volume") && !a.isNull("volume")) Hw.setVolume(svc, AudioManager.STREAM_MUSIC, a.getInt("volume"))
    }

    private fun engine(svc: AgentService): TextToSpeech = synchronized(initLock) {
        if (closed) throw IllegalStateException("서비스가 꺼지는 중")
        tts?.let { return it }
        val ready = CountDownLatch(1)
        var status = TextToSpeech.ERROR
        val t = Hw.onMain { TextToSpeech(svc.applicationContext) { s -> status = s; ready.countDown() } }
        if (!ready.await(8, TimeUnit.SECONDS) || status != TextToSpeech.SUCCESS) {
            try { t.shutdown() } catch (_: Exception) { }
            throw IllegalStateException("폰의 음성 엔진(TTS)을 못 켬 — 설정 > 일반 > 글자 읽어주기 확인")
        }
        t.setAudioAttributes(attrs())
        t.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) = end(id, "done")
            @Deprecated("deprecated in API 21") override fun onError(id: String?) = end(id, "error")
            override fun onError(id: String?, code: Int) = end(id, "error")
            override fun onStop(id: String?, interrupted: Boolean) = end(id, "stopped")
        })
        // 켜는 사이 서비스가 꺼졌으면 남기지 않는다(꺼짐 표시와 엔진 등록을 같은 잠금으로)
        synchronized(lock) {
            if (closed) { try { t.shutdown() } catch (_: Exception) { }; throw IllegalStateException("서비스가 꺼지는 중") }
            tts = t
        }
        t
    }

    /** {text, lang?, rate?, volume?, wait?} — 말하기를 시작하고 바로 답한다. wait=true 면 다 말할 때까지(최대 40초) 기다린다 */
    fun say(svc: AgentService, a: JSONObject): JSONObject {
        val text = a.getString("text").trim()
        require(text.isNotEmpty() && text.length <= 2000) { "text 는 1~2000자" }
        val t = engine(svc)
        val loc = Locale.forLanguageTag(a.optString("lang", "ko-KR"))
        val r = t.setLanguage(loc)
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED)
            throw IllegalStateException("폰 음성 엔진에 ${loc.toLanguageTag()} 음성이 없음 — 음성 데이터를 받거나 play(소리 파일)로 보낼 것")
        t.setSpeechRate(a.optDouble("rate", 1.0).coerceIn(0.5, 2.0).toFloat())
        volumeArg(svc, a)
        stopPlayer()
        Music.stop()
        val id = "pa-${System.nanoTime()}"
        val wait = a.optBoolean("wait", false)
        val latch = CountDownLatch(1)
        if (wait) waiters[id] = latch
        if (t.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS) {
            waiters.remove(id)
            throw IllegalStateException("말하기 시작 실패")
        }
        // 말하기 시작 직전에 사용자가 멈춤을 눌렀으면 바로 끊는다
        if (Prefs.isPaused(svc)) { try { t.stop() } catch (_: Exception) { }; waiters.remove(id); throw IllegalStateException("사용자가 멈춤을 눌렀다 — 말하기 취소") }
        val out = JSONObject().put("chars", text.length).put("engine", t.defaultEngine ?: "")
        if (!wait) return out.put("speaking", true)
        val got = try { latch.await(40, TimeUnit.SECONDS) } finally { waiters.remove(id) }
        val how = ends.remove(id) ?: "timeout"   // timeout = 40초 넘게 말하는 중이거나 엔진이 소식을 안 줌
        if (!got) ends.remove(id)
        if (how == "error") throw IllegalStateException("폰 음성 엔진이 말하기에 실패")
        return out.put("speaking", how == "timeout").put("finished", how == "done").put("end", how)
    }

    /** {data(base64 소리 파일: mp3·wav·m4a·ogg), volume?, loop?} — 재생을 시작하고 바로 답한다 */
    fun play(svc: AgentService, a: JSONObject): JSONObject {
        val b64 = a.getString("data")
        require(b64.length <= MAX_AUDIO * 4 / 3 + 16) { "소리 파일이 너무 큼(8MB 까지)" }
        val bytes = try { Base64.decode(b64, Base64.DEFAULT) } catch (_: IllegalArgumentException) { throw IllegalArgumentException("data 가 base64 가 아님") }
        require(bytes.isNotEmpty()) { "빈 소리 파일" }
        volumeArg(svc, a)
        try { tts?.stop() } catch (_: Exception) { }
        Music.stop()
        synchronized(lock) {
            if (closed) throw IllegalStateException("서비스가 꺼지는 중")
            if (Prefs.isPaused(svc)) throw IllegalStateException("사용자가 멈춤을 눌렀다 — 재생 취소")
            stopLocked()
            val f = File(svc.cacheDir, "play.bin")
            try { f.writeBytes(bytes) } catch (e: Exception) { f.delete(); throw IllegalStateException("소리 파일을 폰에 못 씀(저장 공간 확인)") }
            file = f
            val mp = MediaPlayer()
            try {
                mp.setAudioAttributes(attrs())
                mp.setDataSource(f.absolutePath)
                mp.isLooping = a.optBoolean("loop", false)
                mp.setOnCompletionListener { done(it) }
                mp.setOnErrorListener { p, _, _ -> done(p); true }
                mp.prepare()
                mp.start()
            } catch (e: Exception) {
                try { mp.release() } catch (_: Exception) { }
                f.delete(); file = null
                throw IllegalStateException("재생 못 함 — 지원하지 않는 소리 파일일 수 있음(${e.javaClass.simpleName})")
            }
            player = mp
            return JSONObject().put("playing", true).put("ms", mp.duration).put("bytes", bytes.size)
        }
    }

    private fun done(p: MediaPlayer) = synchronized(lock) {
        try { p.release() } catch (_: Exception) { }
        if (player === p) { player = null; file?.delete(); file = null }
    }

    private fun stopLocked() {
        player?.let { try { it.stop() } catch (_: Exception) { }; try { it.release() } catch (_: Exception) { } }
        player = null
        file?.delete(); file = null   // 소리 원본을 폰에 남기지 않는다
    }

    private fun stopPlayer() = synchronized(lock) { stopLocked() }

    fun stop(): String {
        stopOthers()
        Music.stop()
        return "소리 멈춤"
    }

    /** 음악(Music)이 새로 틀 때 — 말하기·소리 파일만 끈다 */
    fun stopOthers() {
        synchronized(lock) { stopLocked() }
        try { tts?.stop() } catch (_: Exception) { }
    }

    fun playing(): Boolean =
        synchronized(lock) { try { player?.isPlaying == true } catch (_: Exception) { false } } || (try { tts?.isSpeaking == true } catch (_: Exception) { false }) || Music.playing()

    /** 서비스가 꺼질 때 */
    fun shutdown() {
        val t: TextToSpeech?
        synchronized(lock) { closed = true; stopLocked(); t = tts; tts = null }
        Music.stop()
        try { t?.shutdown() } catch (_: Exception) { }
        waiters.keys.toList().forEach { end(it, "stopped") }
        ends.clear()
    }
}
