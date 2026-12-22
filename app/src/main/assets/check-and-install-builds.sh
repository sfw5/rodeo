#!/data/data/com.termux/files/usr/bin/env bash
# Termux:Widget Shortcut (~/.shortcuts/Install-New-Builds)
set -euo pipefail

STATE_DIR="${XDG_CACHE_HOME:-$HOME/.cache}/gh-backup-installer"
INSTALLED_DB="$STATE_DIR/installed.db"
CACHE_DB="$STATE_DIR/cache.db"

if [ -d "$HOME/storage/downloads" ] && [ -w "$HOME/storage/downloads" ]; then
  OUT_DIR="$HOME/storage/downloads/gh-builds"
elif [ -d "/sdcard/Download" ] && [ -w "/sdcard/Download" ]; then
  OUT_DIR="/sdcard/Download/gh-builds"
else
  OUT_DIR="$HOME/Downloads/gh-builds"
fi

mkdir -p "$STATE_DIR" "$OUT_DIR"
touch "$INSTALLED_DB" "$CACHE_DB"

if [ -t 1 ]; then
  R=$'\033[0m' B=$'\033[1m' D=$'\033[2m'
  RED=$'\033[1;31m' GRN=$'\033[1;32m' YEL=$'\033[1;33m' CYN=$'\033[1;36m'
else
  R="" B="" D="" RED="" GRN="" YEL="" CYN=""
fi
SEP=$'\x1f'

exit_termux() {
  if command -v termux-wake-unlock >/dev/null 2>&1; then
    termux-wake-unlock >/dev/null 2>&1 || true
  fi
  local pid="$PPID" i=0 p="" next="" kills=()
  while [ "$i" -lt 3 ] && [ -n "$pid" ] && [ "$pid" -gt 1 ] 2>/dev/null; do
    p=""
    [ -r "/proc/$pid/comm" ] && p="$(tr -d '[:space:]' < "/proc/$pid/comm" 2>/dev/null || true)"
    [ -z "$p" ] && p="$(ps -p "$pid" -o COMM= 2>/dev/null || ps -p "$pid" -o comm= 2>/dev/null || true)"
    p="${p##*/}"; p="${p#-}"
    case "$p" in
      bash|sh|zsh|fish|dash|ash|mksh)
        kills+=("$pid")
        next="$(sed -n 's/.*) [^ ]* \([0-9]*\) .*/\1/p' "/proc/$pid/stat" 2>/dev/null || true)"
        pid="$next"
        ;;
      *) break ;;
    esac
    i=$((i + 1))
  done
  for pid in "${kills[@]:-}"; do
    [ -n "$pid" ] && kill -HUP "$pid" >/dev/null 2>&1 || true
  done
  exit "${1:-0}"
}

pause_and_exit() {
  printf '\n%s' "${D}Press Enter to exit Termux...${R}"
  read -r _ || true
  exit_termux "${1:-0}"
}

trim() { printf '%s' "$1" | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//'; }

file_sha() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | awk '{print $1}'
  elif command -v openssl >/dev/null 2>&1; then openssl dgst -sha256 "$1" | awk '{print $NF}'
  else wc -c < "$1" | tr -d '[:space:]'; fi
}

clear 2>/dev/null || true
printf '%s\n' "${CYN}+========================================+${R}"
printf '%s\n' "${CYN}|${R}   ${B}GITHUB APK BUILD CHECKER & UPDATER${R}   ${CYN}|${R}"
printf '%s\n' "${CYN}+========================================+${R}"

if [ -z "${GITHUB_TOKEN:-}" ] && command -v gh >/dev/null 2>&1; then
  GITHUB_TOKEN="$(gh auth token 2>/dev/null || true)"
fi
if [ -z "${GITHUB_TOKEN:-}" ] && [ -f "$HOME/.config/gh-android-watcher/token" ]; then
  GITHUB_TOKEN="$(tr -d '[:space:]' < "$HOME/.config/gh-android-watcher/token")"
fi
if [ -z "${GITHUB_TOKEN:-}" ]; then
  printf '\n%s\n' "${RED}[!] No token found (~/.config/gh-android-watcher/token)${R}"
  pause_and_exit 1
fi

for cmd in curl jq unzip; do
  command -v "$cmd" >/dev/null 2>&1 || pkg install -y "$cmd" || true
