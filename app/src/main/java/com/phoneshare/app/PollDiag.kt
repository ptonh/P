package com.phoneshare.app

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 轮询诊断：写 Logx + filesDir/poll_diag.log；只加日志不改行为。 */
object PollDiag {
    private const val MAX_BYTES = 300 * 1024
    private const val KEEP_LINES = 1500
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    @Volatile private var appCtx: Context? = null

    @JvmStatic
    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
    }

    @JvmStatic
    fun add(msg: String) {
        val line = msg.trim()
        try { Logx.add("[轮询] $line") } catch (_: Throwable) {}
        try {
            val ctx = appCtx ?: return
            val f = File(ctx.filesDir, "poll_diag.log")
            val ts = fmt.format(Date())
            f.appendText("$ts $line\n", Charsets.UTF_8)
            if (f.length() > MAX_BYTES) trim(f)
        } catch (_: Throwable) {}
    }

    private fun trim(f: File) {
        try {
            val lines = f.readLines(Charsets.UTF_8)
            if (lines.size <= KEEP_LINES) return
            val keep = lines.takeLast(KEEP_LINES)
            f.writeText(keep.joinToString("\n") + "\n", Charsets.UTF_8)
        } catch (_: Throwable) {}
    }

    /** 复制日志用：最后最多 maxLines 行。 */
    @JvmStatic
    fun tail(maxLines: Int = 300): String {
        return try {
            val ctx = appCtx ?: return ""
            val f = File(ctx.filesDir, "poll_diag.log")
            if (!f.isFile) return ""
            val lines = f.readLines(Charsets.UTF_8)
            lines.takeLast(maxLines).joinToString("\n")
        } catch (_: Throwable) {
            ""
        }
    }
}
