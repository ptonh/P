package com.phoneshare.app

import android.content.Context
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 启动图链接：冷启动后台检查并更新本地 splash.jpg。
 * 不阻塞 UI；完整 URL 不写日志（只写 host）。
 */
object SplashLink {
    private const val PREFS = "splash_link"
    private const val KEY_URL = "url"
    private const val KEY_ETAG = "etag"
    private const val KEY_LASTMOD = "lastmod"
    private const val KEY_CHECK_AT = "lastCheckAt"
    private const val KEY_RESULT = "lastResult"
    private const val MAX_BYTES = 15 * 1024 * 1024
    private const val MAX_REDIRECTS = 5

    fun getUrl(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_URL, "") ?: ""

    fun hasUrl(ctx: Context): Boolean = getUrl(ctx).isNotBlank()

    fun saveUrl(ctx: Context, url: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_URL, url.trim())
            .apply()
    }

    fun clear(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }

    fun statusExtra(ctx: Context): String {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val url = p.getString(KEY_URL, "") ?: ""
        if (url.isBlank()) return ""
        val host = try { URL(url).host ?: "?" } catch (_: Throwable) { "?" }
        val at = p.getLong(KEY_CHECK_AT, 0L)
        val res = p.getString(KEY_RESULT, "") ?: ""
        val time = if (at > 0L) {
            try { SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(at)) } catch (_: Throwable) { "?" }
        } else "—"
        return "\n来源：链接 $host\n上次检查：$time $res"
    }

    /** 冷启动：有链接则后台检查一次（调用方保证进程内只调一次） */
    fun checkOnColdStart(ctx: Context) {
        val app = ctx.applicationContext
        if (!hasUrl(app)) return
        Thread {
            try {
                runFetch(app, fromUser = false, onDone = null)
            } catch (_: Throwable) {}
        }.start()
    }

    /**
     * 用户点确定后立即下载。onDone 在主线程回调：null=失败原因字符串，非空=成功 "宽x高"
     */
    fun fetchNow(ctx: Context, url: String, onDone: (ok: Boolean, msg: String) -> Unit) {
        val app = ctx.applicationContext
        saveUrl(app, url)
        Thread {
            try {
                runFetch(app, fromUser = true) { ok, msg ->
                    Handler(Looper.getMainLooper()).post {
                        try { onDone(ok, msg) } catch (_: Throwable) {}
                    }
                }
            } catch (e: Throwable) {
                Handler(Looper.getMainLooper()).post {
                    try { onDone(false, "连接失败") } catch (_: Throwable) {}
                }
            }
        }.start()
    }

    private fun runFetch(ctx: Context, fromUser: Boolean, onDone: ((Boolean, String) -> Unit)?) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val urlStr = p.getString(KEY_URL, "")?.trim() ?: ""
        val t0 = System.currentTimeMillis()
        val host = try { URL(urlStr).host ?: "?" } catch (_: Throwable) { "?" }
        log("开始 host=$host")
        if (!urlStr.startsWith("http://") && !urlStr.startsWith("https://")) {
            finish(ctx, false, "网址无效", t0, onDone)
            return
        }
        var current = urlStr
        var redirects = 0
        var etag = p.getString(KEY_ETAG, "") ?: ""
        var lastMod = p.getString(KEY_LASTMOD, "") ?: ""
        try {
            while (true) {
                val c = (URL(current).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 8000
                    readTimeout = 15000
                    requestMethod = "GET"
                    setRequestProperty("Cache-Control", "no-cache")
                    if (etag.isNotBlank()) setRequestProperty("If-None-Match", etag)
                    if (lastMod.isNotBlank()) setRequestProperty("If-Modified-Since", lastMod)
                }
                val code = try { c.responseCode } catch (e: Throwable) {
                    c.disconnect()
                    val reason = if (e.message?.contains("timeout", true) == true) "超时" else "连接失败"
                    finish(ctx, false, reason, t0, onDone)
                    return
                }
                if (code == 304) {
                    c.disconnect()
                    finish(ctx, true, "未变化", t0, onDone, unchanged = true)
                    return
                }
                if (code in 301..308) {
                    val loc = c.getHeaderField("Location")
                    c.disconnect()
                    if (loc.isNullOrBlank() || redirects >= MAX_REDIRECTS) {
                        finish(ctx, false, "连接失败", t0, onDone)
                        return
                    }
                    val next = try {
                        URL(URL(current), loc).toString()
                    } catch (_: Throwable) {
                        finish(ctx, false, "连接失败", t0, onDone)
                        return
                    }
                    if (!next.startsWith("http://") && !next.startsWith("https://")) {
                        finish(ctx, false, "连接失败", t0, onDone)
                        return
                    }
                    current = next
                    redirects++
                    continue
                }
                if (code !in 200..299) {
                    c.disconnect()
                    finish(ctx, false, "状态码$code", t0, onDone)
                    return
                }
                val cl = c.contentLengthLong
                if (cl > MAX_BYTES) {
                    c.disconnect()
                    finish(ctx, false, "过大", t0, onDone)
                    return
                }
                val newEtag = c.getHeaderField("ETag") ?: ""
                val newLast = c.getHeaderField("Last-Modified") ?: ""
                val tmp = File(ctx.cacheDir, "splash_link_dl.tmp")
                try {
                    var total = 0L
                    c.inputStream.use { ins ->
                        FileOutputStream(tmp).use { outs ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = ins.read(buf)
                                if (n < 0) break
                                total += n
                                if (total > MAX_BYTES) {
                                    c.disconnect()
                                    try { tmp.delete() } catch (_: Throwable) {}
                                    finish(ctx, false, "过大", t0, onDone)
                                    return
                                }
                                outs.write(buf, 0, n)
                            }
                        }
                    }
                    c.disconnect()
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(tmp.absolutePath, bounds)
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                        try { tmp.delete() } catch (_: Throwable) {}
                        finish(ctx, false, "不是图片", t0, onDone)
                        return
                    }
                    val info = SplashStore.saveFromFile(ctx, tmp)
                    try { tmp.delete() } catch (_: Throwable) {}
                    if (info == null) {
                        finish(ctx, false, "保存失败", t0, onDone)
                        return
                    }
                    p.edit()
                        .putString(KEY_ETAG, newEtag)
                        .putString(KEY_LASTMOD, newLast)
                        .apply()
                    val ms = System.currentTimeMillis() - t0
                    log("结果=成功 $info 字节数=$total 用时${ms}毫秒")
                    p.edit().putLong(KEY_CHECK_AT, System.currentTimeMillis())
                        .putString(KEY_RESULT, "成功 $info").apply()
                    onDone?.invoke(true, info)
                    return
                } catch (e: Throwable) {
                    try { c.disconnect() } catch (_: Throwable) {}
                    try { tmp.delete() } catch (_: Throwable) {}
                    val reason = if (e.message?.contains("timeout", true) == true) "超时" else "连接失败"
                    finish(ctx, false, reason, t0, onDone)
                    return
                }
            }
        } catch (e: Throwable) {
            val reason = if (e.message?.contains("timeout", true) == true) "超时" else "连接失败"
            finish(ctx, false, reason, t0, onDone)
        }
    }

    private fun finish(
        ctx: Context,
        ok: Boolean,
        msg: String,
        t0: Long,
        onDone: ((Boolean, String) -> Unit)?,
        unchanged: Boolean = false
    ) {
        val ms = System.currentTimeMillis() - t0
        if (unchanged) {
            log("结果=未变化 用时${ms}毫秒")
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(KEY_CHECK_AT, System.currentTimeMillis())
                .putString(KEY_RESULT, "未变化")
                .apply()
            onDone?.invoke(true, "未变化")
        } else if (ok) {
            // success already logged
            onDone?.invoke(true, msg)
        } else {
            log("结果=失败 原因=$msg 用时${ms}毫秒")
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(KEY_CHECK_AT, System.currentTimeMillis())
                .putString(KEY_RESULT, "失败 $msg")
                .apply()
            onDone?.invoke(false, msg)
        }
    }

    private fun log(msg: String) {
        try { Logx.add("[启动图链接] $msg") } catch (_: Throwable) {}
    }
}
