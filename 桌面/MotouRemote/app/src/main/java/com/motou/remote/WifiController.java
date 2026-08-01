package com.motou.remote;

import android.content.Context;
import android.net.DhcpInfo;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** API 19/YunOS Wi-Fi 配置管理，包含 DHCP、静态 IPv4、DNS 和 HTTP 代理。 */
final class WifiController {
    private final WifiManager wifi;

    WifiController(Context context) {
        wifi = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
    }

    String handle(String method, Map<String, String> params) {
        if (wifi == null) return error("本机没有 Wi-Fi 服务");
        String action = value(params, "action");
        if (action.isEmpty()) return stateJson(null);
        if (!"POST".equalsIgnoreCase(method)) return error("Wi-Fi 修改操作必须使用 POST");
        try {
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
                return saveAndReconnect(current, "已切换到 DHCP，Wi-Fi 正在重连");
            }
            if ("apply".equals(action)) {
                WifiConfiguration current = currentConfiguration();
                if (current == null) return error("当前没有已连接的 Wi-Fi");
                boolean dhcp = "dhcp".equalsIgnoreCase(value(params, "mode"));
                applyIpAndProxy(current, params, dhcp);
                return saveAndReconnect(current, dhcp
                        ? "DHCP/代理设置已保存，Wi-Fi 正在重连"
                        : "静态网络设置已保存，设备地址可能发生变化");
            }
            if ("connect".equals(action)) return connect(params);
            if ("forget".equals(action)) {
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
        String ssid = value(params, "ssid");
        if (ssid.isEmpty() || ssid.length() > 32) throw new IllegalArgumentException("SSID 不能为空且不能超过 32 字符");
        String security = value(params, "security").toUpperCase();
        if (security.isEmpty()) security = "WPA_PSK";
        String password = value(params, "password");

        WifiConfiguration config = findConfiguration(ssid);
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
                config.wepKeys[0] = quote(password);
                config.wepTxKeyIndex = 0;
                config.allowedKeyManagement.clear();
                config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
                config.allowedAuthAlgorithms.set(WifiConfiguration.AuthAlgorithm.OPEN);
                config.allowedAuthAlgorithms.set(WifiConfiguration.AuthAlgorithm.SHARED);
            }
        } else {
            if (!existing && password.length() < 8) throw new IllegalArgumentException("WPA 密码至少 8 位");
            if (!password.isEmpty()) {
                config.preSharedKey = quote(password);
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

    private String saveAndReconnect(WifiConfiguration config, String message) {
        int id = wifi.updateNetwork(config);
        if (id < 0) return error("系统拒绝保存网络配置");
        boolean saved = wifi.saveConfiguration();
        wifi.disconnect();
        boolean enabled = wifi.enableNetwork(id, true);
        wifi.reconnect();
        return "{\"ok\":" + (saved && enabled) + ",\"message\":\"" + esc(message)
                + "\",\"networkId\":" + id + "}";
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

        List<ScanResult> scans = new ArrayList<>();
        try {
            List<ScanResult> found = wifi.getScanResults();
            if (found != null) scans.addAll(found);
        } catch (Throwable ignore) {}
        Collections.sort(scans, new Comparator<ScanResult>() {
            @Override public int compare(ScanResult a, ScanResult b) { return b.level - a.level; }
        });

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
                .append(",\"proxyBypass\":\"").append(esc(proxy.bypass)).append('"');
        if (message != null) json.append(",\"message\":\"").append(esc(message)).append('"');
        json.append(",\"networks\":[");
        int count = 0;
        for (ScanResult scan : scans) {
            if (scan.SSID == null || scan.SSID.isEmpty()) continue;
            if (count++ > 0) json.append(',');
            json.append("{\"ssid\":\"").append(esc(scan.SSID))
                    .append("\",\"bssid\":\"").append(esc(scan.BSSID))
                    .append("\",\"level\":").append(scan.level)
                    .append(",\"security\":\"").append(esc(security(scan.capabilities))).append("\"}");
            if (count >= 40) break;
        }
        return json.append("]}").toString();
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

    private WifiConfiguration findConfiguration(String ssid) {
        List<WifiConfiguration> configs = wifi.getConfiguredNetworks();
        if (configs != null) for (WifiConfiguration config : configs) {
            if (ssid.equals(unquote(config.SSID))) return config;
        }
        return null;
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

    private static String quote(String value) { return "\"" + value.replace("\"", "") + "\""; }
    private static String unquote(String value) {
        if (value == null || "<unknown ssid>".equals(value)) return "";
        return value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")
                ? value.substring(1, value.length() - 1) : value;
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
        return text.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r");
    }
    private static final class ProxyState {
        String mode = "NONE";
        String host = "";
        int port = 0;
        String bypass = "";
    }
}
