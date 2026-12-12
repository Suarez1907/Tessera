#!/usr/bin/env python3
"""
Mines benchmark tasks from a repository's own history (SWE-bench style, no hand-written answers).

A task is a commit on the default branch that changed production code and tests in one Gradle module:
  - start state: the commit's parent;
  - prompt: the FULL task description (see build_prompt): the whole commit message without trailers, or, when the
    commit message is only a subject that the VPS runner cut at 100 characters, the merged PR's title and body
    (--github-prs) once runner report sections are removed. A task whose description cannot be recovered is kept
    with prompt_complete=false and run.py skips it by default;
  - hidden tests: the test files the commit touched, copied in only after the agent has finished;
  - pass: those tests pass.
A candidate is kept only if it is valid: the hidden tests FAIL on the parent and PASS on the commit.

Usage: bench/mine_tasks.py --repo . --module core --max 20 [--skip-validate] [--github-prs]
       bench/mine_tasks.py --repo . --repair bench/tasks [--github-prs]   # rebuild prompts of existing task files
"""
import argparse, glob, json, os, re, subprocess, sys, tempfile, shutil, hashlib, urllib.request

# Whole trailer lines ("Key: value"), not just the key: the old regex left " Claude Opus ..." behind.
TRAILER_LINE = re.compile(
    r'^\s*(Co-Authored-By|Claude-Session|Signed-off-by|Change-Id|Reviewed-by|Acked-by|Tested-by|Generated-by)\s*:.*$',
    re.I)
# Tool footers that carry no task information.
FOOTER_LINE = re.compile(r'^\s*(\W*\s*Generated with \[?Claude Code|https://claude\.ai/code/session_\S*\s*$)', re.I)
CONVENTIONAL = re.compile(r'^[\w-]+(\([^)]*\))?!?:\s*')
# The VPS runner commits as "feat(vps): " + the first prompt line cut to 100 characters (VpsWheelJobRunner).
RUNNER_SUBJECT_CUT = 100
PROMPT_LIMIT = 6000
# Sections of the runner's auto-generated PR body: a report on the finished work (diff stat, gates, self-review),
# not the request. Everything from the first such marker on is dropped; it would also leak the solution's file list.
PR_REPORT_MARKERS = re.compile(
    r'^\s*(#+\s*(git diff --stat|Gradle|Security & Lint Gate|Self-Review|Adversarial Critic Review|Test plan)\b'
    r'|Değişmez Kanıtı:|allowAutoMerge=false\s*·)', re.I | re.M)


def strip_trailers(text):
    """Removes trailer and tool-footer lines, trims trailing blank lines and spaces."""
    lines = [l.rstrip() for l in (text or '').replace('\r\n', '\n').split('\n')
             if not TRAILER_LINE.match(l) and not FOOTER_LINE.match(l)]
    out = '\n'.join(lines).strip()
    return re.sub(r'\n{3,}', '\n\n', out)


def clip(text, limit=PROMPT_LIMIT):
    """At most `limit` characters; a cut happens at a word boundary and is marked with an ellipsis."""
    if len(text) <= limit:
        return text
    cut = text[:limit - 1]
    sp = max(cut.rfind(' '), cut.rfind('\n'), cut.rfind('\t'))
    if sp > limit // 2:
        cut = cut[:sp]
    return cut.rstrip() + '…'


def is_cut_subject(message, cut=RUNNER_SUBJECT_CUT):
    """True when the message is only a subject whose text after the conventional prefix is exactly the runner's cut."""
    msg = strip_trailers(message)
    if not msg or '\n' in msg:
        return False
    desc = CONVENTIONAL.sub('', msg, count=1)
    return len(desc) == cut


def pr_description(pr):
    """Title + body of a PR, with runner report sections and trailers removed; '' when nothing useful is left."""
    if not pr:
        return ''
    title = (pr.get('title') or '').strip()
    body = strip_trailers(pr.get('body') or '')
    m = PR_REPORT_MARKERS.search(body)
    if m:
        body = body[:m.start()].strip()
    if body.startswith(title):  # runner bodies repeat the (cut) title as their first line
        body = body[len(title):].strip()
    return (title + ('\n\n' + body if body else '')).strip()


