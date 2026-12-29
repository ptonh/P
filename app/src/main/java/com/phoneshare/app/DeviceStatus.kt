package com.phoneshare.app

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * B7：读到 x-probe 后 POST /api/rc/status 回传设备状态。
 * 状态串不含 PIN / token；日志不写状态串。
 */
object DeviceStatus {
    @Volatile private var lastProbeId: Long = -1L
    @Volatile private var lastRx: Long = -1L
    @Volatile private var lastTx: Long = -1L
    @Volatile private var lastSampleAt: Long = 0L
    @Volatile private var lastD: Int = 0
    @Volatile private var lastU: Int = 0

    /** 每次轮询调用：更新 TrafficStats 采样。 */
    @JvmStatic
    fun sample(@Suppress("UNUSED_PARAMETER") ctx: Context? = null) {
        val now = System.currentTimeMillis()
        val rx = try { TrafficStats.getTotalRxBytes() } catch (_: Throwable) { -1L }
        val tx = try { TrafficStats.getTotalTxBytes() } catch (_: Throwable) { -1L }
        if (rx >= 0 && tx >= 0 && lastRx >= 0 && lastSampleAt > 0) {
            val sec = (now - lastSampleAt) / 1000.0
            if (sec >= 2.0) {
                lastD = (((rx - lastRx) / sec) / 1024.0).toInt().coerceIn(0, 99999)
                lastU = (((tx - lastTx) / sec) / 1024.0).toInt().coerceIn(0, 99999)
            }
        } else if (lastSampleAt == 0L) {
            lastD = 0
            lastU = 0
        }
        if (rx >= 0) lastRx = rx
        if (tx >= 0) lastTx = tx
        lastSampleAt = now
    }

    @JvmStatic
    fun onProbeHeader(ctx: Context, raw: String?) {
        if (raw.isNullOrBlank()) return
        val id = raw.trim().toLongOrNull() ?: return
        if (id == lastProbeId) return
        lastProbeId = id
        val app = ctx.applicationContext
        Thread({ postStatus(app, id) }, "device-status").start()
    }

    private fun postStatus(ctx: Context, id: Long) {
        val t0 = System.currentTimeMillis()
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        @Suppress("DEPRECATION")
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phoneshare:status")
        wl.setReferenceCounted(false)
        try {
            try {
                wl.acquire(30_000L)
            } catch (_: Throwable) {}
            val delay = System.currentTimeMillis() - id
            Logx.add("收到探测 id=$id 延迟=${delay}ms")
            val ap = ctx.getSharedPreferences(DeviceReg.PREFS, Context.MODE_PRIVATE)
            val st = ctx.getSharedPreferences("bg_state", Context.MODE_PRIVATE)
            val chat = ap.getString("chat_url", "") ?: ""
            val name = st.getString("name", "") ?: ""
            val token = st.getString("token", "") ?: ""
            if (chat.isEmpty() || name.isEmpty() || token.isEmpty()) {
                Logx.add("状态回传跳过：无账号")
                return
            }
            val u = Uri.parse(chat)
            val base = (u.scheme ?: "https") + "://" + (u.authority ?: return)
            val body = JSONObject()
                .put("dev", DeviceId.get(ctx))
                .put("id", id)
                .put("st", buildStatus(ctx))
                .toString()
            var c: HttpURLConnection? = null
            try {
                c = (URL("$base/api/rc/status").openConnection() as HttpURLConnection)
                c.requestMethod = "POST"
                c.connectTimeout = 8000
                c.readTimeout = 8000
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.setRequestProperty("x-name", URLEncoder.encode(name, "UTF-8").replace("+", "%20"))
                c.setRequestProperty("x-token", token)
                c.setRequestProperty("x-grant", st.getString("grant", "") ?: "")
                c.setRequestProperty("x-lgrant", st.getString("lgrant", "") ?: "")
                OutputStreamWriter(c.outputStream, Charsets.UTF_8).use { it.write(body) }
                val code = c.responseCode
                Logx.add("状态回传 http=$code 耗时=${System.currentTimeMillis() - t0}ms")
                try {
                    val stream = if (code in 200..299) c.inputStream else c.errorStream
                    stream?.use { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText() }
                } catch (_: Throwable) {}
            } catch (e: Throwable) {
                Logx.add("状态回传失败 " + e.javaClass.simpleName + " 耗时=${System.currentTimeMillis() - t0}ms")
            } finally {
                try { c?.disconnect() } catch (_: Throwable) {}
            }
        } finally {
            try {
                if (wl.isHeld) wl.release()
            } catch (_: Throwable) {}
        }
    }


