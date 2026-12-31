package com.firefly.cloudplay.mesh;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;
import android.widget.Toast;

/**
 * Keeps the phone-side remote agent alive as a foreground service:
 * HTTP agent on :18770 + periodic registration with the Firefly coordinator.
 */
public class RemoteAgentService extends Service {
    public static final String CHANNEL_ID = "firefly_remote";
    public static final int NOTIF_ID = 18770;
    public static final String ACTION_START = "com.firefly.cloudplay.mesh.action.START_REMOTE";
    public static final String ACTION_PROJECTION = "com.firefly.cloudplay.mesh.action.REQUEST_PROJECTION";
    public static final String ACTION_START_PROJECTION = "com.firefly.cloudplay.mesh.action.START_PROJECTION";

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        if (!enterForeground()) {
            // 前台服务启动被系统拒绝（例如 Android 14+ 缺少 connectedDevice 前置权限）时，
            // 不再继续运行代理，避免 SecurityException 直接带崩整个 App；界面仍可正常打开。
            stopSelf();
            return;
        }
        try {
            RemoteAgent.get(this).start();
        } catch (Throwable t) {
            Log.w("ff-agent", "RemoteAgent.start failed", t);
        }
    }

    /** 进入前台；先带 connectedDevice 类型，失败再退回不带类型的旧方式，任何情况都不抛异常。 */
    private boolean enterForeground() {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(NOTIF_ID, buildNotification());
            }
            return true;
        } catch (Throwable t) {
            Log.w("ff-agent", "startForeground(connectedDevice) failed", t);
        }
        try {
            startForeground(NOTIF_ID, buildNotification());
            return true;
        } catch (Throwable t) {
            Log.w("ff-agent", "startForeground failed", t);
            return false;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        RemoteAgent.get(this).start();
        if (intent != null && ACTION_START_PROJECTION.equals(intent.getAction())) {
            handleStartProjection(intent);
        }
        return START_STICKY;
    }

    /**
     * Android 10+ 要求调用 MediaProjectionManager.getMediaProjection 前，必须先有
     * foregroundServiceType=mediaProjection 的前台服务在运行；否则 SecurityException，
     * 表现为「屏幕共享授权失败」。这里在用户已同意录屏后把本服务提升为 mediaProjection 类型再做初始化。
     */
    private void handleStartProjection(Intent intent) {
        int resultCode = intent.getIntExtra("result_code", 0);
        Intent data = intent.getParcelableExtra("result_data");
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, buildNotification(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                                | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            }
        } catch (Throwable t) {
            Log.w("ff-agent", "promote projection foreground failed", t);
        }
        boolean ok = ScreenCapture.init(getApplicationContext(), resultCode, data);
        try {
            Toast.makeText(getApplicationContext(),
                    ok ? "屏幕共享已开启，手机可被远程控制" : "屏幕共享授权失败，请重试或在通知栏开启",
                    Toast.LENGTH_LONG).show();
        } catch (Throwable ignored) { }
    }

    @Override
    public void onDestroy() {
        RemoteAgent.get(this).stop();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "远程控制远程服务", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("让本机可被其他设备远程控制 / 远程游玩");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent content = PendingIntent.getActivity(this, 1, open, piFlags);

        Intent proj = new Intent(this, MainActivity.class);
        proj.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        proj.putExtra("cp_action", "projection");
        PendingIntent projPi = PendingIntent.getActivity(this, 2, proj, piFlags);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(R.drawable.ic_stat_firefly)
                .setContentTitle("远程控制远程服务运行中")
                .setContentText("手机可作为被控端：无障碍 / ADB · 端口 " + RemoteAgent.PORT)
                .setContentIntent(content)
                .setOngoing(true);
        if (Build.VERSION.SDK_INT >= 23) {
            b.addAction(new Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_stat_firefly),
                    "开启屏幕共享", projPi).build());
        }
        return b.build();
    }
}
