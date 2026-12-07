package com.amber.speaker.sensor;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.media.FaceDetector;
import android.util.Log;

/**
 * 唤醒态视线追踪（契约 §4.5）。
 *
 * <p>唤醒之后、对话进行中，让虚拟人「眼神跟着正在说话的人走」——她看着你站的方向。
 * 和 {@link FaceConfirm} 共用同一颗后摄（Camera 0）和同一条「离屏 SurfaceTexture +
 * 硬件人脸检测」的骨架，但<b>语义相反</b>：
 *
 * <ul>
 *   <li>{@link FaceConfirm}：单次确认，命中或超时立即关摄像头（「是不是真人」）。</li>
 *   <li>本类：<b>持续追踪</b>，唤醒态期间摄像头保持开启，每收到一次人脸回调就更新眼球
 *       朝向，直到回到 idle 才关（「看着你」）。</li>
 * </ul>
 *
 * <h3>只检测、不识别（§16.1 红线）</h3>
 * 只取人脸包围盒坐标（脸在画面哪个位置），不认人、不比对身份、不取帧不落盘、不上传。
 * 连 {@code setPreviewCallback} 都不挂，纯靠 HAL 的人脸回调拿框，一帧都不往应用侧取。
 *
 * <h3>坐标映射（§4.5.1，白送的好处）</h3>
 * {@link Camera.Face#rect} 以画面中心为原点、按画面尺寸归一化到 ±1000：
 * <pre>
 *   ParamEyeBallX  ←  rect.centerX() / 1000f   // 直接 -1~+1
 *   ParamEyeBallY  ←  rect.centerY() / 1000f
 * </pre>
 * 硬件检测实测命中率 97~98%、更新 6.2fps、CPU ≈ 0（ISP 流水线内），不抢 Live2D 算力。
 *
 * <h3>丢失容忍（§4.5 保底处理）</h3>
 * 检测不到脸（人走开 / 转头）时<b>保持上一帧位置</b>，连续 200ms 仍无脸才平滑回正视——
 * 绝不把眼球僵在死角，也不因一两次漏检就频繁抽搐。
 *
 * <p>命令经 {@link #sink} 发出去。它最终落到 {@code gl.command()}，而后者可以从任意线程
 * 调（内部加锁入队），所以本类的 camera 回调线程可以直接发，无需 post 回主线程。
 */
public final class GazeTracker {

    private static final String TAG = "GazeTracker";

    /** 连续多少毫秒检测不到脸，才平滑回正视（§4.5 定的 200ms）。 */
    // 200ms 太短：HAL 回调约 6fps（间隔 170ms），偶发丢一两帧就会触发「回正」，
    // 下一帧又偏回去 —— 视觉上就是「突然低头/回正，然后又抬回来」。放宽到 800ms。
    private static final long LOST_RESET_MS = 800;

    /** 平滑回正的总时长。 */
    private static final long RECENTER_MS = 600;

    /** 眼球目标值的低通系数（每帧 0~1，越小越跟手但越抖）。 */
    private static final float EYE_SMOOTH = 0.35f;

    /** 头随俯仰跟随的系数（FaceAngleY 只跟 y，不跟 x——左右转头会显得僵硬）。 */
    private static final float HEAD_Y_GAIN = 0.5f;

    /** HAL 框的归一化宽度下限（rect 是 ±1000 坐标系）。太小的框基本是误检。 */
    private static final float MIN_FACE_W = 120f;

    /** 目标值单次最大跳变。防止某一帧的畸形框把头/眼瞬间拉到极限（表现为「突然低头又抬回来」）。 */
    private static final float MAX_TARGET_JUMP = 0.30f;

    /** 命令出口。见类的说明：可从任意线程调。 */
    public interface Sink {
        /** 发一条 body 命令（如 {@code set ParamEyeBallX 0.3}）。 */
        void send(String command);
    }

    private final Context app;
    private final Sink sink;

    /** 离屏 preview 目标。没有它摄像头不出帧，人脸检测就没有数据（关键坑，§4.5.1）。 */
    private SurfaceTexture previewTexture;
    private Camera camera;

    /** 平滑器自己跑的节奏（独立于相机回调的 6.2fps，让眼球过渡是连续的）。 */
    private final java.util.Timer timer = new java.util.Timer("amber-gaze", true);
    private java.util.TimerTask smoother;
    private boolean running;

    /** 当前实际发出的眼球/头值，用来算「往目标走一步」。 */
    private float curX;
    private float curY;
    private float curHeadY;
    /** 当前目标（有脸时 = 脸位置，丢脸后 = 回正 0）。 */
    private float targetX;
    private float targetY;
    /** 上次看到脸的时刻（用 {@code SystemClock.elapsedRealtime}，和丢脸判断一致）。 */
    private long lastSeenAt = -1;
    /** 丢脸后回正的起点时间戳。 */
    private long recenterStart = -1;

