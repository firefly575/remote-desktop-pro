package com.firefly.cloudplay.mesh;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.webkit.MimeTypeMap;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;

/**
 * 接收电脑端拖到控制页的文件：从连接输入流边读边写入手机「下载」目录。
 *  - Android 10+：MediaStore.Downloads（不需要存储权限，文件出现在「文件管理 → 下载」/「下载」应用里）。
 *  - Android 9 及以下：有存储权限写公共下载目录，否则写应用专属下载目录。
 * 不把文件读进内存，支持大文件；传输中断会删除半成品并返回错误。
 */
public final class FileReceiver {
    private static final int BUF = 64 * 1024;

    private FileReceiver() {}

    public static JSONObject save(Context ctx, InputStream in, long length, String rawName) throws Exception {
        String name = sanitize(rawName);
        if (Build.VERSION.SDK_INT >= 29) {
            return Api29.saveMediaStore(ctx, in, length, name);
        }
        return saveLegacy(ctx, in, length, name);
    }

    private static JSONObject saveLegacy(Context ctx, InputStream in, long length, String name) throws Exception {
        boolean canPublic = ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
        File dir;
        String dirLabel;
        if (canPublic) {
            dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            dirLabel = "「下载」目录";
        } else {
            dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            if (dir == null) dir = new File(ctx.getFilesDir(), "downloads");
            dirLabel = "应用下载目录";
        }
        if (dir != null && !dir.exists()) dir.mkdirs();
        File f = uniqueFile(dir, name);
        long copied;
        FileOutputStream fos = new FileOutputStream(f);
        try {
            copied = copy(in, fos, length);
        } finally {
            try { fos.close(); } catch (Throwable ignored) { }
        }
        if (length >= 0 && copied != length) {
            try { f.delete(); } catch (Throwable ignored) { }
            throw new IOException("文件传输中断（已接收 " + copied + "/" + length + " 字节）");
        }
        if (canPublic) {
            try { MediaScannerConnection.scanFile(ctx, new String[]{f.getAbsolutePath()}, null, null); } catch (Throwable ignored) { }
        }
        JSONObject o = new JSONObject();
        o.put("name", f.getName());
        o.put("size", copied);
        o.put("path", f.getAbsolutePath());
        o.put("dir", dirLabel);
        return o;
    }

    /** 同目录下重名文件自动加 (1)(2)…，不覆盖已有文件 */
    private static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        String base = name, ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) { base = name.substring(0, dot); ext = name.substring(dot); }
        for (int i = 1; i < 1000; i++) {
            File c = new File(dir, base + " (" + i + ")" + ext);
            if (!c.exists()) return c;
        }
        return new File(dir, base + "_" + System.currentTimeMillis() + ext);
    }

    private static long copy(InputStream in, OutputStream out, long length) throws IOException {
        byte[] buf = new byte[BUF];
        long copied = 0;
        long remaining = length;
        while (remaining != 0) {
            int want = (remaining < 0) ? buf.length : (int) Math.min(buf.length, remaining);
            int n = in.read(buf, 0, want);
            if (n < 0) break;
            if (n == 0) continue;
            out.write(buf, 0, n);
            copied += n;
            if (remaining > 0) remaining -= n;
        }
        out.flush();
        return copied;
    }

    static String sanitize(String raw) {
        String s = raw == null ? "" : raw;
        s = s.replace('\\', '/');
        int slash = s.lastIndexOf('/');
        if (slash >= 0) s = s.substring(slash + 1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 32 || c == 127) continue;
            if ("/:*?\"<>|".indexOf(c) >= 0) sb.append('_');
            else sb.append(c);
        }
        String out = sb.toString().trim();
        while (out.startsWith(".")) out = out.substring(1);
        out = out.trim();
        if (out.isEmpty()) out = "file";
        if (out.length() > 120) {
            String ext = "";
            int dot = out.lastIndexOf('.');
            if (dot > 0 && out.length() - dot <= 16) ext = out.substring(dot);
            out = out.substring(0, 120 - ext.length()) + ext;
        }
        return out;
    }

    private static String mimeOf(String name) {
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && dot < name.length() - 1) {
            String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
            try {
                String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                if (m != null && !m.isEmpty()) return m;
            } catch (Throwable ignored) { }
        }
        return "application/octet-stream";
    }

    /** Android 10+ 的 MediaStore.Downloads 实现单独放一层，避免旧系统加载类时解析到高版本 API */
    private static final class Api29 {
        /** 重名时 MediaStore 会自动改成「name (1).ext」，这里读回真正保存的文件名 */
        static String queryDisplayName(ContentResolver cr, Uri uri, String fallback) {
            android.database.Cursor c = null;
            try {
                c = cr.query(uri, new String[]{MediaStore.Downloads.DISPLAY_NAME}, null, null, null);
                if (c != null && c.moveToFirst()) {
                    String n = c.getString(0);
                    if (n != null && !n.isEmpty()) return n;
                }
            } catch (Throwable ignored) {
            } finally {
                if (c != null) { try { c.close(); } catch (Throwable ignored) { } }
            }
            return fallback;
        }

        static JSONObject saveMediaStore(Context ctx, InputStream in, long length, String name) throws Exception {
            ContentResolver cr = ctx.getContentResolver();
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
            cv.put(MediaStore.Downloads.MIME_TYPE, mimeOf(name));
            cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            cv.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) throw new IOException("无法在手机「下载」目录创建文件");
            try {
                long copied;
                OutputStream os = cr.openOutputStream(uri);
                if (os == null) throw new IOException("无法写入手机「下载」目录");
                try {
                    copied = copy(in, os, length);
                } finally {
                    try { os.close(); } catch (Throwable ignored) { }
                }
                if (length >= 0 && copied != length) {
                    throw new IOException("文件传输中断（已接收 " + copied + "/" + length + " 字节）");
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.Downloads.IS_PENDING, 0);
                cr.update(uri, done, null, null);
                String actual = queryDisplayName(cr, uri, name);
                JSONObject o = new JSONObject();
                o.put("name", actual);
                o.put("size", copied);
                o.put("path", Environment.DIRECTORY_DOWNLOADS + "/" + actual);
                o.put("dir", "「下载」目录");
                return o;
            } catch (Throwable t) {
                try { cr.delete(uri, null, null); } catch (Throwable ignored) { }
                if (t instanceof Exception) throw (Exception) t;
                throw new IOException("保存失败");
            }
        }
    }
}
