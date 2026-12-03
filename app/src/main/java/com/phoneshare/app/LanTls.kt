package com.phoneshare.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * 局域网高速通道的 TLS（契约 v1.3）。
 * 发送端每次 start 临时生成一对 EC 密钥 + 自签证书（软件密钥，不走 AndroidKeyStore，各机型行为一致）；
 * 指纹 = 证书 DER 的 SHA-256（小写十六进制），经聊天数据通道交给接收端；接收端只认这个指纹，不看证书链、不看主机名。
 * 生成后会在本机回环上做一次完整握手自检，自检不过就返回 null，调用方退回明文 HTTP。
 */
object LanTls {
    class Server(val ctx: SSLContext, val fp: String)

    /** 对方证书的指纹和聊天里交换的不一致 */
    class FpMismatch : CertificateException("fp-mismatch")

    val ANY_HOST = HostnameVerifier { _, _ -> true }

    // ---------------- 发送端 ----------------
    fun newServer(): Server? {
        return try {
            val g = KeyPairGenerator.getInstance("EC")
            g.initialize(ECGenParameterSpec("secp256r1"))
            val kp = g.generateKeyPair()

            val sigAlg = tlv(0x30, byteArrayOf(0x06, 0x08, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02))
            val ver = tlv(0xA0, tlv(0x02, byteArrayOf(2)))
            val sn = ByteArray(8)
            SecureRandom().nextBytes(sn)
            sn[0] = (sn[0].toInt() and 0x7F).toByte()
            if (sn[0].toInt() == 0) sn[0] = 1
            val now = System.currentTimeMillis()
            val validity = tlv(
                0x30,
                cat(
                    tlv(0x17, utc(now - 24 * 3600 * 1000L).toByteArray(Charsets.US_ASCII)),
                    tlv(0x17, utc(now + 2 * 24 * 3600 * 1000L).toByteArray(Charsets.US_ASCII))
                )
            )
            val tbs = tlv(0x30, cat(ver, tlv(0x02, sn), sigAlg, dn(), validity, dn(), kp.public.encoded))
            val sg = Signature.getInstance("SHA256withECDSA")
            sg.initSign(kp.private)
            sg.update(tbs)
            val sig = sg.sign()
            val der = tlv(0x30, cat(tbs, sigAlg, tlv(0x03, cat(byteArrayOf(0), sig))))

            val cert = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
            cert.verify(kp.public)   // 自己拼的证书必须能自验签，否则放弃
            val fp = hex(MessageDigest.getInstance("SHA-256").digest(cert.encoded))

            val pw = "lan".toCharArray()
            val ks = KeyStore.getInstance(KeyStore.getDefaultType())
            ks.load(null, null)
            ks.setKeyEntry("lan", kp.private, pw, arrayOf<java.security.cert.Certificate>(cert))
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(ks, pw)
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(kmf.keyManagers, null, SecureRandom())

            if (!selfTest(ctx, fp)) {
                Logx.add("LanTls 自检握手没通过，退回明文")
                null
            } else {
                Server(ctx, fp)
            }
        } catch (e: Throwable) {
            Logx.add("LanTls 生成证书失败，退回明文: " + (e.message ?: e.javaClass.simpleName))
            null
        }
    }

    /** 只开 TLS 1.2 / 1.3（设备不支持哪个就少开哪个） */
    fun harden(s: SSLServerSocket) {
        val ok = s.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }
        if (ok.isNotEmpty()) s.enabledProtocols = ok.toTypedArray()
    }

    // ---------------- 接收端 ----------------
    /** 只信指纹 = fp 的服务端证书 */
    fun pinnedFactory(fp: String): SSLSocketFactory {
        val want = fp.trim().lowercase()
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("client")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain == null || chain.isEmpty()) throw CertificateException("empty")
                val got = hex(MessageDigest.getInstance("SHA-256").digest(chain[0].encoded))
                if (!MessageDigest.isEqual(got.toByteArray(Charsets.US_ASCII), want.toByteArray(Charsets.US_ASCII))) throw FpMismatch()
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        val c = SSLContext.getInstance("TLS")
        c.init(null, arrayOf<TrustManager>(tm), SecureRandom())
        return c.socketFactory
    }

    /** "bad_fp" = 指纹不符；"tls" = 其它握手 / TLS 错误；null = 不是 TLS 问题 */
    fun classify(e: Throwable?): String? {
        var t: Throwable? = e
        var tls = false
        var n = 0
        while (t != null && n < 8) {
            if (t is FpMismatch) return "bad_fp"
            if (t.message?.contains("fp-mismatch") == true) return "bad_fp"
            if (t is SSLException) tls = true
            t = t.cause
            n++
        }
        return if (tls) "tls" else null
    }

    // ---------------- 内部 ----------------
    private fun selfTest(ctx: SSLContext, fp: String): Boolean {
        var ss: ServerSocket? = null
        try {
            val s0 = ctx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
            ss = s0
            s0.soTimeout = 5000
            val ok = AtomicBoolean(false)
            val th = Thread {
                try {
                    val s = s0.accept() as SSLSocket
                    s.soTimeout = 5000
                    s.startHandshake()
                    val b = s.inputStream.read()
                    s.outputStream.write(b)
                    s.outputStream.flush()
                    ok.set(true)
                    s.close()
                } catch (_: Throwable) {
                }
            }
            th.isDaemon = true
            th.start()
            val c = pinnedFactory(fp).createSocket("127.0.0.1", s0.localPort) as SSLSocket
            c.soTimeout = 5000
            c.startHandshake()
            c.outputStream.write(7)
            c.outputStream.flush()
            val r = c.inputStream.read()
            c.close()
            th.join(3000)
            return r == 7 && ok.get()
        } catch (e: Throwable) {
            Logx.add("LanTls 自检异常: " + (e.message ?: e.javaClass.simpleName))
            return false
        } finally {
            try { ss?.close() } catch (_: Throwable) {}
        }
    }

    private fun hex(d: ByteArray): String {
        val sb = StringBuilder(64)
        for (b in d) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    private fun utc(t: Long): String {
        val f = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US)
        f.timeZone = TimeZone.getTimeZone("UTC")
        return f.format(Date(t))
    }

    // DER：只写长度 < 65536 的 TLV，足够这张证书用
    private fun len(n: Int): ByteArray = when {
        n < 0x80 -> byteArrayOf(n.toByte())
        n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
        else -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
    }

    private fun cat(vararg p: ByteArray): ByteArray {
        val o = ByteArrayOutputStream()
        for (x in p) o.write(x)
        return o.toByteArray()
    }

    private fun tlv(tag: Int, body: ByteArray): ByteArray {
        val o = ByteArrayOutputStream()
        o.write(tag)
        o.write(len(body.size))
        o.write(body)
        return o.toByteArray()
    }

    /** Name：CN=phoneshare */
    private fun dn(): ByteArray =
        tlv(0x30, tlv(0x31, tlv(0x30, cat(byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03), tlv(0x0C, "phoneshare".toByteArray(Charsets.UTF_8))))))
}
