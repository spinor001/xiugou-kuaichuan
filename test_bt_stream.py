"""Real private swarm on loopback. All files, magnet and tracker are generated here."""
import argparse
import hashlib
from http.client import HTTPConnection, RemoteDisconnected
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import json
import os
from pathlib import Path
import signal
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from urllib.parse import quote, urlsplit

from bt_proxy import ProxyStream


WORKER_ENV = Path(__file__).resolve().parent / '.deps/bt-python/bin/python'
PYTHON = os.getenv('XG_BT_PYTHON') or (
    str(WORKER_ENV) if WORKER_ENV.is_file() and importlib.util.find_spec('libtorrent') is None else sys.executable)
PIECE = 65536


def encode(value):
    if isinstance(value, bytes):
        return b'%d:' % len(value) + value
    if isinstance(value, int):
        return b'i%de' % value
    if isinstance(value, list):
        return b'l' + b''.join(map(encode, value)) + b'e'
    return b'd' + b''.join(encode(k) + encode(v) for k, v in sorted(value.items())) + b'e'


def seed():
    import libtorrent as lt
    session = lt.session(dict(enable_dht=False, enable_lsd=False, enable_upnp=False,
                             enable_natpmp=False, listen_interfaces='127.0.0.1:0',
                             alert_mask=int(lt.alert.category_t.block_progress_notification)
                             | int(lt.alert.category_t.upload_notification)))
    local = session.get_peer_class(session.local_peer_class_id)
    local['upload_limit'] = 768 * 1024
    session.set_peer_class(session.local_peer_class_id, local)
    params = lt.load_torrent_file('../sample.torrent')
    params.save_path = str(Path.cwd())
    params.flags &= ~(lt.torrent_flags.auto_managed | lt.torrent_flags.paused)
    handle = session.add_torrent(params)
    while not handle.status().is_seeding or not session.listen_port():
        time.sleep(.025)
    print(session.listen_port(), flush=True)
    while True:
        for alert in session.pop_alerts():
            if isinstance(alert, lt.block_uploaded_alert):
                print(alert.piece_index, flush=True)
        time.sleep(.025)


def policies(worker):
    """Run in the same interpreter as the worker without starting a session."""
    sys.path.insert(0, str(Path(worker).parent))
    from bt_stream import lt, parameters, TRACKERS
    torrent = Path('sample.torrent')
    data = lt.bdecode(torrent.read_bytes())
    for private in (True, False):
        data[b'info'][b'private'] = int(private)
        torrent.write_bytes(lt.bencode(data))
        magnet = 'magnet:?xt=urn:btih:' + hashlib.sha1(lt.bencode(data[b'info'])).hexdigest()
        args = argparse.Namespace(torrent=torrent, catalog=Path('files.json'),
                                  select='2', magnet=magnet, extra=False)
        params, _, settings = parameters(args)
        if settings['enable_dht'] == private or params.trackers:
            raise AssertionError('default privacy')
        args.extra = True
        params, _, _ = parameters(args)
        if params.trackers != ([] if private else list(TRACKERS)):
            raise AssertionError('tracker opt-in')
        args.magnet = magnet + '&x.pe=127.0.0.1:50001'
        params, _, _ = parameters(args)
        if params.trackers or params.peers != [('127.0.0.1', 50001)]:
            raise AssertionError('explicit peer')
        args.magnet = magnet + '&tr=http%3A%2F%2F127.0.0.1%3A50002%2Fannounce'
        params, _, _ = parameters(args)
        if params.trackers != ['http://127.0.0.1:50002/announce']:
            raise AssertionError('explicit tracker')


