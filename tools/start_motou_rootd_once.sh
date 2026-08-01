#!/system/bin/sh

# Start the staged root daemon for validation only. Persistence is installed separately.

DAEMON=/data/local/tmp/motou-rootd
PID_FILE=/data/local/tmp/motou-rootd.pid
LOG=/data/local/tmp/motou-rootd.log
EXPECTED_SHA256=2140f24e8d6075c2201534c4a55266c40b078fcd2d481b56b12780de0e011165

sha256_file() { busybox sha256sum "$1" 2>/dev/null | busybox awk '{print $1}'; }
fail() { echo "ERROR: $*"; exit 1; }

[ "$(busybox id -u)" = 0 ] || fail "must run as root"
[ "$(sha256_file "$DAEMON")" = "$EXPECTED_SHA256" ] || fail "daemon hash mismatch"

if [ -r "$PID_FILE" ]; then
    old_pid=$(busybox cat "$PID_FILE" 2>/dev/null)
    case "$old_pid" in
        ''|*[!0-9]*) ;;
        *)
            if kill -0 "$old_pid" 2>/dev/null; then
                echo "motou-rootd already running pid=$old_pid"
                exit 0
            fi
            ;;
    esac
fi

chmod 0755 "$DAEMON" || fail "chmod daemon failed"
"$DAEMON" </dev/null >>"$LOG" 2>&1 &
daemon_pid=$!
sleep 1
kill -0 "$daemon_pid" 2>/dev/null || fail "daemon exited; inspect $LOG"
busybox grep -q "@motou.rootd.v1" /proc/net/unix \
    || fail "daemon socket is not listening"
echo "motou-rootd started pid=$daemon_pid"
