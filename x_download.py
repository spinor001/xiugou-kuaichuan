"""Resolve ordered public X media, then download each file into the job directory."""
import json
import signal
import shutil
import re
import subprocess
import sys
import tempfile
from pathlib import Path
from typing import NamedTuple
from urllib.parse import parse_qs, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener


POST = re.compile(
    r"https?://(?:(?:www|mobile|m)\.)?(?:x|twitter)\.com/"
    r"(?P<user>[a-z0-9_]+|i/web)/status(?:es)?/(?P<id>[0-9]{1,22})"
    r"(?:/(?P<selector>photo|video)/(?P<index>[1-9][0-9]{0,2}))?/?(?:[?#].*)?",
    re.I | re.ASCII)
MAX_RESPONSE = 4_000_000


class Media(NamedTuple):
    name: str
    url: str
    kind: str
    width: int
    height: int
    hls: bool = False


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def fetch_media(user, post_id):
    """Send only the validated user and status ID to the metadata service."""
    endpoint = f"https://api.fxtwitter.com/{user}/status/{post_id}"
    request = Request(endpoint, headers={"Accept": "application/json", "User-Agent": "XiugouDownloader/1.2"})
    with build_opener(NoRedirect).open(request, timeout=15) as response:
        raw = response.read(MAX_RESPONSE + 1)
    if len(raw) > MAX_RESPONSE:
        raise OSError("X 帖子信息过大")
    tweet = json.loads(raw).get("tweet") or {}
    if str(tweet.get("id")) != post_id:
        raise OSError("帖子编号不符或帖子不可用")
    media = tweet.get("media") or {}
    items = media.get("all")
    if not items:
        if media.get("photos") and media.get("videos"):
            raise RuntimeError("无法确定混合帖媒体顺序")
        items = media.get("photos") or media.get("videos")
    if not isinstance(items, list) or not items:
        raise OSError("未找到媒体")
    if len(items) > 100:
        raise RuntimeError("X 媒体数量超过 100 项")
    return items


def trusted_url(url, host):
    if not isinstance(url, str) or len(url) > 16384 or re.search(r"[\x00-\x20\x7f\\]", url):
        return False
    parts = urlsplit(url)
    return parts.scheme == "https" and parts.netloc == host and not parts.fragment


def original_image(url):
    if not trusted_url(url, "pbs.twimg.com"):
        raise ValueError("图片地址无效")
    parts = urlsplit(url)
    match = re.fullmatch(r"/media/([a-zA-Z0-9_-]+)(?:\.([a-zA-Z]+))?(?::[a-z0-9]+)?", parts.path)
    if not match:
        raise ValueError("不支持的 X 图片路径")
    ext = (parse_qs(parts.query).get("format") or [match[2] or ""])[0].lower()
    if ext not in {"jpg", "jpeg", "png", "webp", "gif", "avif"}:
        raise ValueError("不支持的 X 图片格式")
    return f"https://pbs.twimg.com/media/{match[1]}?format={ext}&name=orig", ext


def video_url(item):
    # X wraps animated GIFs as silent MP4s. Never save their still thumbnail.
    variants = [item, *(item.get("variants") or []), *(item.get("formats") or [])]
    best, playlist = None, None
    for variant in variants:
        if not isinstance(variant, dict):
            continue
        url = variant.get("url")
        if not trusted_url(url, "video.twimg.com"):
            continue
        path = urlsplit(url).path.lower()
        if path.endswith(".mp4"):
            bitrate = variant.get("bitrate")
            rank = bitrate if isinstance(bitrate, (int, float)) else 0
            if best is None or rank > best[0]:
                best = rank, url
        elif path.endswith(".m3u8"):
            playlist = playlist or url
    if best:
        return best[1], False
    if playlist:
        return playlist, True
    raise ValueError("未找到可下载的 X 视频或动图")


def legacy_video(source):
    # Keep the original yt-dlp video route when public metadata is unavailable.
    import yt_dlp
    with yt_dlp.YoutubeDL(dict(ignoreconfig=True, noplaylist=True, quiet=True,
                               format="best[protocol=https][ext=mp4]/best[protocol^=m3u8]")) as ydl:
        info = ydl.extract_info(source, download=False)
    url, hls = video_url(info)
    label = "动图" if urlsplit(url).path.startswith("/tweet_video/") else "视频"
    return [Media(f'X-{int(info["id"])}.mp4', url, label, info.get("width"), info.get("height"), hls)]


def direct(source):
    """Only recognize bare CDN links that would otherwise lose their extension."""
    path = urlsplit(source).path
    if trusted_url(source, "pbs.twimg.com") and path.startswith("/media/"):
        try:
            _, ext = original_image(source)
        except ValueError:
            return None
        kind = "图片"
    elif (trusted_url(source, "video.twimg.com") and path.startswith("/tweet_video/")
          and path.endswith(".mp4")):
        ext, kind = "mp4", "动图"
    else:
        return None
    stem = re.sub(r"[^a-zA-Z0-9_-]", "_", Path(path).name.split(".")[0])[:64]
    return Media(f"X-{stem}.{ext}", source, kind, 0, 0)


