#!/system/bin/sh

# Restore the exact stock flash_recovery script and remove only hash-approved daemon files.

ROOT_DIR=/system/xbin/motou-root
TARGET_DAEMON=$ROOT_DIR/motou-rootd
RECOVERY_SCRIPT=/system/etc/install-recovery.sh
STOCK_SCRIPT=/system/etc/install-recovery.motou-stock.sh
RESTORE_TEMP=/system/etc/.install-recovery.stock.restore
LOG=/data/local/tmp/motou-rootd.rollback.log

DAEMON_SHA256=2140f24e8d6075c2201534c4a55266c40b078fcd2d481b56b12780de0e011165
WRAPPER_SHA256=c8ba7d39795c8555fcd7d4386efa571e8b62a8814a612a64843a528fa85edb78
STOCK_SHA256=622cd2f0220053801eb43de7c4e1948982a87d8e8c3b0fd7194cff96b4ce42df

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
    busybox rm -f "$RESTORE_TEMP" 2>/dev/null
    if system_is_rw; then remount_system_ro || say "ERROR: /system 无法恢复只读"; fi
    exit 1
}

[ "$(busybox id -u)" = 0 ] || fail "必须由真正 root 执行"
current_hash=$(sha256_file "$RECOVERY_SCRIPT")
if [ "$current_hash" = "$STOCK_SHA256" ] && [ ! -e "$TARGET_DAEMON" ]; then
    say "已是 stock 状态，无需回滚"
    exit 0
fi
[ "$current_hash" = "$WRAPPER_SHA256" ] || fail "当前 install-recovery.sh 内容未知"
[ "$(sha256_file "$STOCK_SCRIPT")" = "$STOCK_SHA256" ] || fail "stock recovery 备份校验失败"
[ ! -e "$TARGET_DAEMON" ] || [ "$(sha256_file "$TARGET_DAEMON")" = "$DAEMON_SHA256" ] \
    || fail "daemon 内容未知"

stop flash_recovery 2>/dev/null
sleep 1
remount_system_rw || fail "/system 重新挂载为可写失败"
busybox cp "$STOCK_SCRIPT" "$RESTORE_TEMP" || fail "复制 stock recovery 失败"
busybox chown 0:0 "$RESTORE_TEMP" || fail "设置 stock recovery 属主失败"
busybox chmod 0544 "$RESTORE_TEMP" || fail "设置 stock recovery 权限失败"
[ "$(sha256_file "$RESTORE_TEMP")" = "$STOCK_SHA256" ] || fail "stock recovery 临时校验失败"
busybox mv -f "$RESTORE_TEMP" "$RECOVERY_SCRIPT" || fail "恢复 stock recovery 失败"
busybox rm -f "$TARGET_DAEMON" || fail "删除 daemon 失败"
busybox rmdir "$ROOT_DIR" 2>/dev/null || true
sync
remount_system_ro || fail "/system 恢复只读失败"
system_is_rw && fail "/system 恢复后仍为可写"
start flash_recovery 2>/dev/null
say "回滚完成；stock recovery 已恢复，本地 root daemon 已移除"
exit 0
