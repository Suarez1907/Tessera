#!/usr/bin/env python3
"""
Mines benchmark tasks from a repository's own history (SWE-bench style, no hand-written answers).

A task is a commit on the default branch that changed production code and tests in one Gradle module:
  - start state: the commit's parent;
  - hidden tests: the test files the commit touched, copied in only after the agent has finished;
  - pass: those tests pass.
A candidate is kept only if it is valid: the hidden tests FAIL on the parent and PASS on the commit.

Usage: bench/mine_tasks.py --repo . --module core --max 20 [--skip-validate]

Rust (Cargo) repositories: pass --lang rust and the crate directory as --module, for example
  bench/mine_tasks.py --lang rust --repo ../taktikx --repo-name owner/taktikx \
      --module backend/crates/taktikx-core --out ~/bench-private/taktikx
A Rust task is a commit that changed `<crate>/src/**/*.rs` and integration tests in `<crate>/tests/*.rs`; the verify
command is `cargo test --manifest-path <crate>/Cargo.toml --test <name> ...`. Tests inside `#[cfg(test)]` modules of
source files cannot be hidden from the agent, so those commits are skipped.
Tasks mined from a private repository carry its commit messages and signatures: write them outside this public
repository (--out) and never commit them here.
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
    revs = sh(['git', 'log', branch, '--no-merges', '--format=%H', '-n', '6000'], repo).stdout.split()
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


def crate_name(repo, module, sha):
    """Package name from `<crate>/Cargo.toml` at a commit (falls back to the directory name)."""
    r = sh(['git', 'show', f'{sha}:{module}/Cargo.toml'], repo, check=False)
    m = re.search(r'^\s*name\s*=\s*"([^"]+)"', r.stdout, re.M) if r.returncode == 0 else None
    return m.group(1) if m else os.path.basename(module.rstrip('/'))


def rust_test_target(path, module):
    m = re.match(rf'{re.escape(module)}/tests/([^/]+)\.rs$', path)
    return m.group(1) if m else None


def rust_candidates(repo, module, branch, limit):
    out = []
    revs = sh(['git', 'log', branch, '--no-merges', '--format=%H', '-n', '6000'], repo).stdout.split()
    for c in revs:
        if not sh(['git', 'rev-parse', '-q', '--verify', f'{c}^'], repo, check=False).stdout.strip():
            continue  # root commit, or the edge of a shallow clone
        files = sh(['git', 'diff-tree', '--no-commit-id', '--name-only', '--diff-filter=AM', '-r', c], repo).stdout.split()
        main = [f for f in files if f.startswith(f'{module}/src/') and f.endswith('.rs')]
        tests = [f for f in files if rust_test_target(f, module)]
        if not main or not tests or len(main) > 6:
            continue
        msg = sh(['git', 'log', '-1', '--format=%B', c], repo).stdout
        msg = TRAILER.sub('', msg).strip()
        if len(msg) < 20 or msg.lower().startswith(('style', 'chore', 'revert', 'merge')):
            continue
        stat = sh(['git', 'diff', '--shortstat', f'{c}^', c, '--', *main], repo).stdout
        lines = sum(int(x) for x in re.findall(r'(\d+) (?:insertion|deletion)', stat))
        if lines > 1500:
            continue
        out.append(dict(fix_sha=c, base_sha=sh(['git', 'rev-parse', f'{c}^'], repo).stdout.strip(),
                        test_files=tests, test_classes=[rust_test_target(t, module) for t in tests], src_files=main,
                        lines_changed=lines, message=msg))
        if len(out) >= limit:
            break
    return out


RUST_DECL = re.compile(r'^(\s*)pub(?:\([^)]*\))?\s+(?:(?:async|const|unsafe|extern\s+"[^"]*")\s+)*'
                       r'(fn|struct|enum|trait|type|const|static|mod)\s+(\w+)')


def rust_interface_for(repo, base, fix, src_files, test_files):
    """Public Rust items the fix added and the hidden tests use: signatures only, bodies omitted."""
    used = set()
    for t in test_files:
        used |= set(re.findall(r'\b[A-Za-z_]\w*\b', sh(['git', 'show', f'{fix}:{t}'], repo).stdout))
    blocks = []
    for f in src_files:
        after = sh(['git', 'show', f'{fix}:{f}'], repo).stdout.split('\n')
        before_r = sh(['git', 'show', f'{base}:{f}'], repo, check=False)
        before = set(x.strip() for x in before_r.stdout.split('\n')) if before_r.returncode == 0 else set()
        sigs = []
        i = 0
        while i < len(after):
            m = RUST_DECL.match(after[i])
            if not m or m.group(3) not in used or after[i].strip() in before or m.group(2) == 'mod':
                i += 1
                continue
            head, j, depth = [], i, 0
            while j < min(i + 30, len(after)):
                ln, cut = after[j], -1
                for k, ch in enumerate(ln):
                    if ch in '([<':
                        depth += 1
                    elif ch in ')]>' and not (ch == '>' and k and ln[k - 1] == '-'):
                        depth -= 1
                    elif depth <= 0 and (ch in '{;' or (ch == '=' and m.group(2) in ('const', 'static', 'type'))):
                        cut = k
                        break
                if cut >= 0:
                    head.append(ln[:cut].rstrip())
                    break
                head.append(ln.rstrip())
                j += 1
            sig = '\n'.join(head).strip()
            if m.group(2) == 'struct' and after[j][cut:cut + 1] == '{':
                fields = []
                for k in range(j + 1, min(j + 80, len(after))):
                    c = after[k].strip()
                    if c.startswith('}'):
                        break
                    if re.match(r'^pub(?:\([^)]*\))?\s+\w+\s*:', c):
                        fields.append('    ' + c.rstrip(','))
                if fields:
                    sig += ' {\n' + ',\n'.join(fields) + ',\n}'
            if m.group(2) == 'enum':
                variants = []
                for k in range(j + 1, min(j + 60, len(after))):
                    c = after[k].strip()
                    if c.startswith('}'):
                        break
                    vm = re.match(r'^([A-Z]\w*)\b', c)
                    if vm:
                        variants.append(vm.group(1))
                if variants:
                    sig += ' { ' + ', '.join(variants) + ' }'
            sigs.append(sig)
            i = j + 1
        if sigs:
            blocks.append(f"// {f}\n" + '\n'.join(sigs))
    return '\n\n'.join(blocks)


def rust_hidden_test_names(repo, base, fix, test_files):
    """Test functions the fix added or changed in the integration-test files."""
    names = []
    for t in test_files:
        diff = sh(['git', 'diff', base, fix, '--', t], repo).stdout
        target = os.path.basename(t)[:-3]
        attr = False
        for ln in diff.split('\n'):
            if not ln[:1] in ('+', ' ') or ln.startswith('+++'):
                continue
            body = ln[1:].strip()
            if re.match(r'^#\[(?:\w+::)?test\b', body):
                attr = True
                continue
            if body.startswith('#[') or not body:
                continue
            fm = re.match(r'^(?:pub\s+)?(?:async\s+)?fn\s+(\w+)\s*\(', body)
            if fm and attr and ln.startswith('+'):
                names.append(f"{target}: {fm.group(1)}")
            attr = False
    return names


def rust_verify_cmd(module, targets):
    return f"cargo test --manifest-path {module}/Cargo.toml " + " ".join(f"--test {t}" for t in targets) + " -q"


DECL = re.compile(r'^\s*(?:@\w+(?:\([^)]*\))?\s+)*(?:(?:public|internal|open|abstract|sealed|data|enum|inline|value|'
                  r'suspend|operator|override|const|lateinit|infix|tailrec|fun interface)\s+)*'
                  r'(class|interface|object|fun|val|var|typealias)\b')


def _header(lines, i):
    """Declaration header starting at lines[i]: up to the body (`{` or `=` at paren depth 0), bodies omitted."""
    out, depth = [], 0
    for j in range(i, min(i + 40, len(lines))):
        ln = lines[j]
        cut = None
        for k, ch in enumerate(ln):
            if ch in '(<':
                depth += 1
            elif ch in ')>' and not (ch == '>' and k and ln[k - 1] == '-'):
                depth -= 1
            elif depth <= 0 and (ch == '{' or (ch == '=' and ln[k - 1:k + 1] not in ('==', '!=', '<=', '>=') and ln[k:k + 2] != '==')):
                cut = k
                break
        if cut is not None:
            out.append(ln[:cut].rstrip())
            return out, j
        out.append(ln.rstrip())
        if depth <= 0 and j > i and not ln.rstrip().endswith((',', '(')):
            return out, j
    return out, i


def _depths(lines):
    """Brace depth at the start of each line (strings and comments skipped well enough for Kotlin sources)."""
    out, d, in_block = [], 0, False
    for ln in lines:
        out.append(d)
        k, n, in_str = 0, len(ln), False
        while k < n:
            c = ln[k]
            if in_block:
                if ln.startswith('*/', k):
                    in_block = False
                    k += 2
                    continue
            elif in_str:
                if c == '\\':
                    k += 2
                    continue
                if c == '"':
                    in_str = False
            elif ln.startswith('//', k):
                break
            elif ln.startswith('/*', k):
                in_block = True
                k += 2
                continue
            elif c == '"':
                in_str = True
            elif c == '{':
                d += 1
            elif c == '}':
                d -= 1
            k += 1
    return out


# Leading visibility only: `class A(private val x: X)` is still a public class.
HIDDEN_MOD = re.compile(r'^\s*(?:@\w+(?:\([^)]*\))?\s+)*(?:\w+\s+)*?(?:private|protected)\s')

NAME = re.compile(r'\b(?:class|interface|object|fun|val|var|typealias)\s+(?:<[^>]*>\s*)?(?:[\w.<>?]+\.)?(\w+)')


def interface_for(repo, base, fix, src_files, test_files):
    """Public/internal declarations the fix added in production files and the hidden tests use: signatures only.
    Like SWE-bench Pro's interface field: says what to build without the body of the answer.
    Only top-level declarations, members of top-level types (brace depth 0-1) and members of their
    `companion object` (depth 2); locals never leak."""
    used = set()
    for t in test_files:
        used |= set(re.findall(r'\b[A-Za-z_]\w*\b', sh(['git', 'show', f'{fix}:{t}'], repo).stdout))
    blocks = []
    for f in src_files:
        after = sh(['git', 'show', f'{fix}:{f}'], repo).stdout.split('\n')
        before_r = sh(['git', 'show', f'{base}:{f}'], repo, check=False)
        before = set(x.strip() for x in before_r.stdout.split('\n')) if before_r.returncode == 0 else set()
        depth = _depths(after)
        owners = []  # [name, lines, used, new]
        owner = None
        in_companion = False  # inside `companion object` of the current top-level type
        companion_shown = False
        i = 0
        while i < len(after):
            ln = after[i]
            if depth[i] <= 1:
                in_companion = False
            if depth[i] == 1 and re.match(r'^\s*companion\s+object\b', ln):
                # Members of a companion object are called as Type.member(...) by tests (depth 2).
                in_companion, companion_shown = True, False
                i += 1
                continue
            m = DECL.match(ln)
            if (not m or depth[i] > 2 or (depth[i] == 2 and not in_companion)
                    or HIDDEN_MOD.match(ln)):
                i += 1
                continue
            name = NAME.search(ln)
            head, end = _header(after, i)
            sig = '\n'.join(head)
            if m.group(1) == 'class' and 'enum class' in ln:
                consts = []
                for k in range(end + 1, min(end + 60, len(after))):
                    c = after[k].strip()
                    if not c or c.startswith(('//', '*', '/*', '@')):
                        continue
                    mm = re.match(r'^([A-Z][A-Z0-9_]*)\b', c)
                    if not mm:
                        break
                    consts.append(mm.group(1))
                    if c.endswith(';'):
                        break
                if consts:
                    sig += ' { ' + ', '.join(consts) + ' }'
            is_new = ln.strip() not in before
            nm = name.group(1) if name else ''
            if depth[i] == 0:
                owner = [nm, [sig], nm in used and is_new, is_new]
                owners.append(owner)
            elif owner is not None and nm in used and (is_new or owner[3]):
                if depth[i] == 2:
                    if not companion_shown:
                        owner[1].append('    companion object')
                        companion_shown = True
                    owner[1].append('        ' + sig.strip().replace('\n', '\n        '))
                else:
                    owner[1].append('    ' + sig.strip().replace('\n', '\n    '))
            i = end + 1
        keep = [o for o in owners if o[2] or len(o[1]) > 1]
        text = '\n'.join('\n'.join(o[1]) for o in keep)
        # New types that the kept signatures mention (a return or parameter type) are part of the interface too.
        for o in owners:
            if o not in keep and o[3] and re.search(r'\b' + re.escape(o[0]) + r'\b', text):
                keep.append(o)
        sigs = [l for o in owners if o in keep for l in o[1]]
        if sigs:
            blocks.append(f"// {f}\n" + '\n'.join(sigs))
    return '\n\n'.join(blocks)


ASSERT_START = re.compile(r'(?<![\w.])(?:org\.junit\.)?(?:Assert\.|kotlin\.test\.)?assert\w*\s*\(')


def _call_end(text, open_idx):
    """Index just past the parenthesis that closes the one at open_idx, skipping string and char literals
    (including Kotlin raw strings), or -1 when the call never closes."""
    depth, i, n = 0, open_idx, len(text)
    while i < n:
        if text.startswith('"""', i):
            j = text.find('"""', i + 3)
            if j < 0:
                return -1
            i = j + 3
            continue
        c = text[i]
        if c in '"\'':
            j = i + 1
            while j < n and text[j] != c and text[j] != '\n':
                j += 2 if text[j] == '\\' else 1
            i = j + 1
            continue
        if c == '(':
            depth += 1
        elif c == ')':
            depth -= 1
            if depth == 0:
                return i + 1
        i += 1
    return -1


