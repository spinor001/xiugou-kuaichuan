import os
import re
import tempfile
import threading
import time
import unittest
from pathlib import Path
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import app

payload = os.urandom(16 * 1024 * 1024)
ranges = []


class Source(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        start, end = 0, len(payload) - 1
        partial = self.headers.get("Range") if self.path != "/plain" else None
        if partial:
            a, b = re.fullmatch(r"bytes=(\d+)-(\d*)", partial).groups()
            start = int(a)
            end = min(int(b or end), end)
            ranges.append(start)
            self.send_response(206)
            self.send_header("Content-Range", f"bytes {start}-{end}/{len(payload)}")
        else:
            self.send_response(200)
        if self.path != "/plain":
            self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(end-start+1))
        self.end_headers()
        try:
            for offset in range(start, end+1, 65536):
                self.wfile.write(payload[offset:min(end+1, offset+65536)])
                time.sleep(.025)
        except ConnectionError:
            pass


class TestDownload(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        app.DEST = Path(tmp.name)
        app.DATA = app.DEST / "data"
        app.jobs.clear()
        app.load()
        server = ThreadingHTTPServer(("127.0.0.1", 0), Source)
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.url = f"http://127.0.0.1:{server.server_port}/"

    def wait(self, job, state):
        deadline = time.monotonic() + 20
        while job["state"] != state:
            if time.monotonic() > deadline or job["state"] == "failed":
                self.fail(str(job))
            time.sleep(.02)

    def download(self, count, name="test.bin", pause=False):
        t = time.monotonic()
        with app.lock:
            app.action(dict(op="add", urls=self.url+name, mode="auto", count=count))
            job = list(app.jobs.values())[-1]
        if pause:
            time.sleep(1.6)
            self.assertGreater(job["speed"], 0)
            with app.lock:
                app.action(dict(op="pause", id=job["id"]))
            self.wait(job, "paused")
            ranges.clear()
            with app.lock:
                app.action(dict(op="resume", id=job["id"]))
        self.wait(job, "finished")
        elapsed = time.monotonic()-t
        self.assertTrue((app.DEST/job["id"]/name).read_bytes() == payload)
        if pause:
            self.assertTrue(any(ranges))
        return elapsed

    def test_speed(self):
        single = self.download(1)
        multi = self.download(8)
        print(f"1: {single:.2f}s, 8: {multi:.2f}s, speedup {single/multi:.2f}x", flush=True)

    def test_resume(self):
        self.download(1, pause=True)

    def test_no_range(self):
        self.download(8, "plain")

    def test_hls(self):
        import functools
        import imageio_ffmpeg
        import subprocess
        from http.server import SimpleHTTPRequestHandler
        media = app.DATA / "media"
        media.mkdir()
        ff = imageio_ffmpeg.get_ffmpeg_exe()
        subprocess.run([ff, "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=160x120:rate=10",
                        "-t", "3", "-g", "10", "-hls_time", "1", "clip.m3u8"], cwd=media, check=True)
        server = ThreadingHTTPServer(("127.0.0.1", 0), functools.partial(SimpleHTTPRequestHandler, directory=str(media)))
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        with app.lock:
            app.action(dict(op="add", urls=f"http://127.0.0.1:{server.server_port}/clip.m3u8", mode="auto", count=4))
            job = list(app.jobs.values())[-1]
        self.wait(job, "finished")
        output = app.DEST / job["id"] / job["name"]
        subprocess.run([ff, "-v", "error", "-xerror", "-i", str(output), "-f", "null", "-"], check=True)

    def test_concurrency_limits(self):
        for count in (1, 4, 8, 16, 32, 64, 128):
            with app.lock:
                app.action(dict(op="add", urls=self.url, mode="auto", count=count))
        with self.assertRaises(ValueError):
            with app.lock:
                app.action(dict(op="add", urls=self.url, mode="auto", count=256))

    def test_formats(self):
        for url, kind in [("magnet:?xt=urn:btih:abc","BT"), ("https://example.org/a.mpD","视频"),
                          ("ftp://example.org/a","FTP"), ("https://example.org/a.torrent","BT")]:
            self.assertEqual(app.make_job(url, "auto", 8)["kind"], kind)
        with self.assertRaises(ValueError):
            app.make_job("file:///etc/passwd", "auto", 8)
