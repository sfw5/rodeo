#!/data/data/com.termux/files/usr/bin/env bash
# Watches linked AI Studio export folders (Downloads / Builds) for new .zip files:
# - APK zips -> extracts & installs on Android (Termux or ADB)
# - AI Studio source zips -> extracts, preserves build-apk.yml, & pushes to GitHub

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
. "$SCRIPT_DIR/lib-common.sh"

ZIPS_CONF="${AI_ZIPS_CONF:-$SCRIPT_DIR/zips.conf}"
PROJECTS_DIR="${AI_PROJECTS_DIR:-$HOME/ai-projects}"
SEEN_ZIPS_DB="$STATE_DIR/processed_zips.db"
POLL_INTERVAL="${AI_DROP_INTERVAL:-30}"

mkdir -p "$PROJECTS_DIR"
touch "$SEEN_ZIPS_DB"

# Auto-link Downloads / Builds folders and Termux:Boot symlink if running in Termux
setup_links() {
  if is_termux; then
    if [ ! -e "$HOME/ai-exports" ] && [ -d "/storage/emulated/0/Download" ]; then
      ln -sfn "/storage/emulated/0/Download" "$HOME/ai-exports"
    fi
    if [ ! -e "$HOME/builds" ] && [ -d "/storage/emulated/0/Builds" ]; then
      ln -sfn "/storage/emulated/0/Builds" "$HOME/builds"
    fi
    if [ -L "$HOME/.termux" ] && [ ! -d "$HOME/.termux" ]; then
      rm -f "$HOME/.termux"
    elif [ -e "$HOME/.termux" ] && [ ! -d "$HOME/.termux" ]; then
      mv "$HOME/.termux" "$HOME/.termux.bak"
    fi
    mkdir -p "$HOME/.termux/boot"
    local boot_runner="$SCRIPT_DIR/boot-gh-watcher.sh"
    if [ ! -f "$boot_runner" ]; then
      cat > "$boot_runner" <<BOOTEOF
#!/data/data/com.termux/files/usr/bin/env bash
termux-wake-lock || true
"$SCRIPT_DIR/gh-android-watcher.sh" --daemon --wake-lock >/dev/null 2>&1 &
"$SCRIPT_DIR/gh-zip-watcher.sh" --daemon >/dev/null 2>&1 &
BOOTEOF
      chmod +x "$boot_runner"
    fi
    ln -sfn "$boot_runner" "$HOME/.termux/boot/start-gh-watcher.sh"
  else
    if [ ! -e "$HOME/ai-exports" ] && [ -d "$HOME/Downloads" ]; then
      ln -sfn "$HOME/Downloads" "$HOME/ai-exports"
    fi
  fi
}

sha256_file() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  else
    shasum -a 256 "$1" | awk '{print $1}'
  fi
}

is_zip_seen() { grep -Fxq "$1" "$SEEN_ZIPS_DB" 2>/dev/null; }
mark_zip_seen() { is_zip_seen "$1" || printf '%s\n' "$1" >> "$SEEN_ZIPS_DB"; }

