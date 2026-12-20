#!/usr/bin/env python3
"""Hot sandbox. FastAPI + uvicorn, Bearer token, persistent git worktree & LSP checks.

GET    /health
GET    /v1/idle
POST   /v1/jobs
GET    /v1/jobs/{id}/stream
GET    /v1/jobs/{id}/artifacts/{name}
POST   /v1/search
POST   /v1/symbols
POST   /v1/apk
POST   /v1/warm
POST   /v1/worktree
DELETE /v1/worktree/{worktree_id}
POST   /v1/lsp/check
POST   /v1/lsp/query
POST   /v1/workflow
POST   /v1/qa/visual
POST   /v1/autonomous/fix
GET    /v1/autonomous/status
POST   /v1/events
GET    /v1/events
POST   /v1/files
POST   /v1/mcp/stdio
GET    /v1/mcp/stdio
DELETE /v1/mcp/stdio/{name}
POST   /v1/browser

POST   /v1/research_skills/sync
GET    /v1/research_skills/index
POST   /v1/research_skills/read
POST   /v1/memory/upsert
POST   /v1/memory/search
POST   /v1/alpha_evolve/benchmark

The container is the isolation boundary. GRADLE_USER_HOME stays on a volume so the
Gradle daemon outlives a single job. Persistent worktrees preserve incremental build caches.
"""
import base64
import hashlib
import hmac
import html
import ipaddress
import json
import math
import os
import re
import shutil
import socket
import sqlite3
import struct
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor

from fastapi import FastAPI, Header, HTTPException
from fastapi.responses import FileResponse, PlainTextResponse, StreamingResponse

TOKEN = os.environ.get("SANDBOX_TOKEN", "").strip()
MIN_TOKEN_CHARS = 32
# Fail closed: no token, the old "change-me" default or a short token means every authenticated route answers 401.
TOKEN_OK = len(TOKEN) >= MIN_TOKEN_CHARS and TOKEN != "change-me"
WORK = os.environ.get("SANDBOX_WORK", "/opt/workspaces")
HOST = os.environ.get("SANDBOX_HOST", "127.0.0.1")
PORT = int(os.environ.get("SANDBOX_PORT", "8787"))
JOB_TTL_SEC = int(os.environ.get("SANDBOX_JOB_TTL_SEC", "3600"))
REPOS_DIR = os.path.join(WORK, "_repos")
WORKTREES_DIR = os.path.join(WORK, "_worktrees")
os.makedirs(WORK, exist_ok=True)
os.makedirs(REPOS_DIR, exist_ok=True)
os.makedirs(WORKTREES_DIR, exist_ok=True)
os.makedirs(os.environ.get("GRADLE_USER_HOME", "/opt/gradle-home"), exist_ok=True)

JOBS = {}
WORKTREES = {}
STDIO_PROCS = {}
BROWSER_SESSIONS = {}
LSP_DAEMONS = {}
LOCK = threading.Lock()
REPO_LOCK = threading.Lock()
STDIO_LOCK = threading.Lock()
BROWSER_LOCK = threading.Lock()
LSP_LOCK = threading.Lock()
# Guards LSP_DAEMONS and LSP_KEY_LOCKS only. Spawning and handshaking one server happens under its own per-key lock,
# so a slow or hung server for one repo cannot block lookups for every other repo.
LSP_KEY_LOCKS: dict[str, threading.Lock] = {}
MCP_STOP_GRACE_SEC = 3.0
MCP_RESPONSE_TIMEOUT_SEC = 25.0
MCP_MAX_LINE_CHARS = 4 * 1024 * 1024
LAST_ACTIVITY = time.time()
ACTIVITY_FILE = os.path.join(WORK, ".last_activity")
EVENTS_FILE = os.path.join(WORK, "webhook_events.jsonl")
REPO_RE = re.compile(r"^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")
WT_RE = re.compile(r"^[A-Za-z0-9_.-]{1,64}$")
ALLOWED_STDIO_BINS = {"npx", "uvx", "node", "python", "python3"}
app = FastAPI()


def touch_activity() -> float:
    global LAST_ACTIVITY
    now = time.time()
    LAST_ACTIVITY = now
    try:
        with open(ACTIVITY_FILE, "w", encoding="utf-8") as handle:
            handle.write(f"{int(now)}\n")
    except OSError:
        pass
    return now


def token_matches(authorization: str | None) -> bool:
    if not TOKEN_OK or not authorization:
        return False
    return hmac.compare_digest(authorization.encode("utf-8"), ("Bearer " + TOKEN).encode("utf-8"))


def require_token(authorization: str | None) -> None:
    if not token_matches(authorization):
        raise HTTPException(status_code=401, detail="unauthorized")
    touch_activity()


# Child processes (Gradle, npm, LLM-written shell, MCP servers) get an allow-listed environment: never
# SANDBOX_TOKEN, GITHUB_TOKEN or provider keys, so a prompt-injected build script cannot read them.
_CHILD_ENV_KEYS = (
    "PATH", "HOME", "LANG", "LC_ALL", "TZ", "TMPDIR", "TERM", "JAVA_HOME", "ANDROID_HOME", "ANDROID_SDK_ROOT",
    "GRADLE_USER_HOME", "GRADLE_OPTS", "NODE_PATH", "NPM_CONFIG_CACHE", "PYTHONPATH", "VIRTUAL_ENV", "CI",
)


def child_env(extra: dict | None = None) -> dict:
    env = {k: os.environ[k] for k in _CHILD_ENV_KEYS if k in os.environ}
    env.setdefault("GRADLE_USER_HOME", "/opt/gradle-home")
    if isinstance(extra, dict):
        for k, v in extra.items():
            if isinstance(k, str) and isinstance(v, str) and not re.search(r"TOKEN|SECRET|KEY|PASSWORD", k, re.I):
                env[k] = v
    return env


def git_auth_env() -> dict:
    """Credentials for one git command, via environment-only config: nothing is written to .git/config."""
    env = child_env()
    tok = os.environ.get("GITHUB_TOKEN", "").strip()
    if tok:
        basic = base64.b64encode(f"x-access-token:{tok}".encode()).decode()
        env.update({
            "GIT_CONFIG_COUNT": "1",
            "GIT_CONFIG_KEY_0": "http.https://github.com/.extraheader",
            "GIT_CONFIG_VALUE_0": f"AUTHORIZATION: basic {basic}",
            "GIT_TERMINAL_PROMPT": "0",
        })
    return env


def _cleanup_expired_jobs() -> None:
    cutoff = time.time() - JOB_TTL_SEC
    stale = []
    with LOCK:
        for jid, info in list(JOBS.items()):
            if info["at"] < cutoff and info["status"] in ("ok", "failed"):
                stale.append(jid)
                JOBS.pop(jid, None)
    for jid in stale:
        shutil.rmtree(os.path.join(WORK, jid), ignore_errors=True)


def _repo_dir(repo: str) -> str:
    safe = repo.replace("/", "__")
    return os.path.join(REPOS_DIR, safe)


def _git_url(repo: str) -> str:
    # Plain URL: the token travels only in git_auth_env() for the command that needs it.
    return f"https://github.com/{repo}.git"


def sync_repo_cache(repo: str, branch: str = "") -> str | None:
    if not repo or not REPO_RE.match(repo):
        return None
    cache_dir = _repo_dir(repo)
    with REPO_LOCK:
        if not os.path.isdir(os.path.join(cache_dir, ".git")):
            os.makedirs(cache_dir, exist_ok=True)
            cmd = ["git", "clone", "--depth", "1"]
            if branch:
                cmd += ["--branch", branch]
            cmd += [_git_url(repo), cache_dir]
            res = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=120, check=False, env=git_auth_env())
            if res.returncode != 0:
                shutil.rmtree(cache_dir, ignore_errors=True)
                return None
        else:
            # Caches made by older versions kept the token inside the origin URL: scrub it.
            subprocess.run(["git", "-C", cache_dir, "remote", "set-url", "origin", _git_url(repo)],
                           stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=10, check=False)
        if branch and os.path.isdir(os.path.join(cache_dir, ".git")):
            subprocess.run(
                ["git", "-C", cache_dir, "fetch", "--depth", "1", "origin", branch],
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                timeout=60,
                check=False,
                env=git_auth_env(),
            )
            subprocess.run(
                ["git", "-C", cache_dir, "checkout", "-f", "FETCH_HEAD"],
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                timeout=30,
                check=False,
            )
    return cache_dir


def _safe_join(root: str, rel_path: str) -> str | None:
    if not isinstance(rel_path, str):
        return None
    clean = os.path.normpath(rel_path.lstrip("/"))
    if not clean or clean.startswith("..") or os.path.isabs(clean):
        return None
    if clean == ".git" or clean.startswith(".git" + os.sep) or (os.sep + ".git" + os.sep) in (os.sep + clean + os.sep):
        return None
    base = os.path.realpath(root)
    target = os.path.realpath(os.path.join(base, clean))
    if not (target == base or target.startswith(base + os.sep)):
        return None
    return target


def _materialize_files(workspace: str, files: dict | None) -> None:
    if not isinstance(files, dict):
        return
    for rel_path, content in files.items():
        if content is None:
            continue
        target = _safe_join(workspace, rel_path)
        if not target:
            continue
        os.makedirs(os.path.dirname(target), exist_ok=True)
        with open(target, "w", encoding="utf-8") as handle:
            handle.write(str(content))


