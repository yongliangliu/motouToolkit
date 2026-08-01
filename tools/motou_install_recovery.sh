#!/system/bin/sh

# Preserve the stock recovery check, then keep the local MotouRemote root daemon alive.

STOCK_SCRIPT=/system/etc/install-recovery.motou-stock.sh
ROOT_DAEMON=/system/xbin/motou-root/motou-rootd
ROOT_LOG=/data/local/tmp/motou-rootd.log

if [ -x "$STOCK_SCRIPT" ]; then
    "$STOCK_SCRIPT"
    stock_status=$?
    log -t motou-rootd "stock install-recovery completed status=$stock_status"
else
    log -t motou-rootd "stock install-recovery backup missing"
fi

while true; do
    if [ -x "$ROOT_DAEMON" ]; then
        "$ROOT_DAEMON" >>"$ROOT_LOG" 2>&1
        daemon_status=$?
        log -t motou-rootd "root daemon exited status=$daemon_status; restarting"
    else
        log -t motou-rootd "root daemon binary missing; waiting"
    fi
    sleep 2
done
