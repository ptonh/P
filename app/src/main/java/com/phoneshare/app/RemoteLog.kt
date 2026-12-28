package com.phoneshare.app

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 远程唤醒日志：remote_log.txt，超过 200KB 截头。不记 PIN、不记节点树。 */
object RemoteLog {
    private const val NAME = "remote_log.txt"
    private const val MAX = 200 * 1024
    private val lock = Any()

    fun file(ctx: Context): File = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, NAME)

    fun line(ctx: Context, msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val line = "$ts $msg\n"
        synchronized(lock) {
            try {
                val f = file(ctx)
                f.parentFile?.mkdirs()
                f.appendText(line)
                if (f.length() > MAX) {
                    val t = f.readText()
                    f.writeText(t.substring(t.length / 2))
                }
            } catch (_: Throwable) {}
        }
        try { Logx.add("RemoteWake $msg") } catch (_: Throwable) {}
    }
}
