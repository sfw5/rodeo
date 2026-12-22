<#
  Windows APK Manager (Archive Watcher Companion)
  Native Windows Forms GUI (Windows PowerShell 5.1 & PowerShell 7+, zero extra installs).
  Shares the exact same repos.conf format as Archive Watcher (Android) and Termux.
  Supports:
    - Multi-device checklist (USB & Wi-Fi ADB)
    - Wireless Device Pairing dialog (adb pair + adb connect)
    - Exact APK SHA-256 comparison against each checked device (ignores static versionCode/versionName)
    - One-click Install All to all checked devices
#>
param(
  [string]$SyncRepo = "",
  [string]$SyncPath = "repos.conf",
  [string]$Device = "",
  [switch]$AutoInstall,
  [switch]$Headless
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
Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing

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

#region Shared helpers (GitHub, repos.conf, APK, ADB)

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
      if ($null -ne $obj) {
        $obj.PSObject.Properties | ForEach-Object { $map[$_.Name] = $_.Value }
      }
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
  if ($t.StartsWith("Bearer ", [System.StringComparison]::OrdinalIgnoreCase)) {
    $t = $t.Substring(7).Trim()
  }
  if ($t.StartsWith("token ", [System.StringComparison]::OrdinalIgnoreCase)) {
    $t = $t.Substring(6).Trim()
  }
  $t = $t.Trim('"').Trim("'")
  return ($t -replace '\s+', '')
}

function Extract-RepoSlug([string]$Raw) {
  if ([string]::IsNullOrWhiteSpace($Raw)) { return $null }
  $s = $Raw.Trim()
  $s = $s -replace '^https?://github\.com/', ''
  $s = $s -replace '\.git$', ''
  $s = $s.TrimEnd('/')
  if ($s -match '^([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)$') {
    return $matches[1]
  }
  return $null
}

function Get-TokenInfo {
  if (Test-Path $TokenFile) {
    $fTok = Normalize-Token (Get-Content -Raw -Path $TokenFile)
    if (-not [string]::IsNullOrWhiteSpace($fTok)) { return @{ token = $fTok; source = "saved token" } }
  }
  $t = Normalize-Token $env:GITHUB_TOKEN
  if (-not [string]::IsNullOrWhiteSpace($t)) { return @{ token = $t; source = "GITHUB_TOKEN env" } }
  if (Get-Command gh -ErrorAction SilentlyContinue) {
    try {
      $r = Invoke-Native "gh" @("auth", "token"); $ghTok = if ($r.exitCode -eq 0) { Normalize-Token $r.text } else { "" }
      if (-not [string]::IsNullOrWhiteSpace($ghTok)) { return @{ token = $ghTok; source = "gh CLI" } }
    } catch {}
  }
  return @{ token = ""; source = "" }
}

function Read-SavedToken {
  return (Get-TokenInfo).token
}

function Save-TokenValue([string]$Raw) {
  $clean = Normalize-Token $Raw
  if (-not [string]::IsNullOrWhiteSpace($clean)) {
    if (-not (Test-Path $ConfigDir)) { New-Item -ItemType Directory -Force -Path $ConfigDir | Out-Null }
    Set-Content -Path $TokenFile -Value $clean -Encoding ASCII -NoNewline
  } elseif (Test-Path $TokenFile) {
    Remove-Item -Path $TokenFile -Force -ErrorAction SilentlyContinue
  }
  return $clean
}

function Invoke-GitHubApi([string]$PathOrUrl, [string]$Token, [string]$Method = "GET", $Body = $null) {
  $url = if ($PathOrUrl.StartsWith("http")) { $PathOrUrl } else { "https://api.github.com$PathOrUrl" }
  $headers = @{
    "Accept"        = "application/vnd.github+json"
    "Authorization" = "Bearer $Token"
    "User-Agent"    = "ArchiveWatcher-Windows/1.0"
  }
  $params = @{
    Uri        = $url
    Method     = $Method
    TimeoutSec = 15
    Headers    = $headers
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
  $result = New-Object System.Collections.Generic.List[string]
  foreach ($rawLine in ($Text -split "`r?`n")) {
    $line = ($rawLine -split '#')[0].Trim()
    if ([string]::IsNullOrWhiteSpace($line)) { continue }
    $first = ($line -split '\|')[0].Trim()
    $slug = Extract-RepoSlug $first
    if ($null -ne $slug) {
      $key = $slug.ToLowerInvariant()
      if (-not $seen.ContainsKey($key)) {
        $seen[$key] = $true
        $result.Add($slug)
      }
    }
  }
  return ,$result.ToArray()
}

function Format-ReposConf([string[]]$Repos) {
  $lines = @(
    "# Shared Archive Watcher repository list",
    "# Used by Android (Archive Watcher), Windows (Windows-APK-Manager.ps1), and Termux"
  )
  foreach ($r in $Repos) {
    $slug = Extract-RepoSlug $r
    if ($null -ne $slug) { $lines += $slug }
  }
  return ($lines -join "`n") + "`n"
}

function Pull-SharedRepos([string]$Token, [string]$RepoSlug, [string]$Path) {
  $cleanRepo = Extract-RepoSlug $RepoSlug
  if ([string]::IsNullOrWhiteSpace($cleanRepo)) { throw "Invalid shared repo slug: $RepoSlug" }
  $cleanPath = ($Path.TrimStart('/'))
  if ([string]::IsNullOrWhiteSpace($cleanPath)) { $cleanPath = "repos.conf" }
  $encodedPath = ($cleanPath -split '/' | ForEach-Object { [Uri]::EscapeDataString($_) }) -join '/'
  $resp = Invoke-GitHubApi -PathOrUrl "/repos/$cleanRepo/contents/$encodedPath" -Token $Token
  if (-not $resp -or -not $resp.content) { throw "$cleanPath in $cleanRepo is empty or unreadable." }
  $b64 = ($resp.content -replace '\s', '')
  $text = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($b64))
  $repos = Parse-ReposConf $text
  Set-Content -Path $ReposFile -Value (Format-ReposConf $repos) -Encoding UTF8 -NoNewline
  Save-JsonMap $SyncCfgFile @{ repo = $cleanRepo; path = $cleanPath }
  return ,$repos
}

function Push-SharedRepos([string]$Token, [string]$RepoSlug, [string]$Path, [string[]]$Repos) {
  $cleanRepo = Extract-RepoSlug $RepoSlug
  if ([string]::IsNullOrWhiteSpace($cleanRepo)) { throw "Invalid shared repo slug: $RepoSlug" }
  $cleanPath = ($Path.TrimStart('/'))
  if ([string]::IsNullOrWhiteSpace($cleanPath)) { $cleanPath = "repos.conf" }
  $encodedPath = ($cleanPath -split '/' | ForEach-Object { [Uri]::EscapeDataString($_) }) -join '/'
  $existingSha = $null
  try {
    $existing = Invoke-GitHubApi -PathOrUrl "/repos/$cleanRepo/contents/$encodedPath" -Token $Token
    $existingSha = $existing.sha
  } catch {}
  $confText = Format-ReposConf $Repos
  $b64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($confText))
  $payload = @{
    message = "Update shared repos.conf from Windows APK Manager"
    content = $b64
  }
  if (-not [string]::IsNullOrWhiteSpace($existingSha)) {
    $payload["sha"] = $existingSha
  }
  Invoke-GitHubApi -PathOrUrl "/repos/$cleanRepo/contents/$encodedPath" -Token $Token -Method "PUT" -Body $payload | Out-Null
  Save-JsonMap $SyncCfgFile @{ repo = $cleanRepo; path = $cleanPath }
}

