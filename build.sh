#!/usr/bin/env bash
# Builds Phone Whisperer without the Android SDK, using Debian/Ubuntu packages:
#   sudo apt-get install -y aapt dalvik-exchange zipalign apksigner openjdk-17-jdk-headless unzip zip curl
# The Android API jar (Robolectric android-all) and ONNX Runtime come from Maven Central.
# Output: dist/PhoneWhisperer.apk
set -euo pipefail
cd "$(dirname "$0")"
ROOT="$PWD"
CACHE="${PW_CACHE:-$ROOT/.cache}"
OUT="$ROOT/build"
APP="$ROOT/app/src/main"
mkdir -p "$CACHE" "$ROOT/dist"
rm -rf "$OUT"; mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/apk/lib/arm64-v8a"

MAVEN=https://repo1.maven.org/maven2
AALL="$CACHE/android-all-14.jar"
# ONNX Runtime 1.20.0: the last release whose Java classes target Java 8. We rebuild its Java side from
# the published sources with its four lambdas rewritten (tools/patch_ort.py), because dx can't desugar them.
ORT_V=1.20.0
ORT_AAR="$CACHE/onnxruntime-android-$ORT_V.aar"
ORT_SRC="$CACHE/onnxruntime-android-$ORT_V-sources.jar"
[ -s "$AALL" ] || curl -fL -o "$AALL" "$MAVEN/org/robolectric/android-all/14-robolectric-10818077/android-all-14-robolectric-10818077.jar"
[ -s "$ORT_AAR" ] || curl -fL -o "$ORT_AAR" "$MAVEN/com/microsoft/onnxruntime/onnxruntime-android/$ORT_V/onnxruntime-android-$ORT_V.aar"
[ -s "$ORT_SRC" ] || curl -fL -o "$ORT_SRC" "$MAVEN/com/microsoft/onnxruntime/onnxruntime-android/$ORT_V/onnxruntime-android-$ORT_V-sources.jar"
rm -rf "$CACHE/ort"; mkdir -p "$CACHE/ort/aar" "$CACHE/ort/src" "$CACHE/ort/classes"
unzip -q "$ORT_AAR" -d "$CACHE/ort/aar"
unzip -q "$ORT_SRC" -d "$CACHE/ort/src"
python3 -I "$ROOT/tools/patch_ort.py" "$CACHE/ort/src"
echo "== onnxruntime java"
javac -encoding UTF-8 --release 8 -nowarn -Xlint:-options -cp "$AALL" -d "$CACHE/ort/classes" $(find "$CACHE/ort/src" -name '*.java')
(cd "$CACHE/ort/classes" && unzip -q -o "$CACHE/ort/aar/classes.jar" ai/onnxruntime/BuildConfig.class)

echo "== resources"
sed 's#<manifest #<manifest package="com.phonewhisperer" #' "$APP/AndroidManifest.xml" > "$OUT/AndroidManifest.xml"
aapt package -f -M "$OUT/AndroidManifest.xml" -S "$APP/res" -I "$AALL" -J "$OUT/gen" -F "$OUT/res.apk"

echo "== java"
CP="$AALL:$CACHE/ort/classes"
find "$APP/java" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
javac -encoding UTF-8 --release 8 -nowarn -Xlint:-options -cp "$CP" -d "$OUT/classes" @"$OUT/sources.txt"
if javap -c -p $(find "$OUT/classes" "$CACHE/ort/classes" -name '*.class') | grep -q invokedynamic; then
  echo "error: lambdas or string concat indy found; dx can't handle them" >&2; exit 1
fi

echo "== dex"
dalvik-exchange --dex --min-sdk-version=26 --output="$OUT/classes.dex" "$OUT/classes" "$CACHE/ort/classes"

echo "== package"
cp "$OUT/res.apk" "$OUT/unsigned.apk"
cp "$OUT/classes.dex" "$OUT/apk/"
cp "$CACHE/ort/aar/jni/arm64-v8a/"*.so "$OUT/apk/lib/arm64-v8a/"
(cd "$OUT/apk" && zip -q -r "$OUT/unsigned.apk" classes.dex && zip -q -0 -r "$OUT/unsigned.apk" lib)
zipalign -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "== sign"
KS="${PW_KEYSTORE:-$ROOT/.keystore/pw.jks}"
if [ ! -s "$KS" ]; then
  mkdir -p "$(dirname "$KS")"
  keytool -genkeypair -keystore "$KS" -storepass phonewhisperer -keypass phonewhisperer -alias pw \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Phone Whisperer" >/dev/null 2>&1
fi
apksigner sign --ks "$KS" --ks-pass pass:"${PW_KS_PASS:-phonewhisperer}" --ks-key-alias pw \
  --out "$ROOT/dist/PhoneWhisperer.apk" "$OUT/aligned.apk"
apksigner verify --print-certs "$ROOT/dist/PhoneWhisperer.apk" | head -3
ls -la "$ROOT/dist/PhoneWhisperer.apk"
