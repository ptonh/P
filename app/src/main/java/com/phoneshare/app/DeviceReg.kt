package com.phoneshare.app

import android.content.Context
import android.net.Uri
import android.os.Build
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * POST /api/rc/device 设备登记 / 撤销。后台线程调用；失败只写日志。
 */
object DeviceReg {
    const val PREFS = "app_prefs"
    const val KEY_ALLOW_WAKE = "allow_wake"
    const val KEY_DEVICE_NAME = "device_name"
    const val KEY_ALLOW_CONTROL = "allow_control"
    private const val KEY_LAST_REG = "device_reg_at"
    private const val HEARTBEAT_MS = 30L * 60L * 1000L

    @Volatile private var lastRegName: String = ""

    fun isWakeAllowed(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ALLOW_WAKE, false)

    fun deviceName(ctx: Context): String {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val n = p.getString(KEY_DEVICE_NAME, "")?.trim().orEmpty()
        if (n.isNotEmpty()) return n.take(30)
        return (Build.MODEL ?: "phone").take(30)
    }

    fun setDeviceName(ctx: Context, name: String) {
        val n = name.trim().take(30).ifEmpty { (Build.MODEL ?: "phone").take(30) }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_DEVICE_NAME, n).apply()
    }

    /** 后台线程：off=false 登记，off=true 撤销。 */
    fun registerAsync(ctx: Context, off: Boolean) {
        val app = ctx.applicationContext
        Thread({
            try {
                registerSync(app, off)
            } catch (e: Throwable) {
                Logx.add("设备登记异常 " + e.javaClass.simpleName)
            }
        }, "device-reg").start()
    }

    fun maybeHeartbeat(ctx: Context) {
        if (!isWakeAllowed(ctx)) return
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val last = p.getLong(KEY_LAST_REG, 0L)
        if (System.currentTimeMillis() - last < HEARTBEAT_MS) return
        // 账号名变化也重新登记
        val st = ctx.getSharedPreferences("bg_state", Context.MODE_PRIVATE)
        val name = st.getString("name", "") ?: ""
        if (name.isNotEmpty() && name != lastRegName) {
            registerSync(ctx, false)
            return
        }
        registerSync(ctx, false)
    }

    /** 轮询里：账号名变了立刻重登。 */
    fun onPollTick(ctx: Context) {
        if (!isWakeAllowed(ctx)) return
        val st = ctx.getSharedPreferences("bg_state", Context.MODE_PRIVATE)
        val name = st.getString("name", "") ?: ""
        if (name.isNotEmpty() && name != lastRegName) {
            registerSync(ctx, false)
        } else {
            maybeHeartbeat(ctx)
        }
    }

    private fun registerSync(ctx: Context, off: Boolean) {
        val ap = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val st = ctx.getSharedPreferences("bg_state", Context.MODE_PRIVATE)
        val chat = ap.getString("chat_url", "") ?: ""
        val name = st.getString("name", "") ?: ""
        val token = st.getString("token", "") ?: ""
        if (chat.isEmpty() || name.isEmpty() || token.isEmpty()) {
            Logx.add("设备登记跳过：无账号")
            return
        }
        val u = Uri.parse(chat)
        val base = (u.scheme ?: "https") + "://" + (u.authority ?: return)
        val body = JSONObject()
            .put("dev", DeviceId.get(ctx))
            .put("name", deviceName(ctx))
            .put("off", if (off) 1 else 0)
            .toString()
        var c: HttpURLConnection? = null
        try {
            c = (URL("$base/api/rc/device").openConnection() as HttpURLConnection)
            c.requestMethod = "POST"
            c.connectTimeout = 10000
            c.readTimeout = 10000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            c.setRequestProperty("x-name", enc(name))
            c.setRequestProperty("x-token", token)
            c.setRequestProperty("x-grant", st.getString("grant", "") ?: "")
            c.setRequestProperty("x-lgrant", st.getString("lgrant", "") ?: "")
            OutputStreamWriter(c.outputStream, Charsets.UTF_8).use { it.write(body) }
            val code = c.responseCode
            val stream = try { if (code in 200..299) c.inputStream else c.errorStream } catch (_: Throwable) { null }
            val resp = stream?.use { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText() } ?: ""
            if (code == 200) {
                lastRegName = if (off) "" else name
                ap.edit().putLong(KEY_LAST_REG, System.currentTimeMillis()).apply()
                Logx.add(if (off) "设备已撤销登记" else "设备已登记")
            } else {
                Logx.add("设备登记失败 http=$code")
            }
            // 不写 body（可能含敏感信息）
            resp.length // keep
        } catch (e: Throwable) {
            Logx.add("设备登记失败 " + e.javaClass.simpleName)
        } finally {
            try { c?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun enc(s: String): String =
        URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}
