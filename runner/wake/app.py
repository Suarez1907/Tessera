#!/usr/bin/env python3
"""Cloud Run wake/sleep controller for the Compute Engine Coder + Antigravity VM.

Endpoints:
  GET  /health         -> Cloud Run health probe
  GET  /               -> Phone web console (Wake/Sleep)
  POST /               -> Starts/resumes VM and returns {"status":"started","url":"https://<ip>.sslip.io","sandbox_url":"...","sandboxUrl":"...","ip":"..."}
  POST /wake           -> Alias of POST /
  POST /sleep          -> Stops VM cleanly (Compute Engine stop)
  POST /webhook/github -> GitHub Actions / Issue webhook: wakes VM, queues repair event, optional notify
"""
import hashlib
import hmac
import json
import os
import time

import google.auth
import google.auth.transport.requests
import requests
from fastapi import FastAPI, Header, HTTPException, Request
from fastapi.responses import HTMLResponse

PROJECT = os.environ.get("GCP_PROJECT", "").strip()
ZONE = os.environ.get("GCP_ZONE", "").strip()
INSTANCE = os.environ.get("GCP_INSTANCE", "").strip()
SANDBOX_TOKEN = os.environ.get("SANDBOX_TOKEN", "").strip()
GITHUB_WEBHOOK_SECRET = os.environ.get("GITHUB_WEBHOOK_SECRET", "").strip()
NOTIFY_WEBHOOK_URL = os.environ.get("NOTIFY_WEBHOOK_URL", "").strip()
AUTO_FIX_ON_WEBHOOK = os.environ.get("AUTO_FIX_ON_WEBHOOK", "true").strip().lower() in ("1", "true", "yes")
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


@app.get("/", response_class=HTMLResponse)
def mobile_console():
    """Minimal phone-friendly wake/sleep page (stores token only in browser localStorage)."""
    return """<!doctype html>
<html lang="tr"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Coder &amp; Antigravity</title>
<style>
body{font-family:system-ui,sans-serif;background:#0f1115;color:#eef2f7;margin:0;padding:20px;display:flex;justify-content:center}
.card{max-width:420px;width:100%;background:#181b22;border:1px solid #2a2f3a;border-radius:14px;padding:20px}
h1{font-size:18px;margin:0 0 8px}p{font-size:13px;color:#9aa4b2;margin:0 0 16px}
input,button{width:100%;box-sizing:border-box;border-radius:10px;padding:12px;font-size:15px;margin-top:10px}
input{background:#0f1115;color:#eef2f7;border:1px solid #2a2f3a}
button{border:0;font-weight:600;cursor:pointer}
.wake{background:#2563eb;color:#fff}.sleep{background:#2a2f3a;color:#e5e7eb}
pre{background:#0f1115;border:1px solid #2a2f3a;border-radius:10px;padding:12px;font-size:12px;white-space:pre-wrap;word-break:break-word;margin-top:14px}
</style></head><body><div class="card">
<h1>Coder + Antigravity Sunucusu</h1>
<p>Telefon tarayıcısından tek dokunuşla uyandırın veya uyutun (token yalnızca bu cihazda saklanır).</p>
<input id="tok" type="password" placeholder="Bearer Token">
<button class="wake" onclick="act('/wake')">Sunucuyu Uyandır (Coder + Antigravity)</button>
<button class="sleep" onclick="act('/sleep')">Sunucuyu Uyut (Durdur)</button>
<pre id="out">Hazır.</pre>
</div><script>
const tok=document.getElementById('tok'), out=document.getElementById('out');
tok.value=localStorage.getItem('coder_wake_tok')||'';
tok.addEventListener('input',()=>localStorage.setItem('coder_wake_tok',tok.value.trim()));
async function act(p){
  const t=tok.value.trim(); if(!t){out.textContent='Önce Bearer token girin.';return;}
  localStorage.setItem('coder_wake_tok',t);
  out.textContent='İstek gönderiliyor (10-40 sn sürebilir)...';
  try{
    const r=await fetch(p,{method:'POST',headers:{'Authorization':'Bearer '+t}});
    const txt=await r.text();
    out.textContent='HTTP '+r.status+'\\n'+txt;
  }catch(e){out.textContent='Hata: '+e;}
}
</script></body></html>"""


