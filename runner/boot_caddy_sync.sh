#!/usr/bin/env bash
# Syncs /etc/caddy/Caddyfile with the VM's current external NAT IP on boot so
# ephemeral GCP IPs always serve valid HTTPS at https://<NAT_IP>.sslip.io.
#
# The generated file ALWAYS contains both routes, and every route is TLS: the Kotlin runner serves all of /v2/*
# (jobs, pulls/merge, releases, autopilot, gardener) and the Python sandbox everything else. Both servers listen on
# 127.0.0.1 only, so nothing (no bearer token, GitHub token or API key) ever crosses the network in plain HTTP.
#   handle /v2/* -> reverse_proxy 127.0.0.1:8788 { flush_interval -1 }
#   handle       -> reverse_proxy 127.0.0.1:8787
# If the metadata server does not return an IP, the existing Caddyfile is left as-is.
set -euo pipefail

IP="$(curl -fsS --max-time 5 -H "Metadata-Flavor: Google" \
  "http://metadata.google.internal/computeMetadata/v1/instance/network-interfaces/0/access-configs/0/external-ip" || true)"

if [ -z "$IP" ]; then
  exit 0
fi

TARGET_HOST="${IP}.sslip.io"
CADDYFILE="/etc/caddy/Caddyfile"
TMP="$(mktemp)"
cat >"$TMP" <<EOF
${TARGET_HOST} {
	handle /v2/* {
		reverse_proxy 127.0.0.1:8788 {
			flush_interval -1
		}
	}
	handle {
		reverse_proxy 127.0.0.1:8787
	}
}
EOF

# Never install a file that dropped the persistent-runner route or the legacy fallback.
if ! grep -q 'handle /v2/\*' "$TMP" || ! grep -q '127.0.0.1:8788' "$TMP" || ! grep -q '127.0.0.1:8787' "$TMP"; then
  echo "boot_caddy_sync: refusing to install a Caddyfile without /v2/* and the 8787 fallback" >&2
  rm -f "$TMP"
  exit 1
fi

if [ ! -f "$CADDYFILE" ] || ! cmp -s "$TMP" "$CADDYFILE"; then
  mv "$TMP" "$CADDYFILE"
  chmod 644 "$CADDYFILE"
  # Use --no-block and only when caddy is already active to avoid Before=caddy.service boot deadlock.
  if systemctl is-active --quiet caddy; then
    systemctl reload --no-block caddy 2>/dev/null || systemctl restart --no-block caddy 2>/dev/null || true
  fi
else
  chmod 644 "$CADDYFILE" 2>/dev/null || true
  rm -f "$TMP"
fi
