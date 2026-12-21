#!/usr/bin/env python3
"""
Runs coding agents on the same mined tasks and records what they really did.

Every agent gets the same start state (the task's base commit, exported with NO later history, so the fix cannot be
read from git), the same prompt and the same time limit. After the agent stops, the hidden tests from the fix commit
are copied in (overwriting any test the agent touched) and the verify command decides pass/fail.

Agents (bench/agents.json can add more; a command template gets {workdir} and {prompt_file}):
  claude-code  `claude -p` headless, cost from its JSON output         needs ANTHROPIC_API_KEY
  codex        `codex exec --full-auto`, tokens from its JSON events   needs OPENAI_API_KEY
  tessera      the Tessera VPS runner in evaluation mode (no push, no PR); cost from its telemetry
               needs TESSERA_VPS_URL, TESSERA_VPS_TOKEN, TESSERA_MODEL_BINDINGS (JSON array, same shape as the app sends),
               and GITHUB_TOKEN with read access to the task repo. The runner clones the repo itself, so its worktree
               still has the full history: see bench/README.md for that difference.

Usage: bench/run.py --agents claude-code,codex,tessera [--tasks bench/tasks] [--limit 10] [--timeout 2700] --out results.jsonl
Tasks mined from another repository (for example Rust tasks, see mine_tasks.py) run with --repo pointing at a clone of
that repository and --tasks at their directory.
"""
import argparse, glob, json, os, queue, re, shlex, shutil, subprocess, sys, tempfile, threading, time, urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from mine_tasks import strip_assert_hints  # noqa: E402

# Longest silence tolerated on the event stream before it is treated as dead. The wall-clock limit applies regardless.
SSE_SOCKET_TIMEOUT = 30

PROMPT_TEMPLATE = """You are working in a {stack} repository checked out in the current directory.

Task:
{task}

Rules:
- Make the change in the source code so the project builds and the behaviour described above is implemented.
- Do not delete or weaken existing tests. Hidden tests will be run after you finish.
- Do not ask questions; finish the task on your own. Stop when you are done.
{hidden_note}"""

DEFAULT_AGENTS = {
    "claude-code": {
        "cmd": "claude -p \"$(cat {prompt_file})\" --output-format json --dangerously-skip-permissions --max-turns 100"
               + " ${BENCH_CLAUDE_MODEL:+--model $BENCH_CLAUDE_MODEL}",
        "parse": "claude_json",
    },
    "codex": {
        # --full-auto was removed from codex exec; the runner is a throwaway VM, like claude's skip-permissions.
        "cmd": "codex exec --dangerously-bypass-approvals-and-sandbox --skip-git-repo-check --json ${BENCH_CODEX_MODEL:+-m $BENCH_CODEX_MODEL} \"$(cat {prompt_file})\"",
        "parse": "codex_jsonl",
        "price_env": "BENCH_CODEX_PRICE",
    },
    # Google's own coding agent (the scriptable sibling of Antigravity), on the Gemini API key.
    "gemini-cli": {
        "cmd": "gemini -p \"$(cat {prompt_file})\" --yolo --skip-trust -o json ${BENCH_GEMINI_MODEL:+-m $BENCH_GEMINI_MODEL}",
        "parse": "gemini_json",
        "price_env": "BENCH_GEMINI_PRICE",
    },
    # Antigravity's CLI on the subscription that Gemini uses on the VPS ($0 per run). It needs $HOME for its state.
    "agy": {
        "cmd": "HOME=${HOME:-/root} agy -p \"$(cat {prompt_file})\" --dangerously-skip-permissions --mode accept-edits"
               + " --add-dir {workdir} --output-format json --print-timeout 0s ${BENCH_AGY_MODEL:+--model $BENCH_AGY_MODEL}",
        "parse": "agy_json",
        "price_env": "BENCH_AGY_PRICE",
    },
    # Kiro CLI (Kiro Pro subscription, billed in credits). Model via BENCH_KIRO_MODEL; the run is the
    # reference ("target") line the Tessera runs are compared against.
    "kiro": {
        "cmd": "HOME=${HOME:-/root} kiro-cli chat --no-interactive --trust-all-tools --workspace-trust untrusted"
               + " --output-format stream-json --model ${BENCH_KIRO_MODEL:-claude-sonnet-5.5} \"$(cat {prompt_file})\"",
        "parse": "kiro_stream_json",
        "model_env": "BENCH_KIRO_MODEL",
        "default_model": "claude-sonnet-5.5",
    },
    "tessera": {"kind": "tessera_vps"},
    # A/B variant: same harness with the SpinBreaker allowed to hand off / stop instead of only logging.
    "tessera-spin": {"kind": "tessera_vps", "spec": {"spinBreakerEnforce": True}},
    # On/off A/B for the expensive layers: each differs from "tessera" in exactly one switch.
    "tessera-nocritic": {"kind": "tessera_vps", "spec": {"enableCriticReview": False}},
    "tessera-noarchitect": {"kind": "tessera_vps", "spec": {"_dropRoles": ["architect"]}},
    "tessera-swarm": {"kind": "tessera_vps", "spec": {"parallelSwarmEnabled": True}},
    "tessera-mutation": {"kind": "tessera_vps", "spec": {"mutationGateEnabled": True}},
    # Sanity agents for the harness itself: noop must solve nothing, oracle (the real fix) must solve everything.
    "noop": {"cmd": "true"},
    "oracle": {"cmd": "git -C {repo} diff --binary {base_sha} {fix_sha} -- . ':(exclude)*/src/test/*' ':(exclude)docs/*' {exclude_hidden} | git apply --whitespace=nowarn"},
}


