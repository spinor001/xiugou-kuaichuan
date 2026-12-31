"""Direct HTTP integration tests with an isolated, instrumented loopback origin."""
import json
from pathlib import Path
import re
import signal
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import http_transfer as engine

MIB = 1024 * 1024
UNIT = 64 * 1024


class Origin(ThreadingHTTPServer):
    request_queue_size = 256

    def __init__(self):
        super().__init__(('127.0.0.1', 0), Handler)
        self.lock = threading.Lock()
        self.active = self.peak = self.sent = self.full = 0
        self.requests = []
        self.pace = 0
        self.size = 8 * MIB
        self.version = 1
        self.once = ''
        self.mode = 'normal'


def sample(pos, version):
    return bytes([(pos // UNIT + 37 * version + pos // MIB) % 251])


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        s = self.server
        version = s.version
        header = self.headers.get('Range')
        if header and s.mode != 'plain':
            first, last = map(int, re.fullmatch(r'bytes=(\d+)-(\d+)', header).groups())
            probe = first == last == 0
            if not probe:
                with s.lock:
                    s.requests.append((first, last, self.headers.get('If-Range')))
                    if last == s.size-1 and s.once:
                        fault, s.once = s.once, ''
                    else:
                        fault = ''
                if fault == '503':
                    self.send_error(503)
                    return
                if fault == 'changed':
                    s.version += 1
                    version = s.version
            self.send_response(206)
            advertised = first + 1 if not probe and s.mode == 'wrong' else first
            self.send_header('Content-Range', f'bytes {advertised}-{last}/{s.size}')
        else:
            probe = False
            fault = ''
            first, last = 0, s.size-1
            with s.lock:
                s.full += 1
            self.send_response(200)
        if s.mode == 'name':
            self.send_header('Content-Disposition', 'attachment; filename="../../outside.bin"')
        if s.mode == 'modified':
            self.send_header('Last-Modified', 'Thu, 01 Jan 2026 00:00:00 GMT')
        elif s.mode != 'noetag':
            self.send_header('ETag', f'"v{version}"')
        self.send_header('Content-Length', str(last-first+1))
        self.end_headers()
        if probe:
            self.wfile.write(sample(0, version))
            return
        with s.lock:
            s.active += 1
            s.peak = max(s.active, s.peak)
        try:
            for at in range(first, last+1, UNIT):
                data = sample(at, version) * min(UNIT, last-at+1)
                if s.pace:
                    time.sleep(s.pace)
                self.wfile.write(data)
                with s.lock:
                    s.sent += len(data)
                if fault == 'truncated':
                    break
        except ConnectionError:
            pass
        finally:
            with s.lock:
                s.active -= 1


class AdaptiveHTTP(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.state = self.root / '.parts'
        self.origin = Origin()
        threading.Thread(target=self.origin.serve_forever, args=(.05,), daemon=True).start()
        self.addCleanup(self.origin.server_close)
        self.addCleanup(self.origin.shutdown)
        self.url = f'http://127.0.0.1:{self.origin.server_port}/data.bin'

    def command(self, cap=8, output=None):
        argv = [sys.executable, str(engine.__file__), '--connections', str(cap),
                '--state-dir', str(self.state)]
        return argv + (['--output', output] if output else []) + ['--', self.url]

    def download(self, cap=8, output=None, success=True):
        result = subprocess.run(self.command(cap, output), cwd=self.root, timeout=45,
                                capture_output=True, text=True)
        self.assertEqual(result.returncode, 0 if success else 1, result.stderr + result.stdout[-500:])
        records = [json.loads(line[8:]) for line in result.stdout.splitlines() if line.startswith('DOGHTTP ')]
        self.assertTrue(records)
        if success:
            self.assertEqual(records[-1]['done'], self.origin.size)
            self.assertFalse((self.state/'transfer.part').exists())
            self.assertFalse((self.state/'transfer.json').exists())
            with (self.root / records[-1]['name']).open('rb') as src:
                for at in range(0, self.origin.size, UNIT):
                    self.assertTrue(src.read(UNIT) == sample(at, self.origin.version)
                                    * min(UNIT, self.origin.size-at), f'wrong data at {at}')
                self.assertFalse(src.read(1))
        return records

    def test_adaptive_peak(self):
        s = self.origin
        s.size = 256 * MIB
        s.pace = .105
        records = self.download(128)
        print(f'\nDesktop HTTP, {s.size//MIB} MiB, origin peak {s.peak} active responses', flush=True)
        self.assertLess(records[0]['limit'], 128)
        self.assertEqual(max(r['limit'] for r in records), 128)
        self.assertEqual(max(r['peers'] for r in records), 128)
        self.assertEqual(s.peak, 128)
        self.assertEqual(s.sent, s.size)
        self.assertEqual(s.full, 0)

    def test_retry_without_redownloading_other_parts(self):
        for fault in ['503', 'truncated']:
            with self.subTest(fault=fault):
                s = self.origin
                s.once = fault
                s.sent = 0
                s.requests.clear()
                records = self.download(output=f'{fault}.bin')
                self.assertEqual(records[-1]['retries'], 1)
                self.assertEqual(s.sent, s.size)
                self.assertEqual(s.full, 0)
                self.assertEqual(len(s.requests), 9)
                self.assertEqual(sum(end == s.size-1 for _, end, _ in s.requests), 2)
                self.assertTrue(all(tag == '"v1"' for _, _, tag in s.requests))
                self.assertTrue(any(r['retries'] and r['limit'] < 8 for r in records))

    def pause(self):
        s = self.origin
        s.pace = .015
        proc = subprocess.Popen(self.command(1), cwd=self.root,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        try:
            deadline = time.monotonic()+8
            while s.sent < 2 * MIB and time.monotonic() < deadline:
                time.sleep(.03)
            self.assertGreaterEqual(s.sent, 2 * MIB)
            proc.send_signal(signal.SIGINT)
            stdout, stderr = proc.communicate(timeout=3)
            self.assertEqual(proc.returncode, 130, stderr + stdout)
        finally:
            if proc.poll() is None:
                proc.kill()
                proc.communicate()
        self.assertFalse((self.root/'data.bin').exists())
        self.assertTrue((self.state/'transfer.part').exists())
        self.assertTrue(s.peak == 1)
        s.requests.clear()
        s.pace = 0

    def test_resume_new_process(self):
        self.pause()
        self.assertTrue((self.state/'transfer.json').exists())
        self.download()
        self.assertGreaterEqual(min(a for a, _, _ in self.origin.requests), MIB)

    def test_abrupt_exit_retains_durable_checkpoint(self):
        s = self.origin
        s.pace = .035
        self.url += '?key=local-marker'
        ledger = self.state / 'transfer.json'
        proc = subprocess.Popen(self.command(1), cwd=self.root,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        try:
            deadline = time.monotonic()+8
            while not ledger.exists() and time.monotonic() < deadline:
                time.sleep(.04)
        finally:
            proc.kill()
            stdout, _ = proc.communicate(timeout=3)
        self.assertNotIn('local-marker', stdout)
        self.assertNotIn('local-marker', ledger.read_text())
        self.assertFalse((self.root/'data.bin').exists())
        s.requests.clear()
        s.pace = 0
        self.download()
        self.assertGreater(min(a for a, _, _ in s.requests), 0)

    def test_bad_prefix_only_restarts_damaged_range(self):
        self.origin.mode = 'modified'
        self.pause()
        with (self.state/'transfer.part').open('r+b') as part:
            part.write(b'corrupt')
        self.download()
        starts = [a for a, _, _ in self.origin.requests]
        self.assertIn(0, starts)
        self.assertNotIn(MIB, starts)
        self.assertTrue(all(tag == 'Thu, 01 Jan 2026 00:00:00 GMT'
                            for _, _, tag in self.origin.requests))

    def test_source_changed_mid_transfer(self):
        self.origin.once = 'changed'
        self.download()
        self.assertEqual(self.origin.version, 2)
        self.assertEqual(self.origin.full, 1)

    def test_change_validator(self):
        self.pause()
        self.origin.version += 1
        self.download()
        self.assertEqual(min(a for a, _, _ in self.origin.requests), 0)

    def test_missing_validator_restarts(self):
        self.origin.mode = 'noetag'
        self.pause()
        self.origin.version += 1
        self.download()
        self.assertEqual(min(a for a, _, _ in self.origin.requests), 0)

    def test_fallback(self):
        for mode in ['plain', 'wrong']:
            self.origin.mode = mode
            self.origin.full = 0
            self.download(output=mode+'.bin')
            self.assertEqual(self.origin.full, 1)

    def test_safe_filename_and_no_overwrite(self):
        self.origin.mode = 'name'
        self.assertEqual(self.download()[-1]['name'], 'outside.bin')
        self.origin.version += 1
        self.assertIn('同名', self.download(success=False)[-1]['error'])
        self.assertEqual((self.root/'outside.bin').read_bytes()[:1], sample(0, 1))


if __name__ == '__main__':
    unittest.main()
