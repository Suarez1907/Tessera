"""python3 -m unittest bench/test_replay_trace.py"""
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(__file__))
import replay_trace as rt  # noqa: E402

EVENTS = [
    {'type': 'model_budget_routed', 'reason': 'instant_failover_429', 'ts': 1000, 'cooldownMs': 60000},
    {'type': 'model_budget_routed', 'reason': 'sticky_failover_429', 'ts': 30000},
    {'type': 'model_budget_routed', 'reason': 'sticky_failover_429', 'ts': 70000},
    {'type': 'model_budget_routed', 'reason': 'sticky_failover_429', 'ts': 90000},
    {'type': 'cache', 'inputTokens': 10000, 'cachedTokens': 0},
    {'type': 'cache', 'inputTokens': 30000, 'cachedTokens': 0},
]


class ReplayTest(unittest.TestCase):
    def test_counts_sticky_rounds_after_the_primary_cooldown(self):
        r = rt.replay(EVENTS)
        self.assertEqual(r['sticky_selections'], 3)
        self.assertEqual(r['sticky_after_primary_cooldown'], 2)
        self.assertEqual(r['input_tokens'], 40000)
        self.assertGreater(r['cache_aware_cache_hit_pct'], r['cache_hit_pct'])

    def test_cap_counts_each_round_at_most_at_the_cap(self):
        r = rt.replay(EVENTS, cap_tokens=15000)
        self.assertEqual(r['capped_input_tokens'], 25000)
        self.assertEqual(r['cap_reduction_pct'], 37.5)


if __name__ == '__main__':
    unittest.main()
