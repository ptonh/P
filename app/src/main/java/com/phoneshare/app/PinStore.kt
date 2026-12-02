package com.phoneshare.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 解锁 PIN：Android Keystore AES-GCM 加密存 app_prefs。
 * 不明文、不写日志、不经网络。只支持 6 位数字。
 */
object PinStore {
    private const val PREFS = "app_prefs"
    private const val KEY_CT = "pin_ct"
    private const val KEY_IV = "pin_iv"
    private const val ALIAS = "phoneshare_pin_key"

    fun save(ctx: Context, pin: String): Boolean {
        if (pin.length != 6 || pin.any { it !in '0'..'9' }) return false
        return try {
            val key = getOrCreateKey()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val ct = cipher.doFinal(pin.toByteArray(StandardCharsets.UTF_8))
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_CT, Base64.encodeToString(ct, Base64.NO_WRAP))
                .putString(KEY_IV, Base64.encodeToString(iv, Base64.NO_WRAP))
                .apply()
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** 取出后由调用方用完立即 wipe。 */
    fun load(ctx: Context): CharArray? {
        return try {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val ctB64 = p.getString(KEY_CT, null) ?: return null
            val ivB64 = p.getString(KEY_IV, null) ?: return null
            val key = getOrCreateKey()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, Base64.decode(ivB64, Base64.NO_WRAP)))
            val plain = cipher.doFinal(Base64.decode(ctB64, Base64.NO_WRAP))
            val s = String(plain, StandardCharsets.UTF_8)
            plain.fill(0)
            if (s.length != 6 || s.any { it !in '0'..'9' }) return null
            s.toCharArray()
        } catch (_: Throwable) {
            null
        }
    }

    fun clear(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_CT).remove(KEY_IV).apply()
    }

    fun has(ctx: Context): Boolean {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return !p.getString(KEY_CT, null).isNullOrEmpty()
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore")
        ks.load(null)
        val existing = ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        kg.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return kg.generateKey()
    }
}