STACKS = {'kotlin': 'Kotlin/Gradle', 'rust': 'Rust/Cargo'}


def hidden_note(task):
    # A test the agent writes at a hidden test's path is overwritten before grading, so a green run on it is a false
    # green: the agent guessed the expected values and checked them against its own guess. Say so up front, for every
    # agent alike, so each one tests under its own file name and reads the test names as the spec.
    files = task.get('hidden_test_files') or []
    if isinstance(files, str):
        files = [files]
    if not files:
        return ''
    return ("- These test files are replaced by the hidden tests before grading, so anything you write there is "
            "discarded: " + ', '.join(files) + ". Put your own tests in other files, and read the hidden test names "
            "above as the expected behaviour (exact category names, messages and return values).\n")


def prompt_for(task):
    return PROMPT_TEMPLATE.format(stack=STACKS.get(task.get('lang', 'kotlin'), 'software'), task=task['prompt'],
                                  hidden_note=hidden_note(task))


def sh(cmd, cwd=None, timeout=None, env=None):
    return subprocess.run(cmd, cwd=cwd, shell=isinstance(cmd, str), capture_output=True, text=True, timeout=timeout, env=env)


def prepare_workspace(repo, task, root):
    """Base commit as a fresh one-commit repository: no future history to read the answer from."""
    d = tempfile.mkdtemp(prefix=task['id'] + '-', dir=root)
    p = subprocess.Popen(['git', 'archive', task['base_sha']], cwd=repo, stdout=subprocess.PIPE)
    subprocess.run(['tar', '-x', '-C', d], stdin=p.stdout, check=True)
    p.wait()
    for c in (['git', 'init', '-q'], ['git', 'add', '-A'],
              ['git', '-c', 'user.name=bench', '-c', 'user.email=bench@localhost', 'commit', '-qm', 'base']):
        subprocess.run(c, cwd=d, check=True, capture_output=True)
    return d


def apply_hidden_tests(repo, task, d):
    for f in task['hidden_test_files']:
        blob = sh(['git', 'show', f"{task['fix_sha']}:{f}"], cwd=repo)
        if blob.returncode == 0:
            os.makedirs(os.path.dirname(os.path.join(d, f)), exist_ok=True)
            with open(os.path.join(d, f), 'w') as out:
                out.write(blob.stdout)


def parse_claude_json(stdout):
    try:
        o = json.loads(stdout.strip().splitlines()[-1])
        u = o.get('usage') or {}
        return dict(cost_usd=o.get('total_cost_usd'), turns=o.get('num_turns'),
                    input_tokens=(u.get('input_tokens') or 0) + (u.get('cache_read_input_tokens') or 0) + (u.get('cache_creation_input_tokens') or 0),
                    output_tokens=u.get('output_tokens'), cached_tokens=u.get('cache_read_input_tokens'))
    except Exception:
        return {}


