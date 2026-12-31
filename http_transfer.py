"""Adaptive HTTP range downloader. Run one process per output file on Linux."""
import argparse
from collections import deque
from email.utils import parsedate_to_datetime
import errno
import fcntl
import hashlib
import heapq
import http.client
import json
import os
from pathlib import Path
import queue
import re
import shutil
import signal
import socket
import ssl
import stat
import struct
import sys
import threading
import time
import unicodedata
import zipfile
import zlib
from urllib.error import HTTPError, URLError
from urllib.parse import parse_qsl, quote, unquote, urlsplit, urlunsplit
from urllib.request import HTTPRedirectHandler, HTTPSHandler, Request, build_opener

MIB = 1024 * 1024
READ = 64 * 1024
RETRIES = 5
NETWORK_ERRORS = (OSError, http.client.HTTPException)


class Failure(Exception):
    """Only these messages may be shown to the user."""
    def __init__(self, message, kind='content', retryable=False, retry_after=0):
        super().__init__(message)
        self.kind = kind
        self.retryable = retryable
        self.retry_after = retry_after


class FullDownload(Exception):
    """The server no longer honours the requested byte ranges."""


class Redirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        dest = urlsplit(newurl)
        if dest.scheme not in ('http', 'https') or dest.username is not None:
            raise Failure('不支持该跳转地址', 'invalid')
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def normalize(url):
    p = urlsplit(url)
    if p.scheme not in ('http', 'https') or not p.hostname or p.username is not None:
        raise Failure('请检查直链地址', 'invalid')
    host = p.hostname.encode('idna').decode('ascii')
    if ':' in host:
        host = '[' + host + ']'
    if p.port is not None:
        host += ':' + str(p.port)
    safe = "/%:@!$&'()*+,;=-._~"
    return urlunsplit((p.scheme, host, quote(p.path, safe), quote(p.query, safe + '?'), ''))


APK_MIME = 'application/vnd.android.package-archive'
GENERIC = {'', '.bin', '.dat', '.download', '.tmp', '.php', '.aspx', '.jsp', '.do'}
BUNDLES = {'.apks', '.apkm', '.aab', '.xapk'}
PARAM = re.compile(r';\s*([^;=\s]+)\s*=\s*(?:"((?:[^"\\]|\\.)*)"|([^";]*))')
AUTH_PARAM = re.compile(
    r'token|access_token|auth|auth_key|auth_token|ticket|sig|sign|signature|expires|expiry|'
    r'timestamp|nonce|policy|key-pair-id|awsaccesskeyid|x-(?:amz|goog)-[\w-]+', re.I | re.ASCII)


def resource_url(url):
    """Ignore renewable credentials only. Keep object IDs, versions and unknown parameters."""
    base, _, query = url.partition('?')
    parts = [p for p in query.split('&') if p and not AUTH_PARAM.fullmatch(p.partition('=')[0])]
    return base + ('?' + '&'.join(parts) if parts else '')


def clean_name(raw):
    """Reduce a server suggestion to one visible basename, budgeting bytes for its suffix."""
    name = re.split(r'[/\\]', raw)[-1]
    name = ''.join('_' if c in '<>:"|?*' or unicodedata.category(c) in ('Cc', 'Cf', 'Cs')
                   else c for c in name).strip().rstrip(' .')
    if name.startswith('.'):
        name = 'download' + name
    stem, ext = os.path.splitext(name)
    if len(ext) > 20:
        stem, ext = name, ''
    return stem.encode()[:220 - len(ext.encode())].decode('utf-8', 'ignore') + ext


def expected_sha256(text):
    if not isinstance(text, str) or text and not re.fullmatch(r'[a-fA-F0-9]{64}', text):
        raise ValueError('SHA-256 应为 64 位十六进制')
    return text.lower()


def apk_name(name):
    name = clean_name(name)
    stem, ext = os.path.splitext(name)
    if ext.lower() in GENERIC | {'.apk', '.zip'}:
        name = stem
    if name.lower().endswith('.apk'):
        name = name[:-4]
    return clean_name((name or 'download') + '.apk')


