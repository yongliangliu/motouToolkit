package com.motou.remote;

import android.content.Context;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;

/** 网络辅助：取本机局域网 IPv4，用于提示用户在手机浏览器打开的地址。 */
class Net {

    static String localIp(Context ctx) {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            String fallback = null;
            String p2pFallback = null;
            while (ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a.isLoopbackAddress() || !(a instanceof Inet4Address)) continue;
                    String ip = a.getHostAddress();
                    // 有上联 Wi-Fi 时优先显示 wlan0；只剩配网热点时才显示 P2P 网关。
                    if (ni.getName().startsWith("p2p")) {
                        if (p2pFallback == null) p2pFallback = ip;
                        continue;
                    }
                    // 优先返回常见局域网网段
                    if (ip.startsWith("192.168.") || ip.startsWith("10.")
                            || ip.startsWith("172.")) {
                        return ip;
                    }
                    if (fallback == null) fallback = ip;
                }
            }
            if (fallback != null) return fallback;
            if (p2pFallback != null) return p2pFallback;
        } catch (Exception ignore) {
        }
        return "127.0.0.1";
    }
}
