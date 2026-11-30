package com.phoneshare.app.relay

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** 直连高速的事件：除 onReady（单地址，中继用）外都沿用 RelayEvents；DirectSession 只调 onDirReady，不调 onReady。 */
interface DirectEvents : RelayEvents {
    /** 本端地址（公网 + 局域网，IPv4:端口）；keyB64 只有 role="s" 才非空；natType = cone / symmetric / unknown。 */
    fun onDirReady(addrs: List<String>, keyB64: String, natType: String)
}

/**
 * 一条直连会话 = 一个 UDP 套接字（STUN 查地址 → 打洞 → RudpChannel）。纯 Kotlin。
 * 生命周期：open → (onDirReady) → connect(对方地址, 密钥) → go（开始信号）→ (onOpen) → sendMsg / sendFile / recvFile → close。
 * 任何一步失败只报 onFail / onClosed 一次并释放套接字；不自动重试，不改走别的通道。
 */
class DirectSession(
    private val role: String,                     // "s" 发起方（生成密钥） / "r" 接收方
    private val ev: DirectEvents,
    private val rudpCfg: RudpConfig = RudpConfig(),
    private val socketFactory: () -> DatagramSocket = { DatagramSocket() },
    private val log: (String) -> Unit = {},
    private val dns: (String) -> List<String> = { TurnClient.resolveAllV4(it) },
    private val localIps: () -> List<String> = { privateIpv4List() },
    private val stunTotalMs: Long = 3_000,        // 查公网地址：整体最长（每秒重发一轮，共 3 轮）
    private val punchMs: Long = 15_000,           // 打洞最长
    private val probeGapMs: Long = 200
) : NativeSession {
    private val lock = Any()
    @Volatile private var sock: DatagramSocket? = null
    private var sched: RealSched? = null
    @Volatile private var chan: RudpChannel? = null
    private var ownKey: ByteArray? = null
    private var key: ByteArray? = null
    @Volatile private var tag: ByteArray? = null          // 会话编号（4 字节）
    @Volatile private var peers: List<InetSocketAddress> = emptyList()
    @Volatile private var path: InetSocketAddress? = null // 收到对方探测包的源地址 = 通路
    @Volatile private var ended = false
    @Volatile private var ready = false                   // STUN 完成、onDirReady 已发出
    @Volatile private var connected = false               // connect 已调用
    private val going = AtomicBoolean(false)
    private val busy = AtomicBoolean(true)
    @Volatile private var rateKbps = rudpCfg.userCapKbps

    init { require(role == "s" || role == "r") { "role 必须是 s 或 r" } }

    override fun isBusy(): Boolean = busy.get()

    companion object {
        val MAGIC = "PSDIR001".toByteArray(Charsets.US_ASCII)
        const val PROBE_LEN = 12

        /** 本机私网 IPv4（10 / 172.16-31 / 192.168），不含回环和未启用的网卡。 */
        fun privateIpv4List(): List<String> {
            val out = ArrayList<String>()
            try {
                val e = NetworkInterface.getNetworkInterfaces() ?: return out
                for (ni in e) {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (a in ni.inetAddresses) {
                        if (a is Inet4Address && a.isSiteLocalAddress) a.hostAddress?.let { if (!out.contains(it)) out.add(it) }
                    }
                }
            } catch (_: Exception) {}
            return out
        }

        fun mask(a: String): String {
            val ix = a.lastIndexOf(':')
            val ip = if (ix > 0) a.substring(0, ix) else a
            val p = ip.split(".")
            return if (p.size == 4) "${p[0]}.${p[1]}.*.*" else "*"
        }

        /** 会话编号：密钥的 SHA-256 前 4 字节（不把密钥本身放进明文探测包）。 */
        fun tagOf(key: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest("PSDIR".toByteArray() + key).copyOfRange(0, 4)

        fun parseAddr(s: String): InetSocketAddress? {
            val ix = s.lastIndexOf(':')
            if (ix <= 0) return null
            val ip = s.substring(0, ix)
            val port = s.substring(ix + 1).toIntOrNull() ?: return null
            if (port !in 1..65535) return null
            val p = ip.split(".")
            if (p.size != 4 || p.any { (it.toIntOrNull() ?: -1) !in 0..255 }) return null   // 只要 IPv4 字面量
            return try { InetSocketAddress(InetAddress.getByName(ip), port) } catch (_: Exception) { null }
        }
    }

    // ------------------------------------------------------------ open：STUN 查公网地址
    /** 异步。成功 → onDirReady；失败 → onFail（并释放）。 */
    fun open(ice: List<IceServer>) {
        Thread {
            try { doOpen(ice) }
            catch (e: Exception) { terminate("查公网地址失败", false) }
        }.also { it.isDaemon = true; it.name = "direct-open" }.start()
    }

    private fun doOpen(ice: List<IceServer>) {
        val hosts = ArrayList<Pair<String, Int>>()
        for (s in ice) for (u in s.urls) {
            val t = u.trim()
            if (!t.startsWith("stun:", true)) continue            // 只用 stun:（不要 stuns: / turn:）
            var rest = t.substring(5)
            val q = rest.indexOf('?'); if (q >= 0) rest = rest.substring(0, q)
            if (rest.isEmpty() || rest.startsWith("[") || rest.count { it == ':' } > 1) continue   // 忽略 IPv6 字面量
            val ix = rest.lastIndexOf(':')
            val h = if (ix > 0) rest.substring(0, ix) else rest
            val p = if (ix > 0) rest.substring(ix + 1).toIntOrNull() ?: continue else 3478
            if (h.isNotEmpty() && hosts.none { it.first == h && it.second == p }) hosts.add(h to p)
        }
        if (hosts.isEmpty()) throw IllegalStateException("没有可用的 STUN 服务器")
        // 解析成 IPv4（并行，每个最长 3 秒）；至多取 4 个
        val servers = java.util.Collections.synchronizedList(ArrayList<InetSocketAddress>())
        val ths = hosts.take(6).map { (h, p) ->
            Thread {
                try { dns(h).firstOrNull()?.let { servers.add(InetSocketAddress(InetAddress.getByName(it), p)) } } catch (_: Throwable) {}
            }.also { it.isDaemon = true; it.start() }
        }
        for (t in ths) try { t.join(3000) } catch (_: InterruptedException) {}
        val targets = synchronized(servers) { servers.toList().distinct().take(4) }
        if (targets.isEmpty()) { terminate("STUN 服务器域名解析失败", false); return }

        val s = socketFactory()
        synchronized(lock) { if (ended) { try { s.close() } catch (_: Exception) {}; return }; sock = s }
        val tx = HashMap<String, InetSocketAddress>()         // txId(hex) → 服务器
        val got = HashMap<InetSocketAddress, Pair<String, Int>>()  // 服务器 → 映射地址
        val t0 = System.currentTimeMillis()
        var round = 0
        val buf = ByteArray(1500)
        s.soTimeout = 100
        var lastSend = 0L
        while (!ended && System.currentTimeMillis() - t0 < stunTotalMs && got.size < targets.size) {
            val now = System.currentTimeMillis()
            if (round < 3 && now - lastSend >= 1000) {
                round++; lastSend = now
                for (t in targets) {
                    if (got.containsKey(t)) continue
                    val id = Stun.newTxId()
                    tx[id.joinToString("") { "%02x".format(it) }] = t
                    val pkt = Stun.build(Stun.BINDING_REQUEST, id, emptyList())
                    try { s.send(DatagramPacket(pkt, pkt.size, t)) } catch (_: Exception) {}
                }
            }
            try {
                val dp = DatagramPacket(buf, buf.size)
                s.receive(dp)
                val m = Stun.parse(buf.copyOfRange(0, dp.length)) ?: continue
                if (m.type != Stun.BINDING_SUCCESS) continue
                val srv = tx[m.txId.joinToString("") { "%02x".format(it) }] ?: continue
                val a = Stun.parseXorAddr(m.get(Stun.ATTR_XOR_MAPPED_ADDRESS)) ?: continue
                got[srv] = a
            } catch (_: java.net.SocketTimeoutException) {
            } catch (e: Exception) { if (ended) return }
        }
        if (ended) return
        if (got.isEmpty()) { terminate("没有收到 STUN 响应（网络可能屏蔽了 UDP）", false); return }
        val first = got.values.first()
        val nat = if (got.size >= 2) { if (got.values.map { it.second }.distinct().size > 1) "symmetric" else "cone" } else "unknown"
        val port = s.localPort
        val addrs = ArrayList<String>()
        for (v in got.values.map { it.first + ":" + it.second }.distinct()) addrs.add(v)
        for (ip in localIps()) { val a = "$ip:$port"; if (!addrs.contains(a)) addrs.add(a) }
        log("STUN：${got.size}/${targets.size} 个有响应，公网 ${mask(first.first)}，类型=$nat，地址 ${addrs.size} 个")
        var keyB64 = ""
        if (role == "s") {
            val k = randomKey(); ownKey = k
            keyB64 = java.util.Base64.getEncoder().encodeToString(k)
        }
        ready = true
        startRecv(s)
        if (!ended) ev.onDirReady(addrs, keyB64, nat)
    }

    // ------------------------------------------------------------ connect：记下对方地址和密钥（不发包）
    /** peerAddrs = 对方 dirReady 的地址数组（IPv4:端口，非 IPv4 忽略）；keyB64：role="r" 必须给发起方的密钥，role="s" 忽略。 */
    fun connect(peerAddrs: List<String>, keyB64: String) {
        try {
            if (!ready) throw IllegalStateException("还没有准备好")
            if (connected) throw IllegalStateException("已经连接")
            val list = peerAddrs.mapNotNull { parseAddr(it.trim()) }.distinct()
            if (list.isEmpty()) throw IllegalStateException("对方地址无效")
            val k: ByteArray = if (role == "s") ownKey ?: throw IllegalStateException("还没有会话密钥")
            else try { java.util.Base64.getDecoder().decode(keyB64) } catch (_: Exception) { throw IllegalStateException("会话密钥无效") }
            if (k.size != 32) throw IllegalStateException("会话密钥无效")
            key = k; tag = tagOf(k); peers = list; connected = true
            log("已收到对方地址 ${list.size} 个：" + list.joinToString(",") { mask(it.address.hostAddress + ":" + it.port) })
        } catch (e: IllegalStateException) {
            terminate(e.message ?: "连接失败", false)
        } catch (e: Exception) {
            terminate("连接失败", false)
        }
    }

    // ------------------------------------------------------------ go：开始信号，每 200ms 往对方每个地址发探测包，最长 punchMs
    fun go() {
        if (ended || !connected || !going.compareAndSet(false, true)) return
        Thread {
            val s = sock ?: return@Thread
            val probe = probePacket() ?: return@Thread
            val t0 = System.currentTimeMillis()
            log("开始打洞：${peers.size} 个地址，最长 ${punchMs / 1000} 秒")
            while (!ended && path == null && System.currentTimeMillis() - t0 < punchMs) {
                for (p in peers) { try { s.send(DatagramPacket(probe, probe.size, p)) } catch (_: Exception) {} }
                try { Thread.sleep(probeGapMs) } catch (_: InterruptedException) { return@Thread }
            }
            if (!ended && path == null) terminate("15 秒内没有收到对方的包", false)
            else if (!ended) log("打洞用时 ${System.currentTimeMillis() - t0}ms")
        }.also { it.isDaemon = true; it.name = "direct-punch" }.start()
    }

    private fun probePacket(): ByteArray? {
        val t = tag ?: return null
        val b = ByteArray(PROBE_LEN)
        System.arraycopy(MAGIC, 0, b, 0, 8)
        System.arraycopy(t, 0, b, 8, 4)
        return b
    }

    // ------------------------------------------------------------ 接收：探测包 / RUDP 包
    private fun startRecv(s: DatagramSocket) {
        Thread {
            val buf = ByteArray(2048)
            try { s.soTimeout = 500 } catch (_: Exception) {}
            while (!ended) {
                try {
                    val dp = DatagramPacket(buf, buf.size)
                    s.receive(dp)
                    val n = dp.length
                    if (n == PROBE_LEN && isProbe(buf)) { onProbe(s, dp, buf); continue }
                    val ch = chan ?: continue
                    val p = path ?: continue
                    val src = InetSocketAddress(dp.address, dp.port)
                    if (src != p) continue                       // 只收通路地址来的包
                    if (n >= 20 && (buf[4].toInt() and 0xff) == 0x21 && (buf[5].toInt() and 0xff) == 0x12) continue  // 迟到的 STUN 响应
                    ch.onPacket(buf.copyOfRange(0, n))
                } catch (_: java.net.SocketTimeoutException) {
                } catch (e: Exception) { if (!ended) { terminate("网络错误", true) }; return@Thread }
            }
        }.also { it.isDaemon = true; it.name = "direct-recv" }.start()
    }

    private fun isProbe(b: ByteArray): Boolean {
        for (i in 0 until 8) if (b[i] != MAGIC[i]) return false
        return true
    }

    private fun onProbe(s: DatagramSocket, dp: DatagramPacket, b: ByteArray) {
        val t = tag ?: return                                    // 还没 connect：会话编号未知，丢弃
        for (i in 0 until 4) if (b[8 + i] != t[i]) return        // 编号对不上：丢弃
        val src = InetSocketAddress(dp.address, dp.port)
        val pr = probePacket() ?: return
        try { s.send(DatagramPacket(pr, pr.size, src)) } catch (_: Exception) {}   // 每次收到都回一个（包括建好通道之后迟到的）
        if (path == null) {
            synchronized(lock) { if (path != null || ended) return; path = src }
            log("收到对方探测包，通路 ${mask(src.address.hostAddress + ":" + src.port)}")
            startChannel(s, src)
        }
    }

    private fun startChannel(s: DatagramSocket, to: InetSocketAddress) {
        try {
            val k = key ?: return
            val sc = RealSched("rudp-direct")
            val ch = RudpChannel(k, if (role == "s") 0 else 1, sc, { pkt -> try { s.send(DatagramPacket(pkt, pkt.size, to)) } catch (_: Exception) {} }, listener, rudpCfg)
            synchronized(lock) { if (ended) { sc.shutdown(); return }; sched = sc; chan = ch }
            ch.setRateKbps(rateKbps)
            ch.start()
        } catch (e: Exception) {
            terminate("连接失败", false)
        }
    }

    // ------------------------------------------------------------ 数据
    override fun sendMsg(text: String): Boolean = chan?.sendMessage(text) ?: false
    override fun sendFile(fid: String, size: Long, src: RudpSource): Boolean {
        val ch = chan ?: run { try { src.close() } catch (_: Exception) {}; return false }
        val x = RelaySession.xidOf(fid); fids[x] = fid
        ch.sendFile(x, size, src); return true
    }
    override fun recvFile(fid: String, size: Long, sink: RudpSink): Boolean {
        val ch = chan ?: run { try { sink.abort() } catch (_: Exception) {}; return false }
        val x = RelaySession.xidOf(fid); fids[x] = fid
        ch.recvFile(x, size, sink); return true
    }
    override fun cancel(fid: String) { chan?.cancel(RelaySession.xidOf(fid)) }
    override fun setRate(kbps: Int) { rateKbps = kbps.coerceIn(64, 20480); chan?.setRateKbps(rateKbps) }

    /** 手机网络切换：套接字绑定的网络变了，直接结束，不重连。 */
    override fun onNetworkChanged() { terminate("网络已切换", true) }

    override fun close() { terminate("本地关闭", true, silent = true) }

    // ------------------------------------------------------------ 内部
    private val fids = java.util.concurrent.ConcurrentHashMap<Int, String>()
    private fun fidOf(x: Int) = fids[x] ?: x.toString()

    private val listener = object : RudpListener {
        override fun onOpen(rttMs: Int) { if (!ended) ev.onOpen(rttMs) }
        override fun onFail(reason: String) { terminate(reason, false) }
        override fun onClosed(why: String) { terminate(why, true) }
        override fun onMessage(text: String) { if (!ended) ev.onMsg(text) }
        override fun onProgress(xid: Int, sending: Boolean, done: Long, total: Long, rateBps: Long, lossPct: Int, rttMs: Int) {
            if (!ended) ev.onProg(fidOf(xid), sending, done, total, rateBps, lossPct, rttMs)
        }
        override fun onFileDone(xid: Int, sending: Boolean, ok: Boolean, msg: String) { ev.onDone(fidOf(xid), sending, ok, msg) }
        override fun onStat(sentWire: Long, recvWire: Long) {}   // 直连不经过中继，不上报中继流量
    }

    /** 终止：只触发一次。closedEvent 且通道曾连通 → onClosed，其余 → onFail；silent：本地主动 close 不再回调。 */
    private fun terminate(why: String, closedEvent: Boolean, silent: Boolean = false) {
        val s: DatagramSocket?; val sc: RealSched?; val ch: RudpChannel?
        synchronized(lock) {
            if (ended) return
            ended = true
            s = sock; sc = sched; ch = chan
        }
        busy.set(false)
        if (!silent) { if (closedEvent && ch != null) ev.onClosed(why) else ev.onFail(why) }
        Thread {
            try { ch?.close(why) } catch (_: Exception) {}
            try { Thread.sleep(50) } catch (_: Exception) {}
            try { s?.close() } catch (_: Exception) {}
            try { sc?.shutdown() } catch (_: Exception) {}
        }.also { it.isDaemon = true; it.name = "direct-release" }.start()
    }
}