write_default_workflow() {
  local wf_dir="$1/.github/workflows"
  mkdir -p "$wf_dir"
  cat << 'EOF' > "$wf_dir/build-apk.yml"
name: Build APK

on:
  push:
    branches: [main]
  workflow_dispatch:

jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4

      - name: Set up JDK 21
        uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: "21"

      - name: Set up Gradle
        uses: gradle/actions/setup-gradle@v4

      - name: Accept Android SDK Licenses
        run: |
          SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"
          if [ -x "$SDK_ROOT/cmdline-tools/latest/bin/sdkmanager" ]; then
            yes | "$SDK_ROOT/cmdline-tools/latest/bin/sdkmanager" --licenses >/dev/null 2>&1 || true
          fi

      - name: Restore persistent debug keystore
        env:
          DEBUG_KEYSTORE_BASE64: ${{ secrets.DEBUG_KEYSTORE_BASE64 }}
        run: |
          mkdir -p ~/.android
          if [ -n "$DEBUG_KEYSTORE_BASE64" ]; then
            printf '%s' "$DEBUG_KEYSTORE_BASE64" | tr -d '[:space:]' | base64 --decode > debug.keystore
          elif [ -f debug.keystore.base64 ]; then
            tr -d '[:space:]' < debug.keystore.base64 | base64 --decode > debug.keystore
          elif [ ! -f debug.keystore ]; then
            keytool -genkeypair -noprompt -keystore debug.keystore \
              -storepass android -alias androiddebugkey -keypass android \
              -keyalg RSA -keysize 2048 -validity 10000 \
              -dname "CN=Android Debug,O=Android,C=US"
          fi
          cp debug.keystore ~/.android/debug.keystore

      - name: Restore google-services.json (if secret is set)
        env:
          GOOGLE_SERVICES_B64: ${{ secrets.GOOGLE_SERVICES_JSON_BASE64 }}
        run: |
          if [ -n "$GOOGLE_SERVICES_B64" ]; then
            printf '%s' "$GOOGLE_SERVICES_B64" | tr -d '[:space:]' | base64 --decode > app/google-services.json
          fi

      - name: Build Debug APK
        run: |
          chmod +x gradlew
          ./gradlew assembleDebug --stacktrace

      - name: Upload APK artifact
        uses: actions/upload-artifact@v4
        with:
          name: debug-apk
          path: app/build/outputs/apk/debug/*.apk
EOF
}

match_repo_for_zip() {
  local candidates="$1"
  [ -f "$ZIPS_CONF" ] || return 1
  while IFS= read -r raw_line || [ -n "$raw_line" ]; do
    local line="${raw_line%%#*}"
    line="$(trim "$line")"
    [ -n "$line" ] || continue
    IFS='|' read -r pattern repo <<< "$line"
    pattern="$(trim "${pattern:-}")"
    repo="$(trim "${repo:-}")"
    [ -n "$pattern" ] && [ -n "$repo" ] || continue
    if printf '%s\n' "$candidates" | grep -Eiq "$pattern"; then
      printf '%s' "$repo"
      return 0
    fi
  done < "$ZIPS_CONF"
  return 1
}

install_extracted_apks() {
  local extract_dir="$1"
  local zip_name="$2"
  local abi apk_list kept=""
  apk_list="$(find "$extract_dir" -type f -iname "*.apk" | sort)"
  [ -n "$apk_list" ] || return 1

  abi="$(detect_android_abi || true)"
  while IFS= read -r apk; do
    [ -n "$apk" ] || continue
    local base
    base="$(basename "$apk" | tr '[:upper:]' '[:lower:]')"
    if printf '%s' "$base" | grep -Eq '(^|[-_.])(arm64-v8a|armeabi-v7a|armeabi|x86_64|x86)([-_.]|$)'; then
      [ -n "$abi" ] && printf '%s' "$base" | grep -qi "$abi" && kept="${kept}${apk}"$'\n'
    else
      kept="${kept}${apk}"$'\n'
    fi
  done <<< "$apk_list"
  [ -z "$kept" ] && kept="$apk_list"

  while IFS= read -r apk; do
    [ -n "$apk" ] || continue
    local install_failed=0
    local dest="$apk"
    if is_termux && command -v termux-open >/dev/null 2>&1; then
      if [ -d "$HOME/storage/downloads" ]; then
        dest="$HOME/storage/downloads/$(basename "$apk")"
        cp -f "$apk" "$dest"
      elif [ -d "/sdcard/Download" ]; then
        dest="/sdcard/Download/$(basename "$apk")"
        cp -f "$apk" "$dest"
      fi
      log_info "Launching Android installer for $dest"
      if ! termux-open --view --content-type "application/vnd.android.package-archive" "$dest"; then
        log_warn "termux-open automatic launch failed for $dest"
        install_failed=1
      fi
    elif command -v adb >/dev/null 2>&1 && get_adb_device >/dev/null 2>&1; then
      local dev
      dev="$(get_adb_device)"
      log_info "Installing $(basename "$apk") via ADB onto $dev..."
      if ! adb -s "$dev" install -r -d "$apk"; then
        log_warn "ADB automatic install failed for $apk"
        install_failed=1
      fi
    else
      log_info "Extracted APK saved to $apk"
    fi

    if [ "$install_failed" -eq 1 ] && [ "${AI_MANUAL_INSTALL_ON_FAIL:-1}" -eq 1 ]; then
      log_warn "Automatic install failed. Providing manual install fallback for $(basename "$apk")..."
      if is_termux && command -v termux-notification >/dev/null 2>&1; then
        local manual_cmd="termux-open '$dest'"
        termux-notification \
          --id "gh_manual_apk_$(basename "$apk" | tr -cd 'A-Za-z0-9_')" \
          --title "Auto-Install Failed • Manual Install" \
          --content "Run or tap: $manual_cmd" \
          --priority high \
          --button1 "Manual Install" \
          --button1-action "$manual_cmd" || true
      fi
      send_android_toast "Auto-Install Failed" "Manual install ready: termux-open $(basename "$apk")"
    fi
  done <<< "$kept"

  send_android_toast "APK Ready" "Extracted from $zip_name"
}

sync_source_zip_to_github() {
  local src_root="$1"
  local repo="$2"
  local zip_name="$3"

  init_github_token
  export GH_TOKEN="${GITHUB_TOKEN:-}"
  command -v git >/dev/null 2>&1 || { log_error "git not installed"; return 1; }

  local repo_dir="$PROJECTS_DIR/${repo//\//_}"
  if [ ! -d "$repo_dir/.git" ]; then
    log_info "Cloning $repo into $repo_dir..."
    if command -v gh >/dev/null 2>&1 && [ -n "${GH_TOKEN:-}" ]; then
      gh repo clone "$repo" "$repo_dir"
    else
      git clone "https://github.com/${repo}.git" "$repo_dir"
    fi
  else
    log_info "Pulling latest $repo..."
    git -C "$repo_dir" pull --ff-only || true
  fi

  # Preserve existing CI workflows, google-services.json, and default_web_client_id
  local keep_dir
  keep_dir="$(mktemp -d)"
  [ -d "$repo_dir/.github/workflows" ] && cp -a "$repo_dir/.github/workflows" "$keep_dir/workflows"
  [ -f "$repo_dir/app/google-services.json" ] && cp -a "$repo_dir/app/google-services.json" "$keep_dir/google-services.json"

  local preserved_client_id=""
  local old_strings="$repo_dir/app/src/main/res/values/strings.xml"
  if [ -f "$old_strings" ]; then
    preserved_client_id="$(grep -oE '<string[^>]*name="default_web_client_id"[^>]*>[^<]+</string>' "$old_strings" || true)"
  fi

  # Replace working tree cleanly while preserving .git
  find "$repo_dir" -mindepth 1 -maxdepth 1 ! -name '.git' -exec rm -rf {} +
  cp -a "$src_root/." "$repo_dir/"

  # Restore preserved CI workflow (or add default fixed build-apk.yml if missing)
  if [ -d "$keep_dir/workflows" ]; then
    mkdir -p "$repo_dir/.github"
    rm -rf "$repo_dir/.github/workflows"
    cp -a "$keep_dir/workflows" "$repo_dir/.github/workflows"
  elif [ ! -f "$repo_dir/.github/workflows/build-apk.yml" ]; then
    write_default_workflow "$repo_dir"
  fi

  [ -f "$keep_dir/google-services.json" ] && [ ! -f "$repo_dir/app/google-services.json" ] && \
    cp -a "$keep_dir/google-services.json" "$repo_dir/app/google-services.json"

  local new_strings="$repo_dir/app/src/main/res/values/strings.xml"
  if [ -n "$preserved_client_id" ] && [ -f "$new_strings" ] && ! grep -q 'default_web_client_id' "$new_strings"; then
    sed -i "s|</resources>|    $preserved_client_id\n</resources>|" "$new_strings"
  fi

  [ -f "$repo_dir/gradlew" ] && chmod +x "$repo_dir/gradlew"
  rm -rf "$keep_dir"

  git -C "$repo_dir" add -A
  if git -C "$repo_dir" diff --cached --quiet; then
    log_info "No code changes detected in $zip_name for $repo."
    return 0
  fi

  git -C "$repo_dir" commit -m "Sync AI Studio export: $zip_name"
  git -C "$repo_dir" push
  log_info "Pushed $zip_name -> $repo (GitHub Actions building APK...)"
  send_android_toast "Building APK on GitHub" "Pushed $zip_name to $repo"
}

process_zip_file() {
  local zip_path="$1"
  local explicit_repo="${2:-}"
  [ -f "$zip_path" ] || return 0

  local zip_name sha
  zip_name="$(basename "$zip_path")"
  sha="$(sha256_file "$zip_path")"
  local state_key="${sha}|${zip_name}"

  if [ -z "$explicit_repo" ] && is_zip_seen "$state_key"; then
    return 0
  fi

  local entries
  entries="$(unzip -Z1 "$zip_path" 2>/dev/null || true)"
  [ -n "$entries" ] || return 0

  local has_apk has_android_src
  has_apk="$(printf '%s\n' "$entries" | grep -i '\.apk$' | head -n1 || true)"
  has_android_src="$(printf '%s\n' "$entries" | grep -E '(^|/)app/build\.gradle(\.kts)?$' | head -n1 || true)"

  # Ignore non-Android / unrelated zips in Downloads unless explicitly passed
  if [ -z "$has_apk" ] && [ -z "$has_android_src" ] && [ -z "$explicit_repo" ]; then
    return 0
  fi

  local stage_dir
  stage_dir="$(mktemp -d)"
  unzip -o -q "$zip_path" -d "$stage_dir"

  if [ -n "$has_apk" ]; then
    log_info "Detected APK archive: $zip_name"
    mark_zip_seen "$state_key"
    install_extracted_apks "$stage_dir" "$zip_name"
    rm -rf "$stage_dir"
    return 0
  fi

  # Unwrap single top-level directory if present
  local src_root="$stage_dir"
  local top_items
  top_items="$(find "$stage_dir" -mindepth 1 -maxdepth 1 ! -name '__MACOSX')"
  if [ "$(printf '%s\n' "$top_items" | wc -l)" -eq 1 ] && [ -d "$top_items" ]; then
    src_root="$top_items"
  fi

  local meta_name="" gradle_name=""
  if [ -f "$src_root/metadata.json" ]; then
    meta_name="$(jq -r '.name // empty' "$src_root/metadata.json" 2>/dev/null || true)"
  fi
  for sf in "$src_root/settings.gradle.kts" "$src_root/settings.gradle"; do
    if [ -f "$sf" ]; then
      gradle_name="$(grep -oE 'rootProject\.name\s*=\s*["'\''][^"'\'']+["'\'']' "$sf" | sed -E 's/.*["'\'']([^"'\'']+)["'\''].*/\1/' || true)"
      break
    fi
  done

  local target_repo="$explicit_repo"
  if [ -z "$target_repo" ]; then
    local candidates
    candidates="$(printf '%s\n%s\n%s\n' "$zip_name" "$meta_name" "$gradle_name")"
    target_repo="$(match_repo_for_zip "$candidates" || true)"
  fi

  if [ -z "$target_repo" ]; then
    log_warn "Skipped unmapped AI Studio zip '$zip_name' (add pattern to $ZIPS_CONF or run: $(basename "$0") '$zip_path' OWNER/REPO)"
    rm -rf "$stage_dir"
    return 0
  fi

  log_info "Matched AI Studio export '$zip_name' -> $target_repo"
  mark_zip_seen "$state_key"
  sync_source_zip_to_github "$src_root" "$target_repo" "$zip_name"
  rm -rf "$stage_dir"
}

scan_linked_folders() {
  local init_only="${1:-0}"
  for dir in "$HOME/ai-exports" "$HOME/builds"; do
    [ -d "$dir" ] || continue
    while IFS= read -r -d '' zf; do
      if [ "$init_only" -eq 1 ]; then
        local sha
        sha="$(sha256_file "$zf")"
        mark_zip_seen "${sha}|$(basename "$zf")"
      else
        process_zip_file "$zf"
      fi
    done < <(find -L "$dir" -maxdepth 1 -type f -iname "*.zip" -print0 2>/dev/null)
  done
}

require_deps
setup_links

case "${1:-}" in
  --init)
    scan_linked_folders 1
    log_info "Marked existing .zip files in linked folders as processed."
    ;;
  --daemon)
    log_info "Watching ~/ai-exports and ~/builds every ${POLL_INTERVAL}s..."
    while true; do
      scan_linked_folders 0
      sleep "$POLL_INTERVAL"
    done
    ;;
  --once|"")
    scan_linked_folders 0
    ;;
  *)
    process_zip_file "$1" "${2:-}"
    ;;
esac
