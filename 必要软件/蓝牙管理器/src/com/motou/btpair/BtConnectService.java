package com.motou.btpair;

import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.util.Log;

/**
 * 连接/断开音频 profile(A2DP + HFP)。
 * profile proxy 的获取是异步的，必须在 Service 里持有直到 onServiceConnected 回调，
 * 广播 Receiver 生命周期太短无法可靠完成。
 *   连接: adb shell am startservice --user 0 -n com.motou.btpair/.BtConnectService --es mac <MAC>
 *   断开: 追加 --es op disconnect
 */
public class BtConnectService extends Service {

    private static final int A2DP = 2;     // BluetoothProfile.A2DP
    private static final int HEADSET = 1;  // BluetoothProfile.HEADSET
    private static final int INPUT_DEVICE = 4; // BluetoothProfile.INPUT_DEVICE (经典HID)
    private static final int PRIORITY_ON = 100;

    private final Handler handler = new Handler();

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String mac = intent != null ? intent.getStringExtra("mac") : null;
        final boolean disconnect = intent != null && "disconnect".equals(intent.getStringExtra("op"));
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null || mac == null) {
            Log.w(BtUtil.TAG, "Service: 无适配器或缺 mac");
            stopSelf();
            return START_NOT_STICKY;
        }
        final BluetoothDevice device = adapter.getRemoteDevice(mac.toUpperCase());
        // 设备类型: 1=经典 2=BLE 3=双模 (BLE HID 在Android4.4不可用)
        try {
            Log.i(BtUtil.TAG, "设备 " + device.getAddress() + " type=" + device.getType()
                    + " (1=经典,2=BLE,3=双模) class=" + device.getBluetoothClass());
        } catch (Throwable ignore) {}

        BluetoothProfile.ServiceListener listener = new BluetoothProfile.ServiceListener() {
            @Override
            public void onServiceConnected(int profile, final BluetoothProfile proxy) {
                String pn = (profile == A2DP ? "A2DP" : profile == HEADSET ? "HFP"
                        : profile == INPUT_DEVICE ? "HID" : ("#" + profile));
                if (disconnect) {
                    boolean r = BtUtil.disconnectProfile(proxy, device);
                    Log.i(BtUtil.TAG, pn + " disconnect -> " + r);
                } else {
                    BtUtil.setProfilePriority(proxy, device, PRIORITY_ON);
                    boolean r = BtUtil.connectProfile(proxy, device);
                    Log.i(BtUtil.TAG, pn + " connect -> " + r);
                    // 稍后回读连接状态
                    handler.postDelayed(new Runnable() {
                        public void run() {
                            try {
                                int st = proxy.getConnectionState(device);
                                Log.i(BtUtil.TAG, "状态回读 state=" + st + " (2=已连接)");
                            } catch (Throwable ignore) {}
                        }
                    }, 3500);
                }
            }
            @Override
            public void onServiceDisconnected(int profile) {}
        };

        adapter.getProfileProxy(this, listener, A2DP);
        adapter.getProfileProxy(this, listener, HEADSET);
        adapter.getProfileProxy(this, listener, INPUT_DEVICE);

        // 给异步连接留时间后自我停止
        handler.postDelayed(new Runnable() {
            public void run() { stopSelf(); }
        }, 9000);
        return START_NOT_STICKY;
    }
}
