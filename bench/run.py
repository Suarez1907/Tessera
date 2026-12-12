#!/usr/bin/env python3
"""
Runs coding agents on the same mined tasks and records what they really did.

Every agent gets the same start state: the task's base commit exported with `git archive` into a fresh repository
that holds ONE commit and no other objects, so the fix (or anything later) cannot be read from git. Every agent gets
the same prompt and the same time limit. After the agent stops, the hidden tests from the fix commit are copied in
(overwriting any of them the agent touched) and the verify command decides pass/fail ("verified").

Agents (bench/agents.json can add more; a command template gets {workdir} and {prompt_file}):
  claude-code  `claude -p` headless, cost from its JSON output         needs ANTHROPIC_API_KEY
  codex        `codex exec`, tokens from its JSON events               needs OPENAI_API_KEY (or Bedrock/Azure)
  gemini-cli   `gemini -p`, tokens from its JSON output                needs GEMINI_API_KEY
  tessera      the Tessera VPS runner in evaluation mode (no push, no PR); cost from its telemetry
               needs TESSERA_VPS_URL, TESSERA_VPS_TOKEN, TESSERA_MODEL_BINDINGS (JSON array, same shape as the app sends),
               GITHUB_TOKEN, and BENCH_SCRATCH_REPO: a dedicated, otherwise empty GitHub repo the token can push to.
               The runner clones by itself, so the one-commit base is force-pushed there (all other branches and tags
               deleted) and the job runs on that repo. Without BENCH_SCRATCH_REPO Tessera is refused, unless
               --allow-history-leak is given (then the record says isolation=full-history).

Feature toggles (ablation): an agent may carry toggles, `tessera@npu=off+swarm=on`, or `toggles` in bench/agents.json,
or be expanded with --ablate npu,mesh,wheel,swarm,cascade (baseline + one run per feature turned off). They reach
  - a Tessera VPS job as the payload object `features: {"npu": false, ...}`, plus the runner's existing field where one
    exists (FEATURE_FIELDS below, e.g. swarm -> parallelSwarmEnabled);
  - a command agent as environment variables TESSERA_FEATURE_<NAME>=1|0 and BENCH_TOGGLES (JSON).
Each record stores `config` (e.g. `tessera[npu=off]`), `toggles`, and `toggles_unmapped` (names the runner only gets
through `features`, which have an effect only if the runner reads that object).

Usage: bench/run.py --agents claude-code,codex,tessera,tessera@npu=off [--ablate npu,mesh] [--tasks bench/tasks]
                    [--limit 10] [--timeout 2700] [--out bench/results/results.jsonl]
"""
import argparse, base64, glob, json, os, re, shlex, shutil, subprocess, sys, tempfile, time, urllib.request

SCHEMA_VERSION = 2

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
        "model_env": "BENCH_CLAUDE_MODEL",
    },
    "codex": {
        # --full-auto was removed from codex exec; the runner is a throwaway VM, like claude's skip-permissions.
        "cmd": "codex exec --dangerously-bypass-approvals-and-sandbox --skip-git-repo-check --json ${BENCH_CODEX_MODEL:+-m $BENCH_CODEX_MODEL} \"$(cat {prompt_file})\"",
        "parse": "codex_jsonl",
        "price_env": "BENCH_CODEX_PRICE",
        "model_env": "BENCH_CODEX_MODEL",
    },
    # Google's own coding agent (the scriptable sibling of Antigravity), on the Gemini API key.
    "gemini-cli": {
        "cmd": "gemini -p \"$(cat {prompt_file})\" --yolo --skip-trust -o json ${BENCH_GEMINI_MODEL:+-m $BENCH_GEMINI_MODEL}",
        "parse": "gemini_json",
        "price_env": "BENCH_GEMINI_PRICE",
        "model_env": "BENCH_GEMINI_MODEL",
    },
    "tessera": {"kind": "tessera_vps"},
    # A/B variant: same harness with the SpinBreaker allowed to hand off / stop instead of only logging.
    "tessera-spin": {"kind": "tessera_vps", "spec": {"spinBreakerEnforce": True}},
    # Sanity agents for the harness itself: noop must solve nothing, oracle (the real fix) must solve everything.
    "noop": {"cmd": "true"},
    "oracle": {"cmd": "git -C {repo} diff --binary {base_sha} {fix_sha} -- . ':(exclude)*/src/test/*' ':(exclude)docs/*' | git apply --whitespace=nowarn"},
}

