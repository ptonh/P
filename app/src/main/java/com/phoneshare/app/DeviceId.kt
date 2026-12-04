package com.phoneshare.app

import android.content.Context
import android.provider.Settings
import java.security.MessageDigest
import java.security.SecureRandom

/** 设备标识：优先沿用已存 dev_id；否则由 ANDROID_ID 派生（卸载重装不变）。 */
object DeviceId {
    private const val PREFS = "app_prefs"
    private const val KEY = "dev_id"
    /** 部分老机型的无效固定 ANDROID_ID */
    private const val BAD_ANDROID_ID = "9774d56d682e549c"

    @JvmStatic
    fun get(ctx: Context): String {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var id = p.getString(KEY, "") ?: ""
        if (id.length == 16 && id.all { it in '0'..'9' || it in 'a'..'f' }) return id

        val androidId = try {
            Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID)
        } catch (_: Throwable) {
            null
        }
        if (!androidId.isNullOrBlank() && androidId != BAD_ANDROID_ID) {
            try {
                val md = MessageDigest.getInstance("SHA-256")
                val dig = md.digest(("phoneshare:" + androidId).toByteArray(Charsets.UTF_8))
                id = dig.take(8).joinToString("") { b -> "%02x".format(b) }
                p.edit().putString(KEY, id).apply()
                return id
            } catch (_: Throwable) {
                // fall through to random
            }
        }

        val bytes = ByteArray(8)
        SecureRandom().nextBytes(bytes)
        id = bytes.joinToString("") { b -> "%02x".format(b) }
        p.edit().putString(KEY, id).apply()
        return id
    }
}
