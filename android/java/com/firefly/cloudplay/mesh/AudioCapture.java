package com.firefly.cloudplay.mesh;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * 手机内录：把手机正在播放的声音（游戏 / 视频 / 音乐）通过 /audio.pcm 推给电脑端控制页播放。
 *
 * 使用 AudioPlaybackCapture（Android 10+）：复用屏幕共享已获得的 MediaProjection 授权，不需要 root。
 * 需要 RECORD_AUDIO 运行时权限；被采集应用若声明不允许内录（ALLOW_CAPTURE_BY_NONE）则只能录到静音。
 * 采集期间把手机媒体音量静音（「手机的声音改为在电脑播放」），所有监听端断开后自动恢复原音量。
 */
public final class AudioCapture {
    private static final String TAG = "ff-agent";
    public static final int SAMPLE_RATE = 48000;
    public static final int CHANNELS = 2;             // 立体声
    public static final int FRAME_MS = 20;            // 每帧 20ms
    private static final int FRAME_BYTES = SAMPLE_RATE / 1000 * FRAME_MS * CHANNELS * 2; // 3840 字节
    private static final int QUEUE_CAP = 12;          // 每个控制端最多缓冲约 240ms，超出丢最旧帧以控延迟

    private static final Object LOCK = new Object();
    private static final List<BlockingQueue<byte[]>> listeners = new ArrayList<>();
    private static final Handler mainHandler = new Handler(Looper.getMainLooper());
    private static AudioRecord record;
    private static Thread reader;
    private static volatile boolean running = false;
    private static Context appCtx;
    private static Runnable stopTask;
    private static int savedVolume = -1;
    private static boolean muted = false;

    private AudioCapture() {}

    /** Android 10（API 29）起才支持内录 */
    public static boolean supported() {
        return Build.VERSION.SDK_INT >= 29;
    }

    public static boolean hasPermission(Context ctx) {
        if (ctx == null) return false;
        if (Build.VERSION.SDK_INT < 23) return true;
        try {
            return ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isRunning() {
        return running;
    }

    /** 添加一个音频监听端（每个 /audio.pcm 连接一个）；没有监听端时按需启动采集。返回 null 表示启动失败。 */
    public static BlockingQueue<byte[]> addListener(Context ctx, boolean mutePhone) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
        synchronized (LOCK) {
            if (stopTask != null) {
                mainHandler.removeCallbacks(stopTask);
                stopTask = null;
            }
            if (!running && !startLocked()) return null;
            if (mutePhone) applyMuteLocked();
            ArrayBlockingQueue<byte[]> q = new ArrayBlockingQueue<>(QUEUE_CAP);
            listeners.add(q);
            return q;
        }
    }

    /** 监听端断开：最后一个断开后等 2.5 秒（留给页面刷新/重连）再真正停止采集并恢复手机音量。 */
    public static void removeListener(BlockingQueue<byte[]> q) {
        synchronized (LOCK) {
            listeners.remove(q);
            if (!listeners.isEmpty() || !running) return;
            if (stopTask != null) mainHandler.removeCallbacks(stopTask);
            stopTask = new Runnable() {
                @Override public void run() {
                    synchronized (LOCK) {
                        stopTask = null;
                        if (listeners.isEmpty()) stopLocked();
                    }
                }
            };
            mainHandler.postDelayed(stopTask, 2500);
        }
    }

    private static boolean startLocked() {
        if (!supported()) return false;
        if (appCtx == null) return false;
        if (!hasPermission(appCtx)) {
            Log.w(TAG, "audio capture: RECORD_AUDIO not granted");
            return false;
        }
        MediaProjection proj = ScreenCapture.getProjection();
        if (proj == null) {
            Log.w(TAG, "audio capture: no MediaProjection (screen sharing not started)");
            return false;
        }
        try {
            AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(proj)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build();
            AudioFormat fmt = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build();
            int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(FRAME_BYTES * 4, minBuf * 2);
            AudioRecord rec = new AudioRecord.Builder()
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(bufSize)
                    .setAudioPlaybackCaptureConfig(cfg)
                    .build();
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                try { rec.release(); } catch (Throwable ignored) { }
                Log.w(TAG, "audio capture: AudioRecord not initialized");
                return false;
            }
            rec.startRecording();
            record = rec;
            running = true;
            reader = new Thread(new Runnable() {
                @Override public void run() { readLoop(); }
            }, "ff-audio");
            reader.setDaemon(true);
            reader.start();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "audio capture start failed", t);
            running = false;
            return false;
        }
    }

    private static void readLoop() {
        AudioRecord rec = record;
        byte[] buf = new byte[FRAME_BYTES];
        while (running && rec != null) {
            int n;
            try {
                n = rec.read(buf, 0, buf.length);
            } catch (Throwable t) {
                break;
            }
            if (n <= 0) {
                if (n == AudioRecord.ERROR_INVALID_OPERATION || n == AudioRecord.ERROR_BAD_VALUE) break;
                try { Thread.sleep(10); } catch (InterruptedException e) { break; }
                continue;
            }
            if (n < buf.length) continue;
            List<BlockingQueue<byte[]>> snapshot;
            synchronized (LOCK) {
                if (listeners.isEmpty()) continue;
                snapshot = new ArrayList<>(listeners);
            }
            for (BlockingQueue<byte[]> q : snapshot) {
                byte[] copy = buf.clone();
                if (!q.offer(copy)) {
                    q.poll();          // 队列满（控制端消费慢）：丢最旧帧，避免延迟越积越大
                    q.offer(copy);
                }
            }
        }
        synchronized (LOCK) {
            if (running) stopLocked();
        }
    }

    private static void stopLocked() {
        running = false;
        if (record != null) {
            try { record.stop(); } catch (Throwable ignored) { }
            try { record.release(); } catch (Throwable ignored) { }
            record = null;
        }
        Thread r = reader;
        reader = null;
        if (r != null && r != Thread.currentThread()) {
            try { r.join(300); } catch (Throwable ignored) { }
        }
        restoreVolumeLocked();
    }

    /** 屏幕共享被关闭 / 投影停止时调用：立刻停止采集并恢复手机音量 */
    public static void onProjectionStopped() {
        synchronized (LOCK) {
            if (stopTask != null) {
                mainHandler.removeCallbacks(stopTask);
                stopTask = null;
            }
            if (running) stopLocked();
            restoreVolumeLocked();
        }
    }

    private static void applyMuteLocked() {
        if (muted || appCtx == null) return;
        try {
            AudioManager am = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            int min = Build.VERSION.SDK_INT >= 28 ? am.getStreamMinVolume(AudioManager.STREAM_MUSIC) : 0;
            if (cur <= min) return; // 本来就静音，不用改
            savedVolume = cur;
            am.setStreamVolume(AudioManager.STREAM_MUSIC, min, 0);
            muted = true;
        } catch (Throwable t) {
            Log.w(TAG, "mute phone audio failed", t);
        }
    }

    private static void restoreVolumeLocked() {
        if (!muted) return;
        muted = false;
        try {
            AudioManager am = appCtx == null ? null
                    : (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null && savedVolume > 0) am.setStreamVolume(AudioManager.STREAM_MUSIC, savedVolume, 0);
        } catch (Throwable ignored) { }
        savedVolume = -1;
    }
}
