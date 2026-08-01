package com.motou.remote;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;

import java.lang.reflect.Method;

/**
 * 仅供 ming.focus.service 以 system UID 启动的白名单命令入口。
 *
 * <p>这个类没有通用 shell、文件或包管理功能。所有参数再次校验，避免未来调用方意外把
 * system UID 变成任意命令入口。</p>
 */
public final class SystemCommandMain {
    private static final String PROFILE_SERVICE = "bluetooth_profile_manager";
    private static final String PROFILE_DESCRIPTOR = "android.bluetooth.IBluetoothProfileManager";

    private SystemCommandMain() {}

    public static void main(String[] args) {
        if (args == null || args.length < 2 || !SystemPackageController.validMac(args[1])) {
            err("invalid command arguments");
            return;
        }
        String action = args[0];
        String mac = args[1].toUpperCase();
        try {
            out("start uid=" + Process.myUid()
                    + " action=" + action + " device=" + mac);
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) throw new IllegalStateException("No Bluetooth adapter");
            if (!adapter.isEnabled()) adapter.enable();
            BluetoothDevice device = adapter.getRemoteDevice(mac);

            if ("bt-pair".equals(action)) {
                if (adapter.isDiscovering()) adapter.cancelDiscovery();
                boolean ok = device.getBondState() == BluetoothDevice.BOND_BONDED || device.createBond();
                out("pair " + mac + " -> " + ok);
            } else if ("bt-confirm".equals(action)) {
                String pin = args.length >= 3 && !"-".equals(args[2]) ? args[2] : null;
                boolean ok = pin == null ? confirm(device) : setPin(device, pin);
                out("confirm " + mac + " variant=" + (pin == null ? "consent" : "pin")
                        + " -> " + ok);
            } else if ("bt-unpair".equals(action)) {
                boolean ok = invokeDeviceBoolean(device, "removeBond");
                out("unpair " + mac + " -> " + ok);
            } else if ("bt-connect".equals(action)) {
                boolean a2dp = setPreferredAndConnect(device, "Bluetooth_A2DP", true);
                boolean headset = setPreferredAndConnect(device, "Bluetooth_HEADSET", true);
                out("connect " + mac + " A2DP=" + a2dp + " HFP=" + headset);
            } else if ("bt-disconnect".equals(action)) {
                boolean a2dp = profileCall(2, "Bluetooth_A2DP", device, null);
                boolean headset = profileCall(2, "Bluetooth_HEADSET", device, null);
                out("disconnect " + mac + " A2DP=" + a2dp + " HFP=" + headset);
            } else {
                err("rejected action " + action);
            }
        } catch (Throwable t) {
            err(action + " failed for " + mac + ": " + t);
            t.printStackTrace(System.err);
        }
    }

    private static boolean setPreferredAndConnect(BluetoothDevice device, String profile,
                                                   boolean preferred) throws Exception {
        profileCall(6, profile, device, preferred);
        return profileCall(1, profile, device, null);
    }

    /** MediaTek IBluetoothProfileManager: 1=connect, 2=disconnect, 6=setPreferred. */
    private static boolean profileCall(int transaction, String profile, BluetoothDevice device,
                                       Boolean preferred) throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        Method getService = sm.getMethod("getService", String.class);
        IBinder binder = (IBinder) getService.invoke(null, PROFILE_SERVICE);
        if (binder == null) throw new IllegalStateException(PROFILE_SERVICE + " unavailable");
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(PROFILE_DESCRIPTOR);
            data.writeString(profile);
            data.writeInt(1);
            device.writeToParcel(data, 0);
            if (preferred != null) data.writeInt(preferred ? 1 : 0);
            if (!binder.transact(transaction, data, reply, 0)) return false;
            reply.readException();
            return reply.readInt() != 0;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static boolean confirm(BluetoothDevice device) {
        try {
            Method m = device.getClass().getMethod("setPairingConfirmation", boolean.class);
            Object result = m.invoke(device, true);
            return !(result instanceof Boolean) || (Boolean) result;
        } catch (Throwable t) {
            err("setPairingConfirmation failed: " + t);
            return false;
        }
    }

    private static boolean setPin(BluetoothDevice device, String pin) {
        try {
            Method m = device.getClass().getMethod("setPin", byte[].class);
            Object result = m.invoke(device, new Object[]{pin.getBytes("UTF-8")});
            return !(result instanceof Boolean) || (Boolean) result;
        } catch (Throwable t) {
            err("setPin failed: " + t);
            return false;
        }
    }

    private static boolean invokeDeviceBoolean(BluetoothDevice device, String method) {
        try {
            Object result = device.getClass().getMethod(method).invoke(device);
            return !(result instanceof Boolean) || (Boolean) result;
        } catch (Throwable t) {
            err(method + " failed: " + t);
            return false;
        }
    }

    private static void out(String message) {
        System.out.println("MotouSystemTool: " + message);
        writeLog("I", message);
    }

    private static void err(String message) {
        System.err.println("MotouSystemTool: " + message);
        writeLog("E", message);
    }

    /** standalone app_process 的 android.util.Log JNI 不完整，交给 toolbox log 写入 logcat。 */
    private static void writeLog(String priority, String message) {
        try {
            Runtime.getRuntime().exec(new String[]{
                    "/system/bin/log", "-p", priority.toLowerCase(), "-t", "MotouSystemTool", message
            }).waitFor();
        } catch (Throwable ignore) {}
    }
}
