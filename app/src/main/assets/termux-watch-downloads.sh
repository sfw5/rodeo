#!/data/data/com.termux/files/usr/bin/env bash
# Termux AI Studio Export Pipeline:
#   1) Reads new AI Studio / Android .zip exports from Download/ & TARGET_DIR
#   2) Safely unzips them into $HOME/aw_builds/<stem> (unwrapping wrapper folders, repairing AIDL, keeping persistent keystore)
#   3) Builds or extracts the APK and installs it directly via adb (`adb install -r -d -t`)
#      (falling back to Archive Watcher's built-in installer when ADB is not connected)
#
# Usage:
#   bash termux-watch-downloads.sh [TARGET_DIR] [--watch] [--no-adb] [--pkg=PACKAGE]
# Example:
#   bash termux-watch-downloads.sh /storage/emulated/0/Download/ai-studio --watch

set -euo pipefail

DOWNLOADS_DIR="${DOWNLOADS_DIR:-/storage/emulated/0/Download}"
TARGET_DIR="/storage/emulated/0/Download/ai-studio"
WATCH_MODE=0
RETURN_PKG="com.aistudio.archivewatcher.zpvktm"
AW_INSTALL_VIA_ADB="${AW_INSTALL_VIA_ADB:-1}"

for arg in "$@"; do
  case "$arg" in
    --watch) WATCH_MODE=1 ;;
    --no-adb) AW_INSTALL_VIA_ADB=0 ;;
    --pkg=*) RETURN_PKG="${arg#--pkg=}" ;;
    *)
      if [ -n "$arg" ]; then
        TARGET_DIR="$arg"
      fi
      ;;
  esac
done

PROCESSED_DIR="$TARGET_DIR/ArchiveWatcher_Processed"
BUILT_DIR="$TARGET_DIR/ArchiveWatcher_Built"
STATUS_FILE="$BUILT_DIR/.build_status"
mkdir -p "$TARGET_DIR" "$PROCESSED_DIR" "$BUILT_DIR" "$HOME/aw_builds" "$HOME/.archivewatcher" "$HOME/.android"

LOCK_DIR="$HOME/.archivewatcher/pipeline.lock"
if [ -d "$LOCK_DIR" ]; then
  OLD_PID="$(cat "$LOCK_DIR/pid" 2>/dev/null || true)"
  if [ -z "$OLD_PID" ] || ! kill -0 "$OLD_PID" 2>/dev/null; then
    rm -rf "$LOCK_DIR" 2>/dev/null || true
  fi
fi
mkdir "$LOCK_DIR" 2>/dev/null || exit 0
printf '%s' "$$" > "$LOCK_DIR/pid" 2>/dev/null || true
trap 'rm -rf "$LOCK_DIR" 2>/dev/null || true' EXIT

SEEN_FILE="$HOME/.archivewatcher/seen_downloads.txt"
touch "$SEEN_FILE"

if ! command -v unzip >/dev/null 2>&1; then
  pkg install -y unzip >/dev/null 2>&1 || true
fi
if ! command -v aapt2 >/dev/null 2>&1; then
  pkg install -y aapt2 >/dev/null 2>&1 || true
fi
AAPT2_BIN="$(command -v aapt2 2>/dev/null || true)"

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

