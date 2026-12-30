package com.phoneshare.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.graphics.Rect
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
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.TextureBufferImpl
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Camera2 采集器：支持数字/逻辑倍率（API30+ CONTROL_ZOOM_RATIO）。
 * openAndStart 在 camera 线程执行；StateCallback/session 回调在独立 callback 线程，避免死锁。
 */
class ZoomCameraCapturer(
    private val appCtx: Context,
    private var facingFront: Boolean,
    /** true = 旧流程（直接要求 w×h 的竖向缓冲，NativeShare 一直这样用）；false = 标准流程（查摄像头支持的尺寸 + 帧旋转，不拉伸） */
    private val legacy: Boolean = true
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
    @Volatile private var rotBase = 0      // 按传感器方向和屏幕方向算出的帧旋转
    @Volatile private var rotOffset = 0    // 运行中发现方向不对时叠加的修正（90 的倍数）
    private var width = 720
    private var height = 1280
    private var fps = 30
    private val running = AtomicBoolean(false)
    private var minZoom = 1f
    private var maxZoom = 1f
    private var curZoom = 1f
    @Volatile private var sensorRect: Rect? = null
    @Volatile private var disposed = false

    fun zoomRange(): Pair<Float, Float> = Pair(minZoom, maxZoom)
    fun currentZoom(): Float = curZoom
    fun isFront(): Boolean = facingFront

    fun setZoom(ratio: Float): Float {
        val r = max(minZoom, min(maxZoom, ratio))
        curZoom = r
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
                rotOffset = 0   // 前后置的方向修正各自重新判断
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
        var tw = w
        var th = h
        if (!legacy) {
            // 标准流程（和 WebRTC 自带的 Camera2Session 一致）：缓冲用摄像头真正支持的尺寸，方向用帧旋转标记，
            // 最后要几比几由 VideoSource 裁剪，不拉伸。
            val sz = chooseStreamSize(w, h)
            if (sz != null) { tw = sz.first; th = sz.second }
            val rot = frameRotationDegrees()
            rotBase = rot
            try { helper.setFrameRotation((rot + rotOffset) % 360) } catch (_: Throwable) {}
            logCaptureDiag(w, h, tw, th, (rot + rotOffset) % 360)
        } else {
            try { helper.setFrameRotation(0) } catch (_: Throwable) {}
            Logx.add("[取景] 旧模式：直接要求 ${w}x${h}")
        }
        helper.setTextureSize(tw, th)
        val sensorDeg = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val front = facingFront
        helper.startListening(object : VideoSink {
            override fun onFrame(frame: VideoFrame?) {
                if (frame == null) return
                // 标准流程：先抵消纹理矩阵里已带的传感器方向（前置再去镜像），之后帧旋转标记才正确
                val fixed = if (legacy) null else try { unrotateSensor(frame, sensorDeg, front) } catch (_: Throwable) { null }
                try {
                    obs.onFrameCaptured(fixed ?: frame)
                } catch (_: Throwable) {
                } finally {
                    fixed?.release()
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
                    try {
                        val ranges = chars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                        val best = ranges?.firstOrNull { it.upper >= fr } ?: ranges?.lastOrNull()
                        if (best != null) builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, best)
                    } catch (_: Throwable) {}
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
            }
            override fun onError(device: CameraDevice, error: Int) {
                try { device.close() } catch (_: Throwable) {}
                openErr = IllegalStateException("cam err $error")
                latch.countDown()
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

    /** 和 WebRTC Camera2Session 对每一帧做的处理一致：纹理矩阵反向旋转传感器角度，前置做一次水平翻转。 */
    private fun unrotateSensor(frame: VideoFrame, sensorDeg: Int, front: Boolean): VideoFrame? {
        val buf = frame.buffer as? TextureBufferImpl ?: return null
        val m = Matrix()
        m.preTranslate(0.5f, 0.5f)
        if (front) m.preScale(-1f, 1f)
        m.preRotate(-sensorDeg.toFloat())
        m.preTranslate(-0.5f, -0.5f)
        return VideoFrame(buf.applyTransformMatrix(m, buf.width, buf.height), frame.rotation, frame.timestampNs)
    }

    /** 在摄像头支持的输出尺寸里挑和目标比例最接近的；其中优先挑不小于目标的最小一个，没有就取最大的。返回横向尺寸。 */
    /** 运行中发现画面方向和屏幕不一致（比如横着的画面被当成竖着）时，叠加 90° 修正，立即对后面的帧生效。 */
    fun addRotationOffset(deg: Int) {
        rotOffset = (rotOffset + deg) % 360
        try { surfaceHelper?.setFrameRotation((rotBase + rotOffset) % 360) } catch (_: Throwable) {}
        Logx.add("[取景] 方向修正：基础旋转${rotBase}° + 修正${rotOffset}° = ${(rotBase + rotOffset) % 360}°")
    }

    private fun chooseStreamSize(w: Int, h: Int): Pair<Int, Int>? {
        return try {
            val map = chars?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
            val sizes = map.getOutputSizes(android.graphics.SurfaceTexture::class.java) ?: return null
            if (sizes.isEmpty()) return null
            val lw = max(w, h)
            val lh = min(w, h)
            val target = lw.toDouble() / lh
            var bestDiff = Double.MAX_VALUE
            for (sz in sizes) {
                val d = Math.abs(sz.width.toDouble() / sz.height - target)
                if (d < bestDiff) bestDiff = d
            }
            val near = sizes.filter { Math.abs(it.width.toDouble() / it.height - target) <= bestDiff + 0.02 }
            val enough = near.filter { it.width >= lw && it.height >= lh }
            val pick = (if (enough.isNotEmpty()) enough.minByOrNull { it.width.toLong() * it.height }
                        else near.maxByOrNull { it.width.toLong() * it.height }) ?: return null
            Pair(pick.width, pick.height)
        } catch (_: Throwable) { null }
    }

    /** 和 WebRTC Camera2Session.getFrameOrientation 一样：(传感器方向 + 屏幕旋转，后置取反) % 360 */
    private fun frameRotationDegrees(): Int {
        val sensor = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        var dev = 0
        try {
            @Suppress("DEPRECATION")
            val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
            @Suppress("DEPRECATION")
            dev = when (wm.defaultDisplay.rotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
        } catch (_: Throwable) {}
        if (!facingFront) dev = 360 - dev
        return (sensor + dev) % 360
    }

    private fun logCaptureDiag(reqW: Int, reqH: Int, tw: Int, th: Int, rot: Int) {
        try {
            val sr = sensorRect
            val sensor = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION)
            val map = chars?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val all = map?.getOutputSizes(android.graphics.SurfaceTexture::class.java)
            val wide = all?.filter { Math.abs(it.width.toDouble() / it.height - 16.0 / 9) < 0.03 }?.take(5)?.joinToString(",") { "${it.width}x${it.height}" }
            val four = all?.filter { Math.abs(it.width.toDouble() / it.height - 4.0 / 3) < 0.03 }?.take(4)?.joinToString(",") { "${it.width}x${it.height}" }
            Logx.add("[取景] 标准模式 请求${reqW}x${reqH} → 摄像头输出${tw}x${th}，" +
                (if (facingFront) "前置" else "后置") + " 传感器方向${sensor}° 帧旋转${rot}° 传感器阵列${sr?.width()}x${sr?.height()}")
            Logx.add("[取景] 支持尺寸共${all?.size ?: 0}种；16:9 有 ${wide ?: "无"}；4:3 有 ${four ?: "无"}")
        } catch (_: Throwable) {}
    }

    private fun internalStop() {
        running.set(false)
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