def resolve(source):
    cdn = direct(source)
    if cdn:
        return [cdn]
    post = POST.fullmatch(source)
    if not post:
        raise ValueError("请使用公开 X 帖子链接或指定 /photo/N、/video/N")
    post_id = post["id"]
    try:
        items = fetch_media(post["user"].split("/")[0], post_id)
    except (OSError, ValueError, AttributeError):
        return legacy_video(source)

    indices = range(1, len(items)+1) if not post["index"] else [int(post["index"])]
    result = []
    for index in indices:
        if not 1 <= index <= len(items):
            raise ValueError(f"媒体序号 {index} 超出范围，本帖共有 {len(items)} 项")
        item = items[index-1]
        kind = item.get("type")
        if kind == "photo":
            url, ext = original_image(item.get("url"))
            label, hls = "图片", False
        elif kind in ("video", "gif", "animated_gif"):
            url, hls = video_url(item)
            ext, label = "mp4", "视频" if kind == "video" else "动图"
        else:
            raise ValueError("暂不支持此 X 媒体类型")
        result.append(Media(f"X-{post_id}-{index}.{ext}", url, label,
                            item.get("width"), item.get("height"), hls))
    return result


def gif_copy(path):
    """Keep the original MP4, publish a looping GIF only after conversion succeeds."""
    target = path.with_suffix(".gif")
    if target.exists():
        return
    ff = shutil.which("ffmpeg")
    if not ff:
        from imageio_ffmpeg import get_ffmpeg_exe
        ff = get_ffmpeg_exe()
    filters = ("fps=12,scale=min(480\\,iw):min(480\\,ih):force_original_aspect_ratio=decrease,"
               "split[a][b];[a]palettegen=stats_mode=single[p];[b][p]paletteuse=new=1")
    with tempfile.TemporaryDirectory(dir=".") as temp:
        tmp = Path(temp)/"copy.gif"
        proc = subprocess.run([ff, "-nostdin", "-v", "error", "-xerror", "-i", str(path),
                               "-filter_complex_threads", "2", "-filter_complex", filters,
                               "-an", "-loop", "0", "-progress", "pipe:1", "-t", "31", str(tmp)],
                              capture_output=True, text=True, errors="replace")
        times = re.findall(r"^out_time_us=([0-9]+)$", proc.stdout, re.M)
        if proc.returncode or not times or int(times[-1]) > 30_000_000:
            raise ValueError("超过 30 秒或无法转换")
        tmp.replace(target)


def download(source, args, with_gif=False):
    count = args[args.index("-x")+1]
    connections, rate = int(count), 0
    while args[0] in ("--connections", "--limit"):
        if args[0] == "--connections":
            connections = int(args[1])
        else:
            rate = int(args[1])
        args = args[2:]
    if rate and not any(a.startswith("--max-download-limit") for a in args):
        args = [*args, f"--max-download-limit={rate}"]
    items = resolve(source)
    print("TRANSFER", flush=True)
    failed = []
    for i, item in enumerate(items, 1):
        width, height = [v if isinstance(v, int) and v > 0 else 0 for v in (item.width, item.height)]
        print("MEDIA", i, len(items), item.kind, width, height, flush=True)
        if item.hls:
            ff = shutil.which("ffmpeg")
            if not ff:
                from imageio_ffmpeg import get_ffmpeg_exe
                ff = get_ffmpeg_exe()
            cmd = [sys.executable, "-m", "yt_dlp", "--ignore-config", "--no-playlist",
                   "--abort-on-unavailable-fragments", "--newline", "--no-colors",
                   "--progress-template", "download:DOG %(progress.downloaded_bytes)s %(progress.total_bytes)s %(progress.total_bytes_estimate)s %(progress.speed)s",
                   "--ffmpeg-location", ff, "-N", "1" if rate else count,
                   *(["--limit-rate", str(rate)] if rate else []),
                   "--no-hls-use-mpegts", "--remux-video", "mp4",
                   "-o", item.name, "--", item.url]
        elif Path(item.name+".aria2").is_file():
            cmd = [*args, "-o", item.name, "--", item.url]
        else:
            cmd = [sys.executable, str(Path(__file__).resolve().with_name("http_transfer.py")),
                   "--connections", str(connections), "--limit", str(rate),
                   "--state-dir", str(Path(".xg-parts")/item.name),
                   "--output", item.name, "--", item.url]
        # A retry of a multi-attachment post can reuse atomically published files.
        if (not Path(item.name).is_file() or Path(item.name+".aria2").exists()) and subprocess.run(cmd).returncode:
            failed.append(item.name)
        elif with_gif and item.kind == "动图" and item.name.endswith(".mp4"):
            print("GIF_COPY", flush=True)
            try:
                gif_copy(Path(item.name))
            except (OSError, ValueError):
                print("GIF_SKIPPED", flush=True)
    if failed:
        raise OSError("以下文件下载失败：" + "、".join(failed))


if __name__ == "__main__":
    signal.signal(signal.SIGINT, signal.default_int_handler)
    try:
        args = sys.argv[2:]
        gif = args[0] == "--gif"
        download(sys.argv[1], args[1:] if gif else args, gif)
    except (OSError, ValueError, AttributeError, KeyError, RuntimeError) as exc:
        sys.exit(f"ERROR: {exc}")