def parse_codex_jsonl(stdout):
    """Token totals for a codex run (P2-9).

    `usage` on a turn event is that turn's own count, so those are summed. `total_token_usage` is a running total,
    so only its largest value counts. When a stream carries both, the larger of the two totals wins.
    """
    turn = dict(input_tokens=0, output_tokens=0, cached_input_tokens=0)
    running = dict(input_tokens=0, output_tokens=0, cached_input_tokens=0)
    for line in stdout.splitlines():
        try:
            o = json.loads(line)
        except Exception:
            continue
        if not isinstance(o, dict):
            continue
        per_turn = o.get('usage')
        if isinstance(per_turn, dict):
            for k in turn:
                turn[k] += per_turn.get(k, 0) or 0
        cumulative = ((o.get('msg') or {}).get('info') or {}).get('total_token_usage')
        if isinstance(cumulative, dict):
            for k in running:
                running[k] = max(running[k], cumulative.get(k, 0) or 0)
    inp = max(turn['input_tokens'], running['input_tokens'])
    out = max(turn['output_tokens'], running['output_tokens'])
    cached = max(turn['cached_input_tokens'], running['cached_input_tokens'])
    return dict(input_tokens=inp or None, output_tokens=out or None, cached_tokens=cached or None)


def parse_gemini_json(stdout):
    """`gemini -o json`: {"response", "stats": {"models": {name: {"tokens": {prompt, candidates, cached}}}}}."""
    try:
        o = json.loads(stdout[stdout.rindex('\n{') + 1:] if '\n{' in stdout else stdout[stdout.index('{'):])
    except Exception:
        return {}
    inp = out = cached = 0
    for m in ((o.get('stats') or {}).get('models') or {}).values():
        t = m.get('tokens') or {}
        inp += t.get('prompt', 0) or 0
        out += (t.get('candidates', 0) or 0) + (t.get('thoughts', 0) or 0)
        cached += t.get('cached', 0) or 0
    return dict(input_tokens=inp or None, output_tokens=out or None, cached_tokens=cached or None)


def parse_agy_json(stdout):
    """`agy -p --output-format json`: {"status", "num_turns", "usage": {input_tokens, output_tokens, thinking_tokens,
    cache_read_tokens}}; the last JSON line wins."""
    o = None
    for line in reversed(stdout.strip().splitlines()):
        try:
            o = json.loads(line)
            break
        except Exception:
            continue
    if not isinstance(o, dict):
        return {}
    u = o.get('usage') or {}
    out = (u.get('output_tokens') or 0) + (u.get('thinking_tokens') or 0)
    return dict(input_tokens=u.get('input_tokens'), output_tokens=out or None, cached_tokens=u.get('cache_read_tokens'),
                turns=o.get('num_turns'), agent_status=o.get('status'))


def parse_kiro_stream_json(stdout):
    """`kiro-cli chat --output-format stream-json`: one ACP event per line. The event shapes are not documented, so
    this reads leniently: the last values seen for token counts, credits and turn counts anywhere in an event."""
    keys = {'inputTokens': 'input_tokens', 'input_tokens': 'input_tokens', 'outputTokens': 'output_tokens',
            'output_tokens': 'output_tokens', 'cacheReadTokens': 'cached_tokens', 'cache_read_tokens': 'cached_tokens',
            'credits': 'credits', 'creditsUsed': 'credits', 'credits_used': 'credits', 'turns': 'turns',
            'numTurns': 'turns', 'num_turns': 'turns'}
    found, events = {}, 0

    def walk(o):
        if isinstance(o, dict):
            for k, v in o.items():
                if k in keys and isinstance(v, (int, float)) and not isinstance(v, bool):
                    found[keys[k]] = v
                else:
                    walk(v)
        elif isinstance(o, list):
            for v in o:
                walk(v)

    for line in stdout.splitlines():
        line = line.strip()
        if not line.startswith('{'):
            continue
        try:
            walk(json.loads(line))
            events += 1
        except Exception:
            continue
    found['agent_status'] = f'events={events}'
    return found


def price_from_tokens(meta, env_name, force=False):
    """Price from "input,output,cached" USD per 1M tokens in env_name: for agents that report tokens but no USD,
    or (force) to put every agent on the same price list when one model runs under several harnesses."""
    raw = os.environ.get(env_name or '', '').strip()
    if not raw or (meta.get('cost_usd') is not None and not force) or not meta.get('input_tokens'):
        return
    try:
        p_in, p_out, p_cached = (float(x) for x in raw.split(','))
    except ValueError:
        return
    cached = meta.get('cached_tokens') or 0
    fresh = max(0, meta['input_tokens'] - cached)
    meta['cost_usd'] = round((fresh * p_in + cached * p_cached + (meta.get('output_tokens') or 0) * p_out) / 1e6, 6)