function Find-Adb {
  $cmd = Get-Command adb -ErrorAction SilentlyContinue
  if ($null -ne $cmd) { return $cmd.Source }
  $candidates = @(
    (Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"),
    $(if ($env:ANDROID_HOME) { Join-Path $env:ANDROID_HOME "platform-tools\adb.exe" } else { "" }),
    (Join-Path $env:USERPROFILE "platform-tools\adb.exe"),
    "C:\platform-tools\adb.exe"
  ) | Where-Object { $_ -and (Test-Path $_) }
  if ($candidates.Count -gt 0) { return $candidates[0] }
  return $null
}

function Get-ConnectedAdbDevices([string]$Adb) {
  $list = New-Object System.Collections.Generic.List[hashtable]
  if (-not $Adb) { return $list }
  $rawItems = New-Object System.Collections.Generic.List[hashtable]
  $lines = (Invoke-Native $Adb @("devices", "-l")).lines
  foreach ($l in $lines) {
    if ($l -match '^(\S+)\s+device\b(.*)$') {
      $serial = $matches[1]
      $meta = $matches[2]
      $model = ""
      if ($meta -match 'model:(\S+)') { $model = ($matches[1] -replace '_', ' ') }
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
      $rawItems.Add(@{
        serial   = $serial
        model    = $model
        abi      = $abi
        type     = $connType
        hwSerial = $hwSerial.ToUpperInvariant()
        isMdns   = $isMdns
        label    = "$model [$connType] | $serial" + $(if ($abi) { " ($abi)" } else { "" })
        _rank    = $rank
      })
    }
  }
  $byHwId = @{}
  foreach ($item in $rawItems) {
    $dedupKey = if ($item.hwSerial) { "HW:$($item.hwSerial)" } else { "SER:$($item.serial)" }
    if (-not $byHwId.ContainsKey($dedupKey) -or $item._rank -gt $byHwId[$dedupKey]._rank) {
      $byHwId[$dedupKey] = $item
    }
  }
  $kept = @($byHwId.Values)
  foreach ($v in $kept) {
    if ($script:HiddenDevices -and $script:HiddenDevices.ContainsKey($v.serial)) { continue }
    if ($v.isMdns) {
      $shadowed = $kept | Where-Object {
        $_.serial -ne $v.serial -and $_._rank -gt $v._rank -and $_.model.Equals($v.model, [System.StringComparison]::OrdinalIgnoreCase) -and (-not $_.hwSerial -or -not $v.hwSerial -or $_.hwSerial -eq $v.hwSerial)
      } | Select-Object -First 1
      if ($shadowed) { continue }
    }
    $list.Add(@{
      serial = $v.serial
      model  = $v.model
      abi    = $v.abi
      type   = $v.type
      label  = $v.label
    })
  }
  return $list
}

function Get-FileSha256Lower([string]$Path) {
  return (Get-FileHash -Algorithm SHA256 -Path $Path).Hash.ToLowerInvariant()
}

function Score-Artifact([string]$Name, [string]$RepoSlug) {
  $n = $Name.ToLowerInvariant()
  if ($n -match 'log|report|result|coverage|metadata|surefire|lint|checkstyle|jacoco|cache|gradle|trace|bundle-tool|mapping|symbol|proguard|javadoc|doc') {
    return 0
  }
  if ($n -match '\.(txt|json|xml|md)$') { return 0 }
  $score = 0
  if ($n.EndsWith(".apk")) { $score += 100 }
  elseif ($n.Contains("apk")) { $score += 80 }
  if ($n.Contains("release")) { $score += 30 }
  if ($n.Contains("debug")) { $score += 20 }
  if ($n.Contains("app")) { $score += 25 }
  if ($n.Contains("launcher")) { $score += 35 }
  $repoShort = (($RepoSlug -split '/')[-1].ToLowerInvariant()) -replace '[^a-z0-9]', ''
  $normName = $n -replace '[^a-z0-9]', ''
  if ($repoShort -and $normName.Contains($repoShort)) { $score += 40 }
  return $score
}

function Pick-BestApk([string]$Folder, [string]$Abi) {
  $apks = @(Get-ChildItem -Path $Folder -Recurse -File -Filter "*.apk" | Sort-Object FullName)
  if ($apks.Count -eq 0) { return $null }
  if ($apks.Count -eq 1) { return $apks[0].FullName }
  $abiLow = ($Abi | Out-String).Trim().ToLowerInvariant()
  if ($abiLow) {
    foreach ($a in $apks) {
      if ($a.Name.ToLowerInvariant().Contains($abiLow)) { return $a.FullName }
    }
  }
  foreach ($a in $apks) {
    if ($a.Name.ToLowerInvariant().Contains("universal")) { return $a.FullName }
  }
  foreach ($a in $apks) {
    $ln = $a.Name.ToLowerInvariant()
    if ($ln -notmatch 'arm64-v8a|armeabi-v7a|armeabi|x86_64|x86') { return $a.FullName }
  }
  return $apks[0].FullName
}

function Read-ApkPackageName([string]$ApkPath) {
  if (Get-Command aapt2 -ErrorAction SilentlyContinue) {
    $out = ((Invoke-Native "aapt2" @("dump", "badging", $ApkPath)).lines | Select-Object -First 5) -join "`n"
    if ($out -match "package: name='([^']+)'") { return $matches[1] }
  }
  if (Get-Command aapt -ErrorAction SilentlyContinue) {
    $out = ((Invoke-Native "aapt" @("dump", "badging", $ApkPath)).lines | Select-Object -First 5) -join "`n"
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
      if ($data.Length -lt 24) { return "" }
      $type = [BitConverter]::ToUInt16($data, 0)
      if ($type -ne 0x0003) { return "" }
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
        if ($strings[$i] -eq "package" -and $strings[$i + 1].Contains(".")) {
          return $strings[$i + 1]
        }
      }
      foreach ($s in $strings) {
        if ($s -match '^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$' -and -not $s.StartsWith("android.") -and -not $s.StartsWith("http")) {
          return $s
        }
      }
    } finally {
      $zip.Dispose()
    }
  } catch {}
  return ""
}

function Get-DeviceApkSha256([string]$Adb, [string]$Serial, [string]$Pkg) {
  if (-not $Adb -or -not $Serial -or -not $Pkg) { return "" }
  if ($Pkg -notmatch '^[A-Za-z0-9_.]+$') { return "" }
  $cmd = "pm path $Pkg 2>/dev/null | sed -n 's/^package://p' | head -n 1 | xargs sha256sum 2>/dev/null"
  $out = (Invoke-Native $Adb @("-s", $Serial, "shell", $cmd)).text
  if ($out -match '([0-9a-fA-F]{64})\b') {
    return $matches[1].ToLowerInvariant()
  }
  return ""
}

function Load-RepoList([string]$Token, [string]$ActiveSyncRepo, [string]$ActiveSyncPath) {
  $localCandidates = @(
    $ReposFile,
    (Join-Path $PSScriptRoot "repos.conf"),
    (Join-Path $PSScriptRoot "..\repos.conf")
  )
  foreach ($p in $localCandidates) {
    if ($p -and (Test-Path $p)) {
      $parsed = Parse-ReposConf (Get-Content -Raw -Path $p)
      if ($parsed.Count -gt 0) {
        return @{ repos = $parsed; source = $p }
      }
    }
  }
  if ($ActiveSyncRepo) {
    try {
      $pulled = Pull-SharedRepos -Token $Token -RepoSlug $ActiveSyncRepo -Path $ActiveSyncPath
      if ($pulled.Count -gt 0) {
        return @{ repos = $pulled; source = "GitHub:${ActiveSyncRepo}/${ActiveSyncPath}" }
      }
    } catch {}
  }
  $discovered = @()
  try {
    $apiRepos = Invoke-GitHubApi -PathOrUrl "/user/repos?per_page=100&sort=pushed&direction=desc&affiliation=owner,collaborator,organization_member" -Token $Token
    foreach ($r in $apiRepos) {
      if ($r.full_name) { $discovered += $r.full_name }
    }
  } catch {}
  return @{ repos = $discovered; source = "GitHub API (latest 100 pushed)" }
}

