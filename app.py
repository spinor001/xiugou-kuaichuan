import base64
import importlib.util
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
from bt_bootstrap import ROUTERS, TRACKERS
from bt_catalog import inspect_torrent, magnet_file, MAX_TORRENT
from bt_proxy import ProxyStream
import media_player
import download_library as library
import http_transfer
from x_download import POST, direct

METADATA_SECONDS = 180
CONCURRENCY = (1, 4, 8, 16, 32, 64, 128)
DATA = Path(os.getenv("DOG_DATA", ROOT / ".data")).resolve()
DEST = Path(os.getenv("DOG_DOWNLOADS", Path.home() / "Downloads" / "修狗快传")).resolve()
TOKEN = secrets.token_hex(24)
lock = threading.RLock()
jobs = {}
running = {}
closing = False
player = media_player.Player()


def bt_python():
    if os.getenv("XG_BT_PYTHON"):
        return os.environ["XG_BT_PYTHON"]
    if importlib.util.find_spec("libtorrent") is not None:
        return sys.executable
    private = ROOT / ".deps/bt-python/bin/python"
    return str(private) if private.is_file() else None


def load():
    DATA.mkdir(mode=0o700, parents=True, exist_ok=True)
    DEST.mkdir(parents=True, exist_ok=True)
    player.configure(DATA / "playback.json")
    if (DATA / "jobs.json").exists():
        for j in json.loads((DATA / "jobs.json").read_text()):
            if j["state"] in ("active", "stopping", "queued", "waiting", "verifying"):
                j.update(state="paused", speed=0, peers=0)
            if j["state"] == "finished" and "playable" not in j:
                # Migrate legacy single-file jobs without walking the entire library.
                if (Path(j.get("root", DEST)) / j["id"] / Path(j["name"]).name).is_file() and j.get("files", 0) <= 1:
                    j["playable"] = Path(j["name"]).suffix.lower() in media_player.MEDIA
            jobs[j["id"]] = j


def save():
    tmp = DATA / "jobs.tmp"
    tmp.write_text(json.dumps(list(jobs.values()), ensure_ascii=False))
    tmp.replace(DATA / "jobs.json")


def trackerless(url):
    parsed = urlsplit(url)
    params = parse_qs(parsed.query, keep_blank_values=True)
    return (parsed.scheme == "magnet" and not parsed.fragment and "xt" in params
            and set(params) <= {"xt", "dn", "xl"})


def new_job(url, name, kind, count):
    if type(count) is not int or count not in CONCURRENCY:
        raise ValueError("并发上限请选 1、4、8、16、32、64 或 128")
    return dict(id=secrets.token_hex(6), url=url, name=name, kind=kind, added=int(time.time()),
                state="queued", count=count, size=0, done=0, speed=0, peers=0, error="")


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
        params = parse_qs(p.query)
        hashes = [xt[9:] for xt in params["xt"] if re.fullmatch(
            r"urn:btih:(?:[0-9a-f]{40}|[a-z2-7]{32})", xt, re.I)]
        if not hashes:
            raise ValueError("请检查磁力链接，桌面版需要 40 位十六进制或 32 位 Base32 的 BTIH")
        kind = "BT"
        name = params.get("dn", ["磁力任务 · " + hashes[0][:10]])[0]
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
    return new_job(url, name or p.hostname, kind, count)


def torrent_path(j, folder):
    if j["url"].lower().startswith("magnet:"):
        return magnet_file(folder, j["url"])
    return DATA / (j["id"] + ".torrent")


def catalog_path(j):
    return DATA / (j["id"] + ".files.json")


def folder_of(j):
    return library.job_dir(j, DEST)


def speed_limit(body):
    limit = body.get("speed_limit", 0)
    if type(limit) is not int or not 0 <= limit <= 1024**3:
        raise ValueError("限速须在 0 到 1 GiB/s 之间，0 表示不限速")
    return limit


def configure_batch(batch, body):
    root = library.selected_place(DATA, body["place"]) if body.get("place") else DEST
    limit = speed_limit(body)
    filename = body.get("filename", "")
    expected = http_transfer.expected_sha256(body.get("sha256", ""))
    if expected:
        if len(batch) != 1 or batch[0]["kind"] not in ("HTTP", "HTTPS"):
            raise ValueError("保存前校验仅用于单条 HTTP(S) 直链")
        batch[0]["sha256"] = expected
    if filename:
        if len(batch) != 1 or batch[0]["kind"] not in ("HTTP", "HTTPS"):
            raise ValueError("自定义文件名仅用于单条 HTTP(S) 直链")
        batch[0]["output"] = batch[0]["name"] = library.basename(filename)
    for j in batch:
        if root != DEST:
            j["root"] = str(root)
        j.update(speed_limit=limit, auto_retry=body.get("auto_retry", True) is True)