PARSERS = {'claude_json': parse_claude_json, 'codex_jsonl': parse_codex_jsonl, 'gemini_json': parse_gemini_json, 'agy_json': parse_agy_json,
           'kiro_stream_json': parse_kiro_stream_json}


def run_cli_agent(spec, task, d, timeout, repo='.'):
    pf = os.path.join(d, '.bench_prompt.txt')
    with open(pf, 'w') as f:
        f.write(prompt_for(task))
    cmd = (spec['cmd'].replace('{prompt_file}', shlex.quote(pf)).replace('{workdir}', shlex.quote(d))
           .replace('{repo}', shlex.quote(repo)).replace('{base_sha}', task['base_sha']).replace('{fix_sha}', task['fix_sha'])
           .replace('{exclude_hidden}', ' '.join(shlex.quote(f':(exclude){f}') for f in task['hidden_test_files'])))
    t0 = time.time()
    try:
        r = subprocess.run(['bash', '-lc', cmd], cwd=d, capture_output=True, text=True, timeout=timeout, stdin=subprocess.DEVNULL)
        rc, stdout, stderr = r.returncode, r.stdout, r.stderr
    except subprocess.TimeoutExpired as e:
        rc, stdout, stderr = 'timeout', (e.stdout or b'').decode(errors='ignore') if isinstance(e.stdout, bytes) else (e.stdout or ''), ''
    os.remove(pf) if os.path.exists(pf) else None
    meta = PARSERS.get(spec.get('parse'), lambda _: {})(stdout)
    price_from_tokens(meta, spec.get('price_env'))
    if spec.get('model_env'):
        meta['model'] = os.environ.get(spec['model_env']) or spec.get('default_model')
    seconds = round(time.time() - t0, 1)
    meta.update(agent_exit=rc, seconds=seconds, agent_seconds=seconds, log_tail=(stdout + stderr)[-1500:])
    return meta


def _event_secs(data):
    """Epoch seconds of an event: the runner's own ms timestamp when the frame carries one, else local receive time."""
    ts = data.get('ts') if isinstance(data, dict) else None
    if isinstance(ts, (int, float)) and ts > 0:
        return ts / 1000.0
    return time.time()


def cancel_remote_job(url, token, jid):
    """Asks the runner to stop a job (POST /v2/jobs/{id}/control with action=cancel). Best effort: False on error."""
    req = urllib.request.Request(f"{url}/v2/jobs/{jid}/control", data=json.dumps({'action': 'cancel'}).encode(),
                                 headers={'Authorization': f'Bearer {token}', 'Content-Type': 'application/json'}, method='POST')
    try:
        urllib.request.urlopen(req, timeout=30).read()
        return True
    except Exception:
        return False


def _pump_lines(resp, out):
    """Copies the event stream into a queue, then None when it ends (or a read fails)."""
    try:
        for raw in resp:
            out.put(raw)
    except Exception:
        pass
    out.put(None)


