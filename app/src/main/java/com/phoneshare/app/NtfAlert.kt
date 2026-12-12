/*
 * 通用提醒：服务器想让手机弹一条通知或响铃，只需要在 /api/sync 响应里带 x-ntf 头，软件不用再改。
 *
 * 一、格式：x-ntf = Base64（URL 安全，去掉末尾 "="，UTF-8）编码的 JSON 数组，例如
 *   [{"i":"12.1733900000000","k":"ring","t":"没人回复","b":"你的定时消息超过 5 分钟没人回复","r":2,"ttl":120}]
 *   服务器编码：JSON → TextEncoder 得到 UTF-8 字节 → btoa → 把 + 换成 -、/ 换成 _、去掉 =。
 * 二、字段：
 *   i   唯一 id，字符串，只用字母数字和 . _ -，不超过 32 个字符。同一件事 id 必须永远不变，软件靠它只响一次。
 *   k   种类："ring"＝系统铃声循环响（和视频来电同一套）；"msg"＝普通通知，响一下。其他值整条忽略。
 *   t   标题，不超过 40 个字符。   b  内容，不超过 120 个字符。
 *   r   点通知后打开的聊天室编号，整数，可省略。
 *   ttl 仅 ring：响多少秒后自动停，默认 120，范围 10~300，可省略。
 * 三、限制：一次最多 3 条；整个头编码后不超过 3000 个字符；只能放文字和聊天室编号，不能放网址或要执行的内容。
 * 四、发送窗口：ring 建议带 15 分钟，msg 建议带 2 分钟；窗口内重复带不会重复响（软件按 i 去重，并保存在本地）。
 * 五、谁来响：页面在前台或还活着时由网页负责（调 HostBridge.notify(标题, 内容, "vcall") 和 callEnd()）；
 *     页面被冻住或锁屏时由软件的后台轮询负责。软件在后台响过的，回到前台会调页面的 ntfAck("i")，页面不要再响第二次。
 * 六、页面要提供：ntfAck("i")、openFromNtf({room: 数字})。
 * 七、不可用的情况：划掉 App、定时模式的空闲时段、「远程唤醒」开关关闭（软件不带设备标识，服务器不会发给它）。
 * 八、以后新增提醒：服务器多发一条上述 JSON 即可；需要新的种类（新声音、通知按钮、跳到别的页面）才需要改软件。
 * 九、旧的 x-ring 仍然有效，软件内部把它转成同样的一条 ring 提醒处理。
 */

package com.phoneshare.app

import android.content.Context
import android.util.Base64
import androidx.core.app.NotificationManagerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.LinkedHashSet

object NtfAlert {
    private const val PREFS = "bg_state"
    private const val RING_DONE = "ring_done"
    private const val RING_ACK = "ring_ack"
    private const val NTF_DONE = "ntf_done"
    private const val NTF_ACK = "ntf_ack"
    private val pageAliveLogged = LinkedHashSet<String>()

    fun onRing(ctx: Context, h: String?, visible: Boolean, pageAlive: Boolean) {
        if (h.isNullOrBlank()) return
        try {
            val parts = h.trim().split('.')
            if (parts.size != 4) {
                PollDiag.add("[通知] x-ring 格式不对")
                return
            }
            val p0 = parts[0].toLongOrNull()
            val p1 = parts[1].toIntOrNull()
            val p2 = parts[2].toLongOrNull()
            val mins = parts[3].toIntOrNull()
            if (p0 == null || p1 == null || p2 == null || mins == null || mins <= 0) {
                PollDiag.add("[通知] x-ring 格式不对")
                return
            }
            val key = "${parts[0]}.${parts[2]}"
            val body = if (mins % 60 == 0) {
                "你的定时消息超过 ${mins / 60} 小时没人回复"
            } else {
                "你的定时消息超过 ${mins} 分钟没人回复"
            }
            dispatch(
                ctx = ctx,
                id = "ring:$key",
                kind = "ring",
                title = "没人回复",
                body = body,
                room = p1,
                ttl = 120,
                visible = visible,
                pageAlive = pageAlive,
                doneKey = RING_DONE,
                ackKey = RING_ACK,
                ackValue = key,
                doneLimit = 20,
                source = "ring"
            )
        } catch (e: Throwable) {
            try { PollDiag.add("[通知] x-ring 异常 ${e.javaClass.simpleName}") } catch (_: Throwable) {}
        }
    }

