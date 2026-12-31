"""A single, app-owned native mpv window. The browser never gets raw mpv IPC."""
import json
import math
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import tempfile
import threading
import time

MEDIA = frozenset(('.mp4 .m4v .mkv .mov .avi .webm .flv .ts .m2ts .mts .vob .mpg .mpeg .3gp '
                   '.wmv .rm .rmvb .asf .mxf .ogv .m4a .m4b .ogg .oga .mp3 .wav .aiff .flac '
                   '.opus .aac .ac3 .dts .wma .ape .amr .alac .mka .weba .tak .wv').split())
SUBS = frozenset('.srt .ass .ssa .vtt .sub .idx .sup .ttml .smi .sami .lrc'.split())
LIMITS = {'speed': (.25, 4), 'volume': (0, 100), 'audio-delay': (-10, 10),
          'sub-delay': (-60, 60), 'sub-scale': (.25, 4),
          'brightness': (-100, 100), 'contrast': (-100, 100), 'saturation': (-100, 100)}
TRACKS = ('aid', 'sid', 'secondary-sid')
STATUS = ('pause', 'time-pos', 'duration', 'paused-for-cache', 'demuxer-cache-duration',
          'fullscreen', 'mute', 'eof-reached', 'seeking', 'seekable', *LIMITS, *TRACKS, 'track-list')


def executable():
    # The user service may not inherit the PATH of an interactive terminal.
    local = Path.home() / '.local/bin/mpv'
    if local.is_file() and os.access(local, os.X_OK):
        return str(local)
    return shutil.which('mpv')


