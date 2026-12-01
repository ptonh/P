package com.phoneshare.app

import android.content.Context
import android.os.Build
import android.os.PowerManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 试验节点快照。试完与本文件一起删除。 */
data class TrialSnap(
    val pkg: String,
    val text: String,
    val desc: String,
    val id: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val clickable: Boolean
)

/** PIN 只放内存，用完立刻清。不进 Intent / 文件 / 日志。 */
object TrialSecret {
    @Volatile
    var pin: CharArray? = null

    fun wipe() {
        pin?.fill('\u0000')
        pin = null
    }
}

/** 试验日志。路径：getExternalFilesDir(null)/trial_log.txt 与 trial_poll.csv */
object TrialLog {
    const val LOG_NAME = "trial_log.txt"
    const val CSV_NAME = "trial_poll.csv"

    @Volatile
    var snaps: List<TrialSnap> = emptyList()

    private val lock = Any()

    fun dir(ctx: Context): File = ctx.getExternalFilesDir(null) ?: ctx.filesDir

    fun logFile(ctx: Context): File = File(dir(ctx), LOG_NAME)

    fun csvFile(ctx: Context): File = File(dir(ctx), CSV_NAME)

    fun line(ctx: Context, msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        append(logFile(ctx), "$ts $msg")
    }

    fun header(ctx: Context) {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val white = try {
            pm.isIgnoringBatteryOptimizations(ctx.packageName)
        } catch (_: Throwable) {
            false
        }
        val a11y = try { ControlHandler.serviceEnabled() } catch (_: Throwable) { false }
        line(
            ctx,
            "设备 厂商=${Build.MANUFACTURER} 型号=${Build.MODEL} SDK=${Build.VERSION.SDK_INT} 版本=${Build.VERSION.RELEASE} 无障碍=$a11y 电池白名单=$white"
        )
        line(ctx, "日志文件 " + logFile(ctx).absolutePath)
    }

    fun csv(ctx: Context, actualMs: Long, intervalMs: Long, skewMs: Long, netOk: Boolean, netMs: Long) {
        val f = csvFile(ctx)
        synchronized(lock) {
            if (!f.exists()) {
                f.appendText("actual_ms,interval_ms,skew_ms,net,net_ms\n")
            }
            f.appendText("$actualMs,$intervalMs,$skewMs,${if (netOk) "ok" else "fail"},$netMs\n")
        }
    }

    fun csvMark(ctx: Context, mark: String) {
        val f = csvFile(ctx)
        synchronized(lock) {
            if (!f.exists()) {
                f.appendText("actual_ms,interval_ms,skew_ms,net,net_ms\n")
            }
            f.appendText(mark + "\n")
        }
    }

    fun readLog(ctx: Context): String {
        val f = logFile(ctx)
        if (!f.exists()) return "（还没有日志）\n" + f.absolutePath
        return try { f.readText() } catch (e: Throwable) { "读日志失败 " + e.javaClass.simpleName }
    }

    fun readCsv(ctx: Context): String {
        val f = csvFile(ctx)
        if (!f.exists()) return ""
        return try { f.readText() } catch (_: Throwable) { "" }
    }

    fun clear(ctx: Context) {
        synchronized(lock) {
            try { logFile(ctx).delete() } catch (_: Throwable) {}
            try { csvFile(ctx).delete() } catch (_: Throwable) {}
        }
        snaps = emptyList()
    }

    private fun append(f: File, line: String) {
        synchronized(lock) {
            try {
                f.parentFile?.mkdirs()
                f.appendText(line + "\n")
            } catch (_: Throwable) {}
        }
    }
}
