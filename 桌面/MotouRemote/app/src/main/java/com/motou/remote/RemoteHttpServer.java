package com.motou.remote;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.AssetManager;
import android.net.Uri;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 极简内嵌 HTTP 服务：复刻 remote_web.py 的路由（/、/key、/code、/app、/adb、/mode），
 * 用 java.net.ServerSocket 实现，无第三方依赖，适配老旧 Android/YunOS 设备。
 */
class RemoteHttpServer {

    private static final Map<String, Integer> KEYCODES = new HashMap<>();
    static {
        KEYCODES.put("UP", 19); KEYCODES.put("DOWN", 20);
        KEYCODES.put("LEFT", 21); KEYCODES.put("RIGHT", 22); KEYCODES.put("OK", 23);
        KEYCODES.put("BACK", 4); KEYCODES.put("HOME", 3); KEYCODES.put("MENU", 82);
        KEYCODES.put("VOLUP", 24); KEYCODES.put("VOLDOWN", 25); KEYCODES.put("POWER", 26);
    }

    private final Context ctx;
    private final MotouController ctrl;
    private final int port;

    private volatile ServerSocket server;
    private volatile boolean running;
    private Thread acceptThread;
    private final ExecutorService pool = Executors.newFixedThreadPool(4);

    private final Map<String, byte[]> assetCache = new HashMap<>();
    private String mode = "entertainment"; // 娱乐/钉钉 模式的服务端记忆状态
    private final ApkInstaller installer;
    private final BluetoothController bluetooth;
    private final WifiController wifi;
    private final ProvisioningHotspotController hotspot;

    RemoteHttpServer(Context ctx, MotouController ctrl, int port) {
        this.ctx = ctx.getApplicationContext();
        this.ctrl = ctrl;
        this.port = port;
        this.installer = new ApkInstaller(this.ctx);
        this.bluetooth = new BluetoothController(this.ctx);
        this.wifi = new WifiController(this.ctx);
        this.hotspot = ProvisioningHotspotController.get(this.ctx);
    }

