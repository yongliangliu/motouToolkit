#!/system/bin/sh

# Remove only the exact MotouRemote system APK installed by this project.
# The currently installed /data app is left untouched and no reboot is performed.

TARGET=/system/priv-app/MotouRemote.apk
LOG=/data/local/tmp/motou-remote-system.rollback.log
APK_SHA256=a961a40379fdd804a5e8a1b9bed080ccc15e10c3f9bffb0b5eec6318b7ef3695

exec >"$LOG" 2>&1
say() { echo "$(date '+%Y-%m-%d %H:%M:%S') $*"; }
sha256_file() { busybox sha256sum "$1" 2>/dev/null | busybox awk '{print $1}'; }
system_device() { busybox awk '$2 == "/system" {print $1; exit}' /proc/mounts; }
system_options() { busybox awk '$2 == "/system" {print $4; exit}' /proc/mounts; }
system_is_rw() { case ",$(system_options)," in *,rw,*) return 0 ;; *) return 1 ;; esac; }
remount_system_rw() {
    mount -o remount,rw /system 2>/dev/null && return 0
    busybox mount -o remount,rw "$(system_device)" /system 2>/dev/null
}
remount_system_ro() {
    mount -o remount,ro /system 2>/dev/null && return 0
    busybox mount -o remount,ro "$(system_device)" /system 2>/dev/null
}
fail() {
    say "ERROR: $*"
    if system_is_rw; then remount_system_ro || say "ERROR: /system 无法恢复只读"; fi
    exit 1
}

[ "$(busybox id -u)" = 0 ] || fail "必须由真正 root 执行"
if [ ! -e "$TARGET" ]; then
    say "系统 APK 不存在，无需回滚"
    exit 0
fi
[ "$(sha256_file "$TARGET")" = "$APK_SHA256" ] || fail "目标 APK 内容未知，拒绝删除"
remount_system_rw || fail "/system 重新挂载为可写失败"
busybox rm -f "$TARGET" || fail "删除系统 APK 失败"
sync
remount_system_ro || fail "/system 恢复只读失败"
system_is_rw && fail "/system 恢复后仍为可写"
say "系统 APK 已移除；data app 未改动，未自动重启"
exit 0
