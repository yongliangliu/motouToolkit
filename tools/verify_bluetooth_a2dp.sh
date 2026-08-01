#!/system/bin/sh

# Read-only MagicCast_M18C Bluetooth/A2DP diagnostics.

echo "=== identity ==="
id

echo "=== Bluetooth ODEX ==="
busybox sha256sum /system/app/Bluetooth.odex 2>&1
busybox awk '$2 == "/system" {print}' /proc/mounts

echo "=== component overrides ==="
dumpsys package com.android.bluetooth 2>&1 \
  | busybox grep -A8 -B2 -E 'User 0:|enabledComponents:|disabledComponents:|A2dpService|HeadsetService' \
  | busybox tail -n 36

echo "=== services and processes ==="
service check bluetooth_manager 2>&1
service check bluetooth_profile_manager 2>&1
ps 2>&1 | busybox grep -E '[c]om.android.bluetooth|[b]luetoothd' \
  || echo "bluetooth_process=not-running"

echo "=== recent profile log ==="
logcat -d -v time -s BluetoothManagerService:V AdapterService:V A2dpService:V \
  A2dpStateMachine:V BluetoothA2dpService:V BluetoothProfileManager:V AndroidRuntime:E '*:S' \
  2>&1 | busybox tail -n 60

echo "=== audio routing ==="
dumpsys audio 2>&1 \
  | busybox grep -i -E 'a2dp|bluetooth|connected devices|stream_music|devices:' \
  | busybox tail -n 80
dumpsys media.audio_policy 2>&1 \
  | busybox grep -i -E 'a2dp|bluetooth|output|device' \
  | busybox tail -n 80

exit 0