def _wake_and_wait() -> dict:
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
        "sandbox_url": url,
        "sandboxUrl": url,
        "ssh": f"gcloud compute ssh {INSTANCE} --zone={ZONE} --project={project}",
    }


@app.post("/")
@app.post("/wake")
def wake_vm(authorization: str | None = Header(default=None)):
    _check_auth(authorization)
    return _wake_and_wait()


@app.post("/webhook/github")
async def github_webhook(
    request: Request,
    x_github_event: str = Header(default=""),
    x_hub_signature_256: str = Header(default=""),
):
    raw = await request.body()
    if not GITHUB_WEBHOOK_SECRET:
        raise HTTPException(status_code=500, detail="GITHUB_WEBHOOK_SECRET not configured")
    expected = "sha256=" + hmac.new(GITHUB_WEBHOOK_SECRET.encode("utf-8"), raw, hashlib.sha256).hexdigest()
    if not x_hub_signature_256 or not hmac.compare_digest(x_hub_signature_256.strip(), expected):
        raise HTTPException(status_code=401, detail="invalid webhook signature")

    payload = json.loads(raw.decode("utf-8") or "{}")
    repo = ((payload.get("repository") or {}).get("full_name") or "").strip()
    trigger = False
    summary = ""
    meta: dict = {}

    if x_github_event == "workflow_run":
        wr = payload.get("workflow_run") or {}
        if payload.get("action") == "completed" and wr.get("conclusion") in ("failure", "timed_out"):
            trigger = True
            summary = f"CI {wr.get('conclusion')}: {wr.get('name')} @ {wr.get('head_branch')} ({repo})"
            meta = {
                "run_id": wr.get("id"),
                "head_branch": wr.get("head_branch") or "main",
                "html_url": wr.get("html_url") or "",
            }
    elif x_github_event in ("issues", "issue_comment"):
        issue = payload.get("issue") or {}
        body = ((payload.get("comment") or issue).get("body") or "")
        title = (issue.get("title") or "")
        # Only people with write access may wake the VM and start an autonomous fix: on a public repo anyone can
        # write "@coder" in an issue (same rule as the app's IssueWatcher).
        assoc = str((payload.get("comment") or issue).get("author_association") or "").upper()
        trusted = assoc in ("OWNER", "MEMBER", "COLLABORATOR")
        if trusted and ("@coder" in body.lower() or "@coder" in title.lower()):
            trigger = True
            summary = f"Issue/Comment tetiklendi: {title[:80]} ({repo})"
            meta = {
                "issue_number": issue.get("number"),
                "title": title,
                "body": body[:2000],
                "html_url": (payload.get("comment") or issue).get("html_url") or "",
            }

    if not trigger:
        return {"ok": True, "ignored": True, "event": x_github_event}

    wake_res = _wake_and_wait()
    base_url = wake_res.get("url") or ""
    autofix_started = False
    if base_url and SANDBOX_TOKEN:
        event_body = {"event": x_github_event, "repo": repo, "summary": summary, **meta}
        # Poll briefly until uvicorn is up on the freshly started VM, then push event + kick autonomous fix
        for _ in range(12):
            try:
                ev_r = requests.post(
                    f"{base_url}/v1/events",
                    headers={"Authorization": f"Bearer {SANDBOX_TOKEN}"},
                    json=event_body,
                    timeout=4,
                )
                if ev_r.status_code in (200, 201):
                    if AUTO_FIX_ON_WEBHOOK:
                        try:
                            af_r = requests.post(
                                f"{base_url}/v1/autonomous/fix",
                                headers={"Authorization": f"Bearer {SANDBOX_TOKEN}"},
                                json={**event_body, "notify_url": NOTIFY_WEBHOOK_URL},
                                timeout=4,
                            )
                            autofix_started = af_r.status_code in (200, 201)
                        except Exception:
                            pass
                    break
            except Exception:
                time.sleep(2.0)

    if NOTIFY_WEBHOOK_URL:
        try:
            requests.post(NOTIFY_WEBHOOK_URL, data=summary.encode("utf-8"), timeout=5)
        except Exception:
            pass

    return {"ok": True, "woke": wake_res, "summary": summary, "autofix_started": autofix_started}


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
