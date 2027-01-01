package com.phoneshare.app

import android.provider.Settings
import android.graphics.drawable.Icon
import android.app.PendingIntent
import android.app.NotificationManager
import android.app.NotificationChannel
import android.app.Notification
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 把手机带到「以指定房间开始共享 / 通话」：
 * 共享屏幕：解锁（如需）→ 拉起不可见的 WakeBridgeActivity → 系统录屏授权框（自动点掉）。
 * 语音 / 视频：不解锁（锁着也直接盖在锁屏上）→ 拉起 WakeBridgeActivity → 直接起 ShareService，全程不可见。
 * 单飞；PIN 10 分钟最多一次；绝不循环重试 PIN。
 */
object RemoteWake {
    private val flying = AtomicBoolean(false)
    @Volatile private var lastPinAt = 0L

    /**
     * @return true 已接手（后台线程会跑完）；false 单飞中被丢弃。
     */
    fun run(ctx: Context, room: String, reason: String, quality: Int = -1, pin: String? = null, mode: String = "", fps: Int = 30, facing: String = "front", res: Int = 0): Boolean {
        val app = ctx.applicationContext
        if (!DeviceReg.isWakeAllowed(app)) {
            RemoteLog.line(app, "远程唤醒开关未开")
            return false
        }
        if (mode.isNotEmpty() && !DeviceReg.isCallAllowed(app)) {
            RemoteLog.line(app, "远程语音/视频开关未开，忽略 mode=$mode")
            return false
        }
        if (!flying.compareAndSet(false, true)) {
            RemoteLog.line(app, "单飞中，忽略 reason=$reason")
            return false
        }
        Thread({
            try {
                doRun(app, room, reason, quality, pin, mode, fps, facing, res)
            } catch (e: Throwable) {
                RemoteLog.line(app, "异常 ${e.javaClass.simpleName}")
                report(app, -1, "异常")
            } finally {
                flying.set(false)
            }
        }, "remote-wake").start()
        return true
    }

