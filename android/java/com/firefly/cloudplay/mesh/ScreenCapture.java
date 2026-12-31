package com.firefly.cloudplay.mesh;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * MediaProjection screen capture used when the phone is the controlled device.
 * 默认按长边 720px 缩放采集并 JPEG 压缩；控制页可通过 /screen.jpg?q=<质量>&max=<长边像素> 选择画质，
 * 尺寸变化时自动按新分辨率重建 ImageReader / VirtualDisplay（坐标换算 capW/capH 同步更新）。
 */
public final class ScreenCapture {
    private static MediaProjection projection;
    private static VirtualDisplay vdisplay;
    private static ImageReader reader;
    private static volatile int capW, capH, realW, realH;
    private static volatile boolean ready = false;
    private static Context appCtx;
    private static int densityDpi = 320;
    private static volatile int maxEdge = 720;

    // 多控制端共享同一份画面：同一时间窗内只抓取/编码一次，其余控制端复用缓存帧，
    // 避免多个 /screen.jpg 并发抢 ImageReader（acquireLatestImage 非线程安全）并降低发热。
    private static final long MIN_FRAME_INTERVAL_MS = 8; // 允许最高约 120 帧/秒（旧值 33 把手机端上限卡在 30 帧）
    private static long lastCaptureAt = 0;
    private static int lastQuality = -1;
    private static int lastMax = -1;
    private static byte[] lastJpeg = null;

    private ScreenCapture() {}

    public static synchronized boolean init(Context ctx, int resultCode, Intent data) {
        try {
            MediaProjectionManager mgr = (MediaProjectionManager) ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            if (mgr == null || data == null) return false;
            release();
            projection = mgr.getMediaProjection(resultCode, data);
            if (projection == null) return false;
            try {
                projection.registerCallback(new MediaProjection.Callback() {
                    @Override public void onStop() {
                        ready = false;
                        AudioCapture.onProjectionStopped();
                    }
                }, new Handler(Looper.getMainLooper()));
            } catch (Throwable ignored) { }
            appCtx = ctx.getApplicationContext();
            // 注意：不能用 getResources().getDisplayMetrics() 的宽高作为屏幕真实尺寸。
            // 应用窗口未延伸到系统栏下方时（非 edge-to-edge），它返回的是「去掉状态栏 + 导航栏」后的
            // 窗口尺寸；而 MediaProjection 虚拟屏镜像的是整块物理屏幕（含状态栏 / 导航栏）。
            // 用偏小的高度换算点击坐标会让触点整体向上偏移，越靠近屏幕底部偏差越大（底部导航/按钮点不中）。
            int[] real = realScreenSize(ctx);
            realW = real[0];
            realH = real[1];
            DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            densityDpi = dm.densityDpi > 0 ? dm.densityDpi : 320;
            createDisplayLocked(720);
            ready = true;
            return true;
        } catch (Throwable t) {
            ready = false;
            return false;
        }
    }

    /** 按目标长边（像素）新建 ImageReader + VirtualDisplay，并替换旧的（旧的在新的创建成功后再释放）。 */
    private static void createDisplayLocked(int edge) {
        int e = Math.max(360, Math.min(3000, edge));
        float scale = Math.min(1f, (float) e / Math.max(realW, realH));
        int nw = Math.max(1, Math.round(realW * scale));
        int nh = Math.max(1, Math.round(realH * scale));
        ImageReader newReader = ImageReader.newInstance(nw, nh, PixelFormat.RGBA_8888, 2);
        VirtualDisplay newDisplay = projection.createVirtualDisplay("firefly-agent", nw, nh, densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, newReader.getSurface(), null, null);
        ImageReader oldReader = reader;
        VirtualDisplay oldDisplay = vdisplay;
        reader = newReader;
        vdisplay = newDisplay;
        capW = nw;
        capH = nh;
        maxEdge = e;
        lastJpeg = null;
        lastQuality = -1;
        lastMax = -1;
        lastCaptureAt = 0;
        try { if (oldDisplay != null) oldDisplay.release(); } catch (Throwable ignored) { }
        try { if (oldReader != null) oldReader.close(); } catch (Throwable ignored) { }
    }

    /** 保证当前采集分辨率对应目标长边 / 当前横竖屏（变化时才重建虚拟屏）。 */
    private static void ensureSizeLocked(int wantEdge) {
        int e = Math.max(360, Math.min(3000, wantEdge <= 0 ? 720 : wantEdge));
        Context c = appCtx;
        if (c != null) {
            int[] real = realScreenSize(c);
            if (real[0] > 0 && real[1] > 0) {
                realW = real[0];
                realH = real[1];
            }
        }
        float scale = Math.min(1f, (float) e / Math.max(realW, realH));
        int nw = Math.max(1, Math.round(realW * scale));
        int nh = Math.max(1, Math.round(realH * scale));
        if (reader != null && vdisplay != null && nw == capW && nh == capH) {
            maxEdge = e;
            return;
        }
        createDisplayLocked(e);
    }

