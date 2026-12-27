"""Offline tests of public X media routing. No posts are fetched by these tests."""
import unittest
from unittest.mock import patch

import app
import x_download as x

POST = "https://x.com/Example/status/1234"
PHOTO = dict(type="photo", url="https://pbs.twimg.com/media/AA.jpg", width=1200, height=800)
GIF = dict(type="gif", url="https://video.twimg.com/tweet_video/BB.mp4", width=360, height=480,
           thumbnail_url="https://pbs.twimg.com/tweet_video_thumb/BB.jpg")
VIDEO = dict(type="video", url="https://video.twimg.com/ext_tw_video/CC/low.mp4",
             variants=[dict(url="https://video.twimg.com/ext_tw_video/CC/master.m3u8"),
                       dict(url="https://video.twimg.com/ext_tw_video/CC/hi.mp4?s=1", bitrate=2000)])
MEDIA = [PHOTO, GIF, VIDEO]


class XMediaTest(unittest.TestCase):
    def test_post_urls(self):
        for prefix in ("https://x.com/i/web", "https://mobile.x.com/i", "https://www.twitter.com/user"):
            u = prefix+"/status/1234/photo/1/?s=20#ignored"
            self.assertEqual(app.make_job(u, "auto", 8)["kind"], "X")
            self.assertEqual(app.make_job(u, "file", 8)["kind"], "HTTPS")
            with patch.object(x, "fetch_media", return_value=[GIF]) as api:
                item, = x.resolve(u)
            self.assertEqual(api.call_args.args[1], "1234")
            self.assertEqual(item.url, GIF["url"])
            self.assertEqual(item.name, "X-1234-1.mp4")
        for suffix in ("/photo/0", "/photo/-1", "/photo/abc", "/video/", "/photo/2/video/2"):
            with self.assertRaises(ValueError):
                app.make_job(POST+suffix, "auto", 8)
        for url in ("https://example.org/user/status/1234", "https://x.com.invalid/user/status/1234"):
            self.assertEqual(app.make_job(url, "auto", 8)["kind"], "HTTPS")

    @patch.object(x, "fetch_media", return_value=MEDIA)
    def test_all_and_indexed(self, _):
        all_items = x.resolve(POST)
        self.assertEqual([item.name for item in all_items],
                        ["X-1234-1.jpg", "X-1234-2.mp4", "X-1234-3.mp4"])
        self.assertIn("name=orig", all_items[0].url)
        self.assertEqual(all_items[1].url, GIF["url"])
        self.assertEqual(all_items[2].url, VIDEO["variants"][1]["url"])
        self.assertEqual(x.resolve(POST+"/photo/2"), [all_items[1]])
        self.assertEqual(x.resolve(POST+"/video/3"), [all_items[2]])
        with self.assertRaisesRegex(ValueError, "序号"):
            x.resolve(POST+"/photo/4")

    def test_static_formats_and_gif(self):
        for ext in ("jpg", "png", "webp", "gif"):
            photo = dict(PHOTO, url=f"https://pbs.twimg.com/media/AA?format={ext}&name=small")
            with patch.object(x, "fetch_media", return_value=[photo]):
                item, = x.resolve(POST)
            self.assertEqual(item.name, "X-1234-1."+ext)
            self.assertEqual(item.url, f"https://pbs.twimg.com/media/AA?format={ext}&name=orig")
        with patch.object(x, "fetch_media", return_value=[dict(GIF,type="animated_gif")]):
            item, = x.resolve(POST+"/photo/1")
            self.assertEqual(item.url,GIF["url"])

    def test_reject_redirects_and_bad_cdn(self):
        for photo in ("http://pbs.twimg.com/media/b.jpg", "https://pbs.twimg.com.evil/media/b.jpg",
                      "https://pbs.twimg.com@localhost/media/b.jpg", "https://pbs.twimg.com:99/media/b.jpg",
                      "https://pbs.twimg.com/media/b.svg", "https://pbs.twimg.com/media/b.jpg\nx"):
            with patch.object(x, "fetch_media", return_value=[dict(PHOTO, url=photo)]):
                with self.assertRaises(ValueError):
                    x.resolve(POST)
        for url in ("https://example.org/clip.mp4", "https://localhost/video.mp4"):
            with patch.object(x, "fetch_media", return_value=[dict(GIF,url=url)]):
                with self.assertRaises(ValueError):
                    x.resolve(POST+"/photo/1")

    def test_playlist_and_legacy_video_fallback(self):
        hls = VIDEO["variants"][0]["url"]
        with patch.object(x, "fetch_media", return_value=[dict(VIDEO,url=hls,variants=[])]):
            item, = x.resolve(POST)
            self.assertEqual(item.url,hls)
            self.assertTrue(item.hls)
        with patch.object(x, "fetch_media", side_effect=OSError), \
             patch.object(x, "legacy_video", return_value=["original"]) as old:
            self.assertEqual(x.resolve(POST+"/video/1"), ["original"])
            old.assert_called_once_with(POST+"/video/1")

    def test_job_progress(self):
        job = app.make_job(POST, "auto", 8)
        app.progress(job, "TRANSFER 360 480")
        app.progress(job, "MEDIA 2 3 动图 360 480")
        self.assertEqual(job["resolution"], "2/3 · 动图 · 360 × 480")

    def test_mixed_download_and_hls(self):
        import functools
        import os
        import subprocess
        import tempfile
        import threading
        from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
        from pathlib import Path
        from imageio_ffmpeg import get_ffmpeg_exe
        ff = get_ffmpeg_exe()
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            command = [ff, "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=160x120:rate=10"]
            subprocess.run([*command, "-frames:v", "1", "a.jpg"], check=True, cwd=tmp)
            subprocess.run([*command, "-t", "1", "-c:v", "libx264", "b.mp4"], check=True, cwd=tmp)
            subprocess.run([*command, "-t", "2", "-g", "10", "-hls_time", "1", "c.m3u8"],
                           check=True, cwd=tmp)
            srv = ThreadingHTTPServer(("127.0.0.1", 0),
                                      functools.partial(SimpleHTTPRequestHandler, directory=tmp))
            self.addCleanup(srv.server_close)
            self.addCleanup(srv.shutdown)
            threading.Thread(target=srv.serve_forever, daemon=True).start()
            base = f"http://127.0.0.1:{srv.server_port}/"
            fixture = [x.Media("first.jpg", base+"a.jpg", "图片", 160, 120),
                       x.Media("second.mp4", base+"b.mp4", "动图", 160, 120),
                       x.Media("third.mp4", base+"c.m3u8", "视频", 160, 120, True)]
            job = app.make_job(POST, "auto", 4)
            args = app.command(job, folder)[3:]
            prev = os.getcwd()
            try:
                os.chdir(folder)
                with patch.object(x, "resolve", return_value=fixture):
                    x.download(POST, args, with_gif=True)
            finally:
                os.chdir(prev)
            self.assertEqual((folder/"first.jpg").read_bytes(), (folder/"a.jpg").read_bytes())
            self.assertEqual((folder/"second.mp4").read_bytes(), (folder/"b.mp4").read_bytes())
            self.assertEqual((folder/"third.mp4").read_bytes()[4:8], b"ftyp")
            self.assertEqual((folder/"second.gif").read_bytes()[:6], b"GIF89a")
            self.assertFalse((folder/"third.gif").exists())
            subprocess.run([ff, "-v", "error", "-xerror", "-i", str(folder/"third.mp4"),
                            "-f", "null", "-"], check=True)

    def test_direct_no_third_party(self):
        with patch.object(x, 'fetch_media') as api:
            for url, ext in [('https://pbs.twimg.com/media/Ref?format=png&name=large','.png'),
                             (GIF['url'],'.mp4')]:
                self.assertEqual(app.make_job(url, 'auto', 8)['kind'], 'X')
                self.assertEqual(app.make_job(url, 'file', 8)['kind'], 'HTTPS')
                item, = x.resolve(url)
                self.assertTrue(item.name.endswith(ext))
                self.assertEqual(item.url, url)
            api.assert_not_called()

    def test_safe_import_without_cwd(self):
        import os
        import subprocess
        import sys
        import tempfile
        with tempfile.TemporaryDirectory() as tmp:
            env = dict(os.environ, PYTHONSAFEPATH="1", PYTHONNOUSERSITE="1", PYTHONDONTWRITEBYTECODE="1")
            env.pop('PYTHONPATH', None)
            subprocess.run([sys.executable, '-c', 'import runpy, sys;runpy.run_path(sys.argv[1])',
                            str(app.ROOT/'app.py')], cwd=tmp, env=env, check=True)
