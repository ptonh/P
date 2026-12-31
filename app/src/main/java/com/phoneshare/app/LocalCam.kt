package com.phoneshare.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import org.webrtc.CapturerObserver
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

/**
 * 本机摄像头（只为用上镜头倍率）：
 * 原生用 ZoomCameraCapturer 采集（有倍率），通过一条只在本机内的 WebRTC 连接（不带 ICE 服务器，只有本机候选）
 * 把画面发给页面里的接收端；页面拿到的是一条普通视频轨，之后一切沿用页面原来的视频逻辑
 * （小窗、翻转、静音、重连、发给对方）。本类不碰共享会话、不叠预览视图、不动 NativeShare 的状态。
 *
 * 信令只有一来一回：页面发 offer（已含本机候选）→ 这里回 answer（事件 t=lcam,k=answer）。
 * 同一时间只有一路；页面在开新的之前一定先停旧的。
 */
object LocalCam {
    private class Sess(val sid: String) {
        @Volatile var closed = false
        @Volatile var answered = false
        @Volatile var localSet = false
        var pc: PeerConnection? = null
        var zc: ZoomCameraCapturer? = null
        var helper: SurfaceTextureHelper? = null
        var source: VideoSource? = null
        var track: VideoTrack? = null
        var facing = "back"
        var w = 0
        var h = 0
        var fps = 30
        var capFps = 30
        var reqLong = 0
        var reqShort = 0
        var maxBps = 8_000_000
    }

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    @Volatile private var cur: Sess? = null

    private fun isInUse(e: Throwable): Boolean {
        val m = (e.message ?: "") + " " + e.javaClass.simpleName
        return m.contains("CAMERA_IN_USE", true) ||
            m.contains("InUse", true) ||
            m.contains("occupied", true) ||
            m.contains("higher-priority", true) ||
            m.contains("cam err", true) ||
            (e is android.hardware.camera2.CameraAccessException &&
                e.reason == android.hardware.camera2.CameraAccessException.CAMERA_IN_USE)
    }

    private fun evt(sid: String, k: String): JSONObject =
        JSONObject().put("t", "lcam").put("k", k).put("sid", sid)

    /** 页面调用：开始一路本机摄像头。立刻返回 "ok"，结果通过事件（answer / error）回来。 */
    fun start(ctx: Context, jo: JSONObject): String {
        val sid = jo.optString("sid", "")
        val sdp = jo.optString("sdp", "")
        if (sid.isEmpty() || sdp.isEmpty()) return "err:args"
        val s = Sess(sid)
        s.facing = if (jo.optString("facing", "back") == "front") "front" else "back"
        s.fps = jo.optInt("fps", 30).coerceIn(10, 60)
        val shortSide = jo.optInt("shortSide", 720).coerceIn(360, 2160)
        s.maxBps = jo.optInt("maxBps", 8_000_000).coerceIn(1_000_000, 30_000_000)
        val zoomV = jo.optDouble("zoom", 1.0).toFloat()
        val old: Sess?
        synchronized(lock) {
            old = cur
            cur = s
        }
        if (old != null) teardown(old, "replaced")
        Thread({ run(ctx.applicationContext, s, sdp, shortSide, zoomV) }, "lcam-start").start()
        return "ok"
    }

