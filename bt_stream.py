"""Opt-in BT playback worker. The application proxies a private loopback endpoint."""
import argparse
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import secrets
import signal
import socket
import sys
import threading
import time
from urllib.parse import parse_qs, urlsplit

import libtorrent as lt

# The DEB service enables PYTHONSAFEPATH. Use the installed module location.
sys.path.insert(0, str(Path(__file__).resolve().parent))
from bt_bootstrap import ROUTERS, TRACKERS
from bt_proxy import byte_range, content_type


class Failure(Exception):
    """A message safe to show in the UI without disclosing peer or tracker data."""


def parameters(args):
    source = args.torrent
    if source.is_symlink() or not source.is_file() or not 0 < source.stat().st_size <= 8*1024*1024:
        raise Failure('找不到有效的种子文件')
    params = lt.load_torrent_buffer(source.read_bytes())
    info = params.ti
    if not info or not info.info_hashes().has_v1():
        raise Failure('边下边播需要 BT v1 或混合种子')
    if args.magnet:
        magnet = lt.parse_magnet_uri(args.magnet)
        if (not magnet.info_hashes.has_v1() or magnet.info_hashes.v1 != info.info_hashes().v1
                or (magnet.info_hashes.has_v2() and magnet.info_hashes.v2 != info.info_hashes().v2)):
            raise Failure('缓存的种子与磁力链接不符')
        trackers, tiers = list(params.trackers), list(params.tracker_tiers)
        for url in magnet.trackers:
            if url not in trackers:
                trackers.append(url)
                tiers.append(max(tiers, default=-1) + 1)
        params.trackers, params.tracker_tiers = trackers, tiers
        params.peers = magnet.peers
        params.dht_nodes = list(params.dht_nodes) + list(magnet.dht_nodes)
        params.url_seeds = list(params.url_seeds) + list(magnet.url_seeds)
        params.http_seeds = list(params.http_seeds) + list(magnet.http_seeds)
    extra = False
    if args.extra and args.magnet and not info.priv():
        url = urlsplit(args.magnet)
        fields = parse_qs(url.query, keep_blank_values=True)
        if (not url.fragment and 'xt' in fields and set(fields) <= {'xt', 'dn', 'xl'}
                and not (params.trackers or params.peers or params.url_seeds
                         or params.http_seeds or params.dht_nodes)):
            params.trackers = list(TRACKERS)
            params.tracker_tiers = list(range(len(TRACKERS)))
            extra = True

    catalog = json.loads(args.catalog.read_text())
    storage = info.layout()
    if not isinstance(catalog, list) or not 0 < len(catalog) == storage.num_files() <= 20000:
        raise Failure('种子的文件数与已选列表不符')
    selected = set(map(int, args.select.split(','))) if args.select is not None else set(range(1, len(catalog)+1))
    if not all(1 <= n <= len(catalog) for n in selected):
        raise Failure('种子文件编号无效')
    files = {}
    priorities = []
    for i, item in enumerate(catalog):
        name, size = storage.file_path(i), storage.file_size(i)
        path, flags = Path(name), storage.file_flags(i)
        if (item.get('index') != i+1 or item.get('name') != name or item.get('size') != size):
            raise Failure('种子文件名、编号或大小不一致，无法安全播放')
        if (path.is_absolute() or '..' in path.parts or flags & lt.file_storage.flag_symlink
                or any(p.is_symlink() for p in (path, *path.parents))
                or path.absolute() == source.absolute()
                or path.exists() and (not path.is_file() or path.stat().st_nlink != 1)):
            raise Failure('种子包含不可用的文件路径')
        wanted = i+1 in selected and not flags & lt.file_storage.flag_pad_file
        priorities.append(4 if wanted else 0)
        if wanted:
            files[i+1] = (name, size, storage.file_offset(i))
    if not files or not any(size for _, size, _ in files.values()):
        raise Failure('未选择有效文件')
    params.save_path = str(Path.cwd())
    params.file_priorities = priorities
    params.flags &= ~(lt.torrent_flags.auto_managed | lt.torrent_flags.paused | lt.torrent_flags.seed_mode)
    if info.priv():
        params.flags |= lt.torrent_flags.disable_dht | lt.torrent_flags.disable_pex
    settings = dict(enable_dht=not info.priv(), enable_lsd=False, enable_upnp=False,
                    enable_natpmp=False, listen_interfaces='0.0.0.0:0,[::]:0',
                    dht_bootstrap_nodes=','.join(ROUTERS) if not info.priv() else '',
                    ssrf_mitigation=True, validate_https_trackers=True,
                    connections_limit=128, request_queue_time=1, whole_pieces_threshold=0,
                    max_out_request_queue=64, announce_to_all_tiers=extra,
                    close_redundant_connections=False,
                    stop_tracker_timeout=1, alert_mask=int(lt.alert.category_t.storage_notification)
                    | int(lt.alert.category_t.status_notification) | int(lt.alert.category_t.error_notification))
    return params, files, settings


