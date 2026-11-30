#!/usr/bin/env bash
# Single-line setup for Cloud Shell: installs/updates auto-sleep + boot IP sync on coder-sandbox
# AND deploys the Cloud Run wake controller (`coder-wake`), then prints the exact Wake URL.
set -euo pipefail

P="project-a1c3482b-eeb5-408c-a6c"
ZONE="europe-west4-a"
REGION="europe-west4"
VM="coder-sandbox"
REPO_RAW="https://raw.githubusercontent.com/Suarez1907/coder/ccr-cb1cf617-73w6ci"

vm_setup_cmds() {
  cat <<'VMEOF'
set -euo pipefail
REPO_RAW="https://raw.githubusercontent.com/Suarez1907/coder/ccr-cb1cf617-73w6ci"
sudo curl -fsSL "${REPO_RAW}/runner/hot_sandbox_server.py" -o /opt/sandbox/hot_sandbox_server.py
sudo curl -fsSL "${REPO_RAW}/runner/boot_caddy_sync.sh" -o /opt/sandbox/boot_caddy_sync.sh
sudo curl -fsSL "${REPO_RAW}/runner/autosleep.sh" -o /opt/sandbox/autosleep.sh
sudo chmod +x /opt/sandbox/boot_caddy_sync.sh /opt/sandbox/autosleep.sh

if [ -x /opt/sandbox/venv/bin/pip ] && ! /opt/sandbox/venv/bin/python -c "import playwright" 2>/dev/null; then
  sudo /opt/sandbox/venv/bin/pip install --no-cache-dir playwright
  sudo /opt/sandbox/venv/bin/playwright install chromium --with-deps || sudo /opt/sandbox/venv/bin/playwright install chromium || true
fi

printf "[Unit]\nDescription=Sync Caddy IP on boot\nBefore=caddy.service\nAfter=network-online.target\n[Service]\nType=oneshot\nExecStart=/opt/sandbox/boot_caddy_sync.sh\n[Install]\nWantedBy=multi-user.target\n" | sudo tee /etc/systemd/system/coder-caddy-sync.service >/dev/null
printf "[Unit]\nDescription=Coder + Antigravity Auto Sleep\n[Service]\nType=oneshot\nExecStart=/opt/sandbox/autosleep.sh\n" | sudo tee /etc/systemd/system/coder-autosleep.service >/dev/null
printf "[Unit]\nDescription=Run Coder Auto Sleep every 2m\n[Timer]\nOnBootSec=10min\nOnUnitActiveSec=2min\n[Install]\nWantedBy=timers.target\n" | sudo tee /etc/systemd/system/coder-autosleep.timer >/dev/null

sudo systemctl daemon-reload
sudo systemctl enable coder-caddy-sync.service
sudo systemctl enable --now coder-autosleep.timer
sudo systemctl restart coder-sandbox
sudo systemctl restart caddy || true
VMEOF
}

if [ "$(hostname)" = "$VM" ] && ! command -v gcloud >/dev/null 2>&1; then
  vm_setup_cmds | bash -s
  echo "VM tarafi kuruldu. Cloud Run deploy icin 'exit' ile Cloud Shell'e donup ayni komutu orada calistirin."
  exit 0
fi

echo "[1/4] VM ($VM) uzerinde auto-sleep ve boot IP sync guncelleniyor..."
vm_setup_cmds | gcloud compute ssh "$VM" --project="$P" --zone="$ZONE" --command="bash -s"

echo "[2/4] SANDBOX_TOKEN okunuyor..."
TOK="$(gcloud compute ssh "$VM" --project="$P" --zone="$ZONE" --ssh-flag="-n" --command="sudo grep -m1 '^SANDBOX_TOKEN=' /etc/coder-sandbox.env | cut -d= -f2-" </dev/null | tr -d '\r\n' || true)"
if [ -z "$TOK" ]; then
  echo "HATA: /etc/coder-sandbox.env icinde SANDBOX_TOKEN okunamadi." >&2
  exit 1
fi

echo "[3/4] Cloud Run API ve Compute Engine yetkisi ayarlaniyor..."
gcloud services enable run.googleapis.com cloudbuild.googleapis.com compute.googleapis.com artifactregistry.googleapis.com --project="$P"
PNUM="$(gcloud projects describe "$P" --format='value(projectNumber)')"
gcloud projects add-iam-policy-binding "$P" \
  --member="serviceAccount:${PNUM}-compute@developer.gserviceaccount.com" \
  --role="roles/compute.instanceAdmin.v1" >/dev/null

echo "[4/4] coder-wake Cloud Run servisi deploy ediliyor..."
rm -rf /tmp/coder-wake
git clone --depth 1 -b ccr-cb1cf617-73w6ci https://github.com/Suarez1907/coder.git /tmp/coder-wake
gcloud run deploy coder-wake \
  --source=/tmp/coder-wake/runner/wake \
  --project="$P" \
  --region="$REGION" \
  --allow-unauthenticated \
  --set-env-vars="GCP_PROJECT=${P},GCP_ZONE=${ZONE},GCP_INSTANCE=${VM},SANDBOX_TOKEN=${TOK}"

WAKE_URL="$(gcloud run services describe coder-wake --project="$P" --region="$REGION" --format='value(status.url)')"
echo ""
echo "================================================================"
echo "Uyandirma URL'si (Cloud Run): ${WAKE_URL}"
echo "Telefondan kontrol sayfasi  : ${WAKE_URL}"
echo "================================================================"
