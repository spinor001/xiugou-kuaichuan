import base64
import json
import os
import re
import secrets
import shutil
import signal
import subprocess
import sys
import threading
import time
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, unquote, urlsplit

from aria2c import ARIA2C

ROOT = Path(__file__).resolve().parent
# The packaged systemd service enables safe-path mode. Import from the
# installed code directory explicitly, never from a download directory.
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))
from x_download import POST, direct

DATA = Path(os.getenv("DOG_DATA", ROOT / ".data")).resolve()
DEST = Path(os.getenv("DOG_DOWNLOADS", Path.home() / "Downloads" / "修狗快传")).resolve()
TOKEN = secrets.token_hex(24)
lock = threading.RLock()
jobs = {}
running = {}
closing = False


def load():
    DATA.mkdir(mode=0o700, parents=True, exist_ok=True)
    DEST.mkdir(parents=True, exist_ok=True)
    if (DATA / "jobs.json").exists():
        for j in json.loads((DATA / "jobs.json").read_text()):
            if j["state"] in ("active", "stopping", "queued"):
                j.update(state="paused", speed=0, peers=0)
            jobs[j["id"]] = j


def save():
    tmp = DATA / "jobs.tmp"
    tmp.write_text(json.dumps(list(jobs.values()), ensure_ascii=False))
    tmp.replace(DATA / "jobs.json")


def make_job(url, mode, count):
    if len(url) > 16384 or any(ord(c) < 32 for c in url):
        raise ValueError("链接过长或含控制字符")
    if url.lower().startswith("thunder://"):
        raw = base64.b64decode(url[10:] + "===")
        if not (raw.startswith(b"AA") and raw.endswith(b"ZZ")):
            raise ValueError("迅雷链接格式错误")
        url = raw[2:-2].decode()
        if any(ord(c) < 32 for c in url):
            raise ValueError("链接含控制字符")
    p = urlsplit(url)
    name = unquote(p.path.rstrip("/").split("/")[-1])
    if p.scheme == "magnet" and "xt" in parse_qs(p.query):
        kind = "BT"
        name = parse_qs(p.query).get("dn", ["磁力任务"])[0]
    elif p.scheme in ("http", "https", "ftp", "sftp") and p.hostname:
        kind = p.scheme.upper()
        if p.username is not None:
            raise ValueError("请勿在链接中包含账号密码")
        if p.scheme in ("http", "https"):
            if mode != "file" and re.fullmatch(r"(?:(?:www|mobile|m)\.)?(?:x|twitter)\.com", p.hostname) and re.search(r"/status(?:es)?/", p.path.lower()):
                post = POST.fullmatch(url)
                if not post:
                    raise ValueError("请检查 X 帖子地址和媒体序号")
                kind = "X"
                name = "X 媒体 " + post["id"] + (" · 第 " + post["index"] + " 项" if post["index"] else "")
            elif mode != "file" and (cdn := direct(url)):
                kind, name = "X", cdn.name
            elif mode == "video" or (mode == "auto" and name.lower().endswith((".m3u8", ".mpd"))):
                kind = "视频"
            elif name.lower().endswith(".torrent"):
                kind = "BT"
            elif name.lower().endswith((".metalink", ".meta4")):
                kind = "Metalink"
    else:
        raise ValueError("不支持的链接，请检查协议和地址")
    return dict(id=secrets.token_hex(6), url=url, name=name or p.hostname, kind=kind,
                state="queued", count=count, size=0, done=0, speed=0, peers=0, error="")