done

gh_get() {
  curl -fsSL -H "Accept: application/vnd.github+json" \
    -H "Authorization: Bearer $GITHUB_TOKEN" \
    -H "User-Agent: Termux-Backup-Installer" "https://api.github.com$1"
}

REPOS=() PKG_HINTS=() CFG_USED="(GitHub API)"
for cfg in "$HOME/.config/gh-android-watcher/repos.conf" "$HOME/gh-android-watcher/repos.conf" "$HOME/repos.conf"; do
  [ -f "$cfg" ] || continue
  CFG_USED="$cfg"
  while IFS= read -r raw || [ -n "$raw" ]; do
    line="$(trim "${raw%%#*}")"
    [ -n "$line" ] || continue
    repo="$(trim "${line%%|*}")"
    hint=""
    if [[ "$line" == *"|"* ]]; then
      h="$(trim "${line#*|}")"; h="$(trim "${h%%|*}")"
      printf '%s' "$h" | grep -Eq '^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$' && hint="$h"
    fi
    repo="${repo#https://github.com/}"; repo="${repo%.git}"; repo="${repo%/}"
    [ -n "$repo" ] && { REPOS+=("$repo"); PKG_HINTS+=("$hint"); }
  done < "$cfg"
  break
done

if [ "${#REPOS[@]}" -eq 0 ] && command -v gh >/dev/null 2>&1; then
  while IFS= read -r r; do [ -n "$r" ] && { REPOS+=("$r"); PKG_HINTS+=(""); }; done < <(gh repo list --limit 25 --json nameWithOwner -q '.[].nameWithOwner' 2>/dev/null || true)
fi
if [ "${#REPOS[@]}" -eq 0 ]; then
  while IFS= read -r r; do [ -n "$r" ] && { REPOS+=("$r"); PKG_HINTS+=(""); }; done < <(gh_get "/user/repos?per_page=25&sort=pushed" 2>/dev/null | jq -r '.[].full_name // empty' || true)
fi
if [ "${#REPOS[@]}" -eq 0 ]; then
  printf '\n%s\n' "${RED}[!] No repos found. Add owner/repo lines to ~/.config/gh-android-watcher/repos.conf${R}"
  pause_and_exit 1
fi

printf '%s\n' "${D}Source : $CFG_USED${R}"
printf '%s\n' "${D}Output : $OUT_DIR${R}"

detect_abi() {
  local abi=""
  if command -v getprop >/dev/null 2>&1; then
    abi="$(getprop ro.product.cpu.abi 2>/dev/null || true)"
  fi
  if [ -z "$abi" ]; then
    case "$(uname -m 2>/dev/null || true)" in
      aarch64|arm64) abi="arm64-v8a" ;;
      armv7*|armhf) abi="armeabi-v7a" ;;
      x86_64|amd64) abi="x86_64" ;;
      i*86|x86) abi="x86" ;;
    esac
  fi
  printf '%s' "$abi"
}

pick_best_apk() {
  local dir="$1" abi="" f="" best=""
  abi="$(detect_abi | tr '[:upper:]' '[:lower:]')"
  local apks=()
  while IFS= read -r f; do
    [ -n "$f" ] && apks+=("$f")
  done < <(find "$dir" -type f -iname '*.apk' | sort)
  [ "${#apks[@]}" -gt 0 ] || return 1
  if [ "${#apks[@]}" -eq 1 ]; then
    printf '%s' "${apks[0]}"
    return 0
  fi
  if [ -n "$abi" ]; then
    for f in "${apks[@]}"; do
      case "$(basename "$f" | tr '[:upper:]' '[:lower:]')" in
        *"$abi"*) printf '%s' "$f"; return 0 ;;
      esac
    done
  fi
  for f in "${apks[@]}"; do
    case "$(basename "$f" | tr '[:upper:]' '[:lower:]')" in
      *universal*) printf '%s' "$f"; return 0 ;;
    esac
  done
  for f in "${apks[@]}"; do
    case "$(basename "$f" | tr '[:upper:]' '[:lower:]')" in
      *arm64-v8a*|*armeabi-v7a*|*armeabi*|*x86_64*|*x86*) ;;
      *) printf '%s' "$f"; return 0 ;;
    esac
  done
  printf '%s' "${apks[0]}"
}

