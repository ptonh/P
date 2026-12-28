package com.phoneshare.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

class LanFetcher(private val ctx: Context) {
    private val pool = Executors.newFixedThreadPool(2)
    private val cancelled = AtomicBoolean(false)
    private val active = AtomicBoolean(false)
    private val currentConn = AtomicReference<HttpURLConnection?>(null)
    @Volatile private var currentReq: String = ""
    // 续传相关：resumeBad = 这次是"接着上次没传完的部分"出了问题，外层会丢掉残留、从头再来一次；curKey = 当前文件的续传键
    // 非空 = 这一批走 HTTPS，只信这个证书指纹（契约 v1.3）；由 NativeLan 在 fetchBatch 之前设置
    @Volatile var pinFp: String = ""
    @Volatile private var resumeBad = false
    @Volatile private var curKey = ""

    private class HashRes(val state: Int, val hex: String)   // state：1 拿到 / 2 对方还在算 / 0 对方没有校验功能 / -1 网络出错或取消

    var onEvent: ((JSONObject) -> Unit)? = null

    fun isActive(): Boolean = active.get()

    fun cancel() {
        cancelled.set(true)
        pool.execute {
            try { currentConn.get()?.disconnect() } catch (_: Exception) {}
        }
    }

    fun fetchBatch(
        req: String,
        base: String,
        token: String,
        files: JSONArray,
        onFinished: (() -> Unit)? = null
    ) {
        if (active.getAndSet(true)) {
            emit(JSONObject().put("e", "err").put("req", req).put("id", "")
                .put("code", "bad_arg").put("msg", "busy").put("fatal", true))
            return
        }
        currentReq = req
        cancelled.set(false)
        pool.execute {
            var okN = 0
            var failN = 0
            var canceledEmitted = false
            try {
                cleanupStale(ctx)
                val list = ArrayList<Triple<String, String, Long>>() // id,name,size
                for (i in 0 until files.length()) {
                    val f = files.getJSONObject(i)
                    list.add(
                        Triple(
                            f.getString("id"),
                            sanitizeName(f.optString("name", "file")),
                            f.optLong("size", 0)
                        )
                    )
                }
                for ((id, name, size) in list) {
                    if (cancelled.get()) {
                        if (!canceledEmitted) {
                            emit(JSONObject().put("e", "err").put("req", req).put("id", id)
                                .put("code", "canceled").put("msg", "已取消").put("fatal", true))
                            canceledEmitted = true
                        }
                        failN += list.size - okN - failN
                        break
                    }
                    val r = downloadOne(req, base, token, id, name, size)
                    if (r) okN++ else {
                        failN++
                        if (cancelled.get()) canceledEmitted = true
                    }
                }
                if (cancelled.get() && !canceledEmitted) {
                    emit(JSONObject().put("e", "err").put("req", req).put("id", "")
                        .put("code", "canceled").put("msg", "已取消").put("fatal", true))
                    canceledEmitted = true
                }
                val remain = (list.size - okN - failN).coerceAtLeast(0)
                emit(JSONObject().put("e", "batch").put("req", req).put("ok", okN).put("fail", failN + remain))
            } catch (e: Exception) {
                emit(JSONObject().put("e", "err").put("req", req).put("id", "")
                    .put("code", "io").put("msg", e.message ?: "fetch").put("fatal", true))
                emit(JSONObject().put("e", "batch").put("req", req).put("ok", okN).put("fail", failN + 1))
            } finally {
                active.set(false)
                currentConn.set(null)
                onFinished?.invoke()
            }
        }
    }

    private fun downloadOne(req: String, base: String, token: String, id: String, name: String, size: Long): Boolean {
        resumeBad = false
        val ok = downloadOneImpl(req, base, token, id, name, size, true)
        if (!ok && resumeBad && !cancelled.get()) {
            resumeBad = false
            Logx.add("LanFetcher 续传内容对不上，丢弃残留、从头重传")
            return downloadOneImpl(req, base, token, id, name, size, false)
        }
        return ok
    }

