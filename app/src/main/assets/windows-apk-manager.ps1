<#
  Windows APK Manager (Archive Watcher Companion)
  Shares the exact same repos.conf format as Archive Watcher (Android) and Termux.
  Downloads the latest passing GitHub Actions APK artifacts, compares exact SHA-256
  against APKs installed on your phone over ADB (USB or Wi-Fi), and pushes updates.
#>
param(
  [string]$SyncRepo = "",
  [string]$SyncPath = "repos.conf",
  [string]$Device = "",
  [switch]$AutoInstall
)

$ErrorActionPreference = "Stop"
try { [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12 } catch {}
Add-Type -AssemblyName System.IO.Compression.FileSystem

$ConfigDir = Join-Path $env:USERPROFILE ".config\gh-android-watcher"
$CacheDir = Join-Path $env:LOCALAPPDATA "ArchiveWatcher\cache"
$OutDir = Join-Path $env:USERPROFILE "Downloads\gh-builds"
$TokenFile = Join-Path $ConfigDir "token"
$ReposFile = Join-Path $ConfigDir "repos.conf"
$SyncCfgFile = Join-Path $ConfigDir "sync.json"
$InstalledDbFile = Join-Path $CacheDir "installed.json"
$ArtifactCacheFile = Join-Path $CacheDir "artifacts.json"

New-Item -ItemType Directory -Force -Path $ConfigDir, $CacheDir, $OutDir | Out-Null

function Write-Header([string]$Text) {
  Write-Host ""
  Write-Host "=================================================" -ForegroundColor Cyan
  Write-Host "  $Text" -ForegroundColor White
  Write-Host "=================================================" -ForegroundColor Cyan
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
  ($Map | ConvertTo-Json -Depth 6) | Set-Content -Path $Path -Encoding UTF8
}

function Normalize-Token([string]$Raw) {
  if ([string]::IsNullOrWhiteSpace($Raw)) { return "" }
  $t = $Raw.Trim()
  if ($t.StartsWith("Bearer ", [System.StringComparison]::OrdinalIgnoreCase)) {
    $t = $t.Substring(7).Trim()
  }
  return $t.Trim('"').Trim("'")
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

function Get-GitHubToken {
  $t = Normalize-Token $env:GITHUB_TOKEN
  if (-not [string]::IsNullOrWhiteSpace($t)) { return $t }
  if (Get-Command gh -ErrorAction SilentlyContinue) {
    try {
      $ghTok = Normalize-Token ((& gh auth token 2>$null) -join "")
      if (-not [string]::IsNullOrWhiteSpace($ghTok)) { return $ghTok }
    } catch {}
  }
  if (Test-Path $TokenFile) {
    $fTok = Normalize-Token (Get-Content -Raw -Path $TokenFile)
    if (-not [string]::IsNullOrWhiteSpace($fTok)) { return $fTok }
  }
  $entered = Read-Host "Enter GitHub Personal Access Token (repo scope)"
  $clean = Normalize-Token $entered
  if (-not [string]::IsNullOrWhiteSpace($clean)) {
    Set-Content -Path $TokenFile -Value $clean -Encoding ASCII -NoNewline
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
    Uri     = $url
    Method  = $Method
    Headers = $headers
  }
  if ($null -ne $Body) {
    $params["ContentType"] = "application/json"
    $params["Body"] = ($Body | ConvertTo-Json -Depth 5)
  }
  return Invoke-RestMethod @params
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
  $encodedPath = ($Path.TrimStart('/') -split '/' | ForEach-Object { [Uri]::EscapeDataString($_) }) -join '/'
  $resp = Invoke-GitHubApi -PathOrUrl "/repos/$cleanRepo/contents/$encodedPath" -Token $Token
  $b64 = ($resp.content -replace '\s', '')
  $text = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($b64))
  $repos = Parse-ReposConf $text
  Set-Content -Path $ReposFile -Value (Format-ReposConf $repos) -Encoding UTF8 -NoNewline
  Save-JsonMap $SyncCfgFile @{ repo = $cleanRepo; path = $Path.TrimStart('/') }
  return ,$repos
}

function Push-SharedRepos([string]$Token, [string]$RepoSlug, [string]$Path, [string[]]$Repos) {
  $cleanRepo = Extract-RepoSlug $RepoSlug
  if ([string]::IsNullOrWhiteSpace($cleanRepo)) { throw "Invalid shared repo slug: $RepoSlug" }
  $encodedPath = ($Path.TrimStart('/') -split '/' | ForEach-Object { [Uri]::EscapeDataString($_) }) -join '/'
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
  Save-JsonMap $SyncCfgFile @{ repo = $cleanRepo; path = $Path.TrimStart('/') }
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

function Select-AdbDevice([string]$Adb, [string]$Preferred) {
  if (-not $Adb) { return $null }
  $lines = & $Adb devices 2>$null | Select-Object -Skip 1
  $devices = @()
  foreach ($l in $lines) {
    if ($l -match '^(\S+)\s+device$') {
      $devices += $matches[1]
    }
  }
  if ($devices.Count -eq 0) { return $null }
  if ($Preferred -and ($devices -contains $Preferred)) { return $Preferred }
  if ($devices.Count -eq 1) { return $devices[0] }
  Write-Host "`nConnected Android devices:" -ForegroundColor Cyan
  for ($i = 0; $i -lt $devices.Count; $i++) {
    Write-Host "  [$($i + 1)] $($devices[$i])"
  }
  $pick = Read-Host "Select device number (default 1)"
  $idx = 0
  if ([int]::TryParse($pick, [ref]$idx) -and $idx -ge 1 -and $idx -le $devices.Count) {
    return $devices[$idx - 1]
  }
  return $devices[0]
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
  $apks = Get-ChildItem -Path $Folder -Recurse -File -Filter "*.apk" | Sort-Object FullName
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
    $out = (& aapt2 dump badging $ApkPath 2>$null | Select-Object -First 5) -join "`n"
    if ($out -match "package: name='([^']+)'") { return $matches[1] }
  }
  if (Get-Command aapt -ErrorAction SilentlyContinue) {
    $out = (& aapt dump badging $ApkPath 2>$null | Select-Object -First 5) -join "`n"
    if ($out -match "package: name='([^']+)'") { return $matches[1] }
  }
  if (Get-Command apkanalyzer -ErrorAction SilentlyContinue) {
    $pkg = (& apkanalyzer manifest application-id $ApkPath 2>$null) -join ""
    if ($pkg.Trim()) { return $pkg.Trim() }
  }
  # Fallback binary AndroidManifest.xml string pool reader (zero external tools required)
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
  $paths = (& $Adb -s $Serial shell pm path $Pkg 2>$null) -split "`r?`n" | Where-Object { $_ -like "package:*" }
  $basePath = ($paths | Where-Object { $_ -match '/base\.apk$' } | Select-Object -First 1)
  if (-not $basePath) { $basePath = ($paths | Select-Object -First 1) }
  if (-not $basePath) { return "" }
  $remoteApk = $basePath.Substring(8).Trim()
  if (-not $remoteApk) { return "" }
  $out = (& $Adb -s $Serial shell sha256sum "$remoteApk" 2>$null) -join ""
  if ($out -match '^([0-9a-fA-F]{64})\b') {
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
        return @{ repos = $pulled; source = "GitHub:$ActiveSyncRepo/$ActiveSyncPath" }
      }
    } catch {
      Write-Host "  [WARN] Could not pull shared repos.conf: $($_.Exception.Message)" -ForegroundColor Yellow
    }
  }
  $discovered = @()
  try {
    $apiRepos = Invoke-GitHubApi -PathOrUrl "/user/repos?per_page=100&sort=pushed&direction=desc&affiliation=owner,collaborator,organization_member" -Token $Token
    foreach ($r in $apiRepos) {
      if ($r.full_name) { $discovered += $r.full_name }
    }
  } catch {
    Write-Host "  [ERR] Failed to list GitHub repos: $($_.Exception.Message)" -ForegroundColor Red
  }
  return @{ repos = $discovered; source = "GitHub API (latest 100 pushed)" }
}

