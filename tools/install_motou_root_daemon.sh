#!/system/bin/sh

# Persist the UID-authenticated MotouRemote root daemon through init's existing
# flash_recovery service. The stock recovery repair script is preserved byte-for-byte.

SOURCE_DAEMON=/data/local/tmp/motou-rootd
SOURCE_WRAPPER=/data/local/tmp/motou-install-recovery.sh
ROOT_DIR=/system/xbin/motou-root
TARGET_DAEMON=$ROOT_DIR/motou-rootd
TARGET_DAEMON_TEMP=$ROOT_DIR/.motou-rootd.new
RECOVERY_SCRIPT=/system/etc/install-recovery.sh
STOCK_SCRIPT=/system/etc/install-recovery.motou-stock.sh
STOCK_TEMP=/system/etc/.install-recovery.motou-stock.new
WRAPPER_TEMP=/system/etc/.install-recovery.motou.new
PID_FILE=/data/local/tmp/motou-rootd.pid
LOG=/data/local/tmp/motou-rootd.install.log
STATUS=/data/local/tmp/motou-rootd.install.ok

DAEMON_SHA256=2140f24e8d6075c2201534c4a55266c40b078fcd2d481b56b12780de0e011165
WRAPPER_SHA256=c8ba7d39795c8555fcd7d4386efa571e8b62a8814a612a64843a528fa85edb78
STOCK_SHA256=622cd2f0220053801eb43de7c4e1948982a87d8e8c3b0fd7194cff96b4ce42df
LEGACY_BRIDGE_SHA256=2dd26a5852aa79753bf60a2dfd74824e9427f84b799b7403792574a6420283c6
LEGACY_BUSYBOX_SHA256=86bff69175e1eaa9fb8952bc24fb43d6720341065e0fe4f99ca0225ce1b81024
LEGACY_MKSH_SHA256=409c25c4ede9d24896d402764d5d4ef3e1a280066ce3c748a93cfb483b4df5cb

exec >"$LOG" 2>&1

committed=0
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

restore_stock_after_failure() {
    say "回滚未通过验证的本地 root daemon"
    stop flash_recovery 2>/dev/null
    sleep 1
    remount_system_rw || return 1
    if [ "$(sha256_file "$STOCK_SCRIPT")" = "$STOCK_SHA256" ]; then
        busybox cp "$STOCK_SCRIPT" "$WRAPPER_TEMP" || return 1
        busybox chown 0:0 "$WRAPPER_TEMP" || return 1
        busybox chmod 0544 "$WRAPPER_TEMP" || return 1
        busybox mv -f "$WRAPPER_TEMP" "$RECOVERY_SCRIPT" || return 1
    fi
    busybox rm -f "$TARGET_DAEMON" "$TARGET_DAEMON_TEMP"
    sync
    remount_system_ro || return 1
    start flash_recovery 2>/dev/null
    return 0
}

fail() {
    say "ERROR: $*"
    if [ "$committed" = 1 ]; then
        restore_stock_after_failure || say "ERROR: 自动回滚 root daemon 失败"
    else
        busybox rm -f "$TARGET_DAEMON_TEMP" "$STOCK_TEMP" "$WRAPPER_TEMP" 2>/dev/null
        if system_is_rw; then remount_system_ro || say "ERROR: /system 无法恢复只读"; fi
    fi
    exit 1
}

check_legacy_file() {
    legacy_path=$1
    legacy_hash=$2
    [ ! -e "$legacy_path" ] || [ "$(sha256_file "$legacy_path")" = "$legacy_hash" ] \
        || fail "发现未知旧 bridge 文件: $legacy_path"
}

say "开始安装 MotouRemote 本地 root daemon"
[ "$(busybox id -u)" = 0 ] || fail "必须由真正 root 执行"
[ "$(sha256_file "$SOURCE_DAEMON")" = "$DAEMON_SHA256" ] || fail "daemon 源文件校验不匹配"
[ "$(sha256_file "$SOURCE_WRAPPER")" = "$WRAPPER_SHA256" ] || fail "启动包装脚本校验不匹配"

current_recovery_hash=$(sha256_file "$RECOVERY_SCRIPT")
case "$current_recovery_hash" in
    "$STOCK_SHA256"|"$WRAPPER_SHA256") ;;
    *) fail "install-recovery.sh 内容未知: $current_recovery_hash" ;;
esac
if [ -e "$STOCK_SCRIPT" ]; then
    [ "$(sha256_file "$STOCK_SCRIPT")" = "$STOCK_SHA256" ] \
        || fail "stock recovery 备份内容未知"
elif [ "$current_recovery_hash" != "$STOCK_SHA256" ]; then
    fail "已安装包装脚本但 stock recovery 备份缺失"
fi
if [ -e "$TARGET_DAEMON" ]; then
    [ "$(sha256_file "$TARGET_DAEMON")" = "$DAEMON_SHA256" ] \
        || fail "目标 daemon 内容未知"
