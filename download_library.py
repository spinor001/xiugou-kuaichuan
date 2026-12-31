"""Local output library. Only the native picker may introduce a new download root."""
from contextlib import suppress
import errno
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import stat
import subprocess
import threading

import http_transfer
from media_player import MEDIA

FOLDER = "修狗快传"
AUDIO = frozenset(".m4a .m4b .ogg .oga .mp3 .wav .aiff .flac .opus .aac .ac3 .dts .wma .ape .amr .alac .mka .weba .tak .wv".split())
CATEGORY = {
    "image": frozenset(".jpg .jpeg .heic .avif .webp .png .gif .bmp .svg .tiff .ico".split()),
    "archive": frozenset(".zip .7z .rar .tar .gz .xz .bz2 .zst .iso .tgz".split()),
    "app": frozenset(".apk .apks .apkm .xapk .deb .rpm .appimage .exe .dmg .msi".split()),
    "doc": frozenset(".pdf .txt .md .csv .doc .docx .xls .xlsx .pptx .ppt .epub .html .rtf .odt".split()),
    "audio": AUDIO, "video": MEDIA - AUDIO,
}
_hashes = threading.BoundedSemaphore(2)


def category(name):
    ext = Path(name).suffix.lower()
    return next((key for key, types in CATEGORY.items() if ext in types), "other")


def places(data):
    path = data / "locations.json"
    return json.loads(path.read_text()) if path.is_file() else {}


