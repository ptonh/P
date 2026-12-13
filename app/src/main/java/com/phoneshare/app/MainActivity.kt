package com.phoneshare.app

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Bundle
import androidx.core.app.NotificationManagerCompat
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    companion object {
        @JvmField @Volatile var visible: Boolean = false
        @JvmStatic @Volatile
        var liveUi: java.lang.ref.WeakReference<MainActivity>? = null
        @JvmStatic
        fun notifyLiveSwitchesChanged() {
            val a = liveUi?.get() ?: return
            a.runOnUiThread {
                try { a.refreshLiveSwitchesFromPrefs() } catch (_: Throwable) {}
            }
        }
        @JvmStatic
        fun notifySchedUiChanged() {
            val a = liveUi?.get() ?: return
            a.runOnUiThread {
                try { a.refreshSchedUiFromPrefs() } catch (_: Throwable) {}
            }
        }
    }
    private val REQ_CAPTURE = 1001
    private val REQ_NOTI = 1002
    private val REQ_NOTI_PREP = 1003
    private val REQ_SPLASH = 1004
    private val REQ_CROP = 1005
    private val REQ_CALL_PERM = 1005

    private lateinit var etUrl: EditText
    private lateinit var etAuth: EditText
    private lateinit var etRoom: EditText
    private lateinit var etPin: EditText
    private lateinit var spQuality: Spinner
    private lateinit var tvLog: TextView
    private var cbLiveHold: android.widget.CheckBox? = null
    private var cbLiveCpuBox: android.widget.CheckBox? = null
    private var cbSchedBox: android.widget.CheckBox? = null
    private var etSchedHours: EditText? = null
    private var etSchedIdleBox: EditText? = null
    private var etSchedTimesBox: EditText? = null
    @Volatile private var suppressSchedCb = false
    private lateinit var scroll: ScrollView
    private lateinit var tvStatus: TextView
    private lateinit var btnPrepA: Button
    private lateinit var btnPrepT: Button
    private lateinit var btnPrepL: Button
    private lateinit var btnPrepP: Button
    private lateinit var btnPrepMi: Button
    private var autoMode = false
    /** 唤醒共享启动后，在 onResume 里退后台 */
    private var backAfterWake = false
    private var wakeShareStartedAt = 0L
    private lateinit var pageScroll: ScrollView
    private val uiHandler = Handler(Looper.getMainLooper())
    /** 唤醒指定的清晰度档位，-1 表示用手机保存的 */
    private var pendingWakeQ = -1
    /** 远程唤醒带来的通话模式：0 = 共享屏幕；1 = 语音；2 = 视频 */
    private var pendingCallMode = 0
    private var pendingFps = 30
    private var pendingFacing = "front"
    private val stateListener: (String) -> Unit = { _ -> runOnUiThread { updateStatus() } }

    // 清晰度：短边像素（0 = 原始）、码率上限 kbps
    private val qualityNames = listOf("720p（省流，推荐）", "1080p", "原始分辨率")
    private val qualityShort = listOf(720, 1080, 0)
    private val qualityKbps = listOf(2500, 5000, 30000)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun field(hint: String, pwd: Boolean): EditText {
        val e = EditText(this)
        e.hint = hint
        e.setSingleLine(true)
        e.inputType = if (pwd) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        e.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        return e
    }

    private fun button(text: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = text
        b.setOnClickListener { onClick() }
        val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        b.layoutParams = lp
        return b
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try { SchedLog.init(applicationContext) } catch (_: Throwable) {}
        // 本界面显示配对码：加 FLAG_SECURE，屏幕共享里这个界面会变黑，观看者读不到配对码
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        val prefs = getSharedPreferences("cfg", Context.MODE_PRIVATE)

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(16), dp(24), dp(16), dp(12))

        val title = TextView(this)
        title.text = "手机共享屏幕"
        title.textSize = 20f
        root.addView(title)

        val hint = TextView(this)
        hint.text = "用法：手机先点“开始共享”，再用电脑或另一台手机打开网页，进入同一个房间。"
        hint.textSize = 13f
        root.addView(hint)

        etUrl = field("网页地址（可直接粘贴带 ?auth=…&room=… 的整个链接）", false)
        etAuth = field("密钥 auth（链接里已有就不用填）", true)
        etRoom = field("房间号（链接里已有就不用填）", false)
        etUrl.setText(prefs.getString("url", ""))
        etAuth.setText(prefs.getString("auth", ""))
        etRoom.setText(prefs.getString("room", ""))
        root.addView(etUrl)
        root.addView(etAuth)
        root.addView(etRoom)

        spQuality = Spinner(this)
        val ad = ArrayAdapter(this, android.R.layout.simple_spinner_item, qualityNames)
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spQuality.adapter = ad
        spQuality.setSelection(prefs.getInt("quality", 0).coerceIn(0, qualityNames.size - 1))
        root.addView(spQuality)

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.addView(button("开始共享") { onStartClicked() })
        row.addView(button("停止") { startService(Intent(this, ShareService::class.java).setAction(ShareService.ACTION_STOP)) })
        row.addView(button("复制日志") {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val sched = try { SchedLog.dump(this) } catch (_: Throwable) { "" }
            val mem = try { Logx.all() } catch (_: Throwable) { "" }
            val disk = try { PollDiag.tail(300) } catch (_: Throwable) { "" }
            val sb = StringBuilder()
            if (sched.isNotEmpty()) {
                sb.append("==== 定时记录 ====\n").append(sched).append("\n")
            }
            sb.append(mem)
            if (disk.isNotEmpty()) {
                sb.append("\n---- 以下是落盘的轮询诊断（进程重启也不丢）----\n").append(disk)
            }
            cm.setPrimaryClip(ClipData.newPlainText("log", sb.toString()))
            Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show()
        })
        root.addView(row)

        val row2 = LinearLayout(this)
        row2.orientation = LinearLayout.HORIZONTAL
        row2.addView(button("开启控制权限") { ControlHandler.openSettings(this) })
        row2.addView(button("撤销控制") { ControlHandler.revokeByUser(); updateStatus() })
        row2.addView(button("重置控制锁") { ControlHandler.resetLock(); updateStatus() })
        root.addView(row2)

        val tip = TextView(this)
        tip.text = "安卓13以上通过浏览器/Release安装的应用，开启无障碍前请先到「应用信息 → 右上角 ⋮ → 允许受限制的设置」。"
        tip.textSize = 12f
        root.addView(tip)

        val prepTitle = TextView(this)
        prepTitle.text = "远程控制准备"
        prepTitle.textSize = 16f
        root.addView(prepTitle)
        btnPrepA = Button(this)
        btnPrepA.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        btnPrepA.setOnClickListener { ControlHandler.openSettings(this) }
        root.addView(btnPrepA)
        btnPrepT = Button(this)
        btnPrepT.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        btnPrepT.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 33) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTI_PREP)
            } else {
                try {
                    val i = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                    startActivity(i)
                } catch (_: Throwable) {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }
            }
        }
        root.addView(btnPrepT)
        btnPrepL = Button(this)
        btnPrepL.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        btnPrepL.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } catch (_: Throwable) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
        }
        root.addView(btnPrepL)
        btnPrepP = Button(this)
        btnPrepP.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        btnPrepP.setOnClickListener {
            try { etPin.requestFocus() } catch (_: Throwable) {}
        }
        root.addView(btnPrepP)
        val miTip = TextView(this)
        miTip.text = "请在本应用权限页手动打开：后台弹出界面、锁屏显示、自启动"
        miTip.textSize = 12f
        root.addView(miTip)
        btnPrepMi = Button(this)
        btnPrepMi.text = "小米专有权限 · 去设置"
        btnPrepMi.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        btnPrepMi.setOnClickListener {
            try {
                val i = Intent("miui.intent.action.APP_PERM_EDITOR")
                i.putExtra("extra_pkgname", packageName)
                startActivity(i)
            } catch (_: Throwable) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
        }
        root.addView(btnPrepMi)

        val appPrefs = getSharedPreferences(DeviceReg.PREFS, Context.MODE_PRIVATE)
        ControlHandler.init(applicationContext)

        val cbControl = CheckBox(this)
        cbControl.text = "允许被控制（关着时任何人不能控制，含管理员与配对码）"
        cbControl.isChecked = appPrefs.getBoolean(DeviceReg.KEY_ALLOW_CONTROL, DeviceReg.DEFAULT_ON)
        cbControl.setOnCheckedChangeListener { _, on ->
            appPrefs.edit().putBoolean(DeviceReg.KEY_ALLOW_CONTROL, on).apply()
            if (!on) ControlHandler.onControlSwitchOff()
            Logx.add(if (on) "允许被控制：开" else "允许被控制：关")
        }
        root.addView(cbControl)

        val cbWake = CheckBox(this)
        cbWake.text = "允许被远程唤醒"
        cbWake.isChecked = appPrefs.getBoolean(DeviceReg.KEY_ALLOW_WAKE, DeviceReg.DEFAULT_ON)
        root.addView(cbWake)
        val tvPinFp = TextView(this)
        tvPinFp.textSize = 12f
        try {
            val fp = PinCrypto.fingerprint(this)
            tvPinFp.text = if (fp.isNullOrEmpty()) "PIN 加密密钥指纹：未生成"
            else "PIN 加密密钥指纹：$fp"
        } catch (_: Throwable) {
            tvPinFp.text = "PIN 加密密钥指纹：未生成"
        }
        root.addView(tvPinFp)

        val etDevName = field("设备名（唤醒列表显示，最长30字）", false)
        etDevName.setText(DeviceReg.deviceName(this))
        root.addView(etDevName)
        cbWake.setOnCheckedChangeListener { _, on ->
            appPrefs.edit().putBoolean(DeviceReg.KEY_ALLOW_WAKE, on).apply()
            val nm = etDevName.text?.toString() ?: ""
            DeviceReg.setDeviceName(this, nm)
            if (on) {
                DeviceReg.registerAsync(this, false)
                Logx.add("允许被远程唤醒：开，已登记")
            } else {
                DeviceReg.registerAsync(this, true)
                Logx.add("允许被远程唤醒：关，已撤销")
            }
        }
        // 改名后若开关开着重新登记
        etDevName.setOnFocusChangeListener { _, has ->
            if (!has && cbWake.isChecked) {
                DeviceReg.setDeviceName(this, etDevName.text?.toString() ?: "")
                DeviceReg.registerAsync(this, false)
            }
        }

        val cbCall = CheckBox(this)
        cbCall.text = "允许被远程语音 / 视频通话"
        cbCall.isChecked = DeviceReg.isCallAllowed(this)
        root.addView(cbCall)
        val tipCall = TextView(this)
        tipCall.text = "开着时，同账号可以从控制页让本机直接开始语音或视频（会亮屏、开麦克风 / 摄像头，通知栏会显示）；默认开，需要先授权麦克风和摄像头。小米手机请在应用权限里打开『锁屏显示』『后台弹出界面』，否则锁屏时语音 / 视频无法接通"
        tipCall.textSize = 11f
        root.addView(tipCall)
        val btnAppPerm = Button(this)
        btnAppPerm.text = "打开本应用权限设置"
        btnAppPerm.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        btnAppPerm.setOnClickListener {
            try {
                try {
                    val mi = Intent("miui.intent.action.APP_PERM_EDITOR")
                    mi.setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity")
                    mi.putExtra("extra_pkgname", packageName)
                    startActivity(mi)
                } catch (e: Throwable) {
                    val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    i.data = Uri.parse("package:$packageName")
                    startActivity(i)
                }
            } catch (e: Throwable) {
                Logx.add("打开应用权限设置失败 ${e.javaClass.simpleName}")
            }
        }
        root.addView(btnAppPerm)
        cbCall.setOnCheckedChangeListener { _, on ->
            appPrefs.edit().putBoolean(DeviceReg.KEY_ALLOW_CALL, on).apply()
            Logx.add(if (on) "允许被远程语音/视频：开" else "允许被远程语音/视频：关")
            if (on) {
                val need = ArrayList<String>()
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.RECORD_AUDIO)
                if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.CAMERA)
                if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), REQ_CALL_PERM)
            }
        }

        val cbLive = CheckBox(this)
        cbLive.text = "实时连接（实验）"
        cbLive.isChecked = appPrefs.getBoolean(DeviceReg.KEY_LIVE_HOLD, false)
        cbLiveHold = cbLive
        root.addView(cbLive)
        val tipLive = TextView(this)
        tipLive.text = "锁屏时可能更快收到唤醒和消息，会稍微多耗一点电；仅在「允许被远程唤醒」开着时生效"
        tipLive.textSize = 11f
        root.addView(tipLive)
        val cbLiveCpu = CheckBox(this)
        cbLiveCpu.text = "保持 CPU 唤醒（耗电）"
        cbLiveCpu.isChecked = appPrefs.getBoolean(DeviceReg.KEY_LIVE_CPU, false)
        cbLiveCpuBox = cbLiveCpu
        root.addView(cbLiveCpu)
        val tipCpu = TextView(this)
        tipCpu.text = "灭屏也不让 CPU 深睡，最稳但明显更耗电；只在「实时连接」开着时生效"
        tipCpu.textSize = 11f
        root.addView(tipCpu)
        cbLive.setOnCheckedChangeListener { _, on ->
            if (suppressLiveCb) return@setOnCheckedChangeListener
            appPrefs.edit().putBoolean(DeviceReg.KEY_LIVE_HOLD, on).apply()
            Logx.add(if (on) "实时连接：开" else "实时连接：关")
        }
        cbLiveCpu.setOnCheckedChangeListener { _, on ->
            if (suppressLiveCb) return@setOnCheckedChangeListener
            appPrefs.edit().putBoolean(DeviceReg.KEY_LIVE_CPU, on).apply()
            Logx.add(if (on) "保持CPU唤醒：开" else "保持CPU唤醒：关")
        }

        val cbSched = CheckBox(this)
        cbSched.text = "定时启动"
        cbSched.isChecked = ScheduleHelper.isOn(this)
        cbSchedBox = cbSched
        root.addView(cbSched)
        val tipSched = TextView(this)
        tipSched.text = "开启后软件不常驻，只在定时启动的几分钟里工作；其余时间无法被远程唤醒，也收不到消息提醒"
        tipSched.textSize = 11f
        root.addView(tipSched)
        val etSchedH = field("定时间隔（小时，1～12，默认4）", false)
        etSchedH.inputType = InputType.TYPE_CLASS_NUMBER
        etSchedH.setText(ScheduleHelper.hours(this).toString())
        etSchedHours = etSchedH
        root.addView(etSchedH)
        val etSchedIdle = field("无事件自动关闭（分钟，2～30，默认5）", false)
        etSchedIdle.inputType = InputType.TYPE_CLASS_NUMBER
        etSchedIdle.setText(ScheduleHelper.idleMin(this).toString())
        etSchedIdleBox = etSchedIdle
        root.addView(etSchedIdle)
        val etSchedTimes = field("固定时刻（留空则按间隔，如 07:00,12:00,18:00）", false)
        etSchedTimes.inputType = InputType.TYPE_CLASS_TEXT
        etSchedTimes.setText(ScheduleHelper.timesRaw(this))
        etSchedTimesBox = etSchedTimes
        root.addView(etSchedTimes)
        val btnSaveTimes = button("保存定时设置") {
            val h = etSchedH.text?.toString()?.toIntOrNull() ?: 4
            val idle = etSchedIdle.text?.toString()?.toIntOrNull() ?: 5
            ScheduleHelper.setHours(this, h)
            ScheduleHelper.setIdleMin(this, idle)
            val raw = etSchedTimes.text?.toString() ?: ""
            if (!ScheduleHelper.setTimes(this, raw)) {
                Toast.makeText(this, "固定时刻格式不对", Toast.LENGTH_SHORT).show()
            } else {
                val shown = ScheduleHelper.timesRaw(this)
                etSchedTimes.setText(shown)
                if (ScheduleHelper.isOn(this)) ScheduleHelper.scheduleNext(this)
                Toast.makeText(this, "定时设置已保存", Toast.LENGTH_SHORT).show()
                Logx.add("定时设置已保存 间隔=${ScheduleHelper.hours(this)}h 空闲=${ScheduleHelper.idleMin(this)}m 时刻=${ScheduleHelper.timesRaw(this)}")
                refreshSchedUiFromPrefs()
            }
        }
        val rowSaveSched = LinearLayout(this)
        rowSaveSched.orientation = LinearLayout.HORIZONTAL
        rowSaveSched.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        rowSaveSched.addView(btnSaveTimes)
        root.addView(rowSaveSched)
        val tvSchedSummary = TextView(this)
        tvSchedSummary.textSize = 11f
        tvSchedSummaryRef = tvSchedSummary
        try {
            val (a, b, c) = SchedLog.summaryLines(this)
            tvSchedSummary.text = "$a\n$b\n$c"
        } catch (_: Throwable) {
            tvSchedSummary.text = "上次启动：无\n上次自动关闭：无\n下次闹钟：未知"
        }
        root.addView(tvSchedSummary)
        cbSched.setOnCheckedChangeListener { _, on ->
            if (suppressSchedCb) return@setOnCheckedChangeListener
            val h = etSchedH.text?.toString()?.toIntOrNull() ?: 4
            val idle = etSchedIdle.text?.toString()?.toIntOrNull() ?: 5
            ScheduleHelper.setHours(this, h)
            ScheduleHelper.setIdleMin(this, idle)
            val timesRaw = etSchedTimesBox?.text?.toString() ?: ""
            if (timesRaw.isNotEmpty() && !ScheduleHelper.setTimes(this, timesRaw)) {
                Toast.makeText(this, "格式不对", Toast.LENGTH_SHORT).show()
            }
            ScheduleHelper.setOn(this, on)
            Logx.add(if (on) "定时启动：开 间隔=${ScheduleHelper.hours(this)}h 空闲=${ScheduleHelper.idleMin(this)}m" else "定时启动：关")
            if (on) {
                try {
                    android.app.AlertDialog.Builder(this)
                        .setMessage("建议在系统设置里允许本应用「自启动」，否则部分机型到点可能无法拉起。")
                        .setPositiveButton("知道了", null)
                        .show()
                } catch (_: Throwable) {}
            }
        }

        val tvSplash = TextView(this)
        tvSplash.text = SplashStore.statusText(this)
        tvSplash.textSize = 12f
        tvSplashView = tvSplash
        root.addView(tvSplash)
        val rowSplash = LinearLayout(this)
        rowSplash.orientation = LinearLayout.HORIZONTAL
        rowSplash.addView(button("选择图片") {
            try {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "image/*"
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                @Suppress("DEPRECATION")
                startActivityForResult(i, REQ_SPLASH)
            } catch (e: Throwable) {
                Toast.makeText(this, "无法打开图片选择器", Toast.LENGTH_SHORT).show()
            }
        })
        rowSplash.addView(button("清除") {
            SplashStore.clear(this)
            tvSplash.text = SplashStore.statusText(this)
            Toast.makeText(this, "已清除启动图", Toast.LENGTH_SHORT).show()
        })
        rowSplash.addView(button("链接") {
            try {
                val et = android.widget.EditText(this)
                et.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
                et.setSingleLine(true)
                et.hint = "https://..."
                val cur = try { SplashLink.getUrl(this) } catch (_: Throwable) { "" }
                if (cur.isNotBlank()) et.setText(cur)
                val dlg = android.app.AlertDialog.Builder(this)
                    .setTitle("启动图链接")
                    .setView(et)
                    .setPositiveButton("确定", null)
                    .setNegativeButton("取消", null)
                    .create()
                dlg.setOnShowListener {
                    dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val u = et.text?.toString()?.trim() ?: ""
                        if (!u.startsWith("http://") && !u.startsWith("https://")) {
                            Toast.makeText(this, "链接必须以 http 或 https 开头", Toast.LENGTH_SHORT).show()
                            return@setOnClickListener
                        }
                        dlg.dismiss()
                        Toast.makeText(this, "正在下载", Toast.LENGTH_SHORT).show()
                        SplashLink.fetchNow(this, u) { ok, msg ->
                            try {
                                if (ok) {
                                    if (msg == "未变化") {
                                        Toast.makeText(this, "启动图未变化", Toast.LENGTH_SHORT).show()
                                    } else {
                                        Toast.makeText(this, "启动图已更新 $msg", Toast.LENGTH_SHORT).show()
                                    }
                                } else {
                                    Toast.makeText(this, "下载失败：$msg", Toast.LENGTH_SHORT).show()
                                }
                                tvSplashView?.text = SplashStore.statusText(this)
                            } catch (_: Throwable) {}
                        }
                    }
                }
                dlg.show()
            } catch (e: Throwable) {
                Toast.makeText(this, "无法打开", Toast.LENGTH_SHORT).show()
                Logx.add("启动图链接弹窗失败 ${e.javaClass.simpleName}")
            }
        })
        root.addView(rowSplash)

        val pinTip = TextView(this)
        pinTip.text = "远程唤醒解锁 PIN（仅 6 位数字，Keystore 加密保存，不写日志）"
        pinTip.textSize = 12f
        root.addView(pinTip)
        etPin = field("解锁 PIN（6 位）", true)
        etPin.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        etPin.imeOptions = EditorInfo.IME_ACTION_DONE
        if (Build.VERSION.SDK_INT >= 26) {
            etPin.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        etPin.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                pageScroll.post {
                    try { pageScroll.smoothScrollTo(0, etPin.top) } catch (_: Throwable) {}
                }
            }
        }
        root.addView(etPin)
        val pinRow = LinearLayout(this)
        pinRow.orientation = LinearLayout.HORIZONTAL
        pinRow.addView(button("保存 PIN") {
            val p = etPin.text?.toString() ?: ""
            if (PinStore.save(this, p)) {
                etPin.setText("")
                Toast.makeText(this, "PIN 已加密保存", Toast.LENGTH_SHORT).show()
                Logx.add("PIN 已保存（不写内容）")
            } else {
                Toast.makeText(this, "请输入 6 位数字", Toast.LENGTH_SHORT).show()
            }
        })
        pinRow.addView(button("清除 PIN") {
            PinStore.clear(this)
            etPin.setText("")
            Toast.makeText(this, "已清除", Toast.LENGTH_SHORT).show()
            Logx.add("PIN 已清除")
        })
        root.addView(pinRow)

        tvStatus = TextView(this)
        tvStatus.textSize = 13f
        root.addView(tvStatus)

        tvLog = TextView(this)
        tvLog.textSize = 12f
        tvLog.typeface = android.graphics.Typeface.MONOSPACE
        tvLog.setTextIsSelectable(true)
        scroll = ScrollView(this)
        scroll.addView(tvLog)
        // 固定高度，避免占满剩余空间导致 PIN 被挤出屏外；外层 pageScroll 负责整页滚动
        scroll.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(200))
        // 嵌套滚动：手指在日志区时禁止外层抢事件
        scroll.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN ->
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL ->
                    v.parent?.requestDisallowInterceptTouchEvent(false)
            }
            false
        }
        root.addView(scroll)

        pageScroll = ScrollView(this)
        pageScroll.isFillViewport = true
        pageScroll.addView(root)
        try {
            // 不设透明状态栏，保持主题默认色，图标可见
            pageScroll.fitsSystemWindows = true
            var lastInsetTop = -1
            pageScroll.setOnApplyWindowInsetsListener { v, insets ->
                val top = if (android.os.Build.VERSION.SDK_INT >= 30) {
                    insets.getInsets(android.view.WindowInsets.Type.statusBars()).top
                } else {
                    @Suppress("DEPRECATION")
                    insets.systemWindowInsetTop
                }
                v.setPadding(v.paddingLeft, top, v.paddingRight, v.paddingBottom)
                if (top != lastInsetTop) {
                    lastInsetTop = top
                    try { Logx.add("[设置页边距] top=$top") } catch (_: Throwable) {}
                }
                insets
            }
        } catch (_: Throwable) {}
        setContentView(pageScroll)
        refreshPrepChecklist()
        try {
            if (DeviceReg.isCallAllowed(this)) {
                val need = ArrayList<String>()
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.RECORD_AUDIO)
                if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.CAMERA)
                val asked = appPrefs.getBoolean("call_perm_asked", false)
                if (need.isNotEmpty() && !asked) {
                    appPrefs.edit().putBoolean("call_perm_asked", true).apply()
                    requestPermissions(need.toTypedArray(), REQ_CALL_PERM)
                    Logx.add("通话权限：首次请求 " + need.joinToString(","))
                }
            }
        } catch (e: Throwable) {
            Logx.add("通话权限检查失败 ${e.javaClass.simpleName}")
        }
        handleWakeIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent != null) handleWakeIntent(intent)
    }

    /** 远程唤醒：extras wake_room + auto=true + 可选 wake_q */
    private fun handleWakeIntent(intent: Intent) {
        val auto = intent.getBooleanExtra("auto", false)
        val room = intent.getStringExtra("wake_room") ?: ""
        val wq = intent.getIntExtra("wake_q", -1)
        val wm = intent.getStringExtra("wake_mode") ?: ""
        val wfps = intent.getIntExtra("wake_fps", 30)
        val wfacing = intent.getStringExtra("wake_facing") ?: "front"
        // 立刻清掉，避免从最近任务重开或旋转时再次自动共享
        if (auto || room.isNotEmpty() || intent.hasExtra("wake_q")) {
            intent.removeExtra("auto")
            intent.removeExtra("wake_room")
            intent.removeExtra("wake_q")
            intent.removeExtra("wake_mode")
            intent.removeExtra("wake_fps")
            intent.removeExtra("wake_facing")
            setIntent(intent)
        }
        if (!auto || room.isEmpty()) return
        autoMode = true
        pendingWakeQ = if (wq in 0..2) wq else -1
        pendingCallMode = when (wm) { "a" -> 1; "v" -> 2; else -> 0 }
        pendingFps = if (wfps == 30 || wfps == 45 || wfps == 60) wfps else 30
        pendingFacing = if (wfacing == "back") "back" else "front"
        RemoteLog.line(this, "MainActivity auto room=${room.take(10)}…")
        // 读已存 cfg；为空时回退 app_prefs.video_url
        val prefs = getSharedPreferences("cfg", Context.MODE_PRIVATE)
        var url = prefs.getString("url", "") ?: ""
        if (url.isEmpty()) {
            val ap = getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            url = ap.getString("video_url", "") ?: ""
        }
        if (url.isEmpty()) {
            Logx.add("没有存过网页地址")
            RemoteLog.line(this, "没有存过网页地址")
            autoMode = false
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            Logx.add("缺通知权限")
            RemoteLog.line(this, "缺通知权限")
            autoMode = false
            return
        }
        if (ShareService.running) {
            if (ShareService.currentRoom.equals(room, ignoreCase = true)) {
                RemoteLog.line(this, "已在共享同一房间")
                autoMode = false
                return
            }
            startService(Intent(this, ShareService::class.java).setAction(ShareService.ACTION_STOP))
            // 稍后再开
            window.decorView.postDelayed({ startAutoShare(url, room, prefs) }, 800)
            return
        }
        startAutoShare(url, room, prefs)
    }

    private fun startAutoShare(url: String, room: String, prefs: android.content.SharedPreferences) {
        etUrl.setText(url)
        etAuth.setText(prefs.getString("auth", "") ?: "")
        etRoom.setText(room)
        // 档位：唤醒指定优先，否则用手机保存的；不写回 cfg.quality
        val savedQ = prefs.getInt("quality", 0).coerceIn(0, qualityNames.size - 1)
        val q = if (pendingWakeQ in 0..2) pendingWakeQ else savedQ
        // 界面下拉框仍显示手机保存的，避免把唤醒档位存下来
        spQuality.setSelection(savedQ)
        val src = if (pendingWakeQ in 0..2) "唤醒指定" else "手机保存"
        RemoteLog.line(this, "清晰度=${qualityNames[q]} 来源=$src")
        val raw = url.trim()
        val uri = Uri.parse(if (raw.startsWith("http")) raw else "https://$raw")
        val host = uri.authority
        if (host.isNullOrEmpty()) {
            Logx.add("网页地址不对")
            autoMode = false
            return
        }
        pendingBase = (uri.scheme ?: "https") + "://" + host
        val authFromUrl = uri.getQueryParameter("auth")
        pendingAuth = when {
            !authFromUrl.isNullOrEmpty() -> authFromUrl
            else -> {
                val a = prefs.getString("auth", "") ?: ""
                if (a.isNotEmpty()) a else etAuth.text.toString().trim()
            }
        }
        pendingRoom = room
        // 保存 url/auth/room，但不改 quality
        prefs.edit()
            .putString("url", raw)
            .putString("auth", pendingAuth)
            .putString("room", pendingRoom)
            .apply()
        // 记下本次实际档位供 onActivityResult 使用
        pendingWakeQ = q
        if (pendingCallMode != 0) {
            startCallFromWake(q)
            return
        }
        launchCapture()
    }

    /** 远程语音 / 视频：不需要录屏授权，界面可见时直接启动 ShareService 的通话模式。 */
    private fun startCallFromWake(q: Int) {
        val video = pendingCallMode == 2
        pendingCallMode = 0
        pendingWakeQ = -1
        autoMode = false
        val missing = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) missing.add("麦克风")
        if (video && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) missing.add("摄像头")
        if (missing.isNotEmpty()) {
            val m = "通话缺权限：" + missing.joinToString("、") + "，请先在应用里打开「允许被远程语音 / 视频通话」并授权"
            Logx.add(m)
            RemoteLog.line(this, m)
            return
        }
        val svc = Intent(this, ShareService::class.java)
            .setAction(ShareService.ACTION_CALL)
            .putExtra("base", pendingBase)
            .putExtra("auth", pendingAuth)
            .putExtra("room", pendingRoom)
            .putExtra("short", qualityShort[q])
            .putExtra("kbps", qualityKbps[q])
            .putExtra("video", video)
            .putExtra("fps", pendingFps)
            .putExtra("facing", pendingFacing)
        Logx.add("开始" + (if (video) "视频" else "语音") + "通话：房间「" + pendingRoom + "」（唤醒）")
        startForegroundService(svc)
        backAfterWake = true
        wakeShareStartedAt = System.currentTimeMillis()
        uiHandler.postDelayed({ maybeBackAfterWake("call+800ms") }, 800L)
    }

    override fun onResume() {
        super.onResume()
        liveUi = java.lang.ref.WeakReference(this)
        visible = true
        try {
            if (ScheduleHelper.isOn(this)) ScheduleHelper.ensureScheduled(this)
            PollService.noteUserPresent()
        } catch (_: Throwable) {}
        ControlHandler.addStateListener(stateListener)
        refreshPrepChecklist()
        maybeBackAfterWake("onResume")
        tvLog.text = Logx.all() + "\n"
        scrollToEnd()
        updateStatus()
        Logx.listener = { line ->
            runOnUiThread {
                val stick = isNearBottom()
                tvLog.append(line + "\n")
                if (stick) scrollToEnd()
                updateStatus()
            }
        }
    }

    override fun onDestroy() {
        if (liveUi?.get() === this) liveUi = null
        super.onDestroy()
    }

    override fun onPause() {
        visible = false
        Logx.listener = null
        ControlHandler.removeStateListener(stateListener)
        super.onPause()
    }

    private fun updateStatus() {
        val sb = StringBuilder()
        sb.append(if (ShareService.running) "状态：共享中" else "状态：未共享")
        val code = RtcSession.pairCode
        if (code.isNotEmpty()) {
            sb.append("\n配对码：").append(code)
        }
        if (ControlHandler.isGranted()) {
            sb.append("\n控制：已授权（可随时点“撤销控制”）")
        } else {
            sb.append("\n控制：未授权")
        }
        if (ControlHandler.isLocked()) {
            sb.append("\n控制已锁定（输错次数过多），点“重置控制锁”后才能再次授权")
        }
        if (!ControlHandler.serviceEnabled()) {
            sb.append("\n无障碍服务未开启")
        }
        tvStatus.text = sb.toString()
        tvStatus.textSize = if (code.isNotEmpty()) 18f else 13f
    }

    @Volatile private var suppressLiveCb = false

    private var tvSchedSummaryRef: TextView? = null
    private var tvSplashView: TextView? = null

    private fun refreshSchedUiFromPrefs() {
        try {
            suppressSchedCb = true
            try {
                cbSchedBox?.isChecked = ScheduleHelper.isOn(this)
                etSchedHours?.setText(ScheduleHelper.hours(this).toString())
                etSchedIdleBox?.setText(ScheduleHelper.idleMin(this).toString())
                etSchedTimesBox?.setText(ScheduleHelper.timesRaw(this))
            } finally {
                suppressSchedCb = false
            }
            try {
                val (a, b, c) = SchedLog.summaryLines(this)
                tvSchedSummaryRef?.text = "$a\n$b\n$c"
            } catch (_: Throwable) {}
        } catch (_: Throwable) {
            suppressSchedCb = false
        }
    }

    private fun refreshLiveSwitchesFromPrefs() {
        try {
            val appPrefs = getSharedPreferences(DeviceReg.PREFS, Context.MODE_PRIVATE)
            val hold = appPrefs.getBoolean(DeviceReg.KEY_LIVE_HOLD, false)
            val cpu = appPrefs.getBoolean(DeviceReg.KEY_LIVE_CPU, false)
            suppressLiveCb = true
            try {
                cbLiveHold?.isChecked = hold
                cbLiveCpuBox?.isChecked = cpu
            } finally {
                suppressLiveCb = false
            }
        } catch (_: Throwable) {
            suppressLiveCb = false
        }
    }

    private fun isNearBottom(): Boolean {
        return try {
            val child = scroll.getChildAt(0) ?: return true
            val gap = child.bottom - (scroll.height + scroll.scrollY)
            gap <= dp(48)
        } catch (_: Throwable) {
            true
        }
    }

    private fun scrollToEnd() {
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    // ----- 开始 -----

    private var pendingBase = ""
    private var pendingAuth = ""
    private var pendingRoom = ""

    private fun onStartClicked() {
        if (ShareService.running) {
            Toast.makeText(this, "已经在共享中", Toast.LENGTH_SHORT).show()
            return
        }
        autoMode = false
        val raw = etUrl.text.toString().trim()
        if (raw.isEmpty()) {
            Toast.makeText(this, "请填网页地址", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = Uri.parse(if (raw.startsWith("http")) raw else "https://" + raw)
        val host = uri.authority
        if (host.isNullOrEmpty()) {
            Toast.makeText(this, "网页地址不对", Toast.LENGTH_SHORT).show()
            return
        }
        pendingBase = (uri.scheme ?: "https") + "://" + host
        pendingAuth = uri.getQueryParameter("auth") ?: etAuth.text.toString().trim()
        pendingRoom = uri.getQueryParameter("room") ?: etRoom.text.toString().trim()
        if (pendingRoom.isEmpty()) {
            Toast.makeText(this, "请填房间号", Toast.LENGTH_SHORT).show()
            return
        }
        etAuth.setText(pendingAuth)
        etRoom.setText(pendingRoom)
        getSharedPreferences("cfg", Context.MODE_PRIVATE).edit()
            .putString("url", raw)
            .putString("auth", pendingAuth)
            .putString("room", pendingRoom)
            .putInt("quality", spQuality.selectedItemPosition)
            .apply()

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTI)
        } else {
            launchCapture()
        }
    }

    private fun refreshPrepChecklist() {
        if (!::btnPrepA.isInitialized) return
        val a = ControlHandler.serviceEnabled()
        btnPrepA.text = if (a) "无障碍服务 · 已开" else "无障碍服务 · 未开启，点此开启"
        val tOk = try { NotificationManagerCompat.from(this).areNotificationsEnabled() } catch (_: Throwable) { false }
        btnPrepT.text = if (tOk) "通知权限 · 已开" else "通知权限 · 未开启，点此开启"
        val lOk = Settings.canDrawOverlays(this)
        btnPrepL.text = if (lOk) "悬浮窗权限 · 已开" else "悬浮窗权限 · 未开启，点此开启"
        val pOk = PinStore.has(this)
        btnPrepP.text = if (pOk) "解锁 PIN · 已保存" else "解锁 PIN · 未保存，点此设置"
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQ_NOTI -> launchCapture()
            REQ_NOTI_PREP -> refreshPrepChecklist()
            REQ_CALL_PERM -> Logx.add("通话权限：" + permissions.indices.joinToString("，") { permissions[it].substringAfterLast('.') + if (grantResults.getOrNull(it) == PackageManager.PERMISSION_GRANTED) "已授权" else "被拒绝" })
        }
    }

    private fun launchCapture() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        // 安卓 14 以上系统弹窗默认可以选“共享单个应用”，只选一个应用时共享的是那个应用的窗口，应用一关就停；
        // 这里要求只能共享整个屏幕（低版本系统本来就只有整个屏幕）
        val captureIntent: Intent = if (Build.VERSION.SDK_INT >= 34) {
            mpm.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        @Suppress("DEPRECATION")
        startActivityForResult(captureIntent, REQ_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SPLASH) {
            if (resultCode == RESULT_OK && data?.data != null) {
                val uri = data.data!!
                try {
                    contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Throwable) {}
                try {
                    val i = Intent(this, CropActivity::class.java)
                    i.data = uri
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    startActivityForResult(i, REQ_CROP)
                } catch (e: Throwable) {
                    Toast.makeText(this, "无法打开裁剪", Toast.LENGTH_SHORT).show()
                    Logx.add("启动图裁剪打开失败 ${e.javaClass.simpleName}")
                }
            }
            return
        }
        if (requestCode == REQ_CROP) {
            if (resultCode == RESULT_OK) {
                val info = SplashStore.statusText(this).replace("启动图：已设置 ", "")
                Toast.makeText(this, "启动图已保存 $info", Toast.LENGTH_SHORT).show()
                Logx.add("启动图已保存 $info")
                try { tvSplashView?.text = SplashStore.statusText(this) } catch (_: Throwable) {}
            }
            return
        }
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            Logx.add("已取消屏幕共享授权")
            return
        }
        val q = if (autoMode && pendingWakeQ in 0..2) {
            pendingWakeQ
        } else {
            spQuality.selectedItemPosition.coerceIn(0, qualityNames.size - 1)
        }
        val svc = Intent(this, ShareService::class.java)
            .setAction(ShareService.ACTION_START)
            .putExtra("data", data)
            .putExtra("base", pendingBase)
            .putExtra("auth", pendingAuth)
            .putExtra("room", pendingRoom)
            .putExtra("short", qualityShort[q])
            .putExtra("kbps", qualityKbps[q])
            .putExtra("wake", autoMode)
        val wasWake = autoMode
        Logx.add("开始共享：房间「" + pendingRoom + "」，清晰度 " + qualityNames[q] + if (wasWake) "（唤醒）" else "")
        autoMode = false
        pendingWakeQ = -1
        startForegroundService(svc)
        if (wasWake) {
            backAfterWake = true
            wakeShareStartedAt = System.currentTimeMillis()
            Logx.add("唤醒共享：已置 backAfterWake，等待 onResume 退后台")
            // 保底：onResume 未触发时 500ms 后再试一次
            uiHandler.postDelayed({ maybeBackAfterWake("onActivityResult+500ms") }, 500L)
        }
    }

    /**
     * 唤醒共享成功后尽量退回用户原来的界面。
     * 只执行一次；1 秒后检查 visible 是否真的变成 false。
     */
    private fun maybeBackAfterWake(from: String) {
        if (!backAfterWake) return
        if (!ShareService.running) {
            Logx.add("唤醒共享：退后台跳过（ShareService 未运行）from=$from")
            return
        }
        backAfterWake = false
        Logx.add("唤醒共享：调用 moveTaskToBack from=$from")
        try {
            val ok = moveTaskToBack(true)
            Logx.add("唤醒共享：moveTaskToBack 返回 $ok from=$from")
        } catch (e: Throwable) {
            Logx.add("唤醒共享：moveTaskToBack 异常 ${e.javaClass.simpleName}: ${e.message}")
        }
        uiHandler.postDelayed({
            if (!visible) {
                Logx.add("唤醒共享：已退回后台")
            } else {
                Logx.add("唤醒共享：退回后台未生效（1秒后仍可见）")
            }
        }, 1000L)
    }
}
