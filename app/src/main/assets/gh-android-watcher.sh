#!/data/data/com.termux/files/usr/bin/env bash
# Polls configured GitHub repos for new Android APK builds (CI artifacts & Releases)

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=lib-common.sh
. "$SCRIPT_DIR/lib-common.sh"

MODE="once"
DRY_RUN=0
INIT_ONLY=0
USE_WAKELOCK=0
POLL_INTERVAL="${GH_WATCH_INTERVAL:-120}"

usage() {
  cat <<EOF
Usage: $(basename "$0") [options]

Android GitHub Build Watcher

Options:
  --once             Check all repos once and exit (default)
  --daemon           Continuously poll every \$GH_WATCH_INTERVAL seconds (default: 120s)
  --interval <sec>   Polling interval in seconds (implies --daemon)
  --wake-lock        Hold Termux wake lock while running in daemon mode
  --init             Mark current latest Android builds as seen without notifying
  --dry-run          Print detected new builds without notifying or updating state
  -c, --config <f>   Path to repos.conf
  -h, --help         Show this help message
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --once) MODE="once"; shift ;;
    --daemon) MODE="daemon"; shift ;;
    --interval) POLL_INTERVAL="$2"; MODE="daemon"; shift 2 ;;
    --wake-lock) USE_WAKELOCK=1; shift ;;
    --init) INIT_ONLY=1; shift ;;
    --dry-run) DRY_RUN=1; shift ;;
    -c|--config) CONFIG_FILE="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) log_error "Unknown argument: $1"; usage; exit 1 ;;
  esac
done

require_deps
init_github_token

if [ ! -f "$CONFIG_FILE" ]; then
  log_error "Config file not found: $CONFIG_FILE"
  exit 1
fi

cleanup_wakelock() {
  if [ "$USE_WAKELOCK" -eq 1 ] && command -v termux-wake-unlock >/dev/null 2>&1; then
    termux-wake-unlock >/dev/null 2>&1 || true
  fi
}

if [ "$USE_WAKELOCK" -eq 1 ] && command -v termux-wake-lock >/dev/null 2>&1; then
  termux-wake-lock >/dev/null 2>&1 || true
  trap cleanup_wakelock EXIT INT TERM
fi

trigger_notify() {
  local repo="$1" src_type="$2" asset_id="$3" asset_name="$4"
  local version="$5" dl_url="$6" size="$7" install_mode="$8" branch="$9" html_url="${10}"

  if [ "$INIT_ONLY" -eq 1 ]; then
    log_info "[INIT] Marked seen: $repo ($src_type) -> $asset_name [$version]"
    mark_seen "${repo}|${src_type}|${asset_id}"
    return 0
  fi

  if [ "$DRY_RUN" -eq 1 ]; then
    log_info "[DRY-RUN] Android build ready: $repo ($src_type) | $asset_name ($version, $(human_size "$size"))"
    return 0
  fi

  local notify_args=(
    --repo "$repo"
    --type "$src_type"
    --id "$asset_id"
    --name "$asset_name"
    --version "$version"
    --url "$dl_url"
    --size "$size"
    --mode "$install_mode"
    --branch "$branch"
    --html-url "$html_url"
  )

  local env_type
  env_type="$(detect_notify_env)"
  if [ "$env_type" = "cli" ] || [ "$env_type" = "termux" ]; then
    if "$SCRIPT_DIR/gh-notify.sh" "${notify_args[@]}"; then
      mark_seen "${repo}|${src_type}|${asset_id}"
    else
      log_error "Notification failed for $repo ($asset_name); will retry on next poll"
    fi
  else
    mark_seen "${repo}|${src_type}|${asset_id}"
    "$SCRIPT_DIR/gh-notify.sh" "${notify_args[@]}" &
  fi
}

