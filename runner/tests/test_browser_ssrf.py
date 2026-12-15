"""Unit tests for the strict /v1/browser SSRF guard in hot_sandbox_server.

Covers ``_is_unsafe_browser_url`` and ``_is_blocked_ip``: scheme allowlist,
localhost/metadata hostnames, literal IPv4/IPv6 loopback/private/link-local/
reserved/multicast/unspecified addresses (including IPv4-mapped IPv6), and
hostnames resolving to internal IPs (fail-closed on DNS errors). No test
performs real network I/O: DNS is either irrelevant (literal IPs) or mocked.
"""

import ipaddress
import socket

import pytest

import hot_sandbox_server as hss

PUBLIC_V4 = "93.184.216.34"  # example.com address, used as a public literal


def test_rejects_non_http_schemes():
    for url in (
        "file:///etc/passwd",
        "ftp://example.com/x",
        "gopher://127.0.0.1:25/",
        "javascript:alert(1)",
        "data:text/html,<script>x</script>",
        "example.com/no-scheme",
        "",
    ):
        assert hss._is_unsafe_browser_url(url) is not None, url


def test_accepts_http_and_https_public_ip_literals():
    assert hss._is_unsafe_browser_url(f"http://{PUBLIC_V4}/") is None
    assert hss._is_unsafe_browser_url(f"https://{PUBLIC_V4}/path?q=1#frag") is None


def test_rejects_localhost_and_metadata_hostnames():
    for url in (
        "http://localhost/",
        "http://LOCALHOST:8787/v1/jobs",
        "http://metadata.google.internal/computeMetadata/v1/",
        "http://metadata/latest/meta-data/",
        "http://printer.local/",
        "https://vault.internal/",
    ):
        assert hss._is_unsafe_browser_url(url) is not None, url


def test_rejects_dangerous_ipv4_literals():
    for url in (
        "http://127.0.0.1/",
        "http://127.0.0.1:8787/x",
        "http://10.0.0.5/",
        "http://192.168.1.1/",
        "http://172.16.0.1/",
        "http://169.254.169.254/latest/meta-data/",
        "http://0.0.0.0/",
        "http://100.64.0.1/",
        "http://224.0.0.1/",
        "http://240.0.0.1/",
        "http://255.255.255.255/",
    ):
        assert hss._is_unsafe_browser_url(url) is not None, url


def test_rejects_dangerous_ipv6_literals():
    for url in (
        "http://[::1]/",
        "http://[::]/",
        "http://[fe80::1]/",
        "http://[fc00::1]/",
        "http://[fd12:3456::1]/",
        "http://[ff02::1]/",
        "http://[::ffff:127.0.0.1]/",
        "http://[::ffff:10.0.0.1]/",
        "http://[::ffff:169.254.169.254]/",
    ):
        assert hss._is_unsafe_browser_url(url) is not None, url


def test_rejects_hostname_resolving_to_internal_ip(monkeypatch):
    def fake_getaddrinfo(host, port, *args, **kwargs):
        return [(socket.AF_INET, socket.SOCK_STREAM, 6, "", ("10.1.2.3", 0))]

    monkeypatch.setattr(hss.socket, "getaddrinfo", fake_getaddrinfo)
    assert hss._is_unsafe_browser_url("http://internal.example.com/") is not None


def test_rejects_hostname_when_any_resolved_ip_is_internal(monkeypatch):
    def fake_getaddrinfo(host, port, *args, **kwargs):
        return [
            (socket.AF_INET, socket.SOCK_STREAM, 6, "", (PUBLIC_V4, 0)),
            (socket.AF_INET6, socket.SOCK_STREAM, 6, "", ("::1", 0, 0, 0)),
        ]

    monkeypatch.setattr(hss.socket, "getaddrinfo", fake_getaddrinfo)
    assert hss._is_unsafe_browser_url("https://dual.example.com/") is not None


def test_accepts_hostname_resolving_to_public_ips_only(monkeypatch):
    def fake_getaddrinfo(host, port, *args, **kwargs):
        return [
            (socket.AF_INET, socket.SOCK_STREAM, 6, "", (PUBLIC_V4, 0)),
            (socket.AF_INET6, socket.SOCK_STREAM, 6, "", ("2606:2800:220:1:248:1893:25c8:1946", 0, 0, 0)),
        ]

    monkeypatch.setattr(hss.socket, "getaddrinfo", fake_getaddrinfo)
    assert hss._is_unsafe_browser_url("https://example.com/") is None


