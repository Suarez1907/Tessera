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


if __name__ == '__main__':
    unittest.main()
