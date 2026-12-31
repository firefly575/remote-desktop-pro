package com.firefly.cloudplay.mesh;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Path;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Firefly accessibility service: lets a remote controller inject taps / swipes / global keys /
 * text into this phone ("无障碍" control mode). No root, no ADB required.
 *
 * 手势统一由一个手势引擎线程串行下发（Android 的 dispatchGesture 在新手势下发时会取消当前未完成的手势）。
 * 支持「按住」（hold）：用于电脑端按键/鼠标按下未松开、WASD 推摇杆等需要区分长按与短按的场景：
 *   hold(id, from, to)  按下并按住（StrokeDescription willContinue=true），初始笔画从 from 滑到 to；
 *   holdMove(id, x, y)  用 continueStroke 把该手指平滑移到新位置（换向不抬手）；
 *   release(id)         用 continueStroke(willContinue=false) 结束该手指（抬手）。
 * 多个按住可以同时存在（例如 W 推摇杆 + 鼠标转视角 + 长按 E）。队列空闲时按到期时间用 continueStroke
 * 自动续接所有按住的手指保持不抬起；移动某根手指（holdMove）或松开某根手指（release）时，也是把其余手指
 * 一起续接进同一个手势里，属于系统允许的「纯续接」，不会打断任何手指。
 *
 * 系统限制（AOSP MotionEventInjector）：同一时刻只允许一个注入手势，且「续接」要求新手势里的手指集合与
 * 上一个手势完全一致——不允许在续接旧手指的同时追加新手指（否则系统直接取消旧手势并拒绝新手势）。
 * 因此新增手指（按下新按键 / 点击 / 滑动）时只能「重建手势」：把当前所有按住的手指按当前位置重新按下
 * （摇杆从圆心重新推出去），与新手指放进同一个新手势里一次性下发；系统先给应用发一次 ACTION_CANCEL，
 * 紧接着在同一帧按下全部手指，停顿约一帧。这是无障碍注入的硬限制，无法做到真正零打断。
 * 旧接口 stick/stickMove/stickEnd 等价于 id="stick" 的 hold/holdMove/release。
 */
public class CloudPlayAccessibilityService extends AccessibilityService {
    private static final String TAG = "ff-agent";
    private static volatile CloudPlayAccessibilityService instance;
    /** 最近一次手势失败原因（供 /api/input 返回给电脑端显示，如 rejected / cancelled / not-connected） */
    private static volatile String lastReason = "";

    private static final long HOLD_INIT_MS = 100;     // 新按下手指的初始手势时长
    private static final long HOLD_CHUNK_MS = 160;    // 空闲时每段续接手势的时长
    private static final long HOLD_MOVE_MS = 100;     // 按住手指移动到新位置的时长
    private static final long HOLD_MIN_DOWN_MS = 70;  // 最短按下时长，保证快速短按也能被识别为点击
    private static final long HOLD_MARGIN_MS = 25;    // 提前续接的余量，避免上一段手势结束导致手指抬起
    private static final long HOLD_REBUILD_MS = 50;   // 重建手势时已有手指重新按下的笔画时长（越短停顿越小）
    private static final long END_PROTECT_MS = 12;    // 抬手笔画结束后再等一会儿，让它从系统的按住列表里移除

    private static final int TASK_GESTURE = 0;    // 单次 tap / swipe / longpress
    private static final int TASK_HOLD_START = 1; // 按下并按住
    private static final int TASK_HOLD_MOVE = 2;  // 按住的手指移动
    private static final int TASK_HOLD_END = 3;   // 松开

    private static final class Task {
        final int type;
        final String tag;
        final String id;
        final GestureDescription gesture;
        final long duration;
        final float x1, y1, x2, y2;
        final CountDownLatch done = new CountDownLatch(1);
        volatile boolean ok;
        volatile boolean accepted;
        volatile boolean cancelled;

        Task(int type, String tag, String id, GestureDescription gesture, long duration, float x1, float y1, float x2, float y2) {
            this.type = type;
            this.tag = tag;
            this.id = id;
            this.gesture = gesture;
            this.duration = duration;
            this.x1 = x1;
            this.y1 = y1;
            this.x2 = x2;
            this.y2 = y2;
        }
    }

    private static final class Res {
        boolean ok;
        boolean accepted;
        boolean cancelled;
    }