def set_live_settings(j):
    """The worker rereads this atomically replaced file. No URLs or passwords."""
    if j.get("stream") and j["kind"] == "BT":
        path = catalog_path(j).with_suffix(".settings.json")
        data = json.dumps(dict(priority=j.get("priority", 0), limit=j.get("speed_limit", 0)))
    elif j["kind"] in ("HTTP", "HTTPS") and not j.get("legacy"):
        parts = folder_of(j) / ".xg-parts"
        if parts.is_symlink():
            raise ValueError("临时目录不可用")
        parts.mkdir(mode=0o700, exist_ok=True)
        path, data = parts / "speed.limit", str(j.get("speed_limit", 0))
    else:
        return
    tmp = path.with_name(path.name + "-" + secrets.token_hex(6))
    try:
        with tmp.open("x") as f:
            f.write(data)
        tmp.replace(path)
    finally:
        tmp.unlink(missing_ok=True)


def command(j, folder):
    rate = j.get("speed_limit", 0)
    if j["kind"] in ("HTTP", "HTTPS") and not j.get("legacy"):
        return [sys.executable, str(ROOT / "http_transfer.py"), "--connections", str(j["count"]),
                *(["--limit", str(rate)] if rate else []),
                *(["--sha256", j["sha256"]] if j.get("sha256") else []),
                *(["--output", j["output"]] if j.get("output") else []),
                *(["--replace-url"] if j.get("replace_url") else []),
                "--state-dir", str(folder / ".xg-parts"), "--", j["url"]]
    # The packaged aria2 accepts at most 16 connections to one HTTP/FTP server.
    classic = str(min(16, j["count"]))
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
                "--abort-on-unavailable-fragments", "-N", "1" if rate else classic,
                *(["--limit-rate", str(rate)] if rate else []),
                "--progress-template", "download:DOG %(progress.downloaded_bytes)s %(progress.total_bytes)s %(progress.total_bytes_estimate)s %(progress.speed)s",
                "-o", "%(title).140B [%(id)s].%(ext)s", "--", j["url"]]
    args = [str(ARIA2C), "--no-conf", "--continue=true", "--auto-file-renaming=false",
            "--file-allocation=none", "--max-tries=5", "--retry-wait=2",
            "--connect-timeout=10", "--timeout=30", "--lowest-speed-limit=0",
            "--min-split-size=1M", "-x", classic, "-s", classic,
            "--enable-color=false", "--human-readable=false", "--truncate-console-readout=false",
            "--seed-time=0", "--auto-save-interval=2", "--summary-interval=1",
            "--follow-torrent=" + str(j["kind"] == "BT").lower(),
            "--follow-metalink=" + str(j["kind"] == "Metalink").lower(),
            "--dht-file-path=" + str(DATA / ("dht-%d.dat" % j.get("slot", 0))),
            *(["--max-download-limit=" + str(rate)] if rate and j["kind"] != "X" else [])]
    if Path("/etc/ssl/certs/ca-certificates.crt").exists():
        args.append("--ca-certificate=/etc/ssl/certs/ca-certificates.crt")
    if j["kind"] == "BT":
        if j.get("stream") and not j.get("catalog"):
            python = bt_python()
            if not python:
                raise ValueError("未安装 libtorrent，请安装边下边播依赖，或取消勾选边下边播后新建任务")
            options = [python, str(ROOT / "bt_stream.py"), "--torrent", str(torrent_path(j, folder)),
                       "--catalog", str(catalog_path(j))]
            if j.get("selected"):
                options += ["--select", ",".join(map(str, j["selected"]))]
            if j.get("magnet"):
                options += ["--magnet", j["url"]]
                if j.get("extra") and trackerless(j["url"]):
                    options.append("--extra")
            return options
        if j.get("catalog") and j.get("magnet") and j.get("cached"):
            return [str(ARIA2C), "--no-conf", "--show-files", str(torrent_path(j, folder))]
        if j.get("catalog") and not j.get("magnet"):
            return [sys.executable, str(ROOT / "bt_catalog.py"), j["url"], str(torrent_path(j, folder))]
        args.extend(["--check-integrity=true", "--bt-hash-check-seed=false", "--bt-max-peers=128",
                     "--bt-tracker-connect-timeout=8", "--bt-tracker-timeout=15"])
        if j.get("selected"):
            args.append("--select-file=" + ",".join(map(str, j["selected"])))
        if not j["url"].lower().startswith("magnet:"):
            return args + ["-T", str(torrent_path(j, folder))]
        args.extend(["--enable-dht=true", "--dht-message-timeout=4",
                     "--bt-save-metadata=true", "--bt-load-saved-metadata=true"])
        if j.get("catalog"):
            args.append("--bt-metadata-only=true")
        if j.get("extra") and trackerless(j["url"]):
            args.append("--bt-tracker=" + ",".join(TRACKERS))
        return [sys.executable, str(ROOT / "bt_bootstrap.py"), ",".join(ROUTERS),
                *args, "--", j["url"]]
    if j["kind"] == "X":
        return [sys.executable, str(ROOT / "x_download.py"), j["url"], *(["--gif"] if j.get("gif") else []),
                "--connections", str(j["count"]), *(["--limit", str(rate)] if rate else []), *args]
    return args + ["--", j["url"]]


