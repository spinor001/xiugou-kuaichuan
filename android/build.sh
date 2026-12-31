#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")/.."
out="$PWD/dist"
mkdir -p "$out"
work=$(mktemp -d)
mkdir "$work/classes"
trap 'rm -rf "$work"' EXIT
manifest=android/AndroidManifest.xml
version=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$manifest")
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo '版本号无效' >&2; exit 1; }
apk="$out/xiugou-$version.apk"
keys="${XG_KEYS:-$HOME/.config/xiugou-signing}"
if [[ "${1:-}" == --media ]]; then
  apk="$out/xiugou-media-$version.apk"
  keys="${XG_MEDIA_KEYS:-$HOME/.config/xiugou-media-signing}"
  manifest="$work/AndroidManifest.xml"
  sed 's/package="io.github.spinor001.xiugou"/package="io.github.spinor001.xiugou.media"/;s/android:label="修狗快传"/android:label="修狗快传·媒体"/' android/AndroidManifest.xml >"$manifest"
elif [[ ! -e "$keys/release.p12" || ! -e "$keys/password" ]]; then
  echo "缺少正式版原签名，请恢复原密钥或用 --media 构建可共存版" >&2
  exit 1
fi
mkdir -p -m 700 "$keys"
if [[ ! -e "$keys/release.p12" && ! -e "$keys/password" ]]; then
 (umask 077
 openssl rand -hex 32 > "$keys/password"
 keytool -genkeypair -keystore "$keys/release.p12" -storepass:file "$keys/password" -alias xiugou -keyalg RSA -keysize 3072 -validity 10000 -dname CN=Xiugou)
fi
deps="$PWD/.deps/lt"
mkdir -p "$deps"
while read -r expected file; do
 if ! echo "$expected  $deps/$file" | sha256sum -c --status; then
   curl --retry 3 -fsSL "https://repo.maven.apache.org/maven2/org/libtorrent4j/${file%-2.1*}/2.1.0-39/$file" -o "$deps/$file"
   echo "$expected  $deps/$file" | sha256sum -c
 fi
done < android/checksums
for file in "$deps"/libtorrent4j-android-*-2.1.0-39.jar; do unzip -oq "$file" 'lib/*/*.so' -d "$work"; done
lt="$deps/libtorrent4j-2.1.0-39.jar"
jc="$PWD/.deps/jcodec.jar"
if ! echo "890329dad124e8b739c1d6602a59a53c8a474daddff265c2561e21c498496c81  $jc" | sha256sum -c --status; then
  curl --retry 3 -fsSL https://repo.maven.apache.org/maven2/org/jcodec/jcodec/0.2.5/jcodec-0.2.5.jar -o "$jc"
  echo "890329dad124e8b739c1d6602a59a53c8a474daddff265c2561e21c498496c81  $jc" | sha256sum -c
fi
source android/libvlc.sh
unzip -oq "$vlc_aar" 'jni/*/*.so' -d "$work"
for abi in arm64-v8a armeabi-v7a x86 x86_64; do
  cp "$work/jni/$abi/"*.so "$work/lib/$abi/"
done
javac --release 8 -encoding UTF-8 -classpath "$ANDROID_JAR:$lt:$jc:$vlc" -d "$work/classes" android/src/*.java
jar cf "$work/app.jar" -C "$work/classes" .
if [[ -n "${R8_JAR:-}" ]]; then
 java -cp "$R8_JAR" com.android.tools.r8.D8 --min-api 29 --lib "$ANDROID_JAR" --output "$work" "$work/app.jar" "$lt" "$jc" "$vlc"
else
 d8 --min-api 29 --lib "$ANDROID_JAR" --output "$work" "$work/app.jar" "$lt" "$jc" "$vlc"
fi
aapt2 compile --dir android/res -o "$work/res.zip"
aapt2 link -A android/assets -I "$ANDROID_JAR" --manifest "$manifest" -o "$work/base.apk" "$work/res.zip"
(cd "$work" && zip -q base.apk classes*.dex lib/*/*.so)
zipalign -f 4 "$work/base.apk" "$work/aligned.apk"
signer=(apksigner)
if [[ -n "${SIGN_JARS:-}" ]]; then signer=(java -cp "$SIGN_JARS" com.android.apksigner.ApkSignerTool); fi
"${signer[@]}" sign --ks "$keys/release.p12" --ks-pass "file:$keys/password" --out "$apk" "$work/aligned.apk"
"${signer[@]}" verify --verbose --print-certs "$apk"
(cd "$out" && sha256sum "$(basename "$apk")" > "$(basename "$apk").sha256")
