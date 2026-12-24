#!/usr/bin/env bash
# Builds PhoneBridge.apk (including the embedded ADB Wireless engine) with
# aapt2 + javac + d8 + zipalign + apksigner. No Gradle, no external Java
# dependencies: the ADB engine is pure Java on top of platform TLS.
#
# Usage:
#   bash android-app/build-apk.sh ["https://YOUR_SERVER_URL"]
#
# Environment:
#   ANDROID_SDK_ROOT / ANDROID_HOME   SDK location (default: ~/workspace/android-sdk,
#                                     then /opt/android-sdk)
#   BUILD_TOOLS_VERSION               default 35.0.0
#   ANDROID_PLATFORM                  default android-35
#   OUT_APK                           default <repo>/public/downloads/phone-bridge.apk
#   KEYSTORE_PATH / KEYSTORE_PASS / KEY_ALIAS / KEY_PASS
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
cd "$SCRIPT_DIR"

SERVER_URL="${1:-}"
if [ -n "$SERVER_URL" ]; then
  python3 - "$SERVER_URL" <<'PY'
import re
import sys
import xml.sax.saxutils as sax
from pathlib import Path

url = sys.argv[1].rstrip("/")
p = Path("app/src/main/res/values/strings.xml")
txt = p.read_text(encoding="utf-8")
escaped = sax.escape(url)
txt = re.sub(
    r'(<string name="default_server_url">).*?(</string>)',
    rf'\g<1>{escaped}\g<2>',
    txt,
    flags=re.DOTALL,
)
p.write_text(txt, encoding="utf-8")
print(f"Configured default_server_url -> {url}")
PY
fi

SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
if [ -z "$SDK_ROOT" ]; then
  if [ -d "$HOME/workspace/android-sdk" ]; then
    SDK_ROOT="$HOME/workspace/android-sdk"
  elif [ -d "/opt/android-sdk" ]; then
    SDK_ROOT="/opt/android-sdk"
  else
    SDK_ROOT="$HOME/workspace/android-sdk"
  fi
fi
BUILD_TOOLS_VERSION="${BUILD_TOOLS_VERSION:-35.0.0}"
ANDROID_PLATFORM="${ANDROID_PLATFORM:-android-35}"
BUILD_TOOLS="$SDK_ROOT/build-tools/$BUILD_TOOLS_VERSION"
ANDROID_JAR="$SDK_ROOT/platforms/$ANDROID_PLATFORM/android.jar"

AAPT2="$BUILD_TOOLS/aapt2"
D8="$BUILD_TOOLS/d8"
ZIPALIGN="$BUILD_TOOLS/zipalign"
APKSIGNER="$BUILD_TOOLS/apksigner"

for tool in "$AAPT2" "$D8" "$ZIPALIGN" "$APKSIGNER" "$ANDROID_JAR"; do
  if [ ! -e "$tool" ]; then
    echo "Missing build tool: $tool" >&2
    echo "Install Android SDK build-tools $BUILD_TOOLS_VERSION and platform $ANDROID_PLATFORM under $SDK_ROOT" >&2
    exit 1
  fi
done
command -v javac >/dev/null || { echo "javac not found (install JDK 17+)" >&2; exit 1; }
command -v keytool >/dev/null || { echo "keytool not found (install JDK 17+)" >&2; exit 1; }

OUT_APK="${OUT_APK:-$REPO_DIR/public/downloads/phone-bridge.apk}"
KEYSTORE_PATH="${KEYSTORE_PATH:-$SCRIPT_DIR/keystore.jks}"
KEYSTORE_PASS="${KEYSTORE_PASS:-phonebridge123}"
KEY_ALIAS="${KEY_ALIAS:-phonebridge}"
KEY_PASS="${KEY_PASS:-$KEYSTORE_PASS}"

rm -rf build
mkdir -p build/gen build/classes build/dex "$(dirname "$OUT_APK")"

echo "[1/6] Compiling Android resources with aapt2..."
"$AAPT2" compile --dir app/src/main/res -o build/res.zip

echo "[2/6] Linking manifest and resources..."
"$AAPT2" link \
  -o build/unaligned.apk \
  -I "$ANDROID_JAR" \
  --manifest app/src/main/AndroidManifest.xml \
  --java build/gen \
  --auto-add-overlay \
  build/res.zip

echo "[3/6] Compiling Java sources..."
# shellcheck disable=SC2046
javac --release 11 -encoding UTF-8 \
  -cp "$ANDROID_JAR" \
  -d build/classes \
  build/gen/com/phonebridge/agent/R.java \
  app/src/main/java/com/phonebridge/agent/*.java

echo "[4/6] Converting bytecode to DEX with d8..."
# shellcheck disable=SC2046
"$D8" --lib "$ANDROID_JAR" --min-api 30 --output build/dex \
  $(find build/classes -name '*.class' | sort)

python3 - <<'PY'
import zipfile

with zipfile.ZipFile("build/unaligned.apk", "a", compression=zipfile.ZIP_DEFLATED) as zf:
    zf.write("build/dex/classes.dex", "classes.dex")
PY

echo "[5/6] Aligning APK..."
"$ZIPALIGN" -f -p 4 build/unaligned.apk build/aligned.apk

if [ ! -f "$KEYSTORE_PATH" ]; then
  echo "Generating Android signing keystore at $KEYSTORE_PATH ..."
  keytool -genkeypair \
    -keystore "$KEYSTORE_PATH" \
    -alias "$KEY_ALIAS" \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -storepass "$KEYSTORE_PASS" \
    -keypass "$KEY_PASS" \
    -dname "CN=PhoneBridge, OU=Mobile, O=PhoneBridge, L=Riyadh, S=Riyadh, C=SA"
fi

echo "[6/6] Signing APK (v1/v2/v3)..."
"$APKSIGNER" sign \
  --ks "$KEYSTORE_PATH" \
  --ks-key-alias "$KEY_ALIAS" \
  --ks-pass "pass:$KEYSTORE_PASS" \
  --key-pass "pass:$KEY_PASS" \
  --out "$OUT_APK" \
  build/aligned.apk

"$APKSIGNER" verify --print-certs "$OUT_APK"
ls -lh "$OUT_APK"
echo "APK successfully built at $OUT_APK"
