package com.phoneshare.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 扫码连接（一次扫码）的信令端点：出码的 App 临时开一个，只做一件事 ——
 * 收对方扫码后发回来的「应答码」（WebRTC 握手的另一半，几百字节的文本）。
 *
 * - 一次性：令牌随机，收到第一个合法应答就关；也可以超时（默认 120 秒）或手动关。
 * - 只收来自私网地址的请求；令牌错 5 次就关。
 * - 不传文件，不进聊天，不经过 Worker；传文件还是走连好的 WebRTC 数据通道（两端都是 App 时再切高速通道）。
 * - 令牌、应答码都不写日志。
 */
class LanSignal(private val ctx: Context) {
    private val running = AtomicBoolean(false)
    @Volatile private var server: ServerSocket? = null
    @Volatile private var token: String = ""
    @Volatile var port: Int = 0
        private set
    @Volatile var bindIp: String = ""
        private set
    @Volatile var tokenOut: String = ""
        private set

    /** 收到合法应答（只会调一次）；在后台线程回调。 */
    var onAnswer: ((String) -> Unit)? = null
    /** 超时或被关闭（没收到应答时才会调一次）。 */
    var onExpire: (() -> Unit)? = null

    fun isRunning(): Boolean = running.get()

    fun open(bind: String, ttlMs: Long = DEFAULT_TTL_MS): Boolean {
        close(silent = true)
        return try {
            val ss = ServerSocket(0, 5, InetAddress.getByName(bind))
            server = ss
            port = ss.localPort
            bindIp = bind
            token = randomToken()
            tokenOut = token
            running.set(true)
            val deadline = System.currentTimeMillis() + ttlMs
            Thread({ loop(ss, deadline) }, "LanSignal").also { it.isDaemon = true; it.start() }
            true
        } catch (e: Exception) {
            Logx.add("LanSignal 启动失败: " + e.javaClass.simpleName)
            running.set(false)
            false
        }
    }

    fun close(silent: Boolean = false) {
        val was = running.getAndSet(false)
        token = ""
        tokenOut = ""
        try { server?.close() } catch (_: Throwable) {}
        server = null
        if (was && !silent) { try { onExpire?.invoke() } catch (_: Throwable) {} }
    }

    private fun loop(ss: ServerSocket, deadline: Long) {
        var bad = 0
        try {
            ss.soTimeout = 1_000
            while (running.get() && System.currentTimeMillis() < deadline && bad < 5) {
                val s = try { ss.accept() } catch (_: java.net.SocketTimeoutException) { continue }
                when (handle(s)) {
                    R_OK -> return                         // 收到合法应答：end() 里已经关掉
                    R_BAD -> bad++
                    else -> {}
                }
            }
        } catch (_: SocketException) {
            // 被 close() 关掉
        } catch (_: Exception) {
        } finally {
            if (running.get()) close()   // 超时 / 令牌错太多：通知页面
        }
    }

    private fun handle(socket: Socket): Int {
        try {
            socket.soTimeout = 5_000
            var remote = socket.inetAddress?.hostAddress ?: ""
            if (remote.startsWith("::ffff:")) remote = remote.substring(7)
            if (!LanFetcher.isPrivateIp(remote)) { reply(socket, 403, "Forbidden"); return R_BAD }

            val inp = socket.getInputStream()
            val head = readHeader(inp) ?: run { reply(socket, 400, "Bad Request"); return R_NONE }
            val lines = head.split("\r\n")
            val req = lines[0].split(" ")
            if (req.size < 2 || req[0] != "POST") { reply(socket, 405, "Method Not Allowed"); return R_NONE }
            val pathQ = req[1]
            val q = pathQ.indexOf('?')
            val path = if (q >= 0) pathQ.substring(0, q) else pathQ
            val query = if (q >= 0) pathQ.substring(q + 1) else ""
            if (path != "/ans") { reply(socket, 404, "Not Found"); return R_NONE }
            val t = query.split("&").map { it.split("=", limit = 2) }
                .firstOrNull { it[0] == "t" }?.getOrNull(1) ?: ""
            val cur = token
            if (cur.isEmpty() || !MessageDigest.isEqual(t.toByteArray(), cur.toByteArray())) {
                reply(socket, 403, "Forbidden"); return R_BAD
            }
            var len = -1
            for (l in lines) if (l.startsWith("Content-Length:", ignoreCase = true)) len = l.substring(15).trim().toIntOrNull() ?: -1
            if (len <= 0 || len > MAX_BODY) { reply(socket, 413, "Too Large"); return R_NONE }
            val body = ByteArray(len)
            var got = 0
            while (got < len) {
                val n = inp.read(body, got, len - got)
                if (n < 0) break
                got += n
            }
            if (got != len) { reply(socket, 400, "Bad Request"); return R_NONE }
            val code = String(body, Charsets.UTF_8)
            // 合法应答：先关端点（令牌作废），再交给页面
            if (!running.compareAndSet(true, false)) { reply(socket, 410, "Gone"); return R_NONE }
            token = ""
            tokenOut = ""
            reply(socket, 200, "OK")
            try { server?.close() } catch (_: Throwable) {}
            server = null
            try { onAnswer?.invoke(code) } catch (_: Throwable) {}
            return R_OK
        } catch (_: Exception) {
            return R_NONE
        } finally {
            try { socket.close() } catch (_: Throwable) {}
        }
    }