def pick_directory():
    if not shutil.which("zenity"):
        raise ValueError("请先安装 Zenity 以选择下载目录")
    p = subprocess.run(["zenity", "--file-selection", "--directory", "--title=修狗快传 · 选择保存目录"],
                       stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
    if p.returncode == 1:
        return None
    if p.returncode != 0 or not p.stdout.strip():
        raise ValueError("无法打开系统目录选择器")
    path = Path(p.stdout.rstrip("\n")).resolve(strict=True)
    if not path.is_dir() or not os.access(path, os.W_OK | os.X_OK):
        raise ValueError("所选目录不可写")
    return path


def remember(data, folder):
    saved = places(data)
    key = next((key for key, path in saved.items() if path == str(folder)), secrets.token_hex(8))
    saved[key] = str(folder)
    tmp = data / ("locations-" + secrets.token_hex(8) + ".tmp")
    with tmp.open("x") as out:
        json.dump(saved, out, ensure_ascii=False)
    tmp.replace(data / "locations.json")
    return key


def selected_place(data, key):
    value = places(data).get(key) if isinstance(key, str) else None
    if not value:
        raise ValueError("请重新选择保存目录")
    root = Path(value)
    if not root.is_dir() or root.resolve() != root:
        raise ValueError("保存目录发生变化，请重新选择")
    return root


def job_dir(job, default):
    root = Path(job.get("root", default))
    if not isinstance(job["id"], str) or not re.fullmatch(r"[0-9a-f]{12}", job["id"]):
        raise ValueError("无效任务编号")
    if not root.is_dir() or root.resolve() != root:
        raise ValueError("保存目录已移动或磁盘未挂载")
    folder = root / job["id"]
    if folder.is_symlink():
        raise ValueError("下载目录不能是符号链接")
    return folder


def basename(name):
    if (not isinstance(name, str) or not name or name != http_transfer.clean_name(name)
            or name.lower().endswith(".aria2")):
        raise ValueError("文件名不能含路径、控制字符、特殊符号或以点开头，最多 220 个 UTF-8 字节")
    return name


def visible_path(folder, name):
    path = Path(name)
    if (not path.parts or path.is_absolute() or folder.is_symlink() or
            "\\" in str(name) or "\0" in str(name) or
            any(p.startswith(".") for p in path.parts) or path.suffix.lower() == ".aria2"):
        raise ValueError("无效文件路径")
    target = folder
    for part in path.parts:
        target = target / part
        if target.is_symlink():
            raise ValueError("不支持符号链接")
    return target


def entries(folder, job, catalog=None, cached=None):
    """An entry index is stable for BT. Hide bytes of unselected overlapping pieces."""
    if not folder.is_dir() or folder.resolve() != folder.absolute():
        return []
    result = []
    selected = set(job.get("selected", []))
    renamed = job.get("renamed", {})
    if catalog is not None:
        candidates = ((f["index"], renamed.get(str(f["index"]), f["name"]), f["size"])
                      for f in catalog if not selected or f["index"] in selected)
    else:
        if selected or job.get("catalog_ready"):
            # A missing catalog loses the distinction between selected files
            # and incidental bytes of shared pieces. Do not expose either.
            return []
        names = []
        for base, dirs, files in os.walk(folder):
            dirs[:] = [d for d in dirs if not d.startswith(".")]
            names.extend(str((Path(base)/f).relative_to(folder)) for f in files)
        candidates = ((None, name, None) for name in sorted(names))
    for i, name, expected in candidates:
        try:
            target = visible_path(folder, name)
            info = target.lstat()
            if (not stat.S_ISREG(info.st_mode) or (expected is not None and info.st_size != expected)
                    or target == cached):
                continue
        except (OSError, ValueError):
            continue
        result.append(dict(name=name, size=info.st_size, index=i if i is not None else len(result)+1,
                           category=category(name),
                           modified=int(info.st_mtime), revision=revision(info)))
    return result


def revision(st):
    return "%x-%x-%x-%x-%x" % (st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns, st.st_ctime_ns)


def _check_file(path):
    if path.resolve() != path.absolute() or not path.is_file():
        raise ValueError("无法访问原文件")


def digest(path, expected=""):
    if not isinstance(expected, str) or (expected and not re.fullmatch("[a-fA-F0-9]{64}", expected)):
        raise ValueError("SHA-256 应为 64 位十六进制")
    with _hashes:
        _check_file(path)
        h = hashlib.sha256()
        with open(path, 'rb', opener=lambda f, flags: os.open(f, flags | os.O_NOFOLLOW | os.O_NONBLOCK)) as stream:
            before = revision(os.fstat(stream.fileno()))
            for buf in iter(lambda: stream.read(1024 * 1024), b''):
                h.update(buf)
        if before != revision(path.lstat()):
            raise ValueError("校验期间文件有变化，请重试")
    result = h.hexdigest()
    return dict(sha256=result, matches=(result == expected.lower()) if expected else None)


def duplicate_groups(rows):
    by_size, by_hash = {}, {}
    for row in rows:
        if row["size"] > 0:
            by_size.setdefault(row["size"], []).append(row)
    for group in by_size.values():
        if len(group) > 1:
            for row in group:
                path = Path(row["path"])
                if row.get("revision") and revision(path.lstat()) != row["revision"]:
                    raise ValueError("查重期间文件有变化，请重试")
                key = digest(path)["sha256"]
                by_hash.setdefault(key, []).append(dict(row, sha256=key))
    return [r for group in by_hash.values() if len(group) > 1 for r in group]


def rename(path, new_name):
    target = path.with_name(basename(new_name))
    _check_file(path)
    if target == path:
        return target
    # Create a second name before dropping the first. Never replace another file.
    try:
        os.link(path, target, follow_symlinks=False)
    except FileExistsError:
        raise ValueError("已存在同名文件，请更换名称") from None
    except OSError as exc:
        # Some external filesystems cannot create hard links. Linux renameat2
        # with RENAME_NOREPLACE has the same no-overwrite guarantee.
        import ctypes
        libc = ctypes.CDLL(None, use_errno=True)
        if not hasattr(libc, "renameat2"):
            raise exc
        if libc.renameat2(-100, os.fsencode(path), -100, os.fsencode(target), 1) != 0:
            code = ctypes.get_errno()
            if code == errno.EEXIST:
                raise ValueError("已存在同名文件，请更换名称") from None
            raise OSError(code, os.strerror(code))
        return target
    try:
        path.unlink()
    except OSError:
        if os.path.samestat(path.lstat(), target.lstat()):
            target.unlink()
        raise
    return target


def trash(path, *, task_folder=False):
    if task_folder:
        if (not re.fullmatch(r'[a-f0-9]{12}', path.name) or not path.is_dir()
                or path.resolve() != path.absolute()):
            raise ValueError("请选择有效的 BT 任务目录")
    else:
        _check_file(path)
    if not shutil.which("gio"):
        raise ValueError("系统没有 gio，请在文件管理器中移至回收站")
    if subprocess.run(["gio", "trash", "--", str(path)], stdout=subprocess.DEVNULL,
                      stderr=subprocess.DEVNULL, timeout=15).returncode:
        raise ValueError("此位置不支持回收站，请使用文件管理器")


def _clear_parts(fd):
    size = 0
    for name in ("transfer.part", "transfer.json", "transfer.tmp", "speed.limit"):
        with suppress(FileNotFoundError):
            info = os.stat(name, dir_fd=fd, follow_symlinks=False)
            if stat.S_ISREG(info.st_mode) and info.st_nlink == 1:
                os.unlink(name, dir_fd=fd)
                size += info.st_size
    return size


def clean_cache(folder, kind):
    """Remove known checkpoints only. Never recurse into unrelated directories."""
    if kind not in ("HTTP", "HTTPS", "X") or folder.resolve() != folder.absolute():
        return 0
    private = folder / ".xg-parts"
    flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
    try:
        fd = os.open(private, flags)
    except (NotADirectoryError, FileNotFoundError):
        return 0
    try:
        if kind == "X":
            size = 0
            for name in os.listdir(fd):
                if not re.fullmatch(r"X-[a-zA-Z0-9_-]+\.(?:mp4|jpe?g|png|webp|gif|avif)", name):
                    continue
                try:
                    child = os.open(name, flags, dir_fd=fd)
                except (NotADirectoryError, FileNotFoundError):
                    continue
                try:
                    size += _clear_parts(child)
                finally:
                    os.close(child)
                with suppress(OSError):  # Leave any non-empty directory alone.
                    os.rmdir(name, dir_fd=fd)
        else:
            size = _clear_parts(fd)
    finally:
        os.close(fd)
    with suppress(OSError):
        private.rmdir()
    return size