class Tracker(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        self.server.seen.set()
        self.server.release.wait(12)
        body = encode({b'interval': 60, b'peers': self.server.peer})
        self.send_response(200)
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        try:
            self.wfile.write(body)
        except ConnectionError:
            pass


def stop(proc):
    if proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(timeout=4)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()


class PlaybackTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = self.root = Path(tmp.name)
        self.worker = importlib.util.find_spec('bt_stream').origin
        self.out = root/'out'
        self.out.mkdir()
        self.prefix = os.urandom(38011)
        self.video = os.urandom(8*1024*1024+1111)
        items = [(b'first.bin', self.prefix), (b'movie.mp4', self.video),
                 (b'last.bin', os.urandom(200000))]
        data = b''.join(contents for _, contents in items)
        pieces = b''.join(hashlib.sha1(data[p:p+PIECE]).digest()
                          for p in range(0, len(data), PIECE))
        info = {b'name': b'Album', b'private': 1, b'piece length': PIECE, b'pieces': pieces,
                b'files': [{b'length': len(contents), b'path': [name]} for name, contents in items]}
        self.magnet = 'magnet:?xt=urn:btih:' + hashlib.sha1(encode(info)).hexdigest()
        self.descriptor = root/'sample.torrent'
        self.descriptor.write_bytes(encode({b'info': info}))
        self.catalog = root/'files.json'
        self.catalog.write_text(json.dumps([dict(index=i, name='Album/'+name.decode(), size=len(contents))
                                            for i, (name, contents) in enumerate(items, 1)]))
        folder = root/'seed'/'Album'
        folder.mkdir(parents=True)
        for name, contents in items:
            (folder/name.decode()).write_bytes(contents)
        self.cmd = [PYTHON, self.worker, '--torrent', str(self.descriptor),
                    '--catalog', str(self.catalog), '--select', '2']

    def start(self, cmd, directory, log):
        with log.open('w') as stdout:
            proc = subprocess.Popen(cmd, cwd=directory, stdout=stdout, stderr=subprocess.STDOUT)
        self.addCleanup(stop, proc)
        deadline = time.monotonic()+6
        while not log.stat().st_size and proc.poll() is None and time.monotonic()<deadline:
            time.sleep(.03)
        self.assertTrue(log.stat().st_size)
        self.assertIsNone(proc.poll(), log.read_text()[-500:])
        return proc

    def start_worker(self):
        self.proc = self.start(self.cmd+['--magnet', self.magnet], self.out, self.root/'worker.log')
        line = (self.root/'worker.log').read_text().splitlines()[0]
        self.assertTrue(line.startswith('DOGBT '), line[:100])
        data = json.loads(line[6:])
        self.assertFalse(data.get('error'), data)
        self.assertEqual(data['size'], len(self.video))
        self.assertEqual(data['pieces']['index'], 2)
        self.assertEqual(data['pieces']['priority'], 2)
        self.assertEqual(len(data['pieces']['bins']), 96)
        self.assertEqual(data['pieces']['count'], (len(self.video)+len(self.prefix)+PIECE-1)//PIECE)
        self.assertEqual(len(data['file_done']), 3)
        self.base = urlsplit(data['base'])
        self.assertEqual(self.base.hostname, '127.0.0.1')

    def request(self, byte_range=None, method='GET', resource=None):
        conn = HTTPConnection(self.base.hostname, self.base.port, timeout=12)
        self.addCleanup(conn.close)
        headers = {'Range': byte_range} if byte_range is not None else {}
        conn.request(method, resource or self.base.path+'2', headers=headers)
        return conn

    def play_until_complete(self):
        def source():
            rc = self.proc.poll()
            if rc is None:
                return self.base.geturl()
            if rc == 0:
                return self.out/'Album/movie.mp4'
            raise OSError('worker stopped')

        stream = ProxyStream(2, 'movie.mp4', len(self.video), source)

        class Proxy(BaseHTTPRequestHandler):
            def do_GET(self):
                stream.serve(self)

            def log_message(self, *args):
                pass

        with ThreadingHTTPServer(('127.0.0.1', 0), Proxy) as server:
            threading.Thread(target=server.serve_forever, args=(.05,), daemon=True).start()
            client = HTTPConnection('127.0.0.1', server.server_port, timeout=30)
            try:
                client.request('GET', '/clip')
                response = client.getresponse()
                self.assertEqual(response.status, 200)
                first = response.read(65536)
                self.assertIsNone(self.proc.poll(), 'playback started only after completion')
                self.assertTrue(first + response.read() == self.video)
            finally:
                client.close()
                stream.close()
                server.shutdown()

    def test_seek_and_resume(self):
        uploads = self.root/'uploads'
        self.start([PYTHON, str(Path(__file__).resolve()), '--seed'], self.root/'seed', uploads)
        port = int(uploads.read_text().splitlines()[0])
        tracker = ThreadingHTTPServer(('127.0.0.1', 0), Tracker)
        tracker.seen = threading.Event()
        tracker.release = threading.Event()
        tracker.peer = socket.inet_aton('127.0.0.1') + struct.pack('!H', port)
        self.addCleanup(tracker.server_close)
        self.addCleanup(tracker.shutdown)
        self.addCleanup(tracker.release.set)
        threading.Thread(target=tracker.serve_forever, args=(.05,), daemon=True).start()
        self.magnet += '&tr=' + quote(f'http://127.0.0.1:{tracker.server_port}/announce', safe='')
        self.catalog.with_suffix('.settings.json').write_text(json.dumps(dict(priority=2, limit=0)))
        self.start_worker()
        self.assertTrue(tracker.seen.wait(6), (self.root/'worker.log').read_text()[-250:])
        head = self.request(method='HEAD').getresponse()
        self.assertEqual(head.status, 200)
        self.assertEqual(int(head.getheader('Content-Length')), len(self.video))
        self.assertEqual(self.request(resource='/wrong/2').getresponse().status, 404)
        self.assertEqual(self.request(resource=self.base.path+'1').getresponse().status, 404)
        self.assertEqual(self.request('bytes=-0').getresponse().status, 416)
        self.assertEqual(self.request('bytes=0-5,9-10').getresponse().status, 416)
        first = self.request('bytes=0-')
        time.sleep(.2)
        start = 6*1024*1024+333
        end = start+90000
        target = (start+len(self.prefix)) // PIECE
        request = f'bytes={start}-{end-1}'
        seek = self.request(request)
        with self.assertRaises((RemoteDisconnected, ConnectionResetError)):
            first.getresponse()
        tracker.release.set()
        response = seek.getresponse()
        self.assertEqual(response.status, 206)
        self.assertEqual(response.getheader('Content-Range'), f'bytes {start}-{end-1}/{len(self.video)}')
        self.assertEqual(response.read(), self.video[start:end])
        tail = self.request('bytes=-1024').getresponse()
        self.assertEqual(tail.read(), self.video[-1024:])
        time.sleep(.1)
        order = list(dict.fromkeys(map(int, uploads.read_text().splitlines()[1:])))
        print(f'\nBT seek target piece {target}, first uploaded pieces {order[:8]}', flush=True)
        self.assertIn(target, order[:8])
        self.assertLess(len(order), 100)
        self.proc.send_signal(signal.SIGINT)
        self.assertEqual(self.proc.wait(timeout=6), 130)
        tracker.release.clear()
        tracker.seen.clear()
        self.start_worker()
        # The restarted engine must hash-check the saved pieces and serve
        # verified bytes even before the tracker releases the seeder again.
        cached = self.request(request).getresponse()
        self.assertEqual(cached.read(), self.video[start:end])
        tracker.release.set()
        self.play_until_complete()
        self.assertEqual(self.proc.wait(timeout=40), 0, (self.root/'worker.log').read_text()[-250:])
        reports = [json.loads(line[6:]) for line in (self.root/'worker.log').read_text().splitlines()
                   if line.startswith('DOGBT ')]
        self.assertTrue(any(0 < r['pieces']['checked'] < r['pieces']['count'] for r in reports))
        last = reports[-1]
        self.assertEqual(last['pieces']['checked'], last['pieces']['count'])
        self.assertEqual(last['pieces']['bins'], '2'*96)
        self.assertEqual(last['file_done'][1], len(self.video))
        self.assertEqual((self.out/'Album/movie.mp4').read_bytes(), self.video)
        self.assertFalse((self.out/'Album/last.bin').exists())

    def test_mismatch_refused(self):
        cmd = self.cmd + ['--magnet', 'magnet:?xt=urn:btih:'+'1'*40]
        result = subprocess.run(cmd, cwd=self.out, capture_output=True, text=True, timeout=5)
        self.assertEqual(result.returncode, 1)
        self.assertIn('不符', result.stdout)
        self.assertNotIn('1'*40, result.stdout)
        self.assertFalse(list(self.out.iterdir()))

    def test_tracker_consent(self):
        subprocess.run([PYTHON, str(Path(__file__).resolve()), '--policies', self.worker],
                       cwd=self.root, timeout=10, check=True)

    def test_symlink_refused(self):
        (self.out/'Album').symlink_to(self.root/'seed'/'Album', target_is_directory=True)
        result = subprocess.run(self.cmd, cwd=self.out, capture_output=True, text=True, timeout=5)
        self.assertEqual(result.returncode, 1)
        self.assertIn('文件路径', result.stdout)


if __name__ == '__main__':
    if sys.argv[1:] == ['--seed']:
        seed()
    elif sys.argv[1:2] == ['--policies']:
        policies(sys.argv[2])
    else:
        unittest.main()
