package com.phoneshare.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager

/**
 * 远程唤醒的“不跳转”入口：不显示聊天室应用自己的任何界面（没有网址栏、没有清晰度下拉框）。
 *
 * - 共享屏幕 / 唤醒并控制：这里只负责弹出系统录屏授权框并处理结果，授权后立刻启动 ShareService 并关闭自己。
 *   系统的录屏授权框是安卓强制要求的，做不到隐藏；授权完成后由 ControlHandler 的无障碍自动点掉（和以前一样）。
 * - 语音 / 视频：没有系统授权框，整个过程完全不可见。锁屏时不解锁，只是临时盖在锁屏上面
 *   （setShowWhenLocked，不加 FLAG_DISMISS_KEYGUARD），用完立刻 finish，锁屏本身的内容不会被看到、也不会被操作。
 *
 * 清单里这个 Activity 用全透明主题、不进最近任务、不留历史记录。
 */
class WakeBridgeActivity : Activity() {

    companion object {
        @Volatile var lastCreateAt: Long = 0L
    }

    private val REQ_CAPTURE = 2001
    private val qualityShort = listOf(720, 1080, 0)
    private val qualityKbps = listOf(2500, 5000, 30000)

    private var pendingBase = ""
    private var pendingAuth = ""
    private var pendingRoom = ""
    private var mode = ""
    private var fps = 30
    private var facing = "front"
    private var res = 0
    private var quality = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        lastCreateAt = System.currentTimeMillis()
        super.onCreate(savedInstanceState)
        overridePendingTransition(0, 0)

        // 锁屏时也要能显示（不解锁、不强制亮屏；已经亮着就维持现状）
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        }

        val room = intent.getStringExtra("wake_room") ?: ""
        mode = when (intent.getStringExtra("wake_mode")) {
            "a" -> "a"
            "v" -> "v"
            else -> ""
        }
        RemoteLog.line(this, "WakeBridge: onCreate mode=$mode")
        val wq = intent.getIntExtra("wake_q", -1)
        quality = if (wq in 0..2) wq else -1
        val wfps = intent.getIntExtra("wake_fps", 30)
        fps = if (wfps == 30 || wfps == 45 || wfps == 60) wfps else 30
        facing = if (intent.getStringExtra("wake_facing") == "back") "back" else "front"
        val wres = intent.getIntExtra("wake_res", 0)
        res = if (wres == 480 || wres == 720 || wres == 1080) wres else 0

        if (room.isEmpty()) {
            RemoteLog.line(this, "WakeBridge: 缺房间号")
            finishNow(); return
        }

        val prefs = getSharedPreferences("cfg", Context.MODE_PRIVATE)
        var url = prefs.getString("url", "") ?: ""
        if (url.isEmpty()) {
            val ap = getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            url = ap.getString("video_url", "") ?: ""
        }
        if (url.isEmpty()) {
            RemoteLog.line(this, "WakeBridge: 没有存过网页地址")
            finishNow(); return
        }
        val raw = url.trim()
        val uri = Uri.parse(if (raw.startsWith("http")) raw else "https://$raw")
        val host = uri.authority
        if (host.isNullOrEmpty()) {
            RemoteLog.line(this, "WakeBridge: 网页地址不对")
            finishNow(); return
        }
        pendingBase = (uri.scheme ?: "https") + "://" + host
        val authFromUrl = uri.getQueryParameter("auth")
        pendingAuth = if (!authFromUrl.isNullOrEmpty()) authFromUrl else (prefs.getString("auth", "") ?: "")
        pendingRoom = room

        if (ShareService.running) {
            if (ShareService.currentRoom.equals(room, ignoreCase = true)) {
                RemoteLog.line(this, "WakeBridge: 已在同一房间，忽略")
                finishNow(); return
            }
            // 换房间 / 换模式：先停掉旧的，稍等再开始新的
            startService(Intent(this, ShareService::class.java).setAction(ShareService.ACTION_STOP))
            window.decorView.postDelayed({ startWhatever() }, 500)
            return
        }
        startWhatever()
    }

    private fun startWhatever() {
        if (mode.isEmpty()) startShare() else startCall()
    }

    // ---------- 共享屏幕 / 唤醒并控制：仍需系统录屏授权框（做不到隐藏） ----------

    private fun startShare() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            RemoteLog.line(this, "WakeBridge: 缺通知权限，无法静默唤醒共享（请先在应用里授权一次）")
            finishNow(); return
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val captureIntent: Intent = if (Build.VERSION.SDK_INT >= 34) {
            mpm.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        @Suppress("DEPRECATION")
        startActivityForResult(captureIntent, REQ_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            RemoteLog.line(this, "WakeBridge: 已取消屏幕共享授权")
            finishNow(); return
        }
        val q = if (quality in 0..2) quality else 0
        val svc = Intent(this, ShareService::class.java)
            .setAction(ShareService.ACTION_START)
            .putExtra("data", data)
            .putExtra("base", pendingBase)
            .putExtra("auth", pendingAuth)
            .putExtra("room", pendingRoom)
            .putExtra("short", qualityShort[q])
            .putExtra("kbps", qualityKbps[q])
            .putExtra("wake", true)
        RemoteLog.line(this, "WakeBridge: 开始共享 room=${pendingRoom.take(8)}… 清晰度=$q")
        startForegroundService(svc)
        finishNow()
    }

    // ---------- 语音 / 视频：没有系统授权框，全程不可见 ----------

    private fun startCall() {
        val video = mode == "v"
        val missing = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) missing.add("麦克风")
        if (video && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) missing.add("摄像头")
        if (missing.isNotEmpty()) {
            RemoteLog.line(this, "WakeBridge: 通话缺权限 " + missing.joinToString("、") + "，请先在应用里打开「允许被远程语音 / 视频通话」并授权")
            finishNow(); return
        }
        val q = if (quality in 0..2) quality else 0
        val svc = Intent(this, ShareService::class.java)
            .setAction(ShareService.ACTION_CALL)
            .putExtra("base", pendingBase)
            .putExtra("auth", pendingAuth)
            .putExtra("room", pendingRoom)
            .putExtra("short", qualityShort[q])
            .putExtra("kbps", qualityKbps[q])
            .putExtra("video", video)
            .putExtra("fps", fps)
            .putExtra("facing", facing)
            .putExtra("vres", res)
        RemoteLog.line(this, "WakeBridge: 开始" + (if (video) "视频" else "语音") + " room=${pendingRoom.take(8)}…")
        startForegroundService(svc)
        finishNow()
    }

    private fun finishNow() {
        finish()
        overridePendingTransition(0, 0)
    }
}
