#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
(cd dist/linux && sha256sum -c SHA256SUMS-linux)
deb="dist/linux/xiugou-kuaichuan-$1-amd64.deb"
dpkg-deb -x "$deb" "$tmp"
app=$tmp/usr/lib/xiugou-kuaichuan
test -x "$tmp/usr/bin/xiugou-kuaichuan"
test -s "$app/index.html"
test -s "$app/x_download.py"
test -s "$app/bt_bootstrap.py"
cp test_download.py test_x_media.py test_magnet.py "$tmp/"
cd "$tmp"
export PYTHONPATH="$app" PYTHONNOUSERSITE=1 PYTHONDONTWRITEBYTECODE=1
"$app/bin/python3.12" -m unittest -v test_download test_x_media test_magnet
