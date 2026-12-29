package com.phoneshare.app

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

/**
 * 端到端解锁 PIN：RSA-2048 Keystore 私钥解密，公钥登记到服务器。
 * 别名 rc_pin_key；OAEP SHA-1 + MGF1 SHA-1（与浏览器 WebCrypto 对齐）。
 */
object PinCrypto {
    private const val ALIAS = "rc_pin_key"
    private const val ANDROID_KS = "AndroidKeyStore"
    private const val TRANSFORMATION = "RSA/ECB/OAEPWithSHA-1AndMGF1Padding"

    /** 确保密钥存在，返回公钥 SPKI Base64（NO_WRAP），失败返回 null。 */
    @JvmStatic
    fun publicKeyB64(ctx: Context): String? {
        return try {
            ensureKey()
            val ks = KeyStore.getInstance(ANDROID_KS)
            ks.load(null)
            val pub = ks.getCertificate(ALIAS)?.publicKey ?: return null
            Base64.encodeToString(pub.encoded, Base64.NO_WRAP)
        } catch (_: Throwable) {
            null
        }
    }

    /** SHA-256(公钥 DER) 前 4 字节 → 8 位小写 hex。 */
    @JvmStatic
    fun fingerprint(ctx: Context): String? {
        return try {
            ensureKey()
            val ks = KeyStore.getInstance(ANDROID_KS)
            ks.load(null)
            val der = ks.getCertificate(ALIAS)?.publicKey?.encoded ?: return null
            fpFromDer(der)
        } catch (_: Throwable) {
            null
        }
    }

    @JvmStatic
    fun fpFromDer(der: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256").digest(der)
        val sb = StringBuilder(8)
        for (i in 0 until 4) {
            sb.append(String.format("%02x", md[i].toInt() and 0xff))
        }
        return sb.toString()
    }

    /**
     * 解密 x-wakepin 密文，校验 r==room 且 p 为 6 位数字。
     * 成功返回 PIN 字符串；失败返回 null（日志只写「PIN 解密失败」）。
     */
    @JvmStatic
    fun decryptWakePin(ctx: Context, cipherB64: String?, room: String): String? {
        if (cipherB64.isNullOrBlank() || room.isEmpty()) return null
        return try {
            val raw = Base64.decode(cipherB64.trim(), Base64.DEFAULT)
            if (raw.size != 256) {
                Logx.add("PIN 解密失败")
                return null
            }
            ensureKey()
            val ks = KeyStore.getInstance(ANDROID_KS)
            ks.load(null)
            val entry = ks.getEntry(ALIAS, null) as? KeyStore.PrivateKeyEntry
            val priv = entry?.privateKey
            if (priv == null) {
                Logx.add("PIN 解密失败")
                return null
            }
            val plain = decryptOaep(priv, raw) ?: run {
                Logx.add("PIN 解密失败")
                return null
            }
            val jo = JSONObject(plain)
            val p = jo.optString("p", "")
            val r = jo.optString("r", "")
            if (r != room || !p.matches(Regex("^[0-9]{6}$"))) {
                Logx.add("PIN 解密失败")
                return null
            }
            Logx.add("收到带 PIN 的唤醒")
            p
        } catch (_: Throwable) {
            Logx.add("PIN 解密失败")
            null
        }
    }

    private fun decryptOaep(priv: PrivateKey, raw: ByteArray): String? {
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            // 显式 OAEP SHA-1 / MGF1 SHA-1，与合同一致
            val spec = OAEPParameterSpec(
                "SHA-1",
                "MGF1",
                MGF1ParameterSpec.SHA1,
                PSource.PSpecified.DEFAULT
            )
            cipher.init(Cipher.DECRYPT_MODE, priv, spec)
            String(cipher.doFinal(raw), Charsets.UTF_8)
        } catch (_: Throwable) {
            try {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, priv)
                String(cipher.doFinal(raw), Charsets.UTF_8)
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun ensureKey() {
        val ks = KeyStore.getInstance(ANDROID_KS)
        ks.load(null)
        if (ks.containsAlias(ALIAS)) return
        if (Build.VERSION.SDK_INT < 23) return
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, ANDROID_KS)
        val builder = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(2048)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
            .setDigests(KeyProperties.DIGEST_SHA1, KeyProperties.DIGEST_SHA256)
            .setUserAuthenticationRequired(false)
        kpg.initialize(builder.build())
        kpg.generateKeyPair()
    }

    // --- 仅用于 §4 自测（不进 Keystore）---
    @JvmStatic
    fun selfTestDecrypt(pkcs8B64: String, cipherB64: String): String? {
        return try {
            val keyBytes = Base64.decode(pkcs8B64, Base64.DEFAULT)
            val priv = KeyFactory.getInstance("RSA")
                .generatePrivate(PKCS8EncodedKeySpec(keyBytes))
            val raw = Base64.decode(cipherB64, Base64.DEFAULT)
            decryptOaep(priv, raw)
        } catch (_: Throwable) {
            null
        }
    }

    @JvmStatic
    fun selfTestFp(spkiB64: String): String? {
        return try {
            val der = Base64.decode(spkiB64, Base64.DEFAULT)
            fpFromDer(der)
        } catch (_: Throwable) {
            null
        }
    }
}
