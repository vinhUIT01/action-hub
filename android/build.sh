#!/bin/bash
# Manual build: aapt2 + javac + d8 + zipalign + apksigner. No Gradle.
# Usage: ./build.sh
set -euo pipefail
cd "$(dirname "$0")"
# shellcheck source=android-env.sh
. ./android-env.sh
mkdir -p build/gen build/classes build/dex
rm -rf build/gen/* build/classes/* build/dex/*
$BT/aapt2 compile --dir res -o build/res.zip
$BT/aapt2 link -o build/base.apk -I "$AJAR" --manifest AndroidManifest.xml \
  --java build/gen --min-sdk-version 29 --target-sdk-version 34 \
  --version-code 1 --version-name 1.0 build/res.zip
find src build/gen -name '*.java' > build/sources.txt
javac -source 17 -target 17 -Xlint:all -cp "$AJAR" -d build/classes @build/sources.txt
$BT/d8 --lib "$AJAR" --min-api 29 --output build/dex $(find build/classes -name '*.class')
cp build/base.apk build/unsigned.apk
(cd build/dex && zip -q ../unsigned.apk classes.dex)
$BT/zipalign -f 4 build/unsigned.apk build/aligned.apk
# Signing password from environment or local .env (gitignored), never in repo.
if [ -f .env ]; then set -a; . ./.env; set +a; fi
if [ ! -f keystore.jks ]; then
  KEYSTORE_PASS=${KEYSTORE_PASS:-$(head -c 24 /dev/urandom | base64 | tr -d '/+=' | head -c 24)}
  echo "KEYSTORE_PASS=$KEYSTORE_PASS" > .env
  chmod 600 .env
  keytool -genkeypair -keystore keystore.jks -alias actionhub -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass "$KEYSTORE_PASS" -keypass "$KEYSTORE_PASS" \
    -dname "CN=ACTION Hub, C=VN" >/dev/null 2>&1
fi
: "${KEYSTORE_PASS:?Set KEYSTORE_PASS or create .env (see .env.example)}"
OUT=ActionHub.apk
$BT/apksigner sign --ks keystore.jks --ks-pass "pass:$KEYSTORE_PASS" \
  --key-pass "pass:$KEYSTORE_PASS" --out "$OUT" build/aligned.apk
$BT/apksigner verify --print-certs "$OUT" | head -3
ls -la "$OUT"
if command -v sha256sum >/dev/null 2>&1; then sha256sum "$OUT";
elif command -v shasum >/dev/null 2>&1; then shasum -a 256 "$OUT"; fi
