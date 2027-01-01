package com.firefly.cloudplay.mesh;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.net.DhcpInfo;
import android.net.wifi.WifiManager;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Phone-side agent: makes this Android device a controllable / playable endpoint.
 *
 *  - HTTP server on :18770 (reachable over LAN, Tailscale, or `adb forward` for USB/ADB mode)
 *  - registers itself + auto-scanned games with the Firefly coordinator every 10s
 *  - serves screen frames (MediaProjection), accepts input (AccessibilityService),
 *    launches games and serves the built-in touch controller page.
 */
public final class RemoteAgent {
    public static final int PORT = 18770;
    public static final int BEACON_PORT = 18771;
    public static final String PREFS = "cloudplay_remote";

    private static RemoteAgent instance;

    private final Context app;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private ServerSocket server;
    private volatile List<JSONObject> gamesCache = new ArrayList<>();
    private volatile long gamesAt = 0;
    private volatile boolean registerOk = false;
    private volatile String lastRegisterError = "";
    // ---- 手机端 Hub（远程游戏 / 远程控制）：局域网设备发现缓存 ----
    private final ConcurrentHashMap<String, JSONObject> hubBeacons = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, JSONObject> hubScanPeers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, JSONObject> hubPeers = new ConcurrentHashMap<>();
    // 电脑端信标携带的 Tailscale 全部节点 IP（手机无法直接执行 tailscale status，借助同一网络内电脑的 Tailscale 节点列表继续探测）
    private final ConcurrentHashMap<String, Long> hubTailscaleCandidates = new ConcurrentHashMap<>();
    private WifiManager.MulticastLock hubMulticastLock;
    private volatile long hubRefreshingAt = 0;
    private volatile boolean hubLanScanning = false;
    private volatile long hubLanScanAt = 0;
    private static final long HUB_LAN_SCAN_INTERVAL_MS = 15000;
    private static final long HUB_LAN_SCAN_TTL_MS = 45000;
    private static final int HUB_LAN_SCAN_CONCURRENCY = 64;
    private static final int HUB_LAN_PROBE_TIMEOUT_MS = 550;

    // ---- 公网查找服务（与 PC 端 remote.publicServer 同一套协议）----
    private static final String PREF_PUBLIC_SERVER = "public_server";
    private static final long HUB_PUBLIC_POLL_MS = 5000;
    private final ConcurrentHashMap<String, JSONObject> hubPublicPeers = new ConcurrentHashMap<>();
    // 手机端刚尝试连接但不可达的设备：短时间内不再显示“在线”，避免卡片继续亮着却点不进去
    private final ConcurrentHashMap<String, Long> hubUnreachableUntil = new ConcurrentHashMap<>();
    private volatile Socket hubPublicControlSock = null;
    private volatile boolean hubPublicControlReady = false;
    private volatile String hubPublicControlHost = "";
    private volatile int hubPublicControlPort = 0;
    private volatile int hubPublicTunnelPort = 19001;
    private volatile String hubPublicConfiguredRaw = "";
    private volatile String hubPublicLastError = "";
    private volatile long hubPublicLastOkAt = 0;
    private volatile boolean hubPublicPolling = false;
    private volatile boolean hubPublicReady = false;
    private volatile int hubPublicSelfHttpPort = 0;
    private volatile int hubPublicSelfHttpsPort = 0;

    // ---- 多控制端：同一部手机可同时被多个控制端（电脑 / iPad / 其它手机）控制 ----
    private static final long CONTROLLER_TIMEOUT_MS = 12000;
    private static final String HUB_SAVED_KEY = "hub_saved_devices";
    private final ConcurrentHashMap<String, Controller> controllers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Controller> kickedControllers = new ConcurrentHashMap<>();

    private static final class Controller {
        String id, label, kind, mode, ip, ua;
        long since, lastSeen;

        JSONObject toJson(long now) throws Exception {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("label", label);
            o.put("kind", kind);
            o.put("mode", mode);
            o.put("ip", ip);
            o.put("since", since);
            o.put("last_seen", lastSeen);
            o.put("online", now - lastSeen <= CONTROLLER_TIMEOUT_MS);
            return o;
        }
    }

    private RemoteAgent(Context ctx) {
        this.app = ctx.getApplicationContext();
    }

    public static synchronized RemoteAgent get(Context ctx) {
        if (instance == null) instance = new RemoteAgent(ctx);
        return instance;
    }

    public boolean isRunning() { return running.get(); }
    public boolean registerOk() { return registerOk; }

    public String token() {
        SharedPreferences sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String t = sp.getString("token", "1");
        return (t == null || t.trim().isEmpty()) ? "1" : t.trim();
    }

    public String deviceId() {
        SharedPreferences sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String id = sp.getString("device_id", "");
        if (id == null || id.isEmpty()) {
            String aid = "";
            try {
                aid = Settings.Secure.getString(app.getContentResolver(), Settings.Secure.ANDROID_ID);
            } catch (Throwable ignored) { }
            String tail = (aid == null || aid.isEmpty()) ? Long.toHexString(System.currentTimeMillis())
                    : aid.substring(0, Math.min(12, aid.length()));
            id = "android-" + tail;
            sp.edit().putString("device_id", id).apply();
        }
        return id;
    }

    /** 当前 App WebView 连接的目标（主机地址或本机控制台）。 */
    public String serverUrl() {
        SharedPreferences sp = app.getSharedPreferences("firefly", Context.MODE_PRIVATE);
        String u = sp.getString("server_url", "");
        return u == null ? "" : u.trim();
    }

    public String deviceName() {
        String m = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
        String model = Build.MODEL == null ? "Android" : Build.MODEL.trim();
        if (m.isEmpty() || model.toLowerCase(Locale.ROOT).startsWith(m.toLowerCase(Locale.ROOT))) return model;
        return m + " " + model;
    }