    /** 物理屏幕真实尺寸（含状态栏 / 导航栏 / 刘海，随当前横竖屏变化）。 */
    private static int[] realScreenSize(Context ctx) {
        try {
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Rect b = wm.getMaximumWindowMetrics().getBounds();
                    if (b.width() > 0 && b.height() > 0) return new int[]{b.width(), b.height()};
                } else {
                    Display d = wm.getDefaultDisplay();
                    Point pt = new Point();
                    d.getRealSize(pt);
                    if (pt.x > 0 && pt.y > 0) return new int[]{pt.x, pt.y};
                }
                try {
                    DisplayMetrics rm = new DisplayMetrics();
                    wm.getDefaultDisplay().getRealMetrics(rm);
                    if (rm.widthPixels > 0 && rm.heightPixels > 0) return new int[]{rm.widthPixels, rm.heightPixels};
                } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) { }
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        return new int[]{Math.max(1, dm.widthPixels), Math.max(1, dm.heightPixels)};
    }

    /** 每次抓帧时同步当前屏幕真实尺寸（横竖屏切换后仍能正确换算点击坐标）。 */
    private static void refreshRealSize() {
        Context c = appCtx;
        if (c == null) return;
        try {
            int[] s = realScreenSize(c);
            if (s[0] > 0 && s[1] > 0) {
                realW = s[0];
                realH = s[1];
            }
        } catch (Throwable ignored) { }
    }

    public static boolean isReady() {
        return ready;
    }

    /** 供内录（AudioPlaybackCapture）复用的屏幕共享授权 */
    public static MediaProjection getProjection() {
        return projection;
    }

    public static int captureWidth() { return capW; }
    public static int captureHeight() { return capH; }
    public static int realWidth() { return realW; }
    public static int realHeight() { return realH; }

    /** Convert a point from captured-image pixels to real screen pixels. */
    public static float toRealX(float x) {
        if (capW <= 0 || realW <= 0) return x;
        return x * realW / capW;
    }

    public static float toRealY(float y) {
        if (capH <= 0 || realH <= 0) return y;
        return y * realH / capH;
    }

    public static synchronized void release() {
        ready = false;
        AudioCapture.onProjectionStopped();
        lastJpeg = null;
        lastCaptureAt = 0;
        lastQuality = -1;
        lastMax = -1;
        if (vdisplay != null) {
            try { vdisplay.release(); } catch (Throwable ignored) { }
            vdisplay = null;
        }
        if (reader != null) {
            try { reader.close(); } catch (Throwable ignored) { }
            reader = null;
        }
        if (projection != null) {
            try { projection.stop(); } catch (Throwable ignored) { }
            projection = null;
        }
    }

    /**
     * 多控制端共用：线程安全；同画质下 33ms 内复用上一帧；瞬时抓帧失败时回退上一帧，避免某个控制端画面闪烁。
     * @param quality JPEG 压缩质量 30~95
     * @param wantMax 采集画面长边像素（360~3000，大于手机真实分辨率时按真实分辨率），尺寸变化时自动重建虚拟屏
     */
    public static synchronized byte[] captureJpeg(int quality, int wantMax) {
        if (!ready || projection == null) return null;
        int q = Math.max(30, Math.min(95, quality));
        try {
            ensureSizeLocked(wantMax);
        } catch (Throwable t) {
            // 重建虚拟屏失败时沿用旧尺寸继续采集
        }
        long now = SystemClock.elapsedRealtime();
        if (lastJpeg != null && lastQuality == q && lastMax == maxEdge && now - lastCaptureAt < MIN_FRAME_INTERVAL_MS) {
            return lastJpeg;
        }
        byte[] fresh = captureJpegLocked(q);
        if (fresh != null) {
            lastJpeg = fresh;
            lastQuality = q;
            lastMax = maxEdge;
            lastCaptureAt = SystemClock.elapsedRealtime();
            return fresh;
        }
        if (lastJpeg != null && lastQuality == q && lastMax == maxEdge) return lastJpeg;
        return null;
    }

    public static synchronized byte[] captureJpeg(int quality) {
        return captureJpeg(quality, 720);
    }

    private static byte[] captureJpegLocked(int quality) {
        ImageReader r = reader;
        if (r == null || !ready) return null;
        Image img = null;
        try {
            // 刚重建虚拟屏 / 画面静止时可能暂时取不到新帧：最多等 4 次（约 320ms）
            for (int i = 0; i < 4 && img == null; i++) {
                img = r.acquireLatestImage();
                if (img == null) {
                    // 已有缓存帧时立即返回（静止画面不会产生新帧，等满 4×80ms 会把帧率拖到 3 帧/秒）
                    if (lastJpeg != null) break;
                    Thread.sleep(80);
                }
            }
            if (img == null) return null;
            Image.Plane plane = img.getPlanes()[0];
            ByteBuffer buf = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int w = img.getWidth();
            int h = img.getHeight();
            int rowPadding = rowStride - pixelStride * w;
            // 行对齐 padding 可能不是 pixelStride 的整数倍，按 rowStride / pixelStride 建位图并回绕 buffer
            int paddedW = Math.max(w, rowStride / pixelStride);
            Bitmap bmp = Bitmap.createBitmap(paddedW, h, Bitmap.Config.ARGB_8888);
            buf.rewind();
            bmp.copyPixelsFromBuffer(buf);
            Bitmap cropped = Bitmap.createBitmap(bmp, 0, 0, w, h);
            ByteArrayOutputStream out = new ByteArrayOutputStream(128 * 1024);
            cropped.compress(Bitmap.CompressFormat.JPEG, quality, out);
            if (cropped != bmp) cropped.recycle();
            bmp.recycle();
            return out.toByteArray();
        } catch (Throwable t) {
            return null;
        } finally {
            if (img != null) {
                try { img.close(); } catch (Throwable ignored) { }
            }
        }
    }
}
