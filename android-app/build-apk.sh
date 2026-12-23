#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

SERVER_URL="${1:-}"
if [ -n "$SERVER_URL" ]; then
  python3 - "$SERVER_URL" <<'PY'
import sys, xml.sax.saxutils as sax
from pathlib import Path

url = sys.argv[1].rstrip("/")
p = Path("app/src/main/res/values/strings.xml")
txt = p.read_text(encoding="utf-8")
import re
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

BUILD_TOOLS="/opt/android-sdk/build-tools/35.0.0"
ANDROID_JAR="/opt/android-sdk/platforms/android-35/android.jar"

AAPT2="$BUILD_TOOLS/aapt2"
D8="$BUILD_TOOLS/d8"
ZIPALIGN="$BUILD_TOOLS/zipalign"
APKSIGNER="$BUILD_TOOLS/apksigner"

rm -rf build
mkdir -p build/gen build/classes build/dex /home/antigravity/public/downloads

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
javac --release 11 -encoding UTF-8 \
  -cp "$ANDROID_JAR" \
  -d build/classes \
  build/gen/com/phonebridge/agent/R.java \
  app/src/main/java/com/phonebridge/agent/*.java

echo "[4/6] Converting bytecode to DEX with d8..."
"$D8" --lib "$ANDROID_JAR" --min-api 30 --output build/dex \
  build/classes/com/phonebridge/agent/*.class

python3 - <<'PY'
import zipfile
with zipfile.ZipFile("build/unaligned.apk", "a", compression=zipfile.ZIP_DEFLATED) as zf:
    zf.write("build/dex/classes.dex", "classes.dex")
PY

echo "[5/6] Aligning APK..."
"$ZIPALIGN" -f -p 4 build/unaligned.apk build/aligned.apk

if [ ! -f keystore.jks ]; then
  echo "Generating Android signing keystore..."
  keytool -genkeypair \
    -keystore keystore.jks \
    -alias phonebridge \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -storepass phonebridge123 \
    -keypass phonebridge123 \
    -dname "CN=PhoneBridge, OU=Mobile, O=PhoneBridge, L=Riyadh, S=Riyadh, C=SA"
fi

echo "[6/6] Signing APK (v1/v2/v3)..."
OUT_APK="/home/antigravity/public/downloads/phone-bridge.apk"
"$APKSIGNER" sign \
  --ks keystore.jks \
  --ks-key-alias phonebridge \
  --ks-pass pass:phonebridge123 \
  --key-pass pass:phonebridge123 \
  --out "$OUT_APK" \
  build/aligned.apk

"$APKSIGNER" verify --print-certs "$OUT_APK"
ls -lh "$OUT_APK"
echo "APK successfully built at $OUT_APK"