write_status() {
  local st="${1:-BUILDING}" sl="${2:-app}" dt="${3:-}"
  dt="$(printf '%s' "$dt" | tr '\r\n|' '   ' | cut -c1-240)"
  local ts
  ts="$(date +%s 2>/dev/null || echo 0)"
  printf '%s|%s|%s|%s\n' "$st" "$sl" "$dt" "$ts" > "$STATUS_FILE.tmp" 2>/dev/null && \
    mv -f "$STATUS_FILE.tmp" "$STATUS_FILE" 2>/dev/null || true
}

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
  local apk_path="${1:-}" slug="${2:-app}" log_file="${3:-}"
  [ "${AW_INSTALL_VIA_ADB:-1}" = "1" ] || return 1
  [ -n "$apk_path" ] && [ -f "$apk_path" ] || return 1
  local serial=""
  serial="$(resolve_adb_serial || true)"
  if [ -z "$serial" ]; then
    [ -n "$log_file" ] && echo "[ArchiveWatcher] No online ADB device; falling back to Archive Watcher installer." >>"$log_file"
    return 1
  fi
  write_status INSTALLING "$slug" "Installing via ADB ($serial)…"
  local adb_out="" adb_rc=0
  adb_out="$(adb -s "$serial" install -r -d -t "$apk_path" 2>&1)" || adb_rc=$?
  [ -n "$log_file" ] && printf '[ArchiveWatcher] adb -s %s install -r -d -t %s\n%s\n' "$serial" "$apk_path" "$adb_out" >>"$log_file"
  if [ "$adb_rc" -eq 0 ] && ! printf '%s\n' "$adb_out" | grep -qE '^Failure \['; then
    ADB_SERIAL_USED="$serial"
    case "$serial" in
      *:*) printf '%s\n' "$serial" > "$HOME/.archivewatcher/adb_target" 2>/dev/null || true ;;
    esac
    return 0
  fi
  return 1
}

sync_persistent_keystore() {
  local src_root="${1:-}"
  local shared_ks="$HOME/.archivewatcher/shared-debug.keystore"
  if [ -n "$src_root" ] && [ -f "$src_root/debug.keystore.base64" ]; then
    tr -d '[:space:]' < "$src_root/debug.keystore.base64" | base64 -d > "$src_root/debug.keystore" 2>/dev/null || true
  fi
  if [ -n "$src_root" ] && [ -f "$src_root/debug.keystore" ]; then
    cp -f "$src_root/debug.keystore" "$HOME/.android/debug.keystore"
  elif [ -f "$shared_ks" ]; then
    cp -f "$shared_ks" "$HOME/.android/debug.keystore"
  elif [ -f "$HOME/.android/debug.keystore" ]; then
    cp -f "$HOME/.android/debug.keystore" "$shared_ks"
  elif command -v keytool >/dev/null 2>&1; then
    keytool -genkeypair -noprompt -keystore "$shared_ks" \
      -storepass android -alias androiddebugkey -keypass android \
      -keyalg RSA -keysize 2048 -validity 10000 \
      -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1 || true
    [ -f "$shared_ks" ] && cp -f "$shared_ks" "$HOME/.android/debug.keystore"
  fi
}

