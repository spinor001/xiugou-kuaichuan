"""Playback permissions, mpv IPC, torrent integration and a real, silent local player."""
from contextlib import closing
from http.client import HTTPConnection
import json
import os
from pathlib import Path
import shlex
import shutil
import subprocess
import tempfile
import threading
import time
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import app
import media_player as mp


class PlayerTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.player = mp.Player()
        env = patch.multiple(app, DEST=self.root/'out', DATA=self.root/'data', jobs={}, running={},
                             player=self.player)
        env.start()
        self.addCleanup(env.stop)
        app.load()
        self.addCleanup(self.player.stop)
        self.job = app.new_job("local:torrent", "种子", "BT", 128)
        self.job.update(state="finished", catalog_ready=True)
        self.id = self.job["id"]
        app.jobs[self.id] = self.job
        self.dir = app.DEST/self.id
        self.dir.mkdir()
        self.file = self.dir/'demo.mp4'
        self.file.write_bytes(b'abcd')
        self.items = [dict(index=1, name=self.file.name, size=4), dict(index=2, name='second.MKV', size=1),
                      dict(index=3, name='cover.jpg', size=2)]
        app.catalog_path(self.job).write_text(json.dumps(self.items))

    def test_file_scope_and_selected(self):
        (self.dir/'second.MKV').write_bytes(b'x')
        self.assertEqual(app.media_files(self.job), self.items[:2])
        self.job['selected'] = [2]
        self.assertEqual(app.media_files(self.job), self.items[1:2])
        with self.assertRaises(ValueError):
            app.playback(dict(op="play", id=self.id, index=1), "host")
        self.job.update(catalog_ready=False,selected=[])
        for name in ('../bad.mp4', '/tmp/file.mp4', '.xg-parts/part.mkv', 'x.txt'):
            with self.assertRaises(ValueError):
                app.media_path(self.dir, name)
        (self.dir/'link').symlink_to(self.root)
        (self.dir/'file.mp4').symlink_to(self.file)
        self.assertEqual(len(app.media_files(self.job)), 2)
        with self.assertRaises(ValueError):
            app.media_path(self.dir,'link/off.mp3')
        self.job['state']='paused'
        with self.assertRaises(ValueError):
            app.media_files(self.job)

    def test_no_raw_ipc(self):
        for key, val in [('loadfile', '/tmp/bad'), ('script-message', None), ('speed', True),
                         ('sid', 'auto'), ('sub-scale', -1), ('volume', float('nan')),
                         ('brightness', -101), ('seek', '0'), ('volume', 110), ('aid', False)]:
            with self.assertRaises(ValueError):
                mp.control(key, val)
        self.assertEqual(mp.control("seek", 24.5), ["seek",24.5,"absolute+exact"])
        self.assertEqual(mp.control("secondary-sid", 1), ["set_property","secondary-sid",1])

    def test_expired_player_never_prompts_or_attaches(self):
        with patch.object(mp, 'pick') as pick:
            with self.assertRaises(ValueError):
                self.player.command("expired", "subtitle")
            pick.assert_not_called()
        self.player.id, self.player.proc = "first", object()
        def change_file(subtitle):
            self.player.id = "second"
            return Path('example.srt')
        try:
            with patch.object(mp, 'pick', change_file), patch.object(self.player, '_ipc') as ipc:
                with self.assertRaises(ValueError):
                    self.player.command("first", "subtitle")
                ipc.assert_not_called()
        finally:
            self.player.proc = None

    def test_private_worker_state(self):
        self.job.update(state="active", stream=True, magnet=False, catalog=False, selected=[1])
        proc = SimpleNamespace()
        app.running[self.id] = proc
        line = 'DOGBT '+json.dumps(dict(base="http://127.0.0.1:11111/private-url/",size=4,done=1,peers=1))
        app.progress(self.job,line,proc)
        self.assertIn("private-url",proc.bt_base)
        app.save()
        listed = app.action({"op":"list"})
        self.assertTrue(listed["jobs"][0]["playable"])
        self.assertNotIn("private-url",json.dumps(listed)+(app.DATA/'jobs.json').read_text())
        with patch.dict(os.environ,XG_BT_PYTHON="/worker"):
            cmd = app.command(self.job,self.dir)
            self.assertEqual(cmd[0],"/worker")
            self.assertTrue(cmd[1].endswith('bt_stream.py'))
            self.assertEqual(cmd[-2:],['--select','1'])
            self.assertNotIn('--extra',cmd)
        with patch.object(self.player, 'open', return_value={}) as start:
            app.playback(dict(op="play",id=self.id,index=1),"host")
            stream = start.call_args.kwargs['stream']
            self.assertEqual(stream.source(),proc.bt_base)
            app.running[self.id] = SimpleNamespace()
            with self.assertRaises(OSError):
                stream.source()
            self.job['state']='finished'
            self.assertEqual(stream.source(),self.file)
            stream.close()

    def serve(self):
        server=app.ThreadingHTTPServer(('127.0.0.1',0),app.Handler)
        server.host='127.0.0.1:'+str(server.server_port)
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        threading.Thread(target=server.serve_forever,daemon=True).start()
        return server

    def test_private_route_and_header(self):
        from bt_proxy import ProxyStream
        server = self.serve()
        route='/play/only-this-file/media.mp4'
        self.player.stream = ProxyStream(1,'demo.mp4',4,lambda:self.file)
        self.player.route = route
        def req(url,method='GET',headers=None):
            with closing(HTTPConnection(server.host,timeout=4)) as http:
                http.request(method,url,headers=headers or {})
                r=http.getresponse()
                return r.status,r.read()
        self.assertEqual(req('/play/wrong/media.mp4')[0],404)
        self.assertEqual(req(route,headers={'Host':'example.org'})[0],404)
        self.assertEqual(req('/api','POST')[0],403)
        self.assertEqual(req(route,'HEAD'),(200,b''))
        self.assertEqual(req(route,headers={'Range':'bytes=1-2'}),(206,b'bc'))
        self.assertEqual(req(route,headers={'Range':'bytes=10-'})[0],416)
        self.player.stop()
        self.assertEqual(req(route)[0],404)

    def wait_for(self, predicate, timeout=10):
        end = time.monotonic()+timeout
        while time.monotonic()<end:
            state=self.player.status()
            if predicate(state):
                return state
            time.sleep(.08)
        self.fail(state)

    def test_native_player_and_seek(self):
        binary = mp.executable()
        if not binary:
            self.skipTest("需要本机 mpv")
        server=self.serve()
        subprocess.run(['ffmpeg','-loglevel','error','-nostdin','-y','-f','lavfi','-i',
                        'color=c=blue:s=128x72:r=10:d=12','-c:v','mpeg4','-movflags','+faststart',str(self.file)],
                       check=True,timeout=30)
        subtitle=self.root/'Local.srt'
        subtitle.write_text("1\n00:00:00,000 --> 00:00:11,000\nTest\n")
        wrapper=self.root/'player'
        # Isolate tests from the user's settings, screen and sound output.
        wrapper.write_text('#!/bin/sh\nexec '+shlex.quote(binary)+' --no-config --vo=null --ao=null --pause "$@"\n')
        wrapper.chmod(0o700)
        with patch.object(mp,'executable',return_value=str(wrapper)):
            first=self.player.open('A',path=self.file)['id']
            state=self.wait_for(lambda s:s.get('duration')==12)
            self.assertTrue(state['pause'])
            with patch.object(mp,'pick',return_value=subtitle):
                self.player.command(first,'subtitle')
            state=self.wait_for(lambda s:s.get('sid')==1)
            self.assertNotIn(str(self.root),json.dumps(state))
            self.player.command(first,'speed',1.5)
            self.player.command(first,'sub-delay',.4)
            self.assertEqual(self.player.status()['speed'],1.5)
            self.assertAlmostEqual(self.player.status()['sub-delay'],.4,places=2)
            from bt_proxy import ProxyStream
            proxy=ProxyStream(1,'test.mp4',self.file.stat().st_size,lambda:self.file)
            second=self.player.open('B.mp4',stream=proxy,host=server.host)['id']
            self.wait_for(lambda s:s.get('duration')==12)
            with self.assertRaises(ValueError):
                self.player.command(first,'pause')
            self.player.command(second,'seek',8)
            self.wait_for(lambda s:abs(s.get('time-pos',0)-8)<.11)
            self.assertNotIn(self.player.route,json.dumps(self.player.status()))
            self.player.command(second,'stop')
            self.assertIsNone(self.player.route)
            self.assertFalse(self.player.status()['active'])


if __name__ == '__main__':
    unittest.main()
