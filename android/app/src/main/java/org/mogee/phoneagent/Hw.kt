package org.mogee.phoneagent

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 화면과 상관없는 하드웨어 명령(0.4.0) — `hw {op, ...}`
 * 손전등·진동·음량·밝기·화면 켜기/끄기·말하기·소리 재생·클립보드·센서·상태.
 * 화면이 꺼져 있거나 잠겨 있어도 된다(멈춤 버튼은 그대로 먹는다).
 */
object Hw {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var torchOn: Boolean? = null
    @Volatile private var torchId: String? = null       // 상태를 지켜볼 카메라(우리가 켜고 끄는 것)
    @Volatile private var torchByUs = false             // 우리가 켠 손전등인지(멈춤 때 끄려고)
    private var torchCb: CameraManager.TorchCallback? = null

    /** 메인 스레드에서 실행하고 결과를 기다린다(클립보드·TTS 처럼 루퍼가 필요한 것) */
    fun <T> onMain(timeoutMs: Long = 5000, block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val latch = CountDownLatch(1)
        val state = java.util.concurrent.atomic.AtomicInteger(0)   // 0 대기 · 1 실행함 · 2 포기함
        var out: Result<T>? = null
        main.post { if (state.compareAndSet(0, 1)) { out = runCatching(block); latch.countDown() } }
        // 시간 안에 시작도 못 했으면 포기 — 실패라고 답한 뒤에 뒤늦게 실행되지 않게
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS) && state.compareAndSet(0, 2)) throw IllegalStateException("폰이 응답하지 않음(메인 스레드 대기 초과)")
        // 시작은 했는데 끝나지 않으면(시스템 호출이 멈춤) 워커가 영영 묶이지 않게 한 번 더 기한을 둔다
        if (!latch.await(timeoutMs * 2, TimeUnit.MILLISECONDS)) throw IllegalStateException("폰이 응답하지 않음 — 실행됐는지 알 수 없음")
        return out!!.getOrThrow()
    }

    fun run(svc: AgentService, a: JSONObject): Any = when (val op = a.getString("op")) {
        "status" -> status(svc)
        "torch" -> torch(svc, a.getBoolean("on"))
        "vibrate" -> vibrate(svc, a.optLong("ms", 500).coerceIn(50, 5000))
        "volume" -> volume(svc, a.optString("stream", "music"), a.getInt("level"))
        "brightness" -> brightness(svc, a)
        "open_write_settings" -> openWriteSettings(svc)
        "screen" -> screen(svc, a.getBoolean("on"))
        "say" -> HwSound.say(svc, a)
        "play" -> HwSound.play(svc, a)
        "stop_sound" -> HwSound.stop()
        // 유튜브 음악 바로 틀기(유튜브 앱 안 씀, 광고 없음) — music{query, volume?} · music_next · music_status
        "music", "music_next", "music_status" -> Music.run(svc, op, a)
        "clipboard_set" -> clipSet(svc, a.getString("text"))
        "clipboard_get" -> clipGet(svc)
        "sensors" -> HwSensors.read(svc, a)
        else -> throw IllegalArgumentException("모르는 hw op: $op")
    }

    // ── 손전등 ──
    private fun torchCamera(cm: CameraManager): String =
        cm.cameraIdList.firstOrNull {
            val c = cm.getCameraCharacteristics(it)
            c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
        ?: throw IllegalStateException("이 폰에는 플래시가 없음")

    @Synchronized
    private fun watchTorch(cm: CameraManager) {
        if (torchCb != null) return
        val id = torchCamera(cm)
        val cb = object : CameraManager.TorchCallback() {
            // 플래시 달린 카메라가 여럿이어도 우리가 쓰는 카메라 것만 본다
            override fun onTorchModeChanged(cam: String, enabled: Boolean) { if (cam == id) torchOn = enabled }
            override fun onTorchModeUnavailable(cam: String) { if (cam == id) torchOn = null }
        }
        cm.registerTorchCallback(cb, main)
        torchId = id; torchCb = cb
    }

    private fun torch(svc: AgentService, on: Boolean): JSONObject {
        val cm = svc.getSystemService(CameraManager::class.java)
        watchTorch(cm)
        if (on) torchByUs = true   // 켜기 전에 표시 — 켠 직후 멈춤을 눌러도 꺼지게
        try { cm.setTorchMode(torchId ?: torchCamera(cm), on) }
        catch (e: android.hardware.camera2.CameraAccessException) { throw IllegalStateException("손전등을 못 바꿈 — 카메라를 다른 앱이 쓰는 중일 수 있음(${e.reason})") }
        if (!on) torchByUs = false
        // 켜는 사이 사용자가 멈춤을 눌렀으면 되돌린다
        if (on && Prefs.isPaused(svc)) { quiet(svc); throw IllegalStateException("사용자가 멈춤을 눌렀다 — 손전등 끔") }
        Thread.sleep(200)
        return JSONObject().put("torch", torchOn ?: on)
    }

    /** 사용자가 멈춤을 눌렀을 때 — 우리가 낸 소리·진동·손전등을 바로 끈다(멈춤 중엔 끄는 명령도 못 받으므로) */
    fun quiet(ctx: Context) {
        val app = ctx.applicationContext
        // 메인 스레드(멈춤 버튼)에서 불린다 — 소리 엔진·카메라 호출이 늦어도 화면이 멎지 않게 따로 돌린다
        Thread {
            try { HwSound.stop() } catch (_: Exception) { }
            try { app.getSystemService(Vibrator::class.java)?.cancel() } catch (_: Exception) { }
            if (torchByUs) try {
                val cm = app.getSystemService(CameraManager::class.java)
                cm.setTorchMode(torchId ?: torchCamera(cm), false); torchByUs = false
            } catch (_: Exception) { }
        }.start()
    }

    /** 서비스가 꺼질 때 */
    @Synchronized
    fun shutdown(ctx: Context) {
        torchCb?.let { try { ctx.getSystemService(CameraManager::class.java).unregisterTorchCallback(it) } catch (_: Exception) { } }
        torchCb = null; torchOn = null
    }

    // ── 진동 ──
    @Suppress("DEPRECATION")
    private fun vibrate(svc: AgentService, ms: Long): String {
        val v = svc.getSystemService(Vibrator::class.java)
        if (v == null || !v.hasVibrator()) throw IllegalStateException("이 폰에는 진동 모터가 없음")
        // 알람 용도로 표시 — 앱이 화면에 없어도 울리게
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
        v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE), attrs)
        return "진동 ${ms}ms"
    }

    // ── 음량(0~100%) ──
    internal fun streamOf(name: String) = when (name) {
        "music", "media" -> AudioManager.STREAM_MUSIC
        "ring" -> AudioManager.STREAM_RING
        "alarm" -> AudioManager.STREAM_ALARM
        "notification" -> AudioManager.STREAM_NOTIFICATION
        "call" -> AudioManager.STREAM_VOICE_CALL
        else -> throw IllegalArgumentException("stream 은 music·ring·alarm·notification·call")
    }

    internal fun setVolume(ctx: Context, stream: Int, percent: Int): Int {
        val am = ctx.getSystemService(AudioManager::class.java)
        val max = am.getStreamMaxVolume(stream)
        val min = if (Build.VERSION.SDK_INT >= 28) am.getStreamMinVolume(stream) else 0
        val idx = Math.round(percent.coerceIn(0, 100) / 100f * max).coerceIn(min, max)
        try { am.setStreamVolume(stream, idx, 0) }
        catch (e: SecurityException) { throw IllegalStateException("이 음량은 못 바꿈(방해 금지 모드 권한 필요)") }
        return Math.round(am.getStreamVolume(stream) * 100f / max)
    }

    private fun volume(svc: AgentService, stream: String, level: Int): JSONObject =
        JSONObject().put("stream", stream).put("level", setVolume(svc, streamOf(stream), level))

    // ── 밝기(0~100%) — '시스템 설정 수정' 허용이 있어야 한다 ──
    private fun brightness(svc: AgentService, a: JSONObject): JSONObject {
        if (!Settings.System.canWrite(svc))
            throw IllegalStateException("밝기를 바꾸려면 '시스템 설정 수정' 허용이 필요 — hw op=open_write_settings 로 설정 화면을 열어 스위치를 켤 것")
        val cr = svc.contentResolver
        if (a.optBoolean("auto", false)) {
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
            return JSONObject().put("auto", true)
        }
        val pct = a.getInt("level").coerceIn(0, 100)
        Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, Math.round(pct / 100f * 255).coerceIn(1, 255))
        return JSONObject().put("level", pct).put("auto", false)
    }

    private fun openWriteSettings(svc: AgentService): String {
        if (Settings.System.canWrite(svc)) return "이미 허용돼 있음"
        svc.startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${svc.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return "설정 화면을 열었음 — 화면의 허용 스위치를 켜면 됨"
    }

    // ── 화면 켜기/끄기 ──
    private fun screen(svc: AgentService, on: Boolean): JSONObject {
        val pm = svc.getSystemService(PowerManager::class.java)
        if (on) Wake.on(svc)
        else if (pm.isInteractive) {
            if (Build.VERSION.SDK_INT < 28) throw IllegalStateException("화면 끄기는 안드로이드 9 이상만")
            if (!svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)) throw IllegalStateException("화면 끄기 실패")
            Thread.sleep(500)
        }
        return JSONObject().put("screenOn", pm.isInteractive)
            .put("locked", svc.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
    }

    // ── 클립보드 ──
    private fun clipSet(svc: AgentService, text: String): String {
        require(text.length <= 20_000) { "글자가 너무 김(2만 자까지)" }
        onMain { svc.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("phone-agent", text)) }
        return "클립보드에 ${text.length}자 넣음"
    }

    private fun clipGet(svc: AgentService): JSONObject {
        // 직접 든 글자만(주소형 클립을 글자로 바꾸려면 다른 앱의 내용을 읽어야 해서 메인 스레드가 막힐 수 있다)
        val t = onMain { svc.getSystemService(ClipboardManager::class.java).primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()?.take(20_000) }
        return JSONObject().put("text", t ?: JSONObject.NULL).apply {
            if (t == null && Build.VERSION.SDK_INT >= 29) put("note", "못 읽음 — 안드로이드 10 이상은 화면에 떠 있는 앱만 클립보드를 읽을 수 있다(비어 있다는 뜻이 아님)")
        }
    }

    // ── 상태 한 번에 ──
    private fun status(svc: AgentService): JSONObject {
        val o = JSONObject()
        val pm = svc.getSystemService(PowerManager::class.java)
        o.put("screenOn", pm.isInteractive).put("locked", svc.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
            .put("lockSecure", svc.getSystemService(KeyguardManager::class.java).isKeyguardSecure)
        HwSensors.battery(svc)?.let { o.put("battery", it) }
        val am = svc.getSystemService(AudioManager::class.java)
        val vol = JSONObject()
        for (n in listOf("music", "ring", "alarm", "notification")) {
            val s = streamOf(n); val max = am.getStreamMaxVolume(s)
            if (max > 0) vol.put(n, Math.round(am.getStreamVolume(s) * 100f / max))
        }
        o.put("volume", vol).put("ringer", when (am.ringerMode) { AudioManager.RINGER_MODE_SILENT -> "silent"; AudioManager.RINGER_MODE_VIBRATE -> "vibrate"; else -> "normal" })
        try {
            val cr = svc.contentResolver
            o.put("brightness", Math.round(Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS) * 100f / 255).coerceIn(0, 100))
            o.put("brightnessAuto", Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE) == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
        } catch (_: Exception) { }
        o.put("canChangeBrightness", Settings.System.canWrite(svc))
        try { watchTorch(svc.getSystemService(CameraManager::class.java)); torchOn?.let { o.put("torch", it) } } catch (_: Exception) { }
        HwSensors.network(svc)?.let { o.put("network", it) }
        o.put("soundPlaying", HwSound.playing())
        o.put("freeStorageMB", svc.filesDir.usableSpace / (1024 * 1024))
        return o
    }
}