    private fun doRun(ctx: Context, room: String, reason: String, quality: Int, pin: String?, mode: String, fps: Int, facing: String, res: Int) {
        val t0 = SystemClock.elapsedRealtime()
        RemoteLog.line(ctx, "开始 reason=$reason room=${room.take(8)}…")

        // 1 前置
        val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val locked = try { km.isKeyguardLocked } catch (_: Throwable) { false }
        // 共享屏幕要点录屏弹窗、锁着时还要靠无障碍输 PIN 解锁，必须有无障碍；
        // 语音 / 视频完全不需要控制权限：不点弹窗，锁着也不解锁（直接盖在锁屏上）
        if (!ControlHandler.serviceEnabled() && mode.isEmpty()) {
            report(ctx, 1, "无障碍未开启")
            notifyA11yOff(ctx, room)
            return
        }
        // 语音 / 视频锁着也能直接跑：不解锁，不需要已存 PIN，只是临时盖在锁屏上面
        if (locked && mode.isEmpty() && !PinStore.has(ctx) && pin.isNullOrEmpty()) {
            report(ctx, 1, "锁着但未设置PIN"); return
        }

        // 2/3 解锁（10 分钟限制只计「输了没解开」）；语音 / 视频跳过，保持锁着
        if (locked && mode.isEmpty()) {
            val now = System.currentTimeMillis()
            if (lastPinAt > 0 && now - lastPinAt < 10 * 60 * 1000L) {
                report(ctx, 3, "10分钟内输错过PIN"); return
            }
            if (!unlock(ctx, km, pin)) {
                report(ctx, 3, "解锁失败"); return
            }
            lastPinAt = 0L // 成功则清零
            RemoteLog.line(ctx, "解锁成功 耗时=${SystemClock.elapsedRealtime() - t0}ms")
        } else if (locked) {
            RemoteLog.line(ctx, "锁着：语音/视频将直接盖在锁屏上运行，不解锁")
        } else {
            RemoteLog.line(ctx, "已解锁，跳过PIN")
        }

        // 4 拉起不可见的 WakeBridgeActivity（不显示聊天室应用自己的界面）
        try {
            val i = Intent(ctx, WakeBridgeActivity::class.java)
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            i.putExtra("wake_room", room)
            i.putExtra("auto", true)
            if (mode.isNotEmpty()) {
                i.putExtra("wake_mode", mode)
                i.putExtra("wake_fps", fps)
                i.putExtra("wake_facing", facing)
                if (res > 0) i.putExtra("wake_res", res)
            }
            if (quality in 0..2) i.putExtra("wake_q", quality)
            ctx.startActivity(i)
            RemoteLog.line(ctx, "已拉起 WakeBridgeActivity")
        } catch (e: Throwable) {
            report(ctx, 4, "拉起失败 ${e.javaClass.simpleName}"); return
        }

        // 语音 / 视频：不需要录屏授权，跳过点弹窗，只等 ShareService 的通话起来
        if (mode.isNotEmpty()) {
            val dc = SystemClock.elapsedRealtime() + 15_000L
            while (SystemClock.elapsedRealtime() < dc) {
                if (ShareService.running && ShareService.currentRoom.equals(room, ignoreCase = true)) {
                    report(ctx, 6, "成功(通话) 耗时=${SystemClock.elapsedRealtime() - t0}ms")
                    return
                }
                sleep(400)
            }
            report(ctx, 6, "通话没起来：" + ShareService.callRefusal.ifEmpty { "等了 15 秒仍未启动" })
            return
        }

        // 5 点录屏框 button1（最多 8 秒）
        val deadline = SystemClock.elapsedRealtime() + 8_000L
        var clicked = false
        var seenDialog = ""
        while (SystemClock.elapsedRealtime() < deadline) {
            val svc = ControlService.instance
            if (svc != null) {
                svc.dumpWindows("remote-cap", writeIfUnchanged = true)
                val hasDialog = TrialLog.snaps.any {
                    it.pkg == "com.android.systemui" && it.id.contains("screen_share_permission_dialog")
                }
                if (hasDialog) {
                    // 点之前：记录弹窗相关节点文字
                    RemoteLog.line(ctx, "弹窗节点 " + dialogNodeSummary())
                    val ok = svc.clickByIdSystemUi("button1")
                    RemoteLog.line(ctx, "点button1=$ok")
                    if (ok) {
                        clicked = true
                        // 点之后 2 秒再看弹窗是否还在
                        sleep(2_000)
                        svc.dumpWindows("remote-cap-after", writeIfUnchanged = true)
                        val still = TrialLog.snaps.any {
                            it.pkg == "com.android.systemui" && it.id.contains("screen_share_permission_dialog")
                        }
                        if (still) {
                            RemoteLog.line(ctx, "点后弹窗仍在 " + dialogNodeSummary())
                        } else {
                            RemoteLog.line(ctx, "点后弹窗已消失")
                        }
                        break
                    }
                }
                if (!hasDialog) {
                    // 旧系统没有上面那个标识
                    if (svc.clickLegacyProjectionDialog()) {
                        RemoteLog.line(ctx, "点旧版录屏框=true")
                        clicked = true
                        sleep(2_000)
                        break
                    }
                    val sum = svc.confirmDialogSummary()
                    if (sum.isNotEmpty()) seenDialog = sum
                }
            }
            sleep(400)
        }
        if (!clicked) {
            // 也可能用户/系统已授权、直接进了服务
            if (ShareService.running && ShareService.currentRoom.equals(room, ignoreCase = true)) {
                report(ctx, 6, "成功(已在共享)")
                return
            }
            if (seenDialog.isNotEmpty()) RemoteLog.line(ctx, "未认出的弹窗 $seenDialog")
            report(ctx, 5, "录屏框未出现或未点到"); return
        }

        // 6 等 ShareService
        val d2 = SystemClock.elapsedRealtime() + 15_000L
        while (SystemClock.elapsedRealtime() < d2) {
            if (ShareService.running && ShareService.currentRoom.equals(room, ignoreCase = true)) {
                report(ctx, 6, "成功 耗时=${SystemClock.elapsedRealtime() - t0}ms")
                return
            }
            sleep(400)
        }
        if (ShareService.running) {
            report(ctx, 6, "共享已起但房间可能不同")
        } else {
            report(ctx, 6, "ShareService未启动 fg=" + foregroundPkg(ctx))
        }
    }

    /** 从最近一次 dump 的 snaps 汇总 button1/button2/标题文字。 */
    private fun dialogNodeSummary(): String {
        val parts = ArrayList<String>()
        for (s in TrialLog.snaps) {
            if (s.pkg != "com.android.systemui") continue
            val id = s.id
            val interesting = id.contains("button1") || id.contains("button2") ||
                id.contains("title") || id.contains("screen_share") ||
                s.text.isNotEmpty() && s.clickable
            if (!interesting) continue
            val label = when {
                id.contains("button1") -> "button1"
                id.contains("button2") -> "button2"
                id.contains("title") -> "title"
                else -> id.substringAfterLast('/').ifEmpty { "node" }
            }
            val txt = s.text.ifEmpty { s.desc }.ifEmpty { "?" }
            parts.add("$label=\"$txt\"")
        }
        return if (parts.isEmpty()) "(无文字节点)" else parts.distinct().take(8).joinToString(" ")
    }

    /** 用无障碍当前窗口包名；getRunningTasks 在 Android 5+ 只能看到本应用。 */
    private fun foregroundPkg(@Suppress("UNUSED_PARAMETER") ctx: Context): String {
        return try {
            val pkg = ControlService.instance?.rootInActiveWindow?.packageName?.toString()
            if (pkg.isNullOrBlank()) "未知" else pkg
        } catch (_: Throwable) {
            "未知"
        }
    }


