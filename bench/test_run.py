"""Unit tests for bench/run.py's Tessera path against a fake runner: python3 -m unittest discover -s bench -p 'test_*.py'"""
import json
import os
import sys
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import run as rb  # noqa: E402
from mine_tasks import strip_assert_hints  # noqa: E402

TASK = dict(id='core-test', repo='o/r', prompt='Do the thing.', verify='true', base_sha='a' * 40, fix_sha='b' * 40,
            hidden_test_files=[])


class FakeRunner:
    """POST /v2/jobs returns a job id; GET .../events replays `frames` and then either ends or stalls; POST .../control
    records what it was sent."""

    def __init__(self, frames, stall=False):
        self.frames, self.stall, self.controls = frames, stall, []
        self.stop = threading.Event()
        runner = self

        class H(BaseHTTPRequestHandler):
            protocol_version = 'HTTP/1.0'

            def log_message(self, *a):
                pass

            def _json(self, obj):
                data = json.dumps(obj).encode()
                self.send_response(200)
                self.send_header('Content-Type', 'application/json')
                self.send_header('Content-Length', str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_POST(self):
                n = int(self.headers.get('Content-Length') or 0)
                body = self.rfile.read(n).decode() if n else ''
                if self.path == '/v2/jobs':
                    return self._json({'jobId': 'job1'})
                if self.path == '/v2/jobs/job1/control':
                    runner.controls.append((self.path, json.loads(body or '{}')))
                    return self._json({'ok': True})
                self.send_response(404)
                self.end_headers()

            def do_GET(self):
                self.send_response(200)
                self.send_header('Content-Type', 'text/event-stream')
                self.end_headers()
                for f in runner.frames:
                    self.wfile.write(f.encode())
                self.wfile.flush()
                if runner.stall:
                    runner.stop.wait(10)  # hold the stream open without sending anything more

        self.server = ThreadingHTTPServer(('127.0.0.1', 0), H)
        self.server.daemon_threads = True
        self.url = f'http://127.0.0.1:{self.server.server_address[1]}'
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def close(self):
        self.stop.set()
        self.server.shutdown()
        self.server.server_close()


def frame(event, data):
    return f'event: {event}\ndata: {json.dumps(data)}\n\n'


class TesseraRunTest(unittest.TestCase):
    def setUp(self):
        self._env = dict(os.environ)
        self.patch = getattr(rb, 'SSE_SOCKET_TIMEOUT')

    def tearDown(self):
        os.environ.clear()
        os.environ.update(self._env)
        rb.SSE_SOCKET_TIMEOUT = self.patch

    def _run(self, runner, timeout):
        os.environ['TESSERA_VPS_URL'] = runner.url
        os.environ['TESSERA_VPS_TOKEN'] = 'tok'
        return rb.run_tessera(TASK, timeout, repo='.')

    def test_stalled_stream_is_cancelled_at_the_wall_clock_limit(self):
        runner = FakeRunner([frame('turn', {'n': 1})], stall=True)
        try:
            t0 = time.time()
            meta = self._run(runner, timeout=1)
            elapsed = time.time() - t0
        finally:
            runner.close()
        self.assertEqual(meta['agent_exit'], 'timeout')
        self.assertLess(elapsed, 5, 'the bench must stop near --timeout, not wait for the server')
        self.assertEqual(runner.controls, [('/v2/jobs/job1/control', {'action': 'cancel'})])

    def test_a_job_stopped_at_the_limit_still_reports_its_prompt_tokens(self):
        frames = [
            frame('turn', {'n': 1}),
            frame('cache', {'inputTokens': 1000, 'cachedTokens': 600}),
            frame('cache', {'inputTokens': 3000, 'cachedTokens': 2400}),
        ]
        runner = FakeRunner(frames, stall=True)
        try:
            meta = self._run(runner, timeout=1)
        finally:
            runner.close()
        self.assertEqual(meta['input_tokens'], 4000)
        self.assertEqual(meta['cached_tokens'], 3000)
        self.assertEqual(meta['llm_calls'], 2)
        self.assertTrue(meta['cost_partial'])

    def test_final_telemetry_wins_over_per_call_tokens(self):
        rb.SSE_SOCKET_TIMEOUT = 5
        frames = [
            frame('cache', {'inputTokens': 1000, 'cachedTokens': 600}),
            frame('telemetry', {'estimatedUsd': 0.5, 'inputTokens': 9000, 'outputTokens': 100, 'cachedTokens': 5000}),
            frame('completed', {'terminal': True}),
        ]
        runner = FakeRunner(frames)
        try:
            meta = self._run(runner, timeout=30)
        finally:
            runner.close()
        self.assertEqual(meta['input_tokens'], 9000)
        self.assertEqual(meta['cost_usd'], 0.5)
        self.assertFalse(meta['cost_partial'])

    def test_agent_seconds_runs_from_first_worker_event_to_eval_result(self):
        rb.SSE_SOCKET_TIMEOUT = 5
        frames = [
            frame('worker_start', {'ts': 1_000_000}),       # ms epoch
            frame('turn', {'ts': 1_030_000}),
            frame('eval_result', {'ts': 1_090_000, 'passed': True, 'failedTests': []}),  # verify finished later
            frame('completed', {'terminal': True}),
        ]
        runner = FakeRunner(frames)
        try:
            meta = self._run(runner, timeout=30)
        finally:
            runner.close()
        self.assertEqual(meta['agent_seconds'], 90.0)
        self.assertTrue(meta['passed_remote'])
        self.assertIsNotNone(meta['seconds'])
        self.assertEqual(runner.controls, [], 'a finished job is not cancelled')

    def test_agent_seconds_falls_back_to_receive_time_without_timestamps(self):
        rb.SSE_SOCKET_TIMEOUT = 5
        frames = [frame('worker_start', {}), frame('eval_result', {'passed': False})]
        runner = FakeRunner(frames)
        try:
            meta = self._run(runner, timeout=30)
        finally:
            runner.close()
        self.assertIsNotNone(meta['agent_seconds'])
        self.assertGreaterEqual(meta['agent_seconds'], 0.0)
        self.assertLess(meta['agent_seconds'], meta['seconds'] + 0.01)


class AssertHintsTest(unittest.TestCase):
    PROMPT = ("Fix it.\n\nAfter your change these tests (hidden from you now) must pass:\n- T: x\n\n"
              "The hidden tests check, among others, these assertions (exact values matter):\n```kotlin\n"
              "assertEquals(\"a\", f())\n```\n\nThe change must provide at least this interface:\n```kotlin\nfun f(): String\n```")

    def test_strip_removes_only_the_assert_section(self):
        out = strip_assert_hints(self.PROMPT)
        self.assertNotIn('assertEquals', out)
        self.assertNotIn('among others', out)
        self.assertIn('- T: x', out)
        self.assertIn('fun f(): String', out)

    def test_prompt_without_asserts_is_unchanged(self):
        plain = "Fix it.\n\nThe change must provide at least this interface:\n```kotlin\nfun f()\n```"
        self.assertEqual(strip_assert_hints(plain), plain)


class SetAndRepeatTest(unittest.TestCase):
    """The CLI end to end: a throwaway repo, three tasks, and the noop agent (no keys, no network)."""

    def setUp(self):
        import subprocess
        import tempfile
        self.d = tempfile.mkdtemp()
        self.repo = os.path.join(self.d, 'repo')
        self.tasks = os.path.join(self.d, 'tasks')
        self.out = os.path.join(self.d, 'results.jsonl')
        os.makedirs(self.repo)
        os.makedirs(self.tasks)
        git = lambda *a: subprocess.run(['git', *a], cwd=self.repo, check=True, capture_output=True)
        git('init', '-q')
        git('config', 'user.email', 't@t')
        git('config', 'user.name', 't')
        open(os.path.join(self.repo, 'README'), 'w').write('base\n')
        git('add', '.')
        git('commit', '-qm', 'base')
        self.base = subprocess.run(['git', 'rev-parse', 'HEAD'], cwd=self.repo, capture_output=True, text=True,
                                   check=True).stdout.strip()
        for tid in ('demo-a', 'demo-b', 'demo-c'):
            with open(os.path.join(self.tasks, tid + '.json'), 'w') as f:
                json.dump(dict(id=tid, base_sha=self.base, fix_sha=self.base, prompt='p', verify='true',
                               hidden_test_files=[], difficulty=1), f)

    def tearDown(self):
        import shutil
        shutil.rmtree(self.d, ignore_errors=True)

    def _cli(self, *extra):
        import subprocess
        import sys
        cmd = [sys.executable, os.path.join(os.path.dirname(os.path.abspath(__file__)), 'run.py'),
               '--repo', self.repo, '--tasks', self.tasks, '--agents', 'noop', '--out', self.out, *extra]
        return subprocess.run(cmd, capture_output=True, text=True, timeout=300)

    def _rows(self):
        if not os.path.exists(self.out):
            return []
        return [json.loads(l) for l in open(self.out) if l.strip()]

    def _set_file(self, text):
        path = os.path.join(self.d, 'set.txt')
        open(path, 'w').write(text)
        return path

    def test_set_limits_the_run_to_listed_ids_in_file_order(self):
        r = self._cli('--set', self._set_file('demo-c\n\ndemo-a  # the first one\ndemo-c\n'))
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual([(row['task'], row['run_index']) for row in self._rows()], [('demo-c', 1), ('demo-a', 1)])

    def test_set_with_an_unknown_id_fails_before_anything_runs(self):
        r = self._cli('--set', self._set_file('demo-a\ndemo-zz\n'))
        self.assertNotEqual(r.returncode, 0)
        self.assertIn('demo-zz', r.stderr)
        self.assertEqual(self._rows(), [])

    def test_repeat_runs_each_task_n_times_with_run_index(self):
        r = self._cli('--set', self._set_file('demo-a\ndemo-b\n'), '--repeat', '3')
        self.assertEqual(r.returncode, 0, r.stderr)
        rows = self._rows()
        self.assertEqual(sorted((row['task'], row['run_index']) for row in rows),
                         sorted((t, k) for t in ('demo-a', 'demo-b') for k in (1, 2, 3)))

    def test_repeat_default_is_one_run_with_run_index_1(self):
        r = self._cli('--set', self._set_file('demo-b\n'))
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual([row['run_index'] for row in self._rows()], [1])

    def test_rerun_with_a_higher_repeat_only_adds_the_missing_runs(self):
        self.assertEqual(self._cli('--set', self._set_file('demo-a\n'), '--repeat', '2').returncode, 0)
        self.assertEqual(self._cli('--set', self._set_file('demo-a\n'), '--repeat', '3').returncode, 0)
        self.assertEqual(sorted(row['run_index'] for row in self._rows()), [1, 2, 3])

    def test_repeat_must_be_at_least_one(self):
        r = self._cli('--set', self._set_file('demo-a\n'), '--repeat', '0')
        self.assertNotEqual(r.returncode, 0)
        self.assertEqual(self._rows(), [])


if __name__ == '__main__':
    unittest.main()


class ParseCodexJsonlTest(unittest.TestCase):
    """P2-9: per-turn usage is summed; a running total counts once."""

    def test_per_turn_usage_is_summed(self):
        stream = "\n".join([
            json.dumps({"type": "turn.completed", "usage": {"input_tokens": 100, "output_tokens": 10, "cached_input_tokens": 40}}),
            json.dumps({"type": "turn.completed", "usage": {"input_tokens": 150, "output_tokens": 20, "cached_input_tokens": 90}}),
        ])
        got = rb.parse_codex_jsonl(stream)
        self.assertEqual((got['input_tokens'], got['output_tokens'], got['cached_tokens']), (250, 30, 130))

    def test_running_total_counts_its_largest_value_once(self):
        stream = "\n".join([
            json.dumps({"msg": {"info": {"total_token_usage": {"input_tokens": 100, "output_tokens": 10}}}}),
            json.dumps({"msg": {"info": {"total_token_usage": {"input_tokens": 250, "output_tokens": 30}}}}),
            "not json",
        ])
        got = rb.parse_codex_jsonl(stream)
        self.assertEqual((got['input_tokens'], got['output_tokens'], got['cached_tokens']), (250, 30, None))
