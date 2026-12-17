package com.phoneshare.app

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 日志落盘：
 * 1) Logx 的每一条日志同步追加到 filesDir/app_log.txt（超过 600KB 轮换成 app_log_old.txt，最多约 1.2MB）。
 *    每条都直接写进文件，进程崩溃 / 被系统杀掉后，崩溃前最后几条也在。
 * 2) Java 未捕获异常：把完整堆栈写进同一个文件，再交还给系统（照常崩溃）。
 * 3) 每次启动：读系统记录的「上一次退出原因」（Android 11+，含 Java 崩溃 / 原生崩溃 / 无响应 ANR），
 *    不是正常退出时再把系统 logcat 里属于本应用的最近几百行存进文件。
 * 4) share()：把文件交给系统分享（微信 / 文件 / 邮件等），拿不到电脑时也能把日志发出来。
 */
object CrashLog {
    private const val FILE_CUR = "app_log.txt"
    private const val FILE_OLD = "app_log_old.txt"
    private const val MAX_BYTES = 600L * 1024L

    // 视为「不正常退出」的原因：被信号杀死 / 内存不足 / Java 崩溃 / 原生崩溃 / ANR / 初始化失败 / 权限变更 / 资源过多 / 依赖进程死亡
    private val ABNORMAL = setOf(2, 3, 4, 5, 6, 7, 8, 9, 12)

    private val lock = Any()
    @Volatile private var appCtx: Context? = null
    private var out: FileOutputStream? = null
    private var size = 0L

    private fun stamp(t: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(t))

    @Suppress("DEPRECATION")
    @JvmStatic
    fun init(ctx: Context) {
        if (appCtx != null) return
        val app = ctx.applicationContext ?: ctx
        appCtx = app
        val ver = try {
            app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "?"
        } catch (_: Throwable) {
            "?"
        }
        writeRaw("==== 进程启动 pid=${Process.myPid()} ${stamp()} 版本=$ver Android=${Build.VERSION.SDK_INT} ${Build.MANUFACTURER} ${Build.MODEL} ====")
        Logx.sink = { line -> writeRaw(line) }
        installCrashHandler()
        val t = Thread({
            try { recordLastExit(app) } catch (_: Throwable) {}
        }, "crashlog-exit")
        t.isDaemon = true
        t.start()
    }

    /** 同步追加一行；这里面不能再调 Logx.add（会递归）。 */
    private fun writeRaw(s: String) {
        val ctx = appCtx ?: return
        synchronized(lock) {
            try {
                var o = out
                if (o == null) {
                    val f = File(ctx.filesDir, FILE_CUR)
                    o = FileOutputStream(f, true)
                    out = o
                    size = f.length()
                }
                val b = (s + "\n").toByteArray(Charsets.UTF_8)
                o.write(b)
                size += b.size
                if (size > MAX_BYTES) rotate(ctx)
            } catch (_: Throwable) {
            }
        }
    }

    private fun rotate(ctx: Context) {
        try { out?.close() } catch (_: Throwable) {}
        out = null
        size = 0L
        try {
            val cur = File(ctx.filesDir, FILE_CUR)
            val old = File(ctx.filesDir, FILE_OLD)
            old.delete()
            cur.renameTo(old)
        } catch (_: Throwable) {}
    }

