#!/system/bin/sh

# Read-only verification for the MagicCast_M18C ras-nopoll recovery channel.
# Keep this script free of settings put, setprop, start/stop and file writes.

echo "=== identity ==="
id

echo "=== adb setting ==="
echo "adb_enabled=$(settings get global adb_enabled 2>&1)"

echo "=== adbd properties ==="
echo "init_svc_adbd=$(getprop init.svc.adbd)"
echo "service_adb_tcp_port=$(getprop service.adb.tcp.port)"
echo "persist_sys_usb_config=$(getprop persist.sys.usb.config)"
echo "sys_usb_config=$(getprop sys.usb.config)"

echo "=== tcp 5555 listener ==="
netstat -lnt 2>&1 | busybox grep -E '(^|[.:])5555[[:space:]]' || echo "tcp_5555_listener=not-found"

echo "=== ras processes ==="
ps 2>&1 | busybox grep -E '[r]as-(daemon|nopoll)' || echo "ras_process=not-found"

echo "=== recent adb/ras log ==="
logcat -d -v time -s remote-ras:D ADB_SERVICES:V adbd:V '*:S' 2>&1 | busybox tail -n 24

exit 0
