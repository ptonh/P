package com.phoneshare.app

import android.content.Context
import android.graphics.SurfaceTexture
import android.view.TextureView
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 基于 TextureView 的视频渲染器。
 * SurfaceView 的画面是单独一层，不能按圆角裁剪；TextureView 是普通视图，可以用 clipToOutline 裁圆角，
 * 也随视图一起平移，叠放顺序就是视图的先后顺序。画面按"铺满裁剪"绘制（和 CSS 的 object-fit: cover 一样）。
 */
class NcTextureRenderer(ctx: Context) : TextureView(ctx), VideoSink, TextureView.SurfaceTextureListener {
    private val egl = EglRenderer("nc-tex-" + System.identityHashCode(this))
    @Volatile private var inited = false

    init {
        surfaceTextureListener = this
        isOpaque = false
    }

    fun init(shared: EglBase.Context?) {
        egl.init(shared, EglBase.CONFIG_PLAIN, GlRectDrawer())
        inited = true
        val st = surfaceTexture
        if (isAvailable && st != null) egl.createEglSurface(st)
    }

    override fun onFrame(frame: VideoFrame?) {
        if (frame != null && inited) egl.onFrame(frame)
    }

    fun setMirror(mirror: Boolean) {
        egl.setMirror(mirror)
    }

    fun release() {
        if (!inited) return
        inited = false
        surfaceTextureListener = null
        val latch = CountDownLatch(1)
        egl.releaseEglSurface { latch.countDown() }
        try { latch.await(1, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
        egl.release()
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
        if (inited) egl.createEglSurface(st)
        updateAspect(width, height)
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
        updateAspect(width, height)
    }

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        val latch = CountDownLatch(1)
        egl.releaseEglSurface { latch.countDown() }
        try { latch.await(1, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
        return true
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        updateAspect(right - left, bottom - top)
    }

    private fun updateAspect(w: Int, h: Int) {
        if (w > 0 && h > 0) egl.setLayoutAspectRatio(w.toFloat() / h)
    }
}