    private fun installCrashHandler() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                writeRaw("==== 崩溃（未捕获异常） 线程=${t.name} ${stamp()} ====\n" + Log.getStackTraceString(e))
            } catch (_: Throwable) {}
            if (prev != null) prev.uncaughtException(t, e)
        }
    }

    private fun reasonName(r: Int): String = when (r) {
        0 -> "UNKNOWN 未知"
        1 -> "EXIT_SELF 自己退出"
        2 -> "SIGNALED 被信号杀死"
        3 -> "LOW_MEMORY 内存不足"
        4 -> "CRASH Java崩溃"
        5 -> "CRASH_NATIVE 原生崩溃"
        6 -> "ANR 无响应"
        7 -> "INITIALIZATION_FAILURE 初始化失败"
        8 -> "PERMISSION_CHANGE 权限变更"
        9 -> "EXCESSIVE_RESOURCE_USAGE 资源占用过多"
        10 -> "USER_REQUESTED 用户请求"
        11 -> "USER_STOPPED 用户停止"
        12 -> "DEPENDENCY_DIED 依赖进程死亡"
        13 -> "OTHER 其他"
        14 -> "FREEZER 被冻结"
        else -> "其他($r)"
    }

    /** 启动时：把系统记下的上一次退出原因写进文件；不正常退出时再存一份 logcat。 */
    private fun recordLastExit(ctx: Context) {
        var abnormal = true // Android 11 以下没有退出记录，保守起见每次都存 logcat
        if (Build.VERSION.SDK_INT >= 30) {
            abnormal = false
            try {
                val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val list = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 6)
                val sp = ctx.getSharedPreferences("crashlog", Context.MODE_PRIVATE)
                val last = sp.getLong("last_ts", 0L)
                var maxTs = last
                for (info in list.reversed()) { // 系统给的是新的在前，倒过来按时间顺序写
                    if (info.timestamp <= last) continue
                    if (info.timestamp > maxTs) maxTs = info.timestamp
                    val r = info.reason
                    writeRaw(
                        "==== 上次退出记录 进程=${info.processName} 原因=${reasonName(r)}($r) " +
                            "时间=${stamp(info.timestamp)} 说明=${info.description ?: ""} 状态=${info.status} ===="
                    )
                    if (r in ABNORMAL) abnormal = true
                    if (r == 6) { // ANR：系统附带文本堆栈（原生崩溃的是二进制，这里不展开）
                        try {
                            val ins = info.traceInputStream
                            if (ins != null) {
                                val txt = ins.bufferedReader(Charsets.UTF_8).use { rd ->
                                    val buf = CharArray(60000)
                                    val n = rd.read(buf)
                                    if (n > 0) String(buf, 0, n) else ""
                                }
                                if (txt.isNotEmpty()) writeRaw("---- ANR 堆栈（前 60KB）----\n$txt\n---- ANR 堆栈结束 ----")
                            }
                        } catch (_: Throwable) {}
                    }
                }
                sp.edit().putLong("last_ts", maxTs).apply()
            } catch (_: Throwable) {
                abnormal = true
            }
        }
        if (abnormal) dumpLogcat(if (Build.VERSION.SDK_INT >= 30) 800 else 400)
    }

    /** 系统 logcat 里属于本应用的最近 n 行（含崩溃堆栈、WebView / 摄像头的系统日志）；去掉 PhoneShare 标签的行，避免和落盘日志重复。 */
    private fun dumpLogcat(lines: Int) {
        try {
            val p = ProcessBuilder("logcat", "-d", "-t", lines.toString(), "-v", "threadtime")
                .redirectErrorStream(true)
                .start()
            val txt = p.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            try { p.destroy() } catch (_: Throwable) {}
            val kept = txt.lineSequence().filter { !it.contains(" PhoneShare: ") }.joinToString("\n")
            if (kept.isNotBlank()) {
                writeRaw(
                    "==== 系统 logcat（本应用，最近 $lines 行，已去掉 PhoneShare 重复行）====\n" +
                        kept.takeLast(200_000) + "\n==== logcat 结束 ===="
                )
            }
        } catch (_: Throwable) {}
    }

    private fun files(): List<File> {
        val ctx = appCtx ?: return emptyList()
        return listOf(File(ctx.filesDir, FILE_OLD), File(ctx.filesDir, FILE_CUR)).filter { it.isFile }
    }

    /** 落盘日志（旧的在前）的最后 maxChars 个字符；没有则返回空串。 */
    @JvmStatic
    fun tail(maxChars: Int): String {
        return try {
            val sb = StringBuilder()
            for (f in files()) sb.append(f.readText(Charsets.UTF_8))
            val s = sb.toString()
            if (s.length > maxChars) s.substring(s.length - maxChars) else s
        } catch (_: Throwable) {
            ""
        }
    }

    /** 把落盘日志存成一个文本文件并调起系统分享；没有日志或失败返回 false。 */
    @JvmStatic
    fun share(ctx: Context): Boolean {
        return try {
            val text = tail(Int.MAX_VALUE)
            if (text.isEmpty()) return false
            val dir = File(ctx.cacheDir, "logs")
            dir.mkdirs()
            dir.listFiles()?.forEach { try { it.delete() } catch (_: Throwable) {} }
            val name = "phoneshare_log_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".txt"
            val f = File(dir, name)
            f.writeText(text, Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", f)
            val i = Intent(Intent.ACTION_SEND)
            i.type = "text/plain"
            i.putExtra(Intent.EXTRA_STREAM, uri)
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val c = Intent.createChooser(i, "导出日志")
            if (ctx !is android.app.Activity) c.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(c)
            true
        } catch (_: Throwable) {
            false
        }
    }
}
