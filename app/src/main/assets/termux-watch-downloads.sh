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

  sync_persistent_keystore "$src_root"
  if [ -n "${ANDROID_SDK_ROOT:-}" ] && [ ! -f "$src_root/local.properties" ]; then
    printf 'sdk.dir=%s\n' "$ANDROID_SDK_ROOT" > "$src_root/local.properties"
  fi

  local aapt_arg=""
  [ -n "$AAPT2_BIN" ] && aapt_arg="-Pandroid.aapt2FromMavenOverride=$AAPT2_BIN"
  local log_file="$BUILT_DIR/last_build.log"
  (
    cd "$src_root"
    if [ -f "./gradlew" ]; then
      chmod +x ./gradlew
      ./gradlew assembleDebug $aapt_arg --no-daemon --stacktrace
    elif command -v gradle >/dev/null 2>&1; then
      gradle assembleDebug $aapt_arg --no-daemon --stacktrace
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
    cp -f "$built_apk" "$BUILT_DIR/${stem}-debug.apk"
    echo "[ArchiveWatcher] Built APK ready: $BUILT_DIR/${stem}-debug.apk"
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
