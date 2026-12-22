<#
  Windows Web App View (Archive Watcher Companion)
  Serves windows/web/index.html on loopback (http://127.0.0.1:<port>/) using built-in
  .NET HttpListener (no Node.js/Python required) and opens it as an app window in Edge/Chrome.
  Shares the exact same repos.conf, token, and SHA-256 ADB installer cache as the desktop GUI.
#>
param(
  [int]$Port = 47831,
  [switch]$NoBrowser
)

$ErrorActionPreference = "Stop"
$ProgressPreference = "SilentlyContinue"
trap {
  Write-Host ""
  Write-Host "[ERROR] $($_.Exception.Message)" -ForegroundColor Red
  if ($_.InvocationInfo -and $_.InvocationInfo.ScriptLineNumber) {
    Write-Host "        Line $($_.InvocationInfo.ScriptLineNumber): $($_.InvocationInfo.Line.Trim())" -ForegroundColor DarkGray
  }
  if ($Host.Name -eq "ConsoleHost") {
    Read-Host "Press Enter to exit" | Out-Null
  }
  exit 1
}
try { [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12 } catch {}
Add-Type -AssemblyName System.IO.Compression.FileSystem

$WebIndexPath = Join-Path $PSScriptRoot "web\index.html"
if (-not (Test-Path $WebIndexPath)) {
  throw "Missing web UI file: $WebIndexPath"
}

$ConfigDir = Join-Path $env:USERPROFILE ".config\gh-android-watcher"
$CacheDir = Join-Path $env:LOCALAPPDATA "ArchiveWatcher\cache"
$OutDir = Join-Path $env:USERPROFILE "Downloads\gh-builds"
$TokenFile = Join-Path $ConfigDir "token"
$ReposFile = Join-Path $ConfigDir "repos.conf"
$SyncCfgFile = Join-Path $ConfigDir "sync.json"
$HiddenDevicesFile = Join-Path $ConfigDir "hidden_devices.json"
$InstalledDbFile = Join-Path $CacheDir "installed.json"
$ArtifactCacheFile = Join-Path $CacheDir "artifacts.json"
New-Item -ItemType Directory -Force -Path $ConfigDir, $CacheDir, $OutDir | Out-Null

function Invoke-Native([string]$Exe, [string[]]$CmdArgs) {
  $prev = $ErrorActionPreference
  $ErrorActionPreference = "Continue"
  try {
    $raw = @(& $Exe @CmdArgs 2>&1 | ForEach-Object { "$_" })
    $code = $LASTEXITCODE
    if ($null -eq $code) { $code = 0 }
    return @{ lines = $raw; text = ($raw -join "`n"); exitCode = $code }
  } catch {
    return @{ lines = @("$($_.Exception.Message)"); text = "$($_.Exception.Message)"; exitCode = 1 }
  } finally {
    $ErrorActionPreference = $prev
  }
}

function Load-JsonMap([string]$Path) {
  $map = @{}
  if (Test-Path $Path) {
    try {
      $obj = Get-Content -Raw -Path $Path | ConvertFrom-Json
      if ($null -ne $obj) { $obj.PSObject.Properties | ForEach-Object { $map[$_.Name] = $_.Value } }
    } catch {}
  }
  return $map
}

function Save-JsonMap([string]$Path, [hashtable]$Map) {
  $dir = Split-Path -Parent $Path
  if ($dir -and -not (Test-Path $dir)) { New-Item -ItemType Directory -Force -Path $dir | Out-Null }
  ($Map | ConvertTo-Json -Depth 6) | Set-Content -Path $Path -Encoding UTF8
}

function Normalize-Token([string]$Raw) {
  if ([string]::IsNullOrWhiteSpace($Raw)) { return "" }
  $t = $Raw.Trim()
  if ($t.StartsWith("Bearer ", [System.StringComparison]::OrdinalIgnoreCase)) { $t = $t.Substring(7).Trim() }
  if ($t.StartsWith("token ", [System.StringComparison]::OrdinalIgnoreCase)) { $t = $t.Substring(6).Trim() }
  $t = $t.Trim('"').Trim("'")
  return ($t -replace '\s+', '')
}

function Extract-RepoSlug([string]$Raw) {
  if ([string]::IsNullOrWhiteSpace($Raw)) { return $null }
  $s = $Raw.Trim() -replace '^https?://github\.com/', '' -replace '\.git$', ''
  $s = $s.TrimEnd('/')
  if ($s -match '^([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)$') { return $matches[1] }
  return $null
}

function Get-TokenInfo {
  if (Test-Path $TokenFile) {
    $fTok = Normalize-Token (Get-Content -Raw -Path $TokenFile)
    if ($fTok) { return @{ token = $fTok; source = "saved token" } }
  }
  $t = Normalize-Token $env:GITHUB_TOKEN
  if ($t) { return @{ token = $t; source = "GITHUB_TOKEN env" } }
  if (Get-Command gh -ErrorAction SilentlyContinue) {
    try {
      $r = Invoke-Native "gh" @("auth", "token"); $ghTok = if ($r.exitCode -eq 0) { Normalize-Token $r.text } else { "" }
      if ($ghTok) { return @{ token = $ghTok; source = "gh CLI" } }
    } catch {}
  }
  return @{ token = ""; source = "" }
}

function Read-SavedToken {
  return (Get-TokenInfo).token
}

function Save-TokenValue([string]$Raw) {
  $clean = Normalize-Token $Raw
  if ($clean) {
    if (-not (Test-Path $ConfigDir)) { New-Item -ItemType Directory -Force -Path $ConfigDir | Out-Null }
    Set-Content -Path $TokenFile -Value $clean -Encoding ASCII -NoNewline
  }
  return $clean
}

function Clear-SavedToken {
  if (Test-Path $TokenFile) { Remove-Item -Path $TokenFile -Force -ErrorAction SilentlyContinue }
}

function Invoke-GitHubApi([string]$PathOrUrl, [string]$Token, [string]$Method = "GET", $Body = $null) {
  $url = if ($PathOrUrl.StartsWith("http")) { $PathOrUrl } else { "https://api.github.com$PathOrUrl" }
  $params = @{
    Uri        = $url
    Method     = $Method
    TimeoutSec = 15
    Headers    = @{
      "Accept"        = "application/vnd.github+json"
      "Authorization" = "Bearer $Token"
      "User-Agent"    = "ArchiveWatcher-WindowsWeb/1.0"
    }
  }
  if ($null -ne $Body) {
    $params["ContentType"] = "application/json"
    $params["Body"] = ($Body | ConvertTo-Json -Depth 5)
  }
  try {
    return Invoke-RestMethod @params
  } catch {
    $msg = $_.Exception.Message
    $statusCode = 0
    try {
      if ($_.Exception.Response -and $_.Exception.Response.StatusCode) {
        $statusCode = [int]$_.Exception.Response.StatusCode
      }
    } catch {}
    $errBody = ""
    try {
      if ($_.ErrorDetails -and $_.ErrorDetails.Message) {
        $errBody = [string]$_.ErrorDetails.Message
      }
    } catch {}
    if (-not $errBody) {
      try {
        if ($_.Exception.Response) {
          $stream = $_.Exception.Response.GetResponseStream()
          if ($stream) {
            if ($stream.CanSeek) { $stream.Position = 0 }
            $sr = New-Object System.IO.StreamReader($stream)
            $errBody = $sr.ReadToEnd()
            $sr.Dispose()
          }
        }
      } catch {}
    }
    if ($errBody) {
      try {
        $errJson = $errBody | ConvertFrom-Json
        if ($errJson -and $errJson.message) {
          $prefix = if ($statusCode -gt 0) { "GitHub API ${statusCode}" } else { "GitHub API" }
          $msg = "${prefix}: $($errJson.message)"
        }
      } catch {}
    }
    if ($statusCode -eq 401) {
      $src = (Get-TokenInfo).source
      $srcNote = if ($src) { " (current source: $src)" } else { "" }
      $msg = "$msg. Open Settings and save a valid GitHub token$srcNote."
    }
    throw $msg
  }
}

function Parse-ReposConf([string]$Text) {
  $seen = @{}
  $list = New-Object System.Collections.Generic.List[string]
  foreach ($rawLine in ($Text -split "`r?`n")) {
    $line = ($rawLine -split '#')[0].Trim()
    if (-not $line) { continue }
    $slug = Extract-RepoSlug (($line -split '\|')[0].Trim())
    if ($slug -and -not $seen.ContainsKey($slug.ToLowerInvariant())) {
      $seen[$slug.ToLowerInvariant()] = $true
      $list.Add($slug)
    }
  }
  return ,$list.ToArray()
}

function Format-ReposConf([string[]]$Repos) {
  $lines = @(
    "# Shared Archive Watcher repository list",
    "# Used by Android (Archive Watcher), Windows (Desktop & Web App), and Termux"
  )
  foreach ($r in $Repos) {
    $slug = Extract-RepoSlug $r
    if ($slug) { $lines += $slug }
  }
  return ($lines -join "`n") + "`n"
}

function Find-Adb {
  $cmd = Get-Command adb -ErrorAction SilentlyContinue
  if ($cmd) { return $cmd.Source }
  foreach ($cand in @(
    (Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"),
    $(if ($env:ANDROID_HOME) { Join-Path $env:ANDROID_HOME "platform-tools\adb.exe" } else { "" }),
    (Join-Path $env:USERPROFILE "platform-tools\adb.exe"),
    "C:\platform-tools\adb.exe"
  )) {
    if ($cand -and (Test-Path $cand)) { return $cand }
  }
  return $null
}

function Get-ConnectedAdbDevices([string]$Adb) {
  $list = New-Object System.Collections.Generic.List[hashtable]
  if (-not $Adb) { return $list }
  $rawItems = New-Object System.Collections.Generic.List[hashtable]
  foreach ($l in (Invoke-Native $Adb @("devices", "-l")).lines) {
    if ($l -match '^(\S+)\s+device\b(.*)$') {
      $serial = $matches[1]; $meta = $matches[2]
      $model = if ($meta -match 'model:(\S+)') { ($matches[1] -replace '_', ' ') } else { "" }
      $hwSerial = ""; $bootSerial = ""; $abi = ""
      $propLines = (Invoke-Native $Adb @("-s", $serial, "shell", 'echo HW=$(getprop ro.serialno); echo BHW=$(getprop ro.boot.serialno); echo ABI=$(getprop ro.product.cpu.abi); echo MOD=$(getprop ro.product.model)')).lines
      foreach ($pl in $propLines) {
        if ($pl -match '^HW=(.*)$') { $hwSerial = $matches[1].Trim() }
        elseif ($pl -match '^BHW=(.*)$') { $bootSerial = $matches[1].Trim() }
        elseif ($pl -match '^ABI=(.*)$') { $abi = $matches[1].Trim() }
        elseif ($pl -match '^MOD=(.*)$' -and -not $model) { $model = $matches[1].Trim() }
      }
      if (-not $hwSerial) { $hwSerial = $bootSerial }
      if (-not $hwSerial -and $serial -match '^adb-([A-Za-z0-9]+)-[A-Za-z0-9]+\._adb-tls-connect\._tcp') {
        $hwSerial = $matches[1]
      }
      if (-not $hwSerial -and $serial -match '^adb-([A-Za-z0-9]+)\b') {
        $hwSerial = $matches[1]
      }
      if (-not $model) { $model = "Android Device" }
      $isMdns = ($serial -match '_adb-tls-connect\._tcp' -or $serial -match '^adb-')
      $isIpPort = ($serial -match '^(\d+\.\d+\.\d+\.\d+|\[[0-9a-fA-F:]+\]):\d+$')
      $connType = if ($isIpPort -or $isMdns) { "Wi-Fi" } else { "USB" }
      $rank = if ($connType -eq "USB") { 3 } elseif ($isIpPort) { 2 } else { 1 }
      $rawItems.Add(@{ serial = $serial; model = $model; abi = $abi; type = $connType; hwSerial = $hwSerial.ToUpperInvariant(); isMdns = $isMdns; isIpPort = $isIpPort; _rank = $rank })
    }
  }
  $byHwId = @{}
  foreach ($item in $rawItems) {
    $dedupKey = if ($item.hwSerial) { "HW:$($item.hwSerial)" } else { "SER:$($item.serial)" }
    if (-not $byHwId.ContainsKey($dedupKey) -or $item._rank -gt $byHwId[$dedupKey]._rank) {
      $byHwId[$dedupKey] = $item
    }
  }
  # Fallback dedup: drop mDNS entry if same-model IP:Port/USB transport exists and either lacks hwSerial
  $kept = @($byHwId.Values)
  foreach ($v in $kept) {
    if ($script:HiddenDevices -and $script:HiddenDevices.ContainsKey($v.serial)) { continue }
    if ($v.isMdns) {
      $shadowed = $kept | Where-Object {
        $_.serial -ne $v.serial -and $_._rank -gt $v._rank -and $_.model.Equals($v.model, [System.StringComparison]::OrdinalIgnoreCase) -and (-not $_.hwSerial -or -not $v.hwSerial -or $_.hwSerial -eq $v.hwSerial)
      } | Select-Object -First 1
      if ($shadowed) { continue }
    }
    $list.Add(@{ serial = $v.serial; model = $v.model; abi = $v.abi; type = $v.type })
  }
  return $list
}

function Score-Artifact([string]$Name, [string]$RepoSlug) {
  $n = $Name.ToLowerInvariant()
  if ($n -match 'log|report|result|coverage|metadata|surefire|lint|checkstyle|jacoco|cache|gradle|trace|bundle-tool|mapping|symbol|proguard|javadoc|doc') { return 0 }
  if ($n -match '\.(txt|json|xml|md)$') { return 0 }
  $score = 0
  if ($n.EndsWith(".apk")) { $score += 100 } elseif ($n.Contains("apk")) { $score += 80 }
  if ($n.Contains("release")) { $score += 30 }
  if ($n.Contains("debug")) { $score += 20 }
  if ($n.Contains("app")) { $score += 25 }
  if ($n.Contains("launcher")) { $score += 35 }
  $repoShort = (($RepoSlug -split '/')[-1].ToLowerInvariant()) -replace '[^a-z0-9]', ''
  if ($repoShort -and ($n -replace '[^a-z0-9]', '').Contains($repoShort)) { $score += 40 }
  return $score
}

function Pick-BestApk([string]$Folder, [string]$Abi) {
  $apks = @(Get-ChildItem -Path $Folder -Recurse -File -Filter "*.apk" | Sort-Object FullName)
  if ($apks.Count -eq 0) { return $null }
  if ($apks.Count -eq 1) { return $apks[0].FullName }
  $abiLow = ($Abi | Out-String).Trim().ToLowerInvariant()
  if ($abiLow) { foreach ($a in $apks) { if ($a.Name.ToLowerInvariant().Contains($abiLow)) { return $a.FullName } } }
  foreach ($a in $apks) { if ($a.Name.ToLowerInvariant().Contains("universal")) { return $a.FullName } }
  foreach ($a in $apks) { if ($a.Name.ToLowerInvariant() -notmatch 'arm64-v8a|armeabi-v7a|armeabi|x86_64|x86') { return $a.FullName } }
  return $apks[0].FullName
}

function Read-ApkPackageName([string]$ApkPath) {
  if (Get-Command aapt2 -ErrorAction SilentlyContinue) {
    $out = ((Invoke-Native "aapt2" @("dump", "badging", $ApkPath)).lines | Select-Object -First 5) -join "`n"
    if ($out -match "package: name='([^']+)'") { return $matches[1] }
  }
  if (Get-Command apkanalyzer -ErrorAction SilentlyContinue) {
    $pkg = (Invoke-Native "apkanalyzer" @("manifest", "application-id", $ApkPath)).text
    if ($pkg.Trim()) { return $pkg.Trim() }
  }
  try {
    $zip = [System.IO.Compression.ZipFile]::OpenRead($ApkPath)
    try {
      $entry = $zip.GetEntry("AndroidManifest.xml")
      if ($null -eq $entry) { return "" }
      $ms = New-Object System.IO.MemoryStream
      $entry.Open().CopyTo($ms)
      $data = $ms.ToArray()
      if ($data.Length -lt 24 -or [BitConverter]::ToUInt16($data, 0) -ne 0x0003) { return "" }
      $strCount = [BitConverter]::ToUInt32($data, 16)
      $flags = [BitConverter]::ToUInt32($data, 24)
      $strStart = [BitConverter]::ToUInt32($data, 28)
      $utf8 = ($flags -band 256) -ne 0
      $base = 8 + $strStart
      $strings = New-Object System.Collections.Generic.List[string]
      for ($i = 0; $i -lt $strCount; $i++) {
        $off = [BitConverter]::ToUInt32($data, 36 + ($i * 4))
        $pos = [int]($base + $off)
        if ($pos -ge $data.Length) { break }
        if ($utf8) {
          $u16 = $data[$pos]; $pos += $(if (($u16 -band 0x80) -ne 0) { 2 } else { 1 })
          $u8 = $data[$pos]; $pos += $(if (($u8 -band 0x80) -ne 0) { 2 } else { 1 })
          $strings.Add([Text.Encoding]::UTF8.GetString($data, $pos, $u8))
        } else {
          $u16 = [BitConverter]::ToUInt16($data, $pos); $pos += 2
          $strings.Add([Text.Encoding]::Unicode.GetString($data, $pos, $u16 * 2))
        }
      }
      for ($i = 0; $i -lt ($strings.Count - 1); $i++) {
        if ($strings[$i] -eq "package" -and $strings[$i + 1].Contains(".")) { return $strings[$i + 1] }
      }
    } finally { $zip.Dispose() }
  } catch {}
  return ""
}

function Get-DeviceApkSha256([string]$Adb, [string]$Serial, [string]$Pkg) {
  if (-not $Adb -or -not $Serial -or -not $Pkg) { return "" }
  if ($Pkg -notmatch '^[A-Za-z0-9_.]+$') { return "" }
  $cmd = "pm path $Pkg 2>/dev/null | sed -n 's/^package://p' | head -n 1 | xargs sha256sum 2>/dev/null"
  $out = (Invoke-Native $Adb @("-s", $Serial, "shell", $cmd)).text
  if ($out -match '([0-9a-fA-F]{64})\b') { return $matches[1].ToLowerInvariant() }
  return ""
}

function Compare-Build($Repo, $Pkg, $ApkSha, $Adb, $Targets, $InstDb) {
  if ($Targets.Count -eq 0) {
    $rec = if ($InstDb.ContainsKey($Repo)) { $InstDb[$Repo] } else { $null }
    if ($rec -and $rec.sha -eq $ApkSha) {
      return @{ status = "SAME"; detail = "Matches cached SHA ($($ApkSha.Substring(0,8)))" }
    }
    return @{ status = "NEW"; detail = "Ready ($($ApkSha.Substring(0,8))) | select device" }
  }
  $needed = 0; $same = 0
  foreach ($d in $Targets) {
    $devSha = Get-DeviceApkSha256 -Adb $Adb -Serial $d.serial -Pkg $Pkg
    $dk = "$($d.serial)|$Repo"
    $rec = if ($InstDb.ContainsKey($dk)) { $InstDb[$dk] } elseif ($InstDb.ContainsKey($Repo)) { $InstDb[$Repo] } else { $null }
    if ($devSha) {
      if ($devSha -eq $ApkSha) { $same++ } else { $needed++ }
    } elseif ($rec -and $rec.sha -eq $ApkSha) {
      $same++
    } else {
      $needed++
    }
  }
  if ($needed -eq 0) { return @{ status = "SAME"; detail = "Matches all $same selected device(s)" } }
  return @{
    status = $(if ($same -gt 0) { "DIFF" } else { "NEW" })
    detail = "$needed/$($Targets.Count) device(s) need update ($($ApkSha.Substring(0,8)))"
  }
}

$SyncCfg = Load-JsonMap $SyncCfgFile
$script:State = @{
  syncRepo    = if ($SyncCfg.ContainsKey("repo")) { $SyncCfg["repo"] } else { "" }
  syncPath    = if ($SyncCfg.ContainsKey("path")) { $SyncCfg["path"] } else { "repos.conf" }
  adbPath     = Find-Adb
  devices     = @()
  repos       = @()
  builds      = @()
  status      = "Ready."
  progress    = 0
  progressMax = 1
  busy        = $false
}
$script:InstalledDb = Load-JsonMap $InstalledDbFile
$script:ArtifactCache = Load-JsonMap $ArtifactCacheFile
$script:HiddenDevices = Load-JsonMap $HiddenDevicesFile
$script:State.devices = @(Get-ConnectedAdbDevices -Adb $script:State.adbPath)

function Get-PublicState {
  $tokInfo = Get-TokenInfo
  $publicBuilds = @($script:State.builds | ForEach-Object {
    @{ repo = $_.repo; run = $_.run; status = $_.status; detail = $_.detail }
  })
  return @{
    hasToken    = [bool](-not [string]::IsNullOrWhiteSpace($tokInfo.token))
    tokenSource = $tokInfo.source
    syncRepo    = $script:State.syncRepo
    syncPath    = $script:State.syncPath
    adbFound    = [bool](-not [string]::IsNullOrWhiteSpace($script:State.adbPath))
    devices     = @($script:State.devices)
    hiddenCount = if ($script:HiddenDevices) { $script:HiddenDevices.Count } else { 0 }
    builds      = $publicBuilds
    status      = $script:State.status
    progress    = $script:State.progress
    progressMax = $script:State.progressMax
    busy        = $script:State.busy
  }
}

function Send-Json($Resp, [int]$Code, $Obj) {
  $bytes = [Text.Encoding]::UTF8.GetBytes(($Obj | ConvertTo-Json -Depth 6))
  $Resp.StatusCode = $Code
  $Resp.ContentType = "application/json; charset=utf-8"
  $Resp.Headers.Add("Cache-Control", "no-store")
  $Resp.ContentLength64 = $bytes.Length
  $Resp.OutputStream.Write($bytes, 0, $bytes.Length)
  $Resp.OutputStream.Close()
}

function Read-JsonBody($Req) {
  $sr = New-Object System.IO.StreamReader($Req.InputStream, [Text.Encoding]::UTF8)
  try {
    $raw = $sr.ReadToEnd()
    if ([string]::IsNullOrWhiteSpace($raw)) { return @{} }
    return ($raw | ConvertFrom-Json)
  } finally {
    $sr.Dispose()
  }
}

function Pull-Shared([string]$Tok) {
  $cleanRepo = Extract-RepoSlug $script:State.syncRepo
  if (-not $cleanRepo) { throw "Set a valid shared owner/repo in Settings." }
  $path = $script:State.syncPath.TrimStart('/')
  if (-not $path) { $path = "repos.conf" }
  $enc = ($path -split '/' | ForEach-Object { [Uri]::EscapeDataString($_) }) -join '/'
  $resp = Invoke-GitHubApi -PathOrUrl "/repos/$cleanRepo/contents/$enc" -Token $Tok
  if (-not $resp -or -not $resp.content) { throw "$path in $cleanRepo is empty or unreadable." }
  $text = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String(($resp.content -replace '\s', '')))
  $repos = Parse-ReposConf $text
  Set-Content -Path $ReposFile -Value (Format-ReposConf $repos) -Encoding UTF8 -NoNewline
  Save-JsonMap $SyncCfgFile @{ repo = $cleanRepo; path = $path }
  $script:State.syncRepo = $cleanRepo
  $script:State.syncPath = $path
  $script:State.repos = $repos
  $existing = @{}
  foreach ($b in $script:State.builds) { $existing[$b.repo.ToLowerInvariant()] = $b }
  $merged = New-Object System.Collections.Generic.List[hashtable]
  foreach ($r in $repos) {
    $k = $r.ToLowerInvariant()
    if ($existing.ContainsKey($k)) { $merged.Add($existing[$k]) }
    else { $merged.Add(@{ repo = $r; run = ""; status = "IDLE"; detail = "Pulled from shared config - click Sync Builds"; pkg = ""; sha = ""; artId = ""; apkPath = "" }) }
  }
  $script:State.builds = $merged.ToArray()
  return ,$repos
}

function Push-Shared([string]$Tok) {
  $cleanRepo = Extract-RepoSlug $script:State.syncRepo
  if (-not $cleanRepo) { throw "Set a valid shared owner/repo in Settings." }
  $path = $script:State.syncPath.TrimStart('/')
  if (-not $path) { $path = "repos.conf" }
  $enc = ($path -split '/' | ForEach-Object { [Uri]::EscapeDataString($_) }) -join '/'
  $sha = $null
  try { $sha = (Invoke-GitHubApi -PathOrUrl "/repos/$cleanRepo/contents/$enc" -Token $Tok).sha } catch {}
  $reposToPush = @($script:State.repos)
  if ($reposToPush.Count -eq 0 -and (Test-Path $ReposFile)) {
    $reposToPush = Parse-ReposConf (Get-Content -Raw -Path $ReposFile)
  }
  if ($reposToPush.Count -eq 0 -and $script:State.builds.Count -gt 0) {
    $reposToPush = @($script:State.builds | ForEach-Object { $_.repo } | Where-Object { $_ })
  }
  $b64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes((Format-ReposConf $reposToPush)))
  $payload = @{ message = "Update shared repos.conf from Windows Web App"; content = $b64 }
  if ($sha) { $payload["sha"] = $sha }
  Invoke-GitHubApi -PathOrUrl "/repos/$cleanRepo/contents/$enc" -Token $Tok -Method "PUT" -Body $payload | Out-Null
  Save-JsonMap $SyncCfgFile @{ repo = $cleanRepo; path = $path }
  $script:State.syncRepo = $cleanRepo
  $script:State.syncPath = $path
  $script:State.repos = $reposToPush
}

function Resolve-Repos([string]$Tok) {
  foreach ($p in @($ReposFile, (Join-Path $PSScriptRoot "repos.conf"), (Join-Path $PSScriptRoot "..\repos.conf"))) {
    if ($p -and (Test-Path $p)) {
      $parsed = Parse-ReposConf (Get-Content -Raw -Path $p)
      if ($parsed.Count -gt 0) { return $parsed }
    }
  }
  if ($script:State.syncRepo) {
    try { return (Pull-Shared $Tok) } catch {}
  }
  $apiRepos = Invoke-GitHubApi -PathOrUrl "/user/repos?per_page=100&sort=pushed&direction=desc&affiliation=owner,collaborator,organization_member" -Token $Tok
  return @($apiRepos | ForEach-Object { $_.full_name } | Where-Object { $_ })
}

$Listener = $null
$Prefix = ""
foreach ($tryPort in ($Port..($Port + 10))) {
  $candidate = New-Object System.Net.HttpListener
  $tryPrefix = "http://127.0.0.1:${tryPort}/"
  $candidate.Prefixes.Add($tryPrefix)
  try {
    $candidate.Start()
    $Listener = $candidate
    $Port = $tryPort
    $Prefix = $tryPrefix
    break
  } catch {
    try { $candidate.Close() } catch {}
  }
}
if ($null -eq $Listener) {
  throw "Could not start local server on ports ${Port}-$($Port + 10). Close any existing copy and try again."
}

Write-Host "Windows APK Manager Web App running at $Prefix" -ForegroundColor Cyan
Write-Host "Keep this window open while using the app. Press Ctrl+C to stop." -ForegroundColor DarkGray

if (-not $NoBrowser) {
  $edge = @(
    "${env:ProgramFiles(x86)}\Microsoft\Edge\Application\msedge.exe",
    "${env:ProgramFiles}\Microsoft\Edge\Application\msedge.exe"
  ) | Where-Object { Test-Path $_ } | Select-Object -First 1
  if ($edge) {
    Start-Process $edge "--app=$Prefix"
  } else {
    Start-Process $Prefix
  }
}

try {
  while ($Listener.IsListening) {
    $ctx = $Listener.GetContext()
    $req = $ctx.Request
    $resp = $ctx.Response
    $path = $req.Url.AbsolutePath

    # Protect loopback mutation APIs from cross-origin browser requests
    $origin = $req.Headers["Origin"]
    if ($origin -and ($origin -ne "http://127.0.0.1:${Port}") -and ($origin -ne "http://localhost:${Port}")) {
      Send-Json $resp 403 @{ error = "Forbidden origin" }
      continue
    }

    try {
      if ($req.HttpMethod -eq "GET" -and $path -eq "/") {
        $html = [IO.File]::ReadAllBytes($WebIndexPath)
        $resp.StatusCode = 200
        $resp.ContentType = "text/html; charset=utf-8"
        $resp.Headers.Add("Cache-Control", "no-store")
        $resp.ContentLength64 = $html.Length
        $resp.OutputStream.Write($html, 0, $html.Length)
        $resp.OutputStream.Close()
      }
      elseif ($req.HttpMethod -eq "GET" -and $path -eq "/api/state") {
        Send-Json $resp 200 (Get-PublicState)
      }
      elseif ($req.HttpMethod -eq "POST" -and $path -eq "/api/devices") {
        $script:State.adbPath = Find-Adb
        $script:State.devices = @(Get-ConnectedAdbDevices -Adb $script:State.adbPath)
        $script:State.status = "Found $($script:State.devices.Count) connected ADB device(s)."
        Send-Json $resp 200 (Get-PublicState)
      }
      elseif ($req.HttpMethod -eq "POST" -and $path -eq "/api/settings") {
        $body = Read-JsonBody $req
        $loginNote = ""
        if ($body.clearToken -eq $true) {
          Clear-SavedToken
        }
        $rawTok = [string]$body.token
        if (-not [string]::IsNullOrWhiteSpace($rawTok)) {
          $cleanTok = Normalize-Token $rawTok
          $userObj = Invoke-GitHubApi -PathOrUrl "/user" -Token $cleanTok
          [void](Save-TokenValue $cleanTok)
          if ($userObj -and $userObj.login) { $loginNote = " Signed in as @$($userObj.login)." }
        }
        $rawRepo = ([string]$body.syncRepo).Trim()
        if ($rawRepo) {
          $cleanRepo = Extract-RepoSlug $rawRepo
          if (-not $cleanRepo) {
            throw "Enter a valid Shared Sync Repository (owner/repo)."
          }
          $script:State.syncRepo = $cleanRepo
        } else {
          $script:State.syncRepo = ""
        }
        $sp = ([string]$body.syncPath).Trim().Replace('\', '/').TrimStart('/')
        $script:State.syncPath = if ($sp) { $sp } else { "repos.conf" }
        Save-JsonMap $SyncCfgFile @{ repo = $script:State.syncRepo; path = $script:State.syncPath }
        $script:State.status = "Settings saved.$loginNote"
        Send-Json $resp 200 (Get-PublicState)
      }
      elseif ($req.HttpMethod -eq "POST" -and $path -eq "/api/pair") {
        $body = Read-JsonBody $req
        if (-not $script:State.adbPath) { throw "adb.exe not found." }
        $pairAddr = ([string]$body.pairAddress).Trim()
        if (-not $pairAddr) {
          $h = ([string]$body.host).Trim(); $pp = ([string]$body.pairPort).Trim()
          if ($h -and $pp) { $pairAddr = "${h}:${pp}" }
        }
        $cd = ([string]$body.code).Trim()
        if ($pairAddr -notmatch '^([A-Za-z0-9._-]+|\[[0-9a-fA-F:]+\]):(\d{1,5})$') {
          throw "Enter a valid pairing address (IP:Port)."
        }
        $pairHost = $matches[1]
        if ($cd -notmatch '^\d{4,10}$') {
          throw "Enter a valid pairing code."
        }
        $out = (Invoke-Native $script:State.adbPath @("pair", $pairAddr, $cd)).text
        $connAddr = ([string]$body.connectAddress).Trim()
        if (-not $connAddr -and $body.connectPort) { $connAddr = ([string]$body.connectPort).Trim() }
        if ($connAddr -match '^\d{1,5}$') { $connAddr = "${pairHost}:${connAddr}" }
        if ($connAddr -match '^([A-Za-z0-9._-]+|\[[0-9a-fA-F:]+\]):(\d{1,5})$') {
          $cout = (Invoke-Native $script:State.adbPath @("connect", $connAddr)).text
          $out = "$out`n$cout"
        }
        $script:State.devices = @(Get-ConnectedAdbDevices -Adb $script:State.adbPath)
        $script:State.status = "Device list refreshed."
        Send-Json $resp 200 @{ ok = $true; output = $out; state = (Get-PublicState) }
      }
      elseif ($req.HttpMethod -eq "POST" -and $path -eq "/api/connect") {
        $body = Read-JsonBody $req
        if (-not $script:State.adbPath) { throw "adb.exe not found." }
        $connAddr = ([string]$body.connectAddress).Trim()
        $pairAddr = ([string]$body.pairAddress).Trim()
        if (-not $connAddr) {
          $h = ([string]$body.host).Trim(); $cp = ([string]$body.connectPort).Trim()
          if ($h -and $cp) { $connAddr = "${h}:${cp}" }
          elseif ($pairAddr) { $connAddr = $pairAddr }
        }
        if ($connAddr -match '^\d{1,5}$' -and $pairAddr -match '^([A-Za-z0-9._-]+|\[[0-9a-fA-F:]+\]):\d{1,5}$') {
          $connAddr = "$($matches[1]):${connAddr}"
        }
        if ($connAddr -notmatch '^([A-Za-z0-9._-]+|\[[0-9a-fA-F:]+\]):(\d{1,5})$') {
          throw "Enter a valid ADB address (IP:Port)."
        }
        $out = (Invoke-Native $script:State.adbPath @("connect", $connAddr)).text
        $script:State.devices = @(Get-ConnectedAdbDevices -Adb $script:State.adbPath)
        Send-Json $resp 200 @{ ok = $true; output = $out; state = (Get-PublicState) }
      }
      elseif ($req.HttpMethod -eq "POST" -and $path -eq "/api/shared/pull") {
        $tok = Read-SavedToken
        if (-not $tok) { throw "Save a GitHub token first." }
        $repos = Pull-Shared $tok
        $script:State.status = "Pulled $($repos.Count) repo(s) from $($script:State.syncRepo)/$($script:State.syncPath)."
        Send-Json $resp 200 (Get-PublicState)
      }
      elseif ($req.HttpMethod -eq "POST" -and $path -eq "/api/shared/push") {
        $tok = Read-SavedToken
        if (-not $tok) { throw "Save a GitHub token first." }
        if ($script:State.repos.Count -eq 0) { $script:State.repos = @(Resolve-Repos $tok) }
        Push-Shared $tok
        $script:State.status = "Pushed $($script:State.repos.Count) repo(s) to $($script:State.syncRepo)/$($script:State.syncPath)."
        Send-Json $resp 200 (Get-PublicState)
      }
      elseif ($req.HttpMethod -eq "POST" -and $path -eq "/api/sync/start") {
        $tok = Read-SavedToken
        if (-not $tok) { throw "Save a GitHub token in Settings first." }
        $script:State.adbPath = Find-Adb
        $script:State.devices = @(Get-ConnectedAdbDevices -Adb $script:State.adbPath)
        $repos = @(Resolve-Repos $tok)
        $script:State.repos = $repos
        $script:State.progress = 0
        $script:State.progressMax = [Math]::Max($repos.Count, 1)
        $existing = @{}
        foreach ($b in $script:State.builds) { $existing[$b.repo.ToLowerInvariant()] = $b }
        $initBuilds = New-Object System.Collections.Generic.List[hashtable]
        foreach ($r in $repos) {
          $k = $r.ToLowerInvariant()
          if ($existing.ContainsKey($k)) { $initBuilds.Add($existing[$k]) }
          else { $initBuilds.Add(@{ repo = $r; run = ""; status = "IDLE"; detail = "Queued..."; pkg = ""; sha = ""; artId = ""; apkPath = "" }) }
        }
        $script:State.builds = $initBuilds.ToArray()
        $script:State.status = "Checking $($repos.Count) repo(s)..."
        Send-Json $resp 200 @{ repos = $repos; state = (Get-PublicState) }
      }
      elseif ($req.HttpMethod -eq "POST" -and $path -eq "/api/sync/repo") {
        $tok = Read-SavedToken
        if (-not $tok) { throw "Save a GitHub token in Settings first." }
        $body = Read-JsonBody $req
        $repo = Extract-RepoSlug ([string]$body.repo)
        if (-not $repo) { throw "Invalid repo slug." }
        $idx = [int]$body.index
        $total = [Math]::Max([int]$body.total, 1)
        $selSet = @{}
        if ($body.selectedSerials) { foreach ($s in $body.selectedSerials) { $selSet[[string]$s] = $true } }
        $targets = @($script:State.devices | Where-Object { $selSet.ContainsKey($_.serial) })
        $abi = if ($targets.Count -gt 0) { $targets[0].abi } else { "" }

        $entry = @{ repo = $repo; run = ""; status = "IDLE"; detail = ""; pkg = ""; sha = ""; artId = ""; apkPath = "" }
        try {
          $runs = Invoke-GitHubApi -PathOrUrl "/repos/$repo/actions/runs?per_page=3" -Token $tok
          $latest = $runs.workflow_runs | Select-Object -First 1
          if ($null -eq $latest) {
            $entry.detail = "No workflow runs"
          } else {
            $entry.run = "#$($latest.run_number)"
            if ($latest.status -ne "completed") { $entry.status = "BUILDING"; $entry.detail = "$($latest.head_branch) | $($latest.status)" }
            elseif ($latest.conclusion -ne "success") { $entry.status = "FAILED"; $entry.detail = "$($latest.head_branch) | $($latest.conclusion)" }

            $chosenRun = $null; $chosenArt = $null
            foreach ($cand in @($runs.workflow_runs | Where-Object { $_.status -eq "completed" -and $_.conclusion -eq "success" } | Select-Object -First 2)) {
              $arts = Invoke-GitHubApi -PathOrUrl "/repos/$repo/actions/runs/$($cand.id)/artifacts?per_page=20" -Token $tok
              $scored = @($arts.artifacts | Where-Object { -not $_.expired } | ForEach-Object { [pscustomobject]@{ art = $_; score = (Score-Artifact $_.name $repo) } } | Where-Object { $_.score -gt 0 } | Sort-Object -Property score -Descending)
              if ($scored.Count -gt 0) { $chosenRun = $cand; $chosenArt = $scored[0].art; break }
            }
            if ($null -eq $chosenArt) {
              if ($entry.status -eq "IDLE") { $entry.detail = "No active APK artifact" }
            } else {
              $entry.run = "#$($chosenRun.run_number)"; $entry.artId = "$($chosenArt.id)"
              $ck = "$repo|$($chosenArt.id)"
              $apkPath = ""; $apkSha = ""; $pkg = ""
              if ($script:ArtifactCache.ContainsKey($ck)) {
                $c = $script:ArtifactCache[$ck]
                if ($c.apkPath -and (Test-Path $c.apkPath)) { $apkPath = $c.apkPath; $apkSha = $c.sha; $pkg = $c.pkg }
              }
              if (-not $apkPath) {
                $tmp = Join-Path $CacheDir ("tmp_" + [Guid]::NewGuid().ToString("N"))
                $zp = Join-Path $tmp "art.zip"
                New-Item -ItemType Directory -Force -Path $tmp | Out-Null
                try {
                  Invoke-WebRequest -Uri $chosenArt.archive_download_url -TimeoutSec 90 -Headers @{ "Accept" = "application/vnd.github+json"; "Authorization" = "Bearer $tok"; "User-Agent" = "ArchiveWatcher-WindowsWeb/1.0" } -OutFile $zp -UseBasicParsing
                  $ex = Join-Path $tmp "out"
                  [System.IO.Compression.ZipFile]::ExtractToDirectory($zp, $ex)
                  $best = Pick-BestApk -Folder $ex -Abi $abi
                  if ($best) {
                    $safe = $repo -replace '[/\\:]', '_'
                    $apkPath = Join-Path $OutDir "${safe}_run$($chosenRun.run_number)_$([IO.Path]::GetFileName($best))"
                    Copy-Item -Path $best -Destination $apkPath -Force
                    $apkSha = (Get-FileHash -Algorithm SHA256 -Path $apkPath).Hash.ToLowerInvariant()
                    $pkg = Read-ApkPackageName $apkPath
                    $script:ArtifactCache[$ck] = @{ apkPath = $apkPath; sha = $apkSha; pkg = $pkg }
                    Save-JsonMap $ArtifactCacheFile $script:ArtifactCache
                  }
                } finally { Remove-Item -Path $tmp -Recurse -Force -ErrorAction SilentlyContinue }
              }
              if ($apkPath -and (Test-Path $apkPath)) {
                if (-not $pkg) { $pkg = Read-ApkPackageName $apkPath }
                $entry.apkPath = $apkPath; $entry.sha = $apkSha; $entry.pkg = $pkg
                $cmp = Compare-Build $repo $pkg $apkSha $script:State.adbPath $targets $script:InstalledDb
                if ($entry.status -ne "BUILDING") { $entry.status = $cmp.status }
                $entry.detail = $cmp.detail
              }
            }
          }
        } catch {
          $entry.status = "FAILED"
          $entry.detail = "$($_.Exception.Message)"
        }

        $updatedList = New-Object System.Collections.Generic.List[hashtable]
        $replaced = $false
        foreach ($b in $script:State.builds) {
          if ($b.repo.Equals($repo, [System.StringComparison]::OrdinalIgnoreCase)) {
            $updatedList.Add($entry); $replaced = $true
          } else { $updatedList.Add($b) }
        }
        if (-not $replaced) { $updatedList.Add($entry) }
        $script:State.builds = $updatedList.ToArray()
        $script:State.progressMax = $total
        $script:State.progress = [Math]::Min($idx + 1, $total)
        if ($script:State.progress -ge $total) {
          $outN = @($script:State.builds | Where-Object { $_.status -eq "NEW" -or $_.status -eq "DIFF" }).Count
          $sameN = @($script:State.builds | Where-Object { $_.status -eq "SAME" }).Count
          $script:State.status = "Synced $total repo(s) | $sameN up to date | $outN ready to install"
        } else {
          $script:State.status = "Checked ($($script:State.progress)/$total): $repo"
        }
        Send-Json $resp 200 (Get-PublicState)
      }
      elseif ($req.HttpMethod -eq "POST" -and $path -eq "/api/sync") {
        $tok = Read-SavedToken
        if (-not $tok) { throw "Save a GitHub token in Settings first." }
        $body = Read-JsonBody $req
        $selSet = @{}
        if ($body.selectedSerials) { foreach ($s in $body.selectedSerials) { $selSet[[string]$s] = $true } }
        $script:State.adbPath = Find-Adb
        $script:State.devices = @(Get-ConnectedAdbDevices -Adb $script:State.adbPath)
        $targets = @($script:State.devices | Where-Object { $selSet.ContainsKey($_.serial) })
        $abi = if ($targets.Count -gt 0) { $targets[0].abi } else { "" }

        $repos = @(Resolve-Repos $tok)
        $script:State.repos = $repos
        $builds = New-Object System.Collections.Generic.List[hashtable]
        $script:State.progressMax = [Math]::Max($repos.Count, 1)

        for ($i = 0; $i -lt $repos.Count; $i++) {
          $repo = $repos[$i]
          $entry = @{ repo = $repo; run = ""; status = "IDLE"; detail = ""; pkg = ""; sha = ""; artId = ""; apkPath = "" }
          try {
            $runs = Invoke-GitHubApi -PathOrUrl "/repos/$repo/actions/runs?per_page=3" -Token $tok
            $latest = $runs.workflow_runs | Select-Object -First 1
            if ($null -eq $latest) { $entry.detail = "No workflow runs"; $builds.Add($entry); continue }
            $entry.run = "#$($latest.run_number)"
            if ($latest.status -ne "completed") { $entry.status = "BUILDING"; $entry.detail = "$($latest.head_branch) | $($latest.status)" }
            elseif ($latest.conclusion -ne "success") { $entry.status = "FAILED"; $entry.detail = "$($latest.head_branch) | $($latest.conclusion)" }

            $chosenRun = $null; $chosenArt = $null
            foreach ($cand in @($runs.workflow_runs | Where-Object { $_.status -eq "completed" -and $_.conclusion -eq "success" } | Select-Object -First 2)) {
              $arts = Invoke-GitHubApi -PathOrUrl "/repos/$repo/actions/runs/$($cand.id)/artifacts?per_page=20" -Token $tok
              $scored = @($arts.artifacts | Where-Object { -not $_.expired } | ForEach-Object { [pscustomobject]@{ art = $_; score = (Score-Artifact $_.name $repo) } } | Where-Object { $_.score -gt 0 } | Sort-Object -Property score -Descending)
              if ($scored.Count -gt 0) { $chosenRun = $cand; $chosenArt = $scored[0].art; break }
            }
            if ($null -eq $chosenArt) { if ($entry.status -eq "IDLE") { $entry.detail = "No active APK artifact" }; $builds.Add($entry); continue }

            $entry.run = "#$($chosenRun.run_number)"; $entry.artId = "$($chosenArt.id)"
            $ck = "$repo|$($chosenArt.id)"
            $apkPath = ""; $apkSha = ""; $pkg = ""
            if ($script:ArtifactCache.ContainsKey($ck)) {
              $c = $script:ArtifactCache[$ck]
              if ($c.apkPath -and (Test-Path $c.apkPath)) { $apkPath = $c.apkPath; $apkSha = $c.sha; $pkg = $c.pkg }
            }
            if (-not $apkPath) {
              $tmp = Join-Path $CacheDir ("tmp_" + [Guid]::NewGuid().ToString("N"))
              $zp = Join-Path $tmp "art.zip"
              New-Item -ItemType Directory -Force -Path $tmp | Out-Null
              try {
                Invoke-WebRequest -Uri $chosenArt.archive_download_url -TimeoutSec 90 -Headers @{ "Accept" = "application/vnd.github+json"; "Authorization" = "Bearer $tok"; "User-Agent" = "ArchiveWatcher-WindowsWeb/1.0" } -OutFile $zp -UseBasicParsing
                $ex = Join-Path $tmp "out"
                [System.IO.Compression.ZipFile]::ExtractToDirectory($zp, $ex)
                $best = Pick-BestApk -Folder $ex -Abi $abi
                if ($best) {
                  $safe = $repo -replace '[/\\:]', '_'
                  $apkPath = Join-Path $OutDir "${safe}_run$($chosenRun.run_number)_$([IO.Path]::GetFileName($best))"
                  Copy-Item -Path $best -Destination $apkPath -Force
                  $apkSha = (Get-FileHash -Algorithm SHA256 -Path $apkPath).Hash.ToLowerInvariant()
                  $pkg = Read-ApkPackageName $apkPath
                  $script:ArtifactCache[$ck] = @{ apkPath = $apkPath; sha = $apkSha; pkg = $pkg }
                  Save-JsonMap $ArtifactCacheFile $script:ArtifactCache
                }
              } finally { Remove-Item -Path $tmp -Recurse -Force -ErrorAction SilentlyContinue }
            }
            if ($apkPath -and (Test-Path $apkPath)) {
              if (-not $pkg) { $pkg = Read-ApkPackageName $apkPath }
              $entry.apkPath = $apkPath; $entry.sha = $apkSha; $entry.pkg = $pkg
              $cmp = Compare-Build $repo $pkg $apkSha $script:State.adbPath $targets $script:InstalledDb
              if ($entry.status -ne "BUILDING") { $entry.status = $cmp.status }
              $entry.detail = $cmp.detail
            }
          } catch {
            $entry.status = "FAILED"
            $entry.detail = "$($_.Exception.Message)"
          }
          $builds.Add($entry)
        }

        $script:State.builds = $builds.ToArray()
        $outN = @($script:State.builds | Where-Object { $_.status -eq "NEW" -or $_.status -eq "DIFF" }).Count
        $sameN = @($script:State.builds | Where-Object { $_.status -eq "SAME" }).Count
        $script:State.progress = $script:State.progressMax
        $script:State.status = "Synced $($repos.Count) repo(s) | $sameN up to date | $outN ready to install"
        Send-Json $resp 200 (Get-PublicState)
      }
      elseif ($req.HttpMethod -eq "POST" -and $path -eq "/api/devices/disconnect") {
        $body = Read-JsonBody $req
        $ser = ([string]$body.serial).Trim()
        if (-not $ser) { throw "Missing device serial." }
        if ($script:State.adbPath -and ($ser -match ':\d+$' -or $ser -match '_adb-tls-connect\._tcp')) {
          [void](Invoke-Native $script:State.adbPath @("disconnect", $ser))
        }
        $script:HiddenDevices[$ser] = $true
        Save-JsonMap $HiddenDevicesFile $script:HiddenDevices
        $script:State.devices = @(Get-ConnectedAdbDevices -Adb $script:State.adbPath)
        $script:State.status = "Removed $ser (click Show Hidden to restore)."
        Send-Json $resp 200 (Get-PublicState)
      }
      elseif ($req.HttpMethod -eq "POST" -and $path -eq "/api/devices/unhide") {
        $script:HiddenDevices = @{}
        Save-JsonMap $HiddenDevicesFile $script:HiddenDevices
        $script:State.devices = @(Get-ConnectedAdbDevices -Adb $script:State.adbPath)
        $script:State.status = "Restored hidden devices. Found $($script:State.devices.Count) device(s)."
        Send-Json $resp 200 (Get-PublicState)
      }
      elseif ($req.HttpMethod -eq "POST" -and $path -eq "/api/install-all") {
        $body = Read-JsonBody $req
        $selSet = @{}
        if ($body.selectedSerials) { foreach ($s in $body.selectedSerials) { $selSet[[string]$s] = $true } }
        $script:State.adbPath = Find-Adb
        $script:State.devices = @(Get-ConnectedAdbDevices -Adb $script:State.adbPath)
        $targets = @($script:State.devices | Where-Object { $selSet.ContainsKey($_.serial) })
        if (-not $script:State.adbPath -or $targets.Count -eq 0) { throw "Connect and check at least one ADB device." }

        $ok = 0; $fail = 0; $firstErr = ""
        $pending = @($script:State.builds | Where-Object { ($_.status -eq "NEW" -or $_.status -eq "DIFF" -or $_.status -eq "FAILED") -and $_.apkPath -and (Test-Path $_.apkPath) })
        foreach ($item in $pending) {
          $itemErr = ""
          foreach ($d in $targets) {
            $ir = Invoke-Native $script:State.adbPath @("-s", $d.serial, "install", "-r", "-d", "-t", $item.apkPath)
            $outText = ($ir.text | Out-String).Trim()
            $succeeded = ($ir.exitCode -eq 0 -and $outText -match '\bSuccess\b' -and $outText -notmatch 'Failure\s*\[')
            if ($succeeded) {
              $ok++
              $rec = @{ pkg = $item.pkg; run = $item.run; artId = $item.artId; sha = $item.sha; apkPath = $item.apkPath }
              $script:InstalledDb["$($d.serial)|$($item.repo)"] = $rec
              $script:InstalledDb[$item.repo] = $rec
              Save-JsonMap $InstalledDbFile $script:InstalledDb
            } else {
              $fail++
              $reason = if ($outText -match 'Failure\s*\[([^\]]+)\]') { $matches[1] } elseif ($outText) { ($outText -split "`r?`n" | Where-Object { $_.Trim() } | Select-Object -Last 1).Trim() } else { "exit $($ir.exitCode)" }
              if ($reason -match 'INSTALL_FAILED_UPDATE_INCOMPATIBLE') { $reason = "$reason (signature mismatch - uninstall existing app first)" }
              $itemErr = "Install failed on $($d.model): $reason"
              if (-not $firstErr) { $firstErr = "$($item.repo): $itemErr" }
            }
          }
          if ($itemErr) {
            $item.status = "FAILED"
            $item.detail = $itemErr
          } else {
            $cmp = Compare-Build $item.repo $item.pkg $item.sha $script:State.adbPath $targets $script:InstalledDb
            $item.status = $cmp.status
            $item.detail = $cmp.detail
          }
        }
        $summary = "Install All complete | $ok succeeded, $fail failed across $($targets.Count) device(s)."
        if ($firstErr) { $summary = "$summary $firstErr" }
        $script:State.status = $summary
        Send-Json $resp 200 (Get-PublicState)
      }
      else {
        Send-Json $resp 404 @{ error = "Not found" }
      }
    } catch {
      Send-Json $resp 400 @{ error = $_.Exception.Message }
    }
  }
} finally {
  $Listener.Stop()
  $Listener.Close()
}
