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
import java.util.concurrent.locks.ReentrantLock

/**
 * 启动图链接：冷启动 / 设置页后台检查并更新本地 splash.jpg。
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
    private val fetchLock = ReentrantLock()

    fun getUrl(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_URL, "") ?: ""

    fun hasUrl(ctx: Context): Boolean = getUrl(ctx).isNotBlank()

    fun saveUrl(ctx: Context, url: String) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val old = p.getString(KEY_URL, "") ?: ""
        val nu = url.trim()
        val ed = p.edit().putString(KEY_URL, nu)
        if (old != nu) {
            ed.putString(KEY_ETAG, "").putString(KEY_LASTMOD, "")
        }
        ed.apply()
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

    fun checkOnColdStart(ctx: Context) {
        val app = ctx.applicationContext
        if (!hasUrl(app)) return
        Thread {
            try {
                runFetch(app, onDone = null)
            } catch (_: Throwable) {}
        }.start()
    }

    fun fetchNow(ctx: Context, url: String, onDone: (ok: Boolean, msg: String) -> Unit) {
        val app = ctx.applicationContext
        saveUrl(app, url)
        Thread {
            try {
                runFetch(app) { ok, msg ->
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

    private fun runFetch(ctx: Context, onDone: ((Boolean, String) -> Unit)?) {
        // 同一时刻只跑一个下载，避免共用临时文件互相覆盖
        if (!fetchLock.tryLock()) {
            log("跳过 原因=并发")
            onDone?.invoke(false, "连接失败")
            return
        }
        try {
            runFetchLocked(ctx, onDone)
        } finally {
            try { fetchLock.unlock() } catch (_: Throwable) {}
        }
    }

    private fun runFetchLocked(ctx: Context, onDone: ((Boolean, String) -> Unit)?) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val urlStr = p.getString(KEY_URL, "")?.trim() ?: ""
        val t0 = System.currentTimeMillis()
        val host = try { URL(urlStr).host ?: "?" } catch (_: Throwable) { "?" }
        log("开始 host=$host")
        if (!urlStr.startsWith("http://") && !urlStr.startsWith("https://")) {
            finishOnce(ctx, false, "网址无效", t0, onDone)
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
                    try { c.disconnect() } catch (_: Throwable) {}
                    val reason = if (e.message?.contains("timeout", true) == true) "超时" else "连接失败"
                    finishOnce(ctx, false, reason, t0, onDone)
                    return
                }
                if (code == 304) {
                    try { c.disconnect() } catch (_: Throwable) {}
                    finishOnce(ctx, true, "未变化", t0, onDone, unchanged = true)
                    return
                }
                if (code in 301..308) {
                    val loc = c.getHeaderField("Location")
                    try { c.disconnect() } catch (_: Throwable) {}
                    if (loc.isNullOrBlank() || redirects >= MAX_REDIRECTS) {
                        finishOnce(ctx, false, "连接失败", t0, onDone)
                        return
                    }
                    val next = try {
                        URL(URL(current), loc).toString()
                    } catch (_: Throwable) {
                        finishOnce(ctx, false, "连接失败", t0, onDone)
                        return
                    }
                    if (!next.startsWith("http://") && !next.startsWith("https://")) {
                        finishOnce(ctx, false, "连接失败", t0, onDone)
                        return
                    }
                    // 禁止 https 降级到 http
                    if (current.startsWith("https://") && next.startsWith("http://")) {
                        finishOnce(ctx, false, "连接失败", t0, onDone)
                        return
                    }
                    current = next
                    redirects++
                    continue
                }
                if (code !in 200..299) {
                    try { c.disconnect() } catch (_: Throwable) {}
                    finishOnce(ctx, false, "状态码$code", t0, onDone)
                    return
                }
                val cl = c.contentLengthLong
                if (cl > MAX_BYTES) {
                    try { c.disconnect() } catch (_: Throwable) {}
                    finishOnce(ctx, false, "过大", t0, onDone)
                    return
                }
                val newEtag = c.getHeaderField("ETag") ?: ""
                val newLast = c.getHeaderField("Last-Modified") ?: ""
                val tmp = File(ctx.cacheDir, "splash_link_dl.tmp")
                var tooBig = false
                var ioFail: String? = null
                var total = 0L
                try {
                    c.inputStream.use { ins ->
                        FileOutputStream(tmp).use { outs ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = ins.read(buf)
                                if (n < 0) break
                                total += n
                                if (total > MAX_BYTES) {
                                    tooBig = true
                                    break
                                }
                                outs.write(buf, 0, n)
                            }
                        }
                    }
                } catch (e: Throwable) {
                    ioFail = if (e.message?.contains("timeout", true) == true) "超时" else "连接失败"
                } finally {
                    try { c.disconnect() } catch (_: Throwable) {}
                }
                if (tooBig) {
                    try { tmp.delete() } catch (_: Throwable) {}
                    finishOnce(ctx, false, "过大", t0, onDone)
                    return
                }
                if (ioFail != null) {
                    try { tmp.delete() } catch (_: Throwable) {}
                    finishOnce(ctx, false, ioFail, t0, onDone)
                    return
                }
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(tmp.absolutePath, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                    try { tmp.delete() } catch (_: Throwable) {}
                    finishOnce(ctx, false, "不是图片", t0, onDone)
                    return
                }
                val info = SplashStore.saveFromFile(ctx, tmp)
                try { tmp.delete() } catch (_: Throwable) {}
                if (info == null) {
                    finishOnce(ctx, false, "保存失败", t0, onDone)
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
            }
        } catch (e: Throwable) {
            val reason = if (e.message?.contains("timeout", true) == true) "超时" else "连接失败"
            finishOnce(ctx, false, reason, t0, onDone)
        }
    }

    private fun finishOnce(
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
