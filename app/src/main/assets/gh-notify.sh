#!/data/data/com.termux/files/usr/bin/env bash
# Notifies about ready Android builds and prompts to Download/Install onto Android device

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=lib-common.sh
. "$SCRIPT_DIR/lib-common.sh"

REPO="" SRC_TYPE="" ASSET_ID="" ASSET_NAME="" VERSION=""
DL_URL="" SIZE="0" INSTALL_MODE="auto" BRANCH="" HTML_URL=""

while [ $# -gt 0 ]; do
  case "$1" in
    --repo) REPO="$2"; shift 2 ;;
    --type) SRC_TYPE="$2"; shift 2 ;;
    --id) ASSET_ID="$2"; shift 2 ;;
    --name) ASSET_NAME="$2"; shift 2 ;;
    --version) VERSION="$2"; shift 2 ;;
    --url) DL_URL="$2"; shift 2 ;;
    --size) SIZE="$2"; shift 2 ;;
    --mode) INSTALL_MODE="$2"; shift 2 ;;
    --branch) BRANCH="$2"; shift 2 ;;
    --html-url) HTML_URL="$2"; shift 2 ;;
    *) log_error "Unknown option: $1"; exit 1 ;;
  esac
done

HUMAN_SZ="$(human_size "$SIZE")"
TITLE="Android Build Ready: $REPO"
SUMMARY="${ASSET_NAME} (${VERSION}) • ${HUMAN_SZ} • Mode: ${INSTALL_MODE}"

