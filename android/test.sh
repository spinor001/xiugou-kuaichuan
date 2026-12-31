#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")/.."
mkdir -p .deps
if [ ! -e .deps/json.jar ]; then
  curl -fsSL https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar -o .deps/json.jar
fi
echo '3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed  .deps/json.jar' | sha256sum -c
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
source android/libvlc.sh
cp="$vlc:.deps/lt/libtorrent4j-2.1.0-39.jar:.deps/json.jar:.deps/jcodec.jar:$ANDROID_JAR"
javac --release 8 -cp "$cp" -d "$work" android/src/*.java android/tests/*.java
java -cp "$work:$cp" io.github.spinor001.xiugou.XMediaTest "$@"
java -cp "$work:$cp" io.github.spinor001.xiugou.GifCopyTest
java -cp "$work:$cp" io.github.spinor001.xiugou.SwarmTest
java -cp "$work:$cp" io.github.spinor001.xiugou.DownloadNameTest
java -cp "$work:$cp" io.github.spinor001.xiugou.DownloadPolicyTest
java -cp "$work:$cp" io.github.spinor001.xiugou.LibraryIndexTest
java -cp "$work:$cp" io.github.spinor001.xiugou.TransferTest
if [[ -f .deps/lt/lib/x86_64/libtorrent4j.so && "$(uname -sm)" == "Linux x86_64" ]]; then
  java -Djava.library.path=.deps/lt/lib/x86_64 -cp "$work:$cp" io.github.spinor001.xiugou.BtStreamTest --native
else
  java -cp "$work:$cp" io.github.spinor001.xiugou.BtStreamTest
fi
java -cp "$work:$cp" io.github.spinor001.xiugou.AdaptiveMediaTest
java -cp "$work:$cp" io.github.spinor001.xiugou.CaptionTrackTest
