package com.phoneshare.app

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import kotlin.math.max
import kotlin.math.min

/**
 * 启动图框选：取景框比例 = 真实屏幕宽高，框外变暗；单指拖、双指缩放；确定后按框裁原图并 saveCropped。
 */
class CropActivity : Activity() {
    private lateinit var cropView: CropView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent?.data
        if (uri == null) {
            setResult(RESULT_CANCELED)
            finish()
            return
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        cropView = CropView(this)
        root.addView(cropView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xFF222222.toInt())
            setPadding(16, 16, 16, 16)
        }
        fun btn(t: String, w: Float, act: () -> Unit): Button {
            val b = Button(this)
            b.text = t
            b.setOnClickListener { act() }
            row.addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, w))
            return b
        }
        btn("取消", 1f) { setResult(RESULT_CANCELED); finish() }
        btn("重置", 1f) { cropView.resetTransform() }
        btn("确定", 1f) {
            try {
                val bmp = cropView.exportCropped()
                if (bmp == null) {
                    Toast.makeText(this, "裁剪失败", Toast.LENGTH_SHORT).show()
                    return@btn
                }
                val info = SplashStore.saveCropped(this, bmp)
                bmp.recycle()
                if (info == null) {
                    Toast.makeText(this, "保存失败", Toast.LENGTH_SHORT).show()
                    return@btn
                }
                setResult(RESULT_OK, Intent().putExtra("info", info))
                finish()
            } catch (e: Throwable) {
                Toast.makeText(this, "保存失败", Toast.LENGTH_SHORT).show()
                Logx.add("CropActivity 保存失败 ${e.javaClass.simpleName}")
            }
        }
        root.addView(row, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        setContentView(root)
        cropView.post {
            if (!cropView.loadUri(uri)) {
                Toast.makeText(this, "图片读取失败", Toast.LENGTH_SHORT).show()
                setResult(RESULT_CANCELED)
                finish()
            }
        }
    }

    private class CropView(private val act: Activity) : View(act) {
        private var displayBmp: Bitmap? = null
        private var srcUri: Uri? = null
        private var orient = 0
        private var fullW = 0
        private var fullH = 0
        private var sample = 1

        private val matrix = Matrix()
        private val drawRect = RectF()
        private val frameRect = RectF()
        private val dimPaint = Paint().apply { color = 0x99000000.toInt() }
        private val framePaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 3f
            isAntiAlias = true
        }
        private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)

        private var lastX = 0f
        private var lastY = 0f
        private var scaling = false
        private val scaleDetector = ScaleGestureDetector(act,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    scaling = true
                    return true
                }
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val px = detector.focusX
                    val py = detector.focusY
                    matrix.postScale(detector.scaleFactor, detector.scaleFactor, px, py)
                    clamp()
                    invalidate()
                    return true
                }
                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    scaling = false
                }
            })

        fun loadUri(uri: Uri): Boolean {
            srcUri = uri
            return try {
                act.contentResolver.openInputStream(uri).use { ins ->
                    if (ins == null) return false
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeStream(ins, null, bounds)
                    fullW = bounds.outWidth
                    fullH = bounds.outHeight
                }
                orient = readExifOrientation(uri)
                val (ow, oh) = orientedSize(fullW, fullH, orient)
                if (ow <= 0 || oh <= 0) return false
                sample = 1
                val longSide = max(ow, oh)
                while (longSide / sample > 2048) sample *= 2
                act.contentResolver.openInputStream(uri).use { ins ->
                    if (ins == null) return false
                    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                    var bmp = BitmapFactory.decodeStream(ins, null, opts) ?: return false
                    bmp = applyExif(bmp, orient)
                    displayBmp?.recycle()
                    displayBmp = bmp
                }
                resetTransform()
                true
            } catch (e: Throwable) {
                Logx.add("CropView load 失败 ${e.javaClass.simpleName}")
                false
            }
        }

        private fun readExifOrientation(uri: Uri): Int {
            return try {
                act.contentResolver.openInputStream(uri).use { ins ->
                    if (ins == null) return 0
                    val ex = ExifInterface(ins)
                    when (ex.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                        ExifInterface.ORIENTATION_ROTATE_90 -> 90
                        ExifInterface.ORIENTATION_ROTATE_180 -> 180
                        ExifInterface.ORIENTATION_ROTATE_270 -> 270
                        else -> 0
                    }
                }
            } catch (_: Throwable) {
                0
            }
        }

        private fun orientedSize(w: Int, h: Int, deg: Int): Pair<Int, Int> =
            if (deg == 90 || deg == 270) Pair(h, w) else Pair(w, h)

        private fun applyExif(src: Bitmap, deg: Int): Bitmap {
            if (deg == 0) return src
            val m = Matrix().apply { postRotate(deg.toFloat()) }
            val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
            if (out != src) src.recycle()
            return out
        }

        fun resetTransform() {
            val bmp = displayBmp ?: return
            if (width <= 0 || height <= 0) {
                post { resetTransform() }
                return
            }
            updateFrameRect()
            val bw = bmp.width.toFloat()
            val bh = bmp.height.toFloat()
            val fw = frameRect.width()
            val fh = frameRect.height()
            val scale = max(fw / bw, fh / bh)
            matrix.reset()
            matrix.postScale(scale, scale)
            val dx = frameRect.centerX() - bw * scale / 2f
            val dy = frameRect.centerY() - bh * scale / 2f
            matrix.postTranslate(dx, dy)
            clamp()
            invalidate()
        }

        private fun updateFrameRect() {
            val pt = android.graphics.Point()
            try {
                act.windowManager.defaultDisplay.getRealSize(pt)
            } catch (_: Throwable) {
                pt.x = resources.displayMetrics.widthPixels
                pt.y = resources.displayMetrics.heightPixels
            }
            val ratio = if (pt.y > 0) pt.x.toFloat() / pt.y.toFloat() else 9f / 16f
            val vw = width.toFloat()
            val vh = height.toFloat()
            var fw = vw * 0.92f
            var fh = fw / ratio
            if (fh > vh * 0.78f) {
                fh = vh * 0.78f
                fw = fh * ratio
            }
            val left = (vw - fw) / 2f
            val top = (vh - fh) / 2f
            frameRect.set(left, top, left + fw, top + fh)
        }

        private fun clamp() {
            val bmp = displayBmp ?: return
            val vals = FloatArray(9)
            matrix.getValues(vals)
            var scale = vals[Matrix.MSCALE_X]
            val bw = bmp.width.toFloat()
            val bh = bmp.height.toFloat()
            val minScale = max(frameRect.width() / bw, frameRect.height() / bh)
            if (scale < minScale) {
                val f = minScale / scale
                matrix.postScale(f, f, frameRect.centerX(), frameRect.centerY())
                matrix.getValues(vals)
                scale = vals[Matrix.MSCALE_X]
            }
            val mapped = RectF(0f, 0f, bw, bh)
            matrix.mapRect(mapped)
            var dx = 0f
            var dy = 0f
            if (mapped.left > frameRect.left) dx = frameRect.left - mapped.left
            if (mapped.top > frameRect.top) dy = frameRect.top - mapped.top
            if (mapped.right < frameRect.right) dx = frameRect.right - mapped.right
            if (mapped.bottom < frameRect.bottom) dy = frameRect.bottom - mapped.bottom
            if (dx != 0f || dy != 0f) matrix.postTranslate(dx, dy)
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            resetTransform()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawColor(Color.BLACK)
            val bmp = displayBmp
            if (bmp != null) {
                canvas.drawBitmap(bmp, matrix, bmpPaint)
            }
            // dim outside frame
            canvas.drawRect(0f, 0f, width.toFloat(), frameRect.top, dimPaint)
            canvas.drawRect(0f, frameRect.bottom, width.toFloat(), height.toFloat(), dimPaint)
            canvas.drawRect(0f, frameRect.top, frameRect.left, frameRect.bottom, dimPaint)
            canvas.drawRect(frameRect.right, frameRect.top, width.toFloat(), frameRect.bottom, dimPaint)
            canvas.drawRect(frameRect, framePaint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            scaleDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.x
                    lastY = event.y
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    // 缩放结束后用剩下那根手指的坐标，避免单指拖动跳一下
                    val keep = if (event.actionIndex == 0) 1 else 0
                    if (keep < event.pointerCount) {
                        lastX = event.getX(keep)
                        lastY = event.getY(keep)
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!scaling && event.pointerCount == 1) {
                        val dx = event.x - lastX
                        val dy = event.y - lastY
                        matrix.postTranslate(dx, dy)
                        clamp()
                        invalidate()
                        lastX = event.x
                        lastY = event.y
                    }
                }
            }
            return true
        }

        fun exportCropped(): Bitmap? {
            val uri = srcUri ?: return null
            val bmp = displayBmp ?: return null
            // Map frame to display bitmap coords
            val inv = Matrix()
            if (!matrix.invert(inv)) return null
            val pts = floatArrayOf(
                frameRect.left, frameRect.top,
                frameRect.right, frameRect.bottom
            )
            inv.mapPoints(pts)
            var l = min(pts[0], pts[2])
            var t = min(pts[1], pts[3])
            var r = max(pts[0], pts[2])
            var b = max(pts[1], pts[3])
            l = max(0f, l)
            t = max(0f, t)
            r = min(bmp.width.toFloat(), r)
            b = min(bmp.height.toFloat(), b)
            if (r - l < 2 || b - t < 2) return null

            // Prefer region decode on original for quality
            return try {
                exportFromOriginal(uri, l, t, r, b, bmp.width, bmp.height)
                    ?: run {
                        val src = Rect(l.toInt(), t.toInt(), r.toInt(), b.toInt())
                        var out = Bitmap.createBitmap(bmp, src.left, src.top, src.width(), src.height())
                        // createBitmap 在整图恰好等于取景框时可能返回原对象，回收会弄坏 displayBmp
                        if (out === bmp) {
                            out = bmp.copy(bmp.config ?: Bitmap.Config.ARGB_8888, false)
                                ?: return null
                        }
                        out = downscaleMax(out, 1600)
                        out
                    }
            } catch (e: Throwable) {
                Logx.add("exportCropped 失败 ${e.javaClass.simpleName}")
                null
            }
        }

        private fun exportFromOriginal(
            uri: Uri,
            dl: Float, dt: Float, dr: Float, db: Float,
            dispW: Int, dispH: Int
        ): Bitmap? {
            // display bitmap already EXIF-rotated; region decode is on file (unrotated).
            // For simplicity and EXIF correctness, crop from display bitmap then scale — safer.
            // If sample was 1 and orient 0, try region decoder.
            if (orient != 0 || sample != 1) return null
            act.contentResolver.openInputStream(uri).use { ins ->
                if (ins == null) return null
                @Suppress("DEPRECATION")
                val dec = BitmapRegionDecoder.newInstance(ins, false) ?: return null
                val rect = Rect(
                    max(0, dl.toInt()),
                    max(0, dt.toInt()),
                    min(fullW, dr.toInt()),
                    min(fullH, db.toInt())
                )
                if (rect.width() < 2 || rect.height() < 2) {
                    dec.recycle()
                    return null
                }
                var regSample = 1
                val longSide = max(rect.width(), rect.height())
                while (longSide / regSample > 1600) regSample *= 2
                val opts = BitmapFactory.Options().apply { inSampleSize = regSample }
                val out = dec.decodeRegion(rect, opts)
                dec.recycle()
                return out?.let { downscaleMax(it, 1600) }
            }
        }

        private fun downscaleMax(src: Bitmap, maxSide: Int): Bitmap {
            val longSide = max(src.width, src.height)
            if (longSide <= maxSide) return src
            val scale = maxSide.toFloat() / longSide
            val w = max(1, (src.width * scale).toInt())
            val h = max(1, (src.height * scale).toInt())
            val out = Bitmap.createScaledBitmap(src, w, h, true)
            if (out != src) src.recycle()
            return out
        }
    }
}