    /** 一根正在按住的手指 */
    private static final class Hold {
        GestureDescription.StrokeDescription stroke;
        float x, y;
        float anchorX, anchorY;   // 重建手势时的起点（摇杆=圆心，其余=当前位置）
        boolean recenter;         // 重建时是否从 anchor 滑到当前位置（摇杆要重新从圆心推出去才能被游戏识别）
        long startedAt;
        long dueAt;
    }

    /** 一次「重建手势」的产物：把当前所有按住的手指按新笔画重新按下，并可附带一根新手指出 */
    private static final class Rebuild {
        GestureDescription gesture;
        List<Hold> updated;
        List<GestureDescription.StrokeDescription> next;
    }

    private final Object qLock = new Object();
    private final ArrayDeque<Task> queue = new ArrayDeque<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private boolean engineStarted = false;
    private boolean engineStop = false;

    // 以下状态只由手势引擎线程读写
    private final HashMap<String, Hold> holds = new HashMap<>();
    private long busyUntil = 0;   // 含「非续接笔画」（点击等）的手势结束前不插队，避免该笔画被取消连带打断按住的手指

    public static CloudPlayAccessibilityService get() {
        return instance;
    }

    public static boolean isConnected() {
        return instance != null;
    }

    public static String lastReason() {
        return lastReason == null ? "" : lastReason;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        // 系统创建服务实例后即登记，onServiceConnected 之前 dispatchGesture 会返回 false（不影响判断）
        instance = this;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        Log.i(TAG, "accessibility service connected");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(Intent intent) {
        instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        instance = null;
        synchronized (qLock) {
            engineStop = true;
            qLock.notifyAll();
        }
        super.onDestroy();
    }

    // ------------------------------------------------------------ 坐标钳制

    private float clampX(float x) {
        int w = ScreenCapture.realWidth();
        if (w <= 0) w = getResources().getDisplayMetrics().widthPixels;
        if (w <= 0) w = 1080;
        if (Float.isNaN(x) || x < 1f) return 1f;
        return Math.min(w - 2f, x);
    }

    private float clampY(float y) {
        int h = ScreenCapture.realHeight();
        if (h <= 0) h = getResources().getDisplayMetrics().heightPixels;
        if (h <= 0) h = 1920;
        if (Float.isNaN(y) || y < 1f) return 1f;
        return Math.min(h - 2f, y);
    }

    // ------------------------------------------------------------ 公共手势接口

    /**
     * 点击：Path 必须至少有两点（moveTo + 同点 lineTo）。
     * 只写 moveTo 的单点路径在部分 ROM（华为 Android 12 等）会被系统判定为无效/空路径，
     * 表现为 dispatchGesture 返回 true 或直接 onCancelled，但屏幕毫无反应——即「点击没发到手机」。
     * 时长 80ms 也落在系统识别点击的稳定区间（过短会被当成无效手势）。
     */
    public boolean tap(float x, float y) {
        try {
            float cx = clampX(x), cy = clampY(y);
            Path p = new Path();
            p.moveTo(cx, cy);
            p.lineTo(cx, cy);
            GestureDescription.StrokeDescription st = new GestureDescription.StrokeDescription(p, 0, 80);
            GestureDescription g = new GestureDescription.Builder().addStroke(st).build();
            return submit(new Task(TASK_GESTURE, "tap", null, g, 80, cx, cy, cx, cy));
        } catch (Throwable t) {
            lastReason = "build:" + t.getMessage();
            Log.w(TAG, "tap build failed", t);
            return false;
        }
    }

    public boolean swipe(float x1, float y1, float x2, float y2, long durationMs) {
        try {
            float ax = clampX(x1), ay = clampY(y1), bx = clampX(x2), by = clampY(y2);
            if (Math.abs(ax - bx) < 1f && Math.abs(ay - by) < 1f) return tap(ax, ay);
            Path p = new Path();
            p.moveTo(ax, ay);
            p.lineTo(bx, by);
            long d = Math.max(80, Math.min(1500, durationMs));
            GestureDescription.StrokeDescription st = new GestureDescription.StrokeDescription(p, 0, d);
            GestureDescription g = new GestureDescription.Builder().addStroke(st).build();
            return submit(new Task(TASK_GESTURE, "swipe", null, g, d, ax, ay, bx, by));
        } catch (Throwable t) {
            lastReason = "build:" + t.getMessage();
            Log.w(TAG, "swipe build failed", t);
            return false;
        }
    }

    public boolean longPress(float x, float y) {
        try {
            float cx = clampX(x), cy = clampY(y);
            Path p = new Path();
            p.moveTo(cx, cy);
            p.lineTo(cx, cy);
            GestureDescription.StrokeDescription st = new GestureDescription.StrokeDescription(p, 0, 650);
            GestureDescription g = new GestureDescription.Builder().addStroke(st).build();
            return submit(new Task(TASK_GESTURE, "longpress", null, g, 650, cx, cy, cx, cy));
        } catch (Throwable t) {
            lastReason = "build:" + t.getMessage();
            Log.w(TAG, "longpress build failed", t);
            return false;
        }
    }

    /** 按下并按住：从 (x1,y1) 滑到 (x2,y2)（x1<0 或 y1<0 表示原地按下），之后手指保持按住不抬起 */
    public boolean hold(String id, float x1, float y1, float x2, float y2) {
        return submit(new Task(TASK_HOLD_START, "hold", id == null ? "" : id, null, HOLD_INIT_MS, x1, y1, x2, y2));
    }

    /** 按住的手指移动到新位置（如摇杆换方向） */
    public boolean holdMove(String id, float x, float y) {
        return submit(new Task(TASK_HOLD_MOVE, "holdmove", id == null ? "" : id, null, 80, 0, 0, x, y));
    }

    /** 松开按住的手指（抬起） */
    public boolean holdEnd(String id) {
        return submit(new Task(TASK_HOLD_END, "release", id == null ? "" : id, null, 40, 0, 0, 0, 0));
    }

    /** 兼容旧接口：摇杆按住 = id 为 "stick" 的 hold / holdMove / holdEnd */
    public boolean stick(float x1, float y1, float x2, float y2) {
        return hold("stick", x1, y1, x2, y2);
    }

    public boolean stickMove(float x2, float y2) {
        return holdMove("stick", x2, y2);
    }

    public boolean stickEnd() {
        return holdEnd("stick");
    }

    // ------------------------------------------------------------ 手势引擎（串行 + 多指按住续接）

    private void ensureEngine() {
        synchronized (qLock) {
            if (engineStarted) return;
            engineStarted = true;
            Thread th = new Thread(new Runnable() {
                @Override public void run() {
                    engineLoop();
                }
            }, "ff-gesture");
            th.setDaemon(true);
            th.start();
        }
    }

    private boolean submit(Task t) {
        ensureEngine();
        synchronized (qLock) {
            if (engineStop) return false;
            queue.add(t);
            qLock.notifyAll();
        }
        try {
            t.done.await(6000L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (t.ok) {
            lastReason = "";
            return true;
        }
        if (t.cancelled) {
            lastReason = "cancelled";
            Log.w(TAG, t.tag + " gesture cancelled");
            return false;
        }
        if (t.accepted) {
            lastReason = "";
            return true;
        }
        if (lastReason == null || lastReason.isEmpty()) lastReason = "rejected";
        Log.w(TAG, t.tag + " gesture rejected");
        return false;
    }

    private void engineLoop() {
        while (true) {
            Task t = null;
            long waitBusy = 0;
            synchronized (qLock) {
                while (!engineStop && queue.isEmpty()) {
                    long earliest = Long.MAX_VALUE;
                    for (Hold h : holds.values()) {
                        if (h.dueAt < earliest) earliest = h.dueAt;
                    }
                    if (earliest == Long.MAX_VALUE) {
                        try {
                            qLock.wait();
                        } catch (InterruptedException e) {
                            return;
                        }
                    } else {
                        long d = earliest - SystemClock.elapsedRealtime();
                        if (d > 0) {
                            try {
                                qLock.wait(d);
                            } catch (InterruptedException e) {
                                return;
                            }
                        } else {
                            break; // 有按住的手指到续接时间
                        }
                    }
                }
                if (engineStop) return;
                if (!queue.isEmpty()) t = queue.poll();
            }
            long now = SystemClock.elapsedRealtime();
            if (busyUntil > now) waitBusy = busyUntil - now;
            if (waitBusy > 0) {
                // 让刚下发的点击笔画先走完，避免被下一个手势取消
                try {
                    Thread.sleep(Math.min(waitBusy, 400L));
                } catch (InterruptedException e) {
                    return;
                }
            }
            try {
                if (t != null) processTask(t);
                else renewHolds();
            } catch (Throwable e) {
                if (t != null) {
                    t.ok = false;
                    if (lastReason == null || lastReason.isEmpty()) lastReason = "engine:" + e.getMessage();
                    Log.w(TAG, "task " + t.tag + " failed", e);
                } else {
                    holds.clear();
                    Log.w(TAG, "renewHolds failed", e);
                }
            } finally {
                if (t != null) t.done.countDown();
            }
        }
    }

    /** 把当前所有按住的手指用 continueStroke 续接进 gestureBuilder（gestureDur 为本手势总时长） */
    private void appendContinuations(GestureDescription.Builder b, long gestureDur, String skipId,
                                     List<Hold> updated, List<GestureDescription.StrokeDescription> next) {
        List<String> broken = null;
        for (Map.Entry<String, Hold> en : holds.entrySet()) {
            if (skipId != null && skipId.equals(en.getKey())) continue;
            Hold h = en.getValue();
            try {
                Path p = new Path();
                p.moveTo(h.x, h.y);
                p.lineTo(h.x, h.y);
                GestureDescription.StrokeDescription st = h.stroke.continueStroke(p, 0, gestureDur, true);
                b.addStroke(st);
                updated.add(h);
                next.add(st);
            } catch (Throwable e) {
                // 单根手指的笔画无法续接（已被系统结束/取消）：只丢弃这一根，不影响其它按住的手指
                if (broken == null) broken = new ArrayList<>();
                broken.add(en.getKey());
                Log.w(TAG, "continueStroke failed for " + en.getKey() + ": " + e.getMessage());
            }
        }
        if (broken != null) {
            for (String id : broken) holds.remove(id);
        }
    }

    /** 手势已成功下发后，更新被续接手指的新笔画与下次续接时间 */
    private void applyContinuations(List<Hold> updated, List<GestureDescription.StrokeDescription> next, long gestureDur) {
        long due = SystemClock.elapsedRealtime() + Math.max(25L, gestureDur - HOLD_MARGIN_MS);
        for (int i = 0; i < updated.size(); i++) {
            Hold h = updated.get(i);
            h.stroke = next.get(i);
            h.dueAt = due;
        }
    }

    /** 空闲时续接所有按住的手指，保持不抬起 */
    private void renewHolds() {
        if (holds.isEmpty()) return;
        long dur = HOLD_CHUNK_MS;
        GestureDescription.Builder b = new GestureDescription.Builder();
        List<Hold> updated = new ArrayList<>();
        List<GestureDescription.StrokeDescription> next = new ArrayList<>();
        appendContinuations(b, dur, null, updated, next);
        if (updated.isEmpty()) return;
        boolean acc = dispatchAsync(b.build(), "hold-renew");
        if (acc) {
            applyContinuations(updated, next, dur);
        } else {
            // 重试后仍被拒绝（服务断开/系统拒绝）：放弃按住，避免摇杆卡住
            holds.clear();
            lastReason = "rejected";
        }
    }

    /**
     * 重建手势：Android 的手势注入（MotionEventInjector）只允许「续接」与上一手势完全相同的一组手指，
     * 一旦新增手指（按下新按键 / 点击 / 滑动），系统会拒绝合并续接并直接取消旧手势（应用收到 ACTION_CANCEL）。
     * 所以新增手指时只能把当前所有按住的手指按当前位置重新按下，与新手指放进同一个新手势里一次性下发：
     * 系统在同一帧内先取消旧的再按下全部手指，停顿约一帧，但不会丢指令。
     */
    private Rebuild buildRebuild(long gestureDur, GestureDescription.StrokeDescription extra) {
        Rebuild rb = new Rebuild();
        GestureDescription.Builder b = new GestureDescription.Builder();
        rb.updated = new ArrayList<>();
        rb.next = new ArrayList<>();
        for (Map.Entry<String, Hold> en : holds.entrySet()) {
            Hold h = en.getValue();
            try {
                float sx = h.recenter ? h.anchorX : h.x;
                float sy = h.recenter ? h.anchorY : h.y;
                Path p = new Path();
                p.moveTo(sx, sy);
                p.lineTo(h.x, h.y);
                GestureDescription.StrokeDescription st =
                        new GestureDescription.StrokeDescription(p, 0, gestureDur, true);
                b.addStroke(st);
                rb.updated.add(h);
                rb.next.add(st);
            } catch (Throwable e) {
                Log.w(TAG, "rebuild stroke failed: " + e.getMessage());
            }
        }
        try {
            if (extra != null) b.addStroke(extra);
            if (rb.next.isEmpty() && extra == null) return null;
            rb.gesture = b.build();
        } catch (Throwable e) {
            Log.w(TAG, "rebuild build failed: " + e.getMessage());
            return null;
        }
        return rb;
    }

    private void applyRebuild(Rebuild rb, long gestureDur) {
        long due = SystemClock.elapsedRealtime() + Math.max(25L, gestureDur - HOLD_MARGIN_MS);
        for (int i = 0; i < rb.updated.size(); i++) {
            Hold h = rb.updated.get(i);
            h.stroke = rb.next.get(i);
            h.dueAt = due;
        }
    }

    private void processTask(Task t) {
        if (t.type == TASK_GESTURE) {
            if (holds.isEmpty()) {
                Res r = dispatchSync(t.gesture, Math.max(1500L, t.duration + 2000L));
                t.accepted = r.accepted;
                t.cancelled = r.cancelled;
                t.ok = r.ok;
                if (!r.ok) lastReason = r.cancelled ? "cancelled" : "rejected";
                return;
            }
            // 按住期间来了点击/滑动：只能重建整条手势（续接 + 新手指会被系统拒绝并取消全部按住的手指）
            try {
                GestureDescription.StrokeDescription extra = t.gesture.getStroke(0);
                long extraDur = Math.max(60L, Math.min(1500L, extra.getDuration()));
                long gestureDur = extraDur + 25L;
                Rebuild rb = buildRebuild(gestureDur, extra);
                boolean acc = rb != null && dispatchAsync(rb.gesture, t.tag);
                if (acc) {
                    applyRebuild(rb, gestureDur);
                    // 这根新手指（willContinue=false）抬起前不能再发续接手势，否则系统会因「多出未续接的手指」拒绝并取消全部
                    busyUntil = SystemClock.elapsedRealtime() + extraDur + 10L;
                    t.accepted = true;
                    t.ok = true;
                    return;
                }
                // 重建失败：旧手势已被系统取消，清空按住状态后退化为单独下发
                holds.clear();
                Res r2 = dispatchSync(t.gesture, Math.max(1500L, extra.getDuration() + 2000L));
                t.accepted = r2.accepted;
                t.cancelled = r2.cancelled;
                t.ok = r2.ok;
                if (!r2.ok) lastReason = r2.cancelled ? "cancelled" : "rejected";
            } catch (Throwable e) {
                holds.clear();
                Log.w(TAG, "rebuild gesture failed, fallback single", e);
                Res r2 = dispatchSync(t.gesture, Math.max(1500L, t.duration + 2000L));
                t.accepted = r2.accepted;
                t.cancelled = r2.cancelled;
                t.ok = r2.ok;
                if (!r2.ok) lastReason = r2.cancelled ? "cancelled" : "rejected";
            }
            return;
        }
        if (t.type == TASK_HOLD_START) {
            String id = t.id == null || t.id.isEmpty() ? "stick" : t.id;
            if (holds.containsKey(id)) {
                doHoldMove(id, clampX(t.x2), clampY(t.y2), t);
                return;
            }
            boolean hasFrom = t.x1 >= 0 && t.y1 >= 0;
            float ax = hasFrom ? clampX(t.x1) : clampX(t.x2);
            float ay = hasFrom ? clampY(t.y1) : clampY(t.y2);
            float bx = clampX(t.x2), by = clampY(t.y2);
            long initDur = HOLD_INIT_MS;
            try {
                Path p = new Path();
                p.moveTo(ax, ay);
                p.lineTo(bx, by);
                GestureDescription.StrokeDescription st =
                        new GestureDescription.StrokeDescription(p, 0, initDur, true);
                // 已有其它手指按住时必须重建整条手势：旧手指按当前位置重新按下（摇杆从圆心重新推出去），再附带这根新手指
                long rebuildDur = holds.isEmpty() ? initDur : HOLD_REBUILD_MS;
                Rebuild rb = buildRebuild(rebuildDur, st);
                boolean acc = rb != null && dispatchAsync(rb.gesture, "hold:" + id);
                if (acc) {
                    applyRebuild(rb, rebuildDur);
                    Hold h = new Hold();
                    h.stroke = st;
                    h.x = bx;
                    h.y = by;
                    h.anchorX = ax;
                    h.anchorY = ay;
                    h.recenter = hasFrom;
                    h.startedAt = SystemClock.elapsedRealtime();
                    h.dueAt = h.startedAt + Math.max(25L, initDur - HOLD_MARGIN_MS);
                    holds.put(id, h);
                    t.accepted = true;
                    t.ok = true;
                } else {
                    holds.clear();
                    t.ok = false;
                    lastReason = "rejected";
                }
            } catch (Throwable e) {
                lastReason = "hold:" + e.getMessage();
                Log.w(TAG, "hold start failed", e);
                t.ok = false;
            }
            return;
        }
        if (t.type == TASK_HOLD_MOVE) {
            String id = t.id == null || t.id.isEmpty() ? "stick" : t.id;
            if (!holds.containsKey(id)) {
                t.accepted = true;
                t.ok = true;
                return;
            }
            doHoldMove(id, clampX(t.x2), clampY(t.y2), t);
            return;
        }
        if (t.type == TASK_HOLD_END) {
            String id = t.id == null || t.id.isEmpty() ? "stick" : t.id;
            Hold h = holds.get(id);
            if (h == null) {
                t.accepted = true;
                t.ok = true;
                return;
            }
            try {
                long elapsed = SystemClock.elapsedRealtime() - h.startedAt;
                long relDur = Math.max(20L, Math.min(90L, HOLD_MIN_DOWN_MS - elapsed + 15L));
                Path p = new Path();
                p.moveTo(h.x, h.y);
                p.lineTo(h.x, h.y);
                GestureDescription.StrokeDescription st = h.stroke.continueStroke(p, 0, relDur, false);
                if (holds.size() > 1) {
                    // 还有其他手指按住：续接其他手指（合法续接，不会打断），这根手指用 willContinue=false 抬起
                    long total = Math.max(relDur + 20L, 80L);
                    GestureDescription.Builder b = new GestureDescription.Builder();
                    List<Hold> updated = new ArrayList<>();
                    List<GestureDescription.StrokeDescription> next = new ArrayList<>();
                    appendContinuations(b, total, id, updated, next);
                    b.addStroke(st);
                    boolean acc = dispatchAsync(b.build(), "release:" + id);
                    if (acc) {
                        applyContinuations(updated, next, total);
                        holds.remove(id);
                        // 等这根手指真正抬起（从系统的按住列表移除）后再发下一个手势
                        busyUntil = SystemClock.elapsedRealtime() + relDur + END_PROTECT_MS;
                        t.accepted = true;
                        t.ok = true;
                    } else {
                        holds.clear();
                        t.ok = false;
                        lastReason = "rejected";
                    }
                } else {
                    // 最后一根手指：单独下发结束手势并等待完成
                    GestureDescription g = new GestureDescription.Builder().addStroke(st).build();
                    Res r = dispatchSync(g, relDur + 2000L);
                    holds.remove(id);
                    t.accepted = true;
                    t.ok = r.ok || r.cancelled || r.accepted;
                    if (t.ok) lastReason = "";
                }
            } catch (Throwable e) {
                holds.remove(id);
                lastReason = "release:" + e.getMessage();
                Log.w(TAG, "release failed", e);
                t.ok = false;
            }
        }
    }

    private void doHoldMove(String id, float bx, float by, Task t) {
        Hold h = holds.get(id);
        if (h == null) {
            t.accepted = true;
            t.ok = true;
            return;
        }
        try {
            if (Math.abs(bx - h.x) < 1f && Math.abs(by - h.y) < 1f) {
                t.accepted = true;
                t.ok = true;
                return;
            }
            long moveDur = HOLD_MOVE_MS;
            Path p = new Path();
            p.moveTo(h.x, h.y);
            p.lineTo(bx, by);
            GestureDescription.StrokeDescription st = h.stroke.continueStroke(p, 0, moveDur, true);
            long total = moveDur;
            GestureDescription.Builder b = new GestureDescription.Builder();
            List<Hold> updated = new ArrayList<>();
            List<GestureDescription.StrokeDescription> next = new ArrayList<>();
            appendContinuations(b, total, id, updated, next);
            b.addStroke(st);
            boolean acc = dispatchAsync(b.build(), "holdmove:" + id);
            if (acc) {
                applyContinuations(updated, next, total);
                h.stroke = st;
                h.x = bx;
                h.y = by;
                h.dueAt = SystemClock.elapsedRealtime() + Math.max(25L, total - HOLD_MARGIN_MS);
                t.accepted = true;
                t.ok = true;
            } else {
                t.ok = false;
                lastReason = "rejected";
            }
        } catch (Throwable e) {
            lastReason = "holdmove:" + e.getMessage();
            Log.w(TAG, "hold move failed", e);
            t.ok = false;
        }
    }

    /** 下发包含 willContinue 笔画的手势：不等 onCompleted（不会回调），只等 dispatchGesture 的同步返回值 */
    private boolean dispatchAsync(final GestureDescription g, final String tag) {
        // 系统偶发拒绝（上一个手势尚未切换完成等）：短暂等待后重试最多 2 次，避免一次失败就把所有按住的手指清掉
        for (int attempt = 0; attempt < 3; attempt++) {
            final boolean[] res = new boolean[1];
            final CountDownLatch latch = new CountDownLatch(1);
            Runnable send = new Runnable() {
                @Override public void run() {
                    try {
                        res[0] = dispatchGesture(g, new GestureResultCallback() {
                            @Override public void onCompleted(GestureDescription gestureDescription) { }
                            @Override public void onCancelled(GestureDescription gestureDescription) { }
                        }, mainHandler);
                    } catch (Throwable t) {
                        lastReason = "dispatch:" + t.getMessage();
                        Log.w(TAG, tag + " dispatchGesture threw", t);
                        res[0] = false;
                    } finally {
                        latch.countDown();
                    }
                }
            };
            if (Looper.myLooper() == Looper.getMainLooper()) send.run();
            else mainHandler.post(send);
            try {
                latch.await(1500L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (res[0]) return true;
            if (attempt < 2) {
                try { Thread.sleep(6L); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
            }
        }
        return false;
    }

    /** 下发单次手势（无 willContinue）并等待完成/取消 */
    private Res dispatchSync(final GestureDescription g, long timeoutMs) {
        final Res r = new Res();
        final CountDownLatch done = new CountDownLatch(1);
        Runnable send = new Runnable() {
            @Override public void run() {
                try {
                    boolean acc = dispatchGesture(g, new GestureResultCallback() {
                        @Override public void onCompleted(GestureDescription gestureDescription) {
                            r.ok = true;
                            done.countDown();
                        }

                        @Override public void onCancelled(GestureDescription gestureDescription) {
                            r.cancelled = true;
                            done.countDown();
                        }
                    }, mainHandler);
                    r.accepted = acc;
                } catch (Throwable t) {
                    lastReason = "dispatch:" + t.getMessage();
                    Log.w(TAG, "dispatchGesture threw", t);
                }
                if (!r.accepted) done.countDown();
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) send.run();
        else mainHandler.post(send);
        try {
            done.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // 系统已接受下发但回调超时：手势实际已注入，按成功处理，避免电脑端误报「输入未生效」
        if (!r.ok && !r.cancelled && r.accepted) r.ok = true;
        return r;
    }

    // ------------------------------------------------------------ 全局按键 / 文本

    public boolean global(int action) {
        return performGlobalAction(action);
    }

    public boolean inputText(String text) {
        try {
            AccessibilityNodeInfo focus = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (focus == null) {
                AccessibilityNodeInfo root = getRootInActiveWindow();
                if (root != null) focus = findEditable(root);
            }
            if (focus != null) {
                Bundle args = new Bundle();
                args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
                if (focus.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    lastReason = "";
                    return true;
                }
                // 部分输入框不支持直接 SET_TEXT：写入剪贴板后尝试粘贴
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    try {
                        cm.setPrimaryClip(ClipData.newPlainText("firefly", text));
                        if (focus.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                            lastReason = "";
                            return true;
                        }
                    } catch (Throwable ignored) { }
                }
                lastReason = "text_failed";
                return false;
            }
            // 当前界面没有可编辑的文字框：先把文字放到手机剪贴板，并告知电脑端需要先点中输入框
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("firefly", text));
            } catch (Throwable ignored) { }
            lastReason = "no_focus";
        } catch (Throwable t) {
            lastReason = "text:" + t.getMessage();
        }
        return false;
    }

    private AccessibilityNodeInfo findEditable(AccessibilityNodeInfo node) {
        if (node == null) return null;
        if (node.isEditable() && node.isVisibleToUser()) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo c = node.getChild(i);
            if (c == null) continue;
            AccessibilityNodeInfo r = findEditable(c);
            if (r != null) return r;
        }
        return null;
    }
}
