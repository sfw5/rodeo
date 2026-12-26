#!/data/data/com.termux/files/usr/bin/env bash
# Automatically watches or sweeps /storage/emulated/0/Download for new AI Studio / Android .zip
# exports (because Android 11+ blocks SAF folder pickers from selecting root Download/), moves them
# safely into ArchiveWatcher_Processed, extracts & builds Gradle projects using a persistent
# signing keystore (preventing signature mismatch loops), places resulting APKs into
# ArchiveWatcher_Built, and wakes Archive Watcher to install them automatically.
#
# Usage:
#   bash termux-watch-downloads.sh [TARGET_DIR] [--watch]
# Example:
#   bash termux-watch-downloads.sh /storage/emulated/0/Download/ai-studio --watch

set -euo pipefail

DOWNLOADS_DIR="${DOWNLOADS_DIR:-/storage/emulated/0/Download}"
TARGET_DIR="/storage/emulated/0/Download/ai-studio"
WATCH_MODE=0
RETURN_PKG="com.aistudio.archivewatcher.zpvktm"

for arg in "$@"; do
  case "$arg" in
    --watch) WATCH_MODE=1 ;;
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
  local tmp_dir="$HOME/aw_builds/apk_$stem"
  rm -rf "$tmp_dir"
  mkdir -p "$tmp_dir"
  unzip -q -o "$zip_path" "*.apk" "*.APK" -d "$tmp_dir" >/dev/null 2>&1 || unzip -q -o "$zip_path" -d "$tmp_dir" >/dev/null 2>&1 || true
  local best_apk
  best_apk="$(find "$tmp_dir" -type f -iname "*.apk" ! -iname "*androidTest*" ! -iname "*-unsigned.apk" | sort | head -n1 || true)"
  if [ -z "$best_apk" ]; then
    best_apk="$(find "$tmp_dir" -type f -iname "*.apk" ! -iname "*androidTest*" | sort | head -n1 || true)"
  fi
  if [ -n "$best_apk" ] && [ -f "$best_apk" ]; then
    cp -f "$best_apk" "$BUILT_DIR/${stem}.apk"
    rm -rf "$tmp_dir"
    echo "[ArchiveWatcher] Ready APK: $BUILT_DIR/${stem}.apk"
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
  local work_dir="$HOME/aw_builds/$stem"
  rm -rf "$work_dir"
  mkdir -p "$work_dir"
  unzip -q -o "$zip_path" -d "$work_dir" || return 1

  local top_items src_root
  top_items="$(find "$work_dir" -mindepth 1 -maxdepth 1 ! -name '__MACOSX')"
  if [ "$(printf '%s\n' "$top_items" | wc -l)" -eq 1 ] && [ -d "$top_items" ]; then
    src_root="$top_items"
  else
    src_root="$work_dir"
  fi
  rm -rf "$src_root/.build-outputs" 2>/dev/null || true

  sync_persistent_keystore "$src_root"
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
    local working_native="" sys_aidl=""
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
  local log_file="$BUILT_DIR/last_build.log"
  (
    cd "$src_root"
    if [ -f "./gradlew" ]; then
      chmod +x ./gradlew
      ./gradlew assembleDebug $init_arg -PawVersionCode="$NEXT_VC" -PawVersionName="$NEXT_VN" $aapt_arg --no-daemon --no-configuration-cache --stacktrace
    elif command -v gradle >/dev/null 2>&1; then
      gradle assembleDebug $init_arg -PawVersionCode="$NEXT_VC" -PawVersionName="$NEXT_VN" $aapt_arg --no-daemon --no-configuration-cache --stacktrace
    else
      echo "[ERROR] No ./gradlew or gradle found in $src_root" >&2
      exit 1
    fi
  ) >"$log_file" 2>&1 || return 1

  local built_apk
  built_apk="$(find "$src_root" -path "*/outputs/apk/*" -type f -iname "*.apk" ! -iname "*androidTest*" ! -iname "*-unsigned.apk" | sort | head -n1 || true)"
  if [ -z "$built_apk" ]; then
    built_apk="$(find "$src_root" -path "*/outputs/apk/*" -type f -iname "*.apk" ! -iname "*androidTest*" | sort | head -n1 || true)"
  fi
  if [ -n "$built_apk" ] && [ -f "$built_apk" ]; then
    rm -f "$BUILT_DIR/${stem}-"*"-debug.apk" "$BUILT_DIR/${stem}-debug.apk" 2>/dev/null || true
    cp -f "$built_apk" "$BUILT_DIR/${stem}-v${NEXT_VN}-debug.apk"
    echo "[ArchiveWatcher] Built APK ready: $BUILT_DIR/${stem}-v${NEXT_VN}-debug.apk (code=$NEXT_VC)"
    return 0
  fi
  return 1
}

sweep_once() {
  local produced_count=0
  shopt -s nullglob
  for zip_file in "$DOWNLOADS_DIR"/*.zip "$DOWNLOADS_DIR"/*.ZIP; do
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
      echo "[ArchiveWatcher] Moved $base -> $dest_zip"
      if printf '%s\n' "$entries" | grep -qiE '\.apk$'; then
        if process_apk_zip "$dest_zip" "$stem"; then
          produced_count=$((produced_count + 1))
        fi
      elif printf '%s\n' "$entries" | grep -qiE '(build\.gradle(\.kts)?$|settings\.gradle(\.kts)?$|(^|/)gradlew$)'; then
        if process_gradle_zip "$dest_zip" "$stem"; then
          produced_count=$((produced_count + 1))
        fi
      fi
    fi
  done
  shopt -u nullglob

  if [ "$produced_count" -gt 0 ] && command -v am >/dev/null 2>&1; then
    am start -a android.intent.action.MAIN \
      -n "${RETURN_PKG}/com.example.MainActivity" \
      --ez trigger_export_scan true >/dev/null 2>&1 || true
  fi
  return 0
}

sync_persistent_keystore ""

if [ "$WATCH_MODE" -eq 1 ]; then
  echo "[ArchiveWatcher] Auto pipeline watching $DOWNLOADS_DIR every 3s (Ctrl+C to stop)..."
  while true; do
    sweep_once || true
    sleep 3
  done
else
  sweep_once
fi
