#!/data/data/com.termux/files/usr/bin/env bash
# Reads an AI Studio export (.zip or directory), unzips it safely, repairs Termux AIDL,
# keeps a persistent debug signing keystore, builds the APK (or extracts a prebuilt APK),
# and installs it directly via adb (falling back cleanly to Archive Watcher's installer).

set -euo pipefail

INPUT_PATH="${1:-}"
OUTPUT_DIR="${2:-/storage/emulated/0/Download/ArchiveWatcher_Built}"
VARIANT="${3:-debug}"
RETURN_PKG="${4:-com.aistudio.archivewatcher.zpvktm}"
AW_INSTALL_VIA_ADB="${AW_INSTALL_VIA_ADB:-1}"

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

mkdir -p "$HOME/aw_builds" "$HOME/.archivewatcher" "$HOME/.android" "$OUTPUT_DIR"

STEM="$(basename "$INPUT_PATH" .zip | sed 's/\.ZIP$//' | tr -cs 'A-Za-z0-9._-' '_' | sed 's/^_//;s/_$//')"
[ -n "$STEM" ] || STEM="project_$(date +%s)"
WORK_DIR="$HOME/aw_builds/${STEM}_$$"
trap 'rm -rf "$WORK_DIR" 2>/dev/null || true' EXIT
rm -rf "$WORK_DIR"
mkdir -p "$WORK_DIR"

if [ -d "$INPUT_PATH" ]; then
  cp -a "$INPUT_PATH/." "$WORK_DIR/"
else
  if ! command -v unzip >/dev/null 2>&1; then
    echo "[ArchiveWatcher] Installing unzip..."
    pkg install -y unzip >/dev/null 2>&1 || true
  fi
  entries="$(unzip -Z1 "$INPUT_PATH" 2>/dev/null || true)"
  if [ -z "$entries" ] || printf '%s\n' "$entries" | grep -qE '(^/|(^|/)\.\.(/|$))'; then
    echo "[ERROR] Unsafe or invalid AI Studio zip archive: $INPUT_PATH" >&2
    exit 1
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

