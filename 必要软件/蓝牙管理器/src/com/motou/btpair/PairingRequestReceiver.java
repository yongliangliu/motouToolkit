package com.motou.btpair;

import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 自动应答系统配对请求。
 * 本机没有系统配对弹窗（无 Settings），必须自行处理，否则配对会卡在“配对中”。
 */
public class PairingRequestReceiver extends BroadcastReceiver {

    // 与 BluetoothDevice 中的隐藏常量对应
    private static final int VARIANT_PIN = 0;                    // PAIRING_VARIANT_PIN
    private static final int VARIANT_PASSKEY_CONFIRMATION = 2;   // 需确认
    private static final int VARIANT_CONSENT = 3;                // Just Works 同意

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!BluetoothDevice.ACTION_PAIRING_REQUEST.equals(intent.getAction())) return;

        BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
        if (device == null) return;
        int variant = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, -1);
        Log.i(BtUtil.TAG, "PAIRING_REQUEST variant=" + variant + " dev=" + device.getAddress());

        try {
            if (variant == VARIANT_PIN) {
                // 老式设备常用 0000 / 1234
                boolean ok = BtUtil.setPin(device, "0000");
                if (!ok) BtUtil.setPin(device, "1234");
            } else {
                // Just Works / 数字确认：直接同意
                BtUtil.setPairingConfirmation(device, true);
            }
            abortBroadcast();
        } catch (Throwable t) {
            Log.w(BtUtil.TAG, "自动应答配对失败: " + t);
        }
    }
}