def build_prompt(message, pr=None, limit=PROMPT_LIMIT, cut=RUNNER_SUBJECT_CUT):
    """-> (prompt, complete, source). Never a cut subject presented as a full task, never a mid-word cut."""
    msg = strip_trailers(message)
    if msg and not is_cut_subject(msg, cut):
        return clip(msg, limit), True, 'commit_message'
    desc = pr_description(pr)
    if desc and not is_cut_subject(desc, cut):
        return clip(desc, limit), True, 'pull_request'
    # Unrecoverable: keep the visible words, mark the cut, and flag the task so it is not run as if it were complete.
    words = msg.rsplit(' ', 1)[0] if ' ' in msg else msg
    return words.rstrip(' ,;:-') + '…', False, 'cut_commit_subject'


def fetch_pr(repo_name, sha, token=None, timeout=20):
    """The merged PR that contains `sha` (GitHub REST), or None. Network errors return None."""
    hdr = {'Accept': 'application/vnd.github+json', 'User-Agent': 'bench-mine-tasks'}
    if token:
        hdr['Authorization'] = f'Bearer {token}'
    try:
        req = urllib.request.Request(f'https://api.github.com/repos/{repo_name}/commits/{sha}/pulls', headers=hdr)
        prs = json.loads(urllib.request.urlopen(req, timeout=timeout).read())
    except Exception as e:
        print(f"{sha[:10]} PR lookup failed: {str(e)[:120]}", file=sys.stderr)
        return None
    merged = [p for p in prs if p.get('merged_at')] or prs
    return merged[0] if merged else None


def sh(cmd, cwd, timeout=1800, check=True):
    r = subprocess.run(cmd, cwd=cwd, shell=isinstance(cmd, str), capture_output=True, text=True, timeout=timeout)
    if check and r.returncode != 0:
        raise RuntimeError(f"{cmd}: {r.stderr[-800:]}")
    return r


def fqcn(path, module):
    m = re.match(rf'{module}/src/test/(?:java|kotlin)/(.+)\.kt$', path)
    return m.group(1).replace('/', '.') if m else None


def candidates(repo, module, branch, limit):
    out = []
    revs = sh(['git', 'log', branch, '--no-merges', '--format=%H', '-n', '2000'], repo).stdout.split()
    for c in revs:
        # Only paths that exist after the commit (added or modified), so the hidden tests can be copied from it.
        files = sh(['git', 'diff-tree', '--no-commit-id', '--name-only', '--diff-filter=AM', '-r', c], repo).stdout.split()
        main = [f for f in files if f.startswith(f'{module}/src/main/') and f.endswith('.kt')]
        tests = [f for f in files if f.startswith(f'{module}/src/test/') and f.endswith('.kt')]
        if not main or not tests or len(main) > 6:
            continue
        msg = strip_trailers(sh(['git', 'log', '-1', '--format=%B', c], repo).stdout)
        if len(msg) < 20 or msg.lower().startswith(('style', 'chore', 'revert', 'merge')):
            continue
        stat = sh(['git', 'diff', '--shortstat', f'{c}^', c, '--', *main], repo).stdout
        lines = sum(int(x) for x in re.findall(r'(\d+) (?:insertion|deletion)', stat))
        classes = [x for x in (fqcn(t, module) for t in tests) if x]
        if not classes or lines > 1500:
            continue
        out.append(dict(fix_sha=c, base_sha=sh(['git', 'rev-parse', f'{c}^'], repo).stdout.strip(),
                        test_files=tests, test_classes=classes, src_files=main, lines_changed=lines, message=msg))
        if len(out) >= limit:
            break
    return out


def verify_cmd(module, classes):
    return f"./gradlew :{module}:test " + " ".join(f"--tests '{c}'" for c in classes) + " --no-daemon -q"


def run_hidden(repo, sha, fix_sha, test_files, cmd, workroot):
    d = tempfile.mkdtemp(dir=workroot)
    try:
        sh(['git', 'worktree', 'add', '--detach', d, sha], repo)
        sh(['git', 'checkout', fix_sha, '--', *test_files], d)
        r = subprocess.run(cmd, cwd=d, shell=True, capture_output=True, text=True, timeout=1800)
        return r.returncode == 0
    finally:
        subprocess.run(['git', 'worktree', 'remove', '--force', d], cwd=repo, capture_output=True)
        shutil.rmtree(d, ignore_errors=True)


