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
import ssl
import sys
import threading
import time
import zlib
from urllib.error import HTTPError
from urllib.parse import quote, unquote, urlsplit, urlunsplit
from urllib.request import HTTPRedirectHandler, HTTPSHandler, Request, build_opener

MIB = 1024 * 1024
READ = 64 * 1024
RETRIES = 5
NETWORK_ERRORS = (OSError, http.client.HTTPException)


class Failure(Exception):
    """Only these messages may be shown to the user."""


class FullDownload(Exception):
    """The server no longer honours the requested byte ranges."""


class Redirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        dest = urlsplit(newurl)
        if dest.scheme not in ('http', 'https') or dest.username is not None:
            raise Failure('不支持该跳转地址')
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def normalize(url):
    p = urlsplit(url)
    if p.scheme not in ('http', 'https') or not p.hostname or p.username is not None:
        raise Failure('请检查直链地址')
    host = p.hostname.encode('idna').decode('ascii')
    if ':' in host:
        host = '[' + host + ']'
    if p.port is not None:
        host += ':' + str(p.port)
    safe = "/%:@!$&'()*+,;=-._~"
    return urlunsplit((p.scheme, host, quote(p.path, safe), quote(p.query, safe + '?'), ''))


def filename(response, output):
    if output:
        if Path(output).name != output or output.startswith('.') or '\\' in output:
            raise Failure('无效的输出文件名')
        return output
    name = response.headers.get_filename() or unquote(urlsplit(response.url).path.split('/')[-1])
    name = re.split(r'[/\\]', name)[-1]
    name = re.sub(r'[\x00-\x1f\x7f]', '_', name).strip(' .')
    return name.encode('utf-8', 'replace')[:220].decode('utf-8', 'ignore') or 'download'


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
    if isinstance(exc, HTTPError):
        exc.close()
        if exc.code not in (408, 425, 429, 500, 502, 503, 504):
            raise Failure(f'服务器返回 HTTP {exc.code}')
        hint = exc.headers.get('Retry-After', '')
        if hint.isdigit():
            delay = max(delay, int(hint))
        elif hint:
            try:
                delay = max(delay, parsedate_to_datetime(hint).timestamp() - time.time())
            except (ValueError, OverflowError, OSError):
                pass
    if attempt >= RETRIES or delay > 60:
        raise Failure('网络或服务器暂时不可用，稍后重试可继续已保存的分块')
    return delay


