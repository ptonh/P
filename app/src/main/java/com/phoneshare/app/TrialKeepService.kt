package com.phoneshare.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 试验1、试验2b 的前台保活。灭屏后靠 PARTIAL_WAKE_LOCK 让倒计时仍能触发。试完删除。
 */
class TrialKeepService : Service() {

    private val busy = AtomicBoolean(false)
    private var partial: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startFg()
        acquirePartial()
        when (intent?.action) {
            ACTION_PIN -> {
                if (!busy.compareAndSet(false, true)) {
                    TrialLog.line(this, "已有试验在跑，忽略")
                } else {
                    Thread({
                        try { runPin() } catch (e: Throwable) {
                            TrialLog.line(this, "试验1异常 " + e.javaClass.simpleName)
                        } finally {
                            TrialSecret.wipe()
                            busy.set(false)
                            releasePartial()
                            stopFg()
                        }
                    }, "trial-pin").start()
                }
            }
            ACTION_BG_CAPTURE -> {
                if (!busy.compareAndSet(false, true)) {
                    TrialLog.line(this, "已有试验在跑，忽略")
                } else {
                    Thread({
                        try { runBgCapture() } catch (e: Throwable) {
                            TrialLog.line(this, "试验2b异常 " + e.javaClass.simpleName)
                        } finally {
                            busy.set(false)
                            releasePartial()
                            stopFg()
                        }
                    }, "trial-bg").start()
                }
            }
            else -> {
                releasePartial()
                stopFg()
            }
        }
        return START_NOT_STICKY
    }

    private fun runPin() {
        val ctx = this
        TrialLog.line(ctx, "试验1开始 请现在按电源键锁屏")
        sleep(10_000)
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        @Suppress("DEPRECATION")
        val screen = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
            "phoneshare:trial-screen"
        )
        screen.setReferenceCounted(false)
        try {
            screen.acquire(10_000L)
        } catch (e: Throwable) {
            TrialLog.line(ctx, "亮屏锁获取失败 " + e.javaClass.simpleName)
        }
        val interactive = try { pm.isInteractive } catch (_: Throwable) { false }
        TrialLog.line(ctx, "亮屏 isInteractive=$interactive")
        sleep(1_500)
        val svc = ControlService.instance
        if (svc == null) {
            TrialLog.line(ctx, "无障碍未开启，试验1停止")
            releaseScreen(screen)
            return
        }
        val swiped = try { svc.swipeUp() } catch (_: Throwable) { false }
        TrialLog.line(ctx, "上滑派发=$swiped")
        sleep(1_000)
        svc.dumpWindows("锁屏-上滑后")
        val pin = TrialSecret.pin
        if (pin == null || pin.isEmpty()) {
            TrialLog.line(ctx, "内存里没有PIN，停止")
            releaseScreen(screen)
            return
        }
        val known = HashMap<Int, Pair<Float, Float>>()
        for (ch in pin) {
            if (ch !in '0'..'9') continue
            val d = ch - '0'
            val snap = findDigit(TrialLog.snaps, ch)
            if (snap != null) {
                val x = (snap.left + snap.right) / 2f
                val y = (snap.top + snap.bottom) / 2f
                known[d] = x to y
                val ok = svc.tapAt(x, y)
                TrialLog.line(ctx, "数字键节点已点 派发=$ok")
                if (!ok) {
                    TrialLog.line(ctx, "节点点击未被接受，停止")
                    releaseScreen(screen)
                    TrialSecret.wipe()
                    return
                }
            } else {
                TrialLog.line(ctx, "找不到数字键，尝试按坐标")
                val est = estimateDigit(known, d)
                if (est == null) {
                    TrialLog.line(ctx, "无法估算坐标，停止")
                    releaseScreen(screen)
                    TrialSecret.wipe()
                    return
                }
                val ok = svc.tapAt(est.first, est.second)
                TrialLog.line(ctx, "坐标点击 派发=$ok x=${est.first.toInt()} y=${est.second.toInt()}")
                if (!ok) {
                    TrialLog.line(ctx, "坐标点击未被接受，停止")
                    releaseScreen(screen)
                    TrialSecret.wipe()
                    return
                }
                known[d] = est
            }
            sleep(300)
        }
        val confirm = svc.clickByText("确认", "确定", "OK", "Enter", "完成", "enter")
        if (confirm) TrialLog.line(ctx, "确认键派发=true")
        else TrialLog.line(ctx, "没有确认键，跳过")
        sleep(2_000)
        val km = getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
        val locked = try { km.isKeyguardLocked } catch (_: Throwable) { true }
        TrialLog.line(ctx, "解锁结果 isKeyguardLocked=$locked 成功=${!locked}")
        TrialSecret.wipe()
        releaseScreen(screen)
    }

    private fun runBgCapture() {
        TrialLog.line(this, "试验2b 10秒内请按 Home 回到桌面")
        sleep(10_000)
        val i = Intent(this, TrialTransparentActivity::class.java)
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        i.putExtra("src", "bg")
        try {
            startActivity(i)
            TrialLog.line(this, "已请求拉起透明页。若随后没有「已启动」，就是系统拦截了后台界面。请手动贴 logcat 里带 BAL 的行。")
        } catch (e: Throwable) {
            TrialLog.line(this, "拉起透明页失败 " + e.javaClass.simpleName)
        }
    }

    private fun findDigit(snaps: List<TrialSnap>, ch: Char): TrialSnap? {
        val s = ch.toString()
        return snaps.firstOrNull {
            it.text.trim() == s || it.desc.trim() == s
        }
    }

    private fun colOf(d: Int): Int = if (d == 0) 1 else (d - 1) % 3

    private fun rowOf(d: Int): Int = if (d == 0) 3 else (d - 1) / 3

    private fun estimateDigit(known: Map<Int, Pair<Float, Float>>, digit: Int): Pair<Float, Float>? {
        if (known.isEmpty()) return null
        val keys = known.entries.toList()
        var stepX = 0f
        var stepY = 0f
        var nx = 0
        var ny = 0
        for (i in keys.indices) {
            for (j in i + 1 until keys.size) {
                val d1 = keys[i].key
                val d2 = keys[j].key
                val p1 = keys[i].value
                val p2 = keys[j].value
                val dc = colOf(d2) - colOf(d1)
                val dr = rowOf(d2) - rowOf(d1)
                if (dc != 0 && dr == 0) {
                    stepX += (p2.first - p1.first) / dc
                    nx++
                }
                if (dr != 0 && dc == 0) {
                    stepY += (p2.second - p1.second) / dr
                    ny++
                }
            }
        }
        if (nx == 0 || ny == 0) return null
        stepX /= nx
        stepY /= ny
        val base = keys[0]
        val x = base.value.first + (colOf(digit) - colOf(base.key)) * stepX
        val y = base.value.second + (rowOf(digit) - rowOf(base.key)) * stepY
        return x to y
    }

    private fun sleep(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) {}
    }

    @Suppress("DEPRECATION")
    private fun releaseScreen(screen: PowerManager.WakeLock) {
        try { if (screen.isHeld) screen.release() } catch (_: Throwable) {}
    }

    private fun acquirePartial() {
        if (partial?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phoneshare:trial-partial")
        wl.setReferenceCounted(false)
        try { wl.acquire(20 * 60 * 1000L) } catch (_: Throwable) {}
        partial = wl
    }

    private fun releasePartial() {
        try { if (partial?.isHeld == true) partial?.release() } catch (_: Throwable) {}
        partial = null
    }

    private fun startFg() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(CH, "试验保活", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
        val n = NotificationCompat.Builder(this, CH)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("试验中")
            .setContentText("锁屏或后台试验进行中")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NID, n)
        }
    }

    private fun stopFg() {
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Throwable) {}
        stopSelf()
    }

    companion object {
        const val ACTION_PIN = "com.phoneshare.app.trial.PIN"
        const val ACTION_BG_CAPTURE = "com.phoneshare.app.trial.BG_CAPTURE"
        private const val CH = "trial_keep"
        private const val NID = 7101

        fun startPin(ctx: Context) {
            val i = Intent(ctx, TrialKeepService::class.java).setAction(ACTION_PIN)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun startBgCapture(ctx: Context) {
            val i = Intent(ctx, TrialKeepService::class.java).setAction(ACTION_BG_CAPTURE)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun showTapNotification(ctx: Context) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26) {
                val ch = NotificationChannel(CH_HI, "试验通知", NotificationManager.IMPORTANCE_HIGH)
                ch.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                nm.createNotificationChannel(ch)
            }
            val i = Intent(ctx, TrialTransparentActivity::class.java)
            i.putExtra("src", "notif")
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val pi = PendingIntent.getActivity(
                ctx, 71, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(ctx, CH_HI)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("试验：点此发起录屏")
                .setContentText("点开通知后才会拉起录屏授权")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm.notify(7103, n)
            TrialLog.line(ctx, "高优先级通知已发出。点通知后应出现「已启动 src=notif」。")
        }

        private const val CH_HI = "trial_hi"
    }
}
