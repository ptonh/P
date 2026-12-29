package com.phoneshare.app

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.MediaStreamTrack
import org.webrtc.VideoCapturer
import org.webrtc.audio.JavaAudioDeviceModule
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 手机共享屏幕（M2）：手机当 offerer（创建房间），网页当 answerer（加入）。
 * 信令沿用 Worker 的 /join /put /poll /leave；控制通道沿用 negotiated id=0 的 "ctl"。
 * 观看者离开后自动重新等待下一个观看者，屏幕采集不中断。
 */
class RtcSession(
    private val ctx: Context,
    private val cfg: Cfg,
    private val projData: Intent?,
    private val stopWhenPeerLeft: Boolean = false,
    private val onViewer: ((Boolean) -> Unit)? = null,
    /** 0 = 共享屏幕；1 = 语音（麦克风）；2 = 视频（麦克风 + 摄像头）。语音和视频只差有没有摄像头。 */
    private val callMode: Int = MODE_SCREEN,
    private val onFinished: (String) -> Unit
) {
    companion object {
        const val FPS = 30
        const val MODE_SCREEN = 0
        const val MODE_VOICE = 1
        const val MODE_VIDEO = 2
        @Volatile
        private var factoryInited = false
        @Volatile
        var pairCode: String = ""
    }

    // 每一次“等一个观看者 → 连接 → 观看者离开”的状态
    private class Sess(val cid: String) {
        val cands = JSONArray()
        @Volatile var gatherDone = false
        @Volatile var hasRelay = false
        @Volatile var dirty = false
        @Volatile var iceState = ""
        @Volatile var dcOpen = false
        @Volatile var active = false
        @Volatile var lastRx = System.currentTimeMillis()
        @Volatile var peerBye = false
        @Volatile var peerAway = false
        @Volatile var disconnectedAt = 0L
        var ver = 1
        var offer: JSONObject? = null
        var lastPutAt = 0L
        var answered = false
        var peerCid = ""
        var peerCandCount = 0
        var lastBytes = -1.0
        var lastBytesAt = 0L
    }

    @Volatile private var closed = false
    @Volatile private var finishReason: String? = null
    private var thread: Thread? = null

    // 整个共享期间一直存在的媒体对象
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var capturer: VideoCapturer? = null
    private var audioModule: JavaAudioDeviceModule? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var helper: SurfaceTextureHelper? = null
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private var capW = 0
    private var capH = 0
    @Volatile private var camLost = false
    @Volatile private var camSentLost = false
    @Volatile private var camLostLogKey = ""
    private var lastCamRetryAt = 0L
    private var camRetryFailCount = 0
    private var lastCamRetryLogAt = 0L
    @Volatile private var camCaptureOn = false
    @Volatile private var curChan: DataChannel? = null

    private fun sendScr() {
        sendDc(curChan, "scr:{\"w\":" + capW + ",\"h\":" + capH + "}")
    }

    fun start() {
        val t = Thread { runAll() }
        t.name = "share-main"
        thread = t
        t.start()
    }

    fun stop(reason: String) {
        if (finishReason == null) finishReason = reason
        closed = true
    }

    private fun sleepMs(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
        }
    }

    private fun runAll() {
        var reason = "已结束"
        try {
            initMedia()
            while (!closed) {
                val r = runSession()
                if (r != "peer-left") {
                    reason = r
                    break
                }
                if (stopWhenPeerLeft) {
                    reason = "唤醒发起的共享：观看端离开，已停止"
                    Logx.add(reason)
                    break
                }
                if (!closed) {
                    Logx.add("观看端已离开，重新等待新的观看者…")
                    sleepMs(1500)
                }
            }
        } catch (e: Throwable) {
            reason = "出错: " + e.javaClass.simpleName + ": " + e.message
            Logx.add(reason)
        } finally {
            cleanupAll()
            val fr = finishReason
            onFinished(if (fr != null) fr else reason)
        }
    }

    // ---------------------------------------------------------------- 屏幕采集

    private fun realSize(): Pair<Int, Int> {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        return Pair(dm.widthPixels, dm.heightPixels)
    }

    private fun captureSize(): Pair<Int, Int> {
        val real = realSize()
        val rw = real.first
        val rh = real.second
        val shortSide = minOf(rw, rh)
        var w = rw
        var h = rh
        val target = cfg.shortSide
        if (target > 0 && target < shortSide) {
            val s = target.toDouble() / shortSide.toDouble()
            w = (rw * s).toInt()
            h = (rh * s).toInt()
        }
        w -= w % 2
        h -= h % 2
        return Pair(w, h)
    }

    private fun initMedia() {
        if (!factoryInited) {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(ctx.applicationContext)
                    .createInitializationOptions()
            )
            factoryInited = true
        }
        val eglBase = EglBase.create()
        egl = eglBase
        val enc = DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true)
        val dec = DefaultVideoDecoderFactory(eglBase.eglBaseContext)
        val fb = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(enc)
            .setVideoDecoderFactory(dec)
        if (callMode != MODE_SCREEN) {
            // 通话：要采集麦克风、播放对方的声音（原生会自动播放收到的音频轨道）
            val adm = JavaAudioDeviceModule.builder(ctx.applicationContext)
                .setUseHardwareAcousticEchoCanceler(true)
                .setUseHardwareNoiseSuppressor(true)
                .createAudioDeviceModule()
            audioModule = adm
            fb.setAudioDeviceModule(adm)
        }
        val f = fb.createPeerConnectionFactory()
        factory = f
        if (callMode != MODE_SCREEN) {
            initCallMedia(f, eglBase)
            return
        }
        val src = f.createVideoSource(true)
        source = src
        val h = SurfaceTextureHelper.create("ScreenCap", eglBase.eglBaseContext)
        helper = h
        val shareStartAt = SystemClock.elapsedRealtime()
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                val elapsed = SystemClock.elapsedRealtime() - shareStartAt
                var interactive = false
                var locked = false
                var fg = "未知"
                try {
                    val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                    interactive = pm.isInteractive
                } catch (_: Throwable) {}
                try {
                    val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
                    locked = km.isKeyguardLocked
                } catch (_: Throwable) {}
                try {
                    val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                    @Suppress("DEPRECATION")
                    val tasks = am.getRunningTasks(1)
                    if (tasks != null && tasks.isNotEmpty()) {
                        fg = tasks[0].topActivity?.packageName ?: "未知"
                    }
                } catch (_: Throwable) {}
                Logx.add("系统停止了屏幕采集 elapsed=${elapsed}ms interactive=$interactive locked=$locked fg=$fg")
                stop("系统停止了屏幕采集")
            }
        }
        val cap = ScreenCapturerAndroid(projData ?: throw RuntimeException("缺少屏幕共享授权"), cb)
        capturer = cap
        cap.initialize(h, ctx.applicationContext, src.capturerObserver)
        val size = captureSize()
        capW = size.first
        capH = size.second
        cap.startCapture(capW, capH, FPS)
        val tr = f.createVideoTrack("screen0", src)
        tr.setEnabled(true)
        track = tr
        Logx.add("屏幕采集已开始：" + capW + "×" + capH + " @" + FPS + "fps，码率上限 " + cfg.maxKbps + " kbps")
    }

    /** 通话媒体：麦克风必有；视频再加摄像头（打不开就退回只有语音）。 */
    private fun initCallMedia(f: PeerConnectionFactory, eglBase: EglBase) {
        val asrc = f.createAudioSource(MediaConstraints())
        audioSource = asrc
        val at = f.createAudioTrack("mic0", asrc)
        at.setEnabled(true)
        audioTrack = at
        Logx.add("麦克风采集已准备（" + (if (callMode == MODE_VIDEO) "视频" else "语音") + "通话）")
        if (callMode != MODE_VIDEO) return
        try {
            val en = Camera2Enumerator(ctx.applicationContext)
            val names = en.deviceNames
            val wantBack = cfg.facing == "back"
            val name = names.firstOrNull { if (wantBack) en.isBackFacing(it) else en.isFrontFacing(it) }
                ?: names.firstOrNull { en.isFrontFacing(it) } ?: names.firstOrNull()
            if (name == null) {
                Logx.add("没有可用的摄像头，改为只有语音")
                return
            }
            val events = object : CameraVideoCapturer.CameraEventsHandler {
                private fun markLost(ev: String, err: String?) {
                    val key = ev + "|" + (err ?: "")
                    if (camLost && camLostLogKey == key) return
                    camLost = true
                    camLostLogKey = key
                    try { Logx.add("摄像头事件 $ev" + (if (err.isNullOrEmpty()) "" else " $err")) } catch (_: Throwable) {}
                }
                override fun onCameraError(errorDescription: String?) { markLost("onCameraError", errorDescription) }
                override fun onCameraDisconnected() { markLost("onCameraDisconnected", null) }
                override fun onCameraFreezed(errorDescription: String?) { markLost("onCameraFreezed", errorDescription) }
                override fun onCameraOpening(cameraName: String?) {}
                override fun onFirstFrameAvailable() {
                    if (camLost) {
                        camLost = false
                        camLostLogKey = ""
                        camRetryFailCount = 0
                        try { Logx.add("摄像头已恢复") } catch (_: Throwable) {}
                    }
                }
                override fun onCameraClosed() { markLost("onCameraClosed", null) }
            }
            // 带倍率的采集器（Camera2 CONTROL_ZOOM_RATIO）：控制端可以远程调倍率（手机上没人时用）；
            // 摄像头丢失 / 恢复仍通过 events 通知，下面的自动重试逻辑不变
            val zc = ZoomCameraCapturer(ctx.applicationContext, en.isFrontFacing(name), true)
            zc.events = events
            val cap: VideoCapturer = zc
            val h = SurfaceTextureHelper.create("CamCap", eglBase.eglBaseContext)
            helper = h
            val src = f.createVideoSource(false)
            source = src
            cap.initialize(h, ctx.applicationContext, src.capturerObserver)
            val hh = if (cfg.shortSide in 360..1080) cfg.shortSide else 720
            var ww = hh * 16 / 9
            ww -= ww % 2
            val fps = if (cfg.fps in 15..60) cfg.fps else FPS
            cap.startCapture(ww, hh, fps)
            capturer = cap
            capW = ww
            capH = hh
            camCaptureOn = true
            camLost = false
            camSentLost = false
            val tr = f.createVideoTrack("cam0", src)
            tr.setEnabled(true)
            track = tr
            Logx.add("摄像头采集已开始（" + (if (wantBack) "后置" else "前置") + "）：" + ww + "×" + hh + " @" + fps + "fps，码率上限 " + cfg.maxKbps + " kbps")
        } catch (e: Throwable) {
            Logx.add("摄像头打开失败，改为只有语音: " + e.message)
            try { capturer?.stopCapture() } catch (_: Throwable) {}
            try { capturer?.dispose() } catch (_: Throwable) {}
            capturer = null
            track = null
        }
    }

    private fun checkOrientation() {
        val size = captureSize()
        if (size.first != capW || size.second != capH) {
            capW = size.first
            capH = size.second
            try {
                capturer?.changeCaptureFormat(capW, capH, FPS)
                Logx.add("屏幕方向变化，采集尺寸改为 " + capW + "×" + capH)
                sendScr()
            } catch (e: Throwable) {
                Logx.add("调整采集尺寸失败: " + e.message)
            }
        }
    }

    private fun cleanupAll() {
        try { MarkOverlay.hide() } catch (_: Throwable) {}
        try { capturer?.stopCapture() } catch (e: Throwable) {}
        try { capturer?.dispose() } catch (e: Throwable) {}
        try { track?.dispose() } catch (e: Throwable) {}
        try { source?.dispose() } catch (e: Throwable) {}
        try { helper?.dispose() } catch (e: Throwable) {}
        try { audioTrack?.dispose() } catch (e: Throwable) {}
        try { audioSource?.dispose() } catch (e: Throwable) {}
        try { factory?.dispose() } catch (e: Throwable) {}
        try { audioModule?.release() } catch (e: Throwable) {}
        try { egl?.release() } catch (e: Throwable) {}
    }

    // ---------------------------------------------------------------- 中继配置

    private fun fetchIce(): List<PeerConnection.IceServer> {
        val out = ArrayList<PeerConnection.IceServer>()
        try {
            var url = cfg.base + "/ice-servers?resolve=1"
            if (cfg.auth.isNotEmpty()) url += "&auth=" + URLEncoder.encode(cfg.auth, "UTF-8")
            val j = JSONObject(Http.request("GET", url, null))
            val groups = j.optJSONArray("groups")
            val seen = HashSet<String>()
            var turnCount = 0
            if (groups != null) {
                for (gi in 0 until minOf(groups.length(), 2)) {
                    val g = groups.getJSONObject(gi)
                    val arr = g.optJSONArray("iceServers") ?: continue
                    for (i in 0 until arr.length()) {
                        val s = arr.getJSONObject(i)
                        val urls = ArrayList<String>()
                        val u = s.opt("urls")
                        if (u is JSONArray) {
                            for (k in 0 until u.length()) urls.add(u.getString(k))
                        } else if (u is String) {
                            urls.add(u)
                        }
                        if (urls.isEmpty()) continue
                        val key = urls.joinToString(",") + "|" + s.optString("username")
                        if (!seen.add(key)) continue
                        val b = PeerConnection.IceServer.builder(urls)
                        if (s.has("username")) b.setUsername(s.optString("username"))
                        if (s.has("credential")) b.setPassword(s.optString("credential"))
                        out.add(b.createIceServer())
                        for (x in urls) if (x.startsWith("turn")) turnCount++
                    }
                }
            }
            Logx.add("中继配置：" + out.size + " 组服务器，其中 TURN 地址 " + turnCount + " 个")
        } catch (e: Exception) {
            Logx.add("获取中继配置失败: " + e.message + "；改用公共 STUN（跨网络可能连不上）")
        }
        if (out.isEmpty()) {
            out.add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
        }
        return out
    }

    // ---------------------------------------------------------------- SDP 同步小工具

    private fun createOffer(pc: PeerConnection): SessionDescription {
        val latch = CountDownLatch(1)
        var res: SessionDescription? = null
        var err = ""
        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(d: SessionDescription?) {
                res = d
                latch.countDown()
            }
            override fun onSetSuccess() {}
            override fun onCreateFailure(e: String?) {
                err = e ?: ""
                latch.countDown()
            }
            override fun onSetFailure(e: String?) {}
        }, MediaConstraints())
        if (!latch.await(10, TimeUnit.SECONDS)) throw RuntimeException("创建 offer 超时")
        return res ?: throw RuntimeException("创建 offer 失败: " + err)
    }

    private fun setSdp(local: Boolean, pc: PeerConnection, d: SessionDescription) {
        val latch = CountDownLatch(1)
        var err: String? = null
        val o = object : SdpObserver {
            override fun onCreateSuccess(x: SessionDescription?) {}
            override fun onSetSuccess() {
                latch.countDown()
            }
            override fun onCreateFailure(e: String?) {}
            override fun onSetFailure(e: String?) {
                err = e ?: "未知错误"
                latch.countDown()
            }
        }
        if (local) pc.setLocalDescription(o, d) else pc.setRemoteDescription(o, d)
        if (!latch.await(10, TimeUnit.SECONDS)) throw RuntimeException("设置描述超时")
        val e = err
        if (e != null) throw RuntimeException("设置描述失败: " + e)
    }

    /** degradationPreference = MAINTAIN_FRAMERATE。用反射设置：个别 SDK 版本没有这个字段，没有就跳过，不影响编译和通话。 */
    private fun setMaintainFramerate(p: org.webrtc.RtpParameters): Boolean {
        return try {
            val field = org.webrtc.RtpParameters::class.java.getField("degradationPreference")
            val enumCls = Class.forName("org.webrtc.RtpParameters\$DegradationPreference")
            val v = enumCls.enumConstants!!.first { (it as Enum<*>).name == "MAINTAIN_FRAMERATE" }
            field.set(p, v)
            true
        } catch (e: Throwable) {
            Logx.add("这个 SDK 版本不能设置降级策略，已跳过: " + e.message)
            false
        }
    }

    private fun tuneSender(sender: RtpSender) {
        try {
            val p = sender.parameters
            if (p.encodings.isNotEmpty()) {
                p.encodings[0].maxBitrateBps = cfg.maxKbps * 1000
                var extra = ""
                if (callMode == MODE_VIDEO) {
                    // 和视频页的发送策略一致：帧率上限 + 网络变差时优先降分辨率、保持帧率
                    val fps = if (cfg.fps in 15..60) cfg.fps else FPS
                    p.encodings[0].maxFramerate = fps
                    val kept = setMaintainFramerate(p)
                    extra = "，帧率上限 " + fps + "fps" + (if (kept) "，优先保持帧率" else "")
                }
                val ok = sender.setParameters(p)
                Logx.add("发送码率上限 " + cfg.maxKbps + " kbps" + extra + "：" + (if (ok) "已设置" else "设置失败"))
            }
        } catch (e: Throwable) {
            Logx.add("设置码率上限失败: " + e.message)
        }
    }

    // ---------------------------------------------------------------- 信令

    private fun putDoc(st: Sess) {
        st.dirty = false
        val arr = JSONArray()
        synchronized(st.cands) {
            for (i in 0 until st.cands.length()) arr.put(st.cands.get(i))
        }
        val doc = JSONObject()
            .put("ver", st.ver)
            .put("forCid", "")
            .put("offer", st.offer ?: JSONObject.NULL)
            .put("answer", JSONObject.NULL)
            .put("cands", arr)
            .put("relay", JSONObject.NULL)
        val body = JSONObject()
            .put("room", cfg.room)
            .put("cid", st.cid)
            .put("role", "o")
            .put("doc", doc)
        st.lastPutAt = System.currentTimeMillis()
        Http.request("POST", cfg.base + "/put", body.toString())
    }

    private fun applyRemoteCands(pc: PeerConnection, st: Sess, doc: JSONObject) {
        val arr = doc.optJSONArray("cands") ?: return
        while (st.peerCandCount < arr.length()) {
            val o = arr.getJSONObject(st.peerCandCount)
            st.peerCandCount++
            val s = o.optString("candidate")
            if (s.isEmpty()) continue
            val mid: String? = if (o.isNull("sdpMid")) null else o.optString("sdpMid")
            val idx = o.optInt("sdpMLineIndex", 0)
            try {
                pc.addIceCandidate(IceCandidate(mid, idx, s))
            } catch (e: Throwable) {
                Logx.add("添加对方候选失败: " + e.message)
            }
        }
    }

    private fun fmtZoom(v: Float): String = String.format(java.util.Locale.US, "%.2f", v)

    /** zc:最小,最大,当前；没有倍率能力（范围只有 1x）时返回 null，网页就不显示“对方倍率” */
    private fun zoomMsg(): String? {
        val z = capturer as? ZoomCameraCapturer ?: return null
        val r = z.zoomRange()
        if (r.second <= r.first + 0.001f) return null
        return "zc:" + fmtZoom(r.first) + "," + fmtZoom(r.second) + "," + fmtZoom(z.currentZoom())
    }

    private fun sendDc(dc: DataChannel?, msg: String) {
        try {
            if (dc != null && dc.state() == DataChannel.State.OPEN) {
                dc.send(DataChannel.Buffer(ByteBuffer.wrap(msg.toByteArray(Charsets.UTF_8)), false))
            }
        } catch (e: Throwable) {
        }
    }

    private fun logStats(pc: PeerConnection, st: Sess) {
        pc.getStats { report ->
            try {
                val m = report.statsMap
                var bytes = -1.0
                var w = 0
                var h = 0
                var fps = 0.0
                var limit = ""
                var rtt = -1.0
                var path = ""
                for (s in m.values) {
                    val mem = s.members
                    if (s.type == "outbound-rtp") {
                        val kind = (mem["kind"] ?: mem["mediaType"]) as? String
                        if (kind == "video") {
                            bytes = (mem["bytesSent"] as? Number)?.toDouble() ?: -1.0
                            w = (mem["frameWidth"] as? Number)?.toInt() ?: 0
                            h = (mem["frameHeight"] as? Number)?.toInt() ?: 0
                            fps = (mem["framesPerSecond"] as? Number)?.toDouble() ?: 0.0
                            limit = (mem["qualityLimitationReason"] as? String) ?: ""
                        }
                    } else if (s.type == "candidate-pair") {
                        if (mem["state"] == "succeeded" && mem["nominated"] == true) {
                            rtt = ((mem["currentRoundTripTime"] as? Number)?.toDouble() ?: -1.0) * 1000.0
                            val lt = (m[mem["localCandidateId"] as? String ?: ""]?.members?.get("candidateType")) as? String ?: "?"
                            val rt = (m[mem["remoteCandidateId"] as? String ?: ""]?.members?.get("candidateType")) as? String ?: "?"
                            path = lt + "↔" + rt
                        }
                    }
                }
                val now = System.currentTimeMillis()
                var mbps = -1.0
                if (bytes >= 0 && st.lastBytes >= 0 && now > st.lastBytesAt) {
                    mbps = (bytes - st.lastBytes) * 8.0 / ((now - st.lastBytesAt) / 1000.0) / 1e6
                }
                if (bytes >= 0) {
                    st.lastBytes = bytes
                    st.lastBytesAt = now
                }
                Logx.add(
                    "统计 | 发送 " + (if (mbps >= 0) String.format("%.2f", mbps) else "--") + " Mbps · " +
                        w + "×" + h + " · " + String.format("%.0f", fps) + "fps · RTT " +
                        (if (rtt >= 0) String.format("%.0f", rtt) + "ms" else "--") +
                        " · 路径 " + (if (path.isEmpty()) "--" else path) +
                        (if (limit.isNotEmpty() && limit != "none") " · 受限:" + limit else "")
                )
            } catch (e: Throwable) {
                Logx.add("统计读取失败: " + e.message)
            }
        }
    }

    // ---------------------------------------------------------------- 一次会话

    /** 返回 "peer-left" 表示观看者离开、可以重新等；其他字符串表示要结束共享。 */
    private fun runSession(): String {
        val st = Sess(UUID.randomUUID().toString().replace("-", "").substring(0, 16))
        var pc: PeerConnection? = null
        var chan: DataChannel? = null
        var joined = false
        try {
            val ice = fetchIce()

            val jr = JSONObject(
                Http.request(
                    "POST", cfg.base + "/join",
                    JSONObject().put("room", cfg.room).put("cid", st.cid).put("relay", JSONObject.NULL).toString()
                )
            )
            val role = jr.optString("role")
            if (role != "offerer") {
                return "房间「" + cfg.room + "」里已经有网页在等了。手机要先开始共享、网页后加入：请换一个房间名，或等 100 秒后重试"
            }
            joined = true
            Logx.add("已创建房间「" + cfg.room + "」，等待网页加入…")
            // 通话模式不开放远程控制：不生成配对码，也不处理 rc: / mk: 消息
            pairCode = if (callMode == MODE_SCREEN) ControlHandler.onSessionStart() else ""

            val obs = object : PeerConnection.Observer {
                override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                    val name = if (s == null) "" else s.name
                    st.iceState = name
                    st.disconnectedAt = if (name == "DISCONNECTED") System.currentTimeMillis() else 0L
                    Logx.add("ICE 状态: " + name)
                }
                override fun onStandardizedIceConnectionChange(s: PeerConnection.IceConnectionState?) {}
                override fun onConnectionChange(s: PeerConnection.PeerConnectionState?) {}
                override fun onIceConnectionReceivingChange(b: Boolean) {}
                override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {
                    if (s == PeerConnection.IceGatheringState.COMPLETE) st.gatherDone = true
                }
                override fun onIceCandidate(c: IceCandidate?) {
                    if (c == null) return
                    val o = JSONObject()
                        .put("candidate", c.sdp)
                        .put("sdpMid", c.sdpMid ?: JSONObject.NULL)
                        .put("sdpMLineIndex", c.sdpMLineIndex)
                        .put("usernameFragment", JSONObject.NULL)
                    synchronized(st.cands) { st.cands.put(o) }
                    if (c.sdp.contains(" typ relay")) st.hasRelay = true
                    st.dirty = true
                }
                override fun onIceCandidatesRemoved(a: Array<out IceCandidate>?) {}
                override fun onSelectedCandidatePairChanged(event: org.webrtc.CandidatePairChangeEvent?) {}
                override fun onAddStream(s: MediaStream?) {}
                override fun onRemoveStream(s: MediaStream?) {}
                override fun onDataChannel(d: DataChannel?) {}
                override fun onRenegotiationNeeded() {}
                override fun onAddTrack(r: RtpReceiver?, a: Array<out MediaStream>?) {}
                override fun onTrack(transceiver: RtpTransceiver?) {}
                override fun onRemoveTrack(receiver: RtpReceiver?) {}
            }

            val rtcCfg = PeerConnection.RTCConfiguration(ice)
            rtcCfg.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            val p = factory!!.createPeerConnection(rtcCfg, obs) ?: return "创建连接失败"
            pc = p

            // 屏幕共享：只发送屏幕画面，不接收对方的画面
            // 通话：麦克风收发（对方声音自动播放）；有摄像头就只发不收画面，没有就留一个不用的视频位
            var sender: RtpSender? = null
            if (callMode == MODE_SCREEN) {
                val s0 = p.addTrack(track, listOf("screen"))
                for (t in p.transceivers) {
                    if (t.sender.id() == s0.id()) {
                        t.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY)
                    }
                }
                sender = s0
            } else {
                p.addTrack(audioTrack, listOf("call"))
                val vt = track
                if (vt != null) {
                    val s0 = p.addTrack(vt, listOf("call"))
                    for (t in p.transceivers) {
                        if (t.sender.id() == s0.id()) {
                            t.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY)
                        }
                    }
                    sender = s0
                } else {
                    p.addTransceiver(
                        MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                        RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.INACTIVE)
                    )
                }
            }

            // 控制通道：和网页一样，两端各自创建 negotiated、id=0 的 "ctl"
            val init = DataChannel.Init()
            init.negotiated = true
            init.id = 0
            val ch: DataChannel = p.createDataChannel("ctl", init)
            chan = ch
            curChan = ch
            ch.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(prev: Long) {}
                override fun onStateChange() {
                    if (ch.state() == DataChannel.State.OPEN) {
                        st.dcOpen = true
                        st.active = true
                        st.lastRx = System.currentTimeMillis()
                        Logx.add("控制通道已打开")
                        // 告诉网页“有画面”，网页才会正常显示；语音（或摄像头没开起来）发 cam:0，网页显示“对方没开摄像头”
                        sendDc(ch, if (callMode == MODE_SCREEN || track != null) "cam:1" else "cam:0")
                        if (callMode == MODE_VIDEO && track != null) zoomMsg()?.let { sendDc(ch, it) } // 告诉网页倍率范围，网页才会出现“对方倍率”
                        if (callMode == MODE_SCREEN) sendScr()
                    }
                }
                override fun onMessage(b: DataChannel.Buffer?) {
                    if (b == null || b.binary) return
                    val bytes = ByteArray(b.data.remaining())
                    b.data.get(bytes)
                    val msg = String(bytes, Charsets.UTF_8)
                    st.lastRx = System.currentTimeMillis()
                    if (msg == "bye") st.peerBye = true
                    if (msg == "away") st.peerAway = true
                    if (callMode == MODE_VIDEO && msg.startsWith("zr:")) { // 网页请求改倍率
                        val v = msg.substring(3).toFloatOrNull()
                        val z = capturer as? ZoomCameraCapturer
                        if (v != null && z != null && camCaptureOn) {
                            try {
                                z.setZoom(v)
                                Logx.add("远程调倍率: " + fmtZoom(v) + "x")
                            } catch (e: Throwable) {
                                Logx.add("远程调倍率失败: " + e.message)
                            }
                            zoomMsg()?.let { sendDc(ch, it) }
                        }
                    }
                    if (callMode == MODE_SCREEN && msg.startsWith("rc:")) {
                        try { ControlHandler.init(ctx.applicationContext) } catch (_: Throwable) {}
                        ControlHandler.onMessage(msg) { r -> sendDc(ch, r) }
                    }
                    if (callMode == MODE_SCREEN && msg.startsWith("mk:")) {
                        if (!st.active) return
                        try { MarkOverlay.ensure(ctx.applicationContext) } catch (_: Throwable) {}
                        MarkOverlay.onMark(msg)
                    }
                }
            })

            val offer = createOffer(p)
            setSdp(true, p, offer)
            val tunedSender = sender
            if (tunedSender != null) tuneSender(tunedSender)

            // 等候选收集（有中继候选后再等 1.2 秒就够，最多 4 秒）
            val t0 = System.currentTimeMillis()
            while (!closed && !st.gatherDone && System.currentTimeMillis() - t0 < 4000) {
                if (st.hasRelay && System.currentTimeMillis() - t0 >= 1200) break
                sleepMs(50)
            }
            val ld = p.localDescription
            st.offer = JSONObject().put("type", "offer").put("sdp", ld.description)
            putDoc(st)
            var candN = 0
            synchronized(st.cands) { candN = st.cands.length() }
            Logx.add("offer v1 已写入（候选 " + candN + " 个，" + (if (st.hasRelay) "有" else "没有") + "中继候选），等待网页加入")

            var lastPoll = 0L
            var lastPing = 0L
            var lastStats = 0L
            var lastSizeChk = 0L
            var errCount = 0
            var everConnected = false
            val waitStart = System.currentTimeMillis()
            var viewerNotified = false

            while (!closed) {
                val now = System.currentTimeMillis()

                // 唤醒共享：房间建好 3 分钟无人连上则停
                if (stopWhenPeerLeft && !everConnected && now - waitStart > 180_000L) {
                    Logx.add("唤醒发起的共享：3分钟无观看端，已停止")
                    return "wake-timeout"
                }

                if (st.peerBye) {
                    Logx.add("网页端已挂断")
                    try { onViewer?.invoke(false) } catch (_: Throwable) {}
                    return "peer-left"
                }
                if (st.peerAway) {
                    Logx.add("网页端正在刷新或关闭")
                    try { onViewer?.invoke(false) } catch (_: Throwable) {}
                    return "peer-left"
                }
                if (st.iceState == "CONNECTED" || st.iceState == "COMPLETED" || st.dcOpen) {
                    if (!everConnected) everConnected = true
                    if (!viewerNotified) {
                        viewerNotified = true
                        try { onViewer?.invoke(true) } catch (_: Throwable) {}
                    }
                }
                if (st.iceState == "FAILED") {
                    Logx.add(if (stopWhenPeerLeft) "唤醒发起的共享：ICE failed，已停止" else "连接失败（ICE failed），重新等待")
                    try { onViewer?.invoke(false) } catch (_: Throwable) {}
                    return "peer-left"
                }
                if (st.disconnectedAt > 0 && now - st.disconnectedAt > 30000) {
                    Logx.add(if (stopWhenPeerLeft) "唤醒发起的共享：连接中断超过30秒，已停止" else "连接中断超过 30 秒，重新等待")
                    try { onViewer?.invoke(false) } catch (_: Throwable) {}
                    return "peer-left"
                }
                if (st.dcOpen && now - st.lastRx > 20000) {
                    Logx.add(if (stopWhenPeerLeft) "唤醒发起的共享：网页20秒无响应，已停止" else "网页端 20 秒没有响应，重新等待")
                    try { onViewer?.invoke(false) } catch (_: Throwable) {}
                    return "peer-left"
                }

                if (st.dcOpen && now - lastPing >= 2000) {
                    sendDc(ch, "p")
                    lastPing = now
                }

                if (now - lastSizeChk >= 1000) {
                    lastSizeChk = now
                    if (callMode == MODE_SCREEN) checkOrientation()
                    if (callMode == MODE_VIDEO && camCaptureOn) {
                        if (camLost != camSentLost) {
                            val msg = if (camLost) "cam:0" else "cam:1"
                            val ch = curChan
                            if (ch != null && ch.state() == DataChannel.State.OPEN) {
                                sendDc(ch, msg)
                                camSentLost = camLost
                            }
                        }
                        if (camLost && now - lastCamRetryAt >= 3000L) {
                            lastCamRetryAt = now
                            val fps = if (cfg.fps in 15..60) cfg.fps else FPS
                            try { capturer?.stopCapture() } catch (e: Throwable) {
                                try { Logx.add("摄像头重试 stop 失败: " + e.message) } catch (_: Throwable) {}
                            }
                            try {
                                capturer?.startCapture(capW, capH, fps)
                                try { Logx.add("摄像头重试 startCapture 已调用") } catch (_: Throwable) {}
                            } catch (e: Throwable) {
                                camRetryFailCount++
                                val shouldLog = camRetryFailCount <= 3 || now - lastCamRetryLogAt >= 30_000L
                                if (shouldLog) {
                                    lastCamRetryLogAt = now
                                    try { Logx.add("摄像头重试 start 失败 #" + camRetryFailCount + ": " + e.message) } catch (_: Throwable) {}
                                }
                            }
                        }
                    }
                }

                if (everConnected && now - lastStats >= 10000) {
                    lastStats = now
                    logStats(p, st)
                }

                try {
                    // 候选有新增 → 重新写一次（至少间隔 1.2 秒）；等待期间每 40 秒写一次当心跳，连上后每 5 分钟一次
                    val hb = if (st.answered) 300000L else 40000L
                    if ((st.dirty && now - st.lastPutAt >= 1200) || now - st.lastPutAt >= hb) {
                        putDoc(st)
                    }

                    val interval = if (st.answered) 4000L else 2500L
                    if (now - lastPoll >= interval) {
                        lastPoll = now
                        val resp = JSONObject(
                            Http.request("GET", cfg.base + "/poll/" + Uri.encode(cfg.room) + "?want=a", null)
                        )
                        val doc = resp.optJSONObject("doc")
                        if (doc != null) {
                            if (!st.answered) {
                                val ans = doc.optJSONObject("answer")
                                if (ans != null && doc.optString("forCid") == st.cid) {
                                    st.peerCid = doc.optString("cid")
                                    setSdp(false, p, SessionDescription(SessionDescription.Type.ANSWER, ans.optString("sdp")))
                                    st.answered = true
                                    Logx.add("收到网页的 answer，开始连接…")
                                    applyRemoteCands(p, st, doc)
                                }
                            } else if (doc.optString("cid") == st.peerCid) {
                                applyRemoteCands(p, st, doc)
                            }
                        }
                        errCount = 0
                    }
                } catch (e: Exception) {
                    errCount++
                    Logx.add("信令请求失败(" + errCount + "): " + e.message)
                    if (errCount >= 12) return "信令连续失败，已停止: " + e.message
                    sleepMs(1500)
                }

                sleepMs(200)
            }
            return finishReason ?: "已结束"
        } finally {
            if (callMode == MODE_SCREEN) ControlHandler.onSessionEnd()
            pairCode = ""
            try {
                if (closed && chan != null) {
                    sendDc(chan, "bye")
                    sleepMs(300)
                }
            } catch (e: Throwable) {
            }
            try { chan?.close() } catch (e: Throwable) {}
            try { chan?.dispose() } catch (e: Throwable) {}
            try { pc?.close() } catch (e: Throwable) {}
            try { pc?.dispose() } catch (e: Throwable) {}
            if (joined) {
                try {
                    Http.request(
                        "POST", cfg.base + "/leave",
                        JSONObject().put("room", cfg.room).put("cid", st.cid).put("role", "o").toString()
                    )
                } catch (e: Throwable) {
                }
            }
        }
    }
}
