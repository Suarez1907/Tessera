"""Tests for per-key LSP spawn locking and MCP stdio stop cleanup in hot_sandbox_server.

The LSP tests replace Popen and the JSON-RPC handshake with fakes, so no real language server starts. The MCP stop
test uses real child processes to confirm that a child is reaped and does not stay a zombie.
"""

import subprocess
import sys
import threading
import time

import pytest

import hot_sandbox_server as hss


class _FakeProc:
    def __init__(self) -> None:
        self.stdin = None
        self.stdout = None

    def poll(self):
        return None


@pytest.fixture
def clean_lsp_state():
    with hss.LSP_LOCK:
        saved = dict(hss.LSP_DAEMONS)
        hss.LSP_DAEMONS.clear()
    try:
        yield
    finally:
        with hss.LSP_LOCK:
            hss.LSP_DAEMONS.clear()
            hss.LSP_DAEMONS.update(saved)


@pytest.fixture
def fake_lsp(monkeypatch, clean_lsp_state):
    """Replaces Popen and the JSON-RPC handshake. Counts spawns per root and can block one root's handshake."""
    spawns: dict[str, int] = {}
    owners: dict[int, str] = {}
    blockers: dict[str, threading.Event] = {}
    entered: dict[str, threading.Event] = {}

    def tracking_popen(cmd, cwd=None, **_kwargs):
        spawns[cwd] = spawns.get(cwd, 0) + 1
        proc = _FakeProc()
        owners[id(proc)] = cwd
        return proc

    def fake_send(_proc, _msg):
        return None

    def fake_read(proc, timeout_sec=8.0):
        root = owners.get(id(proc))
        if root in entered:
            entered[root].set()
        if root in blockers:
            blockers[root].wait(timeout=10)
        return {"id": 1}

    monkeypatch.setattr(hss.subprocess, "Popen", tracking_popen)
    monkeypatch.setattr(hss, "_lsp_send", fake_send)
    monkeypatch.setattr(hss, "_lsp_read_msg", fake_read)

    class Hooks:
        spawn_counts = spawns

        @staticmethod
        def block(root: str) -> tuple[threading.Event, threading.Event]:
            """Holds [root]'s handshake until the returned release event is set. Returns (started, release)."""
            started = threading.Event()
            release = threading.Event()
            entered[root] = started
            blockers[root] = release
            return started, release

    yield Hooks
    for event in blockers.values():
        event.set()


def _forget(*roots: str) -> None:
    with hss.LSP_LOCK:
        for root in roots:
            hss.LSP_DAEMONS.pop(f"{root}::python", None)
            hss.LSP_KEY_LOCKS.pop(f"{root}::python", None)


def test_slow_spawn_for_one_repo_does_not_block_another_repo(fake_lsp):
    slow_root, fast_root = "/tmp/repo-slow", "/tmp/repo-fast"
    started, release = fake_lsp.block(slow_root)
    try:
        slow = threading.Thread(target=hss._get_lsp_daemon, args=(slow_root, "python", ["pyls"]), daemon=True)
        slow.start()
        assert started.wait(timeout=5), "slow handshake never started"

        # While the slow repo is stuck in its handshake, a different repo must still spawn and return promptly.
        result: dict = {}
        fast = threading.Thread(
            target=lambda: result.update(entry=hss._get_lsp_daemon(fast_root, "python", ["pyls"])),
            daemon=True,
        )
        fast.start()
        fast.join(timeout=3)
        assert not fast.is_alive(), "another repo waited on the slow repo's spawn"
        assert result.get("entry") is not None

        # The global lock is free during the slow handshake, so status reads are not stalled either.
        assert hss.LSP_LOCK.acquire(timeout=1)
        hss.LSP_LOCK.release()
    finally:
        release.set()
        slow.join(timeout=5)
        _forget(slow_root, fast_root)


def test_concurrent_requests_for_same_repo_spawn_once(fake_lsp):
    root = "/tmp/repo-same"
    results: list = []
    threads = [
        threading.Thread(target=lambda: results.append(hss._get_lsp_daemon(root, "python", ["pyls"])))
        for _ in range(4)
    ]
    try:
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=10)
        assert fake_lsp.spawn_counts.get(root) == 1
        assert len(results) == 4
        assert all(r is results[0] for r in results)
    finally:
        _forget(root)


def test_cached_daemon_is_returned_without_respawn(fake_lsp):
    root = "/tmp/repo-cached"
    try:
        first = hss._get_lsp_daemon(root, "python", ["pyls"])
        second = hss._get_lsp_daemon(root, "python", ["pyls"])
        assert first is second
        assert fake_lsp.spawn_counts.get(root) == 1
    finally:
        _forget(root)


def test_spawn_failure_returns_none_and_releases_key_lock(monkeypatch, clean_lsp_state):
    def boom(*_args, **_kwargs):
        raise OSError("no such binary")

    monkeypatch.setattr(hss.subprocess, "Popen", boom)
    root = "/tmp/repo-broken"
    try:
        assert hss._get_lsp_daemon(root, "python", ["missing-lsp"]) is None
        # The per-key lock must be released after a failure, otherwise the next call would hang.
        lock = hss._lsp_key_lock(f"{root}::python")
        assert lock.acquire(timeout=1)
        lock.release()
    finally:
        _forget(root)


def test_stop_subprocess_reaps_child_that_ignores_terminate():
    # The child ignores SIGTERM, so terminate() alone does not stop it. The fallback must kill and reap it.
    script = "import signal,time\nsignal.signal(signal.SIGTERM, signal.SIG_IGN)\nprint('ready', flush=True)\ntime.sleep(120)\n"
    proc = subprocess.Popen([sys.executable, "-c", script], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    assert proc.stdout.readline().strip() == b"ready"
    started = time.monotonic()
    hss._stop_subprocess(proc, grace_sec=0.5)
    elapsed = time.monotonic() - started
    assert proc.returncode is not None, "child was not reaped"
    assert proc.poll() is not None
    assert elapsed < 10


def test_stop_subprocess_returns_quickly_when_terminate_works():
    proc = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(120)"])
    started = time.monotonic()
    hss._stop_subprocess(proc, grace_sec=5.0)
    assert proc.poll() is not None
    assert time.monotonic() - started < 4.5


def test_stop_subprocess_tolerates_already_exited_child():
    proc = subprocess.Popen([sys.executable, "-c", "pass"])
    proc.wait(timeout=10)
    hss._stop_subprocess(proc, grace_sec=0.5)
    assert proc.returncode == 0
