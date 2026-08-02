package com.motou.remote;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Captive portal for the provisioning P2P group.
 *
 * <p>The stock netd/dnsmasq process still owns DHCP and port 53. Two rules that only match
 * packets entering the owned P2P interface redirect DNS to a small wildcard resolver and HTTP
 * to a redirect listener. Android, iOS and Windows therefore discover a captive portal even when
 * the box has no upstream network. wlan0 traffic and non-provisioning P2P groups are untouched.</p>
 */
final class CaptivePortalController {

    static final int DNS_PORT = 10053;
    static final int REDIRECT_PORT = 10080;
    static final String PORTAL_URL = "http://192.168.49.1:9999/settings";
    static final String FRIENDLY_URL = "http://motou.setup";

    private static final byte[] PORTAL_ADDRESS = new byte[] {
            (byte) 192, (byte) 168, 49, 1
    };

    private final ExecutorService ruleExecutor = Executors.newSingleThreadExecutor();

    private volatile boolean started;
    private volatile boolean rulesActive;
    private volatile String rulesInterface = "";
    private volatile String status = "stopped";
    private volatile String lastError = "";
    private volatile long dnsQueries;
    private volatile long httpRedirects;
    private volatile long lastClientAt;

    private volatile DatagramSocket dnsSocket;
    private volatile ServerSocket redirectServer;
    private boolean desiredActive;
    private String desiredInterface = "p2p0";
    private long generation;
    private boolean reconcileQueued;

    synchronized void start() {
        if (!started) started = true;
        ensureListenersLocked();
        if (!desiredActive) {
            status = listenersReadyLocked() ? "standby" : "listener-failed";
            if (listenersReadyLocked()) lastError = "";
        }
    }

    synchronized void stop() {
        started = false;
        desiredActive = false;
        generation++;
        status = "stopping";
        scheduleReconcileLocked();
        closeListenersLocked();
    }

    synchronized void activate(String iface) {
        if (!started) started = true;
        ensureListenersLocked();
        String safeIface = safeInterface(iface);
        if (desiredActive && safeIface.equals(desiredInterface) && rulesActive
                && listenersReadyLocked()) {
            return;
        }
        desiredActive = true;
        desiredInterface = safeIface;
        generation++;
        status = listenersReadyLocked() ? "installing" : "listener-failed";
        scheduleReconcileLocked();
    }

    synchronized void deactivate() {
        if (!desiredActive && !rulesActive && !reconcileQueued) {
            status = started && listenersReadyLocked() ? "standby" : "inactive";
            return;
        }
        desiredActive = false;
        generation++;
        status = "removing";
        scheduleReconcileLocked();
    }

    boolean isReady() {
        return started && dnsListening() && redirectListening() && rulesActive;
    }

    boolean areRulesActive() {
        return rulesActive;
    }

    boolean dnsListening() {
        DatagramSocket socket = dnsSocket;
        return socket != null && !socket.isClosed();
    }

    boolean redirectListening() {
        ServerSocket server = redirectServer;
        return server != null && !server.isClosed();
    }

    String getStatus() {
        return status;
    }

    String getLastError() {
        return lastError;
    }

    long getDnsQueries() {
        return dnsQueries;
    }

    long getHttpRedirects() {
        return httpRedirects;
    }

    long getLastClientAt() {
        return lastClientAt;
    }

    private void ensureListenersLocked() {
        if (!started) return;
        if (!dnsListening()) startDnsLocked();
        if (!redirectListening()) startRedirectLocked();
    }

    private boolean listenersReadyLocked() {
        return dnsListening() && redirectListening();
    }

