#!/usr/bin/env python3
"""
Turns bench results (JSONL from run.py) into a Markdown table with honest uncertainty:
pass rate with a Wilson 95% interval, cost per solved task, median time, tokens; and for every pair of agents an exact
McNemar test on the tasks both ran (is the difference more than luck?).

Usage: bench/report.py bench/results.jsonl [--baseline tessera] > report.md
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


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('results')
    ap.add_argument('--baseline', default='tessera')
    a = ap.parse_args()
    rows = [json.loads(l) for l in open(a.results) if l.strip()]
    last = {}
    for r in rows:
        last[(r['agent'], r['task'])] = r
    by = defaultdict(dict)
    for (ag, t), r in last.items():
        by[ag][t] = r
    out = ["| Agent | Tasks | Solved | Pass rate (95% CI) | Cost / task | Cost / solved | Median time | Median input tok | Errors |",
           "| --- | --- | --- | --- | --- | --- | --- | --- | --- |"]
    for ag in sorted(by):
        rs = list(by[ag].values())
        n = len(rs); k = sum(1 for r in rs if r.get('passed'))
        lo, hi = wilson(k, n)
        costs = [r['cost_usd'] for r in rs if isinstance(r.get('cost_usd'), (int, float))]
        total = sum(costs) if costs else None
        secs = [r['seconds'] for r in rs if isinstance(r.get('seconds'), (int, float))]
        toks = [r['input_tokens'] for r in rs if isinstance(r.get('input_tokens'), (int, float))]
        errs = sum(1 for r in rs if r.get('error'))
        out.append(f"| {ag} | {n} | {k} | {100*k/n:.0f}% ({100*lo:.0f}–{100*hi:.0f}%) | "
                   f"{fmt(total / len(costs) if costs else None, '${:.2f}')} | {fmt(total / k if costs and k else None, '${:.2f}')} | "
                   f"{fmt(statistics.median(secs) / 60 if secs else None, '{:.1f} min')} | {fmt(statistics.median(toks) if toks else None, '{:,.0f}')} | {errs} |")
    out.append("")
    out.append("Paired comparison on shared tasks (exact McNemar; p < 0.05 means the difference is unlikely to be luck):")
    out.append("")
    out.append("| A | B | Shared | A only solved | B only solved | p |")
    out.append("| --- | --- | --- | --- | --- | --- |")
    for x, y in combinations(sorted(by), 2):
        shared = set(by[x]) & set(by[y])
        b = sum(1 for t in shared if by[x][t].get('passed') and not by[y][t].get('passed'))
        c = sum(1 for t in shared if by[y][t].get('passed') and not by[x][t].get('passed'))
        out.append(f"| {x} | {y} | {len(shared)} | {b} | {c} | {mcnemar_exact(b, c):.3f} |")
    print("\n".join(out))


if __name__ == '__main__':
    main()
