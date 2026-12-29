#!/bin/bash
# JVM unit tests + manifest/permission audit + APK integrity.
# Fails loudly on any problem. Run ./build.sh first.
set -euo pipefail
cd "$(dirname "$0")"
# shellcheck source=android-env.sh
. ./android-env.sh
APK=ActionHub.apk
[ -f "$APK" ] || { echo "FAIL: $APK missing, run ./build.sh first"; exit 1; }

echo "== unit tests =="
mkdir -p build/test-classes build/test-tls
# Self-signed cert (SAN 127.0.0.1 + ::1) for the WsClient loopback integration test.
if [ ! -f build/test-tls/server.jks ]; then
  keytool -genkeypair -keystore build/test-tls/server.jks -alias test \
    -keyalg RSA -keysize 2048 -validity 365 \
    -storepass testpass -keypass testpass \
    -dname "CN=127.0.0.1" -ext "SAN=ip:127.0.0.1,ip:::1" >/dev/null 2>&1
fi
javac -source 17 -target 17 -d build/test-classes \
  src/app/actionhub/WsFrame.java \
  src/app/actionhub/WsClient.java \
  src/app/actionhub/Json.java \
  src/app/actionhub/BackoffPolicy.java \
  src/app/actionhub/ConnectionStatus.java \
  test/ConnectionStatusTest.java \
  src/app/actionhub/DedupeStore.java \
  src/app/actionhub/HubUrl.java \
  src/app/actionhub/PingPolicy.java \
  src/app/actionhub/AlertHistory.java \
  src/app/actionhub/AlertTime.java \
  src/app/actionhub/NotifyLevel.java \
  test/TestMain.java
java -cp build/test-classes app.actionhub.ConnectionStatusTest
java -cp build/test-classes TestMain build/test-tls/server.jks testpass

echo "== manifest / permissions =="
$BT/aapt2 dump badging "$APK" | grep -E "package:|sdkVersion|targetSdk|uses-permission" || true
PERMS=$($BT/aapt2 dump permissions "$APK")
for p in INTERNET FOREGROUND_SERVICE FOREGROUND_SERVICE_REMOTE_MESSAGING \
         WAKE_LOCK ACCESS_NETWORK_STATE \
         POST_NOTIFICATIONS VIBRATE RECEIVE_BOOT_COMPLETED \
         REQUEST_IGNORE_BATTERY_OPTIMIZATIONS; do
  echo "$PERMS" | grep -q "android.permission.$p" \
    || { echo "FAIL: missing permission $p"; exit 1; }
done
echo "ok: required permissions present"
for p in FOREGROUND_SERVICE_SPECIAL_USE USE_FULL_SCREEN_INTENT \
         ACCESS_FINE_LOCATION READ_CONTACTS CAMERA RECORD_AUDIO; do
  if echo "$PERMS" | grep -q "android.permission.$p"; then
    echo "FAIL: unexpected permission $p"; exit 1
  fi
done
echo "ok: no specialUse / full-screen / location / contacts / camera / mic"
grep -q 'allowBackup="false"' AndroidManifest.xml || { echo "FAIL: allowBackup"; exit 1; }
grep -q 'debuggable="false"' AndroidManifest.xml || { echo "FAIL: debuggable"; exit 1; }
grep -q 'usesCleartextTraffic="false"' AndroidManifest.xml || { echo "FAIL: cleartext"; exit 1; }
grep -q 'foregroundServiceType="remoteMessaging"' AndroidManifest.xml || { echo "FAIL: FGS type"; exit 1; }
if grep -q 'PROPERTY_SPECIAL_USE_FGS_SUBTYPE' AndroidManifest.xml; then echo "FAIL: stale specialUse subtype"; exit 1; fi
echo "ok: allowBackup=false debuggable=false cleartext=false remoteMessaging"
echo "-- exported components --"
grep -B2 'exported="true"' AndroidManifest.xml | grep -E 'activity|receiver|android:name' || true

echo "== secret / hardcode audit =="
# No bearer tokens, hub URLs with credentials, or token literals in source.
if grep -rnE 'Bearer [A-Za-z0-9._-]{16,}|wss://[a-z0-9.-]+\.[a-z]{2,}' src/ AndroidManifest.xml | grep -v 'example\.com'; then
  echo "FAIL: possible hardcoded token/URL in source"; exit 1
fi
echo "ok: no hardcoded token or hub URL"

echo "== apk integrity =="
$BT/zipalign -c 4 "$APK" && echo "ok: zipalign"
$BT/apksigner verify "$APK" && echo "ok: signature"
unzip -l "$APK"
if command -v sha256sum >/dev/null 2>&1; then sha256sum "$APK";
elif command -v shasum >/dev/null 2>&1; then shasum -a 256 "$APK"; fi
echo "ALL CHECKS PASSED"