    private fun readHeader(inp: InputStream): String? {
        val bo = ByteArrayOutputStream()
        var n = 0
        while (n < 8192) {
            val b = inp.read()
            if (b < 0) return null
            bo.write(b)
            n++
            if (n >= 4) {
                val a = bo.toByteArray()
                if (a[n - 4] == '\r'.code.toByte() && a[n - 3] == '\n'.code.toByte() &&
                    a[n - 2] == '\r'.code.toByte() && a[n - 1] == '\n'.code.toByte()) {
                    return String(a, 0, n - 4, Charsets.ISO_8859_1)
                }
            }
        }
        return null
    }

    private fun reply(socket: Socket, code: Int, msg: String) {
        try {
            val o = socket.getOutputStream()
            o.write("HTTP/1.1 $code $msg\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            o.flush()
        } catch (_: Exception) {}
    }

    private fun randomToken(): String {
        val chars = "abcdefghijklmnopqrstuvwxyz0123456789"
        val rnd = SecureRandom()
        val sb = StringBuilder(16)
        for (i in 0 until 16) sb.append(chars[rnd.nextInt(chars.length)])
        return sb.toString()
    }

    companion object {
        const val DEFAULT_TTL_MS = 120_000L
        const val MAX_BODY = 4096
        private const val R_NONE = 0
        private const val R_OK = 1
        private const val R_BAD = 2

        /** 向对方的端点发应答（阻塞，必须在后台线程）。返回 null = 成功，否则是原因（短文本，不含地址和令牌）。 */
        fun post(ctx: Context, base: String, token: String, body: String): String? {
            return try {
                val url = URL(base.trimEnd('/') + "/ans?t=" + token)
                val conn = openBound(ctx, url)
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 6_000
                conn.readTimeout = 8_000
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                val bytes = body.toByteArray(Charsets.UTF_8)
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
                val code = conn.responseCode
                conn.disconnect()
                when (code) {
                    200 -> null
                    403 -> "rejected"
                    410 -> "expired"
                    else -> "http_$code"
                }
            } catch (e: java.net.SocketTimeoutException) {
                "timeout"
            } catch (e: Exception) {
                "unreachable"
            }
        }

        /** 和 LanFetcher 一样：优先走和对方同网段的 WiFi / 以太网（避免被移动数据抢走）。 */
        private fun openBound(ctx: Context, url: URL): HttpURLConnection {
            val host = url.host
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            if (Build.VERSION.SDK_INT >= 21) {
                for (n in cm.allNetworks) {
                    val caps = cm.getNetworkCapabilities(n) ?: continue
                    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue
                    val lp = cm.getLinkProperties(n) ?: continue
                    for (la in lp.linkAddresses) {
                        val a = la.address.hostAddress ?: continue
                        if (a.contains(":")) continue
                        if (sameSubnet(a, host, la.prefixLength)) return n.openConnection(url) as HttpURLConnection
                    }
                }
            }
            return url.openConnection() as HttpURLConnection
        }

        private fun ipv4(s: String): Int? {
            val p = s.split(".")
            if (p.size != 4) return null
            var r = 0
            for (x in p) {
                val v = x.toIntOrNull() ?: return null
                if (v !in 0..255) return null
                r = (r shl 8) or v
            }
            return r
        }

        private fun sameSubnet(local: String, host: String, prefix: Int): Boolean {
            val a = ipv4(local) ?: return false
            val b = ipv4(host) ?: return false
            if (prefix <= 0 || prefix > 32) return false
            val mask = if (prefix == 32) -1 else (-1 shl (32 - prefix))
            return (a and mask) == (b and mask)
        }
    }
}
