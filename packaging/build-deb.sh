#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
export PYTHONPATH="" PYTHONNOUSERSITE=1
name=xiugou-kuaichuan
tag=${1:-v0.0.0-dev.$(git rev-parse --short HEAD)}
if [[ ! $tag =~ ^v?([0-9]+\.[0-9]+\.[0-9]+)(-[A-Za-z0-9][A-Za-z0-9.-]*)?$ ]]; then
    echo "Expected a version such as v1.2.0 or v1.2.0-rc.1" >&2
    exit 2
fi
version=${tag#v}
version=${version/-/\~}-1
SOURCE_DATE_EPOCH=$(git log -1 --format=%ct)
export SOURCE_DATE_EPOCH
diff -u <(cat requirements.txt requirements-bt.txt) <(cut -d' ' -f1 packaging/requirements-amd64.txt)
py=$(dirname "$(dirname "$(uv python find --system --managed-python 3.12.16)")")
test "$(dpkg --print-architecture)" = amd64
root=$(mktemp -d)
trap 'rm -rf "$root"' EXIT
app=$root/usr/lib/$name
dest=$app/lib/python3.12/site-packages
mkdir -p "$root/DEBIAN" "$app/bin" "$dest" dist/linux
uv pip install --python "$py/bin/python3.12" --target "$dest" \
    --only-binary :all: --require-hashes -r packaging/requirements-amd64.txt
rm -rf "$dest/bin" "$dest"/imageio_ffmpeg/binaries/ffmpeg-linux-*
install -m755 "$py/bin/python3.12" "$app/bin/"
tar -C "$py/lib" --exclude=site-packages --exclude=__pycache__ --exclude=ensurepip -cf - python3.12 | tar -C "$app/lib" -xf -
install -m644 app.py index.html dashboard.css dashboard.js download_library.py x_download.py bt_bootstrap.py bt_catalog.py bt_stream.py bt_proxy.py media_player.py http_transfer.py "$app/"
install -Dm755 packaging/$name "$root/usr/bin/$name"
install -Dm644 packaging/$name.desktop "$root/usr/share/applications/$name.desktop"
install -Dm644 packaging/$name.service "$root/usr/lib/systemd/user/$name.service"
desktop-file-validate "$root/usr/share/applications/$name.desktop"
chmod -R go-w "$root/usr"
"$app/bin/python3.12" -IB -c 'import libtorrent, yt_dlp, aria2c, imageio_ffmpeg, ssl, subprocess; subprocess.check_call([str(aria2c.ARIA2C),"--version"],stdout=subprocess.DEVNULL); print(ssl.OPENSSL_VERSION)'
cat > "$root/DEBIAN/control" <<CONTROL
Package: $name
Version: $version
Section: net
Priority: optional
Architecture: amd64
Maintainer: spinor001 <spinor001@users.noreply.github.com>
Installed-Size: $(du -sk "$root/usr" | cut -f1)
Depends: libc6 (>= 2.35), ca-certificates, systemd, systemd-sysv, curl, xdg-utils, libglib2.0-bin, ffmpeg, libnotify-bin, mpv, zenity, libstdc++6, libgcc-s1
Homepage: https://github.com/spinor001/xiugou-kuaichuan
Description: 修狗快传 - local desktop download manager
 Desktop download manager with aria2, yt-dlp, libtorrent and mpv.
CONTROL
out="$name-$tag-amd64.deb"
dpkg-deb --root-owner-group -Zzstd -z8 --build "$root" "dist/linux/$out"
(cd dist/linux && sha256sum "$out" > SHA256SUMS-linux)
