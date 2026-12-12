import os, unittest

import _paths
import report

FIXTURE = os.path.join(_paths.FIXTURES, 'synthetic_results.jsonl')


class StatsTest(unittest.TestCase):
    def test_wilson(self):
        lo, hi = report.wilson(3, 5)
        self.assertAlmostEqual(lo, 0.2307, places=3)
        self.assertAlmostEqual(hi, 0.8824, places=3)
        self.assertEqual(report.wilson(0, 0), (0.0, 0.0))
        lo, hi = report.wilson(10, 10)
        self.assertAlmostEqual(hi, 1.0)
        self.assertAlmostEqual(lo, 0.7225, places=3)

    def test_mcnemar_exact(self):
        self.assertEqual(report.mcnemar_exact(0, 0), 1.0)
        self.assertAlmostEqual(report.mcnemar_exact(2, 0), 0.5)
        self.assertAlmostEqual(report.mcnemar_exact(10, 0), 2 / 1024)
        self.assertAlmostEqual(report.mcnemar_exact(6, 1), 2 * (1 + 7) / 128)
        self.assertEqual(report.mcnemar_exact(3, 3), 1.0)


class FixtureReportTest(unittest.TestCase):
    def setUp(self):
        with open(FIXTURE) as f:
            self.rep = report.build(report.load(f), baseline='fixture-tessera')

    def test_grouped_by_config(self):
        self.assertEqual(set(self.rep['configs']), {'fixture-tessera', 'fixture-tessera[npu=off]', 'fixture-legacy'})

    def test_cost_per_solved(self):
        base = self.rep['configs']['fixture-tessera']
        self.assertEqual((base['tasks'], base['solved']), (5, 3))
        self.assertAlmostEqual(base['total_usd'], 9.0)
        self.assertAlmostEqual(base['cost_per_task'], 1.8)
        self.assertAlmostEqual(base['cost_per_solved'], 3.0)
        abl = self.rep['configs']['fixture-tessera[npu=off]']
        self.assertEqual(abl['solved'], 1)
        self.assertAlmostEqual(abl['cost_per_task'], 0.8)
        self.assertAlmostEqual(abl['cost_per_solved'], 4.0)  # cheaper per task, dearer per solved task
        legacy = self.rep['configs']['fixture-legacy']
        self.assertEqual(legacy['solved'], 1)  # `passed` read as verified
        self.assertIsNone(legacy['cost_per_solved'])

    def test_paired_against_baseline(self):
        self.assertEqual(self.rep['pairs'], 'baseline')
        cmp = {c['b']: c for c in self.rep['comparisons']}
        self.assertTrue(all(c['a'] == 'fixture-tessera' for c in self.rep['comparisons']))
        x = cmp['fixture-tessera[npu=off]']
        self.assertEqual((x['shared'], x['a_only'], x['b_only']), (5, 2, 0))
        self.assertAlmostEqual(x['p'], 0.5)
        self.assertEqual(cmp['fixture-legacy']['shared'], 1)

    def test_markdown_marks_synthetic(self):
        md = report.markdown(self.rep)
        self.assertIn('SYNTHETIC FIXTURE', md)
        self.assertIn('| fixture-tessera[npu=off] | 5 | 1 |', md)
        self.assertIn('$4.00', md)

    def test_all_pairs(self):
        with open(FIXTURE) as f:
            rep = report.build(report.load(f), baseline='nope')
        self.assertEqual(rep['pairs'], 'all')
        self.assertEqual(len(rep['comparisons']), 3)


if __name__ == '__main__':
    unittest.main()
