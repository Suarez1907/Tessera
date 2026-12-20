import contextlib
import io
import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import report  # noqa: E402


class ReportCostPerTaskTest(unittest.TestCase):
    """P2-9: cost per task divides by every task, not only the tasks that reported a cost."""

    def test_cost_per_task_uses_all_tasks(self):
        rows = [
            {'agent': 'a', 'task': 't1', 'cost_usd': 0.5, 'passed': True},
            {'agent': 'a', 'task': 't2', 'cost_usd': 1.5, 'passed': False},
            {'agent': 'a', 'task': 't3', 'passed': False},
            {'agent': 'a', 'task': 't4', 'passed': True},
        ]
        with tempfile.NamedTemporaryFile('w', suffix='.jsonl', delete=False) as f:
            f.write("\n".join(json.dumps(r) for r in rows) + "\n")
            path = f.name
        try:
            old_argv = sys.argv
            sys.argv = ['report.py', path]
            try:
                with contextlib.redirect_stdout(io.StringIO()) as out:
                    report.main()
            finally:
                sys.argv = old_argv
            line = next(l for l in out.getvalue().splitlines() if l.startswith('| a |'))
            cells = [c.strip() for c in line.split('|')]
            self.assertEqual(cells[5], '$0.50')  # 2.00 / 4 tasks
            self.assertEqual(cells[6], '$1.00')  # 2.00 / 2 solved
        finally:
            os.unlink(path)


if __name__ == '__main__':
    unittest.main()