function Compare-BuildWithDevices {
  param(
    [string]$Repo,
    [string]$Pkg,
    [string]$ApkSha,
    [string]$Adb,
    $TargetDevices,
    [hashtable]$InstalledDb
  )
  if ($null -eq $TargetDevices -or $TargetDevices.Count -eq 0) {
    $rec = if ($InstalledDb.ContainsKey($Repo)) { $InstalledDb[$Repo] } else { $null }
    $lastSha = if ($rec -and $rec.sha) { $rec.sha } else { "" }
    if ($lastSha -and $lastSha -eq $ApkSha) {
      return @{ status = "SAME"; detail = "Matches cached SHA ($($ApkSha.Substring(0,8)))"; targets = @() }
    }
    return @{ status = "NEW"; detail = "Ready ($($ApkSha.Substring(0,8))) | select device"; targets = @() }
  }

  $needed = New-Object System.Collections.Generic.List[hashtable]
  $sameCount = 0
  foreach ($dev in $TargetDevices) {
    $serial = $dev.serial
    $devSha = Get-DeviceApkSha256 -Adb $Adb -Serial $serial -Pkg $Pkg
    $devKey = "${serial}|${Repo}"
    $rec = if ($InstalledDb.ContainsKey($devKey)) { $InstalledDb[$devKey] } elseif ($InstalledDb.ContainsKey($Repo)) { $InstalledDb[$Repo] } else { $null }
    $lastSha = if ($rec -and $rec.sha) { $rec.sha } else { "" }
    if ($devSha) {
      if ($devSha -eq $ApkSha) { $sameCount++ }
      else { $needed.Add($dev) }
    } elseif ($lastSha -and $lastSha -eq $ApkSha) {
      $sameCount++
    } else {
      $needed.Add($dev)
    }
  }

  if ($needed.Count -eq 0) {
    return @{ status = "SAME"; detail = "Matches all $sameCount selected device(s)"; targets = @() }
  }
  $tag = if ($sameCount -gt 0) { "DIFF" } else { "NEW" }
  $detail = "$($needed.Count)/$($TargetDevices.Count) device(s) need update ($($ApkSha.Substring(0,8)))"
  return @{ status = $tag; detail = $detail; targets = $needed.ToArray() }
}

function Sync-BuildsData {
  param(
    [string]$Token,
    [string[]]$Repos,
    [string]$Adb,
    $TargetDevices,
    [hashtable]$InstalledDb,
    [hashtable]$ArtifactCache,
    [scriptblock]$OnProgress
  )
  $results = New-Object System.Collections.Generic.List[hashtable]
  $preferredAbi = ""
  if ($null -ne $TargetDevices -and $TargetDevices.Count -gt 0 -and $TargetDevices[0].abi) {
    $preferredAbi = $TargetDevices[0].abi
  }

  for ($i = 0; $i -lt $Repos.Count; $i++) {
    $repo = $Repos[$i]
    if ($OnProgress) { & $OnProgress "Checking ($($i + 1)/$($Repos.Count)): $repo" ($i) ($Repos.Count) }
    $entry = @{
      repo     = $repo
      run      = ""
      status   = "IDLE"
      detail   = ""
      pkg      = ""
      sha      = ""
      artId    = ""
      apkPath  = ""
      targets  = @()
    }
    $runs = $null
    try {
      $runs = Invoke-GitHubApi -PathOrUrl "/repos/$repo/actions/runs?per_page=3" -Token $Token
    } catch {
      $entry.status = "FAILED"
      $entry.detail = "Could not fetch workflow runs"
      $results.Add($entry)
      continue
    }
    $latest = $runs.workflow_runs | Select-Object -First 1
    if ($null -eq $latest) {
      $entry.status = "IDLE"
      $entry.detail = "No workflow runs"
      $results.Add($entry)
      continue
    }
    $entry.run = "#$($latest.run_number)"
    if ($latest.status -ne "completed") {
      $entry.status = "BUILDING"
      $entry.detail = "$($latest.head_branch) | $($latest.status)"
    } elseif ($latest.conclusion -ne "success") {
      $entry.status = "FAILED"
      $entry.detail = "$($latest.head_branch) | $($latest.conclusion)"
    }

    $passing = @($runs.workflow_runs | Where-Object { $_.status -eq "completed" -and $_.conclusion -eq "success" } | Select-Object -First 2)
    $chosenRun = $null
    $chosenArt = $null
    foreach ($cand in $passing) {
      try {
        $artsResp = Invoke-GitHubApi -PathOrUrl "/repos/$repo/actions/runs/$($cand.id)/artifacts?per_page=20" -Token $Token
        $scored = @(
          $artsResp.artifacts |
            Where-Object { -not $_.expired } |
            ForEach-Object { [pscustomobject]@{ art = $_; score = (Score-Artifact $_.name $repo) } } |
            Where-Object { $_.score -gt 0 } |
            Sort-Object -Property score -Descending
        )
        if ($scored.Count -gt 0) {
          $chosenRun = $cand
          $chosenArt = $scored[0].art
          break
        }
      } catch {}
    }

    if ($null -eq $chosenArt) {
      if ($entry.status -eq "IDLE") { $entry.detail = "No active APK artifact" }
      $results.Add($entry)
      continue
    }

    $entry.run = "#$($chosenRun.run_number)"
    $entry.artId = "$($chosenArt.id)"
    $cacheKey = "$repo|$($chosenArt.id)"
    $apkPath = ""
    $apkSha = ""
    $pkgName = ""
    if ($ArtifactCache.ContainsKey($cacheKey)) {
      $c = $ArtifactCache[$cacheKey]
      if ($c.apkPath -and (Test-Path $c.apkPath)) {
        $apkPath = $c.apkPath
        $apkSha = $c.sha
        $pkgName = $c.pkg
      }
    }

    if (-not $apkPath) {
      if ($OnProgress) { & $OnProgress "Downloading $($chosenArt.name) ($repo)..." ($i) ($Repos.Count) }
      $tmpDir = Join-Path $CacheDir ("tmp_" + [Guid]::NewGuid().ToString("N"))
      $zipPath = Join-Path $tmpDir "artifact.zip"
      New-Item -ItemType Directory -Force -Path $tmpDir | Out-Null
      try {
        Invoke-WebRequest -Uri $chosenArt.archive_download_url -TimeoutSec 90 -Headers @{
          "Accept"        = "application/vnd.github+json"
          "Authorization" = "Bearer $Token"
          "User-Agent"    = "ArchiveWatcher-Windows/1.1"
        } -OutFile $zipPath -UseBasicParsing
        $extractDir = Join-Path $tmpDir "out"
        [System.IO.Compression.ZipFile]::ExtractToDirectory($zipPath, $extractDir)
        $bestApk = Pick-BestApk -Folder $extractDir -Abi $preferredAbi
        if ($bestApk) {
          $safeRepo = $repo -replace '[/\\:]', '_'
          $apkName = "${safeRepo}_run$($chosenRun.run_number)_$([IO.Path]::GetFileName($bestApk))"
          $apkPath = Join-Path $OutDir $apkName
          Copy-Item -Path $bestApk -Destination $apkPath -Force
          $apkSha = Get-FileSha256Lower $apkPath
          $pkgName = Read-ApkPackageName $apkPath
          $ArtifactCache[$cacheKey] = @{ apkPath = $apkPath; sha = $apkSha; pkg = $pkgName }
          Save-JsonMap $ArtifactCacheFile $ArtifactCache
        }
      } catch {
        $entry.status = "FAILED"
        $entry.detail = "Download failed"
        $results.Add($entry)
        continue
      } finally {
        Remove-Item -Path $tmpDir -Recurse -Force -ErrorAction SilentlyContinue
      }
    }

    if (-not $apkPath -or -not (Test-Path $apkPath)) {
      $entry.detail = "No .apk inside artifact"
      $results.Add($entry)
      continue
    }
    if (-not $pkgName) { $pkgName = Read-ApkPackageName $apkPath }
    $entry.apkPath = $apkPath
    $entry.sha = $apkSha
    $entry.pkg = $pkgName

    $cmp = Compare-BuildWithDevices -Repo $repo -Pkg $pkgName -ApkSha $apkSha -Adb $Adb -TargetDevices $TargetDevices -InstalledDb $InstalledDb
    if ($entry.status -ne "BUILDING") {
      $entry.status = $cmp.status
    }
    $entry.detail = $cmp.detail
    $entry.targets = $cmp.targets
    $results.Add($entry)
  }
  return $results
}

