package com.phoneshare.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 无障碍服务：执行点击、长按、滑动和系统按键。
 * 需要用户在系统“无障碍”设置里手动开启（安卓 13+ 通过浏览器安装的应用还要先“允许受限制的设置”）。
 * 只由 ControlHandler 在授权通过后调用。
 */
class ControlService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: ControlService? = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Logx.add("无障碍服务已开启")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        ControlHandler.onServiceLost()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        ControlHandler.onServiceLost()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 手势（x、y 为 0～1，相对整屏）

    fun tap(x: Double, y: Double) {
        stroke(x, y, x, y, 50L, false)
    }

    fun longPress(x: Double, y: Double) {
        stroke(x, y, x, y, 600L, false)
    }

    fun swipe(x1: Double, y1: Double, x2: Double, y2: Double, ms: Long) {
        stroke(x1, y1, x2, y2, ms.coerceIn(50L, 2000L), true)
    }

    fun globalKey(name: String) {
        val action = when (name) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            else -> return
        }
        performGlobalAction(action)
    }

    private fun stroke(x1: Double, y1: Double, x2: Double, y2: Double, durationMs: Long, isSwipe: Boolean) {
        try {
            val size = screenSize()
            val w = size.first
            val h = size.second
            val px1 = (x1.coerceIn(0.0, 1.0) * (w - 1)).toFloat()
            val py1 = (y1.coerceIn(0.0, 1.0) * (h - 1)).toFloat()
            val px2 = (x2.coerceIn(0.0, 1.0) * (w - 1)).toFloat()
            val py2 = (y2.coerceIn(0.0, 1.0) * (h - 1)).toFloat()
            val path = Path()
            path.moveTo(px1, py1)
            if (isSwipe) {
                // 起点终点相同的“滑动”挪 1 像素，避免系统把它当成无效路径
                if (px1 == px2 && py1 == py2) {
                    // 偏移 1 像素；在右边缘时往左偏，避免终点超出屏幕
                    val nx = if (px2 + 1f <= (w - 1).toFloat()) px2 + 1f else px2 - 1f
                    path.lineTo(nx, py2)
                } else {
                    path.lineTo(px2, py2)
                }
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
                .build()
            val accepted = dispatchGesture(gesture, null, null)
            if (!accepted) Logx.add("手势未被系统接受")
        } catch (e: Throwable) {
            Logx.add("手势执行失败: " + e.message)
        }
    }

    private fun screenSize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            return Pair(b.width(), b.height())
        }
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        return Pair(dm.widthPixels, dm.heightPixels)
    }

    // ------------------------------------------------------------------ 试验用（试完随 Trial* 一起删）

    @Volatile private var lastDumpSig: String = ""

    /** @param writeIfUnchanged false 时节点集合无变化也写日志；轮询 dump 传 true。 */
    fun dumpWindows(tag: String, writeIfUnchanged: Boolean = true) {
        callOnMain(Unit) { dumpWindowsNow(tag, writeIfUnchanged) }
    }

    /** 只在 systemui 里完全匹配 text 或 desc。 */
    fun clickByTextExactSystemUi(vararg labels: String): Boolean =
        callOnMain(false) { clickExactInPkg("com.android.systemui", *labels) }

    /**
     * 旧系统的录屏授权框（屏幕中间的普通对话框）：系统界面里、内容提到录屏 / 投屏、
     * 确认按钮文字在白名单内才点。其他系统对话框（如 USB 调试）不点。
     */
    fun clickLegacyProjectionDialog(): Boolean = callOnMain(false) {
        val topics = listOf("截取", "截屏", "录制", "录屏", "投屏", "投射", "captur", "record", "cast")
        val buttons = listOf("立即开始", "开始", "允许", "确定", "同意", "start now", "start", "allow", "ok")
        forEachRoot("com.android.systemui") { root ->
            val hit = findId(root, "android:id/button1") ?: return@forEachRoot false
            val label = hit.text?.toString()?.trim()?.lowercase() ?: ""
            val all = allText(root).lowercase()
            val ok = label in buttons && topics.any { all.contains(it) } && actClick(hit)
            if (hit !== root) try { hit.recycle() } catch (_: Throwable) {}
            ok
        }
    }

    /** 带确认按钮的窗口里的文字，没认出授权框时写进日志 */
    fun confirmDialogSummary(): String = callOnMain("") {
        val out = StringBuilder()
        val wins = try { windows } catch (_: Throwable) { null }
        for (w in wins ?: emptyList()) {
            val root = try { w.root } catch (_: Throwable) { null } ?: continue
            val hit = findId(root, "android:id/button1")
            if (hit != null) {
                out.append("[").append(root.packageName).append(" 按钮=").append(hit.text)
                    .append(" 内容=").append(allText(root).take(200)).append("]")
                if (hit !== root) try { hit.recycle() } catch (_: Throwable) {}
            }
            try { root.recycle() } catch (_: Throwable) {}
        }
        out.toString()
    }

    private fun allText(node: AccessibilityNodeInfo): String {
        val sb = StringBuilder()
        node.text?.let { sb.append(it).append(' ') }
        for (i in 0 until node.childCount) {
            val c = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
            sb.append(allText(c))
            try { c.recycle() } catch (_: Throwable) {}
        }
        return sb.toString()
    }

    /** systemui 里 id 后缀匹配（如 screen_share_mode_spinner、button1）。 */
    fun clickByIdSystemUi(idContains: String): Boolean =
        callOnMain(false) { clickIdInPkg("com.android.systemui", idContains) }

    /** systemui 里 text 完全匹配，节点不可点则向上找可点父节点。 */
    fun clickTextOrParentSystemUi(exactText: String): Boolean =
        callOnMain(false) { clickTextOrParentInPkg("com.android.systemui", exactText) }

    /**
     * 锁屏数字：systemui 中 contentDescription 精确等于该数字（不要求自身可点）。
     * 优先节点 ACTION_CLICK → 可点父节点 → 节点中心坐标手势；找不到或坐标也被拒才 false。
     * 日志只记「用节点点 / 用坐标点 / 失败」，不记数字。
     */
    fun clickPinDigit(digit: Char): Boolean = callOnMain(false) {
        val s = digit.toString()
        val ok = forEachRoot("com.android.systemui") { root ->
            val hit = findPinDigit(root, s) ?: findId(root, "com.android.systemui:id/key$s")
                ?: findPinText(root, s) ?: return@forEachRoot false
            try {
                // 1) 自身 ACTION_CLICK
                if (try { hit.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Throwable) { false }) {
                    RemoteLog.line(this, "用节点点")
                    if (hit !== root) try { hit.recycle() } catch (_: Throwable) {}
                    return@forEachRoot true
                }
                // 2) 向上找可点父节点
                var p = try { hit.parent } catch (_: Throwable) { null }
                var guard = 0
                while (p != null && guard++ < 8) {
                    val clicked = try {
                        p.isClickable && p.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    } catch (_: Throwable) { false }
                    if (clicked) {
                        try { p.recycle() } catch (_: Throwable) {}
                        RemoteLog.line(this, "用节点点")
                        if (hit !== root) try { hit.recycle() } catch (_: Throwable) {}
                        return@forEachRoot true
                    }
                    val next = try { p.parent } catch (_: Throwable) { null }
                    try { p.recycle() } catch (_: Throwable) {}
                    p = next
                }
                // 3) 节点 bounds 中心坐标手势
                val r = Rect()
                try { hit.getBoundsInScreen(r) } catch (_: Throwable) {}
                val gx = r.exactCenterX()
                val gy = r.exactCenterY()
                val gok = if (r.width() > 0 && r.height() > 0) {
                    try { gestureStroke(gx, gy, gx, gy, 60L) } catch (_: Throwable) { false }
                } else false
                if (hit !== root) try { hit.recycle() } catch (_: Throwable) {}
                if (gok) {
                    RemoteLog.line(this, "用坐标点")
                    return@forEachRoot true
                }
                false
            } catch (_: Throwable) {
                try { if (hit !== root) hit.recycle() } catch (_: Throwable) {}
                false
            }
        }
        if (!ok) RemoteLog.line(this, "失败")
        ok
    }

    /** systemui 里 text/desc 包含任一片段（仅录屏下拉项用）。 */
    fun clickByTextContainsSystemUi(vararg partials: String): Boolean =
        callOnMain(false) { clickContainsInPkg("com.android.systemui", *partials) }

    /** 从屏幕底部中间向上滑，700ms。 */
    fun swipeUp(): Boolean = callOnMain(false) {
        try {
            val size = screenSize()
            val x = size.first / 2f
            val y1 = size.second * 0.90f
            val y2 = size.second * 0.22f
            gestureStroke(x, y1, x, y2, 700L)
        } catch (e: Throwable) {
            TrialLog.line(this, "swipeUp异常 " + e.javaClass.simpleName)
            false
        }
    }

    fun tapAt(x: Float, y: Float): Boolean = callOnMain(false) {
        try {
            gestureStroke(x, y, x, y, 60L)
        } catch (e: Throwable) {
            TrialLog.line(this, "tapAt异常 " + e.javaClass.simpleName)
            false
        }
    }

    /** 等待 PIN 键盘稳定：keyguard_pin_view + key0..9 高度>=100 + 连续两次 bounds 相同。 */
    fun waitPinPadStable(timeoutMs: Long = 6_000L): Boolean {
        var prevKey: String? = null
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            dumpWindows("锁屏-等待键盘", writeIfUnchanged = false)
            val key = pinKeySignature()
            val ok = key != null && prevKey != null && key == prevKey
            if (ok) return true
            prevKey = key
            try { Thread.sleep(300) } catch (_: InterruptedException) {}
        }
        logPinNodes()
        return false
    }

    /** 键盘没认出来时，把像数字键的节点写进导出日志（只记单个数字和按键类标识） */
    private fun logPinNodes() {
        val keys = listOf("key", "pin", "digit", "num")
        val hits = TrialLog.snaps.filter { s ->
            (s.desc.length == 1 && s.desc[0].isDigit()) ||
                (s.text.length == 1 && s.text[0].isDigit()) ||
                keys.any { s.id.substringAfter('/').contains(it, ignoreCase = true) }
        }.take(30)
        RemoteLog.line(this, "键盘节点 ${hits.size} 个: " + hits.joinToString(" ; ") {
            "${it.pkg}|${it.id.substringAfter('/')}|${it.text.take(1)}|${it.desc.take(1)}|高${it.bottom - it.top}"
        })
    }

    private fun pinKeySignature(): String? {
        val snaps = TrialLog.snaps
        // 不要求 keyguard_pin_view：部分品牌锁屏用别的标识，0–9 找齐就认
        val parts = ArrayList<String>()
        for (d in 0..9) {
            val s = snaps.firstOrNull {
                it.pkg == "com.android.systemui" &&
                    (it.desc == d.toString() || it.text == d.toString() || it.id.contains("key$d")) &&
                    (it.bottom - it.top) >= 100
            } ?: return null
            parts.add("$d:${s.left},${s.top},${s.right},${s.bottom}")
        }
        return parts.joinToString("|")
    }

    private fun dumpWindowsNow(tag: String, writeIfUnchanged: Boolean) {
        val sb = StringBuilder()
        val snaps = ArrayList<TrialSnap>()
        var n = 0
        var truncated = false
        val wins = try {
            windows
        } catch (e: Throwable) {
            TrialLog.line(this, "$tag windows异常 " + e.javaClass.simpleName)
            TrialLog.snaps = emptyList()
            return
        }
        if (wins == null) {
            TrialLog.line(this, "$tag windows=null")
            TrialLog.snaps = emptyList()
            return
        }
        sb.append(tag).append(" 窗口数=").append(wins.size)
        for (w in wins) {
            val root = try { w.root } catch (_: Throwable) { null }
            val typ = windowTypeName(w.type)
            if (root == null) {
                sb.append("\n窗口 pkg=? type=").append(typ).append(" root=null（不可读）")
            } else {
                val pkg = root.packageName?.toString() ?: "?"
                if (pkg == "com.phoneshare.app") {
                    sb.append("\n窗口 pkg=").append(pkg).append(" type=").append(typ).append(" （跳过）")
                    try { root.recycle() } catch (_: Throwable) {}
                    try { w.recycle() } catch (_: Throwable) {}
                    continue
                }
                sb.append("\n窗口 pkg=").append(pkg).append(" type=").append(typ)
                val box = intArrayOf(n)
                val cut = booleanArrayOf(false)
                walkNode(root, pkg, sb, snaps, box, cut)
                n = box[0]
                if (cut[0]) truncated = true
                try { root.recycle() } catch (_: Throwable) {}
            }
            try { w.recycle() } catch (_: Throwable) {}
        }
        if (truncated) sb.append("\n已截断")
        TrialLog.snaps = snaps
        val sig = snaps.joinToString(";") {
            "${it.pkg}|${it.id}|${it.text}|${it.desc}|${it.left},${it.top},${it.right},${it.bottom}|${it.clickable}"
        }
        if (!writeIfUnchanged || sig != lastDumpSig) {
            lastDumpSig = sig
            TrialLog.line(this, sb.toString())
        }
    }

    private fun walkNode(
        node: AccessibilityNodeInfo,
        pkg: String,
        sb: StringBuilder,
        snaps: MutableList<TrialSnap>,
        n: IntArray,
        cut: BooleanArray
    ) {
        if (n[0] >= 300) {
            cut[0] = true
            return
        }
        val r = Rect()
        try { node.getBoundsInScreen(r) } catch (_: Throwable) {}
        var text = node.text?.toString()?.replace('\n', ' ') ?: ""
        var desc = node.contentDescription?.toString()?.replace('\n', ' ') ?: ""
        if (text.length > 60) text = text.substring(0, 60)
        if (desc.length > 60) desc = desc.substring(0, 60)
        val id = try { node.viewIdResourceName ?: "" } catch (_: Throwable) { "" }
        val cls = node.className?.toString() ?: ""
        val skipSubtree = id.contains("status_bar") || cls.contains("StatusBar")
        val emptyLayout = text.isEmpty() && desc.isEmpty() && id.isEmpty() && !node.isClickable
        if (!skipSubtree && !emptyLayout) {
            n[0]++
            snaps.add(TrialSnap(pkg, text, desc, id, r.left, r.top, r.right, r.bottom, node.isClickable))
            sb.append("\n节点 text=").append(text)
                .append(" desc=").append(desc)
                .append(" id=").append(id)
                .append(" class=").append(cls)
                .append(" clickable=").append(node.isClickable)
                .append(" bounds=").append(r.left).append(",").append(r.top)
                .append(",").append(r.right).append(",").append(r.bottom)
        }
        if (skipSubtree) return
        val count = node.childCount
        for (i in 0 until count) {
            if (n[0] >= 300) {
                cut[0] = true
                break
            }
            val c = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
            walkNode(c, pkg, sb, snaps, n, cut)
            try { c.recycle() } catch (_: Throwable) {}
        }
    }

    private fun forEachRoot(pkgFilter: String, block: (AccessibilityNodeInfo) -> Boolean): Boolean {
        val wins = try { windows } catch (_: Throwable) { return false } ?: return false
        var result = false
        for (w in wins) {
            if (!result) {
                val root = try { w.root } catch (_: Throwable) { null }
                if (root != null) {
                    val pkg = root.packageName?.toString() ?: ""
                    if (pkg == pkgFilter) {
                        result = try { block(root) } catch (_: Throwable) { false }
                    }
                    try { root.recycle() } catch (_: Throwable) {}
                }
            }
            try { w.recycle() } catch (_: Throwable) {}
        }
        return result
    }

    private fun clickExactInPkg(pkgFilter: String, vararg labels: String): Boolean {
        val labs = labels.map { it.trim() }.filter { it.isNotEmpty() }
        if (labs.isEmpty()) return false
        return forEachRoot(pkgFilter) { root ->
            val hit = findExact(root, labs)
            if (hit != null) {
                val ok = actClick(hit)
                if (hit !== root) try { hit.recycle() } catch (_: Throwable) {}
                ok
            } else false
        }
    }

    private fun clickIdInPkg(pkgFilter: String, idContains: String): Boolean {
        if (idContains.isEmpty()) return false
        return forEachRoot(pkgFilter) { root ->
            val hit = findId(root, idContains)
            if (hit != null) {
                val ok = actClick(hit)
                if (hit !== root) try { hit.recycle() } catch (_: Throwable) {}
                ok
            } else false
        }
    }

    private fun clickTextOrParentInPkg(pkgFilter: String, exactText: String): Boolean {
        if (exactText.isEmpty()) return false
        return forEachRoot(pkgFilter) { root ->
            val hit = findExact(root, listOf(exactText))
            if (hit != null) {
                val ok = actClick(hit)
                if (hit !== root) try { hit.recycle() } catch (_: Throwable) {}
                ok
            } else false
        }
    }

    private fun clickContainsInPkg(pkgFilter: String, vararg partials: String): Boolean {
        val labs = partials.map { it.trim() }.filter { it.isNotEmpty() }
        if (labs.isEmpty()) return false
        return forEachRoot(pkgFilter) { root ->
            val hit = findContains(root, labs)
            if (hit != null) {
                val ok = actClick(hit)
                if (hit !== root) try { hit.recycle() } catch (_: Throwable) {}
                ok
            } else false
        }
    }

    private fun findContains(node: AccessibilityNodeInfo, labs: List<String>): AccessibilityNodeInfo? {
        val t = node.text?.toString() ?: ""
        val d = node.contentDescription?.toString() ?: ""
        if (labs.any { t.contains(it) || d.contains(it) }) return node
        val count = node.childCount
        for (i in 0 until count) {
            val c = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
            val h = findContains(c, labs)
            if (h != null) {
                if (h !== c) try { c.recycle() } catch (_: Throwable) {}
                return h
            }
            try { c.recycle() } catch (_: Throwable) {}
        }
        return null
    }

    private fun findExact(node: AccessibilityNodeInfo, labs: List<String>): AccessibilityNodeInfo? {
        val t = node.text?.toString()?.trim() ?: ""
        val d = node.contentDescription?.toString()?.trim() ?: ""
        if (labs.any { t == it || d == it }) return node
        val count = node.childCount
        for (i in 0 until count) {
            val c = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
            val h = findExact(c, labs)
            if (h != null) {
                if (h !== c) try { c.recycle() } catch (_: Throwable) {}
                return h
            }
            try { c.recycle() } catch (_: Throwable) {}
        }
        return null
    }

    private fun findId(node: AccessibilityNodeInfo, idContains: String): AccessibilityNodeInfo? {
        val id = try { node.viewIdResourceName ?: "" } catch (_: Throwable) { "" }
        if (id.contains(idContains)) return node
        val count = node.childCount
        for (i in 0 until count) {
            val c = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
            val h = findId(c, idContains)
            if (h != null) {
                if (h !== c) try { c.recycle() } catch (_: Throwable) {}
                return h
            }
            try { c.recycle() } catch (_: Throwable) {}
        }
        return null
    }

    /** contentDescription 精确等于 digit，不要求 isClickable。 */
    private fun findPinText(node: AccessibilityNodeInfo, digit: String): AccessibilityNodeInfo? {
        if (node.text?.toString()?.trim() == digit) return node
        for (i in 0 until node.childCount) {
            val c = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
            val h = findPinText(c, digit)
            if (h != null) {
                if (h !== c) try { c.recycle() } catch (_: Throwable) {}
                return h
            }
            try { c.recycle() } catch (_: Throwable) {}
        }
        return null
    }

    private fun findPinDigit(node: AccessibilityNodeInfo, digit: String): AccessibilityNodeInfo? {
        val d = node.contentDescription?.toString()?.trim() ?: ""
        if (d == digit) return node
        val count = node.childCount
        for (i in 0 until count) {
            val c = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
            val h = findPinDigit(c, digit)
            if (h != null) {
                if (h !== c) try { c.recycle() } catch (_: Throwable) {}
                return h
            }
            try { c.recycle() } catch (_: Throwable) {}
        }
        return null
    }

    private fun actClick(node: AccessibilityNodeInfo): Boolean {
        try {
            if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        } catch (_: Throwable) {}
        var p = try { node.parent } catch (_: Throwable) { null }
        var guard = 0
        while (p != null && guard++ < 8) {
            val clicked = try { p.isClickable && p.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Throwable) { false }
            if (clicked) {
                try { p.recycle() } catch (_: Throwable) {}
                return true
            }
            val next = try { p.parent } catch (_: Throwable) { null }
            try { p.recycle() } catch (_: Throwable) {}
            p = next
        }
        val r = Rect()
        try { node.getBoundsInScreen(r) } catch (_: Throwable) {}
        if (r.width() <= 0 || r.height() <= 0) return false
        return gestureStroke(r.exactCenterX(), r.exactCenterY(), r.exactCenterX(), r.exactCenterY(), 60L)
    }

    private fun gestureStroke(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val path = Path()
        path.moveTo(x1, y1)
        if (x1 != x2 || y1 != y2) path.lineTo(x2, y2)
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs.coerceAtLeast(1L)))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    private fun windowTypeName(t: Int): String = when (t) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> "application"
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "input"
        AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "a11y"
        else -> "type$t"
    }

    private fun <T> callOnMain(fallback: T, block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return try { block() } catch (e: Throwable) {
                TrialLog.line(this, "无障碍调用异常 " + e.javaClass.simpleName)
                fallback
            }
        }
        val box = java.util.concurrent.atomic.AtomicReference(fallback)
        val latch = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            try { box.set(block()) } catch (e: Throwable) {
                TrialLog.line(this, "无障碍调用异常 " + e.javaClass.simpleName)
            } finally { latch.countDown() }
        }
        latch.await(8, TimeUnit.SECONDS)
        return box.get()
    }
}
