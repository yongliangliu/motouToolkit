package com.motou.remote;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 遥控网页使用的蓝牙扫描、配对和 MediaTek A2DP/HID Profile 管理。 */
final class BluetoothController {
    private static final String PREFS = "bluetooth_settings";
    private static final String K_DESIRED_ENABLED = "desiredEnabled";
    private static final int MAX_RESTORE_ATTEMPTS = 8;
    private static final long RESTORE_RETRY_MS = 4_000L;
    private static final String PROFILE_SERVICE = "bluetooth_profile_manager";
    private static final String PROFILE_DESCRIPTOR = "android.bluetooth.IBluetoothProfileManager";
    private static final String PROFILE_A2DP = "Bluetooth_A2DP";
    private static final String PROFILE_HID = "Bluetooth_HID";
    private static final int INPUT_DEVICE_PROFILE = 4; // BluetoothProfile.INPUT_DEVICE (@hide)
    private static final int PROFILE_PRIORITY_ON = 100;
    private static final long HID_PROXY_FALLBACK_MS = 3_000L;
    private static final String TYPE_AUDIO = "audio";
    private static final String TYPE_MOUSE = "mouse";
    private static final String TYPE_KEYBOARD = "keyboard";
    private static final String TYPE_GAMEPAD = "gamepad";
    private static final String TYPE_REMOTE = "remote";
    private static final String TYPE_INPUT = "input";
    private static final String TYPE_UNKNOWN = "unknown";
    private static final int PROFILE_CONNECTED = BluetoothProfile.STATE_CONNECTED;

    private final Context context;
    private final BluetoothAdapter adapter;
    private final Map<String, DeviceRecord> discovered = new HashMap<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile BluetoothA2dp a2dp;
    private volatile BluetoothProfile hid;
    private volatile String pendingConnectMac;
    private volatile String pendingHidMac;
    private volatile boolean pendingHidDisconnect;
    private volatile ToneGenerator testTone;
    private boolean receiverRegistered;
    private boolean desiredRestoreScheduled;
    private int desiredRestoreAttempts;