def progress(j, line, proc=None):
    if line.startswith(("DOGHTTP ", "DOGBT ")):
        data = json.loads(line.split(" ", 1)[1])
        if line.startswith("DOGBT ") and j.get("stream") and proc is not None and data.get("base"):
            # Only the live process holds the worker's private endpoint.
            proc.bt_base = data["base"]
            if "file_done" in data:
                proc.file_done = data["file_done"]
            if "pieces" in data:
                proc.pieces = data["pieces"]
        for key in ("done", "size", "speed", "peers", "retries", "limit", "phase", "error", "name",
                    "resumed_bytes", "error_kind", "retryable", "retry_after", "warning", "seeds", "verified"):
            if key in data and (key != "name" or data[key]):
                j[key] = data[key]
        j["max_peers"] = max(j.get("max_peers", 0), j["peers"])
        return
    if line.startswith("DOG_DHT "):
        j["dht"] = line.strip().split()[-1]
    if j.get("metadata") and "Download complete: [MEMORY][METADATA]" in line:
        j["metadata"] = False
        j.update(done=0, size=0, speed=0, peers=0)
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


def metadata_hint(j):
    if j.get("saw_peer"):
        return "已尝试连接节点，未收到完整元数据。请稍后重试或使用原始种子。"
    if j.get("dht") == "timeout":
        return "DHT 入口无响应，请检查 UDP 连通性或使用带 Tracker 的链接。"
    return "尚未找到可提供元数据的节点。请稍后重试或使用原始种子。"


def complete_files(j, folder):
    catalog = None
    if j.get("catalog_ready") and catalog_path(j).is_file():
        catalog = json.loads(catalog_path(j).read_text())
    cached = torrent_path(j, folder) if j.get("magnet") else None
    return library.entries(folder, j, catalog, cached)


def retry_tick(now=None):
    now = time.time() if now is None else now
    with lock:
        if closing:
            return
        ready = [j for j in jobs.values() if j["state"] == "waiting" and now >= j["retry_at"]]
        for j in ready:
            j.update(state="queued", error="")
        if ready:
            schedule()


def watch_queue():
    while not closing:
        time.sleep(1)
        retry_tick()


def transfer_failed(j, error):
    # Connection-level failures wait for recovery. Server failures stop after
    # three additional rounds. Never auto-retry an invalid package or a 4xx.
    count = j.get("reconnects", 0)
    if (j.get("auto_retry", True) and j.get("retryable") and j["kind"] in ("HTTP", "HTTPS")
            and (j.get("error_kind") == "network" or count < 3)):
        delay = max(j.get("retry_after", 0), min(60, 5 * 2 ** min(count, 4)))
        j.update(state="waiting", error=error, reconnects=count+1, retry_at=time.time()+delay)
    else:
        j.update(state="failed", error=error)


