package com.phoneshare.app

import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.view.WindowManager
import org.webrtc.VideoFrame
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

/** 只记日志，不改任何采集行为。用来判断画面方向 / 拉伸出在哪一步。日志前缀 [诊断]。 */
class CamDiag(private val ctx: Context) : SensorEventListener {
    @Volatile private var gravity = "未知"
    private var sm: SensorManager? = null
    private var lastKey = ""
    private var checkedAt = 0L
    private var countFrom = 0L
    private var count = 0

    fun open(cm: CameraManager, id: String, c: CameraCharacteristics?, front: Boolean, autoRotate: Boolean,
             reqW: Int, reqH: Int, outW: Int, outH: Int, fps: Int, handler: Handler?) {
        try {
            val ver = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName } catch (_: Throwable) { "?" }
            Logx.add("[诊断] 版本=$ver 机型=${Build.MANUFACTURER} ${Build.MODEL} SDK=${Build.VERSION.SDK_INT}")
            Logx.add("[诊断] 路径=${if (autoRotate) "远程视频(autoRotate)" else "本机摄像头LocalCam"} 前置=$front 选用id=$id 全部=" +
                cm.cameraIdList.joinToString { i -> "$i:朝向${cm.getCameraCharacteristics(i).get(CameraCharacteristics.LENS_FACING)}" })
            val sizes = c?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(SurfaceTexture::class.java)
            Logx.add("[诊断] 传感器方向=${c?.get(CameraCharacteristics.SENSOR_ORIENTATION)} 感光区=${c?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)} 硬件级别=${c?.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)}")
            Logx.add("[诊断] 请求=${reqW}x$reqH 实际设置=${outW}x$outH 在支持列表=${sizes?.any { it.width == outW && it.height == outH }} 请求帧率=$fps")
            val ok = sizes?.any { it.width == outW && it.height == outH } == true
            val swapped = sizes?.any { it.width == outH && it.height == outW } == true
            Logx.add("[诊断] 拉伸判断: " + when {
                ok -> "尺寸受支持"
                swapped -> "只支持 ${outH}x$outW，按 ${outW}x$outH 设置（需结合矩阵和画面确认是否拉伸）"
                else -> "尺寸不受支持，系统会换尺寸，疑似拉伸"
            })
            Logx.add("[诊断] 支持尺寸=" + sizes?.joinToString(",") { "${it.width}x${it.height}" })
            Logx.add("[诊断] 支持帧率=" + c?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.joinToString())
        } catch (e: Throwable) {
            Logx.add("[诊断] 读取摄像头信息失败 ${e.javaClass.simpleName}: ${e.message}")
        }
        try {
            val m = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
            sm = m
            val s = m.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            if (s != null) m.registerListener(this, s, SensorManager.SENSOR_DELAY_NORMAL, handler) else gravity = "无传感器"
        } catch (_: Throwable) {}
        lastKey = ""
        checkedAt = 0L
        countFrom = 0L
        count = 0
    }

    override fun onSensorChanged(e: SensorEvent) {
        val x = e.values[0]
        val y = e.values[1]
        val z = e.values[2]
        gravity = if (abs(z) > 8.5f) "平放" else {
            val deg = (Math.toDegrees(atan2(-x, y).toDouble()) + 360) % 360
            "${((deg / 90).roundToInt() % 4) * 90}度"
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    /** 每帧调用；只有内容变化时写一行，另外每 10 秒写一次实际帧率 */
    @Suppress("DEPRECATION")
    fun frame(f: VideoFrame, appliedRot: Int) {
        try {
            val now = SystemClock.elapsedRealtime()
            if (countFrom == 0L) countFrom = now
            count++
            if (now - countFrom >= 10_000) {
                Logx.add("[诊断] 实际采集帧率=" + String.format(Locale.US, "%.1f", count * 1000.0 / (now - countFrom)))
                countFrom = now
                count = 0
            }
            if (now - checkedAt < 500) return
            checkedAt = now
            val b = f.buffer
            var mat = "非纹理帧"
            if (b is VideoFrame.TextureBuffer) {
                val v = FloatArray(9)
                b.transformMatrix.getValues(v)
                val swap = abs(v[Matrix.MSKEW_X]) > abs(v[Matrix.MSCALE_X])
                mat = String.format(Locale.US, "[%.2f %.2f %.2f / %.2f %.2f %.2f] 含90度转置=%b",
                    v[0], v[1], v[2], v[3], v[4], v[5], swap)
            }
            val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val dm = ctx.resources.displayMetrics
            val key = "帧=${b.width}x${b.height} 帧自带角度=${f.rotation} 发出角度=$appliedRot " +
                "屏幕旋转=${wm.defaultDisplay.rotation * 90} 屏幕=${dm.widthPixels}x${dm.heightPixels} 重力=$gravity 矩阵=$mat"
            if (key != lastKey) {
                lastKey = key
                Logx.add("[诊断] $key")
            }
        } catch (_: Throwable) {}
    }

    fun close() {
        try { sm?.unregisterListener(this) } catch (_: Throwable) {}
        sm = null
    }
}
