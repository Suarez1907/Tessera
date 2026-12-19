"""Replay a recorded Tessera job trace (the runner's /v2/jobs/{id}/events, one JSON object per line) and estimate
what two routing/context changes would have done to its LLM input, without calling any model.

  python3 bench/replay_trace.py trace.jsonl [--cap-tokens 15000] [--primary-cache 0.70]

- cache-aware pin (P33a): sticky_failover_429 selections made after the primary's cooldown had ended would have gone
  back to the primary, whose prompt cache hit rate is --primary-cache.
- per-turn context cap: every main-loop round with inputTokens above --cap-tokens is counted at the cap.
Only main-loop rounds (`cache` events) carry token counts; swarm sub-workers and the planner are not in them.
"""
import argparse
import json


def load(path):
    out = []
    for line in open(path, encoding='utf-8'):
        line = line.strip()
        if line.startswith('data:'):
            line = line[5:].strip()
        if not line:
            continue
        try:
            out.append(json.loads(line))
        except ValueError:
            pass
    return out


def replay(events, cap_tokens=0, primary_cache=0.70):
    rounds = [e for e in events if e.get('type') == 'cache']
    total_in = sum(int(e.get('inputTokens') or 0) for e in rounds)
    total_cached = sum(int(e.get('cachedTokens') or 0) for e in rounds)
    cooldown_end, sticky, sticky_after = 0, 0, 0
    for e in events:
        if e.get('type') != 'model_budget_routed':
            continue
        if e.get('reason') == 'instant_failover_429' and e.get('cooldownMs'):
            cooldown_end = max(cooldown_end, int(e['ts']) + int(e['cooldownMs']))
        elif e.get('reason') == 'sticky_failover_429':
            sticky += 1
            if int(e.get('ts') or 0) > cooldown_end:
                sticky_after += 1
    per_round = total_in / len(rounds) if rounds else 0
    returned_tokens = min(total_in, sticky_after * per_round)
    capped_in = sum(min(int(e.get('inputTokens') or 0), cap_tokens) if cap_tokens else int(e.get('inputTokens') or 0)
                    for e in rounds)
    return {
        'rounds': len(rounds),
        'input_tokens': total_in,
        'cached_tokens': total_cached,
        'cache_hit_pct': round(100.0 * total_cached / total_in, 1) if total_in else 0.0,
        'sticky_selections': sticky,
        'sticky_after_primary_cooldown': sticky_after,
        'cache_aware_extra_cached_tokens': int(returned_tokens * primary_cache),
        'cache_aware_cache_hit_pct': round(100.0 * (total_cached + returned_tokens * primary_cache) / total_in, 1)
        if total_in else 0.0,
        'capped_input_tokens': capped_in,
        'cap_reduction_pct': round(100.0 * (total_in - capped_in) / total_in, 1) if total_in else 0.0,
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('traces', nargs='+')
    ap.add_argument('--cap-tokens', type=int, default=0)
    ap.add_argument('--primary-cache', type=float, default=0.70)
    a = ap.parse_args()
    for t in a.traces:
        print(t, json.dumps(replay(load(t), a.cap_tokens, a.primary_cache)))


if __name__ == '__main__':
    main()
