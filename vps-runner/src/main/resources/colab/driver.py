# Runs on the machine, in the notebook kernel. ASK is set in front of this text. What a command does is kept in files, so
# it goes on when the connection or the kernel is lost, and the next call finds it again. The same call may come twice,
# when its answer got lost. The second one starts nothing.
import base64, glob, json, os, shutil, signal, subprocess, tarfile, time


def _tessera(ask):
    base = ask["base"]
    work = os.path.join(base, "work")
    runs = os.path.join(base, "runs")
    os.makedirs(work, exist_ok=True)
    os.makedirs(runs, exist_ok=True)

    def of(number, name):
        return os.path.join(runs, "%d.%s" % (number, name))

    def text(path):
        try:
            with open(path, encoding="utf-8", errors="replace") as f:
                return f.read()
        except OSError:
            return ""

    if ask.get("unpack") and os.path.exists(ask["unpack"]):
        with tarfile.open(ask["unpack"]) as tar:
            tar.extractall(work, filter="data")
        os.remove(ask["unpack"])
    for path in ask.get("remove", []):
        target = os.path.normpath(os.path.join(work, path))
        if target.startswith(work + os.sep) and os.path.isfile(target):
            os.remove(target)

    number = ask["run"]
    if ask.get("command") and not os.path.exists(of(number, "sh")):
        with open(of(number, "sh"), "w") as f:
            f.write(ask["command"] + "\n")
        env = dict(os.environ, PYTHONUNBUFFERED="1", DEBIAN_FRONTEND="noninteractive", TERM="dumb")
        # Set by the notebook for its own pictures; a script of its own has no such window.
        env.pop("MPLBACKEND", None)
        with open(of(number, "log"), "wb") as log:
            process = subprocess.Popen(
                ["bash", "-c", 'bash "$1"; echo $? > "$2.part"; mv "$2.part" "$2"', "run", of(number, "sh"), of(number, "exit")],
                cwd=work, env=env, stdin=subprocess.DEVNULL, stdout=log, stderr=subprocess.STDOUT, start_new_session=True,
            )
        with open(of(number, "pid"), "w") as f:
            f.write(str(process.pid))
    if ask.get("stop"):
        try:
            os.killpg(int(text(of(number, "pid"))), signal.SIGKILL)
        except (OSError, ValueError):
            pass

    known = os.path.exists(of(number, "sh"))
    until = time.monotonic() + (ask.get("wait", 0) if known else 0)
    pause = 0.05
    while not os.path.exists(of(number, "exit")) and time.monotonic() < until:
        time.sleep(pause)
        pause = min(pause * 1.5, 1.0)

    done = os.path.exists(of(number, "exit"))
    log = of(number, "log")
    size = os.path.getsize(log) if os.path.exists(log) else 0
    head, tail = b"", b""
    if size:
        with open(log, "rb") as f:
            head = f.read(ask["head"])
            f.seek(max(len(head), size - ask["tail"]))
            tail = f.read()
    answer = {
        "unknown": not known,
        "done": done,
        "took": (os.path.getmtime(of(number, "exit")) if done else time.time()) - os.path.getmtime(of(number, "sh")) if known else 0,
        "exit": int(text(of(number, "exit")).strip() or 1) if done else None,
        "size": size,
        "head": base64.b64encode(head).decode(),
        "tail": base64.b64encode(tail).decode(),
    }

    if done and ask.get("fetch"):
        found, missing = [], []
        for pattern in ask["fetch"]:
            hits = [p for p in glob.glob(os.path.join(work, pattern), recursive=True) if (os.path.realpath(p) + os.sep).startswith(os.path.realpath(work) + os.sep)]
            if not hits:
                missing.append(pattern)
            for hit in hits:
                if os.path.isdir(hit):
                    found += [os.path.join(d, n) for d, _, names in os.walk(hit) for n in names]
                else:
                    found.append(hit)
        found = sorted({os.path.relpath(p, work) for p in found if os.path.isfile(p)})
        total = sum(os.path.getsize(os.path.join(work, p)) for p in found)
        answer.update(files=len(found), bytes=total, missing=missing)
        if found and total <= ask["most"]:
            pack = os.path.join(base, "results.tgz")
            with tarfile.open(pack, "w:gz", compresslevel=1, format=tarfile.GNU_FORMAT, dereference=True) as tar:
                for p in found:
                    tar.add(os.path.join(work, p), arcname=p, recursive=False)
            answer["pack"] = pack
    answer["free"] = shutil.disk_usage(base).free
    print("\n" + ask["mark"] + base64.b64encode(json.dumps(answer).encode()).decode() + ask["mark"], flush=True)


_tessera(ASK)
