"""Direct HTTP integration tests with an isolated, instrumented loopback origin."""
import hashlib
import io
import json
from pathlib import Path
import re
import signal
import socket
import ssl
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.error import URLError

import http_transfer as engine

MIB = 1024 * 1024
UNIT = 64 * 1024


def archive(root='manifest', *, text=False):
    """A ZIP containing a minimal binary XML fixture, without a signing key."""
    string = bytes([len(root), len(root)]) + root.encode() + b'\0'
    string += b'\0' * (-len(string) % 4)
    # The resource pool header has 28 bytes followed by one offset.
    pool = struct.pack('<HH7I', 1, 28, 32 + len(string), 1, 0, 0x100, 32, 0, 0) + string
    start = struct.pack('<HHIIiii6H', 0x102, 16, 36, 1, -1, -1, 0, 20, 20, 0, 0, 0, 0)
    end = struct.pack('<HHIIiii', 0x103, 16, 24, 2, -1, -1, 0)
    xml = pool + start + end
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, 'w', zipfile.ZIP_DEFLATED) as z:
        z.writestr('classes.dex', b'test')
        z.writestr('AndroidManifest.xml', b'<manifest/>' if text else struct.pack('<HHI', 3, 8, 8 + len(xml)) + xml)
    return buf.getvalue()


class Origin(ThreadingHTTPServer):
    request_queue_size = 256

    def __init__(self):
        super().__init__(('127.0.0.1', 0), Handler)
        self.lock = threading.Lock()
        self.idle = threading.Condition(self.lock)
        self.active = self.peak = self.sent = self.full = 0
        self.requests = []
        self.pace = 0
        self.size = 8 * MIB
        self.version = 1
        self.once = ''
        self.mode = 'normal'
        self.body = None
        self.redirect = self.disposition = self.mime = ''

    def serve_bytes(self, body):
        self.body = body
        self.size = len(body)


