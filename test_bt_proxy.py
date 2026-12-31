"""Loopback playback proxy checks. No native BT engine is required."""
from http.client import HTTPConnection, RemoteDisconnected
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import os
from pathlib import Path
import tempfile
import threading
import time
import unittest

from bt_proxy import ProxyStream, byte_range


class Quiet(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass


class Proxy(Quiet):
    def do_GET(self):
        try:
            self.server.test.stream.serve(self)
        finally:
            self.server.test.returned.set()

    do_HEAD = do_GET


class Worker(Quiet):
    def do_GET(self):
        t = self.server.test
        t.requests.append((self.path, self.headers['Range']))
        mode, t.mode = t.mode, 'normal'
        if mode == 'stall':
            t.started.set()
            t.release.wait(5)
            return
        if mode == 'busy':
            self.send_response(503)
            self.send_header('Content-Length', '0')
            self.end_headers()
            t.started.set()
            return
        begin, end = byte_range(self.headers['Range'], len(t.data))
        self.send_response(206)
        offset = begin if mode != 'mismatch' else begin+1
        self.send_header('Content-Range', f'bytes {offset}-{end-1}/{len(t.data)}')
        self.send_header('Content-Length', str(end-begin))
        self.end_headers()
        if mode in ('cut', 'midstall'):
            self.wfile.write(t.data[begin:begin+53007])
            t.started.set()
            if mode == 'midstall':
                t.release.wait(5)
            else:
                t.finish_at = time.monotonic() + 2.1
        elif mode != 'mismatch':
            self.wfile.write(t.data[begin:end])


class ProxyTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.data = os.urandom(300123)
        self.file = Path(tmp.name, 'test.mp4')
        self.file.write_bytes(self.data)
        self.started = threading.Event()
        self.release = threading.Event()
        self.returned = threading.Event()
        self.requests = []
        self.mode = 'normal'
        self.finish_at = float('inf')
        self.front = self.start(Proxy)
        self.base = f'http://127.0.0.1:{self.start(Worker)}/hidden_key/'
        self.stream = ProxyStream(3, 'test.mp4', len(self.data), self.source)
        self.addCleanup(self.stream.close)
        self.addCleanup(self.release.set)

    def source(self):
        if not self.base:
            raise OSError('paused')
        return self.file if time.monotonic() >= self.finish_at else self.base

    def start(self, handler):
        server = ThreadingHTTPServer(('127.0.0.1', 0), handler)
        server.test = self
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        threading.Thread(target=server.serve_forever, args=(.02,), daemon=True).start()
        return server.server_port

    def request(self, value=None, method='GET'):
        conn = HTTPConnection('127.0.0.1', self.front, timeout=6)
        self.addCleanup(conn.close)
        conn.request(method, '/clip', headers={'Range': value} if value else {})
        return conn

    def test_finish_mid_range(self):
        self.mode = 'cut'
        r = self.request('bytes=1234-212345').getresponse()
        self.assertEqual(r.status, 206)
        self.assertEqual(r.getheader('Content-Range'), 'bytes 1234-212345/300123')
        self.assertEqual(r.read(128), self.data[1234:1234+128])
        self.assertEqual(r.read(), self.data[1234+128:212346])
        self.assertEqual(self.requests, [('/hidden_key/3', 'bytes=1234-212345')])
        # Future seeks should not reach the old worker after completion.
        self.assertEqual(self.request('bytes=120000-').getresponse().read(), self.data[120000:])
        self.assertEqual(len(self.requests), 1)

    def test_ranges_and_head(self):
        r = self.request('bytes=-111', 'HEAD').getresponse()
        self.assertEqual(r.status, 206)
        self.assertEqual(r.getheader('Content-Length'), '111')
        self.assertEqual(r.read(), b'')
        for invalid in ('bytes=300123-', 'bytes=-0', 'bytes=0-5,10-15', 'bytes=7-5'):
            self.assertEqual(self.request(invalid).getresponse().status, 416)
        self.assertFalse(self.requests)
        r = self.request().getresponse()
        self.assertEqual(r.status, 200)
        self.assertEqual(r.getheader('Content-Type'), 'video/mp4')
        self.assertEqual(r.read(), self.data)
        self.assertEqual(self.request('bytes=0-0').getresponse().read(), self.data[:1])
        self.assertEqual(self.request('bytes=-222').getresponse().read(), self.data[-222:])

    def test_busy_retry_and_superseded_seek(self):
        self.mode = 'busy'
        self.assertEqual(self.request('bytes=300-420').getresponse().read(), self.data[300:421])
        self.assertEqual(len(self.requests), 2)
        self.started.clear()
        self.mode = 'busy'
        old = self.request('bytes=12-')
        self.assertTrue(self.started.wait(2))
        self.assertEqual(self.request('bytes=90000-').getresponse().read(), self.data[90000:])
        with self.assertRaises((RemoteDisconnected, ConnectionResetError)):
            old.getresponse()
        time.sleep(1.1)
        self.assertEqual([r for _, r in self.requests], ['bytes=300-420']*2 + ['bytes=12-300122', 'bytes=90000-300122'])

    def test_close_waiting_for_peer(self):
        self.mode = 'stall'
        conn = self.request()
        self.assertTrue(self.started.wait(2))
        self.stream.close()
        self.assertTrue(self.returned.wait(1), 'stalled proxy did not exit')
        with self.assertRaises((RemoteDisconnected, ConnectionResetError)):
            conn.getresponse()

    def test_close_during_body(self):
        self.mode = 'midstall'
        r = self.request().getresponse()
        self.assertTrue(self.started.wait(2))
        self.assertEqual(r.read(53007), self.data[:53007])
        self.stream.close()
        self.assertTrue(self.returned.wait(1), 'body read did not stop')

    def test_invalid_origin_and_mismatched_worker_range(self):
        base = self.base
        for host in ('localhost', 'other.invalid', '127.0.0.1@other.invalid', '127.0.0.1.evil'):
            self.base = base.replace('127.0.0.1', host)
            self.assertEqual(self.request().getresponse().status, 503)
        self.base = None
        self.assertEqual(self.request().getresponse().status, 503)
        self.assertFalse(self.requests)
        self.base = base
        self.mode = 'mismatch'
        self.assertEqual(self.request('bytes=1-10').getresponse().status, 503)


if __name__ == '__main__':
    unittest.main()
