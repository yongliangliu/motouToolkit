package com.motou.btpair;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import java.util.Set;

/**
 * 命令行(adb)触发入口，无需界面。
 *   扫描:   adb shell am broadcast -a com.motou.btpair.SCAN
 *   配对:   adb shell am broadcast -a com.motou.btpair.PAIR   --es mac AA:BB:CC:**:**:FF
 *   解绑:   adb shell am broadcast -a com.motou.btpair.UNPAIR --es mac AA:BB:CC:**:**:FF
 *   开蓝牙: adb shell am broadcast -a com.motou.btpair.ENABLE
 *   列表:   adb shell am broadcast -a com.motou.btpair.LIST    (结果见 logcat -s BtPair)
 */
public class BtControlReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) { Log.w(BtUtil.TAG, "无蓝牙适配器"); return; }
        String mac = intent.getStringExtra("mac");

        if ("com.motou.btpair.ENABLE".equals(action)) {
            boolean ok = adapter.enable();
            Log.i(BtUtil.TAG, "ENABLE -> " + ok);

        } else if ("com.motou.btpair.SCAN".equals(action)) {
            if (adapter.isDiscovering()) adapter.cancelDiscovery();
            boolean ok = adapter.startDiscovery();
            Log.i(BtUtil.TAG, "SCAN start -> " + ok);

        } else if ("com.motou.btpair.PAIR".equals(action)) {
            if (mac == null) { Log.w(BtUtil.TAG, "PAIR 缺少 --es mac"); return; }
            try {
                BluetoothDevice d = adapter.getRemoteDevice(mac.toUpperCase());
                if (adapter.isDiscovering()) adapter.cancelDiscovery();
                boolean ok = d.createBond();
                Log.i(BtUtil.TAG, "PAIR " + mac + " createBond -> " + ok);
            } catch (Throwable t) {
                Log.w(BtUtil.TAG, "PAIR 失败: " + t);
            }

        } else if ("com.motou.btpair.UNPAIR".equals(action)) {
            if (mac == null) { Log.w(BtUtil.TAG, "UNPAIR 缺少 --es mac"); return; }
            try {
                BluetoothDevice d = adapter.getRemoteDevice(mac.toUpperCase());
                boolean ok = BtUtil.removeBond(d);
                Log.i(BtUtil.TAG, "UNPAIR " + mac + " -> " + ok);
            } catch (Throwable t) {
                Log.w(BtUtil.TAG, "UNPAIR 失败: " + t);
            }

        } else if ("com.motou.btpair.CONNECT".equals(action)
                || "com.motou.btpair.DISCONNECT".equals(action)) {
            if (mac == null) { Log.w(BtUtil.TAG, "CONNECT 缺少 --es mac"); return; }
            Intent svc = new Intent(context, BtConnectService.class);
            svc.putExtra("mac", mac);
            if (action.endsWith("DISCONNECT")) svc.putExtra("op", "disconnect");
            context.startService(svc);
            Log.i(BtUtil.TAG, action + " -> 启动连接服务 " + mac);

        } else if ("com.motou.btpair.LIST".equals(action)) {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            Log.i(BtUtil.TAG, "已配对设备数: " + (bonded == null ? 0 : bonded.size()));
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    Log.i(BtUtil.TAG, "BONDED " + d.getAddress() + " " + d.getName()
                            + " state=" + d.getBondState());
                }
            }
        }
    }
}
