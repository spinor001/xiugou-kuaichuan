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
for module in bt_stream.py bt_proxy.py media_player.py download_library.py dashboard.css dashboard.js; do
  test -s "$app/$module"
done
cp test_*.py "$tmp/"
cd "$tmp"
export PYTHONPATH="$app" PYTHONNOUSERSITE=1 PYTHONDONTWRITEBYTECODE=1
"$app/bin/python3.12" -m unittest discover -v -p 'test_*.py'