function Install-BuildsToDevices {
  param(
    [string]$Adb,
    $BuildItems,
    $SelectedDevices,
    [hashtable]$InstalledDb,
    [scriptblock]$OnProgress
  )
  $okCount = 0
  $failCount = 0
  $firstErr = ""
  $pending = @($BuildItems | Where-Object { ($_.status -eq "NEW" -or $_.status -eq "DIFF" -or $_.status -eq "FAILED") -and $_.apkPath -and (Test-Path $_.apkPath) })
  $totalSteps = $pending.Count * $SelectedDevices.Count
  $step = 0
  foreach ($item in $pending) {
    $itemErr = ""
    foreach ($dev in $SelectedDevices) {
      $step++
      $serial = $dev.serial
      if ($OnProgress) { & $OnProgress "Installing $($item.repo) ($($item.run)) -> $($dev.model) ($step/$totalSteps)..." $step $totalSteps }
      $ir = Invoke-Native $Adb @("-s", $serial, "install", "-r", "-d", "-t", $item.apkPath)
      $out = ($ir.text | Out-String).Trim()
      $succeeded = ($ir.exitCode -eq 0 -and $out -match '\bSuccess\b' -and $out -notmatch 'Failure\s*\[')
      if ($succeeded) {
        $okCount++
        $rec = @{
          pkg     = $item.pkg
          run     = $item.run
          artId   = $item.artId
          sha     = $item.sha
          apkPath = $item.apkPath
        }
        $InstalledDb["${serial}|$($item.repo)"] = $rec
        $InstalledDb[$item.repo] = $rec
        Save-JsonMap $InstalledDbFile $InstalledDb
      } else {
        $failCount++
        $reason = if ($out -match 'Failure\s*\[([^\]]+)\]') { $matches[1] } elseif ($out) { ($out -split "`r?`n" | Where-Object { $_.Trim() } | Select-Object -Last 1).Trim() } else { "exit $($ir.exitCode)" }
        if ($reason -match 'INSTALL_FAILED_UPDATE_INCOMPATIBLE') { $reason = "$reason (signature mismatch - uninstall existing app first)" }
        $itemErr = "Install failed on $($dev.model): $reason"
        if (-not $firstErr) { $firstErr = "$($item.repo): $itemErr" }
        if ($OnProgress) { & $OnProgress $itemErr $step $totalSteps }
      }
    }
    if ($itemErr) {
      $item.status = "FAILED"
      $item.detail = $itemErr
    }
  }
  return @{ ok = $okCount; failed = $failCount; firstError = $firstErr }
}

#endregion

#region Headless CLI mode (for scripts / automation)

$SyncCfg = Load-JsonMap $SyncCfgFile
if (-not $SyncRepo -and $SyncCfg.ContainsKey("repo")) { $SyncRepo = $SyncCfg["repo"] }
if ($SyncCfg.ContainsKey("path") -and $SyncPath -eq "repos.conf") { $SyncPath = $SyncCfg["path"] }

if ($Headless -or $AutoInstall) {
  $tok = Read-SavedToken
  if ([string]::IsNullOrWhiteSpace($tok)) {
    Write-Host "[!] Set GITHUB_TOKEN or save token in $TokenFile" -ForegroundColor Red
    exit 1
  }
  $adbExe = Find-Adb
  $devs = Get-ConnectedAdbDevices -Adb $adbExe
  if ($Device) {
    $devs = @($devs | Where-Object { $_.serial -eq $Device })
  }
  $loaded = Load-RepoList -Token $tok -ActiveSyncRepo $SyncRepo -ActiveSyncPath $SyncPath
  $instDb = Load-JsonMap $InstalledDbFile
  $artCache = Load-JsonMap $ArtifactCacheFile
  $builds = Sync-BuildsData -Token $tok -Repos $loaded.repos -Adb $adbExe -TargetDevices $devs -InstalledDb $instDb -ArtifactCache $artCache -OnProgress {
    param($msg, $cur, $tot)
    Write-Host $msg -ForegroundColor DarkGray
  }
  foreach ($b in $builds) {
    Write-Host ("[{0,-8}] {1} {2} - {3}" -f $b.status, $b.repo, $b.run, $b.detail)
  }
  if ($AutoInstall -and $adbExe -and $devs.Count -gt 0) {
    $res = Install-BuildsToDevices -Adb $adbExe -BuildItems $builds -SelectedDevices $devs -InstalledDb $instDb -OnProgress {
      param($msg, $cur, $tot)
      Write-Host $msg -ForegroundColor Cyan
    }
    Write-Host "Installed: $($res.ok) | Failed: $($res.failed)" -ForegroundColor Green
  }
  exit 0
}

#endregion

#region Native Windows Forms GUI

[System.Windows.Forms.Application]::EnableVisualStyles()

$script:AdbPath = Find-Adb
$script:Token = Read-SavedToken
$script:SyncRepo = $SyncRepo
$script:SyncPath = if ($SyncPath) { $SyncPath } else { "repos.conf" }
$script:Devices = New-Object System.Collections.Generic.List[hashtable]
$script:InstalledDb = Load-JsonMap $InstalledDbFile
$script:ArtifactCache = Load-JsonMap $ArtifactCacheFile
$script:HiddenDevices = Load-JsonMap $HiddenDevicesFile
$script:Builds = New-Object System.Collections.Generic.List[hashtable]
$script:Repos = @()

$BgDark = [System.Drawing.Color]::FromArgb(18, 22, 29)
$CardDark = [System.Drawing.Color]::FromArgb(27, 33, 43)
$Accent = [System.Drawing.Color]::FromArgb(90, 169, 255)
$SuccessCol = [System.Drawing.Color]::FromArgb(72, 201, 134)
$WarnCol = [System.Drawing.Color]::FromArgb(245, 184, 72)
$ErrCol = [System.Drawing.Color]::FromArgb(242, 108, 108)
$TextMain = [System.Drawing.Color]::FromArgb(236, 240, 246)
$TextSub = [System.Drawing.Color]::FromArgb(156, 167, 184)

$Form = New-Object System.Windows.Forms.Form
$Form.Text = "Windows APK Manager - Archive Watcher"
$Form.Size = New-Object System.Drawing.Size(920, 680)
$Form.MinimumSize = New-Object System.Drawing.Size(760, 560)
$Form.StartPosition = "CenterScreen"
$Form.BackColor = $BgDark
$Form.ForeColor = $TextMain
$Form.Font = New-Object System.Drawing.Font("Segoe UI", 9.5)

function New-DarkButton([string]$Text, [int]$Width = 120, [System.Drawing.Color]$Bg = $CardDark) {
  $btn = New-Object System.Windows.Forms.Button
  $btn.Text = $Text
  $btn.Width = $Width
  $btn.Height = 34
  $btn.FlatStyle = "Flat"
  $btn.FlatAppearance.BorderColor = [System.Drawing.Color]::FromArgb(58, 69, 86)
  $btn.BackColor = $Bg
  $btn.ForeColor = $TextMain
  $btn.Cursor = "Hand"
  return $btn
}

# Header Panel
$HeaderPanel = New-Object System.Windows.Forms.Panel
$HeaderPanel.Dock = "Top"
$HeaderPanel.Height = 68
$HeaderPanel.Padding = New-Object System.Windows.Forms.Padding(16, 10, 16, 8)
$HeaderPanel.BackColor = $CardDark

$TitleLabel = New-Object System.Windows.Forms.Label
$TitleLabel.Text = "Windows APK Manager"
$TitleLabel.Font = New-Object System.Drawing.Font("Segoe UI Semibold", 15)
$TitleLabel.ForeColor = $TextMain
$TitleLabel.AutoSize = $true
$TitleLabel.Location = New-Object System.Drawing.Point(16, 10)

