package com.phoneshare.app

import android.app.Activity
import android.app.AlarmManager
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** 阶段0试验页。独立共享模式标题长按1秒进入。试完整组删除。 */
class TrialActivity : Activity() {

    private lateinit var pinEdit: EditText
    private lateinit var tv: TextView
    private var mode = "A"
    private var capResult: Int? = null
    private val main = Handler(Looper.getMainLooper())

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(16), dp(16), dp(16), dp(12))

        val tip = TextView(this)
        tip.text = "无障碍配置已临时加宽。请到系统设置把「手机共享控制」关掉再打开一次，否则读不到窗口内容。\nPIN 不会写入日志。日志只在本机。"
        tip.textSize = 13f
        root.addView(tip)

        pinEdit = EditText(this)
        pinEdit.hint = "试验1 PIN（仅本次，不保存）"
        pinEdit.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        root.addView(pinEdit)

        root.addView(btn("试验1：10秒后锁屏输 PIN") { startPin() })
        root.addView(btn("试验2a：弹框并尝试点掉") { startCaptureUi() })
        root.addView(btn("试验2b：10秒后在后台发起") { startBg() })
        root.addView(btn("试验2b：发通知，点通知后发起") { startNotif() })

        val modeTv = TextView(this)
        modeTv.text = "试验3模式：A 无保护（点下面按钮切换，当前 A）"
        modeTv.textSize = 14f
        root.addView(modeTv)
        root.addView(btn("切换模式 A / B / C / D") {
            mode = when (mode) {
                "A" -> "B"
                "B" -> "C"
                "C" -> "D"
                else -> "A"
            }
            modeTv.text = "试验3模式：当前 $mode\nA无保护  B+唤醒锁  C+电池白名单  D+精确闹钟"
        })
        root.addView(btn("试验3：开始") { startPoll() })
        root.addView(btn("试验3：停止") { TrialPollService.stop(this) })
        root.addView(btn("查看统计") { showText("统计", TrialPollService.stats(this)) })
        root.addView(btn("调试：RemoteWake（随机房间）") {
            val room = (1..32).joinToString("") {
                "0123456789abcdef".random().toString()
            }
            TrialLog.line(this, "调试 RemoteWake room=$room")
            RemoteWake.run(this, room, "debug")
            Toast.makeText(this, "已触发 RemoteWake，看 RemoteLog", Toast.LENGTH_SHORT).show()
        })
        root.addView(btn("查看远程唤醒日志") {
            showText("RemoteLog", try {
                RemoteLog.file(this).readText()
            } catch (_: Throwable) {
                "（无）"
            })
        })
        root.addView(btn("查看日志") { showText("日志", TrialLog.readLog(this)) })
        root.addView(btn("分享日志") { shareLog() })
        root.addView(btn("清空日志") {
            TrialLog.clear(this)
            tv.text = "已清空"
        })

        tv = TextView(this)
        tv.textSize = 12f
        tv.typeface = android.graphics.Typeface.MONOSPACE
        tv.setTextIsSelectable(true)
        root.addView(tv)
        val sc = ScrollView(this)
        root.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        sc.addView(root)
        setContentView(sc)
        refresh()
    }

    private fun btn(text: String, click: () -> Unit): Button {
        val b = Button(this)
        b.text = text
        b.setOnClickListener { click() }
        return b
    }

    private fun startPin() {
        val raw = pinEdit.text?.toString() ?: ""
        pinEdit.setText("")
        if (raw.isEmpty() || raw.any { it !in '0'..'9' }) {
            Toast.makeText(this, "请先输入数字 PIN", Toast.LENGTH_SHORT).show()
            return
        }
        TrialSecret.wipe()
        TrialSecret.pin = raw.toCharArray()
        TrialLog.header(this)
        TrialLog.line(this, "试验1已排队。10秒后开始，请马上按电源键锁屏。")
        TrialKeepService.startPin(this)
        refresh()
    }

    private fun startCaptureUi() {
        TrialLog.header(this)
        TrialLog.line(this, "试验2a 发起录屏框。请不要自己点。")
        capResult = null
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            mpm.createScreenCaptureIntent(
                android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay()
            )
        } else {
            mpm.createScreenCaptureIntent()
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_CAP)
        // 轮询 dump（无变化不写日志），最多 6 秒后开始点；若已出现 dialog 可提前点
        var i = 0
        val dumps = 12
        val r = object : Runnable {
            override fun run() {
                if (capResult != null) {
                    TrialLog.line(this@TrialActivity, "弹框已消失，停止点击 resultCode=$capResult")
                    refresh()
                    return
                }
                val svc = ControlService.instance
                if (svc == null) {
                    TrialLog.line(this@TrialActivity, "录屏框-$i 无障碍未开启")
                } else {
                    svc.dumpWindows("录屏框-$i", writeIfUnchanged = true)
                    val hasDialog = TrialLog.snaps.any {
                        it.pkg == "com.android.systemui" && it.id.contains("screen_share_permission_dialog")
                    }
                    if (hasDialog) {
                        TrialLog.line(this@TrialActivity, "步骤a 已出现 screen_share_permission_dialog")
                        main.post { runCaptureClicks() }
                        return
                    }
                }
                i++
                if (i < dumps) main.postDelayed(this, 500)
                else main.post { runCaptureClicks() }
            }
        }
        main.post(r)
        refresh()
    }

    /**
     * API 34+ 只允许整个屏幕后：等弹框 → 若仍有 Spinner 只记日志不点 → button1 →
     * 若仍出现「选择要分享」再点「手机共享」。
     */
    private fun runCaptureClicks() {
        if (capResult != null) {
            TrialLog.line(this, "弹框已消失，停止点击 resultCode=$capResult")
            refresh()
            return
        }
        val svc = ControlService.instance
        if (svc == null) {
            TrialLog.line(this, "无障碍未开启，试验2a停止")
            refresh()
            return
        }
        Thread({
            if (capResult != null) {
                TrialLog.line(this, "弹框已消失 resultCode=$capResult")
                return@Thread
            }
            svc.dumpWindows("录屏-点击前", writeIfUnchanged = true)
            val hasSpinner = TrialLog.snaps.any {
                it.pkg == "com.android.systemui" && it.id.contains("screen_share_mode_spinner")
            }
            if (hasSpinner) {
                TrialLog.line(this, "仍有模式下拉框")
            }
            // b. button1（不点 Spinner）
            val b1 = svc.clickByIdSystemUi("button1")
            TrialLog.line(this, "步骤b button1 找到并点=$b1")
            sleep(600)
            if (capResult != null) {
                TrialLog.line(this, "弹框已消失 resultCode=$capResult")
                return@Thread
            }
            svc.dumpWindows("录屏-button1后", writeIfUnchanged = true)
            // c. 若仍出现选应用界面
            val hasTitle = TrialLog.snaps.any {
                it.pkg == "com.android.systemui" &&
                    (it.id.contains("title") || it.id.endsWith(":id/title")) &&
                    it.text.contains("选择要分享")
            }
            if (hasTitle) {
                TrialLog.line(this, "仍出现选应用界面")
                val app = svc.clickTextOrParentSystemUi("手机共享")
                TrialLog.line(this, "步骤c 手机共享 找到并点=$app")
                sleep(600)
            } else {
                TrialLog.line(this, "步骤c 无「选择要分享」界面，跳过")
            }
            TrialLog.line(this, "试验2a点击结束 最后resultCode=${capResult ?: "还没有"}")
            runOnUiThread { refresh() }
        }, "trial-cap").start()
    }

    private fun sleep(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) {}
    }

    @Deprecated("试验用")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAP) {
            capResult = resultCode
            TrialLog.line(this, "录屏结果 resultCode=$resultCode ok=${resultCode == RESULT_OK}")
            refresh()
        }
    }

    private fun startBg() {
        TrialLog.header(this)
        TrialLog.line(this, "试验2b后台。10秒内请按 Home。若没有「已启动 src=bg」，把 logcat 里 BAL 那几行贴给主导。")
        TrialKeepService.startBgCapture(this)
        refresh()
    }

    private fun startNotif() {
        TrialLog.header(this)
        if (Build.VERSION.SDK_INT >= 33) {
            val ok = checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            TrialLog.line(this, "通知权限=$ok")
            if (!ok) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 73)
            }
        }
        TrialKeepService.showTapNotification(this)
        refresh()
    }

    private fun startPoll() {
        TrialLog.header(this)
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val white = try { pm.isIgnoringBatteryOptimizations(packageName) } catch (_: Throwable) { false }
        TrialLog.line(this, "准备试验3 模式=$mode 电池白名单=$white")
        if (mode == "C" || mode == "D") {
            if (!white) {
                TrialLog.line(this, "尚未在电池白名单，打开设置。允许后再点开始。")
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:$packageName")
                        )
                    )
                } catch (_: Throwable) {
                    TrialLog.line(this, "无法打开电池优化设置")
                }
                refresh()
                return
            }
        }
        if (mode == "D") {
            if (Build.VERSION.SDK_INT >= 31) {
                val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
                if (!am.canScheduleExactAlarms()) {
                    TrialLog.line(this, "无法使用精确闹钟")
                    try {
                        startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM))
                    } catch (_: Throwable) {}
                    refresh()
                    return
                }
            }
        }
        TrialPollService.start(this, mode)
        refresh()
    }

    private fun shareLog() {
        val body = TrialLog.readLog(this) + "\n---- csv ----\n" + TrialLog.readCsv(this)
        val send = Intent(Intent.ACTION_SEND)
        send.type = "text/plain"
        send.putExtra(Intent.EXTRA_TEXT, body)
        startActivity(Intent.createChooser(send, "分享试验日志"))
    }

    private fun showText(title: String, body: String) {
        val box = TextView(this)
        box.text = body
        box.setTextIsSelectable(true)
        box.setPadding(dp(16), dp(12), dp(16), dp(12))
        val sc = ScrollView(this)
        sc.addView(box)
        AlertDialog.Builder(this).setTitle(title).setView(sc).setPositiveButton("关闭", null).show()
        tv.text = body.takeLast(4000)
    }

    private fun refresh() {
        if (!::tv.isInitialized) return
        val all = TrialLog.readLog(this)
        tv.text = if (all.length > 4000) all.takeLast(4000) else all
    }

    companion object {
        private const val REQ_CAP = 4101
    }
}
