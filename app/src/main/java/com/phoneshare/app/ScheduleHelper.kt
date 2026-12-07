package com.phoneshare.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import java.util.Calendar
import java.util.Locale

object ScheduleHelper {
    const val PREFS = "app_prefs"
    const val KEY_ON = "sched_on"
    const val KEY_HOURS = "sched_hours"
    const val KEY_IDLE_MIN = "sched_idle_min"
    const val KEY_TIMES = "sched_times"
    const val KEY_NEXT_MS = "sched_next_ms"
    private const val REQ = 4101

    fun isOn(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ON, false)

    fun hours(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_HOURS, 4).coerceIn(1, 12)

    fun idleMin(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_IDLE_MIN, 5).coerceIn(2, 30)

    fun timesRaw(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TIMES, "") ?: ""

    /** 解析成功返回排序去重后的 "HH:mm,..."；空串表示清除；null 表示格式非法 */
    fun parseTimesInput(raw: String): String? {
        val s = raw.trim()
        if (s.isEmpty()) return ""
        val parts = s.split(',', '，', ' ', '\t', ';', '；')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (parts.isEmpty()) return ""
        val set = linkedSetOf<Pair<Int, Int>>()
        for (p in parts) {
            val m = Regex("""^(\d{1,2}):(\d{2})$""").find(p) ?: return null
            val h = m.groupValues[1].toInt()
            val min = m.groupValues[2].toInt()
            if (h !in 0..23 || min !in 0..59) return null
            set.add(h to min)
        }
        if (set.size > 12) return null
        val sorted = set.sortedWith(compareBy({ it.first }, { it.second }))
        return sorted.joinToString(",") { String.format(Locale.US, "%02d:%02d", it.first, it.second) }
    }

    fun fixedTimes(ctx: Context): List<Pair<Int, Int>> {
        val raw = timesRaw(ctx)
        if (raw.isEmpty()) return emptyList()
        return parseTimesInput(raw)?.takeIf { it.isNotEmpty() }?.split(',')?.mapNotNull {
            val m = Regex("""^(\d{2}):(\d{2})$""").find(it) ?: return@mapNotNull null
            m.groupValues[1].toInt() to m.groupValues[2].toInt()
        } ?: emptyList()
    }

    fun setOn(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ON, on).apply()
        if (on) scheduleNext(ctx) else cancel(ctx)
    }

    fun setHours(ctx: Context, h: Int) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_HOURS, h.coerceIn(1, 12)).apply()
        // 有固定时刻时不重排间隔闹钟（由调用方决定是否日志）
        if (isOn(ctx) && fixedTimes(ctx).isEmpty()) scheduleNext(ctx)
    }

    fun setIdleMin(ctx: Context, m: Int) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_IDLE_MIN, m.coerceIn(2, 30)).apply()
    }

    /** 返回 true 表示已保存；false 表示格式非法未改 */
    fun setTimes(ctx: Context, raw: String): Boolean {
        val parsed = parseTimesInput(raw) ?: return false
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_TIMES, parsed).apply()
        if (isOn(ctx)) scheduleNext(ctx)
        return true
    }

    private fun piFlagsUpdate(): Int =
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    private fun piFlagsNoCreate(): Int =
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE

    private fun intent(ctx: Context) = Intent(ctx, ScheduleReceiver::class.java)

    private fun pi(ctx: Context, flags: Int): PendingIntent? =
        PendingIntent.getBroadcast(ctx, REQ, intent(ctx), flags)

    fun hasPendingAlarm(ctx: Context): Boolean =
        try { pi(ctx, piFlagsNoCreate()) != null } catch (_: Throwable) { false }

    fun nextMs(ctx: Context): Long =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_NEXT_MS, 0L)

    /** 仅在闹钟缺失或已过期时重排 */
    fun ensureScheduled(ctx: Context) {
        if (!isOn(ctx)) return
        val next = nextMs(ctx)
        val missing = !hasPendingAlarm(ctx)
        val expired = next <= 0L || next <= System.currentTimeMillis()
        if (missing || expired) scheduleNext(ctx)
    }

    private fun nextFixedWallMs(times: List<Pair<Int, Int>>): Long {
        val now = System.currentTimeMillis()
        val cal = Calendar.getInstance()
        // 严格晚于现在 30 秒
        val minTarget = now + 30_000L
        for (dayAdd in 0..1) {
            for ((h, m) in times) {
                cal.timeInMillis = now
                cal.add(Calendar.DAY_OF_YEAR, dayAdd)
                cal.set(Calendar.HOUR_OF_DAY, h)
                cal.set(Calendar.MINUTE, m)
                cal.set(Calendar.SECOND, 0)
                cal.set(Calendar.MILLISECOND, 0)
                val t = cal.timeInMillis
                if (t >= minTarget) return t
            }
        }
        // 兜底：后天第一个
        val (h, m) = times.first()
        cal.timeInMillis = now
        cal.add(Calendar.DAY_OF_YEAR, 2)
        cal.set(Calendar.HOUR_OF_DAY, h)
        cal.set(Calendar.MINUTE, m)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    fun scheduleNext(ctx: Context) {
        if (!isOn(ctx)) return
        try {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val times = fixedTimes(ctx)
            val p = pi(ctx, piFlagsUpdate()) ?: return
            val nextWall: Long
            val fixed: Boolean
            if (times.isNotEmpty()) {
                nextWall = nextFixedWallMs(times)
                fixed = true
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextWall, p)
            } else {
                val delay = hours(ctx) * 3600_000L
                val trigger = SystemClock.elapsedRealtime() + delay
                nextWall = System.currentTimeMillis() + delay
                fixed = false
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, p)
            }
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(KEY_NEXT_MS, nextWall).apply()
            SchedLog.noteNext(ctx, nextWall, if (fixed) "（固定时刻）" else "")
            try {
                PollDiag.add("[定时] 下一次 ${if (fixed) "固定" else "间隔"}")
            } catch (_: Throwable) {}
        } catch (e: Throwable) {
            SchedLog.line(ctx, "设置闹钟失败 ${e.javaClass.simpleName}")
        }
    }

    fun cancel(ctx: Context) {
        try {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            pi(ctx, piFlagsUpdate())?.let { am.cancel(it) }
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(KEY_NEXT_MS, 0L).apply()
            SchedLog.line(ctx, "闹钟已取消")
        } catch (_: Throwable) {}
    }
}
