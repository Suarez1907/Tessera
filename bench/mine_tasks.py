#!/usr/bin/env python3
"""
Mines benchmark tasks from a repository's own history (SWE-bench style, no hand-written answers).

A task is a commit on the default branch that changed production code and tests in one Gradle module:
  - start state: the commit's parent;
  - hidden tests: the test files the commit touched, copied in only after the agent has finished;
  - pass: those tests pass.
A candidate is kept only if it is valid: the hidden tests FAIL on the parent and PASS on the commit.

Usage: bench/mine_tasks.py --repo . --module core --max 20 [--skip-validate]
"""
import argparse, json, os, re, subprocess, sys, tempfile, shutil, hashlib

TRAILER = re.compile(r'^(Co-Authored-By|Claude-Session|Signed-off-by|Change-Id):', re.I | re.M)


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
        msg = sh(['git', 'log', '-1', '--format=%B', c], repo).stdout
        msg = TRAILER.sub('', msg).strip()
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


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--repo', default='.')
    ap.add_argument('--repo-name', default='Suarez1907/Tessera', help='owner/name the agents clone (for the VPS runner)')
    ap.add_argument('--module', default='core')
    ap.add_argument('--branch', default='origin/main')
    ap.add_argument('--max', type=int, default=20)
    ap.add_argument('--out', default='bench/tasks')
    ap.add_argument('--skip-validate', action='store_true')
    a = ap.parse_args()
    repo = os.path.abspath(a.repo)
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
        task = dict(
            id=tid, repo=a.repo_name, base_sha=c['base_sha'], fix_sha=c['fix_sha'],
            prompt=c['message'][:4000], hidden_test_files=c['test_files'], verify=cmd,
            difficulty=1 if c['lines_changed'] < 60 else 2 if c['lines_changed'] < 300 else 3,
            lines_changed=c['lines_changed'], validated=not a.skip_validate,
        )
        with open(os.path.join(a.out, tid + '.json'), 'w') as f:
            json.dump(task, f, ensure_ascii=False, indent=2)
        kept += 1
    shutil.rmtree(workroot, ignore_errors=True)
    print(f"kept {kept} tasks in {a.out}")


if __name__ == '__main__':
    main()
