"""End-to-end queue, catalog and native playback regressions for the DEB and source tree."""
import hashlib
import json
from pathlib import Path
import shlex
import shutil
import subprocess
import tempfile
import time
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import app
import media_player as mp


class Features(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()
        env = patch.multiple(app, DEST=self.root/'out', DATA=self.root/'data', jobs={}, running={},
                             player=mp.Player(), closing=False)
        env.start()
        self.addCleanup(env.stop)
        app.load()
        self.addCleanup(lambda: app.player.stop())

    def job(self, kind='HTTP', state='paused'):
        j = app.new_job('http://127.0.0.1/test?token=private', 'test', kind, 128)
        j['state'] = state
        app.jobs[j['id']] = j
        app.folder_of(j).mkdir()
        return j

    def test_custom_destination_duplicate_and_replace(self):
        other = self.root/'other'
        other.mkdir()
        with patch.object(app.library, 'pick_directory', return_value=other):
            token = app.library_action(dict(op='pick_folder'))['place']
        request = dict(op='add', count=128, mode='file', place=token, filename='应用.apk',
                       urls='https://127.0.0.1/resource?token=private', speed_limit=131072)
        with patch.object(app, 'schedule'):
            ident, = app.action(request)['ids']
            self.assertEqual(app.action(request), dict(duplicates=['应用.apk']))
            self.assertEqual(len(app.jobs), 1)
            with self.assertRaises(ValueError):
                app.action(dict(request, place=str(other)))
        j = app.jobs[ident]
        self.assertEqual(app.folder_of(j), other/ident)
        self.assertEqual(j['output'], '应用.apk')
        self.assertEqual(j['speed_limit'], 131072)
        self.assertNotIn('token=private', json.dumps(app.action(dict(op='list'))))
        change = dict(op='policy', id=ident, speed_limit=64000, replacement=request['urls']+'2')
        with self.assertRaises(ValueError):
            app.action(change)
        app.pause(j)
        with self.assertRaises(ValueError):
            app.action(dict(change, replacement='ftp://127.0.0.1/file'))
        app.action(change)
        self.assertEqual(j['state'], 'paused')
        self.assertEqual(j['url'], change['replacement'])
        self.assertIn('--replace-url', app.command(j, app.folder_of(j)))
        app.jobs.clear()
        app.load()
        self.assertEqual(app.folder_of(app.jobs[ident]), other/ident)

    def test_retry_schedule_manual_pause_and_failures(self):
        j = self.job()
        j.update(retryable=True, error_kind='network')
        with patch.object(app, 'schedule') as dispatch, patch.object(app.time, 'time', return_value=400):
            for delay in (5, 10, 20, 40, 60, 60):
                app.transfer_failed(j, 'disconnect')
                self.assertEqual(app.action({'op':'list'})['jobs'][0]['retry_in'], delay)
                app.retry_tick(400 + delay - .01)
                self.assertEqual(j['state'], 'waiting')
                app.retry_tick(400 + delay)
                self.assertEqual(j['state'], 'queued')
            self.assertEqual(dispatch.call_count, 6)
            app.progress(j, 'DOGHTTP '+json.dumps(dict(error_kind='http', retryable=True, retry_after=90)))
            j['reconnects'] = 0
            app.transfer_failed(j, '429')
            app.retry_tick(489)
            self.assertEqual(j['state'], 'waiting')
            self.assertEqual(j['retry_at'], 490)
            app.retry_tick(490)
            self.assertEqual(j['state'], 'queued')
            j.update(retry_after=0, error_kind='network')
            app.transfer_failed(j, 'disconnect')
            app.pause(j)
            app.retry_tick(999)
            self.assertEqual(j['state'], 'paused')
            j.update(retryable=True, error_kind='http', reconnects=0)
            for i in range(4):
                app.transfer_failed(j, '503')
                self.assertEqual(j['state'], 'waiting' if i < 3 else 'failed')
            j.update(retryable=False, reconnects=0)
            app.transfer_failed(j, '403')
            self.assertEqual(j['state'], 'failed')
            j.update(retryable=True, error_kind='network')
            app.transfer_failed(j, 'disconnect')
            app.action(dict(op='policy', id=j['id'], auto_retry=False))
            self.assertEqual(j['state'], 'paused')
            app.transfer_failed(j, 'disconnect')
            self.assertEqual(j['state'], 'failed')

    def test_live_limit_and_scoped_cache(self):
        j = self.job(state='active')
        parts = app.folder_of(j)/'.xg-parts'
        for speed in (65536, 0):
            app.action(dict(op='policy', id=j['id'], speed_limit=speed))
            self.assertEqual(int((parts/'speed.limit').read_text()), speed)
        (parts/'transfer.part').write_bytes(b'partial')
        (parts/'mine').write_bytes(b'keep')
        j.update(state='waiting', retry_at=0)
        request = dict(op='clear_cache', id=j['id'])
        with self.assertRaises(ValueError):
            app.action(request)
        self.assertEqual(app.action(dict(request, confirmed=True))['bytes'], 8)
        self.assertEqual(j['state'], 'paused')
        self.assertEqual([p.name for p in parts.iterdir()], ['mine'])

    def test_checksum_is_only_accepted_for_supported_jobs(self):
        j = self.job()
        digest = 'a1'*32
        app.configure_batch([j], dict(sha256=digest.upper()))
        self.assertIn(digest, app.command(j, app.folder_of(j)))
        with self.assertRaises(ValueError):
            app.configure_batch([j, j], dict(sha256=digest))
        with self.assertRaises(ValueError):
            app.configure_batch([self.job('BT')], dict(sha256=digest))
        with self.assertRaises(ValueError):
            app.action(dict(op='policy', id=j['id'], sha256='wrong'))
        self.assertEqual(j['sha256'], digest)
        app.action(dict(op='policy', id=j['id'], sha256=''))
        self.assertNotIn('--sha256', app.command(j, app.folder_of(j)))
        j['state'] = 'active'
        with self.assertRaises(ValueError):
            app.action(dict(op='policy', id=j['id'], sha256=digest))

    def test_selected_priority_and_bt_library(self):
        j = self.job('BT', 'active')
        j.update(stream=True, selected=[2], catalog_ready=True)
        ident = j['id']
        items = [dict(index=i, name=f'Album/{i}.mp4', size=4) for i in (1, 2)]
        app.catalog_path(j).write_text(json.dumps(items))
        app.running[ident] = SimpleNamespace(file_done=[1, 3])
        self.assertEqual(app.action(dict(op='bt_files', id=ident))['files'], [dict(items[1], done=3)])
        with self.assertRaises(ValueError):
            app.action(dict(op='priority', id=ident, index=1))
        app.action(dict(op='priority', id=ident, index=2))
        app.action(dict(op='policy', id=ident, speed_limit=524288))
        settings = app.catalog_path(j).with_suffix('.settings.json')
        self.assertEqual(json.loads(settings.read_text()), dict(priority=2, limit=524288))
        j['state'] = 'paused'
        with patch.object(app.library, 'trash') as recycle:
            with self.assertRaises(ValueError):
                app.action(dict(op='clear_cache', id=ident))
            recycle.assert_not_called()
        app.running.clear()
        j['state'] = 'finished'
        album = app.folder_of(j)/'Album'
        album.mkdir()
        for child in ('1.mp4', '2.mp4'):
            (album/child).write_bytes(b'mp4!')
        row, = app.library_action(dict(op='library'))['files']
        self.assertEqual(row['index'], 2)
        digest = hashlib.sha256(b'mp4!').hexdigest()
        self.assertTrue(app.library_action(dict(row, op='digest', expected=digest))['matches'])
        app.library_action(dict(row, op='rename', new_name='视频.mp4'))
        app.jobs.clear()
        app.load()
        j = app.jobs[ident]
        self.assertEqual(app.media_files(j), [dict(items[1], name='Album/视频.mp4')])
        with self.assertRaises(ValueError):
            app.library_action(dict(row, op='trash', confirmed=True))
        row, = app.library_action(dict(op='library'))['files']
        with patch.object(app.library, 'trash') as recycle:
            with self.assertRaises(ValueError):
                app.library_action(dict(row, op='trash'))
            app.library_action(dict(row, op='trash', confirmed=True))
            recycle.assert_called_once_with(album/'视频.mp4')
        self.assertFalse(j['playable'])

    def test_paused_player_does_not_rewrite_unchanged_positions(self):
        player = app.player
        player.key = 'clip'
        with patch.object(player, '_persist') as write:
            for t in (0, 3, 3, 3, 10, 10):
                player._checkpoint({'time-pos':t, 'duration':10})
            self.assertEqual(write.call_count, 2)

    def test_native_resume_rename_controls_and_autoplay(self):
        binary = mp.executable()
        if not binary:
            self.skipTest('需要本机 mpv')
        j = self.job(state='finished')
        directory = app.folder_of(j)
        subprocess.run(['ffmpeg', '-loglevel', 'error', '-nostdin', '-f', 'lavfi', '-i',
                        'color=c=green:s=128x72:r=10:d=8', '-c:v', 'mpeg4', str(directory/'a.mp4')],
                       check=True, timeout=30)
        shutil.copy2(directory/'a.mp4', directory/'b.mp4')
        wrapper = self.root/'mpv'
        wrapper.write_text('#!/bin/sh\nexec '+shlex.quote(binary)+' --no-config --vo=null --ao=null --pause "$@"\n')
        wrapper.chmod(0o700)

        def ready(name, position):
            deadline = time.monotonic()+10
            while time.monotonic() < deadline:
                s = app.player.status()
                if (s.get('name') == name and s.get('duration') == 8 and
                        abs(s.get('time-pos', -1)-position) < .15 and not s.get('seeking')):
                    return s
                time.sleep(.05)
            self.fail(s)

        def play(index):
            return app.playback(dict(op='play', id=j['id'], index=index), '127.0.0.1')['id']

        with patch.object(mp, 'executable', return_value=str(wrapper)):
            first = play(1)
            self.assertTrue(ready('a.mp4', 0)['next'])
            app.player.command(first, 'speed', 1.25)
            app.player.command(first, 'seek', 3.2)
            ready('a.mp4', 3.2)
            app.player.stop()
            row = app.library_action(dict(op='library'))['files'][0]
            app.library_action(dict(row, op='rename', new_name='z.mp4'))
            app.player = mp.Player()
            app.player.configure(app.DATA/'playback.json')
            second = play(2)
            state = ready('z.mp4', 3.2)
            self.assertEqual(state['speed'], 1.25)
            self.assertEqual(state['episode'], 2)
            self.assertNotIn(str(self.root), json.dumps(state))
            app.player.command(second, 'previous')
            first = ready('b.mp4', 0)['id']
            app.player.command(first, 'next')
            second = ready('z.mp4', 3.2)['id']
            app.player.command(second, 'previous')
            first = ready('b.mp4', 0)['id']
            app.player.command(first, 'seek', 7)
            ready('b.mp4', 7)
            app.player.command(first, 'pause')
            last = ready('z.mp4', 3.2)
            self.assertNotEqual(first, last['id'])
            app.player.command(last['id'], 'clear_memory')
            app.player.stop()
            saved = json.loads((app.DATA/'playback.json').read_text())
            self.assertEqual(saved['positions'], {})
            self.assertEqual(saved['settings'], {})
            self.assertFalse(saved['remember'])


if __name__ == '__main__':
    unittest.main()
