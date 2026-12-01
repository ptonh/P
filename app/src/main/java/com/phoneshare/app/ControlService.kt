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

    fun dumpWindows(tag: String) {
        callOnMain(Unit) { dumpWindowsNow(tag) }
    }

    fun clickByText(vararg labels: String): Boolean = callOnMain(false) { clickByTextNow(*labels) }

    /** 从屏幕底部中间向上滑，700ms。返回手势是否被系统接受。 */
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

    /** 像素坐标单击。 */
    fun tapAt(x: Float, y: Float): Boolean = callOnMain(false) {
        try {
            gestureStroke(x, y, x, y, 60L)
        } catch (e: Throwable) {
            TrialLog.line(this, "tapAt异常 " + e.javaClass.simpleName)
            false
        }
    }

    private fun dumpWindowsNow(tag: String) {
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
                sb.append("\n窗口 pkg=").append(pkg).append(" type=").append(typ)
                val box = intArrayOf(n)
                val cut = booleanArrayOf(false)
                walkNode(root, sb, snaps, box, cut)
                n = box[0]
                if (cut[0]) truncated = true
                try { root.recycle() } catch (_: Throwable) {}
            }
            try { w.recycle() } catch (_: Throwable) {}
        }
        if (truncated) sb.append("\n已截断")
        TrialLog.snaps = snaps
        TrialLog.line(this, sb.toString())
    }

    private fun walkNode(
        node: AccessibilityNodeInfo,
        sb: StringBuilder,
        snaps: MutableList<TrialSnap>,
        n: IntArray,
        cut: BooleanArray
    ) {
        if (n[0] >= 300) {
            cut[0] = true
            return
        }
        n[0]++
        val r = Rect()
        try { node.getBoundsInScreen(r) } catch (_: Throwable) {}
        val text = node.text?.toString()?.replace('\n', ' ') ?: ""
        val desc = node.contentDescription?.toString()?.replace('\n', ' ') ?: ""
        val id = try { node.viewIdResourceName ?: "" } catch (_: Throwable) { "" }
        val cls = node.className?.toString() ?: ""
        snaps.add(TrialSnap(text, desc, r.left, r.top, r.right, r.bottom, node.isClickable))
        sb.append("\n节点 text=").append(text)
            .append(" desc=").append(desc)
            .append(" id=").append(id)
            .append(" class=").append(cls)
            .append(" clickable=").append(node.isClickable)
            .append(" bounds=").append(r.left).append(",").append(r.top)
            .append(",").append(r.right).append(",").append(r.bottom)
        val count = node.childCount
        for (i in 0 until count) {
            if (n[0] >= 300) {
                cut[0] = true
                break
            }
            val c = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
            walkNode(c, sb, snaps, n, cut)
            try { c.recycle() } catch (_: Throwable) {}
        }
    }

    private fun clickByTextNow(vararg labels: String): Boolean {
        val labs = labels.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if (labs.isEmpty()) return false
        val wins = try { windows } catch (_: Throwable) { return false } ?: return false
        var result = false
        for (w in wins) {
            if (!result) {
                val root = try { w.root } catch (_: Throwable) { null }
                if (root != null) {
                    result = findAndClick(root, labs)
                    try { root.recycle() } catch (_: Throwable) {}
                }
            }
            try { w.recycle() } catch (_: Throwable) {}
        }
        return result
    }

    private fun findAndClick(node: AccessibilityNodeInfo, labs: List<String>): Boolean {
        val t = (node.text?.toString() ?: "").lowercase()
        val d = (node.contentDescription?.toString() ?: "").lowercase()
        if (labs.any { t.contains(it) || d.contains(it) }) return actClick(node)
        val count = node.childCount
        for (i in 0 until count) {
            val c = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
            val ok = try { findAndClick(c, labs) } catch (_: Throwable) { false }
            try { c.recycle() } catch (_: Throwable) {}
            if (ok) return true
        }
        return false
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
