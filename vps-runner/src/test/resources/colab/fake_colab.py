"""Stands in for Google's `colab` program: its words, its exit codes, and one machine per session, which is this computer."""
import json, os, shutil, subprocess, sys, time

HOME, args = sys.argv[1], sys.argv[2:]
RATES = {"NONE": 0.08, "T4": 1.2, "L4": 1.9, "H100": 18.0}


def load(name, default):
    try:
        with open(os.path.join(HOME, name)) as f:
            return json.load(f)
    except OSError:
        return default


def save(name, value):
    """In one step, because the test and other calls read it at any time."""
    draft = os.path.join(HOME, "%s.%d" % (name, os.getpid()))
    with open(draft, "w") as f:
        json.dump(value, f)
    os.replace(draft, os.path.join(HOME, name))


def option(*names):
    return next((args[i + 1] for i, a in enumerate(args) if a in names), None)


def fail(text):
    print("[colab] " + text, file=sys.stderr)
    sys.exit(1)


with open(os.path.join(HOME, "calls.txt"), "a") as log:
    log.write(" ".join(a for a in args if "/" not in a) + "\n")
control = load("control.json", {})
if control.get("signedOut", True):
    print("\nTo authorize colab-cli, visit this URL in any browser:\n", file=sys.stderr)
    print("  https://accounts.google.com/o/oauth2/auth?client_id=1&scope=openid+cloud-platform+drive.file&state=s\n", file=sys.stderr, flush=True)
    code = sys.stdin.readline().strip()
    if code != "4/good":
        fail("Warning: failed to fetch compute-unit info: " + ("(invalid_grant) Malformed auth code." if code else "EOF when reading a line"))
    save("control.json", dict(control, signedOut=False))

machines = load("machines.json", {})
name = option("-s")
if args[0] == "usage":
    print("Current balance: %.2f compute units" % control.get("balance", 200))
    print("Usage rate: %.2f/hr" % (0.5 + sum(RATES[m] for m in machines.values())))
    print("Active assignments: %d" % len(machines))
elif args[0] == "whoami":
    print("Email: someone@example.com")
elif args[0] == "new":
    print("[colab] Creating session '%s'..." % name)
    kind = option("--gpu", "--tpu") or "NONE"
    if kind not in RATES:
        fail("Backend rejected accelerator '%s'. Try a different one." % kind)
    save("machines.json", dict(machines, **{name: kind}))
    shutil.rmtree(os.path.join(HOME, "content/tessera"), ignore_errors=True)
    print("[colab] Session READY.")
elif args[0] == "sessions":
    for n, kind in machines.items():
        print("[%s] m-1 | Hardware: %s | Shape: Standard | Variant: GPU" % (n, kind))
elif name not in machines:
    fail("Session '%s' not found." % name)
elif args[0] == "exec":
    # A connection that comes too late, or one that is lost on the way back. The real program then says so and never ends.
    isLate = int(os.environ["REQUEST_TIMEOUT"]) < control.get("connectSec", 0)
    lost = control.get("lostAnswers", 0)
    if lost:
        save("control.json", dict(control, lostAnswers=lost - 1))
        subprocess.run([sys.executable, option("-f")], stdout=subprocess.DEVNULL)
    if isLate or lost:
        print("Traceback (most recent call last):\n  File \"runtime.py\", line 305, in next_message\nRuntimeError: Connection was lost.", file=sys.stderr, flush=True)
        time.sleep(120)
    sys.exit(subprocess.run([sys.executable, option("-f")]).returncode)
elif args[0] == "upload":
    shutil.copyfile(args[-2], "/" + args[-1])
elif args[0] == "download":
    shutil.copyfile("/" + args[-2], args[-1])
elif args[0] == "stop":
    del machines[name]
    save("machines.json", machines)
    print("[colab] Session terminated.")
