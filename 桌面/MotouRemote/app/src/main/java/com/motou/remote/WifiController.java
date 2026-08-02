package com.motou.remote;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.DhcpInfo;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.io.ByteArrayOutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** API 19/YunOS Wi-Fi 配置管理，包含 DHCP、静态 IPv4、DNS 和 HTTP 代理。 */
final class WifiController {
    static final String ACTION_ROLLBACK = "com.motou.remote.WIFI_CONFIG_ROLLBACK";
    static final String EXTRA_ROLLBACK_TOKEN = "rollbackToken";

    private static final String ROLLBACK_PREFS = "wifi_config_rollback";
    private static final String K_PENDING = "pending";
    private static final String K_TOKEN = "token";
    private static final String K_DEADLINE = "deadline";
    private static final String K_NETWORK_ID = "networkId";
    private static final String K_SSID = "ssid";
    private static final String K_MODE = "mode";
    private static final String K_IP = "ip";
    private static final String K_MASK = "mask";
    private static final String K_GATEWAY = "gateway";
    private static final String K_DNS1 = "dns1";
    private static final String K_DNS2 = "dns2";
    private static final String K_PROXY_MODE = "proxyMode";
    private static final String K_PROXY_HOST = "proxyHost";
    private static final String K_PROXY_PORT = "proxyPort";
    private static final String K_PROXY_BYPASS = "proxyBypass";
    private static final int DEFAULT_ROLLBACK_SECONDS = 60;
    private static final int VALIDATION_ATTEMPTS = 10;
    private static final long VALIDATION_INITIAL_DELAY_MS = 4_000L;
    private static final long VALIDATION_INTERVAL_MS = 2_000L;
    private static final Charset UTF_8 = Charset.forName("UTF-8");
    private static final String SUPPLICANT_CONFIG = "/data/misc/wifi/wpa_supplicant.conf";

    private final Context context;
    private final WifiManager wifi;

    WifiController(Context context) {
        this(context, true);
    }

    private WifiController(Context context, boolean resumeRollback) {
        this.context = context.getApplicationContext();
        wifi = (WifiManager) this.context.getSystemService(Context.WIFI_SERVICE);
        if (resumeRollback) resumePendingRollback(this.context);
    }