    public void start() {
        if (!running.compareAndSet(false, true)) return;
        // Wi-Fi 省电模式会丢弃 UDP 广播信标，持有 MulticastLock 才能在部分手机上稳定收到电脑/其它手机的信标
        try {
            if (hubMulticastLock == null) {
                WifiManager wm = (WifiManager) app.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    hubMulticastLock = wm.createMulticastLock("firefly-hub-discovery");
                    hubMulticastLock.setReferenceCounted(false);
                    hubMulticastLock.acquire();
                }
            }
        } catch (Throwable ignored) { }
        Thread accept = new Thread(this::acceptLoop, "ff-agent-http");
        accept.setDaemon(true);
        accept.start();
        Thread beacon = new Thread(this::beaconLoop, "cp-agent-beacon");
        beacon.setDaemon(true);
        beacon.start();
        Thread hubBeacon = new Thread(this::hubBeaconLoop, "ff-agent-hub-beacon");
        hubBeacon.setDaemon(true);
        hubBeacon.start();
        Thread hubRefresh = new Thread(this::hubRefreshLoop, "ff-agent-hub-refresh");
        hubRefresh.setDaemon(true);
        hubRefresh.start();
        Thread hubLanScan = new Thread(this::hubLanScanLoop, "ff-agent-hub-lanscan");
        hubLanScan.setDaemon(true);
        hubLanScan.start();
        Thread hubPublic = new Thread(this::hubPublicLoop, "ff-agent-hub-public");
        hubPublic.setDaemon(true);
        hubPublic.start();
    }

    public void stop() {
        running.set(false);
        try { if (server != null) server.close(); } catch (Throwable ignored) { }
        server = null;
        try { if (hubMulticastLock != null && hubMulticastLock.isHeld()) hubMulticastLock.release(); } catch (Throwable ignored) { }
        hubMulticastLock = null;
        hubPublicCloseTunnel();
    }

    // ------------------------------------------------------------ HTTP server

    private void acceptLoop() {
        while (running.get()) {
            try {
                if (server == null) {
                    server = new ServerSocket(PORT);
                    server.setReuseAddress(true);
                }
                final Socket s = server.accept();
                pool.execute(() -> handleSocket(s));
            } catch (Throwable t) {
                if (!running.get()) break;
                try { Thread.sleep(400); } catch (InterruptedException e) { break; }
            }
        }
    }

    private static final class Req {
        String method = "GET";
        String version = "HTTP/1.1";
        String path = "/";
        String remote = "";
        final Map<String, String> query = new HashMap<>();
        final Map<String, String> headers = new HashMap<>();
        byte[] body = new byte[0];
        /** /api/upload：请求体是原始文件流（不读入内存），由路由从连接流式写入手机存储 */
        long uploadLen = -1;
    }

    /** 当前连接是否保持长连接（HTTP keep-alive）：控制页每帧 /screen.jpg 复用同一条 TCP 连接，省去每帧握手。 */
    private static final ThreadLocal<Boolean> KEEP_ALIVE = new ThreadLocal<>();
    /** 当前处理线程正在服务的连接（音频长连接结束时需要主动关掉） */
    private static final ThreadLocal<Socket> CUR_SOCKET = new ThreadLocal<>();

    private static boolean wantsKeepAlive(Req req) {
        String conn = req.headers.get("connection");
        conn = conn == null ? "" : conn.toLowerCase(Locale.ROOT);
        if (conn.contains("close")) return false;
        if (conn.contains("keep-alive")) return true;
        return !"HTTP/1.0".equalsIgnoreCase(req.version);
    }

    private void handleSocket(Socket sock) {
        CUR_SOCKET.set(sock);
        try {
            sock.setSoTimeout(15000);
            InputStream in = sock.getInputStream();
            OutputStream out = sock.getOutputStream();
            while (running.get()) {
                Req req = readRequest(in);
                if (req == null) break;
                try {
                    if (sock.getInetAddress() != null) req.remote = sock.getInetAddress().getHostAddress();
                } catch (Throwable ignored) { }
                boolean keep = wantsKeepAlive(req);
                KEEP_ALIVE.set(keep);
                route(req, out);
                out.flush();
                if (!keep) break;
            }
        } catch (Throwable ignored) {
        } finally {
            KEEP_ALIVE.remove();
            CUR_SOCKET.remove();
            try { sock.close(); } catch (Throwable ignored) { }
        }
    }

    private Req readRequest(InputStream in) throws Exception {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int b, state = 0;
        while ((b = in.read()) != -1) {
            head.write(b);
            if (b == '\r') {
                state = (state == 0 || state == 2) ? state + 1 : 1;
            } else if (b == '\n') {
                if (state == 1 || state == 3) {
                    // blank line -> end of headers
                    if (head.size() >= 4) {
                        byte[] hb = head.toByteArray();
                        if (hb[hb.length - 4] == '\r' && hb[hb.length - 3] == '\n'
                                && hb[hb.length - 2] == '\r' && hb[hb.length - 1] == '\n') break;
                    }
                }
                state = 0;
            } else {
                state = 0;
            }
            if (head.size() > 64 * 1024) return null;
        }
        if (head.size() == 0) return null;
        String text = new String(head.toByteArray(), StandardCharsets.ISO_8859_1);
        String[] lines = text.split("\r\n");
        if (lines.length == 0) return null;
        Req req = new Req();
        String[] first = lines[0].split(" ");
        if (first.length >= 2) {
            req.method = first[0].toUpperCase(Locale.ROOT);
            if (first.length >= 3 && first[2] != null && first[2].startsWith("HTTP/")) req.version = first[2];
            String target = first[1];
            int q = target.indexOf('?');
            if (q >= 0) {
                req.path = target.substring(0, q);
                parseQuery(target.substring(q + 1), req.query);
            } else {
                req.path = target;
            }
        }
        long contentLength = 0;
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            if (c <= 0) continue;
            String k = lines[i].substring(0, c).trim().toLowerCase(Locale.ROOT);
            String v = lines[i].substring(c + 1).trim();
            req.headers.put(k, v);
            if (k.equals("content-length")) {
                try { contentLength = Long.parseLong(v); } catch (Throwable ignored) { }
            }
        }
        if (contentLength > 0) {
            if ("POST".equals(req.method) && "/api/upload".equals(req.path)) {
                // 文件上传：不读入内存，交给路由边读边写入手机「下载」目录（支持任意大小文件）
                req.uploadLen = contentLength;
            } else {
                if (contentLength > 2 * 1024 * 1024) contentLength = 2 * 1024 * 1024;
                int len = (int) contentLength;
                byte[] body = new byte[len];
                int off = 0;
                while (off < len) {
                    int n = in.read(body, off, len - off);
                    if (n < 0) break;
                    off += n;
                }
                req.body = body;
            }
        }
        return req;
    }

    private static void parseQuery(String q, Map<String, String> out) {
        try {
            for (String pair : q.split("&")) {
                if (pair.isEmpty()) continue;
                int e = pair.indexOf('=');
                if (e < 0) out.put(URLDecoder.decode(pair, "UTF-8"), "");
                else out.put(URLDecoder.decode(pair.substring(0, e), "UTF-8"),
                        URLDecoder.decode(pair.substring(e + 1), "UTF-8"));
            }
        } catch (Throwable ignored) { }
    }

    private boolean authorized(Req req) {
        String got = req.query.get("token");
        if (got == null) got = req.headers.get("x-remote-token");
        if (got == null) got = "";
        return got.trim().equals(token());
    }

    private boolean authorizedBody(Req req, JSONObject body) {
        if (authorized(req)) return true;
        if (body != null) {
            String t = body.optString("token", "");
            return t != null && t.trim().equals(token());
        }
        return false;
    }

    /** 控制端页面每个标签页有独立 cid；旧版控制页没有 cid，则按「IP + UA」退化识别。 */
    private String rawControllerId(Req req) {
        String cid = req.query.get("cid");
        if (cid == null || cid.trim().isEmpty()) cid = req.headers.get("x-controller-id");
        if (cid == null) return "";
        cid = cid.trim();
        if (cid.length() > 64) cid = cid.substring(0, 64);
        return cid;
    }

    private String controllerKey(Req req, boolean fallbackIp) {
        String cid = rawControllerId(req);
        if (!cid.isEmpty()) return cid;
        if (!fallbackIp) return "";
        String ua = req.headers.get("user-agent");
        if (ua == null) ua = "";
        return "ip-" + req.remote + "-" + Integer.toHexString(ua.hashCode());
    }

    private boolean isKicked(String key) {
        return key != null && !key.isEmpty() && kickedControllers.containsKey(key);
    }

    private void pruneControllers(long now) {
        for (Map.Entry<String, Controller> e : controllers.entrySet()) {
            if (now - e.getValue().lastSeen > CONTROLLER_TIMEOUT_MS) controllers.remove(e.getKey(), e.getValue());
        }
    }

    private static String[] detectControllerClient(String uaRaw) {
        String ua = uaRaw == null ? "" : uaRaw.toLowerCase(Locale.ROOT);
        if (ua.contains("ipad") || (ua.contains("macintosh") && ua.contains("mobile"))) {
            return new String[]{"tablet", "iPad 控制端"};
        }
        if (ua.contains("iphone")) return new String[]{"phone", "iPhone 控制端"};
        if (ua.contains("android")) {
            if (!ua.contains("mobile")) return new String[]{"tablet", "Android 平板控制端"};
            return new String[]{"phone", "Android 手机控制端"};
        }
        if (ua.contains("windows")) return new String[]{"pc", "Windows 电脑控制端"};
        if (ua.contains("macintosh") || ua.contains("mac os x")) return new String[]{"pc", "Mac 电脑控制端"};
        if (ua.contains("linux")) return new String[]{"pc", "Linux 电脑控制端"};
        return new String[]{"unknown", "控制端"};
    }

    private void touchController(Req req, String key) {
        if (key == null || key.isEmpty() || isKicked(key)) return;
        long now = System.currentTimeMillis();
        Controller c = controllers.get(key);
        if (c == null) {
            String[] d = detectControllerClient(req.headers.get("user-agent"));
            Controller n = new Controller();
            n.id = key;
            n.kind = d[0];
            n.label = d[1];
            String custom = req.query.get("cname");
            if (custom != null) {
                custom = custom.trim();
                if (!custom.isEmpty()) n.label = custom.length() > 40 ? custom.substring(0, 40) : custom;
            }
            String mode = req.query.get("mode");
            n.mode = (mode == null || mode.trim().isEmpty()) ? "accessibility" : mode.trim();
            n.ip = req.remote == null ? "" : req.remote;
            String ua = req.headers.get("user-agent");
            n.ua = ua == null ? "" : (ua.length() > 180 ? ua.substring(0, 180) : ua);
            n.since = now;
            n.lastSeen = now;
            c = controllers.putIfAbsent(key, n);
            if (c == null) c = n;
        }
        c.lastSeen = now;
        pruneControllers(now);
    }

    public int activeControllerCount() {
        pruneControllers(System.currentTimeMillis());
        return controllers.size();
    }

    private JSONArray controllersJson() {
        long now = System.currentTimeMillis();
        pruneControllers(now);
        List<Controller> list = new ArrayList<>(controllers.values());
        Collections.sort(list, new Comparator<Controller>() {
            @Override public int compare(Controller a, Controller b) {
                return Long.compare(a.since, b.since);
            }
        });
        JSONArray arr = new JSONArray();
        for (Controller c : list) {
            try { arr.put(c.toJson(now)); } catch (Throwable ignored) { }
        }
        return arr;
    }

    private JSONArray kickedJson() {
        JSONArray arr = new JSONArray();
        for (Controller c : kickedControllers.values()) {
            try {
                JSONObject o = c.toJson(System.currentTimeMillis());
                o.put("online", false);
                arr.put(o);
            } catch (Throwable ignored) { }
        }
        return arr;
    }

    private void kickController(String id) {
        if (id == null || id.isEmpty() || "*".equals(id)) {
            kickedControllers.clear();
            return;
        }
        Controller c = controllers.remove(id);
        if (c == null) {
            c = new Controller();
            c.id = id;
            c.label = "控制端";
            c.kind = "unknown";
            c.mode = "";
            c.ip = "";
            c.ua = "";
            c.since = System.currentTimeMillis();
        }
        c.lastSeen = System.currentTimeMillis();
        kickedControllers.put(id, c);
    }

    private static JSONObject parseBodyObject(Req req) {
        try {
            if (req.body == null || req.body.length == 0) return new JSONObject();
            return new JSONObject(new String(req.body, StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return null;
        }
    }

    private void respond(OutputStream out, int status, String contentType, byte[] body) throws Exception {
        String reason = status == 200 ? "OK" : status == 204 ? "No Content" : status == 400 ? "Bad Request"
                : status == 403 ? "Forbidden" : status == 404 ? "Not Found" : status == 411 ? "Length Required"
                : status == 500 ? "Internal Server Error" : status == 503 ? "Service Unavailable" : "Error";
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n");
        sb.append("Content-Type: ").append(contentType).append("\r\n");
        sb.append("Content-Length: ").append(body == null ? 0 : body.length).append("\r\n");
        sb.append("Access-Control-Allow-Origin: *\r\n");
        sb.append("Access-Control-Allow-Headers: Content-Type, X-Remote-Token, X-Controller-Id\r\n");
        sb.append("Cache-Control: no-store\r\n");
        sb.append("Connection: ").append(Boolean.TRUE.equals(KEEP_ALIVE.get()) ? "keep-alive" : "close").append("\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (body != null && body.length > 0) out.write(body);
    }

    private void json(OutputStream out, int status, JSONObject obj) throws Exception {
        respond(out, status, "application/json; charset=utf-8", obj.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void route(Req req, OutputStream out) throws Exception {
        if ("OPTIONS".equals(req.method)) {
            respond(out, 204, "text/plain", null);
            return;
        }
        String p = req.path == null ? "/" : req.path;
        if (p.isEmpty()) p = "/";
        while (p.length() > 1 && p.endsWith("/")) p = p.substring(0, p.length() - 1);
        if (p.equals("/api/ping")) {
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("name", deviceName());
            o.put("kind", "android");
            o.put("version", "1.0.0");
            o.put("accessibility", CloudPlayAccessibilityService.isConnected());
            o.put("screen", ScreenCapture.isReady());
            o.put("audio_supported", AudioCapture.supported());
            o.put("audio", AudioCapture.supported() && AudioCapture.hasPermission(app));
            // 屏幕尺寸诊断：real=物理屏幕真实像素（含系统栏），cap=回传给控制端的画面像素
            o.put("real_width", ScreenCapture.realWidth());
            o.put("real_height", ScreenCapture.realHeight());
            o.put("cap_width", ScreenCapture.captureWidth());
            o.put("cap_height", ScreenCapture.captureHeight());
            o.put("port", PORT);
            o.put("controllers", activeControllerCount());
            o.put("multi_controller", true);
            json(out, 200, o);
            return;
        }
        if (p.equals("/api/verify")) {
            JSONObject o = new JSONObject();
            o.put("ok", authorized(req));
            o.put("id", deviceId());
            o.put("multi_controller", true);
            if (!authorized(req)) o.put("error", "令牌错误（默认令牌为 1）");
            json(out, authorized(req) ? 200 : 403, o);
            return;
        }
        if (p.equals("/api/device")) {
            json(out, 200, deviceJson());
            return;
        }
        if (p.equals("/api/controllers") && "GET".equals(req.method)) {
            if (!authorized(req)) {
                JSONObject o = new JSONObject();
                o.put("ok", false);
                o.put("error", "令牌错误（默认令牌为 1）");
                json(out, 403, o);
                return;
            }
            String key = controllerKey(req, false);
            if (isKicked(key)) {
                JSONObject o = new JSONObject();
                o.put("ok", false);
                o.put("kicked", true);
                o.put("error", "已被主机断开连接");
                json(out, 403, o);
                return;
            }
            touchController(req, key);
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("self_id", deviceId());
            o.put("name", deviceName());
            o.put("count", activeControllerCount());
            o.put("controllers", controllersJson());
            o.put("kicked", kickedJson());
            json(out, 200, o);
            return;
        }
        if (p.equals("/api/controllers/kick") && "POST".equals(req.method)) {
            JSONObject in = parseBodyObject(req);
            if (!authorizedBody(req, in)) {
                JSONObject o = new JSONObject();
                o.put("ok", false);
                o.put("error", "令牌错误（默认令牌为 1）");
                json(out, 403, o);
                return;
            }
            String id = in == null ? "" : in.optString("id", "");
            id = id == null ? "" : id.trim();
            kickController(id);
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("count", activeControllerCount());
            o.put("controllers", controllersJson());
            o.put("kicked", kickedJson());
            json(out, 200, o);
            return;
        }
        if (p.equals("/") || p.equals("/hub") || p.equals("/hub.html")) {
            String html = readAsset("hub.html");
            if (html == null) html = "<h3>hub page missing</h3>";
            respond(out, 200, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (p.equals("/console") || p.equals("/console.html")) {
            String html = readAsset("console.html");
            if (html == null) html = "<h3>console page missing</h3>";
            respond(out, 200, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (p.equals("/api/hub/overview") && "GET".equals(req.method)) {
            json(out, 200, hubOverview());
            return;
        }
        if (p.equals("/api/hub/public-server") && "GET".equals(req.method)) {
            json(out, 200, hubPublicStatus());
            return;
        }
        if (p.equals("/api/hub/public-server") && "POST".equals(req.method)) {
            try {
                JSONObject in = new JSONObject(new String(req.body, StandardCharsets.UTF_8));
                json(out, 200, hubPublicSetServer(in.optString("address", "")));
            } catch (Throwable t) {
                JSONObject o = new JSONObject();
                try { o.put("ok", false); o.put("error", "请求格式错误"); } catch (Throwable ignored) { }
                json(out, 400, o);
            }
            return;
        }
        if (p.equals("/api/hub/refresh") && "POST".equals(req.method)) {
            long now = System.currentTimeMillis();
            if (now - hubRefreshingAt > 800) {
                hubRefreshingAt = now;
                pool.execute(() -> {
                    try {
                        // 立即做一次内网主动扫描（不依赖 Tailscale / UDP 广播），再刷新设备缓存
                        hubLanScanOnce(true);
                        refreshHubDevices();
                        hubPublicPollOnce();
                    } catch (Throwable ignored) { }
                });
            }
            JSONObject o = new JSONObject();
            o.put("ok", true);
            json(out, 200, o);
            return;
        }
        if (p.equals("/api/hub/connect") && "POST".equals(req.method)) {
            JSONObject o = new JSONObject();
            try {
                JSONObject in = new JSONObject(new String(req.body, StandardCharsets.UTF_8));
                JSONObject r = hubConnect(in);
                o.put("ok", r.optBoolean("ok", false));
                o.put("url", r.optString("url", ""));
                o.put("embed_url", r.optString("embed_url", ""));
                o.put("message", r.optString("message", ""));
                if (!o.optBoolean("ok", false)) o.put("error", r.optString("error", "连接失败"));
            } catch (Throwable t) {
                o.put("ok", false);
                o.put("error", "请求格式错误");
            }
            json(out, o.optBoolean("ok", false) ? 200 : 400, o);
            return;
        }
        if (p.equals("/api/hub/launch") && "POST".equals(req.method)) {
            JSONObject o = new JSONObject();
            try {
                JSONObject in = new JSONObject(new String(req.body, StandardCharsets.UTF_8));
                JSONObject r = hubLaunch(in);
                o.put("ok", r.optBoolean("ok", false));
                o.put("url", r.optString("url", ""));
                o.put("embed_url", r.optString("embed_url", ""));
                o.put("message", r.optString("message", ""));
                if (!o.optBoolean("ok", false)) o.put("error", r.optString("error", "启动失败"));
            } catch (Throwable t) {
                o.put("ok", false);
                o.put("error", "请求格式错误");
            }
            json(out, o.optBoolean("ok", false) ? 200 : 400, o);
            return;
        }
        if (p.equals("/api/hub/manual") && "POST".equals(req.method)) {
            JSONObject o = new JSONObject();
            try {
                JSONObject in = new JSONObject(new String(req.body, StandardCharsets.UTF_8));
                JSONObject r = hubManual(in);
                o.put("ok", r.optBoolean("ok", false));
                o.put("url", r.optString("url", ""));
                o.put("embed_url", r.optString("embed_url", ""));
                o.put("message", r.optString("message", ""));
                if (!o.optBoolean("ok", false)) o.put("error", r.optString("error", "连接失败"));
            } catch (Throwable t) {
                o.put("ok", false);
                o.put("error", "请求格式错误");
            }
            json(out, o.optBoolean("ok", false) ? 200 : 400, o);
            return;
        }
        if (p.equals("/api/hub/saved/add") && "POST".equals(req.method)) {
            JSONObject o = new JSONObject();
            try {
                JSONObject in = new JSONObject(new String(req.body, StandardCharsets.UTF_8));
                JSONObject r = hubSavedAdd(in);
                o.put("ok", r.optBoolean("ok", false));
                o.put("address", r.optString("address", ""));
                o.put("message", r.optString("message", ""));
                if (r.optJSONObject("device") != null) o.put("device", r.optJSONObject("device"));
                if (!o.optBoolean("ok", false)) o.put("error", r.optString("error", "添加失败"));
            } catch (Throwable t) {
                o.put("ok", false);
                o.put("error", "请求格式错误");
            }
            json(out, o.optBoolean("ok", false) ? 200 : 400, o);
            return;
        }
        if (p.equals("/api/hub/saved/remove") && "POST".equals(req.method)) {
            JSONObject o = new JSONObject();
            try {
                JSONObject in = new JSONObject(new String(req.body, StandardCharsets.UTF_8));
                JSONObject r = hubSavedRemove(in);
                o.put("ok", r.optBoolean("ok", false));
                o.put("message", r.optString("message", ""));
                if (!o.optBoolean("ok", false)) o.put("error", r.optString("error", "移除失败"));
            } catch (Throwable t) {
                o.put("ok", false);
                o.put("error", "请求格式错误");
            }
            json(out, o.optBoolean("ok", false) ? 200 : 400, o);
            return;
        }
        if (p.equals("/api/games")) {
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("games", new JSONArray(gamesJson().toString()));
            json(out, 200, o);
            return;
        }
        if (p.equals("/api/launch") && "POST".equals(req.method)) {
            JSONObject o = new JSONObject();
            try {
                JSONObject in = new JSONObject(new String(req.body, StandardCharsets.UTF_8));
                String token = in.optString("token", req.query.get("token"));
                if (token == null || !token.trim().equals(this.token())) {
                    o.put("ok", false);
                    o.put("error", "令牌错误（默认令牌为 1）");
                    json(out, 403, o);
                    return;
                }
                String id = in.optString("id", "");
                boolean ok = launchGame(id);
                o.put("ok", ok);
                if (!ok) o.put("error", "无法启动应用：" + id);
            } catch (Throwable t) {
                o.put("ok", false);
                o.put("error", "请求格式错误");
            }
            json(out, 200, o);
            return;
        }
        if (p.equals("/controller") || p.equals("/controller.html")) {
            String html = readAsset("controller.html");
            if (html == null) html = "<h3>controller page missing</h3>";
            respond(out, 200, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (p.equals("/mobile") || p.equals("/mobile.html")) {
            // 手机控制手机专用页面：整页直接播放对方手机屏幕 + 触控手势/系统键转发
            String html = readAsset("mobile.html");
            if (html == null) html = "<h3>mobile page missing</h3>";
            respond(out, 200, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (p.equals("/audio.pcm") && "GET".equals(req.method)) {
            if (!authorized(req)) {
                JSONObject o = new JSONObject();
                o.put("error", "令牌错误");
                json(out, 403, o);
                return;
            }
            String key = controllerKey(req, true);
            if (isKicked(key)) {
                JSONObject o = new JSONObject();
                o.put("error", "已被主机断开连接");
                o.put("kicked", true);
                json(out, 403, o);
                return;
            }
            touchController(req, key);
            boolean mute = !"0".equals(req.query.get("mute"));
            streamAudio(out, mute);
            return;
        }
        if (p.equals("/screen.jpg")) {
            if (!authorized(req)) {
                JSONObject o = new JSONObject();
                o.put("error", "令牌错误");
                json(out, 403, o);
                return;
            }
            String key = controllerKey(req, true);
            if (isKicked(key)) {
                JSONObject o = new JSONObject();
                o.put("error", "已被主机断开连接");
                o.put("kicked", true);
                json(out, 403, o);
                return;
            }
            touchController(req, key);
            // 画质由控制页侧栏选择：q=JPEG 质量（30~95），max=采集长边像素（360~3000，3000≈原分辨率）
            int q = intParam(req.query.get("q"), 62, 30, 95);
            int maxEdge = intParam(req.query.get("max"), 720, 360, 3000);
            byte[] jpg = ScreenCapture.captureJpeg(q, maxEdge);
            if (jpg == null) {
                JSONObject o = new JSONObject();
                o.put("error", "屏幕尚未授权：请在手机通知栏点击「开启屏幕共享」");
                json(out, 503, o);
                return;
            }
            respond(out, 200, "image/jpeg", jpg);
            return;
        }
        if (p.equals("/api/upload") && "POST".equals(req.method)) {
            // 电脑端把文件拖到控制页后 POST 原始文件流到这里：流式写入手机「下载」目录
            KEEP_ALIVE.set(false);
            JSONObject o = new JSONObject();
            if (!authorized(req)) {
                o.put("ok", false);
                o.put("error", "令牌错误");
                json(out, 403, o);
                return;
            }
            String key = controllerKey(req, true);
            if (isKicked(key)) {
                o.put("ok", false);
                o.put("error", "已被主机断开连接");
                o.put("kicked", true);
                json(out, 403, o);
                return;
            }
            touchController(req, key);
            if (req.uploadLen < 0) {
                o.put("ok", false);
                o.put("error", "缺少文件大小（Content-Length）");
                json(out, 411, o);
                return;
            }
            String rawName = req.query.get("name");
            try {
                Socket sock = CUR_SOCKET.get();
                if (sock == null) throw new Exception("连接已关闭");
                try { sock.setSoTimeout(60000); } catch (Throwable ignored) { }
                JSONObject saved = FileReceiver.save(app, sock.getInputStream(), req.uploadLen, rawName);
                o.put("ok", true);
                o.put("name", saved.optString("name"));
                o.put("path", saved.optString("path"));
                o.put("dir", saved.optString("dir"));
                o.put("size", saved.optLong("size"));
                json(out, 200, o);
                toastOnPhone("已接收文件：" + saved.optString("name") + "（保存到手机" + saved.optString("dir") + "）");
            } catch (Throwable t) {
                o.put("ok", false);
                o.put("error", "文件保存失败：" + (t.getMessage() == null ? "未知错误" : t.getMessage()));
                try { json(out, 500, o); } catch (Throwable ignored) { }
            }
            return;
        }
        if (p.equals("/api/input") && "POST".equals(req.method)) {
            if (!authorized(req)) {
                JSONObject o = new JSONObject();
                o.put("error", "令牌错误");
                json(out, 403, o);
                return;
            }
            String key = controllerKey(req, true);
            if (isKicked(key)) {
                JSONObject o = new JSONObject();
                o.put("error", "已被主机断开连接");
                o.put("kicked", true);
                json(out, 403, o);
                return;
            }
            touchController(req, key);
            JSONObject o = new JSONObject();
            try {
                JSONObject in = new JSONObject(new String(req.body, StandardCharsets.UTF_8));
                boolean ok = applyInput(in);
                o.put("ok", ok);
                boolean acc = CloudPlayAccessibilityService.isConnected();
                o.put("accessibility", acc);
                o.put("screen", ScreenCapture.isReady());
                // 回显换算后的真实屏幕坐标（排查点击错位用）：x/y 为控制页画面像素，real_* 为实际注入的屏幕像素
                String act = in.optString("action", "");
                if ("tap".equals(act) || "longpress".equals(act)) {
                    o.put("real_x", Math.round(ScreenCapture.toRealX((float) in.optDouble("x", 0))));
                    o.put("real_y", Math.round(ScreenCapture.toRealY((float) in.optDouble("y", 0))));
                } else if ("swipe".equals(act)) {
                    o.put("real_x", Math.round(ScreenCapture.toRealX((float) in.optDouble("x1", 0))));
                    o.put("real_y", Math.round(ScreenCapture.toRealY((float) in.optDouble("y1", 0))));
                    o.put("real_x2", Math.round(ScreenCapture.toRealX((float) in.optDouble("x2", 0))));
                    o.put("real_y2", Math.round(ScreenCapture.toRealY((float) in.optDouble("y2", 0))));
                } else if ("stick".equals(act) || "stickmove".equals(act)) {
                    if ("stick".equals(act)) {
                        o.put("real_x", Math.round(ScreenCapture.toRealX((float) in.optDouble("x1", 0))));
                        o.put("real_y", Math.round(ScreenCapture.toRealY((float) in.optDouble("y1", 0))));
                    }
                    o.put("real_x2", Math.round(ScreenCapture.toRealX((float) in.optDouble("x2", 0))));
                    o.put("real_y2", Math.round(ScreenCapture.toRealY((float) in.optDouble("y2", 0))));
                } else if ("hold".equals(act) || "holdmove".equals(act)) {
                    o.put("real_x", Math.round(ScreenCapture.toRealX((float) in.optDouble("x", 0))));
                    o.put("real_y", Math.round(ScreenCapture.toRealY((float) in.optDouble("y", 0))));
                }
                o.put("real_width", ScreenCapture.realWidth());
                o.put("real_height", ScreenCapture.realHeight());
                o.put("cap_width", ScreenCapture.captureWidth());
                o.put("cap_height", ScreenCapture.captureHeight());
                if (!ok) {
                    // 给出明确原因，电脑端控制页据此提示（不再一律显示「请确认无障碍服务已开启」）
                    if (!acc) {
                        o.put("reason", "no_accessibility");
                        o.put("error", "手机无障碍服务未开启：请在手机「设置 → 无障碍」开启本应用");
                    } else {
                        String why = CloudPlayAccessibilityService.lastReason();
                        if (why == null || why.isEmpty()) why = "failed";
                        o.put("reason", why);
                        if ("cancelled".equals(why)) o.put("error", "手势被手机系统取消（请确认手机未锁屏、未息屏，且已允许后台运行）");
                        else if ("rejected".equals(why)) o.put("error", "手机系统拒绝了手势注入（请重新开关一次无障碍服务）");
                        else if ("no_focus".equals(why)) o.put("error", "手机上当前没有可输入的文字框：请先在手机画面上点一下要输入的输入框，再点发送（文字已复制到手机剪贴板）");
                        else if ("text_failed".equals(why)) o.put("error", "手机输入框拒绝了文字写入：请先在手机画面上点一下该输入框，再点发送");
                        else o.put("error", "手势未生效：" + why);
                    }
                }
                Log.i("ff-agent", "input " + act + " -> ok=" + ok
                        + " real=" + o.opt("real_x") + "," + o.opt("real_y")
                        + " screen=" + ScreenCapture.realWidth() + "x" + ScreenCapture.realHeight()
                        + " cap=" + ScreenCapture.captureWidth() + "x" + ScreenCapture.captureHeight());
            } catch (Throwable t) {
                o.put("ok", false);
                o.put("reason", "bad_request");
                o.put("error", "输入处理失败");
            }
            json(out, 200, o);
            return;
        }
        if (p.equals("/api/open-accessibility") && "POST".equals(req.method)) {
            try {
                Intent it = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                app.startActivity(it);
            } catch (Throwable ignored) { }
            JSONObject o = new JSONObject();
            o.put("ok", true);
            json(out, 200, o);
            return;
        }
        JSONObject o = new JSONObject();
        o.put("error", "not found");
        json(out, 404, o);
    }

    private void toastOnPhone(final String msg) {
        try {
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override public void run() {
                    try { Toast.makeText(app, msg, Toast.LENGTH_LONG).show(); } catch (Throwable ignored) { }
                }
            });
        } catch (Throwable ignored) { }
    }

    private String readAsset(String name) {
        try {
            String resName = name == null ? "" : name.trim();
            if (resName.endsWith(".html")) resName = resName.substring(0, resName.length() - 5);
            int resId = app.getResources().getIdentifier(resName, "raw", app.getPackageName());
            if (resId == 0) return null;
            try (InputStream is = app.getResources().openRawResource(resId)) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
                return new String(bo.toByteArray(), StandardCharsets.UTF_8);
            }
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------ input

    private boolean applyInput(JSONObject in) {
        String action = in.optString("action", "");
        CloudPlayAccessibilityService svc = CloudPlayAccessibilityService.get();
        if (svc == null) return false;
        switch (action) {
            case "tap":
                return svc.tap(ScreenCapture.toRealX((float) in.optDouble("x", 0)), ScreenCapture.toRealY((float) in.optDouble("y", 0)));
            case "swipe":
                return svc.swipe(
                        ScreenCapture.toRealX((float) in.optDouble("x1", 0)), ScreenCapture.toRealY((float) in.optDouble("y1", 0)),
                        ScreenCapture.toRealX((float) in.optDouble("x2", 0)), ScreenCapture.toRealY((float) in.optDouble("y2", 0)),
                        (long) in.optDouble("duration", 250));
            case "longpress":
                return svc.longPress(ScreenCapture.toRealX((float) in.optDouble("x", 0)), ScreenCapture.toRealY((float) in.optDouble("y", 0)));
            case "stick":
                return svc.stick(
                        ScreenCapture.toRealX((float) in.optDouble("x1", 0)), ScreenCapture.toRealY((float) in.optDouble("y1", 0)),
                        ScreenCapture.toRealX((float) in.optDouble("x2", 0)), ScreenCapture.toRealY((float) in.optDouble("y2", 0)));
            case "stickmove":
                return svc.stickMove(ScreenCapture.toRealX((float) in.optDouble("x2", 0)), ScreenCapture.toRealY((float) in.optDouble("y2", 0)));
            case "stickend":
                return svc.stickEnd();
            case "hold":
                return svc.hold(
                        in.optString("id", "key"),
                        in.has("fromX") ? ScreenCapture.toRealX((float) in.optDouble("fromX", -1)) : -1f,
                        in.has("fromY") ? ScreenCapture.toRealY((float) in.optDouble("fromY", -1)) : -1f,
                        ScreenCapture.toRealX((float) in.optDouble("x", 0)), ScreenCapture.toRealY((float) in.optDouble("y", 0)));
            case "holdmove":
                return svc.holdMove(in.optString("id", "key"),
                        ScreenCapture.toRealX((float) in.optDouble("x", 0)), ScreenCapture.toRealY((float) in.optDouble("y", 0)));
            case "release":
                return svc.holdEnd(in.optString("id", "key"));
            case "text":
                return svc.inputText(in.optString("text", ""));
            case "key":
                String key = in.optString("key", "").toUpperCase(Locale.ROOT);
                switch (key) {
                    case "BACK": return svc.global(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK);
                    case "HOME": return svc.global(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME);
                    case "APP_SWITCH":
                    case "RECENTS": return svc.global(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS);
                    case "NOTIFICATIONS": return svc.global(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS);
                    case "LOCK": return svc.global(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN);
                    default: return false;
                }
            default:
                return false;
        }
    }

    // ------------------------------------------------------------ audio streaming

    private static final byte[] CRLF = "\r\n".getBytes(StandardCharsets.ISO_8859_1);
    private static final byte[] CHUNK_END = "0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);

    /**
     * 手机内录音频流：HTTP/1.1 chunked 持续推送 PCM（48kHz 立体声 16bit 小端），控制页用 WebAudio 播放。
     * mute=1 时把手机媒体音量静音（声音只在电脑播放），最后一个控制端断开后恢复。
     */
    private void streamAudio(OutputStream out, boolean mute) throws Exception {
        if (!AudioCapture.supported()) {
            JSONObject o = new JSONObject();
            o.put("error", "当前手机系统不支持内录声音（需 Android 10 及以上）");
            json(out, 503, o);
            return;
        }
        if (!AudioCapture.hasPermission(app)) {
            JSONObject o = new JSONObject();
            o.put("error", "手机未授予录音权限：请在手机端「设备页 → 被控权限」点击「申请录制音频权限」并允许");
            json(out, 503, o);
            return;
        }
        BlockingQueue<byte[]> q = AudioCapture.addListener(app, mute);
        if (q == null) {
            JSONObject o = new JSONObject();
            o.put("error", "手机端声音采集启动失败（请确认已开启屏幕共享）");
            json(out, 503, o);
            return;
        }
        KEEP_ALIVE.set(false);
        try {
            String head = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: application/octet-stream\r\n"
                    + "Cache-Control: no-store\r\n"
                    + "Access-Control-Allow-Origin: *\r\n"
                    + "Connection: close\r\n"
                    + "Transfer-Encoding: chunked\r\n\r\n";
            out.write(head.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            while (running.get()) {
                byte[] chunk = q.poll(1500, TimeUnit.MILLISECONDS);
                if (chunk == null) {
                    if (!AudioCapture.isRunning()) break;
                    continue;
                }
                out.write((Integer.toHexString(chunk.length) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.write(chunk);
                out.write(CRLF);
                out.flush();
            }
            try {
                out.write(CHUNK_END);
                out.flush();
            } catch (Throwable ignored) { }
        } catch (Throwable ignored) {
            // 控制端断开 / 写入失败：直接收尾
        } finally {
            AudioCapture.removeListener(q);
            Socket s = CUR_SOCKET.get();
            if (s != null) {
                try { s.close(); } catch (Throwable ignored) { }
            }
        }
    }

    /** 解析查询参数中的整数并限制在 [lo, hi]，缺失/非法时返回默认值 */
    private static int intParam(String s, int def, int lo, int hi) {
        try {
            int v = Integer.parseInt(String.valueOf(s).trim());
            if (v < lo) v = lo;
            if (v > hi) v = hi;
            return v;
        } catch (Throwable t) {
            return def;
        }
    }

    // ------------------------------------------------------------ games

    private static final String[] GAME_KEYWORDS = {
            "游戏", "game", "原神", "王者", "和平", "崩坏", "星穹", "绝区", "方舟", "蛋仔", "第五", "迷你",
            "我的世界", "元气", "光遇", "逆水寒", "火影", "金铲铲", "云顶", "部落冲突", "荒野", "植物大战僵尸",
            "minecraft", "genshin", "honkai", "starrail", "zenless", "arknight", "pubg", "moba", "roblox",
            "among", "stardew", "terraria", "fgo", "碧蓝", "少女前线", "战双", "鸣潮", "尘白", "幻塔",
            "元梦", "qq飞车", "穿越火线", "dnf", "梦幻西游", "阴阳师", "三国", "永劫", "英雄联盟", "valorant",
            "retroarch", "ppsspp", "模拟器", "小游戏", "4399", "米哈游", "miHoYo", "hoyoverse"
    };

    public List<JSONObject> scanGames() {
        List<JSONObject> out = new ArrayList<>();
        try {
            PackageManager pm = app.getPackageManager();
            Intent intent = new Intent(Intent.ACTION_MAIN, null);
            intent.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> apps = pm.queryIntentActivities(intent, 0);
            Map<String, JSONObject> seen = new LinkedHashMap<>();
            for (ResolveInfo ri : apps) {
                if (ri == null || ri.activityInfo == null || ri.activityInfo.applicationInfo == null) continue;
                ApplicationInfo ai = ri.activityInfo.applicationInfo;
                String pkg = ai.packageName;
                if (pkg == null || pkg.equals(app.getPackageName())) continue;
                CharSequence labelCs = ri.loadLabel(pm);
                String label = labelCs == null ? pkg : labelCs.toString();
                boolean isGame = (ai.flags & ApplicationInfo.FLAG_IS_GAME) != 0;
                if (!isGame && Build.VERSION.SDK_INT >= 26) {
                    try { isGame = ai.category == ApplicationInfo.CATEGORY_GAME; } catch (Throwable ignored) { }
                }
                String hay = (label + " " + pkg).toLowerCase(Locale.ROOT);
                if (!isGame) {
                    for (String kw : GAME_KEYWORDS) {
                        if (hay.contains(kw)) { isGame = true; break; }
                    }
                }
                if (!isGame || seen.containsKey(pkg)) continue;
                JSONObject g = new JSONObject();
                g.put("id", pkg);
                g.put("name", label);
                g.put("package", pkg);
                g.put("source", "android");
                seen.put(pkg, g);
            }
            out.addAll(seen.values());
            Collections.sort(out, new Comparator<JSONObject>() {
                @Override
                public int compare(JSONObject a, JSONObject b) {
                    return a.optString("name").compareToIgnoreCase(b.optString("name"));
                }
            });
        } catch (Throwable ignored) { }
        return out;
    }

    private JSONArray gamesJson() {
        long now = System.currentTimeMillis();
        if (gamesCache.isEmpty() || now - gamesAt > 60000) {
            gamesCache = scanGames();
            gamesAt = now;
        }
        JSONArray arr = new JSONArray();
        for (JSONObject g : gamesCache) arr.put(g);
        return arr;
    }

    private boolean launchGame(String pkg) {
        try {
            if (pkg == null || pkg.isEmpty()) return false;
            Intent li = app.getPackageManager().getLaunchIntentForPackage(pkg);
            if (li == null) return false;
            li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            app.startActivity(li);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------ network info + registration

    public static List<String> ips(boolean tailscale) {
        List<String> out = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (ni == null || !ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (!(a instanceof Inet4Address)) continue;
                    String ip = a.getHostAddress();
                    if (ip == null || ip.startsWith("169.254.")) continue;
                    boolean ts = ip.startsWith("100.") && isTailscaleRange(ip);
                    if (ts == tailscale) out.add(ip);
                }
            }
        } catch (Throwable ignored) { }
        Collections.sort(out);
        return out;
    }

    private static boolean isTailscaleRange(String ip) {
        try {
            String[] p = ip.split("\\.");
            int second = Integer.parseInt(p[1]);
            return second >= 64 && second <= 127;
        } catch (Throwable t) {
            return false;
        }
    }


    // ============================================================ 手机端 Hub
    // 让手机 App 也具备与电脑端一致的能力：发现局域网内的电脑/手机，汇总各设备游戏并远程启动/连接。

    private void hubBeaconLoop() {
        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket(null);
            sock.setReuseAddress(true);
            sock.bind(new InetSocketAddress(BEACON_PORT));
            sock.setSoTimeout(1000);
            byte[] buf = new byte[4096];
            while (running.get()) {
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    sock.receive(pkt);
                    String ip = pkt.getAddress().getHostAddress();
                    String txt = new String(pkt.getData(), pkt.getOffset(), pkt.getLength(), StandardCharsets.UTF_8);
                    JSONObject o = new JSONObject(txt);
                    if (!"cp-beacon".equals(o.optString("t"))) continue;
                    String id = o.optString("id", "");
                    if (id.isEmpty() || id.equals(deviceId())) continue;
                    JSONObject b = new JSONObject();
                    b.put("id", id);
                    b.put("name", o.optString("name", "设备"));
                    b.put("kind", "android".equals(o.optString("kind")) ? "android" : "pc");
                    b.put("ip", ip);
                    b.put("port", o.optInt("port", 18768));
                    b.put("agentPort", o.optInt("agentPort", PORT));
                    b.put("at", System.currentTimeMillis());
                    hubBeacons.put(id + "|" + ip, b);
                    JSONArray tsIps = o.optJSONArray("tailscaleIps");
                    if (tsIps != null) {
                        long tnow = System.currentTimeMillis();
                        for (int i = 0; i < tsIps.length() && i < 128; i++) {
                            String tip = tsIps.optString(i, "");
                            if (tip.isEmpty() || !tip.startsWith("100.") || !isTailscaleRange(tip)) continue;
                            if (ips(true).contains(tip)) continue;
                            hubTailscaleCandidates.put(tip, tnow);
                        }
                    }
                } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) {
        } finally {
            if (sock != null) { try { sock.close(); } catch (Throwable ignored) { } }
        }
    }

    private void hubRefreshLoop() {
        while (running.get()) {
            try { refreshHubDevices(); } catch (Throwable ignored) { }
            try { Thread.sleep(1500); } catch (InterruptedException e) { break; }
        }
    }

    // ---- 手机端内网主动搜索：不依赖 Tailscale / 路由器转发 UDP 广播，直接探测本机所在 /24 网段 ----
    private void hubLanScanLoop() {
        while (running.get()) {
            try { hubLanScanOnce(false); } catch (Throwable ignored) { }
            try { Thread.sleep(2500); } catch (InterruptedException e) { break; }
        }
    }

    private static void addSlash24Targets(Set<String> set, String ip, String selfIp) {
        try {
            if (ip == null || !ip.matches("\\d+\\.\\d+\\.\\d+\\.\\d+")) return;
            String[] parts = ip.split("\\.");
            if (parts.length != 4) return;
            String prefix = parts[0] + "." + parts[1] + "." + parts[2] + ".";
            for (int h = 1; h <= 254; h++) {
                String cand = prefix + h;
                if (!cand.equals(selfIp) && !cand.equals(ip)) set.add(cand);
            }
        } catch (Throwable ignored) { }
    }

    /** 本机所在的局域网 /24 主机地址（跳过蜂窝 / VPN / Tailscale 网卡，只扫 Wi-Fi / 以太网） */
    private List<String> hubLanScanTargets() {
        Set<String> set = new LinkedHashSet<>();
        Set<String> selfIps = new HashSet<>();
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (ni == null || !ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName() == null ? "" : ni.getName().toLowerCase(Locale.ROOT);
                if (name.matches("^(tun|tap|tailscale|rmnet|ccmni|pdp|ppp|dummy|sit|ip6tnl|lo).*")
                        || name.contains("tailscale") || name.contains("vpn")) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (ia == null) continue;
                    InetAddress addr = ia.getAddress();
                    if (!(addr instanceof Inet4Address)) continue;
                    String ip = addr.getHostAddress();
                    if (ip == null || ip.startsWith("169.254.")) continue;
                    if (ip.startsWith("100.") && isTailscaleRange(ip)) continue;
                    selfIps.add(ip);
                    addSlash24Targets(set, ip, ip);
                }
            }
        } catch (Throwable ignored) { }
        // 极端情况下某些系统不返回 wlan0 地址：用 Wi-Fi DHCP 信息里的本机 IP / 网关补出 /24 网段
        if (set.isEmpty()) {
            try {
                WifiManager wm = (WifiManager) app.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                DhcpInfo di = wm != null ? wm.getDhcpInfo() : null;
                if (di != null) {
                    String selfIp = di.ipAddress != 0
                            ? String.format(Locale.US, "%d.%d.%d.%d", di.ipAddress & 0xff, (di.ipAddress >> 8) & 0xff,
                                    (di.ipAddress >> 16) & 0xff, (di.ipAddress >> 24) & 0xff)
                            : "";
                    if (!selfIp.isEmpty()) selfIps.add(selfIp);
                    if (di.gateway != 0) {
                        String gw = String.format(Locale.US, "%d.%d.%d.%d", di.gateway & 0xff, (di.gateway >> 8) & 0xff,
                                (di.gateway >> 16) & 0xff, (di.gateway >> 24) & 0xff);
                        addSlash24Targets(set, gw, selfIp);
                    }
                    if (!selfIp.isEmpty()) addSlash24Targets(set, selfIp, selfIp);
                }
            } catch (Throwable ignored) { }
        }
        return new ArrayList<>(set);
    }

    /**
     * 内网主动搜索：并行探测 /24 内每台主机的电脑主机端口（18768 / 8765）与手机代理端口（18770）。
     * 结果写入 hubScanPeers，交给 refreshHubDevices 统一合并（与 UDP 信标 / 手动添加共用同一套设备卡片）。
     */
    private void hubLanScanOnce(boolean force) {
        long now = System.currentTimeMillis();
        if (!running.get() || hubLanScanning) return;
        if (!force && now - hubLanScanAt < HUB_LAN_SCAN_INTERVAL_MS) return;
        hubLanScanAt = now;
        hubLanScanning = true;
        ExecutorService scanPool = null;
        try {
            Set<String> targetSet = new LinkedHashSet<>(hubLanScanTargets());
            long tnow = System.currentTimeMillis();
            // 合并电脑端信标带来的 Tailscale 节点 IP（保留 60 秒），逐个验证是否运行本软件
            for (Map.Entry<String, Long> ce : hubTailscaleCandidates.entrySet()) {
                long at = ce.getValue() == null ? 0 : ce.getValue();
                if (tnow - at > 60000) { hubTailscaleCandidates.remove(ce.getKey()); continue; }
                if (ce.getKey() != null && !ce.getKey().isEmpty()) targetSet.add(ce.getKey());
            }
            List<String> targets = new ArrayList<>(targetSet);
            if (targets.isEmpty()) return;
            Set<String> known = new HashSet<>();
            for (JSONObject b : hubBeacons.values()) {
                String ip = b == null ? "" : b.optString("ip", "");
                if (!ip.isEmpty() && tnow - b.optLong("at", 0) <= 12000) known.add(ip);
            }
            for (JSONObject b : hubScanPeers.values()) {
                String ip = b == null ? "" : b.optString("ip", "");
                if (!ip.isEmpty() && tnow - b.optLong("at", 0) <= HUB_LAN_SCAN_TTL_MS) known.add(ip);
            }
            for (JSONObject d : hubPeers.values()) {
                if (d == null) continue;
                JSONArray reach = d.optJSONArray("reachable_ips");
                JSONArray lan = d.optJSONArray("lan_ips");
                JSONArray ts = d.optJSONArray("tailscale_ips");
                for (int i = 0; reach != null && i < reach.length(); i++) {
                    String ip = reach.optString(i, "");
                    if (!ip.isEmpty()) known.add(ip);
                }
                for (int i = 0; lan != null && i < lan.length(); i++) {
                    String ip = lan.optString(i, "");
                    if (!ip.isEmpty()) known.add(ip);
                }
                for (int i = 0; ts != null && i < ts.length(); i++) {
                    String ip = ts.optString(i, "");
                    if (!ip.isEmpty()) known.add(ip);
                }
            }
            List<String> pending = new ArrayList<>();
            for (String ip : targets) if (!known.contains(ip)) pending.add(ip);
            if (pending.isEmpty()) return;
            Log.i("FireflyAgent", "LAN/Tailscale scan: probing " + pending.size() + " hosts");
            final String myToken = token();
            scanPool = Executors.newFixedThreadPool(Math.min(HUB_LAN_SCAN_CONCURRENCY, pending.size()));
            final ExecutorService ex = scanPool;
            final CountDownLatch latch = new CountDownLatch(pending.size());
            for (final String ip : pending) {
                ex.execute(() -> {
                    try { probeLanHost(ip, myToken); } catch (Throwable ignored) { } finally { latch.countDown(); }
                });
            }
            try { latch.await(18, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            long cutoff = System.currentTimeMillis() - HUB_LAN_SCAN_TTL_MS;
            for (Map.Entry<String, JSONObject> e : hubScanPeers.entrySet()) {
                JSONObject b = e.getValue();
                if (b == null || b.optLong("at", 0) < cutoff) hubScanPeers.remove(e.getKey());
            }
        } catch (Throwable ignored) {
        } finally {
            hubLanScanning = false;
            if (scanPool != null) { try { scanPool.shutdownNow(); } catch (Throwable ignored) { } }
        }
    }

    private void probeLanHost(final String ip, final String token) {
        if (!running.get()) return;
        final JSONObject[] results = new JSONObject[3];
        final CountDownLatch latch = new CountDownLatch(3);
        final int[] pcPorts = new int[]{18768, 8765};
        for (int i = 0; i < 2; i++) {
            final int idx = i;
            final int port = pcPorts[i];
            try {
                pool.execute(() -> {
                    try { results[idx] = httpJson("http://" + ip + ":" + port + "/api/remote/info", "GET", null, token, HUB_LAN_PROBE_TIMEOUT_MS); }
                    catch (Throwable ignored) { } finally { latch.countDown(); }
                });
            } catch (Throwable t) { latch.countDown(); }
        }
        try {
            pool.execute(() -> {
                try { results[2] = httpJson("http://" + ip + ":" + PORT + "/api/device", "GET", null, null, HUB_LAN_PROBE_TIMEOUT_MS); }
                catch (Throwable ignored) { } finally { latch.countDown(); }
            });
        } catch (Throwable t) { latch.countDown(); }
        try { latch.await(HUB_LAN_PROBE_TIMEOUT_MS + 250, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { }
        for (int i = 0; i < 2; i++) {
            JSONObject info = results[i];
            int port = pcPorts[i];
            if (info != null && "pc".equals(info.optString("kind")) && info.optString("id", "").length() > 0) {
                try {
                    JSONObject b = new JSONObject();
                    b.put("id", info.optString("id"));
                    b.put("name", info.optString("name", "电脑端"));
                    b.put("kind", "pc");
                    b.put("ip", ip);
                    b.put("port", info.optInt("port", port));
                    b.put("agentPort", 0);
                    b.put("at", System.currentTimeMillis());
                    hubScanPeers.put(info.optString("id") + "|" + ip, b);
                } catch (Throwable ignored) { }
                return;
            }
        }
        JSONObject dv = results[2];
        if (dv != null && dv.optString("id", "").length() > 0 && !"pc".equals(dv.optString("kind"))) {
            try {
                JSONObject b = new JSONObject();
                b.put("id", dv.optString("id"));
                b.put("name", dv.optString("name", "手机端"));
                b.put("kind", "android");
                b.put("ip", ip);
                b.put("port", 0);
                b.put("agentPort", dv.optInt("port", PORT));
                b.put("at", System.currentTimeMillis());
                hubScanPeers.put(dv.optString("id") + "|" + ip, b);
            } catch (Throwable ignored) { }
        }
    }

    private JSONArray loadSavedDevices() {
        try {
            SharedPreferences sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String raw = sp.getString(HUB_SAVED_KEY, "[]");
            return new JSONArray(raw == null ? "[]" : raw);
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    private void storeSavedDevices(JSONArray arr) {
        try {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(HUB_SAVED_KEY, arr == null ? "[]" : arr.toString()).apply();
        } catch (Throwable ignored) { }
    }

    /** 解析 “host[:port]”，允许 http:// 前缀 / 尾部路径；未写端口时 port=0。 */
    private static String[] parseHostPort(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        s = s.replaceFirst("(?i)^https?://", "");
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        s = s.trim();
        if (s.isEmpty()) return null;
        String host = s;
        int port = 0;
        if (s.startsWith("[")) {
            int close = s.indexOf(']');
            if (close > 0) {
                host = s.substring(1, close);
                if (s.length() > close + 2 && s.charAt(close + 1) == ':') {
                    try { port = Integer.parseInt(s.substring(close + 2)); } catch (Throwable ignored) { }
                }
            }
        } else {
            int c = s.lastIndexOf(':');
            if (c > 0 && s.indexOf(':') == c) {
                String ps = s.substring(c + 1);
                boolean digits = !ps.isEmpty();
                for (int i = 0; i < ps.length(); i++) {
                    if (!Character.isDigit(ps.charAt(i))) { digits = false; break; }
                }
                if (digits) {
                    try { port = Integer.parseInt(ps); } catch (Throwable ignored) { }
                    host = s.substring(0, c);
                }
            }
        }
        host = host.trim();
        if (host.isEmpty() || port < 0 || port > 65535) return null;
        return new String[]{host, String.valueOf(port)};
    }

    /** 探测一个手动添加的地址：先当手机代理（/api/device + /api/games），再当电脑主机（/api/remote/info）。 */
    private JSONObject probeEndpoint(String host, int port, String token) {
        String base = "http://" + host + ":" + port;
        try {
            JSONObject dv = httpJson(base + "/api/device", "GET", null, null, 1800);
            if (dv != null && dv.optString("id", "").length() > 0 && !"pc".equals(dv.optString("kind"))) {
                // 手机端设备页不显示其它手机上扫描到的游戏，不再拉取对方的 /api/games
                JSONObject d = new JSONObject();
                d.put("id", dv.optString("id"));
                d.put("name", dv.optString("name", "手机端"));
                d.put("kind", "android");
                d.put("kind_label", "手机端");
                d.put("http_port", 0);
                d.put("agent_port", dv.optInt("port", port));
                d.put("lan_ips", dv.optJSONArray("lan_ips") != null ? dv.optJSONArray("lan_ips") : new JSONArray());
                d.put("tailscale_ips", dv.optJSONArray("tailscale_ips") != null ? dv.optJSONArray("tailscale_ips") : new JSONArray());
                d.put("games", new JSONArray());
                d.put("ip", host);
                d.put("last_seen", System.currentTimeMillis());
                return d;
            }
            JSONObject info = httpJson(base + "/api/remote/info", "GET", null, token, 1800);
            if (info != null && "pc".equals(info.optString("kind")) && info.optString("id", "").length() > 0) {
                JSONObject d = new JSONObject();
                d.put("id", info.optString("id"));
                d.put("name", info.optString("name", "电脑端"));
                d.put("kind", "pc");
                d.put("kind_label", "电脑端");
                d.put("https_port", info.optInt("https_port", 0));
                d.put("http_port", info.optInt("port", port));
                d.put("agent_port", 0);
                d.put("lan_ips", info.optJSONArray("lan_ips") != null ? info.optJSONArray("lan_ips") : new JSONArray());
                d.put("tailscale_ips", info.optJSONArray("tailscale_ips") != null ? info.optJSONArray("tailscale_ips") : new JSONArray());
                d.put("games", info.optJSONArray("games") != null ? info.optJSONArray("games") : new JSONArray());
                d.put("public_url", info.optString("public_url", ""));
                d.put("ip", host);
                d.put("last_seen", System.currentTimeMillis());
                return d;
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private boolean freshContainsHost(Map<String, JSONObject> fresh, String host, String address) {
        for (JSONObject d : fresh.values()) {
            if (d == null) continue;
            if (address != null && address.equals(d.optString("address", ""))) return true;
            if (host != null && host.equals(d.optString("ip", ""))) return true;
            JSONArray lan = d.optJSONArray("lan_ips");
            if (lan != null) for (int i = 0; i < lan.length(); i++) if (host != null && host.equals(lan.optString(i))) return true;
            JSONArray ts = d.optJSONArray("tailscale_ips");
            if (ts != null) for (int i = 0; i < ts.length(); i++) if (host != null && host.equals(ts.optString(i))) return true;
        }
        return false;
    }

    private void refreshHubDevices() {
        long now = System.currentTimeMillis();
        List<JSONObject> list = new ArrayList<>();
        for (Map.Entry<String, JSONObject> e : hubBeacons.entrySet()) {
            JSONObject b = e.getValue();
            if (now - b.optLong("at", 0) > 12000) { hubBeacons.remove(e.getKey()); continue; }
            list.add(b);
        }
        // 内网主动扫描 / 单播探测到的设备（与 UDP 信标合并；没有 Tailscale 也能出现在设备页）
        for (Map.Entry<String, JSONObject> e : hubScanPeers.entrySet()) {
            JSONObject b = e.getValue();
            if (b == null || now - b.optLong("at", 0) > HUB_LAN_SCAN_TTL_MS) { hubScanPeers.remove(e.getKey()); continue; }
            list.add(b);
        }
        // 手动添加的设备（跨网络 / Tailscale / 无 PC 场景）也纳入轮询，离线时保留占位卡片便于移除
        List<JSONObject> saved = new ArrayList<>();
        JSONArray savedArr = loadSavedDevices();
        for (int i = 0; i < savedArr.length(); i++) {
            JSONObject it = savedArr.optJSONObject(i);
            if (it != null) saved.add(it);
        }
        if (list.isEmpty() && saved.isEmpty()) { hubPeers.clear(); return; }
        final Map<String, JSONObject> fresh = new ConcurrentHashMap<>();
        final Map<String, JSONObject> offline = new ConcurrentHashMap<>();
        final CountDownLatch latch = new CountDownLatch(list.size() + saved.size());
        final String myToken = token();
        for (final JSONObject b : list) {
            pool.execute(() -> {
                try {
                    String ip = b.optString("ip");
                    if ("pc".equals(b.optString("kind"))) {
                        int p = b.optInt("port", 18768);
                        String base = "http://" + ip + ":" + p;
                        JSONObject info = httpJson(base + "/api/remote/info", "GET", null, myToken, 1600);
                        if (info != null) {
                            JSONObject d = new JSONObject();
                            d.put("id", info.optString("id", b.optString("id")));
                            d.put("name", info.optString("name", b.optString("name")));
                            d.put("kind", "pc");
                            d.put("kind_label", "电脑端");
                            d.put("https_port", info.optInt("https_port", 0));
                            d.put("http_port", info.optInt("port", p));
                            d.put("agent_port", 0);
                            d.put("lan_ips", info.optJSONArray("lan_ips") != null ? info.optJSONArray("lan_ips") : new JSONArray());
                            d.put("tailscale_ips", info.optJSONArray("tailscale_ips") != null ? info.optJSONArray("tailscale_ips") : new JSONArray());
                            d.put("games", info.optJSONArray("games") != null ? info.optJSONArray("games") : new JSONArray());
                            d.put("public_url", info.optString("public_url", ""));
                            d.put("ip", ip);
                            d.put("last_seen", System.currentTimeMillis());
                            markEndpointReachable(d, ip);
                            // 同一内网直连：信标可能只从 Tailscale 收到（内网广播被路由器/省电拦截），
                            // 这里主动探测设备自报的内网 IP，可达则标记为可达并优先作为设备首选地址
                            String lanHit = probeReachableLan(info.optJSONArray("lan_ips"), p, myToken);
                            if (lanHit != null) { markEndpointReachable(d, lanHit); d.put("ip", lanHit); }
                            putFreshDevice(fresh, d);
                        }
                    } else {
                        int ap = b.optInt("agentPort", PORT);
                        String base = "http://" + ip + ":" + ap;
                        JSONObject dv = httpJson(base + "/api/device", "GET", null, null, 1600);
                        if (dv != null) {
                            JSONObject d = new JSONObject();
                            d.put("id", dv.optString("id", b.optString("id")));
                            d.put("name", dv.optString("name", b.optString("name")));
                            d.put("kind", "android");
                            d.put("kind_label", "手机端");
                            d.put("http_port", 0);
                            d.put("agent_port", dv.optInt("port", ap));
                            d.put("lan_ips", dv.optJSONArray("lan_ips") != null ? dv.optJSONArray("lan_ips") : new JSONArray());
                            d.put("tailscale_ips", dv.optJSONArray("tailscale_ips") != null ? dv.optJSONArray("tailscale_ips") : new JSONArray());
                            // 手机端设备页不显示其它手机上扫描到的游戏
                            d.put("games", new JSONArray());
                            d.put("ip", ip);
                            d.put("last_seen", System.currentTimeMillis());
                            markEndpointReachable(d, ip);
                            putFreshDevice(fresh, d);
                        }
                    }
                } catch (Throwable ignored) { } finally { latch.countDown(); }
            });
        }
        for (final JSONObject entry : saved) {
            pool.execute(() -> {
                try {
                    String host = entry.optString("host", "");
                    int port = entry.optInt("port", 0);
                    if (host.isEmpty() || port <= 0) {
                        String[] hp = parseHostPort(entry.optString("address", ""));
                        if (hp != null) { host = hp[0]; port = Integer.parseInt(hp[1]); }
                        if (port <= 0) port = "android".equals(entry.optString("kind")) ? PORT : 18768;
                    }
                    final String h = host;
                    final int p = port;
                    String address = h + ":" + p;
                    String token = entry.optString("token", "1");
                    if (token.isEmpty()) token = "1";
                    JSONObject dev = probeEndpoint(h, p, token);
                    if (dev != null) {
                        dev.put("saved", true);
                        dev.put("address", address);
                        dev.put("online", true);
                        markEndpointReachable(dev, h);
                        putFreshDevice(fresh, dev);
                    } else {
                        JSONObject off = new JSONObject();
                        String kind = "android".equals(entry.optString("kind")) ? "android" : "pc";
                        off.put("id", "saved:" + address);
                        off.put("name", entry.optString("name", address));
                        off.put("kind", kind);
                        off.put("kind_label", kind.equals("android") ? "手机端" : "电脑端");
                        off.put("http_port", kind.equals("pc") ? p : 0);
                        off.put("agent_port", kind.equals("android") ? p : 0);
                        JSONArray lan = new JSONArray();
                        JSONArray ts = new JSONArray();
                        if (h.matches("\\d+\\.\\d+\\.\\d+\\.\\d+")) {
                            if (h.startsWith("100.")) ts.put(h); else lan.put(h);
                        }
                        off.put("lan_ips", lan);
                        off.put("tailscale_ips", ts);
                        off.put("games", new JSONArray());
                        off.put("reachable_ips", new JSONArray());
                        off.put("ip", h);
                        off.put("last_seen", 0);
                        off.put("online", false);
                        off.put("saved", true);
                        off.put("address", address);
                        offline.put(address, off);
                    }
                } catch (Throwable ignored) { } finally { latch.countDown(); }
            });
        }
        try { latch.await(4, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        for (Map.Entry<String, JSONObject> e : offline.entrySet()) {
            String addr = e.getKey();
            String host = e.getValue().optString("ip", "");
            if (!freshContainsHost(fresh, host, addr)) fresh.put("saved:" + addr, e.getValue());
        }
        hubPeers.clear();
        hubPeers.putAll(fresh);
    }

    private JSONObject hubSavedAdd(JSONObject in) {
        JSONObject r = new JSONObject();
        try {
            String raw = in.optString("address", "").trim();
            String token = in.optString("token", "1").trim();
            if (token.isEmpty()) token = "1";
            String[] hp = parseHostPort(raw);
            if (raw.isEmpty() || hp == null) {
                r.put("ok", false);
                r.put("error", "请填写正确的设备地址（例如 100.x.y.z:18770 或 192.168.1.8:18768）");
                return r;
            }
            String host = hp[0];
            int port = Integer.parseInt(hp[1]);
            List<Integer> ports = new ArrayList<>();
            if (port > 0) ports.add(port);
            else { ports.add(PORT); ports.add(18768); }
            JSONObject dev = null;
            int usedPort = 0;
            for (int p : ports) {
                JSONObject d = probeEndpoint(host, p, token);
                if (d != null) { dev = d; usedPort = p; break; }
            }
            if (dev == null) {
                r.put("ok", false);
                r.put("error", "无法连接该设备：请确认对方在线并已打开本软件（手机默认端口 18770，电脑默认 18768）");
                return r;
            }
            boolean phone = "android".equals(dev.optString("kind"));
            if (!hubVerify("http://" + host + ":" + usedPort, phone, token)) {
                r.put("ok", false);
                r.put("error", "令牌错误（默认令牌为 1）");
                return r;
            }
            String address = host + ":" + usedPort;
            JSONArray arr = loadSavedDevices();
            JSONArray next = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject e = arr.optJSONObject(i);
                if (e == null) continue;
                String ea = e.optString("address", "");
                String[] ehp = parseHostPort(ea);
                boolean same = ea.equalsIgnoreCase(address)
                        || (ehp != null && ehp[0].equalsIgnoreCase(host) && Integer.parseInt(ehp[1]) == usedPort);
                if (same) continue;
                next.put(e);
            }
            JSONObject item = new JSONObject();
            item.put("address", address);
            item.put("host", host);
            item.put("port", usedPort);
            item.put("kind", dev.optString("kind", "pc"));
            item.put("token", token);
            item.put("name", dev.optString("name", ""));
            item.put("id", dev.optString("id", ""));
            next.put(item);
            storeSavedDevices(next);
            dev.put("saved", true);
            dev.put("address", address);
            dev.put("online", true);
            r.put("ok", true);
            r.put("address", address);
            r.put("device", dev);
            r.put("message", "已添加 " + dev.optString("kind_label", "设备") + " · " + dev.optString("name", ""));
            pool.execute(() -> { try { refreshHubDevices(); } catch (Throwable ignored) { } });
        } catch (Throwable t) {
            try { r.put("ok", false); r.put("error", "添加失败"); } catch (Throwable ignored) { }
        }
        return r;
    }

    private JSONObject hubSavedRemove(JSONObject in) {
        JSONObject r = new JSONObject();
        try {
            String raw = in.optString("address", "").trim();
            String[] hp = parseHostPort(raw);
            if (hp == null) {
                r.put("ok", false);
                r.put("error", "地址无效");
                return r;
            }
            String host = hp[0];
            int port = Integer.parseInt(hp[1]);
            JSONArray arr = loadSavedDevices();
            JSONArray next = new JSONArray();
            int removed = 0;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject e = arr.optJSONObject(i);
                if (e == null) continue;
                String ea = e.optString("address", "");
                String[] ehp = parseHostPort(ea);
                boolean same = ea.equalsIgnoreCase(raw)
                        || (ehp != null && ehp[0].equalsIgnoreCase(host) && Integer.parseInt(ehp[1]) == port);
                if (same) { removed++; continue; }
                next.put(e);
            }
            storeSavedDevices(next);
            for (Map.Entry<String, JSONObject> e : hubPeers.entrySet()) {
                JSONObject d = e.getValue();
                if (d == null) continue;
                String addr = d.optString("address", "");
                String[] ahp = addr.isEmpty() ? null : parseHostPort(addr);
                if (raw.equalsIgnoreCase(addr)
                        || (ahp != null && ahp[0].equalsIgnoreCase(host) && Integer.parseInt(ahp[1]) == port)) {
                    hubPeers.remove(e.getKey());
                }
            }
            r.put("ok", true);
            r.put("removed", removed);
            r.put("message", removed > 0 ? "已移除设备" : "未找到该设备");
        } catch (Throwable t) {
            try { r.put("ok", false); r.put("error", "移除失败"); } catch (Throwable ignored) { }
        }
        return r;
    }

    private JSONObject httpJson(String urlStr, String method, JSONObject body, String headerToken, int timeoutMs) {
        HttpURLConnection c = null;
        try {
            URL u = new URL(urlStr);
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setRequestMethod(method);
            c.setRequestProperty("Accept", "application/json");
            if (headerToken != null) c.setRequestProperty("X-Remote-Token", headerToken);
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = c.getOutputStream()) { os.write(data); }
            }
            int code = c.getResponseCode();
            InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (is == null) return null;
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            is.close();
            return new JSONObject(new String(bo.toByteArray(), StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s == null ? "" : s, "UTF-8"); } catch (Throwable t) { return ""; }
    }

    private static JSONArray ensureJsonArray(JSONObject o, String key) {
        JSONArray a = o == null ? null : o.optJSONArray(key);
        if (a == null) {
            a = new JSONArray();
            try { if (o != null) o.put(key, a); } catch (Throwable ignored) { }
        }
        return a;
    }

    private static void addUniqueIp(JSONArray a, String ip) {
        if (a == null || ip == null || ip.isEmpty()) return;
        for (int i = 0; i < a.length(); i++) if (ip.equals(a.optString(i))) return;
        a.put(ip);
    }

    /** 记录本次实际探测成功的地址：端点排序与自动回退以它为准（跨网段时设备自报的内网 IP 不可达，应优先 Tailscale） */
    private static void markEndpointReachable(JSONObject d, String ip) {
        if (d == null || ip == null || ip.isEmpty()) return;
        ensureJsonArray(d, "lan_ips");
        ensureJsonArray(d, "tailscale_ips");
        JSONArray reach = ensureJsonArray(d, "reachable_ips");
        boolean ts = ip.startsWith("100.") && isTailscaleRange(ip);
        addUniqueIp(ts ? ensureJsonArray(d, "tailscale_ips") : ensureJsonArray(d, "lan_ips"), ip);
        addUniqueIp(reach, ip);
    }

    /** 同一设备可能同时通过内网广播与 Tailscale 单播各探测一次：合并结果而不是互相覆盖 */
    private static void putFreshDevice(Map<String, JSONObject> fresh, JSONObject d) {
        if (fresh == null || d == null) return;
        String id = d.optString("id", "");
        if (id.isEmpty()) return;
        synchronized (fresh) {
            fresh.put(id, mergeHubDevice(fresh.get(id), d));
        }
    }

    private static String firstLanReachable(JSONObject d) {
        JSONArray reach = d == null ? null : d.optJSONArray("reachable_ips");
        for (int i = 0; reach != null && i < reach.length(); i++) {
            String ip = reach.optString(i, "");
            if (!ip.isEmpty() && !(ip.startsWith("100.") && isTailscaleRange(ip))) return ip;
        }
        return null;
    }

    /** 合并两条探测结果：可达地址取并集，内网可达优先作为设备首选 ip，游戏列表取较全的一条 */
    private static JSONObject mergeHubDevice(JSONObject a, JSONObject b) {
        if (a == null) return b;
        if (b == null) return a;
        JSONObject keep = b;
        try {
            if (a.optLong("last_seen", 0) > b.optLong("last_seen", 0)) keep = new JSONObject(a.toString());
            for (String key : new String[]{"lan_ips", "tailscale_ips", "reachable_ips"}) {
                JSONArray dst = ensureJsonArray(keep, key);
                JSONArray src = a.optJSONArray(key);
                for (int i = 0; src != null && i < src.length(); i++) addUniqueIp(dst, src.optString(i));
                src = b.optJSONArray(key);
                for (int i = 0; src != null && i < src.length(); i++) addUniqueIp(dst, src.optString(i));
            }
            String lanA = firstLanReachable(a);
            String lanB = firstLanReachable(b);
            if (lanB != null) keep.put("ip", lanB);
            else if (lanA != null) keep.put("ip", lanA);
            JSONArray ga = a.optJSONArray("games");
            JSONArray gb = b.optJSONArray("games");
            if ((gb == null || gb.length() == 0) && ga != null && ga.length() > 0) keep.put("games", ga);
            // 端口信息（直连 HTTPS / HTTP）只增不减：旧缓存里 https_port=0 的设备，新探测到实际端口后要覆盖为可用值
            int hpA = a.optInt("https_port", 0);
            int hpB = b.optInt("https_port", 0);
            if (hpB > 0) keep.put("https_port", hpB);
            else if (hpA > 0) keep.put("https_port", hpA);
            int ptA = a.optInt("http_port", 0);
            int ptB = b.optInt("http_port", 0);
            if (ptB > 0) keep.put("http_port", ptB);
            else if (ptA > 0) keep.put("http_port", ptA);
            keep.put("last_seen", Math.max(a.optLong("last_seen", 0), b.optLong("last_seen", 0)));
        } catch (Throwable ignored) { }
        return keep;
    }

    /** 并行探测设备自报的内网 IP（短超时），返回第一个可达的内网 IP；都不可达返回 null */
    private String probeReachableLan(JSONArray lan, final int port, final String token) {
        if (lan == null || lan.length() == 0) return null;
        final List<String> cands = new ArrayList<>();
        for (int i = 0; i < lan.length() && cands.size() < 6; i++) {
            String ip = lan.optString(i, "");
            if (ip.isEmpty() || ip.startsWith("100.") && isTailscaleRange(ip)) continue;
            if (!cands.contains(ip)) cands.add(ip);
        }
        if (cands.isEmpty()) return null;
        final String[] hit = new String[1];
        final CountDownLatch latch = new CountDownLatch(cands.size());
        for (final String ip : cands) {
            pool.execute(() -> {
                try {
                    JSONObject info = httpJson("http://" + ip + ":" + port + "/api/remote/info", "GET", null, token, 900);
                    if (info != null && "pc".equals(info.optString("kind"))) {
                        synchronized (hit) { if (hit[0] == null) hit[0] = ip; }
                    }
                } catch (Throwable ignored) { } finally { latch.countDown(); }
            });
        }
        try { latch.await(1300, TimeUnit.MILLISECONDS); } catch (Throwable ignored) { }
        synchronized (hit) { return hit[0]; }
    }

    // ------------------------------------------------------------ 公网查找服务（设备发现 + 反向隧道中转）
    private String hubPublicServerRaw() {
        try { return app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_PUBLIC_SERVER, ""); }
        catch (Throwable t) { return ""; }
    }

    private static String hubNormalizePublicServer(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) return "";
        if (s.matches("(?i)^[a-z][a-z0-9+.\\-]*://.*")) {
            if (!s.matches("(?i)^https?://.*")) return "";
        } else {
            s = "http://" + s;
        }
        try {
            URL u = new URL(s);
            String proto = u.getProtocol().toLowerCase(Locale.ROOT);
            if (!"http".equals(proto) && !"https".equals(proto)) return "";
            String host = u.getHost();
            if (host == null || host.isEmpty()) return "";
            int port = u.getPort();
            if (port <= 0 && "http".equals(proto)) port = 19000;
            String path = u.getPath() == null ? "" : u.getPath().replaceAll("/+$", "");
            String query = u.getQuery() == null ? "" : "?" + u.getQuery();
            return proto + "://" + host + (port > 0 ? ":" + port : "") + path + query;
        } catch (Throwable t) { return ""; }
    }

    private static JSONObject hubParsePublicServer(String raw) {
        String norm = hubNormalizePublicServer(raw);
        if (norm.isEmpty()) return null;
        try {
            URL u = new URL(norm);
            JSONObject o = new JSONObject();
            o.put("raw", norm);
            String path = u.getPath() == null ? "" : u.getPath().replaceAll("/+$", "");
            o.put("apiBase", u.getProtocol() + "://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "") + path);
            o.put("host", u.getHost());
            o.put("port", u.getPort() > 0 ? u.getPort() : ("https".equalsIgnoreCase(u.getProtocol()) ? 443 : 19000));
            String key = "";
            String q = u.getQuery();
            if (q != null) {
                for (String kv : q.split("&")) {
                    int i = kv.indexOf('=');
                    if (i > 0 && "key".equals(kv.substring(0, i))) {
                        try { key = URLDecoder.decode(kv.substring(i + 1), "UTF-8"); }
                        catch (Throwable ignored) { key = kv.substring(i + 1); }
                    }
                }
            }
            o.put("key", key);
            return o;
        } catch (Throwable t) { return null; }
    }

    private void hubPublicCloseTunnel() {
        Socket s = hubPublicControlSock;
        hubPublicControlSock = null;
        hubPublicControlReady = false;
        hubPublicControlHost = "";
        hubPublicControlPort = 0;
        if (s != null) { try { s.close(); } catch (Throwable ignored) { } }
    }

    private void hubPublicPump(Socket from, Socket to) {
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (Throwable ignored) {
        } finally {
            try { from.close(); } catch (Throwable ignored) { }
            try { to.close(); } catch (Throwable ignored) { }
        }
    }

    private void hubPublicHandleOpen(String connId, String service, String host, int tunnelPort, String key) {
        if (connId == null || connId.isEmpty()) return;
        Socket local = null;
        Socket data = null;
        try {
            local = new Socket();
            local.connect(new InetSocketAddress("127.0.0.1", PORT), 4000);
            local.setTcpNoDelay(true);
            data = new Socket();
            data.connect(new InetSocketAddress(host, tunnelPort), 6000);
            data.setTcpNoDelay(true);
            OutputStream dout = data.getOutputStream();
            dout.write(("DATA " + deviceId() + " " + connId + " " + (key == null ? "" : key) + "\n").getBytes(StandardCharsets.UTF_8));
            dout.flush();
            final Socket fl = local;
            final Socket fd = data;
            Thread up = new Thread(() -> hubPublicPump(fl, fd), "ff-pub-up");
            Thread down = new Thread(() -> hubPublicPump(fd, fl), "ff-pub-down");
            up.setDaemon(true);
            down.setDaemon(true);
            up.start();
            down.start();
        } catch (Throwable t) {
            if (local != null) try { local.close(); } catch (Throwable ignored) { }
            if (data != null) try { data.close(); } catch (Throwable ignored) { }
        }
    }

    private synchronized void hubPublicEnsureTunnel(final String host, final int tunnelPort, final String key) {
        if (host == null || host.isEmpty() || tunnelPort <= 0) return;
        Socket cur = hubPublicControlSock;
        if (cur != null && cur.isConnected() && !cur.isClosed() && hubPublicControlReady
                && host.equals(hubPublicControlHost) && tunnelPort == hubPublicControlPort) return;
        hubPublicCloseTunnel();
        try {
            final Socket s = new Socket();
            s.connect(new InetSocketAddress(host, tunnelPort), 6000);
            s.setTcpNoDelay(true);
            hubPublicControlSock = s;
            hubPublicControlHost = host;
            hubPublicControlPort = tunnelPort;
            hubPublicControlReady = false;
            OutputStream os = s.getOutputStream();
            os.write(("CTRL " + deviceId() + " " + (key == null ? "" : key) + "\n").getBytes(StandardCharsets.UTF_8));
            os.flush();
            Thread t = new Thread(() -> {
                try {
                    BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                    String line;
                    while ((line = br.readLine()) != null) {
                        if ("OK".equals(line)) {
                            hubPublicControlReady = true;
                        } else if (line.startsWith("OPEN ")) {
                            String[] parts = line.split("\\s+");
                            if (parts.length >= 3) {
                                final String connId = parts[1];
                                final String service = parts[2];
                                pool.execute(() -> hubPublicHandleOpen(connId, service, host, tunnelPort, key));
                            }
                        } else if (line.startsWith("ERR")) {
                            hubPublicLastError = "ERR key".equals(line) ? "公网服务端访问密钥不正确" : ("公网服务端错误: " + line);
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (hubPublicControlSock == s) {
                        hubPublicControlSock = null;
                        hubPublicControlReady = false;
                    }
                    try { s.close(); } catch (Throwable ignored) { }
                }
            }, "ff-pub-ctrl");
            t.setDaemon(true);
            t.start();
        } catch (Throwable t) {
            hubPublicLastError = "公网隧道连接失败";
            hubPublicCloseTunnel();
        }
    }

    private void hubPublicLoop() {
        while (running.get()) {
            try { hubPublicPollOnce(); } catch (Throwable ignored) { }
            try { Thread.sleep(HUB_PUBLIC_POLL_MS); } catch (InterruptedException e) { break; }
        }
    }

    private void hubPublicPollOnce() {
        if (!running.get() || hubPublicPolling) return;
        JSONObject cfg = hubParsePublicServer(hubPublicServerRaw());
        if (cfg == null) {
            if (!hubPublicConfiguredRaw.isEmpty()) {
                hubPublicCloseTunnel();
                hubPublicPeers.clear();
                hubPublicConfiguredRaw = "";
                hubPublicLastError = "";
                hubPublicLastOkAt = 0;
                hubPublicSelfHttpPort = 0;
                hubPublicSelfHttpsPort = 0;
                hubPublicReady = false;
            }
            return;
        }
        String raw = cfg.optString("raw", "");
        if (!raw.equals(hubPublicConfiguredRaw)) {
            hubPublicCloseTunnel();
            hubPublicPeers.clear();
            hubPublicLastOkAt = 0;
            hubPublicLastError = "";
            hubPublicSelfHttpPort = 0;
            hubPublicSelfHttpsPort = 0;
            hubPublicReady = false;
            hubPublicConfiguredRaw = raw;
        }
        hubPublicPolling = true;
        try {
            JSONObject services = new JSONObject();
            services.put("http", PORT);
            JSONObject body = new JSONObject();
            body.put("id", deviceId());
            body.put("name", deviceName());
            body.put("kind", "android");
            body.put("services", services);
            body.put("http_port", PORT);
            body.put("agent_port", PORT);
            body.put("lan_ips", new JSONArray(ips(false)));
            body.put("tailscale_ips", new JSONArray(ips(true)));
            body.put("games", new JSONArray());
            body.put("key", cfg.optString("key", ""));
            JSONObject res = httpJson(cfg.optString("apiBase", "") + "/api/register", "POST", body, null, 6000);
            if (res == null || !res.optBoolean("ok", false)) {
                hubPublicLastError = res != null ? res.optString("error", "公网服务端不可达") : "公网服务端不可达";
                hubPublicReady = false;
                if (System.currentTimeMillis() - hubPublicLastOkAt > 8000) hubPublicPeers.clear();
                hubPublicCloseTunnel();
                return;
            }
            long now = System.currentTimeMillis();
            hubPublicLastOkAt = now;
            hubPublicLastError = "";
            hubPublicReady = true;
            int tport = res.optInt("tunnelPort", 0);
            if (tport <= 0) tport = hubPublicTunnelPort > 0 ? hubPublicTunnelPort : 19001;
            hubPublicTunnelPort = tport;
            JSONObject self = res.optJSONObject("self");
            JSONObject sp = self != null ? self.optJSONObject("ports") : null;
            hubPublicSelfHttpPort = sp != null ? sp.optInt("http", 0) : 0;
            hubPublicSelfHttpsPort = sp != null ? sp.optInt("https", 0) : 0;
            String pubHost = cfg.optString("host", "");
            JSONArray devicesArr = res.optJSONArray("devices");
            Set<String> keep = new HashSet<>();
            if (devicesArr != null) {
                for (int i = 0; i < devicesArr.length(); i++) {
                    JSONObject d = devicesArr.optJSONObject(i);
                    if (d == null) continue;
                    String id = d.optString("id", "");
                    if (id.isEmpty() || id.equals(deviceId())) continue;
                    JSONObject ports = d.optJSONObject("ports");
                    int ph = ports != null ? ports.optInt("http", 0) : 0;
                    int ps = ports != null ? ports.optInt("https", 0) : 0;
                    if (ph <= 0 && ps <= 0) continue;
                    JSONObject peer = new JSONObject(d.toString());
                    peer.put("pub_host", pubHost);
                    peer.put("pub_http_port", ph);
                    peer.put("pub_https_port", ps);
                    peer.put("ports", ports != null ? ports : new JSONObject());
                    peer.put("at", now);
                    hubPublicPeers.put(id, peer);
                    keep.add(id);
                }
            }
            for (String id : new ArrayList<>(hubPublicPeers.keySet())) {
                if (!keep.contains(id)) hubPublicPeers.remove(id);
            }
            hubPublicEnsureTunnel(pubHost, hubPublicTunnelPort, cfg.optString("key", ""));
        } catch (Throwable t) {
            hubPublicLastError = (t.getMessage() == null || t.getMessage().isEmpty()) ? "公网服务连接失败" : t.getMessage();
            hubPublicReady = false;
            if (System.currentTimeMillis() - hubPublicLastOkAt > 8000) hubPublicPeers.clear();
        } finally {
            hubPublicPolling = false;
        }
    }

    private JSONObject hubPublicStatus() {
        JSONObject o = new JSONObject();
        try {
            String raw = hubPublicServerRaw();
            JSONObject cfg = hubParsePublicServer(raw);
            long now = System.currentTimeMillis();
            boolean configured = cfg != null;
            o.put("ok", true);
            o.put("configured", configured);
            o.put("address", configured ? cfg.optString("raw", "") : "");
            o.put("connected", configured && hubPublicLastOkAt > 0 && now - hubPublicLastOkAt < 15000);
            o.put("last_ok_at", hubPublicLastOkAt);
            o.put("error", hubPublicLastError == null ? "" : hubPublicLastError);
            JSONObject selfPorts = new JSONObject();
            selfPorts.put("http", hubPublicSelfHttpPort);
            selfPorts.put("https", hubPublicSelfHttpsPort);
            o.put("self_ports", selfPorts);
            JSONArray arr = new JSONArray();
            for (Map.Entry<String, JSONObject> e : hubPublicPeers.entrySet()) {
                JSONObject p = e.getValue();
                if (p == null || now - p.optLong("at", 0) > 25000) continue;
                JSONObject d = new JSONObject();
                d.put("id", e.getKey());
                d.put("name", p.optString("name", "设备"));
                d.put("kind", p.optString("kind", "pc"));
                JSONObject ports = p.optJSONObject("ports");
                d.put("ports", ports != null ? ports : new JSONObject());
                d.put("last_seen", p.optLong("at", 0));
                arr.put(d);
            }
            o.put("devices", arr);
        } catch (Throwable ignored) { }
        return o;
    }

    private JSONObject hubPublicSetServer(String raw) {
        String s = raw == null ? "" : raw.trim();
        String norm = s.isEmpty() ? "" : hubNormalizePublicServer(s);
        if (!s.isEmpty() && norm.isEmpty()) {
            JSONObject o = hubPublicStatus();
            try {
                o.put("ok", false);
                o.put("error", "公网服务地址格式不正确，请填写例如 http://服务器公网IP:19000?key=访问密钥");
            } catch (Throwable ignored) { }
            return o;
        }
        try {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(PREF_PUBLIC_SERVER, norm).apply();
        } catch (Throwable ignored) { }
        hubPublicConfiguredRaw = "";
        hubPublicCloseTunnel();
        hubPublicPeers.clear();
        hubPublicLastError = "";
        hubPublicLastOkAt = 0;
        hubPublicSelfHttpPort = 0;
        hubPublicSelfHttpsPort = 0;
        hubPublicReady = false;
        pool.execute(() -> { try { hubPublicPollOnce(); } catch (Throwable ignored) { } });
        JSONObject st = hubPublicStatus();
        try {
            st.put("address", norm);
            st.put("configured", !norm.isEmpty());
        } catch (Throwable ignored) { }
        return st;
    }

    private JSONArray hubEndpoints(JSONObject dev) {
        JSONArray eps = new JSONArray();
        try {
            boolean phone = "android".equals(dev.optString("kind"));
            String name = dev.optString("name", "设备");
            String kindText = phone ? "手机端" : "电脑端";
            int port = phone ? dev.optInt("agent_port", PORT) : dev.optInt("http_port", 18768);
            // 公网查找服务中转端点：同一公网服务地址下发现的设备，通过服务器分配的转发端口直连
            String pubHost = dev.optString("pub_host", "");
            int pubHttp = dev.optInt("pub_http_port", 0);
            int pubHttps = dev.optInt("pub_https_port", 0);
            if (!pubHost.isEmpty() && (pubHttp > 0 || pubHttps > 0)) {
                JSONObject pe = new JSONObject();
                String base;
                int usePort;
                if (phone) {
                    usePort = pubHttp > 0 ? pubHttp : pubHttps;
                    base = "http://" + pubHost + ":" + usePort;
                } else if (pubHttps > 0) {
                    usePort = pubHttps;
                    base = "https://" + pubHost + ":" + pubHttps;
                } else {
                    usePort = pubHttp;
                    base = "http://" + pubHost + ":" + pubHttp;
                }
                pe.put("type", "public");
                pe.put("ip", pubHost);
                pe.put("port", usePort);
                pe.put("public_url", base);
                pe.put("https_port", pubHttps);
                pe.put("http_port", pubHttp);
                pe.put("relay", true);
                pe.put("mode", phone ? "accessibility" : "pc");
                pe.put("label", "公网服务 " + pubHost + ":" + usePort + " · " + kindText + " · " + name);
                eps.put(pe);
            }
            String savedAddr = dev.optString("address", "");
            if (!savedAddr.isEmpty()) {
                String[] hp = parseHostPort(savedAddr);
                if (hp != null) {
                    int sp = Integer.parseInt(hp[1]);
                    if (sp <= 0) sp = port;
                    JSONObject e = new JSONObject();
                    e.put("type", "saved");
                    e.put("ip", hp[0]);
                    e.put("port", sp);
                    e.put("mode", phone ? "accessibility" : "pc");
                    e.put("label", "已添加地址 " + hp[0] + ":" + sp + " · " + kindText + " · " + name);
                    eps.put(e);
                }
            }
            JSONArray lan = dev.optJSONArray("lan_ips");
            if (lan != null) {
                for (int i = 0; i < lan.length(); i++) {
                    String ip = lan.optString(i);
                    if (ip == null || ip.isEmpty()) continue;
                    JSONObject e = new JSONObject();
                    e.put("type", "lan");
                    e.put("ip", ip);
                    e.put("port", port);
                    e.put("mode", phone ? "accessibility" : "pc");
                    e.put("label", "内网 IP " + ip + ":" + port + " · " + kindText + " · " + name);
                    eps.put(e);
                }
            }
            JSONArray ts = dev.optJSONArray("tailscale_ips");
            if (ts != null) {
                for (int i = 0; i < ts.length(); i++) {
                    String ip = ts.optString(i);
                    if (ip == null || ip.isEmpty()) continue;
                    JSONObject e = new JSONObject();
                    e.put("type", "tailscale");
                    e.put("ip", ip);
                    e.put("port", port);
                    e.put("mode", phone ? "accessibility" : "pc");
                    e.put("label", "Tailscale IP " + ip + ":" + port + " · " + kindText + " · " + name);
                    eps.put(e);
                }
            }
            // 公网连接：电脑端服务端控制台配置的公网地址（http://公网IP:端口 或 https://域名）
            String pub = dev.optString("public_url", "").trim();
            if (!phone && !pub.isEmpty()) {
                try {
                    URL pu = new URL(pub);
                    boolean isHttps = "https".equalsIgnoreCase(pu.getProtocol());
                    String host = pu.getHost();
                    int pport = pu.getPort();
                    if (pport <= 0) pport = isHttps ? 443 : (port > 0 ? port : 18768);
                    String base = pu.getProtocol() + "://" + host + (pu.getPort() > 0 ? ":" + pu.getPort() : (isHttps ? "" : ":" + pport));
                    base = base.replaceAll("/+$", "");
                    JSONObject e = new JSONObject();
                    e.put("type", "public");
                    e.put("ip", host);
                    e.put("port", pport);
                    e.put("mode", "pc");
                    e.put("public_url", base);
                    e.put("label", "公网地址 " + base.replaceFirst("^https?://", "") + " · " + kindText + " · " + name);
                    eps.put(e);
                } catch (Throwable ignored) { }
            }
            // 探测可达的端点排最前（跨网段 / Tailscale：设备自报的内网 IP 不可达）
            JSONArray reach = dev.optJSONArray("reachable_ips");
            if (reach != null && reach.length() > 0) {
                Set<String> reachSet = new HashSet<>();
                for (int i = 0; i < reach.length(); i++) {
                    String rip = reach.optString(i, "");
                    if (!rip.isEmpty()) reachSet.add(rip);
                }
                JSONArray hit = new JSONArray();
                JSONArray hitTs = new JSONArray();
                JSONArray rest = new JSONArray();
                for (int i = 0; i < eps.length(); i++) {
                    JSONObject e = eps.optJSONObject(i);
                    if (e == null) continue;
                    if (reachSet.contains(e.optString("ip", ""))) {
                        // 可达端点里内网直连排在 Tailscale 前面（同一内网延迟更低）
                        if ("tailscale".equals(e.optString("type", ""))) hitTs.put(e); else hit.put(e);
                    } else rest.put(e);
                }
                for (int i = 0; i < hitTs.length(); i++) hit.put(hitTs.optJSONObject(i));
                for (int i = 0; i < rest.length(); i++) {
                    JSONObject e = rest.optJSONObject(i);
                    if (e != null) hit.put(e);
                }
                eps = hit;
            }
        } catch (Throwable ignored) { }
        return eps;
    }

    private JSONObject hubOverview() {
        JSONObject res = new JSONObject();
        try {
            JSONArray arr = new JSONArray();
            JSONObject self = new JSONObject();
            self.put("id", deviceId());
            self.put("name", deviceName());
            self.put("kind", "android");
            self.put("kind_label", "手机端");
            self.put("self", true);
            self.put("online", true);
            self.put("lan_ips", new JSONArray(ips(false)));
            self.put("tailscale_ips", new JSONArray(ips(true)));
            self.put("http_port", 0);
            self.put("agent_port", PORT);
            self.put("games", gamesJson());
            self.put("control_modes", new JSONArray().put("accessibility"));
            self.put("usb_serial", "");
            self.put("token_required", true);
            self.put("reachable_ips", new JSONArray());
            self.put("endpoints", new JSONArray());
            arr.put(self);
            long now = System.currentTimeMillis();
            // 公网服务端发现的设备（可能同时被内网 / Tailscale 发现，合并到同一设备卡片）
            // 公网服务端心跳/轮询超过 10 秒未成功时，不再把旧缓存当作在线设备显示
            boolean publicFresh = hubPublicReady && hubPublicLastOkAt > 0 && now - hubPublicLastOkAt <= 10000;
            Map<String, JSONObject> pubPeers = new HashMap<>();
            if (publicFresh) {
                for (Map.Entry<String, JSONObject> pe : hubPublicPeers.entrySet()) {
                    JSONObject pp = pe.getValue();
                    if (pp == null) continue;
                    if (now - pp.optLong("at", 0) > 10000) continue;
                    pubPeers.put(pe.getKey(), pp);
                }
            }
            Set<String> pubMerged = new HashSet<>();
            for (JSONObject p : hubPeers.values()) {
                String pid = p.optString("id", "");
                if (now < hubUnreachableUntil.getOrDefault(pid, 0L)) continue;
                boolean isSaved = p.optBoolean("saved", false);
                boolean online = p.optBoolean("online", true);
                boolean savedOffline = isSaved && !online;
                if (!savedOffline && now - p.optLong("last_seen", 0) > 6000) continue;
                JSONObject d = new JSONObject(p.toString());
                d.put("self", false);
                d.put("online", !savedOffline);
                d.put("token_required", true);
                JSONObject pp = pubPeers.get(d.optString("id", ""));
                if (pp != null && !savedOffline) {
                    d.put("pub_host", pp.optString("pub_host", ""));
                    d.put("pub_http_port", pp.optInt("pub_http_port", 0));
                    d.put("pub_https_port", pp.optInt("pub_https_port", 0));
                    pubMerged.add(d.optString("id", ""));
                }
                if ("android".equals(d.optString("kind"))) {
                    d.put("control_modes", new JSONArray().put("accessibility"));
                    // 手机端设备页不显示其它手机上扫描到的游戏
                    d.put("games", new JSONArray());
                } else {
                    d.put("control_modes", new JSONArray().put("lan").put("tailscale").put("public"));
                }
                if (d.optJSONArray("lan_ips") == null) d.put("lan_ips", new JSONArray());
                if (d.optJSONArray("tailscale_ips") == null) d.put("tailscale_ips", new JSONArray());
                if (d.optJSONArray("reachable_ips") == null) d.put("reachable_ips", new JSONArray());
                if (d.optJSONArray("games") == null) d.put("games", new JSONArray());
                d.put("endpoints", hubEndpoints(d));
                arr.put(d);
            }
            for (Map.Entry<String, JSONObject> pe : pubPeers.entrySet()) {
                if (pubMerged.contains(pe.getKey())) continue;
                if (now < hubUnreachableUntil.getOrDefault(pe.getKey(), 0L)) continue;
                JSONObject pp = pe.getValue();
                JSONObject d = new JSONObject();
                String kind = pp.optString("kind", "pc");
                d.put("id", pe.getKey());
                d.put("name", pp.optString("name", "设备"));
                d.put("kind", kind);
                d.put("kind_label", "android".equals(kind) ? "手机端" : "电脑端");
                d.put("self", false);
                d.put("online", true);
                d.put("token_required", true);
                d.put("lan_ips", pp.optJSONArray("lan_ips") != null ? pp.optJSONArray("lan_ips") : new JSONArray());
                d.put("tailscale_ips", pp.optJSONArray("tailscale_ips") != null ? pp.optJSONArray("tailscale_ips") : new JSONArray());
                d.put("reachable_ips", new JSONArray());
                d.put("http_port", pp.optInt("http_port", 0));
                d.put("https_port", pp.optInt("https_port", 0));
                d.put("agent_port", pp.optInt("agent_port", PORT));
                d.put("games", "android".equals(kind) ? new JSONArray()
                        : (pp.optJSONArray("games") != null ? pp.optJSONArray("games") : new JSONArray()));
                d.put("pub_host", pp.optString("pub_host", ""));
                d.put("pub_http_port", pp.optInt("pub_http_port", 0));
                d.put("pub_https_port", pp.optInt("pub_https_port", 0));
                d.put("last_seen", now);
                d.put("control_modes", "android".equals(kind)
                        ? new JSONArray().put("accessibility")
                        : new JSONArray().put("lan").put("tailscale").put("public"));
                d.put("endpoints", hubEndpoints(d));
                arr.put(d);
            }
            res.put("ok", true);
            res.put("self_id", deviceId());
            res.put("devices", arr);
        } catch (Throwable t) {
            try { res.put("ok", false); res.put("error", "读取设备失败"); } catch (Throwable ignored) { }
        }
        return res;
    }

    private JSONObject hubFindDevice(String id) {
        JSONObject ov = hubOverview();
        JSONArray arr = ov.optJSONArray("devices");
        if (arr != null && id != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject d = arr.optJSONObject(i);
                if (d != null && id.equals(d.optString("id"))) return d;
            }
        }
        return null;
    }

    private static void addEndpointCandidate(JSONArray out, Set<String> seen, JSONObject e) {
        if (e == null) return;
        String key = e.optString("type", "") + "|" + e.optString("ip", "") + "|" + e.optInt("port", 0);
        if (seen.contains(key)) return;
        seen.add(key);
        out.put(e);
    }

    /** 端点尝试顺序：指定 via 优先，其余端点依次兜底（与电脑端 mesh 一致） */
    private JSONArray hubEndpointCandidates(JSONObject dev, String via, String conn) {
        JSONArray out = new JSONArray();
        JSONArray eps = dev == null ? null : dev.optJSONArray("endpoints");
        if (eps == null || eps.length() == 0) return out;
        Set<String> seen = new HashSet<>();
        // 连接方式：lan=只用内网端点；ts=只用 Tailscale 端点；public=只用公网地址端点（自动模式仍按 via 优先 + 其它端点兜底）
        boolean onlyLan = "lan".equals(conn);
        boolean onlyTs = "ts".equals(conn) || "tailscale".equals(conn);
        boolean onlyPublic = "public".equals(conn);
        if (onlyLan || onlyTs || onlyPublic) {
            String want = onlyLan ? "lan" : (onlyTs ? "tailscale" : "public");
            for (int i = 0; i < eps.length(); i++) {
                JSONObject e = eps.optJSONObject(i);
                if (e != null && want.equals(e.optString("type"))) addEndpointCandidate(out, seen, e);
            }
            return out;
        }
        if (via != null && !via.isEmpty()) {
            for (int i = 0; i < eps.length(); i++) {
                JSONObject e = eps.optJSONObject(i);
                if (e != null && via.equals(e.optString("type"))) addEndpointCandidate(out, seen, e);
            }
        }
        // eps 已按「实际探测可达 > 已保存地址 / 内网 / Tailscale」排序（hubEndpoints）
        for (int i = 0; i < eps.length(); i++) addEndpointCandidate(out, seen, eps.optJSONObject(i));
        return out;
    }

    private String hubBaseOf(JSONObject ep) {
        if (ep != null && "public".equals(ep.optString("type"))) {
            String pu = ep.optString("public_url", "");
            if (!pu.isEmpty()) return pu.replaceAll("/+$", "");
        }
        return "http://" + ep.optString("ip") + ":" + ep.optInt("port", 18768);
    }

    /** 手机控制页嵌入参数：在当前页 iframe 内打开，不再整页跳转 */
    private static String withEmbedParam(String url) {
        if (url == null || url.isEmpty()) return "";
        return url + (url.indexOf('?') >= 0 ? "&" : "?") + "embed=1";
    }

    /**
     * 手机端 Hub 打开电脑玩家页（参考项目页面）的顶层 HTTPS 地址（自签证书，WebView 已放行私有地址证书）：
     * 与参考项目 Android 壳一致，直接以顶层页面加载，保证 WebCodecs 解码、全屏、触控与「连接方式」切换完整工作。
     *   from=hub      页面顶栏显示「‹ 设备」返回手机 Hub，且只隐藏本端多端互联区块
     *   conn=<mode>   把手机端「设置 → 连接方式」（auto/lan/ts）同步给电脑玩家页
     *   tab=desktop   直接显示参考项目的「远程控制」页
     *   game_id       由电脑玩家页按参考流程自己调用 /api/session/start 启动游戏并进入串流
     */
    private static String pcEmbedUrl(JSONObject dev, JSONObject ep, String token, String gameId, String gameName, String tab, String conn) {
        try {
            // 公网连接端点：直接使用服务端配置的公网地址（https 域名 → 安全上下文 HTTPS；http → 该地址本身）
            if (ep != null && "public".equals(ep.optString("type"))) {
                String pu = ep.optString("public_url", "");
                if (!pu.isEmpty()) {
                    String base = pu.replaceAll("/+$", "");
                    if (!base.startsWith("http://") && !base.startsWith("https://")) base = "http://" + base;
                    StringBuilder sb = new StringBuilder(base).append("/?");
                    sb.append("autodesk=").append(enc(token == null ? "" : token));
                    sb.append("&from=hub");
                    String cm = conn == null ? "" : conn.trim();
                    if (!"lan".equals(cm) && !"ts".equals(cm) && !"public".equals(cm)) cm = "auto";
                    sb.append("&conn=").append(cm);
                    if (tab != null && !tab.isEmpty()) sb.append("&tab=").append(enc(tab));
                    if (gameId != null && !gameId.isEmpty()) {
                        sb.append("&game_id=").append(enc(gameId));
                        if (gameName != null && !gameName.isEmpty()) sb.append("&game_name=").append(enc(gameName));
                    }
                    return sb.toString();
                }
            }
            int httpsPort = dev == null ? 0 : dev.optInt("https_port", 0);
            int httpPort = ep == null ? 0 : ep.optInt("port", 0);
            if (httpPort <= 0 && dev != null) httpPort = dev.optInt("http_port", 0);
            String ip = ep == null ? "" : ep.optString("ip", "");
            if (ip.isEmpty()) return "";
            if (httpsPort <= 0 && httpPort <= 0) return "";
            String host = ip.indexOf(':') >= 0 && !ip.startsWith("[") ? "[" + ip + "]" : ip;
            StringBuilder sb = new StringBuilder();
            // 优先直连 HTTPS（自签证书，WebView 已放行私有地址证书；WebCodecs / 全屏 / 剪贴板需要安全上下文）；
            // 主机端直连 HTTPS 未监听时退回 HTTP 端口，仍按参考项目顶层打开电脑玩家页并带上 Hub 参数，不落回旧浮层。
            if (httpsPort > 0) sb.append("https://").append(host).append(":").append(httpsPort);
            else sb.append("http://").append(host).append(":").append(httpPort);
            sb.append("/?");
            sb.append("autodesk=").append(enc(token == null ? "" : token));
            sb.append("&from=hub");
            String cm = conn == null ? "" : conn.trim();
            if (!"lan".equals(cm) && !"ts".equals(cm) && !"public".equals(cm)) cm = "auto";
            sb.append("&conn=").append(cm);
            if (tab != null && !tab.isEmpty()) sb.append("&tab=").append(enc(tab));
            if (gameId != null && !gameId.isEmpty()) {
                sb.append("&game_id=").append(enc(gameId));
                if (gameName != null && !gameName.isEmpty()) sb.append("&game_name=").append(enc(gameName));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 连接方式限定（内网直连 / Tailscale / 公网连接）下没有可用端点时的提示 */
    private static String hubNoEndpointError(String conn) {
        if ("lan".equals(conn)) return "当前连接方式为「内网直连」，未找到可用的内网地址：请确认手机与电脑在同一 Wi-Fi，或在「设置 → 连接方式」改为「自动 / Tailscale / 公网连接」";
        if ("ts".equals(conn)) return "当前连接方式为「Tailscale」，未找到可用的 Tailscale 地址：请确认电脑端 Tailscale 在线，或在「设置 → 连接方式」改为「自动」";
        if ("public".equals(conn)) return "当前连接方式为「公网连接」，该设备没有可用的公网地址：请在「设置 → 公网查找服务」填写同一台公网服务端地址，或在电脑「服务端控制台」填写公网地址";
        return "该设备没有可用地址";
    }

    private static final int VERIFY_UNREACHABLE = -1;
    private static final int VERIFY_BAD_TOKEN = 0;
    private static final int VERIFY_OK = 1;

    /** 令牌校验并区分「连不上」与「令牌错误」：只有后者的响应才表示端点可达但令牌被拒 */
    private int hubVerifyState(String base, boolean phone, String token) {
        try {
            JSONObject d;
            if (phone) {
                d = httpJson(base + "/api/verify?token=" + enc(token), "GET", null, null, 2200);
            } else {
                JSONObject body = new JSONObject();
                body.put("token", token);
                d = httpJson(base + "/api/remote/verify-token", "POST", body, null, 2200);
            }
            if (d == null) return VERIFY_UNREACHABLE;
            return d.optBoolean("ok", false) ? VERIFY_OK : VERIFY_BAD_TOKEN;
        } catch (Throwable t) {
            return VERIFY_UNREACHABLE;
        }
    }

    private boolean hubVerify(String base, boolean phone, String token) {
        return hubVerifyState(base, phone, token) == VERIFY_OK;
    }

    private static final String HUB_UNREACHABLE_ERROR = "目标设备不可达：请确认对方已打开本软件，并在同一内网 / Tailscale 在线";
    private static final String HUB_TOKEN_ERROR = "令牌错误（默认令牌为 1）";

    private JSONObject hubConnect(JSONObject in) {
        JSONObject r = new JSONObject();
        try {
            String did = in.optString("device_id", "").trim();
            String via = in.optString("via", "").trim();
            String token = in.optString("token", "1").trim();
            String tab = in.optString("tab", "").trim();
            String conn = in.optString("conn", "").trim();
            if (token.isEmpty()) token = "1";
            JSONObject dev = hubFindDevice(did);
            if (dev == null) { r.put("ok", false); r.put("error", "设备不在线或尚未发现"); return r; }
            if (!dev.optBoolean("online", true)) { r.put("ok", false); r.put("error", "设备离线：请确认对方已打开本软件并处于同一内网或 Tailscale"); return r; }
            if (dev.optBoolean("self")) {
                if (!token.equals(token())) { r.put("ok", false); r.put("error", "令牌错误（默认令牌为 1）"); return r; }
                r.put("ok", true);
                r.put("url", "http://127.0.0.1:" + PORT + "/hub");
                r.put("message", "已连接本机");
                return r;
            }
            boolean phone = "android".equals(dev.optString("kind"));
            JSONArray eps = hubEndpointCandidates(dev, via, phone ? "" : conn);
            if (eps.length() == 0) { r.put("ok", false); r.put("error", hubNoEndpointError(phone ? "" : conn)); return r; }
            for (int i = 0; i < eps.length(); i++) {
                JSONObject ep = eps.optJSONObject(i);
                if (ep == null) continue;
                String base = hubBaseOf(ep);
                int v = hubVerifyState(base, phone, token);
                if (v == VERIFY_UNREACHABLE) continue;
                if (v == VERIFY_BAD_TOKEN) { r.put("ok", false); r.put("error", HUB_TOKEN_ERROR); return r; }
                String url = phone
                        ? base + "/mobile?token=" + enc(token) + "&mode=accessibility"
                        : base + "/?autodesk=" + enc(token);
                String pcUrl = phone ? "" : pcEmbedUrl(dev, ep, token, "", "", "desktop".equals(tab) ? "desktop" : "", conn);
                if (!phone && !pcUrl.isEmpty()) url = pcUrl;
                hubUnreachableUntil.remove(did);
                r.put("ok", true);
                r.put("url", url);
                r.put("embed_url", phone ? withEmbedParam(url) : pcUrl);
                r.put("via", ep.optString("type", ""));
                r.put("message", "已连接 " + dev.optString("kind_label", "") + " · " + dev.optString("name", ""));
                return r;
            }
            r.put("ok", false);
            r.put("error", HUB_UNREACHABLE_ERROR);
            hubUnreachableUntil.put(did, System.currentTimeMillis() + 6000);
        } catch (Throwable t) {
            try { r.put("ok", false); r.put("error", "连接失败"); } catch (Throwable ignored) { }
        }
        return r;
    }

    private JSONObject hubLaunch(JSONObject in) {
        JSONObject r = new JSONObject();
        try {
            String did = in.optString("device_id", "").trim();
            String gameId = in.optString("game_id", "").trim();
            String gameName = in.optString("game_name", "").trim();
            String via = in.optString("via", "").trim();
            String token = in.optString("token", "1").trim();
            String conn = in.optString("conn", "").trim();
            if (token.isEmpty()) token = "1";
            JSONObject dev = hubFindDevice(did);
            if (dev == null) { r.put("ok", false); r.put("error", "设备不在线或尚未发现"); return r; }
            if (!dev.optBoolean("online", true)) { r.put("ok", false); r.put("error", "设备离线：请确认对方已打开本软件并处于同一内网或 Tailscale"); return r; }
            if (dev.optBoolean("self")) {
                if (!token.equals(token())) { r.put("ok", false); r.put("error", "令牌错误（默认令牌为 1）"); return r; }
                boolean ok = launchGame(gameId);
                r.put("ok", ok);
                if (ok) { r.put("url", ""); r.put("message", "已在本机启动游戏"); }
                else r.put("error", "无法启动应用：" + gameId);
                return r;
            }
            boolean phone = "android".equals(dev.optString("kind"));
            JSONArray eps = hubEndpointCandidates(dev, via, phone ? "" : conn);
            if (eps.length() == 0) { r.put("ok", false); r.put("error", hubNoEndpointError(phone ? "" : conn)); return r; }
            String lastErr = "";
            for (int i = 0; i < eps.length(); i++) {
                JSONObject ep = eps.optJSONObject(i);
                if (ep == null) continue;
                String base = hubBaseOf(ep);
                int v = hubVerifyState(base, phone, token);
                if (v == VERIFY_UNREACHABLE) { lastErr = HUB_UNREACHABLE_ERROR; continue; }
                if (v == VERIFY_BAD_TOKEN) { r.put("ok", false); r.put("error", HUB_TOKEN_ERROR); return r; }
                if (phone) {
                    JSONObject body = new JSONObject();
                    body.put("id", gameId);
                    body.put("token", token);
                    JSONObject res = httpJson(base + "/api/launch", "POST", body, null, 6000);
                    if (res != null && res.optBoolean("ok", false)) {
                        String phoneUrl = base + "/mobile?token=" + enc(token) + "&mode=accessibility";
                        r.put("ok", true);
                        r.put("url", phoneUrl);
                        r.put("embed_url", withEmbedParam(phoneUrl));
                        r.put("message", "已在 " + dev.optString("name", "手机") + " 启动游戏");
                        return r;
                    }
                    String err = res != null && res.has("error") ? res.optString("error", "") : "";
                    if (!err.isEmpty() && !err.contains("令牌错误")) { r.put("ok", false); r.put("error", err); return r; }
                    lastErr = err.isEmpty() ? "目标手机启动游戏失败（连接中断）" : err;
                    continue;
                }
                // 参考项目原理：启动由电脑玩家页自己完成（页面按「启动位置」选择物理/虚拟桌面，
                // 调用 /api/session/start 后进入串流）；手机端按参考项目 Android 壳的方式顶层打开带 game_id 的电脑玩家页，
                // 不再由手机端调用 /api/remote/launch 绕过玩家页直接拉游戏。
                String pcUrl = pcEmbedUrl(dev, ep, token, gameId, gameName, "", conn);
                r.put("ok", true);
                r.put("url", pcUrl.isEmpty() ? base + "/?autodesk=" + enc(token) : pcUrl);
                r.put("embed_url", pcUrl);
                r.put("via", ep.optString("type", ""));
                r.put("message", "正在 " + dev.optString("name", "电脑") + " 打开电脑玩家页启动游戏");
                return r;
            }
            r.put("ok", false);
            r.put("error", lastErr.isEmpty() ? HUB_UNREACHABLE_ERROR : lastErr);
        } catch (Throwable t) {
            try { r.put("ok", false); r.put("error", "启动失败"); } catch (Throwable ignored) { }
        }
        return r;
    }

    private JSONObject hubManual(JSONObject in) {
        JSONObject r = new JSONObject();
        try {
            String raw = in.optString("address", "").trim();
            String token = in.optString("token", "1").trim();
            String conn = in.optString("conn", "").trim();
            if (token.isEmpty()) token = "1";
            String kind = in.optString("kind", "pc");
            boolean phone = "phone".equals(kind) || "android".equals(kind);
            if (raw.isEmpty()) { r.put("ok", false); r.put("error", "请填写对方地址"); return r; }
            String u = raw;
            if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://" + u;
            URL parsed = new URL(u);
            String host = parsed.getHost();
            int port = parsed.getPort();
            if (port <= 0) port = phone ? PORT : 18768;
            String base = parsed.getProtocol() + "://" + host + ":" + port;
            if (!hubVerify(base, phone, token)) {
                r.put("ok", false);
                r.put("error", "连接失败：令牌错误或目标不可达（默认令牌为 1）");
                return r;
            }
            r.put("ok", true);
            String mUrl = phone ? (base + "/mobile?token=" + enc(token) + "&mode=accessibility")
                    : (base + "/?autodesk=" + enc(token));
            r.put("url", mUrl);
            if (phone) {
                r.put("embed_url", withEmbedParam(mUrl));
            } else {
                int hport = 0;
                JSONObject info = httpJson(base + "/api/remote/info", "GET", null, token, 1800);
                if (info != null) hport = info.optInt("https_port", 0);
                JSONObject d = new JSONObject();
                JSONObject e = new JSONObject();
                try { d.put("https_port", hport); d.put("http_port", port); e.put("ip", host); e.put("port", port); } catch (Throwable ignored) { }
                String pcUrl = pcEmbedUrl(d, e, token, "", "", "desktop", conn);
                if (!pcUrl.isEmpty()) { r.put("url", pcUrl); r.put("embed_url", pcUrl); }
            }
            r.put("message", "已连接");
        } catch (Throwable t) {
            try { r.put("ok", false); r.put("error", "地址格式不正确或无法连接"); } catch (Throwable ignored) { }
        }
        return r;
    }

    private JSONObject deviceJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("id", deviceId());
            o.put("name", deviceName());
            o.put("kind", "android");
            o.put("os", "android");
            o.put("android", Build.VERSION.RELEASE);
            o.put("port", PORT);
            o.put("lan_ips", new JSONArray(ips(false)));
            o.put("tailscale_ips", new JSONArray(ips(true)));
            o.put("accessibility", CloudPlayAccessibilityService.isConnected());
            o.put("screen", ScreenCapture.isReady());
            o.put("audio_supported", AudioCapture.supported());
            o.put("audio", AudioCapture.supported() && AudioCapture.hasPermission(app));
            o.put("server_url", serverUrl());
            o.put("registered", registerOk);
            o.put("controllers", activeControllerCount());
        } catch (Throwable ignored) { }
        return o;
    }

    /** 局域网 UDP 广播信标：让同一内网的 PC / 其它手机自动发现本机（无需中心服务器）。 */
    private void beaconLoop() {
        while (running.get()) {
            DatagramSocket sock = null;
            try {
                byte[] payload = buildBeaconJson().getBytes(StandardCharsets.UTF_8);
                sock = new DatagramSocket();
                sock.setBroadcast(true);
                List<String> targets = new ArrayList<>();
                targets.add("255.255.255.255");
                try {
                    Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
                    while (ifs != null && ifs.hasMoreElements()) {
                        NetworkInterface ni = ifs.nextElement();
                        if (ni == null || !ni.isUp() || ni.isLoopback()) continue;
                        for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                            if (ia == null) continue;
                            InetAddress b = ia.getBroadcast();
                            if (b != null) targets.add(b.getHostAddress());
                        }
                    }
                } catch (Throwable ignored) { }
                for (String t : targets) {
                    try {
                        DatagramPacket pkt = new DatagramPacket(payload, payload.length, InetAddress.getByName(t), BEACON_PORT);
                        sock.send(pkt);
                    } catch (Throwable ignored) { }
                }
            } catch (Throwable ignored) {
            } finally {
                if (sock != null) { try { sock.close(); } catch (Throwable ignored) { } }
            }
            try { Thread.sleep(3000); } catch (InterruptedException e) { break; }
        }
    }

    private String buildBeaconJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("t", "cp-beacon");
            o.put("id", deviceId());
            o.put("name", deviceName());
            o.put("kind", "android");
            o.put("port", 0);
            o.put("agentPort", PORT);
            o.put("ts", System.currentTimeMillis());
        } catch (Throwable ignored) { }
        return o.toString();
    }
}
