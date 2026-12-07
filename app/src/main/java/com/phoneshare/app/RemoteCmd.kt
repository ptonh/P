package com.phoneshare.app

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 远程档位 x-live、远程关闭 x-quit（仅带 x-dev 的响应里处理）。
 */
object RemoteCmd {
    private const val PREFS = "app_prefs"
    private const val KEY_LIVE_TS = "live_ts"
    private const val KEY_QUIT_DONE = "quit_done"
    private val quitting = AtomicBoolean(false)

    @JvmStatic
    fun onLiveHeader(ctx: Context, raw: String?) {
        if (raw.isNullOrBlank()) return
        if (!DeviceReg.isWakeAllowed(ctx)) return
        val parts = raw.trim().split('.')
        if (parts.size < 2) return
        val level = parts[0].toIntOrNull() ?: return
        if (level !in 0..2) return
        val ts = parts[1].toLongOrNull() ?: return
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val prev = p.getLong(KEY_LIVE_TS, 0L)
        if (ts <= prev) return
        p.edit().putLong(KEY_LIVE_TS, ts).apply()
        val hold = level >= 1
        val cpu = level >= 2
        p.edit()
            .putBoolean(DeviceReg.KEY_LIVE_HOLD, hold)
            .putBoolean(DeviceReg.KEY_LIVE_CPU, cpu)
            .apply()
        Logx.add("[实时] 远程设置档位 $level")
        try { PollDiag.add("[实时] 远程设置档位 $level") } catch (_: Throwable) {}
        try { MainActivity.notifyLiveSwitchesChanged() } catch (_: Throwable) {}
    }


    private const val KEY_SCHED_TS = "sched_ts"

    @JvmStatic
    fun onSchedHeader(ctx: Context, raw: String?) {
        if (raw.isNullOrBlank()) return
        if (!DeviceReg.isWakeAllowed(ctx)) return
        val parts = raw.trim().split('.')
        if (parts.size < 3) return
        val on = parts[0].toIntOrNull() ?: return
        if (on != 0 && on != 1) return
        val hours = parts[1].toIntOrNull() ?: return
        if (hours !in 1..12) return
        val ts = parts[2].toLongOrNull() ?: return
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val prev = p.getLong(KEY_SCHED_TS, 0L)
        if (ts <= prev) return
        p.edit().putLong(KEY_SCHED_TS, ts).apply()
        if (on == 1) {
            ScheduleHelper.setHours(ctx, hours)
            if (ScheduleHelper.fixedTimes(ctx).isNotEmpty()) {
                try { SchedLog.line(ctx, "固定时刻优先，间隔未生效") } catch (_: Throwable) {}
            }
            ScheduleHelper.setOn(ctx, true)
            // 若服务正在跑且非定时模式 → 转入定时模式（不保持）
            try { PollService.enterScheduledFromRemote() } catch (_: Throwable) {}
        } else {
            ScheduleHelper.setOn(ctx, false)
            try { PollService.clearScheduledMode() } catch (_: Throwable) {}
        }
        SchedLog.line(ctx, "远程设置 开关 $on 间隔 $hours 小时")
        try { PollDiag.add("[定时] 远程设置 开关=$on 间隔=${hours}h") } catch (_: Throwable) {}
        try { MainActivity.notifySchedUiChanged() } catch (_: Throwable) {}
    }

    @JvmStatic
    fun onQuitHeader(ctx: Context, raw: String?) {
        if (raw.isNullOrBlank()) return
        if (!DeviceReg.isWakeAllowed(ctx)) return
        val parts = raw.trim().split('.')
        if (parts.size < 2) return
        val ts = parts[0].toLongOrNull() ?: return
        val remain = parts[1].toLongOrNull() ?: return
        if (remain <= 0) return
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val done = p.getLong(KEY_QUIT_DONE, 0L)
        if (ts <= done) return
        if (!quitting.compareAndSet(false, true)) return
        p.edit().putLong(KEY_QUIT_DONE, ts).apply()
        Logx.add("[远程] 收到关闭应用指令")
        try { PollDiag.add("[远程] 收到关闭应用指令") } catch (_: Throwable) {}
        val app = ctx.applicationContext
        Thread({
            try {
                try { if (NativeShare.isCapturing()) NativeShare.stop("remote-quit", true) } catch (_: Throwable) {}
                try {
                    app.stopService(Intent(app, ShareService::class.java))
                } catch (_: Throwable) {}
                // 状态上报：r=0 q=1，id=0
                try { postQuitStatus(app) } catch (_: Throwable) {}
            } finally {
                Handler(Looper.getMainLooper()).post {
                    finishQuit(app)
                }
            }
        }, "remote-quit").start()
    }