# Toggle name -> the VPS job field that already switches that system (VpsJobSpec.fromJson). Every toggle is also sent
# in `features`; names missing here and in EVOLVABLE_TOGGLES (npu, mesh, wheel, ...) reach the runner only through
# that object.
FEATURE_FIELDS = {
    "swarm": "parallelSwarmEnabled",
    "mutation": "mutationGateEnabled",
    "spin": "spinBreakerEnforce",
    "critic": "enableCriticReview",
    "visualproof": "visualProofEnabled",
    "freetier": "freeTierMode",
}

# Toggle name -> EvolvableConfig parameter the runner reads from `evolvableConfig` (VpsJobSpec.applyTuning). In an
# evaluation job the runner applies every value in that object, so a Tessera job always carries it: the shipped
# defaults (cheap-first cascade on, as in the app) unless a toggle says otherwise.
EVOLVABLE_TOGGLES = {
    "cascade": "router.cheapFirst",
    "spin": "tools.spinBreakerEnforce",
}
EVOLVABLE_DEFAULTS = {"router.cheapFirst": True}

_TRUE = {"on", "true", "1", "yes", "y", "enable", "enabled"}
_FALSE = {"off", "false", "0", "no", "n", "disable", "disabled"}
_NAME = re.compile(r"^[a-z][a-z0-9_]*$")


def parse_toggles(text):
    """`npu=off+swarm=on` (also `,` or `;` separated; a bare name means on) -> {"npu": False, "swarm": True}."""
    out = {}
    for part in re.split(r"[+,;]", text or ""):
        part = part.strip()
        if not part:
            continue
        name, _, val = part.partition("=")
        name = name.strip().lower()
        val = val.strip().lower() or "on"
        if not _NAME.match(name):
            raise ValueError(f"bad toggle name: {name!r}")
        if val in _TRUE:
            out[name] = True
        elif val in _FALSE:
            out[name] = False
        else:
            raise ValueError(f"bad toggle value for {name}: {val!r} (use on/off)")
    return out


def normalize_toggles(raw):
    """agents.json `toggles` (dict of bool/str, or a string) -> {name: bool}."""
    if isinstance(raw, str):
        return parse_toggles(raw)
    out = {}
    for k, v in (raw or {}).items():
        out.update(parse_toggles(f"{k}={'on' if v is True else 'off' if v is False else v}"))
    return out


def config_label(agent, toggles):
    """Stable name of an agent + toggle set: `tessera` or `tessera[mesh=off,npu=off]` (names sorted)."""
    if not toggles:
        return agent
    return agent + "[" + ",".join(f"{k}={'on' if v else 'off'}" for k, v in sorted(toggles.items())) + "]"


def parse_agent_token(token):
    """`tessera@npu=off+swarm=on` -> ("tessera", {"npu": False, "swarm": True})."""
    name, _, tog = token.strip().partition("@")
    return name.strip(), parse_toggles(tog)


def expand_ablation(configs, features, agents):
    """For every Tessera-kind config, add one config per feature turned off (leave-one-out), keeping order, no dups."""
    out, seen = [], set()

    def add(name, tog):
        key = config_label(name, tog)
        if key not in seen:
            seen.add(key)
            out.append((name, tog))

    for name, tog in configs:
        add(name, tog)
        if features and (agents.get(name) or {}).get("kind") == "tessera_vps":
            for f in features:
                add(name, {**tog, f: False})
    return out


