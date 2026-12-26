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

rm -rf "$SRC_ROOT/.build-outputs" 2>/dev/null || true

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

# Bump versionCode / versionName so every build strictly increments
GF=""
for cand in "$SRC_ROOT/app/build.gradle.kts" "$SRC_ROOT/app/build.gradle"; do
  if [ -f "$cand" ]; then
    GF="$cand"
    break
  fi
done
[ -z "$GF" ] && GF="$(find "$SRC_ROOT" -maxdepth 4 \( -name "build.gradle.kts" -o -name "build.gradle" \) -exec grep -l "applicationId" {} + 2>/dev/null | head -n1 || true)"
APP_ID=""
if [ -n "$GF" ]; then
  APP_ID="$(grep -E '^[[:space:]]*applicationId[[:space:]]*(=|[[:space:]])' "$GF" | head -n1 | tr "'" '"' | awk -F'"' '{print $2}' || true)"
  [ -z "$APP_ID" ] && APP_ID="$(grep -E '^[[:space:]]*(defaultConfig\.)?applicationId[[:space:]]*([(=]|[[:space:]])' "$GF" | head -n1 | tr "'" '"' | awk -F'"' '{print $2}' || true)"
  [ -z "$APP_ID" ] && APP_ID="$(grep -E '^[[:space:]]*(android\.)?namespace[[:space:]]*([(=]|[[:space:]])' "$GF" | head -n1 | tr "'" '"' | awk -F'"' '{print $2}' || true)"
fi
VKEY="$(printf '%s' "${APP_ID:-$STEM}" | tr -cs 'A-Za-z0-9._-' '_' | sed 's/^_//;s/_$//')"
[ -n "$VKEY" ] || VKEY="default"
VFILE="$HOME/.archivewatcher/ver_${VKEY}"
PREV_SEQ=1; PREV_VC=1; PREV_VN=""
if [ -f "$VFILE" ]; then
  PREV_SEQ="$(awk -F: '{print $1}' "$VFILE" 2>/dev/null || echo 1)"
  PREV_VC="$(awk -F: '{print $2}' "$VFILE" 2>/dev/null || echo 1)"
  PREV_VN="$(awk -F: '{print $3}' "$VFILE" 2>/dev/null || true)"
fi
case "$PREV_SEQ" in ''|*[!0-9]*) PREV_SEQ=1 ;; esac
case "$PREV_VC" in ''|*[!0-9]*) PREV_VC=1 ;; esac
CUR_VC=1
if [ -n "$GF" ]; then
  CUR_VC="$(grep -E '^[[:space:]]*(defaultConfig\.)?versionCode([[:space:]]*=|[[:space:]]*\(|[[:space:]]+)[0-9_]+' "$GF" | head -n1 | sed -E 's/.*versionCode([[:space:]]*=|[[:space:]]*\(|[[:space:]]+)([0-9_]+).*/\2/' | tr -d '_' || true)"
  case "$CUR_VC" in ''|*[!0-9]*) CUR_VC=1 ;; esac
fi
NOW_SEC="$(date -u +%s 2>/dev/null || echo 1704067202)"
case "$NOW_SEC" in ''|*[!0-9]*) NOW_SEC=1704067202 ;; esac
TS_VC=$((NOW_SEC - 1704067200))
[ "$TS_VC" -lt 2 ] && TS_VC=2
UTC_STAMP="$(date -u +%y%m%d.%H%M%S 2>/dev/null || echo 260101.000001)"
NEXT_SEQ=$((PREV_SEQ + 1))
NEXT_VC="$TS_VC"
[ "$PREV_VC" -ge "$NEXT_VC" ] && NEXT_VC=$((PREV_VC + 1))
[ "$CUR_VC" -ge "$NEXT_VC" ] && NEXT_VC=$((CUR_VC + 1))
[ "$NEXT_VC" -gt 2147000000 ] && NEXT_VC=2147000000
MAJOR_MINOR=""
if [ -n "$GF" ]; then
  MAJOR_MINOR="$(grep -A 4 -E '^[[:space:]]*(defaultConfig\.)?versionName([[:space:]]*=|[[:space:]]*\(|[[:space:]]+)' "$GF" | head -n5 | grep -oE '[0-9]+\.[0-9]+' | head -n1 || true)"
