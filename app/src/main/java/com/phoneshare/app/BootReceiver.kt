package com.phoneshare.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!ScheduleHelper.isOn(ctx)) return
        try {
            ScheduleHelper.scheduleNext(ctx)
            SchedLog.line(ctx, "开机重设闹钟")
        } catch (_: Throwable) {}
        try {
            val i = Intent(ctx, PollService::class.java)
            i.putExtra("scheduled", true)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i)
            else ctx.startService(i)
            SchedLog.line(ctx, "启动 原因=开机")
            try { PollDiag.add("[定时] 启动 原因=开机") } catch (_: Throwable) {}
        } catch (e: Throwable) {
            val msg = (e.message ?: "").take(80)
            SchedLog.line(ctx, "启动失败 ${e.javaClass.simpleName} $msg")
            try { PollDiag.add("[定时] 启动失败 ${e.javaClass.simpleName} $msg") } catch (_: Throwable) {}
            // 不重试，依赖已排好的下一次闹钟
        }
    }
}