class Playback:
    """One active player per task. New seeks cancel prior reads and their deadlines."""
    def __init__(self, handle, info):
        self.handle, self.info = handle, info
        self.block = info.piece_length()
        self.cv = threading.Condition()
        self.reader = None
        self.pending = self.ready = None
        self.urgent = set()
        self.current = self.requested = self.priority = 0
        self.piece = -1
        self.normal = None
        self.release_at = self.min_bytes = None
        self.closed = False

    def restore(self):
        if self.normal is not None:
            self.handle.prioritize_pieces(self.normal)
            self.normal = None

    def tick(self, status, current_limit):
        # Let a newly connected peer concentrate on the first few verified
        # blocks. Restore normal picking even if it cannot supply that window.
        with self.cv:
            if self.normal is not None:
                if self.release_at is None and status.num_peers:
                    self.release_at = time.monotonic() + 3
                if (status.total_payload_download >= self.min_bytes
                        or (self.release_at is not None and time.monotonic() >= self.release_at)):
                    self.restore()
            if self.priority != self.requested and self.normal is None:
                if self.priority:
                    self.handle.file_priority(self.priority - 1, 4)
                self.priority = self.requested
                if self.priority:
                    self.handle.file_priority(self.priority - 1, 6)
            # Bound the stale requests a slow peer may be serving on seek.
            # Keep the normal queue for high rates and non-streaming jobs.
            if self.reader is None or status.download_payload_rate >= 1536*1024:
                return 64
            if status.download_payload_rate < 1024*1024:
                return 16
            return current_limit

    def clear(self):
        self.handle.clear_piece_deadlines()
        self.restore()
        for n in self.urgent:
            self.handle.piece_priority(n, 4)
        self.urgent.clear()

    def replace(self, reader, index=0):
        with self.cv:
            if self.closed:
                raise ConnectionAbortedError
            previous = self.reader
            self.reader = reader
            self.current, self.piece = index, -1
            self.pending = self.ready = None
            self.clear()
            self.cv.notify_all()
            if previous is not None:
                try:
                    previous.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass

    def finish(self, reader):
        with self.cv:
            if self.reader is reader:
                self.reader = self.pending = self.ready = None
                self.clear()

    def close(self):
        with self.cv:
            self.replace(None)
            self.closed = True

    def receive(self, alert):
        with self.cv:
            if self.pending == alert.piece:
                self.ready = bytes(alert.buffer) if not alert.ec.value() else b''
                self.cv.notify_all()

    def read(self, reader, piece, last):
        end = time.monotonic() + 20
        with self.cv:
            if self.reader is not reader:
                raise ConnectionAbortedError
            self.piece = piece
            # Keep a bounded window ahead of playback. Deadlines drive the
            # actual BT picker, not just the order in which bytes are served.
            ahead = min(12, max(1, 2*1024*1024 // self.block))
            # A newly connected peer starts with a random request burst before
            # the first deadline scheduler tick. Bound that burst to the seek
            # point and five neighbours. The three-second fallback starts at
            # peer connection, so tracker lookup cannot consume this window.
            status = self.handle.status(0)
            if (not self.handle.have_piece(piece) and not status.num_peers and self.normal is None
                    and 6 < self.info.num_pieces() <= 65536):
                self.normal = self.handle.get_piece_priorities()
                masked = [0] * len(self.normal)
                start = min(piece, len(masked)-6)
                masked[start:start+6] = self.normal[start:start+6]
                self.handle.prioritize_pieces(masked)
                ahead = min(ahead, 6)
                self.min_bytes = status.total_payload_download + min(1024*1024, 3*self.block)
                self.release_at = None
            for n in range(piece, min(last+1, piece+ahead)):
                if not self.handle.have_piece(n):
                    self.urgent.add(n)
                    self.handle.piece_priority(n, 7 if n == piece else 6)
                    self.handle.set_piece_deadline(n, (n-piece)*250)
            while self.reader is reader:
                if time.monotonic() >= end:
                    raise TimeoutError
                if self.pending is None and self.handle.have_piece(piece):
                    self.pending = piece
                    self.handle.read_piece(piece)
                if self.ready is not None:
                    data = self.ready
                    self.pending = self.ready = None
                    # Use libtorrent's disk reader for pieces that also span
                    # unselected files. Never serve sparse, unchecked bytes.
                    if (len(data) == self.info.piece_size(piece)
                            and hashlib.sha1(data).digest() == self.info.hash_for_piece(piece)):
                        self.urgent.discard(piece)
                        return data
                    self.handle.force_recheck()
                    raise TimeoutError
                self.cv.wait(.01 if self.normal is not None else .08)
        raise ConnectionAbortedError


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def handle_file(self, head):
        server = self.server
        index = self.path.removeprefix(server.secret)
        if (self.headers.get('Host') != server.host or not self.path.startswith(server.secret)
                or not re.fullmatch('[1-9][0-9]{0,4}', index) or int(index) not in server.files):
            self.send_error(404)
            return
        name, size, offset = server.files[int(index)]
        value = self.headers.get('Range')
        try:
            start, end = byte_range(value, size)
        except ValueError:
            self.send_response(416)
            self.send_header('Content-Range', f'bytes */{size}')
            self.send_header('Content-Length', '0')
            self.end_headers()
            return
        player = server.player
        pos, stop = offset + start, offset + end
        block = player.block
        sent = False
        try:
            if not head and pos < stop:
                player.replace(self.connection, int(index))
                data = player.read(self.connection, pos // block, (stop-1) // block)
            self.send_response(206 if value is not None else 200)
            self.send_header('Accept-Ranges', 'bytes')
            self.send_header('Content-Type', content_type(name))
            self.send_header('Content-Length', str(end-start))
            self.send_header('Cache-Control', 'no-store')
            self.send_header('X-Content-Type-Options', 'nosniff')
            if value is not None:
                self.send_header('Content-Range', f'bytes {start}-{end-1}/{size}')
            self.end_headers()
            sent = True
            if head:
                return
            while pos < stop:
                take = min(stop-pos, block-pos % block)
                self.wfile.write(memoryview(data)[pos % block:pos % block+take])
                pos += take
                if pos < stop:
                    data = player.read(self.connection, pos // block, (stop-1) // block)
        except TimeoutError:
            if not sent:
                self.send_response(503)
                self.send_header('Retry-After', '1')
                self.send_header('Content-Length', '0')
                self.end_headers()
        except (OSError, RuntimeError):
            pass
        finally:
            if not head:
                player.finish(self.connection)

    def do_GET(self):
        self.handle_file(False)

    def do_HEAD(self):
        self.handle_file(True)


class Server(ThreadingHTTPServer):
    def __init__(self, handle, info, files):
        super().__init__(('127.0.0.1', 0), Handler)
        self.host = '127.0.0.1:' + str(self.server_port)
        self.secret = '/' + secrets.token_urlsafe(32) + '/'
        self.files = files
        self.player = Playback(handle, info)

    def get_request(self):
        conn, addr = super().get_request()
        conn.settimeout(10)
        return conn, addr

    def handle_error(self, *args):
        pass  # Never log a playback URL or a disconnected proxy's request.


def report(**fields):
    print('DOGBT ' + json.dumps(fields, ensure_ascii=False), flush=True)


def piece_map(flags, first, stop, cursor=-1):
    """Summarize complete, partial and missing runs; never interpolate checked bytes."""
    total = stop-first
    width = min(96, total)
    bins = []
    for i in range(width):
        a = first+total*i//width
        b = first+total*(i+1)//width
        confirmed = sum(flags[a:b])
        bins.append('2' if confirmed == b-a else '1' if confirmed else '0')
    return dict(bins=''.join(bins), count=total, checked=sum(flags[first:stop]),
                cursor=(cursor-first)*width//total if first <= cursor < stop else -1)


def summary(server, status, progress):
    player = server.player
    with player.cv:
        index = (player.current if player.reader else 0) or player.requested or player.current
        cursor = player.piece if player.reader else -1
        preferred = player.requested
    if index not in server.files:
        index = next((i for i, (_,n,_) in server.files.items() if progress[i-1] < n),
                     next(i for i, (_,n,_) in server.files.items() if n))
    name, size, offset = server.files[index]
    block = player.block
    flags = status.pieces
    start, end = offset//block, (offset+size+block-1)//block
    # Libtorrent can drop its bitfield once the torrent has become a seed.
    if status.is_seeding and len(flags) < end:
        start, end, cursor = 0, end-start, cursor-start
        flags = bytes([1]) * end
    data = piece_map(flags, start, end, cursor)
    data.update(index=index, name=name, priority=preferred, size=size, done=progress[index-1])
    return data


def policy(path, files):
    try:
        prefs = json.loads(path.read_text())
        rate, priority = prefs['limit'], prefs['priority']
        return (rate if type(rate) is int and 0 <= rate <= 1024**3 else 0,
                priority if type(priority) is int and priority in files and files[priority][1] else 0)
    except (KeyError, ValueError, OSError, TypeError):
        return 0, 0


def run(args):
    params, files, settings = parameters(args)
    info = params.ti
    size = sum(total for _, total, _ in files.values())
    settings_path = args.catalog.with_suffix('.settings.json')
    rate, preferred = policy(settings_path, files)
    params.download_limit = rate or -1
    if preferred:
        params.file_priorities = [6 if i+1 == preferred else priority
                                  for i, priority in enumerate(params.file_priorities)]
    session = lt.session(settings)
    handle = session.add_torrent(params)
    with Server(handle, info, files) as server:
        server.player.requested = server.player.priority = preferred
        threading.Thread(target=server.serve_forever, args=(.05,), daemon=True).start()
        base = 'http://' + server.host + server.secret
        next_report = 0
        request_limit = settings['max_out_request_queue']
        try:
            while True:
                if args.stopping:
                    raise KeyboardInterrupt
                for event in session.pop_alerts():
                    if isinstance(event, lt.read_piece_alert):
                        server.player.receive(event)
                    elif isinstance(event, lt.torrent_finished_alert):
                        next_report = 0
                if time.monotonic() >= next_report:
                    next_report = time.monotonic() + .4
                    new_rate, server.player.requested = policy(settings_path, files)
                    if rate != new_rate:
                        rate = new_rate
                        handle.set_download_limit(rate)
                    status = handle.status()
                    limit = server.player.tick(status, request_limit)
                    if limit != request_limit:
                        session.apply_settings({'max_out_request_queue': limit})
                        request_limit = limit
                    if status.errc.value():
                        raise Failure('BT 读写失败，请检查文件及磁盘剩余空间')
                    progress = handle.file_progress(lt.torrent_handle.piece_granularity)
                    done = sum(progress[i-1] for i in files)
                    complete = status.is_finished and done == size
                    if complete:
                        handle.pause()
                    checking = status.state in (lt.torrent_status.checking_files,
                                                lt.torrent_status.checking_resume_data)
                    report(base=base, size=size, done=done, peers=status.num_peers,
                           seeds=status.num_seeds, pieces=summary(server, status, progress), file_done=progress,
                           speed=status.download_payload_rate, error='',
                           phase='校验已有分块' if checking else
                           ('BT 边下边播' if status.num_peers else '寻找可用节点'))
                    if complete:
                        break
                # Wake as soon as libtorrent delivers a verified piece instead
                # of pacing playback to a fixed number of blocks per second.
                session.wait_for_alert(80)
        finally:
            server.player.close()
            server.shutdown()
            handle.pause()
            handle.flush_cache()
            until = time.monotonic()+2
            while time.monotonic() < until:
                if any(isinstance(a, lt.cache_flushed_alert) for a in session.pop_alerts()):
                    break
                time.sleep(.02)
            session.remove_torrent(handle)
    if any(n and (not Path(name).is_file() or Path(name).stat().st_size != n)
           for name, n, _ in files.values()):
        raise Failure('保存的 BT 文件长度不符')


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--torrent', type=Path, required=True)
    parser.add_argument('--catalog', type=Path, required=True)
    parser.add_argument('--select')
    parser.add_argument('--magnet')
    parser.add_argument('--extra', action='store_true')
    args = parser.parse_args()
    os.umask(0o077)
    # A signal may arrive inside a native libtorrent call. Record it and let
    # the main loop perform the pause/flush outside that call.
    args.stopping = False

    def pause(*_):
        args.stopping = True

    signal.signal(signal.SIGINT, pause)
    signal.signal(signal.SIGTERM, pause)
    try:
        run(args)
        return 0
    except KeyboardInterrupt:
        return 130
    except Failure as exc:
        message = str(exc)
    except (ValueError, RuntimeError, OSError, TypeError, AttributeError):
        message = 'BT 播放引擎启动失败，请检查种子和文件列表'
    report(error=message)
    return 1


if __name__ == '__main__':
    sys.exit(main())
