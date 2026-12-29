package com.phoneshare.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.os.PowerManager

/**
 * 远程退出登录：读 x-logout → 撤销设备登记 → 清 bg_state 令牌 → 通知网页 hostLogout。
 * 不去重以外的编号不重复退出；logout_done 退出时不清。
 */
object RemoteLogout {
    private const val PREFS = "app_prefs"
    private const val KEY_DONE = "logout_done"
    private const val KEY_PENDING_WEB = "pending_web_logout"

    @JvmStatic
    fun onHeader(ctx: Context, raw: String?) {
        if (raw.isNullOrBlank()) return
        val id = raw.trim().toLongOrNull() ?: return
        val app = ctx.applicationContext
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val done = p.getLong(KEY_DONE, 0L)
        if (id <= done) return
        Thread({ runLogout(app, id) }, "remote-logout").start()
    }

    private fun runLogout(ctx: Context, id: Long) {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        @Suppress("DEPRECATION")
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phoneshare:logout")
        wl.setReferenceCounted(false)
        try {
            try {
                wl.acquire(30_000L)
                Logx.add("退出登录唤醒锁：已持有")
            } catch (_: Throwable) {}

            Logx.add("收到退出登录请求 id=$id")

            // 1 先记下编号（退出时不要清）
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putLong(KEY_DONE, id).apply()

            // 2 撤销设备登记（必须在清令牌之前）
            try {
                val http = DeviceReg.unregisterNow(ctx)
                Logx.add("退出登录：设备登记注销 http=$http")
            } catch (e: Throwable) {
                Logx.add("退出登录：设备登记注销失败 " + e.javaClass.simpleName)
            }

            // 3 清账号令牌，不碰 PIN / 其他设置
            try {
                ctx.getSharedPreferences("bg_state", Context.MODE_PRIVATE)
                    .edit()
                    .remove("name")
                    .remove("token")
                    .remove("grant")
                    .remove("lgrant")
                    .apply()
                Logx.add("退出登录：已清除本机账号信息")
            } catch (e: Throwable) {
                Logx.add("退出登录：清除账号失败 " + e.javaClass.simpleName)
            }

            // 4 通知网页
            notifyWeb(ctx)

            // 5 通知栏提示（同编号只弹一次：编号已写入 logout_done，此处直接弹）
            showNotify(ctx)
        } finally {
            try {
                if (wl.isHeld) {
                    wl.release()
                    Logx.add("退出登录唤醒锁：已释放")
                }
            } catch (_: Throwable) {}
        }
    }

    private fun notifyWeb(ctx: Context) {
        val act = try { ChatActivity.current?.get() } catch (_: Throwable) { null }
        if (act != null && !act.isFinishing) {
            try {
                act.runOnUiThread {
                    try {
                        act.runHostLogoutJs()
                        Logx.add("退出登录：已通知网页")
                    } catch (e: Throwable) {
                        Logx.add("退出登录：通知网页失败 " + e.javaClass.simpleName)
                        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                            .edit().putBoolean(KEY_PENDING_WEB, true).apply()
                    }
                }
                return
            } catch (_: Throwable) {}
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_PENDING_WEB, true).apply()
        Logx.add("退出登录：等待网页加载后通知")
    }

    private fun showNotify(ctx: Context) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26) {
                val ch = NotificationChannel("share_alert", "屏幕共享提醒", NotificationManager.IMPORTANCE_HIGH)
                nm.createNotificationChannel(ch)
            }
            val b = if (Build.VERSION.SDK_INT >= 26) {
                Notification.Builder(ctx, "share_alert")
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(ctx)
            }
            b.setSmallIcon(Icon.createWithResource(ctx, android.R.drawable.ic_dialog_info))
                .setContentTitle("手机共享")
                .setContentText("已被远程退出登录，需要重新输入账号密码")
                .setAutoCancel(true)
            nm.notify(9101, b.build())
        } catch (_: Throwable) {}
    }
}
