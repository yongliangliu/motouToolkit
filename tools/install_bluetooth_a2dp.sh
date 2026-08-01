#!/system/bin/sh

# MagicCast_M18C (192.168.1.46) Bluetooth A2DP ODEX installer.
# This script is intentionally firmware-specific and refuses unknown inputs.

TARGET=/system/app/Bluetooth.odex
PATCH=/data/local/tmp/Bluetooth-a2dp.odex
BACKUP=/data/local/tmp/Bluetooth.odex.original-9eaa9a82
SYSTEM_TEMP=/system/app/.Bluetooth.odex.motou-new
BACKUP_TEMP=/data/local/tmp/.Bluetooth.odex.original-9eaa9a82.tmp
STATUS_TEMP=/data/local/tmp/.Bluetooth-a2dp.install.ok.tmp
STATUS=/data/local/tmp/Bluetooth-a2dp.install.ok
LOG=/data/local/tmp/Bluetooth-a2dp.install.log

ORIGINAL_SHA256=9eaa9a8215dfb92540c2cb77eacbb2fd343be15cc633941f3f40ff0fd06dfe2a
PATCHED_SHA256=1f1f39238c2824057a4e4e8e2d7a6dbacfacbb4d2ace9cf7568f517b79a875d0

exec >"$LOG" 2>&1

say() {
    echo "$(date '+%Y-%m-%d %H:%M:%S') $*"
}

sha256_file() {
    busybox sha256sum "$1" 2>/dev/null | busybox awk '{print $1}'
}

system_device() {
    busybox awk '$2 == "/system" {print $1; exit}' /proc/mounts
}

system_options() {
    busybox awk '$2 == "/system" {print $4; exit}' /proc/mounts
}

system_is_rw() {
    case ",$(system_options)," in
        *,rw,*) return 0 ;;
        *) return 1 ;;
    esac
}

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
    if system_is_rw; then
        remount_system_ro || say "ERROR: /system 无法恢复只读"
    fi
    exit 1
}

restore_original() {
    say "补丁落盘校验失败，尝试从设备端备份恢复"
    busybox cp "$BACKUP" "$SYSTEM_TEMP" || return 1
    busybox chown 0:0 "$SYSTEM_TEMP" || return 1
    busybox chmod 0644 "$SYSTEM_TEMP" || return 1
    [ "$(sha256_file "$SYSTEM_TEMP")" = "$ORIGINAL_SHA256" ] || return 1
    busybox mv -f "$SYSTEM_TEMP" "$TARGET" || return 1
    sync
    [ "$(sha256_file "$TARGET")" = "$ORIGINAL_SHA256" ]
}

say "开始安装 MagicCast_M18C Bluetooth A2DP 补丁"

[ "$(busybox id -u)" = "0" ] || fail "必须由 root 执行"
[ -f "$TARGET" ] || fail "目标文件不存在: $TARGET"
[ -f "$PATCH" ] || fail "补丁文件不存在: $PATCH"

target_sha=$(sha256_file "$TARGET")
patch_sha=$(sha256_file "$PATCH")
say "目标 SHA-256: $target_sha"
say "补丁 SHA-256: $patch_sha"

[ "$patch_sha" = "$PATCHED_SHA256" ] || fail "补丁校验不匹配"

if [ "$target_sha" = "$PATCHED_SHA256" ]; then
    say "目标已经是补丁版本，无需重复安装"
    remount_system_ro || fail "/system 无法确认只读"
    echo "$PATCHED_SHA256 already-patched" >"$STATUS_TEMP"
    busybox mv -f "$STATUS_TEMP" "$STATUS"
    exit 0
fi

[ "$target_sha" = "$ORIGINAL_SHA256" ] || fail "目标固件不是已确认的原始版本"

if [ -e "$BACKUP" ]; then
    [ "$(sha256_file "$BACKUP")" = "$ORIGINAL_SHA256" ] || fail "已有备份校验失败"
    say "复用已验证的设备端原始备份"
else
    busybox rm -f "$BACKUP_TEMP"
    busybox cp "$TARGET" "$BACKUP_TEMP" || fail "创建设备端备份失败"
    busybox chown 0:0 "$BACKUP_TEMP" || fail "设置备份属主失败"
    busybox chmod 0644 "$BACKUP_TEMP" || fail "设置备份权限失败"
    sync
    [ "$(sha256_file "$BACKUP_TEMP")" = "$ORIGINAL_SHA256" ] || fail "新备份校验失败"
    busybox mv -f "$BACKUP_TEMP" "$BACKUP" || fail "提交设备端备份失败"
    say "设备端原始备份已创建: $BACKUP"
fi

remount_system_rw || fail "/system 重新挂载为可写失败"
system_is_rw || fail "/system 仍不是可写状态"
say "/system 已临时挂载为可写"

busybox rm -f "$SYSTEM_TEMP"
busybox cp "$PATCH" "$SYSTEM_TEMP" || fail "复制补丁到 system 临时文件失败"
busybox chown 0:0 "$SYSTEM_TEMP" || fail "设置补丁属主失败"
busybox chmod 0644 "$SYSTEM_TEMP" || fail "设置补丁权限失败"
sync

[ "$(sha256_file "$SYSTEM_TEMP")" = "$PATCHED_SHA256" ] || fail "system 临时文件校验失败"

busybox mv -f "$SYSTEM_TEMP" "$TARGET" || fail "原子替换 Bluetooth.odex 失败"
sync

installed_sha=$(sha256_file "$TARGET")
if [ "$installed_sha" != "$PATCHED_SHA256" ]; then
    restore_original || fail "补丁校验失败且自动恢复失败"
    fail "补丁校验失败，已自动恢复原始 ODEX"
fi

remount_system_ro || fail "/system 恢复只读失败"
system_is_rw && fail "/system 恢复后仍为可写"

echo "$PATCHED_SHA256 installed" >"$STATUS_TEMP"
busybox mv -f "$STATUS_TEMP" "$STATUS"
say "安装成功；/system 已恢复只读"
exit 0
