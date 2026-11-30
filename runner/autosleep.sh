#!/usr/bin/env bash
# Auto-sleep guard for both Coder sandbox jobs and Antigravity / SSH sessions.
# Powers off the GCE VM (stop billing) ONLY when every activity signal is idle.
set -euo pipefail

ENV_FILE="${CODER_ENV_FILE:-/etc/coder-sandbox.env}"
if [ -f "$ENV_FILE" ]; then
  set -a
  # shellcheck disable=SC1090
  . "$ENV_FILE"
  set +a
fi

IDLE_SEC="${AUTO_SLEEP_IDLE_SEC:-1800}"
MIN_UPTIME_SEC="${AUTO_SLEEP_MIN_UPTIME_SEC:-600}"
PORT="${SANDBOX_PORT:-8787}"

# 1) Never sleep right after boot
UPTIME_SEC="$(awk '{print int($1)}' /proc/uptime 2>/dev/null || echo 0)"
if [ "$UPTIME_SEC" -lt "$MIN_UPTIME_SEC" ]; then
  exit 0
fi

# 2) Never sleep while SSH TTY sessions or tmux/screen sessions are open
if [ -n "$(who 2>/dev/null || true)" ]; then
  exit 0
fi

# 3) Never sleep while active compiler/build jobs or terminal multiplexers are running
if pgrep -f '(^|/)gradlew([[:space:]]|$)|kotlinc|tmux|screen' >/dev/null 2>&1; then
  exit 0
fi

# 4) Never sleep if established clients remain connected on SSH/HTTPS/Sandbox
if ss -Htn state established '( sport = :22 or sport = :443 or sport = :'"$PORT"' )' 2>/dev/null | grep -q .; then
  exit 0
fi

# 5) Check Coder sandbox /v1/idle (active_jobs + last authenticated API call)
if [ -n "${SANDBOX_TOKEN:-}" ]; then
  IDLE_JSON="$(curl -fsS --max-time 3 -H "Authorization: Bearer ${SANDBOX_TOKEN}" "http://127.0.0.1:${PORT}/v1/idle" || true)"
  if [ -n "$IDLE_JSON" ]; then
    SHOULD_SLEEP="$(python3 -c '
import json, sys
try:
    d = json.loads(sys.argv[1])
    active = int(d.get("active_jobs", 0))
    idle = int(d.get("idle_seconds", 0))
    limit = int(sys.argv[2])
    print("yes" if active == 0 and idle >= limit else "no")
except Exception:
    print("no")
' "$IDLE_JSON" "$IDLE_SEC")"
    [ "$SHOULD_SLEEP" = "yes" ] || exit 0
  fi
fi

# 6) Protect active Antigravity agent/CLI sessions via recent transcript/brain writes
IDLE_MIN=$(( (IDLE_SEC + 59) / 60 ))
RECENT_AGY="$(find /home -maxdepth 4 -path "*/.gemini/antigravity-cli/*" -mmin "-${IDLE_MIN}" 2>/dev/null | head -n 1 || true)"
if [ -n "$RECENT_AGY" ]; then
  exit 0
fi

logger -t coder-autosleep "Coder + Antigravity idle >= ${IDLE_SEC}s; powering off VM."
systemctl poweroff