Write-Header "WINDOWS APK MANAGER (Archive Watcher Companion)"

$Token = Get-GitHubToken
if ([string]::IsNullOrWhiteSpace($Token)) {
  Write-Host "[!] A GitHub token is required." -ForegroundColor Red
  exit 1
}

$SyncCfg = Load-JsonMap $SyncCfgFile
if (-not $SyncRepo -and $SyncCfg.ContainsKey("repo")) { $SyncRepo = $SyncCfg["repo"] }
if ($SyncCfg.ContainsKey("path") -and $SyncPath -eq "repos.conf") { $SyncPath = $SyncCfg["path"] }

$Adb = Find-Adb
$Serial = Select-AdbDevice -Adb $Adb -Preferred $Device
$DeviceAbi = ""
if ($Adb -and $Serial) {
  $DeviceAbi = ((& $Adb -s $Serial shell getprop ro.product.cpu.abi 2>$null) -join "").Trim()
  Write-Host "  Phone  : $Serial (ABI: $DeviceAbi)" -ForegroundColor Green
} elseif (-not $Adb) {
  Write-Host "  Phone  : adb.exe not found (install Android Platform Tools to push APKs)" -ForegroundColor Yellow
} else {
  Write-Host "  Phone  : No device connected (connect USB or use [c] Wi-Fi ADB)" -ForegroundColor Yellow
}

