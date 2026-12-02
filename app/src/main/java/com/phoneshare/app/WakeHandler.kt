package com.phoneshare.app

import android.content.Context

/**
 * 解析 x-wake 响应头并触发 RemoteWake。
 * 格式："<房间名>.<剩余秒数>[.<设备ID>]"，房间名 32 位十六进制、不含点。
 */
object WakeHandler {
    private const val PREFS = "wake_done"
    private const val KEY = "rooms"
    private const val MAX = 8

    @JvmStatic
    fun onHeader(ctx: Context, value: String?) {
        if (value.isNullOrBlank()) return
        val parts = value.trim().split('.')
        if (parts.size < 2 || parts.size > 3) {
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
        if (parts.size == 3) {
            val dev = parts[2]
            val mine = DeviceId.get(ctx)
            if (dev.isNotEmpty() && !dev.equals(mine, ignoreCase = true)) {
                RemoteLog.line(ctx, "x-wake 非本机设备，忽略")
                return
            }
        }
        if (isDone(ctx, room)) {
            return
        }
        // 仅在 RemoteWake 真正接手后再 markDone，避免单飞丢弃导致永远不再试
        val accepted = RemoteWake.run(ctx, room, "x-wake")
        if (accepted) {
            markDone(ctx, room)
            val t = System.currentTimeMillis()
            RemoteLog.line(ctx, "x-wake 接受 room=${room.take(8)}… remain=${remain}s t=$t")
            Logx.add("PollService 读到有效 x-wake 的时间 t=$t")
        } else {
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