read_apk_meta() {
  local apk="$1" out="" pkg="" vc="" vn=""
  if command -v aapt2 >/dev/null 2>&1; then out="$(aapt2 dump badging "$apk" 2>/dev/null | head -n 5 || true)"
  elif command -v aapt >/dev/null 2>&1; then out="$(aapt dump badging "$apk" 2>/dev/null | head -n 5 || true)"; fi
  if [ -n "$out" ]; then
    pkg="$(printf '%s' "$out" | sed -n "s/.*package: name='\([^']*\)'.*/\1/p" | head -n 1)"
    vc="$(printf '%s' "$out" | sed -n "s/.*versionCode='\([^']*\)'.*/\1/p" | head -n 1)"
    vn="$(printf '%s' "$out" | sed -n "s/.*versionName='\([^']*\)'.*/\1/p" | head -n 1)"
  fi
  if [ -z "$pkg" ] && command -v apkanalyzer >/dev/null 2>&1; then
    pkg="$(apkanalyzer manifest application-id "$apk" 2>/dev/null || true)"
    [ -z "$vc" ] && vc="$(apkanalyzer manifest version-code "$apk" 2>/dev/null || true)"
    [ -z "$vn" ] && vn="$(apkanalyzer manifest version-name "$apk" 2>/dev/null || true)"
  fi
  if [ -z "$pkg" ] && command -v python3 >/dev/null 2>&1; then
    pkg="$(python3 - "$apk" 2>/dev/null <<'PYEOF' || true
import re, struct, sys, zipfile
try:
    with zipfile.ZipFile(sys.argv[1]) as zf:
        data = zf.read("AndroidManifest.xml")
    if len(data) > 24 and struct.unpack_from("<H", data, 0)[0] == 0x0003:
        chunk_size = struct.unpack_from("<I", data, 12)[0]
        str_count, _, flags, str_start = struct.unpack_from("<IIII", data, 16)
        utf8 = bool(flags & (1 << 8))
        offsets = struct.unpack_from(f"<{str_count}I", data, 36)
        base = 8 + str_start
        strings = []
        for off in offsets:
            pos = base + off
            if utf8:
                u16len = data[pos]; pos += 2 if (u16len & 0x80) else 1
                u8len = data[pos]; pos += 2 if (u8len & 0x80) else 1
                strings.append(data[pos:pos+u8len].decode("utf-8", "ignore"))
            else:
                u16len = struct.unpack_from("<H", data, pos)[0]; pos += 2
                strings.append(data[pos:pos+u16len*2].decode("utf-16le", "ignore"))
        for i, s in enumerate(strings):
            if s == "package" and i + 1 < len(strings) and "." in strings[i + 1]:
                print(strings[i + 1]); sys.exit(0)
        for s in strings:
            if re.match(r"^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$", s) and not s.startswith(("android.", "http")):
                print(s); sys.exit(0)
except Exception:
    pass
PYEOF
)"
  fi
  printf '%s\x1f%s\x1f%s' "$pkg" "$vc" "$vn"
}

run_shell_cmd() {
  local cmd="$1" out=""
  out="$(sh -c "$cmd" 2>/dev/null || true)"
  if [ -z "$out" ] && command -v rish >/dev/null 2>&1; then
    out="$(rish -c "$cmd" 2>/dev/null || true)"
  fi
  if [ -z "$out" ] && command -v su >/dev/null 2>&1; then
    out="$(su -c "$cmd" 2>/dev/null || true)"
  fi
  printf '%s' "$out"
}

read_dev_info() {
  local pkg="$1" lsha="" vc="" vn="" paths="" dp="" dump=""
  [ -n "$pkg" ] || { printf '\x1f\x1f'; return 0; }
  paths="$(run_shell_cmd "pm path '$pkg'")"
  dp="$(printf '%s\n' "$paths" | sed 's/^package://' | grep '/base\.apk$' | head -n 1 || true)"
  [ -n "$dp" ] || dp="$(printf '%s\n' "$paths" | sed 's/^package://' | head -n 1 || true)"
  if [ -n "$dp" ]; then
    if [ -r "$dp" ]; then
      lsha="$(file_sha "$dp" 2>/dev/null || true)"
    fi
    if [ -z "$lsha" ]; then
      lsha="$(run_shell_cmd "sha256sum '$dp'" | awk '{print $1}' || true)"
    fi
  fi
  dump="$(run_shell_cmd "dumpsys package '$pkg'" | grep -E 'versionCode=|versionName=' | head -n 4 || true)"
  if [ -n "$dump" ]; then
    vc="$(printf '%s' "$dump" | sed -n 's/.*versionCode=\([0-9][0-9]*\).*/\1/p' | head -n 1)"
    vn="$(printf '%s' "$dump" | sed -n 's/.*versionName=\([^ ]*\).*/\1/p' | head -n 1)"
  fi
  printf '%s\x1f%s\x1f%s' "$lsha" "$vc" "$vn"
}

