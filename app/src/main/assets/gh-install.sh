#!/data/data/com.termux/files/usr/bin/env bash
# Downloads and installs an Android APK build job created by gh-notify.sh

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=lib-common.sh
if [ -f "$SCRIPT_DIR/lib-common.sh" ]; then
  . "$SCRIPT_DIR/lib-common.sh"
else
  log_info() { printf '[INFO] %s\n' "$*"; }
  log_warn() { printf '[WARN] %s\n' "$*"; }
  log_error() { printf '[ERROR] %s\n' "$*" >&2; }
  is_termux() { [ -d "/data/data/com.termux" ]; }
fi

JOB_FILE=""
DOWNLOAD_ONLY=0
MANUAL_FALLBACK="${GH_MANUAL_INSTALL_ON_FAIL:-1}"

while [ $# -gt 0 ]; do
  case "$1" in
    --job) JOB_FILE="$2"; shift 2 ;;
    --download-only) DOWNLOAD_ONLY=1; shift ;;
    --manual) MANUAL_FALLBACK=1; shift ;;
    *) log_error "Unknown option: $1"; exit 1 ;;
  esac
done

if [ -z "$JOB_FILE" ] || [ ! -f "$JOB_FILE" ]; then
  log_error "Valid --job <path> required"
  exit 1
fi

# Load job variables
# shellcheck source=/dev/null
. "$JOB_FILE"

OUT_DIR="${AI_DOWNLOADS_DIR:-$HOME/Downloads}"
if is_termux; then
  if [ -d "$HOME/storage/downloads" ]; then
    OUT_DIR="$HOME/storage/downloads"
  elif [ -d "/sdcard/Download" ]; then
    OUT_DIR="/sdcard/Download"
  fi
fi
mkdir -p "$OUT_DIR"

log_info "Fetching ${ASSET_NAME} for ${REPO} (${VERSION})..."

STAGE_DIR="$(mktemp -d)"
trap 'rm -rf "$STAGE_DIR"' EXIT

TARGET_FILE="$STAGE_DIR/$ASSET_NAME"

init_github_token || true
AUTH_HEADER=()
if [ -n "${GITHUB_TOKEN:-}" ]; then
  AUTH_HEADER=(-H "Authorization: token $GITHUB_TOKEN")
fi

if [ "$SRC_TYPE" = "artifact" ]; then
  # GitHub Actions artifact zip download requires auth and redirect
  curl -sSL "${AUTH_HEADER[@]}" -H "Accept: application/vnd.github.v3+json" \
    "$DL_URL" -o "$TARGET_FILE"
else
  curl -sSL "${AUTH_HEADER[@]}" -H "Accept: application/octet-stream" \
    "$DL_URL" -o "$TARGET_FILE"
fi

# Locate APKs
APK_TARGET=""
if [[ "$TARGET_FILE" =~ \.zip$ ]]; then
  unzip -q -o "$TARGET_FILE" -d "$STAGE_DIR/extracted"
  APK_TARGET="$(find "$STAGE_DIR/extracted" -type f -iname "*.apk" | head -n1 || true)"
elif [[ "$TARGET_FILE" =~ \.apk$ ]]; then
  APK_TARGET="$TARGET_FILE"
fi

if [ -z "$APK_TARGET" ] || [ ! -f "$APK_TARGET" ]; then
  log_error "No APK found in downloaded asset $ASSET_NAME"
  exit 1
fi

DEST_APK="$OUT_DIR/$(basename "$APK_TARGET")"
cp -f "$APK_TARGET" "$DEST_APK"
log_info "Saved APK to $DEST_APK"

if [ "$DOWNLOAD_ONLY" -eq 1 ]; then
  log_info "Download complete: $DEST_APK"
  exit 0
fi

install_failed=0
if is_termux && command -v termux-open >/dev/null 2>&1; then
  log_info "Launching Android package installer for $DEST_APK..."
  if ! termux-open --view --content-type "application/vnd.android.package-archive" "$DEST_APK"; then
    log_warn "Automatic termux-open launch failed"
    install_failed=1
  fi
elif command -v adb >/dev/null 2>&1 && get_adb_device >/dev/null 2>&1; then
  DEV="$(get_adb_device)"
  log_info "Installing onto ADB device $DEV..."
  if ! adb -s "$DEV" install -r -d "$DEST_APK"; then
    log_warn "ADB install failed"
    install_failed=1
  fi
else
  log_info "Manual install ready: $DEST_APK"
fi

if [ "$install_failed" -eq 1 ]; then
  if [ "$MANUAL_FALLBACK" -eq 1 ]; then
    log_warn "Automatic installation failed. Manual fallback enabled."
    if is_termux && command -v termux-notification >/dev/null 2>&1; then
      MANUAL_CMD="termux-open '$DEST_APK'"
      termux-notification \
        --id "fail_$(basename "$DEST_APK" | tr -cd 'A-Za-z0-9_')" \
        --title "Auto-Install Failed • Manual Install" \
        --content "Tap or run: $MANUAL_CMD" \
        --priority high \
        --button1 "Manual Install" \
        --button1-action "$MANUAL_CMD" || true
    fi
  fi
  exit 1
fi
