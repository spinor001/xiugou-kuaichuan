"""Offline library checks. Native dialogs and trash are mocked, all files are disposable."""
import errno
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import download_library as library


class Library(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve()
        self.job = dict(id='0123456789ab')
        self.folder = self.root / self.job['id']
        self.folder.mkdir()
        self.other = self.root / 'other'
        self.other.mkdir()
        self.protected = self.other / 'leave-this.txt'
        self.protected.write_bytes(b'keep')

    def tearDown(self):
        self.assertEqual(self.protected.read_bytes(), b'keep')

    @patch.object(library.shutil, 'which', return_value='/usr/bin/zenity')
    @patch.object(library.subprocess, 'run')
    def test_pick_and_reuse_directory(self, run, _):
        run.return_value = subprocess.CompletedProcess([], 1)
        self.assertIsNone(library.pick_directory())
        run.return_value = subprocess.CompletedProcess([], 0, str(self.other) + '\n')
        path = library.pick_directory()
        key = library.remember(self.root, path)
        self.assertEqual(key, library.remember(self.root, path))
        self.assertEqual(library.selected_place(self.root, key), self.other)
        self.assertEqual(library.job_dir(dict(self.job, root=str(path)), self.root), path/self.job['id'])
        with self.assertRaises(ValueError):
            library.selected_place(self.root, str(path))
        moved = self.root / 'moved'
        path.rename(moved)
        path.symlink_to(moved)
        with self.assertRaises(ValueError):
            library.selected_place(self.root, key)
        with self.assertRaises(ValueError):
            library.job_dir(dict(self.job, root=str(path)), self.root)
        with self.assertRaises(ValueError):
            library.job_dir(self.job, path)

    def test_paths_stay_inside_job(self):
        for identifier in ['../other', 'abcdef', '/tmp', '0' * 13]:
            with self.subTest(identifier=identifier), self.assertRaises(ValueError):
                library.job_dir(dict(id=identifier), self.root)
        (self.folder/'nested').symlink_to(self.other, target_is_directory=True)
        (self.folder/'file').symlink_to(self.protected)
        for name in ['../other/leave-this.txt', 'nested/leave-this.txt', 'file', str(self.protected),
                     '.xg-parts/transfer.part', 'file.ARIA2', 'a/.hidden/secret', '', '.', r'..\outside']:
            with self.subTest(name=name), self.assertRaises(ValueError):
                library.visible_path(self.folder, name)
        self.assertEqual(library.entries(self.folder, self.job), [])
        self.folder.rename(self.root/'old')
        self.folder.symlink_to(self.other)
        with self.assertRaises(ValueError):
            library.job_dir(self.job, self.root)
        self.assertEqual(library.entries(self.folder, self.job), [])

    def test_visible_downloads_and_categories(self):
        private = self.folder / '.xg-parts'
        private.mkdir()
        (private/'transfer.part').write_bytes(b'test')
        cached = self.folder / 'metadata.torrent'
        cached.write_bytes(b'cache')
        (self.folder/'notes.aria2').write_bytes(b'control')
        files = {'FILE.APK': 'app', 'sound.OGG': 'audio', '电影.mkv': 'video', 'a.ZIP': 'archive',
                 '笔记.pdf': 'doc', 'image.gif': 'image', 'raw.xyz': 'other'}
        for name in files:
            (self.folder/name).touch()
        rows = library.entries(self.folder, self.job, cached=cached)
        self.assertEqual({f['name']: f['category'] for f in rows}, files)
        self.assertEqual([f['index'] for f in rows], list(range(1, len(files)+1)))

    def test_bt_only_complete_selected_files_with_stable_indices(self):
        base = self.folder/'dir'
        base.mkdir()
        catalog = [dict(index=i, name=f'dir/{i}.mp4', size=4) for i in range(1, 5)]
        for i, body in enumerate([b'skip', b'good', b'cut'], 1):
            (base/f'{i}.mp4').write_bytes(body)
        self.job.update(selected=[2, 3, 4], catalog_ready=True)
        row, = library.entries(self.folder, self.job, catalog)
        self.assertEqual((row['index'], row['name']), (2, 'dir/2.mp4'))
        library.rename(base/'2.mp4', '新片.mp4')
        self.job['renamed'] = {'2': 'dir/新片.mp4'}
        row, = library.entries(self.folder, self.job, catalog)
        self.assertEqual((row['index'], row['name']), (2, 'dir/新片.mp4'))
        # Missing metadata cannot prove which files were selected.
        self.assertEqual(library.entries(self.folder, self.job), [])
        self.job['renamed'] = {'2': '../other/leave-this.txt'}
        self.assertEqual(library.entries(self.folder, self.job, catalog), [])

    def test_sha256_and_duplicates(self):
        known = 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad'
        for name, data in {'one': b'abc', 'two': b'abc', 'three': b'xyz', 'four': b'longer'}.items():
            (self.folder/name).write_bytes(data)
        src = self.folder/'one'
        self.assertEqual(library.digest(src), dict(sha256=known, matches=None))
        self.assertTrue(library.digest(src, known.upper())['matches'])
        self.assertFalse(library.digest(src, '0'*64)['matches'])
        for invalid in ['?', 'x'*64, known[:-1]]:
            with self.assertRaises(ValueError):
                library.digest(src, invalid)
        rows = [dict(row, path=str(self.folder / row['name']))
                for row in library.entries(self.folder, self.job)]
        with patch.object(library, 'digest', wraps=library.digest) as digest:
            groups = library.duplicate_groups(rows)
        self.assertEqual(digest.call_count, 3)
        self.assertEqual({(f['name'], f['sha256']) for f in groups}, {('one', known), ('two', known)})
        self.assertTrue(all('sha256' not in row for row in rows))
        link = self.folder/'linked'
        link.symlink_to(src)
        with self.assertRaises((OSError, ValueError)):
            library.digest(link)

    def test_rename_never_overwrites_or_changes_directory(self):
        src = self.folder/'a'
        src.write_bytes(b'data')
        target = self.folder/'b'
        target.write_bytes(b'keep')
        for name in ['b', '../file', '.hidden', '', 'bad\nname', 'a.aria2', r'..\file', 'bad\u202ename',
                     '长'*100, str(self.protected)]:
            with self.subTest(name=name), self.assertRaises(ValueError):
                library.rename(src, name)
        self.assertEqual(target.read_bytes(), b'keep')
        self.assertEqual(library.rename(src, 'a'), src)
        new = library.rename(src, '新名')
        self.assertFalse(src.exists())
        self.assertEqual(new.read_bytes(), b'data')
        with patch.object(os, 'link', side_effect=OSError(errno.EOPNOTSUPP, 'no hard links')):
            with self.assertRaises((OSError, ValueError)):
                library.rename(new, 'b')
            self.assertEqual(target.read_bytes(), b'keep')
            self.assertEqual(library.rename(new, 'c').read_bytes(), b'data')

    def test_only_known_checkpoints_are_cleared(self):
        output = self.folder/'transfer.part'
        output.write_bytes(b'published')
        private = self.folder/'.xg-parts'
        private.mkdir()
        other = private/'keep.txt'
        other.write_bytes(b'private')
        link = private/'transfer.tmp'
        link.symlink_to(self.protected)
        for name in ['transfer.part', 'transfer.json', 'speed.limit']:
            (private/name).write_bytes(b'123')
        self.assertEqual(library.clean_cache(self.folder, 'BT'), 0)
        self.assertTrue((private/'transfer.part').exists())
        self.assertEqual(library.clean_cache(self.folder, 'HTTPS'), 9)
        self.assertEqual(library.clean_cache(self.folder, 'HTTPS'), 0)
        self.assertEqual(other.read_bytes(), b'private')
        self.assertTrue(link.is_symlink())
        self.assertEqual(output.read_bytes(), b'published')
        self.assertFalse((private/'transfer.part').exists())

    def test_x_cache_does_not_follow_links(self):
        private = self.folder/'.xg-parts'
        private.symlink_to(self.other)
        self.assertEqual(library.clean_cache(self.folder, 'HTTP'), 0)
        private.unlink()
        private.mkdir()
        media = private/'X-123-1.mp4'
        media.mkdir()
        (media/'transfer.part').write_bytes(b'1234')
        (private/'X-123-2.jpg').symlink_to(self.other)
        (private/'elsewhere').mkdir()
        other = private/'elsewhere'/'transfer.part'
        other.write_bytes(b'keep')
        self.assertEqual(library.clean_cache(self.folder, 'X'), 4)
        self.assertFalse(media.exists())
        self.assertEqual(other.read_bytes(), b'keep')
        self.assertTrue((private/'X-123-2.jpg').is_symlink())

    @patch.object(library.shutil, 'which', return_value='/usr/bin/gio')
    @patch.object(library.subprocess, 'run')
    def test_trash_has_no_permanent_deletion_fallback(self, run, _):
        run.return_value = subprocess.CompletedProcess([], 1)
        with self.assertRaises(ValueError):
            library.trash(self.protected)
        self.assertEqual(run.call_args.args[0], ['gio', 'trash', '--', str(self.protected)])


if __name__ == '__main__':
    unittest.main()