def monitor(j, proc, folder):
    error = ""
    expired = False

    def expire_metadata():
        nonlocal expired
        with lock:
            if j["state"] == "active" and j.get("metadata") and running.get(j["id"]) is proc and proc.poll() is None:
                expired = True
                proc.send_signal(signal.SIGINT)

    # A stalled engine may stop writing progress lines entirely.
    timer = None
    if j.get("metadata"):
        timer = threading.Timer(METADATA_SECONDS, expire_metadata)
        timer.start()
    with proc.stdout:
        for line in proc.stdout:
            if not j.get("magnet") and ("errorCode=" in line or "ERROR:" in line or "Exception:" in line):
                error = re.sub(r"(?:https?|s?ftp)://\S+", "链接", line.strip())[-300:]
            with lock:
                progress(j, line, proc)
                j["peak"] = max(j["peak"], j["speed"])
                if j.get("metadata"):
                    j["saw_peer"] |= j["peers"] > 0
                elif timer:
                    timer.cancel()
                    timer = None
    if timer:
        timer.cancel()
    rc = proc.wait()
    # Never block the API lock while validating a potentially large torrent.
    items = None
    if rc == 0 and j.get("catalog") and not expired:
        try:
            items = inspect_torrent(torrent_path(j, folder))
            index = catalog_path(j)
            tmp = index.with_suffix(".tmp")
            tmp.write_text(json.dumps(items, ensure_ascii=False))
            tmp.replace(index)
        except (ValueError, OSError, subprocess.SubprocessError) as exc:
            rc, error = 1, str(exc)
    files = []
    if rc == 0 and not items and not expired and not j.get("metadata"):
        try:
            files = complete_files(j, folder)
            if not files:
                rc, error = 1, "没有找到保存的文件，请检查磁盘和保存位置"
        except (OSError, ValueError, KeyError) as exc:
            rc, error = 1, str(exc)
    with lock:
        now = time.monotonic()
        j.update(elapsed=now-j["started"], seconds=now-j["transfer"])
        running.pop(j["id"])
        j.update(converting=False, speed=0, peers=0)
        if j["state"] == "stopping" and (rc != 0 or j.get("metadata") or j.get("catalog")):
            j.update(state="paused")
        elif items:
            j.update(state="selecting" if j.get("choose") else "queued", metadata=False, catalog=False,
                     catalog_ready=True, size=sum(f["size"] for f in items), done=0, files=len(items),
                     has_media=any(Path(f["name"]).suffix.lower() in media_player.MEDIA for f in items))
        elif expired or (rc == 0 and j.get("metadata")):
            j.update(state="failed", error=metadata_hint(j))
        elif rc == 0:
            size = sum(f["size"] for f in files)
            j.update(state="finished", done=size, size=size, error="", completed=int(time.time()),
                     files=len(files), playable=any(f["category"] in ("video", "audio") for f in files))
            if len(files) == 1:
                j["name"] = Path(files[0]["name"]).name
        else:
            transfer_failed(j, j.get("error") or error or f"下载引擎退出，错误码 {rc}")
        schedule()


def schedule():
    for j in jobs.values():
        if closing or len(running) >= 3:
            break
        if j["state"] != "queued":
            continue
        try:
            folder = folder_of(j)
            folder.mkdir(exist_ok=True)
            # Each concurrent aria2 process owns a different reusable routing table.
            used = {jobs[key]["slot"] for key in running}
            j["slot"] = next(n for n in range(3) if n not in used)
            if j["kind"] in ("HTTP", "HTTPS") and any(folder.glob("*.aria2")):
                # Keep pre-1.3 aria2 control files usable.
                j["legacy"] = True
            if j.get("legacy") and j.get("sha256"):
                raise ValueError("旧版断点不支持保存前校验，请新建直链任务")
            if j["kind"] == "BT":
                magnet = urlsplit(j["url"]).scheme == "magnet"
                cached = torrent_path(j, folder).is_file()
                catalog = not j.get("catalog_ready") and (not magnet or j.get("choose", False) or j.get("stream", False))
                j.update(magnet=magnet, metadata=magnet and not cached, dht="checking", saw_peer=False,
                         catalog=catalog, cached=cached)
                if not catalog and j["size"] and max(0, j["size"] - j["done"]) > shutil.disk_usage(folder).free:
                    raise ValueError("剩余磁盘空间不足，请释放空间后重试")
            if j.get("stream") or j.get("speed_limit") or (folder/".xg-parts/speed.limit").is_file():
                set_live_settings(j)
            j["started"] = j["transfer"] = time.monotonic()
            # Keep aria2's metadata completion marker stable across system languages.
            env = dict(os.environ, LC_ALL="C.UTF-8") if j.get("magnet") else None
            proc = subprocess.Popen(command(j, folder), cwd=folder, env=env, stdout=subprocess.PIPE,
                                    stderr=subprocess.STDOUT, text=True, errors="replace",
                                    start_new_session=True)
        except (OSError, RuntimeError, ImportError, ValueError) as exc:
            j.update(state="failed", error=str(exc))
            continue
        running[j["id"]] = proc
        j.update(state="active", error="", warning="", retryable=False, retry_after=0, error_kind="", resumed_bytes=0, verified=False,
                 converting=False, peak=0, max_peers=0, retries=0, phase="",
                 resumed=bool(j.get("elapsed") or j["done"]))
        threading.Thread(target=monitor, args=(j, proc, folder), daemon=True).start()
    save()


