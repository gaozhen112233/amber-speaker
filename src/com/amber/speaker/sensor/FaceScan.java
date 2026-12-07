package com.amber.speaker.sensor;

import android.graphics.Bitmap;
import android.media.FaceDetector;

/**
 * 从一帧 NV21 预览里找脸（软件检测，不依赖 HAL）。
 *
 * <p>为什么要这个类：这颗 QCamera 的硬件人脸检测<b>不投递 metadata</b>（日志固定刷
 * {@code processFaceDetectionResult: metadata msgtype not enabled}），应用层一个回调都收不到。
 * 视线追踪 2026-12-06 已经改用系统自带的 {@link FaceDetector} + 预览帧，同一个做法挪给
 * 在场确认复用，免得两处各写一份转换。
 *
 * <p>只做两件事：把 NV21 转成 RGB565（顺手做 180° 翻转，后摄是倒装的），然后找最大的一张脸。
 * 不认人、不落盘、不上传。
 */
public final class FaceScan {

    /** 检测用的预览尺寸。320×240 够判「有没有人、大概多大」，转 RGB 也就几毫秒。 */
    public static final int W = 320;
    public static final int H = 240;

    private FaceScan() {
    }

    /** 分配一块 NV21 缓冲（预览回调要还回去，所以每个消费者各拿一块）。 */
    public static byte[] newBuffer() {
        return new byte[W * H * 3 / 2];
    }

    /**
     * 找脸。命中返回 {@code {中心x, 中心y, 两眼间距}}（像素坐标，已在 320×240 上，且已按
     * 180° 摆正），没找到返回 {@code null}。
     */
    public static float[] find(byte[] nv21, int[] rgb, Bitmap bmp, FaceDetector fd) {
        if (nv21 == null || rgb == null || bmp == null || fd == null) {
            return null;
        }
        yuv420ToRgb565(nv21, W, H, rgb);
        bmp.setPixels(rgb, 0, W, 0, 0, W, H);
        FaceDetector.Face[] faces = new FaceDetector.Face[1];
        int found = fd.findFaces(bmp, faces);
        if (found <= 0 || faces[0] == null) {
            return null;
        }
        FaceDetector.Face f = faces[0];
        android.graphics.PointF mid = new android.graphics.PointF();
        f.getMidPoint(mid);
        return new float[]{mid.x, mid.y, f.eyesDistance()};
    }

    /**
     * NV21(Y + VU) → RGB565，并同时把画面旋转 180°。
     *
     * <p>翻转不是可选项：后摄是倒装的（契约 §4.5.1 Orientation 180），倒着的脸 FaceDetector
     * 基本检不出来。写像素时就按旋转后的位置落，省掉一次 Matrix 的开销。
     */
    public static void yuv420ToRgb565(byte[] yuv, int w, int h, int[] out) {
        int frameSize = w * h;
        for (int j = 0, yp = 0; j < h; j++) {
            int uvRow = frameSize + (j >> 1) * w;
            int u = 0;
            int v = 0;
            for (int i = 0; i < w; i++, yp++) {
                int y = (yuv[yp] & 0xff) - 16;
                if (y < 0) {
                    y = 0;
                }
                if ((i & 1) == 0) {
                    int uvIdx = uvRow + (i & ~1);
                    if (uvIdx + 1 < frameSize * 3 / 2) {
                        v = (yuv[uvIdx] & 0xff) - 128;
                        u = (yuv[uvIdx + 1] & 0xff) - 128;
                    }
                }
                int r = (y * 1192 + v * 1634) >> 10;
                int g = (y * 1192 - u * 401 - v * 833) >> 10;
                int b = (y * 1192 + u * 2066) >> 10;
                if (r < 0) r = 0;
                if (r > 255) r = 255;
                if (g < 0) g = 0;
                if (g > 255) g = 255;
                if (b < 0) b = 0;
                if (b > 255) b = 255;
                int dst = (h - 1 - j) * w + (w - 1 - i);
                out[dst] = ((r & 0xf8) << 8) | ((g & 0xfc) << 3) | (b >> 3);
            }
        }
    }
}
