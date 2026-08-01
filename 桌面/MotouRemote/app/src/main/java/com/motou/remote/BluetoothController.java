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
import java.util.Map;
import java.util.Set;

/** 遥控网页使用的蓝牙扫描、配对和 MediaTek 音频 Profile 管理。 */
final class BluetoothController {
    private static final String PREFS = "bluetooth_settings";
    private static final String K_DESIRED_ENABLED = "desiredEnabled";
    private static final int MAX_RESTORE_ATTEMPTS = 8;
    private static final long RESTORE_RETRY_MS = 4_000L;
    private static final String PROFILE_SERVICE = "bluetooth_profile_manager";
    private static final String PROFILE_DESCRIPTOR = "android.bluetooth.IBluetoothProfileManager";
    private static final int PROFILE_CONNECTED = BluetoothProfile.STATE_CONNECTED;

    private final Context context;
    private final BluetoothAdapter adapter;
    private final Map<String, DeviceRecord> discovered = new HashMap<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile BluetoothA2dp a2dp;
    private volatile String pendingConnectMac;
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
        }
    }

    void close() {
        if (receiverRegistered) {
            try { context.unregisterReceiver(receiver); } catch (Throwable ignore) {}
            receiverRegistered = false;
        }
        if (adapter != null && adapter.isDiscovering()) adapter.cancelDiscovery();
        BluetoothA2dp proxy = a2dp;
        a2dp = null;
        if (adapter != null && proxy != null) {
            try { adapter.closeProfileProxy(BluetoothProfile.A2DP, proxy); }
            catch (Throwable ignore) {}
        }
        mainHandler.removeCallbacks(desiredAdapterRestore);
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
                pendingConnectMac = mac;
                if (device.getBondState() == BluetoothDevice.BOND_BONDED) {
                    boolean ok = connectAudio(mac, false);
                    return stateJson(ok ? "设备已配对，正在连接耳机" : "无法提交连接命令");
                }
                boolean ok = SystemPackageController.pairBluetooth(context, mac);
                return stateJson(ok ? "正在配对；成功后会自动连接音频" : "无法提交配对命令");
            }
            if ("connect".equals(action)) {
                rememberDesiredAdapterState(true);
                if (device.getBondState() != BluetoothDevice.BOND_BONDED)
                    return error("请先配对该设备");
                boolean ok = connectAudio(mac, false);
                return stateJson(ok ? "正在通过系统 A2DP 连接" : "无法提交连接命令");
            }
            if ("test".equals(action)) {
                if (profileState(device, "Bluetooth_A2DP") != BluetoothProfile.STATE_CONNECTED)
                    return error("请先连接该蓝牙耳机");
                playTestTone();
                return stateJson("正在耳机中播放两秒测试音；若未听到，请检查媒体音量");
            }
            if ("disconnect".equals(action)) {
                boolean ok = connectAudio(mac, true);
                return stateJson(ok ? "正在断开蓝牙音频" : "无法提交断开命令");
            }
            if ("unpair".equals(action)) {
                pendingConnectMac = null;
                boolean ok = SystemPackageController.unpairBluetooth(context, mac);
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
                connectAudio(device.getAddress(), false);
            }
        }
    };

    private final BluetoothProfile.ServiceListener profileListener =
            new BluetoothProfile.ServiceListener() {
        @Override public void onServiceConnected(int profile, BluetoothProfile proxy) {
            if (profile == BluetoothProfile.A2DP && proxy instanceof BluetoothA2dp) {
                a2dp = (BluetoothA2dp) proxy;
                Log.i(RemoteService.TAG, "Bluetooth A2DP profile proxy connected");
            }
        }

        @Override public void onServiceDisconnected(int profile) {
            if (profile == BluetoothProfile.A2DP) {
                a2dp = null;
                Log.w(RemoteService.TAG, "Bluetooth A2DP profile proxy disconnected");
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
                Method method = proxy.getClass().getMethod(
                        disconnect ? "disconnect" : "connect", BluetoothDevice.class);
                Object result = method.invoke(proxy, device);
                return !(result instanceof Boolean) || (Boolean) result;
            } catch (Throwable t) {
                Log.w(RemoteService.TAG, "Standard A2DP "
                        + (disconnect ? "disconnect" : "connect") + " failed", t);
                return false;
            }
        }
        // Profile proxy 还未绑定时，用厂商入口兜底；正常启用后的连接走标准 A2DP。
        return disconnect
                ? SystemPackageController.disconnectBluetoothAudio(context, mac)
                : SystemPackageController.connectBluetoothAudio(context, mac);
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
            int a2dp = profileState(device, "Bluetooth_A2DP");
            boolean connected = a2dp == PROFILE_CONNECTED;
            json.append("{\"name\":\"").append(esc(safeName(device)))
                    .append("\",\"mac\":\"").append(device.getAddress())
                    .append("\",\"bonded\":").append(device.getBondState() == BluetoothDevice.BOND_BONDED)
                    .append(",\"bonding\":").append(device.getBondState() == BluetoothDevice.BOND_BONDING)
                    .append(",\"connected\":").append(connected)
                    .append(",\"audio\":").append(isAudio(device))
                    .append(",\"a2dpState\":").append(a2dp)
                    // 保留旧字段兼容遥控端，但不查询未启用的 HFP profile。
                    .append(",\"headsetState\":-1")
                    .append(",\"rssi\":").append(record.rssi == Short.MIN_VALUE ? "null" : record.rssi)
                    .append('}');
        }
        return json.append("]}").toString();
    }

    /** 厂商状态：0=active, 1=connected, 2=disconnected, 3=connecting, 4=disconnecting。 */
    private int profileState(BluetoothDevice device, String profile) {
        if ("Bluetooth_A2DP".equals(profile)) {
            BluetoothA2dp proxy = a2dp;
            if (proxy != null) {
                try { return proxy.getConnectionState(device); }
                catch (Throwable t) {
                    Log.w(RemoteService.TAG, "Unable to read standard A2DP state", t);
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

    private static boolean isAudio(BluetoothDevice device) {
        try {
            BluetoothClass c = device.getBluetoothClass();
            return c != null && c.getMajorDeviceClass() == BluetoothClass.Device.Major.AUDIO_VIDEO;
        } catch (Throwable ignore) { return false; }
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
