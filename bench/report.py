#!/usr/bin/env python3
"""
Turns bench results (JSONL from run.py) into a Markdown table with honest uncertainty.

Rows are configurations: an agent plus its feature-toggle set (`config` in the record, e.g. `tessera[npu=off]`;
older records without `config` use `agent`). Per row: verified tasks (hidden tests passed) with a Wilson 95% interval,
cost per task, cost per SOLVED task (total USD / number solved), median time and tokens. Then an exact paired
McNemar test of every configuration against the baseline on the tasks both ran (--all-pairs: every pair).

Usage: bench/report.py bench/results/results.jsonl [--baseline tessera] [--all-pairs] [--json] > report.md
"""
import argparse, json, math, statistics, sys
from collections import defaultdict
from itertools import combinations


def wilson(k, n, z=1.96):
    if n == 0:
        return (0.0, 0.0)
    p = k / n
    d = 1 + z * z / n
    c = p + z * z / (2 * n)
    m = z * math.sqrt(p * (1 - p) / n + z * z / (4 * n * n))
    return (max(0.0, (c - m) / d), min(1.0, (c + m) / d))


def mcnemar_exact(b, c):
    """Two-sided exact p-value for b vs c discordant pairs."""
    n = b + c
    if n == 0:
        return 1.0
    k = min(b, c)
    p = sum(math.comb(n, i) for i in range(0, k + 1)) / 2 ** n
    return min(1.0, 2 * p)


def fmt(x, f="{:.2f}"):
    return "—" if x is None else f.format(x)


def config_of(r):
    return r.get('config') or r['agent']


def verified(r):
    """verified = the hidden tests passed. Older records only have `passed`, which meant the same."""
    return bool(r['verified'] if 'verified' in r else r.get('passed'))


def load(lines):
    """Last record per (config, task) wins, so a re-run of one task replaces the earlier one."""
    by = defaultdict(dict)
    for l in lines:
        if l.strip():
            r = json.loads(l)
            by[config_of(r)][r['task']] = r
    return by


def summarize(rs):
    rs = list(rs)
    n = len(rs)
    k = sum(1 for r in rs if verified(r))
    lo, hi = wilson(k, n)
    costs = [r['cost_usd'] for r in rs if isinstance(r.get('cost_usd'), (int, float))]
    total = sum(costs) if costs else None
    secs = [r['seconds'] for r in rs if isinstance(r.get('seconds'), (int, float))]
    toks = [r['input_tokens'] for r in rs if isinstance(r.get('input_tokens'), (int, float))]
    return dict(
        tasks=n, solved=k, rate=k / n if n else 0.0, ci_low=lo, ci_high=hi,
        total_usd=total, priced=len(costs),
        cost_per_task=total / len(costs) if costs else None,
        # Every dollar spent, failed attempts included, divided by what was actually solved.
        cost_per_solved=total / k if costs and k else None,
        median_minutes=statistics.median(secs) / 60 if secs else None,
        median_input_tokens=statistics.median(toks) if toks else None,
        errors=sum(1 for r in rs if r.get('error')),
        isolation=sorted({r.get('isolation') or 'unknown' for r in rs}),
        synthetic=any(r.get('synthetic') for r in rs),
    )


def paired(a, b):
    """a, b: {task: record}. -> shared, a-only solved, b-only solved, exact McNemar p."""
    shared = set(a) & set(b)
    x = sum(1 for t in shared if verified(a[t]) and not verified(b[t]))
    y = sum(1 for t in shared if verified(b[t]) and not verified(a[t]))
    return dict(shared=len(shared), a_only=x, b_only=y, p=mcnemar_exact(x, y))


def build(by, baseline='tessera', all_pairs=False):
    summary = {c: summarize(by[c].values()) for c in sorted(by)}
    mode = 'all' if all_pairs or baseline not in by else 'baseline'
    if mode == 'all':
        pairs = [(x, y) for x, y in combinations(sorted(by), 2)]
    else:
        pairs = [(baseline, c) for c in sorted(by) if c != baseline]
    comparisons = [dict(a=x, b=y, **paired(by[x], by[y])) for x, y in pairs]
    return dict(baseline=baseline if baseline in by else None, pairs=mode, configs=summary, comparisons=comparisons)


def markdown(rep):
    out = []
    if any(s['synthetic'] for s in rep['configs'].values()):
        out += ["> **SYNTHETIC FIXTURE DATA: not a real benchmark result.**", ""]
    leaky = [c for c, s in rep['configs'].items() if 'full-history' in s['isolation']]
    if leaky:
        out += [f"> Ran with the full git history visible (could read later commits): {', '.join(leaky)}.", ""]
    out += ["Verified = the hidden tests passed after the agent stopped. Cost / solved = all USD spent / tasks solved.", "",
            "| Config | Tasks | Verified | Verified rate (95% CI) | Cost / task | Cost / solved | Median time | Median input tok | Errors |",
            "| --- | --- | --- | --- | --- | --- | --- | --- | --- |"]
    for c, s in rep['configs'].items():
        priced = "" if s['priced'] in (0, s['tasks']) else f" ({s['priced']}/{s['tasks']} priced)"
        out.append(f"| {c} | {s['tasks']} | {s['solved']} | {100 * s['rate']:.0f}% ({100 * s['ci_low']:.0f}–{100 * s['ci_high']:.0f}%) | "
                   f"{fmt(s['cost_per_task'], '${:.2f}')}{priced} | {fmt(s['cost_per_solved'], '${:.2f}')} | "
                   f"{fmt(s['median_minutes'], '{:.1f} min')} | {fmt(s['median_input_tokens'], '{:,.0f}')} | {s['errors']} |")
    out.append("")
    who = f"against the baseline `{rep['baseline']}`" if rep['pairs'] == 'baseline' else "for every pair"
    out.append(f"Paired comparison {who} on shared tasks (exact McNemar; p < 0.05 means the difference is unlikely to be luck):")
    out.append("")
    out.append("| A | B | Shared | A only solved | B only solved | p |")
    out.append("| --- | --- | --- | --- | --- | --- |")
    for x in rep['comparisons']:
        out.append(f"| {x['a']} | {x['b']} | {x['shared']} | {x['a_only']} | {x['b_only']} | {x['p']:.3f} |")
    return "\n".join(out)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('results')
    ap.add_argument('--baseline', default='tessera', help='config label to compare against, e.g. tessera')
    ap.add_argument('--all-pairs', action='store_true')
    ap.add_argument('--json', action='store_true', help='machine-readable summary instead of Markdown')
    a = ap.parse_args()
    with open(a.results) as f:
        rep = build(load(f), a.baseline, a.all_pairs)
    print(json.dumps(rep, indent=2, sort_keys=True) if a.json else markdown(rep))


if __name__ == '__main__':
    main()
