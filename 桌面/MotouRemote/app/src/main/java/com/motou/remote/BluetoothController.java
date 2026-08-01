package com.motou.remote;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.IBinder;
import android.os.Parcel;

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
    private static final String PROFILE_SERVICE = "bluetooth_profile_manager";
    private static final String PROFILE_DESCRIPTOR = "android.bluetooth.IBluetoothProfileManager";
    private static final int PROFILE_CONNECTED = 1;

    private final Context context;
    private final BluetoothAdapter adapter;
    private final Map<String, DeviceRecord> discovered = new HashMap<>();
    private volatile String pendingConnectMac;
    private boolean receiverRegistered;

    BluetoothController(Context context) {
        this.context = context.getApplicationContext();
        adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter != null) {
            IntentFilter filter = new IntentFilter();
            filter.addAction(BluetoothDevice.ACTION_FOUND);
            filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED);
            filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
            filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
            filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
            filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
            this.context.registerReceiver(receiver, filter);
            receiverRegistered = true;
            // 单独强制启用未初始化的 profile 会令系统蓝牙服务崩溃，先清除诊断 override。
            SystemPackageController.disableBluetoothAudioProfiles(this.context);
        }
    }

    void close() {
        if (receiverRegistered) {
            try { context.unregisterReceiver(receiver); } catch (Throwable ignore) {}
            receiverRegistered = false;
        }
        if (adapter != null && adapter.isDiscovering()) adapter.cancelDiscovery();
    }

    String handle(String method, Map<String, String> params) {
        if (adapter == null) return error("本机没有蓝牙适配器");
        String action = value(params, "action");
        if (action.isEmpty()) return stateJson(null);
        if (!"POST".equalsIgnoreCase(method)) return error("蓝牙修改操作必须使用 POST");
        try {
            if ("enable".equals(action)) {
                return stateJson(adapter.isEnabled() || adapter.enable() ? "正在开启蓝牙" : "开启蓝牙失败");
            }
            if ("disable".equals(action)) {
                return stateJson(!adapter.isEnabled() || adapter.disable() ? "正在关闭蓝牙" : "关闭蓝牙失败");
            }
            if ("scan".equals(action)) {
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
                pendingConnectMac = mac;
                if (device.getBondState() == BluetoothDevice.BOND_BONDED) {
                    boolean ok = connectAudio(mac, false);
                    return stateJson(ok ? "设备已配对，正在连接耳机" : "无法提交连接命令");
                }
                boolean ok = SystemPackageController.pairBluetooth(context, mac);
                return stateJson(ok ? "正在配对；成功后会自动连接音频" : "无法提交配对命令");
            }
            if ("connect".equals(action)) {
                if (device.getBondState() != BluetoothDevice.BOND_BONDED)
                    return error("请先配对该设备");
                boolean ok = connectAudio(mac, false);
                return stateJson(ok ? "正在通过系统 A2DP/HFP 连接" : "无法提交连接命令");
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

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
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

    private boolean connectAudio(String mac, boolean disconnect) {
        if (!SystemPackageController.validMac(mac)) return false;
        if (adapter.isDiscovering()) adapter.cancelDiscovery();
        // 只调用固件自带的 ProfileManager；不绑定未初始化的标准 A2DP/HFP 服务。
        return disconnect
                ? SystemPackageController.disconnectBluetoothAudio(context, mac)
                : SystemPackageController.connectBluetoothAudio(context, mac);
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
            int headset = profileState(device, "Bluetooth_HEADSET");
            boolean connected = a2dp == PROFILE_CONNECTED || headset == PROFILE_CONNECTED;
            json.append("{\"name\":\"").append(esc(safeName(device)))
                    .append("\",\"mac\":\"").append(device.getAddress())
                    .append("\",\"bonded\":").append(device.getBondState() == BluetoothDevice.BOND_BONDED)
                    .append(",\"bonding\":").append(device.getBondState() == BluetoothDevice.BOND_BONDING)
                    .append(",\"connected\":").append(connected)
                    .append(",\"audio\":").append(isAudio(device))
                    .append(",\"a2dpState\":").append(a2dp)
                    .append(",\"headsetState\":").append(headset)
                    .append(",\"rssi\":").append(record.rssi == Short.MIN_VALUE ? "null" : record.rssi)
                    .append('}');
        }
        return json.append("]}").toString();
    }

    /** 厂商状态：0=active, 1=connected, 2=disconnected, 3=connecting, 4=disconnecting。 */
    private int profileState(BluetoothDevice device, String profile) {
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
            return reply.readInt();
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
