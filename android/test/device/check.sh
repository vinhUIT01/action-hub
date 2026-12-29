#!/bin/bash
# After ./build.sh. Only runs against a disposable, explicitly selected AVD.
set -euo pipefail
cd "$(dirname "$0")/../.."
. ./android-env.sh
: "${ANDROID_SERIAL:?Select a clean disposable emulator with ANDROID_SERIAL}"
[[ "$ANDROID_SERIAL" == emulator-* && "$(adb shell getprop ro.kernel.qemu)" == 1 ]]
mode=${1:-upgrade}
out=build/device
mkdir -p "$out/screenshots"
if [[ "$mode" == upgrade ]]; then
  if adb shell pm path app.actionhub | grep -q '^package:'; then
    echo 'Use a new AVD. Refusing to replace an existing installation.' >&2
    exit 1
  fi
  # Build the original tracked sources and sign both versions with the same local key.
  old=$(mktemp -d "$PWD/build/old.XXXXXX")
  git archive 5c3c6b8a11b755b6a6e00f3ce05c425e46e7df9c -- . | tar -x -C "$old"
  ln -s "$PWD/keystore.jks" "$old/keystore.jks"
  if [[ -f .env ]]; then ln -s "$PWD/.env" "$old/.env"; fi
  "$old/build.sh"
  adb install --no-incremental -g "$old/ActionHub.apk"
elif [[ "$mode" != recapture ]]; then
  exit 2
fi
if [[ -f .env ]]; then . ./.env; fi
export KEYSTORE_PASS
probe=$(mktemp -d "$PWD/build/probe.XXXXXX")
mkdir "$probe"/{dex,classes}
"$BT/aapt2" link -I "$AJAR" --manifest test/device/AndroidManifest.xml -o "$probe/base.apk"
javac -source 17 -target 17 -cp "$AJAR:build/classes" -d "$probe/classes" test/device/*.java
"$BT/d8" --min-api 29 --lib "$AJAR" --classpath build/classes --output "$probe/dex" \
    $(find "$probe/classes" -name '*.class')
(cd "$probe/dex" && zip -q ../base.apk classes.dex)
"$BT/zipalign" -f 4 "$probe/base.apk" "$probe/aligned.apk"
"$BT/apksigner" sign --ks keystore.jks --ks-pass env:KEYSTORE_PASS \
    --key-pass env:KEYSTORE_PASS --out "$probe/probe.apk" "$probe/aligned.apk"
adb install --no-incremental -r "$probe/probe.apk"
run_probe() {
  adb shell am instrument -w -e stage "$1" app.actionhub.probe/app.actionhub.UpgradeProbe \
    | tee "$out/$1.log"
  grep -q "result=PASS $1" "$out/$1.log"
}
if [[ "$mode" == upgrade ]]; then run_probe seed; fi
adb install --no-incremental -r -g ActionHub.apk
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
stage=verify
if [[ "$mode" == recapture ]]; then stage=recapture; fi
run_probe "$stage"
run_probe reopen
directory=$(sed -n 's/^INSTRUMENTATION_RESULT: directory=//p' "$out/$stage.log" | tr -d '\r')
[[ "$directory" =~ ^Pictures/ActionHub-[a-f0-9-]+$ ]]
for name in dashboard history groups settings levels reconnecting; do
  adb pull "/sdcard/$directory/$name.png" "$out/screenshots/"
  test -s "$out/screenshots/$name.png"
done
