package com.phoneshare.app

import android.content.Context

/**
 * 解析 x-wake 响应头并触发 RemoteWake。
 * 格式：room(32hex).seconds.dev[.quality[.mode.cp]]
 * quality 可选，只认 0/1/2；缺失、"-" 或非法当作未指定。
 * mode 可选：a = 远程语音，v = 远程视频；没有就是共享屏幕（和以前一样）。
 * cp 只在有 mode 时才有，格式「facing+fps[+r分辨率]」，例如 "f30"（前置 30 帧）、"b60r1080"（后置 60 帧 1080p）。
 * pin 可选：端到端解密后的 6 位 PIN（仅本次解锁用）。
 */
object WakeHandler {
    private const val PREFS = "wake_done"
    private const val KEY = "rooms"
    private const val MAX = 8

    @JvmStatic
    @JvmOverloads
    fun onHeader(ctx: Context, value: String?, pin: String? = null) {
        if (value.isNullOrBlank()) return
        val raw = value.trim()
        val parts = raw.split('.')
        if (parts.size < 3 || parts.size > 6) {
            RemoteLog.line(ctx, "x-wake 格式不对")
            return
        }
        val room = parts[0]
        if (room.length != 32 || room.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) {
            RemoteLog.line(ctx, "x-wake 房间名无效")
            return
        }
        val remain = parts[1].toLongOrNull() ?: run {
            RemoteLog.line(ctx, "x-wake 剩余秒数无效")
            return
        }
        if (remain <= 0) return
        val dev = parts[2]
        val mine = DeviceId.get(ctx)
        if (dev.isNotEmpty() && !dev.equals(mine, ignoreCase = true)) {
            RemoteLog.line(ctx, "x-wake 非本机设备，忽略")
            return
        }
        var q = -1
        if (parts.size >= 4) {
            val seg = parts[3].trim()
            if (seg == "0" || seg == "1" || seg == "2") q = seg.toInt()
        }
        var mode = ""
        if (parts.size >= 5) {
            val m = parts[4].trim()
            if (m == "a" || m == "v") mode = m
        }
        var fps = 30
        var facing = "front"
        var res = 0 // 视频分辨率（短边）：480 / 720 / 1080；0 = 没指定（老控制页），沿用清晰度档
        if (mode.isNotEmpty() && parts.size == 6) {
            val cp = parts[5].trim()
            if (cp.length >= 2) {
                val fc = cp[0]
                if (fc == 'b') facing = "back"
                // 格式：朝向 + 帧率 [+ "r" + 分辨率]，例如 f30、b60r1080
                val rest = cp.substring(1)
                val ri = rest.indexOf('r')
                val n = (if (ri >= 0) rest.substring(0, ri) else rest).toIntOrNull()
                if (n == 30 || n == 45 || n == 60) fps = n
                if (ri >= 0) {
                    val r = rest.substring(ri + 1).toIntOrNull()
                    if (mode == "v" && (r == 480 || r == 720 || r == 1080)) res = r
                }
            }
        }
        if (isDone(ctx, room)) return
        val accepted = RemoteWake.run(ctx, room, "x-wake", q, pin, mode, fps, facing, res)
        if (accepted) {
            markDone(ctx, room)
            val t = System.currentTimeMillis()
            RemoteLog.line(ctx, "x-wake 接受 room=${room.take(8)}… remain=${remain}s q=$q mode=${if (mode.isEmpty()) "共享" else mode} t=$t")
            Logx.add("PollService 读到有效 x-wake 的时间 t=$t")
        } else {
            if (!pin.isNullOrEmpty()) {
                Logx.add("单飞中，PIN 已丢弃，请重新发起")
            }
            RemoteLog.line(ctx, "单飞中，本次未记录，下次轮询再试")
        }
    }

    private fun isDone(ctx: Context, room: String): Boolean {
        val list = load(ctx)
        return list.any { it.equals(room, ignoreCase = true) }
    }

    private fun markDone(ctx: Context, room: String) {
        val list = load(ctx).filter { !it.equals(room, ignoreCase = true) }.toMutableList()
        list.add(room)
        while (list.size > MAX) list.removeAt(0)
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, list.joinToString(","))
            .apply()
    }

    private fun load(ctx: Context): MutableList<String> {
        val s = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "") ?: ""
        if (s.isEmpty()) return mutableListOf()
        return s.split(',').filter { it.isNotEmpty() }.toMutableList()
    }
}
