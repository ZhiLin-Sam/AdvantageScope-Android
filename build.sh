#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
ANDROID_HOME="${ANDROID_HOME:-/home/sam/android-sdk}"
BUILD_TOOLS="${BUILD_TOOLS:-$ANDROID_HOME/build-tools/35.0.0}"
PLATFORM_JAR="${PLATFORM_JAR:-$ANDROID_HOME/platforms/android-35/android.jar}"
LAMBDA_STUBS="$BUILD_TOOLS/core-lambda-stubs.jar"
OUT_DIR="$ROOT/build"
APK_NAME="${APK_NAME:-AdvantageScope-27.0.0-beta-1-android.apk}"
KEYSTORE="${KEYSTORE:-$ROOT/debug.keystore}"

if [ ! -f "$PLATFORM_JAR" ]; then
  echo "Android platform jar not found: $PLATFORM_JAR" >&2
  exit 1
fi

# Bundle the compiled AdvantageScope Lite web distribution.
if [ -n "${ASCOPE_LITE_STATIC:-}" ]; then
  if [ ! -f "$ASCOPE_LITE_STATIC/index.html" ]; then
    echo "Invalid ASCOPE_LITE_STATIC: $ASCOPE_LITE_STATIC" >&2
    exit 1
  fi
  rm -rf "$ROOT/app/src/main/assets"
  mkdir -p "$ROOT/app/src/main/assets"
  cp -aL "$ASCOPE_LITE_STATIC"/. "$ROOT/app/src/main/assets/"
elif [ ! -f "$ROOT/app/src/main/assets/index.html" ]; then
  echo "No Lite assets found; set ASCOPE_LITE_STATIC=/path/to/AdvantageScope/lite/static" >&2
  exit 1
fi

rm -rf "$OUT_DIR"
mkdir -p "$OUT_DIR/gen" "$OUT_DIR/classes" "$OUT_DIR/dex"

AAPT2="$BUILD_TOOLS/aapt2"
"$AAPT2" compile --dir "$ROOT/app/src/main/res" -o "$OUT_DIR/res.zip"
"$AAPT2" link \
  -o "$OUT_DIR/base.apk" \
  --manifest "$ROOT/app/src/main/AndroidManifest.xml" \
  -I "$PLATFORM_JAR" \
  -R "$OUT_DIR/res.zip" \
  --auto-add-overlay \
  --java "$OUT_DIR/gen" \
  -A "$ROOT/app/src/main/assets"

find "$ROOT/app/src/main/java" "$OUT_DIR/gen" -name '*.java' > "$OUT_DIR/sources.txt"
BOOTCLASSPATH="$PLATFORM_JAR"
if [ -f "$LAMBDA_STUBS" ]; then
  BOOTCLASSPATH="$PLATFORM_JAR:$LAMBDA_STUBS"
fi
javac \
  -encoding UTF-8 \
  -source 8 \
  -target 8 \
  -Xlint:-options \
  -bootclasspath "$BOOTCLASSPATH" \
  -classpath "$BOOTCLASSPATH" \
  -d "$OUT_DIR/classes" \
  @"$OUT_DIR/sources.txt"

"$BUILD_TOOLS/d8" \
  --lib "$PLATFORM_JAR" \
  --min-api 26 \
  --output "$OUT_DIR/dex" \
  $(find "$OUT_DIR/classes" -name '*.class')

cp "$OUT_DIR/base.apk" "$OUT_DIR/unsigned.apk"
(cd "$OUT_DIR/dex" && zip -q -j "$OUT_DIR/unsigned.apk" classes.dex)
"$BUILD_TOOLS/zipalign" -f -p 4 "$OUT_DIR/unsigned.apk" "$OUT_DIR/aligned.apk"

if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair \
    -keystore "$KEYSTORE" \
    -storepass android \
    -keypass android \
    -alias androiddebugkey \
    -dname "CN=Android Debug,O=Android,C=US" \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 >/dev/null 2>&1
fi

"$BUILD_TOOLS/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-pass pass:android \
  --key-pass pass:android \
  --ks-key-alias androiddebugkey \
  --out "$OUT_DIR/$APK_NAME" \
  "$OUT_DIR/aligned.apk"

"$BUILD_TOOLS/apksigner" verify --verbose "$OUT_DIR/$APK_NAME"
ls -lh "$OUT_DIR/$APK_NAME"