    /** 关闭前最后一次状态，不走 postStatus 探测日志。主线程最多等 2 秒。 */
    private fun postQuitStatus(ctx: Context) {
        val t = Thread({
            try {
                val ap = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val st = ctx.getSharedPreferences("bg_state", Context.MODE_PRIVATE)
                val chat = ap.getString("chat_url", "") ?: ""
                val name = st.getString("name", "") ?: ""
                val token = st.getString("token", "") ?: ""
                if (chat.isEmpty() || name.isEmpty() || token.isEmpty()) return@Thread
                val u = Uri.parse(chat)
                val base = (u.scheme ?: "https") + "://" + (u.authority ?: return@Thread)
                var status = DeviceStatus.buildStatus(ctx)
                // 强制 r=0，并加 q=1（控制长度）
                status = forceRQ(status, r = 0, q = 1)
                val body = JSONObject()
                    .put("dev", DeviceId.get(ctx))
                    .put("id", 0)
                    .put("st", status)
                    .toString()
                var c: HttpURLConnection? = null
                try {
                    c = (URL("$base/api/rc/status").openConnection() as HttpURLConnection)
                    c.requestMethod = "POST"
                    c.connectTimeout = 1500
                    c.readTimeout = 1500
                    c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    c.setRequestProperty("x-name", URLEncoder.encode(name, "UTF-8").replace("+", "%20"))
                    c.setRequestProperty("x-token", token)
                    c.setRequestProperty("x-grant", st.getString("grant", "") ?: "")
                    c.setRequestProperty("x-lgrant", st.getString("lgrant", "") ?: "")
                    OutputStreamWriter(c.outputStream, Charsets.UTF_8).use { it.write(body) }
                    c.responseCode
                } catch (_: Throwable) {
                } finally {
                    try { c?.disconnect() } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {}
        }, "quit-status")
        t.start()
        try { t.join(2000L) } catch (_: Throwable) {}
    }

    private fun forceRQ(st: String, r: Int, q: Int): String {
        val map = LinkedHashMap<String, String>()
        for (part in st.split(';')) {
            val i = part.indexOf('=')
            if (i > 0) map[part.substring(0, i)] = part.substring(i + 1)
        }
        map["r"] = r.toString()
        map["q"] = q.toString()
        // 优先保留 n,r,q 再及其它
        val order = listOf("n", "r", "q", "d", "u", "b", "c", "s", "k", "a", "p", "f", "t", "o", "g", "w", "v", "l", "h")
        val parts = ArrayList<String>()
        for (k in order) {
            val v = map.remove(k) ?: continue
            parts.add("$k=$v")
        }
        for ((k, v) in map) parts.add("$k=$v")
        var s = parts.joinToString(";")
        if (s.length > 150) s = s.take(150)
        return s
    }

    private fun finishQuit(ctx: Context) {
        try {
            // 停 PollService
            try {
                val i = Intent(ctx, PollService::class.java)
                ctx.stopService(i)
            } catch (_: Throwable) {}
            // 关 Activity
            try {
                if (Build.VERSION.SDK_INT >= 21) {
                    val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                    for (t in am.appTasks) {
                        try { t.finishAndRemoveTask() } catch (_: Throwable) {}
                    }
                }
            } catch (_: Throwable) {}
            try {
                ChatActivity.current?.get()?.let { act ->
                    try {
                        if (Build.VERSION.SDK_INT >= 21) act.finishAndRemoveTask()
                        else act.finish()
                    } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {}
            try {
                // MainActivity 若在栈上
                // no-op
            } catch (_: Throwable) {}
        } finally {
            Handler(Looper.getMainLooper()).postDelayed({
                try { Process.killProcess(Process.myPid()) } catch (_: Throwable) {}
            }, 500L)
        }
    }
}
