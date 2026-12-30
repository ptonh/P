package com.phoneshare.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.CapturerObserver
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.HardwareVideoEncoderFactory
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RendererCommon
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.ArrayList

/**
 * 原生通话引擎：持有 PeerConnection、麦克风、摄像头（ZoomCameraCapturer）、数据通道 ctl(id=0)、渲染器。
 * 信令（offer/answer/候选的收发、角色、重连）仍在页面里，页面通过 AndroidCall 桥驱动本类，
 * 本类把结果、状态、统计、数据通道消息用事件推回页面。
 *
 * 线程：所有 PeerConnection / 采集操作都在 "native-call" 线程上串行执行；桥方法只投递任务并立即返回。
 */
object NativeCall {
    private const val TAG = "[原生通话] "

    /** 由 CallBridge 设置：把事件 JSON 送进页面。 */
    @Volatile var emitter: ((String) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    @Volatile private var h: Handler? = null

    @Volatile private var active = false
    @Volatile private var closing = false
    private var appCtx: Context? = null
    private var cfg: Cfg? = null
    private var factoryInited = false

    // ---- 引擎对象 ----
    private var factory: PeerConnectionFactory? = null
    private var egl: EglBase? = null
    private var adm: JavaAudioDeviceModule? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var helper: SurfaceTextureHelper? = null
    private var capturer: ZoomCameraCapturer? = null
    private var pc: PeerConnection? = null
    private var dc: DataChannel? = null
    private var placeholderSource: VideoSource? = null
    private var placeholderTrack: VideoTrack? = null

    /** 每次现取视频发送器。不要把 RtpSender 存起来：PeerConnection.getTransceivers()/getSenders() 每次调用都会释放上一次返回的对象。 */
    private fun videoSenderNow(): RtpSender? = try {
        val vs = pc?.transceivers?.filter { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO } ?: emptyList()
        (vs.firstOrNull { it.sender?.track() != null } ?: vs.firstOrNull())?.sender
    } catch (_: Throwable) { null }
    private var remoteTrack: VideoTrack? = null
    private val pendingCands = ArrayList<IceCandidate>()

    // ---- 状态 ----
    @Volatile private var sigState = "stable"
    @Volatile private var connState = "new"
    @Volatile private var iceState = "new"
    @Volatile private var gatherState = "new"
    @Volatile private var dcStateName = "closed"
    @Volatile private var capW = 0
    @Volatile private var capH = 0
    @Volatile private var capFps = 30
    @Volatile private var shortSide = 720
    @Volatile private var expectStop = false
    @Volatile private var camLost = false
    @Volatile private var camOffByUser = false
    @Volatile private var rawFrameKey = ""
    @Volatile private var orientBad = 0
    @Volatile private var rawBufW = 0
    @Volatile private var rawBufH = 0
    @Volatile private var rawRot = 0
    @Volatile private var bakeOk = true
    private var bakeMethod: java.lang.reflect.Method? = null
    @Volatile private var diagDone = false
    private var lastCamRetryAt = 0L
    private var camRetryFails = 0
    @Volatile private var micOn = true
    @Volatile private var route = "auto"
    private var tickN = 0
    private var failSince = 0L

    // ---- 音频还原 ----
    private var savedMode = AudioManager.MODE_NORMAL
    private var savedSpeaker = false
    private var audioSaved = false

    // ---- 渲染 ----
    // 三个渲染槽：0=大画面(WebView 下面) 1=小窗(WebView 下面，压在大画面上) 2=大画面(WebView 上面，小窗模式用)
    private val views = arrayOfNulls<View>(3)
    private val slotSrc = arrayOf("remote", "remote", "local")
    @Volatile private var viewFrame: JSONObject? = null   // 聊天页报告：{layer, frame:{x,y,w,h}, win:{x,y,w,h,radius}}
    @Volatile private var viewLocal: JSONObject? = null   // 视频页直接报告：{iw, ih, swapped, local:{...}, remote:{...}}
    private var lastLayer = "none"
    private val applyPending = java.util.concurrent.atomic.AtomicBoolean(false)
    private val remoteSink = FwdSink("remote")
    private val localSink = FwdSink("local")

    private class Cfg(j: JSONObject) {
        val ice = ArrayList<PeerConnection.IceServer>()
        val relayOnly: Boolean
        val videoOn: Boolean
        val facing: String
        val shortSide: Int
        val fps: Int
        val maxBps: Int
        val legacyCap: Boolean
        val audioOn: Boolean
        val statsMs: Long

        init {
            val arr = j.optJSONArray("iceServers")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val urls = ArrayList<String>()
                    val u = o.opt("urls")
                    if (u is JSONArray) {
                        for (k in 0 until u.length()) urls.add(u.optString(k))
                    } else if (u is String) {
                        urls.add(u)
                    }
                    urls.removeAll { it.isEmpty() }
                    if (urls.isEmpty()) continue
                    val b = PeerConnection.IceServer.builder(urls)
                    val un = o.optString("username", "")
                    val cr = o.optString("credential", "")
                    if (un.isNotEmpty()) b.setUsername(un)
                    if (cr.isNotEmpty()) b.setPassword(cr)
                    ice.add(b.createIceServer())
                }
            }
            relayOnly = j.optString("policy", "all") == "relay"
            val v = j.optJSONObject("video")
            videoOn = v != null && v.optBoolean("on", true)
            facing = v?.optString("facing", "front") ?: "front"
            shortSide = (v?.optInt("shortSide", 720) ?: 720).coerceIn(240, 1440)
            fps = (v?.optInt("fps", 30) ?: 30).coerceIn(10, 60)
            maxBps = v?.optInt("maxBps", 0) ?: 0
            legacyCap = v?.optBoolean("legacyCap", false) ?: false
            val a = j.optJSONObject("audio")
            audioOn = a == null || a.optBoolean("on", true)
            val sm = j.optLong("statsMs", 2000L)
            statsMs = if (sm <= 0L) 0L else sm.coerceIn(500L, 10000L)
        }
    }

    private abstract class SdpCb : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(e: String?) {}
        override fun onSetFailure(e: String?) {}
    }

    /** 把帧转给当前显示这一路画面的渲染槽，同时记录远端尺寸 / 首帧。 */
    private class FwdSink(val src: String) : VideoSink {
        @Volatile var first = false
        @Volatile var w = 0
        @Volatile var hgt = 0
        override fun onFrame(f: VideoFrame?) {
            if (f == null) return
            for (i in 0 until 3) {
                if (NativeCall.slotSrc[i] == src) {
                    try { (NativeCall.views[i] as? VideoSink)?.onFrame(f) } catch (_: Throwable) {}
                }
            }
            if (src == "remote") {
                val rw = f.rotatedWidth
                val rh = f.rotatedHeight
                if (!first) {
                    first = true
                    w = rw; hgt = rh
                    NativeCall.emit(JSONObject().put("t", "remoteFrame").put("w", rw).put("h", rh))
                } else if (rw != w || rh != hgt) {
                    w = rw; hgt = rh
                    NativeCall.emit(JSONObject().put("t", "remoteSize").put("w", rw).put("h", rh))
                }
            }
        }
    }

    // ======================================================== 事件

    private fun emit(o: JSONObject) {
        try {
            o.put("src", "call")
            emitter?.invoke(o.toString())
        } catch (_: Throwable) {}
    }

    private fun log(s: String) { Logx.add(TAG + s) }

    private fun post(block: () -> Unit) {
        val hh = h ?: return
        hh.post {
            try { block() } catch (e: Throwable) { log("任务异常: " + e.javaClass.simpleName + " " + e.message) }
        }
    }

    private fun w3c(name: String?): String = (name ?: "").lowercase().replace('_', '-')

    private fun emitPcState() {
        emit(
            JSONObject().put("t", "pcState")
                .put("signaling", sigState).put("connection", connState)
                .put("ice", iceState).put("gathering", gatherState)
        )
    }

    // ======================================================== 能力探测

    private fun hasMethod(c: Class<*>, name: String): Boolean = c.methods.any { it.name == name }

    fun caps(): JSONObject = JSONObject()
        .put("jitterTarget", hasMethod(RtpReceiver::class.java, "setJitterBufferMinimumDelay"))
        .put("codecPrefs", hasMethod(RtpTransceiver::class.java, "setCodecPreferences"))
        .put("fecSwitch", false)
        .put("setParams", true)
        .put("stats", true)
        .put("hwCodecs", JSONArray(hwCodecs()))

    /** 这台手机有硬件编码器的编码名（如 H264、VP8）；没有就是空。硬件编码比软件编码省电、不烫。 */
    private fun hwCodecs(): List<String> = try {
        HardwareVideoEncoderFactory(egl?.eglBaseContext, true, true).supportedCodecs.map { it.name.uppercase() }.distinct()
    } catch (_: Throwable) { emptyList() }

    private fun camZoomApprox(ctx: Context, front: Boolean): JSONObject? {
        try {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val want = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            for (id in cm.cameraIdList) {
                val ch = cm.getCameraCharacteristics(id)
                if (ch.get(CameraCharacteristics.LENS_FACING) != want) continue
                var mn = 1.0
                var mx = (ch.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f).toDouble()
                if (Build.VERSION.SDK_INT >= 30) {
                    val r = ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                    if (r != null) { mn = r.lower.toDouble(); mx = r.upper.toDouble() }
                }
                return JSONObject().put("min", mn).put("max", mx)
            }
        } catch (_: Throwable) {}
        return null
    }

    fun info(ctx: Context): String {
        val o = JSONObject()
        o.put("ok", true)
        o.put("v", 1)
        o.put("sdk", Build.VERSION.SDK_INT)
        val zf = camZoomApprox(ctx, true)
        val zb = camZoomApprox(ctx, false)
        o.put("cams", JSONObject().put("front", zf != null).put("back", zb != null))
        o.put("zoom", JSONObject().put("front", zf ?: JSONObject.NULL).put("back", zb ?: JSONObject.NULL))
        o.put("caps", caps())
        o.put("busy", active)
        return o.toString()
    }

    // ======================================================== 打开 / 关闭

    fun open(ctx: Context, cfgJson: String): String {
        if (active) return "err:busy"
        val c = try { Cfg(JSONObject(cfgJson)) } catch (e: Throwable) { return "err:cfg " + e.message }
        val app = ctx.applicationContext
        if (c.audioOn && app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return "err:perm:mic"
        }
        if (c.videoOn && app.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return "err:perm:camera"
        }
        active = true
        closing = false
        viewFrame = null
        viewLocal = null
        lastLayer = "none"
        appCtx = app
        cfg = c
        shortSide = c.shortSide
        capFps = c.fps
        camLost = false
        camOffByUser = false
        expectStop = false
        micOn = true
        route = "speaker"
        sigState = "stable"; connState = "new"; iceState = "new"; gatherState = "new"; dcStateName = "closed"
        remoteSink.first = false
        failSince = 0L
        camRetryFails = 0
        tickN = 0
        orientBad = 0
        diagDone = false
        val t = HandlerThread("native-call")
        t.start()
        thread = t
        h = Handler(t.looper)
        log("open 视频=" + c.videoOn + " 音频=" + c.audioOn + " 短边=" + c.shortSide + " fps=" + c.fps +
            " ice=" + c.ice.size + (if (c.relayOnly) " 仅中继" else ""))
        try {
            CallService.start(app, c.videoOn)
        } catch (e: Throwable) {
            log("启动前台服务失败: " + e.message)
            active = false
            quitThread()
            return "err:service " + e.message
        }
        scheduleApply()
        post {
            try {
                doOpen(c)
            } catch (e: Throwable) {
                log("打开失败: " + e.javaClass.simpleName + " " + e.message)
                emit(JSONObject().put("t", "error").put("why", "open-failed"))
                close("open-failed")
            }
        }
        return "ok"
    }

    private fun doOpen(c: Cfg) {
        val ctx = appCtx ?: return
        initFactory(ctx)
        val f = factory ?: throw IllegalStateException("no factory")

        if (c.audioOn) {
            val asrc = f.createAudioSource(MediaConstraints())
            audioSource = asrc
            val at = f.createAudioTrack("mic0", asrc)
            at.setEnabled(true)
            audioTrack = at
        }
        var camOk = false
        if (c.videoOn) camOk = startCamera(f, ctx, c)

        createPc(f, c)
        setupAudioRoute(ctx)
        startTick()
        emit(
            JSONObject().put("t", "opened").put("ok", true).put("cam", camOk)
                .put("audio", audioTrack != null).put("caps", caps())
        )
        if (camOk) emitCam()
        if (c.maxBps > 0) applySenderParams(JSONObject().put("maxBps", c.maxBps).put("maxFps", c.fps))
        scheduleApply()
    }

    private fun initFactory(ctx: Context) {
        if (!factoryInited) {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(ctx).createInitializationOptions()
            )
            factoryInited = true
        }
        val e = EglBase.create()
        egl = e
        val enc = DefaultVideoEncoderFactory(e.eglBaseContext, true, true)
        val dec = DefaultVideoDecoderFactory(e.eglBaseContext)
        val a = JavaAudioDeviceModule.builder(ctx)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()
        adm = a
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(enc)
            .setVideoDecoderFactory(dec)
            .setAudioDeviceModule(a)
            .createPeerConnectionFactory()
    }

    /** 当前屏幕是竖的还是横的：用真实的显示器尺寸，不用应用级 displayMetrics（它不一定跟着旋转更新） */
    private fun displayPortrait(): Boolean {
        val c = appCtx ?: return true
        try {
            val wm = c.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            return dm.heightPixels >= dm.widthPixels
        } catch (_: Throwable) {}
        val dm = c.resources.displayMetrics
        return dm.heightPixels >= dm.widthPixels
    }

    private fun displayRotationDeg(): Int = try {
        @Suppress("DEPRECATION")
        when ((appCtx?.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay.rotation) {
            android.view.Surface.ROTATION_90 -> 90
            android.view.Surface.ROTATION_180 -> 180
            android.view.Surface.ROTATION_270 -> 270
            else -> 0
        }
    } catch (_: Throwable) { 0 }

    private fun captureSize(ss: Int): Pair<Int, Int> {
        var a = ss
        var b = ss * 16 / 9
        a -= a % 2
        b -= b % 2
        return if (displayPortrait()) Pair(a, b) else Pair(b, a)
    }

    private fun startCamera(f: PeerConnectionFactory, ctx: Context, c: Cfg): Boolean {
        try {
            val e = egl ?: return false
            val hlp = SurfaceTextureHelper.create("call-cam", e.eglBaseContext)
            helper = hlp
            val src = f.createVideoSource(false)
            videoSource = src
            val zc = ZoomCameraCapturer(ctx, c.facing != "back", c.legacyCap)
            capturer = zc
            val inner = src.capturerObserver
            val obs = object : CapturerObserver {
                override fun onCapturerStarted(success: Boolean) {
                    inner.onCapturerStarted(success)
                    if (success) onCamStarted() else markCamLost("start-fail")
                }
                override fun onCapturerStopped() {
                    inner.onCapturerStopped()
                    if (!expectStop) markCamLost("stopped")
                }
                override fun onFrameCaptured(frame: VideoFrame?) {
                    var baked: VideoFrame? = null
                    if (frame != null && !c.legacyCap && bakeOk && frame.rotation != 0) {
                        baked = try { bakeRotation(frame) } catch (_: Throwable) { null }
                        if (baked == null) {
                            bakeOk = false
                            log("无法在 GPU 上旋转画面，改回用旋转标记（对方要支持 CVO 才会立着显示）")
                        }
                    }
                    inner.onFrameCaptured(baked ?: frame)
                    baked?.release()
                    if (frame != null) {
                        // 屏幕是竖的但帧是横的（或反过来）：多半是旋转标记没生效，连续几帧都这样就自动加 90° 修正
                        if (!c.legacyCap && capW > 0 && capH > 0 && !expectStop) {
                            val wantPortrait = capH > capW
                            val gotPortrait = frame.rotatedHeight > frame.rotatedWidth
                            if (wantPortrait != gotPortrait) {
                                orientBad++
                                if (orientBad == 8) {
                                    log("取景方向和屏幕不一致（要" + (if (wantPortrait) "竖" else "横") + "画面，实际帧 " +
                                        frame.rotatedWidth + "x" + frame.rotatedHeight + "，旋转标记 " + frame.rotation + "°），自动修正 90°")
                                    try { capturer?.addRotationOffset(90) } catch (_: Throwable) {}
                                }
                            } else orientBad = 0
                        }
                        rawBufW = frame.buffer.width
                        rawBufH = frame.buffer.height
                        rawRot = frame.rotation
                        val key = frame.rotatedWidth.toString() + "x" + frame.rotatedHeight + "/" + frame.rotation
                        if (key != rawFrameKey) {
                            rawFrameKey = key
                            if (rawBufW > 0) emitCam()
                            log("采集帧 " + frame.rotatedWidth + "x" + frame.rotatedHeight + "（缓冲 " +
                                frame.buffer.width + "x" + frame.buffer.height + "，旋转标记 " + frame.rotation + "°）")
                        }
                    }
                }
            }
            zc.initialize(hlp, ctx, obs)
            val sz = captureSize(shortSide)
            capW = sz.first
            capH = sz.second
            expectStop = true
            zc.startCapture(capW, capH, capFps)
            try { src.adaptOutputFormat(capW, capH, capFps) } catch (_: Throwable) {}
            val vt = f.createVideoTrack("cam0", src)
            vt.setEnabled(true)
            try { vt.addSink(localSink) } catch (_: Throwable) {}
            videoTrack = vt
            log("摄像头已开始 " + (if (c.facing == "back") "后置" else "前置") + " " + capW + "x" + capH + "@" + capFps)
            return true
        } catch (e: Throwable) {
            log("摄像头打开失败: " + e.message)
            try { capturer?.stopCapture() } catch (_: Throwable) {}
            try { capturer?.dispose() } catch (_: Throwable) {}
            capturer = null
            try { helper?.dispose() } catch (_: Throwable) {}
            helper = null
            try { videoSource?.dispose() } catch (_: Throwable) {}
            videoSource = null
            videoTrack = null
            return false
        }
    }

    /** 连接后 4 秒写一次发送端诊断：收发器方向、视频轨状态、有没有 outbound-rtp，用来查"没有发送画面"。 */
    private fun diagSend() {
        try {
            val p = pc ?: return
            for (t in p.transceivers) {
                val tr = t.sender?.track()
                log("发送诊断 " + t.mediaType + " mid=" + t.mid + " 方向=" + t.direction + " 已协商=" + t.currentDirection +
                    " 发送轨=" + (if (tr == null) "无" else tr.id() + "/enabled=" + tr.enabled()))
            }
            log("发送诊断 采集=" + (capturer != null) + " 摄像头关=" + camOffByUser + " 丢失=" + camLost + " 帧=" + rawFrameKey)
            val ld = p.localDescription?.description ?: ""
            var inVideo = false
            for (line in ld.split("\n")) {
                val l = line.trim()
                if (l.startsWith("m=")) inVideo = l.startsWith("m=video")
                else if (inVideo && (l == "a=sendrecv" || l == "a=sendonly" || l == "a=recvonly" || l == "a=inactive")) {
                    log("发送诊断 本端 SDP 视频方向 " + l)
                }
            }
            p.getStats { report ->
                var found = false
                for (st in report.statsMap.values) {
                    if (st.type == "outbound-rtp") {
                        val kind = (st.members["kind"] ?: st.members["mediaType"])?.toString()
                        if (kind == "video") {
                            found = true
                            log("发送诊断 视频 outbound-rtp 已发 " + st.members["bytesSent"] + " 字节，编码 " +
                                st.members["framesEncoded"] + " 帧，编码器 " + st.members["encoderImplementation"])
                        }
                    }
                }
                if (!found) log("发送诊断 没有视频 outbound-rtp（没有在发视频）")
            }
        } catch (e: Throwable) {
            log("发送诊断失败: " + e.message)
        }
    }

    /**
     * 把旋转"烤"进纹理的变换矩阵里（和 WebRTC Camera2Session 做的一样）：送给编码器的帧已经是立着的、旋转标记为 0。
     * 好处：不依赖对方是否支持 CVO（旋转标记），也不用 CPU 逐帧旋转（省电、不烫）。
     * TextureBufferImpl.applyTransformMatrix 不一定是公开方法，所以用反射；找不到就返回 null，调用方退回标记方式。
     */
    private fun bakeRotation(frame: VideoFrame): VideoFrame? {
        val buf = frame.buffer as? VideoFrame.TextureBuffer ?: return null
        val rot = frame.rotation
        if (rot == 0) return null
        var m = bakeMethod
        if (m == null) {
            var cls: Class<*>? = buf.javaClass
            while (cls != null && m == null) {
                m = cls.declaredMethods.firstOrNull { it.name == "applyTransformMatrix" && it.parameterTypes.size == 3 }
                cls = cls.superclass
            }
            if (m == null) return null
            m.isAccessible = true
            bakeMethod = m
        }
        val mat = Matrix()
        mat.preTranslate(0.5f, 0.5f)
        mat.preRotate(rot.toFloat())
        mat.preTranslate(-0.5f, -0.5f)
        val swap = rot % 180 != 0
        val nw = if (swap) buf.height else buf.width
        val nh = if (swap) buf.width else buf.height
        val nb = m!!.invoke(buf, mat, nw, nh) as? VideoFrame.Buffer ?: return null
        return VideoFrame(nb, 0, frame.timestampNs)
    }

    private fun onCamStarted() {
        expectStop = false
        if (camLost) {
            camLost = false
            camRetryFails = 0
            log("摄像头已恢复")
            emit(JSONObject().put("t", "camBack"))
        }
        emitCam()
    }

    private fun markCamLost(why: String) {
        if (closing || camOffByUser) return
        if (!camLost) {
            camLost = true
            log("摄像头丢失: " + why)
            emit(JSONObject().put("t", "camLost").put("why", why))
        }
    }

    private fun zoomJson(): JSONObject? {
        val zc = capturer ?: return null
        return try {
            val r = zc.zoomRange()
            JSONObject().put("min", Math.round(r.first * 100.0) / 100.0).put("max", Math.round(r.second * 100.0) / 100.0)
                .put("cur", Math.round(zc.currentZoom() * 100.0) / 100.0)
        } catch (_: Throwable) { null }
    }

    private fun emitCam() {
        val zc = capturer
        val o = JSONObject().put("t", "cam")
            .put("facing", if (zc != null && !zc.isFront()) "back" else "front")
            .put("w", capW).put("h", capH).put("fps", capFps)
            .put("on", !camOffByUser && videoTrack != null).put("lost", camLost)
        if (rawBufW > 0) {
            o.put("raw", rawBufW.toString() + "x" + rawBufH).put("rot", rawRot).put("disp", displayRotationDeg())
                .put("mode", if (cfg?.legacyCap == true) "旧取景" else "标准取景")
        }
        val z = zoomJson()
        if (z != null) o.put("zoom", z)
        emit(o)
    }

    private fun createPc(f: PeerConnectionFactory, c: Cfg) {
        val obs = object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState?) {
                sigState = w3c(s?.name); emitPcState()
            }
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                iceState = w3c(s?.name); emitPcState()
            }
            override fun onStandardizedIceConnectionChange(s: PeerConnection.IceConnectionState?) {}
            override fun onConnectionChange(s: PeerConnection.PeerConnectionState?) {
                connState = w3c(s?.name); emitPcState()
                if (connState == "connected" && !diagDone) {
                    diagDone = true
                    h?.postDelayed({ diagSend() }, 4000L)
                }
                if (connState == "failed" || connState == "closed") {
                    if (failSince == 0L) failSince = SystemClock.elapsedRealtime()
                } else failSince = 0L
            }
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {
                gatherState = w3c(s?.name); emitPcState()
                if (s == PeerConnection.IceGatheringState.COMPLETE) emit(JSONObject().put("t", "candEnd"))
            }
            override fun onIceCandidate(c0: IceCandidate?) {
                if (c0 == null) return
                emit(
                    JSONObject().put("t", "cand").put("candidate", c0.sdp)
                        .put("sdpMid", c0.sdpMid ?: JSONObject.NULL)
                        .put("sdpMLineIndex", c0.sdpMLineIndex)
                )
            }
            override fun onIceCandidatesRemoved(a: Array<out IceCandidate>?) {}
            override fun onSelectedCandidatePairChanged(event: org.webrtc.CandidatePairChangeEvent?) {}
            override fun onAddStream(s: MediaStream?) {}
            override fun onRemoveStream(s: MediaStream?) {}
            override fun onDataChannel(d: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: RtpReceiver?, a: Array<out MediaStream>?) { onRemoteTrack(r?.track()) }
            override fun onTrack(t: RtpTransceiver?) { onRemoteTrack(t?.receiver?.track()) }
            override fun onRemoveTrack(r: RtpReceiver?) {}
        }
        val rtc = PeerConnection.RTCConfiguration(c.ice)
        rtc.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        rtc.iceTransportsType =
            if (c.relayOnly) PeerConnection.IceTransportsType.RELAY else PeerConnection.IceTransportsType.ALL
        val p = f.createPeerConnection(rtc, obs) ?: throw IllegalStateException("createPeerConnection 返回空")
        pc = p

        // 关键：必须用 addTrack 加发送轨，不能用 addTransceiver。
        // 手机当被叫时，libwebrtc 只会复用"用 addTrack 加的、还没绑定 m 行"的发送器去接对方 offer 里的 m 行；
        // 用 addTransceiver 建的不会被复用，会另外多出两个"只收不发"的收发器，我们的音视频就发不出去（日志里就是 a=recvonly）。
        val streams = listOf("call")
        val at = audioTrack
        if (at != null) p.addTrack(at, streams)
        var vt: VideoTrack? = videoTrack
        if (vt == null) {
            // 没开摄像头开始通话：先挂一个不出画面的占位视频轨，之后开摄像头时再换成真的
            val src = f.createVideoSource(false)
            placeholderSource = src
            val ph = f.createVideoTrack("cam-ph", src)
            ph.setEnabled(false)
            placeholderTrack = ph
            vt = ph
        }
        p.addTrack(vt, streams)

        val di = DataChannel.Init()
        di.negotiated = true
        di.id = 0
        val ch = p.createDataChannel("ctl", di)
        dc = ch
        ch.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(prev: Long) {}
            override fun onStateChange() {
                dcStateName = w3c(ch.state().name)
                emit(JSONObject().put("t", "dcState").put("state", dcStateName))
            }
            override fun onMessage(b: DataChannel.Buffer?) {
                if (b == null || b.binary) return
                val bytes = ByteArray(b.data.remaining())
                b.data.get(bytes)
                emit(JSONObject().put("t", "dc").put("data", String(bytes, Charsets.UTF_8)))
            }
        })
        emitPcState()
    }

    private fun onRemoteTrack(t: MediaStreamTrack?) {
        if (t == null) return
        if (t.kind() != MediaStreamTrack.VIDEO_TRACK_KIND) return
        val vt = t as? VideoTrack ?: return
        if (remoteTrack === vt) return
        try { remoteTrack?.removeSink(remoteSink) } catch (_: Throwable) {}
        remoteTrack = vt
        remoteSink.first = false
        try {
            vt.setEnabled(true)
            vt.addSink(remoteSink)
        } catch (e: Throwable) { log("接远端视频失败: " + e.message) }
        emit(JSONObject().put("t", "remoteVideo").put("on", true))
    }

    fun onServiceFailed() {
        if (!active) return
        emit(JSONObject().put("t", "error").put("why", "service"))
        close("service")
    }

    fun close(reason: String): String {
        if (!active || closing) return "ok"
        closing = true
        val hh = h
        if (hh == null) { finishClose(reason); return "ok" }
        hh.post {
            try { doClose(reason) } catch (e: Throwable) { log("关闭异常: " + e.message) }
            finishClose(reason)
        }
        return "ok"
    }

    private fun doClose(reason: String) {
        log("close: " + reason)
        h?.removeCallbacksAndMessages(null)
        try { remoteTrack?.removeSink(remoteSink) } catch (_: Throwable) {}
        try { videoTrack?.removeSink(localSink) } catch (_: Throwable) {}
        remoteTrack = null
        try { dc?.unregisterObserver() } catch (_: Throwable) {}
        try { dc?.close() } catch (_: Throwable) {}
        try { dc?.dispose() } catch (_: Throwable) {}
        dc = null
        try { pc?.close() } catch (_: Throwable) {}
        try { pc?.dispose() } catch (_: Throwable) {}
        pc = null
        try { placeholderTrack?.dispose() } catch (_: Throwable) {}
        placeholderTrack = null
        try { placeholderSource?.dispose() } catch (_: Throwable) {}
        placeholderSource = null
        expectStop = true
        try { capturer?.stopCapture() } catch (_: Throwable) {}
        try { capturer?.dispose() } catch (_: Throwable) {}
        capturer = null
        try { helper?.dispose() } catch (_: Throwable) {}
        helper = null
        try { videoTrack?.dispose() } catch (_: Throwable) {}
        videoTrack = null
        try { videoSource?.dispose() } catch (_: Throwable) {}
        videoSource = null
        try { audioTrack?.dispose() } catch (_: Throwable) {}
        audioTrack = null
        try { audioSource?.dispose() } catch (_: Throwable) {}
        audioSource = null
        try { factory?.dispose() } catch (_: Throwable) {}
        factory = null
        try { adm?.release() } catch (_: Throwable) {}
        adm = null
        restoreAudio()
        pendingCands.clear()
    }

    private fun finishClose(reason: String) {
        val app = appCtx
        main.post {
            releaseViews()
            try { egl?.release() } catch (_: Throwable) {}
            egl = null
        }
        if (app != null) CallService.stop(app)
        emit(JSONObject().put("t", "closed").put("why", reason))
        active = false
        closing = false
        cfg = null
        quitThread()
    }

    private fun quitThread() {
        val t = thread
        thread = null
        h = null
        try { t?.quitSafely() } catch (_: Throwable) {}
    }

    // ======================================================== 协商（页面驱动）

    private fun sdpEvt(rid: String, ok: Boolean, d: SessionDescription?, why: String?) {
        val o = JSONObject().put("t", "sdp").put("rid", rid).put("ok", ok)
        if (d != null) o.put("type", d.type.canonicalForm()).put("sdp", d.description)
        if (why != null) o.put("why", why)
        emit(o)
    }

    fun createOffer(optsJson: String): String {
        if (!active) return "err:notopen"
        val o = try { JSONObject(optsJson) } catch (_: Throwable) { return "err:json" }
        val rid = o.optString("rid")
        val restart = o.optBoolean("iceRestart", false)
        post {
            val p = pc
            if (p == null) { sdpEvt(rid, false, null, "nopc"); return@post }
            val mc = MediaConstraints()
            if (restart) mc.mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
            p.createOffer(object : SdpCb() {
                override fun onCreateSuccess(d: SessionDescription?) { sdpEvt(rid, true, d, null) }
                override fun onCreateFailure(e: String?) { sdpEvt(rid, false, null, e ?: "fail") }
            }, mc)
        }
        return "ok"
    }

    fun createAnswer(rid: String): String {
        if (!active) return "err:notopen"
        post {
            val p = pc
            if (p == null) { sdpEvt(rid, false, null, "nopc"); return@post }
            p.createAnswer(object : SdpCb() {
                override fun onCreateSuccess(d: SessionDescription?) { sdpEvt(rid, true, d, null) }
                override fun onCreateFailure(e: String?) { sdpEvt(rid, false, null, e ?: "fail") }
            }, MediaConstraints())
        }
        return "ok"
    }

    private fun parseDesc(o: JSONObject): SessionDescription {
        val type = SessionDescription.Type.fromCanonicalForm(o.optString("type"))
        return SessionDescription(type, o.optString("sdp", ""))
    }

    fun setLocal(json: String): String {
        if (!active) return "err:notopen"
        val o = try { JSONObject(json) } catch (_: Throwable) { return "err:json" }
        val rid = o.optString("rid")
        post {
            val p = pc
            if (p == null) {
                emit(JSONObject().put("t", "localSet").put("rid", rid).put("ok", false).put("why", "nopc")); return@post
            }
            val d = try { parseDesc(o) } catch (e: Throwable) {
                emit(JSONObject().put("t", "localSet").put("rid", rid).put("ok", false).put("why", "type")); return@post
            }
            p.setLocalDescription(object : SdpCb() {
                override fun onSetSuccess() {
                    emit(JSONObject().put("t", "localSet").put("rid", rid).put("ok", true))
                }
                override fun onSetFailure(e: String?) {
                    emit(JSONObject().put("t", "localSet").put("rid", rid).put("ok", false).put("why", e ?: "fail"))
                }
            }, d)
        }
        return "ok"
    }

    fun setRemote(json: String): String {
        if (!active) return "err:notopen"
        val o = try { JSONObject(json) } catch (_: Throwable) { return "err:json" }
        val rid = o.optString("rid")
        post {
            val p = pc
            if (p == null) {
                emit(JSONObject().put("t", "remoteSet").put("rid", rid).put("ok", false).put("why", "nopc")); return@post
            }
            val d = try { parseDesc(o) } catch (e: Throwable) {
                emit(JSONObject().put("t", "remoteSet").put("rid", rid).put("ok", false).put("why", "type")); return@post
            }
            p.setRemoteDescription(object : SdpCb() {
                override fun onSetSuccess() {
                    post { flushCands() }
                    emit(JSONObject().put("t", "remoteSet").put("rid", rid).put("ok", true))
                }
                override fun onSetFailure(e: String?) {
                    emit(JSONObject().put("t", "remoteSet").put("rid", rid).put("ok", false).put("why", e ?: "fail"))
                }
            }, d)
        }
        return "ok"
    }

    fun addCandidate(json: String): String {
        if (!active) return "err:notopen"
        val o = try { JSONObject(json) } catch (_: Throwable) { return "err:json" }
        val cand = o.optString("candidate", "")
        if (cand.isEmpty()) return "ok"
        val mid = if (o.isNull("sdpMid")) null else o.optString("sdpMid")
        val idx = o.optInt("sdpMLineIndex", 0)
        post {
            val ic = IceCandidate(mid, idx, cand)
            val p = pc
            if (p == null) return@post
            if (p.remoteDescription == null) pendingCands.add(ic)
            else try { p.addIceCandidate(ic) } catch (e: Throwable) { log("addIceCandidate 失败: " + e.message) }
        }
        return "ok"
    }

    private fun flushCands() {
        val p = pc ?: return
        if (p.remoteDescription == null) return
        for (c in pendingCands) {
            try { p.addIceCandidate(c) } catch (_: Throwable) {}
        }
        pendingCands.clear()
    }

    // ======================================================== 数据通道

    fun dcSend(text: String): String {
        val ch = dc ?: return "err:dc"
        if (ch.state() != DataChannel.State.OPEN) return "err:dcstate"
        return try {
            val ok = ch.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8)), false))
            if (ok) "ok" else "err:send"
        } catch (e: Throwable) { "err:" + e.message }
    }

    // ======================================================== 发送参数 / 采集

    private fun applySenderParams(o: JSONObject): String {
        val s = videoSenderNow() ?: return "err:nosender"
        return try {
            val p = s.parameters
            if (p.encodings.isEmpty()) return "err:noenc"
            val e = p.encodings[0]
            if (o.has("maxBps")) {
                val v = o.optInt("maxBps", 0)
                e.maxBitrateBps = if (v > 0) v else null
            }
            if (o.has("maxFps")) {
                val v = o.optInt("maxFps", 0)
                e.maxFramerate = if (v > 0) v else null
            }
            if (o.has("scaleDown")) {
                val v = o.optDouble("scaleDown", 1.0)
                e.scaleResolutionDownBy = if (v >= 1.0) v else null
            }
            if (o.has("active")) e.active = o.optBoolean("active", true)
            if (o.has("degradation")) {
                val d = when (o.optString("degradation")) {
                    "maintain-framerate" -> RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
                    "maintain-resolution" -> RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
                    "balanced" -> RtpParameters.DegradationPreference.BALANCED
                    else -> null
                }
                if (d != null) p.degradationPreference = d
            }
            if (s.setParameters(p)) "ok" else "err:setParameters"
        } catch (e: Throwable) { "err:" + e.message }
    }

    fun setVideoParams(json: String): String {
        if (!active) return "err:notopen"
        val o = try { JSONObject(json) } catch (_: Throwable) { return "err:json" }
        post {
            val r = applySenderParams(o)
            if (r != "ok") log("setVideoParams " + r)
        }
        return "ok"
    }

    fun setCaptureFormat(json: String): String {
        if (!active) return "err:notopen"
        val o = try { JSONObject(json) } catch (_: Throwable) { return "err:json" }
        post {
            val zc = capturer ?: return@post
            val prevFps = capFps
            if (o.has("shortSide")) shortSide = o.optInt("shortSide", shortSide).coerceIn(240, 1440)
            if (o.has("fps")) capFps = o.optInt("fps", capFps).coerceIn(10, 60)
            val sz = captureSize(shortSide)
            val changed = sz.first != capW || sz.second != capH || capFps != prevFps
            capW = sz.first
            capH = sz.second
            if (camOffByUser || !changed) return@post
            expectStop = true
            zc.changeCaptureFormat(capW, capH, capFps)
            try { videoSource?.adaptOutputFormat(capW, capH, capFps) } catch (_: Throwable) {}
            log("采集格式 " + capW + "x" + capH + "@" + capFps)
        }
        return "ok"
    }

    fun setZoom(v: Double): String {
        if (!active) return "err:notopen"
        val zc = capturer ?: return "err:nocam"
        post {
            zc.setZoom(v.toFloat())
            emitCam()
        }
        return "ok"
    }

    fun switchCam(to: String): String {
        if (!active) return "err:notopen"
        val zc = capturer ?: return "err:nocam"
        val front = to != "back"
        post {
            if (zc.isFront() == front) { emitCam(); return@post }
            expectStop = true
            zc.switchFacing(front) { ok ->
                if (!ok) {
                    expectStop = false
                    markCamLost("switch-fail")
                }
                log("切换到" + (if (front) "前置" else "后置") + (if (ok) "成功" else "失败"))
            }
        }
        return "ok"
    }

    fun camEnable(on: Boolean): String {
        if (!active) return "err:notopen"
        post {
            if (on && capturer == null) {
                openCameraOnDemand()
                return@post
            }
            val zc = capturer ?: return@post
            if (on && !camOffByUser && !camLost) {   // 已经开着：页面可能重复调用，不重开（重开会引起一次误报"摄像头丢失"）
                emitCam()
                return@post
            }
            if (!on) {
                camOffByUser = true
                expectStop = true
                videoTrack?.setEnabled(false)
                try { zc.stopCapture() } catch (_: Throwable) {}
                emitCam()
            } else {
                camOffByUser = false
                camLost = false
                videoTrack?.setEnabled(true)
                expectStop = true
                try {
                    zc.startCapture(capW, capH, capFps)
                } catch (e: Throwable) {
                    expectStop = false
                    markCamLost("reopen-fail")
                }
            }
        }
        return "ok"
    }

    /** 不开摄像头开始通话、通话中才打开：现建采集和视频轨，挂到已经协商好的视频发送器上。 */
    private fun openCameraOnDemand() {
        val f = factory ?: return
        val ctx = appCtx ?: return
        val c = cfg ?: return
        if (ctx.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            emit(JSONObject().put("t", "error").put("why", "perm:camera"))
            return
        }
        camOffByUser = false
        camLost = false
        if (startCamera(f, ctx, c)) {
            try { videoSenderNow()?.setTrack(videoTrack, false) } catch (e: Throwable) { log("挂视频轨失败: " + e.message) }
            val p = c.maxBps
            if (p > 0) applySenderParams(JSONObject().put("maxBps", p).put("maxFps", capFps))
            emitCam()
        } else {
            markCamLost("open-fail")
        }
    }

    /** 直接设置整条连接的带宽估计下限 / 起始值 / 上限（bps，0 或不给表示不改）。已知实际上行时可用。 */
    fun setBitrate(json: String): String {
        if (!active) return "err:notopen"
        val o = try { JSONObject(json) } catch (_: Throwable) { return "err:json" }
        post {
            val p = pc ?: return@post
            fun v(k: String): Int? = if (o.optInt(k, 0) > 0) o.optInt(k) else null
            val ok = try { p.setBitrate(v("min"), v("start"), v("max")) } catch (e: Throwable) { false }
            log("setBitrate min=" + v("min") + " start=" + v("start") + " max=" + v("max") + (if (ok) "" else "（失败）"))
        }
        return "ok"
    }

    fun micEnable(on: Boolean): String {
        micOn = on
        try { audioTrack?.setEnabled(on) } catch (_: Throwable) {}
        return "ok"
    }

    // ---- 编码偏好 / 抖动缓冲（用反射，库里没有就返回 err:unsupported）----

    fun setCodecPrefs(json: String): String {
        if (!active) return "err:notopen"
        val o = try { JSONObject(json) } catch (_: Throwable) { return "err:json" }
        val names = ArrayList<String>()
        val only = o.optBoolean("only", false)
        val arr = o.optJSONArray("video")
        if (arr != null) for (i in 0 until arr.length()) names.add(arr.optString(i).uppercase())
        post {
            try {
                val f = factory ?: return@post
                val tr = pc?.transceivers?.firstOrNull { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO }
                    ?: return@post
                val capM = f.javaClass.methods.firstOrNull { it.name == "getRtpReceiverCapabilities" }
                    ?: throw UnsupportedOperationException("no caps")
                val caps = capM.invoke(f, MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)
                @Suppress("UNCHECKED_CAST")
                val codecs = caps.javaClass.getField("codecs").get(caps) as List<Any>
                fun nameOf(c: Any): String = (c.javaClass.getField("name").get(c) as? String ?: "").uppercase()
                val first = ArrayList<Any>()
                for (n in names) for (c in codecs) if (nameOf(c) == n) first.add(c)
                val rest = if (only) emptyList() else codecs.filter { c -> !first.contains(c) }
                if (first.isEmpty()) throw UnsupportedOperationException("没有匹配的编码")
                val m = RtpTransceiver::class.java.methods.firstOrNull { it.name == "setCodecPreferences" }
                    ?: throw UnsupportedOperationException("no setCodecPreferences")
                m.invoke(tr, first + rest)
                log("编码偏好 " + names)
            } catch (e: Throwable) {
                log("setCodecPrefs 不可用: " + e.javaClass.simpleName + " " + e.message)
            }
        }
        return "ok"
    }

    fun setJitterTarget(ms: Int): String {
        if (!active) return "err:notopen"
        if (!hasMethod(RtpReceiver::class.java, "setJitterBufferMinimumDelay")) return "err:unsupported"
        post {
            try {
                for (t in pc?.transceivers ?: emptyList<RtpTransceiver>()) {
                    val r = t.receiver
                    val m = r.javaClass.methods.firstOrNull { it.name == "setJitterBufferMinimumDelay" } ?: continue
                    m.invoke(r, if (ms > 0) ms / 1000.0 else null)
                }
            } catch (e: Throwable) {
                log("setJitterTarget 失败: " + e.message)
            }
        }
        return "ok"
    }

    // ======================================================== 音频路由

    @Suppress("DEPRECATION")
    private fun setupAudioRoute(ctx: Context) {
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (!audioSaved) {
                savedMode = am.mode
                savedSpeaker = am.isSpeakerphoneOn
                audioSaved = true
            }
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            try { am.requestAudioFocus(null, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT) } catch (_: Throwable) {}
            applyRoute(am, route)
        } catch (e: Throwable) {
            log("音频路由初始化失败: " + e.message)
        }
    }

    private fun externalOutputPresent(am: AudioManager): Boolean {
        if (Build.VERSION.SDK_INT < 23) return am.isWiredHeadsetOn || am.isBluetoothA2dpOn
        return try {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                when (it.type) {
                    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> true
                    else -> false
                }
            }
        } catch (_: Throwable) { false }
    }

    @Suppress("DEPRECATION")
    private fun applyRoute(am: AudioManager, r: String) {
        try {
            if (r != "bluetooth") {
                try { if (am.isBluetoothScoOn) { am.stopBluetoothSco(); am.isBluetoothScoOn = false } } catch (_: Throwable) {}
            }
            when (r) {
                "speaker" -> am.isSpeakerphoneOn = true
                "earpiece" -> am.isSpeakerphoneOn = false
                "bluetooth" -> {
                    am.isSpeakerphoneOn = false
                    am.startBluetoothSco()
                    am.isBluetoothScoOn = true
                }
                else -> am.isSpeakerphoneOn = !externalOutputPresent(am)
            }
        } catch (e: Throwable) {
            log("设置音频路由失败: " + e.message)
        }
    }

    fun setAudioRoute(r: String): String {
        if (!active) return "err:notopen"
        val ctx = appCtx ?: return "err:ctx"
        val want = if (r == "speaker" || r == "earpiece" || r == "bluetooth") r else "auto"
        if (want == "bluetooth" && Build.VERSION.SDK_INT >= 31 &&
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            // 蓝牙耳机需要"附近设备"权限：弹系统授权，授权后页面再点一次
            main.post {
                try {
                    ChatActivity.current?.get()?.requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 7011)
                } catch (_: Throwable) {}
            }
            emit(JSONObject().put("t", "needPerm").put("perm", "bluetooth"))
            return "err:perm:bluetooth"
        }
        route = want
        post {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            applyRoute(am, route)
            emit(JSONObject().put("t", "audioRoute").put("route", route))
        }
        return "ok"
    }

    @Suppress("DEPRECATION")
    private fun restoreAudio() {
        val ctx = appCtx ?: return
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            try { if (am.isBluetoothScoOn) { am.stopBluetoothSco(); am.isBluetoothScoOn = false } } catch (_: Throwable) {}
            if (audioSaved) {
                am.isSpeakerphoneOn = savedSpeaker
                am.mode = savedMode
                audioSaved = false
            }
            try { am.abandonAudioFocus(null) } catch (_: Throwable) {}
        } catch (_: Throwable) {}
    }

    // ======================================================== 周期任务（统计 / 摄像头恢复 / 屏幕方向）

    private fun startTick() {
        h?.postDelayed(tickRun, 1000L)
    }

    private val tickRun = object : Runnable {
        override fun run() {
            val hh = h ?: return
            if (!active || closing) return
            try { tick() } catch (e: Throwable) { log("tick 异常: " + e.message) }
            hh.postDelayed(this, 1000L)
        }
    }

    private fun tick() {
        val c = cfg ?: return
        val now = SystemClock.elapsedRealtime()
        if (failSince != 0L && now - failSince >= 30000L) {
            log("连接失败 / 关闭超过 30 秒，结束通话")
            emit(JSONObject().put("t", "error").put("why", "pc-failed"))
            close("pc-failed")
            return
        }
        val zc = capturer
        if (zc != null && !camOffByUser && !expectStop) {
            // 屏幕方向变了：换采集宽高
            val sz = captureSize(shortSide)
            if (sz.first != capW || sz.second != capH) {
                capW = sz.first
                capH = sz.second
                expectStop = true
                zc.changeCaptureFormat(capW, capH, capFps)
                try { videoSource?.adaptOutputFormat(capW, capH, capFps) } catch (_: Throwable) {}
                log("屏幕方向变化 → " + capW + "x" + capH)
            }
        }
        if (zc != null && camLost && !camOffByUser && now - lastCamRetryAt >= 3000L) {
            lastCamRetryAt = now
            try {
                expectStop = true
                zc.stopCapture()
                zc.startCapture(capW, capH, capFps)
            } catch (e: Throwable) {
                expectStop = false
                camRetryFails++
                if (camRetryFails <= 3) log("摄像头重试失败 #" + camRetryFails + ": " + e.message)
            }
        }
        tickN++
        if (c.statsMs > 0L && tickN * 1000L >= c.statsMs) {
            tickN = 0
            pc?.getStats { report -> emitStats(report) }
        }
    }

    /** 页面按需取一次统计（getStats()），结果走 stats 事件。 */
    fun requestStats(): String {
        if (!active) return "err:notopen"
        post { pc?.getStats { report -> emitStats(report) } }
        return "ok"
    }

    /** 通话中换 ICE 服务器 / 传输策略（页面 setConfiguration 对应）。 */
    fun setIce(json: String): String {
        if (!active) return "err:notopen"
        val o = try { JSONObject(json) } catch (_: Throwable) { return "err:json" }
        post {
            val p = pc ?: return@post
            try {
                val c = Cfg(o)
                val rtc = PeerConnection.RTCConfiguration(c.ice)
                rtc.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                rtc.iceTransportsType =
                    if (c.relayOnly) PeerConnection.IceTransportsType.RELAY else PeerConnection.IceTransportsType.ALL
                val ok = p.setConfiguration(rtc)
                log("更新 ICE 配置 " + c.ice.size + " 组" + (if (c.relayOnly) " 仅中继" else "") + (if (ok) "" else "（失败）"))
            } catch (e: Throwable) {
                log("更新 ICE 配置失败: " + e.message)
            }
        }
        return "ok"
    }

    private fun jsonValue(v: Any?): Any? = when (v) {
        null -> JSONObject.NULL
        is Boolean, is String -> v
        is java.math.BigInteger -> if (v.bitLength() < 63) v.toLong() else v.toDouble()
        is Int, is Long -> (v as Number).toLong()
        is Number -> {
            val d = v.toDouble()
            if (d.isNaN() || d.isInfinite()) JSONObject.NULL else d
        }
        is Array<*> -> JSONArray().also { a -> for (x in v) a.put(jsonValue(x)) }
        is Map<*, *> -> JSONObject().also { m -> for ((k, x) in v) m.put(k.toString(), jsonValue(x)) }
        else -> v.toString()
    }

    private fun emitStats(report: org.webrtc.RTCStatsReport?) {
        if (report == null) return
        val arr = JSONArray()
        for (s in report.statsMap.values) {
            val o = JSONObject()
            o.put("id", s.id).put("type", s.type).put("timestamp", s.timestampUs / 1000.0)
            for ((k, v) in s.members) o.put(k, jsonValue(v))
            arr.put(o)
        }
        emit(JSONObject().put("t", "stats").put("stats", arr))
    }

    // ======================================================== 渲染
    // layer = "under"：大画面和小窗都在 WebView 下面（全屏通话，聊天页让出透明区域，页面按钮盖在画面上）
    // layer = "over" ：只有大画面，放在 WebView 上面（小窗模式；视图不拦截触摸）
    // layer = "none" ：全部隐藏

    /** 聊天页（顶层）报告：当前用哪一层、视频窗口（iframe）和小窗（vcL）的屏幕位置。很少变化。 */
    fun setView(json: String): String {
        val o = try { JSONObject(json) } catch (_: Throwable) { return "err:json" }
        viewFrame = o
        scheduleApply()
        return "ok"
    }

    /** 视频页直接报告：本地小窗在视频页自己里面的位置、是否交换画面、对方画面是否可见。拖动时高频变化，不再绕聊天页。 */
    fun setLocalRect(json: String): String {
        val o = try { JSONObject(json) } catch (_: Throwable) { return "err:json" }
        viewLocal = o
        scheduleApply()
        return "ok"
    }

    private fun scheduleApply() {
        if (!active) return
        if (applyPending.compareAndSet(false, true)) {
            main.post {
                applyPending.set(false)
                applyView()
            }
        }
    }

    private fun slotSpec(
        x: Double, y: Double, w: Double, h: Double, radius: Double, fit: String, visible: Boolean, src: String
    ): JSONObject = JSONObject().put("x", x).put("y", y).put("w", w).put("h", h)
        .put("radius", radius).put("fit", fit).put("visible", visible).put("src", src)

    private fun applyView() {
        if (!active) return
        val chat = try { ChatActivity.current?.get() } catch (_: Throwable) { null } ?: return
        val root = chat.overlayRoot() ?: return
        val wv = chat.chatWebView() ?: return
        wv.setBackgroundColor(Color.TRANSPARENT)
        root.setBackgroundColor(Color.BLACK)
        val dens = wv.resources.displayMetrics.density
        val fr = viewFrame
        val lc = viewLocal
        val layer = fr?.optString("layer", "none") ?: "none"
        if (layer != lastLayer) lastLayer = layer
        val frame = fr?.optJSONObject("frame")
        val win = fr?.optJSONObject("win")
        val loc = lc?.optJSONObject("local")
        val rem = lc?.optJSONObject("remote")
        val iw = lc?.optDouble("iw", 0.0) ?: 0.0
        val ih = lc?.optDouble("ih", 0.0) ?: 0.0
        val swapped = lc?.optBoolean("swapped", false) ?: false
        val remoteOk = rem?.optBoolean("visible", true) ?: true
        val fit = rem?.optString("fit", "cover") ?: "cover"
        val bigSrc = if (swapped) "local" else "remote"
        val smallSrc = if (swapped) "remote" else "local"
        // 对方关了摄像头：让开，露出页面上的头像（交换画面后大窗是自己，不受影响）
        val bigVisible = remoteOk || swapped

        var big: JSONObject? = null
        if (layer == "under" && frame != null) {
            big = slotSpec(frame.optDouble("x"), frame.optDouble("y"), frame.optDouble("w"), frame.optDouble("h"), 0.0, fit, bigVisible, bigSrc)
        } else if (layer == "over" && win != null) {
            big = slotSpec(win.optDouble("x"), win.optDouble("y"), win.optDouble("w"), win.optDouble("h"), win.optDouble("radius", 0.0), fit, bigVisible, bigSrc)
        }
        var small: JSONObject? = null
        if (layer != "none" && frame != null && loc != null && iw > 0.0 && ih > 0.0) {
            val sx = frame.optDouble("w") / iw
            val sy = frame.optDouble("h") / ih
            val bd = loc.optDouble("border", 0.0)
            // 往里缩进边框宽度，让页面画的绿框露出来；小窗画面在网页上面，所以盖在日志上面（和原来的层级一致）
            small = slotSpec(
                frame.optDouble("x") + (loc.optDouble("x") + bd) * sx,
                frame.optDouble("y") + (loc.optDouble("y") + bd) * sy,
                (loc.optDouble("w") - 2 * bd) * sx,
                (loc.optDouble("h") - 2 * bd) * sy,
                Math.max(0.0, loc.optDouble("radius", 0.0) - bd) * sx,
                "cover", loc.optBoolean("visible", false), smallSrc
            )
        }
        placeSlot(chat, root, wv, 0, if (layer == "under") big else null, dens)
        placeSlot(chat, root, wv, 1, if (layer == "over") big else null, dens)
        placeSlot(chat, root, wv, 2, small, dens)
        // 小窗平时在最上面（盖住日志）；只有控制面板 / 弹窗压到它时才退到网页下面。应用内小窗、对方关摄像头时保持最上面
        orderSmall(root, wv, layer == "under" && bigVisible && lc?.optBoolean("cover", false) == true)
    }

    private fun orderSmall(root: FrameLayout, wv: View, under: Boolean) {
        val s = views[2] ?: return
        if (s.parent !== root) return
        val isUnder = root.indexOfChild(s) < root.indexOfChild(wv)
        if (under && !isUnder) {
            root.removeView(s)
            root.addView(s, root.indexOfChild(wv))
        } else if (!under && isUnder) {
            s.bringToFront()
        }
    }

    private fun releaseSlot(i: Int) {
        val v = views[i] ?: return
        try { (v.parent as? ViewGroup)?.removeView(v) } catch (_: Throwable) {}
        try {
            when (v) {
                is SurfaceViewRenderer -> v.release()
                is NcTextureRenderer -> v.release()
            }
        } catch (_: Throwable) {}
        views[i] = null
    }

    private fun placeSlot(
        chat: ChatActivity, root: FrameLayout, wv: android.webkit.WebView,
        slot: Int, spec: JSONObject?, dens: Float
    ) {
        var r = views[slot]
        if (r != null && r.parent !== root) {
            // Activity 重建过：旧视图作废
            releaseSlot(slot)
            r = null
        }
        val visible = spec != null && spec.optBoolean("visible", false)
        val x = (spec?.optDouble("x", 0.0) ?: 0.0).toFloat()
        val y = (spec?.optDouble("y", 0.0) ?: 0.0).toFloat()
        val w = ((spec?.optDouble("w", 0.0) ?: 0.0) * dens).toInt()
        val hh = ((spec?.optDouble("h", 0.0) ?: 0.0) * dens).toInt()
        if (!visible || w <= 0 || hh <= 0) {
            r?.visibility = View.GONE
            return
        }
        slotSrc[slot] = spec?.optString("src", "remote") ?: "remote"
        if (r == null) {
            val ectx = egl?.eglBaseContext ?: return
            val lp = FrameLayout.LayoutParams(w, hh)
            var nv: View? = null
            try {
                if (slot == 0) {
                    val nr = SurfaceViewRenderer(chat)
                    nr.init(ectx, null)
                    nr.setEnableHardwareScaler(true)
                    nr.isClickable = false
                    nr.isFocusable = false
                    root.addView(nr, 0, lp)   // 大画面永远在最底层，不能盖住下面的小窗
                    nv = nr
                } else {
                    val nr = NcTextureRenderer(chat)
                    nr.init(ectx)
                    nr.isClickable = false
                    nr.isFocusable = false
                    root.addView(nr, root.childCount, lp)
                    // 小窗（槽 2）必须在大画面（槽 1）上面：槽 1 后创建时把槽 2 提到最上
                    if (slot == 1) views[2]?.bringToFront()
                    nv = nr
                }
            } catch (e: Throwable) {
                log("渲染器初始化失败: " + e.message)
                return
            }
            val made = nv ?: return
            r = made
            views[slot] = made
            log("渲染器已创建 槽" + slot + (if (slot == 0) "（SurfaceView）" else "（TextureView，可圆角）"))
        }
        // 位置用平移，大小变了才改布局：拖动时不用每次重新布局
        val lp = (r.layoutParams as? FrameLayout.LayoutParams) ?: FrameLayout.LayoutParams(w, hh)
        if (lp.width != w || lp.height != hh || lp.leftMargin != 0 || lp.topMargin != 0) {
            lp.width = w
            lp.height = hh
            lp.leftMargin = 0
            lp.topMargin = 0
            r.layoutParams = lp
        }
        r.translationX = wv.left + x * dens
        r.translationY = wv.top + y * dens
        val fit = spec?.optString("fit", "cover") ?: "cover"
        (r as? SurfaceViewRenderer)?.let {
            it.setScalingType(
                if (fit == "contain") RendererCommon.ScalingType.SCALE_ASPECT_FIT
                else RendererCommon.ScalingType.SCALE_ASPECT_FILL
            )
            it.setMirror(false)
        }
        val rad = ((spec?.optDouble("radius", 0.0) ?: 0.0) * dens).toFloat()
        if ((r.tag as? Float) != rad) {
            r.tag = rad
            if (rad > 0f) {
                r.outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, o: Outline) { o.setRoundRect(0, 0, v.width, v.height, rad) }
                }
                r.clipToOutline = true
            } else {
                r.clipToOutline = false
            }
            r.invalidateOutline()
        }
        r.visibility = View.VISIBLE
    }

    private fun releaseViews() {
        for (i in 0 until 3) releaseSlot(i)
        slotSrc[0] = "remote"; slotSrc[1] = "remote"; slotSrc[2] = "local"
        lastLayer = "none"
        try {
            val chat = ChatActivity.current?.get()
            chat?.chatWebView()?.setBackgroundColor(Color.WHITE)
            chat?.overlayRoot()?.background = null
        } catch (_: Throwable) {}
    }

    // ======================================================== 页面重载后重新附着

    fun attach(): String {
        val o = JSONObject()
        o.put("alive", active && !closing)
        if (!active) return o.toString()
        o.put("signaling", sigState).put("connection", connState).put("ice", iceState)
            .put("gathering", gatherState).put("dcState", dcStateName)
        val zc = capturer
        val cam = JSONObject()
            .put("facing", if (zc != null && !zc.isFront()) "back" else "front")
            .put("w", capW).put("h", capH).put("fps", capFps)
            .put("on", !camOffByUser && videoTrack != null).put("lost", camLost)
        val z = zoomJson()
        if (z != null) cam.put("zoom", z)
        o.put("cam", cam)
        o.put("mic", micOn).put("route", route)
        o.put("remoteVideo", remoteTrack != null)
        o.put("remoteW", remoteSink.w).put("remoteH", remoteSink.hgt)
        o.put("lastLayer", lastLayer)
        o.put("caps", caps())
        return o.toString()
    }

    /** 当前是否有原生通话在进行（给桥和其他模块用）。 */
    fun isActive(): Boolean = active && !closing
}
