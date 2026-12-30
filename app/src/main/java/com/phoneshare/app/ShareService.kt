package com.phoneshare.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.graphics.PixelFormat
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * 前台服务：独立共享（RtcSession）与原生桥共享（NativeShare）共用。
 * mediaProjection 类型；共享期间持 PARTIAL_WAKE_LOCK。
 */
class ShareService : Service() {
    companion object {
        const val ACTION_START = "com.phoneshare.app.START"
        const val ACTION_STOP = "com.phoneshare.app.STOP"
        const val ACTION_REVOKE = "com.phoneshare.app.REVOKE"
        const val ACTION_NATIVE = "com.phoneshare.app.NATIVE"
        const val ACTION_NATIVE_CAM = "com.phoneshare.app.NATIVE_CAM"
        const val ACTION_REFRESH = "com.phoneshare.app.REFRESH"
        /** 远程语音 / 视频通话（不需要录屏授权）。extras：base / auth / room / short / kbps / video */
        const val ACTION_CALL = "com.phoneshare.app.CALL"
        /** 屏幕共享专用渠道，勿与远程通话、聊天保持连接混用 */
        private const val CHANNEL_ID = "share"
        /** 远程语音/视频专用渠道，与 share、chat_keep* 独立 */
        private const val CHANNEL_CALL = "remote_call"
        private const val NOTI_ID = 1

        /** 通知渠道；应用一启动（PhoneShareApp）就建好，不用等到第一次用到。已存在的渠道系统不会改，重复调用没副作用。 */
        const val CHANNEL_ALERT = "share_alert"

        @JvmStatic
        fun ensureChannels(ctx: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            try {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                // 屏幕共享 / 摄像头共享进行中的常驻通知：低重要度，不响不弹
                nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "屏幕共享", NotificationManager.IMPORTANCE_LOW))
                // 需要用户注意的提醒（退出登录、无障碍被关）：原来借用 share 渠道，现在独立，避免被常驻通知的低重要度压住
                nm.createNotificationChannel(NotificationChannel(CHANNEL_ALERT, "屏幕共享提醒", NotificationManager.IMPORTANCE_HIGH))
                // 远程语音 / 视频通话进行中
                try { nm.deleteNotificationChannel("share_call") } catch (_: Throwable) {}
                val ch = NotificationChannel(CHANNEL_CALL, "远程语音视频", NotificationManager.IMPORTANCE_LOW)
                ch.setDescription("远程语音 / 视频通话进行中的提示")
                ch.setShowBadge(false)
                ch.enableLights(false)
                ch.enableVibration(false)
                ch.setSound(null, null)
                nm.createNotificationChannel(ch)
            } catch (_: Throwable) {}
        }
        /** 远程通话通知 id，与屏幕共享 NOTI_ID 分开，避免互相覆盖 */
        private const val CALL_NOTI_ID = 3
        @Volatile
        var running = false

        /** 独立共享当前房间名（空表示未共享或原生桥模式）。 */
        @Volatile
        var currentRoom: String = ""

        fun startForNative(ctx: Context, data: Intent) {
            val i = Intent(ctx, ShareService::class.java).setAction(ACTION_NATIVE)
            i.putExtra("data", data)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun startForNativeCam(ctx: Context) {
            val i = Intent(ctx, ShareService::class.java).setAction(ACTION_NATIVE_CAM)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stopNative(ctx: Context) {
            val i = Intent(ctx, ShareService::class.java).setAction(ACTION_STOP)
            ctx.startService(i)
        }

        fun refreshNotification(ctx: Context) {
            val i = Intent(ctx, ShareService::class.java).setAction(ACTION_REFRESH)
            try { ctx.startService(i) } catch (_: Throwable) {}
        }
    }

    private var session: RtcSession? = null
    private var nativeMode = false
    private var startedByWake = false
    /** 0 = 屏幕共享；1 = 语音；2 = 视频（只影响通知文字） */
    private var callModeNow = 0
    private var savedAudioMode = -1
    private var savedSpeaker = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var screenWakeLock: PowerManager.WakeLock? = null
    private var keepScreenView: View? = null
    private val handler = Handler(Looper.getMainLooper())

    private val stateListener: (String) -> Unit = { st ->
        handler.post {
            // 仅屏幕共享随控制授权状态刷新；远程通话用独立渠道，不在这里改
            if (running && callModeNow == 0) {
                try {
                    val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(NOTI_ID, buildNotification(st == "granted"))
                } catch (_: Throwable) {
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_REFRESH) {
            if (!running) {
                stopSelf()
                return START_NOT_STICKY
            }
            try {
                val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                if (callModeNow != 0) {
                    nm.notify(CALL_NOTI_ID, buildCallNotification())
                } else {
                    nm.notify(NOTI_ID, buildNotification(ControlHandler.isGranted()))
                }
            } catch (_: Throwable) {}
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_REVOKE) {
            ControlHandler.revokeByUser()
            if (session == null && !nativeMode) stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_STOP) {
            if (nativeMode) {
                nativeMode = false
                running = false
                try { NativeShare.stop("user", notifyService = false) } catch (_: Throwable) {}
                try { wakeLock?.release() } catch (_: Throwable) {}
                wakeLock = null
                releaseScreenWake("native停止")
                stopForegroundCompat()
                stopSelf()
            } else {
                val s = session
                if (s != null) s.stop("已手动停止")
                else {
                    stopForegroundCompat()
                    stopSelf()
                }
            }
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_CALL) return startCall(intent ?: return START_NOT_STICKY)

        val isNative = intent?.action == ACTION_NATIVE
        val isNativeCam = intent?.action == ACTION_NATIVE_CAM
        if (isNative || isNativeCam) {
            val okFg = if (isNativeCam) startFgCam() else startFg(true)
            if (!okFg) {
                Logx.add("ShareService: 无法进入前台，放弃启动")
                try { NativeShare.failStart() } catch (_: Throwable) {}
                stopSelf()
                return START_NOT_STICKY
            }
            acquireWake()
            nativeMode = true
            running = true
            if (!isNativeCam) {
                ControlHandler.addStateListener(stateListener)
            }
            try { NativeShare.onServiceReady() } catch (e: Throwable) {
                Logx.add("ShareService: onServiceReady 失败 " + e.message)
            }
            // 采集/配对码就绪后同步刷新通知（避免只靠 startService 刷新失败）
            try {
                val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTI_ID, buildNotification(ControlHandler.isGranted()))
            } catch (e: Throwable) {
                Logx.add("ShareService: 刷新配对码通知失败 " + e.message)
            }
            return START_NOT_STICKY
        }

        if (session != null) {
            Logx.add("已经在共享中")
            return START_NOT_STICKY
        }
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>("data")
        if (data == null || intent == null) {
            Logx.add("没有拿到屏幕共享授权，已停止")
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }
        val cfg = Cfg(
            base = intent.getStringExtra("base") ?: "",
            auth = intent.getStringExtra("auth") ?: "",
            room = intent.getStringExtra("room") ?: "",
            shortSide = intent.getIntExtra("short", 720),
            maxKbps = intent.getIntExtra("kbps", 2500)
        )
        running = true
        startedByWake = intent.getBooleanExtra("wake", false)
        currentRoom = cfg.room
        // 唤醒发起的共享：一开始就拿屏幕锁，避免等人加入时熄屏被系统停采集
        if (startedByWake) {
            acquireScreenWake("唤醒共享开始")
        }
        val s = RtcSession(
            applicationContext, cfg, data,
            stopWhenPeerLeft = startedByWake,
            onViewer = { present ->
                handler.post {
                    if (present) acquireScreenWake("观看端已连接")
                    else releaseScreenWake("观看端离开")
                }
            }
        ) { reason ->
            Logx.add("共享结束：" + reason)
            handler.post {
                running = false
                currentRoom = ""
                startedByWake = false
                session = null
                try { wakeLock?.release() } catch (_: Throwable) {}
                wakeLock = null
                releaseScreenWake("共享结束")
                stopForegroundCompat()
                stopSelf()
            }
        }
        session = s
        ControlHandler.addStateListener(stateListener)
        s.start()
        // B5：共享刚起来诊断
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            val km = getSystemService(KEYGUARD_SERVICE) as android.app.KeyguardManager
            var fg = "未知"
            try {
                val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
                @Suppress("DEPRECATION")
                val tasks = am.getRunningTasks(1)
                if (tasks != null && tasks.isNotEmpty()) {
                    fg = tasks[0].topActivity?.packageName ?: "未知"
                }
            } catch (_: Throwable) {}
            val t = System.currentTimeMillis()
            Logx.add("房间创建完成的时间 t=$t room=$currentRoom interactive=${pm.isInteractive} locked=${km.isKeyguardLocked} fg=$fg")
            RemoteLog.line(this, "房间创建完成 t=$t room=${currentRoom.take(8)}")
        } catch (_: Throwable) {}
        return START_NOT_STICKY
    }

    /** 远程语音 / 视频：界面可见时由 MainActivity 启动；不需要录屏授权，前台服务类型只用麦克风（视频再加摄像头）。 */
    private fun startCall(intent: Intent): Int {
        val video = intent.getBooleanExtra("video", false)
        callModeNow = if (video) 2 else 1
        if (!startFgCall(video)) {
            Logx.add("ShareService: 通话无法进入前台，放弃启动")
            callModeNow = 0
            stopSelf()
            return START_NOT_STICKY
        }
        if (session != null || nativeMode) {
            Logx.add("已经在共享或通话中")
            return START_NOT_STICKY
        }
        acquireWake()
        val fpsIn = intent.getIntExtra("fps", 30)
        val facingIn = if (intent.getStringExtra("facing") == "back") "back" else "front"
        // 视频有自己的分辨率档，码率上限跟着分辨率走，不再用屏幕共享的「原始 / 30000」：480p≈1000、720p≈2500、1080p≈5000 kbps
        val vres = intent.getIntExtra("vres", 0)
        val useVres = video && (vres == 480 || vres == 720 || vres == 1080)
        val cfg = Cfg(
            base = intent.getStringExtra("base") ?: "",
            auth = intent.getStringExtra("auth") ?: "",
            room = intent.getStringExtra("room") ?: "",
            shortSide = if (useVres) vres else intent.getIntExtra("short", 720),
            maxKbps = if (useVres) (if (vres == 480) 1000 else if (vres == 720) 2500 else 5000) else intent.getIntExtra("kbps", 2500),
            fps = if (fpsIn == 30 || fpsIn == 45 || fpsIn == 60) fpsIn else 30,
            facing = facingIn
        )
        running = true
        currentRoom = cfg.room
        setCallAudio(true)
        val s = RtcSession(
            applicationContext, cfg, null,
            stopWhenPeerLeft = true,
            onViewer = null,
            callMode = if (video) RtcSession.MODE_VIDEO else RtcSession.MODE_VOICE
        ) { reason ->
            Logx.add("通话结束：" + reason)
            handler.post {
                running = false
                currentRoom = ""
                session = null
                callModeNow = 0
                setCallAudio(false)
                try { wakeLock?.release() } catch (_: Throwable) {}
                wakeLock = null
                stopForegroundCompat()
                stopSelf()
            }
        }
        session = s
        s.start()
        return START_NOT_STICKY
    }

    private fun startFgCall(video: Boolean): Boolean {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                // 与 share、chat_keep* 完全独立的渠道
                try { nm.deleteNotificationChannel("share_call") } catch (_: Throwable) {}
                val ch = NotificationChannel(CHANNEL_CALL, "远程语音视频", NotificationManager.IMPORTANCE_LOW)
                ch.setDescription("远程语音 / 视频通话进行中的提示")
                ch.setShowBadge(false)
                ch.enableLights(false)
                ch.enableVibration(false)
                ch.setSound(null, null)
                nm.createNotificationChannel(ch)
            }
        } catch (_: Throwable) {}
        val n = try { buildCallNotification() } catch (e: Throwable) {
            Logx.add("ShareService buildCallNotification 失败: " + e.message)
            return false
        }
        return try {
            if (Build.VERSION.SDK_INT >= 30) {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                if (video && checkSelfPermission(android.Manifest.permission.CAMERA) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                }
                startForeground(CALL_NOTI_ID, n, type)
            } else {
                startForeground(CALL_NOTI_ID, n)
            }
            true
        } catch (e: Throwable) {
            Logx.add("ShareService 通话 startForeground 失败: " + e.message)
            false
        }
    }

    /** 远程语音/视频专用通知：独立渠道 remote_call，带结束入口。 */
    private fun buildCallNotification(): Notification {
        val stopIntent = Intent(this, ShareService::class.java).setAction(ACTION_STOP)
        val stopPi = PendingIntent.getService(
            this, 30, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openIntent = Intent(this, ChatActivity::class.java)
        openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val openPi = PendingIntent.getActivity(
            this, 31, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val title = if (callModeNow == 2) "视频通话中" else "语音通话中"
        val text = "点「结束通话」可挂断"
        val endAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            "结束通话",
            stopPi
        ).build()
        val b = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_CALL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        b.setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(endAction)
        if (Build.VERSION.SDK_INT < 26) {
            @Suppress("DEPRECATION")
            b.setPriority(Notification.PRIORITY_LOW)
            @Suppress("DEPRECATION")
            b.setSound(null)
            @Suppress("DEPRECATION")
            b.setVibrate(null)
        }
        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return b.build()
    }

    /** 通话期间：通信模式 + 扬声器；结束后恢复。 */
    private fun setCallAudio(on: Boolean) {
        try {
            val am = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
            if (on) {
                savedAudioMode = am.mode
                @Suppress("DEPRECATION")
                savedSpeaker = am.isSpeakerphoneOn
                am.mode = android.media.AudioManager.MODE_IN_COMMUNICATION
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = true
            } else if (savedAudioMode >= 0) {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = savedSpeaker
                am.mode = savedAudioMode
                savedAudioMode = -1
            }
        } catch (e: Throwable) {
            Logx.add("设置通话音频失败: " + e.message)
        }
    }

    override fun onDestroy() {
        setCallAudio(false)
        callModeNow = 0
        ControlHandler.removeStateListener(stateListener)
        if (nativeMode) {
            try { NativeShare.stop("system", notifyService = false) } catch (_: Throwable) {}
        }
        session?.stop("服务被关闭")
        running = false
        currentRoom = ""
        startedByWake = false
        nativeMode = false
        try { wakeLock?.release() } catch (_: Throwable) {}
        wakeLock = null
        releaseScreenWake("服务销毁")
        super.onDestroy()
    }

    private fun acquireWake() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phoneshare:share")
            wl.acquire(6 * 60 * 60 * 1000L)
            wakeLock = wl
        } catch (_: Throwable) {
        }
    }

    private fun acquireScreenWake(why: String) {
        if (screenWakeLock?.isHeld != true) {
            try {
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                @Suppress("DEPRECATION")
                val wl = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "phoneshare:screen")
                wl.setReferenceCounted(false)
                wl.acquire(6 * 60 * 60 * 1000L)
                screenWakeLock = wl
                Logx.add("屏幕锁获取：$why")
            } catch (_: Throwable) {
            }
        }
        addKeepScreenOverlay(why)
    }

    private fun releaseScreenWake(why: String) {
        val wl = screenWakeLock
        screenWakeLock = null
        if (wl != null) {
            try {
                if (wl.isHeld) wl.release()
                Logx.add("屏幕锁释放：$why")
            } catch (_: Throwable) {
            }
        }
        removeKeepScreenOverlay(why)
    }

    private fun addKeepScreenOverlay(why: String) {
        if (keepScreenView != null) return
        try {
            if (!Settings.canDrawOverlays(this)) {
                Logx.add("无悬浮窗权限，无法跨应用保持亮屏")
                return
            }
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val v = View(this)
            v.setBackgroundColor(0)
            val lp = WindowManager.LayoutParams(
                1, 1,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                    or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT
            )
            lp.gravity = Gravity.TOP or Gravity.START
            lp.x = 0
            lp.y = 0
            lp.alpha = 0f
            wm.addView(v, lp)
            keepScreenView = v
            Logx.add("跨应用亮屏悬浮窗已加：$why")
        } catch (e: Throwable) {
            Logx.add("跨应用亮屏悬浮窗失败 " + e.javaClass.simpleName)
        }
    }

    private fun removeKeepScreenOverlay(why: String) {
        val v = keepScreenView ?: return
        keepScreenView = null
        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            wm.removeView(v)
            Logx.add("跨应用亮屏悬浮窗已移除：$why")
        } catch (_: Throwable) {
        }
    }

    private fun stopForegroundCompat() {
        @Suppress("DEPRECATION")
        stopForeground(true)
    }

    private fun buildNotification(granted: Boolean): Notification {
        // 远程语音/视频走独立渠道与独立构建，不进屏幕共享通知
        if (callModeNow != 0) return buildCallNotification()

        val stopIntent = Intent(this, ShareService::class.java).setAction(ACTION_STOP)
        val pi = PendingIntent.getService(this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val revokeIntent = Intent(this, ShareService::class.java).setAction(ACTION_REVOKE)
        val revokePi = PendingIntent.getService(this, 2, revokeIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val openIntent = Intent(this, ChatActivity::class.java)
        val openPi = PendingIntent.getActivity(this, 1, openIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), "停止共享", pi
        ).build()
        val code = try { NativeShare.pairCode } catch (_: Throwable) { "" }
        val title = when {
            granted -> "屏幕共享中 · 对方可控制"
            code.isNotEmpty() -> "屏幕共享中 · 配对码 $code"
            else -> "屏幕共享中"
        }
        val text = when {
            granted -> "点「撤销控制」可取消对方操作权限"
            code.isNotEmpty() -> "把配对码告诉对方以开启控制（勿截图发群）"
            else -> "正在共享屏幕画面"
        }
        val publicN = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentTitle("屏幕共享中")
            .setContentText("正在共享屏幕画面")
            .setContentIntent(openPi)
            .setOngoing(true)
            .build()
        val b = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentTitle(title)
            .setContentText(text)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicN)
            .setContentIntent(openPi)
            .setOngoing(true)
            .addAction(stopAction)
        if (granted) {
            val revokeAction = Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), "撤销控制", revokePi
            ).build()
            b.addAction(revokeAction)
        }
        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return b.build()
    }

    private fun startFgCam(): Boolean {
        // 通知渠道必须在 startForeground 之前就存在，否则系统会异步抛出
        // CannotPostForegroundServiceNotificationException（Bad notification for startForeground），
        // 应用直接崩溃，这里的 try/catch 接不到。原来只有 startFg()（屏幕共享）会建这个渠道。
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "屏幕共享", NotificationManager.IMPORTANCE_LOW)
                )
            }
        } catch (_: Throwable) {}
        val n = try { buildNotification(false) } catch (_: Throwable) {
            Notification.Builder(this, CHANNEL_ID).setContentTitle("摄像头共享").setSmallIcon(android.R.drawable.ic_menu_camera).build()
        }
        return try {
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTI_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
            } else {
                @Suppress("DEPRECATION")
                startForeground(NOTI_ID, n)
            }
            true
        } catch (e: Throwable) {
            Logx.add("ShareService startFgCam 失败: " + e.message)
            try {
                @Suppress("DEPRECATION")
                startForeground(NOTI_ID, n)
                true
            } catch (e2: Throwable) {
                Logx.add("ShareService startFgCam 全部失败: " + e2.message)
                false
            }
        }
    }

    private fun startFg(native: Boolean = false): Boolean {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                val ch = NotificationChannel(CHANNEL_ID, "屏幕共享", NotificationManager.IMPORTANCE_LOW)
                nm.createNotificationChannel(ch)
            }
        } catch (_: Throwable) {}
        val n = try { buildNotification(false) } catch (e: Throwable) {
            Logx.add("ShareService buildNotification 失败: " + e.message)
            return false
        }
        if (Build.VERSION.SDK_INT >= 29) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            if (native && Build.VERSION.SDK_INT >= 30) {
                val hasMic = try {
                    checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                } catch (_: Throwable) { false }
                if (hasMic) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
            }
            try {
                startForeground(NOTI_ID, n, type)
                return true
            } catch (e: SecurityException) {
                Logx.add("ShareService startForeground 带类型失败，退回仅 mediaProjection: " + e.message)
                try {
                    startForeground(NOTI_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                    return true
                } catch (e2: Throwable) {
                    Logx.add("ShareService startForeground 退回仍失败: " + e2.message)
                    try {
                        @Suppress("DEPRECATION")
                        startForeground(NOTI_ID, n)
                        return true
                    } catch (e3: Throwable) {
                        Logx.add("ShareService startForeground 全部失败: " + e3.message)
                        return false
                    }
                }
            } catch (e: Throwable) {
                Logx.add("ShareService startForeground 失败: " + e.message)
                try {
                    startForeground(NOTI_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                    return true
                } catch (_: Throwable) {
                    try {
                        @Suppress("DEPRECATION")
                        startForeground(NOTI_ID, n)
                        return true
                    } catch (e3: Throwable) {
                        Logx.add("ShareService startForeground 全部失败: " + e3.message)
                        return false
                    }
                }
            }
        } else {
            return try {
                startForeground(NOTI_ID, n)
                true
            } catch (e: Throwable) {
                Logx.add("ShareService startForeground 失败: " + e.message)
                false
            }
        }
    }


}
