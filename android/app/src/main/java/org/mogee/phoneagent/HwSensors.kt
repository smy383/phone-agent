package org.mogee.phoneagent

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** 읽기 전용 값들 — 센서 한 번 읽기·배터리·망 */
object HwSensors {
    private val TYPES = linkedMapOf(
        "light" to Sensor.TYPE_LIGHT,                    // 조도(lux)
        "proximity" to Sensor.TYPE_PROXIMITY,            // 근접(cm, 보통 0 또는 최대)
        "accelerometer" to Sensor.TYPE_ACCELEROMETER,    // 가속도 x,y,z (m/s²) — 놓인 자세·움직임
        "gyroscope" to Sensor.TYPE_GYROSCOPE,
        "magnetic" to Sensor.TYPE_MAGNETIC_FIELD,
        "pressure" to Sensor.TYPE_PRESSURE,              // 기압(hPa)
        "temperature" to Sensor.TYPE_AMBIENT_TEMPERATURE,
        "humidity" to Sensor.TYPE_RELATIVE_HUMIDITY,
    )

    /** {types?: [..], ms?: 300~3000, list?: true} — 센서마다 처음 받은 값 하나 */
    fun read(svc: AgentService, a: JSONObject): JSONObject {
        val sm = svc.getSystemService(SensorManager::class.java)
        if (a.optBoolean("list", false)) {
            val arr = JSONArray()
            sm.getSensorList(Sensor.TYPE_ALL).forEach { arr.put(JSONObject().put("name", it.name).put("type", it.stringType)) }
            return JSONObject().put("available", arr)
        }
        val want = a.optJSONArray("types")?.let { j -> (0 until j.length()).map { j.getString(it) } } ?: TYPES.keys.toList()
        want.firstOrNull { it !in TYPES }?.let { throw IllegalArgumentException("모르는 센서 '$it' — ${TYPES.keys.joinToString("·")}") }
        val ms = a.optLong("ms", 800).coerceIn(300, 3000)
        val got = ConcurrentHashMap<String, FloatArray>()
        val missing = ArrayList<String>()
        val ht = HandlerThread("pa-sensors").apply { start() }
        val listener = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                val name = TYPES.entries.firstOrNull { it.value == e.sensor.type }?.key ?: return
                got.putIfAbsent(name, e.values.clone())
            }
            override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}
        }
        try {
            val h = Handler(ht.looper)
            var n = 0
            for (name in want) {
                val s = sm.getDefaultSensor(TYPES.getValue(name))
                if (s == null || !sm.registerListener(listener, s, SensorManager.SENSOR_DELAY_UI, h)) missing.add(name) else n++
            }
            val until = System.currentTimeMillis() + ms
            while (got.size < n && System.currentTimeMillis() < until) Thread.sleep(40)
        } finally {
            sm.unregisterListener(listener)
            ht.quitSafely()
        }
        val out = JSONObject()
        for (name in want) {
            val v = got[name] ?: continue
            // 값이 하나뿐인 센서는 숫자, 축이 있는 센서는 [x,y,z]
            if (name in setOf("light", "proximity", "pressure", "temperature", "humidity")) out.put(name, round(v[0]))
            else out.put(name, JSONArray(v.take(3).map { round(it) }))
        }
        if (missing.isNotEmpty()) out.put("missing", JSONArray(missing))   // 이 폰에 없는 센서
        val silent = want.filter { it !in missing && it !in got.keys }
        if (silent.isNotEmpty()) out.put("noValue", JSONArray(silent))     // 있지만 시간 안에 값이 안 온 센서(화면 꺼짐 등)
        return out
    }

    private fun round(f: Float): Double = Math.round(f * 100.0) / 100.0

    fun battery(ctx: Context): JSONObject? = try {
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1); val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val st = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val plug = when (i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)) {
            BatteryManager.BATTERY_PLUGGED_AC -> "ac"; BatteryManager.BATTERY_PLUGGED_USB -> "usb"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"; else -> "none"
        }
        JSONObject().put("percent", if (level >= 0 && scale > 0) level * 100 / scale else JSONObject.NULL)
            .put("charging", st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL)
            .put("plugged", plug)
            .put("tempC", i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0)
    } catch (_: Exception) { null }

    /** 지금 기본 망(앱이 서버에 붙으려고 따로 잡은 LTE 와 다를 수 있다) */
    fun network(ctx: Context): JSONObject? = try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) } ?: return JSONObject().put("type", "none")
        val type = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "other"
        }
        JSONObject().put("type", type)
            .put("internet", caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            .put("downKbps", caps.linkDownstreamBandwidthKbps).put("upKbps", caps.linkUpstreamBandwidthKbps)
            .apply { if (Build.VERSION.SDK_INT >= 29 && caps.signalStrength != NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED) put("signalDbm", caps.signalStrength) }
    } catch (_: Exception) { null }
}