def attachment(value):
    """An extended RFC 5987 filename takes precedence regardless of parameter order."""
    fallback = ''
    if len(value) > 8192:
        return fallback
    for key, quoted, plain in PARAM.findall(value):
        val = quoted.replace(r'\"', '"').replace('\\\\', '\\') or plain.strip()
        if key.lower() == 'filename*':
            parts = val.split("'", 2)
            if (len(parts) == 3 and parts[0].lower() in ('utf-8', 'iso-8859-1')
                    and not re.search(r'%(?![\da-fA-F]{2})', parts[2])):
                try:
                    name = clean_name(unquote(parts[2], encoding=parts[0], errors='strict'))
                except UnicodeDecodeError:
                    continue
                if name:
                    return name
        elif key.lower() == 'filename' and not fallback:
            # http.client represents undecoded header octets as Latin-1.
            try:
                val = val.encode('latin-1').decode('utf-8')
            except UnicodeError:
                pass
            fallback = clean_name(val)
    return fallback


def url_names(url):
    source = urlsplit(url)
    yield clean_name(unquote(source.path.rsplit('/', 1)[-1]))
    for key, val in parse_qsl(source.query):
        if key.lower() in ('filename', 'file_name', 'name') and '.' in val:
            yield clean_name(val)


class Names:
    """Merge suggestions from the probe and the response providing the data."""
    def __init__(self, response, original=''):
        self.header = attachment(response.headers.get('Content-Disposition', ''))
        self.target = list(url_names(response.url))
        self.original = list(url_names(original))
        self.apk = response.headers.get('Content-Type', '').split(';')[0].strip().lower() == APK_MIME

    def merge(self, block):
        if not self.header or (Path(self.header).suffix.lower() in GENERIC and block.header):
            self.header = block.header
        self.target = block.target + self.target
        self.apk |= block.apk

    def choose(self, output):
        values = [self.header, *self.target, *self.original]
        self.apk |= any(v.lower().endswith('.apk') for v in values)
        if output:
            name = clean_name(output)
            if Path(output).name != output or output.startswith('.') or '\\' in output or not name:
                raise Failure('无效的输出文件名', 'invalid')
            self.apk |= name.lower().endswith('.apk')
        else:
            name = next((v for v in values if Path(v).suffix.lower() not in GENERIC), '')
            if self.apk and Path(name).suffix.lower() not in BUNDLES:
                name = next((v for v in values if v.lower().endswith('.apk')), name)
            if not name:
                name = next((v for v in values if v), 'download')
        if name.lower().endswith('.aria2'):
            raise Failure('文件名与下载控制文件冲突，请指定其他文件名', 'invalid')
        return apk_name(name) if self.apk and Path(name).suffix.lower() not in BUNDLES else name


def filename(response, output, original=''):
    return Names(response, original).choose(output)


def binary_manifest(data):
    """Check an Android binary XML document's first element via its string pool."""
    if len(data) < 8 or struct.unpack_from('<HHI', data) != (3, 8, len(data)):
        return False
    pos, pool = 8, None
    while pos + 8 <= len(data):
        kind, header, total = struct.unpack_from('<HHI', data, pos)
        if header < 8 or total < header or pos + total > len(data):
            return False
        if kind == 1 and header >= 28:  # RES_STRING_POOL_TYPE
            count, _, flags, start = struct.unpack_from('<4I', data, pos + 8)
            if not header + count * 4 <= start < total:
                return False
            pool = pos + header, pos + start, pos + total
        elif kind == 0x102:  # RES_XML_START_ELEMENT_TYPE
            if not pool or header < 16 or total < header + 20:
                return False
            index, = struct.unpack_from('<I', data, pos + header + 4)
            if index >= count:
                return False
            offset, = struct.unpack_from('<I', data, pool[0] + index * 4)
            root = (b'\x08\x08manifest\0' if flags & 0x100 else
                    b'\x08\0' + 'manifest'.encode('utf-16le') + b'\0\0')
            return data.startswith(root, pool[1] + offset, pool[2])
        pos += total
    return False