    private fun notifyA11yOff(ctx: Context, room: String) {
        if (isDoneA11y(ctx, room)) return
        markDoneA11y(ctx, room)
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26) {
                val ch = NotificationChannel("share_alert", "屏幕共享提醒", NotificationManager.IMPORTANCE_HIGH)
                nm.createNotificationChannel(ch)
            }
            val open = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            val pi = PendingIntent.getActivity(
                ctx, 9001, open,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val b = if (Build.VERSION.SDK_INT >= 26) {
                Notification.Builder(ctx, "share_alert")
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(ctx)
            }
            b.setSmallIcon(Icon.createWithResource(ctx, android.R.drawable.ic_dialog_alert))
                .setContentTitle("远程控制")
                .setContentText("远程控制已被唤醒，但无障碍服务已关闭。点此重新开启")
                .setContentIntent(pi)
                .setAutoCancel(true)
            nm.notify(9001, b.build())
            RemoteLog.line(ctx, "已通知：无障碍未开启")
        } catch (e: Throwable) {
            RemoteLog.line(ctx, "无障碍通知失败 " + e.javaClass.simpleName)
        }
    }

    private fun isDoneA11y(ctx: Context, room: String): Boolean {
        val s = ctx.getSharedPreferences("wake_a11y", Context.MODE_PRIVATE).getString("rooms", "") ?: ""
        return s.split(',').any { it.equals(room, ignoreCase = true) }
    }

    private fun markDoneA11y(ctx: Context, room: String) {
        val p = ctx.getSharedPreferences("wake_a11y", Context.MODE_PRIVATE)
        val list = (p.getString("rooms", "") ?: "").split(',').filter { it.isNotEmpty() }.toMutableList()
        list.removeAll { it.equals(room, ignoreCase = true) }
        list.add(room)
        while (list.size > 8) list.removeAt(0)
        p.edit().putString("rooms", list.joinToString(",")).apply()
    }

    private fun unlock(ctx: Context, km: KeyguardManager, receivedPin: String?): Boolean {
        var usedReceived = false
        val pin: CharArray = run {
            val rp = receivedPin
            if (rp != null && rp.length == 6 && rp.all { it in '0'..'9' }) {
                usedReceived = true
                rp.toCharArray()
            } else {
                PinStore.load(ctx) ?: run {
                    RemoteLog.line(ctx, "读不到PIN")
                    return false
                }
            }
        }
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "phoneshare:remote-wake"
            )
            wl.setReferenceCounted(false)
            try { wl.acquire(20_000L) } catch (_: Throwable) {}
            RemoteLog.line(ctx, "亮屏 isInteractive=${try { pm.isInteractive } catch (_: Throwable) { false }}")
            sleep(800)
            val svc = ControlService.instance ?: run {
                RemoteLog.line(ctx, "无障碍实例空")
                try { if (wl.isHeld) wl.release() } catch (_: Throwable) {}
                return false
            }
            val swiped = try { svc.swipeUp() } catch (_: Throwable) { false }
            RemoteLog.line(ctx, "上滑=$swiped")
            if (!svc.waitPinPadStable(6_000L)) {
                RemoteLog.line(ctx, "键盘没稳定")
                try { if (wl.isHeld) wl.release() } catch (_: Throwable) {}
                return false
            }
            RemoteLog.line(ctx, "键盘已稳定，开始输码")
            var pressed = 0
            for (ch in pin) {
                if (ch !in '0'..'9') continue
                val ok = try { svc.clickPinDigit(ch) } catch (_: Throwable) { false }
                if (!ok) {
                    RemoteLog.line(ctx, "数字键失败")
                    try { if (wl.isHeld) wl.release() } catch (_: Throwable) {}
                    // 至少点过一位才记输错限制
                    if (pressed > 0) lastPinAt = System.currentTimeMillis()
                    return false
                }
                pressed++
                sleep(300)
            }
            sleep(2_000)
            val still = try { km.isKeyguardLocked } catch (_: Throwable) { true }
            try { if (wl.isHeld) wl.release() } catch (_: Throwable) {}
            if (still && pressed > 0) {
                // 输了但没解开
                lastPinAt = System.currentTimeMillis()
            }
            if (!still) {
                lastPinAt = 0L
                if (usedReceived) {
                    try {
                        if (PinStore.save(ctx, String(pin))) {
                            Logx.add("PIN 已保存（不写内容）")
                        }
                    } catch (_: Throwable) {}
                }
            }
            return !still
        } finally {
            pin.fill('\u0000')
        }
    }

    private fun report(ctx: Context, step: Int, msg: String) {
        RemoteLog.line(ctx, "结束 step=$step $msg")
    }

    private fun sleep(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) {}
    }
}