db_get_inst() { awk -F"$SEP" -v r="$1" '$1 == r { l = $0 } END { print l }' "$INSTALLED_DB" 2>/dev/null || true; }
db_save_inst() {
  local tmp; tmp="$(mktemp)"
  awk -F"$SEP" -v r="$1" '$1 != r { print }' "$INSTALLED_DB" > "$tmp" 2>/dev/null || true
  printf '%s\x1f%s\x1f%s\x1f%s\x1f%s\x1f%s\x1f%s\x1f%s\x1f%s\n' "$1" "$2" "$3" "$4" "$5" "$6" "$7" "$8" "$9" >> "$tmp"
  mv -f "$tmp" "$INSTALLED_DB"
}
db_get_cache() { awk -F"$SEP" -v r="$1" -v a="$2" '$1 == r && $2 == a { l = $0 } END { print l }' "$CACHE_DB" 2>/dev/null || true; }
db_save_cache() {
  local tmp; tmp="$(mktemp)"
  awk -F"$SEP" -v r="$1" -v a="$2" '!($1 == r && $2 == a) { print }' "$CACHE_DB" > "$tmp" 2>/dev/null || true
  printf '%s\x1f%s\x1f%s\x1f%s\x1f%s\x1f%s\x1f%s\n' "$1" "$2" "$3" "$4" "$5" "$6" "$7" >> "$tmp"
  mv -f "$tmp" "$CACHE_DB"
}

launch_installer() {
  local apk="$1"
  [ -f "$apk" ] || { printf '%s\n' "    ${RED}File missing: $apk${R}"; return 1; }

  if command -v rish >/dev/null 2>&1; then
    local sz; sz="$(wc -c < "$apk" | tr -d '[:space:]')"
    printf '%s\n' "    ${CYN}Installing in background via Shizuku...${R}"
    if rish -c "pm install -r -d -S $sz" < "$apk" >/dev/null 2>&1; then
      printf '%s\n' "    ${GRN}[OK] Installed via Shizuku!${R}"
      return 0
    fi
  fi
  if command -v su >/dev/null 2>&1 && su -c 'id' >/dev/null 2>&1; then
    printf '%s\n' "    ${CYN}Installing in background via root...${R}"
    if su -c "pm install -r -d '$apk'" >/dev/null 2>&1; then
      printf '%s\n' "    ${GRN}[OK] Installed via root!${R}"
      return 0
    fi
  fi

  local stage="$STATE_DIR/$(basename "$apk")"
  cp -f "$apk" "$stage"
  if command -v termux-open >/dev/null 2>&1; then
    termux-open --content-type "application/vnd.android.package-archive" "$apk" 2>/dev/null || \
      termux-open --content-type "application/vnd.android.package-archive" "$stage" 2>/dev/null || \
      termux-open --chooser --content-type "application/vnd.android.package-archive" "$stage" || true
  else
    printf '%s\n' "    ${YEL}termux-open missing; APK at $apk${R}"
  fi
  return 1
}

