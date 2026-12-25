#!/bin/sh
# LaunchAgent wrapper for the WMobileAgent Mac model host.
# It ensures the local oMLX server is running (and watches it), then runs
# model_host.js in the foreground so launchd can keep it alive.

set -u
export PATH="/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin:${PATH:-}"

HOME_DIR="${HOME:-/Users/weipengsong}"
HERE=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
NODE_BIN="${WMODEL_NODE_BIN:-/opt/homebrew/bin/node}"
CONFIG="${WMODEL_HOST_CONFIG:-$HOME_DIR/.config/wmobile-model-host/config.json}"
OMLX_START="$HOME_DIR/.omlx/start-server.sh"
LOG_DIR="$HOME_DIR/Library/Logs"
OMLX_LOG="$LOG_DIR/wmobile-model-host-omlx.log"

mkdir -p "$LOG_DIR"

log() {
  printf '%s [model-host-wrapper] %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$*"
}

ensure_omlx() {
  if [ -x "$OMLX_START" ]; then
    "$OMLX_START" >> "$OMLX_LOG" 2>&1 || log "oMLX start script returned non-zero"
  else
    log "oMLX start script not found: $OMLX_START"
  fi
}

ensure_omlx

# Restart oMLX if its process disappears while the host daemon is running.
(
  while :; do
    sleep 30
    if ! pgrep -x omlx-server >/dev/null 2>&1; then
      log "oMLX process missing; restarting"
      ensure_omlx
    fi
  done
) &
WATCHDOG_PID=$!

if [ ! -x "$NODE_BIN" ]; then
  log "Node.js not found at $NODE_BIN"
  kill "$WATCHDOG_PID" 2>/dev/null || true
  exit 1
fi
if [ ! -f "$CONFIG" ]; then
  log "config not found: $CONFIG"
  kill "$WATCHDOG_PID" 2>/dev/null || true
  exit 1
fi

"$NODE_BIN" "$HERE/model_host.js" --config "$CONFIG" &
HOST_PID=$!

cleanup() {
  kill "$HOST_PID" 2>/dev/null || true
  kill "$WATCHDOG_PID" 2>/dev/null || true
  wait "$HOST_PID" 2>/dev/null || true
  wait "$WATCHDOG_PID" 2>/dev/null || true
  exit 0
}
trap cleanup TERM INT HUP

wait "$HOST_PID"
STATUS=$?
kill "$WATCHDOG_PID" 2>/dev/null || true
wait "$WATCHDOG_PID" 2>/dev/null || true
exit "$STATUS"