def extract_assert_statements(text, keep_line=None):
    """Whole assert calls in a test source, multi-line ones joined on one line with runs of whitespace collapsed.
    keep_line(start_line, end_line) filters by 1-based line range; None keeps every call."""
    out = []
    for m in ASSERT_START.finditer(text):
        end = _call_end(text, m.end() - 1)
        if end < 0:
            continue
        start_line = text.count('\n', 0, m.start()) + 1
        end_line = text.count('\n', 0, end) + 1
        if keep_line is not None and not keep_line(start_line, end_line):
            continue
        out.append(re.sub(r'\s+', ' ', text[m.start():end]).replace('( ', '(').replace(' )', ')').strip())
    return out


def _added_lines(diff):
    """1-based line numbers in the new file that a unified diff adds."""
    added, line = set(), 0
    for raw in diff.splitlines():
        h = re.match(r'^@@ -\d+(?:,\d+)? \+(\d+)(?:,\d+)? @@', raw)
        if h:
            line = int(h.group(1))
            continue
        if raw.startswith('+') and not raw.startswith('+++'):
            added.add(line)
            line += 1
        elif raw.startswith('-') and not raw.startswith('---'):
            continue
        elif line:
            line += 1
    return added


def hidden_test_asserts(repo, base, fix, test_files, limit=30, max_len=300):
    """The whole assert calls the fix added or changed in the hidden tests (multi-line calls joined), deduplicated,
    each cut to max_len characters. Exact expected strings matter, so they must survive intact."""
    out, seen = [], set()
    for t in test_files:
        src = sh(['git', 'show', f'{fix}:{t}'], repo).stdout
        added = _added_lines(sh(['git', 'diff', '-U0', base, fix, '--', t], repo).stdout)
        for stmt in extract_assert_statements(src, lambda a, b: any(x in added for x in range(a, b + 1))):
            if stmt in seen:
                continue
            seen.add(stmt)
            out.append(stmt if len(stmt) <= max_len else stmt[:max_len - 3] + '...')
            if len(out) >= limit:
                return out
    return out


