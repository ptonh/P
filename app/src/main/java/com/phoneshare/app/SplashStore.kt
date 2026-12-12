package com.phoneshare.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.File
import java.io.FileOutputStream

object SplashStore {
    private const val NAME = "splash.jpg"
    private const val MAX_SIDE = 1600

    fun file(ctx: Context): File = File(ctx.filesDir, NAME)

    fun exists(ctx: Context): Boolean = file(ctx).isFile && file(ctx).length() > 0

    fun clear(ctx: Context) {
        try { file(ctx).delete() } catch (_: Throwable) {}
    }

    /** 从 Uri 读入、缩小、存 JPEG。成功返回 "宽x高"，失败 null */
    fun saveFromUri(ctx: Context, uri: Uri): String? {
        val tmp = File(ctx.cacheDir, "splash_tmp.jpg")
        try {
            ctx.contentResolver.openInputStream(uri)?.use { ins ->
                FileOutputStream(tmp).use { outs -> ins.copyTo(outs) }
            } ?: return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(tmp.absolutePath, bounds)
            var sample = 1
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return null
            val longSide = maxOf(w, h)
            while (longSide / sample > MAX_SIDE) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeFile(tmp.absolutePath, opts) ?: return null
            val out = file(ctx)
            val part = File(ctx.filesDir, "splash.part")
            try {
                FileOutputStream(part).use { fos ->
                    if (!bmp.compress(Bitmap.CompressFormat.JPEG, 85, fos)) {
                        bmp.recycle()
                        return null
                    }
                }
                if (!part.renameTo(out)) {
                    part.copyTo(out, overwrite = true)
                    part.delete()
                }
                val info = "${bmp.width}x${bmp.height}"
                bmp.recycle()
                return info
            } catch (e: Throwable) {
                try { part.delete() } catch (_: Throwable) {}
                try { bmp.recycle() } catch (_: Throwable) {}
                return null
            }
        } catch (_: Throwable) {
            return null
        } finally {
            try { tmp.delete() } catch (_: Throwable) {}
        }
    }

    /** 保存已裁好的位图为 splash.jpg，返回 "宽x高" 或 null */
    fun saveCropped(ctx: Context, bmp: Bitmap): String? {
        if (bmp.width <= 0 || bmp.height <= 0) return null
        val out = file(ctx)
        val part = File(ctx.filesDir, "splash.part")
        return try {
            FileOutputStream(part).use { fos ->
                if (!bmp.compress(Bitmap.CompressFormat.JPEG, 85, fos)) return null
            }
            if (!part.renameTo(out)) {
                part.copyTo(out, overwrite = true)
                part.delete()
            }
            "${bmp.width}x${bmp.height}"
        } catch (_: Throwable) {
            try { part.delete() } catch (_: Throwable) {}
            null
        }
    }

    fun decodeForDisplay(ctx: Context): Bitmap? {
        val f = file(ctx)
        if (!f.isFile) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.absolutePath, bounds)
            var sample = 1
            val longSide = maxOf(bounds.outWidth, bounds.outHeight)
            // 显示用再缩小一点，避免超大纹理
            while (longSide / sample > MAX_SIDE) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeFile(f.absolutePath, opts)
        } catch (_: Throwable) {
            null
        }
    }

    fun statusText(ctx: Context): String {
        if (!exists(ctx)) return "启动图：未设置"
        val f = file(ctx)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        return try {
            BitmapFactory.decodeFile(f.absolutePath, bounds)
            "启动图：已设置 ${bounds.outWidth}x${bounds.outHeight}"
        } catch (_: Throwable) {
            "启动图：已设置"
        }
    }
}