def run_tessera(task, timeout, extra=None, repo='.'):
    url = os.environ['TESSERA_VPS_URL'].rstrip('/')
    token = os.environ['TESSERA_VPS_TOKEN']
    # The runner cuts the worktree's git history in evaluation mode (the answer is a later commit), so the hidden
    # tests travel with the job and are written right before the verify command.
    verify = task['verify']
    eval_files = {f: subprocess.run(['git', 'show', f"{task['fix_sha']}:{f}"], cwd=repo, capture_output=True, text=True,
                                    check=True).stdout
                  for f in task['hidden_test_files']}
    body = dict(repo=task['repo'], baseBranch='main', prompt=prompt_for(task),
                modelBindings=json.loads(os.environ.get('TESSERA_MODEL_BINDINGS', '[]')),
                redLines=dict(allowAutoMerge=False, blockMain=True),
                newBranch=f"bench/{task['id']}-{int(time.time()) % 100000}", autoRebase=False, waitForCi=False,
                enableCriticReview=True, maxBudgetUsd=float(os.environ.get('TESSERA_MAX_BUDGET_USD', '3')),
                evalOnly=True, evalBaseSha=task['base_sha'], evalVerifyCommand=verify, evalFiles=eval_files)
    extra = dict(extra or {})
    drop = set(extra.pop('_dropRoles', []))
    if drop:
        body['modelBindings'] = [b for b in body['modelBindings'] if b.get('role') not in drop]
    body.update(extra)
    if os.environ.get('GITHUB_TOKEN'):
        body['githubToken'] = os.environ['GITHUB_TOKEN']
    hdr = {'Authorization': f'Bearer {token}', 'Content-Type': 'application/json', 'Accept': 'application/json'}
    t0 = time.time()
    deadline = t0 + timeout
    req = urllib.request.Request(url + '/v2/jobs', data=json.dumps(body).encode(), headers=hdr, method='POST')
    job = json.loads(urllib.request.urlopen(req, timeout=60).read())
    jid = job.get('jobId') or job.get('job_id') or job.get('id')
    passed, tele, steps, last, failed_tests = None, {}, 0, '', []
    call_tokens = {'input': 0, 'cached': 0, 'calls': 0}
    start_s = end_s = None  # first worker/turn event, and eval_result: the agent's own time, without the verify
    req = urllib.request.Request(f"{url}/v2/jobs/{jid}/events", headers={'Authorization': f'Bearer {token}', 'Accept': 'text/event-stream'})
    # A reader thread does the blocking reads; this loop waits on its queue with the wall-clock limit. A socket read
    # timeout is not resumable (the stream is dead after one), so it ends the stream instead of being retried.
    lines = queue.Queue()
    resp = urllib.request.urlopen(req, timeout=SSE_SOCKET_TIMEOUT)
    threading.Thread(target=_pump_lines, args=(resp, lines), daemon=True).start()
    ev, finished = None, False
    while True:
        left = deadline - time.time()
        try:
            raw = lines.get(timeout=left) if left > 0 else lines.get_nowait()
        except queue.Empty:
            last = 'timeout'
            break
        if raw is None:
            last = 'stream_ended'
            break
        line = raw.decode(errors='ignore').rstrip('\n')
        if line.startswith('event:'):
            ev = line[6:].strip().lower()
        elif line.startswith('data:'):
            try:
                data = json.loads(line[5:].strip())
            except Exception:
                data = {}
            now = _event_secs(data)
            if start_s is None and ev and ('worker' in ev or 'turn' in ev):
                start_s = now
            if ev == 'eval_result':
                passed = bool(data.get('passed'))
                failed_tests = data.get('failedTests') or []
                end_s = now
            if ev in ('telemetry', 'usage') or 'estimatedUsd' in data:
                tele.update({k: data[k] for k in ('estimatedUsd', 'inputTokens', 'outputTokens', 'cachedTokens') if k in data})
            if ev == 'cache':
                # Per-call prompt sizes. A job stopped at the wall-clock limit sends no final telemetry, so these
                # are the only token counts it leaves; without them the run read as "$0, no model".
                call_tokens['input'] += int(data.get('inputTokens') or 0)
                call_tokens['cached'] += int(data.get('cachedTokens') or 0)
                call_tokens['calls'] += 1
            if ev and ('step' in ev or 'turn' in ev or ev == 'tool'):
                steps += 1
            last = ev or last
            if ev in ('completed', 'done', 'failed', 'error', 'cancelled', 'canceled', 'hard_stop', 'watchdog_stagnation', 'stalled') or data.get('terminal'):
                finished = True
                break
    if not finished:
        # Stopped watching before the job ended (wall-clock limit or a dead stream): stop it on the runner too.
        cancel_remote_job(url, token, jid)
    agent_seconds = round(end_s - start_s, 1) if start_s is not None and end_s is not None else None
    partial = 'inputTokens' not in tele and call_tokens['calls'] > 0
    if partial:
        # No final telemetry: report the prompt tokens the job's calls sent. Output tokens are unknown, so a cost
        # priced from these (price_from_tokens) is a lower bound, marked cost_partial.
        tele['inputTokens'] = call_tokens['input']
        tele['cachedTokens'] = call_tokens['cached']
    return dict(passed_remote=passed, cost_usd=tele.get('estimatedUsd'), input_tokens=tele.get('inputTokens'),
                output_tokens=tele.get('outputTokens'), cached_tokens=tele.get('cachedTokens'), turns=steps,
                llm_calls=call_tokens['calls'], cost_partial=partial,
                agent_exit=last, seconds=round(time.time() - t0, 1), agent_seconds=agent_seconds, job_id=jid,
                failed_tests=failed_tests)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--repo', default='.')
    ap.add_argument('--tasks', default='bench/tasks')
    ap.add_argument('--agents', default='claude-code,codex,tessera')
    ap.add_argument('--limit', type=int, default=0)
    ap.add_argument('--timeout', type=int, default=2700)
    ap.add_argument('--out', default='bench/results.jsonl')
    ap.add_argument('--keep', action='store_true', help='keep workspaces for inspection')
    ap.add_argument('--no-assert-hints', action='store_true',
                    help='drop the exact hidden-test assert lines from the prompts (names and interface stay)')
    ap.add_argument('--set', dest='set_file', default='',
                    help='run only the task ids listed in FILE (one per line, # starts a comment), in that order')
    ap.add_argument('--repeat', type=int, default=1,
                    help='run each task N times; each result line carries run_index (1..N)')
    a = ap.parse_args()
    if a.repeat < 1:
        sys.exit('--repeat must be at least 1')
    repo = os.path.abspath(a.repo)
    agents = dict(DEFAULT_AGENTS)
    extra = os.path.join(os.path.dirname(__file__), 'agents.json')
    if os.path.exists(extra):
        agents.update(json.load(open(extra)))
    tasks = [json.load(open(f)) for f in sorted(glob.glob(os.path.join(a.tasks, '*.json')))]
    if a.set_file:
        by_id = {t['id']: t for t in tasks}
        ids = read_set(a.set_file)
        missing = [i for i in ids if i not in by_id]
        if missing:
            sys.exit(f"--set {a.set_file}: not in {a.tasks}: {', '.join(missing)}")
        tasks = [by_id[i] for i in ids]
    if a.limit:
        tasks = tasks[:a.limit]
    if a.no_assert_hints:
        for t in tasks:
            t['prompt'] = strip_assert_hints(t['prompt'])
    done = set()
    if os.path.exists(a.out):
        for l in open(a.out):
            try:
                o = json.loads(l); done.add((o['agent'], o['task'], o.get('run_index', 1)))
            except Exception:
                pass
    root = tempfile.mkdtemp(prefix='bench-')
    runs = [(t, k) for t in tasks for k in range(1, a.repeat + 1)]
    for name in [x.strip() for x in a.agents.split(',') if x.strip()]:
        spec = agents[name]
        for t, k in runs:
            if (name, t['id'], k) in done:
                continue
            label = f"[{name}] {t['id']}" + (f" run {k}/{a.repeat}" if a.repeat > 1 else '')
            print(f"{label} ...", flush=True)
            rec = dict(agent=name, task=t['id'], difficulty=t.get('difficulty'), at=int(time.time()), run_index=k)
            try:
                if spec.get('kind') == 'tessera_vps':
                    meta = run_tessera(t, a.timeout, spec.get('spec'), repo)
                    # Same price list as the rival on the same model, instead of the runner's own estimate.
                    price_from_tokens(meta, 'BENCH_TESSERA_PRICE', force=True)
                    rec.update(meta, passed=bool(meta.get('passed_remote')))
                else:
                    d = prepare_workspace(repo, t, root)
                    meta = run_cli_agent(spec, t, d, a.timeout, repo)
                    changed = sh(['git', 'status', '--porcelain'], cwd=d).stdout.count('\n')
                    apply_hidden_tests(repo, t, d)
                    v = sh(t['verify'], cwd=d, timeout=1800)
                    rec.update(meta, passed=v.returncode == 0, changed_files=changed, verify_tail=(v.stdout + v.stderr)[-800:])
                    if not a.keep:
                        shutil.rmtree(d, ignore_errors=True)
            except Exception as e:
                rec.update(passed=False, error=f"{type(e).__name__}: {e}"[:500])
            with open(a.out, 'a') as f:
                f.write(json.dumps(rec, ensure_ascii=False) + '\n')
            print(f"{label} passed={rec.get('passed')} cost={rec.get('cost_usd')} s={rec.get('seconds')}", flush=True)
    shutil.rmtree(root, ignore_errors=True)


def read_set(path):
    """Task ids in a --set file: one per line, blank lines and # comments ignored, duplicates dropped."""
    ids = []
    with open(path) as f:
        for line in f:
            tid = line.split('#', 1)[0].strip()
            if tid and tid not in ids:
                ids.append(tid)
    return ids


if __name__ == '__main__':
    main()
