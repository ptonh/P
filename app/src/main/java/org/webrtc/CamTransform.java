package org.webrtc;

import android.graphics.Matrix;

/**
 * 放在 org.webrtc 包里是为了能调用 TextureBufferImpl 的矩阵变换（和库自带 Camera2 采集器同一做法）：
 * 抵消安卓按传感器方向做的预旋转，前置同时抵消系统镜像。返回的新缓冲用完要 release。
 */
public final class CamTransform {
    private CamTransform() {}

    public static VideoFrame.Buffer raw(VideoFrame.Buffer buf, boolean mirror, int rotation) {
        if (!(buf instanceof TextureBufferImpl)) return null;
        Matrix m = new Matrix();
        m.preTranslate(0.5f, 0.5f);
        if (mirror) m.preScale(-1f, 1f);
        m.preRotate(rotation);
        m.preTranslate(-0.5f, -0.5f);
        return ((TextureBufferImpl) buf).applyTransformMatrix(m, buf.getWidth(), buf.getHeight());
    }
}
