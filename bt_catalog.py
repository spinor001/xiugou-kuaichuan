"""Read the file indices from the same aria2 engine that will consume them."""
import base64
import os
from pathlib import Path
import re
import subprocess
import sys
from urllib.parse import parse_qs, urlsplit
from urllib.request import urlopen

from aria2c import ARIA2C

MAX_TORRENT = 8 * 1024 * 1024


def magnet_file(folder, url):
    for xt in parse_qs(urlsplit(url).query).get("xt", []):
        if xt.lower().startswith('urn:btih:'):
            value = xt[9:].lower()
            if re.fullmatch('[a-z2-7]{32}', value):
                value = base64.b32decode(value.upper()).hex()
            if re.fullmatch('[a-f0-9]{40}', value):
                return folder / (value + '.torrent')
    raise ValueError("无法读取磁链哈希")


def inspect_torrent(path):
    if not path.is_file() or path.is_symlink() or not 0 < path.stat().st_size <= MAX_TORRENT:
        raise ValueError("缺少种子或种子超过 8 MiB")
    result = subprocess.run([str(ARIA2C), '--no-conf', '--show-files', str(path)],
                            env=dict(os.environ, LC_ALL='C.UTF-8'), capture_output=True,
                            timeout=15, text=True, errors='replace')
    listing = result.stdout.rpartition('\nidx|path/length\n')[2]
    items = []
    for index, name, length in re.findall(r'^ *(\d+)\|\./([^\r\n]+)\n *\|[^\n]*?\(([0-9,]+)\)$', listing, re.M):
        if int(index) != len(items)+1 or len(items) >= 20000:
            raise ValueError("无法核对种子中的文件编号或超过两万个文件")
        items.append(dict(index=int(index), name=name, size=int(length.replace(',', ''))))
    if result.returncode or not items or listing.count('\n---+') != len(items):
        raise ValueError("无法读取种子文件列表，请使用有效的 BT v1 或混合种子")
    return items


def fetch_torrent(url, path):
    # Download the descriptor only. Do not follow it until the user has selected files.
    if urlsplit(url).scheme not in ('https', 'http'):
        raise ValueError('种子链接格式错误')
    with urlopen(url, timeout=20) as response:
        data = response.read(MAX_TORRENT + 1)
    if not 0 < len(data) <= MAX_TORRENT:
        raise ValueError("种子为空或超过 8 MiB")
    tmp = path.with_suffix('.tmp.torrent')
    tmp.write_bytes(data)
    tmp.replace(path)


if __name__ == '__main__':
    try:
        if sys.argv[1] != "local:torrent":
            fetch_torrent(sys.argv[1], Path(sys.argv[2]))
    except ValueError as exc:
        sys.exit('ERROR: '+str(exc))
    except (OSError, subprocess.SubprocessError):
        sys.exit('ERROR: 获取种子失败，请检查网址及网络后重试')
