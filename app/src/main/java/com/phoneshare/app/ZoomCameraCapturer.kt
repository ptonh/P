package com.phoneshare.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.view.Surface
import org.webrtc.CamTransform
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.CameraVideoCapturer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Camera2 采集器：支持数字/逻辑倍率（API30+ CONTROL_ZOOM_RATIO）。
 * openAndStart 在 camera 线程执行；StateCallback/session 回调在独立 callback 线程，避免死锁。
 */
class ZoomCameraCapturer(
    private val appCtx: Context,
    private var facingFront: Boolean
    /**
     * 传进来的宽高当作“横向 16:9”。采集器按摄像头支持的横向尺寸采，抵消安卓的预旋转（前置同时抵消镜像），
     * 再按屏幕方向给每帧贴旋转角度（0/90/180/270），和浏览器摄像头一致；转手机不用重开摄像头。
     */
) : VideoCapturer {
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var callbackThread: HandlerThread? = null
    private var callbackHandler: Handler? = null
    private var surfaceHelper: SurfaceTextureHelper? = null
    private var observer: CapturerObserver? = null
    @Volatile private var camera: CameraDevice? = null
    @Volatile private var session: CameraCaptureSession? = null
    @Volatile private var previewBuilder: CaptureRequest.Builder? = null
    @Volatile private var cameraId: String? = null
    @Volatile private var chars: CameraCharacteristics? = null
    private var width = 720
    private var height = 1280
    private var fps = 30
    private val running = AtomicBoolean(false)
    private var minZoom = 1f
    private var maxZoom = 1f
    private var curZoom = 1f
    @Volatile private var sensorRect: Rect? = null
    @Volatile private var disposed = false

    /** 可选：摄像头丢失 / 出第一帧时通知（RtcSession 的“摄像头丢失自动重试”用）；LocalCam、NativeShare 不设置 */
    @Volatile var events: CameraVideoCapturer.CameraEventsHandler? = null
    @Volatile private var firstFramePending = true
    /** 屏幕方向（Display.rotation 的角度值），和浏览器摄像头同一依据 */
    @Volatile private var deviceDeg = 0
    private var degAt = 0L
    @Volatile private var sensorOri = 90
    private var outW = 1280
    private var outH = 720
    private val diag = CamDiag(appCtx)

    fun zoomRange(): Pair<Float, Float> = Pair(minZoom, maxZoom)
    fun currentZoom(): Float = curZoom
    fun isFront(): Boolean = facingFront
    fun outputSize(): Pair<Int, Int> = Pair(outW, outH)
    /** 中途改采集帧率：不重开摄像头，只把帧率区间换掉后重发采集请求（和改倍率同一做法） */
    fun setCaptureFps(framerate: Int) {
        val target = framerate.coerceIn(15, 60)
        cameraHandler?.post {
            val b = previewBuilder ?: return@post
            val ses = session ?: return@post
            try {
                fps = target
                applyFpsRange(b, target)
                ses.setRepeatingRequest(b.build(), null, callbackHandler)
            } catch (e: Throwable) {
                Logx.add("[摄像头原生] 改帧率失败 ${e.message}")
            }
        }
    }

    /** 30 帧及以下沿用原选法；超过 30 优先固定区间 */
    private fun applyFpsRange(b: CaptureRequest.Builder, fr: Int) {
        try {
            val ranges = chars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            val fixed = if (fr > 30) ranges?.filter { it.upper == fr }?.maxByOrNull { it.lower } else null
            val best = fixed ?: ranges?.firstOrNull { it.upper >= fr } ?: ranges?.lastOrNull()
            Logx.add("[摄像头原生] 请求帧率=$fr 采用区间=$best")
            if (best != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, best)
        } catch (_: Throwable) {}
    }

    /** 送出尺寸上限（横向长边 x 短边）。0 = 不缩。摄像头没有 480p 这类档位时，采大的再缩小送出 */
    @Volatile private var limitLong = 0
    @Volatile private var limitShort = 0
    /** 旋转角度变化时通知（用于回报转正后的宽高） */
    @Volatile var onTagChanged: ((Int) -> Unit)? = null
    private var lastTag = -1

    fun setOutputLimit(long: Int, short: Int) {
        limitLong = long
        limitShort = short
    }

    /** 实际送出的横向尺寸 */
    fun sentSize(): Pair<Int, Int> =
        if (limitShort in 1 until outH) Pair(limitLong, limitShort) else Pair(outW, outH)

    fun rotationTag(): Int {
        val d = screenDeg()
        return (sensorOri + if (facingFront) d else 360 - d) % 360
    }

    /** 每帧都会用到，250 毫秒读一次 */
    @Suppress("DEPRECATION")
    private fun screenDeg(): Int {
        val now = android.os.SystemClock.elapsedRealtime()
        if (degAt == 0L || now - degAt > 250) {
            degAt = now
            try {
                val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
                deviceDeg = wm.defaultDisplay.rotation * 90
            } catch (_: Throwable) {}
        }
        return deviceDeg
    }


    fun setZoom(ratio: Float): Float {
        val r = max(minZoom, min(maxZoom, ratio))
        curZoom = r
        Logx.add("[诊断] 设置倍率 要求=$ratio 实际=$r 范围=$minZoom-$maxZoom")
        cameraHandler?.post {
            try { applyZoomLocked() } catch (_: Throwable) {}
        }
        return curZoom
    }

    /** 同一 VideoSource 内换前后置：停旧再开新 */
    fun switchFacing(front: Boolean, onDone: (Boolean) -> Unit) {
        cameraHandler?.post {
            try {
                if (front == facingFront) {
                    onDone(true)
                    return@post
                }
                val was = running.get()
                val w = width
                val h = height
                val f = fps
                internalStop()
                facingFront = front
                if (was) {
                    try {
                        openAndStart(w, h, f)
                        onDone(running.get())
                    } catch (e: Throwable) {
                        Logx.add("[摄像头原生] 切换失败 ${e.javaClass.simpleName}")
                        onDone(false)
                    }
                } else onDone(true)
            } catch (e: Throwable) {
                onDone(false)
            }
        } ?: onDone(false)
    }

    override fun initialize(
        helper: SurfaceTextureHelper?,
        context: Context?,
        capturerObserver: CapturerObserver?
    ) {
        surfaceHelper = helper
        observer = capturerObserver
    }

    override fun startCapture(width: Int, height: Int, framerate: Int) {
        this.width = width
        this.height = height
        this.fps = framerate.coerceIn(15, 60)
        ensureThread()
        val latch = CountDownLatch(1)
        var err: Throwable? = null
        cameraHandler!!.post {
            try {
                openAndStart(width, height, fps)
            } catch (e: Throwable) {
                err = e
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(8, TimeUnit.SECONDS)) {
            throw IllegalStateException("超时")
        }
        err?.let { throw it }
    }

    override fun stopCapture() {
        val latch = CountDownLatch(1)
        cameraHandler?.post {
            try { internalStop() } finally { latch.countDown() }
        }
        try { latch.await(3, TimeUnit.SECONDS) } catch (_: Throwable) {}
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
        this.width = width
        this.height = height
        this.fps = framerate.coerceIn(15, 60)
        cameraHandler?.post {
            try {
                if (running.get()) {
                    internalStop()
                    openAndStart(width, height, fps)
                }
            } catch (e: Throwable) {
                Logx.add("[摄像头原生] changeFormat 失败 ${e.message}")
            }
        }
    }

    override fun dispose() {
        disposed = true
        try { stopCapture() } catch (_: Throwable) {}
        try { cameraThread?.quitSafely() } catch (_: Throwable) {}
        try { callbackThread?.quitSafely() } catch (_: Throwable) {}
        cameraThread = null
        cameraHandler = null
        callbackThread = null
        callbackHandler = null
    }

    override fun isScreencast(): Boolean = false

    private fun ensureThread() {
        if (cameraThread == null) {
            val t = HandlerThread("zoom-cam")
            t.start()
            cameraThread = t
            cameraHandler = Handler(t.looper)
        }
        if (callbackThread == null) {
            val t = HandlerThread("zoom-cam-cb")
            t.start()
            callbackThread = t
            callbackHandler = Handler(t.looper)
        }
    }

    @SuppressLint("MissingPermission")
    private fun openAndStart(w: Int, h: Int, fr: Int) {
        if (disposed) return
        val helper = surfaceHelper ?: throw IllegalStateException("no helper")
        val obs = observer ?: throw IllegalStateException("no observer")
        val cbH = callbackHandler ?: throw IllegalStateException("no callback handler")
        val cm = appCtx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = pickCameraId(cm) ?: throw IllegalStateException("nocam")
        cameraId = id
        chars = cm.getCameraCharacteristics(id)
        sensorRect = chars?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        computeZoomRange()
        sensorOri = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val size = pickSize(max(w, h), min(w, h))
        val tw = size.first
        val th = size.second
        outW = tw
        outH = th
        helper.setTextureSize(tw, th)
        Logx.add("[采集] 传感器方向=$sensorOri 请求=${w}x$h 实际采集=${tw}x$th 屏幕方向=${screenDeg()}")
        diag.open(cm, id, chars, facingFront, "原生", w, h, tw, th, fr, callbackHandler)
        firstFramePending = true
        helper.startListening(object : VideoSink {
            override fun onFrame(frame: VideoFrame?) {
                if (frame == null) return
                try {
                    val tag = rotationTag()
                    val raw = CamTransform.raw(frame.buffer, facingFront, -sensorOri)
                    if (raw == null) {
                        diag.frame(frame, frame.rotation)
                        obs.onFrameCaptured(frame)
                    } else {
                        var buf: VideoFrame.Buffer = raw
                        if (limitShort in 1 until raw.height) {
                            buf = raw.cropAndScale(0, 0, raw.width, raw.height, limitLong, limitShort)
                            raw.release()
                        }
                        val f = VideoFrame(buf, tag, frame.timestampNs)
                        if (tag != lastTag) {
                            lastTag = tag
                            try { onTagChanged?.invoke(tag) } catch (_: Throwable) {}
                        }
                        try {
                            diag.frame(f, tag)
                            obs.onFrameCaptured(f)
                        } finally {
                            f.release()
                        }
                    }
                } catch (e: Throwable) {
                    if (firstFramePending) Logx.add("[摄像头原生] 帧处理失败 ${e.javaClass.simpleName}: ${e.message}")
                }
                if (firstFramePending) {
                    firstFramePending = false
                    try { events?.onFirstFrameAvailable() } catch (_: Throwable) {}
                }
            }
        })
        obs.onCapturerStarted(true)
        val surface = Surface(helper.surfaceTexture)
        val latch = CountDownLatch(1)
        var openErr: Throwable? = null
        // 回调必须投到独立 callback 线程，不能与当前执行 openAndStart 的 camera 线程相同
        cm.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                camera = device
                try {
                    val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                    builder.addTarget(surface)
                    applyFpsRange(builder, fr)
                    applyFocusAndStabilization(builder)
                    previewBuilder = builder
                    applyZoomToBuilder(builder)
                    device.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(sess: CameraCaptureSession) {
                            session = sess
                            try {
                                sess.setRepeatingRequest(builder.build(), null, cbH)
                                running.set(true)
                            } catch (e: Throwable) {
                                openErr = e
                            }
                            latch.countDown()
                        }
                        override fun onConfigureFailed(sess: CameraCaptureSession) {
                            openErr = IllegalStateException("session")
                            latch.countDown()
                        }
                    }, cbH)
                } catch (e: Throwable) {
                    openErr = e
                    latch.countDown()
                }
            }
            override fun onDisconnected(device: CameraDevice) {
                try { device.close() } catch (_: Throwable) {}
                if (camera === device) camera = null
                running.set(false)
                try { obs.onCapturerStopped() } catch (_: Throwable) {}
                try { events?.onCameraDisconnected() } catch (_: Throwable) {}
            }
            override fun onError(device: CameraDevice, error: Int) {
                try { device.close() } catch (_: Throwable) {}
                openErr = IllegalStateException("cam err $error")
                latch.countDown()
                try { events?.onCameraError("cam err $error") } catch (_: Throwable) {}
            }
        }, cbH)
        val ok = latch.await(5, TimeUnit.SECONDS)
        if (!ok) {
            try { internalStop() } catch (_: Throwable) {}
            throw IllegalStateException("超时")
        }
        openErr?.let {
            try { internalStop() } catch (_: Throwable) {}
            throw it
        }
        if (!running.get()) throw IllegalStateException("not running")
        Logx.add("[摄像头原生] 开始 facing=${if (facingFront) "front" else "back"} 分辨率=${w}x${h} fps=$fr")
        Logx.add("[摄像头原生] 倍率范围 min=$minZoom max=$maxZoom")
    }

    private fun internalStop() {
        running.set(false)
        diag.close()
        try { session?.close() } catch (_: Throwable) {}
        session = null
        previewBuilder = null
        try { camera?.close() } catch (_: Throwable) {}
        camera = null
        try { surfaceHelper?.stopListening() } catch (_: Throwable) {}
        try { observer?.onCapturerStopped() } catch (_: Throwable) {}
    }

    private fun pickCameraId(cm: CameraManager): String? {
        val want = if (facingFront)
            CameraCharacteristics.LENS_FACING_FRONT
        else
            CameraCharacteristics.LENS_FACING_BACK
        for (id in cm.cameraIdList) {
            val c = cm.getCameraCharacteristics(id)
            if (c.get(CameraCharacteristics.LENS_FACING) == want) return id
        }
        return cm.cameraIdList.firstOrNull()
    }

    /** 摄像头支持列表里取请求尺寸；没有就取不超过它的最大 16:9 */
    private fun pickSize(long: Int, short: Int): Pair<Int, Int> {
        val sizes = chars?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(SurfaceTexture::class.java) ?: return Pair(long, short)
        if (sizes.any { it.width == long && it.height == short }) return Pair(long, short)
        val wide = sizes.filter { it.width * 9 == it.height * 16 }
        val pick = wide.filter { it.width <= long }.maxByOrNull { it.width }
            ?: wide.minByOrNull { it.width }
            ?: sizes.minByOrNull { abs(it.width - long) + abs(it.height - short) }
        return if (pick != null) Pair(pick.width, pick.height) else Pair(long, short)
    }

    /** 和库自带采集器一致：支持时连续视频对焦；有光学防抖就开，否则用电子防抖 */
    private fun applyFocusAndStabilization(b: CaptureRequest.Builder) {
        var af = "不支持"
        var stab = "不支持"
        try {
            val modes = chars?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            if (modes?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                af = "连续视频"
            }
        } catch (_: Throwable) {}
        try {
            val ois = chars?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            val eis = chars?.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            if (ois?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true) {
                b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                stab = "光学"
            } else if (eis?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true) {
                b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
                stab = "电子"
            }
        } catch (_: Throwable) {}
        Logx.add("[摄像头原生] 对焦=$af 防抖=$stab")
    }

    private fun computeZoomRange() {
        minZoom = 1f
        maxZoom = 1f
        val c = chars ?: return
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                @Suppress("UNCHECKED_CAST")
                val range = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) as? Range<Float>
                if (range != null) {
                    minZoom = range.lower
                    maxZoom = range.upper
                }
            } else {
                val maxD = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
                maxZoom = max(1f, maxD)
            }
        } catch (_: Throwable) {}
        if (curZoom < minZoom || curZoom > maxZoom) curZoom = minZoom.coerceAtLeast(1f)
    }

    private fun applyZoomLocked() {
        val b = previewBuilder ?: return
        val s = session ?: return
        applyZoomToBuilder(b)
        try {
            s.setRepeatingRequest(b.build(), null, callbackHandler)
        } catch (_: Throwable) {}
    }

    private fun applyZoomToBuilder(b: CaptureRequest.Builder) {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                b.set(CaptureRequest.CONTROL_ZOOM_RATIO, curZoom)
            } else {
                val sr = sensorRect ?: return
                val maxD = maxZoom.coerceAtLeast(1f)
                val z = curZoom.coerceIn(1f, maxD)
                val cx = sr.centerX()
                val cy = sr.centerY()
                val w = (sr.width() / z).roundToInt().coerceAtLeast(2)
                val h = (sr.height() / z).roundToInt().coerceAtLeast(2)
                val left = (cx - w / 2).coerceIn(sr.left, sr.right - w)
                val top = (cy - h / 2).coerceIn(sr.top, sr.bottom - h)
                b.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + w, top + h))
            }
        } catch (_: Throwable) {}
    }

    companion object {
        fun probe(ctx: Context): org.json.JSONObject {
            val o = org.json.JSONObject()
            val cams = org.json.JSONObject()
            try {
                val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                for (facing in listOf("back", "front")) {
                    val front = facing == "front"
                    val want = if (front) CameraCharacteristics.LENS_FACING_FRONT
                    else CameraCharacteristics.LENS_FACING_BACK
                    var found: CameraCharacteristics? = null
                    for (id in cm.cameraIdList) {
                        val c = cm.getCameraCharacteristics(id)
                        if (c.get(CameraCharacteristics.LENS_FACING) == want) {
                            found = c
                            break
                        }
                    }
                    if (found == null) {
                        cams.put(facing, org.json.JSONObject.NULL)
                        continue
                    }
                    var minZ = 1.0
                    var maxZ = 1.0
                    try {
                        if (Build.VERSION.SDK_INT >= 30) {
                            @Suppress("UNCHECKED_CAST")
                            val range = found.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) as? Range<Float>
                            if (range != null) {
                                minZ = range.lower.toDouble()
                                maxZ = range.upper.toDouble()
                            }
                        } else {
                            val maxD = found.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
                            maxZ = max(1f, maxD).toDouble()
                        }
                    } catch (_: Throwable) {}
                    cams.put(facing, org.json.JSONObject().put("min", minZ).put("max", maxZ))
                }
                o.put("ok", true).put("cams", cams)
            } catch (e: Throwable) {
                o.put("ok", false).put("why", "err:${e.javaClass.simpleName}")
            }
            return o
        }
    }
}