def feature_payload(toggles):
    """Job body fields for a toggle set, and the names the runner does not read anywhere."""
    body, unmapped = {}, []
    values = dict(EVOLVABLE_DEFAULTS)
    if toggles:
        body["features"] = dict(sorted(toggles.items()))
    for k, v in toggles.items():
        mapped = False
        if k in FEATURE_FIELDS:
            body[FEATURE_FIELDS[k]] = v
            mapped = True
        if k in EVOLVABLE_TOGGLES:
            values[EVOLVABLE_TOGGLES[k]] = v
            mapped = True
        if not mapped:
            unmapped.append(k)
    body["evolvableConfig"] = {"id": "bench", "values": dict(sorted(values.items()))}
    return body, sorted(unmapped)


def feature_env(toggles):
    env = {f"TESSERA_FEATURE_{k.upper()}": "1" if v else "0" for k, v in toggles.items()}
    if toggles:
        env["BENCH_TOGGLES"] = json.dumps(dict(sorted(toggles.items())))
    return env


def sh(cmd, cwd=None, timeout=None, env=None):
    return subprocess.run(cmd, cwd=cwd, shell=isinstance(cmd, str), capture_output=True, text=True, timeout=timeout, env=env)


def prepare_workspace(repo, task, root):
    """Base commit as a fresh one-commit repository: no future history (no later objects at all) to read the answer
    from. Used for every agent; Tessera's copy is then pushed to the scratch repo."""
    d = tempfile.mkdtemp(prefix=task['id'] + '-', dir=root)
    p = subprocess.Popen(['git', 'archive', task['base_sha']], cwd=repo, stdout=subprocess.PIPE)
    subprocess.run(['tar', '-x', '-C', d], stdin=p.stdout, check=True)
    if p.wait() != 0:
        raise RuntimeError(f"git archive {task['base_sha']} failed")
    env = dict(os.environ, GIT_CONFIG_NOSYSTEM='1', GIT_TEMPLATE_DIR='')
    for c in (['git', 'init', '-q'], ['git', 'symbolic-ref', 'HEAD', 'refs/heads/bench-base'], ['git', 'add', '-A'],
              ['git', '-c', 'user.name=bench', '-c', 'user.email=bench@localhost', '-c', 'commit.gpgsign=false',
               'commit', '-qm', 'base', '--no-verify']):
        subprocess.run(c, cwd=d, check=True, capture_output=True, env=env)
    return d


def apply_hidden_tests(repo, task, d):
    for f in task['hidden_test_files']:
        blob = subprocess.run(['git', 'show', f"{task['fix_sha']}:{f}"], cwd=repo, capture_output=True)
        if blob.returncode == 0:
            os.makedirs(os.path.dirname(os.path.join(d, f)), exist_ok=True)
            with open(os.path.join(d, f), 'wb') as out:
                out.write(blob.stdout)


def github_auth_env(token):
    """Git auth through an http header in the environment: never in the URL or argv."""
    env = dict(os.environ)
    if token:
        basic = base64.b64encode(f"x-access-token:{token}".encode()).decode()
        env.update(GIT_CONFIG_COUNT='1', GIT_CONFIG_KEY_0='http.https://github.com/.extraheader',
                   GIT_CONFIG_VALUE_0=f'AUTHORIZATION: basic {basic}', GIT_TERMINAL_PROMPT='0')
    return env


def publish_scratch(d, remote, branch='bench-base', env=None):
    """Force-pushes the one-commit workspace `d` to `remote` as `branch` and deletes every other branch and tag there,
    so a clone of the scratch repo holds the base tree and nothing else. Returns the commit sha."""
    sha = sh(['git', 'rev-parse', 'HEAD'], cwd=d).stdout.strip()
    r = sh(['git', 'push', '-q', '--force', remote, f'HEAD:refs/heads/{branch}'], cwd=d, timeout=600, env=env)
    if r.returncode != 0:
        raise RuntimeError(f"scratch push failed: {r.stderr[-300:]}")
    refs = sh(['git', 'ls-remote', remote], cwd=d, timeout=120, env=env).stdout.split('\n')
    stale = [x.split('\t')[1] for x in refs if '\t' in x]
    stale = [x for x in stale if x.startswith(('refs/heads/', 'refs/tags/')) and x != f'refs/heads/{branch}']
    if stale:
        r = sh(['git', 'push', '-q', remote, *[f':{x}' for x in stale]], cwd=d, timeout=600, env=env)
        if r.returncode != 0:
            raise RuntimeError(f"scratch cleanup failed (is a stale branch the repo's default?): {r.stderr[-300:]}")
    return sha


