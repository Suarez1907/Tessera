"""LSP `references` action and unknown-action rejection in the hot sandbox /v1/lsp/query endpoint.

The daemon is faked: requests are recorded and answered from a scripted list, so no language server is needed.
"""

import threading

import pytest
from fastapi import HTTPException

import hot_sandbox_server as hss


@pytest.fixture(autouse=True)
def _no_auth(monkeypatch):
    monkeypatch.setattr(hss, "require_token", lambda authorization: None)


def _fake_daemon(monkeypatch, tmp_path, locations):
    """Routes lsp_query to a fake daemon that records every message and answers each request with `locations`."""
    root = str(tmp_path)
    (tmp_path / "A.py").write_text("x = 1\ny = x\n", encoding="utf-8")
    sent: list[dict] = []
    pending: list[dict] = []

    def fake_send(_proc, msg):
        sent.append(msg)
        if "id" in msg:
            pending.append({"jsonrpc": "2.0", "id": msg["id"], "result": locations})

    def fake_read(_proc, timeout_sec=8.0):
        return pending.pop(0) if pending else None

    entry = {"proc": object(), "io_lock": threading.Lock(), "next_id": 2}
    monkeypatch.setattr(hss, "sync_repo_cache", lambda repo, branch: root)
    monkeypatch.setattr(hss, "_lsp_lang_for_path", lambda path: ("python", ["pyls"]))
    monkeypatch.setattr(hss, "_get_lsp_daemon", lambda r, lang, cmd: entry)
    monkeypatch.setattr(hss, "_lsp_send", fake_send)
    monkeypatch.setattr(hss, "_lsp_read_msg", fake_read)
    return root, sent


def _query(payload):
    return hss.lsp_query(dict({"repo": "o/r", "path": "A.py", "line": 0, "character": 0}, **payload))


def test_references_returns_locations_and_excludes_declaration(monkeypatch, tmp_path):
    locations = [
        {"uri": f"file://{tmp_path}/A.py", "range": {"start": {"line": 1, "character": 4}, "end": {"line": 1, "character": 5}}},
    ]
    root, sent = _fake_daemon(monkeypatch, tmp_path, locations)
    try:
        result = _query({"line": 0, "character": 4, "action": "references"})
    finally:
        with hss.LSP_LOCK:
            hss.LSP_DAEMONS.pop(f"{root}::python", None)

    assert result["ok"] is True
    assert result["action"] == "references"
    assert result["result"] == locations
    request = next(m for m in sent if m.get("method") == "textDocument/references")
    assert request["params"]["context"] == {"includeDeclaration": False}
    assert request["params"]["position"] == {"line": 0, "character": 4}
    assert request["params"]["textDocument"]["uri"] == f"file://{tmp_path}/A.py"


def test_default_action_is_definition_without_references_context(monkeypatch, tmp_path):
    root, sent = _fake_daemon(monkeypatch, tmp_path, [])
    try:
        _query({})
    finally:
        with hss.LSP_LOCK:
            hss.LSP_DAEMONS.pop(f"{root}::python", None)

    request = next(m for m in sent if m.get("id") is not None)
    assert request["method"] == "textDocument/definition"
    assert "context" not in request["params"]


@pytest.mark.parametrize("action", ["rename", "implementation", "references_x"])
def test_unknown_action_is_400_and_never_reaches_the_daemon(monkeypatch, action):
    spawned = []
    monkeypatch.setattr(hss, "_get_lsp_daemon", lambda *args: spawned.append(args) or None)
    with pytest.raises(HTTPException) as err:
        _query({"action": action})
    assert err.value.status_code == 400
    assert err.value.detail == f"unsupported action: {action}"
    assert spawned == [], "an unsupported action must not start or use the LSP daemon"


@pytest.mark.parametrize("payload", [{"line": "third"}, {"character": "x"}])
def test_references_with_non_integer_position_is_400(monkeypatch, payload):
    spawned = []
    monkeypatch.setattr(hss, "_get_lsp_daemon", lambda *args: spawned.append(args) or None)
    with pytest.raises(HTTPException) as err:
        _query(dict({"action": "references"}, **payload))
    assert err.value.status_code == 400
    assert "integers" in err.value.detail
    assert spawned == []
