package com.motou.remote;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.text.TextUtils;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 魔投设备本地控制器（on-device 版）。
 *
 * 与原 remote_web.py 的差异：
 *   - 按键 / 键盘 / 模式：仍走 UPnP SOAP，但目标从「设备IP:7300」改为本机回环「127.0.0.1:7300」，
 *     因为本 App 与 MoTouKeyEvents/MoTouSettingService 运行在同一台盒子上。
 *   - 启动 App：不再依赖 adb `am start`，改用 Android 原生 startActivity(Intent)。
 */
class MotouController {

    // 魔投 UPnP/SOAP 服务(7300)只绑定在局域网网卡上，既不监听 127.0.0.1 也不监听 0.0.0.0，
    // 因此必须用盒子自己的局域网 IP 去连（盒子连自身 LAN IP 可通）。运行时动态解析以适配 DHCP 变化。
    private final Context ctx;
    private static final int DESC_PORT = 7300;
    private static final String DESC_PATH = "/motou/desc";

    private static final String KEY_SERVICE_TYPE = "urn:schemas-upnp-org:service:MoTouKeyEvents:1";
    private static final String KEY_ACTION = "SendClickEvent";
    private static final String DEFAULT_KEY_URL = "/motou/svc/upnp-org/MoTouKeyEvents/action";

    private static final String SET_SERVICE_TYPE = "urn:schemas-upnp-org:service:MoTouSettingService:1";
    private static final String SET_ACTION = "MoTouSettingEvents";
    private static final String DEFAULT_SET_URL = "/motou/svc/upnp-org/MoTouSettingService/action";

    // 启动组件（与 python 版一致，实测可用）
    private static final ComponentName SMARTTUBE = new ComponentName(
            "org.smarttube.beta",
            "com.liskovsoft.smartyoutubetv2.tv.ui.main.SplashActivity");
    private static final ComponentName BILIBILI = new ComponentName(
            "com.xiaodianshi.tv.yst",
            "com.xiaodianshi.tv.yst.ui.main.MainActivity");
    private static final ComponentName DANGBEI = new ComponentName(
            "com.dangbei.tvlauncher",
            "com.dangbei.launcher.ui.main.MainActivity");

    private volatile String keyUrl = DEFAULT_KEY_URL;
    private volatile String setUrl = DEFAULT_SET_URL;

    MotouController(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    /** 目标主机 = 盒子自身局域网 IP；无局域网时回退 127.0.0.1（此时本就无法遥控）。 */
    private String host() {
        return Net.localIp(ctx);
    }

    /** 从 /motou/desc 解析 KeyEvents / SettingService 的 controlURL；失败保持默认。 */
    void discoverUrls() {
        HttpURLConnection c = null;
        try {
            URL u = new URL("http", host(), DESC_PORT, DESC_PATH);
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            c.setRequestProperty("Connection", "close");
            String body = readAll(c.getInputStream());
            Matcher svc = Pattern.compile("<service>(.*?)</service>", Pattern.DOTALL).matcher(body);
            while (svc.find()) {
                String block = svc.group(1);
                Matcher m = Pattern.compile("<controlURL>(.*?)</controlURL>", Pattern.DOTALL).matcher(block);
                if (!m.find()) continue;
                String url = unescape(m.group(1).trim());
                if (block.contains("MoTouKeyEvents")) keyUrl = url;
                else if (block.contains("MoTouSettingService")) setUrl = url;
            }
        } catch (Exception ignore) {
            // 保持默认 controlURL
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 发送遥控 keycode（方向键/音量/电源/字符键都走这里）。返回 HTTP 状态码，异常返回 0。 */
    int sendKeycode(int code) {
        return soap(keyUrl, KEY_SERVICE_TYPE, KEY_ACTION, "<Key>" + code + "</Key>");
    }

    /** 发送 MoTouSettingService 指令（如钉钉模式）。 */
    int sendSetting(String cmd, String value) {
        String inner = "<cmd>" + escape(cmd) + "</cmd><value>" + escape(value) + "</value>";
        return soap(setUrl, SET_SERVICE_TYPE, SET_ACTION, inner);
    }

    private int soap(String controlUrl, String serviceType, String action, String inner) {
        HttpURLConnection c = null;
        try {
            String body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                    + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                    + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>"
                    + "<u:" + action + " xmlns:u=\"" + serviceType + "\">" + inner + "</u:" + action + ">"
                    + "</s:Body></s:Envelope>";
            byte[] payload = body.getBytes("UTF-8");

            URL u = new URL("http", host(), DESC_PORT, controlUrl);
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(6000);
            c.setReadTimeout(6000);
            c.setDoOutput(true);
            c.setRequestMethod("POST");
            c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
            c.setRequestProperty("SOAPAction", "\"" + serviceType + "#" + action + "\"");
            c.setRequestProperty("Connection", "close");
            OutputStream os = c.getOutputStream();
            os.write(payload);
            os.close();
            int status = c.getResponseCode();
            // 读掉响应体，便于连接复用/释放
            InputStream is = (status >= 400) ? c.getErrorStream() : c.getInputStream();
            if (is != null) readAll(is);
            return status;
        } catch (Exception e) {
            return 0;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 用原生 Intent 启动第三方 App，取代 adb am start。返回是否成功。 */
    boolean launchApp(Context ctx, String name) {
        ComponentName cn;
        if ("smarttube".equalsIgnoreCase(name)) cn = SMARTTUBE;
        else if ("bilibili".equalsIgnoreCase(name)) cn = BILIBILI;
        else if ("dangbei".equalsIgnoreCase(name)) cn = DANGBEI;
        else return false;
        try {
            Intent i = new Intent(Intent.ACTION_MAIN);
            i.addCategory(Intent.CATEGORY_LAUNCHER);
            i.setComponent(cn);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            ctx.startActivity(i);
            AppSwitcher.onAppLaunched(ctx, cn.getPackageName());
            return true;
        } catch (Exception e1) {
            // 组件直启失败时，退回按包名取默认启动 Intent
            try {
                Intent li = ctx.getPackageManager().getLaunchIntentForPackage(cn.getPackageName());
                if (li != null) {
                    li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(li);
                    AppSwitcher.onAppLaunched(ctx, cn.getPackageName());
                    return true;
                }
            } catch (Exception ignore) {
            }
            return false;
        }
    }

    private static String readAll(InputStream is) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
        is.close();
        return new String(bos.toByteArray(), "UTF-8");
    }

    private static String escape(String s) {
        if (TextUtils.isEmpty(s)) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String unescape(String s) {
        return s.replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&amp;", "&");
    }
}