JOB_ID="$(printf '%s_%s_%s' "${REPO//\//_}" "$SRC_TYPE" "$ASSET_ID" | tr -cd 'A-Za-z0-9_.-')"
JOB_FILE="$JOBS_DIR/${JOB_ID}.env"

cat > "$JOB_FILE" <<EOF
REPO=$(printf '%q' "$REPO")
SRC_TYPE=$(printf '%q' "$SRC_TYPE")
ASSET_ID=$(printf '%q' "$ASSET_ID")
ASSET_NAME=$(printf '%q' "$ASSET_NAME")
VERSION=$(printf '%q' "$VERSION")
DL_URL=$(printf '%q' "$DL_URL")
SIZE=$(printf '%q' "$SIZE")
INSTALL_MODE=$(printf '%q' "$INSTALL_MODE")
BRANCH=$(printf '%q' "$BRANCH")
HTML_URL=$(printf '%q' "$HTML_URL")
EOF

run_installer() {
  exec "$SCRIPT_DIR/gh-install.sh" --job "$JOB_FILE" "$@"
}

ENV_TYPE="$(detect_notify_env)"
log_info "Notifying [$ENV_TYPE]: $TITLE -> $SUMMARY"

case "$ENV_TYPE" in
  termux)
    BASH_BIN="$(command -v bash)"
    PREFIX_BIN="${PREFIX:-/data/data/com.termux/files/usr}/bin"
    NOTIF_ID="gh_apk_${JOB_ID}"

    if ! command -v termux-notification >/dev/null 2>&1; then
      log_error "termux-notification not found. Run: pkg install termux-api (and install the Termux:API app)"
      exit 1
    fi

    # 1. Fire immediate Build Successful notification
    termux-notification \
      --id "$NOTIF_ID" \
      --title "Build Successful: $REPO" \
      --content "${ASSET_NAME} (${VERSION}) • ${HUMAN_SZ} • Downloading..." \
      --priority high \
      --sound \
      --vibrate 200,100,200 || true

    # 2. Auto-download by default (set GH_AUTO_DOWNLOAD=0 to skip)
    if [ "${GH_AUTO_DOWNLOAD:-1}" -eq 1 ] && [ -x "$SCRIPT_DIR/gh-install.sh" ]; then
      "$BASH_BIN" "$SCRIPT_DIR/gh-install.sh" --job "$JOB_FILE" --download-only || true
    fi

    # 3. If INSTALL_MODE=auto, attempt automatic install immediately, with manual install fallback
    if [ "$INSTALL_MODE" = "auto" ] && [ -x "$SCRIPT_DIR/gh-install.sh" ]; then
      log_info "Auto-install mode enabled. Executing automatic install..."
      if ! "$BASH_BIN" "$SCRIPT_DIR/gh-install.sh" --job "$JOB_FILE"; then
        log_warn "Automatic install failed. Prompting for manual install..."
        MANUAL_CMD="export PATH='${PREFIX_BIN}':\"\$PATH\"; '$BASH_BIN' '$SCRIPT_DIR/gh-install.sh' --job '$JOB_FILE'; termux-notification-remove '$NOTIF_ID'"
        DISMISS_CMD="export PATH='${PREFIX_BIN}':\"\$PATH\"; rm -f '$JOB_FILE'; termux-notification-remove '$NOTIF_ID'"
        termux-notification \
          --id "$NOTIF_ID" \
          --title "Auto-Install Failed • Manual Install" \
          --content "$REPO • Automatic install failed. Tap for manual install." \
          --priority high \
          --sound \
          --vibrate 300,150,300 \
          --action "$MANUAL_CMD" \
          --button1 "Manual Install" \
          --button1-action "$MANUAL_CMD" \
          --button2 "Dismiss" \
          --button2-action "$DISMISS_CMD"
        exit 0
      fi
      exit 0
    fi

    # 4. Standard notification with Install Prompt (tap body or button1) and explicit Termux PATH
    INSTALL_CMD="export PATH='${PREFIX_BIN}':\"\$PATH\"; '$BASH_BIN' '$SCRIPT_DIR/gh-install.sh' --job '$JOB_FILE'; termux-notification-remove '$NOTIF_ID'"
    DOWNLOAD_CMD="export PATH='${PREFIX_BIN}':\"\$PATH\"; '$BASH_BIN' '$SCRIPT_DIR/gh-install.sh' --job '$JOB_FILE' --download-only; termux-notification-remove '$NOTIF_ID'"
    DISMISS_CMD="export PATH='${PREFIX_BIN}':\"\$PATH\"; rm -f '$JOB_FILE'; termux-notification-remove '$NOTIF_ID'"

    termux-notification \
      --id "$NOTIF_ID" \
      --title "Build Successful • Ready to Install" \
      --content "$REPO • ${ASSET_NAME} (${VERSION}) • ${HUMAN_SZ}" \
      --priority high \
      --sound \
      --vibrate 200,100,200 \
      --action "$INSTALL_CMD" \
      --button1 "Install APK" \
      --button1-action "$INSTALL_CMD" \
      --button2 "Download Only" \
      --button2-action "$DOWNLOAD_CMD" \
      --button3 "Dismiss" \
      --button3-action "$DISMISS_CMD"
    ;;

  macos-adb)
    ADB_DEV="$(get_adb_device || echo "No ADB device detected")"
    osascript -e "display notification \"${SUMMARY//\"/\\\"}\" with title \"${TITLE//\"/\\\"}\"" || true
    CHOICE="$(osascript -e "
      display dialog \"New Android APK build is ready!\n\nRepo: ${REPO}\nFile: ${ASSET_NAME}\nVersion: ${VERSION}\nSize: ${HUMAN_SZ}\nTarget ADB Device: ${ADB_DEV}\" \
        with title \"Android Build Ready\" \
        buttons {\"Skip\", \"Download Only\", \"Install via ADB\"} \
        default button \"Install via ADB\" \
        with icon note
    " 2>/dev/null || true)"

    if [[ "$CHOICE" == *"Install via ADB"* ]]; then
      run_installer
    elif [[ "$CHOICE" == *"Download Only"* ]]; then
      run_installer --download-only
    fi
    ;;

  linux-adb)
    ADB_DEV="$(get_adb_device || echo "No ADB device connected")"
    if command -v notify-send >/dev/null 2>&1; then
      notify-send -u normal -a "Android Build Watcher" "$TITLE" "$SUMMARY (ADB: $ADB_DEV)" || true
    fi

    PROMPT_TEXT="New Android APK build is ready!\n\nRepo: $REPO\nBuild: $VERSION\nArtifact: $ASSET_NAME\nSize: $HUMAN_SZ\nADB Device: $ADB_DEV\n\nDownload and install onto Android device?"

    if command -v zenity >/dev/null 2>&1; then
      if zenity --question \
        --title="$TITLE" \
        --text="$PROMPT_TEXT" \
        --ok-label="Install via ADB" \
        --cancel-label="Skip" \
        --width=430 2>/dev/null
      then
        run_installer
      fi
    elif command -v kdialog >/dev/null 2>&1; then
      if kdialog --title "$TITLE" --yesno "$(printf '%b' "$PROMPT_TEXT")" \
        --yes-label "Install via ADB" --no-label "Skip" 2>/dev/null
      then
        run_installer
      fi
    else
      log_warn "No GUI dialog tool found. Install via ADB manually: $SCRIPT_DIR/gh-install.sh --job '$JOB_FILE'"
    fi
    ;;

  cli)
    ADB_DEV="$(get_adb_device || echo "none")"
    printf '\n========================================\n'
    printf '  %s\n' "$TITLE"
    printf '  %s\n' "$SUMMARY"
    printf '  ADB Device: %s\n' "$ADB_DEV"
    [ -n "$HTML_URL" ] && printf '  URL: %s\n' "$HTML_URL"
    printf '========================================\n'

    if [ -t 0 ]; then
      printf '[i] Install on Android  [d] Download APK only  [n] Skip: '
      read -r ans
      case "$ans" in
        i|I) run_installer ;;
        d|D) run_installer --download-only ;;
        *) log_info "Skipped. Run later: $SCRIPT_DIR/gh-install.sh --job '$JOB_FILE'" ;;
      esac
    else
      log_info "Non-interactive shell. Run manually: $SCRIPT_DIR/gh-install.sh --job '$JOB_FILE'"
    fi
    ;;
esac
