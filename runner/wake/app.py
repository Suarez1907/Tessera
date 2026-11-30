#!/usr/bin/env python3
"""Cloud Run wake/sleep controller for the Compute Engine Coder + Antigravity VM.

Endpoints:
  GET  /health  -> Cloud Run health probe
  POST /        -> Starts/resumes VM and returns {"status":"started","url":"https://<ip>.sslip.io"}
  POST /wake    -> Alias of POST /
  POST /sleep   -> Stops VM cleanly (Compute Engine stop)
"""
import hmac
import os
import time

import google.auth
import google.auth.transport.requests
import requests
from fastapi import FastAPI, Header, HTTPException

PROJECT = os.environ.get("GCP_PROJECT", "").strip()
ZONE = os.environ.get("GCP_ZONE", "").strip()
INSTANCE = os.environ.get("GCP_INSTANCE", "").strip()
SANDBOX_TOKEN = os.environ.get("SANDBOX_TOKEN", "").strip()
STATIC_URL = os.environ.get("STATIC_SANDBOX_URL", "").strip()
WAIT_SEC = int(os.environ.get("WAKE_WAIT_SEC", "45"))
DOMAIN_SUFFIX = os.environ.get("SANDBOX_DOMAIN_SUFFIX", "sslip.io").strip()

COMPUTE_BASE = "https://compute.googleapis.com/compute/v1"
app = FastAPI()


def _check_auth(authorization: str | None) -> None:
    if not SANDBOX_TOKEN:
        raise HTTPException(status_code=500, detail="SANDBOX_TOKEN not configured")
    expected = f"Bearer {SANDBOX_TOKEN}"
    if not authorization or not hmac.compare_digest(authorization.strip(), expected):
        raise HTTPException(status_code=401, detail="unauthorized")


def _compute_headers() -> dict[str, str]:
    creds, detected_project = google.auth.default(scopes=["https://www.googleapis.com/auth/compute"])
    creds.refresh(google.auth.transport.requests.Request())
    if not creds.token:
        raise RuntimeError("Failed to obtain Compute Engine access token")
    return {
        "Authorization": f"Bearer {creds.token}",
        "Content-Type": "application/json",
        "_project": PROJECT or detected_project or "",
    }


def _instance_url(project: str) -> str:
    if not (project and ZONE and INSTANCE):
        raise HTTPException(status_code=500, detail="GCP_PROJECT/GCP_ZONE/GCP_INSTANCE missing")
    return f"{COMPUTE_BASE}/projects/{project}/zones/{ZONE}/instances/{INSTANCE}"


def _extract_ip(data: dict) -> str:
    for iface in data.get("networkInterfaces") or []:
        for cfg in iface.get("accessConfigs") or []:
            ip = (cfg.get("natIP") or "").strip()
            if ip:
                return ip
    return ""


def _build_sandbox_url(ip: str) -> str:
    if STATIC_URL:
        return STATIC_URL.rstrip("/")
    if not ip:
        return ""
    return f"https://{ip}.{DOMAIN_SUFFIX}"


@app.get("/health")
def health():
    return {"ok": True, "instance": INSTANCE, "zone": ZONE}


@app.post("/")
@app.post("/wake")
def wake_vm(authorization: str | None = Header(default=None)):
    _check_auth(authorization)
    hdrs = _compute_headers()
    project = hdrs.pop("_project")
    base = _instance_url(project)

    r = requests.get(base, headers=hdrs, timeout=10)
    if r.status_code != 200:
        raise HTTPException(status_code=502, detail=f"Compute describe error {r.status_code}: {r.text[:200]}")
    info = r.json()
    status = (info.get("status") or "").upper()

    if status in ("TERMINATED", "STOPPED"):
        op = requests.post(f"{base}/start", headers=hdrs, timeout=15)
        if op.status_code not in (200, 204):
            raise HTTPException(status_code=502, detail=f"Compute start error {op.status_code}: {op.text[:200]}")
    elif status == "SUSPENDED":
        op = requests.post(f"{base}/resume", headers=hdrs, timeout=15)
        if op.status_code not in (200, 204):
            raise HTTPException(status_code=502, detail=f"Compute resume error {op.status_code}: {op.text[:200]}")

    deadline = time.time() + WAIT_SEC
    ip = _extract_ip(info)
    while (status != "RUNNING" or not ip) and time.time() < deadline:
        time.sleep(2.0)
        cur = requests.get(base, headers=hdrs, timeout=10)
        if cur.status_code == 200:
            info = cur.json()
            status = (info.get("status") or "").upper()
            ip = _extract_ip(info)

    url = _build_sandbox_url(ip)
    return {
        "status": "started" if status == "RUNNING" else "waking",
        "vm_status": status,
        "ip": ip,
        "url": url,
        "ssh": f"gcloud compute ssh {INSTANCE} --zone={ZONE} --project={project}",
    }


@app.post("/sleep")
def sleep_vm(authorization: str | None = Header(default=None)):
    _check_auth(authorization)
    hdrs = _compute_headers()
    project = hdrs.pop("_project")
    base = _instance_url(project)
    op = requests.post(f"{base}/stop", headers=hdrs, timeout=15)
    if op.status_code not in (200, 204):
        raise HTTPException(status_code=502, detail=f"Compute stop error {op.status_code}: {op.text[:200]}")
    return {"status": "stopping", "instance": INSTANCE, "zone": ZONE}