fi
check_legacy_file "$ROOT_DIR/bridge" "$LEGACY_BRIDGE_SHA256"
check_legacy_file "$ROOT_DIR/busybox" "$LEGACY_BUSYBOX_SHA256"
check_legacy_file "$ROOT_DIR/sh" "$LEGACY_MKSH_SHA256"

remount_system_rw || fail "/system 重新挂载为可写失败"
system_is_rw || fail "/system 仍不是可写状态"
busybox mkdir -p "$ROOT_DIR" || fail "创建 daemon 目录失败"
busybox chown 0:0 "$ROOT_DIR" || fail "设置 daemon 目录属主失败"
busybox chmod 0755 "$ROOT_DIR" || fail "设置 daemon 目录权限失败"

if [ ! -e "$STOCK_SCRIPT" ]; then
    busybox cp "$RECOVERY_SCRIPT" "$STOCK_TEMP" || fail "备份 stock recovery 失败"
    busybox chown 0:0 "$STOCK_TEMP" || fail "设置 stock 备份属主失败"
    busybox chmod 0544 "$STOCK_TEMP" || fail "设置 stock 备份权限失败"
    [ "$(sha256_file "$STOCK_TEMP")" = "$STOCK_SHA256" ] || fail "stock 备份校验失败"
    busybox mv -f "$STOCK_TEMP" "$STOCK_SCRIPT" || fail "提交 stock 备份失败"
fi

busybox rm -f "$TARGET_DAEMON_TEMP" "$WRAPPER_TEMP"
busybox cp "$SOURCE_DAEMON" "$TARGET_DAEMON_TEMP" || fail "复制 daemon 失败"
busybox chown 0:0 "$TARGET_DAEMON_TEMP" || fail "设置 daemon 属主失败"
busybox chmod 0755 "$TARGET_DAEMON_TEMP" || fail "设置 daemon 权限失败"
[ "$(sha256_file "$TARGET_DAEMON_TEMP")" = "$DAEMON_SHA256" ] || fail "daemon 临时文件校验失败"

busybox cp "$SOURCE_WRAPPER" "$WRAPPER_TEMP" || fail "复制启动包装脚本失败"
busybox chown 0:0 "$WRAPPER_TEMP" || fail "设置启动包装脚本属主失败"
busybox chmod 0755 "$WRAPPER_TEMP" || fail "设置启动包装脚本权限失败"
[ "$(sha256_file "$WRAPPER_TEMP")" = "$WRAPPER_SHA256" ] || fail "启动包装脚本临时校验失败"

busybox mv -f "$TARGET_DAEMON_TEMP" "$TARGET_DAEMON" || fail "提交 daemon 失败"
busybox mv -f "$WRAPPER_TEMP" "$RECOVERY_SCRIPT" || fail "提交启动包装脚本失败"
committed=1

# 只删除已知哈希的失败 setuid 实验文件。
busybox rm -f "$ROOT_DIR/bridge" "$ROOT_DIR/busybox" "$ROOT_DIR/sh" \
    || fail "清理旧 bridge 文件失败"
sync

[ "$(sha256_file "$TARGET_DAEMON")" = "$DAEMON_SHA256" ] || fail "daemon 落盘校验失败"
[ "$(sha256_file "$RECOVERY_SCRIPT")" = "$WRAPPER_SHA256" ] || fail "启动包装脚本落盘校验失败"
[ "$(sha256_file "$STOCK_SCRIPT")" = "$STOCK_SHA256" ] || fail "stock recovery 备份落盘校验失败"
remount_system_ro || fail "/system 恢复只读失败"
system_is_rw && fail "/system 恢复后仍为可写"

# 停止旧的 flash_recovery 实例；从临时 daemon 自安装时，强制结束持有 socket
# 的父 daemon，当前安装脚本位于独立进程组中，会继续完成切换。
if [ "$(getprop init.svc.flash_recovery)" = running ]; then
    stop flash_recovery 2>/dev/null
    sleep 1
fi
if [ -r "$PID_FILE" ]; then
    old_pid=$(busybox cat "$PID_FILE" 2>/dev/null)
    case "$old_pid" in
        ''|*[!0-9]*) ;;
        *)
            if kill -0 "$old_pid" 2>/dev/null; then
                kill -9 "$old_pid" 2>/dev/null
                sleep 1
            fi
            ;;
    esac
fi
busybox rm -f "$PID_FILE"

start flash_recovery 2>/dev/null || fail "无法启动 flash_recovery 服务"
attempt=0
ready=0
while [ "$attempt" -lt 30 ]; do
    if busybox grep -q "@motou.rootd.v1" /proc/net/unix 2>/dev/null; then
        ready=1
        break
    fi
    sleep 1
    attempt=$((attempt + 1))
done
[ "$ready" = 1 ] || fail "30 秒内未发现 motou.rootd.v1 socket"
[ "$(getprop init.svc.flash_recovery)" = running ] || fail "flash_recovery 未保持运行"

echo "$DAEMON_SHA256 wrapper=$WRAPPER_SHA256 stock=$STOCK_SHA256" >"$STATUS"
chmod 0644 "$STATUS"
say "安装完成；本地 root daemon 已由 init 托管并在线"
exit 0