process_apk_zip() {
  local zip_path="$1"
  local stem="$2"
  local tmp_dir="$HOME/aw_builds/apk_${stem}_$$"
  local log_file="$BUILT_DIR/last_build.log"
  rm -rf "$tmp_dir"
  mkdir -p "$tmp_dir"
  unzip -q -o "$zip_path" "*.apk" "*.APK" -d "$tmp_dir" >/dev/null 2>&1 || unzip -q -o "$zip_path" -d "$tmp_dir" >/dev/null 2>&1 || true
  find "$tmp_dir" -type d \( -name ".build-outputs" -o -name ".gradle" \) -exec rm -rf {} + 2>/dev/null || true
  local best_apk
  best_apk="$(find "$tmp_dir" -type f \( -iname "*app*debug*.apk" -o -iname "*app*release*.apk" \) ! -path "*/.build-outputs/*" ! -path "*/.gradle/*" ! -path "*/build/intermediates/*" | grep -viE '(androidTest|-unsigned|bridge|companion|helper|plugin|stub)' | sort | head -n1 || true)"
  [ -z "$best_apk" ] && best_apk="$(find "$tmp_dir" -type f -iname "*.apk" ! -path "*/.build-outputs/*" ! -path "*/.gradle/*" ! -path "*/build/intermediates/*" ! -iname "*androidTest*" ! -iname "*-unsigned.apk" ! -iname "*bridge*" ! -iname "*companion*" ! -iname "*helper*" | sort | head -n1 || true)"
  [ -z "$best_apk" ] && best_apk="$(find "$tmp_dir" -type f -iname "*.apk" ! -path "*/.build-outputs/*" ! -path "*/.gradle/*" ! -path "*/build/intermediates/*" ! -iname "*androidTest*" | sort | head -n1 || true)"
  if [ -n "$best_apk" ] && [ -f "$best_apk" ]; then
    local dest_apk="$BUILT_DIR/${stem}.apk"
    cp -f "$best_apk" "$dest_apk.tmp" && mv -f "$dest_apk.tmp" "$dest_apk"
    rm -rf "$tmp_dir"
    ADB_SERIAL_USED=""
    if install_apk_via_adb "$dest_apk" "$stem" "$log_file"; then
      write_status DONE "$stem" "ADB_INSTALLED:$dest_apk"
      echo "[ArchiveWatcher] Installed via ADB ($ADB_SERIAL_USED): $dest_apk"
      LAST_PRODUCED_ADB=1
    else
      write_status DONE "$stem" "$dest_apk"
      echo "[ArchiveWatcher] Ready APK: $dest_apk"
      LAST_PRODUCED_ADB=0
    fi
    return 0
  fi
  rm -rf "$tmp_dir"
  return 1
}

bump_project_version() {
  local sroot="${1:-}"
  local slug="${2:-app}"
  local gf=""
  for cand in "$sroot/app/build.gradle.kts" "$sroot/app/build.gradle"; do
    if [ -f "$cand" ]; then
      gf="$cand"
      break
    fi
  done
  [ -z "$gf" ] && gf="$(find "$sroot" -maxdepth 4 \( -name "build.gradle.kts" -o -name "build.gradle" \) -exec grep -l "applicationId" {} + 2>/dev/null | head -n1 || true)"
  local app_id=""
  if [ -n "$gf" ]; then
    app_id="$(grep -E '^[[:space:]]*applicationId[[:space:]]*(=|[[:space:]])' "$gf" | head -n1 | tr "'" '"' | awk -F'"' '{print $2}' || true)"
    [ -z "$app_id" ] && app_id="$(grep -E '^[[:space:]]*(defaultConfig\.)?applicationId[[:space:]]*([(=]|[[:space:]])' "$gf" | head -n1 | tr "'" '"' | awk -F'"' '{print $2}' || true)"
    [ -z "$app_id" ] && app_id="$(grep -E '^[[:space:]]*(android\.)?namespace[[:space:]]*([(=]|[[:space:]])' "$gf" | head -n1 | tr "'" '"' | awk -F'"' '{print $2}' || true)"
  fi
  local vkey
  vkey="$(printf '%s' "${app_id:-$slug}" | tr -cs 'A-Za-z0-9._-' '_' | sed 's/^_//;s/_$//')"
  [ -n "$vkey" ] || vkey="default"
  local vfile="$HOME/.archivewatcher/ver_${vkey}"
  local prev_seq=1 prev_vc=1 prev_vn=""
  if [ -f "$vfile" ]; then
    prev_seq="$(awk -F: '{print $1}' "$vfile" 2>/dev/null || echo 1)"
    prev_vc="$(awk -F: '{print $2}' "$vfile" 2>/dev/null || echo 1)"
    prev_vn="$(awk -F: '{print $3}' "$vfile" 2>/dev/null || true)"
  fi
  case "$prev_seq" in ''|*[!0-9]*) prev_seq=1 ;; esac
  case "$prev_vc" in ''|*[!0-9]*) prev_vc=1 ;; esac
  local cur_vc=1
  if [ -n "$gf" ]; then
    cur_vc="$(grep -E '^[[:space:]]*(defaultConfig\.)?versionCode([[:space:]]*=|[[:space:]]*\(|[[:space:]]+)[0-9_]+' "$gf" | head -n1 | sed -E 's/.*versionCode([[:space:]]*=|[[:space:]]*\(|[[:space:]]+)([0-9_]+).*/\2/' | tr -d '_' || true)"
    case "$cur_vc" in ''|*[!0-9]*) cur_vc=1 ;; esac
  fi
  local now_sec utc_stamp
  now_sec="$(date -u +%s 2>/dev/null || echo 1704067202)"
  case "$now_sec" in ''|*[!0-9]*) now_sec=1704067202 ;; esac
  local ts_vc=$((now_sec - 1704067200))
  [ "$ts_vc" -lt 2 ] && ts_vc=2
  utc_stamp="$(date -u +%y%m%d.%H%M%S 2>/dev/null || echo 260101.000001)"
  NEXT_SEQ=$((prev_seq + 1))
  NEXT_VC="$ts_vc"
  [ "$prev_vc" -ge "$NEXT_VC" ] && NEXT_VC=$((prev_vc + 1))
  [ "$cur_vc" -ge "$NEXT_VC" ] && NEXT_VC=$((cur_vc + 1))
  [ "$NEXT_VC" -gt 2147000000 ] && NEXT_VC=2147000000
  local major_minor=""
  if [ -n "$gf" ]; then
    major_minor="$(grep -A 4 -E '^[[:space:]]*(defaultConfig\.)?versionName([[:space:]]*=|[[:space:]]*\(|[[:space:]]+)' "$gf" | head -n5 | grep -oE '[0-9]+\.[0-9]+' | head -n1 || true)"
  fi
  [ -n "$major_minor" ] || major_minor="1.0"
  NEXT_VN="${major_minor}.${utc_stamp}"
  [ -n "$prev_vn" ] && [ "$NEXT_VN" = "$prev_vn" ] && NEXT_VN="${NEXT_VN}.${NEXT_SEQ}"
  printf '%s:%s:%s\n' "$NEXT_SEQ" "$NEXT_VC" "$NEXT_VN" > "$vfile"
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
  if [ -n "$gf" ]; then
    sed -i -E "s/^([[:space:]]*(defaultConfig\.)?versionCode[[:space:]]*=[[:space:]]*)[0-9_]+/\1${NEXT_VC}/; s/^([[:space:]]*(defaultConfig\.)?versionCode[[:space:]]*\([[:space:]]*)[0-9_]+/\1${NEXT_VC}/; s/^([[:space:]]*(defaultConfig\.)?versionCode[[:space:]]+)[0-9_]+/\1${NEXT_VC}/" "$gf" 2>/dev/null || true
    sed -i -E "s/^([[:space:]]*(defaultConfig\.)?versionName[[:space:]]*=[[:space:]]*\")[^\"]+(\")/\1${NEXT_VN}\3/; s/^([[:space:]]*(defaultConfig\.)?versionName[[:space:]]*\([[:space:]]*\")[^\"]+(\")/\1${NEXT_VN}\3/; s/^([[:space:]]*(defaultConfig\.)?versionName[[:space:]]+\")[^\"]+(\")/\1${NEXT_VN}\3/; s/^([[:space:]]*(defaultConfig\.)?versionName[[:space:]]*=[[:space:]]*')[^']+(')/\1${NEXT_VN}\3/; s/^([[:space:]]*(defaultConfig\.)?versionName[[:space:]]*\([[:space:]]*')[^']+(')/\1${NEXT_VN}\3/; s/^([[:space:]]*(defaultConfig\.)?versionName[[:space:]]+')[^']+(')/\1${NEXT_VN}\3/" "$gf" 2>/dev/null || true
  fi
}

