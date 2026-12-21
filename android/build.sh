#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")/.."
out="$PWD/dist"
mkdir -p "$out"
work=$(mktemp -d)
mkdir "$work/classes"
apk="$out/xiugou-1.0.0.apk"
keys="${XG_KEYS:-$HOME/.config/xiugou-signing}"
mkdir -p -m 700 "$keys"
if [[ ! -e "$keys/release.p12" && ! -e "$keys/password" ]]; then
 (umask 077
 openssl rand -hex 32 > "$keys/password"
 keytool -genkeypair -keystore "$keys/release.p12" -storepass:file "$keys/password" -alias xiugou -keyalg RSA -keysize 3072 -validity 10000 -dname CN=Xiugou)
fi
javac --release 8 -encoding UTF-8 -classpath "$ANDROID_JAR" -d "$work/classes" android/src/*.java
jar cf "$work/app.jar" -C "$work/classes" .
if [[ -n "${R8_JAR:-}" ]]; then
 java -cp "$R8_JAR" com.android.tools.r8.D8 --min-api 29 --lib "$ANDROID_JAR" --output "$work" "$work/app.jar"
else
 d8 --min-api 29 --lib "$ANDROID_JAR" --output "$work" "$work/app.jar"
fi
aapt2 compile --dir android/res -o "$work/res.zip"
aapt2 link -I "$ANDROID_JAR" --manifest android/AndroidManifest.xml -o "$work/base.apk" "$work/res.zip"
(cd "$work" && zip -q base.apk classes.dex)
zipalign -f 4 "$work/base.apk" "$work/aligned.apk"
signer=(apksigner)
if [[ -n "${SIGN_JARS:-}" ]]; then signer=(java -cp "$SIGN_JARS" com.android.apksigner.ApkSignerTool); fi
"${signer[@]}" sign --ks "$keys/release.p12" --ks-pass "file:$keys/password" --out "$apk" "$work/aligned.apk"
"${signer[@]}" verify --verbose --print-certs "$apk"
(cd "$out" && sha256sum xiugou-1.0.0.apk > SHA256SUMS)