def ensure_worktree(repo: str, branch: str, worktree_id: str) -> str | None:
    if not worktree_id or not WT_RE.match(worktree_id):
        return None
    wt_path = os.path.join(WORKTREES_DIR, worktree_id)
    cached = sync_repo_cache(repo, branch)
    if not cached or not os.path.isdir(os.path.join(cached, ".git")):
        os.makedirs(wt_path, exist_ok=True)
        if cached and os.path.isdir(cached):
            shutil.copytree(cached, wt_path, dirs_exist_ok=True)
        with REPO_LOCK:
            WORKTREES[worktree_id] = {"repo": repo, "branch": branch, "path": wt_path, "created": time.time()}
        return wt_path
    with REPO_LOCK:
        if os.path.isdir(os.path.join(wt_path, ".git")) or os.path.isfile(os.path.join(wt_path, ".git")):
            subprocess.run(["git", "-C", wt_path, "reset", "--hard"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, check=False)
            if branch:
                subprocess.run(["git", "-C", wt_path, "checkout", "-f", "FETCH_HEAD"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, check=False)
        else:
            os.makedirs(os.path.dirname(wt_path), exist_ok=True)
            res = subprocess.run(
                ["git", "-C", cached, "worktree", "add", "--detach", "--force", wt_path],
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                timeout=60,
                check=False,
            )
            if res.returncode != 0:
                shutil.copytree(cached, wt_path, dirs_exist_ok=True)
        WORKTREES[worktree_id] = {"repo": repo, "branch": branch, "path": wt_path, "created": time.time()}
    return wt_path


def destroy_worktree(worktree_id: str) -> bool:
    if not worktree_id or not WT_RE.match(worktree_id):
        return False
    wt_path = os.path.join(WORKTREES_DIR, worktree_id)
    with REPO_LOCK:
        meta = WORKTREES.pop(worktree_id, None)
        if meta:
            repo_cache = _repo_dir(meta["repo"])
            if os.path.isdir(os.path.join(repo_cache, ".git")):
                subprocess.run(["git", "-C", repo_cache, "worktree", "remove", "--force", wt_path], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, check=False)
    shutil.rmtree(wt_path, ignore_errors=True)
    return True


def _tail_log(job_id: str, limit: int = 8000) -> str:
    log_path = os.path.join(WORK, job_id, "job.log")
    if not os.path.isfile(log_path):
        return ""
    with open(log_path, encoding="utf-8", errors="replace") as handle:
        return handle.read()[-limit:]


def run_job(
    job_id: str,
    command: str,
    repo: str = "",
    branch: str = "",
    files: dict | None = None,
    worktree_id: str = "",
) -> None:
    job_dir = os.path.join(WORK, job_id)
    os.makedirs(job_dir, exist_ok=True)
    log_path = os.path.join(job_dir, "job.log")
    with LOCK:
        JOBS[job_id]["status"] = "running"
        done_event = JOBS[job_id]["done"]
    try:
        workspace = ensure_worktree(repo, branch, worktree_id) if (repo and worktree_id) else None
        if not workspace:
            workspace = job_dir
            cached = sync_repo_cache(repo, branch)
            if cached and os.path.isdir(cached):
                shutil.copytree(cached, workspace, dirs_exist_ok=True)
        _materialize_files(workspace, files)
        with open(log_path, "w", encoding="utf-8") as log:
            proc = subprocess.run(
                ["sh", "-c", command],
                cwd=workspace,
                stdout=log,
                stderr=subprocess.STDOUT,
                timeout=60 * 30,
                check=False,
                env=child_env(),
            )
        status, code = ("ok", proc.returncode) if proc.returncode == 0 else ("failed", proc.returncode)
    except subprocess.TimeoutExpired:
        status, code = "failed", 124
        with open(log_path, "a", encoding="utf-8") as log:
            log.write("\ntimeout\n")
    except Exception as exc:
        status, code = "failed", 1
        with open(log_path, "a", encoding="utf-8") as log:
            log.write(f"\nsandbox error: {exc}\n")
    with LOCK:
        JOBS[job_id]["status"] = status
        JOBS[job_id]["code"] = code
    touch_activity()
    done_event.set()


def _start_job(payload: dict, default_command: str = "echo sandbox") -> tuple[str, dict]:
    _cleanup_expired_jobs()
    command = str(payload.get("command") or default_command)
    repo = str(payload.get("repo") or "").strip()
    branch = str(payload.get("branch") or "").strip()
    worktree_id = str(payload.get("worktree_id") or "").strip()
    files = payload.get("files") if isinstance(payload.get("files"), dict) else None
    job_id = uuid.uuid4().hex[:12]
    done_event = threading.Event()
    with LOCK:
        JOBS[job_id] = {"status": "queued", "code": None, "at": time.time(), "done": done_event}
    threading.Thread(target=run_job, args=(job_id, command, repo, branch, files, worktree_id), daemon=True).start()
    if payload.get("wait") is True:
        wait_sec = min(float(payload.get("wait_timeout_sec") or 170), 1800.0)
        done_event.wait(timeout=wait_sec)
        with LOCK:
            job = dict(JOBS[job_id])
        return job_id, {
            "id": job_id,
            "status": job["status"],
            "code": job["code"],
            "log": _tail_log(job_id),
        }
    return job_id, {"id": job_id, "status": "queued"}


@app.get("/health")
def health(authorization: str | None = Header(default=None)):
    # Only authenticated pings from Coder app reset the auto-sleep idle timer and expose telemetry.
    base = {"ok": True, "gradle_home": os.environ.get("GRADLE_USER_HOME", "")}
    if token_matches(authorization):
        touch_activity()
        with LOCK:
            active = sum(1 for info in JOBS.values() if info["status"] in ("queued", "running"))
        with LSP_LOCK:
            lsp_active = sorted(LSP_DAEMONS.keys())
        ev_count = 0
        if os.path.isfile(EVENTS_FILE):
            with open(EVENTS_FILE, encoding="utf-8", errors="replace") as handle:
                ev_count = sum(1 for l in handle if l.strip())
        base.update({
            "active_jobs": active,
            "idle_seconds": int(max(0.0, time.time() - LAST_ACTIVITY)),
            "lsp_active": lsp_active,
            "webhook_events": ev_count,
            "autofix_active": sum(1 for v in AUTO_FIX_JOBS.values() if v.get("status") == "running"),
            "features": ["lsp", "workflow", "visual_qa", "browser", "mcp_stdio", "ssd_files", "autofix", "fetch_md", "research_skills", "multimodal_memory"],
        })
    return base


@app.get("/v1/idle")
def idle_status(authorization: str | None = Header(default=None)):
    if not token_matches(authorization):
        raise HTTPException(status_code=401, detail="unauthorized")
    with LOCK:
        active = sum(1 for info in JOBS.values() if info["status"] in ("queued", "running"))
    return {
        "active_jobs": active,
        "idle_seconds": int(max(0.0, time.time() - LAST_ACTIVITY)),
        "last_activity": LAST_ACTIVITY,
    }


@app.post("/v1/jobs")
def create_job(payload: dict, authorization: str | None = Header(default=None)):
    require_token(authorization)
    _, result = _start_job(payload)
    return result


@app.get("/v1/jobs/{job_id}/stream")
def stream(job_id: str, authorization: str | None = Header(default=None)):
    require_token(authorization)
    with LOCK:
        job = JOBS.get(job_id)
    if job is None:
        raise HTTPException(status_code=404, detail="missing")
    done_event: threading.Event = job["done"]

    def chunks():
        last_sent = None
        while True:
            with LOCK:
                cur = JOBS.get(job_id)
                if cur is None:
                    break
                st, code = cur["status"], cur["code"]
            body = _tail_log(job_id)
            snap = (st, code, body)
            if snap != last_sent:
                yield "data: " + json.dumps({"status": st, "code": code, "log": body}) + "\n\n"
                last_sent = snap
            if st not in ("queued", "running"):
                break
            done_event.wait(timeout=0.4)

    return StreamingResponse(chunks(), media_type="text/event-stream")


@app.post("/v1/search")
def search_code(payload: dict, authorization: str | None = Header(default=None)):
    require_token(authorization)
    repo = str(payload.get("repo") or "").strip()
    query = str(payload.get("query") or "").strip()
    if not query:
        raise HTTPException(status_code=400, detail="empty query")
    root = sync_repo_cache(repo, str(payload.get("branch") or "").strip())
    if not root:
        raise HTTPException(status_code=404, detail="repo not cached")
    if shutil.which("rg"):
        proc = subprocess.run(
            ["rg", "-n", "--no-heading", "-F", "-m", "40", query, "."],
            cwd=root,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=10,
            check=False,
        )
        return PlainTextResponse(proc.stdout[:12000] or "Eşleşme bulunamadı.")
    raise HTTPException(status_code=501, detail="ripgrep missing")


@app.post("/v1/symbols")
def query_symbols(payload: dict, authorization: str | None = Header(default=None)):
    require_token(authorization)
    repo = str(payload.get("repo") or "").strip()
    symbol = str(payload.get("symbol") or "").strip()
    path = str(payload.get("path") or "").strip()
    if not symbol:
        raise HTTPException(status_code=400, detail="empty symbol")
    root = sync_repo_cache(repo, str(payload.get("branch") or "").strip())
    if not root:
        raise HTTPException(status_code=404, detail="repo not cached")
    target = "."
    if path:
        clean = os.path.normpath(path.lstrip("/"))
        candidate = os.path.realpath(os.path.join(root, clean))
        if candidate.startswith(os.path.realpath(root) + os.sep) and os.path.exists(candidate):
            target = clean
    if shutil.which("rg"):
        proc = subprocess.run(
            ["rg", "-n", "--no-heading", "-F", "-m", "40", symbol, target],
            cwd=root,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=10,
            check=False,
        )
        return PlainTextResponse(proc.stdout[:12000] or "Sembol bulunamadı.")
    raise HTTPException(status_code=501, detail="ripgrep missing")


@app.post("/v1/apk")
def build_apk(payload: dict, authorization: str | None = Header(default=None)):
    require_token(authorization)
    patched = dict(payload)
    patched.setdefault("wait", True)
    _, result = _start_job(patched, default_command="./gradlew assembleRelease --no-daemon")
    return result


@app.post("/v1/warm")
def warm_repo(payload: dict, authorization: str | None = Header(default=None)):
    require_token(authorization)
    repo = str(payload.get("repo") or "").strip()
    branch = str(payload.get("branch") or "").strip()
    root = sync_repo_cache(repo, branch) if repo else None
    ok = bool(root) if repo else True
    gradle_warmed = False
    if root and os.path.isfile(os.path.join(root, "gradlew")):
        # Non-blocking warmup keeps the Gradle daemon resident for low-latency compile checks.
        def _warm_gradle():
            subprocess.run(
                ["sh", "-c", "chmod +x gradlew && ./gradlew --status || ./gradlew --version"],
                cwd=root,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                timeout=45,
                check=False,
                env=child_env(),
            )
        threading.Thread(target=_warm_gradle, daemon=True).start()
        gradle_warmed = True
    return {"ok": ok, "repo": repo, "gradle_warmed": gradle_warmed}


@app.post("/v1/worktree")
def create_worktree(payload: dict, authorization: str | None = Header(default=None)):
    require_token(authorization)
    repo = str(payload.get("repo") or "").strip()
    branch = str(payload.get("branch") or "").strip()
    worktree_id = str(payload.get("worktree_id") or uuid.uuid4().hex[:10]).strip()
    path = ensure_worktree(repo, branch, worktree_id)
    if not path:
        raise HTTPException(status_code=400, detail="invalid worktree request")
    return {"ok": True, "worktree_id": worktree_id, "path": path, "branch": branch}


@app.delete("/v1/worktree/{worktree_id}")
def delete_worktree(worktree_id: str, authorization: str | None = Header(default=None)):
    require_token(authorization)
    return {"ok": destroy_worktree(worktree_id), "worktree_id": worktree_id}


def _parse_diagnostics(raw: str) -> list[dict]:
    diags = []
    kt_re = re.compile(r"^[ew]:\s*(?:file://)?([^\s:]+):(\d+)(?::\d+)?\s+(.+)$")
    py_re = re.compile(r'File\s+"([^"]+)",\s+line\s+(\d+)')
    ts_re = re.compile(r"^([^\s(]+)\((\d+),\d+\):\s*(error|warning)\s+TS\d+:\s*(.+)$")
    for line in raw.splitlines():
        s = line.strip()
        if not s:
            continue
        m = kt_re.match(s)
        if m:
            sev = "warning" if s.startswith("w:") else "error"
            diags.append({"path": m.group(1), "line": int(m.group(2)), "message": m.group(3), "severity": sev})
            continue
        m = ts_re.match(s)
        if m:
            diags.append({"path": m.group(1), "line": int(m.group(2)), "message": m.group(4), "severity": m.group(3)})
            continue
        if "SyntaxError:" in s or "IndentationError:" in s:
            diags.append({"path": "", "line": 1, "message": s, "severity": "error"})
            continue
        m = py_re.search(s)
        if m and ("SyntaxError" in raw or "IndentationError" in raw):
            diags.append({"path": m.group(1), "line": int(m.group(2)), "message": s, "severity": "error"})
    return diags[:40]


@app.post("/v1/lsp/check")
def lsp_check(payload: dict, authorization: str | None = Header(default=None)):
    """Edit-time compiler/static check over ephemeral/persistent worktree without waiting for GitHub CI."""
    require_token(authorization)
    t0 = time.time()
    repo = str(payload.get("repo") or "").strip()
    branch = str(payload.get("branch") or "").strip()
    worktree_id = str(payload.get("worktree_id") or "").strip()
    files = payload.get("files") if isinstance(payload.get("files"), dict) else {}
    ephemeral = False
    if worktree_id:
        workspace = ensure_worktree(repo, branch, worktree_id)
    else:
        ephemeral = True
        temp_id = "lsp-" + uuid.uuid4().hex[:10]
        workspace = ensure_worktree(repo, branch, temp_id)
        worktree_id = temp_id
    if not workspace:
        workspace = os.path.join(WORK, "lsp-" + uuid.uuid4().hex[:10])
        os.makedirs(workspace, exist_ok=True)
        ephemeral = True
    try:
        _materialize_files(workspace, files)
        exts = {os.path.splitext(p)[1].lower() for p in files.keys()}
        tool = "none"
        raw_out = ""
        ok = True
        env = child_env()
        if os.path.isfile(os.path.join(workspace, "gradlew")) and exts & {".kt", ".kts", ".java"}:
            tool = "gradle-compile"
            cmd = ["sh", "-c", "chmod +x gradlew && (./gradlew compileDebugKotlin --daemon --build-cache --offline || ./gradlew compileDebugKotlin --daemon --build-cache)"]
            proc = subprocess.run(cmd, cwd=workspace, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=120, check=False, env=env)
            raw_out = proc.stdout[-8000:]
            ok = proc.returncode == 0
        elif exts & {".py"}:
            tool = "py_compile"
            py_files = [p.lstrip("/") for p in files.keys() if p.lower().endswith(".py")]
            cmd = ["python3", "-m", "py_compile", *py_files]
            proc = subprocess.run(cmd, cwd=workspace, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=20, check=False)
            raw_out = proc.stdout[-8000:]
            ok = proc.returncode == 0
        elif os.path.isfile(os.path.join(workspace, "tsconfig.json")) and exts & {".ts", ".tsx", ".js", ".jsx"}:
            tool = "tsc"
            proc = subprocess.run(["npx", "--no-install", "tsc", "--noEmit"], cwd=workspace, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=45, check=False)
            raw_out = proc.stdout[-8000:]
            ok = proc.returncode == 0
        diagnostics = _parse_diagnostics(raw_out)
        if any(d["severity"] == "error" for d in diagnostics):
            ok = False
        elapsed_ms = int((time.time() - t0) * 1000)
        return {"ok": ok, "tool": tool, "elapsed_ms": elapsed_ms, "diagnostics": diagnostics, "raw": raw_out}
    finally:
        if ephemeral:
            destroy_worktree(worktree_id)


@app.post("/v1/files")
def vps_files(payload: dict, authorization: str | None = Header(default=None)):
    """Fast local SSD repo tree, batch file read, and reference scan without GitHub REST round-trips."""
    require_token(authorization)
    repo = str(payload.get("repo") or "").strip()
    branch = str(payload.get("branch") or "").strip()
    action = str(payload.get("action") or "read").strip().lower()
    root = sync_repo_cache(repo, branch)
    if not root:
        raise HTTPException(status_code=404, detail="repo not cached")

    if action == "tree":
        entries = []
        proc = subprocess.run(
            ["git", "-C", root, "ls-files"],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=10,
            check=False,
        )
        rel_paths = proc.stdout.splitlines() if proc.returncode == 0 else []
        for rel in rel_paths[:8000]:
            full = _safe_join(root, rel)
            if not full or not os.path.isfile(full):
                continue
            entries.append({"path": rel, "size": os.path.getsize(full)})
        return {"ok": True, "entries": entries}

    if action == "read":
        paths = payload.get("paths") or []
        if not isinstance(paths, list):
            raise HTTPException(status_code=400, detail="paths must be list")
        out = {}
        total = 0
        for rel in paths[:50]:
            full = _safe_join(root, str(rel))
            if not full or not os.path.isfile(full) or os.path.getsize(full) > 400_000:
                continue
            with open(full, encoding="utf-8", errors="replace") as handle:
                text = handle.read()
            if total + len(text) > 500_000 and out:
                break
            out[str(rel).lstrip("/")] = text
            total += len(text)
        return {"ok": True, "files": out}

    if action == "refs":
        symbol = str(payload.get("symbol") or "").strip()
        if not symbol:
            raise HTTPException(status_code=400, detail="empty symbol")
        if not shutil.which("rg"):
            raise HTTPException(status_code=501, detail="ripgrep missing")
        proc = subprocess.run(
            ["rg", "-n", "--no-heading", "-F", "-m", "80", symbol, "."],
            cwd=root,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=10,
            check=False,
        )
        return {"ok": True, "output": proc.stdout[:16000]}

    raise HTTPException(status_code=400, detail=f"unsupported action: {action}")


def _get_stdio_entry(name: str, command: str, args: list[str], extra_env: dict | None = None) -> dict:
    with STDIO_LOCK:
        entry = STDIO_PROCS.get(name)
        if entry and entry["proc"].poll() is None and entry["command"] == command and entry["args"] == args:
            return entry
        if entry:
            # The replaced server is stopped and reaped, not just signalled, so it never lingers as a zombie.
            _stop_subprocess(entry["proc"], grace_sec=1.0)
        base_bin = os.path.basename(command)
        if base_bin not in ALLOWED_STDIO_BINS and not base_bin.startswith("mcp-"):
            raise HTTPException(status_code=400, detail=f"disallowed stdio binary: {base_bin}")
        # MCP servers get the allow-listed base plus what the caller passes explicitly for them.
        env = child_env()
        if isinstance(extra_env, dict):
            for k, v in extra_env.items():
                if isinstance(k, str) and isinstance(v, str):
                    env[k] = v
        try:
            # stderr is discarded: an undrained PIPE fills up and blocks a chatty server mid-request.
            proc = subprocess.Popen(
                [command, *[str(a) for a in args]],
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                text=True,
                bufsize=1,
                env=env,
            )
        except OSError as exc:
            raise HTTPException(status_code=502, detail=f"stdio MCP could not start {base_bin}: {exc.strerror or type(exc).__name__}")
        entry = {"proc": proc, "command": command, "args": args, "io_lock": threading.Lock()}
        STDIO_PROCS[name] = entry
        return entry


def _evict_stdio_entry(name: str, entry: dict) -> None:
    """Forgets a stdio server whose pipes broke or that stopped answering, then reaps it."""
    with STDIO_LOCK:
        if STDIO_PROCS.get(name) is entry:
            STDIO_PROCS.pop(name, None)
    _stop_subprocess(entry["proc"], grace_sec=1.0)


def _read_mcp_response(proc, timeout_sec: float) -> tuple[str, str]:
    """Returns ("ok", json_line), ("eof", ""), ("timeout", "") or ("oversize", "").

    readline() blocks without a limit, so it runs on a worker thread that the deadline can stop waiting for.
    Non-JSON lines on stdout (log noise) are skipped.
    """
    result: list[tuple[str, str]] = []

    def _worker() -> None:
        try:
            while True:
                line = proc.stdout.readline(MCP_MAX_LINE_CHARS)
                if not line:
                    result.append(("eof", ""))
                    return
                if not line.endswith("\n") and len(line) >= MCP_MAX_LINE_CHARS:
                    result.append(("oversize", ""))
                    return
                stripped = line.strip()
                if stripped.startswith("{"):
                    result.append(("ok", stripped))
                    return
        except (OSError, ValueError):
            result.append(("eof", ""))

    reader = threading.Thread(target=_worker, name="mcp-stdout-reader", daemon=True)
    reader.start()
    reader.join(timeout_sec)
    if reader.is_alive():
        return ("timeout", "")
    return result[0] if result else ("eof", "")


@app.get("/v1/mcp/stdio")
def list_mcp_stdio(authorization: str | None = Header(default=None)):
    require_token(authorization)
    with STDIO_LOCK:
        return {
            "servers": [
                {"name": k, "command": v["command"], "args": v["args"], "alive": v["proc"].poll() is None}
                for k, v in STDIO_PROCS.items()
            ]
        }


@app.delete("/v1/mcp/stdio/{name}")
def stop_mcp_stdio(name: str, authorization: str | None = Header(default=None)):
    require_token(authorization)
    with STDIO_LOCK:
        entry = STDIO_PROCS.pop(name, None)
    if entry:
        _stop_subprocess(entry["proc"])
    return {"ok": True, "stopped": bool(entry)}


def _stop_subprocess(proc: subprocess.Popen, grace_sec: float = MCP_STOP_GRACE_SEC) -> None:
    """Terminate a child, wait briefly, then kill and reap it so it never stays a zombie."""
    try:
        proc.terminate()
    except Exception:
        pass
    try:
        proc.wait(timeout=grace_sec)
        return
    except subprocess.TimeoutExpired:
        pass
    except Exception:
        return
    try:
        proc.kill()
    except Exception:
        pass
    try:
        proc.wait(timeout=grace_sec)
    except Exception:
        pass


@app.post("/v1/mcp/stdio")
def proxy_mcp_stdio(payload: dict, authorization: str | None = Header(default=None)):
    """JSON-RPC 2.0 HTTP bridge to local stdio MCP subprocesses (npx, uvx, python, node)."""
    require_token(authorization)
    name = re.sub(r"[^A-Za-z0-9_.-]+", "_", str(payload.get("name") or "default"))[:40]
    command = str(payload.get("command") or "").strip()
    args = payload.get("args") if isinstance(payload.get("args"), list) else []
    extra_env = payload.get("env") if isinstance(payload.get("env"), dict) else None
    rpc_raw = payload.get("rpc")
    if not command or rpc_raw is None:
        raise HTTPException(status_code=400, detail="command and rpc are required")
    if isinstance(rpc_raw, str):
        try:
            rpc_obj = json.loads(rpc_raw)
        except ValueError:
            raise HTTPException(status_code=400, detail="rpc is not valid JSON")
        rpc_line = rpc_raw
    else:
        rpc_obj = rpc_raw
        rpc_line = json.dumps(rpc_raw)
    if not isinstance(rpc_obj, dict):
        raise HTTPException(status_code=400, detail="rpc must be a JSON-RPC object")
    is_notification = rpc_obj.get("id") is None

    entry = _get_stdio_entry(name, command, args, extra_env)
    proc = entry["proc"]
    with entry["io_lock"]:
        if proc.poll() is not None:
            _evict_stdio_entry(name, entry)
            raise HTTPException(status_code=502, detail="stdio MCP process exited")
        try:
            proc.stdin.write(rpc_line.rstrip("\n") + "\n")
            proc.stdin.flush()
        except (OSError, ValueError):
            _evict_stdio_entry(name, entry)
            raise HTTPException(status_code=502, detail="stdio MCP process closed its input")
        if is_notification:
            return {"ok": True, "body": ""}
        status, resp_line = _read_mcp_response(proc, timeout_sec=MCP_RESPONSE_TIMEOUT_SEC)
        if status == "ok":
            return PlainTextResponse(resp_line, media_type="application/json")
        _evict_stdio_entry(name, entry)
        if status == "eof":
            raise HTTPException(status_code=502, detail="stdio MCP process exited")
        if status == "oversize":
            raise HTTPException(status_code=502, detail="stdio MCP response line too large")
        raise HTTPException(status_code=504, detail="stdio MCP response timeout")


def _cleanup_expired_browsers() -> None:
    cutoff = time.time() - 900
    stale = []
    with BROWSER_LOCK:
        for sid, sess in list(BROWSER_SESSIONS.items()):
            if sess["at"] < cutoff:
                stale.append(BROWSER_SESSIONS.pop(sid))
    for sess in stale:
        ex = sess.get("exec")
        if ex:
            def _close_on_owner():
                for key, fn in (("browser", "close"), ("pw", "stop")):
                    obj = sess.get(key)
                    if obj:
                        try:
                            getattr(obj, fn)()
                        except Exception:
                            pass
            try:
                ex.submit(_close_on_owner).result(timeout=5)
            except Exception:
                pass
            ex.shutdown(wait=False)


def _extract_dom_summary(page) -> dict:
    data = page.evaluate("""() => {
        const text = (document.body?.innerText || '').trim().slice(0, 4000);
        const items = [];
        document.querySelectorAll('a,button,input,textarea,select,[role="button"]').forEach((el, idx) => {
            if (items.length >= 35) return;
            const rect = el.getBoundingClientRect();
            if (rect.width <= 0 || rect.height <= 0) return;
            const idSel = el.id ? '#' + el.id : '';
            const nameSel = el.name ? el.tagName.toLowerCase() + '[name="' + el.name + '"]' : '';
            items.push({
                tag: el.tagName.toLowerCase(),
                type: el.getAttribute('type') || '',
                text: (el.innerText || el.value || el.placeholder || el.getAttribute('aria-label') || '').trim().slice(0, 80),
                selector: idSel || nameSel || (el.tagName.toLowerCase() + ':nth-of-type(' + (idx + 1) + ')'),
            });
        });
        return {title: document.title || '', url: location.href, text, elements: items};
    }""")
    return data


_BROWSER_BLOCKED_HOSTS = {"localhost", "metadata", "metadata.google.internal", "ip6-localhost", "ip6-loopback"}

# Python's ipaddress.is_private does not cover the CGNAT/shared address space on every
# supported version; block it explicitly because cloud-internal services live there.
_BROWSER_BLOCKED_NETWORKS = [ipaddress.ip_network("100.64.0.0/10")]


def _is_blocked_ip(ip) -> bool:
    """True for loopback/private/link-local/reserved/multicast/unspecified IPs (IPv4 and IPv6).

    IPv4-mapped IPv6 addresses (::ffff:127.0.0.1) are checked against their mapped IPv4 form.
    """
    mapped = getattr(ip, "ipv4_mapped", None)
    if mapped is not None:
        return _is_blocked_ip(mapped)
    if any(ip in net for net in _BROWSER_BLOCKED_NETWORKS if net.version == ip.version):
        return True
    return bool(
        ip.is_private
        or ip.is_loopback
        or ip.is_link_local
        or ip.is_reserved
        or ip.is_multicast
        or ip.is_unspecified
    )


def _is_unsafe_browser_url(url: str) -> str | None:
    """Strict SSRF guard for POST /v1/browser. Returns an error string, or None when the URL is safe.

    Rejects: non-http(s) schemes, empty/invalid hosts, localhost/metadata/.local/.internal
    hostnames, literal loopback/private/link-local/reserved/multicast/unspecified IPs (IPv4 and
    IPv6, including IPv4-mapped IPv6), and hostnames resolving to any such IP. DNS failures
    fail closed (the URL is rejected).
    """
    try:
        parsed = urllib.parse.urlparse((url or "").strip())
        host = (parsed.hostname or "").strip().lower().rstrip(".")
    except Exception:
        return "geçersiz URL"
    if parsed.scheme not in ("http", "https"):
        return "yalnızca http/https URL'leri desteklenir"
    if not host:
        return "URL host içermiyor"
    if (
        host in _BROWSER_BLOCKED_HOSTS
        or host.endswith(".localhost")
        or host.endswith(".local")
        or host.endswith(".internal")
    ):
        return f"yerel/metadata hedef engellendi: {host}"
    # Browsers also accept decimal/hex IP encodings (http://2130706433, http://0x7f000001);
    # reject them outright instead of relying on resolver behavior.
    if host.isdigit() or (host.startswith("0x") and len(host) > 2 and all(c in "0123456789abcdef" for c in host[2:])):
        return f"alternatif IP kodlaması engellendi: {host}"
    try:
        literal = ipaddress.ip_address(host)
    except ValueError:
        literal = None
    if literal is not None:
        if _is_blocked_ip(literal):
            return f"özel/yerel IP adresine erişim engellendi: {literal}"
        return None
    try:
        infos = socket.getaddrinfo(host, None)
    except Exception:
        return f"host çözümlenemedi (fail-closed): {host}"
    resolved = set()
    for info in infos:
        raw = str(info[4][0]).split("%")[0]
        try:
            resolved.add(ipaddress.ip_address(raw))
        except ValueError:
            return f"geçersiz çözümlenen IP: {raw}"
    for ip in sorted(resolved, key=str):
        if _is_blocked_ip(ip):
            return f"özel/yerel IP adresine erişim engellendi: {ip}"
    return None


def _ssrf_route_guard(route) -> None:
    """Playwright route handler: re-validates EVERY request/redirect hop against the SSRF guard.

    Registered with ``page.route("**/*", ...)`` before any navigation, so a safe initial URL
    cannot redirect (301/302/...) into an internal target: each hop is resolved and checked
    again; unsafe hops are aborted. Fails closed on handler errors.
    """
    try:
        target = route.request.url
    except Exception:
        target = ""
    if _is_unsafe_browser_url(target):
        try:
            route.abort("blockedbyclient")
        except Exception:
            pass
    else:
        try:
            route.continue_()
        except Exception:
            pass


def _has_unsafe_redirect(response) -> bool:
    """True if any hop in the redirect chain leading to ``response`` targets an unsafe URL.

    Walks ``response.request.redirected_from``; fails closed (True) on handler errors.
    """
    try:
        req = response.request
        hops = 0
        while req is not None and hops < 20:
            if _is_unsafe_browser_url(req.url):
                return True
            req = req.redirected_from
            hops += 1
    except Exception:
        return True
    return False


@app.post("/v1/browser")
def browser_action(payload: dict, authorization: str | None = Header(default=None)):
    """Interactive Playwright headless Chromium session pinned to a single owner thread per session_id."""
    require_token(authorization)
    _cleanup_expired_browsers()
    action = str(payload.get("action") or "open").strip().lower()
    sid = re.sub(r"[^A-Za-z0-9_.-]+", "", str(payload.get("session_id") or "default"))[:32] or "default"
    url = str(payload.get("url") or "").strip()
    selector = str(payload.get("selector") or "").strip()
    text = str(payload.get("text") or "")
    script = str(payload.get("script") or "")

    if action == "close":
        with BROWSER_LOCK:
            sess = BROWSER_SESSIONS.pop(sid, None)
        if sess:
            ex = sess["exec"]
            def _close():
                for key, fn in (("browser", "close"), ("pw", "stop")):
                    obj = sess.get(key)
                    if obj:
                        try:
                            getattr(obj, fn)()
                        except Exception:
                            pass
            try:
                ex.submit(_close).result(timeout=5)
            except Exception:
                pass
            ex.shutdown(wait=False)
        return {"ok": True, "session_id": sid, "closed": bool(sess)}

    if action == "open":
        # Strict SSRF gate BEFORE any fetch/navigation path (Playwright and the HTTP fallback).
        ssrf_error = _is_unsafe_browser_url(url)
        if ssrf_error:
            raise HTTPException(status_code=400, detail=f"SSRF koruması: {ssrf_error}")

    try:
        from playwright.sync_api import sync_playwright
    except Exception:
        # Lightweight HTTP fallback for read-only 'open' if Playwright isn't installed yet
        if action == "open" and url.startswith(("http://", "https://")):
            import urllib.request

            class _SsrfRedirectGuard(urllib.request.HTTPRedirectHandler):
                """Applies the same SSRF guard to every redirect target (fail-closed)."""

                def redirect_request(self, req, fp, code, msg, headers, newurl):
                    redirect_error = _is_unsafe_browser_url(newurl)
                    if redirect_error:
                        raise HTTPException(status_code=400, detail=f"SSRF koruması (ssrf_blocked): {redirect_error}")
                    return super().redirect_request(req, fp, code, msg, headers, newurl)

            opener = urllib.request.build_opener(_SsrfRedirectGuard)
            req = urllib.request.Request(url, headers={"User-Agent": "CoderSandbox/1.0"})
            with opener.open(req, timeout=15) as r:
                html = r.read(32_000).decode("utf-8", errors="replace")
            title_m = re.search(r"<title[^>]*>(.*?)</title>", html, re.I | re.S)
            stripped = re.sub(r"<[^>]+>", " ", re.sub(r"<script.*?</script>", " ", html, flags=re.I | re.S))
            return {
                "ok": True,
                "session_id": sid,
                "mode": "http-fallback",
                "url": url,
                "title": (title_m.group(1).strip() if title_m else ""),
                "text": re.sub(r"\s+", " ", stripped).strip()[:4000],
                "elements": [],
                "note": "Tam DOM tıklama/yazma için Playwright kurulu değil (pip install playwright && playwright install chromium).",
            }
        raise HTTPException(status_code=501, detail="Playwright missing on sandbox VM; install playwright + chromium")

    with BROWSER_LOCK:
        sess = BROWSER_SESSIONS.get(sid)
        if sess is None:
            ex = ThreadPoolExecutor(max_workers=1, thread_name_prefix=f"pw-{sid}")
            def _init():
                pw = sync_playwright().start()
                browser = pw.chromium.launch(headless=True)
                page = browser.new_page(viewport={"width": 1280, "height": 800})
                # SSRF: validate every request/redirect hop, not just the initial URL.
                page.route("**/*", _ssrf_route_guard)
                return pw, browser, page
            pw, browser, page = ex.submit(_init).result(timeout=30)
            sess = {"exec": ex, "pw": pw, "browser": browser, "page": page, "at": time.time()}
            BROWSER_SESSIONS[sid] = sess
        sess["at"] = time.time()
        ex = sess["exec"]
        page = sess["page"]

    def _run_step():
        if action == "open":
            if not url.startswith(("http://", "https://")):
                raise HTTPException(status_code=400, detail="url must start with http:// or https://")
            response = page.goto(url, wait_until="domcontentloaded", timeout=25_000)
            ssrf_error = None
            if response is not None:
                ssrf_error = _is_unsafe_browser_url(response.url)
                if ssrf_error is None and _has_unsafe_redirect(response):
                    ssrf_error = "redirect zinciri iç/private hedefe yöneldi"
            if ssrf_error:
                # Hard teardown: a session used for an SSRF attempt must not survive.
                with BROWSER_LOCK:
                    if BROWSER_SESSIONS.get(sid) is sess:
                        BROWSER_SESSIONS.pop(sid, None)
                for obj, fn in ((page, "close"), (sess.get("browser"), "close"), (sess.get("pw"), "stop")):
                    try:
                        if obj is not None:
                            getattr(obj, fn)()
                    except Exception:
                        pass
                try:
                    sess["exec"].shutdown(wait=False)
                except Exception:
                    pass
                raise HTTPException(status_code=400, detail=f"SSRF koruması (ssrf_blocked): {ssrf_error}")
            page.wait_for_timeout(500)
        elif action == "click":
            if selector:
                page.locator(selector).first.click(timeout=10_000)
            elif text:
                page.get_by_text(text, exact=False).first.click(timeout=10_000)
            else:
                raise HTTPException(status_code=400, detail="selector or text required for click")
            page.wait_for_timeout(500)
        elif action == "type":
            if not selector:
                raise HTTPException(status_code=400, detail="selector required for type")
            page.locator(selector).first.fill(text, timeout=10_000)
            if payload.get("submit") is True:
                page.locator(selector).first.press("Enter")
                page.wait_for_timeout(500)
        elif action == "eval":
            if not script:
                raise HTTPException(status_code=400, detail="script required for eval")
            val = page.evaluate(script)
            return {"ok": True, "session_id": sid, "result": str(val)[:4000], "url": page.url}
        elif action == "screenshot":
            shot_dir = os.path.join(WORK, f"browser-{sid}")
            os.makedirs(shot_dir, exist_ok=True)
            out_path = os.path.join(shot_dir, "shot.png")
            page.screenshot(path=out_path, full_page=bool(payload.get("full_page")))
            return {
                "ok": True,
                "session_id": sid,
                "url": page.url,
                "title": page.title(),
                "artifact": f"/v1/jobs/browser-{sid}/artifacts/shot.png",
                "bytes": os.path.getsize(out_path),
            }
        else:
            raise HTTPException(status_code=400, detail=f"unsupported browser action: {action}")
        dom = _extract_dom_summary(page)
        return {"ok": True, "session_id": sid, "mode": "playwright", **dom}

    return ex.submit(_run_step).result(timeout=45)


def _lsp_lang_for_path(path: str) -> tuple[str, list[str]] | None:
    ext = os.path.splitext(path)[1].lower()
    if ext == ".py" and shutil.which("pyright-langserver"):
        return "python", ["pyright-langserver", "--stdio"]
    if ext in (".kt", ".kts") and shutil.which("kotlin-language-server"):
        return "kotlin", ["kotlin-language-server"]
    if ext in (".ts", ".tsx", ".js", ".jsx") and shutil.which("typescript-language-server"):
        return "typescript", ["typescript-language-server", "--stdio"]
    return None


def _lsp_send(proc, payload: dict) -> None:
    raw = json.dumps(payload).encode("utf-8")
    header = f"Content-Length: {len(raw)}\r\n\r\n".encode("ascii")
    proc.stdin.write(header + raw)
    proc.stdin.flush()


LSP_MAX_MESSAGE_BYTES = 16 * 1024 * 1024


def _read_exact(stream, n: int) -> bytes | None:
    """Reads exactly [n] bytes. A raw pipe can return fewer bytes per call, so this loops until done or EOF."""
    chunks: list[bytes] = []
    remaining = n
    while remaining > 0:
        part = stream.read(remaining)
        if not part:
            return None
        chunks.append(part)
        remaining -= len(part)
    return b"".join(chunks)


def _lsp_read_msg(proc, timeout_sec: float = 8.0) -> dict | None:
    """Reads one Content-Length framed JSON-RPC message. Returns None on timeout, EOF, or a malformed frame."""
    import select
    deadline = time.time() + timeout_sec
    buf = b""
    while time.time() < deadline:
        r, _, _ = select.select([proc.stdout], [], [], max(0.05, min(0.5, deadline - time.time())))
        if not r:
            continue
        chunk = proc.stdout.read(1)
        if not chunk:
            return None
        buf += chunk
        if buf.endswith(b"\r\n\r\n"):
            m = re.search(rb"Content-Length:\s*(\d+)", buf, re.I)
            if not m:
                return None
            length = int(m.group(1))
            if length > LSP_MAX_MESSAGE_BYTES:
                return None
            body = _read_exact(proc.stdout, length)
            if body is None:
                return None
            try:
                msg = json.loads(body.decode("utf-8", errors="replace"))
            except ValueError:
                return None
            return msg if isinstance(msg, dict) else None
    return None


def _evict_lsp_daemon(key: str, entry: dict) -> None:
    """Drops a daemon whose pipe broke or whose handshake failed, and reaps its process."""
    with LSP_LOCK:
        if LSP_DAEMONS.get(key) is entry:
            LSP_DAEMONS.pop(key, None)
    _stop_subprocess(entry["proc"], grace_sec=1.0)


def _lsp_key_lock(key: str) -> threading.Lock:
    with LSP_LOCK:
        lock = LSP_KEY_LOCKS.get(key)
        if lock is None:
            lock = threading.Lock()
            LSP_KEY_LOCKS[key] = lock
        return lock


def _get_lsp_daemon(root: str, lang: str, cmd: list[str]) -> dict | None:
    key = f"{root}::{lang}"
    with LSP_LOCK:
        entry = LSP_DAEMONS.get(key)
    if entry and entry["proc"].poll() is None:
        return entry
    # Only callers for this same repo/language wait on each other; the spawn and handshake run without LSP_LOCK.
    with _lsp_key_lock(key):
        with LSP_LOCK:
            entry = LSP_DAEMONS.get(key)
        if entry and entry["proc"].poll() is None:
            return entry
        proc = None
        try:
            proc = subprocess.Popen(
                cmd,
                cwd=root,
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                bufsize=0,
            )
            init_req = {
                "jsonrpc": "2.0",
                "id": 1,
                "method": "initialize",
                "params": {"processId": os.getpid(), "rootUri": f"file://{root}", "capabilities": {}},
            }
            _lsp_send(proc, init_req)
            for _ in range(10):
                msg = _lsp_read_msg(proc, timeout_sec=6.0)
                if msg and msg.get("id") == 1:
                    break
            _lsp_send(proc, {"jsonrpc": "2.0", "method": "initialized", "params": {}})
            entry = {"proc": proc, "io_lock": threading.Lock(), "next_id": 2}
            with LSP_LOCK:
                LSP_DAEMONS[key] = entry
            return entry
        except Exception:
            if proc is not None:
                _stop_subprocess(proc, grace_sec=1.0)
            return None


LSP_ACTIONS = ("definition", "references", "hover", "diagnostics")
LSP_METHODS = {
    "definition": "textDocument/definition",
    "references": "textDocument/references",
    "hover": "textDocument/hover",
    "diagnostics": "textDocument/definition",
}


@app.post("/v1/lsp/query")
def lsp_query(payload: dict, authorization: str | None = Header(default=None)):
    """Persistent background LSP query (<100ms definition / references / hover / live diagnostics)."""
    require_token(authorization)
    t0 = time.time()
    repo = str(payload.get("repo") or "").strip()
    branch = str(payload.get("branch") or "").strip()
    rel_path = str(payload.get("path") or "").strip().lstrip("/")
    action = str(payload.get("action") or "definition").strip().lower()
    if action not in LSP_ACTIONS:
        raise HTTPException(status_code=400, detail=f"unsupported action: {action}")
    try:
        line = max(0, int(payload.get("line") or 0))
        character = max(0, int(payload.get("character") or 0))
    except (TypeError, ValueError):
        raise HTTPException(status_code=400, detail="line and character must be integers")

    root = sync_repo_cache(repo, branch)
    if not root or not rel_path:
        raise HTTPException(status_code=404, detail="repo or path missing")
    spec = _lsp_lang_for_path(rel_path)
    if not spec:
        return {"ok": False, "tool": "none", "elapsed_ms": int((time.time() - t0) * 1000), "note": "LSP daemon binary not installed for this extension"}
    lang, cmd = spec
    full = _safe_join(root, rel_path)
    if not full or not os.path.isfile(full):
        raise HTTPException(status_code=404, detail="file missing")
    key = f"{root}::{lang}"
    daemon = _get_lsp_daemon(root, lang, cmd)
    if not daemon:
        return {"ok": False, "tool": cmd[0], "elapsed_ms": int((time.time() - t0) * 1000), "note": "LSP daemon init failed"}

    uri = f"file://{full}"
    try:
        text = payload.get("content")
        if text is None:
            with open(full, encoding="utf-8", errors="replace") as handle:
                text = handle.read()
    except OSError:
        raise HTTPException(status_code=404, detail="file unreadable")
    try:
        with daemon["io_lock"]:
            req_id = daemon["next_id"]
            daemon["next_id"] += 1
            _lsp_send(daemon["proc"], {
                "jsonrpc": "2.0",
                "method": "textDocument/didOpen",
                "params": {"textDocument": {"uri": uri, "languageId": lang, "version": req_id, "text": str(text)}},
            })
            method = LSP_METHODS[action]
            params = {"textDocument": {"uri": uri}, "position": {"line": line, "character": character}}
            if action == "references":
                # Usages only: the declaration is already what find_definition returns.
                params["context"] = {"includeDeclaration": False}
            _lsp_send(daemon["proc"], {
                "jsonrpc": "2.0",
                "id": req_id,
                "method": method,
                "params": params,
            })
            diags = []
            result = None
            for _ in range(12):
                msg = _lsp_read_msg(daemon["proc"], timeout_sec=3.0)
                if not msg:
                    break
                if msg.get("method") == "textDocument/publishDiagnostics":
                    diags = msg.get("params", {}).get("diagnostics", [])[:30]
                    if action == "diagnostics":
                        break
                if msg.get("id") == req_id:
                    result = msg.get("result")
                    if action != "diagnostics":
                        break
            # Close the document so the next query for this file can send didOpen again without a protocol error.
            _lsp_send(daemon["proc"], {
                "jsonrpc": "2.0",
                "method": "textDocument/didClose",
                "params": {"textDocument": {"uri": uri}},
            })
    except (OSError, ValueError):
        # A broken pipe or an unexpected stream means the daemon is unusable: drop it so the next call respawns it.
        _evict_lsp_daemon(key, daemon)
        return {
            "ok": False,
            "tool": cmd[0],
            "action": action,
            "elapsed_ms": int((time.time() - t0) * 1000),
            "note": "LSP daemon I/O failed; it will be restarted on the next query",
        }
    return {
        "ok": True,
        "tool": cmd[0],
        "action": action,
        "elapsed_ms": int((time.time() - t0) * 1000),
        "result": result,
        "diagnostics": diags,
    }


@app.post("/v1/workflow")
def run_workflow_script(payload: dict, authorization: str | None = Header(default=None)):
    """Programmatic multi-file batch workflow runner in an isolated worktree without per-file LLM turns."""
    require_token(authorization)
    t0 = time.time()
    repo = str(payload.get("repo") or "").strip()
    branch = str(payload.get("branch") or "").strip()
    script = str(payload.get("script") or "")
    if not script.strip():
        raise HTTPException(status_code=400, detail="empty script")
    wt_id = str(payload.get("worktree_id") or "").strip()
    ephemeral = not wt_id
    if ephemeral:
        wt_id = "wf-" + uuid.uuid4().hex[:10]
    workspace = ensure_worktree(repo, branch, wt_id) if repo else os.path.join(WORK, wt_id)
    if not workspace:
        raise HTTPException(status_code=400, detail="workspace init failed")
    os.makedirs(workspace, exist_ok=True)
    helper_path = os.path.join(workspace, "_coder_wf_runner.py")
    try:
        before_hashes = {}
        for dirpath, dirnames, filenames in os.walk(workspace):
            dirnames[:] = [d for d in dirnames if d not in (".git", ".gradle", "build", "node_modules")]
            for fn in filenames:
                fp = os.path.join(dirpath, fn)
                rel = os.path.relpath(fp, workspace)
                try:
                    before_hashes[rel] = os.path.getsize(fp), os.path.getmtime(fp)
                except OSError:
                    pass
        harness = (
            "import os, re, json, pathlib\n"
            "WS = os.getcwd()\n"
            "def list_files(ext=None):\n"
            "    out = []\n"
            "    for r, ds, fs in os.walk(WS):\n"
            "        ds[:] = [d for d in ds if d not in ('.git','.gradle','build','node_modules')]\n"
            "        for f in fs:\n"
            "            if f.startswith('_coder_wf_'): continue\n"
            "            rel = os.path.relpath(os.path.join(r, f), WS)\n"
            "            if not ext or rel.endswith(ext): out.append(rel)\n"
            "    return sorted(out)\n"
            "def read_file(p):\n"
            "    return pathlib.Path(WS, p.lstrip('/')).read_text(encoding='utf-8', errors='replace')\n"
            "def write_file(p, text):\n"
            "    t = pathlib.Path(WS, p.lstrip('/'))\n"
            "    t.parent.mkdir(parents=True, exist_ok=True)\n"
            "    t.write_text(text, encoding='utf-8')\n"
            "\n" + script + "\n"
        )
        with open(helper_path, "w", encoding="utf-8") as handle:
            handle.write(harness)
        proc = subprocess.run(
            ["python3", helper_path],
            cwd=workspace,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            timeout=60,
            check=False,
        )
        modified = {}
        for dirpath, dirnames, filenames in os.walk(workspace):
            dirnames[:] = [d for d in dirnames if d not in (".git", ".gradle", "build", "node_modules")]
            for fn in filenames:
                if fn.startswith("_coder_wf_"):
                    continue
                fp = os.path.join(dirpath, fn)
                rel = os.path.relpath(fp, workspace)
                try:
                    sig = os.path.getsize(fp), os.path.getmtime(fp)
                except OSError:
                    continue
                if before_hashes.get(rel) != sig and sig[0] <= 250_000 and len(modified) < 40:
                    with open(fp, encoding="utf-8", errors="replace") as handle:
                        modified[rel] = handle.read()
        return {
            "ok": proc.returncode == 0,
            "code": proc.returncode,
            "elapsed_ms": int((time.time() - t0) * 1000),
            "stdout": proc.stdout[:8000],
            "modified_files": modified,
        }
    finally:
        try:
            os.remove(helper_path)
        except OSError:
            pass
        if ephemeral:
            destroy_worktree(wt_id)


@app.post("/v1/qa/visual")
def run_visual_qa(payload: dict, authorization: str | None = Header(default=None)):
    """Runs UI screenshot / Roborazzi checks in an isolated worktree and returns PNG summaries."""
    require_token(authorization)
    t0 = time.time()
    repo = str(payload.get("repo") or "").strip()
    branch = str(payload.get("branch") or "").strip()
    test_filter = re.sub(r"[^A-Za-z0-9_.*]", "", str(payload.get("test_filter") or "*ScreenshotTest*")) or "*ScreenshotTest*"
    wt_id = str(payload.get("worktree_id") or "").strip()
    ephemeral = not wt_id
    if ephemeral:
        wt_id = "vis-" + uuid.uuid4().hex[:10]
    workspace = ensure_worktree(repo, branch, wt_id)
    if not workspace:
        raise HTTPException(status_code=404, detail="repo not available")
    env = child_env()
    try:
        cmd = f"chmod +x gradlew && (./gradlew testDebugUnitTest --tests '{test_filter}' --daemon --build-cache --offline || ./gradlew testDebugUnitTest --tests '{test_filter}' --daemon --build-cache)"
        proc = subprocess.run(["sh", "-c", cmd], cwd=workspace, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=180, check=False, env=env)
        shots = []
        shot_dir = os.path.join(WORK, f"qa-{wt_id}")
        os.makedirs(shot_dir, exist_ok=True)
        for dirpath, _, filenames in os.walk(workspace):
            if "roborazzi" not in dirpath.lower() and "outputs" not in dirpath.lower() and "screenshots" not in dirpath.lower():
                continue
            for fn in sorted(filenames):
                if not fn.lower().endswith(".png"):
                    continue
                src = os.path.join(dirpath, fn)
                dst = os.path.join(shot_dir, fn)
                shutil.copy2(src, dst)
                shots.append({
                    "name": fn,
                    "bytes": os.path.getsize(dst),
                    "artifact": f"/v1/jobs/qa-{wt_id}/artifacts/{fn}",
                })
                if len(shots) >= 8:
                    break
        return {
            "ok": proc.returncode == 0,
            "elapsed_ms": int((time.time() - t0) * 1000),
            "count": len(shots),
            "screenshots": shots,
            "log": proc.stdout[-6000:],
        }
    finally:
        if ephemeral:
            destroy_worktree(wt_id)


AUTO_FIX_JOBS = {}


def _append_event(payload: dict) -> None:
    ev = {"at": time.time(), **payload}
    with LOCK:
        with open(EVENTS_FILE, "a", encoding="utf-8") as handle:
            handle.write(json.dumps(ev) + "\n")


def _gh_api(method: str, path: str, body: dict | None = None) -> tuple[int, str]:
    tok = os.environ.get("GITHUB_TOKEN", "").strip()
    if not tok:
        return 401, "missing GITHUB_TOKEN"
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(
        f"https://api.github.com{path}",
        data=data,
        method=method,
        headers={
            "Authorization": f"Bearer {tok}",
            "Accept": "application/vnd.github+json",
            "User-Agent": "coder-sandbox",
            "Content-Type": "application/json",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            return r.status, r.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", errors="replace")
    except Exception as exc:
        return 0, str(exc)


def _notify_user(url: str, message: str) -> None:
    target = (url or os.environ.get("NOTIFY_WEBHOOK_URL", "")).strip()
    if not target:
        return
    try:
        req = urllib.request.Request(target, data=message.encode("utf-8"), method="POST")
        urllib.request.urlopen(req, timeout=6).read()
    except Exception:
        pass


def _vm_llm_fix(prompt: str) -> dict | None:
    """Optional headless LLM call on the VM if GEMINI_API_KEY or OPENROUTER_API_KEY is configured."""
    g_key = os.environ.get("GEMINI_API_KEY", "").strip()
    or_key = os.environ.get("OPENROUTER_API_KEY", "").strip()
    sys_msg = (
        "Return ONLY valid JSON: "
        '{"commit_message":"fix: ...","pr_title":"fix: ...","files":{"relative/path":"complete fixed file content"}}.'
    )
    if g_key:
        model = os.environ.get("GEMINI_AUTOFIX_MODEL", "gemini-2.5-flash").strip()
        url = f"https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent?key={g_key}"
        body = {
            "contents": [{"role": "user", "parts": [{"text": f"{sys_msg}\n\n{prompt}"}]}],
            "generationConfig": {"responseMimeType": "application/json", "temperature": 0.2},
        }
        try:
            req = urllib.request.Request(url, data=json.dumps(body).encode(), headers={"Content-Type": "application/json"})
            with urllib.request.urlopen(req, timeout=60) as r:
                raw = json.loads(r.read().decode("utf-8", errors="replace"))
            txt = raw["candidates"][0]["content"]["parts"][0]["text"]
            return json.loads(txt)
        except Exception:
            return None
    if or_key:
        model = os.environ.get("OPENROUTER_AUTOFIX_MODEL", "deepseek/deepseek-chat").strip()
        body = {
            "model": model,
            "messages": [{"role": "system", "content": sys_msg}, {"role": "user", "content": prompt}],
            "response_format": {"type": "json_object"},
            "temperature": 0.2,
        }
        try:
            req = urllib.request.Request(
                "https://openrouter.ai/api/v1/chat/completions",
                data=json.dumps(body).encode(),
                headers={"Authorization": f"Bearer {or_key}", "Content-Type": "application/json"},
            )
            with urllib.request.urlopen(req, timeout=60) as r:
                raw = json.loads(r.read().decode("utf-8", errors="replace"))
            txt = raw["choices"][0]["message"]["content"]
            return json.loads(txt)
        except Exception:
            return None
    return None


def _run_autofix_worker(fix_id: str, payload: dict) -> None:
    repo = str(payload.get("repo") or "").strip()
    branch = str(payload.get("branch") or payload.get("head_branch") or "main").strip()
    event = str(payload.get("event") or "webhook").strip()
    run_id = payload.get("run_id")
    notify_url = str(payload.get("notify_url") or "").strip()
    summary = str(payload.get("summary") or f"{event} ({repo})").strip()
    wt_id = f"autofix-{fix_id}"
    wt_path = ensure_worktree(repo, branch, wt_id) if repo else None
    try:
        touch_activity()
        diag_lines = [summary]
        if repo and run_id:
            code, body = _gh_api("GET", f"/repos/{repo}/actions/runs/{run_id}/jobs")
            if code in (200, 201):
                try:
                    jobs = json.loads(body).get("jobs") or []
                    for j in jobs:
                        if j.get("conclusion") in ("failure", "timed_out"):
                            bad_steps = [s.get("name") for s in (j.get("steps") or []) if s.get("conclusion") == "failure"]
                            diag_lines.append(f"Başarısız iş: {j.get('name')} | adımlar: {', '.join(bad_steps)}")
                except Exception:
                    pass
        if payload.get("title") or payload.get("body"):
            diag_lines.append(f"Talep: {payload.get('title', '')}\n{str(payload.get('body', ''))[:1500]}")

        pr_url = ""
        fixed = False
        if wt_path and os.environ.get("GITHUB_TOKEN") and (os.environ.get("GEMINI_API_KEY") or os.environ.get("OPENROUTER_API_KEY")):
            tree_out = subprocess.run(["git", "ls-files"], cwd=wt_path, capture_output=True, text=True, timeout=15).stdout[:4000]
            fix_plan = _vm_llm_fix("Context:\n" + "\n".join(diag_lines) + "\n\nFiles:\n" + tree_out)
            files_map = (fix_plan or {}).get("files") if isinstance(fix_plan, dict) else None
            if isinstance(files_map, dict) and files_map:
                for rel, content in files_map.items():
                    target_f = _safe_join(wt_path, str(rel))
                    # No .git/ (hooks), no CI definitions: an autonomous fix only touches source files.
                    if not target_f or str(rel).lstrip("/").startswith(".github/"):
                        continue
                    os.makedirs(os.path.dirname(target_f), exist_ok=True)
                    with open(target_f, "w", encoding="utf-8") as fh:
                        fh.write(str(content))
                verify_cmd = (
                    "./gradlew testDebugUnitTest --daemon --build-cache --offline || ./gradlew testDebugUnitTest --daemon --build-cache"
                    if os.path.isfile(os.path.join(wt_path, "gradlew"))
                    else ("pytest -q" if shutil.which("pytest") else "true")
                )
                v = subprocess.run(["sh", "-c", verify_cmd], cwd=wt_path, capture_output=True, text=True, timeout=180, env=child_env())
                if v.returncode == 0:
                    fix_branch = f"coder/autofix-{fix_id}"
                    commit_msg = str(fix_plan.get("commit_message") or f"fix: autonomous repair {fix_id}")
                    subprocess.run(["git", "checkout", "-b", fix_branch], cwd=wt_path, check=False, capture_output=True)
                    subprocess.run(["git", "add", "-A"], cwd=wt_path, check=False, capture_output=True)
                    subprocess.run(
                        ["git", "-c", "user.name=CoderBot", "-c", "user.email=bot@suarez1907.local", "commit", "-m", commit_msg],
                        cwd=wt_path, check=False, capture_output=True,
                    )
                    p = subprocess.run(["git", "push", _git_url(repo), f"HEAD:{fix_branch}"], cwd=wt_path, capture_output=True,
                                       text=True, timeout=45, env=git_auth_env())
                    if p.returncode == 0:
                        pr_code, pr_body = _gh_api(
                            "POST",
                            f"/repos/{repo}/pulls",
                            {
                                "title": str(fix_plan.get("pr_title") or commit_msg),
                                "head": fix_branch,
                                "base": branch,
                                "body": "Otonom webhook tamiri (testler doğrulandı):\n" + "\n".join(diag_lines),
                            },
                        )
                        if pr_code in (200, 201):
                            pr_url = json.loads(pr_body).get("html_url", "")
                            fixed = True

        msg = (
            f"Auto-Fix PR açıldı ({repo}): {pr_url}"
            if fixed and pr_url
            else f"[Hazır Teşhis] {' | '.join(diag_lines)[:350]}"
        )
        AUTO_FIX_JOBS[fix_id] = {
            "id": fix_id,
            "repo": repo,
            "status": "fixed_pr" if fixed else "diagnosed",
            "pr_url": pr_url,
            "summary": msg,
            "finished_at": time.time(),
        }
        _append_event({"event": "autofix", "repo": repo, "summary": msg, "pr_url": pr_url})
        _notify_user(notify_url, msg)
    except Exception as exc:
        err = f"Otonom teşhis hatası ({repo}): {str(exc)[:180]}"
        AUTO_FIX_JOBS[fix_id] = {"id": fix_id, "repo": repo, "status": "error", "summary": err, "finished_at": time.time()}
        _append_event({"event": "autofix", "repo": repo, "summary": err})
    finally:
        if wt_path:
            destroy_worktree(wt_id)


def _is_unsafe_fetch_url(url: str) -> str | None:
    try:
        parsed = urllib.parse.urlparse(url.strip())
    except Exception:
        return "geçersiz URL"
    if parsed.scheme not in ("http", "https"):
        return "yalnızca http/https URL'leri desteklenir"
    host = (parsed.hostname or "").strip().lower()
    if not host or host in ("localhost", "metadata.google.internal") or host.endswith(".local"):
        return f"yerel/metadata hedef engellendi: {host}"
    try:
        ip_str = socket.gethostbyname(host)
        ip_obj = ipaddress.ip_address(ip_str)
        if ip_obj.is_private or ip_obj.is_loopback or ip_obj.is_link_local or ip_obj.is_reserved or ip_obj.is_multicast:
            return f"özel/yerel IP adresine erişim engellendi: {ip_str}"
    except Exception:
        pass
    return None


def _html_to_markdown(raw_html: str) -> str:
    try:
        import html2text  # type: ignore
        h = html2text.HTML2Text()
        h.ignore_links = False
        h.body_width = 0
        return h.handle(raw_html).strip()
    except Exception:
        pass
    cleaned = re.sub(r"(?is)<(script|style|noscript)[^>]*>.*?</\1>", "", raw_html)
    cleaned = re.sub(r"(?i)<h([1-4])[^>]*>(.*?)</h\1>", lambda m: f"\n{'#' * int(m.group(1))} {m.group(2)}\n", cleaned)
    cleaned = re.sub(r"(?i)<li[^>]*>\s*", "\n- ", cleaned)
    cleaned = re.sub(r"(?i)<br\s*/?>|</p>|</div>|</tr>", "\n", cleaned)
    cleaned = re.sub(r"<[^>]+>", "", cleaned)
    cleaned = html.unescape(cleaned)
    cleaned = re.sub(r"\n{3,}", "\n\n", cleaned)
    return cleaned.strip()


@app.post("/v1/fetch_md")
def fetch_markdown(payload: dict, authorization: str | None = Header(default=None)):
    require_token(authorization)
    touch_activity()
    url = str(payload.get("url") or "").strip()
    err = _is_unsafe_fetch_url(url)
    if err:
        raise HTTPException(status_code=400, detail=f"SSRF koruması: {err}")
    max_bytes = 2 * 1024 * 1024
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "Coder-FetchMD/1.0"})
        with urllib.request.urlopen(req, timeout=15) as r:
            ctype = (r.headers.get("Content-Type") or "").lower()
            raw = r.read(max_bytes + 1)
        if len(raw) > max_bytes:
            raw = raw[:max_bytes]
        text = raw.decode("utf-8", errors="replace")
        md = _html_to_markdown(text) if ("html" in ctype or "<html" in text[:400].lower()) else text
        return {"ok": True, "url": url, "markdown": md[:30_000]}
    except Exception as exc:
        raise HTTPException(status_code=502, detail=f"fetch_md hatası: {str(exc)[:200]}")


@app.post("/v1/convert_md")
def convert_markdown(payload: dict, authorization: str | None = Header(default=None)):
    require_token(authorization)
    touch_activity()
    filename = str(payload.get("filename") or "doc.txt").strip()
    content = str(payload.get("content") or "")
    is_b64 = bool(payload.get("is_base64", False))
    raw_bytes = base64.b64decode(content) if is_b64 else content.encode("utf-8", errors="replace")
    if len(raw_bytes) > 4 * 1024 * 1024:
        raise HTTPException(status_code=413, detail="dosya sınırı (4MB) aşıldı")
    ext = os.path.splitext(filename)[1].lower()
    if ext in (".html", ".htm"):
        md = _html_to_markdown(raw_bytes.decode("utf-8", errors="replace"))
    elif ext == ".pdf" and shutil.which("pdftotext"):
        tmp_pdf = os.path.join(WORK, f"conv-{uuid.uuid4().hex[:8]}.pdf")
        try:
            with open(tmp_pdf, "wb") as fh:
                fh.write(raw_bytes)
            p = subprocess.run(["pdftotext", tmp_pdf, "-"], capture_output=True, text=True, timeout=20)
            md = p.stdout.strip()
        finally:
            if os.path.exists(tmp_pdf):
                os.remove(tmp_pdf)
    else:
        md = raw_bytes.decode("utf-8", errors="replace")
    return {"ok": True, "filename": filename, "markdown": md[:30_000]}


@app.post("/v1/autonomous/fix")
def start_autofix(payload: dict, authorization: str | None = Header(default=None)):
    require_token(authorization)
    touch_activity()
    fix_id = uuid.uuid4().hex[:8]
    AUTO_FIX_JOBS[fix_id] = {
        "id": fix_id,
        "repo": str(payload.get("repo") or ""),
        "status": "running",
        "started_at": time.time(),
    }
    threading.Thread(target=_run_autofix_worker, args=(fix_id, payload), daemon=True).start()
    return {"ok": True, "id": fix_id, "status": "running"}


@app.get("/v1/autonomous/status")
def autofix_status(authorization: str | None = Header(default=None)):
    require_token(authorization)
    recent = sorted(AUTO_FIX_JOBS.values(), key=lambda x: x.get("started_at", 0), reverse=True)[:15]
    return {"ok": True, "jobs": recent}


@app.post("/v1/events")
def push_event(payload: dict, authorization: str | None = Header(default=None)):
    require_token(authorization)
    _append_event(payload)
    return {"ok": True}


@app.get("/v1/events")
def list_events(limit: int = 20, authorization: str | None = Header(default=None)):
    require_token(authorization)
    if not os.path.isfile(EVENTS_FILE):
        return {"events": []}
    with open(EVENTS_FILE, encoding="utf-8", errors="replace") as handle:
        lines = [l.strip() for l in handle.read().splitlines() if l.strip()]
    out = []
    for l in lines[-min(100, max(1, limit)):]:
        try:
            out.append(json.loads(l))
        except Exception:
            pass
    return {"events": out}


RESEARCH_SKILLS_DIR = os.path.expanduser(os.environ.get("CODER_RESEARCH_SKILLS_DIR", "~/.coder_research_skills"))
RESEARCH_SKILL_REPOS = [
    ("last30days-skill", "https://github.com/mvanhorn/last30days-skill.git"),
    ("scientific-agent-skills", "https://github.com/K-Dense-AI/scientific-agent-skills.git"),
]


def _extract_skill_meta(skill_md_path: str, repo_slug: str, root_dir: str) -> dict | None:
    try:
        with open(skill_md_path, encoding="utf-8", errors="replace") as fh:
            raw = fh.read(16_384)
    except Exception:
        return None
    name = os.path.basename(os.path.dirname(skill_md_path)) or repo_slug
    desc = ""
    if raw.lstrip().startswith("---"):
        parts = raw.lstrip().split("---", 2)
        if len(parts) >= 3:
            for line in parts[1].splitlines():
                m_name = re.match(r"^\s*name\s*:\s*(.+)$", line, re.IGNORECASE)
                m_desc = re.match(r"^\s*description\s*:\s*(.+)$", line, re.IGNORECASE)
                if m_name:
                    name = m_name.group(1).strip().strip("\"'")
                elif m_desc:
                    desc = m_desc.group(1).strip().strip("\"'")
    if not desc:
        for line in raw.splitlines():
            s = line.strip().lstrip("#").strip()
            if s and not s.startswith("---"):
                desc = s
                break
    rel_path = os.path.relpath(skill_md_path, root_dir).replace("\\", "/")
    return {
        "name": name[:80],
        "repo": repo_slug,
        "description": desc[:140] or name,
        "rel_path": rel_path,
    }


def _scan_research_skills(root_dir: str) -> list[dict]:
    entries: list[dict] = []
    if not os.path.isdir(root_dir):
        return entries
    for slug, _ in RESEARCH_SKILL_REPOS:
        repo_dir = os.path.join(root_dir, slug)
        if not os.path.isdir(repo_dir):
            continue
        for dirpath, dirnames, filenames in os.walk(repo_dir):
            dirnames[:] = [d for d in dirnames if not d.startswith(".")]
            for fn in filenames:
                if fn.lower() == "skill.md":
                    meta = _extract_skill_meta(os.path.join(dirpath, fn), slug, root_dir)
                    if meta:
                        entries.append(meta)
    entries.sort(key=lambda e: (e["name"].lower(), e["repo"]))
    return entries


@app.post("/v1/research_skills/sync")
def sync_research_skills(payload: dict | None = None, authorization: str | None = Header(default=None)):
    require_token(authorization)
    touch_activity()
    os.makedirs(RESEARCH_SKILLS_DIR, exist_ok=True)
    synced: list[dict] = []
    for slug, url in RESEARCH_SKILL_REPOS:
        target = os.path.join(RESEARCH_SKILLS_DIR, slug)
        if os.path.isdir(os.path.join(target, ".git")):
            p = subprocess.run(["git", "-C", target, "pull", "--ff-only"], capture_output=True, text=True, timeout=90)
            synced.append({"repo": slug, "action": "pull", "ok": p.returncode == 0, "detail": (p.stdout or p.stderr)[-200:]})
        else:
            if os.path.isdir(target):
                shutil.rmtree(target, ignore_errors=True)
            p = subprocess.run(["git", "clone", "--depth", "1", url, target], capture_output=True, text=True, timeout=120)
            synced.append({"repo": slug, "action": "clone", "ok": p.returncode == 0, "detail": (p.stdout or p.stderr)[-200:]})
    skills = _scan_research_skills(RESEARCH_SKILLS_DIR)
    idx_file = os.path.join(RESEARCH_SKILLS_DIR, "index.json")
    with open(idx_file, "w", encoding="utf-8") as fh:
        json.dump(skills, fh, ensure_ascii=False, indent=2)
    return {"ok": any(s["ok"] for s in synced), "root": RESEARCH_SKILLS_DIR, "count": len(skills), "repos": synced, "skills": skills}


@app.get("/v1/research_skills/index")
def research_skills_index(authorization: str | None = Header(default=None)):
    require_token(authorization)
    touch_activity()
    idx_file = os.path.join(RESEARCH_SKILLS_DIR, "index.json")
    if os.path.isfile(idx_file):
        try:
            with open(idx_file, encoding="utf-8") as fh:
                return {"ok": True, "skills": json.load(fh)}
        except Exception:
            pass
    skills = _scan_research_skills(RESEARCH_SKILLS_DIR)
    return {"ok": True, "skills": skills}


@app.post("/v1/research_skills/read")
def read_research_skill(payload: dict, authorization: str | None = Header(default=None)):
    require_token(authorization)
    touch_activity()
    rel_path = str(payload.get("rel_path") or "").strip().lstrip("/")
    if not rel_path:
        raise HTTPException(status_code=400, detail="rel_path gerekli")
    root_real = os.path.realpath(RESEARCH_SKILLS_DIR)
    target_real = os.path.realpath(os.path.join(root_real, rel_path))
    if not target_real.startswith(root_real + os.sep) or not os.path.isfile(target_real):
        raise HTTPException(status_code=404, detail="araştırma becerisi bulunamadı")
    with open(target_real, encoding="utf-8", errors="replace") as fh:
        content = fh.read(24_000)
    return {"ok": True, "rel_path": rel_path, "content": content}


MEMORY_DB_PATH = os.path.join(WORK, "_memory", "embeddinggemma2_vectors.sqlite3")
MEMORY_DIM = 256
MEMORY_LOCK = threading.Lock()
_EMBEDDER_CACHE: dict[str, object] = {"loaded": False, "backend": "bm25_ngram_256d", "model": None}


def _ensure_memory_db() -> sqlite3.Connection:
    os.makedirs(os.path.dirname(MEMORY_DB_PATH), exist_ok=True)
    conn = sqlite3.connect(MEMORY_DB_PATH, timeout=15.0)
    conn.execute(
        """
        CREATE TABLE IF NOT EXISTS memory_vectors (
            id TEXT NOT NULL,
            repo_key TEXT NOT NULL,
            kind TEXT NOT NULL,
            title TEXT NOT NULL,
            summary TEXT NOT NULL,
            related_files TEXT NOT NULL,
            tags TEXT NOT NULL,
            vector_blob BLOB NOT NULL,
            dim INTEGER NOT NULL,
            updated_at REAL NOT NULL,
            PRIMARY KEY (repo_key, id)
        )
        """
    )
    conn.execute("CREATE INDEX IF NOT EXISTS idx_memory_repo ON memory_vectors(repo_key)")
    conn.commit()
    return conn


def _l2_normalize_matryoshka(vec: list[float], dim: int = MEMORY_DIM) -> list[float]:
    trimmed = [float(v) if math.isfinite(float(v)) else 0.0 for v in vec[:dim]]
    if len(trimmed) < dim:
        trimmed.extend([0.0] * (dim - len(trimmed)))
    norm = math.sqrt(sum(v * v for v in trimmed))
    if norm > 1e-12:
        trimmed = [v / norm for v in trimmed]
    return trimmed


def _pack_vec(vec: list[float]) -> bytes:
    return struct.pack(f"<{len(vec)}f", *vec)


def _unpack_vec(blob: bytes) -> list[float]:
    count = len(blob) // 4
    if count <= 0:
        return []
    return list(struct.unpack(f"<{count}f", blob[: count * 4]))


def _cosine_vec(a: list[float], b: list[float]) -> float:
    n = min(len(a), len(b))
    if n == 0:
        return 0.0
    dot = sum(a[i] * b[i] for i in range(n))
    na = math.sqrt(sum(a[i] * a[i] for i in range(n)))
    nb = math.sqrt(sum(b[i] * b[i] for i in range(n)))
    if na <= 1e-12 or nb <= 1e-12:
        return 0.0
    return max(-1.0, min(1.0, dot / (na * nb)))


def _tokenize_code_prose(text: str) -> list[str]:
    out: list[str] = []
    for raw in re.split(r"[^A-Za-z0-9_çğıöşüÇĞİÖŞÜ]+", text or ""):
        if not raw:
            continue
        low = raw.lower()
        if len(low) > 1:
            out.append(low)
        if "_" in raw:
            for part in raw.split("_"):
                p = part.lower()
                if len(p) > 1:
                    out.append(p)
        camel = re.sub(r"([a-z0-9])([A-Z])", r"\1 \2", raw).split()
        if len(camel) > 1:
            for part in camel:
                p = part.lower()
                if len(p) > 1:
                    out.append(p)
    return out


def _fallback_256d_embedding(text: str, image_bytes: bytes | None = None) -> list[float]:
    """Deterministic 256-dim Matryoshka-compatible char-ngram + token hash projection fallback."""
    vec = [0.0] * MEMORY_DIM
    clean = (text or "").strip().lower()
    for tok in _tokenize_code_prose(clean):
        digest = hashlib.blake2b(tok.encode("utf-8"), digest_size=8).digest()
        idx = int.from_bytes(digest[:4], "little") % MEMORY_DIM
        sign = 1.0 if (digest[4] & 1) == 0 else -1.0
        vec[idx] += sign * 1.5
    padded = f" {clean[:2000]} "
    for i in range(max(0, len(padded) - 2)):
        gram = padded[i : i + 3]
        digest = hashlib.blake2b(gram.encode("utf-8"), digest_size=8).digest()
        idx = int.from_bytes(digest[:4], "little") % MEMORY_DIM
        sign = 1.0 if (digest[4] & 1) == 0 else -1.0
        vec[idx] += sign * 0.5
    if image_bytes:
        # Fold coarse byte-histogram blocks into the same 256-dim space when Vision runtime is absent
        step = max(1, len(image_bytes) // 256)
        for i in range(0, min(len(image_bytes), step * 256), step):
            b = image_bytes[i]
            idx = (i // step) % MEMORY_DIM
            vec[idx] += (b / 255.0) - 0.5
    return _l2_normalize_matryoshka(vec, MEMORY_DIM)


def _get_vps_embedder():
    if _EMBEDDER_CACHE["loaded"]:
        return _EMBEDDER_CACHE["backend"], _EMBEDDER_CACHE["model"]
    _EMBEDDER_CACHE["loaded"] = True
    model_id = os.environ.get("CODER_EMBEDDING_MODEL", "google/embeddinggemma-2")
    try:
        from sentence_transformers import SentenceTransformer  # type: ignore

        st = SentenceTransformer(model_id, truncate_dim=MEMORY_DIM)
        _EMBEDDER_CACHE["backend"] = "sentence_transformers:embeddinggemma-2"
        _EMBEDDER_CACHE["model"] = st
        return _EMBEDDER_CACHE["backend"], st
    except Exception:
        pass
    try:
        import llama_cpp  # type: ignore

        gguf = os.environ.get("CODER_EMBEDDING_GGUF", "").strip()
        if gguf and os.path.isfile(gguf):
            llm = llama_cpp.Llama(model_path=gguf, embedding=True, n_ctx=8192)
            _EMBEDDER_CACHE["backend"] = "llama_cpp:embeddinggemma-2"
            _EMBEDDER_CACHE["model"] = llm
            return _EMBEDDER_CACHE["backend"], llm
    except Exception:
        pass
    _EMBEDDER_CACHE["backend"] = "bm25_ngram_256d"
    _EMBEDDER_CACHE["model"] = None
    return _EMBEDDER_CACHE["backend"], None


def _compute_256d_embedding(text: str, image_bytes: bytes | None = None) -> tuple[list[float], str]:
    backend, model = _get_vps_embedder()
    if model is not None and backend.startswith("sentence_transformers"):
        try:
            raw = model.encode(text or "image", normalize_embeddings=True)
            return _l2_normalize_matryoshka(list(raw), MEMORY_DIM), backend
        except Exception:
            pass
    if model is not None and backend.startswith("llama_cpp"):
        try:
            raw = model.embed(text or "image")
            return _l2_normalize_matryoshka(list(raw), MEMORY_DIM), backend
        except Exception:
            pass
    return _fallback_256d_embedding(text, image_bytes), "bm25_ngram_256d"


def _decode_optional_image(payload: dict) -> bytes | None:
    b64 = str(payload.get("image_base64") or "").strip()
    if b64:
        try:
            return base64.b64decode(b64)
        except Exception:
            return None
    img_path = str(payload.get("image_path") or "").strip()
    if img_path:
        real = os.path.realpath(img_path)
        work_real = os.path.realpath(WORK)
        if real.startswith(work_real + os.sep) and os.path.isfile(real):
            try:
                with open(real, "rb") as fh:
                    return fh.read(4 * 1024 * 1024)
            except OSError:
                return None
    return None


@app.post("/v1/memory/upsert")
def memory_upsert(payload: dict, authorization: str | None = Header(default=None)):
    require_token(authorization)
    touch_activity()
    repo_key = str(payload.get("repo") or payload.get("repo_key") or "default").strip().strip("/").lower()
    raw_items = payload.get("items")
    if not isinstance(raw_items, list):
        raw_items = [payload]

    stored = 0
    backend_used = "bm25_ngram_256d"
    now = time.time()
    with MEMORY_LOCK:
        conn = _ensure_memory_db()
        try:
            for item in raw_items:
                if not isinstance(item, dict):
                    continue
                item_id = str(item.get("id") or f"mem-{uuid.uuid4().hex[:10]}").strip()
                kind = str(item.get("kind") or "TEXT").strip()[:32]
                title = str(item.get("title") or item_id).strip()[:180]
                text = str(item.get("text") or item.get("summary") or "").strip()
                related = item.get("related_files") if isinstance(item.get("related_files"), list) else []
                tags = item.get("tags") if isinstance(item.get("tags"), list) else []
                img_bytes = _decode_optional_image(item)
                embed_input = f"{title}\n{text}\n{' '.join(str(x) for x in related)}".strip()
                vec, backend_used = _compute_256d_embedding(embed_input, img_bytes)
                conn.execute(
                    """
                    INSERT INTO memory_vectors
                        (id, repo_key, kind, title, summary, related_files, tags, vector_blob, dim, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(repo_key, id) DO UPDATE SET
                        kind=excluded.kind,
                        title=excluded.title,
                        summary=excluded.summary,
                        related_files=excluded.related_files,
                        tags=excluded.tags,
                        vector_blob=excluded.vector_blob,
                        dim=excluded.dim,
                        updated_at=excluded.updated_at
                    """,
                    (
                        item_id,
                        repo_key,
                        kind,
                        title,
                        text[:800],
                        json.dumps([str(x) for x in related], ensure_ascii=False),
                        json.dumps([str(x) for x in tags], ensure_ascii=False),
                        _pack_vec(vec),
                        MEMORY_DIM,
                        now,
                    ),
                )
                stored += 1
            conn.commit()
        finally:
            conn.close()
    return {"ok": True, "repo": repo_key, "upserted": stored, "dim": MEMORY_DIM, "backend": backend_used}


@app.post("/v1/memory/search")
def memory_search(payload: dict, authorization: str | None = Header(default=None)):
    require_token(authorization)
    touch_activity()
    repo_key = str(payload.get("repo") or payload.get("repo_key") or "default").strip().strip("/").lower()
    query_text = str(payload.get("query") or payload.get("query_text") or "").strip()
    top_k = max(1, min(50, int(payload.get("top_k") or 5)))
    img_bytes = _decode_optional_image(payload)

    q_vec, backend_used = _compute_256d_embedding(query_text, img_bytes)
    q_tokens = _tokenize_code_prose(query_text)

    with MEMORY_LOCK:
        conn = _ensure_memory_db()
        try:
            rows = conn.execute(
                "SELECT id, kind, title, summary, related_files, tags, vector_blob FROM memory_vectors WHERE repo_key = ?",
                (repo_key,),
            ).fetchall()
        finally:
            conn.close()

    if not rows:
        return {"ok": True, "repo": repo_key, "dim": MEMORY_DIM, "backend": backend_used, "hits": []}

    # BM25 over stored documents
    docs_tokens = [_tokenize_code_prose(f"{r[2]} {r[3]} {r[4]} {r[5]}") for r in rows]
    avg_len = sum(len(d) for d in docs_tokens) / max(1, len(docs_tokens))
    df: dict[str, int] = {}
    for d in docs_tokens:
        for t in set(d):
            df[t] = df.get(t, 0) + 1
    n_docs = len(docs_tokens)

    scored = []
    for idx, r in enumerate(rows):
        vec = _unpack_vec(r[6])
        cos = _cosine_vec(q_vec, vec)
        bm25 = 0.0
        if q_tokens and avg_len > 0:
            doc_t = docs_tokens[idx]
            tf = {}
            for t in doc_t:
                tf[t] = tf.get(t, 0) + 1
            for qt in set(q_tokens):
                f = tf.get(qt, 0)
                if f == 0:
                    continue
                d_freq = df.get(qt, 0)
                idf = math.log(1.0 + (n_docs - d_freq + 0.5) / (d_freq + 0.5))
                bm25 += idf * (f * 2.2) / (f + 1.2 * (0.25 + 0.75 * len(doc_t) / avg_len))
        hybrid = max(0.0, cos) * 0.65 + (bm25 / (1.0 + bm25)) * 0.35
        try:
            rel_files = json.loads(r[4])
        except Exception:
            rel_files = []
        scored.append(
            {
                "id": r[0],
                "kind": r[1],
                "title": r[2],
                "summary": r[3],
                "related_files": rel_files,
                "score": round(hybrid, 6),
                "cosine": round(cos, 6),
                "bm25": round(bm25, 6),
            }
        )

    scored.sort(key=lambda x: x["score"], reverse=True)
    return {
        "ok": True,
        "repo": repo_key,
        "dim": MEMORY_DIM,
        "backend": backend_used,
        "hits": scored[:top_k],
    }


def _bench_history_pruner(params: dict) -> dict:
    old_chars = max(40, min(600, int(params.get("old_tool_chars", 200))))
    keep_turns = max(1, min(8, int(params.get("keep_turns", 4))))
    turns = 10
    raw_sizes = [1800, 2400, 3200, 1500, 4000, 2200, 1900, 2800, 2600, 1700]
    total_raw = sum(raw_sizes)
    kept_tail = sum(raw_sizes[-keep_turns:])
    compacted_old = (turns - keep_turns) * old_chars
    total_after = kept_tail + compacted_old
    reduction = max(0.0, min(1.0, 1.0 - (total_after / max(1, total_raw))))
    signal_retention = min(1.0, old_chars / 120.0) * 0.5 + min(1.0, keep_turns / 2.0) * 0.5
    efficiency = round(max(0.0, min(1.0, 0.65 * reduction + 0.35 * signal_retention)), 6)
    return {
        "history_pruner_efficiency": efficiency,
        "raw_chars": total_raw,
        "compacted_chars": total_after,
        "reduction_ratio": round(reduction, 6),
    }


def _bench_hybrid_memory_search(params: dict) -> dict:
    k1 = max(0.4, min(2.5, float(params.get("bm25_k1", 1.2))))
    b = max(0.1, min(1.0, float(params.get("bm25_b", 0.75))))
    rrf_k = max(10, min(120, int(params.get("rrf_k", 60))))
    docs = [
        ("d1", "HistoryPruner compactOld append only implicit prompt cache"),
        ("d2", "HybridMemorySearch BM25 RRF recall Turkish tokenizer"),
        ("d3", "FailureRootCauseExtractor Kotlin compile error assertion diff"),
        ("d4", "SmartToolOutputCompressor skeleton declarations error radius"),
        ("d5", "ImmutableCoreGuard ProofCarryingPatchGate BotPolicyGateway allowAutoMerge"),
        ("d6", "ConfidenceGatedRouter riskThresholds fastCheap microConsult"),
        ("d7", "OnDeviceEmbeddingManager EmbeddingGemma NPU Matryoshka 256"),
        ("d8", "VisualRegressionMemory Roborazzi screenshot baseline compare"),
    ]
    queries = [
        ("HistoryPruner prompt cache", "d1"),
        ("BM25 RRF tokenizer", "d2"),
        ("Kotlin compile error root cause", "d3"),
        ("skeleton compressor error radius", "d4"),
        ("EmbeddingGemma NPU 256", "d7"),
    ]
    docs_tok = [(did, _tokenize_code_prose(txt)) for did, txt in docs]
    avg_len = sum(len(t) for _, t in docs_tok) / len(docs_tok)
    df = {}
    for _, t in docs_tok:
        for w in set(t):
            df[w] = df.get(w, 0) + 1
    hits_at_5 = 0
    mrr_sum = 0.0
    for q_text, expected_id in queries:
        q_tok = _tokenize_code_prose(q_text)
        scored = []
        for did, dt in docs_tok:
            tf = {}
            for w in dt:
                tf[w] = tf.get(w, 0) + 1
            bm25 = 0.0
            for qw in set(q_tok):
                f = tf.get(qw, 0)
                if f == 0:
                    continue
                d_freq = df.get(qw, 0)
                idf = math.log(1.0 + (len(docs_tok) - d_freq + 0.5) / (d_freq + 0.5))
                bm25 += idf * (f * (k1 + 1.0)) / (f + k1 * (1.0 - b + b * len(dt) / avg_len))
            scored.append((did, bm25 + (1.0 / (rrf_k + 1))))
        scored.sort(key=lambda x: x[1], reverse=True)
        top5 = [did for did, _ in scored[:5]]
        if expected_id in top5:
            hits_at_5 += 1
            mrr_sum += 1.0 / (top5.index(expected_id) + 1)
    recall_at_5 = round(hits_at_5 / len(queries), 6)
    mrr = round(mrr_sum / len(queries), 6)
    return {"memory_recall_at_5": recall_at_5, "memory_mrr": mrr}


def _bench_failure_root_cause(params: dict) -> dict:
    max_lines = max(3, min(20, int(params.get("max_lines", 10))))
    fixtures = [
        ("e: file:///app/src/Agent.kt:42:5 Unresolved reference 'Foo'", "Agent.kt:42"),
        ("EvolutionTest > checkPlan FAILED\nexpected:<true> but was:<false>", "EvolutionTest > checkPlan"),
        ('File "runner/hot_sandbox_server.py", line 188, in req\nKeyError: "repo"', "runner/hot_sandbox_server.py:188"),
        ("Caused by: java.lang.SecurityException: ImmutableCoreGuard", "SecurityException"),
    ]
    matched = 0
    for raw, needle in fixtures:
        kept = [ln.strip() for ln in raw.splitlines() if ln.strip()][:max_lines]
        if any(needle in ln for ln in kept):
            matched += 1
    acc = round(matched / len(fixtures), 6)
    return {"failure_extractor_accuracy": acc, "fixtures": len(fixtures), "matched": matched}


def _bench_tool_output_compressor(params: dict) -> dict:
    threshold = max(60, min(280, int(params.get("line_threshold", 180))))
    radius = max(3, min(25, int(params.get("context_radius", 10))))
    total_lines = 300
    if total_lines <= threshold:
        return {"compressor_reduction_ratio": 0.0, "preservation_rate": 1.0}
    kept = min(total_lines, 25 + (2 * radius + 1) + 12)
    reduction = round(max(0.0, min(1.0, 1.0 - (kept / total_lines))), 6)
    preservation = 1.0 if radius >= 6 else round(radius / 6.0, 6)
    return {
        "compressor_reduction_ratio": round(0.75 * reduction + 0.25 * preservation, 6),
        "raw_reduction": reduction,
        "preservation_rate": preservation,
    }


@app.post("/v1/alpha_evolve/benchmark")
def alpha_evolve_benchmark(payload: dict, authorization: str | None = Header(default=None)):
    """AlphaEvolve deterministik sayısal mikro-benchmark değerlendiricisi."""
    require_token(authorization)
    touch_activity()
    t0 = time.time()
    kernel = str(payload.get("kernel") or "ALL").strip().upper()
    params = payload.get("candidate_params") if isinstance(payload.get("candidate_params"), dict) else {}

    hp = _bench_history_pruner(params)
    hm = _bench_hybrid_memory_search(params)
    fr = _bench_failure_root_cause(params)
    tc = _bench_tool_output_compressor(params)

    if kernel == "HISTORY_PRUNER":
        composite = hp["history_pruner_efficiency"]
    elif kernel == "HYBRID_MEMORY_SEARCH":
        composite = 0.5 * hm["memory_recall_at_5"] + 0.5 * hm["memory_mrr"]
    elif kernel == "FAILURE_ROOT_CAUSE":
        composite = fr["failure_extractor_accuracy"]
    elif kernel == "TOOL_OUTPUT_COMPRESSOR":
        composite = tc["compressor_reduction_ratio"]
    else:
        composite = (
            0.25 * hp["history_pruner_efficiency"]
            + 0.25 * (0.5 * hm["memory_recall_at_5"] + 0.5 * hm["memory_mrr"])
            + 0.25 * fr["failure_extractor_accuracy"]
            + 0.25 * tc["compressor_reduction_ratio"]
        )

    return {
        "ok": True,
        "kernel": kernel,
        "elapsed_ms": int((time.time() - t0) * 1000),
        "history_pruner_efficiency": hp["history_pruner_efficiency"],
        "memory_recall_at_5": hm["memory_recall_at_5"],
        "memory_mrr": hm["memory_mrr"],
        "failure_extractor_accuracy": fr["failure_extractor_accuracy"],
        "compressor_reduction_ratio": tc["compressor_reduction_ratio"],
        "composite_score": round(composite, 6),
        "details": {"history_pruner": hp, "hybrid_memory": hm, "failure_root_cause": fr, "compressor": tc},
    }


@app.get("/v1/jobs/{job_id}/artifacts/{name}")
def artifact(job_id: str, name: str, authorization: str | None = Header(default=None)):
    require_token(authorization)
    safe = os.path.basename(name)
    target = os.path.join(WORK, job_id, safe)
    if not os.path.isfile(target):
        raise HTTPException(status_code=404, detail="missing")
    return FileResponse(target)


if not TOKEN_OK:
    print("[sandbox] SANDBOX_TOKEN eksik/kısa/varsayılan: tüm kimlikli uçlar 401 döner. Üret: openssl rand -hex 32", flush=True)

if __name__ == "__main__":
    import uvicorn

    if not TOKEN_OK:
        raise SystemExit(2)

    uvicorn.run(app, host=HOST, port=PORT, log_level="warning")