def hidden_test_names(repo, base, fix, test_files):
    """@Test functions the fix added or changed: what must pass (SWE-bench's FAIL_TO_PASS, by name)."""
    names = []
    for t in test_files:
        diff = sh(['git', 'diff', base, fix, '--', t], repo).stdout
        cls = os.path.basename(t)[:-3]
        for n in re.findall(r'^\+\s*(?:@Test\s+)?fun\s+(?:`([^`]+)`|(\w+))\s*\(', diff, re.M):
            names.append(f"{cls}: {n[0] or n[1]}")
    return names


# Longest prompt build_prompt() returns before it drops optional sections (never cuts text inside a section).
PROMPT_MAX_CHARS = 20000
ASSERT_HINT_RE = re.compile(r"\n\nThe hidden tests check, among others, these assertions \(exact values matter\):\n```\w*\n.*?\n```", re.S)


def strip_assert_hints(prompt):
    """The prompt without its exact-assert section (for --no-assert-hints runs of tasks already written)."""
    return ASSERT_HINT_RE.sub('', prompt)


def build_prompt(message, interface, tests=(), lang='kotlin', asserts=(), max_chars=PROMPT_MAX_CHARS):
    msg = message.strip()
    tests_s = asserts_s = iface_s = ''
    if tests:
        tests_s = "\n\nAfter your change these tests (hidden from you now) must pass:\n" + "\n".join(f"- {t}" for t in list(tests)[:40])
    if asserts:
        # Commit messages rarely name the exact values the tests check (an error category, a message, a flag), so
        # without these a correct-looking change fails on a name it could not know. Only the assert lines go in,
        # not the setup, so the agent still has to find where and how to make them hold.
        asserts_s = ("\n\nThe hidden tests check, among others, these assertions (exact values matter):\n```" + lang + "\n"
                     + "\n".join(list(asserts)) + "\n```")
    if interface:
        iface_s = ("\n\nThe change must provide at least this interface (signatures only; hidden tests call it, "
                   f"bodies are yours to write):\n```{lang}\n" + interface + "\n```")
    # Over the limit, whole optional sections go, least important first (asserts, then the test names). The message
    # and the interface are never cut: the interface is what the hidden tests call.
    prompt = msg + tests_s + asserts_s + iface_s
    if len(prompt) > max_chars:
        asserts_s = ''
        prompt = msg + tests_s + iface_s
    if len(prompt) > max_chars:
        tests_s = ''
        prompt = msg + iface_s
    return prompt


