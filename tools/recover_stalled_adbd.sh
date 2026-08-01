#!/system/bin/sh

# Recover the old MagicCast adbd when one LAN client monopolizes its transport loop.
# Usage (root only): sh recover_stalled_adbd.sh <temporary-block-ip> [hold-seconds]
# The INPUT rule is scoped to TCP/5555 and is always removed on normal exit/signals.

BLOCK_IP="$1"
HOLD_SECONDS="${2:-20}"
RULE_ADDED=0

say() { echo "$(date '+%Y-%m-%d %H:%M:%S') $*"; }

cleanup() {
    if [ "$RULE_ADDED" = 1 ]; then
        iptables -D INPUT -s "$BLOCK_IP" -p tcp --dport 5555 -j REJECT 2>/dev/null
        RULE_ADDED=0
        say "temporary TCP/5555 block removed for $BLOCK_IP"
    fi
}

trap cleanup EXIT HUP INT TERM

[ "$(busybox id -u)" = 0 ] || { say "ERROR: root required"; exit 1; }
echo "$BLOCK_IP" | busybox grep -Eq '^[0-9]{1,3}(\.[0-9]{1,3}){3}$' \
    || { say "ERROR: invalid IPv4 address"; exit 1; }
echo "$HOLD_SECONDS" | busybox grep -Eq '^[0-9]{1,3}$' \
    || { say "ERROR: invalid hold seconds"; exit 1; }
[ "$HOLD_SECONDS" -ge 5 ] && [ "$HOLD_SECONDS" -le 60 ] \
    || { say "ERROR: hold seconds must be 5-60"; exit 1; }

say "temporarily blocking $BLOCK_IP -> TCP/5555"
iptables -I INPUT 1 -s "$BLOCK_IP" -p tcp --dport 5555 -j REJECT \
    || { say "ERROR: unable to add temporary firewall rule"; exit 1; }
RULE_ADDED=1

say "restarting adbd without changing adb_enabled"
stop adbd || { say "ERROR: stop adbd failed"; exit 1; }
sleep 2
start adbd || { say "ERROR: start adbd failed"; exit 1; }

say "adbd=$(getprop init.svc.adbd) tcp_port=$(getprop service.adb.tcp.port)"
netstat -lnt 2>&1 | busybox grep -E '(^|[.:])5555[[:space:]]' \
    || { say "ERROR: TCP/5555 is not listening"; exit 1; }

say "holding temporary block for ${HOLD_SECONDS}s so the intended client can reconnect"
sleep "$HOLD_SECONDS"
say "recovery window complete"
exit 0