def sample(pos, version):
    return bytes([(pos // UNIT + 37 * version + pos // MIB) % 251])


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        s = self.server
        if s.redirect and self.path != s.redirect:
            self.send_response(302)
            self.send_header('Location', s.redirect)
            self.end_headers()
            return
        if s.mode in ('403', '429'):
            self.send_response(int(s.mode))
            self.send_header('Retry-After', '90')
            self.end_headers()
            return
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
        if s.disposition and (s.mode != 'block' or not probe):
            self.send_header('Content-Disposition', s.disposition)
        if s.mime:
            self.send_header('Content-Type', s.mime)
        if s.mode == 'modified':
            self.send_header('Last-Modified', 'Thu, 01 Jan 2026 00:00:00 GMT')
        elif s.mode != 'noetag':
            self.send_header('ETag', f'"v{version}"')
        self.send_header('Content-Length', str(last-first+1))
        self.end_headers()
        if probe:
            self.wfile.write(s.body[:1] if s.body else sample(0, version))
            return
        with s.lock:
            s.active += 1
            s.peak = max(s.active, s.peak)
        try:
            at = first
            while at <= last:
                n = min(UNIT - at % UNIT, last-at+1)
                data = s.body[at:at+n] if s.body else sample(at, version) * n
                at += n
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
            with s.idle:
                s.active -= 1
                s.idle.notify_all()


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

    def command(self, cap=8, output=None, limit=0, replace=False, sha256=''):
        argv = [sys.executable, str(engine.__file__), '--connections', str(cap),
                '--state-dir', str(self.state), '--limit', str(limit)]
        if replace:
            argv.append('--replace-url')
        if sha256:
            argv.extend(['--sha256', sha256])
        return argv + (['--output', output] if output else []) + ['--', self.url]

    def download(self, cap=8, output=None, success=True, limit=0, replace=False, sha256=''):
        result = subprocess.run(self.command(cap, output, limit, replace, sha256), cwd=self.root, timeout=45,
                                capture_output=True, text=True)
        self.assertEqual(result.returncode, 0 if success else 1, result.stderr + result.stdout[-500:])
        records = [json.loads(line[8:]) for line in result.stdout.splitlines() if line.startswith('DOGHTTP ')]
        self.assertTrue(records)
        if success:
            self.assertEqual(records[-1]['done'], self.origin.size)
            self.assertFalse((self.state/'transfer.part').exists())
            self.assertFalse((self.state/'transfer.json').exists())
            with (self.root / records[-1]['name']).open('rb') as src:
                if self.origin.body:
                    self.assertEqual(src.read(), self.origin.body)
                    return records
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

    def pause(self, background=False):
        s = self.origin
        s.pace = .015
        command = self.command(1)
        if background:
            command = [sys.executable, '-c', 'import os, signal, sys; '
                       'signal.signal(signal.SIGINT, signal.SIG_IGN); '
                       'os.execv(sys.argv[1], sys.argv[1:])', *command]
        proc = subprocess.Popen(command, cwd=self.root,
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
        # A client exit doesn't join the origin's request thread. In particular,
        # a last 64 KiB write can reach its counter after the client has exited.
        # Wait for the old stream before starting a new measurement.
        with s.idle:
            self.assertTrue(s.idle.wait_for(lambda: not s.active, timeout=3))
            self.assertEqual(s.peak, 1)
            s.requests.clear()
            s.pace = 0

    def test_resume_new_process(self):
        self.pause()
        self.assertTrue((self.state/'transfer.json').exists())
        self.download()
        self.assertGreaterEqual(min(a for a, _, _ in self.origin.requests), MIB)

    def test_pause_when_launched_in_background(self):
        self.pause(background=True)
        self.assertGreaterEqual(self.download()[-1]['resumed_bytes'], MIB)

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

    def test_names(self):
        for params, expected in [
            ("filename=old.bin; FILENAME*=UTF-8'zh'%E4%B8%AD%E6%96%87+App.apk", '中文+App.apk'),
            ("filename*=iso-8859-1''caf%E9.apk; filename=old.apk", 'café.apk'),
            ("filename*=UTF-8''%ff; filename=\"a;b.apk\"", 'a;b.apk'),
            ("filename=old.apk; filename*=UTF-8''%Q0", 'old.apk'),
            ("filename*=UTF-8''..%2F..%5Capp.apk", 'app.apk'),
            (r'filename="a\"b.mp4"', 'a_b.mp4'),
        ]:
            with self.subTest(params=params):
                self.assertEqual(engine.attachment('attachment; ' + params), expected)
        self.assertEqual(engine.clean_name(' .apk... '), 'download.apk')
        self.assertEqual(engine.clean_name('../a\u202e\nb.apk'), 'a__b.apk')
        self.assertEqual(engine.apk_name('App.APK.bin'), 'App.apk')
        self.assertEqual(engine.apk_name('App.2.0'), 'App.2.0.apk')
        long = engine.clean_name('修🐶' * 100 + '.apk')
        self.assertTrue(long.endswith('.apk'))
        self.assertLessEqual(len(long.encode()), 220)
        self.assertNotIn('�', long)

    def test_apk_redirect_and_filename(self):
        s = self.origin
        s.serve_bytes(archive())
        s.disposition = "attachment; filename=old.bin; filename*=UTF-8''%E4%BF%AE%E7%8B%97.apk"
        s.mode = 'block'
        self.assertEqual(self.download()[-1]['name'], '修狗.apk')
        s.disposition = 'attachment; filename=file.bin'
        s.redirect = '/App%20A+1.apk?token=secret'
        self.assertEqual(self.download()[-1]['name'], 'App A+1.apk')
        s.redirect = '/blob'
        self.url = self.url.replace('/data.bin', '/original.apk')
        self.assertEqual(self.download()[-1]['name'], 'original.apk')
        self.url = self.url.replace('/original.apk', '/get?filename=name.apk')
        self.assertEqual(self.download()[-1]['name'], 'name.apk')
        s.mode = 'plain'
        self.assertEqual(self.download(output='我的应用')[-1]['name'], '我的应用.apk')

    def test_package_detection_and_collision(self):
        s = self.origin
        s.serve_bytes(archive())
        self.assertEqual(self.download()[-1]['name'], 'data.apk')
        self.assertTrue(engine.is_apk(self.root/'data.apk'))
        self.assertEqual(self.download(success=False)[-1]['error_kind'], 'storage')
        self.assertEqual((self.root/'data.apk').read_bytes(), s.body)
        s.mime = engine.APK_MIME.upper() + '; charset=binary'
        self.assertEqual(self.download(output='other.bin')[-1]['name'], 'other.apk')
        s.mime = ''
        self.assertEqual(self.download(output='bundle.apks')[-1]['name'], 'bundle.apks')

    def test_invalid_package_is_never_published_or_resumed(self):
        s = self.origin
        for i, body in enumerate([archive('resources'), archive(text=True), b'<html>login</html>', b'PK\x03\x04']):
            with self.subTest(i=i):
                s.serve_bytes(body)
                s.mime = ''
                name = f'archive{i}.bin'
                self.assertEqual(self.download(output=name)[-1]['name'], name)
                self.assertFalse(engine.is_apk(self.root/name))
                s.mime = engine.APK_MIME
                record = self.download(success=False)[-1]
                self.assertEqual(record['error_kind'], 'content')
                self.assertFalse(record['retryable'])
                self.assertFalse((self.root/'data.apk').exists())
                self.assertFalse((self.state/'transfer.json').exists())
                self.assertEqual((self.state/'transfer.part').stat().st_size, 0)

    def test_rate_limit_shared_across_connections(self):
        s = self.origin
        s.size = 2 * MIB
        for mode, cap in [('plain', 1), ('normal', 1), ('normal', 8)]:
            with self.subTest(mode=mode, cap=cap):
                s.mode = mode
                start = time.monotonic()
                records = self.download(cap, f'{mode}{cap}.dat', limit=MIB)
                elapsed = time.monotonic() - start
                peak = max(r['peers'] for r in records)
                print(f'\n{mode}, {peak} connections at 1 MiB/s total: {s.size/MIB:.1f} MiB in {elapsed:.3f}s')
                self.assertEqual(records[-1]['speed_limit'], MIB)
                self.assertEqual(peak > 1, cap > 1)
                self.assertGreaterEqual(elapsed, 1.90)
                self.assertLess(elapsed, 5)

    def test_verify_before_publish(self):
        data = b'known content' * 90000
        self.origin.serve_bytes(data)
        expected = hashlib.sha256(data).hexdigest()
        for mode in ('normal', 'plain'):
            with self.subTest(mode=mode):
                name = mode+'.dat'
                self.origin.mode = mode
                failure = self.download(output=name, sha256='0'*64, success=False)[-1]
                self.assertIn('SHA-256', failure['error'])
                self.assertFalse(failure['retryable'])
                self.assertFalse((self.root/name).exists())
                self.assertFalse((self.state/'transfer.json').exists())
                self.assertEqual((self.state/'transfer.part').stat().st_size, 0)
                result = self.download(output=name, sha256=expected.upper())[-1]
                self.assertTrue(result['verified'])
                self.assertEqual(result['resumed_bytes'], 0)
        self.assertEqual(self.download(sha256='wrong', success=False)[-1]['error_kind'], 'invalid')

    def test_live_rate_change(self):
        self.state.mkdir()
        config = self.state/'speed.limit'
        config.write_text(str(UNIT))
        proc = subprocess.Popen(self.command(8), cwd=self.root,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        try:
            start = time.monotonic()
            time.sleep(.8)
            self.assertIsNone(proc.poll())
            tmp = self.state/'speed.tmp'
            tmp.write_text('0')
            tmp.replace(config)
            output, stderr = proc.communicate(timeout=5)
            self.assertEqual(proc.returncode, 0, stderr)
            self.assertLess(time.monotonic() - start, 5)
            records = [json.loads(line[8:]) for line in output.splitlines()]
            self.assertTrue(any(r['speed_limit'] == UNIT and 0 < r['done'] < UNIT for r in records))
            self.assertEqual(records[-1]['speed_limit'], 0)
            self.assertEqual(records[-1]['done'], self.origin.size)
        finally:
            if proc.poll() is None:
                proc.kill()
                proc.communicate()

    def test_signed_url_refresh(self):
        base = self.url
        self.url = base + '?ticket=old-marker&id=42&Expires=1000&X-Amz-Signature=first'
        self.pause()
        self.assertNotIn('old-marker', (self.state/'transfer.json').read_text())
        self.url = base + '?id=42&x-amz-signature=second&TICKET=new-marker&expires=2000'
        self.origin.sent = 0
        records = self.download(replace=True)
        resumed = records[-1]['resumed_bytes']
        self.assertGreaterEqual(resumed, MIB)
        self.assertEqual(self.origin.sent, self.origin.size - resumed)
        self.assertGreaterEqual(min(a for a, _, _ in self.origin.requests), MIB)
        self.assertNotIn('new-marker', str(records))

    def test_untrusted_link_replacements_restart(self):
        base = self.url
        for case in ['other-path', 'new-id', 'last-modified', 'etag-changed', 'unauthorized']:
            with self.subTest(case=case):
                s = self.origin
                s.mode = 'modified' if case == 'last-modified' else 'normal'
                s.sent = s.peak = 0
                self.url = base + '?id=1&token=old'
                self.pause()
                if case == 'etag-changed':
                    s.version += 1
                if case == 'other-path':
                    self.url = self.url.replace('/data.bin', '/other.bin')
                if case == 'new-id':
                    self.url = self.url.replace('id=1', 'id=2')
                self.url = self.url.replace('token=old', 'token=new')
                records = self.download(output=case, replace=case != 'unauthorized')
                self.assertEqual(records[-1]['resumed_bytes'], 0)
                self.assertIn('重新下载', records[-1]['warning'])
                self.assertEqual(min(a for a, _, _ in s.requests), 0)

    def test_checkpoint_isolation(self):
        outside = self.root/'other'
        outside.mkdir()
        self.state.symlink_to(outside)
        self.assertEqual(self.download(success=False)[-1]['error_kind'], 'storage')
        self.assertFalse(list(outside.iterdir()))
        self.state.unlink()
        self.state.mkdir()
        keep = outside/'keep'
        keep.write_bytes(b'keep')
        (self.state/'transfer.tmp').symlink_to(keep)
        self.assertEqual(self.download(success=False)[-1]['error_kind'], 'storage')
        self.assertEqual(keep.read_bytes(), b'keep')

    def test_errors_do_not_echo_urls_or_paths(self):
        self.url += '?secret=local-marker'
        for mode, kind, retry in [('403', 'http', False), ('429', 'http', True), ('plain', 'invalid', False)]:
            with self.subTest(mode=mode):
                self.origin.mode = mode
                records = self.download(output='/tmp/local-marker' if mode == 'plain' else None,
                                        success=False)
                self.assertEqual(records[-1]['error_kind'], kind)
                self.assertEqual(records[-1]['retryable'], retry)
                self.assertEqual(records[-1]['retry_after'], 90 if mode=='429' else 0)
                self.assertNotIn('local-marker', str(records))
                self.assertNotIn('127.0.0.1', str(records))
        cases = [(URLError(socket.gaierror()), True), (TimeoutError(), True),
                 (URLError(ssl.SSLCertVerificationError()), False)]
        for exc, retry in cases:
            with self.assertRaises(engine.Failure) as problem:
                engine.retry_delay(exc, engine.RETRIES)
            self.assertEqual(problem.exception.kind, 'network')
            self.assertEqual(problem.exception.retryable, retry)


if __name__ == '__main__':
    unittest.main()
