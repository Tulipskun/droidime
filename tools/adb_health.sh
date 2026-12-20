#!/bin/bash
# Keep adb to the phone healthy.
#
# The phone runs adbd on its wlan address, and adb's mDNS discovery keeps
# advertising the same adbd under the alias "emulator-5554". That alias is not a
# second device: while it lingers, `adb devices` shows it as offline and every
# command against it stalls until the 12s timeout. The repairs here are:
#
#   1. exactly one adb server, on 5037 (a second daemon on another port makes
#      two servers fight over the same transport and the device flaps offline)
#   2. no stale "emulator-5554" alias
#   3. one live transport to SERIAL; reconnect, and if it still will not answer,
#      restart adbd over ssh 8022 (a wedged accept queue looks like an auth
#      failure and only a restart clears it)
#
# Usage: tools/adb_health.sh [--check]
#   --check  report status and exit non-zero when not healthy, change nothing

set -uo pipefail
export PATH=/usr/bin:/bin
export ADB_SERVER_PORT=${ADB_SERVER_PORT:-5037}
export ADB_MDNS=${ADB_MDNS:-0}
export ADB_MDNS_OPENSCREEN=0

SERIAL=${DROIDIME_SERIAL:-192.168.0.105:5555}
ALIAS=${DROIDIME_ADB_ALIAS:-emulator-5554}
SSH_TARGET=${DROIDIME_SSH:-root@127.0.0.1}
SSH_PORT=${DROIDIME_SSH_PORT:-8022}
CHECK_ONLY=0
[ "${1:-}" = "--check" ] && CHECK_ONLY=1

log() { printf '%s %s\n' "$(date +%H:%M:%S)" "$*"; }

alive() {
    # A real round trip; "already connected" after a stale transport is a lie.
    [ "$(timeout 12 adb -s "$SERIAL" shell echo ok 2>/dev/null)" = "ok" ]
}

alias_offline() {
    # The same adbd is also announced under this alias. Harmless while it works;
    # an *offline* alias is what makes every stray command stall for 12s.
    adb devices | grep -q "^$ALIAS *offline"
}

health() {
    local ok=0
    alive || { log "FAIL transport $SERIAL"; ok=1; }
    if alias_offline; then
        log "FAIL stale alias $ALIAS is offline"; ok=1
    fi
    local daemons
    daemons=$(pgrep -fc "fork-server server" 2>/dev/null || echo 0)
    if [ "$daemons" -ne 1 ]; then
        log "FAIL $daemons adb servers running (want 1)"; ok=1
    fi
    return $ok
}

if [ "$CHECK_ONLY" = "1" ]; then
    if health; then log "adb healthy"; exit 0; else exit 1; fi
fi

# 1. one server only: kill daemons that are not on ADB_SERVER_PORT
for pid in $(pgrep -f "fork-server server" 2>/dev/null); do
    cmd=$(tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null)
    case "$cmd" in
        *"tcp:$ADB_SERVER_PORT "*) ;;
        *fork-server*) log "stopping extra adb server $pid"; kill -9 "$pid" 2>/dev/null ;;
    esac
done
for pid in $(pgrep -f "adb -P " 2>/dev/null); do
    cmd=$(tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null)
    case "$cmd" in
        *"-P $ADB_SERVER_PORT"*) ;;
        *) log "stopping foreign adb client $pid"; kill -9 "$pid" 2>/dev/null ;;
    esac
done
pgrep -f "fork-server server" >/dev/null 2>&1 || adb start-server >/dev/null 2>&1

# 2. the alias is the same device announced twice
adb disconnect "$ALIAS" >/dev/null 2>&1

# 3. transport
if alive; then
    log "adb healthy: $SERIAL"
    exit 0
fi

adb disconnect "$SERIAL" >/dev/null 2>&1
timeout 20 adb connect "$SERIAL" >/dev/null 2>&1
for _ in 1 2 3 4 5; do
    alive && { adb disconnect "$ALIAS" >/dev/null 2>&1; log "reconnected: $SERIAL"; exit 0; }
    sleep 1
done

log "transport dead; restarting adbd over ssh"
timeout 25 ssh -p "$SSH_PORT" -o ConnectTimeout=8 -o BatchMode=yes "$SSH_TARGET" \
    'stop adbd; sleep 2; start adbd; sleep 4' >/dev/null 2>&1
adb disconnect >/dev/null 2>&1
adb kill-server >/dev/null 2>&1
sleep 1
adb start-server >/dev/null 2>&1
sleep 1
timeout 20 adb connect "$SERIAL" >/dev/null 2>&1
for _ in 1 2 3 4 5; do
    alive && { adb disconnect "$ALIAS" >/dev/null 2>&1; log "reconnected after adbd restart: $SERIAL"; exit 0; }
    sleep 1
done

log "FAIL still offline: $SERIAL"
exit 1