def is_apk(path):
    """Identify the archive format only. Package signing is the installer's job."""
    try:
        with open(path, 'rb') as src:
            if src.read(4) != b'PK\x03\x04':
                return False
            with zipfile.ZipFile(src) as archive:
                matches = [i for i in archive.infolist() if i.filename == 'AndroidManifest.xml']
                if len(matches) != 1:
                    return False
                info = matches[0]
                if (info.file_size > 8 * MIB or info.compress_size > 9 * MIB or info.flag_bits & 1
                        or info.compress_type not in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED)):
                    return False
                return binary_manifest(archive.read(info))
    except (OSError, EOFError, ValueError, RuntimeError, zipfile.BadZipFile, zlib.error):
        return False


def validator(headers):
    etag = headers.get('ETag', '')
    if re.fullmatch(r'"[^"\s]*"', etag):
        return 'ETag', etag
    date = headers.get('Last-Modified')
    if date:
        try:
            parsedate_to_datetime(date)
            return 'Last-Modified', date
        except (ValueError, OverflowError):
            pass
    return '', ''


def length(response):
    if response.headers.get('Content-Encoding', 'identity').lower() != 'identity':
        raise Failure('服务器返回压缩内容，无法安全写入原文件')
    value = response.headers.get('Content-Length')
    if value is None:
        return None
    if not re.fullmatch(r'[0-9]{1,19}', value):
        raise Failure('服务器返回的文件长度无效')
    return int(value)


def retry_delay(exc, attempt):
    delay = .35 * 2 ** attempt
    if isinstance(exc, http.client.InvalidURL):
        raise Failure('请检查直链地址', 'invalid')
    if isinstance(exc, HTTPError):
        exc.close()
        if exc.code not in (408, 425, 429, 500, 502, 503, 504):
            hint = {
                401: '需要登录或授权，请更换直链', 403: '链接可能已过期或无权访问，请更换直链',
                404: '资源不存在，请检查或更换直链', 410: '链接已失效，请更换直链',
            }.get(exc.code, '服务器拒绝请求')
            raise Failure(f'HTTP {exc.code}，{hint}', 'http')
        hint = exc.headers.get('Retry-After', '')
        if re.fullmatch(r'[0-9]{1,18}', hint):
            delay = max(delay, int(hint))
        elif hint:
            try:
                delay = max(delay, parsedate_to_datetime(hint).timestamp() - time.time())
            except (ValueError, OverflowError, OSError):
                pass
        if attempt >= RETRIES or delay > 60:
            # A long Retry-After releases this worker. The outer queue must
            # still honour the server deadline before allocating a new slot.
            raise Failure(f'HTTP {exc.code}，服务器暂时不可用，请稍后继续', 'http', True, delay)
    else:
        cause = exc.reason if isinstance(exc, URLError) else exc
        if isinstance(cause, ssl.SSLCertVerificationError):
            raise Failure('服务器证书验证失败，请检查链接与系统时间', 'network')
        if attempt >= RETRIES:
            raise Failure(network_hint(exc) + '，网络恢复后可继续任务', 'network', True)
    return delay


def network_hint(exc):
    if isinstance(exc, HTTPError):
        return f'HTTP {exc.code}，服务器暂时不可用'
    cause = exc.reason if isinstance(exc, URLError) else exc
    if isinstance(cause, socket.gaierror):
        return '域名解析失败'
    if isinstance(cause, TimeoutError):
        return '网络连接超时'
    if isinstance(cause, ConnectionRefusedError):
        return '服务器拒绝连接'
    if isinstance(cause, http.client.IncompleteRead):
        return '服务器提前中断传输'
    return '网络连接中断'


