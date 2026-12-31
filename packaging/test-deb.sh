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
test -s "$app/bt_catalog.py"
test -s "$app/http_transfer.py"
for module in bt_stream.py bt_proxy.py media_player.py; do test -s "$app/$module"; done
cp test_bt_proxy.py test_bt_stream.py test_player.py test_download.py test_x_media.py test_magnet.py test_http_transfer.py test_v130.py "$tmp/"
cd "$tmp"
export PYTHONPATH="$app" PYTHONNOUSERSITE=1 PYTHONDONTWRITEBYTECODE=1
"$app/bin/python3.12" -m unittest -v test_download test_x_media test_magnet test_http_transfer test_v130 test_bt_proxy test_bt_stream test_player