def _short_tests(cmd):
    return re.sub(r"--tests '([\w.]+\.)?(\w+)'", r"--tests '*.\2'", cmd)


def remote_verify_command(task, limit=400):
    """Verify command for a runner that has only the one-commit base: the hidden tests are downloaded from the task's
    source repo at fix_sha (public codeload tarball, no git objects added) after the agent finished, then the task's
    verify runs. The runner caps the field at `limit` characters, so, in this order, test names are shortened
    (`*.ClassName`) and then the module's whole test tree at fix_sha (= base tests + hidden tests) is extracted."""
    name = task['repo'].split('/')[-1]
    top = f"{name}-{task['fix_sha']}"
    dl = f"curl -fsSL https://codeload.github.com/{task['repo']}/tar.gz/{task['fix_sha']} | tar -xz --strip-components=1"
    files = " ".join(shlex.quote(f"{top}/{f}") for f in task['hidden_test_files'])
    dirs = "--wildcards " + " ".join(sorted({shlex.quote(f"*/{f.split('/src/test/')[0]}/src/test")
                                              for f in task['hidden_test_files']}))
    full, short = task['verify'], _short_tests(task['verify'])
    for extract, verify in ((files, full), (files, short), (dirs, full), (dirs, short)):
        cmd = f"{dl} {extract} && {verify}"
        if len(cmd) <= limit:
            return cmd
    raise ValueError(f"verify command for {task['id']} does not fit the runner's {limit}-character limit")


def model_bindings_summary(raw):
    """Roles/providers/models of TESSERA_MODEL_BINDINGS, without keys or URLs."""
    try:
        arr = json.loads(raw or '[]')
    except ValueError:
        return None
    return [{k: b.get(k) for k in ('role', 'provider', 'model') if b.get(k)} for b in arr if isinstance(b, dict)] or None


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


PARSERS = {'claude_json': parse_claude_json, 'codex_jsonl': parse_codex_jsonl, 'gemini_json': parse_gemini_json}


def run_cli_agent(spec, task, d, timeout, repo='.', toggles=None):
    pf = os.path.join(d, '.bench_prompt.txt')
    with open(pf, 'w') as f:
        f.write(PROMPT_TEMPLATE.format(task=task['prompt']))
    cmd = (spec['cmd'].replace('{prompt_file}', shlex.quote(pf)).replace('{workdir}', shlex.quote(d))
           .replace('{repo}', shlex.quote(repo)).replace('{base_sha}', task['base_sha']).replace('{fix_sha}', task['fix_sha']))
    env = dict(os.environ, **feature_env(toggles or {}))
    t0 = time.time()
    try:
        r = subprocess.run(['bash', '-lc', cmd], cwd=d, capture_output=True, text=True, timeout=timeout,
                           stdin=subprocess.DEVNULL, env=env)
        rc, stdout, stderr = r.returncode, r.stdout, r.stderr
    except subprocess.TimeoutExpired as e:
        rc, stdout, stderr = 'timeout', (e.stdout or b'').decode(errors='ignore') if isinstance(e.stdout, bytes) else (e.stdout or ''), ''
    os.remove(pf) if os.path.exists(pf) else None
    meta = PARSERS.get(spec.get('parse'), lambda _: {})(stdout)
    price_from_tokens(meta, spec.get('price_env'))
    meta.update(agent_exit=rc, seconds=round(time.time() - t0, 1), log_tail=(stdout + stderr)[-1500:])
    return meta


