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

The container is the isolation boundary. GRADLE_USER_HOME stays on a volume so the
Gradle daemon outlives a single job. Persistent worktrees preserve incremental build caches.
"""
import json
import os
import re
import shutil
import subprocess
import threading
import time
import uuid

from fastapi import FastAPI, Header, HTTPException
from fastapi.responses import FileResponse, PlainTextResponse, StreamingResponse

TOKEN = os.environ.get("SANDBOX_TOKEN", "change-me")
WORK = os.environ.get("SANDBOX_WORK", "/opt/workspaces")
HOST = os.environ.get("SANDBOX_HOST", "0.0.0.0")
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
LOCK = threading.Lock()
REPO_LOCK = threading.Lock()
LAST_ACTIVITY = time.time()
ACTIVITY_FILE = os.path.join(WORK, ".last_activity")
REPO_RE = re.compile(r"^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")
WT_RE = re.compile(r"^[A-Za-z0-9_.-]{1,64}$")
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


def require_token(authorization: str | None) -> None:
    if authorization != "Bearer " + TOKEN:
        raise HTTPException(status_code=401, detail="unauthorized")
    touch_activity()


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
    gh_tok = os.environ.get("GITHUB_TOKEN", "").strip()
    if gh_tok:
        return f"https://x-access-token:{gh_tok}@github.com/{repo}.git"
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
            res = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=120, check=False)
            if res.returncode != 0:
                shutil.rmtree(cache_dir, ignore_errors=True)
                return None
        elif branch:
            subprocess.run(
                ["git", "-C", cache_dir, "fetch", "--depth", "1", "origin", branch],
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                timeout=60,
                check=False,
            )
            subprocess.run(
                ["git", "-C", cache_dir, "checkout", "-f", "FETCH_HEAD"],
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                timeout=30,
                check=False,
            )
    return cache_dir


def _materialize_files(workspace: str, files: dict | None) -> None:
    if not isinstance(files, dict):
        return
    base = os.path.realpath(workspace)
    for rel_path, content in files.items():
        if not isinstance(rel_path, str) or content is None:
            continue
        clean = os.path.normpath(rel_path.lstrip("/"))
        if clean.startswith("..") or os.path.isabs(clean):
            continue
        target = os.path.realpath(os.path.join(base, clean))
        if not (target == base or target.startswith(base + os.sep)):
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
                env={**os.environ, "GRADLE_USER_HOME": os.environ.get("GRADLE_USER_HOME", "/opt/gradle-home")},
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
    # Only authenticated pings from Coder app reset the auto-sleep idle timer.
    if authorization == "Bearer " + TOKEN:
        touch_activity()
    return {"ok": True, "gradle_home": os.environ.get("GRADLE_USER_HOME", "")}


@app.get("/v1/idle")
def idle_status(authorization: str | None = Header(default=None)):
    if authorization != "Bearer " + TOKEN:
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
                env={**os.environ, "GRADLE_USER_HOME": os.environ.get("GRADLE_USER_HOME", "/opt/gradle-home")},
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
        env = {**os.environ, "GRADLE_USER_HOME": os.environ.get("GRADLE_USER_HOME", "/opt/gradle-home")}
        if os.path.isfile(os.path.join(workspace, "gradlew")) and exts & {".kt", ".kts", ".java"}:
            tool = "gradle-compile"
            cmd = ["sh", "-c", "chmod +x gradlew && ./gradlew compileDebugKotlin compileDebugUnitTestKotlin --daemon --offline || ./gradlew compileDebugKotlin compileDebugUnitTestKotlin --daemon"]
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


@app.get("/v1/jobs/{job_id}/artifacts/{name}")
def artifact(job_id: str, name: str, authorization: str | None = Header(default=None)):
    require_token(authorization)
    safe = os.path.basename(name)
    target = os.path.join(WORK, job_id, safe)
    if not os.path.isfile(target):
        raise HTTPException(status_code=404, detail="missing")
    return FileResponse(target)


if __name__ == "__main__":
    import uvicorn

    uvicorn.run(app, host=HOST, port=PORT, log_level="warning")
