package com.phoneshare.app

import android.content.Context
import java.security.SecureRandom

/** 软件自生成的 16 位十六进制设备标识，存 app_prefs.dev_id。 */
object DeviceId {
    private const val PREFS = "app_prefs"
    private const val KEY = "dev_id"

    @JvmStatic
    fun get(ctx: Context): String {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var id = p.getString(KEY, "") ?: ""
        if (id.length == 16 && id.all { it in '0'..'9' || it in 'a'..'f' }) return id
        val bytes = ByteArray(8)
        SecureRandom().nextBytes(bytes)
        id = bytes.joinToString("") { b -> "%02x".format(b) }
        p.edit().putString(KEY, id).apply()
        return id
    }
}
