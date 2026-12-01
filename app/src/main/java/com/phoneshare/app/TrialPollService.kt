package com.phoneshare.app

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import java.net.HttpURLConnection
import java.net.URL

/**
 * 试验3：每 8 秒记一次实际间隔，并向聊天页 origin 发 GET。试完删除。
 * 模式 A 无保护；B 加 PARTIAL_WAKE_LOCK；C 同 B（白名单由界面去开）；D 再用精确闹钟链式调度。
 */
class TrialPollService : Service() {

    private var partial: PowerManager.WakeLock? = null
    private var nextPlanned = 0L
    private var lastActual = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                running = false
                cancelAlarm()
                releasePartial()
                try { startFg() } catch (_: Throwable) {}
                try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Throwable) {}
                stopSelf()
                TrialLog.line(this, "试验3停止")
                return START_NOT_STICKY
            }
            ACTION_START -> {
                // 先作废旧链，再开新链（避免 A 未停就开 B 出现双链）
                gen++
                cancelAlarm()
                releasePartial()
                mode = intent.getStringExtra("mode") ?: "A"
                running = true
                nextPlanned = 0L
                lastActual = 0L
                startFg()
                if (mode == "B" || mode == "C" || mode == "D") acquirePartial() else releasePartial()
                if (mode == "D" && !exactAllowed()) {
                    TrialLog.line(this, "无法使用精确闹钟")
                    running = false
                    releasePartial()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                TrialLog.line(this, "试验3开始 模式=$mode")
                TrialLog.csvMark(this, "# start 模式=$mode")
                tick()
            }
            ACTION_TICK -> {
                if (!running) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startFg()
                if (mode == "B" || mode == "C" || mode == "D") acquirePartial()
                tick()
            }
        }
        return START_NOT_STICKY
    }

    private fun tick() {
        val now = System.currentTimeMillis()
        if (nextPlanned == 0L) nextPlanned = now
        val skew = now - nextPlanned
        val interval = if (lastActual == 0L) 0L else now - lastActual
        lastActual = now
        nextPlanned += 8_000L
        Thread({
            val t0 = System.currentTimeMillis()
            val ok = ping()
            val cost = System.currentTimeMillis() - t0
            TrialLog.csv(this, now, interval, skew, ok, cost)
            TrialLog.line(this, "轮询 间隔=${interval}ms 偏差=${skew}ms 网络=${if (ok) "成功" else "失败"} 耗时=${cost}ms")
        }, "trial-poll-net").start()
        if (!running) return
        if (mode == "D") scheduleNext()
        else if (running) {
            val i = Intent(this, TrialPollService::class.java).setAction(ACTION_TICK)
            val app = applicationContext
            val g = gen
            android.os.Handler(mainLooper).postDelayed({
                if (g != gen) return@postDelayed
                if (running && mode != "D") {
                    try {
                        if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(i) else app.startService(i)
                    } catch (e: Throwable) {
                        TrialLog.line(app, "后台启动服务失败 " + e.javaClass.simpleName)
                    }
                }
            }, 8_000L)
        }
    }

    private fun ping(): Boolean {
        val chat = getSharedPreferences("app_prefs", MODE_PRIVATE).getString("chat_url", "") ?: ""
        if (chat.isEmpty()) return false
        val u = Uri.parse(chat)
        if (u.scheme.isNullOrEmpty() || u.authority.isNullOrEmpty()) return false
        val origin = u.scheme + "://" + u.authority + "/"
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(origin).openConnection() as HttpURLConnection)
            conn.connectTimeout = 5_000
            conn.readTimeout = 5_000
            conn.requestMethod = "GET"
            conn.instanceFollowRedirects = false
            val code = conn.responseCode
            code in 100..599
        } catch (_: Throwable) {
            false
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun exactAllowed(): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        return am.canScheduleExactAlarms()
    }

    private fun scheduleNext() {
        if (!exactAllowed()) {
            TrialLog.line(this, "无法使用精确闹钟")
            return
        }
        val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val i = Intent(this, TrialPollService::class.java).setAction(ACTION_TICK)
        val pi = PendingIntent.getForegroundService(
            this, REQ, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val whenMs = SystemClock.elapsedRealtime() + 8_000L
        try {
            am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, whenMs, pi)
        } catch (e: Throwable) {
            TrialLog.line(this, "无法使用精确闹钟 " + e.javaClass.simpleName)
        }
    }

    private fun cancelAlarm() {
        val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val i = Intent(this, TrialPollService::class.java).setAction(ACTION_TICK)
        val pi = PendingIntent.getForegroundService(
            this, REQ, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try { am.cancel(pi) } catch (_: Throwable) {}
    }

    private fun acquirePartial() {
        if (partial?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phoneshare:trial-poll")
        wl.setReferenceCounted(false)
        try { wl.acquire(3 * 60 * 60 * 1000L) } catch (_: Throwable) {}
        partial = wl
    }

    private fun releasePartial() {
        try { if (partial?.isHeld == true) partial?.release() } catch (_: Throwable) {}
        partial = null
    }

    private fun startFg() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(CH, "试验", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
        val n = NotificationCompat.Builder(this, CH)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("试验中")
            .setContentText("8秒轮询 模式=$mode")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NID, n)
        }
    }

    override fun onDestroy() {
        releasePartial()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.phoneshare.app.trial.POLL_START"
        const val ACTION_TICK = "com.phoneshare.app.trial.POLL_TICK"
        const val ACTION_STOP = "com.phoneshare.app.trial.POLL_STOP"
        private const val CH = "trial_poll"
        private const val NID = 7102
        private const val REQ = 72

        @Volatile
        var running = false

        @Volatile
        var mode = "A"

        @Volatile
        var gen: Int = 0

        fun start(ctx: Context, mode: String) {
            val i = Intent(ctx, TrialPollService::class.java).setAction(ACTION_START)
            i.putExtra("mode", mode)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            val i = Intent(ctx, TrialPollService::class.java).setAction(ACTION_STOP)
            ctx.startService(i)
        }

        fun stats(ctx: Context): String {
            val text = TrialLog.readCsv(ctx)
            if (text.isBlank()) return "还没有 trial_poll.csv"
            val lines = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("actual_") }
            if (lines.isEmpty()) return "还没有采样"
            var n = 0
            var maxIv = 0L
            var sum = 0L
            var ivCount = 0
            var fail = 0
            val late = ArrayList<String>()
            var prev = 0L
            for (line in lines) {
                if (line.startsWith("#")) {
                    prev = 0L
                    continue
                }
                val p = line.split(',')
                if (p.size < 5) continue
                val actual = p[0].toLongOrNull() ?: continue
                val net = p[3]
                n++
                if (net != "ok") fail++
                if (prev != 0L) {
                    val iv = actual - prev
                    if (iv > maxIv) maxIv = iv
                    sum += iv
                    ivCount++
                    if (iv > 30_000L) late.add("$prev → $actual （${iv}ms）")
                }
                prev = actual
            }
            val avg = if (ivCount == 0) 0L else sum / ivCount
            val sb = StringBuilder()
            sb.append("总次数=").append(n)
            sb.append("\n最大间隔=").append(maxIv).append("ms")
            sb.append("\n平均间隔=").append(avg).append("ms")
            sb.append("\n网络失败=").append(fail)
            sb.append("\n间隔超过30秒=").append(late.size)
            for (s in late) sb.append("\n").append(s)
            sb.append("\n文件 ").append(TrialLog.csvFile(ctx).absolutePath)
            return sb.toString()
        }
    }
}