STRING_LIT = re.compile(r'"([^"\\\n$]+)"')  # plain Kotlin string: no escapes, no templates
REQUIRED_HEAD = "\n\nRequired exact strings:\n"


def assert_literals(repo, base, fix, test_files, min_len=4):
    """String literals inside the assert calls the fix added or changed in the hidden tests (the test files are read
    from the fix commit, since tasks store only their paths), in source order, deduplicated."""
    out = []
    for t in test_files:
        src = sh(['git', 'show', f'{fix}:{t}'], repo, check=False)
        if src.returncode != 0:
            continue
        added = _added_lines(sh(['git', 'diff', '-U0', base, fix, '--', t], repo).stdout)
        for stmt in extract_assert_statements(src.stdout, lambda a, b: any(x in added for x in range(a, b + 1))):
            for lit in STRING_LIT.findall(stmt):
                if len(lit) >= min_len and lit not in out:
                    out.append(lit)
    return out


def prompt_gaps(task, repo='.'):
    """String literals the hidden tests pass into their assert calls that appear nowhere in the task's prompt (assert
    hints included: a hint is cut at 300 characters, and the whole block is dropped over PROMPT_MAX_CHARS)."""
    text = task.get('prompt') or ''
    lits = assert_literals(repo, task['base_sha'], task['fix_sha'], task.get('hidden_test_files') or [])
    return [lit for lit in lits if lit not in text]