    fun buildStatus(ctx: Context): String {
        val parts = ArrayList<String>(16)
        parts.add("n=" + netType(ctx))
        parts.add("r=" + liveLevel(ctx))
        parts.add("m=" + if (PollService.isScheduledMode()) "1" else "0")
        try {
            if (ScheduleHelper.isOn(ctx)) {
                parts.add("sh=" + ScheduleHelper.hours(ctx))
            }
        } catch (_: Throwable) {}
        val (d, u) = speeds()
        parts.add("d=$d")
        parts.add("u=$u")
        parts.add("b=" + batteryPct(ctx))
        parts.add("c=" + if (isCharging(ctx)) "1" else "0")
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        parts.add("s=" + if (try { pm.isInteractive } catch (_: Throwable) { false }) "1" else "0")
        val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
        parts.add("k=" + if (try { km.isKeyguardLocked } catch (_: Throwable) { false }) "1" else "0")
        parts.add("a=" + if (ControlHandler.serviceEnabled()) "1" else "0")
        parts.add("p=" + if (PinStore.has(ctx)) "1" else "0")
        try {
            val fp = PinCrypto.fingerprint(ctx)
            if (!fp.isNullOrEmpty()) parts.add("f=$fp")
        } catch (_: Throwable) {}
        parts.add("t=" + if (NotificationManagerCompat.from(ctx).areNotificationsEnabled()) "1" else "0")
        parts.add("o=" + if (try { pm.isIgnoringBatteryOptimizations(ctx.packageName) } catch (_: Throwable) { false }) "1" else "0")
        parts.add("g=" + if (DeviceReg.isControlAllowed(ctx)) "1" else "0")
        parts.add("w=" + if (DeviceReg.isWakeAllowed(ctx)) "1" else "0")
        parts.add("v=" + versionCode(ctx))
        parts.add("l=" + if (Settings.canDrawOverlays(ctx)) "1" else "0")
        parts.add("h=" + if (ScreenshotHandler.canScreenshotNow(ctx)) "1" else "0")
        var s = parts.joinToString(";")
        if (s.length > 150) s = s.take(150)
        return s
    }

    private fun liveLevel(ctx: Context): Int {
        return try {
            val hold = DeviceReg.isLiveHold(ctx)
            val cpu = DeviceReg.isLiveCpu(ctx)
            when {
                !hold -> 0
                cpu -> 2
                else -> 1
            }
        } catch (_: Throwable) {
            0
        }
    }

    private fun speeds(): Pair<Int, Int> {
        sample()
        return Pair(lastD, lastU)
    }

    private fun versionCode(ctx: Context): Int {
        return try {
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt() else @Suppress("DEPRECATION") pi.versionCode
        } catch (_: Throwable) { 0 }
    }

    private fun netType(ctx: Context): String {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val n = cm.activeNetwork ?: return "x"
            val caps = cm.getNetworkCapabilities(n) ?: return "x"
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "w"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "m"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "e"
                else -> "o"
            }
        } catch (_: Throwable) { "o" }
    }

    private fun batteryPct(ctx: Context): Int {
        return try {
            val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) ((level * 100f) / scale).toInt().coerceIn(0, 100) else 0
        } catch (_: Throwable) { 0 }
    }

    private fun isCharging(ctx: Context): Boolean {
        return try {
            val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val st = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
        } catch (_: Throwable) { false }
    }
}
