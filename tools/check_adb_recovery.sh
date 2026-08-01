#!/system/bin/sh

# Read the device's ADB switch through a root/system command channel.
# This diagnostic helper never changes the setting.

OUT=/data/local/tmp/adb-recovery-check.txt
umask 022

value=$(settings get global adb_enabled 2>&1)

{
    echo "adb_enabled=$value"
    echo "init_svc_adbd=$(getprop init.svc.adbd)"
    echo "service_adb_tcp_port=$(getprop service.adb.tcp.port)"
} >"$OUT"

chmod 0644 "$OUT"
exit 0
