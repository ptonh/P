package com.phoneshare.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = ctx.applicationContext

        if (ScheduleHelper.isOn(app)) {
            try {
                ScheduleHelper.scheduleNext(app)
                SchedLog.line(app, "开机重设闹钟")
            } catch (_: Throwable) {}
            try {
                val i = Intent(app, PollService::class.java)
                i.putExtra("scheduled", true)
                if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(i)
                else app.startService(i)
                SchedLog.line(app, "启动 原因=开机")
                try { PollDiag.add("[定时] 启动 原因=开机") } catch (_: Throwable) {}
            } catch (e: Throwable) {
                val msg = (e.message ?: "").take(80)
                SchedLog.line(app, "启动失败 ${e.javaClass.simpleName} $msg")
                try { PollDiag.add("[定时] 启动失败 ${e.javaClass.simpleName} $msg") } catch (_: Throwable) {}
            }
            return
        }

        // 定时未开启：尝试拉起常驻 PollService（不带 scheduled）
        try {
            val cfgUrl = app.getSharedPreferences("cfg", Context.MODE_PRIVATE).getString("url", "") ?: ""
            val videoUrl = app.getSharedPreferences("app_prefs", Context.MODE_PRIVATE).getString("video_url", "") ?: ""
            val chatUrl = app.getSharedPreferences("app_prefs", Context.MODE_PRIVATE).getString("chat_url", "") ?: ""
            if (cfgUrl.isEmpty() && videoUrl.isEmpty() && chatUrl.isEmpty()) {
                try { PollDiag.add("[开机] 跳过常驻启动：未配置网址") } catch (_: Throwable) {}
                return
            }
            val i = Intent(app, PollService::class.java)
            if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(i)
            else app.startService(i)
            try { PollDiag.add("[开机] 常驻启动") } catch (_: Throwable) {}
        } catch (e: Throwable) {
            val msg = (e.message ?: "").take(80)
            try { PollDiag.add("[开机] 常驻启动失败 ${e.javaClass.simpleName} $msg") } catch (_: Throwable) {}
        }
    }
}