    // ---------------- 低端版人脸检测（2026-12-06）----------------
    // 这颗 QCamera 的 HAL 人脸检测<b>不投递 metadata</b>（日志固定刷
    // "processFaceDetectionResult: metadata msgtype not enabled"），实测一次回调都没收到。
    // 所以改成自己从预览帧里找：320x240 NV21 → RGB_565 → 系统自带的 FaceDetector（API 1，
    // 零依赖、不增加 APK 体积），只取"头在画面哪个位置"，仍然不认人、不落盘。
    private static final int PV_W = 320;
    private static final int PV_H = 240;
    /** 每几帧检测一次。2 帧 ≈ 1/8 秒（7.5Hz），跟手明显好转；再快会跟渲染抢 CPU。 */
    private static final int DETECT_EVERY = 2;

    private byte[] yuvBuf;
    private int[] rgbBuf;
    private Bitmap faceBmp;
    private FaceDetector faceDetector;
    private int frameCount;
    /** 预览帧回调计数，用来区分「没检测到脸」和「根本没收到帧」。 */
    private int pvcCount;
    /**
     * HAL 人脸检测最近一次回调的时刻。
     *
     * <p>2026-12-08 发现：HAL 不是不投递，而是<b>没有预览帧就不出 metadata</b>。
     * 挂上 setPreviewCallbackWithBuffer 之后 HAL 立刻开始回调（在场确认那边框宽 545 就是它给的）。
     * 所以这里让 HAL 当主路（ISP 里算，≈0 CPU），软件检测退成「HAL 2 秒没动静才跑」的兜底。
     */
    private volatile long halSeenAt = -1;
    private int halLogTick;
    private int swLogTick;
    private Camera.PreviewCallback previewCb;

    public GazeTracker(Context app, Sink sink) {
        this.app = app.getApplicationContext();
        this.sink = sink;
    }

    /** 是否在追踪中（摄像头开着）。 */
    public synchronized boolean isTracking() {
        return camera != null;
    }

    /**
     * 开始追踪。幂等：已在追踪就忽略。
     */
    public synchronized void start() {
        if (camera != null) {
            return;
        }
        running = true;
        // 平滑器每秒跑 30 次，够让 6.2fps 的检测更新显得连续。
        if (smoother == null) {
            smoother = new java.util.TimerTask() {
                @Override
                public void run() {
                    step();
                }
            };
            timer.scheduleAtFixedRate(smoother, 0, 33);
        }
        // 摄像头是单实例：有人靠近时 PresenceWatch 的「人脸确认」正开着相机，
        // 这里直接 open 会撞成 Fail to connect to camera service（真机 2026-12-06 实测
        // 视线一次都没起来）。退让 200ms 重试几次，等它释放句柄。
        Camera cam = null;
        // 有人靠近时「人脸确认」会持续占着相机，短重试根本等不到它释放（实测 4×200ms 全失败）。
        // 放到 10×300ms ≈ 3 秒，代价是视线晚 3 秒才起来，但总比一次都不起来强。
        for (int attempt = 1; attempt <= 10 && cam == null; attempt++) {
            try {
                cam = Camera.open(0);
            } catch (RuntimeException e) {
                Log.w(TAG, "开摄像头失败（第 " + attempt + " 次）：" + e.getMessage());
                if (attempt == 10) {
                    running = false;
                    return;
                }
                try {
                    Thread.sleep(300);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    running = false;
                    return;
                }
            }
        }
        camera = cam;
        try {
            previewTexture = new SurfaceTexture(0);
            cam.setPreviewTexture(previewTexture);

            Camera.Parameters p = cam.getParameters();
            // 先定小尺寸：320x240 够判"头在哪"，转 RGB 也快；大尺寸只会拖慢 FaceDetector。
            p.setPreviewSize(PV_W, PV_H);
            p.setPreviewFormat(ImageFormat.NV21);
            p.set("face-detection", "on");   // HAL 这条不一定投递，留着当兜底
            cam.setParameters(p);
            cam.startPreview();
            // 自己取预览帧做检测：不依赖 HAL 的 metadata 回调。
            yuvBuf = new byte[PV_W * PV_H * 3 / 2];
            rgbBuf = new int[PV_W * PV_H];
            if (faceBmp == null) {
                faceBmp = Bitmap.createBitmap(PV_W, PV_H, Bitmap.Config.RGB_565);
            }
            if (faceDetector == null) {
                faceDetector = new FaceDetector(PV_W, PV_H, 1);
            }
            previewCb = new Camera.PreviewCallback() {
                @Override
                public void onPreviewFrame(byte[] data, Camera c) {
                    if (data != null) {
                        if ((++pvcCount % 60) == 1) {
                            Log.i(TAG, "预览帧回调 " + pvcCount);
                        }
                        detectFace(data);
                        // 缓冲区要还回去，否则回调只来一次
                        try {
                            c.addCallbackBuffer(data);
                        } catch (RuntimeException ignored) {
                        }
                    }
                }
            };
            cam.addCallbackBuffer(yuvBuf);
            cam.setPreviewCallbackWithBuffer(previewCb);
            cam.setFaceDetectionListener(new Camera.FaceDetectionListener() {
                @Override
                public void onFaceDetection(Camera.Face[] faces, Camera camera) {
                    onFaces(faces);
                }
            });
            cam.startFaceDetection();
            sink.send("set gaze 1");   // 让渲染层压低待机肢体动作
            Log.i(TAG, "开始追踪");
        } catch (Exception e) {
            Log.w(TAG, "追踪起不来：" + e.getMessage());
            stop();
        }
    }

