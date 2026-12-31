"""End-to-end queue checks, using local trackers and test data only."""
import base64
import hashlib
import socket
import struct
import subprocess
import tempfile
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from unittest.mock import patch

import app
from test_magnet import bencode


class QueueTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        env = patch.multiple(app, DEST=self.root/'out', DATA=self.root/'state', jobs={}, running={})
        env.start()
        self.addCleanup(env.stop)
        app.load()

    def api(self, op, **args):
        with app.lock:
            return app.action(dict(op=op, **args))

    def wait(self, job, target, seconds=50):
        end = time.monotonic() + seconds
        while job['state'] not in (target, 'failed') and time.monotonic() < end:
            time.sleep(.1)
        if job['state'] == "active":
            self.api("pause", id=job['id'])
        self.assertEqual(job['state'], target, job)

    def test_limits(self):
        for n in [True, 0, 3, -8, 129, 256, 128.0]:
            with self.assertRaises(ValueError):
                self.api('add', urls='http://localhost/file', mode='file', count=n)
        for n in app.CONCURRENCY:
            j = app.make_job('http://localhost/file', 'auto', n)
            cmd = app.command(j, self.root)
            self.assertTrue(cmd[1].endswith('http_transfer.py'))
            self.assertEqual(cmd[cmd.index('--connections')+1], str(n))
            ftp = app.command(app.make_job('ftp://localhost/file', 'auto', n), self.root)
            self.assertLessEqual(int(ftp[ftp.index('-x')+1]), 16)

    def test_choose_torrent_and_resume(self):
        with socket.socket() as tcp:
            tcp.bind(('127.0.0.1', 0))
            port = tcp.getsockname()[1]
        peer = socket.inet_aton('127.0.0.1') + struct.pack('!H', port)
        announces = []

        class Tracker(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                if self.path == '/link.torrent':
                    body = data
                else:
                    announces.append(True)
                    body = bencode({b'interval': 60, b'peers': peer})
                self.send_response(200)
                self.send_header('Content-Length', str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        server = HTTPServer(('127.0.0.1', 0), Tracker)
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        base = f'http://127.0.0.1:{server.server_port}'
        seed = self.root / 'seed'
        (seed / 'items').mkdir(parents=True)
        a, b = b'x'*65536, b'y'*65536
        for name, content in [('a', a), ('b', b)]:
            (seed/'items'/name).write_bytes(content)
        info = {b'name': b'items', b'private': 1, b'piece length': len(a),
                b'files': [{b'length':len(a), b'path':[k]} for k in (b'a', b'b')],
                b'pieces': hashlib.sha1(a).digest() + hashlib.sha1(b).digest()}
        data = bencode({b'announce':(base+'/announce').encode(), b'info':info})
        (seed/'data.torrent').write_bytes(data)
        for local in (False, True):
            job_id = (self.api('torrent', content=base64.b64encode(data).decode(), count=128)
                      if local else self.api('add', urls=base+'/link.torrent', mode='auto', count=128, choose=True))['ids'][0]
            job = app.jobs[job_id]
            self.wait(job, 'selecting')
            self.assertEqual([f['name'] for f in self.api('files', id=job_id)['files']], ['items/a','items/b'])
            for bad in [[0], [3], [], [1.0], [True]]:
                with self.assertRaises(ValueError):
                    self.api('select', id=job_id, indices=bad)
        self.assertFalse(announces, "preview must not start a torrent")
        app.jobs.clear()
        app.load()
        proc = subprocess.Popen([str(app.ARIA2C),'--no-conf','--enable-dht=false','--enable-dht6=false',
                                 '--disable-ipv6=true','--listen-port='+str(port),'--seed-time=2',
                                 '--seed-ratio=0','--check-integrity=true','data.torrent'],
                                cwd=seed,stdout=subprocess.DEVNULL)
        self.addCleanup(proc.wait,10)
        self.addCleanup(proc.terminate)
        self.api('select', id=job_id, indices=[2])
        self.wait(app.jobs[job_id], 'finished')
        self.assertEqual(app.jobs[job_id]['size'], len(b))
        self.assertEqual((app.DEST/job_id/'items/b').read_bytes(), b)
        self.assertFalse((app.DEST/job_id/'items/a').exists())