def read_body(response, expected):
    """Do not count a block as complete until its last byte has been checked."""
    remaining = expected
    while True:
        data = response.read(READ)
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
        self.cap = args.connections
        self.part = args.state_dir / 'transfer.part'
        self.ledger = args.state_dir / 'transfer.json'
        self.name = ''
        self.phase = ''
        self.done = self.size = self.speed = self.retries = self.peers = 0
        self.limit = 1
        self.last, self.last_bytes = time.monotonic(), 0
        self.opener = build_opener(Redirect(), HTTPSHandler(context=ssl.create_default_context()))

    def report(self, phase='', error=''):
        now = time.monotonic()
        if now - self.last >= .4:
            self.speed = int(max(0, self.done - self.last_bytes) / (now - self.last))
            self.last, self.last_bytes = now, self.done
        elif not phase:
            return
        if phase:
            self.phase = phase
        if self.phase in ('保存文件', '已完成', '校验已有分块', '下载失败', '等待重连'):
            self.speed = 0
        print('DOGHTTP ' + json.dumps(dict(
            done=self.done, size=self.size, speed=self.speed, peers=self.peers,
            retries=self.retries, limit=self.limit, phase=self.phase, name=self.name,
            error=error), ensure_ascii=False), flush=True)

    def request(self, start=None, end=None, version=''):
        headers = {'Accept-Encoding': 'identity', 'User-Agent': 'Xiugou/1.3'}
        if start is not None:
            headers['Range'] = f'bytes={start}-{end}'
            if version:
                headers['If-Range'] = version
        return self.opener.open(Request(self.url, headers=headers), timeout=15)

    def prepare(self, response, size, completed=0):
        self.name = filename(response, self.output)
        if os.path.lexists(self.name):
            raise Failure('同名文件已存在，请先移走已有文件')
        self.size = size or 0
        self.done = self.last_bytes = completed
        self.last = time.monotonic()
        if shutil.disk_usage(self.part.parent).free < self.size - completed:
            raise Failure('临时目录剩余空间不足')
        if self.part.stat().st_dev != Path.cwd().stat().st_dev and shutil.disk_usage('.').free < self.size:
            raise Failure('下载目录剩余空间不足')

    def probe(self):
        for attempt in range(RETRIES + 1):
            try:
                response = self.request(0, 0)
                if response.status == 200:
                    return self.single(response)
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
                    break
                self.backoff(exc, attempt)
        return self.single()

    def backoff(self, exc, attempt):
        delay = retry_delay(exc, attempt)
        self.retries += 1
        self.peers = 0
        self.report('等待重连')
        until = time.monotonic() + delay
        while (remaining := until - time.monotonic()) > 0:
            time.sleep(min(.4, remaining))
            self.report()

    def single(self, initial=None):
        """An unsegmented response cannot have a safe byte checkpoint."""
        self.limit = 1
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
                    for data in read_body(response, size):
                        self.write(self.done, data)
                        self.report()
                    self.size = self.done
                    return
            except NETWORK_ERRORS as exc:
                if isinstance(exc, OSError) and exc.errno in (errno.ENOSPC, errno.EDQUOT, errno.EIO):
                    raise
                self.backoff(exc, attempt)

    def write(self, position, data):
        if os.pwrite(self.fd, data, position) != len(data):
            raise Failure('写入文件不完整，请检查磁盘空间')
        self.done += len(data)

    def checkpoint(self):
        if not self.version:
            return
        # Data must reach disk before a new cursor can be committed.
        os.fdatasync(self.fd)
        tmp = self.ledger.with_suffix('.tmp')
        with tmp.open('w') as f:
            json.dump([self.identity, self.offsets, self.checksums], f)
            f.flush()
            os.fsync(f.fileno())
        tmp.replace(self.ledger)

    def restore(self, size):
        if not self.version or not self.ledger.is_file() or self.part.stat().st_size != size:
            return False
        try:
            identity, offsets, checksums = json.loads(self.ledger.read_text())
            if (identity != self.identity or not isinstance(offsets, list) or not isinstance(checksums, list)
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
        if not self.restore(size):
            self.ledger.unlink(missing_ok=True)
            os.ftruncate(self.fd, 0)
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
                i, a, end = tasks.get(timeout=.3)
            except queue.Empty:
                continue
            try:
                with self.request(a, end-1, self.version) as r:
                    if (r.status != 206
                            or r.headers.get('Content-Range', '').lower() != f'bytes {a}-{end-1}/{self.size}'
                            or length(r) not in (None, end-a)
                            or (self.version and r.headers.get(self.key, self.version) != self.version)):
                        raise FullDownload()
                    for data in read_body(r, end-a):
                        if stop.is_set():
                            return
                        send(i, data)
                send(i, None)
            except Exception as exc:
                if isinstance(exc, HTTPError) and exc.code in (412, 416):
                    exc.close()
                    exc = FullDownload()
                send(i, exc)

    def parallel(self):
        tasks, messages, stop = queue.Queue(), queue.Queue(256), threading.Event()
        pending = deque(i for i, end in enumerate(self.ends) if self.offsets[i] < end)
        attempts = [0] * len(self.ends)
        self.limit = min(self.cap, len(pending) or 1, 8)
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
                    tasks.put((i, self.offsets[i], self.ends[i]))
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
                            self.limit = min(self.cap, self.limit * 2)
                        elif rate < previous * .80:
                            self.limit = max(1, self.limit * 3 // 4)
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
                self.peers -= 1
                if event is None:
                    if not delayed and self.phase == '分块重试':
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
                self.report('分块重试')
            if self.offsets != self.ends or self.done != self.size:
                raise Failure('分块校验失败')
        finally:
            stop.set()
            self.checkpoint()

    def publish(self):
        if self.done != self.size or self.part.stat().st_size != self.size:
            raise Failure('下载长度不符')
        os.fdatasync(self.fd)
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
            if os.fstat(self.fd).st_nlink != 1:
                raise Failure('临时文件已被使用')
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
    parser.add_argument('url')
    args = parser.parse_args()
    if not 1 <= args.connections <= 128:
        parser.error('并发上限必须在 1 到 128 之间')
    os.umask(0o077)
    signal.signal(signal.SIGTERM, signal.default_int_handler)
    job = None
    try:
        job = Transfer(args)
        job.run()
        return 0
    except KeyboardInterrupt:
        return 130
    except Failure as exc:
        error = str(exc)
    except FileExistsError:
        error = '同名文件已存在，请先移走已有文件'
    except OSError as exc:
        error = '磁盘空间不足' if exc.errno in (errno.ENOSPC, errno.EDQUOT) else '网络或文件读写异常，请稍后重试'
    except (ValueError, OverflowError, http.client.HTTPException, RuntimeError):
        error = '请检查链接或服务器响应'
    if job:
        job.speed = job.peers = 0
        job.report('下载失败', error)
    else:
        print('DOGHTTP ' + json.dumps({'error': error}))
    return 1


if __name__ == '__main__':
    sys.exit(main())