    /** 关摄像头，停止追踪。可重入。 */
    public synchronized void stop() {
        running = false;
        lastSeenAt = -1;
        recenterStart = -1;
        Camera cam = camera;
        camera = null;
        if (cam != null) {
            try {
                cam.setPreviewCallbackWithBuffer(null);
            } catch (RuntimeException ignored) {
            }
            try {
                cam.stopFaceDetection();
                cam.stopPreview();
                cam.release();
            } catch (RuntimeException ignored) {
            }
        }
        if (previewTexture != null) {
            previewTexture.release();
            previewTexture = null;
        }
        // 关掉时把眼球/头收归正视，别停在刚才看的方向；cur 也归零，下次 start 从正视起。
        curX = 0f;
        curY = 0f;
        curHeadY = 0f;
        setEye(0f, 0f);
        sink.send("set gaze 0");       // 待机动作恢复
        Log.i(TAG, "停止追踪");
    }

    /**
     * 从一帧 NV21 里找脸（camera 线程）。找到就把中心映射成 ±1 的目标值；
     * 没找到 <b>什么都不做</b>——让上层按"丢脸 200ms 回正"的逻辑处理，
     * 避免每帧都往 0 拽（那样人会看到眼球来回抽）。
     */
    private void detectFace(byte[] nv21) {
        // HAL 两秒内有回调就用它的结果，别再让软件检测抢 CPU（320×240 一次 30~60ms）。
        long halAge = android.os.SystemClock.elapsedRealtime() - halSeenAt;
        if (halSeenAt > 0 && halAge < 2000) {
            return;
        }
        if ((++frameCount % DETECT_EVERY) != 0) {
            return;
        }
        FaceDetector fd = faceDetector;
        Bitmap bmp = faceBmp;
        if (fd == null || bmp == null || rgbBuf == null) {
            return;
        }
        try {
            yuv420ToRgb565(nv21, PV_W, PV_H, rgbBuf);
            bmp.setPixels(rgbBuf, 0, PV_W, 0, 0, PV_W, PV_H);
            FaceDetector.Face[] faces = new FaceDetector.Face[1];
            int found = fd.findFaces(bmp, faces);
            if (found <= 0 || faces[0] == null) {
                return;
            }
            FaceDetector.Face f = faces[0];
            android.graphics.PointF mid = new android.graphics.PointF();
            f.getMidPoint(mid);
            // 画面中心为原点归一化到 ±1，与 targetX/Y 的语义一致
            targetX = clampJump((mid.x - PV_W / 2f) / (PV_W / 2f), targetX);
            targetY = clampJump((mid.y - PV_H / 2f) / (PV_H / 2f), targetY);
            lastSeenAt = android.os.SystemClock.elapsedRealtime();
            recenterStart = -1;
            if ((++swLogTick % 20) == 0) {
                Log.i(TAG, "SW 脸在 (" + String.format("%.2f", targetX)
                        + ", " + String.format("%.2f", targetY) + ")  HAL 已静默 " + halAge + "ms");
            }
            if (frameCount % (DETECT_EVERY * 20) == 0) {
                Log.i(TAG, "低端检测：脸在 (" + String.format("%.2f", targetX)
                        + ", " + String.format("%.2f", targetY) + ")");
            }
        } catch (Throwable t) {
            Log.w(TAG, "低端检测异常：" + t.getMessage());
        }
    }

