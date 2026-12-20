"""Error-handling tests for the LSP and MCP stdio paths in hot_sandbox_server.

Real pipes and real child processes are used where the behaviour depends on them (short reads, a silent server,
a flood of stderr). Auth is bypassed and the LSP daemon spawn is faked, so no language server has to be installed.
"""

import io
import os
import sys
import threading
import time

import pytest
from fastapi import HTTPException

import hot_sandbox_server as hss


@pytest.fixture(autouse=True)
def _no_auth(monkeypatch):
    monkeypatch.setattr(hss, "require_token", lambda authorization: None)


def _frame(body: bytes) -> bytes:
    return f"Content-Length: {len(body)}\r\n\r\n".encode("ascii") + body


class _ShortReader:
    """Wraps a raw pipe so every read returns at most one byte, like a short read on a raw pipe."""

    def __init__(self, stream) -> None:
        self._stream = stream

    def fileno(self) -> int:
        return self._stream.fileno()

    def read(self, n: int = -1) -> bytes:
        return self._stream.read(1 if n is None or n < 0 else min(n, 1))


class _Proc:
    """Minimal stand-in for subprocess.Popen used where only stdin/stdout/terminate/wait are touched."""

    def __init__(self, stdout=None) -> None:
        self.stdin = None
        self.stdout = stdout
        self.terminated = False

    def poll(self):
        return None

    def terminate(self) -> None:
        self.terminated = True

    def wait(self, timeout=None) -> int:
        return 0


# ---------------------------------------------------------------- LSP framing


def test_read_exact_loops_over_short_reads():
    stream = io.BytesIO(b"abcdef")
    assert hss._read_exact(stream, 6) == b"abcdef"


def test_read_exact_returns_none_on_eof_before_n_bytes():
    assert hss._read_exact(io.BytesIO(b"abc"), 6) is None


def test_lsp_read_msg_parses_frame_delivered_one_byte_per_read():
    read_fd, write_fd = os.pipe()
    raw = os.fdopen(read_fd, "rb", buffering=0)
    try:
        os.write(write_fd, _frame(b'{"jsonrpc":"2.0","id":7,"result":null}'))
        proc = _Proc(stdout=_ShortReader(raw))
        assert hss._lsp_read_msg(proc, timeout_sec=2.0) == {"jsonrpc": "2.0", "id": 7, "result": None}
    finally:
        os.close(write_fd)
        raw.close()


def test_lsp_read_msg_returns_none_for_malformed_json_body():
    read_fd, write_fd = os.pipe()
    raw = os.fdopen(read_fd, "rb", buffering=0)
    try:
        os.write(write_fd, _frame(b"{not json"))
        assert hss._lsp_read_msg(_Proc(stdout=raw), timeout_sec=2.0) is None
    finally:
        os.close(write_fd)
        raw.close()


def test_lsp_read_msg_refuses_oversized_content_length():
    read_fd, write_fd = os.pipe()
    raw = os.fdopen(read_fd, "rb", buffering=0)
    try:
        header = f"Content-Length: {hss.LSP_MAX_MESSAGE_BYTES + 1}\r\n\r\n".encode("ascii")
        os.write(write_fd, header)
        assert hss._lsp_read_msg(_Proc(stdout=raw), timeout_sec=2.0) is None
    finally:
        os.close(write_fd)
        raw.close()


# ---------------------------------------------------------------- LSP endpoint


def test_lsp_query_rejects_non_integer_position_with_400():
    with pytest.raises(HTTPException) as err:
        hss.lsp_query({"repo": "o/r", "path": "A.py", "line": "third"})
    assert err.value.status_code == 400
    assert "integers" in err.value.detail


def test_lsp_query_io_failure_evicts_daemon_and_returns_ok_false(monkeypatch, tmp_path):
    root = str(tmp_path)
    (tmp_path / "A.py").write_text("x = 1\n", encoding="utf-8")
    key = f"{root}::python"
    proc = _Proc()
    entry = {"proc": proc, "io_lock": threading.Lock(), "next_id": 2}

    def broken_send(_proc, _msg):
        raise BrokenPipeError("daemon exited")

    monkeypatch.setattr(hss, "sync_repo_cache", lambda repo, branch: root)
    monkeypatch.setattr(hss, "_lsp_lang_for_path", lambda path: ("python", ["pyls"]))
    monkeypatch.setattr(hss, "_get_lsp_daemon", lambda r, lang, cmd: entry)
    monkeypatch.setattr(hss, "_lsp_send", broken_send)
    with hss.LSP_LOCK:
        hss.LSP_DAEMONS[key] = entry
    try:
        result = hss.lsp_query({"repo": "o/r", "path": "A.py", "line": 0, "character": 0})
        assert result["ok"] is False
        assert "restarted" in result["note"]
        assert key not in hss.LSP_DAEMONS
        assert proc.terminated, "the broken daemon process was not stopped"
    finally:
        with hss.LSP_LOCK:
            hss.LSP_DAEMONS.pop(key, None)


