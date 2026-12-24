"""Opens a page in a browser, does what it is told there, and writes what there was to see.

Called with one argument, a JSON file:
  target, width, wait_ms, steps, outside    what to open and do, and whether it may load what is not on this machine
  shot, report, bodies                      where the picture, the report and the JSON that the page loaded go
"""

import ipaddress
import json
import os
import re
import socket
import sys
import threading
from urllib.parse import urlparse

MAX_TEXT = 40_000
MAX_CALLS = 40
MAX_BODY = 3_000_000
MAX_SHAPE = 420
MAX_PATHS = 4_000
STEP_MS = 10_000

# Seconds for a look, and for each step in it. A page that takes longer than that keeps the browser waiting for ever.
LIMIT = 75
STEP_LIMIT = 17


def main(job, report):
    from playwright.sync_api import sync_playwright

    known = {}
    target = job["target"]
    target_is_here = target.startswith("file:") or is_loopback(urlparse(target).hostname)

    def may_load(url):
        parsed = urlparse(url)
        if parsed.scheme == "file":
            return target.startswith("file:")
        host = parsed.hostname
        if is_loopback(host):
            # A page from the internet has no business with the servers of this machine.
            return target_is_here
        if not job["outside"]:
            return False
        if host not in known:
            known[host] = is_public(host)
        return known[host]

    report.update({"url": target, "consoleErrors": [], "pageErrors": [], "httpFailures": [], "blocked": [], "calls": [], "done": [], "stepError": ""})
    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True, executable_path=os.environ.get("TESSERA_CHROMIUM") or None)
        try:
            width = job["width"]
            page = browser.new_page(viewport={"width": width, "height": 844 if width < 600 else 720})
            page.set_default_timeout(STEP_MS)
            page.on("console", lambda m: report["consoleErrors"].append(m.text[:300]) if m.type == "error" else None)
            page.on("pageerror", lambda e: report["pageErrors"].append(str(e)[:300]))
            answers = []
            complete = set()

            def on_response(response):
                if response.status >= 400:
                    report["httpFailures"].append({"url": response.url[:300], "status": response.status})
                if not target_is_here and is_data(response):
                    answers.append(response)

            def on_route(route):
                if may_load(route.request.url):
                    route.continue_()
                else:
                    if len(report["blocked"]) < 20:
                        report["blocked"].append(route.request.url[:200])
                    route.abort()

            page.on("response", on_response)
            # Older versions of Playwright take only a function written in Python here, not `complete.add`.
            page.on("requestfinished", lambda r: complete.add(r))
            page.route("**/*", on_route)
            page.goto(target, wait_until="load" if target_is_here else "domcontentloaded", timeout=30_000)
            settle(page, job["wait_ms"], target_is_here)
            for step in job["steps"]:
                try:
                    do(page, step)
                    settle(page, 400, target_is_here)
                    report["done"].append(step)
                except Exception as e:
                    report["stepError"] = step + ": " + str(e).split("\n")[0][:300]
                    break
            report["url"] = page.url
            report["title"] = page.title()[:200]
            report["text"] = page.evaluate("() => document.body ? document.body.innerText : ''")[:MAX_TEXT]
            report.update(page.evaluate(OVERFLOW))
            page.screenshot(path=job["shot"], full_page=False)
            keep(answers, complete, report["calls"], job["bodies"])
            if not target_is_here:
                report["inside"] = inside(page, job["bodies"])
        finally:
            browser.close()


OVERFLOW = """() => {
  const wide = document.documentElement.scrollWidth > window.innerWidth + 1;
  const offenders = [];
  for (const el of document.body ? document.body.querySelectorAll('*') : []) {
    const r = el.getBoundingClientRect();
    if (r.right > window.innerWidth + 1 || r.left < -1) offenders.push(el.id ? '#' + el.id : el.tagName.toLowerCase());
    if (offenders.length >= 8) break;
  }
  return {overflowX: wide, offenders};
}"""


def is_loopback(host):
    return host in ("localhost", "127.0.0.1", "::1")


def is_public(host):
    try:
        return all(ipaddress.ip_address(a[4][0]).is_global for a in socket.getaddrinfo(host, None))
    except (OSError, ValueError):
        return False


def is_data(response):
    return response.request.resource_type in ("xhr", "fetch") or "json" in response.headers.get("content-type", "")


def settle(page, wait_ms, is_here):
    if not is_here:
        try:
            page.wait_for_load_state("networkidle", timeout=6_000)
        except Exception:
            pass
    page.wait_for_timeout(wait_ms)


def place(page, name):
    """The element that somebody means who names what stands on it, or who gives a CSS selector."""
    name = name.strip().strip("\"'")
    if re.match(r"[#.\[]|[a-z]+[#.\[>:]", name):
        return page.locator(name).first
    ways = [
        page.get_by_role("button", name=name),
        page.get_by_role("link", name=name),
        page.get_by_label(name),
        page.get_by_placeholder(name),
        page.get_by_role("tab", name=name),
        page.get_by_text(name),
    ]
    return next((w.first for w in ways if w.count() > 0), page.locator(name).first if re.fullmatch(r"[a-z][a-z0-9-]*", name) else ways[-1].first)


def do(page, step):
    verb, _, rest = step.strip().partition(" ")
    verb = verb.lower()
    if verb == "click":
        place(page, rest).click()
    elif verb == "type":
        name, sign, text = rest.partition("=") if not rest.startswith("[") else rest.partition("]=")
        if not sign:
            raise ValueError("write it as: type <field> = <text>")
        place(page, name + ("]" if sign == "]=" else "")).fill(text.strip())
    elif verb == "select":
        name, _, text = rest.partition("=")
        place(page, name).select_option(label=text.strip())
    elif verb == "hover":
        place(page, rest).hover()
    elif verb == "press":
        page.keyboard.press(rest.strip() or "Enter")
    elif verb == "scroll":
        page.mouse.wheel(0, int(rest or 1) * 700)
    elif verb == "wait":
        page.wait_for_timeout(min(int(rest or 1000), STEP_MS))
    elif verb == "back":
        page.go_back()
    else:
        raise ValueError("unknown step; use click, type, select, hover, press, scroll, wait or back")