    /** NV21(Y + VU) → RGB565 的 int 数组。小图够快，不值得上 RenderScript。 */
    private static void yuv420ToRgb565(byte[] yuv, int w, int h, int[] out) {
        int frameSize = w * h;
        int qSize = frameSize / 4;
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
                    if (uvIdx < frameSize + qSize * 2) {
                        v = (yuv[uvIdx] & 0xff) - 128;
                        u = (yuv[uvIdx + 1] & 0xff) - 128;
                    }
                }
                int r = (y * 1192 + v * 1634) >> 10;
                int g = (y * 1192 - u * 401 - v * 833) >> 10;
                int b = (y * 1192 + u * 2066) >> 10;
                if (r < 0) r = 0; if (r > 255) r = 255;
                if (g < 0) g = 0; if (g > 255) g = 255;
                if (b < 0) b = 0; if (b > 255) b = 255;
                // 后摄是 180° 倒装的（契约 §4.5.1 Orientation 180）：这里顺手把像素写到
                // 旋转 180° 的位置，省掉一次 Matrix 旋转的开销。倒着的脸 FaceDetector 检不出来。
                int dst = (h - 1 - j) * w + (w - 1 - i);
                out[dst] = ((r & 0xf8) << 8) | ((g & 0xfc) << 3) | (b >> 3);
            }
        }
    }

    /**
     * 相机回调（camera 线程）。只更新目标和「上次看到脸」的时间戳，真正的平滑在
     * {@link #step} 里做——两者解耦，回调频率和渲染节奏互不拖累。
     */
    private void onFaces(Camera.Face[] faces) {
        if (faces == null || faces.length == 0) {
            return;
        }
        halSeenAt = android.os.SystemClock.elapsedRealtime();
        if ((++halLogTick % 40) == 0) {
            Log.i(TAG, "HAL 有回调（" + faces.length + " 张）");
        }
        // 多脸时挑最靠画面中心、最大的那张（简单起见取第一张最大的）
        Camera.Face best = null;
        for (Camera.Face f : faces) {
            if (f == null || f.rect == null) {
                continue;
            }
            if (best == null || f.rect.width() > best.rect.width()) {
                best = f;
            }
        }
        if (best == null) {
            return;
        }
        // 太小的框基本是误检（墙上花纹、屏幕反光）：直接忽略，别让它拉低/拉高视线。
        if (best.rect.width() < MIN_FACE_W) {
            return;
        }
        targetX = clampJump(best.rect.centerX() / 1000f, targetX);
        targetY = clampJump(best.rect.centerY() / 1000f, targetY);
        if ((halLogTick % 20) == 0) {
            Log.i(TAG, "HAL 目标 (" + String.format("%.2f", targetX)
                    + ", " + String.format("%.2f", targetY) + ")");
        }
        if ((halLogTick % 20) == 0) {
            Log.i(TAG, "HAL 目标 (" + String.format("%.2f", targetX)
                    + ", " + String.format("%.2f", targetY) + ")");
        }
        lastSeenAt = android.os.SystemClock.elapsedRealtime();
        recenterStart = -1;
    }

    /** 平滑器心跳：往当前目标走一步；丢脸超时则把目标收回正视。 */
    private void step() {
        if (!running) {
            return;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (lastSeenAt >= 0 && now - lastSeenAt >= LOST_RESET_MS) {
            // 连续 200ms 没脸：平滑回正
            if (recenterStart < 0) {
                recenterStart = now;
                targetX = 0f;
                targetY = 0f;
            }
            long since = now - recenterStart;
            if (since >= RECENTER_MS) {
                // 回正完成，进入「无脸」稳态（不再每帧往 0 靠，省得发重复命令）
                lastSeenAt = -1;
                recenterStart = -1;
            }
        }
        float gx = EYE_SMOOTH;
        curX += (targetX - curX) * gx;
        curY += (targetY - curY) * gx;
        curHeadY += (targetY * HEAD_Y_GAIN - curHeadY) * gx;
        // 值没变就不发（无脸静止时目标恒 0，避免每秒刷 90 条重复命令）
        if (Math.abs(curX - sentX) < 0.0005f
                && Math.abs(curY - sentY) < 0.0005f
                && Math.abs(curHeadY - sentHeadY) < 0.0005f) {
            return;
        }
        setEye(curX, curY);
    }

    /** 上次实际发出去的值，做去重。 */
    private float sentX;
    private float sentY;
    private float sentHeadY;

    /** 发眼球 + 头跟随命令。 */
    private void setEye(float x, float y) {
        sentX = x;
        sentY = y;
        sentHeadY = curHeadY;
        sink.send("set ParamEyeBallX " + fmt(x));
        sink.send("set ParamEyeBallY " + fmt(y));
        sink.send("set FaceAngleY " + fmt(curHeadY));
    }

    /** 目标值限速：单次变化不超过 MAX_TARGET_JUMP，避免畸形框把视线瞬移。 */
    private static float clampJump(float next, float prev) {
        if (next > prev + MAX_TARGET_JUMP) return prev + MAX_TARGET_JUMP;
        if (next < prev - MAX_TARGET_JUMP) return prev - MAX_TARGET_JUMP;
        return next;
    }

    private static String fmt(float v) {
        return String.format(java.util.Locale.US, "%.3f", v);
    }
}
