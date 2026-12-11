#!/usr/bin/env bash
# Single-line setup for Cloud Shell: installs/updates auto-sleep + boot IP sync on coder-sandbox
# AND deploys the Cloud Run wake controller (`coder-wake`), then prints the exact Wake URL.
set -euo pipefail

P="project-a1c3482b-eeb5-408c-a6c"
ZONE="europe-west4-a"
REGION="europe-west4"
VM="coder-sandbox"
# Source of the runner files: the app's own repository at main, overridable with TESSERA_REPO / TESSERA_REF.
TESSERA_REPO="${TESSERA_REPO:-Suarez1907/Tessera}"
TESSERA_REF="${TESSERA_REF:-main}"
REPO_RAW="https://raw.githubusercontent.com/${TESSERA_REPO}/${TESSERA_REF}"

vm_setup_cmds() {
  cat <<'VMEOF' | sed "s|__REPO_RAW__|${REPO_RAW}|"
set -euo pipefail
REPO_RAW="__REPO_RAW__"
# Each file is downloaded to a temp file, its SHA-256 printed, and (when EXPECT_<NAME>_SHA256 is set) verified
# before it replaces the running copy.
fetch() {
  local name="$1" dest="$2" tmp expect got
  tmp="$(mktemp)"
  curl -fsSL "${REPO_RAW}/runner/${name}" -o "$tmp"
  got="$(sha256sum "$tmp" | cut -d' ' -f1)"
  expect="$(printenv "EXPECT_$(echo "$name" | tr 'a-z.' 'A-Z_')_SHA256" || true)"
  if [ -n "$expect" ] && [ "$expect" != "$got" ]; then echo "SHA-256 uyuşmadı: $name" >&2; rm -f "$tmp"; exit 1; fi
  echo "$name sha256=$got"
  sudo install -m 0644 "$tmp" "$dest"; rm -f "$tmp"
}
fetch hot_sandbox_server.py /opt/sandbox/hot_sandbox_server.py
fetch boot_caddy_sync.sh /opt/sandbox/boot_caddy_sync.sh
fetch autosleep.sh /opt/sandbox/autosleep.sh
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

echo "[3/4] Cloud Run API, ayrı hizmet hesabı ve sır (Secret Manager) ayarlanıyor..."
gcloud services enable run.googleapis.com cloudbuild.googleapis.com compute.googleapis.com artifactregistry.googleapis.com secretmanager.googleapis.com --project="$P"
# Least privilege: a dedicated service account that may start/stop ONLY this VM (instance-level binding),
# instead of compute.instanceAdmin on the whole project for the default compute account.
SA="coder-wake@${P}.iam.gserviceaccount.com"
gcloud iam service-accounts describe "$SA" --project="$P" >/dev/null 2>&1 || \
  gcloud iam service-accounts create coder-wake --project="$P" --display-name="Tessera wake controller"
gcloud compute instances add-iam-policy-binding "$VM" --project="$P" --zone="$ZONE" \
  --member="serviceAccount:${SA}" --role="roles/compute.instanceAdmin.v1" >/dev/null
# The token goes to Secret Manager, not into plain --set-env-vars (visible to anyone who can read the service).
if gcloud secrets describe coder-sandbox-token --project="$P" >/dev/null 2>&1; then
  printf '%s' "$TOK" | gcloud secrets versions add coder-sandbox-token --project="$P" --data-file=- >/dev/null
else
  printf '%s' "$TOK" | gcloud secrets create coder-sandbox-token --project="$P" --data-file=- >/dev/null
fi
gcloud secrets add-iam-policy-binding coder-sandbox-token --project="$P" \
  --member="serviceAccount:${SA}" --role="roles/secretmanager.secretAccessor" >/dev/null

echo "[4/4] coder-wake Cloud Run servisi deploy ediliyor..."
rm -rf /tmp/coder-wake
git clone --depth 1 -b "$TESSERA_REF" "https://github.com/${TESSERA_REPO}.git" /tmp/coder-wake
echo "Kaynak commit: $(git -C /tmp/coder-wake rev-parse HEAD)"
gcloud run deploy coder-wake \
  --source=/tmp/coder-wake/runner/wake \
  --project="$P" \
  --region="$REGION" \
  --allow-unauthenticated \
  --service-account="$SA" \
  --set-env-vars="GCP_PROJECT=${P},GCP_ZONE=${ZONE},GCP_INSTANCE=${VM}" \
  --set-secrets="SANDBOX_TOKEN=coder-sandbox-token:latest"

WAKE_URL="$(gcloud run services describe coder-wake --project="$P" --region="$REGION" --format='value(status.url)')"
echo ""
echo "================================================================"
echo "Uyandirma URL'si (Cloud Run): ${WAKE_URL}"
echo "Telefondan kontrol sayfasi  : ${WAKE_URL}"
echo "================================================================"