ENUM_LABEL = re.compile(r'^[A-Z][A-Z0-9_]{3,}$')  # CRITICAL, COOLDOWN, AZURE_AI


def user_visible(lit):
    """Heuristic: a message, header or label the agent has to produce, not a fixture (a file name, an identifier, a
    code fragment, a path or a URL). Review the result by hand before it goes into a prompt."""
    if any(c in lit for c in '()[]{}<>;') or '://' in lit or lit != lit.strip():
        return False
    if ' ' in lit or any(ord(c) > 127 for c in lit) or re.search(r'[:|%·!?]', lit):
        return True
    return bool(ENUM_LABEL.match(lit))


def required_gaps(task, repo='.'):
    """prompt_gaps() narrowed to the user-visible literals: what goes into the 'Required exact strings:' section."""
    return [lit for lit in prompt_gaps(task, repo) if user_visible(lit)]


def append_required_strings(prompt, literals, max_chars=PROMPT_MAX_CHARS):
    """The prompt with a 'Required exact strings:' list appended, as many literals as fit under max_chars.
    Returns (prompt, literals that did not fit)."""
    block, kept = REQUIRED_HEAD, 0
    for lit in literals:
        item = f'- "{lit}"\n'
        if len(prompt) + len(block) + len(item) > max_chars:
            break
        block += item
        kept += 1
    if not kept:
        return prompt, list(literals)
    return prompt + block.rstrip('\n'), list(literals[kept:])


def load_tasks(directory):
    return [json.load(open(os.path.join(directory, fn))) for fn in sorted(os.listdir(directory)) if fn.endswith('.json')]