def pause(j):
    if j["state"] in ("queued", "waiting"):
        j.update(state="paused")
    elif j["state"] == "active":
        j.update(state="stopping")
        try:
            os.killpg(running[j["id"]].pid, signal.SIGINT)
        except ProcessLookupError:
            pass


def media_path(folder, name):
    # Resolve only app-owned files. A browser cannot pass in a path or URL.
    rel = Path(name)
    if (not rel.parts or rel.is_absolute() or '..' in rel.parts or rel.parts[0] == '.xg-parts'
            or rel.suffix.lower() not in media_player.MEDIA or folder.is_symlink()):
        raise ValueError("无效的媒体路径")
    target = folder
    for part in rel.parts:
        target = target / part
        if target.is_symlink():
            raise ValueError("不支持符号链接")
    return target


def media_files(j, live=False):
    folder = folder_of(j)
    if folder.is_symlink():
        raise ValueError("不支持符号链接")
    if not live and j["state"] != "finished":
        raise ValueError("请等待 BT 文件列表就绪，或在下载完成后播放")
    if live and j.get("catalog_ready") and catalog_path(j).is_file():
        files = json.loads(catalog_path(j).read_text())
    else:
        files = [{k:f[k] for k in ("index","name","size")} for f in complete_files(j, folder)]
    selected = set(j.get("selected", []))
    result = []
    for f in files:
        if selected and f["index"] not in selected or f["size"] <= 0:
            continue
        try:
            path = media_path(folder, f["name"])
            if live or path.is_file() and path.stat().st_size == f["size"]:
                result.append(f)
        except (OSError, ValueError):
            continue
    if not result:
        raise ValueError("没有找到可播放的音视频，请检查文件是否被移动")
    return result


def playback(body, host):
    op = body["op"]
    if op == "player":
        data = player.status()
        with lock:
            proc = running.get(data.get("job"))
            if getattr(proc, "pieces", None):
                data["pieces"] = proc.pieces
        return data
    if op == "control":
        return player.command(body["session"], body["key"], body.get("value"))
    if op == "local":
        path = media_player.pick()
        return player.open(path.name, path=path) if path else {}
    with lock:
        j = jobs[body["id"]]
        proc = running.get(j["id"])
        live = j["state"] == "active" and j.get("stream") and getattr(proc, "bt_base", None)
        snapshot = j.copy()
    # Large torrent catalogs and directory scans must not stall other jobs.
    files = media_files(snapshot, bool(live))
    with lock:
        if jobs.get(j["id"]) is not j or (j["state"] != "finished" and
                (j["state"] != "active" or running.get(j["id"]) is not proc)):
            raise ValueError("下载任务已变更，请刷新")
        if op == "media":
            return {"files": files}
        if op != "play" or type(body["index"]) is not int:
            raise ValueError("请选择有效的媒体文件")
        entry = next((f for f in files if f["index"] == body["index"]), None)
        if not entry:
            raise ValueError("无法播放此文件")
        folder = folder_of(j)
        path = media_path(folder, entry["name"])
        finished = j["state"] == "finished"
    def advance(index):
        return playback(dict(op="play", id=j["id"], index=index), host)

    # File paths and stream tickets never enter playback history. The identity
    # remains the same when a live stream switches to its finished local file.
    sequence = [f["index"] for f in files]
    key = f'{j["id"]}/{entry["index"]}/{entry["size"]}'
    if finished and not j.get("catalog_ready"):
        # Non-torrent indices can change when a sibling is renamed or trashed.
        st = path.stat()
        key = f'{j["id"]}/{st.st_dev}/{st.st_ino}/{st.st_size}/{st.st_mtime_ns}'
    options = dict(key=key, job=j["id"],
                   queue=(sequence, sequence.index(entry["index"]), advance))
    if finished:
        return player.open(entry["name"], path=path, **options)

    def source():
        with lock:
            if jobs.get(j["id"]) is j:
                if j["state"] == "active" and running.get(j["id"]) is proc:
                    return proc.bt_base
                if j["state"] == "finished":
                    return media_path(folder, entry["name"])
            raise OSError("任务已停止")

    stream = ProxyStream(entry["index"], entry["name"], entry["size"], source)
    return player.open(entry["name"], stream=stream, host=host, **options)