def run_tessera(task, timeout, extra=None, repo='.', root=None, allow_history_leak=False):
    """One VPS job in evaluation mode. Isolated by default: the one-commit base goes to BENCH_SCRATCH_REPO and the job
    runs there; the hidden tests arrive only in the verify command, after the agent stopped."""
    url = os.environ['TESSERA_VPS_URL'].rstrip('/')
    token = os.environ['TESSERA_VPS_TOKEN']
    scratch = os.environ.get('BENCH_SCRATCH_REPO', '').strip()
    gh_token = os.environ.get('GITHUB_TOKEN', '')
    isolation = 'one-commit'
    if scratch:
        verify = remote_verify_command(task)
        branch = os.environ.get('BENCH_SCRATCH_BRANCH', 'main')
        d = prepare_workspace(repo, task, root or tempfile.gettempdir())
        try:
            base_sha = publish_scratch(d, f"https://github.com/{scratch}.git", branch, github_auth_env(gh_token))
        finally:
            shutil.rmtree(d, ignore_errors=True)
        job_repo, base_branch = scratch, branch
    elif allow_history_leak:
        isolation = 'full-history'
        verify = " && ".join([f"git checkout {task['fix_sha']} -- " + " ".join(shlex.quote(f) for f in task['hidden_test_files']), task['verify']])
        job_repo, base_branch, base_sha = task['repo'], 'main', task['base_sha']
    else:
        raise RuntimeError("BENCH_SCRATCH_REPO is not set (needed so Tessera cannot read later history)")
    body = dict(repo=job_repo, baseBranch=base_branch, prompt=PROMPT_TEMPLATE.format(task=task['prompt']),
                modelBindings=json.loads(os.environ.get('TESSERA_MODEL_BINDINGS', '[]')),
                redLines=dict(allowAutoMerge=False, blockMain=True),
                newBranch=f"bench/{task['id']}-{int(time.time()) % 100000}", autoRebase=False, waitForCi=False,
                enableCriticReview=True, maxBudgetUsd=float(os.environ.get('TESSERA_MAX_BUDGET_USD', '3')),
                evalOnly=True, evalBaseSha=base_sha, evalVerifyCommand=verify)
    body.update(extra or {})
    if gh_token:
        body['githubToken'] = gh_token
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
                agent_exit=last, seconds=round(time.time() - t0, 1), job_id=jid, isolation=isolation)


def base_time(repo, task):
    r = sh(['git', 'show', '-s', '--format=%ct', task['base_sha']], cwd=repo)
    return int(r.stdout.strip() or 0) if r.returncode == 0 else 0


