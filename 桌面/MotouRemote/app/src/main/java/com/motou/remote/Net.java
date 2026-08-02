package com.motou.remote;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;

/** 网络辅助：取本机局域网 IPv4，用于提示用户在手机浏览器打开的地址。 */
class Net {

    static String localIp(Context ctx) {
        String wlanIp = interfaceIpv4("wlan");
        Boolean wifiConnected = wifiConnected(ctx);

        // 只有系统确认 STA Wi-Fi 已连接时才显示 wlan0，避免断线后继续展示残留地址。
        if (Boolean.TRUE.equals(wifiConnected) && wlanIp != null) return wlanIp;

        // 没有上联 Wi-Fi 时，桌面必须指向始终可用于首次配网的 P2P 网关。
        String p2pIp = interfaceIpv4("p2p");
        if (p2pIp != null) return p2pIp;

        // 个别固件取不到 ConnectivityManager；此时保留基于接口地址的兼容回退。
        if (wifiConnected == null && wlanIp != null) return wlanIp;

        String privateFallback = null;
        String fallback = null;
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName();
                if (name.startsWith("wlan") || name.startsWith("p2p")) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a.isLoopbackAddress() || !(a instanceof Inet4Address)) continue;
                    String ip = a.getHostAddress();
                    if (isPrivate(ip) && privateFallback == null) privateFallback = ip;
                    if (fallback == null) fallback = ip;
                }
            }
        } catch (Exception ignore) {
        }
        if (privateFallback != null) return privateFallback;
        if (fallback != null) return fallback;
        return "127.0.0.1";
    }

    /** 返回指定接口名前缀的第一个有效 IPv4。 */
    private static String interfaceIpv4(String prefix) {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.getName().startsWith(prefix) || !ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress address = addrs.nextElement();
                    if (address instanceof Inet4Address && !address.isLoopbackAddress()) {
                        return address.getHostAddress();
                    }
                }
            }
        } catch (Exception ignore) {
        }
        return null;
    }

    /** null 表示固件没有提供连接状态，此时调用方使用接口地址兼容回退。 */
    private static Boolean wifiConnected(Context context) {
        if (context == null) return null;
        try {
            ConnectivityManager manager = (ConnectivityManager)
                    context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (manager == null) return null;
            NetworkInfo wifi = manager.getNetworkInfo(ConnectivityManager.TYPE_WIFI);
            return wifi != null && wifi.isConnected();
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static boolean isPrivate(String ip) {
        if (ip == null) return false;
        if (ip.startsWith("10.") || ip.startsWith("192.168.")) return true;
        if (!ip.startsWith("172.")) return false;
        int dot = ip.indexOf('.', 4);
        if (dot < 0) return false;
        try {
            int second = Integer.parseInt(ip.substring(4, dot));
            return second >= 16 && second <= 31;
        } catch (NumberFormatException ignore) {
            return false;
        }
    }
}
