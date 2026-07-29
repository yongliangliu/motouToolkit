package com.motou.btpair;

import android.bluetooth.BluetoothDevice;
import android.util.Log;

import java.lang.reflect.Method;

/** 蓝牙相关的隐藏 API 反射封装。 */
public final class BtUtil {

    public static final String TAG = "BtPair";

    private BtUtil() {}

    /** 解绑（removeBond 为隐藏 API，需反射）。 */
    public static boolean removeBond(BluetoothDevice device) {
        try {
            Method m = device.getClass().getMethod("removeBond");
            Object r = m.invoke(device);
            return r instanceof Boolean ? (Boolean) r : true;
        } catch (Throwable t) {
            Log.w(TAG, "removeBond 失败: " + t);
            return false;
        }
    }

    /** 设置配对确认（部分 ROM 需要 BLUETOOTH_PRIVILEGED）。 */
    public static boolean setPairingConfirmation(BluetoothDevice device, boolean confirm) {
        try {
            device.setPairingConfirmation(confirm);
            return true;
        } catch (Throwable t) {
            // 兼容旧签名走反射
            try {
                Method m = device.getClass().getMethod("setPairingConfirmation", boolean.class);
                m.invoke(device, confirm);
                return true;
            } catch (Throwable t2) {
                Log.w(TAG, "setPairingConfirmation 失败: " + t2);
                return false;
            }
        }
    }

    /** 设置 PIN 码。 */
    public static boolean setPin(BluetoothDevice device, String pin) {
        try {
            byte[] bytes = pin.getBytes("UTF-8");
            return device.setPin(bytes);
        } catch (Throwable t) {
            Log.w(TAG, "setPin 失败: " + t);
            return false;
        }
    }

    /** 反射调用 profile proxy 的隐藏方法 connect(BluetoothDevice)。 */
    public static boolean connectProfile(Object proxy, BluetoothDevice device) {
        try {
            Method m = proxy.getClass().getMethod("connect", BluetoothDevice.class);
            Object r = m.invoke(proxy, device);
            return r instanceof Boolean ? (Boolean) r : true;
        } catch (Throwable t) {
            Log.w(TAG, "connectProfile 失败: " + t);
            return false;
        }
    }

    /** 反射调用 disconnect(BluetoothDevice)。 */
    public static boolean disconnectProfile(Object proxy, BluetoothDevice device) {
        try {
            Method m = proxy.getClass().getMethod("disconnect", BluetoothDevice.class);
            Object r = m.invoke(proxy, device);
            return r instanceof Boolean ? (Boolean) r : true;
        } catch (Throwable t) {
            Log.w(TAG, "disconnectProfile 失败: " + t);
            return false;
        }
    }

    /** 反射设置 profile 优先级(PRIORITY_ON=100)，利于开机自动重连。 */
    public static void setProfilePriority(Object proxy, BluetoothDevice device, int priority) {
        try {
            Method m = proxy.getClass().getMethod("setPriority", BluetoothDevice.class, int.class);
            m.invoke(proxy, device, priority);
        } catch (Throwable t) {
            Log.w(TAG, "setPriority 失败: " + t);
        }
    }
}