$SubtitleLabel = New-Object System.Windows.Forms.Label
$SubtitleLabel.Text = "Shared Archive Watcher | Exact SHA-256 ADB Push"
$SubtitleLabel.ForeColor = $TextSub
$SubtitleLabel.AutoSize = $true
$SubtitleLabel.Location = New-Object System.Drawing.Point(18, 39)

$BtnSettings = New-DarkButton "Settings" 95
$BtnPush = New-DarkButton "Push Repos" 105
$BtnPull = New-DarkButton "Pull Repos" 105
$BtnSync = New-DarkButton "Sync Builds" 115 ([System.Drawing.Color]::FromArgb(36, 98, 178))

$HeaderButtons = New-Object System.Windows.Forms.FlowLayoutPanel
$HeaderButtons.Dock = "Right"
$HeaderButtons.FlowDirection = "RightToLeft"
$HeaderButtons.WrapContents = $false
$HeaderButtons.AutoSize = $true
$HeaderButtons.Padding = New-Object System.Windows.Forms.Padding(0, 8, 0, 0)
$HeaderButtons.Controls.AddRange(@($BtnSettings, $BtnPush, $BtnPull, $BtnSync))

$HeaderPanel.Controls.Add($TitleLabel)
$HeaderPanel.Controls.Add($SubtitleLabel)
$HeaderPanel.Controls.Add($HeaderButtons)

# Target Devices Checklist + Pairing Panel
$DevGroup = New-Object System.Windows.Forms.Panel
$DevGroup.Dock = "Top"
$DevGroup.Height = 186
$DevGroup.Padding = New-Object System.Windows.Forms.Padding(16, 10, 16, 6)
$DevGroup.BackColor = $BgDark

$DevTitle = New-Object System.Windows.Forms.Label
$DevTitle.Text = "TARGET DEVICES (CHECK TO INSTALL)"
$DevTitle.Font = New-Object System.Drawing.Font("Segoe UI Semibold", 8.5)
$DevTitle.ForeColor = $Accent
$DevTitle.AutoSize = $true
$DevTitle.Location = New-Object System.Drawing.Point(16, 8)

$DevList = New-Object System.Windows.Forms.CheckedListBox
$DevList.Location = New-Object System.Drawing.Point(16, 28)
$DevList.Size = New-Object System.Drawing.Size(700, 146)
$DevList.Anchor = "Top,Left,Right"
$DevList.CheckOnClick = $true
$DevList.BackColor = $CardDark
$DevList.ForeColor = $TextMain
$DevList.BorderStyle = "FixedSingle"

$DevEmptyLabel = New-Object System.Windows.Forms.Label
$DevEmptyLabel.Text = "No ADB devices connected - plug in USB or click Pair Device."
$DevEmptyLabel.ForeColor = $TextSub
$DevEmptyLabel.AutoSize = $true
$DevEmptyLabel.Location = New-Object System.Drawing.Point(26, 68)
$DevEmptyLabel.BackColor = $CardDark

$BtnPairDevice = New-DarkButton "Pair Device..." 148 ([System.Drawing.Color]::FromArgb(36, 98, 178))
$BtnPairDevice.Location = New-Object System.Drawing.Point(736, 28)
$BtnPairDevice.Anchor = "Top,Right"

$BtnRefreshDevs = New-DarkButton "Refresh Devices" 148
$BtnRefreshDevs.Location = New-Object System.Drawing.Point(736, 66)
$BtnRefreshDevs.Height = 32
$BtnRefreshDevs.Anchor = "Top,Right"

$BtnCheckAllDevs = New-DarkButton "Select All / None" 148
$BtnCheckAllDevs.Location = New-Object System.Drawing.Point(736, 102)
$BtnCheckAllDevs.Height = 32
$BtnCheckAllDevs.Anchor = "Top,Right"

$BtnRemoveDev = New-DarkButton "Delete Device" 148 ([System.Drawing.Color]::FromArgb(132, 46, 52))
$BtnRemoveDev.Location = New-Object System.Drawing.Point(736, 138)
$BtnRemoveDev.Height = 32
$BtnRemoveDev.Anchor = "Top,Right"

$DevGroup.Controls.AddRange(@($DevTitle, $DevList, $DevEmptyLabel, $BtnPairDevice, $BtnRefreshDevs, $BtnCheckAllDevs, $BtnRemoveDev))

# Bottom Install All Bar (replaces the old list of artifacts at the bottom)
$BottomBar = New-Object System.Windows.Forms.Panel
$BottomBar.Dock = "Bottom"
$BottomBar.Height = 68
$BottomBar.Padding = New-Object System.Windows.Forms.Padding(16, 10, 16, 10)
$BottomBar.BackColor = $CardDark

$Progress = New-Object System.Windows.Forms.ProgressBar
$Progress.Location = New-Object System.Drawing.Point(16, 12)
$Progress.Size = New-Object System.Drawing.Size(600, 12)
$Progress.Anchor = "Top,Left,Right"

$StatusLabel = New-Object System.Windows.Forms.Label
$StatusLabel.Text = "Ready."
$StatusLabel.ForeColor = $TextSub
$StatusLabel.AutoSize = $false
$StatusLabel.Size = New-Object System.Drawing.Size(600, 22)
$StatusLabel.Location = New-Object System.Drawing.Point(16, 32)
$StatusLabel.Anchor = "Top,Left,Right"

$BtnInstallAll = New-DarkButton "Install All" 240 ([System.Drawing.Color]::FromArgb(38, 138, 86))
$BtnInstallAll.Height = 42
$BtnInstallAll.Font = New-Object System.Drawing.Font("Segoe UI Semibold", 10)
$BtnInstallAll.Location = New-Object System.Drawing.Point(644, 13)
$BtnInstallAll.Anchor = "Top,Right"
$BtnInstallAll.Enabled = $false

$BottomBar.Controls.AddRange(@($Progress, $StatusLabel, $BtnInstallAll))

# Main Builds Table
$BuildPanel = New-Object System.Windows.Forms.Panel
$BuildPanel.Dock = "Fill"
$BuildPanel.Padding = New-Object System.Windows.Forms.Padding(16, 4, 16, 12)
$BuildPanel.BackColor = $BgDark

$BuildTitle = New-Object System.Windows.Forms.Label
$BuildTitle.Text = "LIVE REPOS & INSTALL STATUS"
$BuildTitle.Font = New-Object System.Drawing.Font("Segoe UI Semibold", 8.5)
$BuildTitle.ForeColor = $Accent
$BuildTitle.Dock = "Top"
$BuildTitle.Height = 20

$BuildView = New-Object System.Windows.Forms.ListView
$BuildView.Dock = "Fill"
$BuildView.View = "Details"
$BuildView.FullRowSelect = $true
$BuildView.GridLines = $true
$BuildView.BackColor = $CardDark
$BuildView.ForeColor = $TextMain
$BuildView.BorderStyle = "FixedSingle"
[void]$BuildView.Columns.Add("Repository", 260)
[void]$BuildView.Columns.Add("Run", 75)
[void]$BuildView.Columns.Add("Status", 95)
[void]$BuildView.Columns.Add("Device Check (SHA-256)", 430)

$BuildPanel.Controls.Add($BuildView)
$BuildPanel.Controls.Add($BuildTitle)

$Form.Controls.Add($BuildPanel)
$Form.Controls.Add($DevGroup)
$Form.Controls.Add($BottomBar)
$Form.Controls.Add($HeaderPanel)

function Set-Status([string]$Text, [int]$Val = -1, [int]$Max = -1) {
  $StatusLabel.Text = $Text
  if ($Max -gt 0 -and $Val -ge 0) {
    $Progress.Maximum = $Max
    $Progress.Value = [Math]::Min($Val, $Max)
  } elseif ($Val -eq 0) {
    $Progress.Value = 0
  }
  [System.Windows.Forms.Application]::DoEvents()
}

