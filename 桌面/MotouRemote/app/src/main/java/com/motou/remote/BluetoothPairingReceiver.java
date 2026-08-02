package com.motou.remote;

import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import java.lang.reflect.Method;

/** 在没有系统设置界面的盒子上，由特权 MotouRemote 直接完成蓝牙配对确认。 */
public class BluetoothPairingReceiver extends BroadcastReceiver {
    private static final int PAIRING_VARIANT_PIN = 0;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!BluetoothDevice.ACTION_PAIRING_REQUEST.equals(intent.getAction())) return;
        BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
        if (device == null) return;
        int variant = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, -1);
        String pin = variant == PAIRING_VARIANT_PIN ? "0000" : null;
        boolean direct = confirmDirect(device, pin);
        boolean queued = direct || SystemPackageController.confirmBluetoothPairing(
                context, device.getAddress(), pin);
        Log.i(RemoteService.TAG, "Bluetooth pairing request variant=" + variant
                + " device=" + device.getAddress() + " directConfirm=" + direct
                + " accepted=" + queued);
        if (queued) {
            try { abortBroadcast(); } catch (Throwable ignore) {}
        }
    }

    private static boolean confirmDirect(BluetoothDevice device, String pin) {
        try {
            if (pin != null) {
                Method setter = device.getClass().getMethod("setPin", byte[].class);
                Object result = setter.invoke(device, new Object[]{pin.getBytes("UTF-8")});
                return !(result instanceof Boolean) || (Boolean) result;
            }
            Method confirmer = device.getClass().getMethod(
                    "setPairingConfirmation", boolean.class);
            Object result = confirmer.invoke(device, true);
            return !(result instanceof Boolean) || (Boolean) result;
        } catch (Throwable t) {
            Log.w(RemoteService.TAG, "Direct Bluetooth pairing confirmation failed", t);
            return false;
        }
    }
}