def library_action(body):
    """Keep slow file scans, hashes and native pickers off the queue lock."""
    op = body["op"]
    if op == "pick_folder":
        folder = library.pick_directory()
        with lock:
            return dict(place=library.remember(DATA, folder), path=str(folder)) if folder else {}
    with lock:
        single = jobs[body["id"]] if body.get("id") else None
        selected = [j.copy() for j in ([single] if single else reversed(jobs.values())) if j["state"] == "finished"]
    rows = []
    missing = 0
    for snapshot in selected:
        try:
            folder = folder_of(snapshot)
            files = complete_files(snapshot, folder)
            if not files:
                missing += 1
            for f in files:
                rows.append(dict(f, id=snapshot["id"], path=str(folder/f["name"])))
        except (OSError, ValueError):
            missing += 1
    if op == "library":
        return dict(files=library.duplicate_groups(rows) if body.get("duplicates") is True else rows,
                    missing=missing)
    if single is None:
        raise ValueError("请指定一项任务")
    entry = next((f for f in rows if f["name"] == body["name"] and f["revision"] == body["revision"]), None)
    if not entry:
        raise ValueError("文件已移动或内容已变化，请刷新")
    path = Path(entry["path"])
    if op == "digest":
        return library.digest(path, body.get("expected", ""))
    if op == "reveal":
        subprocess.Popen(["xdg-open", str(path.parent)])
        return {}
    if op == "inspect_apk":
        if not http_transfer.is_apk(path):
            raise ValueError("未识别为 APK，原文件未改动")
        return dict(suggested=http_transfer.apk_name(path.name))
    if op not in ("rename", "trash"):
        raise ValueError("无效的文件操作")
    with lock:
        if (jobs.get(single["id"]) is not single or single["state"] != "finished" or
                library.revision(library.visible_path(folder_of(single), entry["name"]).lstat()) != entry["revision"]):
            raise ValueError("文件已变化，请重新选择")
        if op == "rename":
            new = library.rename(path, body["new_name"])
            if single.get("catalog_ready"):
                single.setdefault("renamed", {})[str(entry["index"])] = str(new.relative_to(folder_of(single)))
            entry.update(name=new.name, category=library.category(new.name))
            if len(rows) == 1:
                single["name"] = new.name
        else:
            if body.get("confirmed") is not True:
                raise ValueError("请确认移至回收站")
            library.trash(path)
            rows.remove(entry)
        single["playable"] = any(f["category"] in ("audio", "video") for f in rows)
        single["files"] = len(rows)
        single["warning"] = "" if rows else "文件已移至回收站"
        save()
        return {}


def duplicates(batch):
    repeated = []
    sources = {j["url"]:j["name"] for j in jobs.values() if j.get("url") != "local:torrent"}
    for j in batch:
        if j["url"] in sources:
            repeated.append(sources[j["url"]])
    return repeated


def stream_files(j):
    if not j.get("stream") or not j.get("catalog_ready") or j["state"] == "finished":
        raise ValueError("请等待 BT 文件列表就绪")
    items = json.loads(catalog_path(j).read_text())
    selected = set(j.get("selected", []))
    done = getattr(running.get(j["id"]), "file_done", [])
    return [dict(f, done=done[f["index"]-1] if len(done) >= f["index"] else 0)
            for f in items if f["size"] and (not selected or f["index"] in selected)]