def test_fails_closed_on_dns_error(monkeypatch):
    def boom(host, port, *args, **kwargs):
        raise socket.gaierror("dns unavailable")

    monkeypatch.setattr(hss.socket, "getaddrinfo", boom)
    assert hss._is_unsafe_browser_url("https://example.com/") is not None


def test_is_blocked_ip_covers_all_dangerous_ranges():
    blocked = [
        "127.0.0.1",
        "10.0.0.1",
        "192.168.0.1",
        "172.16.0.1",
        "169.254.1.1",
        "0.0.0.0",
        "100.64.0.1",
        "224.0.0.1",
        "240.0.0.1",
        "::1",
        "::",
        "fe80::1",
        "fc00::1",
        "ff02::1",
        "::ffff:127.0.0.1",
        "::ffff:192.168.1.1",
    ]
    for text in blocked:
        assert hss._is_blocked_ip(ipaddress.ip_address(text)), text
    assert not hss._is_blocked_ip(ipaddress.ip_address(PUBLIC_V4))
    assert not hss._is_blocked_ip(ipaddress.ip_address("2606:2800:220:1:248:1893:25c8:1946"))


@pytest.mark.parametrize(
    "url",
    [
        "file:///etc/passwd",
        "ftp://x",
        "gopher://x",
        "data:text/html,<script>x</script>",
        "http://localhost",
        "http://localhost.",
        "http://a.localhost",
        "http://127.0.0.1",
        "http://[::1]",
        "http://0.0.0.0",
        "http://10.0.0.5",
        "http://172.16.0.1",
        "http://192.168.1.1",
        "http://169.254.169.254",
        "http://224.0.0.1",
        "http://240.0.0.1",
        "http://[fe80::1]",
        "http://[fc00::1]",
        "http://[::ffff:127.0.0.1]",
        "http://2130706433",
        "http://0x7f000001",
        "http://0X7F000001/x",
    ],
)
def test_parametrized_unsafe_urls_rejected(url):
    assert hss._is_unsafe_browser_url(url) is not None


class _FakeRouteRequest:
    def __init__(self, url):
        self.url = url


class _FakeRoute:
    def __init__(self, url):
        self.request = _FakeRouteRequest(url)
        self.abort_reason = None
        self.continued = False

    def abort(self, reason=None):
        self.abort_reason = reason or "aborted"

    def continue_(self):
        self.continued = True


class _FakePwRequest:
    def __init__(self, url, redirected_from=None):
        self.url = url
        self.redirected_from = redirected_from


class _FakePwResponse:
    def __init__(self, request):
        self.request = request


def test_ssrf_route_guard_aborts_internal_targets():
    for url in (
        "http://169.254.169.254/latest/meta-data/",
        "http://127.0.0.1:8787/",
        "http://[::1]/",
        "http://10.0.0.5/x",
        "file:///etc/passwd",
        "",
    ):
        route = _FakeRoute(url)
        hss._ssrf_route_guard(route)
        assert route.abort_reason == "blockedbyclient", url
        assert not route.continued


def test_ssrf_route_guard_continues_public_targets():
    route = _FakeRoute(f"https://{PUBLIC_V4}/path")
    hss._ssrf_route_guard(route)
    assert route.continued
    assert route.abort_reason is None


def test_has_unsafe_redirect_walks_whole_chain():
    safe_final = _FakePwRequest(f"https://{PUBLIC_V4}/final")
    assert not hss._has_unsafe_redirect(_FakePwResponse(safe_final))
    unsafe_hop = _FakePwRequest("http://127.0.0.1/x")
    chained = _FakePwRequest(f"https://{PUBLIC_V4}/final", redirected_from=unsafe_hop)
    assert hss._has_unsafe_redirect(_FakePwResponse(chained))
    deep = _FakePwRequest(
        f"https://{PUBLIC_V4}/final",
        redirected_from=_FakePwRequest(
            f"https://{PUBLIC_V4}/mid",
            redirected_from=_FakePwRequest("http://10.0.0.5/"),
        ),
    )
    assert hss._has_unsafe_redirect(_FakePwResponse(deep))


def test_has_unsafe_redirect_fails_closed_on_broken_response():
    class _Broken:
        @property
        def request(self):
            raise RuntimeError("no request")

    assert hss._has_unsafe_redirect(_Broken())