    private void startDnsLocked() {
        DatagramSocket created = null;
        try {
            created = new DatagramSocket(null);
            final DatagramSocket socket = created;
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(DNS_PORT));
            socket.setSoTimeout(1000);
            dnsSocket = socket;
            Thread thread = new Thread(new Runnable() {
                @Override public void run() { dnsLoop(socket); }
            }, "motou-captive-dns");
            thread.setDaemon(true);
            thread.start();
        } catch (Throwable t) {
            if (created != null) created.close();
            dnsSocket = null;
            status = "listener-failed";
            lastError = "DNS listener: " + t;
        }
    }

    private void startRedirectLocked() {
        ServerSocket created = null;
        try {
            created = new ServerSocket();
            final ServerSocket server = created;
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(REDIRECT_PORT));
            redirectServer = server;
            Thread thread = new Thread(new Runnable() {
                @Override public void run() { redirectLoop(server); }
            }, "motou-captive-http");
            thread.setDaemon(true);
            thread.start();
        } catch (Throwable t) {
            if (created != null) {
                try { created.close(); } catch (IOException ignore) {}
            }
            redirectServer = null;
            status = "listener-failed";
            lastError = "HTTP redirect listener: " + t;
        }
    }

    private void closeListenersLocked() {
        DatagramSocket socket = dnsSocket;
        dnsSocket = null;
        if (socket != null) socket.close();
        ServerSocket server = redirectServer;
        redirectServer = null;
        if (server != null) {
            try { server.close(); } catch (IOException ignore) {}
        }
    }

    private void dnsLoop(DatagramSocket socket) {
        byte[] buffer = new byte[1500];
        while (started && dnsSocket == socket && !socket.isClosed()) {
            DatagramPacket request = new DatagramPacket(buffer, buffer.length);
            try {
                socket.receive(request);
                byte[] response = buildDnsResponse(request.getData(), request.getLength());
                if (response == null) continue;
                DatagramPacket reply = new DatagramPacket(response, response.length,
                        request.getAddress(), request.getPort());
                socket.send(reply);
                dnsQueries++;
                lastClientAt = System.currentTimeMillis();
            } catch (SocketTimeoutException ignore) {
            } catch (SocketException e) {
                if (socket.isClosed()) break;
                recordClientError("DNS socket: " + e);
            } catch (Throwable t) {
                recordClientError("DNS response: " + t);
            }
        }
    }

    private void redirectLoop(ServerSocket server) {
        while (started && redirectServer == server && !server.isClosed()) {
            Socket socket = null;
            try {
                socket = server.accept();
                socket.setSoTimeout(3000);
                boolean headOnly = readRequestIsHead(socket.getInputStream());
                sendPortalRedirect(socket.getOutputStream(), headOnly);
                httpRedirects++;
                lastClientAt = System.currentTimeMillis();
            } catch (SocketException e) {
                if (server.isClosed()) break;
                recordClientError("HTTP socket: " + e);
            } catch (Throwable t) {
                recordClientError("HTTP redirect: " + t);
            } finally {
                if (socket != null) {
                    try { socket.close(); } catch (IOException ignore) {}
                }
            }
        }
    }

    private synchronized void recordClientError(String message) {
        lastError = message;
    }

    private static boolean readRequestIsHead(InputStream input) throws IOException {
        ByteArrayOutputStream header = new ByteArrayOutputStream();
        int state = 0;
        while (header.size() < 8192) {
            int value = input.read();
            if (value < 0) break;
            header.write(value);
            if (state == 0 && value == '\r') state = 1;
            else if (state == 1 && value == '\n') state = 2;
            else if (state == 2 && value == '\r') state = 3;
            else if (state == 3 && value == '\n') break;
            else state = value == '\r' ? 1 : 0;
        }
        String request = new String(header.toByteArray(), "ISO-8859-1");
        return request.startsWith("HEAD ");
    }

    private static void sendPortalRedirect(OutputStream output, boolean headOnly) throws IOException {
        byte[] body = ("<!doctype html><html><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>魔投网络配置</title></head><body>"
                + "<p><a href=\"" + PORTAL_URL + "\">打开魔投网络配置</a></p>"
                + "</body></html>").getBytes("UTF-8");
        String header = "HTTP/1.1 302 Found\r\n"
                + "Location: " + PORTAL_URL + "\r\n"
                + "Content-Type: text/html; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store, no-cache, must-revalidate\r\n"
                + "Pragma: no-cache\r\n"
                + "Connection: close\r\n\r\n";
        output.write(header.getBytes("UTF-8"));
        if (!headOnly) output.write(body);
        output.flush();
    }

    private static byte[] buildDnsResponse(byte[] query, int length) throws IOException {
        if (query == null || length < 17) return null;
        int questionCount = u16(query, 4);
        if (questionCount < 1) return null;

        int offset = 12;
        while (offset < length) {
            int labelLength = query[offset] & 0xff;
            if (labelLength == 0) {
                offset++;
                break;
            }
            if ((labelLength & 0xc0) == 0xc0) {
                if (offset + 1 >= length) return null;
                offset += 2;
                break;
            }
            if (labelLength > 63 || offset + 1 + labelLength > length) return null;
            offset += 1 + labelLength;
        }
        if (offset + 4 > length) return null;
        int queryType = u16(query, offset);
        int queryClass = u16(query, offset + 2);
        int questionEnd = offset + 4;
        boolean answerIpv4 = queryClass == 1 && (queryType == 1 || queryType == 255);

        ByteArrayOutputStream response = new ByteArrayOutputStream(questionEnd + 16);
        response.write(query[0] & 0xff);
        response.write(query[1] & 0xff);
        response.write(0x81); // response + recursion desired
        response.write(0x80); // recursion available + no error
        writeU16(response, 1);
        writeU16(response, answerIpv4 ? 1 : 0);
        writeU16(response, 0);
        writeU16(response, 0);
        response.write(query, 12, questionEnd - 12);
        if (answerIpv4) {
            response.write(0xc0);
            response.write(0x0c);
            writeU16(response, 1); // A
            writeU16(response, 1); // IN
            response.write(new byte[] {0, 0, 0, 30}); // TTL 30 seconds
            writeU16(response, PORTAL_ADDRESS.length);
            response.write(PORTAL_ADDRESS);
        }
        return response.toByteArray();
    }

    private static int u16(byte[] value, int offset) {
        return ((value[offset] & 0xff) << 8) | (value[offset + 1] & 0xff);
    }

    private static void writeU16(ByteArrayOutputStream output, int value) {
        output.write((value >> 8) & 0xff);
        output.write(value & 0xff);
    }

    private void scheduleReconcileLocked() {
        if (reconcileQueued) return;
        reconcileQueued = true;
        ruleExecutor.execute(new Runnable() {
            @Override public void run() { reconcileRules(); }
        });
    }

    private void reconcileRules() {
        while (true) {
            final boolean wantActive;
            final boolean listenersReady;
            final String wantedInterface;
            final String previousInterface;
            final long snapshotGeneration;
            synchronized (this) {
                wantActive = desiredActive;
                listenersReady = listenersReadyLocked();
                wantedInterface = desiredInterface;
                previousInterface = rulesInterface;
                snapshotGeneration = generation;
            }

            RootCommandClient.Result result;
            if (wantActive && listenersReady) {
                result = RootCommandClient.execute(installRulesCommand(
                        previousInterface, wantedInterface));
            } else {
                result = RootCommandClient.execute(removeRulesCommand(
                        previousInterface, wantedInterface));
            }

            synchronized (this) {
                boolean success = result.rootTransport && result.exitCode == 0;
                if (wantActive && listenersReady && success) {
                    rulesActive = true;
                    rulesInterface = wantedInterface;
                    status = "ready";
                    lastError = "";
                } else if (!wantActive && success) {
                    rulesActive = false;
                    rulesInterface = "";
                    status = started && listenersReadyLocked() ? "standby" : "stopped";
                    lastError = "";
                } else if (wantActive && !listenersReady && success) {
                    // Rules have been removed so a dead listener can never black-hole clients.
                    rulesActive = false;
                    rulesInterface = "";
                    status = "listener-failed";
                    if (lastError.length() == 0) lastError = "portal listener unavailable";
                } else {
                    rulesActive = false;
                    status = listenersReady ? "rules-failed" : "listener-failed";
                    lastError = result.rootTransport ? result.output : result.error;
                }

                if (snapshotGeneration == generation) {
                    reconcileQueued = false;
                    return;
                }
            }
        }
    }

    private static String installRulesCommand(String previousIface, String wantedIface) {
        StringBuilder command = new StringBuilder();
        appendRemoveRules(command, previousIface);
        if (!safeInterface(previousIface).equals(safeInterface(wantedIface))) {
            appendRemoveRules(command, wantedIface);
        }
        String iface = safeInterface(wantedIface);
        command.append("/system/bin/iptables -t nat -I PREROUTING 1 -i ")
                .append(iface)
                .append(" -p tcp --dport 80 -j REDIRECT --to-ports ")
                .append(REDIRECT_PORT).append(" || exit 1\n");
        command.append("/system/bin/iptables -t nat -I PREROUTING 1 -i ")
                .append(iface)
                .append(" -p udp --dport 53 -j REDIRECT --to-ports ")
                .append(DNS_PORT)
                .append(" || { /system/bin/iptables -t nat -D PREROUTING -i ")
                .append(iface)
                .append(" -p tcp --dport 80 -j REDIRECT --to-ports ")
                .append(REDIRECT_PORT).append(" 2>/dev/null; exit 1; }");
        return command.toString();
    }

    private static String removeRulesCommand(String firstIface, String secondIface) {
        StringBuilder command = new StringBuilder();
        appendRemoveRules(command, firstIface);
        if (!safeInterface(firstIface).equals(safeInterface(secondIface))) {
            appendRemoveRules(command, secondIface);
        }
        return command.append("true").toString();
    }

    private static void appendRemoveRules(StringBuilder command, String value) {
        String iface = safeInterface(value);
        command.append("while /system/bin/iptables -t nat -D PREROUTING -i ")
                .append(iface)
                .append(" -p tcp --dport 80 -j REDIRECT --to-ports ")
                .append(REDIRECT_PORT).append(" 2>/dev/null; do :; done\n");
        command.append("while /system/bin/iptables -t nat -D PREROUTING -i ")
                .append(iface)
                .append(" -p udp --dport 53 -j REDIRECT --to-ports ")
                .append(DNS_PORT).append(" 2>/dev/null; do :; done\n");
    }

    private static String safeInterface(String value) {
        if (value == null || value.length() == 0) return "p2p0";
        StringBuilder safe = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.') safe.append(c);
        }
        return safe.length() == 0 ? "p2p0" : safe.toString();
    }
}