    synchronized String handle(String method, Map<String, String> params) {
        if (wifi == null) return error("本机没有 Wi-Fi 服务");
        String action = value(params, "action");
        if (action.isEmpty()) return stateJson(null);
        if (!"POST".equalsIgnoreCase(method)) return error("Wi-Fi 修改操作必须使用 POST");
        try {
            if ("credentials".equals(action)) return credentials(params);
            if ("confirm".equals(action)) return confirmPending(value(params, K_TOKEN));
            if ("rollback".equals(action)) {
                String token = value(params, K_TOKEN);
                return rollbackPending(context, token)
                        ? stateJson("已恢复修改前的网络配置，Wi-Fi 正在重连")
                        : error("没有可恢复的网络配置，或确认令牌不匹配");
            }
            if ("enable".equals(action)) {
                return stateJson(wifi.isWifiEnabled() || wifi.setWifiEnabled(true)
                        ? "正在开启 Wi-Fi" : "开启 Wi-Fi 失败");
            }
            if ("disable".equals(action)) {
                return stateJson(!wifi.isWifiEnabled() || wifi.setWifiEnabled(false)
                        ? "正在关闭 Wi-Fi" : "关闭 Wi-Fi 失败");
            }
            if ("scan".equals(action)) {
                if (!wifi.isWifiEnabled()) wifi.setWifiEnabled(true);
                return stateJson(wifi.startScan() ? "正在扫描 Wi-Fi" : "启动扫描失败");
            }
            if ("dhcp".equals(action)) {
                WifiConfiguration current = currentConfiguration();
                if (current == null) return error("当前没有已连接的 Wi-Fi");
                applyIpAndProxy(current, params, true);
                int result = saveAndReconnect(current);
                if (result < 0) return error("系统拒绝保存 DHCP 配置");
                clearPending(context);
                return stateJson("已切换到 DHCP，Wi-Fi 正在重连");
            }
            if ("apply".equals(action)) {
                if (isRollbackPending(context))
                    return error("上一次网络修改仍待确认，请先确认或恢复");
                WifiConfiguration current = currentConfiguration();
                if (current == null) return error("当前没有已连接的 Wi-Fi");
                NetworkSnapshot snapshot = captureSnapshot(current);
                boolean dhcp = "dhcp".equalsIgnoreCase(value(params, "mode"));
                applyIpAndProxy(current, params, dhcp);
                int rollbackSeconds = intValue(params, "rollbackSeconds",
                        DEFAULT_ROLLBACK_SECONDS);
                if (rollbackSeconds < 30 || rollbackSeconds > 300)
                    throw new IllegalArgumentException("自动恢复时间必须为 30-300 秒");
                String rollbackToken = beginRollback(snapshot, rollbackSeconds);
                int result = saveAndReconnect(current);
                if (result == -1) {
                    clearPending(context);
                    return error("系统拒绝保存网络配置");
                }
                if (result == -2)
                    return error("网络配置未完整保存；已安排自动恢复，请保持设备通电");
                startConnectivityValidation(rollbackToken, result,
                        ExpectedNetwork.from(params, dhcp));
                return stateJson((dhcp ? "DHCP/代理设置已应用" : "静态网络设置已应用")
                        + "；盒子正在自动验证网络，失败会恢复修改前配置");
            }
            if ("connect".equals(action)) {
                if (isRollbackPending(context))
                    return error("网络修改仍待确认，暂不能切换 Wi-Fi");
                return connect(params);
            }
            if ("forget".equals(action)) {
                if (isRollbackPending(context))
                    return error("网络修改仍待确认，暂不能忘记 Wi-Fi");
                int networkId = intValue(params, "networkId", -1);
                if (networkId < 0) return error("无效的网络 ID");
                boolean ok = wifi.removeNetwork(networkId) && wifi.saveConfiguration();
                return stateJson(ok ? "已忘记 Wi-Fi" : "忘记 Wi-Fi 失败");
            }
            return error("未知 Wi-Fi 操作");
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        } catch (Throwable t) {
            return error(t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private String connect(Map<String, String> params) throws Exception {
        String ssid = rawValue(params, "ssid");
        if (ssid.isEmpty() || ssid.length() > 32) throw new IllegalArgumentException("SSID 不能为空且不能超过 32 字符");
        String security = normalizeSecurity(value(params, "security"));
        if ("EAP".equals(security))
            throw new IllegalArgumentException("暂不支持企业级 EAP 网络");
        String password = rawValue(params, "password");

        WifiConfiguration config = findConfiguration(ssid, security);
        boolean existing = config != null;
        if (!existing) {
            config = new WifiConfiguration();
            config.SSID = quote(ssid);
        }
        if ("OPEN".equals(security)) {
            config.allowedKeyManagement.clear();
            config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
        } else if ("WEP".equals(security)) {
            if (!existing && password.isEmpty()) throw new IllegalArgumentException("WEP 网络需要密码");
            if (!password.isEmpty()) {
                config.wepKeys[0] = isRawWepKey(password) ? password : quote(password);
                config.wepTxKeyIndex = 0;
                config.allowedKeyManagement.clear();
                config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
                config.allowedAuthAlgorithms.set(WifiConfiguration.AuthAlgorithm.OPEN);
                config.allowedAuthAlgorithms.set(WifiConfiguration.AuthAlgorithm.SHARED);
            }
        } else {
            if (!existing && password.length() < 8) throw new IllegalArgumentException("WPA 密码至少 8 位");
            if (!password.isEmpty()) {
                config.preSharedKey = isRawWpaPsk(password) ? password : quote(password);
                config.allowedKeyManagement.clear();
                config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
            }
        }

        boolean dhcp = "dhcp".equalsIgnoreCase(value(params, "mode"))
                || value(params, "mode").isEmpty();
        applyIpAndProxy(config, params, dhcp);
        int id = existing ? wifi.updateNetwork(config) : wifi.addNetwork(config);
        if (id < 0) throw new IllegalArgumentException("系统拒绝保存 Wi-Fi 配置");
        wifi.saveConfiguration();
        wifi.disconnect();
        boolean enabled = wifi.enableNetwork(id, true);
        wifi.reconnect();
        return "{\"ok\":" + enabled + ",\"message\":\"正在连接 " + esc(ssid)
                + "\",\"networkId\":" + id + "}";
    }

    /**
     * 只返回用户点选的一个已保存网络的密码。查询结果不进入扫描列表或日志。
     * 部分 API 19 厂商框架会将 WifiConfiguration 密码替换为 "*"，此时通过本地
     * UID 校验的 motou-rootd 读取 supplicant 配置，仍只选取同 SSID + 安全类型的一项。
     */
    private String credentials(Map<String, String> params) {
        String ssid = rawValue(params, "ssid");
        if (ssid.isEmpty() || ssid.length() > 32)
            throw new IllegalArgumentException("SSID 不能为空且不能超过 32 字符");
        String security = normalizeSecurity(value(params, "security"));
        WifiConfiguration config = findConfiguration(ssid, security);
        boolean saved = config != null;
        String password = saved ? configurationPassword(config, security) : "";

        if (saved && password.isEmpty() && ("WPA_PSK".equals(security)
                || "WEP".equals(security))) {
            SupplicantCredential fallback = readSupplicantCredential(ssid, security);
            if (fallback != null) password = fallback.password;
        }
        boolean available = isUsablePassword(password);
        if (!available) password = "";
        return "{\"ok\":true,\"saved\":" + saved
                + ",\"passwordAvailable\":" + available
                + ",\"password\":\"" + esc(password) + "\"}";
    }

    private static String configurationPassword(WifiConfiguration config, String security) {
        String password = "";
        if ("WPA_PSK".equals(security)) {
            password = decodeConfigValue(config.preSharedKey);
        } else if ("WEP".equals(security) && config.wepKeys != null) {
            int index = config.wepTxKeyIndex;
            if (index >= 0 && index < config.wepKeys.length)
                password = decodeConfigValue(config.wepKeys[index]);
            if (!isUsablePassword(password)) {
                for (String key : config.wepKeys) {
                    String candidate = decodeConfigValue(key);
                    if (isUsablePassword(candidate)) {
                        password = candidate;
                        break;
                    }
                }
            }
        }
        return isUsablePassword(password) ? password : "";
    }

    /** 返回 networkId；-1=updateNetwork 拒绝，-2=保存或启用未完整成功。 */
    private int saveAndReconnect(WifiConfiguration config) {
        int id = wifi.updateNetwork(config);
        if (id < 0) return -1;
        boolean saved = wifi.saveConfiguration();
        wifi.disconnect();
        boolean enabled = wifi.enableNetwork(id, true);
        wifi.reconnect();
        return saved && enabled ? id : -2;
    }

    /**
     * 记录应用前的完整网络配置，并用 AlarmManager 安排自动恢复。即使 HTTP 连接因改 IP
     * 中断、应用进程被回收，系统仍会重新拉起接收器执行回滚。
     */
    private String beginRollback(NetworkSnapshot snapshot, int seconds) {
        String token = UUID.randomUUID().toString();
        long deadline = System.currentTimeMillis() + seconds * 1000L;
        SharedPreferences.Editor editor = rollbackPrefs(context).edit()
                .clear()
                .putBoolean(K_PENDING, true)
                .putString(K_TOKEN, token)
                .putLong(K_DEADLINE, deadline)
                .putInt(K_NETWORK_ID, snapshot.networkId)
                .putString(K_SSID, snapshot.ssid)
                .putString(K_MODE, snapshot.mode)
                .putString(K_IP, snapshot.ip)
                .putString(K_MASK, snapshot.mask)
                .putString(K_GATEWAY, snapshot.gateway)
                .putString(K_DNS1, snapshot.dns1)
                .putString(K_DNS2, snapshot.dns2)
                .putString(K_PROXY_MODE, snapshot.proxy.mode)
                .putString(K_PROXY_HOST, snapshot.proxy.host)
                .putInt(K_PROXY_PORT, snapshot.proxy.port)
                .putString(K_PROXY_BYPASS, snapshot.proxy.bypass);
        if (!editor.commit()) throw new IllegalStateException("无法保存网络回滚点");
        scheduleRollback(context, token, deadline);
        return token;
    }

    /**
     * 网页可能在重连时立即断开，因此由盒子本机判断网络是否可用：关联网络与 IP 必须正确，
     * 网关和 DNS 必须可达，手动代理还必须能建立 TCP 连接。连续两次成功后自动保留；
     * 在验证窗口内始终失败则自动恢复，完全不依赖网页发回确认。
     */
    private void startConnectivityValidation(final String token, final int networkId,
                                             final ExpectedNetwork expected) {
        Thread validator = new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(VALIDATION_INITIAL_DELAY_MS); }
                catch (InterruptedException ignored) { return; }
                int consecutiveSuccesses = 0;
                String lastFailure = "网络尚未就绪";
                for (int attempt = 1; attempt <= VALIDATION_ATTEMPTS; attempt++) {
                    if (!isPendingToken(context, token)) return;
                    lastFailure = connectivityFailure(networkId, expected);
                    if (lastFailure == null) {
                        consecutiveSuccesses++;
                        if (consecutiveSuccesses >= 2) {
                            clearPending(context);
                            Log.i(RemoteService.TAG,
                                    "Wi-Fi configuration auto-validated and kept: networkId="
                                            + networkId);
                            return;
                        }
                    } else {
                        consecutiveSuccesses = 0;
                        Log.w(RemoteService.TAG, "Wi-Fi validation attempt " + attempt
                                + " failed: " + lastFailure);
                    }
                    try { Thread.sleep(VALIDATION_INTERVAL_MS); }
                    catch (InterruptedException ignored) { return; }
                }
                if (isPendingToken(context, token)) {
                    Log.e(RemoteService.TAG, "Wi-Fi validation failed; automatic rollback: "
                            + lastFailure);
                    rollbackPending(context, token);
                }
            }
        }, "motou-wifi-validator");
        validator.setDaemon(true);
        validator.start();
    }

    /** 成功返回 null，否则返回可记录的失败原因。 */
    private String connectivityFailure(int networkId, ExpectedNetwork expected) {
        WifiInfo info = wifi.getConnectionInfo();
        if (info == null || info.getNetworkId() != networkId)
            return "Wi-Fi 尚未关联目标网络";
        String actualIp = intToIpv4(info.getIpAddress());
        if (actualIp.isEmpty()) return "尚未取得 IPv4 地址";
        if (!expected.ip.isEmpty() && !expected.ip.equals(actualIp))
            return "实际 IP 与设置值不一致: " + actualIp;

        DhcpInfo dhcp = wifi.getDhcpInfo();
        String gateway = expected.gateway;
        String dns = expected.dns1;
        if (dhcp != null) {
            if (gateway.isEmpty()) gateway = intToIpv4(dhcp.gateway);
            if (dns.isEmpty()) dns = intToIpv4(dhcp.dns1);
        }
        if (gateway.isEmpty() || !pingHost(gateway)) return "默认网关不可达: " + gateway;
        if (dns.isEmpty() || !queryDns(dns)) return "DNS 不可达: " + dns;
        if ("STATIC".equals(expected.proxyMode)
                && !connectTcp(expected.proxyHost, expected.proxyPort)) {
            return "HTTP 代理不可达: " + expected.proxyHost + ":" + expected.proxyPort;
        }
        return null;
    }

    private static boolean pingHost(String address) {
        Process process = null;
        try {
            process = new ProcessBuilder("/system/bin/ping", "-c", "1", "-W", "2", address)
                    .redirectErrorStream(true).start();
            final Process running = process;
            Thread killer = new Thread(new Runnable() {
                @Override public void run() {
                    try { Thread.sleep(3500L); running.destroy(); }
                    catch (InterruptedException ignore) {}
                }
            }, "motou-ping-timeout");
            killer.setDaemon(true);
            killer.start();
            int code = process.waitFor();
            killer.interrupt();
            return code == 0;
        } catch (Throwable t) {
            return false;
        } finally {
            if (process != null) try { process.destroy(); } catch (Throwable ignore) {}
        }
    }

    /** 向指定 DNS 发一个 example.com A 查询；NXDOMAIN 等有效应答也证明 DNS 可达。 */
    private static boolean queryDns(String server) {
        DatagramSocket socket = null;
        try {
            int id = (int) (System.nanoTime() & 0xffff);
            ByteArrayOutputStream query = new ByteArrayOutputStream(32);
            query.write((id >>> 8) & 0xff); query.write(id & 0xff);
            query.write(0x01); query.write(0x00); // recursion desired
            query.write(0x00); query.write(0x01); // one question
            query.write(new byte[6], 0, 6);
            byte[] example = "example".getBytes("US-ASCII");
            byte[] com = "com".getBytes("US-ASCII");
            query.write(example.length); query.write(example, 0, example.length);
            query.write(com.length); query.write(com, 0, com.length);
            query.write(0); query.write(0); query.write(1); query.write(0); query.write(1);
            byte[] request = query.toByteArray();

            socket = new DatagramSocket();
            socket.setSoTimeout(2000);
            InetAddress target = ipv4(server, "DNS");
            socket.send(new DatagramPacket(request, request.length, target, 53));
            byte[] response = new byte[512];
            DatagramPacket packet = new DatagramPacket(response, response.length);
            socket.receive(packet);
            return packet.getLength() >= 12
                    && (response[0] & 0xff) == ((id >>> 8) & 0xff)
                    && (response[1] & 0xff) == (id & 0xff);
        } catch (Throwable t) {
            return false;
        } finally {
            if (socket != null) socket.close();
        }
    }

    private static boolean connectTcp(String host, int port) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(host, port), 2000);
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try { socket.close(); } catch (Throwable ignore) {}
        }
    }

    private String confirmPending(String token) {
        SharedPreferences prefs = rollbackPrefs(context);
        if (!prefs.getBoolean(K_PENDING, false)) return error("当前没有待确认的网络修改");
        if (token.isEmpty() || !token.equals(prefs.getString(K_TOKEN, "")))
            return error("网络确认令牌不匹配");
        clearPending(context);
        return stateJson("网络配置已确认，不再自动恢复");
    }

    static void resumePendingRollback(Context context) {
        Context app = context.getApplicationContext();
        SharedPreferences prefs = rollbackPrefs(app);
        if (!prefs.getBoolean(K_PENDING, false)) return;
        String token = prefs.getString(K_TOKEN, "");
        long deadline = prefs.getLong(K_DEADLINE, System.currentTimeMillis());
        scheduleRollback(app, token, deadline);
    }

    static boolean rollbackPending(Context context, String expectedToken) {
        Context app = context.getApplicationContext();
        SharedPreferences prefs = rollbackPrefs(app);
        if (!prefs.getBoolean(K_PENDING, false)) return false;
        String token = prefs.getString(K_TOKEN, "");
        if (expectedToken != null && !expectedToken.equals(token))
            return false;

        NetworkSnapshot snapshot = NetworkSnapshot.from(prefs);
        WifiController controller = new WifiController(app, false);
        boolean restored = false;
        try {
            WifiConfiguration config = controller.findConfiguration(snapshot.networkId,
                    snapshot.ssid);
            if (config == null) throw new IllegalStateException("找不到原 Wi-Fi 配置");
            Map<String, String> values = snapshot.asParams();
            controller.applyIpAndProxy(config, values,
                    !"STATIC".equalsIgnoreCase(snapshot.mode));
            int result = controller.saveAndReconnect(config);
            restored = result >= 0;
            if (!restored) throw new IllegalStateException("系统拒绝恢复网络配置: " + result);
            clearPending(app);
            Log.i(RemoteService.TAG, "Wi-Fi configuration rollback completed for networkId="
                    + snapshot.networkId);
        } catch (Throwable t) {
            // 保留回滚点并在 30 秒后重试；设备恢复网络前不把失败误报为完成。
            long retry = System.currentTimeMillis() + 30_000L;
            prefs.edit().putLong(K_DEADLINE, retry).commit();
            scheduleRollback(app, token, retry);
            Log.e(RemoteService.TAG, "Wi-Fi configuration rollback failed; retry scheduled", t);
        }
        return restored;
    }

    private static void scheduleRollback(Context context, String token, long deadline) {
        AlarmManager alarm = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (alarm == null) return;
        long remaining = Math.max(500L, deadline - System.currentTimeMillis());
        alarm.set(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + remaining, rollbackIntent(context, token));
    }

    private static PendingIntent rollbackIntent(Context context, String token) {
        Intent intent = new Intent(context, WifiRollbackReceiver.class);
        intent.setAction(ACTION_ROLLBACK);
        intent.putExtra(EXTRA_ROLLBACK_TOKEN, token == null ? "" : token);
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private static void clearPending(Context context) {
        SharedPreferences prefs = rollbackPrefs(context);
        String token = prefs.getString(K_TOKEN, "");
        AlarmManager alarm = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (alarm != null) alarm.cancel(rollbackIntent(context, token));
        prefs.edit().clear().commit();
    }

    private static boolean isRollbackPending(Context context) {
        return rollbackPrefs(context).getBoolean(K_PENDING, false);
    }

    private static boolean isPendingToken(Context context, String token) {
        SharedPreferences prefs = rollbackPrefs(context);
        return prefs.getBoolean(K_PENDING, false)
                && token != null && token.equals(prefs.getString(K_TOKEN, ""));
    }

    private static SharedPreferences rollbackPrefs(Context context) {
        return context.getSharedPreferences(ROLLBACK_PREFS, Context.MODE_PRIVATE);
    }

    /** 读取当前有效配置，确保修改前存在一个可执行的恢复点。 */
    private NetworkSnapshot captureSnapshot(WifiConfiguration config) {
        WifiInfo info = wifi.getConnectionInfo();
        DhcpInfo dhcp = wifi.getDhcpInfo();
        NetworkSnapshot snapshot = new NetworkSnapshot();
        snapshot.networkId = config.networkId;
        snapshot.ssid = unquote(config.SSID);
        snapshot.mode = enumField(config, "ipAssignment", "DHCP").toUpperCase();
        snapshot.ip = info == null ? "" : intToIpv4(info.getIpAddress());
        snapshot.mask = dhcp == null ? "" : intToIpv4(dhcp.netmask);
        snapshot.gateway = dhcp == null ? "" : intToIpv4(dhcp.gateway);
        snapshot.dns1 = dhcp == null ? "" : intToIpv4(dhcp.dns1);
        snapshot.dns2 = dhcp == null ? "" : intToIpv4(dhcp.dns2);
        snapshot.proxy = readProxy(config);
        fillStaticSnapshotFromLinks(config, snapshot);
        if ("STATIC".equals(snapshot.mode)
                && (snapshot.ip.isEmpty() || snapshot.mask.isEmpty()
                || snapshot.gateway.isEmpty() || snapshot.dns1.isEmpty())) {
            throw new IllegalStateException("无法读取当前静态网络，已拒绝无回滚点的修改");
        }
        return snapshot;
    }

    /** YunOS 的 DhcpInfo 有时不回填静态字段，从 LinkProperties 补全。 */
    @SuppressWarnings("unchecked")
    private static void fillStaticSnapshotFromLinks(WifiConfiguration config,
                                                    NetworkSnapshot snapshot) {
        if (!"STATIC".equals(snapshot.mode)) return;
        try {
            Object links = WifiConfiguration.class.getField("linkProperties").get(config);
            if (links == null) return;
            Collection<Object> addresses = (Collection<Object>) links.getClass()
                    .getMethod("getLinkAddresses").invoke(links);
            if (addresses != null) for (Object link : addresses) {
                InetAddress address = (InetAddress) link.getClass().getMethod("getAddress")
                        .invoke(link);
                if (!(address instanceof Inet4Address)) continue;
                if (snapshot.ip.isEmpty()) snapshot.ip = address.getHostAddress();
                if (snapshot.mask.isEmpty()) {
                    int prefix = linkPrefixLength(link);
                    snapshot.mask = String.valueOf(prefix);
                }
                break;
            }
            Collection<Object> routes = (Collection<Object>) links.getClass()
                    .getMethod("getRoutes").invoke(links);
            if (routes != null && snapshot.gateway.isEmpty()) for (Object route : routes) {
                InetAddress gateway = (InetAddress) route.getClass().getMethod("getGateway")
                        .invoke(route);
                if (gateway instanceof Inet4Address && !gateway.isAnyLocalAddress()) {
                    snapshot.gateway = gateway.getHostAddress();
                    break;
                }
            }
            Collection<InetAddress> dnses = (Collection<InetAddress>) links.getClass()
                    .getMethod("getDnses").invoke(links);
            if (dnses != null) for (InetAddress dns : dnses) {
                if (!(dns instanceof Inet4Address)) continue;
                if (snapshot.dns1.isEmpty()) snapshot.dns1 = dns.getHostAddress();
                else if (snapshot.dns2.isEmpty()) snapshot.dns2 = dns.getHostAddress();
            }
        } catch (Throwable t) {
            Log.w(RemoteService.TAG, "Unable to read static LinkProperties rollback point", t);
        }
    }

    /** 更新 API19 的隐藏 WifiConfiguration 字段。 */
    private void applyIpAndProxy(WifiConfiguration config, Map<String, String> params,
                                 boolean dhcp) throws Exception {
        Field ipAssignment = WifiConfiguration.class.getField("ipAssignment");
        Field proxySettings = WifiConfiguration.class.getField("proxySettings");
        Field linkProperties = WifiConfiguration.class.getField("linkProperties");

        Object links = Class.forName("android.net.LinkProperties").newInstance();
        if (dhcp) {
            ipAssignment.set(config, enumValue(ipAssignment.getType(), "DHCP"));
        } else {
            String ipText = value(params, "ip");
            String gatewayText = value(params, "gateway");
            Inet4Address ip = ipv4(ipText, "IP 地址");
            Inet4Address gateway = ipv4(gatewayText, "默认网关");
            int prefix = prefixLength(value(params, "mask"));
            Inet4Address dns1 = ipv4(value(params, "dns1"), "DNS 1");
            String dns2Text = value(params, "dns2");
            Inet4Address dns2 = dns2Text.isEmpty() ? null : ipv4(dns2Text, "DNS 2");
            if (!sameSubnet(ip, gateway, prefix))
                throw new IllegalArgumentException("IP 地址与默认网关不在同一子网");

            Class<?> linkAddressClass = Class.forName("android.net.LinkAddress");
            Object linkAddress = linkAddressClass.getConstructor(InetAddress.class, int.class)
                    .newInstance(ip, prefix);
            invokeOneArg(links, "addLinkAddress", linkAddressClass, linkAddress);

            Class<?> routeClass = Class.forName("android.net.RouteInfo");
            Object route = newRoute(routeClass, gateway);
            invokeOneArg(links, "addRoute", routeClass, route);
            invokeOneArg(links, "addDns", InetAddress.class, dns1);
            if (dns2 != null) invokeOneArg(links, "addDns", InetAddress.class, dns2);
            ipAssignment.set(config, enumValue(ipAssignment.getType(), "STATIC"));
        }

        String proxyMode = value(params, "proxyMode").toUpperCase();
        if (proxyMode.isEmpty()) proxyMode = "NONE";
        if ("STATIC".equals(proxyMode)) {
            String host = value(params, "proxyHost");
            String bypass = value(params, "proxyBypass");
            int port = intValue(params, "proxyPort", -1);
            if (!host.matches("^[A-Za-z0-9._-]{1,253}$"))
                throw new IllegalArgumentException("代理服务器地址格式错误");
            if (port < 1 || port > 65535) throw new IllegalArgumentException("代理端口必须为 1-65535");
            if (!bypass.matches("^[A-Za-z0-9*.,_\\-]*$"))
                throw new IllegalArgumentException("代理绕过列表格式错误");
            Class<?> proxyClass = Class.forName("android.net.ProxyProperties");
            Object proxy = proxyClass.getConstructor(String.class, int.class, String.class)
                    .newInstance(host, port, bypass);
            invokeOneArg(links, "setHttpProxy", proxyClass, proxy);
            proxySettings.set(config, enumValue(proxySettings.getType(), "STATIC"));
        } else {
            proxySettings.set(config, enumValue(proxySettings.getType(), "NONE"));
        }
        linkProperties.set(config, links);
    }

    private String stateJson(String message) {
        WifiInfo info = wifi.getConnectionInfo();
        DhcpInfo dhcp = wifi.getDhcpInfo();
        WifiConfiguration config = currentConfiguration();
        String ssid = info == null ? "" : unquote(info.getSSID());
        String ip = info == null ? "" : intToIpv4(info.getIpAddress());
        String gateway = dhcp == null ? "" : intToIpv4(dhcp.gateway);
        String mask = dhcp == null ? "" : intToIpv4(dhcp.netmask);
        String dns1 = dhcp == null ? "" : intToIpv4(dhcp.dns1);
        String dns2 = dhcp == null ? "" : intToIpv4(dhcp.dns2);
        String mode = config == null ? "DHCP" : enumField(config, "ipAssignment", "DHCP");
        ProxyState proxy = config == null ? new ProxyState() : readProxy(config);
        if (config != null && "STATIC".equalsIgnoreCase(mode)) {
            NetworkSnapshot effective = new NetworkSnapshot();
            effective.mode = "STATIC";
            effective.ip = ip;
            effective.mask = mask;
            effective.gateway = gateway;
            effective.dns1 = dns1;
            effective.dns2 = dns2;
            fillStaticSnapshotFromLinks(config, effective);
            ip = effective.ip;
            mask = effective.mask;
            gateway = effective.gateway;
            dns1 = effective.dns1;
            dns2 = effective.dns2;
        }
        SharedPreferences rollback = rollbackPrefs(context);
        boolean rollbackPending = rollback.getBoolean(K_PENDING, false);
        String rollbackToken = rollbackPending ? rollback.getString(K_TOKEN, "") : "";
        long rollbackDeadline = rollbackPending ? rollback.getLong(K_DEADLINE, 0L) : 0L;
        long rollbackSeconds = rollbackPending
                ? Math.max(0L, (rollbackDeadline - System.currentTimeMillis() + 999L) / 1000L)
                : 0L;

        Map<String, ScanGroup> scanGroups = new HashMap<>();
        try {
            List<ScanResult> found = wifi.getScanResults();
            if (found != null) for (ScanResult scan : found) {
                if (scan == null || scan.SSID == null || scan.SSID.isEmpty()) continue;
                String security = security(scan.capabilities);
                String key = scan.SSID + "\u0000" + security;
                ScanGroup group = scanGroups.get(key);
                if (group == null) {
                    group = new ScanGroup(security);
                    scanGroups.put(key, group);
                }
                group.add(scan);
            }
        } catch (Throwable ignore) {}
        List<ScanGroup> scans = new ArrayList<>(scanGroups.values());
        Collections.sort(scans, new Comparator<ScanGroup>() {
            @Override public int compare(ScanGroup a, ScanGroup b) {
                int level = b.strongest.level - a.strongest.level;
                if (level != 0) return level;
                int name = a.strongest.SSID.compareToIgnoreCase(b.strongest.SSID);
                return name != 0 ? name : a.security.compareTo(b.security);
            }
        });
        Set<String> savedNetworks = configuredNetworkKeys();

        StringBuilder json = new StringBuilder();
        json.append("{\"ok\":true,\"enabled\":").append(wifi.isWifiEnabled())
                .append(",\"ssid\":\"").append(esc(ssid)).append('"')
                .append(",\"networkId\":").append(info == null ? -1 : info.getNetworkId())
                .append(",\"rssi\":").append(info == null ? -127 : info.getRssi())
                .append(",\"ip\":\"").append(ip).append('"')
                .append(",\"mask\":\"").append(mask).append('"')
                .append(",\"gateway\":\"").append(gateway).append('"')
                .append(",\"dns1\":\"").append(dns1).append('"')
                .append(",\"dns2\":\"").append(dns2).append('"')
                .append(",\"mode\":\"").append(esc(mode)).append('"')
                .append(",\"proxyMode\":\"").append(esc(proxy.mode)).append('"')
                .append(",\"proxyHost\":\"").append(esc(proxy.host)).append('"')
                .append(",\"proxyPort\":").append(proxy.port)
                .append(",\"proxyBypass\":\"").append(esc(proxy.bypass)).append('"')
                .append(",\"rollbackPending\":").append(rollbackPending)
                .append(",\"rollbackToken\":\"").append(esc(rollbackToken)).append('"')
                .append(",\"rollbackDeadline\":").append(rollbackDeadline)
                .append(",\"rollbackSeconds\":").append(rollbackSeconds);
        if (message != null) json.append(",\"message\":\"").append(esc(message)).append('"');
        json.append(",\"networks\":[");
        int count = 0;
        for (ScanGroup group : scans) {
            ScanResult scan = group.strongest;
            if (count++ > 0) json.append(',');
            json.append("{\"ssid\":\"").append(esc(scan.SSID))
                    .append("\",\"bssid\":\"").append(esc(scan.BSSID))
                    .append("\",\"level\":").append(scan.level)
                    .append(",\"security\":\"").append(esc(group.security))
                    .append("\",\"apCount\":").append(group.apCount())
                    .append(",\"saved\":")
                    .append(savedNetworks.contains(networkKey(scan.SSID, group.security)))
                    .append('}');
            if (count >= 40) break;
        }
        return json.append("]}").toString();
    }

    /** 同一 SSID + 安全类型只显示一次，BSSID 保留信号最强项并统计实际接入点数。 */
    private static final class ScanGroup {
        final String security;
        final Set<String> bssids = new HashSet<>();
        ScanResult strongest;

        ScanGroup(String security) { this.security = security; }

        void add(ScanResult scan) {
            if (scan.BSSID != null && !scan.BSSID.isEmpty())
                bssids.add(scan.BSSID.toUpperCase());
            if (strongest == null || scan.level > strongest.level) strongest = scan;
        }

        int apCount() { return Math.max(1, bssids.size()); }
    }

    private WifiConfiguration currentConfiguration() {
        WifiInfo info = wifi.getConnectionInfo();
        int id = info == null ? -1 : info.getNetworkId();
        List<WifiConfiguration> configs;
        try { configs = wifi.getConfiguredNetworks(); } catch (Throwable t) { return null; }
        if (configs != null) for (WifiConfiguration config : configs) {
            if (config.networkId == id) return config;
        }
        return null;
    }

    private WifiConfiguration findConfiguration(String ssid, String security) {
        List<WifiConfiguration> configs = wifi.getConfiguredNetworks();
        if (configs != null) for (WifiConfiguration config : configs) {
            if (ssid.equals(unquote(config.SSID))
                    && security.equals(configurationSecurity(config))) return config;
        }
        return null;
    }

    private Set<String> configuredNetworkKeys() {
        Set<String> keys = new HashSet<>();
        List<WifiConfiguration> configs;
        try { configs = wifi.getConfiguredNetworks(); } catch (Throwable t) { return keys; }
        if (configs != null) for (WifiConfiguration config : configs) {
            String ssid = unquote(config.SSID);
            if (!ssid.isEmpty()) keys.add(networkKey(ssid, configurationSecurity(config)));
        }
        return keys;
    }

    private WifiConfiguration findConfiguration(int networkId, String ssid) {
        List<WifiConfiguration> configs = wifi.getConfiguredNetworks();
        if (configs != null) for (WifiConfiguration config : configs) {
            if (config.networkId == networkId) return config;
        }
        if (configs != null) for (WifiConfiguration config : configs) {
            if (ssid.equals(unquote(config.SSID))) return config;
        }
        return null;
    }

    private SupplicantCredential readSupplicantCredential(String ssid, String security) {
        RootCommandClient.Result result = RootCommandClient.execute(
                "busybox cat " + SUPPLICANT_CONFIG + " 2>/dev/null");
        if (!result.rootTransport || result.exitCode != 0 || result.timedOut()
                || result.truncated()) return null;
        return parseSupplicantCredential(result.output, ssid, security);
    }

    /** 解析 wpa_supplicant.conf；调用方只获得目标网络，不暴露其它配置。 */
    private static SupplicantCredential parseSupplicantCredential(
            String contents, String ssid, String security) {
        SupplicantNetwork network = null;
        String[] lines = contents == null ? new String[0] : contents.split("\\r?\\n");
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (network == null) {
                if (line.matches("network\\s*=\\s*\\{")) network = new SupplicantNetwork();
                continue;
            }
            if ("}".equals(line)) {
                if (ssid.equals(network.ssid()) && security.equals(network.security())) {
                    String password = network.password(security);
                    if (isUsablePassword(password)) return new SupplicantCredential(password);
                }
                network = null;
                continue;
            }
            if (line.isEmpty() || line.startsWith("#")) continue;
            int separator = line.indexOf('=');
            if (separator <= 0) continue;
            network.put(line.substring(0, separator).trim(),
                    line.substring(separator + 1).trim());
        }
        return null;
    }

    private static final class SupplicantCredential {
        final String password;
        SupplicantCredential(String password) { this.password = password; }
    }

    private static final class SupplicantNetwork {
        private final Map<String, String> fields = new HashMap<>();

        void put(String key, String value) { fields.put(key, value); }

        String ssid() { return decodeSupplicantSsid(fields.get("ssid")); }

        String security() {
            String keyMgmt = rawField("key_mgmt").toUpperCase();
            if (keyMgmt.contains("WPA-EAP") || keyMgmt.contains("IEEE8021X")) return "EAP";
            if (!rawField("psk").isEmpty() || keyMgmt.contains("WPA-PSK")) return "WPA_PSK";
            for (int i = 0; i < 4; i++)
                if (!rawField("wep_key" + i).isEmpty()) return "WEP";
            return "OPEN";
        }

        String password(String security) {
            if ("WPA_PSK".equals(security))
                return decodeSupplicantSecret(fields.get("psk"));
            if (!"WEP".equals(security)) return "";
            int index = 0;
            try { index = Integer.parseInt(rawField("wep_tx_keyidx")); }
            catch (Throwable ignore) {}
            if (index < 0 || index > 3) index = 0;
            String password = decodeSupplicantSecret(fields.get("wep_key" + index));
            if (isUsablePassword(password)) return password;
            for (int i = 0; i < 4; i++) {
                password = decodeSupplicantSecret(fields.get("wep_key" + i));
                if (isUsablePassword(password)) return password;
            }
            return "";
        }

        private String rawField(String key) {
            String value = fields.get(key);
            return value == null ? "" : value.trim();
        }
    }

    private static ProxyState readProxy(WifiConfiguration config) {
        ProxyState state = new ProxyState();
        state.mode = enumField(config, "proxySettings", "NONE");
        try {
            Object links = WifiConfiguration.class.getField("linkProperties").get(config);
            Object proxy = links.getClass().getMethod("getHttpProxy").invoke(links);
            if (proxy != null) {
                state.host = String.valueOf(proxy.getClass().getMethod("getHost").invoke(proxy));
                state.port = (Integer) proxy.getClass().getMethod("getPort").invoke(proxy);
                Object bypass = proxy.getClass().getMethod("getExclusionList").invoke(proxy);
                state.bypass = bypass == null ? "" : String.valueOf(bypass);
            }
        } catch (Throwable ignore) {}
        return state;
    }

    private static Object newRoute(Class<?> routeClass, InetAddress gateway) throws Exception {
        try { return routeClass.getConstructor(InetAddress.class).newInstance(gateway); }
        catch (NoSuchMethodException ignored) {
            Class<?> linkAddress = Class.forName("android.net.LinkAddress");
            Constructor<?> c = routeClass.getConstructor(linkAddress, InetAddress.class);
            return c.newInstance(null, gateway);
        }
    }

    private static void invokeOneArg(Object target, String method, Class<?> type, Object value)
            throws Exception {
        Method m = target.getClass().getMethod(method, type);
        m.invoke(target, value);
    }

    /** AOSP API19 名为 getNetworkPrefixLength，部分厂商分支改成 getPrefixLength。 */
    private static int linkPrefixLength(Object linkAddress) throws Exception {
        try {
            return (Integer) linkAddress.getClass().getMethod("getNetworkPrefixLength")
                    .invoke(linkAddress);
        } catch (NoSuchMethodException ignored) {
            return (Integer) linkAddress.getClass().getMethod("getPrefixLength")
                    .invoke(linkAddress);
        }
    }

    private static Object enumValue(Class<?> type, String name) {
        Object[] constants = type.getEnumConstants();
        if (constants != null) for (Object value : constants) {
            if (name.equals(String.valueOf(value))) return value;
        }
        throw new IllegalArgumentException("系统不支持 " + name + " 网络模式");
    }

    private static String enumField(Object object, String name, String fallback) {
        try {
            Object value = object.getClass().getField(name).get(object);
            return value == null ? fallback : String.valueOf(value);
        } catch (Throwable ignore) { return fallback; }
    }

    private static Inet4Address ipv4(String value, String label) {
        try {
            if (!value.matches("^[0-9]{1,3}(\\.[0-9]{1,3}){3}$")) throw new Exception();
            InetAddress address = InetAddress.getByName(value);
            if (!(address instanceof Inet4Address) || !address.getHostAddress().equals(value)) {
                String[] input = value.split("\\.");
                String[] normalized = address.getHostAddress().split("\\.");
                for (int i = 0; i < 4; i++) if (Integer.parseInt(input[i]) != Integer.parseInt(normalized[i]))
                    throw new Exception();
            }
            return (Inet4Address) address;
        } catch (Throwable t) {
            throw new IllegalArgumentException(label + "格式错误");
        }
    }

    private static int prefixLength(String mask) {
        if (mask.matches("^[0-9]{1,2}$")) {
            int prefix = Integer.parseInt(mask);
            if (prefix >= 1 && prefix <= 32) return prefix;
        }
        Inet4Address address = ipv4(mask, "子网掩码");
        byte[] bytes = address.getAddress();
        int bits = 0;
        boolean zeroSeen = false;
        for (byte raw : bytes) {
            for (int i = 7; i >= 0; i--) {
                boolean one = ((raw >> i) & 1) == 1;
                if (zeroSeen && one) throw new IllegalArgumentException("子网掩码必须是连续位");
                if (one) bits++; else zeroSeen = true;
            }
        }
        if (bits == 0) throw new IllegalArgumentException("子网掩码不能为 0.0.0.0");
        return bits;
    }

    private static boolean sameSubnet(Inet4Address a, Inet4Address b, int prefix) {
        int av = bytesToInt(a.getAddress());
        int bv = bytesToInt(b.getAddress());
        int mask = prefix == 32 ? -1 : (int) (0xffffffffL << (32 - prefix));
        return (av & mask) == (bv & mask);
    }

    private static int bytesToInt(byte[] bytes) {
        return ((bytes[0] & 255) << 24) | ((bytes[1] & 255) << 16)
                | ((bytes[2] & 255) << 8) | (bytes[3] & 255);
    }

    private static String intToIpv4(int value) {
        if (value == 0) return "";
        return (value & 255) + "." + ((value >> 8) & 255) + "."
                + ((value >> 16) & 255) + "." + ((value >> 24) & 255);
    }

    private static String security(String capabilities) {
        String c = capabilities == null ? "" : capabilities.toUpperCase();
        if (c.contains("WEP")) return "WEP";
        if (c.contains("PSK")) return "WPA_PSK";
        if (c.contains("EAP")) return "EAP";
        return "OPEN";
    }

    private static String normalizeSecurity(String raw) {
        String security = raw == null ? "" : raw.trim().toUpperCase();
        if (security.isEmpty() || "WPA".equals(security) || "WPA2".equals(security)
                || "PSK".equals(security)) return "WPA_PSK";
        if ("WPA_PSK".equals(security) || "WEP".equals(security)
                || "OPEN".equals(security) || "EAP".equals(security)) return security;
        throw new IllegalArgumentException("不支持的 Wi-Fi 安全类型");
    }

    private static String configurationSecurity(WifiConfiguration config) {
        if (config.allowedKeyManagement != null) {
            if (config.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA_PSK))
                return "WPA_PSK";
            if (config.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA_EAP)
                    || config.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.IEEE8021X))
                return "EAP";
        }
        if (config.wepKeys != null) for (String key : config.wepKeys) {
            if (key != null && !key.isEmpty()) return "WEP";
        }
        if (config.allowedAuthAlgorithms != null
                && config.allowedAuthAlgorithms.get(WifiConfiguration.AuthAlgorithm.SHARED))
            return "WEP";
        return "OPEN";
    }

    private static String networkKey(String ssid, String security) {
        return ssid + "\u0000" + security;
    }

    private static boolean isRawWpaPsk(String password) {
        return password != null && password.matches("(?i)[0-9a-f]{64}");
    }

    private static boolean isRawWepKey(String password) {
        return password != null && (password.length() == 10 || password.length() == 26
                || password.length() == 58) && password.matches("(?i)[0-9a-f]+");
    }

    private static boolean isUsablePassword(String password) {
        if (password == null || password.isEmpty()) return false;
        String trimmed = password.trim();
        if (trimmed.isEmpty() || "PASSWORD_MASK".equalsIgnoreCase(trimmed)
                || "<masked>".equalsIgnoreCase(trimmed)) return false;
        for (int i = 0; i < trimmed.length(); i++)
            if (trimmed.charAt(i) != '*') return true;
        return false;
    }

    private static String decodeConfigValue(String value) {
        if (value == null) return "";
        String trimmed = value.trim();
        return trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")
                ? decodeQuotedValue(trimmed) : trimmed;
    }

    private static String decodeSupplicantSsid(String value) {
        if (value == null) return "";
        String trimmed = value.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\""))
            return decodeQuotedValue(trimmed);
        if (trimmed.length() >= 2 && (trimmed.length() & 1) == 0
                && trimmed.matches("(?i)[0-9a-f]+")) {
            byte[] bytes = new byte[trimmed.length() / 2];
            for (int i = 0; i < bytes.length; i++)
                bytes[i] = (byte) Integer.parseInt(trimmed.substring(i * 2, i * 2 + 2), 16);
            return new String(bytes, UTF_8);
        }
        return trimmed;
    }

    private static String decodeSupplicantSecret(String value) {
        if (value == null) return "";
        String trimmed = value.trim();
        return trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")
                ? decodeQuotedValue(trimmed) : trimmed;
    }

    private static String decodeQuotedValue(String quoted) {
        StringBuilder decoded = new StringBuilder();
        int end = quoted.length() - 1;
        for (int i = 1; i < end; i++) {
            char c = quoted.charAt(i);
            if (c != '\\' || i + 1 >= end) {
                decoded.append(c);
                continue;
            }
            char escaped = quoted.charAt(++i);
            if (escaped == 'n') decoded.append('\n');
            else if (escaped == 'r') decoded.append('\r');
            else if (escaped == 't') decoded.append('\t');
            else if (escaped == 'e') decoded.append((char) 27);
            else if (escaped == 'x' && i + 2 < end
                    && isHex(quoted.charAt(i + 1)) && isHex(quoted.charAt(i + 2))) {
                decoded.append((char) Integer.parseInt(quoted.substring(i + 1, i + 3), 16));
                i += 2;
            } else if (escaped >= '0' && escaped <= '7') {
                int value = escaped - '0';
                int count = 1;
                while (count < 3 && i + 1 < end) {
                    char next = quoted.charAt(i + 1);
                    if (next < '0' || next > '7') break;
                    value = value * 8 + (next - '0');
                    i++;
                    count++;
                }
                decoded.append((char) value);
            } else decoded.append(escaped);
        }
        return decoded.toString();
    }

    private static boolean isHex(char value) {
        return (value >= '0' && value <= '9') || (value >= 'a' && value <= 'f')
                || (value >= 'A' && value <= 'F');
    }

    private static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
    private static String unquote(String value) {
        if (value == null || "<unknown ssid>".equals(value)) return "";
        return decodeConfigValue(value);
    }
    private static String rawValue(Map<String, String> params, String key) {
        String value = params.get(key); return value == null ? "" : value;
    }
    private static String value(Map<String, String> params, String key) {
        String value = params.get(key); return value == null ? "" : value.trim();
    }
    private static int intValue(Map<String, String> params, String key, int fallback) {
        try { return Integer.parseInt(value(params, key)); } catch (Throwable t) { return fallback; }
    }
    private static String error(String message) {
        return "{\"ok\":false,\"error\":\"" + esc(message) + "\"}";
    }
    private static String esc(String text) {
        if (text == null) return "";
        StringBuilder escaped = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\') escaped.append("\\\\");
            else if (c == '"') escaped.append("\\\"");
            else if (c == '\b') escaped.append("\\b");
            else if (c == '\f') escaped.append("\\f");
            else if (c == '\n') escaped.append("\\n");
            else if (c == '\r') escaped.append("\\r");
            else if (c == '\t') escaped.append("\\t");
            else if (c < 0x20) {
                String hex = Integer.toHexString(c);
                escaped.append("\\u");
                for (int pad = hex.length(); pad < 4; pad++) escaped.append('0');
                escaped.append(hex);
            } else escaped.append(c);
        }
        return escaped.toString();
    }
    private static final class ProxyState {
        String mode = "NONE";
        String host = "";
        int port = 0;
        String bypass = "";
    }

    private static final class NetworkSnapshot {
        int networkId = -1;
        String ssid = "";
        String mode = "DHCP";
        String ip = "";
        String mask = "";
        String gateway = "";
        String dns1 = "";
        String dns2 = "";
        ProxyState proxy = new ProxyState();

        static NetworkSnapshot from(SharedPreferences prefs) {
            NetworkSnapshot value = new NetworkSnapshot();
            value.networkId = prefs.getInt(K_NETWORK_ID, -1);
            value.ssid = prefs.getString(K_SSID, "");
            value.mode = prefs.getString(K_MODE, "DHCP");
            value.ip = prefs.getString(K_IP, "");
            value.mask = prefs.getString(K_MASK, "");
            value.gateway = prefs.getString(K_GATEWAY, "");
            value.dns1 = prefs.getString(K_DNS1, "");
            value.dns2 = prefs.getString(K_DNS2, "");
            value.proxy.mode = prefs.getString(K_PROXY_MODE, "NONE");
            value.proxy.host = prefs.getString(K_PROXY_HOST, "");
            value.proxy.port = prefs.getInt(K_PROXY_PORT, 0);
            value.proxy.bypass = prefs.getString(K_PROXY_BYPASS, "");
            return value;
        }

        Map<String, String> asParams() {
            Map<String, String> params = new HashMap<>();
            params.put("mode", mode);
            params.put("ip", ip);
            params.put("mask", mask);
            params.put("gateway", gateway);
            params.put("dns1", dns1);
            params.put("dns2", dns2);
            params.put("proxyMode", proxy.mode);
            params.put("proxyHost", proxy.host);
            params.put("proxyPort", String.valueOf(proxy.port));
            params.put("proxyBypass", proxy.bypass);
            return params;
        }
    }

    private static final class ExpectedNetwork {
        String ip = "";
        String gateway = "";
        String dns1 = "";
        String proxyMode = "NONE";
        String proxyHost = "";
        int proxyPort = 0;

        static ExpectedNetwork from(Map<String, String> params, boolean dhcp) {
            ExpectedNetwork value = new ExpectedNetwork();
            if (!dhcp) {
                value.ip = WifiController.value(params, "ip");
                value.gateway = WifiController.value(params, "gateway");
                value.dns1 = WifiController.value(params, "dns1");
            }
            value.proxyMode = WifiController.value(params, "proxyMode").toUpperCase();
            if (value.proxyMode.isEmpty()) value.proxyMode = "NONE";
            if ("STATIC".equals(value.proxyMode)) {
                value.proxyHost = WifiController.value(params, "proxyHost");
                value.proxyPort = WifiController.intValue(params, "proxyPort", 0);
            }
            return value;
        }
    }
}
