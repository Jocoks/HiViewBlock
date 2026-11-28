#!/bin/sh
# HiViewBlock build script (no Gradle required).
#
# Required environment variables:
#   ANDROID_JAR     - Android platform android.jar (API 36 recommended)
#   D8_JAR          - d8.jar from Android build-tools
#   XPOSED_API_JAR  - libxposed-api.jar (API 102) from LSPosed
#
# Optional:
#   AAPT2           - aapt2 binary (default: aapt2 from PATH)
#   KEYSTORE        - keystore used to sign the APK (keystore must have alias/key password
#                     "android" and alias "androiddebugkey", or pass KEYSTORE_* variables)
#
# Usage:
#   ANDROID_JAR=... D8_JAR=... XPOSED_API_JAR=... ./build.sh
#   ANDROID_JAR=... D8_JAR=... XPOSED_API_JAR=... KEYSTORE=debug.keystore ./build.sh --sign
set -e

ROOT=$(cd "$(dirname "$0")" && pwd)
BUILD="$ROOT/build"

AAPT2="${AAPT2:-aapt2}"
: "${ANDROID_JAR:?set ANDROID_JAR to platforms/android-XX/android.jar}"
: "${D8_JAR:?set D8_JAR to build-tools/XX/lib/d8.jar}"
: "${XPOSED_API_JAR:?set XPOSED_API_JAR to libxposed-api.jar (API 102)}"

rm -rf "$BUILD"
mkdir -p "$BUILD/classes" "$BUILD/dex"

echo "[1/5] javac"
javac -source 8 -target 8 -nowarn \
    -classpath "$ANDROID_JAR:$XPOSED_API_JAR" \
    -d "$BUILD/classes" \
    $(find "$ROOT/src" -name '*.java')

echo "[2/5] d8 -> classes.dex"
java -cp "$D8_JAR" com.android.tools.r8.D8 \
    --lib "$ANDROID_JAR" --min-api 29 \
    --output "$BUILD/dex" \
    $(find "$BUILD/classes" -name '*.class')

echo "[3/5] aapt2 compile"
"$AAPT2" compile --dir "$ROOT/res" -o "$BUILD/res.zip"

echo "[4/5] aapt2 link"
"$AAPT2" link \
    -o "$BUILD/base.apk" \
    -I "$ANDROID_JAR" \
    --manifest "$ROOT/AndroidManifest.xml" \
    "$BUILD/res.zip"

echo "[5/5] pack"
python3 "$ROOT/scripts/pack.py" "$BUILD/base.apk" "$BUILD/HiViewBlock-unsigned.apk" \
    "$BUILD/dex/classes.dex" "$ROOT/meta"

if [ "${1:-}" = "--sign" ]; then
    : "${KEYSTORE:?set KEYSTORE to sign the APK}"
    echo "[sign] apksigner"
    cp "$BUILD/HiViewBlock-unsigned.apk" "$BUILD/HiViewBlock.apk"
    apksigner sign \
        --ks "$KEYSTORE" --ks-pass "pass:${KEYSTORE_PASS:-android}" \
        --key-pass "pass:${KEY_PASS:-android}" --ks-key-alias "${KEY_ALIAS:-androiddebugkey}" \
        --min-sdk-version 29 --v1-signing-enabled true --v2-signing-enabled true \
        "$BUILD/HiViewBlock.apk"
    ls -l "$BUILD/HiViewBlock.apk"
fi

ls -l "$BUILD/HiViewBlock-unsigned.apk"
echo "OK"
