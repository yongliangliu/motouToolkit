package com.motou.remote;

import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** 自动把无系统设置界面的蓝牙配对确认交给 system UID 处理。 */
public class BluetoothPairingReceiver extends BroadcastReceiver {
    private static final int PAIRING_VARIANT_PIN = 0;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!BluetoothDevice.ACTION_PAIRING_REQUEST.equals(intent.getAction())) return;
        BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
        if (device == null) return;
        int variant = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, -1);
        String pin = variant == PAIRING_VARIANT_PIN ? "0000" : null;
        boolean queued = SystemPackageController.confirmBluetoothPairing(
                context, device.getAddress(), pin);
        Log.i(RemoteService.TAG, "Bluetooth pairing request variant=" + variant
                + " device=" + device.getAddress() + " systemConfirm=" + queued);
        if (queued) {
            try { abortBroadcast(); } catch (Throwable ignore) {}
        }
    }
}
