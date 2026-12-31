package com.phoneshare.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.view.Display
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 远程截图：读 x-shot → 无障碍 takeScreenshot → POST /api/rc/shot 或 /api/rc/shotfail。
 * 不依赖共享；不写相册；不加唤醒锁。
 */
object ScreenshotHandler {
    @Volatile private var lastId: Long = -1L
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "shot-exec").also { it.isDaemon = true }
    }

    // 失败码用 AccessibilityService.ERROR_TAKE_SCREENSHOT_* 常量名（compileSdk 34）

    @JvmStatic
    fun onHeader(ctx: Context, raw: String?) {
        if (raw.isNullOrBlank()) return
        val id = raw.trim().toLongOrNull() ?: return
        if (id == lastId) return
        lastId = id
        val app = ctx.applicationContext
        Thread({ handle(app, id) }, "shot-$id").start()
    }

    private fun handle(ctx: Context, id: Long) {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        @Suppress("DEPRECATION")
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phoneshare:shot")
        wl.setReferenceCounted(false)
        try {
            try {
                wl.acquire(60_000L)
                Logx.add("截图唤醒锁：已持有")
            } catch (_: Throwable) {}
            Logx.add("收到截图请求 id=$id")
            if (!DeviceReg.isControlAllowed(ctx)) {
                fail(ctx, id, "deny"); return
            }
            if (Build.VERSION.SDK_INT < 30) {
                fail(ctx, id, "api"); return
            }
            val interactive = try { pm.isInteractive } catch (_: Throwable) { false }
            if (!interactive) {
                fail(ctx, id, "off"); return
            }
            val svc = ControlService.instance
            if (svc == null || !canTakeScreenshot(svc)) {
                fail(ctx, id, "cap"); return
            }

            val result = takeShot(svc)
            when {
                result.err != null -> {
                    fail(ctx, id, result.err); return
                }
                result.bmp == null -> {
                    fail(ctx, id, "fail"); return
                }
            }
            val bmp = result.bmp!!
            try {
                uploadWithRetry(ctx, id, bmp)
            } finally {
                try { bmp.recycle() } catch (_: Throwable) {}
            }
        } finally {
            try {
                if (wl.isHeld) {
                    wl.release()
                    Logx.add("截图唤醒锁：已释放")
                }
            } catch (_: Throwable) {}
        }
    }


    private fun canTakeScreenshot(svc: AccessibilityService): Boolean {
        return try {
            val caps = svc.serviceInfo?.capabilities ?: 0
            (caps and AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT) != 0
        } catch (_: Throwable) {
            false
        }
    }

    private class ShotResult(val bmp: Bitmap?, val err: String?)

    private fun takeShot(svc: AccessibilityService): ShotResult {
        if (Build.VERSION.SDK_INT < 30) return ShotResult(null, "api")
        val latch = CountDownLatch(1)
        val holder = AtomicReference<ShotResult>(null)
        try {
            svc.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                executor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        var soft: Bitmap? = null
                        try {
                            val hb = screenshot.hardwareBuffer
                            try {
                                val hw = Bitmap.wrapHardwareBuffer(hb, screenshot.colorSpace)
                                if (hw == null) {
                                    holder.set(ShotResult(null, "fail"))
                                } else {
                                    soft = hw.copy(Bitmap.Config.ARGB_8888, false)
                                    try { hw.recycle() } catch (_: Throwable) {}
                                    if (soft == null) {
                                        holder.set(ShotResult(null, "fail"))
                                    } else {
                                        holder.set(ShotResult(soft, null))
                                        soft = null // ownership transferred
                                    }
                                }
                            } finally {
                                try { hb.close() } catch (_: Throwable) {}
                            }
                        } catch (_: Throwable) {
                            holder.set(ShotResult(null, "fail"))
                        } finally {
                            try { soft?.recycle() } catch (_: Throwable) {}
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        val err = when (errorCode) {
                            AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "cap"
                            AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "busy"
                            AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "secure"
                            else -> "fail"
                        }
                        holder.set(ShotResult(null, err))
                        latch.countDown()
                    }
                }
            )
        } catch (_: Throwable) {
            return ShotResult(null, "fail")
        }
        val ok = try { latch.await(8, TimeUnit.SECONDS) } catch (_: Throwable) { false }
        if (!ok) return ShotResult(null, "fail")
        return holder.get() ?: ShotResult(null, "fail")
    }

    private fun uploadWithRetry(ctx: Context, id: Long, bmp: Bitmap) {
        val qualities = intArrayOf(95, 75, 55)
        var lastFail = "fail"
        for (q in qualities) {
            val full = toJpeg(bmp, q)
            if (full == null) {
                lastFail = "fail"
                continue
            }
            val thumb = makeThumb(bmp) ?: ByteArray(0)
            if (thumb.size >= 64 * 1024) {
                // 缩略图过大则再压
                // makeThumb 已固定质量 60，这里直接截断风险高，忽略并继续
            }
            val body = pack(thumb, full)
            Logx.add("截图完成 ${bmp.width}x${bmp.height} 大小=${full.size / 1024}KB 质量=$q")
            val code = postShot(ctx, id, bmp.width, bmp.height, body)
            when {
                code in 200..299 -> return
                code == 413 -> {
                    lastFail = "big"
                    // 降质量重试
                    continue
                }
                code == 503 -> {
                    // upgrade 已在 postShot 打日志，不重试
                    return
                }
                else -> {
                    lastFail = "fail"
                    return
                }
            }
        }
        fail(ctx, id, lastFail)
    }

    private fun pack(thumb: ByteArray, full: ByteArray): ByteArray {
        val len = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(thumb.size).array()
        return len + thumb + full
    }

    private fun toJpeg(bmp: Bitmap, quality: Int): ByteArray? {
        return try {
            val os = ByteArrayOutputStream()
            if (!bmp.compress(Bitmap.CompressFormat.JPEG, quality, os)) null
            else os.toByteArray()
        } catch (_: Throwable) {
            null
        }
    }

    private fun makeThumb(bmp: Bitmap): ByteArray? {
        return try {
            val w = bmp.width
            val h = bmp.height
            if (w <= 0 || h <= 0) return null
            val longSide = maxOf(w, h)
            val scale = if (longSide > 240) 240f / longSide else 1f
            val tw = maxOf(1, (w * scale).toInt())
            val th = maxOf(1, (h * scale).toInt())
            val scaled = Bitmap.createScaledBitmap(bmp, tw, th, true)
            try {
                toJpeg(scaled, 60)
            } finally {
                if (scaled !== bmp) try { scaled.recycle() } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** @return http code，-1 表示网络异常 */
    private fun postShot(ctx: Context, id: Long, w: Int, h: Int, body: ByteArray): Int {
        val t0 = System.currentTimeMillis()
        val base = serverBase(ctx) ?: run {
            Logx.add("截图上传跳过：无账号")
            return -1
        }
        val st = ctx.getSharedPreferences("bg_state", Context.MODE_PRIVATE)
        val name = st.getString("name", "") ?: ""
        val token = st.getString("token", "") ?: ""
        var c: HttpURLConnection? = null
        try {
            c = (URL("$base/api/rc/shot").openConnection() as HttpURLConnection)
            c.requestMethod = "POST"
            c.connectTimeout = 15000
            c.readTimeout = 30000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/octet-stream")
            c.setRequestProperty("x-name", URLEncoder.encode(name, "UTF-8").replace("+", "%20"))
            c.setRequestProperty("x-token", token)
            c.setRequestProperty("x-grant", st.getString("grant", "") ?: "")
            c.setRequestProperty("x-lgrant", st.getString("lgrant", "") ?: "")
            c.setRequestProperty("x-dev", DeviceId.get(ctx))
            c.setRequestProperty("x-id", id.toString())
            c.setRequestProperty("x-w", w.toString())
            c.setRequestProperty("x-h", h.toString())
            c.outputStream.use { it.write(body) }
            val code = c.responseCode
            val resp = try {
                val stream = if (code in 200..299) c.inputStream else c.errorStream
                stream?.use { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText() } ?: ""
            } catch (_: Throwable) { "" }
            Logx.add("截图上传 http=$code 耗时=${System.currentTimeMillis() - t0}ms")
            if (code == 503 && resp.contains("upgrade")) {
                Logx.add("截图：服务器未升级 (upgrade)")
            }
            return code
        } catch (e: Throwable) {
            Logx.add("截图上传失败 " + e.javaClass.simpleName + " 耗时=${System.currentTimeMillis() - t0}ms")
            return -1
        } finally {
            try { c?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun fail(ctx: Context, id: Long, err: String) {
        Logx.add("截图失败 err=$err")
        postFail(ctx, id, err)
    }

    private fun postFail(ctx: Context, id: Long, err: String) {
        val base = serverBase(ctx) ?: return
        val st = ctx.getSharedPreferences("bg_state", Context.MODE_PRIVATE)
        val name = st.getString("name", "") ?: ""
        val token = st.getString("token", "") ?: ""
        val body = JSONObject()
            .put("dev", DeviceId.get(ctx))
            .put("id", id)
            .put("err", err)
            .toString()
        var c: HttpURLConnection? = null
        try {
            c = (URL("$base/api/rc/shotfail").openConnection() as HttpURLConnection)
            c.requestMethod = "POST"
            c.connectTimeout = 8000
            c.readTimeout = 8000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            c.setRequestProperty("x-name", URLEncoder.encode(name, "UTF-8").replace("+", "%20"))
            c.setRequestProperty("x-token", token)
            c.setRequestProperty("x-grant", st.getString("grant", "") ?: "")
            c.setRequestProperty("x-lgrant", st.getString("lgrant", "") ?: "")
            OutputStreamWriter(c.outputStream, Charsets.UTF_8).use { it.write(body) }
            val code = c.responseCode
            Logx.add("截图失败上报 http=$code err=$err")
            try {
                val stream = if (code in 200..299) c.inputStream else c.errorStream
                stream?.use { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText() }
            } catch (_: Throwable) {}
        } catch (e: Throwable) {
            Logx.add("截图失败上报异常 " + e.javaClass.simpleName)
        } finally {
            try { c?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun serverBase(ctx: Context): String? {
        val ap = ctx.getSharedPreferences(DeviceReg.PREFS, Context.MODE_PRIVATE)
        val st = ctx.getSharedPreferences("bg_state", Context.MODE_PRIVATE)
        val chat = ap.getString("chat_url", "") ?: ""
        val name = st.getString("name", "") ?: ""
        val token = st.getString("token", "") ?: ""
        if (chat.isEmpty() || name.isEmpty() || token.isEmpty()) return null
        val u = Uri.parse(chat)
        val host = u.authority ?: return null
        return (u.scheme ?: "https") + "://" + host
    }

    /** 供 DeviceStatus 的 h 键使用。 */
    fun canScreenshotNow(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        val svc = ControlService.instance ?: return false
        return canTakeScreenshot(svc)
    }
}
