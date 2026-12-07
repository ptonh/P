package com.phoneshare.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock

object ScheduleHelper {
    const val PREFS = "app_prefs"
    const val KEY_ON = "sched_on"
    const val KEY_HOURS = "sched_hours"
    const val KEY_IDLE_MIN = "sched_idle_min"
    private const val REQ = 4101

    fun isOn(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ON, false)

    fun hours(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_HOURS, 4).coerceIn(1, 12)

    fun idleMin(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_IDLE_MIN, 5).coerceIn(2, 30)

    fun setOn(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ON, on).apply()
        if (on) scheduleNext(ctx) else cancel(ctx)
    }

    fun setHours(ctx: Context, h: Int) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_HOURS, h.coerceIn(1, 12)).apply()
        if (isOn(ctx)) scheduleNext(ctx)
    }

    fun setIdleMin(ctx: Context, m: Int) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_IDLE_MIN, m.coerceIn(2, 30)).apply()
    }

    private fun pi(ctx: Context): PendingIntent {
        val i = Intent(ctx, ScheduleReceiver::class.java)
        return PendingIntent.getBroadcast(
            ctx, REQ, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun scheduleNext(ctx: Context) {
        if (!isOn(ctx)) return
        try {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val delay = hours(ctx) * 3600_000L
            val trigger = SystemClock.elapsedRealtime() + delay
            val p = pi(ctx)
            // 非精确，不申请 SCHEDULE_EXACT_ALARM
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, p)
            val nextWall = System.currentTimeMillis() + delay
            SchedLog.noteNext(ctx, nextWall)
            try { PollDiag.add("[定时] 下一次约 ${delay / 60000} 分钟后") } catch (_: Throwable) {}
        } catch (e: Throwable) {
            SchedLog.line(ctx, "设置闹钟失败 ${e.javaClass.simpleName}")
        }
    }

    fun cancel(ctx: Context) {
        try {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(pi(ctx))
            SchedLog.line(ctx, "闹钟已取消")
        } catch (_: Throwable) {}
    }
}
