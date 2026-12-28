package com.phoneshare.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * 原生通话专用前台服务（与 ShareService 完全独立：自己的通知渠道 / 通知 id / 前台类型）。
 * 只负责"让进程在后台继续采集和通话"，媒体和连接都在 NativeCall 里。
 */
class CallService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Logx.add("[原生通话] 通知上点了结束")
            try { NativeCall.close("notification") } catch (_: Throwable) {}
            stopFg()
            stopSelf()
            return START_NOT_STICKY
        }
        val video = intent?.getBooleanExtra(EXTRA_VIDEO, true) ?: true
        if (!startFg(video)) {
            Logx.add("[原生通话] CallService 无法进入前台")
            try { NativeCall.onServiceFailed() } catch (_: Throwable) {}
            stopSelf()
            return START_NOT_STICKY
        }
        acquireWake()
        running = true
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        releaseWake()
        super.onDestroy()
    }

    private fun startFg(video: Boolean): Boolean {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                val ch = NotificationChannel(CHANNEL, "原生通话", NotificationManager.IMPORTANCE_LOW)
                ch.setDescription("原生视频通话进行中的提示")
                ch.setShowBadge(false)
                ch.enableLights(false)
                ch.enableVibration(false)
                ch.setSound(null, null)
                nm.createNotificationChannel(ch)
            }
        } catch (_: Throwable) {}
        val n = try { buildNotification(video) } catch (e: Throwable) {
            Logx.add("[原生通话] 建通知失败: " + e.message)
            return false
        }
        return try {
            if (Build.VERSION.SDK_INT >= 30) {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                if (video && checkSelfPermission(android.Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED
                ) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                }
                startForeground(NOTI_ID, n, type)
            } else {
                startForeground(NOTI_ID, n)
            }
            true
        } catch (e: Throwable) {
            Logx.add("[原生通话] startForeground 失败: " + e.message)
            false
        }
    }

    private fun stopFg() {
        try {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
            else @Suppress("DEPRECATION") stopForeground(true)
        } catch (_: Throwable) {}
    }

    private fun buildNotification(video: Boolean): Notification {
        val stopIntent = Intent(this, CallService::class.java).setAction(ACTION_STOP)
        val stopPi = PendingIntent.getService(
            this, 40, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openIntent = Intent(this, ChatActivity::class.java)
        openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val openPi = PendingIntent.getActivity(
            this, 41, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val endAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            "结束通话",
            stopPi
        ).build()
        val b = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        b.setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle(if (video) "视频通话中" else "语音通话中")
            .setContentText("点「结束通话」可挂断")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(endAction)
        if (Build.VERSION.SDK_INT < 26) {
            @Suppress("DEPRECATION") b.setPriority(Notification.PRIORITY_LOW)
            @Suppress("DEPRECATION") b.setSound(null)
            @Suppress("DEPRECATION") b.setVibrate(null)
        }
        return b.build()
    }

    private fun acquireWake() {
        try {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phoneshare:nativecall")
            wl.setReferenceCounted(false)
            wl.acquire(6 * 60 * 60 * 1000L)
            wakeLock = wl
        } catch (_: Throwable) {}
    }

    private fun releaseWake() {
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Throwable) {}
        wakeLock = null
    }

    companion object {
        const val ACTION_STOP = "com.phoneshare.app.CALL_STOP"
        const val EXTRA_VIDEO = "video"
        private const val CHANNEL = "native_call"
        private const val NOTI_ID = 5

        @Volatile var running = false

        fun start(ctx: Context, video: Boolean) {
            val i = Intent(ctx, CallService::class.java).putExtra(EXTRA_VIDEO, video)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            try { ctx.stopService(Intent(ctx, CallService::class.java)) } catch (_: Throwable) {}
        }
    }
}