RECENT_TMP="$(mktemp)"
trap 'rm -f "$RECENT_TMP"' EXIT
TOTAL=${#REPOS[@]} IDX=0 FAIL_COUNT=0 UP_COUNT=0 FAILED_REPOS=() OUTDATED_Q=()

for i in "${!REPOS[@]}"; do
  repo="${REPOS[$i]}" hint="${PKG_HINTS[$i]}"
  IDX=$((IDX + 1))
  printf '\n%s\n' "${B}[$IDX/$TOTAL] $repo${R}"
  printf '%s\n' "${D}------------------------------------------${R}"

  runs_json="$(gh_get "/repos/$repo/actions/runs?per_page=5" 2>/dev/null || true)"
  if [ -z "$runs_json" ]; then
    printf '%s\n' "  Status : ${RED}[ERR] Could not fetch workflow runs${R}"
    FAIL_COUNT=$((FAIL_COUNT + 1))
    continue
  fi

  l_st="$(printf '%s' "$runs_json" | jq -r '.workflow_runs[0].status // empty')"
  l_co="$(printf '%s' "$runs_json" | jq -r '.workflow_runs[0].conclusion // empty')"
  l_nm="$(printf '%s' "$runs_json" | jq -r '.workflow_runs[0].run_number // 0')"
  l_br="$(printf '%s' "$runs_json" | jq -r '.workflow_runs[0].head_branch // ""')"
  l_wf="$(printf '%s' "$runs_json" | jq -r '.workflow_runs[0].name // "Workflow"')"

  if [ -z "$l_st" ]; then printf '%s\n' "  Status : ${D}[--] No workflow runs${R}"; continue
  elif [ "$l_st" != "completed" ]; then printf '%s\n' "  Status : ${YEL}[..] BUILDING (#$l_nm $l_br - $l_wf)${R}"
  elif [ "$l_co" != "success" ]; then
    printf '%s\n' "  Status : ${RED}[X] BUILD FAILED (#$l_nm $l_br - $l_co)${R}"
    FAILED_REPOS+=("$repo (#$l_nm: $l_co)")
  else
    printf '%s\n' "  Status : ${GRN}[OK] BUILD PASSED (#$l_nm $l_br)${R}"
  fi

  ok_chk=0
  while IFS="$SEP" read -r ru rid rn rbr rst rco rwf rhtml; do
    [ -n "$rid" ] || continue
    dlink="$rhtml" alab=""
    if [ "$rst" = "completed" ] && [ "$rco" = "success" ] && [ "$ok_chk" -lt 2 ]; then
      ok_chk=$((ok_chk + 1))
      ra="$(gh_get "/repos/$repo/actions/runs/$rid/artifacts?per_page=10" 2>/dev/null || true)"
      if [ -n "$ra" ]; then
        ar="$(printf '%s' "$ra" | jq -r '[.artifacts[]|select(.expired==false)|select(.name|test("apk|debug|release|build|app|bundle";"i"))][0]//[.artifacts[]|select(.expired==false)][0]|if . then [(.id|tostring),.name]|join("\u001f") else empty end')"
        if [ -n "$ar" ]; then
          IFS="$SEP" read -r mid mnm <<< "$ar"
          [ -n "$mid" ] && { dlink="https://github.com/$repo/actions/runs/$rid/artifacts/$mid"; alab="$mnm"; }
        fi
      fi
    fi
    printf '%s\x1f%s\x1f%s\x1f%s\x1f%s\x1f%s\x1f%s\x1f%s\x1f%s\n' \
      "$ru" "$repo" "$rn" "$rbr" "$rst" "$rco" "$rwf" "$alab" "$dlink" >> "$RECENT_TMP"
  done < <(printf '%s' "$runs_json" | jq -r '.workflow_runs[:4][]|[(.updated_at//.created_at//""),(.id|tostring),(.run_number|tostring),(.head_branch//""),(.status//""),(.conclusion//""),(.name//"Workflow"),(.html_url//"")]|join("\u001f")')

  run_id="" run_num="" head_sha="" am=""
  while IFS="$SEP" read -r cand_id cand_num cand_sha; do
    [ -n "$cand_id" ] || continue
    arts="$(gh_get "/repos/$repo/actions/runs/$cand_id/artifacts?per_page=30" 2>/dev/null || true)"
    [ -n "$arts" ] || continue
    repo_short="$(printf '%s' "${repo#*/}" | tr '[:upper:]' '[:lower:]' | tr -cd 'a-z0-9')"
    cand_am="$(printf '%s' "$arts" | jq -r --arg rn "$repo_short" '
      [ .artifacts[]
        | select(.expired == false)
        | (.name | ascii_downcase) as $n
        | select(($n | test("log|report|result|coverage|metadata|surefire|lint|checkstyle|jacoco|cache|gradle|trace|bundle-tool|mapping|symbol|proguard|javadoc|doc")) | not)
        | select(($n | test("\\.(txt|json|xml|md)$")) | not)
        | {
            id: (.id|tostring),
            name: .name,
            url: .archive_download_url,
            score: (
              (if ($n | endswith(".apk")) then 100 elif ($n | contains("apk")) then 80 else 0 end)
              + (if ($n | contains("release")) then 30 else 0 end)
              + (if ($n | contains("debug")) then 20 else 0 end)
              + (if ($n | contains("app")) then 25 else 0 end)
              + (if ($n | contains("launcher")) then 35 else 0 end)
              + (if ($rn != "" and (($n | gsub("[^a-z0-9]"; "")) | contains($rn))) then 40 else 0 end)
            )
          }
        | select(.score > 0)
      ] | sort_by(-.score) | .[0] | if . then [.id, .name, .url] | join("\u001f") else empty end
    ' 2>/dev/null || true)"
    if [ -n "$cand_am" ]; then
      run_id="$cand_id"; run_num="$cand_num"; head_sha="$cand_sha"; am="$cand_am"
      break
    fi
  done < <(printf '%s' "$runs_json" | jq -r '.workflow_runs[] | select(.status=="completed" and .conclusion=="success") | [(.id|tostring), (.run_number|tostring), (.head_sha//"")] | join("\u001f")' | head -n 5)

  [ -n "$am" ] || { printf '%s\n' "  Verify : ${D}No active APK artifacts in recent passing builds${R}"; continue; }
  IFS="$SEP" read -r art_id art_name dl_url <<< "$am"

  apk="" sha="" pkg="" vc="" vn=""
  crow="$(db_get_cache "$repo" "$art_id")"
  if [ -n "$crow" ]; then
    IFS="$SEP" read -r _ _ cp cs cpk cvc cvn <<< "$crow"
    if [ -n "$cp" ] && [ -f "$cp" ]; then
      apk="$cp"
      sha="${cs:-$(file_sha "$cp")}"
      pkg="$cpk"; vc="$cvc"; vn="$cvn"
      if [ -z "$pkg" ]; then
        IFS="$SEP" read -r pkg vc vn <<< "$(read_apk_meta "$apk")"
        [ -n "$pkg" ] && db_save_cache "$repo" "$art_id" "$apk" "$sha" "$pkg" "$vc" "$vn"
      fi
    fi
  fi
  if [ -z "$apk" ]; then
    printf '%s\n' "  Fetch  : ${CYN}Downloading $art_name (#$run_num)...${R}"
    td="$(mktemp -d)"; zp="$td/art.zip"
    if curl -fsSL -H "Accept: application/vnd.github+json" -H "Authorization: Bearer $GITHUB_TOKEN" -H "User-Agent: Termux-Backup-Installer" "$dl_url" -o "$zp"; then
      unzip -q -o "$zp" -d "$td/out"
      fa="$(pick_best_apk "$td/out" || true)"
      if [ -n "$fa" ] && [ -f "$fa" ]; then
        apk="$OUT_DIR/${repo//\//_}_run${run_num}_$(basename "$fa")"
        cp -f "$fa" "$apk"
        sha="$(file_sha "$apk")"
        IFS="$SEP" read -r pkg vc vn <<< "$(read_apk_meta "$apk")"
        db_save_cache "$repo" "$art_id" "$apk" "$sha" "$pkg" "$vc" "$vn"
      fi
    else
      FAIL_COUNT=$((FAIL_COUNT + 1))
    fi
    rm -rf "$td"
  fi
  [ -n "$apk" ] && [ -f "$apk" ] || { printf '%s\n' "  Verify : ${YEL}No APK found${R}"; continue; }

  irow="$(db_get_inst "$repo")"
  lpk="" lrn="" lsha=""
  [ -n "$irow" ] && IFS="$SEP" read -r _ lpk _ _ lrn _ _ lsha _ <<< "$irow"
  eff_pkg="${pkg:-${hint:-$lpk}}"
  IFS="$SEP" read -r dsha dvc dvn <<< "$(read_dev_info "$eff_pkg")"

  diff=0 msg=""
  if [ -n "$dsha" ]; then
    if [ "$dsha" = "$sha" ]; then
      msg="${GRN}[SAME] Matches device APK (${sha:0:8})${R}"
    else
      diff=1
      msg="${YEL}[DIFF] Device ${dsha:0:8} -> Build ${sha:0:8}${R}"
    fi
  elif [ -n "$dvc" ] && [ -n "$vc" ] && [ "$vc" -ne "$dvc" ] 2>/dev/null; then
    diff=1; msg="${YEL}[DIFF] Device $dvc -> Build $vc${R}"
  elif [ -n "$lsha" ] && [ "$lsha" = "$sha" ]; then
    msg="${GRN}[SAME] Matches installed #$lrn (${sha:0:8})${R}"
  elif [ -z "$lsha" ]; then
    diff=1; msg="${YEL}[NEW] Ready (#$run_num, SHA ${sha:0:8})${R}"
  else
    diff=1; msg="${YEL}[DIFF] #$lrn (${lsha:0:8}) -> #$run_num (${sha:0:8})${R}"
  fi
  printf '%s\n' "  Verify : $msg"
  if [ "$diff" -eq 1 ]; then
    OUTDATED_Q+=("${repo}${SEP}${eff_pkg}${SEP}${vc}${SEP}${vn}${SEP}${run_num}${SEP}${head_sha}${SEP}${art_id}${SEP}${sha}${SEP}${apk}${SEP}${lrn}")
  else
    UP_COUNT=$((UP_COUNT + 1))
  fi
done

printf '\n%s\n' "${CYN}+========= RECENT BUILDS (ALL) =========+${R}"
if [ -s "$RECENT_TMP" ]; then
  while IFS="$SEP" read -r ru rr rn rbr rst rco rwf rart rlk; do
    ts="${ru%Z}"; ts="${ts/T/ }"; ts="${ts:0:16}"
    if [ "$rst" != "completed" ]; then
      printf '%s\n' "  ${YEL}[..]${R} ${B}$rr${R} #$rn ($rbr) ${D}$ts${R} ($rst)"
    elif [ "$rco" = "success" ]; then
      printf '%s\n' "  ${GRN}[OK]${R} ${B}$rr${R} #$rn ($rbr) ${D}$ts${R}"
      printf '%s\n' "       DL: ${CYN}$rlk${R}"
    else
      printf '%s\n' "  ${RED}[FAIL]${R} ${B}$rr${R} #$rn ($rbr) ${D}$ts${R} ($rco)"
      printf '%s\n' "       Log: ${D}$rlk${R}"
    fi
  done < <(sort -r "$RECENT_TMP" | head -n 15)
fi

OUT_N=${#OUTDATED_Q[@]}
printf '\n%s\n' "${CYN}+================ SUMMARY ===============+${R}"
printf '  Checked: %s | Same: %s | Outdated: %s | Failed: %s\n' "$TOTAL" "$UP_COUNT" "$OUT_N" "${#FAILED_REPOS[@]}"
printf '%s\n' "${CYN}+========================================+${R}"

if [ "$OUT_N" -gt 0 ]; then
  printf '\n%s' "${B}[u] Update all ($OUT_N) | [Enter] Exit Termux: ${R}"
  read -r ch || true
  if [ "$ch" = "u" ] || [ "$ch" = "U" ]; then
    idx=0
    for item in "${OUTDATED_Q[@]}"; do
      idx=$((idx + 1))
      IFS="$SEP" read -r qr qpk qvc qvn qrn qsh qai qash qp _ <<< "$item"
      printf '\n%s\n' "${CYN}[$idx/$OUT_N] $qr (#$qrn)${R}"
      if launch_installer "$qp"; then
        db_save_inst "$qr" "$qpk" "$qvc" "$qvn" "$qrn" "$qsh" "$qai" "$qash" "$qp"
        continue
      fi
      while true; do
        printf '%s' "${D}    [Enter] Done/Next | [c] Chooser | [p] Allow Unknown Apps | [s] Skip: ${R}"
        read -r ans || true
        case "$ans" in
          c|C) termux-open --chooser --content-type "application/vnd.android.package-archive" "$qp" || true ;;
          p|P) am start -a android.settings.MANAGE_UNKNOWN_APP_SOURCES -d "package:com.termux" >/dev/null 2>&1 || true ;;
          s|S) break ;;
          *)
            db_save_inst "$qr" "$qpk" "$qvc" "$qvn" "$qrn" "$qsh" "$qai" "$qash" "$qp"
            break
            ;;
        esac
      done
    done
    printf '\n%s\n' "${GRN}[OK] Updates complete.${R}"
  else
    exit_termux 0
  fi
fi

pause_and_exit 0
