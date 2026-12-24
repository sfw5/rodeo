#!/data/data/com.termux/files/usr/bin/env bash
# Builds an extracted or zipped AI Studio Android Gradle project inside Termux
# using a consistent keystore (eliminating signing key mismatches) and copies the
# resulting APK into Archive Watcher's output folder.

set -euo pipefail

INPUT_PATH="${1:-}"
OUTPUT_DIR="${2:-/storage/emulated/0/Download/ArchiveWatcher_Built}"
VARIANT="${3:-debug}"
RETURN_PKG="${4:-com.aistudio.archivewatcher.zpvktm}"

if [ -z "$INPUT_PATH" ] || [ ! -e "$INPUT_PATH" ]; then
  echo "[ERROR] Input zip or project directory not found: $INPUT_PATH" >&2
  exit 1
fi

VARIANT_LOWER="$(printf '%s' "$VARIANT" | tr '[:upper:]' '[:lower:]')"
if [ "$VARIANT_LOWER" != "release" ]; then
  VARIANT_LOWER="debug"
fi

echo "[ArchiveWatcher] Preparing Termux APK build ($VARIANT_LOWER)..."

# Auto-detect Android SDK
for cand in \
  "${ANDROID_SDK_ROOT:-}" \
  "${ANDROID_HOME:-}" \
  "$HOME/android-sdk" \
  "$HOME/Android/Sdk" \
  "${PREFIX:-/data/data/com.termux/files/usr}/opt/android-sdk" \
  "${PREFIX:-/data/data/com.termux/files/usr}/share/android-sdk"; do
  if [ -n "$cand" ] && [ -d "$cand" ]; then
    export ANDROID_HOME="$cand"
    export ANDROID_SDK_ROOT="$cand"
    break
  fi
done

mkdir -p "$HOME/aw_builds" "$HOME/.archivewatcher" "$HOME/.android"

STEM="$(basename "$INPUT_PATH" .zip | tr -cs 'A-Za-z0-9._-' '_' | sed 's/^_//;s/_$//')"
[ -n "$STEM" ] || STEM="project_$(date +%s)"
WORK_DIR="$HOME/aw_builds/$STEM"
rm -rf "$WORK_DIR"
mkdir -p "$WORK_DIR"

if [ -d "$INPUT_PATH" ]; then
  cp -a "$INPUT_PATH/." "$WORK_DIR/"
else
  if ! command -v unzip >/dev/null 2>&1; then
    echo "[ArchiveWatcher] Installing unzip..."
    pkg install -y unzip >/dev/null 2>&1 || true
  fi
  unzip -q -o "$INPUT_PATH" -d "$WORK_DIR"
fi

# Unwrap single top-level directory if present
TOP_ITEMS="$(find "$WORK_DIR" -mindepth 1 -maxdepth 1 ! -name '__MACOSX')"
if [ "$(printf '%s\n' "$TOP_ITEMS" | wc -l)" -eq 1 ] && [ -d "$TOP_ITEMS" ]; then
  SRC_ROOT="$TOP_ITEMS"
else
  SRC_ROOT="$WORK_DIR"
fi

# Maintain a persistent debug keystore so rebuilds NEVER cause signing key mismatch loops
SHARED_KS="$HOME/.archivewatcher/shared-debug.keystore"
if [ -f "$SRC_ROOT/debug.keystore.base64" ]; then
  tr -d '[:space:]' < "$SRC_ROOT/debug.keystore.base64" | base64 -d > "$SRC_ROOT/debug.keystore" 2>/dev/null || true
fi
if [ -f "$SRC_ROOT/debug.keystore" ]; then
  cp -f "$SRC_ROOT/debug.keystore" "$HOME/.android/debug.keystore"
elif [ -f "$SHARED_KS" ]; then
  cp -f "$SHARED_KS" "$HOME/.android/debug.keystore"
elif [ -f "$HOME/.android/debug.keystore" ]; then
  cp -f "$HOME/.android/debug.keystore" "$SHARED_KS"
elif command -v keytool >/dev/null 2>&1; then
  keytool -genkeypair -noprompt -keystore "$SHARED_KS" \
    -storepass android -alias androiddebugkey -keypass android \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1 || true
  if [ -f "$SHARED_KS" ]; then
    cp -f "$SHARED_KS" "$HOME/.android/debug.keystore"
  fi
fi

# Ensure sdk.dir is configured if local.properties is absent and SDK was found
if [ -n "${ANDROID_SDK_ROOT:-}" ] && [ ! -f "$SRC_ROOT/local.properties" ]; then
  printf 'sdk.dir=%s\n' "$ANDROID_SDK_ROOT" > "$SRC_ROOT/local.properties"
fi

cd "$SRC_ROOT"
TASK="assembleDebug"
if [ "$VARIANT_LOWER" = "release" ]; then
  TASK="assembleRelease"
fi

if [ -f "./gradlew" ]; then
  chmod +x ./gradlew
  ./gradlew "$TASK" --no-daemon --stacktrace
elif command -v gradle >/dev/null 2>&1; then
  gradle "$TASK" --no-daemon --stacktrace
else
  echo "[ERROR] Neither ./gradlew nor gradle found in $SRC_ROOT" >&2
  exit 1
fi

BUILT_APK="$(find "$SRC_ROOT" -path "*/outputs/apk/*" -type f -iname "*.apk" ! -iname "*androidTest*" ! -iname "*-unsigned.apk" | sort | head -n1 || true)"
if [ -z "$BUILT_APK" ] || [ ! -f "$BUILT_APK" ]; then
  BUILT_APK="$(find "$SRC_ROOT" -path "*/outputs/apk/*" -type f -iname "*.apk" ! -iname "*androidTest*" | sort | head -n1 || true)"
fi

if [ -z "$BUILT_APK" ] || [ ! -f "$BUILT_APK" ]; then
  echo "[ERROR] Gradle finished but no .apk was found under outputs/apk" >&2
  exit 1
fi

mkdir -p "$OUTPUT_DIR"
DEST_APK="$OUTPUT_DIR/${STEM}-${VARIANT_LOWER}.apk"
cp -f "$BUILT_APK" "$DEST_APK"
echo "[ArchiveWatcher] Built APK ready: $DEST_APK"

# Bring Archive Watcher forward to trigger automatic scan & install
if command -v am >/dev/null 2>&1; then
  am start -a android.intent.action.MAIN -n "${RETURN_PKG}/com.example.MainActivity" >/dev/null 2>&1 || true
fi