    private fun run(ctx: Context, s: Sess, offerSdp: String, shortSide: Int, zoomV: Float) {
        try {
            val f = NativeShare.sharedFactory(ctx) ?: throw IllegalStateException("no factory")
            val egl = NativeShare.sharedEgl() ?: throw IllegalStateException("no egl")
            val helper = SurfaceTextureHelper.create("lcam", egl.eglBaseContext)
            s.helper = helper
            val src = f.createVideoSource(false)
            s.source = src
            val real = src.capturerObserver
            val obs = object : CapturerObserver {
                override fun onCapturerStarted(success: Boolean) { real.onCapturerStarted(success) }
                override fun onCapturerStopped() {
                    real.onCapturerStopped()
                    if (!s.closed && s.answered) fail(s, "摄像头被系统收回")
                }
                override fun onFrameCaptured(frame: VideoFrame) { real.onFrameCaptured(frame) }
            }

            // 一律按横向 16:9 请求；方向由采集器按重力贴在帧上
            val long = (shortSide * 16 / 9).let { it - it % 2 }
            s.reqLong = long
            s.reqShort = shortSide
            s.capFps = s.fps.coerceIn(15, 60)
            Logx.add("[诊断] LocalCam 开启: 请求=${long}x$shortSide fps=${s.fps} facing=${s.facing} zoom=$zoomV")

            // 页面刚停掉网页摄像头，系统释放摄像头可能慢一点：占用时重试几次
            var zc: ZoomCameraCapturer? = null
            var lastErr: Throwable? = null
            for (attempt in 1..4) {
                if (s.closed) return
                val c = ZoomCameraCapturer(ctx, s.facing == "front")
                try {
                    c.initialize(helper, ctx, obs)
                    c.setOutputLimit(s.reqLong, s.reqShort)
                    c.startCapture(s.reqLong, s.reqShort, s.fps)
                    zc = c
                    break
                } catch (e: Throwable) {
                    lastErr = e
                    try { c.stopCapture() } catch (_: Throwable) {}
                    try { c.dispose() } catch (_: Throwable) {}
                    if (!isInUse(e) || attempt == 4) break
                    Thread.sleep(300)
                }
            }
            if (zc == null) throw (lastErr ?: IllegalStateException("摄像头打不开"))
            s.zc = zc
            if (s.closed) return
            // 回报给网页的是“转正后”的宽高
            val size = zc.sentSize()
            val sideways = zc.rotationTag() % 180 == 90
            s.w = if (sideways) size.second else size.first
            s.h = if (sideways) size.first else size.second
            try { src.adaptOutputFormat(s.w, s.h, s.fps) } catch (_: Throwable) {}
            // 转屏后把新的宽高告诉网页
            val cap: ZoomCameraCapturer = zc
            cap.onTagChanged = { tag ->
                val sz = cap.sentSize()
                val side = tag % 180 == 90
                val nw = if (side) sz.second else sz.first
                val nh = if (side) sz.first else sz.second
                if (!s.closed && s.answered && (nw != s.w || nh != s.h)) {
                    s.w = nw
                    s.h = nh
                    NativeShare.emitExternal(evt(s.sid, "size").put("w", nw).put("h", nh))
                }
            }
            if (zoomV > 0f && Math.abs(zoomV - 1f) > 0.001f) zc.setZoom(zoomV)

            val tr = f.createVideoTrack("lcam0", src)
            tr.setEnabled(true)
            try {
                val m = tr.javaClass.methods.firstOrNull { it.name == "setContentHint" }
                m?.invoke(tr, "motion")
            } catch (_: Throwable) {}
            s.track = tr

            val pc = createPc(f, s) ?: throw IllegalStateException("创建本机连接失败")
            s.pc = pc
            pc.setRemoteDescription(object : SdpObserver {
                override fun onCreateSuccess(d: SessionDescription?) {}
                override fun onSetSuccess() { afterRemote(pc, tr, s) }
                override fun onCreateFailure(e: String?) {}
                override fun onSetFailure(e: String?) { fail(s, "setRemote: $e") }
            }, SessionDescription(SessionDescription.Type.OFFER, offerSdp))
        } catch (e: Throwable) {
            Logx.add("[本机摄像头] 启动失败 ${e.javaClass.simpleName}: ${e.message}")
            fail(s, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun createPc(f: PeerConnectionFactory, s: Sess): PeerConnection? {
        // 不带 ICE 服务器：只在本机内回环，不走网络、不用中继
        val cfg = PeerConnection.RTCConfiguration(emptyList())
        cfg.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        cfg.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        cfg.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
        val obs = object : PeerConnection.Observer {
            override fun onSignalingChange(st: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(st: PeerConnection.IceConnectionState?) {
                val name = st?.name ?: return
                if (name == "FAILED" || name == "CLOSED") {
                    if (!s.closed && s.answered) fail(s, "本机连接 $name")
                }
                if (name == "CONNECTED" || name == "COMPLETED") {
                    val p = s.pc
                    if (p != null && !s.closed) applyBitrate(p, s)
                }
            }
            override fun onStandardizedIceConnectionChange(st: PeerConnection.IceConnectionState?) {}
            override fun onConnectionChange(st: PeerConnection.PeerConnectionState?) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(st: PeerConnection.IceGatheringState?) {
                if (st == PeerConnection.IceGatheringState.COMPLETE && s.localSet) emitAnswer(s)
            }
            override fun onIceCandidate(c: org.webrtc.IceCandidate?) {}
            override fun onIceCandidatesRemoved(a: Array<out org.webrtc.IceCandidate>?) {}
            override fun onSelectedCandidatePairChanged(event: org.webrtc.CandidatePairChangeEvent?) {}
            override fun onAddStream(st: org.webrtc.MediaStream?) {}
            override fun onRemoveStream(st: org.webrtc.MediaStream?) {}
            override fun onDataChannel(d: org.webrtc.DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: org.webrtc.RtpReceiver?, a: Array<out org.webrtc.MediaStream>?) {}
            override fun onTrack(transceiver: RtpTransceiver?) {}
            override fun onRemoveTrack(receiver: org.webrtc.RtpReceiver?) {}
        }
        return f.createPeerConnection(cfg, obs)
    }

    private fun afterRemote(pc: PeerConnection, tr: VideoTrack, s: Sess) {
        try {
            if (s.closed) return
            // 页面那边是只收（recvonly），这边把摄像头轨挂到对应的收发器上，答复里就是只发
            val sender = pc.addTrack(tr, listOf("lcam"))
            for (t in pc.transceivers) {
                if (t.sender.id() == sender.id()) {
                    try { t.direction = RtpTransceiver.RtpTransceiverDirection.SEND_ONLY } catch (_: Throwable) {}
                }
            }
            tune(sender, s)
            pc.createAnswer(object : SdpObserver {
                override fun onCreateSuccess(d: SessionDescription?) {
                    if (d == null || s.closed) return
                    pc.setLocalDescription(object : SdpObserver {
                        override fun onCreateSuccess(x: SessionDescription?) {}
                        override fun onSetSuccess() {
                            s.localSet = true
                            applyBitrate(pc, s)
                            if (pc.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE) emitAnswer(s)
                        }
                        override fun onCreateFailure(e: String?) {}
                        override fun onSetFailure(e: String?) { fail(s, "setLocal: $e") }
                    }, d)
                    // 候选收集很快（只有本机地址）；万一没触发完成事件，1.5 秒后按现有内容发出
                    main.postDelayed({ if (s.localSet) emitAnswer(s) }, 1500)
                }
                override fun onSetSuccess() {}
                override fun onCreateFailure(e: String?) { fail(s, "createAnswer: $e") }
                override fun onSetFailure(e: String?) {}
            }, MediaConstraints())
        } catch (e: Throwable) {
            fail(s, "afterRemote: ${e.message}")
        }
    }

    private fun tune(sender: RtpSender, s: Sess) {
        try {
            val p = sender.parameters
            if (p.encodings.isNotEmpty()) {
                p.encodings[0].maxBitrateBps = s.maxBps
                p.encodings[0].minBitrateBps = s.maxBps * 6 / 10
                p.encodings[0].maxFramerate = s.fps
            }
            // 本机回环没有带宽瓶颈：不要因为码率估计去缩分辨率（上一版日志里刚切换时只有 270×480）
            try {
                val m = p.javaClass.getMethod("setDegradationPreference", RtpParameters.DegradationPreference::class.java)
                m.invoke(p, RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION)
            } catch (_: Throwable) {
                try {
                    p.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
                } catch (_: Throwable) {}
            }
            sender.setParameters(p)
        } catch (e: Throwable) {
            Logx.add("[本机摄像头] 设置码率 / 帧率失败: ${e.message}")
        }
    }

    /** 起始码率直接设到上限：本机回环不存在带宽瓶颈，否则带宽估计要从很低的起点慢慢爬，刚切换时画面只有很小的分辨率 */
    private fun applyBitrate(pc: PeerConnection, s: Sess) {
        try {
            val max = s.maxBps
            val ok = pc.setBitrate(max * 6 / 10, max, max)
            Logx.add("[本机摄像头] 起始码率 ${max / 1000}kbps -> $ok")
        } catch (e: Throwable) {
            Logx.add("[本机摄像头] 设置起始码率失败: ${e.message}")
        }
    }

    private fun emitAnswer(s: Sess) {
        synchronized(s) {
            if (s.closed || s.answered) return
            s.answered = true
        }
        val sdp = s.pc?.localDescription?.description
        val zc = s.zc
        if (sdp == null || zc == null) {
            s.answered = false
            fail(s, "没有本机 SDP")
            return
        }
        val z = zc.zoomRange()
        Logx.add("[本机摄像头] 应答已发出 ${s.w}x${s.h} ${s.fps}fps facing=${s.facing} 倍率 ${z.first}-${z.second}")
        NativeShare.emitExternal(
            evt(s.sid, "answer")
                .put("sdp", sdp)
                .put("w", s.w)
                .put("h", s.h)
                .put("fps", s.fps)
                .put("facing", s.facing)
                .put(
                    "zoom", JSONObject()
                        .put("min", z.first.toDouble())
                        .put("max", z.second.toDouble())
                        .put("cur", zc.currentZoom().toDouble())
                )
        )
    }

    private fun fail(s: Sess, why: String) {
        if (s.closed) return
        val k = if (s.answered) "ended" else "error"
        NativeShare.emitExternal(evt(s.sid, k).put("why", why))
        synchronized(lock) { if (cur === s) cur = null }
        teardown(s, why)
    }

    fun setZoom(sid: String, v: Float): String {
        val s = cur ?: return "err:none"
        if (s.sid != sid || s.closed) return "err:sid"
        val zc = s.zc ?: return "err:nocam"
        val r = zc.setZoom(v)
        NativeShare.emitExternal(evt(sid, "zoom").put("cur", r.toDouble()))
        return "ok"
    }

    /** 帧率：只调“送出去的帧率”（不重启摄像头），页面的帧率自适应据此生效 */
    fun setFps(sid: String, fps: Int): String {
        val s = cur ?: return "err:none"
        if (s.sid != sid || s.closed) return "err:sid"
        val want = fps.coerceIn(5, 60)
        s.fps = want
        // 超过当前采集帧率才换帧率区间（不重开摄像头）；降帧只改送出帧率
        if (want > s.capFps) {
            s.capFps = want
            s.zc?.setCaptureFps(want)
        }
        Logx.add("[诊断] LocalCam 改帧率 要求=$fps 生效=${s.fps} 采集帧率=${s.capFps}")
        try { s.source?.adaptOutputFormat(s.w, s.h, s.fps) } catch (_: Throwable) {}
        try {
            val sender = s.pc?.senders?.firstOrNull()
            if (sender != null) tune(sender, s)
        } catch (_: Throwable) {}
        return "ok"
    }

    /** sid 为空 = 不管哪一路都停 */
    fun stop(sid: String) {
        val s: Sess?
        synchronized(lock) {
            val c = cur
            if (c != null && (sid.isEmpty() || c.sid == sid)) {
                s = c
                cur = null
            } else {
                s = null
            }
        }
        if (s != null) teardown(s, "stop")
    }

    fun stopAll() = stop("")

    private fun teardown(s: Sess, why: String) {
        synchronized(s) {
            if (s.closed) return
            s.closed = true
        }
        Thread({
            try { s.pc?.close() } catch (_: Throwable) {}
            try { s.zc?.stopCapture() } catch (_: Throwable) {}
            try { s.zc?.dispose() } catch (_: Throwable) {}
            try { s.pc?.dispose() } catch (_: Throwable) {}
            try { s.track?.dispose() } catch (_: Throwable) {}
            try { s.source?.dispose() } catch (_: Throwable) {}
            try { s.helper?.dispose() } catch (_: Throwable) {}
            Logx.add("[本机摄像头] 已停止（$why）")
        }, "lcam-stop").start()
    }
}