function Get-CheckedDevices {
  $picked = New-Object System.Collections.Generic.List[hashtable]
  for ($i = 0; $i -lt $DevList.Items.Count; $i++) {
    if ($DevList.GetItemChecked($i) -and $i -lt $script:Devices.Count) {
      $picked.Add($script:Devices[$i])
    }
  }
  return $picked
}

function Update-InstallAllButton {
  $outdatedCount = @($script:Builds | Where-Object { $_.status -eq "NEW" -or $_.status -eq "DIFF" }).Count
  $checkedCount = (Get-CheckedDevices).Count
  if ($outdatedCount -gt 0 -and $checkedCount -gt 0) {
    $BtnInstallAll.Enabled = $true
    $BtnInstallAll.Text = "Install All ($outdatedCount) -> $checkedCount device(s)"
  } elseif ($outdatedCount -gt 0) {
    $BtnInstallAll.Enabled = $false
    $BtnInstallAll.Text = "Select device(s) to install ($outdatedCount)"
  } else {
    $BtnInstallAll.Enabled = $false
    $BtnInstallAll.Text = "Install All (0)"
  }
}

function Render-Builds {
  $BuildView.BeginUpdate()
  $BuildView.Items.Clear()
  foreach ($b in $script:Builds) {
    $lvi = New-Object System.Windows.Forms.ListViewItem($b.repo)
    [void]$lvi.SubItems.Add($b.run)
    [void]$lvi.SubItems.Add($b.status)
    [void]$lvi.SubItems.Add($b.detail)
    switch ($b.status) {
      "SAME"     { $lvi.ForeColor = $SuccessCol }
      "NEW"      { $lvi.ForeColor = $WarnCol }
      "DIFF"     { $lvi.ForeColor = $WarnCol }
      "BUILDING" { $lvi.ForeColor = $Accent }
      "FAILED"   { $lvi.ForeColor = $ErrCol }
      default    { $lvi.ForeColor = $TextSub }
    }
    [void]$BuildView.Items.Add($lvi)
  }
  $BuildView.EndUpdate()
  Update-InstallAllButton
}

function Refresh-DeviceList {
  $prevChecked = @{}
  foreach ($d in (Get-CheckedDevices)) { $prevChecked[$d.serial] = $true }
  $firstLoad = ($DevList.Items.Count -eq 0)

  $script:AdbPath = Find-Adb
  $script:Devices = Get-ConnectedAdbDevices -Adb $script:AdbPath
  $DevList.Items.Clear()
  if (-not $script:AdbPath) {
    $DevEmptyLabel.Text = "adb.exe not found - install Android SDK Platform Tools."
    $DevEmptyLabel.Visible = $true
  } elseif ($script:Devices.Count -eq 0) {
    $DevEmptyLabel.Text = "No ADB devices connected - plug in USB or click Pair Device."
    $DevEmptyLabel.Visible = $true
  } else {
    $DevEmptyLabel.Visible = $false
    for ($i = 0; $i -lt $script:Devices.Count; $i++) {
      $d = $script:Devices[$i]
      $isChecked = if ($firstLoad) { $true } else { $prevChecked.ContainsKey($d.serial) }
      if ($Device -and $d.serial -eq $Device) { $isChecked = $true }
      [void]$DevList.Items.Add($d.label, $isChecked)
    }
  }
  Update-InstallAllButton
}

function Show-PairDeviceDialog {
  if (-not $script:AdbPath) {
    [System.Windows.Forms.MessageBox]::Show(
      "adb.exe was not found. Install Android SDK Platform Tools (or add adb.exe to PATH) and click Refresh Devices.",
      "ADB Not Found",
      "OK",
      "Warning"
    ) | Out-Null
    return
  }

  $dlg = New-Object System.Windows.Forms.Form
  $dlg.Text = "Device Pairing (Wireless ADB)"
  $dlg.Size = New-Object System.Drawing.Size(440, 340)
  $dlg.StartPosition = "CenterParent"
  $dlg.FormBorderStyle = "FixedDialog"
  $dlg.MaximizeBox = $false
  $dlg.MinimizeBox = $false
  $dlg.BackColor = $BgDark
  $dlg.ForeColor = $TextMain

  $hint = New-Object System.Windows.Forms.Label
  $hint.Text = "On your phone: Settings -> Developer options -> Wireless debugging -> Pair device with pairing code."
  $hint.ForeColor = $TextSub
  $hint.Location = New-Object System.Drawing.Point(16, 12)
  $hint.Size = New-Object System.Drawing.Size(392, 34)

  $lblPairAddr = New-Object System.Windows.Forms.Label
  $lblPairAddr.Text = "Pairing Address (IP:Port)"
  $lblPairAddr.Location = New-Object System.Drawing.Point(16, 54)
  $lblPairAddr.AutoSize = $true
  $txtPairAddr = New-Object System.Windows.Forms.TextBox
  $txtPairAddr.Location = New-Object System.Drawing.Point(16, 74)
  $txtPairAddr.Size = New-Object System.Drawing.Size(294, 24)
  $txtPairAddr.BackColor = $CardDark; $txtPairAddr.ForeColor = $TextMain

  $lblCode = New-Object System.Windows.Forms.Label
  $lblCode.Text = "Code"
  $lblCode.Location = New-Object System.Drawing.Point(322, 54)
  $lblCode.AutoSize = $true
  $txtCode = New-Object System.Windows.Forms.TextBox
  $txtCode.Location = New-Object System.Drawing.Point(322, 74)
  $txtCode.Size = New-Object System.Drawing.Size(86, 24)
  $txtCode.BackColor = $CardDark; $txtCode.ForeColor = $TextMain

  $lblConnAddr = New-Object System.Windows.Forms.Label
  $lblConnAddr.Text = "Connect Address (IP:Port or port only, from Wireless debugging screen)"
  $lblConnAddr.Location = New-Object System.Drawing.Point(16, 112)
  $lblConnAddr.AutoSize = $true
  $txtConnAddr = New-Object System.Windows.Forms.TextBox
  $txtConnAddr.Location = New-Object System.Drawing.Point(16, 132)
  $txtConnAddr.Size = New-Object System.Drawing.Size(392, 24)
  $txtConnAddr.BackColor = $CardDark; $txtConnAddr.ForeColor = $TextMain

  $txtOut = New-Object System.Windows.Forms.TextBox
  $txtOut.Location = New-Object System.Drawing.Point(16, 168)
  $txtOut.Size = New-Object System.Drawing.Size(392, 78)
  $txtOut.Multiline = $true
  $txtOut.ReadOnly = $true
  $txtOut.ScrollBars = "Vertical"
  $txtOut.BackColor = $CardDark
  $txtOut.ForeColor = $TextSub

  $btnDoPair = New-DarkButton "Pair & Connect" 140 ([System.Drawing.Color]::FromArgb(36, 98, 178))
  $btnDoPair.Location = New-Object System.Drawing.Point(16, 258)

  $btnDoConn = New-DarkButton "Connect Only" 120
  $btnDoConn.Location = New-Object System.Drawing.Point(166, 258)

  $btnClose = New-DarkButton "Close" 96
  $btnClose.Location = New-Object System.Drawing.Point(312, 258)
  $btnClose.Add_Click({ $dlg.Close() })

  $btnDoPair.Add_Click({
    $pairAddr = $txtPairAddr.Text.Trim()
    $cd = $txtCode.Text.Trim()
    $connAddr = $txtConnAddr.Text.Trim()
    if ($pairAddr -notmatch '^([A-Za-z0-9._-]+|\[[0-9a-fA-F:]+\]):(\d{1,5})$') {
      $txtOut.Text = "Enter a valid pairing address (IP:Port)."
      return
    }
    $pairHost = $matches[1]
    if ($cd -notmatch '^\d{4,10}$') {
      $txtOut.Text = "Enter a valid pairing code."
      return
    }
    $txtOut.Text = "Pairing with ${pairAddr}..."
    [System.Windows.Forms.Application]::DoEvents()
    $pairRes = ((Invoke-Native $script:AdbPath @("pair", $pairAddr, $cd)).lines -join "`r`n")
    $txtOut.Text = $pairRes
    if ($connAddr -match '^\d{1,5}$') { $connAddr = "${pairHost}:${connAddr}" }
    if ($connAddr -match '^([A-Za-z0-9._-]+|\[[0-9a-fA-F:]+\]):(\d{1,5})$') {
      $connRes = ((Invoke-Native $script:AdbPath @("connect", $connAddr)).lines -join "`r`n")
      $txtOut.Text = "$pairRes`r`n$connRes"
    }
    Refresh-DeviceList
  })

  $btnDoConn.Add_Click({
    $pairAddr = $txtPairAddr.Text.Trim()
    $connAddr = $txtConnAddr.Text.Trim()
    if (-not $connAddr) { $connAddr = $pairAddr }
    if ($connAddr -match '^\d{1,5}$' -and $pairAddr -match '^([A-Za-z0-9._-]+|\[[0-9a-fA-F:]+\]):\d{1,5}$') {
      $connAddr = "$($matches[1]):${connAddr}"
    }
    if ($connAddr -notmatch '^([A-Za-z0-9._-]+|\[[0-9a-fA-F:]+\]):(\d{1,5})$') {
      $txtOut.Text = "Enter a valid ADB address (IP:Port)."
      return
    }
    $txtOut.Text = "Connecting to ${connAddr}..."
    [System.Windows.Forms.Application]::DoEvents()
    $connRes = ((Invoke-Native $script:AdbPath @("connect", $connAddr)).lines -join "`r`n")
    $txtOut.Text = $connRes
    Refresh-DeviceList
  })

  $dlg.Controls.AddRange(@($hint, $lblPairAddr, $txtPairAddr, $lblCode, $txtCode, $lblConnAddr, $txtConnAddr, $txtOut, $btnDoPair, $btnDoConn, $btnClose))
  [void]$dlg.ShowDialog($Form)
}

