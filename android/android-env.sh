# Toolchain detection for build.sh / check.sh. Source this file.
# Portable by design: no machine-specific paths are required. Anything
# already configured (JAVA_HOME, ANDROID_HOME / ANDROID_SDK_ROOT, java on
# PATH) is honoured first; common install locations are probed after that.
# Sets: JAVA_HOME (if found), PATH, BT (build-tools dir), AJAR (android.jar).

# --- JDK -------------------------------------------------------------------
if [ -z "${JAVA_HOME:-}" ] || [ ! -x "${JAVA_HOME:-}/bin/javac" ]; then
  if command -v javac >/dev/null 2>&1; then
    JAVA_HOME=$(dirname "$(dirname "$(command -v javac)")")
  else
    for _cand in "$HOME/workspace/tools/jdk21" "$HOME"/.sdkman/candidates/java/current \
                 /usr/lib/jvm/* /opt/*jdk* /Library/Java/JavaVirtualMachines/*/Contents/Home; do
      if [ -x "$_cand/bin/javac" ]; then JAVA_HOME=$_cand; break; fi
    done
  fi
fi
if [ -z "${JAVA_HOME:-}" ] || [ ! -x "$JAVA_HOME/bin/javac" ]; then
  echo "ERROR: no JDK found (need javac, JDK 17+)." >&2
  echo "Install a JDK or set JAVA_HOME to one, then re-run." >&2
  return 1 2>/dev/null || exit 1
fi
export JAVA_HOME
PATH="$JAVA_HOME/bin:$PATH"

# --- Android SDK ------------------------------------------------------------
if [ -z "${ANDROID_HOME:-}" ] || [ ! -d "${ANDROID_HOME:-}/build-tools" ]; then
  ANDROID_HOME=${ANDROID_SDK_ROOT:-}
  if [ -z "$ANDROID_HOME" ] || [ ! -d "$ANDROID_HOME/build-tools" ]; then
    for _cand in "$HOME/Android/Sdk" "$HOME/Library/Android/sdk" \
                 "$HOME/workspace/tools/android-sdk" /opt/android-sdk \
                 /usr/lib/android-sdk; do
      if [ -d "$_cand/build-tools" ]; then ANDROID_HOME=$_cand; break; fi
    done
  fi
fi
if [ -z "${ANDROID_HOME:-}" ] || [ ! -d "$ANDROID_HOME/build-tools" ]; then
  echo "ERROR: no Android SDK found (need build-tools + a platform android.jar)." >&2
  echo "Install the SDK or set ANDROID_HOME to it, then re-run." >&2
  return 1 2>/dev/null || exit 1
fi
export ANDROID_HOME ANDROID_SDK_ROOT="$ANDROID_HOME"

# Newest installed build-tools; android-34 platform preferred (the target
# this app is verified against), otherwise the newest platform available.
BT=$(ls -d "$ANDROID_HOME"/build-tools/*/ 2>/dev/null | sort -V | tail -1)
BT=${BT%/}
if [ -f "$ANDROID_HOME/platforms/android-34/android.jar" ]; then
  AJAR="$ANDROID_HOME/platforms/android-34/android.jar"
else
  AJAR=$(ls "$ANDROID_HOME"/platforms/*/android.jar 2>/dev/null | sort -V | tail -1)
fi
if [ -z "$BT" ] || [ ! -x "$BT/aapt2" ] || [ -z "$AJAR" ] || [ ! -f "$AJAR" ]; then
  echo "ERROR: Android SDK at $ANDROID_HOME is incomplete." >&2
  echo "Need build-tools (aapt2/d8/zipalign/apksigner) and platforms/*/android.jar." >&2
  return 1 2>/dev/null || exit 1
fi
echo "toolchain: JAVA_HOME=$JAVA_HOME"
echo "toolchain: build-tools=$BT android.jar=$AJAR"
unset _cand