$InstalledDb = Load-JsonMap $InstalledDbFile
$ArtifactCache = Load-JsonMap $ArtifactCacheFile

$Loaded = Load-RepoList -Token $Token -ActiveSyncRepo $SyncRepo -ActiveSyncPath $SyncPath
$Repos = $Loaded.repos
Write-Host "  Source : $($Loaded.source) ($($Repos.Count) repos)" -ForegroundColor DarkGray
Write-Host "  Output : $OutDir" -ForegroundColor DarkGray
if ($SyncRepo) {
  Write-Host "  Shared : https://github.com/$SyncRepo/blob/HEAD/$SyncPath" -ForegroundColor DarkGray
}

$Outdated = New-Object System.Collections.Generic.List[hashtable]
$LinksList = New-Object System.Collections.Generic.List[hashtable]
$SameCount = 0
$FailCount = 0

for ($i = 0; $i -lt $Repos.Count; $i++) {
  $repo = $Repos[$i]
  Write-Host "`n[$($i + 1)/$($Repos.Count)] $repo" -ForegroundColor White
  Write-Host "  Repo   : https://github.com/$repo" -ForegroundColor DarkGray
  $runs = $null
  try {
    $runs = Invoke-GitHubApi -PathOrUrl "/repos/$repo/actions/runs?per_page=6" -Token $Token
  } catch {
    Write-Host "  Status : [ERR] Could not fetch workflow runs" -ForegroundColor Red
    $FailCount++
    continue
  }
  $latest = $runs.workflow_runs | Select-Object -First 1
  if ($null -eq $latest) {
    Write-Host "  Status : [--] No workflow runs" -ForegroundColor DarkGray
    continue
  }
  if ($latest.status -ne "completed") {
    Write-Host "  Status : [..] BUILDING #$($latest.run_number) ($($latest.head_branch))" -ForegroundColor Yellow
  } elseif ($latest.conclusion -ne "success") {
    Write-Host "  Status : [X] FAILED #$($latest.run_number) ($($latest.conclusion)) - $($latest.html_url)" -ForegroundColor Red
    $FailCount++
  } else {
    Write-Host "  Status : [OK] PASSED #$($latest.run_number) ($($latest.head_branch))" -ForegroundColor Green
  }

  $passing = @($runs.workflow_runs | Where-Object { $_.status -eq "completed" -and $_.conclusion -eq "success" } | Select-Object -First 5)
  $chosenRun = $null
  $chosenArt = $null
  foreach ($cand in $passing) {
    try {
      $artsResp = Invoke-GitHubApi -PathOrUrl "/repos/$repo/actions/runs/$($cand.id)/artifacts?per_page=30" -Token $Token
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
    Write-Host "  Verify : No active APK artifacts in recent passing builds" -ForegroundColor DarkGray
    continue
  }

  $artLink = "https://github.com/$repo/actions/runs/$($chosenRun.id)/artifacts/$($chosenArt.id)"
  Write-Host "  Android: $artLink" -ForegroundColor DarkCyan
  $LinksList.Add(@{ repo = $repo; run = $chosenRun.run_number; artifact = $artLink; logs = $chosenRun.html_url })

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
    Write-Host "  Fetch  : Downloading $($chosenArt.name) (#$($chosenRun.run_number))..." -ForegroundColor Cyan
    $tmpDir = Join-Path $CacheDir ("tmp_" + [Guid]::NewGuid().ToString("N"))
    $zipPath = Join-Path $tmpDir "artifact.zip"
    New-Item -ItemType Directory -Force -Path $tmpDir | Out-Null
    try {
      Invoke-WebRequest -Uri $chosenArt.archive_download_url -Headers @{
        "Accept"        = "application/vnd.github+json"
        "Authorization" = "Bearer $Token"
        "User-Agent"    = "ArchiveWatcher-Windows/1.0"
      } -OutFile $zipPath -UseBasicParsing
      $extractDir = Join-Path $tmpDir "out"
      [System.IO.Compression.ZipFile]::ExtractToDirectory($zipPath, $extractDir)
      $bestApk = Pick-BestApk -Folder $extractDir -Abi $DeviceAbi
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
      Write-Host "  [ERR] Download failed: $($_.Exception.Message)" -ForegroundColor Red
      $FailCount++
    } finally {
      Remove-Item -Path $tmpDir -Recurse -Force -ErrorAction SilentlyContinue
    }
  }

  if (-not $apkPath -or -not (Test-Path $apkPath)) {
    Write-Host "  Verify : No APK found in artifact" -ForegroundColor Yellow
    continue
  }

  if (-not $pkgName) { $pkgName = Read-ApkPackageName $apkPath }
  $rec = if ($InstalledDb.ContainsKey($repo)) { $InstalledDb[$repo] } else { $null }
  $effPkg = if ($pkgName) { $pkgName } elseif ($rec -and $rec.pkg) { $rec.pkg } else { "" }
  $devSha = Get-DeviceApkSha256 -Adb $Adb -Serial $Serial -Pkg $effPkg
  $lastSha = if ($rec -and $rec.sha) { $rec.sha } else { "" }
  $lastRun = if ($rec -and $rec.run) { $rec.run } else { "" }

  $isDiff = $false
  if ($devSha) {
    if ($devSha -eq $apkSha) {
      Write-Host "  Verify : [SAME] Matches phone APK ($($apkSha.Substring(0, 8)))" -ForegroundColor Green
      $SameCount++
    } else {
      Write-Host "  Verify : [DIFF] Phone $($devSha.Substring(0, 8)) -> Build $($apkSha.Substring(0, 8))" -ForegroundColor Yellow
      $isDiff = $true
    }
  } elseif ($lastSha -and ($lastSha -eq $apkSha)) {
    Write-Host "  Verify : [SAME] Matches last pushed #$lastRun ($($apkSha.Substring(0, 8)))" -ForegroundColor Green
    $SameCount++
  } elseif (-not $lastSha) {
    Write-Host "  Verify : [NEW] Ready (#$($chosenRun.run_number), SHA $($apkSha.Substring(0, 8)))" -ForegroundColor Yellow
    $isDiff = $true
  } else {
    Write-Host "  Verify : [DIFF] #$lastRun ($($lastSha.Substring(0, 8))) -> #$($chosenRun.run_number) ($($apkSha.Substring(0, 8)))" -ForegroundColor Yellow
    $isDiff = $true
  }

  if ($isDiff) {
    $Outdated.Add(@{
      repo     = $repo
      pkg      = $effPkg
      run      = $chosenRun.run_number
      artId    = $chosenArt.id
      sha      = $apkSha
      apkPath  = $apkPath
      artLink  = $artLink
    })
  }
}