    fun onNtf(ctx: Context, h: String?, visible: Boolean, pageAlive: Boolean) {
        if (h.isNullOrBlank()) return
        try {
            if (h.length > 3000) {
                PollDiag.add("[通知] x-ntf 过长")
                return
            }
            val raw = try {
                Base64.decode(h, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            } catch (_: Throwable) {
                try {
                    Base64.decode(h, Base64.DEFAULT)
                } catch (_: Throwable) {
                    PollDiag.add("[通知] x-ntf 解码失败")
                    return
                }
            }
            val text = try {
                String(raw, Charsets.UTF_8)
            } catch (_: Throwable) {
                PollDiag.add("[通知] x-ntf 解码失败")
                return
            }
            val arr = try {
                JSONArray(text)
            } catch (_: Throwable) {
                PollDiag.add("[通知] x-ntf JSON 无效")
                return
            }
            val n = minOf(arr.length(), 3)
            for (i in 0 until n) {
                val o = arr.optJSONObject(i) ?: continue
                val id = sanitizeId(o.optString("i", ""))
                val kind = o.optString("k", "")
                if (id.isEmpty() || (kind != "ring" && kind != "msg")) {
                    PollDiag.add("[通知] x-ntf 条目忽略")
                    continue
                }
                val title = sanitizeText(o.optString("t", ""), 40)
                val body = sanitizeText(o.optString("b", ""), 120)
                val room = o.optInt("r", 0)
                var ttl = o.optInt("ttl", 120)
                if (ttl < 10) ttl = 10
                if (ttl > 300) ttl = 300
                dispatch(
                    ctx = ctx,
                    id = id,
                    kind = kind,
                    title = title,
                    body = body,
                    room = room,
                    ttl = ttl,
                    visible = visible,
                    pageAlive = pageAlive,
                    doneKey = NTF_DONE,
                    ackKey = NTF_ACK,
                    ackValue = id,
                    doneLimit = 30,
                    source = "ntf"
                )
            }
        } catch (e: Throwable) {
            try { PollDiag.add("[通知] x-ntf 异常 ${e.javaClass.simpleName}") } catch (_: Throwable) {}
        }
    }

    private fun sanitizeId(s: String): String {
        if (s.length > 32) return ""
        for (ch in s) {
            if (!(ch.isLetterOrDigit() || ch == '.' || ch == '_' || ch == '-')) return ""
        }
        return s
    }

    private fun sanitizeText(s: String, max: Int): String {
        val sb = StringBuilder()
        for (ch in s) {
            if (ch.code >= 32) sb.append(ch)
        }
        val out = sb.toString()
        return if (out.length > max) out.substring(0, max) else out
    }

    private fun loadList(ctx: Context, key: String): MutableList<String> {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = p.getString(key, "") ?: ""
        if (raw.isEmpty()) return ArrayList()
        return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
    }

    private fun saveList(ctx: Context, key: String, list: List<String>, limit: Int) {
        val keep = if (list.size > limit) list.subList(list.size - limit, list.size) else list
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(key, keep.joinToString(",")).apply()
    }

    private fun dispatch(
        ctx: Context,
        id: String,
        kind: String,
        title: String,
        body: String,
        room: Int,
        ttl: Int,
        visible: Boolean,
        pageAlive: Boolean,
        doneKey: String,
        ackKey: String,
        ackValue: String,
        doneLimit: Int,
        source: String
    ) {
        val done = loadList(ctx, doneKey)
        if (done.contains(id) || (doneKey == RING_DONE && done.contains(ackValue))) {
            // ring done stores key without ring: prefix in some paths — also check ackValue for ring
            if (done.contains(id) || (source == "ring" && done.contains(ackValue))) return
        }
        // normalize: ring_done stores key (ackValue), ntf_done stores id
        val doneId = if (source == "ring") ackValue else id
        if (done.contains(doneId)) return

        if (visible) {
            done.add(doneId)
            saveList(ctx, doneKey, done, doneLimit)
            PollDiag.add("[通知] 前台，仅记录 id=$doneId")
            return
        }
        if (pageAlive) {
            synchronized(pageAliveLogged) {
                if (!pageAliveLogged.contains(doneId)) {
                    pageAliveLogged.add(doneId)
                    if (pageAliveLogged.size > 50) {
                        val it = pageAliveLogged.iterator()
                        it.next(); it.remove()
                    }
                    PollDiag.add("[通知] 页面还活着，交给页面 id=$doneId")
                }
            }
            return
        }
        try {
            if (!NotificationManagerCompat.from(ctx).areNotificationsEnabled()) {
                PollDiag.add("[通知] 通知权限未开 id=$doneId")
                return
            }
        } catch (_: Throwable) {}

        if (kind == "ring") {
            Notifier.showRing(ctx, title, body, room, ttl)
        } else if (kind == "msg") {
            Notifier.showNtfMsg(ctx, title, body, id, room)
        } else {
            return
        }
        done.add(doneId)
        saveList(ctx, doneKey, done, doneLimit)
        val ack = loadList(ctx, ackKey)
        if (!ack.contains(ackValue)) {
            ack.add(ackValue)
            saveList(ctx, ackKey, ack, doneLimit)
        }
        PollDiag.add("[通知] 后台提醒 来源=$source id=$doneId k=$kind room=$room")
    }
}