fi
[ -n "$MAJOR_MINOR" ] || MAJOR_MINOR="1.0"
NEXT_VN="${MAJOR_MINOR}.${UTC_STAMP}"
[ -n "$PREV_VN" ] && [ "$NEXT_VN" = "$PREV_VN" ] && NEXT_VN="${NEXT_VN}.${NEXT_SEQ}"
printf '%s:%s:%s\n' "$NEXT_SEQ" "$NEXT_VC" "$NEXT_VN" > "$VFILE"
export AW_VERSION_CODE="$NEXT_VC"
export AW_VERSION_NAME="$NEXT_VN"
export GITHUB_RUN_NUMBER="$NEXT_VC"
AW_VERSION_INIT_SCRIPT="$HOME/.archivewatcher/aw_version.init.gradle"
cat > "$AW_VERSION_INIT_SCRIPT" <<'EOF'
gradle.beforeProject { proj ->
  def vcStr = (proj.findProperty("awVersionCode") ?: System.getenv("AW_VERSION_CODE"))?.toString()?.trim()
  def vnStr = (proj.findProperty("awVersionName") ?: System.getenv("AW_VERSION_NAME"))?.toString()?.trim()
  if (!vcStr && !vnStr) return
  def vcInt = null
  if (vcStr) { try { vcInt = Integer.parseInt(vcStr) } catch (Throwable ignored) {} }
  proj.plugins.withId("com.android.application") {
    def comps = null
    try { comps = proj.extensions.findByName("androidComponents") } catch (Throwable ignored) {}
    if (comps != null) {
      try {
        comps.finalizeDsl({ ext ->
          if (vcInt != null) { try { ext.defaultConfig.versionCode = vcInt } catch (Throwable ignored) {} }
          if (vnStr) { try { ext.defaultConfig.versionName = vnStr } catch (Throwable ignored) {} }
          try {
            if (ext.productFlavors != null) {
              ext.productFlavors.all { fl ->
                if (vcInt != null && fl.versionCode != null) { try { fl.versionCode = vcInt } catch (Throwable ignored) {} }
                if (vnStr && fl.versionName != null) { try { fl.versionName = vnStr } catch (Throwable ignored) {} }
              }
            }
          } catch (Throwable ignored) {}
        } as org.gradle.api.Action)
      } catch (Throwable e) { proj.logger.warn("[ArchiveWatcher] finalizeDsl hook failed: " + e) }
      try {
        comps.onVariants(comps.selector().all(), { variant ->
          variant.outputs.each { out ->
            if (vcInt != null) { try { out.versionCode.set(vcInt) } catch (Throwable ignored) {} }
            if (vnStr) { try { out.versionName.set(vnStr) } catch (Throwable ignored) {} }
          }
          proj.logger.lifecycle("[ArchiveWatcher] Applied version v" + (vnStr ?: "?") + " (code=" + (vcInt ?: "?") + ") to " + variant.name)
        } as org.gradle.api.Action)
      } catch (Throwable e) { proj.logger.warn("[ArchiveWatcher] onVariants hook failed: " + e) }
    }
  }
}
EOF
if [ -n "$GF" ]; then
  sed -i -E "s/^([[:space:]]*(defaultConfig\.)?versionCode[[:space:]]*=[[:space:]]*)[0-9_]+/\1${NEXT_VC}/; s/^([[:space:]]*(defaultConfig\.)?versionCode[[:space:]]*\([[:space:]]*)[0-9_]+/\1${NEXT_VC}/; s/^([[:space:]]*(defaultConfig\.)?versionCode[[:space:]]+)[0-9_]+/\1${NEXT_VC}/" "$GF" 2>/dev/null || true
  sed -i -E "s/^([[:space:]]*(defaultConfig\.)?versionName[[:space:]]*=[[:space:]]*\")[^\"]+(\")/\1${NEXT_VN}\3/; s/^([[:space:]]*(defaultConfig\.)?versionName[[:space:]]*\([[:space:]]*\")[^\"]+(\")/\1${NEXT_VN}\3/; s/^([[:space:]]*(defaultConfig\.)?versionName[[:space:]]+\")[^\"]+(\")/\1${NEXT_VN}\3/; s/^([[:space:]]*(defaultConfig\.)?versionName[[:space:]]*=[[:space:]]*')[^']+(')/\1${NEXT_VN}\3/; s/^([[:space:]]*(defaultConfig\.)?versionName[[:space:]]*\([[:space:]]*')[^']+(')/\1${NEXT_VN}\3/; s/^([[:space:]]*(defaultConfig\.)?versionName[[:space:]]+')[^']+(')/\1${NEXT_VN}\3/" "$GF" 2>/dev/null || true
fi
echo "[ArchiveWatcher] Build version: v${NEXT_VN} (code=${NEXT_VC})"

# Ensure sdk.dir is configured if local.properties is absent and SDK was found
if [ -n "${ANDROID_SDK_ROOT:-}" ] && [ ! -f "$SRC_ROOT/local.properties" ]; then
  printf 'sdk.dir=%s\n' "$ANDROID_SDK_ROOT" > "$SRC_ROOT/local.properties"
fi

cd "$SRC_ROOT"
TASK="assembleDebug"
if [ "$VARIANT_LOWER" = "release" ]; then
  TASK="assembleRelease"
fi

INIT_ARG=""
[ -n "$AW_VERSION_INIT_SCRIPT" ] && [ -f "$AW_VERSION_INIT_SCRIPT" ] && INIT_ARG="-I $AW_VERSION_INIT_SCRIPT"

if [ -f "./gradlew" ]; then
  chmod +x ./gradlew
  ./gradlew "$TASK" $INIT_ARG -PawVersionCode="$NEXT_VC" -PawVersionName="$NEXT_VN" --no-daemon --no-configuration-cache --stacktrace
elif command -v gradle >/dev/null 2>&1; then
  gradle "$TASK" $INIT_ARG -PawVersionCode="$NEXT_VC" -PawVersionName="$NEXT_VN" --no-daemon --no-configuration-cache --stacktrace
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
DEST_APK="$OUTPUT_DIR/${STEM}-v${NEXT_VN}-${VARIANT_LOWER}.apk"
rm -f "$OUTPUT_DIR/${STEM}-"*"-${VARIANT_LOWER}.apk" "$OUTPUT_DIR/${STEM}-${VARIANT_LOWER}.apk" 2>/dev/null || true
cp -f "$BUILT_APK" "$DEST_APK"
echo "[ArchiveWatcher] Built APK ready: $DEST_APK (code=$NEXT_VC)"

# Bring Archive Watcher forward to trigger automatic scan & install
if command -v am >/dev/null 2>&1; then
  am start -a android.intent.action.MAIN -n "${RETURN_PKG}/com.example.MainActivity" >/dev/null 2>&1 || true
fi