Write-Header "SUMMARY: Checked $($Repos.Count) | Same $SameCount | Outdated $($Outdated.Count) | Failed $FailCount"

function Push-Updates {
  param($Items, [string]$AdbExe, [string]$DevSerial, [hashtable]$Db)
  if (-not $AdbExe) {
    Write-Host "[!] adb.exe not found. Install Android SDK Platform Tools and re-run." -ForegroundColor Red
    return
  }
  if (-not $DevSerial) {
    Write-Host "[!] No Android phone connected over ADB." -ForegroundColor Red
    return
  }
  $idx = 0
  foreach ($it in $Items) {
    $idx++
    Write-Host "`n[$idx/$($Items.Count)] Installing $($it.repo) (#$($it.run)) -> $DevSerial..." -ForegroundColor Cyan
    & $AdbExe -s $DevSerial install -r -d $it.apkPath
    if ($LASTEXITCODE -eq 0) {
      Write-Host "  [OK] Installed on phone!" -ForegroundColor Green
      $Db[$it.repo] = @{
        pkg     = $it.pkg
        run     = $it.run
        artId   = $it.artId
        sha     = $it.sha
        apkPath = $it.apkPath
      }
      Save-JsonMap $InstalledDbFile $Db
    } else {
      Write-Host "  [ERR] adb install failed (exit $LASTEXITCODE)" -ForegroundColor Red
    }
  }
}