def command(j, folder):
    if j["kind"] == "视频":
        if not shutil.which("ffmpeg"):
            import imageio_ffmpeg
            ff = DATA / "ffmpeg"
            if not ff.exists():
                ff.symlink_to(imageio_ffmpeg.get_ffmpeg_exe())
        else:
            ff = shutil.which("ffmpeg")
        return [sys.executable, "-m", "yt_dlp", "--ignore-config", "--no-playlist",
                "--ffmpeg-location", str(ff), "--newline", "--no-colors", "--progress",
                "--abort-on-unavailable-fragments", "-N", str(j["count"]),
                "--progress-template", "download:DOG %(progress.downloaded_bytes)s %(progress.total_bytes)s %(progress.total_bytes_estimate)s %(progress.speed)s",
                "-o", "%(title).140B [%(id)s].%(ext)s", "--", j["url"]]
    args = [str(ARIA2C), "--no-conf", "--continue=true", "--auto-file-renaming=false",
            "--file-allocation=none", "--max-tries=5", "--retry-wait=2",
            "--connect-timeout=10", "--timeout=30", "--lowest-speed-limit=0",
            "--min-split-size=1M", "-x", str(j["count"]), "-s", str(j["count"]),
            "--enable-color=false", "--human-readable=false", "--truncate-console-readout=false",
            "--seed-time=0", "--auto-save-interval=2", "--summary-interval=1",
            "--follow-torrent=" + str(j["kind"] == "BT").lower(),
            "--follow-metalink=" + str(j["kind"] == "Metalink").lower(),
            "--dht-file-path=" + str(folder / ".dht")]
    if Path("/etc/ssl/certs/ca-certificates.crt").exists():
        args.append("--ca-certificate=/etc/ssl/certs/ca-certificates.crt")
    if j["kind"] == "X":
        return [sys.executable, str(ROOT / "x_download.py"), j["url"], *(["--gif"] if j.get("gif") else []), *args]
    return args + ["--", j["url"]]


def progress(j, line):
    if line.strip() == "TRANSFER" or line.startswith("TRANSFER "):
        j["transfer"] = time.monotonic()
        j["resolution"] = " × ".join(line.split()[1:])
    if line.strip() == "GIF_COPY":
        j.update(converting=True, speed=0, peers=0)
    if line.strip() == "GIF_SKIPPED":
        j["warning"] = "已保留 MP4，动图超过 30 秒或 GIF 转换失败"
    media = re.fullmatch(r"MEDIA ([0-9]+) ([0-9]+) (图片|视频|动图) ([0-9]+) ([0-9]+)", line.strip())
    if media:
        index, count, kind, width, height = media.groups()
        resolution = f" · {width} × {height}" if width != "0" and height != "0" else ""
        j.update(converting=False, done=0, size=0, speed=0, peers=0, resolution=f"{index}/{count} · {kind}{resolution}")
    m = re.search(r"(\d+)B/(\d+)B.*?CN:(\d+).*?DL:(\d+)B", line)
    if m:
        j["done"], j["size"], j["peers"], j["speed"] = map(int, m.groups())
    elif line.startswith("DOG "):
        values = line.split()[1:]
        if len(values) == 4:
            done, total, estimate, speed = [int(float(x)) if re.fullmatch(r"[\d.]+", x) else 0 for x in values]
            j.update(done=done, size=total or estimate, speed=speed)


def monitor(j, proc, folder):
    error = ""
    with proc.stdout:
        for line in proc.stdout:
            if "errorCode=" in line or "ERROR:" in line or "Exception:" in line:
                error = line.strip()[-300:]
            with lock:
                progress(j, line)
                j["peak"] = max(j["peak"], j["speed"])
    rc = proc.wait()
    with lock:
        now = time.monotonic()
        j.update(elapsed=now-j["started"], seconds=now-j["transfer"])
        running.pop(j["id"])
        j.update(converting=False, speed=0, peers=0)
        if j["state"] == "stopping" and rc != 0:
            j.update(state="paused")
        elif rc == 0:
            files = [f for f in folder.rglob("*") if f.is_file() and f.name != ".dht"]
            size = sum(f.stat().st_size for f in files if f.exists())
            j.update(state="finished", done=size, size=size)
            if len(files) == 1:
                j["name"] = files[0].name
        else:
            j.update(state="failed", error=error or f"下载引擎退出，错误码 {rc}")
        schedule()


