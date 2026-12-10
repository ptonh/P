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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * POST /api/rc/device 设备登记 / 撤销。
 * 登记一律后台线程单飞；失败按退避重试。
 * 撤销（off=true）在 inFlight 时排队，不丢。
 */
object DeviceReg {
    const val PREFS = "app_prefs"
    const val KEY_ALLOW_WAKE = "allow_wake"
    const val KEY_DEVICE_NAME = "device_name"
    const val KEY_ALLOW_CONTROL = "allow_control"
    const val KEY_ALLOW_CALL = "allow_call"   // 允许被远程语音 / 视频通话，默认与唤醒/控制一致开
    const val KEY_LIVE_HOLD = "live_hold"   // 实时连接（实验），默认关
    const val KEY_LIVE_CPU = "live_cpu"     // 保持 CPU 唤醒，默认关
    /** 从未设置过时默认开（控制 / 唤醒共用）。 */
    const val DEFAULT_ON = true

    private const val KEY_LAST_REG = "device_reg_at"
    private const val HEARTBEAT_MS = 30L * 60L * 1000L
    private const val MIN_BACKOFF_MS = 60_000L
    private const val MAX_BACKOFF_MS = 30L * 60L * 1000L

    @Volatile private var lastRegName: String = ""
    /** 已尝试过的账号名（成功或失败都记），避免失败后每 8 秒 force。 */
    @Volatile private var lastTriedName: String = ""
    @Volatile private var nextRetryAt: Long = 0L
    @Volatile private var backoffMs: Long = MIN_BACKOFF_MS
    private val inFlight = AtomicBoolean(false)
    /** 登记进行中时用户关掉开关：结束后补发 off:1 */
    @Volatile private var pendingOff = false

    fun isWakeAllowed(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ALLOW_WAKE, DEFAULT_ON)

    fun isControlAllowed(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ALLOW_CONTROL, DEFAULT_ON)

    fun isCallAllowed(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ALLOW_CALL, DEFAULT_ON)

    fun isLiveHold(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_LIVE_HOLD, false)

    fun isLiveCpu(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_LIVE_CPU, false)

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

    /**
     * @param force 开关打开 / 改名 / 账号变化：不受退避限制
     * @param off true 撤销登记
     */
    fun registerAsync(ctx: Context, off: Boolean, force: Boolean = true) {
        val app = ctx.applicationContext
        if (off) {
            // 撤销不能丢：若已在飞，记 pending，当前结束后补发
            if (!inFlight.compareAndSet(false, true)) {
                pendingOff = true
                return
            }
            pendingOff = false
            Thread({
                try {
                    registerSync(app, true, force = true)
                } catch (e: Throwable) {
                    Logx.add("设备登记异常 " + e.javaClass.simpleName)
                } finally {
                    finishFlight(app)
                }
            }, "device-reg").start()
            return
        }
        // 登记：单飞，inFlight 时直接丢弃
        if (!inFlight.compareAndSet(false, true)) return
        Thread({
            try {
                registerSync(app, false, force)
            } catch (e: Throwable) {
                Logx.add("设备登记异常 " + e.javaClass.simpleName)
            } finally {
                finishFlight(app)
            }
        }, "device-reg").start()
    }

    /** 结束当前飞行；若期间有 pendingOff，立刻再发撤销。 */
    private fun finishFlight(app: Context) {
        inFlight.set(false)
        if (pendingOff) {
            pendingOff = false
            registerAsync(app, off = true, force = true)
        }
    }

