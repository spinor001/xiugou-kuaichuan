# Called by build.sh and test.sh after they have created a private work directory.
# The core Java binding only touches the native libraries. No AndroidX display
# casting helper, VLCVideoLayout, or remote playlist scripts are used.
vlc_aar="$PWD/.deps/lt/libvlc-all-3.7.8.aar"
vlc_hash=ee3392ee90b8dc36bee683191aed1c77a250e8329b8688630d05f8f9486ed726
if ! echo "$vlc_hash  $vlc_aar" | sha256sum -c --status; then
  mkdir -p "$PWD/.deps/lt"
  curl --retry 3 -fsSL https://repo.maven.apache.org/maven2/org/videolan/android/libvlc-all/3.7.8/libvlc-all-3.7.8.aar -o "$work/vlc.aar"
  echo "$vlc_hash  $work/vlc.aar" | sha256sum -c
  mv "$work/vlc.aar" "$vlc_aar"
fi
vlc="$work/libvlc.jar"
unzip -p "$vlc_aar" classes.jar >"$vlc"
