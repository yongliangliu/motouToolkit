#!/system/bin/sh

# Restore the verified MagicCast_M18C Bluetooth.odex backup.
# This is firmware-specific, root-only, hash-gated, atomic, and never reboots automatically.

TARGET=/system/app/Bluetooth.odex
BACKUP=/data/local/tmp/Bluetooth.odex.original-9eaa9a82
PATCH=/data/local/tmp/Bluetooth-a2dp.odex
SYSTEM_TEMP=/system/app/.Bluetooth.odex.motou-rollback
LOG=/data/local/tmp/Bluetooth-a2dp.rollback.log
STATUS=/data/local/tmp/Bluetooth-a2dp.rollback.ok

ORIGINAL_SHA256=9eaa9a8215dfb92540c2cb77eacbb2fd343be15cc633941f3f40ff0fd06dfe2a
PATCHED_SHA256=1f1f39238c2824057a4e4e8e2d7a6dbacfacbb4d2ace9cf7568f517b79a875d0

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

say "开始回滚 MagicCast_M18C Bluetooth A2DP 补丁"
[ "$(busybox id -u)" = 0 ] || fail "必须由 root 执行"
[ "$(sha256_file "$BACKUP")" = "$ORIGINAL_SHA256" ] || fail "原始备份不存在或校验失败"

target_sha=$(sha256_file "$TARGET")
if [ "$target_sha" = "$ORIGINAL_SHA256" ]; then
    say "目标已经是原始版本，无需替换"
else
    [ "$target_sha" = "$PATCHED_SHA256" ] || fail "目标不是已确认的补丁版本"
    remount_system_rw || fail "/system 重新挂载为可写失败"
    system_is_rw || fail "/system 仍不是可写状态"

    busybox rm -f "$SYSTEM_TEMP"
    busybox cp "$BACKUP" "$SYSTEM_TEMP" || fail "复制原始备份失败"
    busybox chown 0:0 "$SYSTEM_TEMP" || fail "设置原始文件属主失败"
    busybox chmod 0644 "$SYSTEM_TEMP" || fail "设置原始文件权限失败"
    [ "$(sha256_file "$SYSTEM_TEMP")" = "$ORIGINAL_SHA256" ] \
        || fail "system 临时文件校验失败"
    busybox mv -f "$SYSTEM_TEMP" "$TARGET" || fail "原子替换原始 ODEX 失败"
    sync

    if [ "$(sha256_file "$TARGET")" != "$ORIGINAL_SHA256" ]; then
        # 极端落盘异常时仅接受已知补丁文件作为反向恢复源。
        [ "$(sha256_file "$PATCH")" = "$PATCHED_SHA256" ] \
            || fail "原始文件落盘失败且补丁恢复源不可用"
        busybox cp "$PATCH" "$SYSTEM_TEMP" || fail "恢复补丁临时文件失败"
        busybox chown 0:0 "$SYSTEM_TEMP" && busybox chmod 0644 "$SYSTEM_TEMP" \
            || fail "恢复补丁文件属性失败"
        busybox mv -f "$SYSTEM_TEMP" "$TARGET" || fail "恢复补丁版本失败"
        sync
        fail "原始文件落盘校验失败，已恢复补丁版本"
    fi
fi

remount_system_ro || fail "/system 恢复只读失败"
system_is_rw && fail "/system 恢复后仍为可写"

# Manifest 原始资源同样禁用 A2DP；显式禁用 override，避免原始 ODEX 下误启动服务。
pm disable --user 0 com.android.bluetooth/.a2dp.A2dpService >/dev/null 2>&1 \
    || fail "禁用 A2DP component override 失败"
pm disable --user 0 com.android.bluetooth/.hfp.HeadsetService >/dev/null 2>&1 || true

echo "$ORIGINAL_SHA256 restored" >"$STATUS"
say "回滚完成；/system 已恢复只读。重启后原始蓝牙配置生效（脚本不会自动重启）"
exit 0
