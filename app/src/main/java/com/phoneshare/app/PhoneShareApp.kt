package com.phoneshare.app

import android.app.Application

/** 应用入口：尽早打开日志落盘，并把所有通知渠道一次建好（不用等到第一次用到某个功能）。 */
class PhoneShareApp : Application() {
    override fun onCreate() {
        super.onCreate()
        try { CrashLog.init(this) } catch (_: Throwable) {}
        try { Notifier.init(this) } catch (_: Throwable) {}              // 聊天消息、来电
        try { PollService.ensureKeepChannel(this) } catch (_: Throwable) {} // 后台保持连接
        try { ShareService.ensureChannels(this) } catch (_: Throwable) {}  // 屏幕共享、共享提醒、远程语音视频
        try { LanService.ensureChannel(this) } catch (_: Throwable) {}     // 局域网传输
    }
}