    private fun downloadOneImpl(req: String, base: String, token: String, id: String, name: String, size: Long, allowResume: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < 29) {
            val hasStore = Build.VERSION.SDK_INT < 23 ||
                ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!hasStore) {
                emitErr(req, id, "perm", "没有存储权限：请在系统设置里允许本应用访问存储，然后重试", true)
                return false
            }
        }
        var attempt = 0
        var got = 0L
        var out: OutputStream? = null
        var uri: Uri? = null
        var tmpFile: File? = null
        val mime = mimeFromName(name)
        val key = resumeKey(name, size)
        curKey = key
        val md = MessageDigest.getInstance("SHA-256")
        var resumed = false
        val tryResume = allowResume && size > 0
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                var cand: Uri? = null
                var candLen = 0L
                if (tryResume) {
                    val us = resumePrefs().getString(key, null)?.substringBefore('|')
                    if (!us.isNullOrEmpty()) {
                        val u = Uri.parse(us)
                        val len = try {
                            ctx.contentResolver.openFileDescriptor(u, "r")?.use { it.statSize } ?: -1L
                        } catch (_: Exception) { -1L }
                        if (len > 0 && len < size) {
                            cand = u
                            candLen = len
                        } else {
                            try { ctx.contentResolver.delete(u, null, null) } catch (_: Exception) {}
                        }
                    }
                }
                val cu = cand
                if (cu != null) {
                    // 只有对方有校验功能（新版）才敢接着传，否则无法确认续上的内容对不对
                    val pr = hashOnce(base, token, id)
                    var okc = pr.state == 1 || pr.state == 2
                    if (okc) {
                        try {
                            okc = feedDigest(ctx.contentResolver.openInputStream(cu), md, candLen)
                            if (okc) {
                                val o2 = ctx.contentResolver.openOutputStream(cu, "wa")
                                if (o2 != null) {
                                    out = o2
                                    uri = cu
                                    got = candLen
                                    resumed = true
                                } else {
                                    okc = false
                                }
                            }
                        } catch (_: Exception) {
                            okc = false
                        }
                    }
                    if (!okc) {
                        md.reset()
                        try { ctx.contentResolver.delete(cu, null, null) } catch (_: Exception) {}
                        got = 0
                        resumed = false
                        out = null
                        uri = null
                    }
                }
                if (out == null) {
                    forgetResume(key)
                    val cv = ContentValues()
                    cv.put(MediaStore.Downloads.DISPLAY_NAME, name)
                    cv.put(MediaStore.Downloads.MIME_TYPE, mime)
                    cv.put(MediaStore.Downloads.IS_PENDING, 1)
                    uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                    if (uri == null) {
                        emitErr(req, id, "io", "无法创建下载条目", false)
                        return false
                    }
                    out = ctx.contentResolver.openOutputStream(uri)
                }
            } else {
                val dir = File(ctx.getExternalFilesDir(null), "lan")
                dir.mkdirs()
                val tf = File(dir, name + "." + key + ".part")
                tmpFile = tf
                val len = if (tf.exists()) tf.length() else 0L
                if (tryResume && len > 0 && len < size) {
                    val pr = hashOnce(base, token, id)
                    var fed = false
                    if (pr.state == 1 || pr.state == 2) {
                        try { fed = feedDigest(FileInputStream(tf), md, len) } catch (_: Exception) {}
                    }
                    if (fed) {
                        out = FileOutputStream(tf, true)
                        got = len
                        resumed = true
                    } else {
                        md.reset()
                    }
                }
                if (out == null) {
                    if (tf.exists()) tf.delete()
                    md.reset()
                    out = FileOutputStream(tf, false)
                    got = 0
                }
            }
            if (out == null) {
                uri?.let { try { ctx.contentResolver.delete(it, null, null) } catch (_: Exception) {} }
                emitErr(req, id, "io", "无法写入", false)
                return false
            }
            val stream: OutputStream = out!!
            if (resumed) {
                Logx.add("LanFetcher 接着上次的进度续传：已有 " + got + "/" + size)
                emit(JSONObject().put("e", "progress").put("req", req).put("id", id)
                    .put("done", got).put("total", size).put("bps", 0))
            }

            val url = base.trimEnd('/') + "/f/" + id + "?t=" + token
            while (attempt < 3 && !cancelled.get()) {
                val gotAtStart = got
                attempt++
                try {
                    val conn = openConn(url)
                    currentConn.set(conn)
                    conn.instanceFollowRedirects = false
                    conn.connectTimeout = 15_000
                    conn.readTimeout = 60_000
                    conn.setRequestProperty("Connection", "close")
                    if (got > 0 && size > 0) {
                        conn.setRequestProperty("Range", "bytes=$got-")
                    }
                    val code = try { conn.responseCode } catch (e: Exception) {
                        val tc = if (pinFp.isNotEmpty() && !cancelled.get()) LanTls.classify(e) else null
                        if (tc != null) {
                            emitErr(req, id, tc, if (tc == "bad_fp") "对方的证书指纹不对，已拒绝连接" else "加密通道建立失败：" + (e.message ?: ""), true)
                            failCleanup(uri, tmpFile)
                            return false
                        }
                        if (cancelled.get()) {
                            emitErr(req, id, "canceled", "已取消", true)
                            failCleanup(uri, tmpFile)
                            return false
                        }
                        if (attempt >= 3) {
                            emitErr(req, id, "timeout", e.message ?: "timeout", got == 0L)
                            keepPartial(uri, tmpFile, key, got)
                            return false
                        }
                        continue
                    }
                    if (code == 403) {
                        conn.disconnect()
                        emitErr(req, id, "bad_token", "被对方拒绝（403），请重试；仍不行请对方重新选文件", true)
                        failCleanup(uri, tmpFile)
                        return false
                    }
                    if (code == 404) {
                        conn.disconnect()
                        emitErr(req, id, "not_found", "文件不存在", false)
                        failCleanup(uri, tmpFile)
                        return false
                    }
                    if (got > 0 && code == 200) {
                        conn.disconnect()
                        if (resumed) resumeBad = true else emitErr(req, id, "io", "服务端未支持续传", false)
                        failCleanup(uri, tmpFile)
                        return false
                    }
                    if (code != 200 && code != 206) {
                        conn.disconnect()
                        if (attempt >= 3) {
                            emitErr(req, id, "io", "HTTP $code", false)
                            keepPartial(uri, tmpFile, key, got)
                            return false
                        }
                        continue
                    }
                    if (got > 0 && code == 206) {
                        val cr = conn.getHeaderField("Content-Range") ?: ""
                        // bytes got-.../...
                        val m = Regex("bytes\\s+(\\d+)-").find(cr)
                        val start = m?.groupValues?.getOrNull(1)?.toLongOrNull() ?: -1
                        if (start != got) {
                            conn.disconnect()
                            if (resumed) resumeBad = true else emitErr(req, id, "io", "Range 不匹配", false)
                            failCleanup(uri, tmpFile)
                            return false
                        }
                    }
                    val ins = conn.inputStream
                    val buf = ByteArray(256 * 1024)
                    var lastCb = 0L
                    var windowStart = System.nanoTime()
                    var windowBytes = 0L
                    while (!cancelled.get()) {
                        val n = try { ins.read(buf) } catch (e: Exception) {
                            if (cancelled.get()) break
                            throw e
                        }
                        if (n < 0) break
                        try {
                            stream.write(buf, 0, n)
                        } catch (e: Exception) {
                            val msg = e.message ?: ""
                            if (msg.contains("ENOSPC") || msg.contains("No space")) {
                                emitErr(req, id, "disk_full", "磁盘已满", true)
                                failCleanup(uri, tmpFile)
                                return false
                            }
                            throw e
                        }
                        md.update(buf, 0, n)
                        got += n
                        windowBytes += n
                        val now = System.currentTimeMillis()
                        if (now - lastCb >= 300) {
                            val elapsed = (System.nanoTime() - windowStart) / 1e9
                            val bps = if (elapsed > 0.2) (windowBytes / elapsed).toLong() else 0L
                            emit(JSONObject().put("e", "progress").put("req", req).put("id", id)
                                .put("done", got).put("total", size).put("bps", bps))
                            lastCb = now
                            windowStart = System.nanoTime()
                            windowBytes = 0
                        }
                    }
                    ins.close()
                    conn.disconnect()
                    currentConn.set(null)
                    if (cancelled.get()) {
                        emitErr(req, id, "canceled", "已取消", true)
                        failCleanup(uri, tmpFile)
                        return false
                    }
                    if (size == 0L || got == size) {
                        if (size > 0) {
                            val local = hexOf(md.digest())
                            val hr = awaitHash(base, token, id, 90_000L)
                            if (cancelled.get()) {
                                emitErr(req, id, "canceled", "已取消", true)
                                failCleanup(uri, tmpFile)
                                return false
                            }
                            if (hr.state == 1) {
                                if (hr.hex != local) {
                                    Logx.add("LanFetcher 整文件校验不一致" + (if (resumed) "（续传）" else ""))
                                    if (resumed) resumeBad = true
                                    else emitErr(req, id, "hash", "文件校验失败：收到的内容和对方的不一致，已丢弃，请重新发送", false)
                                    failCleanup(uri, tmpFile)
                                    return false
                                }
                                Logx.add("LanFetcher 整文件校验通过")
                            } else if (resumed) {
                                // 接着上次的部分传完，却拿不到对方的校验值：没法保证内容对，丢弃重来
                                Logx.add("LanFetcher 续传后取不到对方校验值，丢弃重传")
                                resumeBad = true
                                failCleanup(uri, tmpFile)
                                return false
                            } else {
                                Logx.add("LanFetcher 未校验（对方版本没有校验功能或没取到）")
                            }
                        }
                        stream.flush()
                        stream.close()
                        out = null
                        val resultUri: String
                        if (Build.VERSION.SDK_INT >= 29 && uri != null) {
                            val cv = ContentValues()
                            cv.put(MediaStore.Downloads.IS_PENDING, 0)
                            ctx.contentResolver.update(uri, cv, null, null)
                            resultUri = uri.toString()
                        } else {
                            resultUri = finishLegacy(tmpFile, name)
                            tmpFile = null
                        }
                        forgetResume(key)
                        emit(JSONObject().put("e", "progress").put("req", req).put("id", id)
                            .put("done", got).put("total", size).put("bps", 0))
                        emit(JSONObject().put("e", "done").put("req", req).put("id", id).put("uri", resultUri))
                        return true
                    }
                    // incomplete, retry
                    if (got > gotAtStart) attempt = 0
                } catch (e: Exception) {
                    currentConn.set(null)
                    if (cancelled.get()) {
                        emitErr(req, id, "canceled", "已取消", true)
                        failCleanup(uri, tmpFile)
                        return false
                    }
                    if (got > gotAtStart) attempt = 0
                    if (attempt >= 3) {
                        emitErr(req, id, "io", e.message ?: "io", false)
                        keepPartial(uri, tmpFile, key, got)
                        return false
                    }
                    try { Thread.sleep(300) } catch (_: InterruptedException) {}
                }
            }
            // 循环用尽仍未完成
            if (!cancelled.get()) {
                emitErr(req, id, "io", "数据不完整", false)
                keepPartial(uri, tmpFile, key, got)
            } else {
                failCleanup(uri, tmpFile)
            }
            return false
        } finally {
            try { out?.close() } catch (_: Exception) {}
        }
    }

    private fun finishLegacy(tmp: File?, name: String): String {
        if (tmp == null) return ""
        try {
            val pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (pub != null && (Build.VERSION.SDK_INT < 23 ||
                        ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED)
            ) {
                pub.mkdirs()
                var dest = File(pub, name)
                if (dest.exists()) {
                    val dot = name.lastIndexOf('.')
                    val base = if (dot > 0) name.substring(0, dot) else name
                    val ext = if (dot > 0) name.substring(dot) else ""
                    for (i in 1..999) {
                        dest = File(pub, "$base ($i)$ext")
                        if (!dest.exists()) break
                    }
                }
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
                MediaScannerConnection.scanFile(ctx, arrayOf(dest.absolutePath), null, null)
                return dest.absolutePath
            }
        } catch (_: Exception) {}
        val dest = File(tmp.parentFile, name)
        tmp.renameTo(dest)
        return dest.absolutePath
    }

    private fun emitErr(req: String, id: String, code: String, msg: String, fatal: Boolean) {
        emit(JSONObject().put("e", "err").put("req", req).put("id", id)
            .put("code", code).put("msg", msg).put("fatal", fatal))
    }

    private fun failCleanup(uri: Uri?, tmp: File?) {
        try { uri?.let { ctx.contentResolver.delete(it, null, null) } } catch (_: Exception) {}
        try { tmp?.delete() } catch (_: Exception) {}
        if (curKey.isNotEmpty()) forgetResume(curKey)
    }

    // ---- 跨连接续传：失败（网络断、超时）时保留已收到的部分，同名同大小的文件下次接着传 ----
    private fun resumePrefs() = ctx.getSharedPreferences("lan_resume", Context.MODE_PRIVATE)

    private fun resumeKey(name: String, size: Long): String {
        val d = MessageDigest.getInstance("SHA-1").digest((name + "|" + size).toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(12)
        for (i in 0 until 6) sb.append(String.format("%02x", d[i]))
        return sb.toString()
    }

    private fun saveResume(key: String, uri: Uri) {
        try { resumePrefs().edit().putString(key, uri.toString() + "|" + System.currentTimeMillis()).apply() } catch (_: Exception) {}
    }

    private fun forgetResume(key: String) {
        try { resumePrefs().edit().remove(key).apply() } catch (_: Exception) {}
    }

    /** 失败但可能还能续：已收到字节就保留（Android 10+ 记下待完成条目的地址，旧系统保留 .part 文件）；没收到就清掉 */
    private fun keepPartial(uri: Uri?, tmp: File?, key: String, got: Long) {
        if (got <= 0L) {
            failCleanup(uri, tmp)
            return
        }
        if (uri != null) saveResume(key, uri)
        Logx.add("LanFetcher 保留未传完的部分 " + got + " 字节，可续传")
    }

    // ---- 整文件校验：对方（新版）会在后台算好 SHA-256，走 GET /h/<id> 取 ----
    private fun hexOf(d: ByteArray): String {
        val sb = StringBuilder(64)
        for (b in d) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    private fun feedDigest(ins: InputStream?, md: MessageDigest, n: Long): Boolean {
        if (ins == null) return false
        try {
            ins.use {
                val buf = ByteArray(256 * 1024)
                var left = n
                while (left > 0) {
                    if (cancelled.get()) return false
                    val r = it.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (r <= 0) return false
                    md.update(buf, 0, r)
                    left -= r
                }
            }
        } catch (_: Exception) {
            return false
        }
        return true
    }

    private fun hashOnce(base: String, token: String, id: String): HashRes {
        var c: HttpURLConnection? = null
        return try {
            val cc = openConn(base.trimEnd('/') + "/h/" + id + "?t=" + token)
            c = cc
            cc.instanceFollowRedirects = false
            cc.connectTimeout = 8_000
            cc.readTimeout = 15_000
            cc.setRequestProperty("Connection", "close")
            when (cc.responseCode) {
                200 -> {
                    val t = String(cc.inputStream.use { it.readBytes() }, Charsets.ISO_8859_1).trim().lowercase()
                    if (t.length == 64 && t.all { ch -> ch in '0'..'9' || ch in 'a'..'f' }) HashRes(1, t) else HashRes(0, "")
                }
                202 -> HashRes(2, "")
                else -> HashRes(0, "")
            }
        } catch (_: Exception) {
            HashRes(-1, "")
        } finally {
            try { c?.disconnect() } catch (_: Exception) {}
        }
    }

    /** 等对方算完（最多 maxMs）；1 = 拿到；0 = 对方没有这个功能；-1 = 超时 / 网络出错 / 已取消 */
    private fun awaitHash(base: String, token: String, id: String, maxMs: Long): HashRes {
        val t0 = System.currentTimeMillis()
        var errs = 0
        while (!cancelled.get()) {
            val r = hashOnce(base, token, id)
            if (r.state == 1 || r.state == 0) return r
            if (r.state == -1) {
                errs++
                if (errs >= 3) return r
            }
            if (System.currentTimeMillis() - t0 > maxMs) return HashRes(-1, "")
            try { Thread.sleep(800) } catch (_: InterruptedException) { break }
        }
        return HashRes(-1, "")
    }

    private fun openConn(urlStr: String): HttpURLConnection {
        val c = openConnRaw(urlStr)
        if (c is HttpsURLConnection) {
            val p = pinFp
            if (p.isEmpty()) {
                try { c.disconnect() } catch (_: Exception) {}
                throw java.io.IOException("unpinned https")   // 没有指纹绝不连 https（不接受"随便什么证书"）
            }
            c.setSSLSocketFactory(LanTls.pinnedFactory(p))
            c.setHostnameVerifier(LanTls.ANY_HOST)
        }
        return c
    }

    private fun openConnRaw(urlStr: String): HttpURLConnection {
        val url = URL(urlStr)
        val host = url.host
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        if (Build.VERSION.SDK_INT >= 21) {
            for (n in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(n) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                ) continue
                val lp = cm.getLinkProperties(n) ?: continue
                for (la in lp.linkAddresses) {
                    val a = la.address.hostAddress ?: continue
                    if (a.contains(":")) continue
                    if (sameSubnet(a, host, la.prefixLength)) {
                        return n.openConnection(url) as HttpURLConnection
                    }
                }
            }
        }
        return url.openConnection() as HttpURLConnection
    }

    private fun sameSubnet(local: String, host: String, prefix: Int): Boolean {
        try {
            val l = ipv4(local) ?: return false
            val h = ipv4(host) ?: return false
            val mask = if (prefix <= 0) 0 else (-1 shl (32 - prefix.coerceIn(0, 32)))
            return (l and mask) == (h and mask)
        } catch (_: Exception) {
            return false
        }
    }

    private fun ipv4(s: String): Int? {
        val p = s.split(".")
        if (p.size != 4) return null
        var v = 0
        for (x in p) {
            val n = x.toIntOrNull() ?: return null
            if (n !in 0..255) return null
            v = (v shl 8) or n
        }
        return v
    }

    private fun emit(o: JSONObject) {
        try { onEvent?.invoke(o) } catch (_: Throwable) {}
    }

    companion object {
        fun sanitizeName(raw: String): String {
            var s = raw.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), "_").trim()
            while (s.startsWith(".")) s = s.substring(1)
            if (s.length > 120) s = s.substring(s.length - 120)
            if (s.isEmpty()) s = "file"
            return s
        }

        fun isPrivateIp(host: String): Boolean {
            val p = host.split(".")
            if (p.size != 4) return false
            val a = p[0].toIntOrNull() ?: return false
            val b = p[1].toIntOrNull() ?: return false
            if (a == 10) return true
            if (a == 172 && b in 16..31) return true
            if (a == 192 && b == 168) return true
            return false
        }

        fun mimeFromName(name: String): String {
            val dot = name.lastIndexOf('.')
            if (dot < 0) return "application/octet-stream"
            val ext = name.substring(dot + 1).lowercase()
            return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?: "application/octet-stream"
        }

        @JvmStatic
        fun cleanupStale(ctx: Context) {
            try {
                val rp = ctx.getSharedPreferences("lan_resume", Context.MODE_PRIVATE)
                val nowMs = System.currentTimeMillis()
                val ed = rp.edit()
                for ((k, v) in rp.all) {
                    val ts = (v as? String)?.substringAfterLast('|')?.toLongOrNull() ?: 0L
                    if (nowMs - ts > 24 * 3600 * 1000L) ed.remove(k)
                }
                ed.apply()
            } catch (_: Exception) {}
            try {
                val dir = File(ctx.getExternalFilesDir(null), "lan")
                val now = System.currentTimeMillis()
                dir.listFiles()?.forEach { f ->
                    if (f.name.endsWith(".part") && now - f.lastModified() > 24 * 3600 * 1000L) {
                        f.delete()
                    }
                }
            } catch (_: Exception) {}
            if (Build.VERSION.SDK_INT >= 29) {
                try {
                    val cr = ctx.contentResolver
                    val cutoff = (System.currentTimeMillis() / 1000) - 24 * 3600
                    if (Build.VERSION.SDK_INT >= 30) {
                        val args = android.os.Bundle()
                        args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                        args.putString(
                            android.content.ContentResolver.QUERY_ARG_SQL_SELECTION,
                            MediaStore.Downloads.IS_PENDING + "=1 AND " + MediaStore.Downloads.DATE_ADDED + "<?"
                        )
                        args.putStringArray(
                            android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                            arrayOf(cutoff.toString())
                        )
                        cr.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Downloads._ID), args, null)
                            ?.use { c ->
                                val i = c.getColumnIndex(MediaStore.Downloads._ID)
                                while (c.moveToNext()) {
                                    val id = c.getLong(i)
                                    val u = Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id.toString())
                                    try { cr.delete(u, null, null) } catch (_: Exception) {}
                                }
                            }
                    } else {
                        val base = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                        @Suppress("DEPRECATION")
                        val queryUri = MediaStore.setIncludePending(base)
                        cr.query(
                            queryUri,
                            arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DATE_ADDED),
                            MediaStore.Downloads.IS_PENDING + "=1",
                            null,
                            null
                        )?.use { c ->
                            val i = c.getColumnIndex(MediaStore.Downloads._ID)
                            val d = c.getColumnIndex(MediaStore.Downloads.DATE_ADDED)
                            while (c.moveToNext()) {
                                val added = if (d >= 0) c.getLong(d) else 0
                                if (added > 0 && added < cutoff) {
                                    val id = c.getLong(i)
                                    val u = Uri.withAppendedPath(base, id.toString())
                                    try { cr.delete(u, null, null) } catch (_: Exception) {}
                                }
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
        }
    }
}