    /** 轮询里调用：不在本线程发网络；只调度后台登记。 */
    fun onPollTick(ctx: Context) {
        if (!isWakeAllowed(ctx)) return
        val st = ctx.getSharedPreferences("bg_state", Context.MODE_PRIVATE)
        val name = st.getString("name", "") ?: ""
        if (name.isEmpty()) return // 无账号：不算失败，等有账号再登

        // 账号第一次出现或换了账号 → 立即 force 一次，并记 lastTriedName
        if (name != lastTriedName) {
            lastTriedName = name
            nextRetryAt = 0L
            registerAsync(ctx, false, force = true)
            return
        }

        // 账号没变：一律走退避 / 心跳
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val last = p.getLong(KEY_LAST_REG, 0L)
        val now = System.currentTimeMillis()
        // 心跳 30 分钟（成功后的周期性重登）
        if (last > 0 && now - last >= HEARTBEAT_MS) {
            registerAsync(ctx, false, force = true)
            return
        }
        // 只有「有待重试的失败」才按退避重登；成功后 nextRetryAt = 0，不再登记，只等 30 分钟心跳
        if (nextRetryAt > 0 && now >= nextRetryAt) {
            registerAsync(ctx, false, force = false)
        }
    }

    /** 同步撤销登记（在清令牌之前调用）。成功会清空 lastRegName/lastTriedName。返回 http 码，无账号返回 -1。 */
    fun unregisterNow(ctx: Context): Int {
        return registerSync(ctx.applicationContext, off = true, force = true)
    }

    private fun registerSync(ctx: Context, off: Boolean, force: Boolean): Int {
        val now = System.currentTimeMillis()
        if (!force && !off && now < nextRetryAt) return -2

        val ap = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val st = ctx.getSharedPreferences("bg_state", Context.MODE_PRIVATE)
        val chat = ap.getString("chat_url", "") ?: ""
        val name = st.getString("name", "") ?: ""
        val token = st.getString("token", "") ?: ""
        if (chat.isEmpty() || name.isEmpty() || token.isEmpty()) {
            // 无账号：不算失败，不退避
            return -1
        }
        val u = Uri.parse(chat)
        val base = (u.scheme ?: "https") + "://" + (u.authority ?: return -1)
        val bodyJo = JSONObject()
            .put("dev", DeviceId.get(ctx))
            .put("name", deviceName(ctx))
            .put("off", if (off) 1 else 0)
        if (!off) {
            try {
                val pk = PinCrypto.publicKeyB64(ctx)
                if (!pk.isNullOrEmpty()) bodyJo.put("pk", pk)
            } catch (_: Throwable) {}
        }
        val body = bodyJo.toString()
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
            val stream = try {
                if (code in 200..299) c.inputStream else c.errorStream
            } catch (_: Throwable) { null }
            val resp = stream?.use { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText() } ?: ""
            if (code == 200) {
                if (off) {
                    lastRegName = ""
                    lastTriedName = ""
                } else {
                    lastRegName = name
                    lastTriedName = name
                }
                nextRetryAt = 0L
                backoffMs = MIN_BACKOFF_MS
                ap.edit().putLong(KEY_LAST_REG, System.currentTimeMillis()).apply()
                Logx.add(if (off) "设备已撤销登记" else "设备已登记")
            } else {
                // 失败也记 lastTriedName，避免 onPollTick 每周期 force
                if (!off) lastTriedName = name
                scheduleBackoff(code, resp)
                val mins = ((nextRetryAt - System.currentTimeMillis()).coerceAtLeast(0) + 59_999) / 60_000
                Logx.add("设备登记失败 http=$code 下次 ${mins} 分钟后")
            }
            return code
        } catch (e: Throwable) {
            if (!off) lastTriedName = name
            scheduleBackoff(0, "")
            val mins = ((nextRetryAt - System.currentTimeMillis()).coerceAtLeast(0) + 59_999) / 60_000
            Logx.add("设备登记失败 http=0 下次 ${mins} 分钟后")
            return 0
        } finally {
            try { c?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun scheduleBackoff(http: Int, body: String) {
        val hard = http == 400 || http == 409 || http == 429 ||
            (http == 503 && body.contains("upgrade"))
        if (hard) {
            backoffMs = MAX_BACKOFF_MS
        } else {
            if (backoffMs < MIN_BACKOFF_MS) backoffMs = MIN_BACKOFF_MS
            else backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
        nextRetryAt = System.currentTimeMillis() + backoffMs
    }

    private fun enc(s: String): String =
        URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}