def repair(repo, tasks_dir, prs=False, repo_name=None):
    """Rebuilds `prompt` (and prompt_complete/prompt_source) of existing task files from local git history; every
    other field (hidden tests, verify, shas) stays as it is. Returns (before_cut, after_incomplete)."""
    before = after = 0
    token = os.environ.get('GITHUB_TOKEN') or os.environ.get('GH_TOKEN')
    for f in sorted(glob.glob(os.path.join(tasks_dir, '*.json'))):
        t = json.load(open(f))
        if is_cut_subject(t.get('prompt', '')):
            before += 1
        msg = sh(['git', 'log', '-1', '--format=%B', t['fix_sha']], repo).stdout
        pr = fetch_pr(repo_name or t['repo'], t['fix_sha'], token) if prs and is_cut_subject(msg) else None
        prompt, complete, source = build_prompt(msg, pr)
        t.update(prompt=prompt, prompt_complete=complete, prompt_source=source)
        if not complete:
            after += 1
        with open(f, 'w') as out:
            json.dump(t, out, ensure_ascii=False, indent=2)
            out.write('\n')
        print(f"{t['id']} source={source} complete={complete} chars={len(prompt)}")
    return before, after


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--repo', default='.')
    ap.add_argument('--repo-name', default='Suarez1907/Tessera', help='owner/name the agents clone (for the VPS runner)')
    ap.add_argument('--module', default='core')
    ap.add_argument('--branch', default='origin/main')
    ap.add_argument('--max', type=int, default=20)
    ap.add_argument('--out', default='bench/tasks')
    ap.add_argument('--skip-validate', action='store_true')
    ap.add_argument('--github-prs', action='store_true',
                    help='when a commit message is only a cut subject, use the merged PR title+body (GitHub API)')
    ap.add_argument('--repair', metavar='TASKS_DIR', help='rebuild prompts of existing task files and exit')
    a = ap.parse_args()
    repo = os.path.abspath(a.repo)
    if a.repair:
        before, after = repair(repo, a.repair, a.github_prs, a.repo_name)
        print(f"cut-subject prompts before: {before}; tasks still without a full description: {after}")
        return
    os.makedirs(a.out, exist_ok=True)
    workroot = tempfile.mkdtemp(prefix='bench-mine-')
    kept = 0
    for c in candidates(repo, a.module, a.branch, a.max * 3):
        if kept >= a.max:
            break
        cmd = verify_cmd(a.module, c['test_classes'])
        if not a.skip_validate:
          try:
            fails_before = not run_hidden(repo, c['base_sha'], c['fix_sha'], c['test_files'], cmd, workroot)
            passes_after = fails_before and run_hidden(repo, c['fix_sha'], c['fix_sha'], c['test_files'], cmd, workroot)
            print(f"{c['fix_sha'][:10]} fails_before={fails_before} passes_after={passes_after}", flush=True)
            if not (fails_before and passes_after):
                continue
          except Exception as e:
            print(f"{c['fix_sha'][:10]} skipped: {str(e)[:200]}", flush=True)
            continue
        tid = f"{a.module}-{c['fix_sha'][:10]}"
        pr = fetch_pr(a.repo_name, c['fix_sha'], os.environ.get('GITHUB_TOKEN')) \
            if a.github_prs and is_cut_subject(c['message']) else None
        prompt, complete, source = build_prompt(c['message'], pr)
        task = dict(
            id=tid, repo=a.repo_name, base_sha=c['base_sha'], fix_sha=c['fix_sha'],
            prompt=prompt, prompt_complete=complete, prompt_source=source, hidden_test_files=c['test_files'], verify=cmd,
            difficulty=1 if c['lines_changed'] < 60 else 2 if c['lines_changed'] < 300 else 3,
            lines_changed=c['lines_changed'], validated=not a.skip_validate,
        )
        with open(os.path.join(a.out, tid + '.json'), 'w') as f:
            json.dump(task, f, ensure_ascii=False, indent=2)
            f.write('\n')
        kept += 1
    shutil.rmtree(workroot, ignore_errors=True)
    print(f"kept {kept} tasks in {a.out}")


if __name__ == '__main__':
    main()
