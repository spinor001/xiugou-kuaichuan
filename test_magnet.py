"""Offline integration test with a local DHT responder and a real aria2 seeder."""
import hashlib
import re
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
from urllib.parse import unquote_to_bytes

import app


def bencode(value):
    if isinstance(value, int):
        return b'i%d' % value + b'e'
    if isinstance(value, bytes):
        return b'%d:' % len(value) + value
    if isinstance(value, list):
        return b'l' + b''.join(map(bencode, value)) + b'e'
    return b'd' + b''.join(bencode(k) + bencode(v) for k, v in sorted(value.items())) + b'e'


class Magnet(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        env = patch.multiple(app, DEST=self.root/'downloads', DATA=self.root/'state', jobs={}, running={})
        env.start()
        self.addCleanup(env.stop)
        app.load()
        self.content = bytes(range(256))*256
        self.info = {b'name': b'test.bin', b'length': len(self.content), b'piece length': len(self.content),
                     b'pieces': hashlib.sha1(self.content).digest()}
        self.digest = hashlib.sha1(bencode(self.info)).digest()
        self.uri = 'magnet:?xt=urn:btih:' + self.digest.hex()

    def test_consent(self):
        with self.assertRaises(ValueError):
            app.make_job("magnet:?xt=urn:btih:abc", "auto", 8)
        for extra in (True, False):
            j = app.make_job(self.uri, 'auto', 8)
            j['extra'] = extra
            argv = app.command(j, self.root)
            self.assertEqual(any(a.startswith('--bt-tracker=') for a in argv), extra)
        for suffix in ('&tr=https%3A%2F%2Fexample.org', '&x.pe=localhost', '&ws=https://example.org', '&tr.1=private'):
            self.assertFalse(app.trackerless(self.uri+suffix))
            with self.assertRaises(ValueError):
                app.action(dict(op='add', urls=self.uri+suffix, mode='auto', count=8, extra=True))

    def run_job(self, endpoint, extra=False, choose=False, stream=False):
        with app.lock, patch.object(app,'ROUTERS',(endpoint,)):
            app.action(dict(op='add', urls=self.uri, mode='auto', count=8, extra=extra, choose=choose, stream=stream))
            job = next(iter(app.jobs.values()))
        deadline = time.monotonic()+60
        while job['state'] in ('active','stopping') and time.monotonic()<deadline:
            time.sleep(.1)
        if job['state']=='active':
            with app.lock:
                app.pause(job)
            self.fail('aria2 did not finish in 60s')
        return job

    def test_metadata_timeout(self):
        with socket.socket(socket.AF_INET,socket.SOCK_DGRAM) as silent:
            silent.bind(('127.0.0.1',0))
            with patch.object(app,'METADATA_SECONDS',4):
                j=self.run_job('127.0.0.1:%d'%silent.getsockname()[1])
            self.assertEqual(j['state'],'failed')
            self.assertIn('UDP',j['error'])
            self.assertEqual(j['done'],0)

    def start_seed(self):
        seed=self.root/'seed'
        seed.mkdir()
        (seed/'test.bin').write_bytes(self.content)
        (seed/'test.torrent').write_bytes(bencode({b'info': self.info}))
        with socket.socket() as tcp:
            tcp.bind(('127.0.0.1',0))
            port=tcp.getsockname()[1]
        proc=subprocess.Popen([str(app.ARIA2C),'--no-conf','--enable-dht=false','--enable-dht6=false',
                               '--disable-ipv6=true','--listen-port='+str(port),'--seed-time=2',
                               '--seed-ratio=0','--check-integrity=true','test.torrent'],
                              cwd=seed,stdout=subprocess.DEVNULL)
        self.addCleanup(proc.wait,10)
        self.addCleanup(proc.terminate)
        return socket.inet_aton('127.0.0.1') + struct.pack('!H',port)

    def test_optional_tracker_without_dht(self):
        self.tracker_download(False)

    def test_cache_metadata_and_select(self):
        self.tracker_download(True)

    def test_magnet_metadata_to_stream_worker(self):
        # Use an explicit loopback tracker for both engines. No public DHT or fallback tracker.
        self.info[b'private'] = 1
        self.digest = hashlib.sha1(bencode(self.info)).digest()
        self.uri = 'magnet:?xt=urn:btih:' + self.digest.hex()
        self.tracker_download(False, stream=True)

    def tracker_download(self, choose, stream=False):
        peer = self.start_seed()
        requests = []

        class Tracker(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass
            def do_GET(self):
                requests.append(unquote_to_bytes(self.path))
                body = bencode({b'interval': 60, b'peers': peer})
                self.send_response(200)
                self.send_header('Content-Length', str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as silent, HTTPServer(('127.0.0.1',0),Tracker) as server:
            silent.bind(('127.0.0.1',0))
            threading.Thread(target=server.serve_forever,daemon=True).start()
            try:
                local = 'http://127.0.0.1:%d/announce' % server.server_port
                with patch.object(app,'TRACKERS',(local,)):
                    endpoint = '127.0.0.1:%d'%silent.getsockname()[1]
                    if stream:
                        self.uri += '&tr='+local
                    job = self.run_job(endpoint, extra=not stream, choose=choose, stream=stream)
                    if choose:
                        self.assertEqual(job['state'], 'selecting', job)
                        self.assertFalse((app.DEST/job['id']/'test.bin').exists())
                        with app.lock, patch.object(app,'ROUTERS',(endpoint,)):
                            app.action(dict(op='select',id=job['id'],indices=[1]))
                        self.assertTrue(job['cached'])
                        deadline = time.monotonic()+45
                        while job['state'] == 'active' and time.monotonic() < deadline:
                            time.sleep(.1)
            finally:
                server.shutdown()
        self.assertTrue(any(b'info_hash=' + self.digest in path for path in requests))
        self.assertEqual(job['state'],'finished',job)
        if stream:
            self.assertTrue(job['catalog_ready'] and job['stream'])
            self.assertTrue(job['cached'])
            self.assertFalse(job.get('extra'))
        else:
            self.assertEqual(job['dht'],'timeout')
        self.assertEqual((app.DEST/job['id']/'test.bin').read_bytes(),self.content)

    def test_no_trackers_no_peer_hints(self):
        peer = self.start_seed()
        found=threading.Event()
        with socket.socket(socket.AF_INET,socket.SOCK_DGRAM) as dht:
            dht.bind(('127.0.0.1',0))
            dht.settimeout(.3)
            def respond():
                while dht.fileno()>=0:
                    try:
                        query,addr=dht.recvfrom(4096)
                    except socket.timeout:
                        continue
                    except OSError:
                        return
                    tid=re.search(rb'1:t(\d+):',query)
                    if not tid:
                        continue
                    answer={b'id': b'Q'*20}
                    if b'get_peers' in query and self.digest in query:
                        found.set()
                        answer.update({b'token':b'test',b'values':[peer]})
                    if b'find_node' in query:
                        answer[b'nodes']=b''
                    dht.sendto(bencode({b't':query[tid.end():tid.end()+int(tid[1])],b'y':b'r',b'r':answer}),addr)
            threading.Thread(target=respond,daemon=True).start()
            job=self.run_job('127.0.0.1:%d'%dht.getsockname()[1])
        self.assertTrue(found.is_set())
        self.assertEqual(job['state'],'finished',job)
        self.assertEqual(job['dht'],'ok')
        self.assertEqual(job['size'],len(self.content))
        self.assertEqual((app.DEST/job['id']/'test.bin').read_bytes(),self.content)