    synchronized void start() throws IOException {
        if (running) return;
        server = new ServerSocket(port);
        server.setReuseAddress(true);
        running = true;
        acceptThread = new Thread(this::acceptLoop, "motou-http-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    synchronized void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (IOException ignore) {}
        bluetooth.close();
        pool.shutdownNow();
    }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket sock = server.accept();
                pool.execute(() -> handle(sock));
            } catch (IOException e) {
                if (running) {
                    try { Thread.sleep(200); } catch (InterruptedException ignore) { break; }
                }
            }
        }
    }

    private void handle(Socket sock) {
        try {
            sock.setSoTimeout(30000);
            InputStream in = sock.getInputStream();
            // 逐字节读到 \r\n\r\n 为止，之后的字节即请求体（保持二进制不被 Reader 破坏）
            ByteArrayOutputStream hb = new ByteArrayOutputStream();
            int c, state = 0;
            while ((c = in.read()) != -1) {
                hb.write(c);
                if (state == 0 && c == '\r') state = 1;
                else if (state == 1 && c == '\n') state = 2;
                else if (state == 2 && c == '\r') state = 3;
                else if (state == 3 && c == '\n') break;
                else state = (c == '\r') ? 1 : 0;
                if (hb.size() > 65536) break; // 防御超大请求头
            }
            String[] lines = new String(hb.toByteArray(), "UTF-8").split("\r\n");
            if (lines.length == 0 || lines[0].isEmpty()) { sock.close(); return; }
            String[] parts = lines[0].split(" ");
            String method = parts.length >= 1 ? parts[0] : "GET";
            String target = parts.length >= 2 ? parts[1] : "/";
            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int ci = lines[i].indexOf(':');
                if (ci > 0) headers.put(lines[i].substring(0, ci).trim().toLowerCase(),
                        lines[i].substring(ci + 1).trim());
            }
            String path = target, query = "";
            int q = target.indexOf('?');
            if (q >= 0) { path = target.substring(0, q); query = target.substring(q + 1); }

            route(sock.getOutputStream(), method, path, parseQuery(query), headers, in);
        } catch (Exception ignore) {
        } finally {
            try { sock.close(); } catch (IOException ignore) {}
        }
    }

    private void route(OutputStream out, String method, String path, Map<String, String> qs,
                       Map<String, String> headers, InputStream body) throws IOException {
        if (path.equals("/") || path.equals("/index.html")) {
            sendBytes(out, 200, "text/html; charset=utf-8", asset("remote.html"));
            return;
        }
        if (path.equals("/tools") || path.equals("/tools.html")) {
            sendBytes(out, 200, "text/html; charset=utf-8", asset("tools.html"));
            return;
        }
        if (path.equals("/settings") || path.equals("/settings.html")) {
            sendBytes(out, 200, "text/html; charset=utf-8", asset("settings.html"));
            return;
        }
        if (path.equals("/bluetooth")) {
            Map<String, String> params = formParams(method, qs, headers, body);
            sendJson(out, 200, bluetooth.handle(method, params));
            return;
        }
        if (path.equals("/wifi")) {
            Map<String, String> params = formParams(method, qs, headers, body);
            sendJson(out, 200, wifi.handle(method, params));
            return;
        }
        if (path.equals("/hotspot")) {
            Map<String, String> params = formParams(method, qs, headers, body);
            sendJson(out, 200, hotspot.handle(method, params));
            return;
        }
        if (path.equals("/key")) {
            String name = up(qs.get("name"));
            Integer code = KEYCODES.get(name);
            if (code == null) { sendJson(out, 400, "{\"ok\":false,\"error\":\"unknown key\"}"); return; }
            int st = ctrl.sendKeycode(code);
            sendJson(out, 200, "{\"ok\":" + (st == 200) + ",\"status\":" + st
                    + ",\"name\":\"" + name + "\",\"code\":" + code + "}");
            return;
        }
        if (path.equals("/code")) {
            int n;
            try { n = Integer.parseInt(qs.get("n")); }
            catch (Exception e) { sendJson(out, 400, "{\"ok\":false,\"error\":\"bad code\"}"); return; }
            if (n < 0 || n > 255) { sendJson(out, 400, "{\"ok\":false,\"error\":\"out of range\"}"); return; }
            int st = ctrl.sendKeycode(n);
            sendJson(out, 200, "{\"ok\":" + (st == 200) + ",\"status\":" + st + ",\"code\":" + n + "}");
            return;
        }
        if (path.equals("/app")) {
            String name = low(qs.get("name"));
            boolean ok = ctrl.launchApp(ctx, name);
            sendJson(out, 200, "{\"ok\":" + ok + ",\"app\":\"" + name + "\"}");
            return;
        }
        if (path.equals("/adb")) {
            // on-device 版无需 adb，作为服务健康探针恒返回 ok
            sendJson(out, 200, "{\"ok\":true,\"note\":\"on-device, adb not needed\"}");
            return;
        }
        if (path.equals("/mode")) {
            handleMode(out);
            return;
        }
        if (path.equals("/upload")) {
            if (!"POST".equalsIgnoreCase(method)) {
                sendJson(out, 405, "{\"ok\":false,\"error\":\"use POST\"}"); return;
            }
            long len = -1;
            try { len = Long.parseLong(headers.get("content-length")); } catch (Exception ignore) {}
            sendJson(out, 200, installer.saveAndInstall(body, len, qs.get("name")));
            return;
        }
        if (path.equals("/exec")) {
            String cmd = qs.get("cmd");
            if ((cmd == null || cmd.isEmpty()) && "POST".equalsIgnoreCase(method)) {
                cmd = readBody(headers, body);
            }
            sendJson(out, 200, runShell(cmd));
            return;
        }
        if (path.equals("/ls")) {
            sendJson(out, 200, listDir(qs.get("path")));
            return;
        }
        if (path.equals("/download")) {
            String p = qs.get("path");
            if (p == null || p.isEmpty()) { sendJson(out, 400, "{\"ok\":false,\"error\":\"no path\"}"); return; }
            sendFile(out, new File(p));
            return;
        }
        if (path.equals("/apps")) {
            sendJson(out, 200, listApps());
            return;
        }
        if (path.equals("/uninstall")) {
            sendJson(out, 200, uninstall(qs.get("pkg")));
            return;
        }
        if (path.equals("/put")) {
            if (!"POST".equalsIgnoreCase(method)) {
                sendJson(out, 405, "{\"ok\":false,\"error\":\"use POST\"}"); return;
            }
            String p = qs.get("path");
            if (p == null || p.isEmpty()) { sendJson(out, 400, "{\"ok\":false,\"error\":\"no path\"}"); return; }
            long len = -1;
            try { len = Long.parseLong(headers.get("content-length")); } catch (Exception ignore) {}
            sendJson(out, 200, putFile(p, body, len));
            return;
        }
        if (path.equals("/rm")) {
            sendJson(out, 200, deletePath(qs.get("path")));
            return;
        }
        if (path.equals("/reboot")) {
            // app uid 无 REBOOT 权限（svc/reboot 均不可用），改走系统权限的 SOAP privateReboot
            int st = ctrl.sendSetting("privateReboot", "");
            sendJson(out, 200, "{\"ok\":" + (st == 200) + ",\"status\":" + st + "}");
            return;
        }
        if (path.equals("/wallpaper")) {
            String img = qs.get("img");
            if (img != null && !img.isEmpty() && "GET".equalsIgnoreCase(method)) {
                sendWallpaperImage(out, img);
                return;
            }
            sendJson(out, 200, handleWallpaper(method, qs, headers, body));
            return;
        }
        if (path.equals("/launchapp")) {
            sendJson(out, 200, launchApp(qs.get("pkg")));
            return;
        }
        if (path.equals("/home")) {
            sendJson(out, 200, launchHome());
            return;
        }
        if (path.equals("/homeguard")) {
            // 旧开关改为只读策略说明：仅拦截桌面 MainActivity，不拦截同包投屏 Activity。
            sendJson(out, 200, "{\"ok\":true,\"enabled\":true,\"mutable\":false,"
                    + "\"mode\":\"launcher-only\","
                    + "\"guardedActivity\":\"com.yunos.tv.homeshell/.activity.MainActivity\","
                    + "\"castingActivitiesAllowed\":true}");
            return;
        }
        if (path.equals("/apptray")) {
            sendJson(out, 200, setTray(qs.get("pkg"), qs.get("hide")));
            return;
        }
        if (path.equals("/health")) {
            sendJson(out, 200, buildHealth());
            return;
        }
        sendJson(out, 404, "{\"ok\":false,\"error\":\"not found\"}");
    }

    private void handleMode(OutputStream out) throws IOException {
        String target = mode.equals("entertainment") ? "ding" : "entertainment";
        boolean ok;
        int st;
        String label;
        if (target.equals("ding")) {
            st = ctrl.sendSetting("privateStartDingMode", "");
            ok = st == 200;
            label = "娱乐 / 钉钉 模式 · 当前钉钉";
        } else {
            st = ctrl.sendKeycode(KEYCODES.get("HOME"));
            ok = st == 200;
            label = "娱乐 / 钉钉 模式 · 当前娱乐";
        }
        if (ok) mode = target;
        sendJson(out, 200, "{\"ok\":" + ok + ",\"mode\":\"" + mode
                + "\",\"label\":\"" + label + "\",\"status\":" + st + "}");
    }

    /**
     * 壁纸遥控接口：
     *   GET  /wallpaper                  → 当前模式 + 轮播图列表 {name,size}
     *   GET  /wallpaper?img=<name>       → 返回指定轮播图（image/jpeg，网页预览用）
     *   POST /wallpaper?mode=bing        → 切回随机 Bing 模式（立即换一张）
     *   POST /wallpaper?mode=custom      → 切到自定义多图轮播模式
     *   POST /wallpaper?action=next      → 当前模式下立即随机换一张
     *   POST /wallpaper?select=<name>    → 选中指定轮播图并切到 custom 模式
     *   POST /wallpaper?del=<name>       → 删除一张轮播图（删光后自动回落 bing）
     *   POST /wallpaper?url=<img>        → 下载 URL 图片加入轮播并切 custom
     *   POST /wallpaper  (图片二进制体) → 上传图片加入轮播并切 custom
     */
    private String handleWallpaper(String method, Map<String, String> qs,
                                   Map<String, String> headers, InputStream body) {
        try {
            String qmode = qs.get("mode");
            String action = qs.get("action");
            String url = qs.get("url");
            String del = qs.get("del");
            String select = qs.get("select");

            if ("bing".equalsIgnoreCase(qmode)) {
                Wallpaper.setMode(ctx, "bing");
                Wallpaper.notifyChanged(ctx, "next");
                return "{\"ok\":true,\"mode\":\"bing\"}";
            }
            if ("custom".equalsIgnoreCase(qmode)) {
                if (Wallpaper.listCustom(ctx).length == 0)
                    return "{\"ok\":false,\"error\":\"请先上传图片\"}";
                Wallpaper.setMode(ctx, "custom");
                Wallpaper.notifyChanged(ctx, "reload");
                return "{\"ok\":true,\"mode\":\"custom\"}";
            }
            if ("next".equalsIgnoreCase(action)) {
                Wallpaper.notifyChanged(ctx, "next");
                return "{\"ok\":true,\"mode\":\"" + jsonEsc(Wallpaper.mode(ctx))
                        + "\",\"action\":\"next\"}";
            }
            if (select != null && !select.isEmpty()) {
                if (!safeWpName(select)) return "{\"ok\":false,\"error\":\"bad name\"}";
                File f = Wallpaper.selectCustom(ctx, select);
                if (f == null) return "{\"ok\":false,\"error\":\"not found\"}";
                Wallpaper.setMode(ctx, "custom");
                Wallpaper.notifyChanged(ctx, "select");
                return wallpaperState();
            }
            if (del != null && !del.isEmpty()) {
                if (!safeWpName(del)) return "{\"ok\":false,\"error\":\"bad name\"}";
                File f = new File(Wallpaper.customDir(ctx), del);
                if (!f.exists()) return "{\"ok\":false,\"error\":\"not found\"}";
                f.delete();
                if (Wallpaper.listCustom(ctx).length == 0 && "custom".equals(Wallpaper.mode(ctx))) {
                    Wallpaper.setMode(ctx, "bing"); // 删光了：回落随机 Bing
                }
                Wallpaper.notifyChanged(ctx, "reload");
                return wallpaperState();
            }
            if (url != null && !url.isEmpty()) {
                File tmp = new File(ctx.getCacheDir(), "wp_upload.tmp");
                downloadUrl(url, tmp);
                Wallpaper.importOriginal(ctx, tmp);
                tmp.delete();
                Wallpaper.setMode(ctx, "custom");
                Wallpaper.notifyChanged(ctx, "reload");
                return wallpaperState();
            }
            if ("POST".equalsIgnoreCase(method)) {
                long len = -1;
                try { len = Long.parseLong(headers.get("content-length")); } catch (Exception ignore) {}
                if (len == 0) return "{\"ok\":false,\"error\":\"empty body\"}";
                File tmp = new File(ctx.getCacheDir(), "wp_upload.tmp");
                writeStream(body, tmp, len);
                Wallpaper.importOriginal(ctx, tmp);
                tmp.delete();
                Wallpaper.setMode(ctx, "custom");
                Wallpaper.notifyChanged(ctx, "reload");
                return wallpaperState();
            }
            // GET 状态 + 轮播图列表
            return wallpaperState();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"" + jsonEsc(String.valueOf(e.getMessage())) + "\"}";
        }
    }

    /** 壁纸状态 JSON：模式 + 当前图 + 轮播图列表。 */
    private String wallpaperState() {
        File[] fs = Wallpaper.listCustom(ctx);
        File current = Wallpaper.currentCustom(ctx);
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\":true,\"mode\":\"").append(jsonEsc(Wallpaper.mode(ctx)))
          .append("\",\"current\":\"").append(current == null ? "" : jsonEsc(current.getName()))
          .append("\",\"count\":").append(fs.length).append(",\"images\":[");
        for (int i = 0; i < fs.length; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"name\":\"").append(jsonEsc(fs[i].getName()))
              .append("\",\"size\":").append(fs[i].length()).append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    /** 轮播图文件名白名单校验，防路径穿越。 */
    private static boolean safeWpName(String n) {
        return Wallpaper.isCustomImageName(n);
    }

    /** 返回独立的小尺寸预览图，避免遥控页批量加载高分辨率原图。 */
    private void sendWallpaperImage(OutputStream out, String name) throws IOException {
        if (!safeWpName(name)) { sendJson(out, 400, "{\"ok\":false,\"error\":\"bad name\"}"); return; }
        File f = new File(Wallpaper.customDir(ctx), name);
        if (!f.exists() || !f.isFile()) { sendJson(out, 404, "{\"ok\":false,\"error\":\"not found\"}"); return; }
        File preview = Wallpaper.previewFile(ctx, f);
        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: " + Wallpaper.mimeType(preview) + "\r\n"
                + "Content-Length: " + preview.length() + "\r\n"
                + "Cache-Control: no-store\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes("UTF-8"));
        FileInputStream fis = new FileInputStream(preview);
        try {
            byte[] buf = new byte[16384];
            int n;
            while ((n = fis.read(buf)) != -1) out.write(buf, 0, n);
            out.flush();
        } finally { try { fis.close(); } catch (Exception ignore) {} }
    }

    private long downloadUrl(String url, File dest) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", "Mozilla/5.0");
        InputStream in = c.getInputStream();
        try {
            return writeStream(in, dest, -1);
        } finally {
            try { in.close(); } catch (Exception ignore) {}
            c.disconnect();
        }
    }

    /** 读取并缓存 assets 下的静态页面。 */
    private byte[] asset(String name) {
        byte[] cached = assetCache.get(name);
        if (cached != null) return cached;
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try {
            AssetManager am = ctx.getAssets();
            InputStream is = am.open(name);
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
            is.close();
        } catch (Exception e) {
            return ("<h1>" + name + " missing</h1>").getBytes();
        }
        byte[] b = bos.toByteArray();
        assetCache.put(name, b);
        return b;
    }

    /**
     * 通过 init 直接启动的本机 root daemon 执行命令。
     *
     * <p>daemon 使用 SO_PEERCRED 校验连接者必须是当前 com.motou.remote UID；
     * 不会在 daemon 缺失时静默降级成普通 app shell，避免管理命令看似成功实际无权限。</p>
     */
    private String runShell(String cmd) {
        if (cmd == null || cmd.trim().isEmpty())
            return "{\"ok\":false,\"error\":\"empty command\"}";
        RootCommandClient.Result result = RootCommandClient.execute(cmd);
        if (!result.rootTransport) {
            return "{\"ok\":false,\"root\":false,\"transport\":\"motou-rootd\""
                    + ",\"code\":127,\"cmd\":\"" + jsonEsc(cmd) + "\""
                    + ",\"error\":\"" + jsonEsc(result.error) + "\"}";
        }
        return "{\"ok\":" + (result.exitCode == 0)
                + ",\"root\":true,\"transport\":\"motou-rootd\""
                + ",\"code\":" + result.exitCode
                + ",\"timedOut\":" + result.timedOut()
                + ",\"truncated\":" + result.truncated()
                + ",\"cmd\":\"" + jsonEsc(cmd) + "\""
                + ",\"out\":\"" + jsonEsc(result.output) + "\"}";
    }

    /** 按 Content-Length 读取请求体为 UTF-8 文本（用于 POST 命令）。 */
    private static String readBody(Map<String, String> headers, InputStream body) {
        long len = -1;
        try { len = Long.parseLong(headers.get("content-length")); } catch (Exception ignore) {}
        if (len <= 0) return "";
        if (len > 1000000) len = 1000000;
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            long rem = len;
            int n;
            while (rem > 0 && (n = body.read(buf, 0, (int) Math.min(buf.length, rem))) != -1) {
                bos.write(buf, 0, n); rem -= n;
            }
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Exception e) { return ""; }
    }

    /** 合并 URL query 与 application/x-www-form-urlencoded 请求体，body 参数优先。 */
    private static Map<String, String> formParams(String method, Map<String, String> query,
                                                   Map<String, String> headers, InputStream body) {
        if (!"POST".equalsIgnoreCase(method)) return query;
        Map<String, String> merged = new HashMap<>(query);
        merged.putAll(parseQuery(readBody(headers, body)));
        return merged;
    }

    /** 列出目录内容（目录在前，名称排序）。 */
    private String listDir(String path) {
        if (path == null || path.isEmpty()) path = "/sdcard";
        File dir = new File(path);
        if (!dir.exists()) return "{\"ok\":false,\"error\":\"not found: " + jsonEsc(path) + "\"}";
        if (!dir.isDirectory()) return "{\"ok\":false,\"error\":\"not a directory\"}";
        File[] fs = dir.listFiles();
        if (fs == null) return "{\"ok\":false,\"error\":\"cannot read (permission?): " + jsonEsc(path) + "\"}";
        java.util.Arrays.sort(fs, (a, b) -> {
            if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
            return a.getName().compareToIgnoreCase(b.getName());
        });
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\":true,\"path\":\"").append(jsonEsc(dir.getAbsolutePath())).append("\"");
        File parent = dir.getParentFile();
        sb.append(",\"parent\":").append(parent == null ? "null"
                : ("\"" + jsonEsc(parent.getAbsolutePath()) + "\""));
        sb.append(",\"entries\":[");
        for (int i = 0; i < fs.length; i++) {
            File f = fs[i];
            if (i > 0) sb.append(',');
            sb.append("{\"name\":\"").append(jsonEsc(f.getName())).append("\",\"dir\":")
              .append(f.isDirectory()).append(",\"size\":").append(f.isFile() ? f.length() : 0).append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    /** 下载（以附件形式流式回传，不占内存）。 */
    private void sendFile(OutputStream out, File f) throws IOException {
        if (!f.exists() || !f.isFile()) { sendJson(out, 404, "{\"ok\":false,\"error\":\"not a file\"}"); return; }
        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/octet-stream\r\n"
                + "Content-Length: " + f.length() + "\r\n"
                + "Content-Disposition: attachment; filename=\"" + f.getName().replace("\"", "") + "\"\r\n"
                + "Cache-Control: no-store\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes("UTF-8"));
        FileInputStream fis = new FileInputStream(f);
        try {
            byte[] buf = new byte[16384];
            int n;
            while ((n = fis.read(buf)) != -1) out.write(buf, 0, n);
            out.flush();
        } finally { try { fis.close(); } catch (Exception ignore) {} }
    }

    /**
     * 列出可启动应用（口径与桌面托盘一致：CATEGORY_LAUNCHER + LEANBACK_LAUNCHER），
     * 含本应用自身（self=true，UI 禁用卸载），带中文名称与是否在桌面托盘隐藏。
     */
    private String listApps() {
        PackageManager pm = ctx.getPackageManager();
        java.util.Set<String> hidden = Wallpaper.hiddenPkgs(ctx);
        String self = ctx.getPackageName();
        java.util.Map<String, String> found = new java.util.LinkedHashMap<>();
        collectLaunchable(pm, Intent.CATEGORY_LAUNCHER, found);
        collectLaunchable(pm, Intent.CATEGORY_LEANBACK_LAUNCHER, found);
        java.util.List<Map.Entry<String, String>> list =
                new java.util.ArrayList<>(found.entrySet());
        java.util.Collections.sort(list, (a, b) ->
                a.getValue().compareToIgnoreCase(b.getValue()));
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"apps\":[");
        for (int i = 0; i < list.size(); i++) {
            Map.Entry<String, String> e = list.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"pkg\":\"").append(jsonEsc(e.getKey())).append("\",\"label\":\"")
              .append(jsonEsc(e.getValue()))
              .append("\",\"hidden\":").append(hidden.contains(e.getKey()))
              .append(",\"self\":").append(e.getKey().equals(self)).append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    /** 收集某启动类别下的可启动应用（pkg → label），去重合并到 found。 */
    private void collectLaunchable(PackageManager pm, String category,
                                  java.util.Map<String, String> found) {
        Intent q = new Intent(Intent.ACTION_MAIN);
        q.addCategory(category);
        for (ResolveInfo ri : pm.queryIntentActivities(q, 0)) {
            if (ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (pkg == null || found.containsKey(pkg)) continue;
            found.put(pkg, String.valueOf(ri.loadLabel(pm)));
        }
    }

    /**
     * 拉起本机魔投桌面（LauncherActivity）。
     * 本机系统 homeshell 占用了默认 HOME，API19 下第三方无法编程设为默认 HOME，
     * 故改用本应用自身 context 直接 startActivity 拉起桌面（不走会被 homeshell 抢占的 HOME 键）。
     */
    private String launchHome() {
        try {
            Intent i = new Intent(ctx, LauncherActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            ctx.startActivity(i);
            return "{\"ok\":true,\"home\":\"motou\"}";
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"" + jsonEsc(String.valueOf(e.getMessage())) + "\"}";
        }
    }

    /** 遥控端触发打开任意已安装应用（普通启动或 TV LEANBACK 启动）。 */
    private String launchApp(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "{\"ok\":false,\"error\":\"no pkg\"}";
        try {
            PackageManager pm = ctx.getPackageManager();
            Intent i = pm.getLaunchIntentForPackage(pkg);
            if (i == null) {
                Intent lean = new Intent(Intent.ACTION_MAIN);
                lean.addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
                lean.setPackage(pkg);
                List<ResolveInfo> ris = pm.queryIntentActivities(lean, 0);
                if (!ris.isEmpty()) {
                    i = new Intent(Intent.ACTION_MAIN);
                    i.addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
                    i.setClassName(pkg, ris.get(0).activityInfo.name);
                }
            }
            if (i == null) return "{\"ok\":false,\"error\":\"no launch intent\"}";
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            AppSwitcher.onAppLaunched(ctx, pkg);
            return "{\"ok\":true,\"pkg\":\"" + jsonEsc(pkg) + "\"}";
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"" + jsonEsc(String.valueOf(e.getMessage())) + "\"}";
        }
    }

    /** 设置某应用是否隐藏于桌面托盘，并通知启动器刷新。 */
    private String setTray(String pkg, String hide) {
        if (pkg == null || pkg.isEmpty()) return "{\"ok\":false,\"error\":\"no pkg\"}";
        boolean h = "true".equalsIgnoreCase(hide) || "1".equals(hide);
        Wallpaper.setHidden(ctx, pkg, h);
        Wallpaper.notifyApps(ctx);
        return "{\"ok\":true,\"pkg\":\"" + jsonEsc(pkg) + "\",\"hidden\":" + h + "}";
    }

    /** 自描述接口目录。保留旧的 method/path/params/desc，并补充机器可读的完整元数据。 */
    private String buildHealth() {
        // method, path, aliases(|), params, request, response, executor, mutates, desc, operations
        String[][] eps = {
            {"GET", "/", "/index.html", "", "无", "text/html; charset=utf-8", "app", "false",
                    "遥控主页", "读取页面"},
            {"GET", "/tools", "/tools.html", "", "无", "text/html; charset=utf-8", "app", "false",
                    "管理员工具页", "读取页面"},
            {"GET", "/settings", "/settings.html", "", "无", "text/html; charset=utf-8", "app", "false",
                    "蓝牙、Wi-Fi 与配网热点设置页", "读取页面"},
            {"GET/POST", "/bluetooth", "", "action,mac",
                    "GET 无参数读取状态；POST application/x-www-form-urlencoded，action 必填，设备操作需 mac",
                    "application/json", "system Bluetooth API + MediaTek profile manager", "true",
                    "特权进程直接配对并按设备类型连接；耳机/音箱走单活 A2DP（连接新耳机自动切换），鼠标/键盘/手柄/遥控器走 HID，未知类型拒绝误连",
                    "GET state；POST action=enable|disable|scan|pair|connect|disconnect|unpair|test；pair 成功后自动连接对应 Profile"},
            {"GET/POST", "/wifi", "",
                    "action,ssid,password,security,networkId,mode,ip,mask,gateway,dns1,dns2,proxyMode,proxyHost,proxyPort,proxyBypass,rollbackSeconds,token",
                    "GET 无参数读取状态；POST application/x-www-form-urlencoded；action=credentials 需 ssid+security 并返回该网络的已保存密码",
                    "application/json", "system Wi-Fi API", "true",
                    "Wi-Fi 扫描结果按 SSID+安全类型合并并保留最强 BSSID；支持已保存密码自动填入、连接、DHCP/静态 IPv4、掩码、网关、DNS、HTTP 代理及断网自动回滚；HTTP 无鉴权，credentials 会返回敏感凭据",
                    "GET state（networks 含 ssid,bssid,level,security,apCount,saved）；POST action=credentials|enable|disable|scan|connect|forget|dhcp|apply|confirm|rollback；credentials 返回 saved,passwordAvailable,password"},
            {"GET/POST", "/hotspot", "", "action",
                    "GET 读取常驻配网热点状态；POST application/x-www-form-urlencoded，action=enable|disable|restart",
                    "application/json", "Wi-Fi P2P GO + motou-rootd + p2p0 captive portal", "true",
                    "保活 connect_name + -pz 配网热点，固定密码 12345678；通配 DNS 与仅限 p2p0 的 HTTP 重定向触发系统配网门户；已有其它 P2P/Miracast 组时暂停且不覆盖",
                    "GET state；POST action=enable|disable|restart；返回热点状态、portalUrl、friendlyUrl、captivePortalReady、门户监听/规则及请求计数"},
            {"GET", "/key", "", "name", "query name，必填", "application/json", "device control SOAP", "true",
                    "发送预置遥控按键", "name=UP|DOWN|LEFT|RIGHT|OK|BACK|HOME|MENU|VOLUP|VOLDOWN|POWER"},
            {"GET", "/code", "", "n", "query n，必填，范围 0-255", "application/json", "device control SOAP", "true",
                    "发送原始 Android keycode", "发送 n"},
            {"GET", "/app", "", "name", "query name，必填", "application/json", "device control/app", "true",
                    "按预置别名启动应用", "name=smarttube|bilibili|dangbei"},
            {"GET", "/adb", "", "", "无", "application/json", "app", "false",
                    "兼容旧客户端的在机服务探针；不负责开启 ADB", "固定返回 on-device, adb not needed"},
            {"GET", "/mode", "", "", "无", "application/json", "device control SOAP/app", "true",
                    "在娱乐与钉钉模式间切换", "切换模式"},
            {"POST", "/upload", "", "name,body(apk)", "query name 可选；请求体为 APK 二进制",
                    "application/json", "app + system package installer", "true",
                    "保存 APK 并拉起系统安装器", "上传并请求安装"},
            {"GET/POST", "/exec", "", "cmd", "GET query cmd，或 POST text/plain UTF-8 命令体（最大读取 1MB）",
                    "application/json", "motou-rootd (uid=0)", "true",
                    "执行 root shell 命令；HTTP 层无鉴权，rootd 仅校验调用它的 MotouRemote UID",
                    "返回 ok,root,transport,code,timedOut,truncated,cmd,out"},
            {"GET", "/ls", "", "path", "query path 可选，默认 /sdcard", "application/json", "app filesystem", "false",
                    "列出目录，目录优先并按名称排序", "返回 path,parent,entries{name,dir,size}"},
            {"GET", "/download", "", "path", "query path，必填", "application/octet-stream", "app filesystem", "false",
                    "下载文件", "流式返回附件"},
            {"GET", "/apps", "", "", "无", "application/json", "package manager", "false",
                    "列出 Launcher/Leanback 可启动应用", "返回 apps{pkg,label,hidden,self}"},
            {"GET", "/uninstall", "", "pkg", "query pkg，必填", "application/json", "system package installer UI", "true",
                    "拉起系统卸载确认框；拒绝卸载 MotouRemote 自身", "请求卸载 pkg"},
            {"POST", "/put", "", "path,body", "query path，必填；请求体为文件内容",
                    "application/json", "app filesystem", "true", "上传文件并自动创建父目录", "返回 path,bytes"},
            {"GET", "/rm", "", "path", "query path，必填", "application/json", "app filesystem", "true",
                    "递归删除文件或目录；拒绝 /、/sdcard、/storage/emulated/0、/system、/data 等受保护根路径",
                    "递归删除 path"},
            {"GET", "/reboot", "", "", "无", "application/json", "device control SOAP", "true",
                    "通过 privateReboot 重启设备", "请求重启"},
            {"GET/POST", "/wallpaper", "", "mode,action,select,url,del,img,body",
                    "GET 读取状态或用 img 取预览；POST 可带 query 参数或图片二进制体",
                    "application/json 或 image/*", "app filesystem/wallpaper", "true",
                    "管理 Bing/自定义多图壁纸、轮播、上传、URL 导入、选择、删除和预览",
                    "GET state|img；POST mode=bing|custom，action=next，select，url，del，或图片 body"},
            {"GET", "/launchapp", "", "pkg", "query pkg，必填", "application/json", "package manager/app", "true",
                    "按包名启动普通或 Leanback 应用", "启动 pkg"},
            {"GET", "/home", "", "", "无", "application/json", "app", "true",
                    "显式拉起魔投桌面 LauncherActivity", "返回 home=motou"},
            {"GET", "/homeguard", "", "", "无；旧版 on 参数已忽略",
                    "application/json", "app", "false", "只读的前台策略；仅 HomeShell MainActivity 会切回魔投，DLNA/Miracast 投屏 Activity 均放行",
                    "返回 enabled=true,mutable=false,mode=launcher-only,guardedActivity,castingActivitiesAllowed"},
            {"GET", "/apptray", "", "pkg,hide", "query pkg 和 hide，必填", "application/json", "app", "true",
                    "设置应用是否隐藏于魔投桌面托盘", "hide=1|true 隐藏，否则显示"},
            {"GET", "/health", "", "", "无", "application/json", "app", "false",
                    "服务健康状态与完整接口自描述目录", "返回本 JSON"}
        };

        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\":true,\"service\":\"motou-remote\",\"schemaVersion\":5,\"port\":")
          .append(port).append(",\"binding\":\"0.0.0.0\",\"authentication\":\"none\"")
          .append(",\"package\":\"").append(jsonEsc(ctx.getPackageName())).append("\"")
          .append(",\"homePolicy\":\"motou-launcher-with-homeshell-casting\"")
          .append(",\"provisioningHotspot\":\"persistent-wifi-p2p-go\"")
          .append(",\"captivePortal\":\"automatic-p2p-only\"")
          .append(",\"rootTransport\":\"motou-rootd\",\"endpointCount\":")
          .append(eps.length)
          .append(",\"warning\":\"能访问本端口的客户端可调用所有接口，包括 /exec root 命令\"")
          .append(",\"endpoints\":[");
        for (int i = 0; i < eps.length; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"method\":\"").append(eps[i][0])
              .append("\",\"path\":\"").append(eps[i][1])
              .append("\",\"params\":\"").append(jsonEsc(eps[i][3]))
              .append("\",\"desc\":\"").append(jsonEsc(eps[i][8])).append('"')
              .append(",\"methods\":");
            appendJsonStringArray(sb, eps[i][0], "/");
            sb.append(",\"aliases\":");
            appendJsonStringArray(sb, eps[i][2], "\\|");
            sb.append(",\"request\":\"").append(jsonEsc(eps[i][4]))
              .append("\",\"response\":\"").append(jsonEsc(eps[i][5]))
              .append("\",\"executor\":\"").append(jsonEsc(eps[i][6]))
              .append("\",\"mutates\":").append(eps[i][7])
              .append(",\"operations\":\"").append(jsonEsc(eps[i][9])).append("\"}");
        }
        sb.append("]}");
        return sb.toString();
    }

    private static void appendJsonStringArray(StringBuilder sb, String values, String separator) {
        sb.append('[');
        if (values != null && !values.isEmpty()) {
            String[] parts = values.split(separator);
            for (int i = 0; i < parts.length; i++) {
                if (i > 0) sb.append(',');
                sb.append('"').append(jsonEsc(parts[i])).append('"');
            }
        }
        sb.append(']');
    }

    /** 卸载：无 DELETE_PACKAGES 权限无法静默，唯起系统卸载确认框。本应用自身禁止卸载。 */
    private String uninstall(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "{\"ok\":false,\"error\":\"no pkg\"}";
        if (pkg.equals(ctx.getPackageName()))
            return "{\"ok\":false,\"error\":\"本应用不可卸载\"}";
        try {
            Intent i = new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + pkg));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return "{\"ok\":true,\"pkg\":\"" + jsonEsc(pkg) + "\",\"note\":\"已在电视上弹出卸载确认，请确认\"}";
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"" + jsonEsc(String.valueOf(e.getMessage())) + "\"}";
        }
    }

    /** 上传：将请求体写入指定路径（自动建父目录）。 */
    private String putFile(String path, InputStream body, long len) {
        try {
            File f = new File(path);
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            long written = writeStream(body, f, len);
            return "{\"ok\":true,\"path\":\"" + jsonEsc(f.getAbsolutePath())
                    + "\",\"bytes\":" + written + "}";
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"" + jsonEsc(String.valueOf(e.getMessage())) + "\"}";
        }
    }

    private static long writeStream(InputStream in, File dst, long len) throws Exception {
        FileOutputStream fos = new FileOutputStream(dst);
        try {
            byte[] buf = new byte[16384];
            long total = 0;
            while (true) {
                int want = buf.length;
                if (len >= 0) { long rem = len - total; if (rem <= 0) break; if (rem < want) want = (int) rem; }
                int n = in.read(buf, 0, want);
                if (n == -1) break;
                fos.write(buf, 0, n); total += n;
            }
            fos.flush(); return total;
        } finally { try { fos.close(); } catch (Exception ignore) {} }
    }

    /** 删除文件或目录（递归），拒绝过浅的受保护根路径。 */
    private String deletePath(String path) {
        if (path == null || path.trim().isEmpty()) return "{\"ok\":false,\"error\":\"no path\"}";
        File f = new File(path);
        if (!f.exists()) return "{\"ok\":false,\"error\":\"not found\"}";
        String abs = f.getAbsolutePath();
        if (abs.equals("/") || abs.equals("/sdcard") || abs.equals("/storage/emulated/0")
                || abs.equals("/system") || abs.equals("/data"))
            return "{\"ok\":false,\"error\":\"refused: protected path\"}";
        boolean ok = deleteRecursive(f);
        return "{\"ok\":" + ok + ",\"path\":\"" + jsonEsc(abs) + "\"}";
    }

    private static boolean deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRecursive(k);
        }
        return f.delete();
    }

    private static String jsonEsc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.toString();
    }

    // ---- HTTP 响应工具 ----

    private void sendJson(OutputStream out, int status, String body) throws IOException {
        sendBytes(out, status, "application/json; charset=utf-8", body.getBytes("UTF-8"));
    }

    private void sendBytes(OutputStream out, int status, String ctype, byte[] body) throws IOException {
        String head = "HTTP/1.1 " + status + " " + reason(status) + "\r\n"
                + "Content-Type: " + ctype + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes("UTF-8"));
        out.write(body);
        out.flush();
    }

    private static String reason(int s) {
        switch (s) {
            case 200: return "OK";
            case 400: return "Bad Request";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            default:  return "OK";
        }
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> m = new HashMap<>();
        if (query == null || query.isEmpty()) return m;
        for (String kv : query.split("&")) {
            int i = kv.indexOf('=');
            if (i >= 0) m.put(kv.substring(0, i), urlDecode(kv.substring(i + 1)));
            else m.put(kv, "");
        }
        return m;
    }

    private static String urlDecode(String s) {
        try { return java.net.URLDecoder.decode(s, "UTF-8"); }
        catch (Exception e) { return s; }
    }

    private static String up(String s) { return s == null ? "" : s.toUpperCase(); }
    private static String low(String s) { return s == null ? "" : s.toLowerCase(); }
}