def action(body):
    op = body["op"]
    if op == "bt_files":
        j = jobs[body["id"]]
        return dict(files=stream_files(j), priority=j.get("priority", 0))
    if op == "priority":
        j, index = jobs[body["id"]], body["index"]
        if type(index) is not int or index not in {0, *(f["index"] for f in stream_files(j))}:
            raise ValueError("请选择已勾选的文件")
        j["priority"] = index
        set_live_settings(j)
        save()
        return {}
    if op == "policy":
        j = jobs[body["id"]]
        if j["state"] in ("finished", "stopping"):
            raise ValueError("任务状态有变化，请刷新")
        rate = speed_limit(body)
        if "sha256" in body:
            if (j["state"] not in ("paused","failed","waiting") or j["kind"] not in ("HTTP","HTTPS")
                    or j.get("legacy")):
                raise ValueError("只能为已暂停、失败或等待重连的直链设置校验值")
            expected = http_transfer.expected_sha256(body["sha256"])
        if body.get("replacement"):
            if (j["state"] not in ("paused","failed","waiting") or j["kind"] not in ("HTTP","HTTPS")
                    or j.get("legacy")):
                raise ValueError("仅暂停、失败或等待重连的 HTTP(S) 任务可以换链")
            new = make_job(body["replacement"].strip(), "file", j["count"])
            if new["kind"] not in ("HTTP","HTTPS"):
                raise ValueError("请使用新的 HTTP(S) 直链")
            j.update(url=new["url"], kind=new["kind"], replace_url=True, state="paused",
                     reconnects=0, error="", warning="已更新链接，继续时将核对已有分块")
        if "sha256" in body:
            j["sha256"] = expected
        changed = j.get("speed_limit", 0) != rate
        j.update(speed_limit=rate, auto_retry=body.get("auto_retry", True) is True)
        if j["state"] == "waiting" and not j["auto_retry"]:
            j["state"] = "paused"
        if changed and j["state"] == "active":
            if j.get("stream") or (j["kind"] in ("HTTP","HTTPS") and not j.get("legacy")):
                set_live_settings(j)
            else:
                j["warning"] = "新限速将在暂停并继续后生效"
        save()
        return {}
    if op in ("files", "select"):
        j = jobs[body["id"]]
        if j["state"] != "selecting":
            raise ValueError("任务不在选择文件阶段，请刷新")
        files = json.loads(catalog_path(j).read_text())
        if op == "files":
            return {"files": files, "free": shutil.disk_usage(folder_of(j)).free}
        selected = body.get("indices")
        if (not isinstance(selected, list) or not selected or len(selected) > len(files)
                or any(type(i) is not int or not 1 <= i <= len(files) for i in selected)):
            raise ValueError("请至少选择一个有效文件")
        selected = sorted(set(selected))
        priority = body.get("priority", 0)
        if type(priority) is not int or priority and (priority not in selected or not j.get("stream")):
            raise ValueError("优先文件必须是已选的边下边播文件")
        size = sum(files[i-1]["size"] for i in selected)
        j.update(selected=selected, selected_size=size, size=size, state="queued", error="", priority=priority,
                 has_media=any(Path(files[i-1]["name"]).suffix.lower() in media_player.MEDIA for i in selected))
        schedule()
        return {}
    if op == "list":
        items = []
        for j in jobs.values():
            item = {k:v for k,v in j.items() if k not in ("url","renamed","selected")}
            if j["state"] == "waiting":
                item["retry_in"] = max(0, int(j["retry_at"] - time.time() + .99))
            if j["state"] == "active" and j.get("stream") and getattr(running.get(j["id"]), "bt_base", None):
                item["playable"] = j.get("has_media", True)
                item["pieces"] = getattr(running[j["id"]], "pieces", None)
            if j["state"] == "active" and j.get("metadata"):
                item["waiting"] = int(time.monotonic() - j["started"])
                if item["waiting"] >= 20:
                    item["hint"] = metadata_hint(j)
            items.append(item)
        return dict(jobs=items, path=str(DEST), streaming=bool(bt_python()), places=library.places(DATA))
    if op == "torrent":
        data = base64.b64decode(body["content"], validate=True)
        if not 0 < len(data) <= MAX_TORRENT:
            raise ValueError("请选择不超过 8 MiB 的种子")
        j = new_job("local:torrent", "本地 BT 种子", "BT", body["count"])
        j["choose"] = body.get("choose", True) is True
        j["stream"] = body.get("stream") is True
        configure_batch([j], body)
        if body.get("repeat") is not True:
            for old in jobs.values():
                if old["url"] == "local:torrent":
                    file = DATA / (old["id"]+".torrent")
                    if file.is_file() and file.read_bytes() == data:
                        return dict(duplicates=[old["name"]])
        torrent_path(j, folder_of(j)).write_bytes(data)
        jobs[j["id"]] = j
        batch = [j]
    elif op == "add":
        urls = list(dict.fromkeys(x.strip() for x in body["urls"].splitlines() if x.strip()))
        if not 1 <= len(urls) <= 100:
            raise ValueError("一次可添加 1 至 100 条链接")
        batch = [make_job(url, body["mode"], body["count"]) for url in urls]
        configure_batch(batch, body)
        if body.get("repeat") is not True and (matches := duplicates(batch)):
            return dict(duplicates=matches)
        if body.get("extra") is True:
            if len(batch) != 1 or not trackerless(batch[0]["url"]):
                raise ValueError("补充 Tracker 仅适用于单条未指定节点来源的公开磁力链接")
            batch[0]["extra"] = True
        for j in batch:
            if j["kind"] == "X":
                j["gif"] = body.get("gif", True) is True
            if j["kind"] == "BT":
                j["choose"] = body.get("choose") is True
                j["stream"] = body.get("stream") is True
            jobs[j["id"]] = j
    elif op == "open":
        folder = folder_of(jobs[body["id"]]) if body.get("id") else DEST
        if not folder.is_dir():
            raise ValueError("目录尚未创建或已移动")
        subprocess.Popen(["xdg-open", str(folder)])
    else:
        targets = [jobs[body["id"]]] if body.get("id") else list(jobs.values())
        for j in targets:
            if op == "pause":
                pause(j)
            elif op == "resume" and j["state"] in ("paused", "failed", "waiting"):
                j.update(state="queued", error="", reconnects=0)
            elif op == "clear_cache" and body.get("id") and j["state"] in ("paused","failed","waiting"):
                if body.get("confirmed") is not True or j["kind"] not in ("HTTP","HTTPS","X","BT") or j.get("legacy"):
                    raise ValueError("仅已暂停的分块任务可清理断点")
                if j["kind"] == "BT":
                    folder = folder_of(j)
                    if folder.is_dir():
                        library.trash(folder, task_folder=True)
                    catalog_path(j).unlink(missing_ok=True)
                    j.update(catalog_ready=False, priority=0, cached=False)
                    size = j.get("done", 0)
                else:
                    size = library.clean_cache(folder_of(j), j["kind"])
                j.update(state="paused", done=0, error="", warning="断点已清理，下次从头下载")
                save()
                return dict(bytes=size)
            elif op == "remove" and body.get("id") and j["id"] not in running:
                if body.get("clear") is True:
                    library.clean_cache(folder_of(j), j["kind"])
                if j["kind"] == "BT":
                    catalog_path(j).unlink(missing_ok=True)
                    catalog_path(j).with_suffix(".settings.json").unlink(missing_ok=True)
                    (DATA / (j["id"] + ".torrent")).unlink(missing_ok=True)
                del jobs[j["id"]]
    schedule()
    return {"ids": [j["id"] for j in batch]} if op in ("add", "torrent") else {}