def keep(answers, complete, calls, folder):
    # Pages also report to counters and advertisers. What carries data comes first, so it is not lost among them.
    for response in sorted(answers, key=lambda a: "json" not in a.headers.get("content-type", ""))[:MAX_CALLS]:
        request = response.request
        call = {"method": request.method, "url": response.url[:600], "status": response.status, "type": response.headers.get("content-type", "").split(";")[0]}
        if request.post_data:
            call["sent"] = request.post_data[:600]
        if request not in complete:
            # The page keeps it open. Asking for its body would wait until the page closes it.
            call["open"] = True
            calls.append(call)
            continue
        try:
            body = response.body()
            call["bytes"] = len(body)
            if body and len(body) <= MAX_BODY:
                os.makedirs(folder, exist_ok=True)
                name = "%02d.%s" % (len(calls) + 1, "json" if "json" in call["type"] else "txt")
                with open(os.path.join(folder, name), "wb") as f:
                    f.write(body)
                call["file"] = name
                call.update(described(body, folder, name))
        except Exception:
            # Redirects and answers of a page that is gone have no body any more.
            pass
        calls.append(call)
    calls[:] = [c for c in calls if "shape" in c] + [c for c in calls if "shape" not in c]


# Many pages come with their data in them, so no request shows it.
INSIDE = """() => {
  const found = [];
  for (const el of document.querySelectorAll('script[type*="json"]')) found.push([el.id || el.type, el.textContent]);
  for (const name of ['__NUXT__', '__INITIAL_STATE__', '__PRELOADED_STATE__', '__APOLLO_STATE__', '__DATA__']) {
    try { if (window[name]) found.push([name, JSON.stringify(window[name])]); } catch (e) { /* not plain data */ }
  }
  return found.filter(([, text]) => text && text.length >= 300).slice(0, 8);
}"""


def inside(page, folder):
    parts = []
    for name, text in page.evaluate(INSIDE):
        body = text.encode()
        if len(body) > MAX_BODY:
            continue
        file = "inside-%d.json" % (len(parts) + 1)
        about = described(body, folder, file)
        if about:
            with open(os.path.join(folder, file), "wb") as f:
                f.write(body)
            parts.append({"name": name[:80], "bytes": len(body), "file": file, **about})
    return parts


def described(body, folder, name):
    """What JSON holds: a short outline, and for more than that a file with every field and an example of it."""
    try:
        data = json.loads(body)
    except ValueError:
        return {}
    about = {"shape": outline(data)[:MAX_SHAPE]}
    paths = {}
    fields(data, "", paths)
    if len(paths) > 8:
        os.makedirs(folder, exist_ok=True)
        about["paths"] = name.rsplit(".", 1)[0] + ".fields.txt"
        with open(os.path.join(folder, about["paths"]), "w") as f:
            f.writelines(f"{path} = {example}\n" for path, example in paths.items())
    return about


def outline(value, depth=0):
    if isinstance(value, dict):
        if depth >= 3 or not value:
            return "{…}" if value else "{}"
        keys = list(value)
        if has_ids(value):
            return "{%d ids: %s}" % (len(keys), outline(value[keys[0]], depth + 1))
        shown = ", ".join(k if is_plain(value[k]) else k + ": " + outline(value[k], depth + 1) for k in keys[:16])
        return "{" + shown + (", … %d more" % (len(keys) - 16) if len(keys) > 16 else "") + "}"
    if isinstance(value, list):
        return "[%d × %s]" % (len(value), outline(value[0], depth + 1)) if value else "[]"
    return "text" if isinstance(value, str) else json.dumps(value)[:20]


def fields(value, path, paths):
    if len(paths) >= MAX_PATHS:
        return
    if isinstance(value, dict) and value:
        ids = has_ids(value)
        for key, part in value.items():
            fields(part, (path + "." if path else "") + ("<id>" if ids else key), paths)
    elif isinstance(value, list) and value:
        for part in value[:50]:
            fields(part, path + "[]", paths)
    elif path not in paths or paths[path] == "null":
        paths[path] = json.dumps(value, ensure_ascii=False)[:100]


def has_ids(value):
    return len(value) > 3 and all(re.fullmatch(r"[0-9][0-9_-]*", k) for k in value)


def is_plain(value):
    return not isinstance(value, (dict, list))


def write(report, path):
    text = json.dumps(report)
    with open(path + ".part", "w") as f:
        f.write(text)
    os.replace(path + ".part", path)


def end_when_late(report, path, seconds):
    """What was seen until then is still worth having. The browser ends with this process."""

    def late():
        report["late"] = seconds
        try:
            write(report, path)
        finally:
            os._exit(0)

    timer = threading.Timer(seconds, late)
    timer.daemon = True
    timer.start()
    return timer


if __name__ == "__main__":
    with open(sys.argv[1]) as f:
        asked = json.load(f)
    found = {}
    timer = end_when_late(found, asked["report"], asked.get("limit", LIMIT + STEP_LIMIT * len(asked["steps"])))
    try:
        main(asked, found)
    except ImportError as e:
        found = {"error": "PLAYWRIGHT_ABSENT: " + str(e)[:200]}
    except Exception as e:
        found = {"error": str(e).split("\nCall log")[0][:600]}
    timer.cancel()
    write(found, asked["report"])