def schedule():
    for j in jobs.values():
        if closing or len(running) >= 3:
            break
        if j["state"] != "queued":
            continue
        folder = DEST / j["id"]
        try:
            folder.mkdir(exist_ok=True)
            j["started"] = j["transfer"] = time.monotonic()
            proc = subprocess.Popen(command(j, folder), cwd=folder, stdout=subprocess.PIPE,
                                    stderr=subprocess.STDOUT, text=True, errors="replace",
                                    start_new_session=True)
        except (OSError, RuntimeError, ImportError) as exc:
            j.update(state="failed", error=str(exc))
            continue
        running[j["id"]] = proc
        j.update(state="active", warning="", converting=False, peak=0, resumed=bool(j.get("elapsed") or j["done"]))
        threading.Thread(target=monitor, args=(j, proc, folder), daemon=True).start()
    save()


def pause(j):
    if j["state"] == "queued":
        j.update(state="paused")
    elif j["state"] == "active":
        j.update(state="stopping")
        try:
            os.killpg(running[j["id"]].pid, signal.SIGINT)
        except ProcessLookupError:
            pass


def action(body):
    op = body["op"]
    if op == "list":
        return dict(jobs=[{k:v for k,v in j.items() if k != "url"} for j in jobs.values()], path=str(DEST))
    if op == "add":
        urls = list(dict.fromkeys(x.strip() for x in body["urls"].splitlines() if x.strip()))
        if not 1 <= len(urls) <= 100 or body["count"] not in (1, 4, 8, 16):
            raise ValueError("一次可添加 1 至 100 条链接，请检查连接数")
        batch = [make_job(url, body["mode"], body["count"]) for url in urls]
        for j in batch:
            if j["kind"] == "X":
                j["gif"] = body.get("gif", True) is True
            jobs[j["id"]] = j
    elif op == "open":
        folder = DEST / jobs[body["id"]]["id"] if body.get("id") else DEST
        if not folder.is_dir():
            raise ValueError("目录尚未创建或已移动")
        subprocess.Popen(["xdg-open", str(folder)])
    else:
        targets = [jobs[body["id"]]] if body.get("id") else list(jobs.values())
        for j in targets:
            if op == "pause":
                pause(j)
            elif op == "resume" and j["state"] in ("paused", "failed"):
                j.update(state="queued", error="")
            elif op == "remove" and body.get("id") and j["id"] not in running:
                del jobs[j["id"]]
    schedule()
    return {"ids": [j["id"] for j in batch]} if op == "add" else {}


class Handler(BaseHTTPRequestHandler):
    def reply(self, data, code=200, mime="application/json"):
        raw = (data if isinstance(data, str) else json.dumps(data)).encode()
        self.send_response(code)
        self.send_header("Content-Type", mime + "; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Frame-Options", "DENY")
        self.send_header("Content-Security-Policy", "default-src 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; frame-ancestors 'none'")
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self):
        if self.headers.get("Host") != self.server.host or self.path != "/":
            return self.send_error(404)
        self.reply((ROOT / "index.html").read_text().replace("__TOKEN__", TOKEN), mime="text/html")

    def do_POST(self):
        if self.headers.get("Host") != self.server.host or self.headers.get("X-Token") != TOKEN or self.path != "/api":
            return self.send_error(403)
        try:
            n = int(self.headers["Content-Length"])
            if not 0 < n <= 2_000_000:
                raise ValueError("请求过大")
            body = json.loads(self.rfile.read(n))
            with lock:
                result = json.dumps(action(body))
        except (KeyError, ValueError, TypeError, AttributeError, OSError) as exc:
            return self.reply(dict(error=str(exc)), 400)
        self.reply(result)

    def log_message(self, *args):
        pass


if __name__ == "__main__":
    os.umask(0o077)
    server = ThreadingHTTPServer(("127.0.0.1", int(os.getenv("DOG_PORT", 17668))), Handler)
    server.host = "127.0.0.1:" + str(server.server_port)
    load()
    url = "http://" + server.host + "/"
    print(url, flush=True)
    if "--no-browser" not in sys.argv:
        webbrowser.open(url)
    signal.signal(signal.SIGTERM, signal.default_int_handler)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        with lock:
            closing = True
            for job in jobs.values():
                pause(job)
            save()
            procs = list(running.values())
        for process in procs:
            try:
                process.wait(timeout=8)
            except subprocess.TimeoutExpired:
                os.killpg(process.pid, signal.SIGKILL)
        server.server_close()