class RateLimit:
    """One token bucket per task. Reserve bytes before any connection reads them."""
    def __init__(self, rate, path):
        self.lock = threading.Lock()
        self.rate, self.path = rate, path
        self.balance = self.next_check = 0
        self.updated = time.monotonic()
        self.refresh(self.updated)

    def refresh(self, now):
        self.next_check = now + .25
        try:
            fd = os.open(self.path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
            with os.fdopen(fd, 'rb') as cfg:
                if not stat.S_ISREG(os.fstat(fd).st_mode):
                    return
                value = cfg.read(32).strip()
            if re.fullmatch(rb'[0-9]{1,18}', value) and int(value) != self.rate:
                self.rate = int(value)
                self.updated, self.balance = now, 0
        except OSError:
            pass  # The command-line limit remains in effect until explicitly changed.

    def take(self, maximum, stop):
        while True:
            with self.lock:
                now = time.monotonic()
                if now >= self.next_check:
                    self.refresh(now)
                if not self.rate:
                    return maximum
                balance = self.balance + (now - self.updated) * self.rate
                self.balance = min(max(1, self.rate * .1), balance)
                self.updated = now
                amount = min(maximum, max(1, self.rate // 20))
                if self.balance >= amount:
                    self.balance -= amount
                    return amount
                delay = min(.1, (amount - self.balance) / self.rate)
            if stop is None:
                time.sleep(delay)
            elif stop.wait(delay):
                return 0


def read_body(response, expected, budget, stop=None):
    """Do not count a block as complete until its last byte has been checked."""
    remaining = expected
    while True:
        n = budget.take(min(READ, remaining or READ), stop)
        if not n:
            return
        data = response.read(n)
        if not data:
            if remaining:
                raise http.client.IncompleteRead(b'', remaining)
            return
        if remaining is not None:
            remaining -= len(data)
            if remaining < 0 or (remaining == 0 and response.read(1)):
                raise Failure('服务器返回的数据超出请求范围')
        yield data
        if remaining == 0:
            return


class Transfer:
    def __init__(self, args):
        self.url = normalize(args.url)
        self.output = args.output
        try:
            self.expected = expected_sha256(args.sha256)
        except ValueError as exc:
            raise Failure(str(exc), 'invalid') from exc
        self.verified = False
        self.cap = args.connections
        if args.state_dir.resolve() != Path(os.path.abspath(args.state_dir)):
            raise Failure('临时目录不能是符号链接', 'storage')
        self.budget = RateLimit(args.limit, args.state_dir / 'speed.limit')
        self.replace_url = args.replace_url
        self.resumed_bytes = 0
        self.warning = self.waiting = ''
        self.part = args.state_dir / 'transfer.part'
        self.ledger = args.state_dir / 'transfer.json'
        self.name = ''
        self.phase = ''
        self.done = self.size = self.speed = self.retries = self.peers = 0
        self.limit = 1
        self.last, self.last_bytes = time.monotonic(), 0
        self.opener = build_opener(Redirect(), HTTPSHandler(context=ssl.create_default_context()))

    def report(self, phase='', error=None):
        now = time.monotonic()
        if now - self.last >= .4:
            self.speed = int(max(0, self.done - self.last_bytes) / (now - self.last))
            self.last, self.last_bytes = now, self.done
        elif not phase:
            return
        if phase:
            self.phase = phase
        if self.phase in ('保存文件', '已完成', '校验已有分块', '核对 SHA-256', '下载失败', '等待重连'):
            self.speed = 0
        print('DOGHTTP ' + json.dumps(dict(
            done=self.done, size=self.size, speed=self.speed, peers=self.peers,
            retries=self.retries, limit=self.limit, phase=self.phase, name=self.name,
            speed_limit=self.budget.rate, resumed_bytes=self.resumed_bytes,
            warning='' if error else self.waiting or self.warning, error=str(error) if error else '',
            error_kind=error.kind if error else '', retryable=error.retryable if error else False,
            retry_after=error.retry_after if error else 0, verified=self.verified
        ), ensure_ascii=False), flush=True)

    def request(self, start=None, end=None, version=''):
        headers = {'Accept-Encoding': 'identity', 'User-Agent': 'Xiugou/1.5'}
        if start is not None:
            headers['Range'] = f'bytes={start}-{end}'
            if version:
                headers['If-Range'] = version
        return self.opener.open(Request(self.url, headers=headers), timeout=15)

    def prepare(self, response, size, completed=0):
        self.names = Names(response, self.url)
        self.name = self.names.choose(self.output)
        if os.path.lexists(self.name):
            raise Failure('同名文件已存在，请先移走已有文件', 'storage')
        self.size = size or 0
        self.done = self.last_bytes = completed
        self.last = time.monotonic()
        if shutil.disk_usage(self.part.parent).free < self.size - completed:
            raise Failure('临时目录剩余空间不足', 'storage')
        if self.part.stat().st_dev != Path.cwd().stat().st_dev and shutil.disk_usage('.').free < self.size:
            raise Failure('下载目录剩余空间不足', 'storage')

    def probe(self):
        for attempt in range(RETRIES + 1):
            try:
                response = self.request(0, 0)
                if response.status == 200:
                    break
                with response:
                    match = re.fullmatch(r'bytes 0-0/([1-9][0-9]{0,18})',
                                         response.headers.get('Content-Range', ''), re.I)
                    if (response.status == 206 and match and length(response) in (None, 1)
                            and len(response.read(2)) == 1):
                        return response, int(match[1])
                break
            except NETWORK_ERRORS as exc:
                if isinstance(exc, HTTPError) and exc.code in (400, 405, 416):
                    exc.close()
                    return self.single()
                self.backoff(exc, attempt)
        return self.single(response if response.status == 200 else None)

    def backoff(self, exc, attempt):
        delay = retry_delay(exc, attempt)
        self.retries += 1
        self.peers = 0
        self.waiting = network_hint(exc) + '，正在重试'
        self.report('等待重连')
        until = time.monotonic() + delay
        while (remaining := until - time.monotonic()) > 0:
            time.sleep(min(.4, remaining))
            self.report()
        self.waiting = ''

    def single(self, initial=None):
        """An unsegmented response cannot have a safe byte checkpoint."""
        self.limit = 1
        self.resumed_bytes = 0
        if self.part.stat().st_size:
            self.warning = '无法安全续传，已切换到单连接重新下载'
        for attempt in range(RETRIES + 1):
            try:
                with initial if attempt == 0 and initial else self.request() as response:
                    if response.status != 200:
                        raise Failure('服务器未返回完整文件')
                    size = length(response)
                    self.ledger.unlink(missing_ok=True)
                    os.ftruncate(self.fd, 0)
                    self.prepare(response, size)
                    self.peers = 1
                    self.report('单连接下载')
                    for data in read_body(response, size, self.budget):
                        self.write(self.done, data)
                        self.report()
                    self.size = self.done
                    return
            except NETWORK_ERRORS as exc:
                if isinstance(exc, OSError) and not isinstance(exc, URLError) and (exc.filename or exc.errno in (
                        errno.ENOSPC, errno.EDQUOT, errno.EIO, errno.EACCES, errno.EROFS)):
                    raise
                self.backoff(exc, attempt)

    def write(self, position, data):
        if os.pwrite(self.fd, data, position) != len(data):
            raise Failure('写入文件不完整，请检查磁盘空间', 'storage')
        self.done += len(data)

    def checkpoint(self):
        if not self.version:
            return
        # Data must reach disk before a new cursor can be committed.
        os.fdatasync(self.fd)
        tmp = self.ledger.with_suffix('.tmp')
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_NOFOLLOW | os.O_NONBLOCK, 0o600)
        with os.fdopen(fd, 'w') as f:
            info = os.fstat(fd)
            if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
                raise Failure('无法保存断点文件', 'storage')
            f.truncate(0)
            json.dump([self.identity, self.offsets, self.checksums, self.scope], f)
            f.flush()
            os.fsync(f.fileno())
        tmp.replace(self.ledger)

    def restore(self, size):
        if (not self.version or self.ledger.is_symlink() or not self.ledger.is_file()
                or self.ledger.stat().st_size > MIB or self.part.stat().st_size != size):
            return False
        try:
            # The previous ledger format had only the first three fields.
            identity, offsets, checksums, *extra = json.loads(self.ledger.read_text())
            if extra and extra != [self.scope]:
                return False
            if identity != self.identity and not (self.replace_url and self.scope and extra):
                return False
            if (not isinstance(offsets, list) or not isinstance(checksums, list)
                    or not len(offsets) == len(checksums) == len(self.ends)):
                return False
        except (TypeError, ValueError, OSError):
            return False
        # Salvage good ranges even if an individual prefix was damaged on disk.
        self.size = size
        self.report('校验已有分块')
        for i, (end, expected) in enumerate(zip(offsets, checksums)):
            start = position = self.offsets[i]
            if type(end) is not int or not start < end <= self.ends[i]:
                continue
            crc = 0
            while position < end:
                chunk = os.pread(self.fd, min(MIB, end - position), position)
                if not chunk:
                    break
                crc = zlib.crc32(chunk, crc)
                position += len(chunk)
                self.report()
            if position == end and crc == expected:
                self.offsets[i], self.checksums[i] = end, crc
                self.done += end - start
        return True

    def initialize(self, response, size):
        self.key, self.version = validator(response.headers)
        # A bounded number of blocks keeps the checkpoint small on large files.
        self.block = ((size - 1) // (512 * MIB) + 1) * MIB
        self.ends = [min(i + self.block, size) for i in range(0, size, self.block)]
        self.offsets = [i * self.block for i in range(len(self.ends))]
        self.checksums = [0] * len(self.ends)
        self.identity = hashlib.sha256(json.dumps(
            [self.url, size, self.block, self.key, self.version]).encode()).hexdigest()
        # Strong ETags are resource-local. A fresh credential must refer to
        # the same resource at both the original URL and redirect target.
        self.scope = ''
        if self.key == 'ETag' and self.version != '""':
            self.scope = hashlib.sha256(json.dumps([
                resource_url(self.url), resource_url(response.url),
                size, self.block, self.version]).encode()).hexdigest()
        if not self.restore(size):
            if self.part.stat().st_size:
                self.warning = '无法确认与原文件一致，已重新下载'
            self.ledger.unlink(missing_ok=True)
            os.ftruncate(self.fd, 0)
        self.resumed_bytes = self.done
        self.prepare(response, size, self.done)
        os.ftruncate(self.fd, size)

    def fetch(self, tasks, messages, stop):
        """Workers only read the network. The main thread owns all disk writes."""
        def send(index, event):
            while not stop.is_set():
                try:
                    messages.put((index, event), timeout=.2)
                    return
                except queue.Full:
                    pass

        while not stop.is_set():
            try:
                i, a, end, need_name = tasks.get(timeout=.3)
            except queue.Empty:
                continue
            try:
                with self.request(a, end-1, self.version) as r:
                    if (r.status != 206
                            or r.headers.get('Content-Range', '').lower() != f'bytes {a}-{end-1}/{self.size}'
                            or length(r) not in (None, end-a)
                            or (self.version and r.headers.get(self.key, self.version) != self.version)):
                        raise FullDownload()
                    if need_name:
                        send(i, Names(r))
                    for data in read_body(r, end-a, self.budget, stop):
                        if stop.is_set():
                            return
                        send(i, data)
                send(i, None)
            except Exception as exc:
                if isinstance(exc, HTTPError) and exc.code in (412, 416):
                    exc.close()
                    exc = FullDownload()
                send(i, exc)

    def connection_cap(self):
        # Avoid queuing many slow readers behind a small shared bandwidth budget.
        if not self.budget.rate:
            return self.cap
        return min(self.cap, max(1, self.budget.rate // (256 * 1024)))

    def parallel(self):
        tasks, messages, stop = queue.Queue(), queue.Queue(256), threading.Event()
        pending = deque(i for i, end in enumerate(self.ends) if self.offsets[i] < end)
        first = pending[0] if pending else None
        attempts = [0] * len(self.ends)
        self.limit = min(self.connection_cap(), len(pending) or 1, 8)
        self.report('断点续传' if self.done else '智能分段下载')
        delayed = []
        workers = 0
        saved = sampled = time.monotonic()
        cooldown = wait_until = peak = 0
        previous = 0
        baseline = self.done
        try:
            while pending or delayed or self.peers:
                now = time.monotonic()
                while delayed and delayed[0][0] <= now:
                    pending.appendleft(heapq.heappop(delayed)[1])
                while pending and self.peers < self.limit and now >= wait_until:
                    if workers <= self.peers:
                        threading.Thread(target=self.fetch, args=(tasks, messages, stop), daemon=True).start()
                        workers += 1
                    i = pending.popleft()
                    tasks.put((i, self.offsets[i], self.ends[i], i == first))
                    self.peers += 1
                if self.peers > peak:
                    peak = self.peers
                    self.report(self.phase)
                # Increase only while useful throughput grows. On errors shrink
                # once per window, and let the existing requests drain normally.
                if now - sampled >= .30:
                    rate = (self.done - baseline) / (now - sampled)
                    if now >= cooldown and pending and self.peers >= self.limit:
                        if rate > previous * 1.08:
                            self.limit = min(self.connection_cap(), self.limit * 2)
                        elif rate < previous * .80:
                            self.limit = max(1, self.limit * 3 // 4)
                    self.limit = min(self.limit, self.connection_cap())
                    if rate > 0:
                        previous = rate
                    sampled, baseline = now, self.done
                self.report()
                if now - saved >= 1:
                    self.checkpoint()
                    saved = now
                try:
                    i, event = messages.get(timeout=.1)
                except queue.Empty:
                    continue
                if isinstance(event, bytes):
                    self.write(self.offsets[i], event)
                    self.checksums[i] = zlib.crc32(event, self.checksums[i])
                    self.offsets[i] += len(event)
                    continue
                if isinstance(event, Names):
                    self.names.merge(event)
                    self.name = self.names.choose(self.output)
                    continue
                self.peers -= 1
                if event is None:
                    if not delayed and self.phase == '分块重试':
                        self.waiting = ''
                        self.report('智能分段下载')
                    continue
                if not isinstance(event, NETWORK_ERRORS):
                    raise event
                delay = retry_delay(event, attempts[i])
                if isinstance(event, HTTPError) and (event.code == 429 or event.headers.get('Retry-After')):
                    wait_until = max(wait_until, now + delay)
                if not self.version:
                    self.done -= self.offsets[i] - i * self.block
                    self.offsets[i] = i * self.block
                    self.checksums[i] = 0
                attempts[i] += 1
                self.retries += 1
                if now >= cooldown:
                    self.limit = max(1, self.limit // 2)
                    cooldown = now + 1
                    previous = 0
                heapq.heappush(delayed, (now + delay, i))
                self.waiting = network_hint(event) + '，正在重试分块'
                self.report('分块重试')
            if self.offsets != self.ends or self.done != self.size:
                raise Failure('分块校验失败')
        finally:
            stop.set()
            self.checkpoint()

    def reject_payload(self, reason):
        # An invalid, fully downloaded file must not be reused on a retry.
        self.ledger.unlink(missing_ok=True)
        os.ftruncate(self.fd, 0)
        self.done = self.resumed_bytes = 0
        raise Failure(reason)

    def publish(self):
        if self.done != self.size or self.part.stat().st_size != self.size:
            raise Failure('下载长度不符')
        os.fdatasync(self.fd)
        if self.expected:
            self.report('核对 SHA-256')
            digest = hashlib.sha256()
            offset = 0
            while offset < self.size:
                block = os.pread(self.fd, min(MIB, self.size-offset), offset)
                if not block:
                    raise Failure('校验时文件长度发生变化', 'storage')
                digest.update(block)
                offset += len(block)
            if digest.hexdigest() != self.expected:
                self.reject_payload('SHA-256 不一致，未保存文件。请核对来源、版本和校验值')
            self.verified = True
            self.report('保存文件')
        suffix = Path(self.name).suffix.lower()
        if suffix not in BUNDLES and (self.names.apk or self.output or suffix in GENERIC
                                      or suffix == '.zip' or suffix[1:].isdigit()):
            if is_apk(self.part):
                self.name = apk_name(self.name)
            elif self.names.apk:
                self.reject_payload('未识别到有效 APK，可能是登录页面或损坏的安装包，请检查下载链接')
        try:
            os.link(self.part, self.name)
        except OSError as exc:
            if exc.errno not in (errno.EXDEV, errno.EPERM, errno.EOPNOTSUPP):
                raise
            # Cross-device fallback. Exclusive creation protects an existing file.
            with open(self.name, 'xb') as out:
                try:
                    with self.part.open('rb') as src:
                        shutil.copyfileobj(src, out, MIB)
                    out.flush()
                    os.fsync(out.fileno())
                except BaseException:
                    Path(self.name).unlink(missing_ok=True)
                    raise
        self.part.unlink()
        self.ledger.unlink(missing_ok=True)

    def run(self):
        self.report('检测分段支持')
        self.part.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.fd = os.open(self.part, os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
        try:
            fcntl.flock(self.fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            info = os.fstat(self.fd)
            if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
                raise Failure('临时文件已被使用', 'storage')
            ranged = self.probe()
            if ranged:
                self.initialize(*ranged)
                try:
                    self.parallel()
                except FullDownload:
                    self.single()
            self.peers = self.speed = 0
            self.report('保存文件')
            self.publish()
            self.report('已完成')
        finally:
            os.close(self.fd)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--connections', type=int, required=True)
    parser.add_argument('--state-dir', type=Path, required=True)
    parser.add_argument('--output')
    parser.add_argument('--sha256', default='', help='optional expected SHA-256 before publication')
    parser.add_argument('--limit', type=int, default=0, help='shared rate limit (bytes per second)')
    parser.add_argument('--replace-url', action='store_true')
    parser.add_argument('url')
    args = parser.parse_args()
    if not 1 <= args.connections <= 128:
        parser.error('并发上限必须在 1 到 128 之间')
    if not 0 <= args.limit < 10**18:
        parser.error('限速值无效')
    os.umask(0o077)
    # Pause uses SIGINT even when the parent was started as a background job.
    signal.signal(signal.SIGINT, signal.default_int_handler)
    signal.signal(signal.SIGTERM, signal.default_int_handler)
    job = None
    try:
        job = Transfer(args)
        job.run()
        return 0
    except KeyboardInterrupt:
        return 130
    except Failure as exc:
        error = exc
    except FileExistsError:
        error = Failure('同名文件已存在，请先移走已有文件', 'storage')
    except OSError as exc:
        error = Failure('磁盘空间不足' if exc.errno in (errno.ENOSPC, errno.EDQUOT)
                        else '文件读写异常，请检查下载目录和权限', 'storage')
    except (ValueError, OverflowError, http.client.HTTPException, RuntimeError):
        error = Failure('请检查链接或服务器响应', 'invalid')
    if job:
        job.speed = job.peers = 0
        job.report('下载失败', error)
    else:
        print('DOGHTTP ' + json.dumps(dict(error=str(error), error_kind=error.kind,
                                            retryable=error.retryable, retry_after=error.retry_after)), flush=True)
    return 1


if __name__ == '__main__':
    sys.exit(main())
