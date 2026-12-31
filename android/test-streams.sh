#!/usr/bin/env bash
# Optional end-to-end tests of HTTP playlist resolution and ordered, decodable fragments.
# XG_MUX_APK=dist/xiugou-1.5.0.apk also checks the actual Android muxer on a running emulator.
set -euo pipefail
cd "$(dirname "$0")/.."
: "${ANDROID_JAR:?Set ANDROID_JAR to the Android 35 platform jar}"
test -f .deps/jcodec.jar || { echo "Build the APK first to install JCodec." >&2; exit 1; }
work=$(mktemp -d)
device_dir=
cleanup(){
  if [[ "$device_dir" =~ ^/data/local/tmp/xg-mux-[a-zA-Z0-9]+$ ]]; then
    adb shell rm -r "$device_dir"
  fi
  rm -r -- "$work"
}
trap cleanup EXIT
mkdir -p "$work/classes" "$work/fixtures"/{dash,list}
javac --release 8 -cp "$ANDROID_JAR:$PWD/.deps/jcodec.jar" -d "$work/classes" \
  android/src/{AdaptiveMedia,StreamManifest,StreamMuxer,Mp4Timing,TsMp4,Transfer,DownloadName}.java android/tests/AdaptiveMediaTest.java
if [[ -n "${XG_MUX_APK:-}" ]]; then
  test -s "$XG_MUX_APK"
  test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
  device_dir=$(adb shell mktemp -d /data/local/tmp/xg-mux-XXXXXXXX | tr -d '\r')
  [[ "$device_dir" =~ ^/data/local/tmp/xg-mux-[a-zA-Z0-9]+$ ]]
  javac --release 8 -cp "$ANDROID_JAR:$work/classes" -d "$work" android/tests/DeviceMuxTest.java
  compiler=(d8)
  if [[ -n "${R8_JAR:-}" ]]; then compiler=(java -cp "$R8_JAR" com.android.tools.r8.D8); fi
  "${compiler[@]}" --min-api 29 --lib "$ANDROID_JAR" --output "$work/runner.jar" \
    "$work/io/github/spinor001/xiugou/DeviceMuxTest.class"
  adb push "$work/runner.jar" "$device_dir/runner.jar"
  adb push "$XG_MUX_APK" "$device_dir/test.apk"
  adb shell chmod 444 "$device_dir/runner.jar" "$device_dir/test.apk"
fi
(
  cd "$work/fixtures"
  ffmpeg -nostdin -v error -f lavfi -i testsrc2=size=320x180:rate=24 \
    -f lavfi -i sine=frequency=440:sample_rate=48000 -t 6 -pix_fmt yuv420p \
    -c:v libx264 -threads 2 -preset ultrafast -g 48 -keyint_min 48 -sc_threshold 0 \
    -c:a aac -b:a 96k -movflags +faststart source.mp4
  copy=(ffmpeg -nostdin -v error -i source.mp4 -c copy)
  hls=("${copy[@]}" -hls_time 2 -hls_playlist_type vod)
  "${hls[@]}" -hls_segment_filename 'seg%d.ts' vod.m3u8
  "${hls[@]}" -hls_segment_type fmp4 -hls_segment_filename 'frag%d.m4s' frag.m3u8
  "${hls[@]}" -hls_flags single_file range.m3u8
  "${hls[@]}" -map 0:v:0 video.m3u8
  "${hls[@]}" -map 0:a:0 audio.m3u8
  "${copy[@]}" -f dash -seg_duration 2 dash/index.mpd
  "${copy[@]}" -f dash -seg_duration 2 -use_template 0 -use_timeline 0 list/index.mpd
  mkdir -p bframes/dash
  ffmpeg -nostdin -v error -f lavfi -i testsrc2=size=320x180:rate=24 \
    -itsoffset 0.35 -f lavfi -i sine=frequency=440:sample_rate=48000 -t 6 -pix_fmt yuv420p \
    -c:v libx264 -threads 2 -preset medium -bf 3 -g 48 -keyint_min 48 -sc_threshold 0 \
    -c:a aac -b:a 96k -movflags +faststart bframes/b.mp4
  ffmpeg -nostdin -v error -i bframes/b.mp4 -c copy -hls_time 2 -hls_playlist_type vod bframes/b.m3u8
  ffmpeg -nostdin -v error -i bframes/b.mp4 -c copy -f dash -seg_duration 2 bframes/dash/bdash.mpd
  cat >master.m3u8 <<'PLAYLIST'
#EXTM3U
#EXT-X-STREAM-INF:BANDWIDTH=240000
none.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=1600000,CODECS="avc1.42C01E,mp4a.40.2",RESOLUTION=320x180
vod.m3u8
PLAYLIST
  cat >split.m3u8 <<'PLAYLIST'
#EXTM3U
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",URI="audio.m3u8",DEFAULT=YES,NAME="Audio"
#EXT-X-STREAM-INF:BANDWIDTH=1600000,CODECS="avc1.42C01E,mp4a.40.2",AUDIO="a"
video.m3u8
PLAYLIST
  cat >base.mpd <<'PLAYLIST'
<MPD type="static" mediaPresentationDuration="PT6S">
  <Period><AdaptationSet contentType="video">
    <Representation id="v" bandwidth="1600000" mimeType="video/mp4">
      <BaseURL>source.mp4</BaseURL><SegmentBase/>
    </Representation>
  </AdaptationSet></Period>
</MPD>
PLAYLIST
)
java -cp "$work/classes:$ANDROID_JAR:$PWD/.deps/jcodec.jar" io.github.spinor001.xiugou.AdaptiveMediaTest "$work/fixtures" "$device_dir"