def harness_commit():
    r = sh(['git', 'rev-parse', 'HEAD'], cwd=os.path.dirname(os.path.abspath(__file__)))
    return r.stdout.strip()[:12] if r.returncode == 0 else None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--repo', default='.')
    ap.add_argument('--tasks', default='bench/tasks')
    ap.add_argument('--agents', default='claude-code,codex,tessera',
                    help='comma-separated; toggles with @, e.g. tessera@npu=off+mesh=off')
    ap.add_argument('--ablate', default='', help='features to turn off one at a time for every Tessera agent, e.g. npu,mesh,wheel,swarm,cascade')
    ap.add_argument('--limit', type=int, default=0)
    ap.add_argument('--timeout', type=int, default=2700)
    ap.add_argument('--out', default='bench/results/results.jsonl')
    ap.add_argument('--keep', action='store_true', help='keep workspaces for inspection')
    ap.add_argument('--include-incomplete-prompts', action='store_true',
                    help='also run tasks whose description could not be recovered (prompt_complete=false)')
    ap.add_argument('--allow-history-leak', action='store_true',
                    help='run Tessera on the real repo when BENCH_SCRATCH_REPO is unset (record says isolation=full-history)')
    a = ap.parse_args()
    repo = os.path.abspath(a.repo)
    agents = dict(DEFAULT_AGENTS)
    extra = os.path.join(os.path.dirname(__file__), 'agents.json')
    if os.path.exists(extra):
        agents.update(json.load(open(extra)))
    try:
        configs = []
        for tok in [x for x in a.agents.split(',') if x.strip()]:
            name, tog = parse_agent_token(tok)
            if name not in agents:
                ap.error(f"unknown agent {name!r}")
            configs.append((name, {**normalize_toggles(agents[name].get('toggles')), **tog}))
        configs = expand_ablation(configs, [f for f in parse_toggles(a.ablate)], agents)
    except ValueError as e:
        ap.error(str(e))
    if any(agents[n].get('kind') == 'tessera_vps' for n, _ in configs) \
            and not os.environ.get('BENCH_SCRATCH_REPO') and not a.allow_history_leak:
        ap.error("Tessera needs BENCH_SCRATCH_REPO (a dedicated empty GitHub repo) so it cannot read later history; "
                 "or pass --allow-history-leak to run it on the real repo (records are marked isolation=full-history)")
    tasks = [json.load(open(f)) for f in sorted(glob.glob(os.path.join(a.tasks, '*.json')))]
    skipped = [t['id'] for t in tasks if t.get('prompt_complete') is False]
    if skipped and not a.include_incomplete_prompts:
        print(f"skipping {len(skipped)} task(s) without a full description: {', '.join(skipped)}", flush=True)
        tasks = [t for t in tasks if t.get('prompt_complete') is not False]
    if a.limit:
        tasks = tasks[:a.limit]
    # Oldest base first: anything a remote runner keeps from an earlier task is then older history, never later.
    tasks.sort(key=lambda t: (base_time(repo, t), t['id']))
    done = set()
    if os.path.exists(a.out):
        for l in open(a.out):
            try:
                o = json.loads(l); done.add((o.get('config') or o['agent'], o['task']))
            except Exception:
                pass
    os.makedirs(os.path.dirname(os.path.abspath(a.out)), exist_ok=True)
    root = tempfile.mkdtemp(prefix='bench-')
    hc = harness_commit()
    for name, toggles in configs:
        spec = agents[name]
        label = config_label(name, toggles)
        for t in tasks:
            if (label, t['id']) in done:
                continue
            print(f"[{label}] {t['id']} ...", flush=True)
            rec = dict(schema_version=SCHEMA_VERSION, agent=name, config=label, toggles=dict(sorted(toggles.items())),
                       task=t['id'], difficulty=t.get('difficulty'), prompt_complete=t.get('prompt_complete', True),
                       at=int(time.time()), harness_commit=hc)
            try:
                if spec.get('kind') == 'tessera_vps':
                    payload, unmapped = feature_payload(toggles)
                    rec.update(toggles_unmapped=unmapped,
                               model=model_bindings_summary(os.environ.get('TESSERA_MODEL_BINDINGS')))
                    meta = run_tessera(t, a.timeout, {**(spec.get('spec') or {}), **payload}, repo, root, a.allow_history_leak)
                    # Same price list as the rival on the same model, instead of the runner's own estimate.
                    price_from_tokens(meta, 'BENCH_TESSERA_PRICE', force=True)
                    rec.update(meta, passed=bool(meta.get('passed_remote')))
                else:
                    rec.update(model=os.environ.get(spec.get('model_env') or '', '') or None, isolation='one-commit')
                    d = prepare_workspace(repo, t, root)
                    meta = run_cli_agent(spec, t, d, a.timeout, repo, toggles)
                    changed = sh(['git', 'status', '--porcelain'], cwd=d).stdout.count('\n')
                    apply_hidden_tests(repo, t, d)
                    v = sh(t['verify'], cwd=d, timeout=1800)
                    rec.update(meta, passed=v.returncode == 0, changed_files=changed, verify_tail=(v.stdout + v.stderr)[-800:])
                    if not a.keep:
                        shutil.rmtree(d, ignore_errors=True)
            except Exception as e:
                rec.update(passed=False, error=f"{type(e).__name__}: {e}"[:500])
            rec['verified'] = bool(rec.get('passed'))  # verified = the hidden tests passed; nothing else counts
            with open(a.out, 'a') as f:
                f.write(json.dumps(rec, ensure_ascii=False, sort_keys=True) + '\n')
            print(f"[{label}] {t['id']} verified={rec['verified']} cost={rec.get('cost_usd')} s={rec.get('seconds')}", flush=True)
    shutil.rmtree(root, ignore_errors=True)


if __name__ == '__main__':
    main()
