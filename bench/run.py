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
"""
import argparse, glob, json, os, re, shlex, shutil, subprocess, sys, tempfile, time, urllib.request

PROMPT_TEMPLATE = """You are working in a Kotlin/Gradle repository checked out in the current directory.

Task:
{task}

Rules:
- Make the change in the source code so the project builds and the behaviour described above is implemented.
- Do not delete or weaken existing tests. Hidden tests will be run after you finish.
- Do not ask questions; finish the task on your own. Stop when you are done.
"""

DEFAULT_AGENTS = {
    "claude-code": {
        "cmd": "claude -p \"$(cat {prompt_file})\" --output-format json --dangerously-skip-permissions --max-turns 100"
               + " ${BENCH_CLAUDE_MODEL:+--model $BENCH_CLAUDE_MODEL}",
        "parse": "claude_json",
    },
    "codex": {
        "cmd": "codex exec --full-auto --skip-git-repo-check --json ${BENCH_CODEX_MODEL:+-m $BENCH_CODEX_MODEL} \"$(cat {prompt_file})\"",
        "parse": "codex_jsonl",
    },
    "tessera": {"kind": "tessera_vps"},
    # A/B variant: same harness with the SpinBreaker allowed to hand off / stop instead of only logging.
    "tessera-spin": {"kind": "tessera_vps", "spec": {"spinBreakerEnforce": True}},
    # Sanity agents for the harness itself: noop must solve nothing, oracle (the real fix) must solve everything.
    "noop": {"cmd": "true"},
    "oracle": {"cmd": "git -C {repo} diff --binary {base_sha} {fix_sha} -- . ':(exclude)*/src/test/*' ':(exclude)docs/*' | git apply --whitespace=nowarn"},
}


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
    inp = out = cached = 0
    for line in stdout.splitlines():
        try:
            o = json.loads(line)
        except Exception:
            continue
        u = o.get('usage') or (o.get('msg') or {}).get('info', {}).get('total_token_usage') or {}
        if isinstance(u, dict) and u:
            inp = max(inp, u.get('input_tokens', 0) or 0)
            out = max(out, u.get('output_tokens', 0) or 0)
            cached = max(cached, u.get('cached_input_tokens', 0) or 0)
    return dict(input_tokens=inp or None, output_tokens=out or None, cached_tokens=cached or None)


PARSERS = {'claude_json': parse_claude_json, 'codex_jsonl': parse_codex_jsonl}


def run_cli_agent(spec, task, d, timeout, repo='.'):
    pf = os.path.join(d, '.bench_prompt.txt')
    with open(pf, 'w') as f:
        f.write(PROMPT_TEMPLATE.format(task=task['prompt']))
    cmd = (spec['cmd'].replace('{prompt_file}', shlex.quote(pf)).replace('{workdir}', shlex.quote(d))
           .replace('{repo}', shlex.quote(repo)).replace('{base_sha}', task['base_sha']).replace('{fix_sha}', task['fix_sha']))
    t0 = time.time()
    try:
        r = subprocess.run(['bash', '-lc', cmd], cwd=d, capture_output=True, text=True, timeout=timeout)
        rc, stdout, stderr = r.returncode, r.stdout, r.stderr
    except subprocess.TimeoutExpired as e:
        rc, stdout, stderr = 'timeout', (e.stdout or b'').decode(errors='ignore') if isinstance(e.stdout, bytes) else (e.stdout or ''), ''
    os.remove(pf) if os.path.exists(pf) else None
    meta = PARSERS.get(spec.get('parse'), lambda _: {})(stdout)
    meta.update(agent_exit=rc, seconds=round(time.time() - t0, 1), log_tail=(stdout + stderr)[-1500:])
    return meta


def run_tessera(task, timeout, extra=None):
    url = os.environ['TESSERA_VPS_URL'].rstrip('/')
    token = os.environ['TESSERA_VPS_TOKEN']
    verify = " && ".join([f"git checkout {task['fix_sha']} -- " + " ".join(shlex.quote(f) for f in task['hidden_test_files']), task['verify']])
    body = dict(repo=task['repo'], baseBranch='main', prompt=PROMPT_TEMPLATE.format(task=task['prompt']),
                modelBindings=json.loads(os.environ.get('TESSERA_MODEL_BINDINGS', '[]')),
                redLines=dict(allowAutoMerge=False, blockMain=True),
                newBranch=f"bench/{task['id']}-{int(time.time()) % 100000}", autoRebase=False, waitForCi=False,
                enableCriticReview=True, maxBudgetUsd=float(os.environ.get('TESSERA_MAX_BUDGET_USD', '3')),
                evalOnly=True, evalBaseSha=task['base_sha'], evalVerifyCommand=verify)
    body.update(extra or {})
    if os.environ.get('GITHUB_TOKEN'):
        body['githubToken'] = os.environ['GITHUB_TOKEN']
    hdr = {'Authorization': f'Bearer {token}', 'Content-Type': 'application/json', 'Accept': 'application/json'}
    t0 = time.time()
    req = urllib.request.Request(url + '/v2/jobs', data=json.dumps(body).encode(), headers=hdr, method='POST')
    job = json.loads(urllib.request.urlopen(req, timeout=60).read())
    jid = job.get('jobId') or job.get('job_id') or job.get('id')
    passed, tele, steps, last = None, {}, 0, ''
    req = urllib.request.Request(f"{url}/v2/jobs/{jid}/events", headers={'Authorization': f'Bearer {token}', 'Accept': 'text/event-stream'})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        ev = None
        for raw in resp:
            line = raw.decode(errors='ignore').rstrip('\n')
            if line.startswith('event:'):
                ev = line[6:].strip().lower()
            elif line.startswith('data:'):
                try:
                    data = json.loads(line[5:].strip())
                except Exception:
                    data = {}
                if ev == 'eval_result':
                    passed = bool(data.get('passed'))
                if ev in ('telemetry', 'usage') or 'estimatedUsd' in data:
                    tele.update({k: data[k] for k in ('estimatedUsd', 'inputTokens', 'outputTokens', 'cachedTokens') if k in data})
                if ev and ('step' in ev or 'turn' in ev or ev == 'tool'):
                    steps += 1
                last = ev or last
                if ev in ('completed', 'done', 'failed', 'error', 'cancelled', 'canceled', 'hard_stop', 'watchdog_stagnation', 'stalled') or data.get('terminal'):
                    break
            if time.time() - t0 > timeout:
                last = 'timeout'
                break
    return dict(passed_remote=passed, cost_usd=tele.get('estimatedUsd'), input_tokens=tele.get('inputTokens'),
                output_tokens=tele.get('outputTokens'), cached_tokens=tele.get('cachedTokens'), turns=steps,
                agent_exit=last, seconds=round(time.time() - t0, 1), job_id=jid)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--repo', default='.')
    ap.add_argument('--tasks', default='bench/tasks')
    ap.add_argument('--agents', default='claude-code,codex,tessera')
    ap.add_argument('--limit', type=int, default=0)
    ap.add_argument('--timeout', type=int, default=2700)
    ap.add_argument('--out', default='bench/results.jsonl')
    ap.add_argument('--keep', action='store_true', help='keep workspaces for inspection')
    a = ap.parse_args()
    repo = os.path.abspath(a.repo)
    agents = dict(DEFAULT_AGENTS)
    extra = os.path.join(os.path.dirname(__file__), 'agents.json')
    if os.path.exists(extra):
        agents.update(json.load(open(extra)))
    tasks = [json.load(open(f)) for f in sorted(glob.glob(os.path.join(a.tasks, '*.json')))]
    if a.limit:
        tasks = tasks[:a.limit]
    done = set()
    if os.path.exists(a.out):
        for l in open(a.out):
            try:
                o = json.loads(l); done.add((o['agent'], o['task']))
            except Exception:
                pass
    root = tempfile.mkdtemp(prefix='bench-')
    for name in [x.strip() for x in a.agents.split(',') if x.strip()]:
        spec = agents[name]
        for t in tasks:
            if (name, t['id']) in done:
                continue
            print(f"[{name}] {t['id']} ...", flush=True)
            rec = dict(agent=name, task=t['id'], difficulty=t.get('difficulty'), at=int(time.time()))
            try:
                if spec.get('kind') == 'tessera_vps':
                    meta = run_tessera(t, a.timeout, spec.get('spec'))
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
            print(f"[{name}] {t['id']} passed={rec.get('passed')} cost={rec.get('cost_usd')} s={rec.get('seconds')}", flush=True)
    shutil.rmtree(root, ignore_errors=True)


if __name__ == '__main__':
    main()
