package com.phoneshare.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        try {
            ScheduleHelper.scheduleNext(ctx) // 先排下次
        } catch (_: Throwable) {}
        try {
            val i = Intent(ctx, PollService::class.java)
            i.putExtra("scheduled", true)
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
            SchedLog.line(ctx, "启动 原因=闹钟")
            try { PollDiag.add("[定时] 启动 原因=闹钟") } catch (_: Throwable) {}
        } catch (e: Throwable) {
            SchedLog.line(ctx, "启动失败 ${e.javaClass.simpleName}")
            try { PollDiag.add("[定时] 启动失败 ${e.javaClass.simpleName}") } catch (_: Throwable) {}
        }
    }
}