check_artifacts() {
  local repo="$1" branch_filter="$2" asset_regex="$3" install_mode="$4"

  if [ -z "${GITHUB_TOKEN:-}" ]; then
    log_warn "Skipping artifacts for $repo (GITHUB_TOKEN or 'gh auth login' required to download Actions artifacts)"
    return 0
  fi

  # GitHub Actions artifact names (e.g. debug-apk, release-apk, app-debug) rarely end in .apk
  local effective_regex="$asset_regex"
  if [ -z "$effective_regex" ] || [ "$effective_regex" = '.*\.apk$' ]; then
    effective_regex='(apk|debug|release)'
  fi

  local query="/repos/${repo}/actions/runs?status=completed&conclusion=success&per_page=5"
  if [ "$branch_filter" != "*" ] && [ -n "$branch_filter" ]; then
    query="${query}&branch=$(url_encode "$branch_filter")"
  fi

  local runs_json
  runs_json="$(gh_api_get "$query")" || return 0

  local handled_names=""

  while IFS=$'\t' read -r run_id run_num head_branch head_sha html_url; do
    [ -n "$run_id" ] || continue
    local artifacts_json
    artifacts_json="$(gh_api_get "/repos/${repo}/actions/runs/${run_id}/artifacts?per_page=30")" || continue

    while IFS=$'\t' read -r art_id art_name art_size dl_url; do
      [ -n "$art_id" ] || continue

      if ! printf '%s' "$art_name" | grep -Eiq "$effective_regex"; then
        continue
      fi

      local state_key="${repo}|artifact|${art_id}"
      if is_seen "$state_key"; then
        handled_names="${handled_names}|${art_name}|"
        continue
      fi

      if [[ "$handled_names" == *"|${art_name}|"* ]]; then
        [ "$DRY_RUN" -eq 0 ] && mark_seen "$state_key"
        continue
      fi

      handled_names="${handled_names}|${art_name}|"
      local short_sha="${head_sha:0:7}"
      local version="run #${run_num} (${head_branch}@${short_sha})"

      trigger_notify \
        "$repo" "artifact" "$art_id" "${art_name}.zip" \
        "$version" "$dl_url" "$art_size" "$install_mode" "$head_branch" "$html_url"

    done < <(printf '%s' "$artifacts_json" | jq -r '
      .artifacts[]
      | select(.expired == false)
      | [.id, .name, .size_in_bytes, .archive_download_url]
      | @tsv
    ')
  done < <(printf '%s' "$runs_json" | jq -r '
    .workflow_runs[]
    | [.id, .run_number, .head_branch, .head_sha, .html_url]
    | @tsv
  ')
}

check_releases() {
  local repo="$1" tag_mode="$2" asset_regex="$3" install_mode="$4"
  local rel_json

  if [ "$tag_mode" = "prerelease" ]; then
    local list_json
    list_json="$(gh_api_get "/repos/${repo}/releases?per_page=3")" || return 0
    rel_json="$(printf '%s' "$list_json" | jq '.[0] // empty')"
  else
    rel_json="$(gh_api_get "/repos/${repo}/releases/latest")" || return 0
  fi

  [ -n "$rel_json" ] || return 0

  local tag_name html_url
  tag_name="$(printf '%s' "$rel_json" | jq -r '.tag_name // empty')"
  html_url="$(printf '%s' "$rel_json" | jq -r '.html_url // empty')"
  [ -n "$tag_name" ] || return 0

  while IFS=$'\t' read -r asset_id asset_name asset_size api_asset_url; do
    [ -n "$asset_id" ] || continue

    if ! printf '%s' "$asset_name" | grep -Eiq "$asset_regex"; then
      continue
    fi

    local state_key="${repo}|release|${asset_id}"
    if is_seen "$state_key"; then
      continue
    fi

    trigger_notify \
      "$repo" "release" "$asset_id" "$asset_name" \
      "$tag_name" "$api_asset_url" "$asset_size" "$install_mode" "$tag_name" "$html_url"

  done < <(printf '%s' "$rel_json" | jq -r '
    .assets[]?
    | select(.name | test("\\.(apk|zip)$"; "i"))
    | [.id, .name, .size, .url]
    | @tsv
  ')
}

poll_all_repos() {
  log_info "Checking Android repos from $CONFIG_FILE..."
  while IFS= read -r raw_line || [ -n "$raw_line" ]; do
    local line="${raw_line%%#*}"
    line="$(trim "$line")"
    [ -n "$line" ] || continue

    IFS='|' read -r repo src_type branch_or_tag asset_regex install_mode <<< "$line"
    repo="$(trim "${repo:-}")"
    src_type="$(trim "${src_type:-release}")"
    branch_or_tag="$(trim "${branch_or_tag:-*}")"
    asset_regex="$(trim "${asset_regex:-.*\.apk$}")"
    install_mode="$(trim "${install_mode:-termux}")"

    [ -n "$repo" ] || continue

    case "$src_type" in
      artifact)
        check_artifacts "$repo" "$branch_or_tag" "$asset_regex" "$install_mode"
        ;;
      release)
        check_releases "$repo" "$branch_or_tag" "$asset_regex" "$install_mode"
        ;;
      both)
        check_artifacts "$repo" "$branch_or_tag" "$asset_regex" "$install_mode"
        check_releases "$repo" "*" "$asset_regex" "$install_mode"
        ;;
      *)
        log_warn "Unknown source type '$src_type' for $repo"
        ;;
    esac
  done < "$CONFIG_FILE"

  [ "$MODE" = "once" ] && wait || true
}

if [ "$MODE" = "daemon" ]; then
  log_info "Starting Android build watcher daemon (interval: ${POLL_INTERVAL}s)"
  while true; do
    poll_all_repos
    sleep "$POLL_INTERVAL"
  done
else
  poll_all_repos
fi
