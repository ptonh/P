package com.phoneshare.app

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 定时启动独立日志（filesDir/sched.log，最多 200 行），并维护设置页摘要。
 */
object SchedLog {
    private const val NAME = "sched.log"
    private const val MAX = 200
    private const val PREFS = "app_prefs"
    private const val KEY_LAST_START = "sched_last_start"
    private const val KEY_LAST_START_WHY = "sched_last_start_why"
    private const val KEY_LAST_STOP = "sched_last_stop"
    private const val KEY_NEXT = "sched_next"
    private val lock = ReentrantLock()
    @Volatile private var appCtx: Context? = null

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
    }

    /** 写 Logx + 落盘；解析摘要字段。msg 不要带重复时间戳。 */
    @JvmStatic
    fun line(ctx: Context?, msg: String) {
        val c = ctx?.applicationContext ?: appCtx
        val text = if (msg.startsWith("[定时]")) msg else "[定时] $msg"
        try { Logx.add(text) } catch (_: Throwable) {}
        if (c == null) return
        try {
            append(c, text)
            updateSummary(c, text)
        } catch (_: Throwable) {}
    }

    @JvmStatic
    fun dump(ctx: Context): String {
        return try {
            val f = File(ctx.filesDir, NAME)
            if (!f.exists()) "" else f.readText(Charsets.UTF_8)
        } catch (_: Throwable) {
            ""
        }
    }

    @JvmStatic
    fun summaryLines(ctx: Context): Triple<String, String, String> {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val start = p.getString(KEY_LAST_START, "") ?: ""
        val why = p.getString(KEY_LAST_START_WHY, "") ?: ""
        val stop = p.getString(KEY_LAST_STOP, "") ?: ""
        val next = p.getString(KEY_NEXT, "") ?: ""
        val s1 = if (start.isEmpty()) "上次启动：无"
        else "上次启动：$start" + if (why.isNotEmpty()) "（$why）" else ""
        val s2 = if (stop.isEmpty()) "上次自动关闭：无" else "上次自动关闭：$stop"
        val s3 = if (next.isEmpty()) "下次闹钟：未知" else "下次闹钟：$next"
        return Triple(s1, s2, s3)
    }

    fun noteNext(ctx: Context, wallMs: Long, suffix: String = "") {
        val s = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(wallMs))
        val shown = s + suffix
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_NEXT, shown).apply()
        line(ctx, "下一次闹钟约 $shown")
    }

    private fun append(ctx: Context, text: String) {
        lock.withLock {
            val f = File(ctx.filesDir, NAME)
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            f.appendText("$ts $text\n", Charsets.UTF_8)
            val lines = try { f.readLines(Charsets.UTF_8) } catch (_: Throwable) { return }
            if (lines.size > MAX) {
                val keep = lines.takeLast(MAX)
                f.writeText(keep.joinToString("\n") + "\n", Charsets.UTF_8)
            }
        }
    }

    private fun updateSummary(ctx: Context, text: String) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val ed = p.edit()
        when {
            text.contains("启动 原因=") || text.contains("启动 scheduled") -> {
                ed.putString(KEY_LAST_START, now)
                val why = when {
                    text.contains("闹钟") -> "闹钟"
                    text.contains("开机") -> "开机"
                    text.contains("服务") || text.contains("scheduled") -> "服务"
                    else -> "启动"
                }
                ed.putString(KEY_LAST_START_WHY, why)
            }
            text.contains("无事件，自动关闭") -> {
                ed.putString(KEY_LAST_STOP, now)
            }
        }
        ed.apply()
    }
}
