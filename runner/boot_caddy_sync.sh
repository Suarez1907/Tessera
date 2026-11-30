#!/usr/bin/env bash
# Syncs /etc/caddy/Caddyfile with the VM's current external NAT IP on boot so
# ephemeral GCP IPs always serve valid HTTPS at https://<NAT_IP>.sslip.io.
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
    reverse_proxy 127.0.0.1:8787
}
EOF

if [ ! -f "$CADDYFILE" ] || ! cmp -s "$TMP" "$CADDYFILE"; then
  mv "$TMP" "$CADDYFILE"
  systemctl reload caddy 2>/dev/null || systemctl restart caddy 2>/dev/null || true
else
  rm -f "$TMP"
fi