    BluetoothController(Context context) {
        this.context = context.getApplicationContext();
        adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter != null) {
            IntentFilter filter = new IntentFilter();
            filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
            filter.addAction(BluetoothDevice.ACTION_FOUND);
            filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED);
            filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
            filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
            filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
            filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
            this.context.registerReceiver(receiver, filter);
            receiverRegistered = true;
            // 目标固件同时用资源开关控制 Config 和 manifest service；只有确认 ODEX
            // 已打补丁时才强制启用 A2DP。HFP 的禁用状态保持不变。
            SystemPackageController.configureBluetoothA2dpComponent(this.context);
            restoreDesiredAdapterState();
            adapter.getProfileProxy(this.context, profileListener, BluetoothProfile.A2DP);
            adapter.getProfileProxy(this.context, profileListener, INPUT_DEVICE_PROFILE);
        }
    }

    void close() {
        if (receiverRegistered) {
            try { context.unregisterReceiver(receiver); } catch (Throwable ignore) {}
            receiverRegistered = false;
        }
        if (adapter != null && adapter.isDiscovering()) adapter.cancelDiscovery();
        BluetoothA2dp proxy = a2dp;
        BluetoothProfile hidProxy = hid;
        a2dp = null;
        hid = null;
        if (adapter != null && proxy != null) {
            try { adapter.closeProfileProxy(BluetoothProfile.A2DP, proxy); }
            catch (Throwable ignore) {}
        }
        if (adapter != null && hidProxy != null) {
            try { adapter.closeProfileProxy(INPUT_DEVICE_PROFILE, hidProxy); }
            catch (Throwable ignore) {}
        }
        mainHandler.removeCallbacks(desiredAdapterRestore);
        mainHandler.removeCallbacks(hidProxyFallback);
        pendingHidMac = null;
        desiredRestoreScheduled = false;
        releaseTestTone();
    }

    String handle(String method, Map<String, String> params) {
        if (adapter == null) return error("本机没有蓝牙适配器");
        String action = value(params, "action");
        if (action.isEmpty()) return stateJson(null);
        if (!"POST".equalsIgnoreCase(method)) return error("蓝牙修改操作必须使用 POST");
        try {
            if ("enable".equals(action)) {
                rememberDesiredAdapterState(true);
                scheduleDesiredAdapterRestore(RESTORE_RETRY_MS);
                return stateJson(adapter.isEnabled() || adapter.enable() ? "正在开启蓝牙" : "开启蓝牙失败");
            }
            if ("disable".equals(action)) {
                rememberDesiredAdapterState(false);
                mainHandler.removeCallbacks(desiredAdapterRestore);
                desiredRestoreScheduled = false;
                desiredRestoreAttempts = 0;
                return stateJson(!adapter.isEnabled() || adapter.disable() ? "正在关闭蓝牙" : "关闭蓝牙失败");
            }
            if ("scan".equals(action)) {
                rememberDesiredAdapterState(true);
                if (!adapter.isEnabled()) adapter.enable();
                if (adapter.isDiscovering()) adapter.cancelDiscovery();
                synchronized (discovered) { discovered.clear(); }
                boolean ok = adapter.startDiscovery();
                return stateJson(ok ? "开始扫描，列表会自动刷新" : "启动扫描失败");
            }

            String mac = value(params, "mac").toUpperCase();
            if (!SystemPackageController.validMac(mac)) return error("蓝牙地址格式错误");
            BluetoothDevice device = adapter.getRemoteDevice(mac);
            if ("pair".equals(action)) {
                rememberDesiredAdapterState(true);
                String profile = profileForDevice(device);
                if (profile.isEmpty()) return unsupportedDevice(device);
                if (device.getBondState() == BluetoothDevice.BOND_BONDED) {
                    pendingConnectMac = null;
                    boolean ok = connectDevice(device, false);
                    return stateJson(ok ? connectMessage(device, false, true) : "无法提交连接命令");
                }
                pendingConnectMac = mac;
                boolean ok = pairDevice(device);
                if (!ok) pendingConnectMac = null;
                return stateJson(ok ? "正在配对" + deviceTypeLabel(device)
                        + "；成功后会通过 " + publicProfile(profile) + " 自动连接"
                        : "无法提交配对命令");
            }
            if ("connect".equals(action)) {
                rememberDesiredAdapterState(true);
                if (device.getBondState() != BluetoothDevice.BOND_BONDED)
                    return error("请先配对该设备");
                if (profileForDevice(device).isEmpty()) return unsupportedDevice(device);
                boolean ok = connectDevice(device, false);
                return stateJson(ok ? connectMessage(device, false, false) : "无法提交连接命令");
            }
            if ("test".equals(action)) {
                if (!PROFILE_A2DP.equals(profileForDevice(device)))
                    return error("声音测试只适用于 A2DP 耳机或音箱");
                if (profileState(device, PROFILE_A2DP) != BluetoothProfile.STATE_CONNECTED)
                    return error("请先连接该蓝牙耳机");
                playTestTone();
                return stateJson("正在耳机中播放两秒测试音；若未听到，请检查媒体音量");
            }
            if ("disconnect".equals(action)) {
                if (profileForDevice(device).isEmpty()) return unsupportedDevice(device);
                boolean ok = connectDevice(device, true);
                return stateJson(ok ? connectMessage(device, true, false) : "无法提交断开命令");
            }
            if ("unpair".equals(action)) {
                pendingConnectMac = null;
                boolean ok = unpairDevice(device);
                return stateJson(ok ? "正在取消配对" : "无法提交取消配对命令");
            }
            return error("未知蓝牙操作");
        } catch (Throwable t) {
            return error(String.valueOf(t.getMessage()));
        }
    }

    /**
     * 这版固件会在重启时把适配器重置为关闭。只在用户已经通过面板表达过选择后
     * 恢复期望状态；没有偏好记录时不擅自开启，显式“关闭”也不会被后台反向打开。
     */
    private void restoreDesiredAdapterState() {
        if (isDesiredAdapterEnabled() && !adapter.isEnabled())
            scheduleDesiredAdapterRestore(1500L);
    }

    private void rememberDesiredAdapterState(boolean enabled) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(K_DESIRED_ENABLED, enabled).commit();
    }

    private boolean isDesiredAdapterEnabled() {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return prefs.contains(K_DESIRED_ENABLED)
                && prefs.getBoolean(K_DESIRED_ENABLED, false);
    }

    /**
     * 固件在 BOOT_COMPLETED 前后还会二次强制关闭蓝牙，因此同时依靠延时重试和
     * ACTION_STATE_CHANGED。重试有上限，避免硬件故障时无限电源循环。
     */
    private void scheduleDesiredAdapterRestore(long delayMs) {
        if (desiredRestoreScheduled || adapter == null || adapter.isEnabled()
                || !isDesiredAdapterEnabled()) return;
        desiredRestoreScheduled = true;
        mainHandler.postDelayed(desiredAdapterRestore, delayMs);
    }

    private final Runnable desiredAdapterRestore = new Runnable() {
        @Override public void run() {
            desiredRestoreScheduled = false;
            if (adapter == null || !isDesiredAdapterEnabled()) return;
            if (adapter.isEnabled()) {
                desiredRestoreAttempts = 0;
                return;
            }
            if (desiredRestoreAttempts >= MAX_RESTORE_ATTEMPTS) {
                Log.e(RemoteService.TAG, "Bluetooth desired-state restore exhausted retries");
                return;
            }
            desiredRestoreAttempts++;
            try {
                boolean accepted = adapter.enable();
                Log.i(RemoteService.TAG, "Restoring user-requested Bluetooth enabled state; "
                        + "attempt=" + desiredRestoreAttempts + " accepted=" + accepted);
            } catch (Throwable t) {
                Log.w(RemoteService.TAG, "Unable to restore Bluetooth enabled state", t);
            }
            scheduleDesiredAdapterRestore(RESTORE_RETRY_MS);
        }
    };

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())) {
                int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE,
                        BluetoothAdapter.ERROR);
                if (state == BluetoothAdapter.STATE_ON) {
                    desiredRestoreAttempts = 0;
                    mainHandler.removeCallbacks(desiredAdapterRestore);
                    desiredRestoreScheduled = false;
                    if (a2dp == null)
                        adapter.getProfileProxy(BluetoothController.this.context, profileListener,
                                BluetoothProfile.A2DP);
                    if (hid == null)
                        adapter.getProfileProxy(BluetoothController.this.context, profileListener,
                                INPUT_DEVICE_PROFILE);
                } else if (state == BluetoothAdapter.STATE_OFF && isDesiredAdapterEnabled()) {
                    scheduleDesiredAdapterRestore(RESTORE_RETRY_MS);
                }
            }
            BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            if (device != null) {
                short rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE);
                remember(device, rssi);
            }
            if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(intent.getAction())
                    && device != null
                    && device.getBondState() == BluetoothDevice.BOND_BONDED
                    && device.getAddress().equalsIgnoreCase(pendingConnectMac)) {
                pendingConnectMac = null;
                connectDevice(device, false);
            }
        }
    };

    private final BluetoothProfile.ServiceListener profileListener =
            new BluetoothProfile.ServiceListener() {
        @Override public void onServiceConnected(int profile, BluetoothProfile proxy) {
            if (profile == BluetoothProfile.A2DP && proxy instanceof BluetoothA2dp) {
                a2dp = (BluetoothA2dp) proxy;
                Log.i(RemoteService.TAG, "Bluetooth A2DP profile proxy connected");
            } else if (profile == INPUT_DEVICE_PROFILE) {
                hid = proxy;
                Log.i(RemoteService.TAG, "Bluetooth HID input profile proxy connected: "
                        + proxy.getClass().getName());
                mainHandler.removeCallbacks(hidProxyFallback);
                String mac = pendingHidMac;
                boolean disconnect = pendingHidDisconnect;
                pendingHidMac = null;
                if (mac != null) {
                    BluetoothDevice device = adapter.getRemoteDevice(mac);
                    boolean ok = invokeHidProfile(proxy, device, disconnect);
                    if (!ok) submitVendorHid(mac, disconnect);
                }
            }
        }

        @Override public void onServiceDisconnected(int profile) {
            if (profile == BluetoothProfile.A2DP) {
                a2dp = null;
                Log.w(RemoteService.TAG, "Bluetooth A2DP profile proxy disconnected");
            } else if (profile == INPUT_DEVICE_PROFILE) {
                hid = null;
                Log.w(RemoteService.TAG, "Bluetooth HID input profile proxy disconnected");
            }
        }
    };

    private boolean connectAudio(String mac, boolean disconnect) {
        if (!SystemPackageController.validMac(mac)) return false;
        if (adapter.isDiscovering()) adapter.cancelDiscovery();
        BluetoothDevice device = adapter.getRemoteDevice(mac);
        BluetoothA2dp proxy = a2dp;
        if (proxy != null) {
            try {
                int state = proxy.getConnectionState(device);
                if ((!disconnect && (state == BluetoothProfile.STATE_CONNECTED
                        || state == BluetoothProfile.STATE_CONNECTING))
                        || (disconnect && state == BluetoothProfile.STATE_DISCONNECTED)) return true;
                Method method = proxy.getClass().getMethod(
                        disconnect ? "disconnect" : "connect", BluetoothDevice.class);
                Object result = method.invoke(proxy, device);
                if (!(result instanceof Boolean) || (Boolean) result) return true;
                Log.w(RemoteService.TAG, "Standard A2DP command was rejected; trying vendor path");
            } catch (Throwable t) {
                Log.w(RemoteService.TAG, "Standard A2DP "
                        + (disconnect ? "disconnect" : "connect") + " failed", t);
            }
        }
        // Profile proxy 还未绑定时，用厂商入口兜底；正常启用后的连接走标准 A2DP。
        return disconnect
                ? SystemPackageController.disconnectBluetoothAudio(context, mac)
                : SystemPackageController.connectBluetoothAudio(context, mac);
    }

    /**
     * MotouRemote 已作为 privileged system app 安装并持有 BLUETOOTH_PRIVILEGED，配对和
     * 解绑优先直接调用蓝牙服务。ming.focus.service 仅保留为旧固件兜底，不能再让网页把
     * “广播已发送”误报成真正开始配对。
     */
    private boolean pairDevice(BluetoothDevice device) {
        if (device.getBondState() == BluetoothDevice.BOND_BONDED
                || device.getBondState() == BluetoothDevice.BOND_BONDING) return true;
        if (adapter.isDiscovering()) adapter.cancelDiscovery();
        try {
            boolean accepted = device.createBond();
            Log.i(RemoteService.TAG, "Direct Bluetooth pair accepted=" + accepted
                    + " device=" + device.getAddress());
            if (accepted) return true;
        } catch (Throwable t) {
            Log.w(RemoteService.TAG, "Direct Bluetooth pair failed", t);
        }
        return SystemPackageController.pairBluetooth(context, device.getAddress());
    }

    private boolean unpairDevice(BluetoothDevice device) {
        if (device.getBondState() == BluetoothDevice.BOND_NONE) return true;
        try {
            Method method = device.getClass().getMethod("removeBond");
            Object result = method.invoke(device);
            boolean accepted = !(result instanceof Boolean) || (Boolean) result;
            Log.i(RemoteService.TAG, "Direct Bluetooth unpair accepted=" + accepted
                    + " device=" + device.getAddress());
            if (accepted) return true;
        } catch (Throwable t) {
            Log.w(RemoteService.TAG, "Direct Bluetooth unpair failed", t);
        }
        return SystemPackageController.unpairBluetooth(context, device.getAddress());
    }

    /** 根据设备类别选择 A2DP 或 HID，绝不把输入设备误送到音频 Profile。 */
    private boolean connectDevice(BluetoothDevice device, boolean disconnect) {
        String profile = profileForDevice(device);
        if (PROFILE_A2DP.equals(profile))
            return connectAudio(device.getAddress(), disconnect);
        if (PROFILE_HID.equals(profile)) {
            if (adapter.isDiscovering()) adapter.cancelDiscovery();
            return connectHid(device, disconnect);
        }
        Log.w(RemoteService.TAG, "Refusing Bluetooth connect for unsupported type: "
                + safeName(device));
        return false;
    }

    /**
     * Android 4.4 的 BluetoothInputDevice 是隐藏 API，但 profile proxy 本身实现公开的
     * BluetoothProfile。旧蓝牙管理器已经验证 profile id=4 可用，因此先走该标准代理，
     * 只有代理不可用或拒绝命令时才回落到厂商 BluetoothProfileManager。
     */
    private boolean connectHid(BluetoothDevice device, boolean disconnect) {
        BluetoothProfile proxy = hid;
        if (proxy != null) {
            try {
                int state = proxy.getConnectionState(device);
                if ((!disconnect && (state == BluetoothProfile.STATE_CONNECTED
                        || state == BluetoothProfile.STATE_CONNECTING))
                        || (disconnect && state == BluetoothProfile.STATE_DISCONNECTED)) return true;
            } catch (Throwable t) {
                Log.w(RemoteService.TAG, "Unable to check HID state before command", t);
            }
            boolean ok = invokeHidProfile(proxy, device, disconnect);
            return ok || submitVendorHid(device.getAddress(), disconnect);
        }

        pendingHidMac = device.getAddress();
        pendingHidDisconnect = disconnect;
        mainHandler.removeCallbacks(hidProxyFallback);
        boolean requested = false;
        try {
            requested = adapter.getProfileProxy(context, profileListener, INPUT_DEVICE_PROFILE);
        } catch (Throwable t) {
            Log.w(RemoteService.TAG, "Unable to request Bluetooth HID profile proxy", t);
        }
        if (requested) {
            mainHandler.postDelayed(hidProxyFallback, HID_PROXY_FALLBACK_MS);
            return true;
        }
        pendingHidMac = null;
        return submitVendorHid(device.getAddress(), disconnect);
    }

    private boolean invokeHidProfile(BluetoothProfile proxy, BluetoothDevice device,
                                     boolean disconnect) {
        try {
            if (!disconnect) {
                try {
                    Method priority = proxy.getClass().getMethod(
                            "setPriority", BluetoothDevice.class, int.class);
                    priority.invoke(proxy, device, PROFILE_PRIORITY_ON);
                } catch (Throwable t) {
                    Log.w(RemoteService.TAG, "Unable to set HID priority", t);
                }
            }
            Method method = proxy.getClass().getMethod(
                    disconnect ? "disconnect" : "connect", BluetoothDevice.class);
            Object result = method.invoke(proxy, device);
            boolean ok = !(result instanceof Boolean) || (Boolean) result;
            Log.i(RemoteService.TAG, "Standard HID "
                    + (disconnect ? "disconnect" : "connect") + " accepted=" + ok
                    + " device=" + device.getAddress());
            return ok;
        } catch (Throwable t) {
            Log.w(RemoteService.TAG, "Standard HID "
                    + (disconnect ? "disconnect" : "connect") + " failed", t);
            return false;
        }
    }

    private boolean submitVendorHid(String mac, boolean disconnect) {
        return disconnect
                ? SystemPackageController.disconnectBluetoothHid(context, mac)
                : SystemPackageController.connectBluetoothHid(context, mac);
    }

    private final Runnable hidProxyFallback = new Runnable() {
        @Override public void run() {
            String mac = pendingHidMac;
            boolean disconnect = pendingHidDisconnect;
            pendingHidMac = null;
            if (mac == null) return;
            Log.w(RemoteService.TAG, "Bluetooth HID proxy callback timed out; using vendor path");
            submitVendorHid(mac, disconnect);
        }
    };

    private String connectMessage(BluetoothDevice device, boolean disconnect, boolean alreadyPaired) {
        String profile = publicProfile(profileForDevice(device));
        String label = deviceTypeLabel(device);
        if (disconnect) return "正在断开" + label + "（" + profile + "）";
        return (alreadyPaired ? "设备已配对，" : "") + "正在通过系统 " + profile
                + " 连接" + label;
    }

    private String unsupportedDevice(BluetoothDevice device) {
        return error("无法识别“" + safeName(device)
                + "”的设备类型；目前支持 A2DP 耳机/音箱和 HID 鼠标/键盘/手柄/遥控器");
    }

    /** 在主线程创建 ToneGenerator，并明确使用 STREAM_MUSIC，系统会将其路由到 A2DP。 */
    private void playTestTone() {
        mainHandler.post(new Runnable() {
            @Override public void run() {
                releaseTestToneOnMainThread();
                try {
                    ToneGenerator tone = new ToneGenerator(AudioManager.STREAM_MUSIC, 85);
                    testTone = tone;
                    tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 2000);
                    mainHandler.postDelayed(new Runnable() {
                        @Override public void run() { releaseTestToneOnMainThread(); }
                    }, 2300L);
                } catch (Throwable t) {
                    Log.e(RemoteService.TAG, "Unable to play Bluetooth test tone", t);
                    releaseTestToneOnMainThread();
                }
            }
        });
    }

    private void releaseTestTone() {
        mainHandler.post(new Runnable() {
            @Override public void run() { releaseTestToneOnMainThread(); }
        });
    }

    private void releaseTestToneOnMainThread() {
        ToneGenerator tone = testTone;
        testTone = null;
        if (tone != null) {
            try { tone.stopTone(); } catch (Throwable ignore) {}
            try { tone.release(); } catch (Throwable ignore) {}
        }
    }

    private void remember(BluetoothDevice device, short rssi) {
        synchronized (discovered) {
            DeviceRecord record = discovered.get(device.getAddress());
            if (record == null) record = new DeviceRecord(device);
            record.device = device;
            if (rssi != Short.MIN_VALUE) record.rssi = rssi;
            discovered.put(device.getAddress(), record);
        }
    }

    private String stateJson(String message) {
        List<DeviceRecord> devices = new ArrayList<>();
        Set<BluetoothDevice> bonded = adapter.getBondedDevices();
        if (bonded != null) for (BluetoothDevice device : bonded) {
            remember(device, Short.MIN_VALUE);
        }
        synchronized (discovered) { devices.addAll(discovered.values()); }
        Collections.sort(devices, new Comparator<DeviceRecord>() {
            @Override public int compare(DeviceRecord a, DeviceRecord b) {
                int bond = b.device.getBondState() - a.device.getBondState();
                if (bond != 0) return bond;
                return safeName(a.device).compareToIgnoreCase(safeName(b.device));
            }
        });

        StringBuilder json = new StringBuilder();
        json.append("{\"ok\":true,\"available\":true,\"enabled\":")
                .append(adapter.isEnabled()).append(",\"scanning\":")
                .append(adapter.isDiscovering());
        if (message != null) json.append(",\"message\":\"").append(esc(message)).append('"');
        json.append(",\"devices\":[");
        for (int i = 0; i < devices.size(); i++) {
            if (i > 0) json.append(',');
            DeviceRecord record = devices.get(i);
            BluetoothDevice device = record.device;
            String type = deviceType(device);
            String profile = profileForType(type);
            int a2dp = profileState(device, PROFILE_A2DP);
            int hid = profileState(device, PROFILE_HID);
            int selectedState = PROFILE_A2DP.equals(profile) ? a2dp
                    : PROFILE_HID.equals(profile) ? hid : -1;
            boolean connected = selectedState == PROFILE_CONNECTED;
            json.append("{\"name\":\"").append(esc(safeName(device)))
                    .append("\",\"mac\":\"").append(device.getAddress())
                    .append("\",\"bonded\":").append(device.getBondState() == BluetoothDevice.BOND_BONDED)
                    .append(",\"bonding\":").append(device.getBondState() == BluetoothDevice.BOND_BONDING)
                    .append(",\"connected\":").append(connected)
                    .append(",\"connecting\":").append(selectedState == BluetoothProfile.STATE_CONNECTING)
                    .append(",\"type\":\"").append(type)
                    .append("\",\"transport\":\"").append(deviceTransport(device))
                    .append("\",\"profile\":\"").append(publicProfile(profile))
                    .append("\",\"profileState\":").append(selectedState)
                    .append(",\"audio\":").append(TYPE_AUDIO.equals(type))
                    .append(",\"a2dpState\":").append(a2dp)
                    .append(",\"hidState\":").append(hid)
                    // 保留旧字段兼容遥控端，但不查询未启用的 HFP profile。
                    .append(",\"headsetState\":-1")
                    .append(",\"rssi\":").append(record.rssi == Short.MIN_VALUE ? "null" : record.rssi)
                    .append('}');
        }
        return json.append("]}").toString();
    }

    /** 厂商状态：0=active, 1=connected, 2=disconnected, 3=connecting, 4=disconnecting。 */
    private int profileState(BluetoothDevice device, String profile) {
        if (PROFILE_A2DP.equals(profile)) {
            BluetoothA2dp proxy = a2dp;
            if (proxy != null) {
                try { return proxy.getConnectionState(device); }
                catch (Throwable t) {
                    Log.w(RemoteService.TAG, "Unable to read standard A2DP state", t);
                }
            }
        } else if (PROFILE_HID.equals(profile)) {
            BluetoothProfile proxy = hid;
            if (proxy != null) {
                try { return proxy.getConnectionState(device); }
                catch (Throwable t) {
                    Log.w(RemoteService.TAG, "Unable to read standard HID state", t);
                }
            }
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method getService = sm.getMethod("getService", String.class);
            IBinder binder = (IBinder) getService.invoke(null, PROFILE_SERVICE);
            if (binder == null) return -1;
            data.writeInterfaceToken(PROFILE_DESCRIPTOR);
            data.writeString(profile);
            data.writeInt(1);
            device.writeToParcel(data, 0);
            if (!binder.transact(4, data, reply, 0)) return -1;
            reply.readException();
            int vendorState = reply.readInt();
            // MediaTek: 1=connected, 2=disconnected, 3=connecting, 4=disconnecting。
            if (vendorState == 1 || vendorState == 0) return BluetoothProfile.STATE_CONNECTED;
            if (vendorState == 2) return BluetoothProfile.STATE_DISCONNECTED;
            if (vendorState == 3) return BluetoothProfile.STATE_CONNECTING;
            if (vendorState == 4) return BluetoothProfile.STATE_DISCONNECTING;
            return -1;
        } catch (Throwable t) {
            return -1;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static String deviceType(BluetoothDevice device) {
        String name = safeName(device).toLowerCase(Locale.ROOT);
        // 名称优先可覆盖本固件把部分 BLE 鼠标报告为 class=0 的问题。
        if (containsAny(name, "mouse", "鼠标")) return TYPE_MOUSE;
        if (containsAny(name, "keyboard", " keybd", "kbd", "键盘")) return TYPE_KEYBOARD;
        if (containsAny(name, "gamepad", "game pad", "controller", "joystick", "手柄"))
            return TYPE_GAMEPAD;
        if (containsAny(name, "remote", "遥控")) return TYPE_REMOTE;
        if (containsAny(name, "headphone", "headset", "earbud", "earbuds", "buds",
                "speaker", "耳机", "音箱", "音响")) return TYPE_AUDIO;

        try {
            BluetoothClass c = device.getBluetoothClass();
            if (c == null) return TYPE_UNKNOWN;
            if (c.getMajorDeviceClass() == BluetoothClass.Device.Major.AUDIO_VIDEO)
                return TYPE_AUDIO;
            if (c.getMajorDeviceClass() == BluetoothClass.Device.Major.PERIPHERAL) {
                int inputBits = c.getDeviceClass() & 0x00c0;
                if (inputBits == 0x0080) return TYPE_MOUSE;
                if (inputBits == 0x0040) return TYPE_KEYBOARD;
                return TYPE_INPUT;
            }
        } catch (Throwable ignore) {}
        return TYPE_UNKNOWN;
    }

    private static boolean containsAny(String value, String... needles) {
        for (String needle : needles) if (value.contains(needle)) return true;
        return false;
    }

    private static String profileForDevice(BluetoothDevice device) {
        return profileForType(deviceType(device));
    }

    private static String deviceTransport(BluetoothDevice device) {
        try {
            int type = device.getType();
            if (type == BluetoothDevice.DEVICE_TYPE_CLASSIC) return "classic";
            if (type == BluetoothDevice.DEVICE_TYPE_LE) return "ble";
            if (type == BluetoothDevice.DEVICE_TYPE_DUAL) return "dual";
        } catch (Throwable ignore) {}
        return "unknown";
    }

    private static String profileForType(String type) {
        if (TYPE_AUDIO.equals(type)) return PROFILE_A2DP;
        if (TYPE_MOUSE.equals(type) || TYPE_KEYBOARD.equals(type)
                || TYPE_GAMEPAD.equals(type) || TYPE_REMOTE.equals(type)
                || TYPE_INPUT.equals(type)) return PROFILE_HID;
        return "";
    }

    private static String publicProfile(String profile) {
        if (PROFILE_A2DP.equals(profile)) return "A2DP";
        if (PROFILE_HID.equals(profile)) return "HID";
        return "";
    }

    private static String deviceTypeLabel(BluetoothDevice device) {
        String type = deviceType(device);
        if (TYPE_AUDIO.equals(type)) return "音频设备";
        if (TYPE_MOUSE.equals(type)) return "鼠标";
        if (TYPE_KEYBOARD.equals(type)) return "键盘";
        if (TYPE_GAMEPAD.equals(type)) return "手柄";
        if (TYPE_REMOTE.equals(type)) return "遥控器";
        if (TYPE_INPUT.equals(type)) return "输入设备";
        return "设备";
    }

    private static String safeName(BluetoothDevice device) {
        try {
            String name = device.getName();
            return name == null || name.trim().isEmpty() ? "未知设备" : name;
        } catch (Throwable ignore) { return "未知设备"; }
    }

    private static String value(Map<String, String> params, String key) {
        String value = params.get(key);
        return value == null ? "" : value.trim();
    }

    private static String error(String message) {
        return "{\"ok\":false,\"error\":\"" + esc(message) + "\"}";
    }

    private static String esc(String text) {
        if (text == null) return "";
        return text.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r");
    }

    private static final class DeviceRecord {
        BluetoothDevice device;
        short rssi = Short.MIN_VALUE;
        DeviceRecord(BluetoothDevice device) { this.device = device; }
    }
}