class Handler(BaseHTTPRequestHandler):
    def reply(self, data, code=200, mime="application/json"):
        raw = (data if isinstance(data, str) else json.dumps(data)).encode()
        self.send_response(code)
        self.send_header("Content-Type", mime + "; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Frame-Options", "DENY")
        self.send_header("Content-Security-Policy", "default-src 'self'; img-src 'self' data:; style-src 'self' 'unsafe-inline'; script-src 'self' 'unsafe-inline'; frame-ancestors 'none'")
        self.end_headers()
        self.wfile.write(raw)

    def do_HEAD(self):
        if self.headers.get("Host") == self.server.host:
            stream = player.lookup(self.path)
            if stream:
                return stream.serve(self)
        self.send_error(404)

    def do_GET(self):
        if self.path in ("/dashboard.js", "/dashboard.css") and self.headers.get("Host") == self.server.host:
            mime = "text/javascript" if self.path.endswith(".js") else "text/css"
            return self.reply((ROOT / self.path[1:]).read_text(), mime=mime)
        if self.path != "/":
            return self.do_HEAD()
        if self.headers.get("Host") != self.server.host:
            return self.send_error(404)
        self.reply((ROOT / "index.html").read_text().replace("__TOKEN__", TOKEN), mime="text/html")

    def do_POST(self):
        if self.headers.get("Host") != self.server.host or self.headers.get("X-Token") != TOKEN or self.path != "/api":
            return self.send_error(403)
        try:
            n = int(self.headers["Content-Length"])
            if not 0 < n <= 12 * 1024 * 1024:
                raise ValueError("请求过大")
            body = json.loads(self.rfile.read(n))
            if body["op"] in ("media", "play", "control", "player", "local"):
                # IPC, native file pickers and player launch never block the download queue.
                result = json.dumps(playback(body, self.server.host))
            elif body["op"] in ("library","pick_folder","digest","reveal","inspect_apk","rename","trash"):
                result = json.dumps(library_action(body))
            else:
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
    threading.Thread(target=watch_queue, daemon=True).start()
    url = "http://" + server.host + "/"
    print(url, flush=True)
    if "--no-browser" not in sys.argv:
        webbrowser.open(url)
    # Background shells can inherit SIG_IGN. Don't pass it to transfer workers.
    signal.signal(signal.SIGINT, signal.default_int_handler)
    signal.signal(signal.SIGTERM, signal.default_int_handler)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        player.stop()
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
