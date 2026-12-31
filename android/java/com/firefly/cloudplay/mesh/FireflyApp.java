package com.firefly.cloudplay.mesh;

import android.app.Application;
import android.os.Build;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 启动崩溃留痕：未捕获异常时把机型 / 系统版本 / 堆栈写到
 * Android/data/com.firefly.cloudplay.mesh/files/last_crash.txt，方便在无法连接电脑的机型上排查「打开即闪退」。
 * 写日志全过程吞掉异常，绝不影响系统默认崩溃处理。
 */
public class FireflyApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        try {
            final Thread.UncaughtExceptionHandler def = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
                @Override
                public void uncaughtException(Thread t, Throwable e) {
                    try { saveCrash(t, e); } catch (Throwable ignored) { }
                    if (def != null) def.uncaughtException(t, e);
                }
            });
        } catch (Throwable ignored) { }
    }

    private void saveCrash(Thread t, Throwable e) throws Exception {
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        pw.println(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
        pw.println("device=" + Build.MANUFACTURER + " " + Build.MODEL
                + " android=" + Build.VERSION.RELEASE + " sdk=" + Build.VERSION.SDK_INT
                + " thread=" + (t == null ? "" : t.getName()));
        if (e != null) e.printStackTrace(pw);
        pw.flush();
        File dir = null;
        try { dir = getExternalFilesDir(null); } catch (Throwable ignored) { }
        if (dir == null) dir = getFilesDir();
        File f = new File(dir, "last_crash.txt");
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(f, false);
            fos.write(sw.toString().getBytes("UTF-8"));
            fos.flush();
        } finally {
            if (fos != null) { try { fos.close(); } catch (Throwable ignored) { } }
        }
    }
}