if ($AutoInstall -and $Outdated.Count -gt 0) {
  Push-Updates -Items $Outdated -AdbExe $Adb -DevSerial $Serial -Db $InstalledDb
  exit 0
}

Write-Host "`nActions:" -ForegroundColor White
if ($Outdated.Count -gt 0) { Write-Host "  [u] Push & install all outdated builds ($($Outdated.Count)) via ADB" }
Write-Host "  [p] Pull shared repos.conf from GitHub"
Write-Host "  [s] Push current repos.conf to shared GitHub repo"
Write-Host "  [c] Connect phone over Wi-Fi ADB (ip:port)"
Write-Host "  [o] Open latest artifact link in browser"
Write-Host "  [Enter] Exit"

$choice = (Read-Host "Choose action").Trim().ToLowerInvariant()
switch ($choice) {
  "u" {
    if ($Outdated.Count -gt 0) {
      Push-Updates -Items $Outdated -AdbExe $Adb -DevSerial $Serial -Db $InstalledDb
    }
  }
  "p" {
    if (-not $SyncRepo) { $SyncRepo = Read-Host "Shared GitHub repo (owner/repo)" }
    try {
      $pulled = Pull-SharedRepos -Token $Token -RepoSlug $SyncRepo -Path $SyncPath
      Write-Host "[OK] Pulled $($pulled.Count) repos to $ReposFile" -ForegroundColor Green
    } catch {
      Write-Host "[ERR] Pull failed: $($_.Exception.Message)" -ForegroundColor Red
    }
  }
  "s" {
    if (-not $SyncRepo) { $SyncRepo = Read-Host "Shared GitHub repo (owner/repo)" }
    try {
      Push-SharedRepos -Token $Token -RepoSlug $SyncRepo -Path $SyncPath -Repos $Repos
      Write-Host "[OK] Pushed $($Repos.Count) repos to $SyncRepo/$SyncPath" -ForegroundColor Green
    } catch {
      Write-Host "[ERR] Push failed: $($_.Exception.Message)" -ForegroundColor Red
    }
  }
  "c" {
    if (-not $Adb) {
      Write-Host "[!] adb.exe not found." -ForegroundColor Red
    } else {
      $addr = Read-Host "Enter phone Wireless Debugging address (ip:port)"
      if ($addr) { & $Adb connect $addr }
    }
  }
  "o" {
    if ($LinksList.Count -gt 0) {
      for ($j = 0; $j -lt $LinksList.Count; $j++) {
        Write-Host "  [$($j + 1)] $($LinksList[$j].repo) #$($LinksList[$j].run) -> $($LinksList[$j].artifact)"
      }
      $num = Read-Host "Open number"
      $k = 0
      if ([int]::TryParse($num, [ref]$k) -and $k -ge 1 -and $k -le $LinksList.Count) {
        Start-Process $LinksList[$k - 1].artifact
      }
    }
  }
}
