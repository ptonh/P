package com.phoneshare.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 远程控制的“门卫”：校验配对码、账号票、授权、限速，再把手势交给 ControlService 执行。
 * 契约 C4 / C5（v1.2）：消息和函数名逐字对应，不要改。
 * 配对码 / 票 / nonce / token 不写进日志。
 */
object ControlHandler {
    private const val MAX_FAILS_SESSION = 3
    private const val MAX_FAILS_TOTAL = 9
    private const val IDLE_MS = 30 * 60 * 1000L
    private const val MAX_MSG_LEN = 200
    private const val NONCE_TTL_MS = 60_000L

    private val rnd = SecureRandom()
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()

    @Volatile
    private var appCtx: Context? = null

    /** 契约 C5：只传 "idle" 或 "granted"。 */
    @Volatile
    var onStateChange: ((String) -> Unit)? = null

    // 以下状态都在 lock 里读写
    private var code = ""
    private var granted = false
    private var attempts = 0
    private var totalFails = 0
    private var locked = false
    private var winStart = 0L
    private var winCount = 0
    private var lastNoAuthReply = 0L
    private var lastActivity = 0L
    private var nonce = ""
    private var nonceAt = 0L

    @Volatile
    private var replier: ((String) -> Unit)? = null

    /** 重复调用无害；ShareBridge / RtcSession 在 onMessage 前各调一次。 */
    @JvmStatic
    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
    }

    /** 每次从 prefs 读，不缓存。 */
    fun isControlAllowed(): Boolean {
        val c = appCtx ?: return false
        return c.getSharedPreferences(DeviceReg.PREFS, Context.MODE_PRIVATE)
            .getBoolean(DeviceReg.KEY_ALLOW_CONTROL, false)
    }

    /** 总开关被关掉时调用：立刻撤销授权。 */
    fun onControlSwitchOff() {
        if (revoke()) {
            Logx.add("控制：总开关已关，授权撤销")
            safeReply("rc:rev")
            notifyState("idle")
        }
    }

    private fun safeReply(msg: String) {
        val r = replier ?: return
        main.post {
            try { r(msg) } catch (_: Throwable) {}
        }
    }

    private val idleCheck = object : Runnable {
        override fun run() {
            val st = synchronized(lock) {
                if (!granted) 0
                else if (SystemClock.elapsedRealtime() - lastActivity >= IDLE_MS) 2
                else 1
            }
            when (st) {
                0 -> {
                }
                1 -> main.postDelayed(this, 30000L)
                else -> {
                    if (revoke()) {
                        Logx.add("控制：长时间没有操作，已自动撤销")
                        replier?.invoke("rc:rev")
                        notifyState("idle")
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ 契约 C5

    /** 新会话开始：生成 6 位配对码（只给界面显示），重置授权；若累计输错已到上限，本会话直接锁定。 */
    fun onSessionStart(): String {
        val c = String.format(Locale.ROOT, "%06d", rnd.nextInt(1000000))
        synchronized(lock) {
            code = c
            granted = false
            attempts = 0
            locked = totalFails >= MAX_FAILS_TOTAL
            winStart = 0L
            winCount = 0
            lastNoAuthReply = 0L
            nonce = ""
            nonceAt = 0L
        }
        return c
    }

    /** 会话结束：撤销授权，清掉配对码和回复函数。 */
    fun onSessionEnd() {
        val was = revoke()
        synchronized(lock) { code = "" }
        replier = null
        if (was) notifyState("idle")
    }

    fun serviceEnabled(): Boolean = ControlService.instance != null

    fun openSettings(activity: Activity) {
        activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    /** 包1只会转交以 "rc:" 开头的消息；会在 WebRTC 线程被调用。 */
    fun onMessage(msg: String, reply: (String) -> Unit) {
        if (!msg.startsWith("rc:")) return
        if (msg.length > MAX_MSG_LEN) return
        // 包装：所有回包走主线程，避免 WebRTC / 后台线程直接调
        val safe: (String) -> Unit = { m -> main.post { try { reply(m) } catch (_: Throwable) {} } }
        replier = safe
        val body = msg.substring(3)
        when {
            body.startsWith("auth:") -> handleAuth(body.substring(5).trim(), safe)
            body.startsWith("acct:") -> handleAcct(body.substring(5).trim(), safe)
            body == "begin" -> handleBegin(safe)
            body == "end" -> {
                // C4 v2：只表示对方暂时退出控制界面，不撤销授权
            }
            else -> handleCommand(body, safe)
        }
    }

    private fun handleBegin(reply: (String) -> Unit) {
        if (!isControlAllowed()) {
            reply("rc:deny:off")
            return
        }
        val g = synchronized(lock) { granted }
        if (g) {
            reply("rc:grant")
            return
        }
        val ctx = appCtx
        if (ctx == null) {
            reply("rc:deny:noauth")
            return
        }
        val ap = ctx.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
        val st = ctx.getSharedPreferences("bg_state", Context.MODE_PRIVATE)
        val chat = ap.getString("chat_url", "") ?: ""
        val name = st.getString("name", "") ?: ""
        val token = st.getString("token", "") ?: ""
        if (chat.isNotEmpty() && name.isNotEmpty() && token.isNotEmpty()) {
            val n = newNonce()
            synchronized(lock) {
                nonce = n
                nonceAt = SystemClock.elapsedRealtime()
            }
            reply("rc:nonce:$n")
        } else {
            reply("rc:deny:noauth")
        }
    }

    private fun newNonce(): String {
        val bytes = ByteArray(8)
        rnd.nextBytes(bytes)
        return bytes.joinToString("") { b -> "%02x".format(b) }
    }

    /**
     * rc:acct:<32位hex票>
     * 验票在后台线程；成功后在 synchronized 里再检查总开关/locked/service/granted。
     */
    private fun handleAcct(ticket: String, reply: (String) -> Unit) {
        if (!isControlAllowed()) {
            reply("rc:deny:off")
            return
        }
        if (ticket.length != 32 || ticket.any { it !in '0'..'9' && it !in 'a'..'f' }) {
            reply("rc:deny:acct")
            return
        }
        val pre = synchronized(lock) {
            when {
                locked -> "rc:deny:locked"
                !serviceEnabled() -> "rc:deny:noperm"
                granted -> "rc:grant"
                else -> null
            }
        }
        if (pre != null) {
            reply(pre)
            return
        }
        // 取并立刻作废 nonce（防重放）
        val usedNonce = synchronized(lock) {
            val now = SystemClock.elapsedRealtime()
            if (nonce.isEmpty() || now - nonceAt > NONCE_TTL_MS) {
                nonce = ""
                null
            } else {
                val n = nonce
                nonce = ""
                nonceAt = 0L
                n
            }
        }
        if (usedNonce == null) {
            reply("rc:deny:acct")
            return
        }
        val ctx = appCtx
        if (ctx == null) {
            reply("rc:deny:acct")
            return
        }
        Thread({
            val result = verifyTicket(ctx, ticket, usedNonce)
            // result: "ok" | "bad" | "net"
            when (result) {
                "ok" -> {
                    // 二次检查：总开关仍开、未锁定、无障碍仍开、尚未授权
                    // 总开关关 → off；已授权 → grant；其余不满足 → acct（不计入错误）
                    var deny: String? = null
                    var doGrant = false
                    synchronized(lock) {
                        when {
                            !isControlAllowed() -> deny = "rc:deny:off"
                            granted -> deny = "rc:grant"
                            locked || !serviceEnabled() -> deny = "rc:deny:acct"
                            else -> {
                                granted = true
                                totalFails = 0
                                lastActivity = SystemClock.elapsedRealtime()
                                doGrant = true
                            }
                        }
                    }
                    if (deny != null) {
                        reply(deny!!)
                    } else if (doGrant) {
                        main.removeCallbacks(idleCheck)
                        main.postDelayed(idleCheck, 30000L)
                        notifyState("granted")
                        Logx.add("控制：账号验证通过")
                        reply("rc:grant")
                    }
                }
                "bad" -> {
                    val r = synchronized(lock) {
                        attempts++
                        totalFails++
                        if (attempts >= MAX_FAILS_SESSION || totalFails >= MAX_FAILS_TOTAL) {
                            locked = true
                            "rc:deny:locked"
                        } else {
                            "rc:deny:acct"
                        }
                    }
                    reply(r)
                    Logx.add("控制：账号验证拒绝")
                }
                else -> {
                    // 网络错误：不计入次数
                    reply("rc:deny:acct")
                    Logx.add("控制：账号验证网络失败")
                }
            }
        }, "rc-verify").start()
    }

    /** @return "ok" | "bad" | "net"；不写票/nonce/token */
    private fun verifyTicket(ctx: Context, ticket: String, nonceVal: String): String {
        val ap = ctx.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
        val st = ctx.getSharedPreferences("bg_state", Context.MODE_PRIVATE)
        val chat = ap.getString("chat_url", "") ?: return "net"
        val name = st.getString("name", "") ?: return "net"
        val token = st.getString("token", "") ?: return "net"
        if (chat.isEmpty() || name.isEmpty() || token.isEmpty()) return "net"
        val u = Uri.parse(chat)
        val base = (u.scheme ?: "https") + "://" + (u.authority ?: return "net")
        val body = JSONObject().put("ticket", ticket).put("nonce", nonceVal).toString()
        var c: HttpURLConnection? = null
        return try {
            c = URL("$base/api/rc/verify").openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.connectTimeout = 5000
            c.readTimeout = 5000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            c.setRequestProperty("x-name", URLEncoder.encode(name, "UTF-8").replace("+", "%20"))
            c.setRequestProperty("x-token", token)
            c.setRequestProperty("x-grant", st.getString("grant", "") ?: "")
            c.setRequestProperty("x-lgrant", st.getString("lgrant", "") ?: "")
            OutputStreamWriter(c.outputStream, Charsets.UTF_8).use { it.write(body) }
            val code = c.responseCode
            if (code != 200) return "net"
            val text = BufferedReader(InputStreamReader(c.inputStream, Charsets.UTF_8)).readText()
            val jo = JSONObject(text)
            if (!jo.optBoolean("ok", false)) return "bad"
            val same = jo.optBoolean("same", false)
            val adm = jo.optInt("adm", 0)
            if (same || adm == 1) "ok" else "bad"
        } catch (_: Throwable) {
            "net"
        } finally {
            try { c?.disconnect() } catch (_: Throwable) {}
        }
    }

    // ------------------------------------------------------------------ v1.2 新增

    fun isGranted(): Boolean = synchronized(lock) { granted }

    fun isLocked(): Boolean = synchronized(lock) { locked || totalFails >= MAX_FAILS_TOTAL }

    /** 手机端撤销授权（界面按钮、通知栏按钮调用），并通知网页 rc:rev。 */
    fun revokeByUser() {
        if (revoke()) {
            Logx.add("控制：手机端撤销了授权")
            replier?.invoke("rc:rev")
            notifyState("idle")
        }
    }

    /** 手机端重置“累计输错”锁（界面按钮调用）。本会话也一并解锁、恢复 3 次机会。 */
    fun resetLock() {
        val g = synchronized(lock) {
            totalFails = 0
            attempts = 0
            locked = false
            granted
        }
        Logx.add("控制：已重置控制锁")
        notifyState(if (g) "granted" else "idle")
    }

    fun addStateListener(l: (String) -> Unit) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun removeStateListener(l: (String) -> Unit) {
        listeners.remove(l)
    }

    /** 无障碍服务被系统或用户关掉了（ControlService 调用，不属于契约）。 */
    fun onServiceLost() {
        if (revoke()) {
            Logx.add("控制：无障碍服务已关闭，授权被撤销")
            replier?.invoke("rc:rev")
            notifyState("idle")
        }
    }

    // ------------------------------------------------------------------ 内部

    private fun handleAuth(input: String, reply: (String) -> Unit) {
        if (!isControlAllowed()) {
            reply("rc:deny:off")
            return
        }
        val r = synchronized(lock) {
            when {
                locked -> Pair("rc:deny:locked", false)
                !serviceEnabled() -> Pair("rc:deny:noperm", false)
                granted -> Pair("rc:grant", false)
                code.isNotEmpty() && constEq(code, input) -> {
                    granted = true
                    totalFails = 0
                    lastActivity = SystemClock.elapsedRealtime()
                    Pair("rc:grant", true)
                }
                else -> {
                    attempts++
                    totalFails++
                    if (attempts >= MAX_FAILS_SESSION || totalFails >= MAX_FAILS_TOTAL) {
                        locked = true
                        Pair("rc:deny:locked", false)
                    } else {
                        Pair("rc:deny:wrongcode", false)
                    }
                }
            }
        }
        reply(r.first)
        if (r.second) {
            Logx.add("控制：配对码正确，已授权")
            main.removeCallbacks(idleCheck)
            main.postDelayed(idleCheck, 30000L)
            notifyState("granted")
        } else if (r.first != "rc:grant") {
            val reason = if (r.first.length > 8) r.first.substring(8) else r.first
            Logx.add("控制：授权被拒绝（$reason）")
        }
    }

    private fun handleCommand(body: String, reply: (String) -> Unit) {
        val now = SystemClock.elapsedRealtime()
        var allowed = false
        var needDeny = false
        synchronized(lock) {
            if (!granted) {
                if (now - lastNoAuthReply >= 1000L) {
                    lastNoAuthReply = now
                    needDeny = true
                }
            } else {
                if (now - winStart >= 1000L) {
                    winStart = now
                    winCount = 0
                }
                winCount++
                allowed = winCount <= 30
                if (allowed) lastActivity = now
            }
        }
        if (needDeny) {
            reply("rc:deny:noauth")
            return
        }
        if (!allowed) return

        val idx = body.indexOf(':')
        val cmd = if (idx < 0) body else body.substring(0, idx)
        val arg = if (idx < 0) "" else body.substring(idx + 1)

        val svc = ControlService.instance
        if (svc == null) {
            if (revoke()) notifyState("idle")
            reply("rc:rev")
            return
        }

        when (cmd) {
            "tap" -> {
                val v = nums(arg, 2) ?: return
                main.post { svc.tap(v[0], v[1]) }
            }
            "long" -> {
                val v = nums(arg, 2) ?: return
                main.post { svc.longPress(v[0], v[1]) }
            }
            "swipe" -> {
                val v = nums(arg, 5) ?: return
                val ms = v[4].toLong()
                main.post { svc.swipe(v[0], v[1], v[2], v[3], ms) }
            }
            "key" -> {
                val k = arg.trim()
                if (k == "back" || k == "home" || k == "recents" || k == "notifications") {
                    main.post { svc.globalKey(k) }
                }
            }
            else -> {
            }
        }
    }

    /** 撤销授权；返回之前是否处于授权状态。 */
    private fun revoke(): Boolean {
        val was = synchronized(lock) {
            val w = granted
            granted = false
            w
        }
        main.removeCallbacks(idleCheck)
        return was
    }

    private fun notifyState(s: String) {
        try {
            onStateChange?.invoke(s)
        } catch (e: Throwable) {
        }
        for (l in listeners) {
            try {
                l(s)
            } catch (e: Throwable) {
            }
        }
    }

    private fun constEq(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    /** 解析 "a,b,c" 为 n 个有限小数，不合法返回 null。 */
    private fun nums(s: String, n: Int): DoubleArray? {
        val parts = s.split(",")
        if (parts.size != n) return null
        val out = DoubleArray(n)
        for (i in 0 until n) {
            val d = parts[i].trim().toDoubleOrNull() ?: return null
            if (d.isNaN() || d.isInfinite()) return null
            out[i] = d
        }
        return out
    }
}