def pick(subtitle=False):
    if not shutil.which('zenity'):
        raise ValueError('请先安装 zenity 以使用系统文件选择器')
    suffixes = SUBS if subtitle else MEDIA
    label = '字幕' if subtitle else '音视频'
    patterns = ' '.join('*'+ext for ext in sorted(suffixes | {x.upper() for x in suffixes}))
    result = subprocess.run(['zenity', '--file-selection', '--title=修狗快传 · 选择'+label,
                             '--file-filter='+label+' | '+patterns, '--file-filter=所有文件 | *'],
                            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
    if result.returncode:
        if result.returncode != 1:
            raise ValueError('无法打开系统文件选择器，请检查桌面环境')
        return None
    path = Path(result.stdout.rstrip('\n')).resolve(strict=True)
    if not path.is_file() or path.suffix.lower() not in suffixes:
        raise ValueError('请选择有效的'+label+'文件')
    return path


def numeric(value, low, high):
    if type(value) not in (int, float) or not low <= value <= high:
        raise ValueError('播放参数超出可用范围')
    return value


def control(key, value):
    if key in ('pause', 'fullscreen', 'mute'):
        return ['cycle', key]
    if key == 'seek':
        return ['seek', numeric(value, 0, 365*86400), 'absolute+exact']
    if key in LIMITS:
        return ['set_property', key, numeric(value, *LIMITS[key])]
    if key in TRACKS:
        if value == 'no' or type(value) is int and 1 <= value <= 65535:
            return ['set_property', key, value]
    raise ValueError('无效的播放操作')


class Player:
    def __init__(self):
        self.lock = threading.RLock()
        self.proc = self.stream = self.route = None
        self.error = ''

    def open(self, name, path=None, stream=None, host=None):
        binary = executable()
        if not binary:
            raise ValueError('未找到 mpv，请先安装 mpv 再播放')
        route = None
        if stream:
            # An opaque, per-playback ticket. No job token, torrent paths or URL
            # credentials appear in the mpv history or the web API.
            route = '/play/' + secrets.token_urlsafe(32) + '/media' + Path(name).suffix.lower()
            path = 'http://' + host + route
        with self.lock:
            self.stop()
            tmp = tempfile.TemporaryDirectory(prefix='xg-mpv-', dir='/tmp')
            ipc = str(Path(tmp.name) / 'control')
            args = [binary, '--no-terminal', '--no-ytdl', '--no-load-unsafe-playlists',
                    '--no-access-references', '--force-window=immediate', '--keep-open=yes',
                    '--title=修狗快传 · ${media-title}', '--input-ipc-server='+ipc]
            if stream:
                # Read ahead, but leave a seek meaningful even for medium-size files.
                args += ['--cache=yes', '--demuxer-max-bytes=8MiB', '--demuxer-max-back-bytes=3MiB',
                         '--cache-pause-wait=1', '--network-timeout=70', '--no-save-position-on-quit',
                         '--no-resume-playback']
            # Native configuration and user Lua scripts stay enabled, including
            # new local subtitle / sound / video controls on the next launch.
            try:
                proc = subprocess.Popen([*args, '--', str(path)], stdin=subprocess.DEVNULL,
                                        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                        start_new_session=True)
            except OSError:
                tmp.cleanup()
                if stream:
                    stream.close()
                raise ValueError('无法启动 mpv，请检查安装')
            self.proc, self.ipc, self.name = proc, ipc, Path(name).name
            self.stream, self.route = stream, route
            self.id = secrets.token_hex(10)
            self.error = ''
            self.started = time.monotonic()
            threading.Thread(target=self._wait, args=(proc, tmp, stream), daemon=True).start()
            return {'id': self.id, 'name': self.name}

    def _wait(self, proc, tmp, stream):
        rc = proc.wait()
        with self.lock:
            if self.proc is proc:
                self.proc = self.stream = self.route = None
                if rc:
                    self.error = 'mpv 未能正常播放，请检查文件、解码支持或可用 BT 节点'
        if stream:
            stream.close()
        tmp.cleanup()

    def lookup(self, path):
        with self.lock:
            return self.stream if self.route and path.isascii() and secrets.compare_digest(self.route, path) else None

    def stop(self):
        with self.lock:
            proc, stream = self.proc, self.stream
            self.proc = self.stream = self.route = None
            self.error = ''
            if stream:
                stream.close()
            if proc is not None and proc.poll() is None:
                try:
                    proc.terminate()
                    proc.wait(timeout=1)
                except subprocess.TimeoutExpired:
                    proc.kill()
                except ProcessLookupError:
                    pass

    def _ipc(self, requests):
        results = {}
        commands = b''.join((json.dumps({'command': c, 'request_id': i})+'\n').encode()
                            for i, c in enumerate(requests))
        with socket.socket(socket.AF_UNIX) as s:
            s.settimeout(1.2)
            s.connect(self.ipc)
            s.sendall(commands)
            with s.makefile('rb') as f:
                while len(results) < len(requests):
                    raw = f.readline(1024*1024)
                    if not raw or not raw.endswith(b'\n'):
                        raise OSError('mpv IPC 已断开')
                    msg = json.loads(raw)
                    if 'request_id' in msg:
                        results[msg['request_id']] = msg
        return [results[i] for i in range(len(requests))]

    def status(self):
        with self.lock:
            if not self.proc:
                return {'active': False, 'message': self.error}
            data = dict(active=True, id=self.id, name=self.name, stream=bool(self.stream))
            try:
                rows = self._ipc([['get_property', k] for k in STATUS])
            except (OSError, ValueError):
                data.update(waiting=True, message='正在打开媒体' if time.monotonic()-self.started < 10
                            else '正在等待 mpv 响应，请检查播放器窗口')
                return data
            for k, row in zip(STATUS, rows):
                value = row.get('data')
                if k == 'track-list':
                    # Never export external-filename or other metadata with local paths.
                    data[k] = [{name: t.get(name) for name in ('type','id','title','lang','codec')}
                               for t in (value or []) if t.get('type') in ('sub', 'audio')]
                elif type(value) in (int, float) and math.isfinite(value) or type(value) is bool or value == 'no':
                    data[k] = value
            return data

    def command(self, session, key, value=None):
        if key == 'subtitle':
            with self.lock:
                if not self.proc or session != self.id:
                    raise ValueError('当前播放已结束或已切换文件')
            # The picker can stay open while another file starts playing.
            # Recheck the session under the lock before sending sub-add.
            file = pick(True)
            if file is None:
                return {}
            cmd = ['sub-add', str(file), 'select']
        elif key != 'stop':
            cmd = control(key, value)
        with self.lock:
            if not self.proc or session != self.id:
                raise ValueError('当前播放已结束或已切换文件')
            if key == 'stop':
                self.stop()
            else:
                try:
                    answer = self._ipc([cmd])[0]
                except OSError:
                    raise ValueError('mpv 正在加载，请稍后重试')
                if answer.get('error') != 'success':
                    raise ValueError('当前媒体暂时无法执行这项操作')
            return {}
