#!/system/bin/sh

# Install the verified MotouRemote APK as the system persistent baseline.
# The running data-app update is not removed and the device is never rebooted automatically.

SOURCE=/data/local/tmp/motou-remote-system.apk
TARGET=/system/priv-app/MotouRemote.apk
TEMP=/system/priv-app/.MotouRemote.apk.new
LOG=/data/local/tmp/motou-remote-system.install.log
STATUS=/data/local/tmp/motou-remote-system.install.ok
APK_SHA256=fa0c35325f05b659197dcffa6a7a32f82b7eff76f399e080450faa37a80d56c0
PREVIOUS_APK_SHA256=888b7661285f165a7ff050c52660eedad32970a74da8cf8db6c908fa11c3bbbf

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
    busybox rm -f "$TEMP" 2>/dev/null
    if system_is_rw; then remount_system_ro || say "ERROR: /system 无法恢复只读"; fi
    exit 1
}

[ "$(busybox id -u)" = 0 ] || fail "必须由真正 root 执行"
[ "$(sha256_file "$SOURCE")" = "$APK_SHA256" ] || fail "APK 源文件校验不匹配"
if [ -e "$TARGET" ]; then
    target_sha=$(sha256_file "$TARGET")
    [ "$target_sha" = "$APK_SHA256" ] || [ "$target_sha" = "$PREVIOUS_APK_SHA256" ] \
        || fail "目标 APK 已存在但内容未知"
fi
[ -d /system/priv-app ] || fail "固件没有 /system/priv-app"

remount_system_rw || fail "/system 重新挂载为可写失败"
system_is_rw || fail "/system 仍不是可写状态"
busybox rm -f "$TEMP"
busybox cp "$SOURCE" "$TEMP" || fail "复制 APK 失败"
busybox chown 0:0 "$TEMP" || fail "设置 APK 属主失败"
busybox chmod 0644 "$TEMP" || fail "设置 APK 权限失败"
[ "$(sha256_file "$TEMP")" = "$APK_SHA256" ] || fail "APK 临时文件校验失败"
busybox mv -f "$TEMP" "$TARGET" || fail "提交 APK 失败"
sync
[ "$(sha256_file "$TARGET")" = "$APK_SHA256" ] || fail "APK 落盘校验失败"
remount_system_ro || fail "/system 恢复只读失败"
system_is_rw && fail "/system 恢复后仍为可写"

echo "$APK_SHA256 target=$TARGET reboot_required=1" >"$STATUS"
chmod 0644 "$STATUS"
say "系统 APK 安装完成；未自动重启，当前 data app 继续运行"
exit 0