process_gradle_zip() {
  local zip_path="$1"
  local stem="$2"
  local work_dir="$HOME/aw_builds/${stem}_$$"
  rm -rf "$work_dir"
  mkdir -p "$work_dir"
  write_status UNZIPPING "$stem" "Unzipping AI Studio export…"
  unzip -q -o "$zip_path" -d "$work_dir" || { rm -rf "$work_dir"; return 1; }

  local top_items src_root
  top_items="$(find "$work_dir" -mindepth 1 -maxdepth 1 ! -name '__MACOSX')"
  if [ "$(printf '%s\n' "$top_items" | wc -l)" -eq 1 ] && [ -d "$top_items" ]; then
    src_root="$top_items"
  else
    src_root="$work_dir"
  fi
  rm -rf "$src_root/.build-outputs" 2>/dev/null || true

  local log_file="$BUILT_DIR/last_build.log"
  : > "$log_file"
  echo "[ArchiveWatcher] AI Studio export zip: $zip_path" >>"$log_file"
  if [ -f "$src_root/metadata.json" ]; then
    local meta_name
    meta_name="$(grep -m1 '"name"' "$src_root/metadata.json" 2>/dev/null | sed -E 's/.*"name"[[:space:]]*:[[:space:]]*"([^"]+)".*/\1/' || true)"
    [ -n "$meta_name" ] && echo "[ArchiveWatcher] Project: $meta_name" >>"$log_file"
  fi

  sync_persistent_keystore "$src_root" >>"$log_file" 2>&1 || true
  NEXT_SEQ=2
  NEXT_VC=2
  NEXT_VN="1.0"
  AW_VERSION_INIT_SCRIPT=""
  bump_project_version "$src_root" "$stem" || true
  if [ -n "${ANDROID_SDK_ROOT:-}" ] && [ ! -f "$src_root/local.properties" ]; then
    printf 'sdk.dir=%s\n' "$ANDROID_SDK_ROOT" > "$src_root/local.properties"
  fi
  local good_fw=""
  for fw in "${ANDROID_SDK_ROOT:-}"/platforms/android-*/framework.aidl; do
    if [ -s "$fw" ]; then good_fw="$fw"; break; fi
  done
  if [ -n "$good_fw" ]; then
    for pdir in "${ANDROID_SDK_ROOT:-}"/platforms/android-*; do
      [ -d "$pdir" ] || continue
      [ -s "$pdir/framework.aidl" ] || cp -f "$good_fw" "$pdir/framework.aidl" 2>/dev/null || true
    done
  fi
  if [ -d "${ANDROID_SDK_ROOT:-}/build-tools" ]; then
    local sys_aidl=""
    sys_aidl="$(command -v aidl 2>/dev/null || true)"
    [ -z "$sys_aidl" ] && [ -x "${PREFIX:-/data/data/com.termux/files/usr}/bin/aidl" ] && sys_aidl="${PREFIX:-/data/data/com.termux/files/usr}/bin/aidl"
    for bt_dir in "${ANDROID_SDK_ROOT}"/build-tools/*; do
      [ -d "$bt_dir" ] || continue
      local aidl_bin="$bt_dir/aidl" orig_bin="$bt_dir/aidl.aw.orig"
      if [ -f "$HOME/.archivewatcher/aw_aidl/AwAidl.class" ] && [ ! -e "$orig_bin" ]; then
        if [ -x "$aidl_bin" ] && ! "$aidl_bin" --help >/dev/null 2>&1; then
          mv -f "$aidl_bin" "$orig_bin" 2>/dev/null || true
          if [ -n "$sys_aidl" ] && "$sys_aidl" --help >/dev/null 2>&1; then
            printf '#!/usr/bin/env sh\nexec "%s" "$@"\n' "$sys_aidl" > "$aidl_bin"
          elif command -v java >/dev/null 2>&1; then
            printf '#!/usr/bin/env sh\n# AwAidl compat wrapper\nexec "%s" -cp "%s" AwAidl "$@"\n' "$(command -v java)" "$HOME/.archivewatcher/aw_aidl" > "$aidl_bin"
          fi
          chmod +x "$aidl_bin" 2>/dev/null || true
        fi
      fi
    done
  fi

  local aapt_arg=""
  [ -n "$AAPT2_BIN" ] && aapt_arg="-Pandroid.aapt2FromMavenOverride=$AAPT2_BIN"
  local init_arg=""
  [ -n "$AW_VERSION_INIT_SCRIPT" ] && [ -f "$AW_VERSION_INIT_SCRIPT" ] && init_arg="-I $AW_VERSION_INIT_SCRIPT"
  write_status BUILDING "$stem" "Compiling v${NEXT_VN} (debug APK)…"
  (
    cd "$src_root"
    if [ -f "./gradlew" ]; then
      sed -i 's/\r$//' ./gradlew 2>/dev/null || true
      chmod +x ./gradlew
      ./gradlew assembleDebug $init_arg -PawVersionCode="$NEXT_VC" -PawVersionName="$NEXT_VN" $aapt_arg --no-daemon --no-configuration-cache --stacktrace
    elif command -v gradle >/dev/null 2>&1; then
      gradle assembleDebug $init_arg -PawVersionCode="$NEXT_VC" -PawVersionName="$NEXT_VN" $aapt_arg --no-daemon --no-configuration-cache --stacktrace
    else
      echo "[ERROR] No ./gradlew or gradle found in $src_root" >&2
      exit 1
    fi
  ) >>"$log_file" 2>&1 || { rm -rf "$work_dir"; return 1; }

  local built_apk
  built_apk="$(find "$src_root" -path "*/app/build/outputs/apk/*" -type f -iname "*.apk" ! -iname "*androidTest*" ! -iname "*-unsigned.apk" | sort | head -n1 || true)"
  [ -z "$built_apk" ] && built_apk="$(find "$src_root" -path "*/outputs/apk/*" -type f -iname "*.apk" ! -iname "*androidTest*" ! -iname "*-unsigned.apk" | sort | head -n1 || true)"
  [ -z "$built_apk" ] && built_apk="$(find "$src_root" -path "*/outputs/apk/*" -type f -iname "*.apk" ! -iname "*androidTest*" | sort | head -n1 || true)"
  if [ -n "$built_apk" ] && [ -f "$built_apk" ]; then
    local dest_apk="$BUILT_DIR/${stem}-v${NEXT_VN}-debug.apk"
    rm -f "$BUILT_DIR/${stem}-"*"-debug.apk" "$BUILT_DIR/${stem}-debug.apk" "$dest_apk.tmp" 2>/dev/null || true
    cp -f "$built_apk" "$dest_apk.tmp" && mv -f "$dest_apk.tmp" "$dest_apk"
    rm -rf "$work_dir"
    ADB_SERIAL_USED=""
    if install_apk_via_adb "$dest_apk" "$stem" "$log_file"; then
      write_status DONE "$stem" "ADB_INSTALLED:$dest_apk"
      echo "[ArchiveWatcher] Installed via ADB ($ADB_SERIAL_USED): $dest_apk (code=$NEXT_VC)"
      LAST_PRODUCED_ADB=1
    else
      write_status DONE "$stem" "$dest_apk"
      echo "[ArchiveWatcher] Built APK ready: $dest_apk (code=$NEXT_VC)"
      LAST_PRODUCED_ADB=0
    fi
    return 0
  fi
  rm -rf "$work_dir"
  return 1
}

sweep_once() {
  local fallback_wake_count=0
  local search_dirs=("$DOWNLOADS_DIR")
  if [ -d "$TARGET_DIR" ] && [ "${TARGET_DIR%/}" != "${DOWNLOADS_DIR%/}" ]; then
    search_dirs+=("$TARGET_DIR")
  fi
  shopt -s nullglob
  for dir in "${search_dirs[@]}"; do
    [ -d "$dir" ] || continue
    for zip_file in "$dir"/*.zip "$dir"/*.ZIP; do
      [ -f "$zip_file" ] || continue
      [ -f "${zip_file}.crdownload" ] || [ -f "${zip_file}.part" ] || [ -f "${zip_file}.tmp" ] && continue

      local base size_mtime fp entries
      base="$(basename "$zip_file")"
      size_mtime="$(stat -c '%s:%Y' "$zip_file" 2>/dev/null || wc -c < "$zip_file")"
      fp="${base}|${size_mtime}"
      grep -Fxq "$fp" "$SEEN_FILE" 2>/dev/null && continue

      entries="$(unzip -Z1 "$zip_file" 2>/dev/null || true)"
      if [ -z "$entries" ] || printf '%s\n' "$entries" | grep -qE '(^/|(^|/)\.\.(/|$))'; then
        printf '%s\n' "$fp" >> "$SEEN_FILE"
        continue
      fi

      if ! printf '%s\n' "$entries" | grep -qiE '(\.apk$|build\.gradle(\.kts)?$|settings\.gradle(\.kts)?$|(^|/)gradlew$|(^|/)metadata\.json$)'; then
        printf '%s\n' "$fp" >> "$SEEN_FILE"
        continue
      fi

      local stem dest_zip
      stem="$(basename "$base" .zip | sed 's/\.ZIP$//' | tr -cs 'A-Za-z0-9._-' '_' | sed 's/^_//;s/_$//')"
      [ -n "$stem" ] || stem="export_$(date +%s)"
      dest_zip="$PROCESSED_DIR/$base"
      if [ -e "$dest_zip" ]; then
        dest_zip="$PROCESSED_DIR/$(date +%s)_$base"
      fi

      if mv -f "$zip_file" "$dest_zip"; then
        printf '%s\n' "$fp" >> "$SEEN_FILE"
        echo "[ArchiveWatcher] Export $base -> $dest_zip"
        local has_gradle=0 has_primary_apk=0
        printf '%s\n' "$entries" | grep -qiE '(build\.gradle(\.kts)?$|settings\.gradle(\.kts)?$|(^|/)gradlew$)' && has_gradle=1
        if [ "$has_gradle" -eq 1 ]; then
          printf '%s\n' "$entries" | grep -viE '(^|/)\.build-outputs/|(^|/)build/intermediates/|(^|/)\.gradle/' | \
            grep -qiE '(/outputs/apk/.*\.apk$|(^|/|[_-])app[-_](debug|release|universal).*\.apk$)' && \
            printf '%s\n' "$entries" | grep -viE '(^|/)\.build-outputs/|(^|/)build/intermediates/|(^|/)\.gradle/|(bridge|companion|helper|plugin|stub|androidTest|-unsigned)' | grep -qiE '\.apk$' && has_primary_apk=1
        elif printf '%s\n' "$entries" | grep -qiE '\.apk$'; then
          has_primary_apk=1
        fi

        LAST_PRODUCED_ADB=0
        if [ "$has_primary_apk" -eq 1 ]; then
          if process_apk_zip "$dest_zip" "$stem" && [ "$LAST_PRODUCED_ADB" -eq 0 ]; then
            fallback_wake_count=$((fallback_wake_count + 1))
          fi
        elif [ "$has_gradle" -eq 1 ]; then
          if process_gradle_zip "$dest_zip" "$stem"; then
            [ "$LAST_PRODUCED_ADB" -eq 0 ] && fallback_wake_count=$((fallback_wake_count + 1))
          else
            write_status ERROR "$stem" "Termux build failed for $base — check ArchiveWatcher_Built/last_build.log"
          fi
        fi
      fi
    done
  done
  shopt -u nullglob

  if [ "$fallback_wake_count" -gt 0 ] && command -v am >/dev/null 2>&1; then
    am start -a android.intent.action.MAIN \
      -n "${RETURN_PKG}/com.example.MainActivity" \
      --ez trigger_export_scan true >/dev/null 2>&1 || true
  fi
  return 0
}

sync_persistent_keystore ""

if [ "$WATCH_MODE" -eq 1 ]; then
  echo "[ArchiveWatcher] Auto pipeline watching $DOWNLOADS_DIR (and $TARGET_DIR) every 3s (Ctrl+C to stop)..."
  while true; do
    sweep_once || true
    sleep 3
  done
else
  sweep_once
fi
