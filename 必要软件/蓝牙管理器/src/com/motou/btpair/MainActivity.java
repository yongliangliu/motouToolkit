package com.motou.btpair;

import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;

public class MainActivity extends Activity {

    private BluetoothAdapter adapter;
    private TextView status;
    private ArrayAdapter<String> listAdapter;
    private final ArrayList<BluetoothDevice> devices = new ArrayList<BluetoothDevice>();

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            String action = intent.getAction();
            if (BluetoothDevice.ACTION_FOUND.equals(action)) {
                BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (d != null) addDevice(d);
            } else if (BluetoothAdapter.ACTION_DISCOVERY_STARTED.equals(action)) {
                setStatus("正在扫描...");
            } else if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(action)) {
                setStatus("扫描结束, 共 " + devices.size() + " 台");
            } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1);
                BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                String name = d != null ? name(d) : "?";
                if (state == BluetoothDevice.BOND_BONDED) setStatus("已配对: " + name);
                else if (state == BluetoothDevice.BOND_BONDING) setStatus("配对中: " + name);
                else if (state == BluetoothDevice.BOND_NONE) setStatus("未配对: " + name);
                refreshLabels();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.main);
        status = (TextView) findViewById(R.id.status);

        adapter = BluetoothAdapter.getDefaultAdapter();
        listAdapter = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1);
        ListView list = (ListView) findViewById(R.id.list);
        list.setAdapter(listAdapter);

        if (adapter == null) {
            setStatus("本机无蓝牙适配器");
            return;
        }
        if (!adapter.isEnabled()) adapter.enable();

        loadBonded();

        ((Button) findViewById(R.id.btnScan)).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { startScan(); }
        });
        ((Button) findViewById(R.id.btnEnable)).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (!adapter.isEnabled()) { adapter.enable(); setStatus("正在开启蓝牙..."); }
                else setStatus("蓝牙已开启");
            }
        });

        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> p, View v, int pos, long id) {
                BluetoothDevice d = devices.get(pos);
                if (d.getBondState() == BluetoothDevice.BOND_BONDED) {
                    setStatus("连接中(A2DP/HFP): " + name(d));
                    Intent svc = new Intent(MainActivity.this, BtConnectService.class);
                    svc.putExtra("mac", d.getAddress());
                    startService(svc);
                } else {
                    setStatus("发起配对: " + name(d));
                    boolean ok = d.createBond();
                    if (!ok) setStatus("createBond 调用失败: " + name(d));
                }
            }
        });
        list.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            public boolean onItemLongClick(AdapterView<?> p, View v, int pos, long id) {
                BtUtil.removeBond(devices.get(pos));
                setStatus("已请求解绑: " + name(devices.get(pos)));
                return true;
            }
        });

        IntentFilter f = new IntentFilter();
        f.addAction(BluetoothDevice.ACTION_FOUND);
        f.addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED);
        f.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        f.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        registerReceiver(receiver, f);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        try { unregisterReceiver(receiver); } catch (Exception ignore) {}
        if (adapter != null && adapter.isDiscovering()) adapter.cancelDiscovery();
    }

    private void loadBonded() {
        devices.clear();
        if (adapter.getBondedDevices() != null) {
            for (BluetoothDevice d : adapter.getBondedDevices()) devices.add(d);
        }
        refreshLabels();
    }

    private void startScan() {
        if (adapter.isDiscovering()) adapter.cancelDiscovery();
        loadBonded();
        boolean ok = adapter.startDiscovery();
        setStatus(ok ? "开始扫描..." : "启动扫描失败");
    }

    private void addDevice(BluetoothDevice d) {
        for (BluetoothDevice x : devices) {
            if (x.getAddress().equals(d.getAddress())) return;
        }
        devices.add(d);
        refreshLabels();
    }

    private void refreshLabels() {
        listAdapter.clear();
        for (BluetoothDevice d : devices) {
            String bond;
            switch (d.getBondState()) {
                case BluetoothDevice.BOND_BONDED: bond = "[已配对]"; break;
                case BluetoothDevice.BOND_BONDING: bond = "[配对中]"; break;
                default: bond = "[未配对]"; break;
            }
            listAdapter.add(bond + " " + name(d) + "\n" + d.getAddress());
        }
        listAdapter.notifyDataSetChanged();
    }

    private String name(BluetoothDevice d) {
        String n = d.getName();
        return (n == null || n.length() == 0) ? "(未知设备)" : n;
    }

    private void setStatus(final String s) {
        runOnUiThread(new Runnable() {
            public void run() {
                status.setText(s);
                Toast.makeText(MainActivity.this, s, Toast.LENGTH_SHORT).show();
            }
        });
    }
}
