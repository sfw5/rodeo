#!/data/data/com.termux/files/usr/bin/env bash
# Watches or sweeps /storage/emulated/0/Download for AI Studio / Android .zip exports
# (because Android 11+ blocks SAF folder pickers from selecting the root Downloads directory),
# verifies entries safely (blocking Zip Slip paths), and moves Android .zip exports into
# Archive Watcher's subfolder (default: /storage/emulated/0/Download/ai-studio).
#
# Usage:
#   bash termux-watch-downloads.sh [TARGET_DIR] [--watch] [--extract]
# Example (background loop every 3s while using AI Studio):
#   bash termux-watch-downloads.sh /storage/emulated/0/Download/ai-studio --watch

set -euo pipefail

DOWNLOADS_DIR="${DOWNLOADS_DIR:-/storage/emulated/0/Download}"
TARGET_DIR="/storage/emulated/0/Download/ai-studio"
WATCH_MODE=0
EXTRACT_MODE=0
RETURN_PKG="com.aistudio.archivewatcher.zpvktm"

for arg in "$@"; do
  case "$arg" in
    --watch) WATCH_MODE=1 ;;
    --extract) EXTRACT_MODE=1 ;;
    --pkg=*) RETURN_PKG="${arg#--pkg=}" ;;
    *)
      if [ -n "$arg" ]; then
        TARGET_DIR="$arg"
      fi
      ;;
  esac
done

mkdir -p "$TARGET_DIR" "$HOME/.archivewatcher"
SEEN_FILE="$HOME/.archivewatcher/seen_downloads.txt"
touch "$SEEN_FILE"

if ! command -v unzip >/dev/null 2>&1; then
  echo "[ArchiveWatcher] Installing unzip..."
  pkg install -y unzip >/dev/null 2>&1 || true
fi

is_android_export_zip() {
  local zip_path="$1"
  local entries
  entries="$(unzip -Z1 "$zip_path" 2>/dev/null || true)"
  [ -n "$entries" ] || return 1

  # Reject Zip Slip / absolute path entries
  if printf '%s\n' "$entries" | grep -qE '(^/|(^|/)\.\.(/|$))'; then
    echo "[ArchiveWatcher] Skipped unsafe path archive: $(basename "$zip_path")" >&2
    return 1
  fi

  printf '%s\n' "$entries" | grep -qiE '(\.apk$|build\.gradle(\.kts)?$|settings\.gradle(\.kts)?$|(^|/)gradlew$|(^|/)metadata\.json$)'
}

sweep_once() {
  local moved_count=0
  shopt -s nullglob
  for zip_file in "$DOWNLOADS_DIR"/*.zip "$DOWNLOADS_DIR"/*.ZIP; do
    [ -f "$zip_file" ] || continue
    local base
    base="$(basename "$zip_file")"

    # Skip incomplete browser transfers
    if [ -f "${zip_file}.crdownload" ] || [ -f "${zip_file}.part" ] || [ -f "${zip_file}.tmp" ]; then
      continue
    fi

    local size_mtime
    size_mtime="$(stat -c '%s:%Y' "$zip_file" 2>/dev/null || wc -c < "$zip_file")"
    local fp="${base}|${size_mtime}"
    if grep -Fxq "$fp" "$SEEN_FILE" 2>/dev/null; then
      continue
    fi

    if ! is_android_export_zip "$zip_file"; then
      printf '%s\n' "$fp" >> "$SEEN_FILE"
      continue
    fi

    local dest_zip="$TARGET_DIR/$base"
    if [ -e "$dest_zip" ]; then
      dest_zip="$TARGET_DIR/$(date +%s)_$base"
    fi

    if mv -f "$zip_file" "$dest_zip"; then
      printf '%s\n' "$fp" >> "$SEEN_FILE"
      moved_count=$((moved_count + 1))
      echo "[ArchiveWatcher] Moved $base -> $dest_zip"

      if [ "$EXTRACT_MODE" -eq 1 ]; then
        local stem
        stem="$(basename "$dest_zip" .zip | tr -cs 'A-Za-z0-9._-' '_' | sed 's/^_//;s/_$//')"
        local extract_dir="$TARGET_DIR/extracted/$stem"
        rm -rf "$extract_dir"
        mkdir -p "$extract_dir"
        unzip -q -o "$dest_zip" -d "$extract_dir" || true
        echo "[ArchiveWatcher] Extracted -> $extract_dir"
      fi
    fi
  done
  shopt -u nullglob

  if [ "$moved_count" -gt 0 ] && command -v am >/dev/null 2>&1; then
    am start -a android.intent.action.MAIN \
      -n "${RETURN_PKG}/com.example.MainActivity" \
      --ez trigger_export_scan true >/dev/null 2>&1 || true
  fi
  return 0
}

echo "[ArchiveWatcher] Downloads source: $DOWNLOADS_DIR"
echo "[ArchiveWatcher] Target folder:    $TARGET_DIR"

if [ "$WATCH_MODE" -eq 1 ]; then
  echo "[ArchiveWatcher] Watching Downloads every 3s (Ctrl+C to stop)..."
  while true; do
    sweep_once || true
    sleep 3
  done
else
  sweep_once
  echo "[ArchiveWatcher] Done."
fi