def test_failed_handshake_stops_the_spawned_process(monkeypatch):
    root = "/tmp/repo-handshake-fail-lsp-test"
    spawned = _Proc()

    def fake_popen(cmd, cwd=None, **_kwargs):
        return spawned

    def broken_send(_proc, _msg):
        raise OSError("pipe closed during initialize")

    monkeypatch.setattr(hss.subprocess, "Popen", fake_popen)
    monkeypatch.setattr(hss, "_lsp_send", broken_send)
    try:
        assert hss._get_lsp_daemon(root, "python", ["pyls"]) is None
        assert spawned.terminated, "a child that failed its handshake was left running"
    finally:
        with hss.LSP_LOCK:
            hss.LSP_DAEMONS.pop(f"{root}::python", None)


# ---------------------------------------------------------------- MCP stdio


def _mcp_call(name: str, command: str, args: list[str], rpc) -> hss.PlainTextResponse:
    return hss.proxy_mcp_stdio({"name": name, "command": command, "args": args, "rpc": rpc}, authorization=None)


def _forget_mcp(name: str) -> None:
    with hss.STDIO_LOCK:
        entry = hss.STDIO_PROCS.pop(name, None)
    if entry:
        hss._stop_subprocess(entry["proc"], grace_sec=1.0)


def test_mcp_invalid_json_rpc_string_is_400():
    with pytest.raises(HTTPException) as err:
        _mcp_call("mcp-json-test", sys.executable, [], "{not json")
    assert err.value.status_code == 400


@pytest.mark.parametrize("rpc", [[1, 2], 42, True])
def test_mcp_non_object_rpc_is_400(rpc):
    with pytest.raises(HTTPException) as err:
        _mcp_call("mcp-shape-test", sys.executable, [], rpc)
    assert err.value.status_code == 400
    assert "JSON-RPC object" in err.value.detail


def test_mcp_missing_binary_is_502_not_a_server_error():
    with pytest.raises(HTTPException) as err:
        _mcp_call("mcp-missing-test", "mcp-definitely-not-installed-xyz", [], {"jsonrpc": "2.0", "id": 1, "method": "ping"})
    assert err.value.status_code == 502
    assert "could not start" in err.value.detail


def test_mcp_returns_json_response_after_skipping_log_noise():
    script = (
        "import sys\n"
        "sys.stdin.readline()\n"
        "print('server log: starting', flush=True)\n"
        "print('{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"ok\":true}}', flush=True)\n"
    )
    name = "mcp-echo-test"
    try:
        response = _mcp_call(name, sys.executable, ["-c", script], {"jsonrpc": "2.0", "id": 1, "method": "ping"})
        assert response.body.decode() == '{"jsonrpc":"2.0","id":1,"result":{"ok":true}}'
    finally:
        _forget_mcp(name)


def test_mcp_silent_server_times_out_evicts_and_reaps(monkeypatch):
    monkeypatch.setattr(hss, "MCP_RESPONSE_TIMEOUT_SEC", 1.0)
    script = "import sys, time\nsys.stdin.readline()\ntime.sleep(120)\n"
    name = "mcp-silent-test"
    started = time.monotonic()
    with pytest.raises(HTTPException) as err:
        _mcp_call(name, sys.executable, ["-c", script], {"jsonrpc": "2.0", "id": 1, "method": "ping"})
    assert err.value.status_code == 504
    assert time.monotonic() - started < 10
    with hss.STDIO_LOCK:
        assert name not in hss.STDIO_PROCS


def test_mcp_server_that_exits_mid_request_is_502_and_evicted():
    script = "import sys\nsys.stdin.readline()\nsys.exit(0)\n"
    name = "mcp-exit-test"
    with pytest.raises(HTTPException) as err:
        _mcp_call(name, sys.executable, ["-c", script], {"jsonrpc": "2.0", "id": 1, "method": "ping"})
    assert err.value.status_code == 502
    with hss.STDIO_LOCK:
        assert name not in hss.STDIO_PROCS


def test_mcp_server_flooding_stderr_still_answers():
    # Before stderr was discarded, a 1 MB stderr flood filled the pipe and the server blocked before replying.
    script = (
        "import sys\n"
        "sys.stdin.readline()\n"
        "sys.stderr.write('x' * (1024 * 1024)); sys.stderr.flush()\n"
        "print('{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":1}', flush=True)\n"
    )
    name = "mcp-stderr-test"
    try:
        response = _mcp_call(name, sys.executable, ["-c", script], {"jsonrpc": "2.0", "id": 2, "method": "ping"})
        assert b'"result":1' in response.body
    finally:
        _forget_mcp(name)


def test_read_mcp_response_reports_timeout_without_blocking_forever():
    read_fd, write_fd = os.pipe()
    raw = os.fdopen(read_fd, "r", buffering=1)
    try:
        started = time.monotonic()
        assert hss._read_mcp_response(_Proc(stdout=raw), timeout_sec=0.5) == ("timeout", "")
        assert time.monotonic() - started < 5
    finally:
        os.close(write_fd)
        raw.close()
