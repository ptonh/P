package com.phoneshare.app

import android.app.Application

/** 应用入口：只负责尽早打开日志落盘（崩溃前后的日志都留在文件里）。 */
class PhoneShareApp : Application() {
    override fun onCreate() {
        super.onCreate()
        try { CrashLog.init(this) } catch (_: Throwable) {}
    }
}
