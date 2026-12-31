"""Relay a verified BT range, switching to the finished file at the exact cursor."""
from http.client import HTTPConnection, HTTPException
import mimetypes
import os
from pathlib import Path
import re
import socket
import stat
import threading
import time


def byte_range(value, size):
    """Return a half-open range. Invalid and unsatisfiable ranges produce 416."""
    if value is None:
        return 0, size
    match = re.fullmatch(r'bytes=([0-9]{0,20})-([0-9]{0,20})', value.strip(), re.I)
    if not match or not any(match.groups()):
        raise ValueError
    first, last = match.groups()
    if first:
        start = int(first)
        end = min(size, int(last)+1) if last else size
    else:
        start = max(0, size-int(last))
        end = size
    if not 0 <= start < end:
        raise ValueError
    return start, end


def endpoint(base, index):
    # No redirects, userinfo, proxies, DNS or alternate numeric host spellings.
    match = re.fullmatch(r'http://127\.0\.0\.1:([1-9][0-9]{0,4})(/[a-zA-Z0-9_-]+/)', base)
    if not match or int(match[1]) > 65535:
        raise ValueError('invalid worker endpoint')
    return int(match[1]), match[2] + str(index)


def content_type(name):
    kind = mimetypes.guess_type(name)[0]
    return kind if kind and kind.startswith(('video/', 'audio/')) else 'application/octet-stream'


class Cancelled(Exception):
    pass


class Request:
    def __init__(self, handler):
        self.handler = handler
        self.upstream = None
        self.stopped = threading.Event()
        self.sent = False

    def cancel(self):
        self.stopped.set()
        # In particular, wake a blocked getresponse() even when there are no
        # peers. Merely closing an HTTPConnection does not wake its file reader.
        for sock in (self.upstream, self.handler.connection):
            if sock is not None:
                try:
                    sock.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass

    def check(self, delay=0):
        if self.stopped.wait(delay):
            raise Cancelled

    def headers(self, code, size, start=0, end=0, name=''):
        self.check()
        self.sent = True
        h = self.handler
        h.close_connection = True
        h.send_response(code)
        h.send_header('Connection', 'close')
        h.send_header('Accept-Ranges', 'bytes')
        h.send_header('Cache-Control', 'no-store')
        h.send_header('X-Content-Type-Options', 'nosniff')
        h.send_header('Content-Security-Policy', "default-src 'none'; sandbox")
        h.send_header('Content-Length', str(end-start))
        if name:
            h.send_header('Content-Type', content_type(name))
        if code == 206:
            h.send_header('Content-Range', f'bytes {start}-{end-1}/{size}')
        elif code == 416:
            h.send_header('Content-Range', f'bytes */{size}')
        elif code == 503:
            h.send_header('Retry-After', '1')
        h.end_headers()

    def write(self, data):
        self.check()
        try:
            self.handler.wfile.write(data)
        except OSError:
            raise Cancelled from None


class ProxyStream:
    """One player URL. A newer valid GET supersedes the previous seek."""

    def __init__(self, index, name, size, source):
        if type(index) is not int or index < 1 or type(size) is not int or size < 0:
            raise ValueError('invalid file index or size')
        self.index, self.name, self.size, self.source = index, name, size, source
        self.lock = threading.Lock()
        self.active = None
        self.closed = False

    def close(self):
        with self.lock:
            self.closed = True
            if self.active:
                self.active.cancel()

    def origin(self, request):
        # Never call the application's state accessor with the proxy lock held.
        request.check()
        source = self.source()
        request.check()
        if isinstance(source, Path):
            return source
        if not isinstance(source, str):
            raise OSError('worker unavailable')
        return endpoint(source, self.index)

    def from_disk(self, request, source, status, pos, end):
        with os.fdopen(os.open(source, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), 'rb') as file:
            st = os.fstat(file.fileno())
            if not stat.S_ISREG(st.st_mode) or st.st_size != self.size:
                raise OSError('file unavailable')
            file.seek(pos)
            if not request.sent:
                request.headers(status, self.size, pos, end, self.name)
            while pos < end:
                data = file.read(min(256*1024, end-pos))
                if not data:
                    raise OSError('file truncated')
                request.write(data)
                pos += len(data)

    def relay(self, request, origin, status, pos, end):
        port, path = origin
        retries = 0
        while pos < end:
            request.check()
            conn = HTTPConnection('127.0.0.1', port, timeout=2)
            busy = False
            try:
                conn.connect()
                with self.lock:
                    # Serialize dispatch with cancel so an old reader cannot
                    # reclaim the worker after a newer seek has taken priority.
                    request.check()
                    request.upstream = conn.sock
                    conn.request('GET', path, headers={'Range': f'bytes={pos}-{end-1}'})
                    conn.sock.settimeout(25)
                with conn.getresponse() as r:
                    if r.status == 503:
                        busy = True
                    elif (r.status == 206 and r.getheader('Content-Range') == f'bytes {pos}-{end-1}/{self.size}'
                          or r.status == 200 and pos == 0 and end == self.size):
                        if int(r.getheader('Content-Length', '-1')) != end-pos:
                            raise ValueError('incorrect worker response length')
                        if not request.sent:
                            request.headers(status, self.size, pos, end, self.name)
                        while pos < end:
                            data = r.read1(min(128*1024, end-pos))
                            if not data:
                                break
                            request.write(data)
                            pos += len(data)
                    else:
                        raise ValueError('invalid worker range response')
            except (OSError, HTTPException):
                # A finishing worker closes its sockets before app.py has
                # reaped it. Only advance pos for bytes already sent downstream.
                pass
            finally:
                conn.close()
                request.upstream = None
            if pos == end:
                return
            retries += 1
            until = time.monotonic() + (1 if busy else 5)
            while True:
                current = self.origin(request)
                if isinstance(current, Path):
                    return self.from_disk(request, current, status, pos, end)
                if current != origin:
                    raise OSError('worker changed')
                if time.monotonic() >= until:
                    break
                request.check(.1)
            if retries > 2:
                raise OSError('worker unavailable')

    def serve(self, handler):
        request = Request(handler)
        values = handler.headers.get_all('Range', [])
        try:
            if len(values) > 1:
                raise ValueError
            start, end = byte_range(values[0] if values else None, self.size)
        except ValueError:
            request.headers(416, self.size)
            return
        status = 206 if values else 200
        body = handler.command == 'GET' and end > start
        try:
            with self.lock:
                if self.closed:
                    raise OSError('playback closed')
                if body:
                    if self.active:
                        self.active.cancel()
                    self.active = request
            origin = self.origin(request)
            if not body:
                request.headers(status, self.size, start, end, self.name)
            elif isinstance(origin, Path):
                self.from_disk(request, origin, status, start, end)
            else:
                self.relay(request, origin, status, start, end)
        except Cancelled:
            pass
        except (OSError, ValueError):
            if not request.sent and not request.stopped.is_set():
                request.headers(503, self.size)
        finally:
            with self.lock:
                if self.active is request:
                    self.active = None