function Show-SettingsDialog {
  $dlg = New-Object System.Windows.Forms.Form
  $dlg.Text = "Settings - GitHub & Shared Repo"
  $dlg.Size = New-Object System.Drawing.Size(440, 290)
  $dlg.StartPosition = "CenterParent"
  $dlg.FormBorderStyle = "FixedDialog"
  $dlg.MaximizeBox = $false
  $dlg.MinimizeBox = $false
  $dlg.BackColor = $BgDark
  $dlg.ForeColor = $TextMain

  $lblTok = New-Object System.Windows.Forms.Label
  $lblTok.Text = "GitHub Personal Access Token (repo scope)"
  $lblTok.Location = New-Object System.Drawing.Point(16, 16)
  $lblTok.AutoSize = $true
  $txtTok = New-Object System.Windows.Forms.TextBox
  $txtTok.Location = New-Object System.Drawing.Point(16, 36)
  $txtTok.Size = New-Object System.Drawing.Size(392, 24)
  $txtTok.UseSystemPasswordChar = $true
  $txtTok.Text = $script:Token
  $txtTok.BackColor = $CardDark; $txtTok.ForeColor = $TextMain

  $lblRepo = New-Object System.Windows.Forms.Label
  $lblRepo.Text = "Shared Sync Repository (owner/repo)"
  $lblRepo.Location = New-Object System.Drawing.Point(16, 74)
  $lblRepo.AutoSize = $true
  $txtRepo = New-Object System.Windows.Forms.TextBox
  $txtRepo.Location = New-Object System.Drawing.Point(16, 94)
  $txtRepo.Size = New-Object System.Drawing.Size(392, 24)
  $txtRepo.Text = $script:SyncRepo
  $txtRepo.BackColor = $CardDark; $txtRepo.ForeColor = $TextMain

  $lblPath = New-Object System.Windows.Forms.Label
  $lblPath.Text = "Shared Config Path (default: repos.conf)"
  $lblPath.Location = New-Object System.Drawing.Point(16, 132)
  $lblPath.AutoSize = $true
  $txtPath = New-Object System.Windows.Forms.TextBox
  $txtPath.Location = New-Object System.Drawing.Point(16, 152)
  $txtPath.Size = New-Object System.Drawing.Size(392, 24)
  $txtPath.Text = $script:SyncPath
  $txtPath.BackColor = $CardDark; $txtPath.ForeColor = $TextMain

  $lblErr = New-Object System.Windows.Forms.Label
  $lblErr.Text = ""
  $lblErr.ForeColor = [System.Drawing.Color]::FromArgb(245, 108, 108)
  $lblErr.Location = New-Object System.Drawing.Point(16, 184)
  $lblErr.Size = New-Object System.Drawing.Size(392, 22)

  $btnSave = New-DarkButton "Save" 100 ([System.Drawing.Color]::FromArgb(36, 98, 178))
  $btnSave.Location = New-Object System.Drawing.Point(200, 212)
  $btnSave.Add_Click({
    $lblErr.Text = ""
    try {
      $rawRepo = $txtRepo.Text.Trim()
      $cleanRepo = ""
      if ($rawRepo) {
        $cleanRepo = Extract-RepoSlug $rawRepo
        if (-not $cleanRepo) {
          $lblErr.Text = "Enter a valid Shared Sync Repository (owner/repo)."
          return
        }
      }
      $cleanPath = $txtPath.Text.Trim().Replace('\', '/').TrimStart('/')
      if (-not $cleanPath) { $cleanPath = "repos.conf" }
      $cleanTok = Normalize-Token $txtTok.Text
      $loginNote = ""
      if ($cleanTok -and $cleanTok -ne $script:Token) {
        $lblErr.ForeColor = $TextSub
        $lblErr.Text = "Verifying token with GitHub..."
        [System.Windows.Forms.Application]::DoEvents()
        $userObj = Invoke-GitHubApi -PathOrUrl "/user" -Token $cleanTok
        if ($userObj -and $userObj.login) { $loginNote = " Signed in as @$($userObj.login)." }
        $lblErr.ForeColor = [System.Drawing.Color]::FromArgb(245, 108, 108)
        $lblErr.Text = ""
      }
      $script:Token = Save-TokenValue $cleanTok
      $script:SyncRepo = $cleanRepo
      $script:SyncPath = $cleanPath
      Save-JsonMap $SyncCfgFile @{ repo = $script:SyncRepo; path = $script:SyncPath }
      Set-Status "Settings saved.$loginNote"
      $dlg.DialogResult = [System.Windows.Forms.DialogResult]::OK
      $dlg.Close()
    } catch {
      $lblErr.ForeColor = [System.Drawing.Color]::FromArgb(245, 108, 108)
      $lblErr.Text = "Save failed: $($_.Exception.Message)"
    }
  })

  $btnCancel = New-DarkButton "Cancel" 100
  $btnCancel.Location = New-Object System.Drawing.Point(308, 212)
  $btnCancel.Add_Click({ $dlg.Close() })

  $dlg.AcceptButton = $btnSave
  $dlg.CancelButton = $btnCancel
  $dlg.Controls.AddRange(@($lblTok, $txtTok, $lblRepo, $txtRepo, $lblPath, $txtPath, $lblErr, $btnSave, $btnCancel))
  [void]$dlg.ShowDialog($Form)
}

function Run-Sync {
  if ([string]::IsNullOrWhiteSpace($script:Token)) {
    Show-SettingsDialog
    if ([string]::IsNullOrWhiteSpace($script:Token)) { return }
  }
  $BtnSync.Enabled = $false
  $BtnInstallAll.Enabled = $false
  try {
    Refresh-DeviceList
    $checked = Get-CheckedDevices
    $loaded = Load-RepoList -Token $script:Token -ActiveSyncRepo $script:SyncRepo -ActiveSyncPath $script:SyncPath
    $script:Repos = $loaded.repos
    Set-Status "Loaded $($script:Repos.Count) repos from $($loaded.source)..." 0 1
    $script:Builds = Sync-BuildsData -Token $script:Token -Repos $script:Repos -Adb $script:AdbPath -TargetDevices $checked -InstalledDb $script:InstalledDb -ArtifactCache $script:ArtifactCache -OnProgress {
      param($msg, $cur, $tot)
      Set-Status $msg $cur ([Math]::Max($tot, 1))
    }
    Render-Builds
    $outN = @($script:Builds | Where-Object { $_.status -eq "NEW" -or $_.status -eq "DIFF" }).Count
    $sameN = @($script:Builds | Where-Object { $_.status -eq "SAME" }).Count
    Set-Status "Synced $($script:Repos.Count) repos | $sameN up to date | $outN ready to install" $Progress.Maximum $Progress.Maximum
  } finally {
    $BtnSync.Enabled = $true
    Update-InstallAllButton
  }
}

$DevList.Add_ItemCheck({
  $Form.BeginInvoke([Action]{
    Update-InstallAllButton
  }) | Out-Null
})

$BtnRefreshDevs.Add_Click({
  Refresh-DeviceList
  Set-Status "Found $($script:Devices.Count) connected ADB device(s)."
})

$BtnCheckAllDevs.Add_Click({
  if ($DevList.Items.Count -eq 0) { return }
  $anyUnchecked = $false
  for ($i = 0; $i -lt $DevList.Items.Count; $i++) {
    if (-not $DevList.GetItemChecked($i)) { $anyUnchecked = $true; break }
  }
  for ($i = 0; $i -lt $DevList.Items.Count; $i++) {
    $DevList.SetItemChecked($i, $anyUnchecked)
  }
  Update-InstallAllButton
})

$BtnRemoveDev.Add_Click({
  $targets = @()
  if ($DevList.SelectedIndex -ge 0 -and $DevList.SelectedIndex -lt $script:Devices.Count) {
    $targets = @($script:Devices[$DevList.SelectedIndex])
  } else {
    $targets = @(Get-CheckedDevices)
  }
  if ($targets.Count -eq 0) {
    if ($script:HiddenDevices.Count -gt 0) {
      $script:HiddenDevices = @{}
      Save-JsonMap $HiddenDevicesFile $script:HiddenDevices
      Refresh-DeviceList
      Set-Status "Restored hidden devices. Found $($script:Devices.Count) connected ADB device(s)."
    } else {
      Set-Status "Select or check a device to delete/hide."
    }
    return
  }
  foreach ($d in $targets) {
    if ($script:AdbPath -and ($d.serial -match ':\d+$' -or $d.serial -match '_adb-tls-connect\._tcp')) {
      [void](Invoke-Native $script:AdbPath @("disconnect", $d.serial))
    }
    $script:HiddenDevices[$d.serial] = $true
  }
  Save-JsonMap $HiddenDevicesFile $script:HiddenDevices
  Refresh-DeviceList
  Set-Status "Removed $($targets.Count) device(s). Click Delete Device with none selected to restore hidden devices."
})

$BtnPairDevice.Add_Click({ Show-PairDeviceDialog })
$BtnSettings.Add_Click({ Show-SettingsDialog })
$BtnSync.Add_Click({ Run-Sync })

$BtnPull.Add_Click({
  if (-not $script:Token -or -not $script:SyncRepo) {
    Set-Status "Set your GitHub token and shared repo (owner/repo) in Settings first."
    Show-SettingsDialog
  }
  if (-not $script:Token -or -not $script:SyncRepo) { return }
  $BtnPull.Enabled = $false
  $BtnPush.Enabled = $false
  try {
    Set-Status "Pulling $($script:SyncPath) from $($script:SyncRepo)..."
    $pulled = Pull-SharedRepos -Token $script:Token -RepoSlug $script:SyncRepo -Path $script:SyncPath
    $script:Repos = $pulled
    $existing = @{}
    foreach ($b in $script:Builds) { $existing[$b.repo.ToLowerInvariant()] = $b }
    $merged = New-Object System.Collections.Generic.List[hashtable]
    foreach ($r in $pulled) {
      $k = $r.ToLowerInvariant()
      if ($existing.ContainsKey($k)) { $merged.Add($existing[$k]) }
      else { $merged.Add(@{ repo = $r; run = ""; status = "IDLE"; detail = "Pulled from shared config - click Sync Builds"; pkg = ""; sha = ""; artId = ""; apkPath = ""; targets = @() }) }
    }
    $script:Builds = $merged
    Render-Builds
    Set-Status "Pulled $($pulled.Count) repo(s) from $($script:SyncRepo)/$($script:SyncPath)"
  } catch {
    Set-Status "Pull failed: $($_.Exception.Message)"
  } finally {
    $BtnPull.Enabled = $true
    $BtnPush.Enabled = $true
  }
})

$BtnPush.Add_Click({
  if (-not $script:Token -or -not $script:SyncRepo) {
    Set-Status "Set your GitHub token and shared repo (owner/repo) in Settings first."
    Show-SettingsDialog
  }
  if (-not $script:Token -or -not $script:SyncRepo) { return }
  $BtnPull.Enabled = $false
  $BtnPush.Enabled = $false
  try {
    if ($script:Repos.Count -eq 0) {
      $loaded = Load-RepoList -Token $script:Token -ActiveSyncRepo $script:SyncRepo -ActiveSyncPath $script:SyncPath
      $script:Repos = $loaded.repos
    }
    Set-Status "Pushing $($script:Repos.Count) repo(s) to $($script:SyncRepo)/$($script:SyncPath)..."
    Push-SharedRepos -Token $script:Token -RepoSlug $script:SyncRepo -Path $script:SyncPath -Repos $script:Repos
    Set-Status "Pushed $($script:Repos.Count) repo(s) to $($script:SyncRepo)/$($script:SyncPath)"
  } catch {
    Set-Status "Push failed: $($_.Exception.Message)"
  } finally {
    $BtnPull.Enabled = $true
    $BtnPush.Enabled = $true
  }
})

$BtnInstallAll.Add_Click({
  $checked = Get-CheckedDevices
  if (-not $script:AdbPath -or $checked.Count -eq 0) {
    Set-Status "Connect and check at least one ADB device first."
    return
  }
  $BtnInstallAll.Enabled = $false
  $BtnSync.Enabled = $false
  try {
    $res = Install-BuildsToDevices -Adb $script:AdbPath -BuildItems $script:Builds -SelectedDevices $checked -InstalledDb $script:InstalledDb -OnProgress {
      param($msg, $cur, $tot)
      Set-Status $msg $cur ([Math]::Max($tot, 1))
    }
    foreach ($b in $script:Builds) {
      if ($b.status -ne "FAILED" -and ($b.status -eq "NEW" -or $b.status -eq "DIFF") -and $b.apkPath) {
        $cmp = Compare-BuildWithDevices -Repo $b.repo -Pkg $b.pkg -ApkSha $b.sha -Adb $script:AdbPath -TargetDevices $checked -InstalledDb $script:InstalledDb
        $b.status = $cmp.status
        $b.detail = $cmp.detail
      }
    }
    Render-Builds
    $summary = "Install All complete | $($res.ok) succeeded, $($res.failed) failed across $($checked.Count) device(s)."
    if ($res.firstError) { $summary = "$summary $($res.firstError)" }
    Set-Status $summary $Progress.Maximum $Progress.Maximum
  } finally {
    $BtnSync.Enabled = $true
    Update-InstallAllButton
  }
})

$Form.Add_Shown({
  Refresh-DeviceList
  if ($script:Token) {
    Set-Status "Auto-syncing GitHub Actions builds..."
    [System.Windows.Forms.Application]::DoEvents()
    try {
      Run-Sync
    } catch {
      Set-Status "Sync failed: $($_.Exception.Message)"
    }
  } else {
    Set-Status "Click Settings to save your GitHub token, then Sync Builds."
  }
})

[void]$Form.ShowDialog()

#endregion
