package com.motou.remote;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;

import java.lang.reflect.Method;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;
import java.util.Map;

/**
 * 常驻首次配网热点。
 *
 * <p>原厂 HomeShell 的配网通道也是 Wi-Fi Direct Group Owner，而不是 SoftAP。
 * 这里沿用它的 SSID（connect_name + "-pz"）、固定密码 12345678 和
 * 192.168.49.1 网段，但由 MotouRemote 保活。已存在其它 P2P/Miracast 组时绝不
 * 删除或覆盖，避免为了配网破坏投屏。</p>
 */
final class ProvisioningHotspotController extends BroadcastReceiver
        implements WifiP2pManager.GroupInfoListener {

    private static final String TAG = "MotouHotspot";
    private static final String PREFS = "provisioning_hotspot";
    private static final String KEY_ENABLED = "enabled";
    private static final String PASSWORD = "12345678";
    private static final String DEFAULT_NAME = "MagicCast_V18";
    private static final String FALLBACK_ADDRESS = "192.168.49.1";
    private static final long START_DELAY_MS = 3000L;
    private static final long WATCHDOG_INTERVAL_MS = 15000L;
    private static final long CREATE_RETRY_MS = 5000L;

    private static volatile ProvisioningHotspotController instance;

    static ProvisioningHotspotController get(Context context) {
        if (instance == null) {
            synchronized (ProvisioningHotspotController.class) {
                if (instance == null) {
                    instance = new ProvisioningHotspotController(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private final Context context;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final SharedPreferences preferences;
    private final CaptivePortalController captivePortal = new CaptivePortalController();

    private volatile boolean started;
    private volatile boolean enabled;
    private volatile boolean active;
    private volatile boolean ownedGroup;
    private volatile boolean createInFlight;
    private volatile String status = "stopped";
    private volatile String actualSsid = "";
    private volatile String actualPassword = "";
    private volatile String p2pInterface = "";
    private volatile String p2pAddress = "";
    private volatile String lastError = "";
    private volatile long lastCheckedAt;
    private volatile long nextCreateAt;
    private volatile boolean passphraseVerificationInFlight;
    private volatile String verifiedPassphraseSsid = "";

    private WifiP2pManager manager;
    private WifiP2pManager.Channel channel;

    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            if (!started) return;
            if (enabled) inspectGroup();
            handler.postDelayed(this, WATCHDOG_INTERVAL_MS);
        }
    };

    private ProvisioningHotspotController(Context context) {
        this.context = context;
        this.preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.enabled = preferences.getBoolean(KEY_ENABLED, true);
    }

    synchronized void start() {
        if (started) return;
        started = true;
        status = enabled ? "starting" : "disabled";
        IntentFilter filter = new IntentFilter();
        filter.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION);
        filter.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        filter.addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION);
        try {
            context.registerReceiver(this, filter);
        } catch (Throwable t) {
            lastError = "register receiver: " + t;
        }
        initializeManager();
        captivePortal.start();
        handler.removeCallbacks(watchdog);
        handler.postDelayed(watchdog, START_DELAY_MS);
    }

    synchronized void stop() {
        if (!started) return;
        started = false;
        handler.removeCallbacks(watchdog);
        try {
            context.unregisterReceiver(this);
        } catch (Throwable ignore) {
        }
        captivePortal.stop();
        // 服务因低内存重启时不拆掉已建立的配网组，减少热点断档。
        status = enabled && active ? "active" : "stopped";
    }

    String handle(String method, Map<String, String> params) {
        String action = params == null ? null : params.get("action");
        if (!TextUtils.isEmpty(action)) {
            if (!"POST".equalsIgnoreCase(method)) {
                return "{\"ok\":false,\"error\":\"use POST for actions\"}";
            }
            if ("enable".equalsIgnoreCase(action)) {
                setEnabled(true);
            } else if ("disable".equalsIgnoreCase(action)) {
                setEnabled(false);
            } else if ("restart".equalsIgnoreCase(action)) {
                if (!enabled) return "{\"ok\":false,\"error\":\"hotspot disabled\"}";
                handler.post(new Runnable() {
                    @Override public void run() { restartOwnedGroup(); }
                });
            } else {
                return "{\"ok\":false,\"error\":\"unknown action\"}";
            }
        }
        return stateJson();
    }

    private void setEnabled(boolean value) {
        enabled = value;
        preferences.edit().putBoolean(KEY_ENABLED, value).apply();
        handler.post(new Runnable() {
            @Override public void run() {
                if (enabled) {
                    status = "starting";
                    nextCreateAt = 0L;
                    inspectGroup();
                } else {
                    status = "disabled";
                    disableOwnedGroup();
                }
            }
        });
    }

    private void initializeManager() {
        try {
            manager = (WifiP2pManager) context.getSystemService(Context.WIFI_P2P_SERVICE);
            if (manager == null) {
                status = "unavailable";
                lastError = "WifiP2pManager unavailable";
                return;
            }
            channel = manager.initialize(context, Looper.getMainLooper(),
                    new WifiP2pManager.ChannelListener() {
                        @Override public void onChannelDisconnected() {
                            channel = null;
                            active = false;
                            status = "channel-disconnected";
                            lastError = "P2P channel disconnected";
                            handler.postDelayed(new Runnable() {
                                @Override public void run() {
                                    if (started && enabled) {
                                        initializeManager();
                                        inspectGroup();
                                    }
                                }
                            }, CREATE_RETRY_MS);
                        }
                    });
        } catch (Throwable t) {
            status = "unavailable";
            lastError = "initialize: " + t;
            Log.e(TAG, "Unable to initialize Wi-Fi P2P", t);
        }
    }

    private void inspectGroup() {
        if (!started || !enabled) return;
        if (manager == null || channel == null) initializeManager();
        if (manager == null || channel == null) return;
        lastCheckedAt = System.currentTimeMillis();
        try {
            manager.requestGroupInfo(channel, this);
        } catch (Throwable t) {
            status = "inspect-failed";
            lastError = "requestGroupInfo: " + t;
        }
    }

    @Override
    public void onGroupInfoAvailable(WifiP2pGroup group) {
        if (!started || !enabled) return;
        if (group != null) {
            actualSsid = safe(group.getNetworkName());
            ownedGroup = matchesProvisioningSsid(actualSsid);
            active = ownedGroup;
            createInFlight = false;
            p2pInterface = findP2pInterface();
            p2pAddress = findP2pAddress();
            if (ownedGroup) {
                status = "active";
                captivePortal.activate(p2pInterface);
                // WifiP2pGroup 在这个厂商框架中保留随机初始值，真实 GO 密码以
                // wpa_supplicant p2p_get_passphrase 为准。
                if (!actualSsid.equals(verifiedPassphraseSsid)) verifyRuntimePassphrase(actualSsid);
            } else {
                captivePortal.deactivate();
                actualPassword = "";
                verifiedPassphraseSsid = "";
                status = "external-group";
                lastError = "another P2P/Miracast group is active; provisioning group paused";
            }
            return;
        }

        active = false;
        ownedGroup = false;
        actualSsid = "";
        actualPassword = "";
        p2pInterface = "";
        p2pAddress = "";
        verifiedPassphraseSsid = "";
        captivePortal.deactivate();
        if (createInFlight || SystemClock.elapsedRealtime() < nextCreateAt) return;
        createProvisioningGroup();
    }

    private void createProvisioningGroup() {
        if (!started || !enabled || manager == null || channel == null || createInFlight) return;
        createInFlight = true;
        status = "preparing";
        nextCreateAt = SystemClock.elapsedRealtime() + CREATE_RETRY_MS;
        final String ssid = expectedSsid();
        new Thread(new Runnable() {
            @Override public void run() {
                String cmd = "/system/bin/setprop dongle.P2PGO on\n"
                        + "/system/bin/setprop dongle.ssid " + shellQuote(ssid) + "\n"
                        + "/system/bin/setprop dongle.Passphrase " + PASSWORD;
                final RootCommandClient.Result result = RootCommandClient.execute(cmd);
                handler.post(new Runnable() {
                    @Override public void run() {
                        if (!started || !enabled) {
                            createInFlight = false;
                            return;
                        }
                        if (!result.rootTransport || result.exitCode != 0) {
                            createInFlight = false;
                            status = "property-failed";
                            lastError = result.rootTransport ? result.output : result.error;
                            return;
                        }
                        setDeviceNameThenCreate(ssid);
                    }
                });
            }
        }, "motou-hotspot-properties").start();
    }

    /** setDeviceName 在 API19 是厂商公开的 hidden API，用反射兼容标准 SDK 编译。 */
    private void setDeviceNameThenCreate(String ssid) {
        if (manager == null || channel == null) {
            createInFlight = false;
            return;
        }
        try {
            Method method = WifiP2pManager.class.getMethod("setDeviceName",
                    WifiP2pManager.Channel.class, String.class,
                    WifiP2pManager.ActionListener.class);
            method.invoke(manager, channel, ssid, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() { createGroupNow(); }
                @Override public void onFailure(int reason) {
                    // 厂商配置已持久化 device_name；即使 hidden API 被拒绝也继续建组。
                    lastError = "setDeviceName failed: " + reason;
                    createGroupNow();
                }
            });
        } catch (Throwable t) {
            lastError = "setDeviceName unavailable: " + t;
            createGroupNow();
        }
    }

    private void createGroupNow() {
        if (!started || !enabled || manager == null || channel == null) {
            createInFlight = false;
            return;
        }
        status = "creating";
        try {
            manager.createGroup(channel, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() {
                    createInFlight = false;
                    status = "waiting-group-info";
                    lastError = "";
                    handler.postDelayed(new Runnable() {
                        @Override public void run() { inspectGroup(); }
                    }, 1000L);
                }

                @Override public void onFailure(int reason) {
                    createInFlight = false;
                    status = "create-failed";
                    lastError = "createGroup failed: " + reason;
                    nextCreateAt = SystemClock.elapsedRealtime() + CREATE_RETRY_MS;
                }
            });
        } catch (Throwable t) {
            createInFlight = false;
            status = "create-failed";
            lastError = "createGroup: " + t;
        }
    }

    private void restartOwnedGroup() {
        if (!ownedGroup || manager == null || channel == null) {
            nextCreateAt = 0L;
            inspectGroup();
            return;
        }
        status = "restarting";
        active = false;
        captivePortal.deactivate();
        try {
            manager.removeGroup(channel, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() { scheduleCreateAfterRemoval(); }
                @Override public void onFailure(int reason) {
                    lastError = "removeGroup failed: " + reason;
                    scheduleCreateAfterRemoval();
                }
            });
        } catch (Throwable t) {
            lastError = "removeGroup: " + t;
            scheduleCreateAfterRemoval();
        }
    }

    private void scheduleCreateAfterRemoval() {
        ownedGroup = false;
        createInFlight = false;
        nextCreateAt = 0L;
        handler.postDelayed(new Runnable() {
            @Override public void run() { inspectGroup(); }
        }, 1000L);
    }

    private void disableOwnedGroup() {
        captivePortal.deactivate();
        new Thread(new Runnable() {
            @Override public void run() {
                RootCommandClient.execute("/system/bin/setprop dongle.P2PGO off");
            }
        }, "motou-hotspot-disable").start();
        if (!ownedGroup || manager == null || channel == null) {
            active = false;
            ownedGroup = false;
            return;
        }
        try {
            manager.removeGroup(channel, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() { clearDisabledState(); }
                @Override public void onFailure(int reason) {
                    lastError = "disable removeGroup failed: " + reason;
                    clearDisabledState();
                }
            });
        } catch (Throwable t) {
            lastError = "disable removeGroup: " + t;
            clearDisabledState();
        }
    }

    private void clearDisabledState() {
        active = false;
        ownedGroup = false;
        createInFlight = false;
        actualSsid = "";
        actualPassword = "";
        p2pInterface = "";
        p2pAddress = "";
        verifiedPassphraseSsid = "";
        captivePortal.deactivate();
        status = "disabled";
    }

    private void verifyRuntimePassphrase(final String ssid) {
        if (passphraseVerificationInFlight) return;
        passphraseVerificationInFlight = true;
        final String iface = TextUtils.isEmpty(p2pInterface) ? "p2p0" : p2pInterface;
        new Thread(new Runnable() {
            @Override public void run() {
                RootCommandClient.Result result = RootCommandClient.execute(
                        "/system/bin/wpa_cli -p/data/misc/wifi/sockets -i"
                                + safeInterface(iface) + " p2p_get_passphrase");
                final String passphrase = result.rootTransport && result.exitCode == 0
                        ? result.output.trim() : "";
                final String verifyError = !result.rootTransport ? result.error
                        : result.exitCode == 0 ? "" : result.output.trim();
                handler.post(new Runnable() {
                    @Override public void run() {
                        passphraseVerificationInFlight = false;
                        if (!active || !ssid.equals(actualSsid)) return;
                        if (PASSWORD.equals(passphrase)) {
                            actualPassword = passphrase;
                            verifiedPassphraseSsid = ssid;
                            lastError = "";
                        } else {
                            actualPassword = passphrase;
                            verifiedPassphraseSsid = "";
                            lastError = TextUtils.isEmpty(verifyError)
                                    ? "runtime passphrase mismatch" : verifyError;
                        }
                    }
                });
            }
        }, "motou-hotspot-passphrase").start();
    }

    @Override
    public void onReceive(Context ignored, Intent intent) {
        if (!started || !enabled || intent == null) return;
        if (WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION.equals(intent.getAction())) {
            int state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1);
            if (state != WifiP2pManager.WIFI_P2P_STATE_ENABLED) {
                active = false;
                status = "p2p-disabled";
                lastError = "Wi-Fi P2P disabled: " + state;
            }
        }
        handler.postDelayed(new Runnable() {
            @Override public void run() { inspectGroup(); }
        }, 500L);
    }

    private String expectedSsid() {
        String base = Settings.System.getString(context.getContentResolver(), "connect_name");
        if (TextUtils.isEmpty(base)) {
            base = Settings.System.getString(context.getContentResolver(), "device_name");
        }
        if (TextUtils.isEmpty(base)) base = DEFAULT_NAME;
        StringBuilder safe = new StringBuilder();
        for (int i = 0; i < base.length() && safe.length() < 24; i++) {
            char c = base.charAt(i);
            if (Character.isLetterOrDigit(c) || c == ' ' || c == '-' || c == '_'
                    || c == '(' || c == ')') safe.append(c);
            else safe.append('_');
        }
        return safe.toString() + "-pz";
    }

    private boolean matchesProvisioningSsid(String value) {
        if (TextUtils.isEmpty(value)) return false;
        String expected = expectedSsid();
        return value.equals(expected) || value.endsWith(expected) || value.contains(expected);
    }

    private static String findP2pAddress() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface network = interfaces.nextElement();
                if (!network.getName().startsWith("p2p") || !network.isUp()) continue;
                Enumeration<InetAddress> addresses = network.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    if (address instanceof Inet4Address && !address.isLoopbackAddress()) {
                        return address.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignore) {
        }
        return "";
    }

    private static String findP2pInterface() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface network = interfaces.nextElement();
                if (network.getName().startsWith("p2p") && network.isUp()) {
                    return network.getName();
                }
            }
        } catch (Throwable ignore) {
        }
        return "";
    }

    private String stateJson() {
        String address = TextUtils.isEmpty(p2pAddress) ? FALLBACK_ADDRESS : p2pAddress;
        return "{\"ok\":true,\"enabled\":" + enabled
                + ",\"active\":" + active
                + ",\"ownedGroup\":" + ownedGroup
                + ",\"persistent\":true"
                + ",\"transport\":\"wifi-p2p-go\""
                + ",\"status\":\"" + json(status) + "\""
                + ",\"ssid\":\"" + json(expectedSsid()) + "\""
                + ",\"actualSsid\":\"" + json(actualSsid) + "\""
                + ",\"password\":\"" + PASSWORD + "\""
                + ",\"actualPassword\":\"" + json(actualPassword) + "\""
                + ",\"interface\":\"" + json(p2pInterface) + "\""
                + ",\"address\":\"" + json(address + ":9999") + "\""
                + ",\"settingsPath\":\"/settings\""
                + ",\"captivePortalReady\":" + captivePortal.isReady()
                + ",\"captivePortalStatus\":\"" + json(captivePortal.getStatus()) + "\""
                + ",\"portalUrl\":\"" + json(CaptivePortalController.PORTAL_URL) + "\""
                + ",\"friendlyUrl\":\"" + json(CaptivePortalController.FRIENDLY_URL) + "\""
                + ",\"portalDnsListening\":" + captivePortal.dnsListening()
                + ",\"portalRedirectListening\":" + captivePortal.redirectListening()
                + ",\"portalRulesActive\":" + captivePortal.areRulesActive()
                + ",\"portalDnsQueries\":" + captivePortal.getDnsQueries()
                + ",\"portalHttpRedirects\":" + captivePortal.getHttpRedirects()
                + ",\"portalLastClientAt\":" + captivePortal.getLastClientAt()
                + ",\"portalError\":\"" + json(captivePortal.getLastError()) + "\""
                + ",\"lastCheckedAt\":" + lastCheckedAt
                + ",\"error\":\"" + json(lastError) + "\"}";
    }

    private static String shellQuote(String value) {
        return "'" + safe(value).replace("'", "'\\''") + "'";
    }

    private static String safeInterface(String value) {
        StringBuilder safe = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.') safe.append(c);
        }
        return safe.length() == 0 ? "p2p0" : safe.toString();
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static String json(String value) {
        return safe(value).replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\r", "\\r").replace("\n", "\\n");
    }
}