def duplicate_fix_shas(tasks):
    """fix_sha -> task ids, for each commit that more than one task names (the same commit mined twice)."""
    by_sha = {}
    for t in tasks:
        by_sha.setdefault(t.get('fix_sha'), []).append(t.get('id'))
    return {sha: ids for sha, ids in by_sha.items() if sha and len(ids) > 1}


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
    ap.add_argument('--lang', choices=('kotlin', 'rust'), default='kotlin')
    ap.add_argument('--refresh-prompts', action='store_true',
                    help='rewrite the prompts of the tasks already in --out (message + interface) and exit')
    ap.add_argument('--no-assert-hints', action='store_true',
                    help='with --refresh-prompts: leave the exact hidden-test assert lines out of the prompts')
    ap.add_argument('--check-duplicates', action='store_true',
                    help='print the commits that more than one task in --out names, and exit 1 if there are any')
    ap.add_argument('--check-prompt-gaps', action='store_true',
                    help='print each task in --out whose hidden tests assert a string literal its prompt lacks, '
                         'and exit 1 if there are any')
    a = ap.parse_args()
    repo = os.path.abspath(a.repo)
    if a.check_duplicates:
        tasks = load_tasks(a.out)
        dups = duplicate_fix_shas(tasks)
        for sha, ids in sorted(dups.items()):
            print(sha, *ids)
        print(f"{len(dups)} fix_sha shared by several tasks, {len(tasks)} tasks in {a.out}")
        sys.exit(1 if dups else 0)
    if a.check_prompt_gaps:
        tasks = load_tasks(a.out)
        gapped = 0
        for t in tasks:
            gaps = prompt_gaps(t, repo)
            if gaps:
                gapped += 1
                print(t['id'], json.dumps(gaps, ensure_ascii=False))
        print(f"{gapped} of {len(tasks)} tasks have prompt gaps in {a.out}")
        sys.exit(1 if gapped else 0)
    if a.refresh_prompts:
        if a.lang != 'kotlin':
            sys.exit('--refresh-prompts supports Kotlin tasks only')
        for fn in sorted(os.listdir(a.out)):
            if not fn.endswith('.json'):
                continue
            path = os.path.join(a.out, fn)
            t = json.load(open(path))
            msg = TRAILER.sub('', sh(['git', 'log', '-1', '--format=%B', t['fix_sha']], repo).stdout).strip()
            src = [f for f in sh(['git', 'diff-tree', '--no-commit-id', '--name-only', '--diff-filter=AM', '-r', t['fix_sha']],
                                 repo).stdout.split() if '/src/main/' in f and f.endswith('.kt')]
            iface = interface_for(repo, t['base_sha'], t['fix_sha'], src, t['hidden_test_files'])
            tests = hidden_test_names(repo, t['base_sha'], t['fix_sha'], t['hidden_test_files'])
            asserts = [] if a.no_assert_hints else hidden_test_asserts(repo, t['base_sha'], t['fix_sha'], t['hidden_test_files'])
            t['prompt'] = build_prompt(msg, iface, tests, asserts=asserts)
            t['prompt'], _ = append_required_strings(t['prompt'], required_gaps(dict(t, prompt=t['prompt']), repo))
            t['assert_hints'] = len(asserts)
            t['interface_symbols'] = iface.count('\n') + 1 if iface else 0
            with open(path, 'w') as f:
                json.dump(t, f, ensure_ascii=False, indent=2)
            print(fn, len(t['prompt']), t['interface_symbols'])
        return
    os.makedirs(a.out, exist_ok=True)
    workroot = tempfile.mkdtemp(prefix='bench-mine-')
    # --max is the total for this module: tasks already in --out count, and their commits are not re-validated.
    existing = {fn[:-5] for fn in os.listdir(a.out) if fn.endswith('.json')}
    mined = {t.get('fix_sha') for t in load_tasks(a.out)}  # a commit that already has a task is not mined again
    rust = a.lang == 'rust'
    prefix = f"rust-{crate_name(repo, a.module, a.branch)}" if rust else a.module
    kept = sum(1 for t in existing if t.startswith(f"{prefix}-"))
    found = (rust_candidates if rust else candidates)(repo, a.module, a.branch, a.max * 4)
    for c in found:
        if kept >= a.max:
            break
        if f"{prefix}-{c['fix_sha'][:10]}" in existing or c['fix_sha'] in mined:
            continue
        cmd = rust_verify_cmd(a.module, c['test_classes']) if rust else verify_cmd(a.module, c['test_classes'])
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
        tid = f"{prefix}-{c['fix_sha'][:10]}"
        iface = (rust_interface_for if rust else interface_for)(repo, c['base_sha'], c['fix_sha'], c['src_files'], c['test_files'])
        tests = (rust_hidden_test_names if rust else hidden_test_names)(repo, c['base_sha'], c['fix_sha'], c['test_files'])
        task = dict(
            id=tid, repo=a.repo_name, lang=a.lang, base_sha=c['base_sha'], fix_sha=c['fix_sha'],
            prompt=build_prompt(c['message'], iface, tests, a.lang),
            hidden_test_files=c['test_files'], verify=cmd,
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