if [ -f "$SRC_ROOT/metadata.json" ]; then
  EXPORT_TITLE="$(grep -m1 '"name"' "$SRC_ROOT/metadata.json" 2>/dev/null | sed -E 's/.*"name"[[:space:]]*:[[:space:]]*"([^"]+)".*/\1/' || true)"
  [ -n "$EXPORT_TITLE" ] && echo "[ArchiveWatcher] AI Studio export: $EXPORT_TITLE"
fi

resolve_adb_serial() {
  if ! command -v adb >/dev/null 2>&1; then
    command -v pkg >/dev/null 2>&1 && pkg install -y android-tools >/dev/null 2>&1 || true
  fi
  command -v adb >/dev/null 2>&1 || return 1
  local serial=""
  serial="$(adb devices 2>/dev/null | awk 'NR>1 && $2=="device" {print $1; exit}' || true)"
  if [ -z "$serial" ] && [ -f "$HOME/.archivewatcher/adb_target" ]; then
    local saved_target
    saved_target="$(tr -d '[:space:]' < "$HOME/.archivewatcher/adb_target" 2>/dev/null || true)"
    if [ -n "$saved_target" ]; then
      if command -v timeout >/dev/null 2>&1; then
        timeout 5 adb connect "$saved_target" >/dev/null 2>&1 || true
      else
        adb connect "$saved_target" >/dev/null 2>&1 || true
      fi
      serial="$(adb devices 2>/dev/null | awk 'NR>1 && $2=="device" {print $1; exit}' || true)"
    fi
  fi
  [ -n "$serial" ] || return 1
  printf '%s' "$serial"
}

install_apk_via_adb() {
  local apk_path="${1:-}"
  [ "${AW_INSTALL_VIA_ADB:-1}" = "1" ] || return 1
  [ -n "$apk_path" ] && [ -f "$apk_path" ] || return 1
  local serial=""
  serial="$(resolve_adb_serial || true)"
  if [ -z "$serial" ]; then
    echo "[ArchiveWatcher] No online ADB device connected; waking Archive Watcher installer."
    return 1
  fi
  local adb_out="" adb_rc=0
  adb_out="$(adb -s "$serial" install -r -d -t "$apk_path" 2>&1)" || adb_rc=$?
  printf '[ArchiveWatcher] adb -s %s install -r -d -t %s\n%s\n' "$serial" "$apk_path" "$adb_out"
  if [ "$adb_rc" -eq 0 ] && ! printf '%s\n' "$adb_out" | grep -qE '^Failure \['; then
    ADB_SERIAL_USED="$serial"
    case "$serial" in
      *:*) printf '%s\n' "$serial" > "$HOME/.archivewatcher/adb_target" 2>/dev/null || true ;;
    esac
    return 0
  fi
  return 1
}

# Handle prebuilt APK exports directly if no Gradle build files exist
HAS_GRADLE=0
if [ -f "$SRC_ROOT/build.gradle.kts" ] || [ -f "$SRC_ROOT/build.gradle" ] || [ -f "$SRC_ROOT/settings.gradle.kts" ] || [ -f "$SRC_ROOT/settings.gradle" ] || [ -f "$SRC_ROOT/gradlew" ]; then
  HAS_GRADLE=1
fi

if [ "$HAS_GRADLE" -eq 0 ]; then
  PREBUILT_APK="$(find "$WORK_DIR" -type f -iname "*.apk" ! -path "*/.build-outputs/*" ! -path "*/.gradle/*" ! -path "*/build/intermediates/*" ! -iname "*androidTest*" ! -iname "*-unsigned.apk" | sort | head -n1 || true)"
  [ -z "$PREBUILT_APK" ] && PREBUILT_APK="$(find "$WORK_DIR" -type f -iname "*.apk" ! -iname "*androidTest*" | sort | head -n1 || true)"
  if [ -n "$PREBUILT_APK" ] && [ -f "$PREBUILT_APK" ]; then
    DEST_APK="$OUTPUT_DIR/${STEM}.apk"
    cp -f "$PREBUILT_APK" "$DEST_APK"
    ADB_SERIAL_USED=""
    if install_apk_via_adb "$DEST_APK"; then
      printf 'DONE|%s|ADB_INSTALLED:%s|%s\n' "$STEM" "$DEST_APK" "$(date +%s 2>/dev/null || echo 0)" > "$OUTPUT_DIR/.build_status" 2>/dev/null || true
      echo "[ArchiveWatcher] Installed via ADB ($ADB_SERIAL_USED): $DEST_APK"
      exit 0
    fi
    printf 'DONE|%s|%s|%s\n' "$STEM" "$DEST_APK" "$(date +%s 2>/dev/null || echo 0)" > "$OUTPUT_DIR/.build_status" 2>/dev/null || true
    if command -v am >/dev/null 2>&1; then
      am start -a android.intent.action.MAIN -n "${RETURN_PKG}/com.example.MainActivity" --ez trigger_export_scan true >/dev/null 2>&1 || true
    fi
    exit 0
  fi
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

aw_smoke_test_aidl() {
  local bin_path="${1:-}" fw_file="${2:-}" ld_override="${3:-}"
  [ -n "$bin_path" ] && [ -x "$bin_path" ] || return 1
  local tmp_d="$HOME/.archivewatcher/aidl_smoke_$$"
  rm -rf "$tmp_d" 2>/dev/null || true
  mkdir -p "$tmp_d/in/com/aw/test" "$tmp_d/out"
  printf 'package com.aw.test;\ninterface IPing {\n  void ping(in String msg);\n  int getVersion();\n}\n' > "$tmp_d/in/com/aw/test/IPing.aidl"
  local fw_arg=""
  [ -n "$fw_file" ] && [ -s "$fw_file" ] && fw_arg="-p$fw_file"
  local ok=1
  (
    [ -n "$ld_override" ] && export LD_LIBRARY_PATH="$ld_override"
    "$bin_path" $fw_arg -o"$tmp_d/out" -I"$tmp_d/in" "$tmp_d/in/com/aw/test/IPing.aidl"
  ) >/dev/null 2>&1 && [ -s "$tmp_d/out/com/aw/test/IPing.java" ] && ok=0 || ok=1
  rm -rf "$tmp_d" 2>/dev/null || true
  return "$ok"
}

repair_termux_aidl() {
  local sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
  [ -n "$sdk" ] && [ -d "$sdk" ] || return 0
  local good_fw=""
  for fw in "$sdk"/platforms/android-*/framework.aidl; do
    if [ -s "$fw" ]; then good_fw="$fw"; break; fi
  done
  if [ -n "$good_fw" ]; then
    for pdir in "$sdk"/platforms/android-*; do
      [ -d "$pdir" ] || continue
      [ -s "$pdir/framework.aidl" ] || cp -f "$good_fw" "$pdir/framework.aidl" 2>/dev/null || true
    done
  fi
  [ -d "$sdk/build-tools" ] || return 0
  local working_native=""
  local sys_aidl
  sys_aidl="$(command -v aidl 2>/dev/null || true)"
  [ -z "$sys_aidl" ] && [ -x "${PREFIX:-/data/data/com.termux/files/usr}/bin/aidl" ] && sys_aidl="${PREFIX:-/data/data/com.termux/files/usr}/bin/aidl"
  if [ -n "$sys_aidl" ] && ! head -n 3 "$sys_aidl" 2>/dev/null | grep -q "AwAidl" && aw_smoke_test_aidl "$sys_aidl" "$good_fw"; then
    working_native="$sys_aidl"
  fi
  if [ -z "$working_native" ]; then
    for cand in "$sdk"/build-tools/*/aidl.aw.orig "$sdk"/build-tools/*/aidl; do
      [ -x "$cand" ] || continue
      head -n 3 "$cand" 2>/dev/null | grep -q "AwAidl" && continue
      local c_dir c_ld
      c_dir="$(dirname "$cand")"
      c_ld="$c_dir/lib64:${PREFIX:-/data/data/com.termux/files/usr}/lib:${LD_LIBRARY_PATH:-}"
      if aw_smoke_test_aidl "$cand" "$good_fw" "$c_ld"; then working_native="$cand"; break; fi
    done
  fi
  for bt_dir in "$sdk"/build-tools/*; do
    [ -d "$bt_dir" ] || continue
    local aidl_bin="$bt_dir/aidl" orig_bin="$bt_dir/aidl.aw.orig"
    local bt_ld="$bt_dir/lib64:${PREFIX:-/data/data/com.termux/files/usr}/lib:${LD_LIBRARY_PATH:-}"
    if [ -x "$aidl_bin" ] && [ ! -e "$orig_bin" ] && ! head -n 3 "$aidl_bin" 2>/dev/null | grep -q "AwAidl" && aw_smoke_test_aidl "$aidl_bin" "$good_fw"; then
      continue
    fi
    if [ -x "$aidl_bin" ] && [ ! -e "$orig_bin" ] && ! head -c 80 "$aidl_bin" 2>/dev/null | grep -q "AwAidl"; then
      mv -f "$aidl_bin" "$orig_bin" 2>/dev/null || true
    fi
    if [ -x "$orig_bin" ] && aw_smoke_test_aidl "$orig_bin" "$good_fw" "$bt_ld"; then
      printf '#!/usr/bin/env sh\nexport LD_LIBRARY_PATH="%s:%s:${LD_LIBRARY_PATH:-}"\nexec "%s" "$@"\n' "$bt_dir/lib64" "${PREFIX:-/data/data/com.termux/files/usr}/lib" "$orig_bin" > "$aidl_bin"
      chmod +x "$aidl_bin" 2>/dev/null || true
      continue
    fi
    if [ -z "$working_native" ] && command -v pkg >/dev/null 2>&1; then
      pkg install -y aidl >/dev/null 2>&1 || true
      local pkg_aidl
      pkg_aidl="$(command -v aidl 2>/dev/null || true)"
      [ -n "$pkg_aidl" ] && ! head -n 3 "$pkg_aidl" 2>/dev/null | grep -q "AwAidl" && aw_smoke_test_aidl "$pkg_aidl" "$good_fw" && working_native="$pkg_aidl"
    fi
    if [ -n "$working_native" ] && [ "$working_native" != "$aidl_bin" ]; then
      local w_dir
      w_dir="$(dirname "$working_native")"
      printf '#!/usr/bin/env sh\nexport LD_LIBRARY_PATH="%s:%s:${LD_LIBRARY_PATH:-}"\nexec "%s" "$@"\n' "$w_dir/lib64" "${PREFIX:-/data/data/com.termux/files/usr}/lib" "$working_native" > "$aidl_bin"
      chmod +x "$aidl_bin" 2>/dev/null || true
      continue
    fi
    if [ -f "$HOME/.archivewatcher/aw_aidl/AwAidl.class" ] && command -v java >/dev/null 2>&1; then
      printf '#!/usr/bin/env sh\n# AwAidl compat wrapper\nexec "%s" -cp "%s" AwAidl "$@"\n' "$(command -v java)" "$HOME/.archivewatcher/aw_aidl" > "$aidl_bin"
      chmod +x "$aidl_bin" 2>/dev/null || true
    fi
  done
}
repair_termux_aidl || true

cd "$SRC_ROOT"
TASK="assembleDebug"
if [ "$VARIANT_LOWER" = "release" ]; then
  TASK="assembleRelease"
fi

INIT_ARG=""
[ -n "$AW_VERSION_INIT_SCRIPT" ] && [ -f "$AW_VERSION_INIT_SCRIPT" ] && INIT_ARG="-I $AW_VERSION_INIT_SCRIPT"

if [ -f "./gradlew" ]; then
  sed -i 's/\r$//' ./gradlew 2>/dev/null || true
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

DEST_APK="$OUTPUT_DIR/${STEM}-v${NEXT_VN}-${VARIANT_LOWER}.apk"
rm -f "$OUTPUT_DIR/${STEM}-"*"-${VARIANT_LOWER}.apk" "$OUTPUT_DIR/${STEM}-${VARIANT_LOWER}.apk" 2>/dev/null || true
cp -f "$BUILT_APK" "$DEST_APK.tmp" && mv -f "$DEST_APK.tmp" "$DEST_APK"
echo "[ArchiveWatcher] Built APK ready: $DEST_APK (code=$NEXT_VC)"

ADB_SERIAL_USED=""
if install_apk_via_adb "$DEST_APK"; then
  printf 'DONE|%s|ADB_INSTALLED:%s|%s\n' "$STEM" "$DEST_APK" "$(date +%s 2>/dev/null || echo 0)" > "$OUTPUT_DIR/.build_status" 2>/dev/null || true
  echo "[ArchiveWatcher] Installed via ADB ($ADB_SERIAL_USED): $DEST_APK"
else
  printf 'DONE|%s|%s|%s\n' "$STEM" "$DEST_APK" "$(date +%s 2>/dev/null || echo 0)" > "$OUTPUT_DIR/.build_status" 2>/dev/null || true
  # Bring Archive Watcher forward to trigger automatic scan & install
  if command -v am >/dev/null 2>&1; then
    am start -a android.intent.action.MAIN -n "${RETURN_PKG}/com.example.MainActivity" --ez trigger_export_scan true >/dev/null 2>&1 || true
  fi
fi
