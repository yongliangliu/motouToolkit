#!/bin/sh
# Recover the AILABS_X1 adbd when the daemon is alive but its TCP transport is
# no longer making progress.  This runs as a child of android-tools-adbd.service.
# Killing the daemon with SIGKILL deliberately triggers the vendor unit's
# Restart=on-failure policy; systemd then replaces both daemon and watchdog.

set -u

TAG="ailabs-x1-adbd-watchdog"
PORT_HEX="15B3"
PROC_TCP="${AILABS_ADBD_WATCHDOG_PROC_TCP:-/proc/net/tcp}"
STARTUP_GRACE="${AILABS_ADBD_WATCHDOG_STARTUP_GRACE:-30}"
CHECK_INTERVAL="${AILABS_ADBD_WATCHDOG_CHECK_INTERVAL:-15}"
FAIL_LIMIT="${AILABS_ADBD_WATCHDOG_FAIL_LIMIT:-3}"
STATE_DIR="/data/usr/var/lib/ailabs-x1-adbd-watchdog"

log_message() {
    logger -t "$TAG" -- "$*"
}

is_positive_integer() {
    case "$1" in
        ''|*[!0-9]*|0) return 1 ;;
        *) return 0 ;;
    esac
}

for value in "$STARTUP_GRACE" "$CHECK_INTERVAL" "$FAIL_LIMIT"; do
    is_positive_integer "$value" || {
        log_message "invalid watchdog timing value: $value"
        exit 2
    }
done

socket_belongs_to_pid() {
    socket_inode="$1"
    socket_pid="$2"

    for fd in /proc/"$socket_pid"/fd/*; do
        [ "$(readlink "$fd" 2>/dev/null)" = "socket:[$socket_inode]" ] && return 0
    done
    return 1
}

find_transport_problem() {
    transport_pid="$1"
    listener_found=0
    close_wait_signature=""
    queued_input_signature=""

    while IFS=' ' read -r socket_state socket_queue socket_inode; do
        [ -n "$socket_inode" ] || continue
        socket_belongs_to_pid "$socket_inode" "$transport_pid" || continue

        case "$socket_state" in
            0A) listener_found=1 ;;
            08)
                [ -n "$close_wait_signature" ] || close_wait_signature="$socket_inode"
                ;;
        esac

        receive_queue="${socket_queue#*:}"
        if [ "$receive_queue" != "00000000" ] && [ -z "$queued_input_signature" ]; then
            queued_input_signature="$socket_inode:$receive_queue"
        fi
    done <<EOF
$(awk -v port=":$PORT_HEX" '
    NR > 1 && substr($2, length($2) - length(port) + 1) == port {
        print $4, $5, $10
    }
' "$PROC_TCP" 2>/dev/null)
EOF

    if [ "$listener_found" -ne 1 ]; then
        printf '%s\n' "tcp-5555-listener-missing"
    elif [ -n "$close_wait_signature" ]; then
        printf '%s:%s\n' "persistent-close-wait" "$close_wait_signature"
    elif [ -n "$queued_input_signature" ]; then
        printf '%s:%s\n' "persistent-unread-input" "$queued_input_signature"
    fi
}

sleep "$STARTUP_GRACE"

consecutive_failures=0
last_reason=""

while :; do
    daemon_pid="$(pidof ailabs-x1-adbd 2>/dev/null | awk '{ print $1 }')"

    if [ -z "$daemon_pid" ] || [ ! -r "/proc/$daemon_pid/stat" ]; then
        # systemd already handles a daemon that exited.  This watcher will be
        # removed with the old service cgroup when the replacement starts.
        consecutive_failures=0
        last_reason=""
        sleep "$CHECK_INTERVAL"
        continue
    fi

    process_state="$(awk '{ print $3 }' "/proc/$daemon_pid/stat" 2>/dev/null)"
    case "$process_state" in
        T|t|Z|X|x) reason="process-state-$process_state" ;;
        *) reason="$(find_transport_problem "$daemon_pid")" ;;
    esac

    if [ -n "$reason" ]; then
        if [ "$reason" = "$last_reason" ]; then
            consecutive_failures=$((consecutive_failures + 1))
        else
            consecutive_failures=1
            last_reason="$reason"
        fi

        log_message "suspect pid=$daemon_pid reason=$reason check=$consecutive_failures/$FAIL_LIMIT"
    else
        consecutive_failures=0
        last_reason=""
    fi

    if [ "$consecutive_failures" -ge "$FAIL_LIMIT" ]; then
        reason_name="${reason%%:*}"
        reason_signature="${reason#*:}"
        mkdir -p "$STATE_DIR"
        {
            printf 'time=%s\n' "$(date '+%Y-%m-%dT%H:%M:%S%z')"
            printf 'pid=%s\n' "$daemon_pid"
            printf 'reason=%s\n' "$reason_name"
            if [ "$reason_signature" != "$reason_name" ]; then
                printf 'signature=%s\n' "$reason_signature"
            fi
        } >"$STATE_DIR/last-recovery"
        log_message "recovering pid=$daemon_pid reason=$reason"
        kill -KILL "$daemon_pid"
        exit 0
    fi

    sleep "$CHECK_INTERVAL"
done
