<#
  Windows Web App View (Archive Watcher Companion)
  Serves windows/web/index.html on loopback (http://127.0.0.1:<port>/) using built-in
  .NET HttpListener (no Node.js/Python required) and opens it as an app window in Edge/Chrome.
  Shares the exact same repos.conf, token, and SHA-256 ADB installer cache as the desktop GUI.
#>
param(
  [int]$Port = 47831,
  [switch]$NoBrowser,
  [switch]$NoPause
)

$ErrorActionPreference = "Stop"
$ProgressPreference = "SilentlyContinue"
trap {
  $errLine = if ($_.InvocationInfo -and $_.InvocationInfo.ScriptLineNumber -and $_.InvocationInfo.Line) { "Line $($_.InvocationInfo.ScriptLineNumber): $($_.InvocationInfo.Line.Trim())" } else { "" }
  $errMsg = "[ERROR] $($_.Exception.Message)"
  Write-Host ""
  Write-Host $errMsg -ForegroundColor Red
  if ($errLine) {
    Write-Host "        $errLine" -ForegroundColor DarkGray
  }
  try {
    $logDir = Join-Path $env:LOCALAPPDATA "ArchiveWatcher\cache"
    New-Item -ItemType Directory -Force -Path $logDir | Out-Null
    $logText = if ($errLine) { "$errMsg`r`n$errLine" } else { $errMsg }
    Set-Content -Path (Join-Path $logDir "last-error-web.log") -Value $logText -Encoding UTF8
  } catch {}
  if (-not $NoPause -and $Host.Name -eq "ConsoleHost" -and $env:ARCHIVE_WATCHER_NO_PAUSE -ne "1") {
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
$WinAppsDir = Join-Path $env:LOCALAPPDATA "ArchiveWatcher\Apps"
$OutDir = Join-Path $env:USERPROFILE "Downloads\gh-builds"
$TokenFile = Join-Path $ConfigDir "token"
$ReposFile = Join-Path $ConfigDir "repos.conf"
$WinReposFile = Join-Path $ConfigDir "windows_exe_repos.json"
$HiddenDevicesFile = Join-Path $ConfigDir "hidden_devices.json"
$InstalledDbFile = Join-Path $CacheDir "installed.json"
$ArtifactCacheFile = Join-Path $CacheDir "artifacts.json"
$BuildsStateFile = Join-Path $CacheDir "builds_state.json"
$WinDeviceSerial = "local-windows"
New-Item -ItemType Directory -Force -Path $ConfigDir, $CacheDir, $WinAppsDir, $OutDir | Out-Null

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

function Load-BuildsState {
  $items = New-Object System.Collections.Generic.List[hashtable]
  $savedAt = ""
  if (Test-Path $BuildsStateFile) {
    try {
      $obj = Get-Content -Raw -Path $BuildsStateFile | ConvertFrom-Json
      if ($null -ne $obj) {
        if ($obj.savedAt) { $savedAt = [string]$obj.savedAt }
        if ($null -ne $obj.builds) {
          foreach ($b in @($obj.builds)) {
            $repo = [string]$b.repo
            if (-not $repo) { continue }
            $apkPath = [string]$b.apkPath
            if ($apkPath -and -not (Test-Path $apkPath)) { $apkPath = "" }
            $stageDir = [string]$b.stageDir
            if ($stageDir -and -not (Test-Path $stageDir)) { $stageDir = "" }
            $kind = if ($b.kind) { [string]$b.kind } else { "apk" }
            $items.Add(@{
              repo         = $repo
              kind         = $kind
              run          = [string]$b.run
              installedRun = [string]$b.installedRun
              status       = if ($b.status) { [string]$b.status } else { "IDLE" }
              detail       = [string]$b.detail
              pkg          = [string]$b.pkg
              sha          = [string]$b.sha
              artId        = [string]$b.artId
              apkPath      = $apkPath
              stageDir     = $stageDir
              installDir   = [string]$b.installDir
              exeCount     = if ($b.exeCount) { [int]$b.exeCount } else { 0 }
            })
          }
        }
      }
    } catch {}
  }
  return @{ builds = $items.ToArray(); savedAt = $savedAt }
}

function Save-BuildsState($Builds) {
  $arr = @()
  if ($null -ne $Builds) {
    $arr = @($Builds | ForEach-Object {
      @{
        repo         = [string]$_.repo
        kind         = if ($_.kind) { [string]$_.kind } else { "apk" }
        run          = [string]$_.run
        installedRun = [string]$_.installedRun
        status       = [string]$_.status
        detail       = [string]$_.detail
        pkg          = [string]$_.pkg
        sha          = [string]$_.sha
        artId        = [string]$_.artId
        apkPath      = [string]$_.apkPath
        stageDir     = [string]$_.stageDir
        installDir   = [string]$_.installDir
        exeCount     = if ($_.exeCount) { [int]$_.exeCount } else { 0 }
      }
    })
  }
  $payload = @{
    savedAt = (Get-Date).ToString("yyyy-MM-dd HH:mm")
    builds  = $arr
  }
  Save-JsonMap $BuildsStateFile $payload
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
      "Accept"               = "application/vnd.github+json"
      "Authorization"        = "Bearer $Token"
      "Cache-Control"        = "no-cache"
      "X-GitHub-Api-Version" = "2022-11-28"
      "User-Agent"           = "ArchiveWatcher-WindowsWeb/1.2"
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

function Load-WinReposConfig {
  $cfg = @{ autoDetect = $true; repos = @() }
  if (Test-Path $WinReposFile) {
    try {
      $obj = Get-Content -Raw -Path $WinReposFile | ConvertFrom-Json
      if ($null -ne $obj) {
        if ($null -ne $obj.autoDetect) { $cfg.autoDetect = [bool]$obj.autoDetect }
        if ($null -ne $obj.repos) {
          $seen = @{}
          $clean = New-Object System.Collections.Generic.List[string]
          foreach ($r in @($obj.repos)) {
            $slug = Extract-RepoSlug ([string]$r)
            if ($slug -and -not $seen.ContainsKey($slug.ToLowerInvariant())) {
              $seen[$slug.ToLowerInvariant()] = $true
              $clean.Add($slug)
            }
          }
          $cfg.repos = $clean.ToArray()
        }
      }
    } catch {}
  }
  return $cfg
}

function Save-WinReposConfig([bool]$AutoDetect, [string[]]$Repos) {
  $seen = @{}
  $clean = New-Object System.Collections.Generic.List[string]
  foreach ($r in @($Repos)) {
    $slug = Extract-RepoSlug ([string]$r)
    if ($slug -and -not $seen.ContainsKey($slug.ToLowerInvariant())) {
      $seen[$slug.ToLowerInvariant()] = $true
      $clean.Add($slug)
    }
  }
  Save-JsonMap $WinReposFile @{ autoDetect = $AutoDetect; repos = $clean.ToArray() }
}

function Get-LocalWindowsDevice {
  $pcName = if ($env:COMPUTERNAME) { $env:COMPUTERNAME } else { "Windows PC" }
  $arch = if ([Environment]::Is64BitOperatingSystem) { "x64" } else { "x86" }
  return @{
    serial    = $WinDeviceSerial
    model     = "This PC ($pcName)"
    abi       = $arch
    type      = "Windows"
    isWindows = $true
  }
}

function Get-AllTargetDevices([string]$Adb) {
  $list = New-Object System.Collections.Generic.List[hashtable]
  if (-not ($script:HiddenDevices -and $script:HiddenDevices.ContainsKey($WinDeviceSerial))) {
    $list.Add((Get-LocalWindowsDevice))
  }
  foreach ($d in @(Get-ConnectedAdbDevices -Adb $Adb)) {
    if ($null -ne $d -and $d -is [System.Collections.IDictionary] -and $null -ne $d.serial) {
      $d.isWindows = $false
      $list.Add($d)
    }
  }
  return $list
}

function Get-WinRepoInstallDir([string]$Repo) {
  $safe = $Repo -replace '[/\\:]', '_'
  return Join-Path $WinAppsDir $safe
}

function Get-FileSha256Lower([string]$Path) {
  return (Get-FileHash -Algorithm SHA256 -Path $Path).Hash.ToLowerInvariant()
}

function Get-FolderExeDigest([string]$Folder) {
  if (-not $Folder -or -not (Test-Path $Folder)) { return @{ files = @(); sha = "" } }
  $exes = @(Get-ChildItem -Path $Folder -File -Filter "*.exe" -ErrorAction SilentlyContinue | Sort-Object Name)
  if ($exes.Count -eq 0) { return @{ files = @(); sha = "" } }
  if ($exes.Count -eq 1) { return @{ files = $exes; sha = (Get-FileSha256Lower $exes[0].FullName) } }
  $lines = @($exes | ForEach-Object { "$($_.Name.ToLowerInvariant()):$(Get-FileSha256Lower $_.FullName)" })
  $bytes = [Text.Encoding]::UTF8.GetBytes(($lines -join "`n"))
  $shaObj = [System.Security.Cryptography.SHA256]::Create()
  try {
    $hex = -join ($shaObj.ComputeHash($bytes) | ForEach-Object { $_.ToString("x2") })
    return @{ files = $exes; sha = $hex }
  } finally {
    $shaObj.Dispose()
  }
}

function Score-Artifact([string]$Name, [string]$RepoSlug) {
  $n = $Name.ToLowerInvariant()
  if ($n -match 'log|report|result|coverage|metadata|surefire|lint|checkstyle|jacoco|cache|gradle|trace|bundle-tool|mapping|symbol|proguard|javadoc|doc|source|src|pdb') { return 0 }
  if ($n -match '\.(txt|json|xml|md)$') { return 0 }
  if (-not $n.EndsWith(".apk") -and ($n -match '\.(exe|msi|msix|bat|cmd|ps1|dmg|pkg|ipa|deb|rpm|appimage|nupkg)$|(?:^|[^a-z0-9])(exe|exes|executable|executables|windows|win32|win64|winx64|winx86|winarm|desktop|macos|darwin|osx|linux|ubuntu|ios)(?:$|[^a-z0-9])|win[-_ ]?(x64|x86|arm|64|32)')) { return 0 }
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

function Score-WinArtifact([string]$Name, [string]$RepoSlug) {
  $n = $Name.ToLowerInvariant()
  if ($n -match 'log|report|result|coverage|metadata|surefire|lint|checkstyle|jacoco|cache|gradle|trace|bundle-tool|mapping|symbol|proguard|javadoc|doc|source|src|pdb') { return 0 }
  if ($n -match '\.(txt|json|xml|md|apk|aab|msi|msix|dmg|pkg|ipa|deb|rpm|appimage|nupkg)$') { return 0 }
  if ($n -match '(?:^|[^a-z0-9])(apk|aab|android|macos|darwin|osx|linux|ubuntu|ios|msi|msix|nupkg|dmg|ipa|deb|rpm|appimage)(?:$|[^a-z0-9])') { return 0 }
  $score = 0
  if ($n.EndsWith(".exe")) { $score += 120 } elseif ($n -match '(?:^|[^a-z0-9])(exe|exes|executable|executables)(?:$|[^a-z0-9])') { $score += 75 }
  if ($n.Contains("windows")) { $score += 85 }
  if ($n.Contains("executables")) { $score += 75 }
  if ($n -match 'win64|win32|win[-_ ]?x64|win[-_ ]?arm') { $score += 60 }
  if ($n -match '\bwin\b') { $score += 45 }
  if ($n.Contains("desktop")) { $score += 40 }
  if ($n -match 'installer|setup|portable') { $score += 35 }
  if ($score -gt 0) {
    $repoShort = (($RepoSlug -split '/')[-1].ToLowerInvariant()) -replace '[^a-z0-9]', ''
    if ($repoShort -and ($n -replace '[^a-z0-9]', '').Contains($repoShort)) { $score += 25 }
  }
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

function Get-DevicePackageInfo([string]$Adb, [string]$Serial, [string]$Pkg) {
  $res = @{ installed = $false; sha = ""; versionCode = 0 }
  if (-not $Adb -or -not $Serial -or -not $Pkg) { return $res }
  if ($Pkg -notmatch '^[A-Za-z0-9_.]+$') { return $res }
  $cmd = 'p=$(pm path ' + $Pkg + ' 2>/dev/null | sed -n ''s/^package://p'' | head -n 1); if [ -n "$p" ]; then echo INSTALLED=1; sha256sum "$p" 2>/dev/null; dumpsys package ' + $Pkg + ' 2>/dev/null | grep -m 1 ''versionCode=''; fi'
  $out = (Invoke-Native $Adb @("-s", $Serial, "shell", $cmd)).text
  if ($out -match 'INSTALLED=1') { $res.installed = $true }
  if ($out -match '([0-9a-fA-F]{64})\b') {
    $res.sha = $matches[1].ToLowerInvariant()
    $res.installed = $true
  }
  if ($out -match 'versionCode=(\d+)') {
    try { $res.versionCode = [int]$matches[1] } catch {}
  }
  return $res
}

function Get-DeviceApkSha256([string]$Adb, [string]$Serial, [string]$Pkg) {
  return (Get-DevicePackageInfo -Adb $Adb -Serial $Serial -Pkg $Pkg).sha
}

function Get-KnownApkPackageForRepo([string]$Repo, [hashtable]$InstDb, [hashtable]$ArtCache) {
  if ($InstDb) {
    if ($InstDb.ContainsKey($Repo) -and $InstDb[$Repo].pkg) { return [string]$InstDb[$Repo].pkg }
    $suffix = "|$Repo"
    foreach ($k in $InstDb.Keys) {
      if ($k.EndsWith($suffix, [System.StringComparison]::OrdinalIgnoreCase) -and $InstDb[$k].pkg) {
        return [string]$InstDb[$k].pkg
      }
    }
  }
  if ($ArtCache) {
    $prefix = "$Repo|"
    foreach ($k in $ArtCache.Keys) {
      if ($k.StartsWith($prefix, [System.StringComparison]::OrdinalIgnoreCase) -and -not $k.StartsWith("$Repo|win|", [System.StringComparison]::OrdinalIgnoreCase) -and $ArtCache[$k].pkg) {
        return [string]$ArtCache[$k].pkg
      }
    }
  }
  return ""
}

function Resolve-InstalledApkRun([string]$Repo, [string]$Pkg, [string]$LatestSha, [string]$LatestRun, [string]$Adb, $Targets, [hashtable]$InstDb) {
  if ($null -eq $Targets -or $Targets.Count -eq 0) {
    $rec = if ($InstDb -and $InstDb.ContainsKey($Repo)) { $InstDb[$Repo] } else { $null }
    if ($rec -and $rec.run) { return [string]$rec.run }
    return "None"
  }
  $labels = New-Object System.Collections.Generic.List[string]
  foreach ($d in $Targets) {
    $dk = "$($d.serial)|$Repo"
    $rec = if ($InstDb -and $InstDb.ContainsKey($dk)) { $InstDb[$dk] } elseif ($InstDb -and $InstDb.ContainsKey($Repo)) { $InstDb[$Repo] } else { $null }
    $info = Get-DevicePackageInfo -Adb $Adb -Serial $d.serial -Pkg $Pkg
    $lbl = "None"
    if ($info.installed) {
      if ($LatestSha -and $info.sha -and $info.sha -eq $LatestSha -and $LatestRun) {
        $lbl = $LatestRun
      } elseif ($rec -and $rec.sha -and $info.sha -and $rec.sha -eq $info.sha -and $rec.run) {
        $lbl = [string]$rec.run
      } elseif ($info.versionCode -gt 1) {
        $lbl = "#$($info.versionCode)"
      } elseif ($rec -and $rec.run -and (-not $info.sha -or -not $rec.sha)) {
        $lbl = [string]$rec.run
      } else {
        $lbl = "Installed"
      }
    } elseif (-not $Pkg -and $rec -and $rec.run) {
      $lbl = [string]$rec.run
    }
    if (-not $labels.Contains($lbl)) { $labels.Add($lbl) }
  }
  if ($labels.Count -eq 0) { return "None" }
  if ($labels.Count -eq 1) { return $labels[0] }
  return (($labels | Select-Object -First 2) -join ", ")
}

function Resolve-InstalledWinRun([string]$Repo, [string]$LatestExeSha, [string]$LatestRun, [hashtable]$InstDb) {
  $installDir = Get-WinRepoInstallDir $Repo
  $installed = Get-FolderExeDigest $installDir
  if ($installed.files.Count -eq 0) { return "None" }
  if ($LatestExeSha -and $installed.sha -eq $LatestExeSha -and $LatestRun) { return $LatestRun }
  $wk = "${WinDeviceSerial}|${Repo}"
  $rec = if ($InstDb -and $InstDb.ContainsKey($wk)) { $InstDb[$wk] } else { $null }
  if ($rec -and $rec.sha -and $rec.sha -eq $installed.sha -and $rec.run) { return [string]$rec.run }
  return "Installed"
}

function Compare-Build($Repo, $Pkg, $ApkSha, $LatestRun, $Adb, $Targets, $InstDb) {
  if ($Targets.Count -eq 0) {
    $rec = if ($InstDb.ContainsKey($Repo)) { $InstDb[$Repo] } else { $null }
    $instRun = if ($rec -and $rec.run) { [string]$rec.run } else { "None" }
    if ($rec -and $rec.sha -eq $ApkSha) {
      $matchedRun = if ($LatestRun) { $LatestRun } else { $instRun }
      return @{ status = "SAME"; detail = "Matches cached SHA ($($ApkSha.Substring(0,8)))"; installedRun = $matchedRun }
    }
    return @{ status = "NEW"; detail = "Ready ($($ApkSha.Substring(0,8))) | select device"; installedRun = $instRun }
  }
  $needed = 0; $same = 0
  $labels = New-Object System.Collections.Generic.List[string]
  foreach ($d in $Targets) {
    $info = Get-DevicePackageInfo -Adb $Adb -Serial $d.serial -Pkg $Pkg
    $devSha = $info.sha
    $dk = "$($d.serial)|$Repo"
    $rec = if ($InstDb.ContainsKey($dk)) { $InstDb[$dk] } elseif ($InstDb.ContainsKey($Repo)) { $InstDb[$Repo] } else { $null }
    $devLbl = "None"
    if ($devSha) {
      if ($devSha -eq $ApkSha) {
        $same++
        $devLbl = if ($LatestRun) { $LatestRun } elseif ($rec -and $rec.run) { [string]$rec.run } else { "Installed" }
      } else {
        $needed++
        if ($rec -and $rec.sha -and $rec.sha -eq $devSha -and $rec.run) { $devLbl = [string]$rec.run }
        elseif ($info.versionCode -gt 1) { $devLbl = "#$($info.versionCode)" }
        else { $devLbl = "Installed" }
      }
    } elseif ($info.installed) {
      $needed++
      if ($info.versionCode -gt 1) { $devLbl = "#$($info.versionCode)" }
      elseif ($rec -and $rec.run) { $devLbl = [string]$rec.run }
      else { $devLbl = "Installed" }
    } elseif ($rec -and $rec.sha -eq $ApkSha -and -not $Pkg) {
      $same++
      $devLbl = if ($LatestRun) { $LatestRun } elseif ($rec.run) { [string]$rec.run } else { "Installed" }
    } else {
      $needed++
      $devLbl = "None"
    }
    if (-not $labels.Contains($devLbl)) { $labels.Add($devLbl) }
  }
  $instSummary = if ($labels.Count -eq 0) { "None" } elseif ($labels.Count -eq 1) { $labels[0] } else { (($labels | Select-Object -First 2) -join ", ") }
  if ($needed -eq 0) { return @{ status = "SAME"; detail = "Matches all $same selected device(s)"; installedRun = $(if ($LatestRun) { $LatestRun } else { $instSummary }) } }
  $anyInstalled = ($same -gt 0) -or (@($labels | Where-Object { $_ -ne "None" }).Count -gt 0)
  return @{
    status       = $(if ($anyInstalled) { "DIFF" } else { "NEW" })
    detail       = "$needed/$($Targets.Count) device(s) need update ($($ApkSha.Substring(0,8)))"
    installedRun = $instSummary
  }
}

function Compare-WinBuild([string]$Repo, [string]$ExeSha, [int]$ExeCount, [bool]$WinSelected, [string]$LatestRun = "", [hashtable]$InstDb = $null) {
  $installDir = Get-WinRepoInstallDir $Repo
  $installed = Get-FolderExeDigest $installDir
  $shortSha = if ($ExeSha.Length -ge 8) { $ExeSha.Substring(0, 8) } else { $ExeSha }
  $cntNote = if ($ExeCount -gt 1) { "$ExeCount exes" } else { "1 exe" }
  $instRun = Resolve-InstalledWinRun -Repo $Repo -LatestExeSha $ExeSha -LatestRun $LatestRun -InstDb $InstDb
  if ($installed.files.Count -gt 0 -and $installed.sha -eq $ExeSha) {
    return @{ status = "SAME"; detail = "Installed on This PC ($cntNote, $shortSha)"; installDir = $installDir; installedRun = $(if ($LatestRun) { $LatestRun } else { $instRun }) }
  }
  if ($installed.files.Count -gt 0) {
    $note = if ($WinSelected) { "Update ready for This PC" } else { "Update ready | check This PC" }
    return @{ status = "DIFF"; detail = "$note ($cntNote, $shortSha)"; installDir = $installDir; installedRun = $instRun }
  }
  $note = if ($WinSelected) { "Ready for This PC" } else { "Ready | check This PC" }
  return @{ status = "NEW"; detail = "$note ($cntNote, $shortSha)"; installDir = $installDir; installedRun = "None" }
}

function Test-IsAndroidWorkflow($Run) {
  $desc = "$($Run.name) $($Run.path)".ToLowerInvariant()
  return ($desc -match '(?:^|[^a-z0-9])(android|apk)(?:$|[^a-z0-9])')
}

function Test-IsNonAndroidWorkflow($Run) {
  if (Test-IsAndroidWorkflow $Run) { return $false }
  $desc = "$($Run.name) $($Run.path)".ToLowerInvariant()
  return ($desc -match '(?:^|[^a-z0-9])(windows|win32|win64|winx64|winx86|winarm|exe|exes|executable|executables|desktop|macos|darwin|osx|linux|ubuntu|ios|pages[-_ ]?build[-_ ]?deployment|codeql|dependabot)(?:$|[^a-z0-9])')
}

function Test-IsWindowsWorkflow($Run) {
  $desc = "$($Run.name) $($Run.path)".ToLowerInvariant()
  if ($desc -match '(?:^|[^a-z0-9])(android|apk|aab|macos|darwin|osx|linux|ubuntu|ios)(?:$|[^a-z0-9])') { return $false }
  return ($desc -match '(?:^|[^a-z0-9])(windows|win32|win64|winx64|winx86|winarm|exe|exes|executable|executables|desktop)(?:$|[^a-z0-9])')
}

function Test-IsNonWindowsWorkflow($Run) {
  if (Test-IsWindowsWorkflow $Run) { return $false }
  $desc = "$($Run.name) $($Run.path)".ToLowerInvariant()
  return ($desc -match '(?:^|[^a-z0-9])(android|apk|aab|macos|darwin|osx|linux|ubuntu|ios|pages[-_ ]?build[-_ ]?deployment|codeql|dependabot)(?:$|[^a-z0-9])')
}

function Get-RunLiveArtifacts([string]$Repo, $Run, [string]$Tok, [hashtable]$ArtsByRunId) {
  $rid = "$($Run.id)"
  if (-not $ArtsByRunId.ContainsKey($rid)) {
    try { $ArtsByRunId[$rid] = Invoke-GitHubApi -PathOrUrl "/repos/$Repo/actions/runs/$rid/artifacts?per_page=30" -Token $Tok }
    catch { $ArtsByRunId[$rid] = $null }
  }
  $resp = $ArtsByRunId[$rid]
  if ($null -eq $resp -or $null -eq $resp.artifacts) { return @() }
  return @($resp.artifacts | Where-Object { -not $_.expired })
}

function Sync-SingleRepo([string]$Repo, [string]$Tok, $Targets, [bool]$WantApk, [bool]$WinListed, $WinCfg) {
  $out = New-Object System.Collections.Generic.List[hashtable]
  $targetArr = @($Targets | Where-Object { $null -ne $_ -and $_ -is [System.Collections.IDictionary] })
  $adbTargets = @($targetArr | Where-Object { -not $_.isWindows })
  $winSelected = @($targetArr | Where-Object { $_.isWindows }).Count -gt 0
  $doApk = $WantApk -and ($adbTargets.Count -gt 0)
  $doWin = $winSelected -and ($WinListed -or $WinCfg.autoDetect)
  if (-not $doApk -and -not $doWin) { return $out }
  $abi = if ($adbTargets.Count -gt 0 -and $adbTargets[0].abi) { $adbTargets[0].abi } else { "" }

  $knownPkg = Get-KnownApkPackageForRepo -Repo $Repo -InstDb $script:InstalledDb -ArtCache $script:ArtifactCache
  $entry = @{ repo = $Repo; kind = "apk"; run = ""; installedRun = ""; status = "IDLE"; detail = ""; pkg = $knownPkg; sha = ""; artId = ""; apkPath = ""; stageDir = ""; installDir = ""; exeCount = 0 }
  $runs = $null
  try {
    $runs = Invoke-GitHubApi -PathOrUrl "/repos/$Repo/actions/runs?per_page=30" -Token $Tok
  } catch {
    if ($doApk) {
      $entry.installedRun = Resolve-InstalledApkRun -Repo $Repo -Pkg $knownPkg -LatestSha "" -LatestRun "" -Adb $script:State.adbPath -Targets $adbTargets -InstDb $script:InstalledDb
      $entry.status = "FAILED"; $entry.detail = "$($_.Exception.Message)"
      $out.Add($entry)
    } elseif ($doWin -and $WinListed) {
      $winInstRun = Resolve-InstalledWinRun -Repo $Repo -LatestExeSha "" -LatestRun "" -InstDb $script:InstalledDb
      $out.Add(@{ repo = $Repo; kind = "exe"; run = ""; installedRun = $winInstRun; status = "FAILED"; detail = "$($_.Exception.Message)"; pkg = ""; sha = ""; artId = ""; apkPath = ""; stageDir = ""; installDir = (Get-WinRepoInstallDir $Repo); exeCount = 0 })
    }
    return $out
  }
  $allRuns = @($runs.workflow_runs | Where-Object { $null -ne $_ })
  if ($allRuns.Count -eq 0) {
    if ($doApk) {
      $entry.installedRun = Resolve-InstalledApkRun -Repo $Repo -Pkg $knownPkg -LatestSha "" -LatestRun "" -Adb $script:State.adbPath -Targets $adbTargets -InstDb $script:InstalledDb
      $entry.detail = "No workflow runs"; $out.Add($entry)
    } elseif ($doWin -and $WinListed) {
      $winInstRun = Resolve-InstalledWinRun -Repo $Repo -LatestExeSha "" -LatestRun "" -InstDb $script:InstalledDb
      $out.Add(@{ repo = $Repo; kind = "exe"; run = ""; installedRun = $winInstRun; status = "IDLE"; detail = "No workflow runs"; pkg = ""; sha = ""; artId = ""; apkPath = ""; stageDir = ""; installDir = (Get-WinRepoInstallDir $Repo); exeCount = 0 })
    }
    return $out
  }

  $wfOrder = New-Object System.Collections.Generic.List[string]
  $wfGroups = @{}
  for ($ri = 0; $ri -lt $allRuns.Count; $ri++) {
    $rObj = $allRuns[$ri]
    $wfKey = if ($rObj.workflow_id) { "$($rObj.workflow_id)" } else { "anon_$ri" }
    if (-not $wfGroups.ContainsKey($wfKey)) {
      $wfGroups[$wfKey] = New-Object System.Collections.Generic.List[object]
      $wfOrder.Add($wfKey)
    }
    $wfGroups[$wfKey].Add($rObj)
  }
  $artsByRunId = @{}

  if ($doApk) {
    $orderedApk = New-Object System.Collections.Generic.List[object]
    $apkFallback = New-Object System.Collections.Generic.List[object]
    foreach ($k in $wfOrder) {
      $runsArr = @($wfGroups[$k].ToArray())
      if ($runsArr.Count -eq 0) { continue }
      if (-not (Test-IsNonAndroidWorkflow $runsArr[0])) {
        $wrap = @{ runs = $runsArr }
        if (Test-IsAndroidWorkflow $runsArr[0]) { $orderedApk.Add($wrap) } else { $apkFallback.Add($wrap) }
      }
    }
    foreach ($fb in $apkFallback) { $orderedApk.Add($fb) }
    if ($orderedApk.Count -eq 0) {
      $entry.detail = "No Android APK workflow"
      $out.Add($entry)
    } else {
      $chosenGroup = $null
      foreach ($grp in $orderedApk) {
        $passRuns = @($grp.runs | Where-Object { $_.status -eq "completed" -and $_.conclusion -eq "success" } | Select-Object -First 2)
        foreach ($pr in $passRuns) {
          $la = @(Get-RunLiveArtifacts -Repo $Repo -Run $pr -Tok $Tok -ArtsByRunId $artsByRunId)
          $sc = @($la | ForEach-Object { [pscustomobject]@{ art = $_; score = (Score-Artifact $_.name $Repo) } } | Where-Object { $_.score -gt 0 })
          if ($sc.Count -gt 0) { $chosenGroup = $grp; break }
        }
        if ($null -ne $chosenGroup) { break }
      }
      if ($null -eq $chosenGroup) { $chosenGroup = $orderedApk[0] }
      $activeAndroid = $null
      foreach ($grp in $orderedApk) {
        if ((Test-IsAndroidWorkflow $grp.runs[0]) -and $grp.runs[0].status -ne "completed") { $activeAndroid = $grp.runs[0]; break }
      }
      $apkLatest = if ($null -ne $activeAndroid) { $activeAndroid } else { $chosenGroup.runs[0] }
      $entry.run = "#$($apkLatest.run_number)"
      if ($apkLatest.status -ne "completed") {
        $entry.installedRun = Resolve-InstalledApkRun -Repo $Repo -Pkg $knownPkg -LatestSha "" -LatestRun $entry.run -Adb $script:State.adbPath -Targets $adbTargets -InstDb $script:InstalledDb
        $entry.status = "BUILDING"
        $entry.detail = "$($apkLatest.head_branch) | $($apkLatest.status) (downloads paused)"
        $out.Add($entry)
      } elseif ($apkLatest.conclusion -ne "success") {
        $entry.installedRun = Resolve-InstalledApkRun -Repo $Repo -Pkg $knownPkg -LatestSha "" -LatestRun $entry.run -Adb $script:State.adbPath -Targets $adbTargets -InstDb $script:InstalledDb
        $entry.status = "FAILED"
        $entry.detail = "$($apkLatest.head_branch) | $($apkLatest.conclusion)"
        $out.Add($entry)
      } else {
        $chosenApkRun = $null; $chosenApkArt = $null
        foreach ($cand in @($chosenGroup.runs | Where-Object { $_.status -eq "completed" -and $_.conclusion -eq "success" })) {
          $liveArts = @(Get-RunLiveArtifacts -Repo $Repo -Run $cand -Tok $Tok -ArtsByRunId $artsByRunId)
          $scoredApk = @($liveArts | ForEach-Object { [pscustomobject]@{ art = $_; score = (Score-Artifact $_.name $Repo) } } | Where-Object { $_.score -gt 0 } | Sort-Object -Property score -Descending)
          if ($scoredApk.Count -gt 0) { $chosenApkRun = $cand; $chosenApkArt = $scoredApk[0].art; break }
        }
        if ($null -eq $chosenApkArt) {
          $entry.installedRun = Resolve-InstalledApkRun -Repo $Repo -Pkg $knownPkg -LatestSha "" -LatestRun $entry.run -Adb $script:State.adbPath -Targets $adbTargets -InstDb $script:InstalledDb
          $entry.detail = "No active APK artifact"
          $out.Add($entry)
        } else {
          $entry.run = "#$($chosenApkRun.run_number)"; $entry.artId = "$($chosenApkArt.id)"
          $ck = "$Repo|$($chosenApkArt.id)"
          $apkPath = ""; $apkSha = ""; $pkg = ""; $apkFailed = $false
          if ($script:ArtifactCache.ContainsKey($ck)) {
            $c = $script:ArtifactCache[$ck]
            if ($c.apkPath -and (Test-Path $c.apkPath)) { $apkPath = $c.apkPath; $apkSha = $c.sha; $pkg = $c.pkg }
          }
          if (-not $apkPath) {
            $tmp = Join-Path $CacheDir ("tmp_" + [Guid]::NewGuid().ToString("N"))
            $zp = Join-Path $tmp "art.zip"
            New-Item -ItemType Directory -Force -Path $tmp | Out-Null
            try {
              Invoke-WebRequest -Uri $chosenApkArt.archive_download_url -TimeoutSec 90 -Headers @{ "Accept" = "application/vnd.github+json"; "Authorization" = "Bearer $Tok"; "User-Agent" = "ArchiveWatcher-WindowsWeb/1.2" } -OutFile $zp -UseBasicParsing
              $ex = Join-Path $tmp "out"
              [System.IO.Compression.ZipFile]::ExtractToDirectory($zp, $ex)
              $best = Pick-BestApk -Folder $ex -Abi $abi
              if ($best) {
                $safe = $Repo -replace '[/\\:]', '_'
                $apkPath = Join-Path $OutDir "${safe}_r$($chosenApkRun.run_number)_a$($chosenApkArt.id)_$([IO.Path]::GetFileName($best))"
                Copy-Item -Path $best -Destination $apkPath -Force
                $apkSha = Get-FileSha256Lower $apkPath
                $pkg = Read-ApkPackageName $apkPath
                $script:ArtifactCache[$ck] = @{ apkPath = $apkPath; sha = $apkSha; pkg = $pkg }
                Save-JsonMap $ArtifactCacheFile $script:ArtifactCache
              }
            } catch {
              $entry.status = "FAILED"; $entry.detail = "APK download failed: $($_.Exception.Message)"; $apkFailed = $true
            } finally { Remove-Item -Path $tmp -Recurse -Force -ErrorAction SilentlyContinue }
          }
          if (-not $apkFailed) {
            if ($apkPath -and (Test-Path $apkPath)) {
              if (-not $pkg) { $pkg = Read-ApkPackageName $apkPath }
              $entry.apkPath = $apkPath; $entry.sha = $apkSha; $entry.pkg = $pkg
              $cmp = Compare-Build $Repo $pkg $apkSha $entry.run $script:State.adbPath $adbTargets $script:InstalledDb
              $entry.status = $cmp.status
              $entry.detail = $cmp.detail
              $entry.installedRun = $cmp.installedRun
            } else {
              $entry.installedRun = Resolve-InstalledApkRun -Repo $Repo -Pkg $knownPkg -LatestSha "" -LatestRun $entry.run -Adb $script:State.adbPath -Targets $adbTargets -InstDb $script:InstalledDb
              $entry.detail = "No .apk inside artifact"
            }
          } else {
            $entry.installedRun = Resolve-InstalledApkRun -Repo $Repo -Pkg $knownPkg -LatestSha "" -LatestRun $entry.run -Adb $script:State.adbPath -Targets $adbTargets -InstDb $script:InstalledDb
          }
          $out.Add($entry)
        }
      }
    }
  }

  if ($doWin) {
    $installDir = Get-WinRepoInstallDir $Repo
    $orderedWin = New-Object System.Collections.Generic.List[object]
    $winFallback = New-Object System.Collections.Generic.List[object]
    foreach ($k in $wfOrder) {
      $runsArr = @($wfGroups[$k].ToArray())
      if ($runsArr.Count -eq 0) { continue }
      if (-not (Test-IsNonWindowsWorkflow $runsArr[0])) {
        $wrap = @{ runs = $runsArr }
        if (Test-IsWindowsWorkflow $runsArr[0]) { $orderedWin.Add($wrap) } else { $winFallback.Add($wrap) }
      }
    }
    foreach ($fb in $winFallback) { $orderedWin.Add($fb) }
    $chosenWinGroup = $null
    foreach ($grp in $orderedWin) {
      $passRuns = @($grp.runs | Where-Object { $_.status -eq "completed" -and $_.conclusion -eq "success" } | Select-Object -First 2)
      foreach ($pr in $passRuns) {
        $la = @(Get-RunLiveArtifacts -Repo $Repo -Run $pr -Tok $Tok -ArtsByRunId $artsByRunId)
        $sc = @($la | ForEach-Object { [pscustomobject]@{ art = $_; score = (Score-WinArtifact $_.name $Repo) } } | Where-Object { $_.score -gt 0 })
        if ($sc.Count -gt 0) { $chosenWinGroup = $grp; break }
      }
      if ($null -ne $chosenWinGroup) { break }
    }
    if ($null -eq $chosenWinGroup) {
      foreach ($grp in $orderedWin) {
        if (Test-IsWindowsWorkflow $grp.runs[0]) { $chosenWinGroup = $grp; break }
      }
    }
    $activeWin = $null
    foreach ($grp in $orderedWin) {
      if ((Test-IsWindowsWorkflow $grp.runs[0]) -and $grp.runs[0].status -ne "completed") { $activeWin = $grp.runs[0]; break }
    }
    if ($null -eq $chosenWinGroup -and $null -eq $activeWin) {
      if ($WinListed) {
        $winInstRun = Resolve-InstalledWinRun -Repo $Repo -LatestExeSha "" -LatestRun "" -InstDb $script:InstalledDb
        $out.Add(@{ repo = $Repo; kind = "exe"; run = ""; installedRun = $winInstRun; status = "IDLE"; detail = "No active .exe workflow"; pkg = ""; sha = ""; artId = ""; apkPath = ""; stageDir = ""; installDir = $installDir; exeCount = 0 })
      }
    } else {
      $winLatest = if ($null -ne $activeWin) { $activeWin } else { $chosenWinGroup.runs[0] }
      $winLatestRun = "#$($winLatest.run_number)"
      if ($winLatest.status -ne "completed") {
        $winInstRun = Resolve-InstalledWinRun -Repo $Repo -LatestExeSha "" -LatestRun $winLatestRun -InstDb $script:InstalledDb
        $out.Add(@{ repo = $Repo; kind = "exe"; run = $winLatestRun; installedRun = $winInstRun; status = "BUILDING"; detail = "$($winLatest.head_branch) | $($winLatest.status) (downloads paused)"; pkg = ""; sha = ""; artId = ""; apkPath = ""; stageDir = ""; installDir = $installDir; exeCount = 0 })
      } elseif ($winLatest.conclusion -ne "success") {
        $winInstRun = Resolve-InstalledWinRun -Repo $Repo -LatestExeSha "" -LatestRun $winLatestRun -InstDb $script:InstalledDb
        $out.Add(@{ repo = $Repo; kind = "exe"; run = $winLatestRun; installedRun = $winInstRun; status = "FAILED"; detail = "$($winLatest.head_branch) | $($winLatest.conclusion)"; pkg = ""; sha = ""; artId = ""; apkPath = ""; stageDir = ""; installDir = $installDir; exeCount = 0 })
      } else {
        $chosenWinRun = $null; $chosenWinArt = $null
        foreach ($cand in @($chosenWinGroup.runs | Where-Object { $_.status -eq "completed" -and $_.conclusion -eq "success" })) {
          $liveArts = @(Get-RunLiveArtifacts -Repo $Repo -Run $cand -Tok $Tok -ArtsByRunId $artsByRunId)
          $scoredWin = @($liveArts | ForEach-Object { [pscustomobject]@{ art = $_; score = (Score-WinArtifact $_.name $Repo) } } | Where-Object { $_.score -gt 0 } | Sort-Object -Property score -Descending)
          if ($scoredWin.Count -gt 0) { $chosenWinRun = $cand; $chosenWinArt = $scoredWin[0].art; break }
        }
        if ($null -eq $chosenWinArt) {
          if ($WinListed) {
            $winInstRun = Resolve-InstalledWinRun -Repo $Repo -LatestExeSha "" -LatestRun $winLatestRun -InstDb $script:InstalledDb
            $out.Add(@{ repo = $Repo; kind = "exe"; run = $winLatestRun; installedRun = $winInstRun; status = "IDLE"; detail = "No active .exe artifact"; pkg = ""; sha = ""; artId = ""; apkPath = ""; stageDir = ""; installDir = $installDir; exeCount = 0 })
          }
        } else {
          $we = @{ repo = $Repo; kind = "exe"; run = "#$($chosenWinRun.run_number)"; installedRun = ""; status = "IDLE"; detail = ""; pkg = ""; sha = ""; artId = "$($chosenWinArt.id)"; apkPath = ""; stageDir = ""; installDir = $installDir; exeCount = 0 }
          $wck = "$Repo|win|$($chosenWinArt.id)"
          $stageDir = ""; $exeSha = ""; $exeCount = 0; $winFailed = $false
          if ($script:ArtifactCache.ContainsKey($wck)) {
            $wc = $script:ArtifactCache[$wck]
            if ($wc.stageDir -and (Test-Path $wc.stageDir)) {
              $cd = Get-FolderExeDigest $wc.stageDir
              if ($cd.files.Count -gt 0) { $stageDir = $wc.stageDir; $exeSha = $cd.sha; $exeCount = $cd.files.Count }
            }
          }
          if (-not $stageDir) {
            $tmp = Join-Path $CacheDir ("tmpw_" + [Guid]::NewGuid().ToString("N"))
            $zp = Join-Path $tmp "win_art.zip"
            New-Item -ItemType Directory -Force -Path $tmp | Out-Null
            try {
              Invoke-WebRequest -Uri $chosenWinArt.archive_download_url -TimeoutSec 90 -Headers @{ "Accept" = "application/vnd.github+json"; "Authorization" = "Bearer $Tok"; "User-Agent" = "ArchiveWatcher-WindowsWeb/1.2" } -OutFile $zp -UseBasicParsing
              $ex = Join-Path $tmp "out"
              [System.IO.Compression.ZipFile]::ExtractToDirectory($zp, $ex)
              $foundExes = @(Get-ChildItem -Path $ex -Recurse -File -Filter "*.exe" -ErrorAction SilentlyContinue)
              if ($foundExes.Count -gt 0) {
                $safe = $Repo -replace '[/\\:]', '_'
                $stageDir = Join-Path $OutDir "win_${safe}_r$($chosenWinRun.run_number)_a$($chosenWinArt.id)"
                if (Test-Path $stageDir) { Remove-Item -Path $stageDir -Recurse -Force -ErrorAction SilentlyContinue }
                New-Item -ItemType Directory -Force -Path $stageDir | Out-Null
                foreach ($ef in $foundExes) { Copy-Item -Path $ef.FullName -Destination (Join-Path $stageDir $ef.Name) -Force }
                $dig = Get-FolderExeDigest $stageDir
                $exeSha = $dig.sha; $exeCount = $dig.files.Count
                $script:ArtifactCache[$wck] = @{ stageDir = $stageDir; sha = $exeSha; exeCount = $exeCount }
                Save-JsonMap $ArtifactCacheFile $script:ArtifactCache
              }
            } catch {
              $we.status = "FAILED"; $we.detail = "EXE download failed: $($_.Exception.Message)"; $winFailed = $true
            } finally { Remove-Item -Path $tmp -Recurse -Force -ErrorAction SilentlyContinue }
          }
          if (-not $winFailed) {
            if ($stageDir -and $exeCount -gt 0) {
              $we.stageDir = $stageDir; $we.sha = $exeSha; $we.exeCount = $exeCount
              $wcmp = Compare-WinBuild $Repo $exeSha $exeCount $winSelected $we.run $script:InstalledDb
              $we.status = $wcmp.status
              $we.detail = $wcmp.detail
              $we.installedRun = $wcmp.installedRun
              $out.Add($we)
            } elseif ($WinListed) {
              $we.installedRun = Resolve-InstalledWinRun -Repo $Repo -LatestExeSha "" -LatestRun $we.run -InstDb $script:InstalledDb
              $we.detail = "No .exe inside artifact"
              $out.Add($we)
            }
          } else {
            $we.installedRun = Resolve-InstalledWinRun -Repo $Repo -LatestExeSha "" -LatestRun $we.run -InstDb $script:InstalledDb
            $out.Add($we)
          }
        }
      }
    }
  }
  return $out
}

$savedBuilds = Load-BuildsState
$script:State = @{
  adbPath     = Find-Adb
  devices     = @()
  repos       = @($savedBuilds.builds | ForEach-Object { $_.repo } | Where-Object { $_ } | Select-Object -Unique)
  builds      = @($savedBuilds.builds)
  status      = if ($savedBuilds.builds.Count -gt 0 -and $savedBuilds.savedAt) { "Restored $($savedBuilds.builds.Count) saved build(s) from $($savedBuilds.savedAt)." } elseif ($savedBuilds.builds.Count -gt 0) { "Restored $($savedBuilds.builds.Count) saved build(s)." } else { "Ready." }
  progress    = 0
  progressMax = 1
  busy        = $false
}
$script:InstalledDb = Load-JsonMap $InstalledDbFile
$script:ArtifactCache = Load-JsonMap $ArtifactCacheFile
$script:HiddenDevices = Load-JsonMap $HiddenDevicesFile
$script:WinConfig = Load-WinReposConfig
$initialDevices = New-Object System.Collections.Generic.List[hashtable]
if (-not ($script:HiddenDevices -and $script:HiddenDevices.ContainsKey($WinDeviceSerial))) {
  $initialDevices.Add((Get-LocalWindowsDevice))
}
$script:State.devices = $initialDevices.ToArray()

function Get-PublicState {
  $tokInfo = Get-TokenInfo
  $publicBuilds = @($script:State.builds | ForEach-Object {
    @{
      repo       = $_.repo
      kind       = if ($_.kind) { $_.kind } else { "apk" }
      run        = $_.run
      status     = $_.status
      detail     = $_.detail
      installDir = if ($_.installDir) { $_.installDir } else { "" }
    }
  })
  return @{
    hasToken    = [bool](-not [string]::IsNullOrWhiteSpace($tokInfo.token))
    tokenSource = $tokInfo.source
    adbFound    = [bool](-not [string]::IsNullOrWhiteSpace($script:State.adbPath))
    devices     = @($script:State.devices)
    hiddenCount = if ($script:HiddenDevices) { $script:HiddenDevices.Count } else { 0 }
    winAppsDir  = $WinAppsDir
    winConfig   = @{ autoDetect = [bool]$script:WinConfig.autoDetect; repos = @($script:WinConfig.repos) }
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

function Resolve-Repos([string]$Tok) {
  $candidates = @(
    $ReposFile,
    (Join-Path $PSScriptRoot "repos.conf"),
    (Join-Path $PSScriptRoot "..\repos.conf")
  )
  if ($env:ARCHIVE_WATCHER_EXE_DIR) {
    $candidates += (Join-Path $env:ARCHIVE_WATCHER_EXE_DIR "repos.conf")
    $candidates += (Join-Path $env:ARCHIVE_WATCHER_EXE_DIR "..\repos.conf")
  }
  foreach ($p in $candidates) {
    if ($p -and (Test-Path $p)) {
      $parsed = Parse-ReposConf (Get-Content -Raw -Path $p)
      if ($parsed.Count -gt 0) { return $parsed }
    }
  }
  $apiRepos = Invoke-GitHubApi -PathOrUrl "/user/repos?per_page=100&sort=pushed&direction=desc&affiliation=owner,collaborator,organization_member" -Token $Tok
  return @($apiRepos | ForEach-Object { $_.full_name } | Where-Object { $_ })
}

function Open-WebAppWindow([string]$Url) {
  $browserExe = @(
    "${env:ProgramFiles(x86)}\Microsoft\Edge\Application\msedge.exe",
    "${env:ProgramFiles}\Microsoft\Edge\Application\msedge.exe",
    "${env:ProgramFiles}\Google\Chrome\Application\chrome.exe",
    "${env:ProgramFiles(x86)}\Google\Chrome\Application\chrome.exe"
  ) | Where-Object { Test-Path $_ } | Select-Object -First 1
  try {
    if ($browserExe) {
      Start-Process -FilePath $browserExe -ArgumentList "--app=$Url" -WindowStyle Normal | Out-Null
    } else {
      Start-Process -FilePath $Url -WindowStyle Normal | Out-Null
    }
  } catch {
    try { Start-Process $Url | Out-Null } catch {}
  }
}

function Test-WebAppRunning([string]$BaseUrl) {
  if ([string]::IsNullOrWhiteSpace($BaseUrl)) { return $false }
  $trimmed = $BaseUrl.TrimEnd('/')
  try {
    $resp = Invoke-RestMethod -Uri "$trimmed/api/ping" -Method GET -TimeoutSec 1 -ErrorAction Stop
    return ($null -ne $resp -and $resp.app -eq "archive-watcher-web")
  } catch {
    return $false
  }
}

function New-DesktopShortcuts {
  $desktopDir = [Environment]::GetFolderPath("Desktop")
  $startMenuDir = Join-Path ([Environment]::GetFolderPath("StartMenu")) "Programs\Archive Watcher"
  New-Item -ItemType Directory -Force -Path $startMenuDir | Out-Null
  $installScript = Join-Path $PSScriptRoot "Install-Shortcuts.ps1"
  if (Test-Path $installScript) {
    & $installScript -Quiet
    return "Created Desktop and Start Menu shortcuts for Windows APK Manager."
  }
  $shell = New-Object -ComObject WScript.Shell
  $target = ""
  $workDir = $PSScriptRoot
  $winStyle = 1
  if ($env:ARCHIVE_WATCHER_EXE_DIR) {
    $exeCand = Join-Path $env:ARCHIVE_WATCHER_EXE_DIR "ArchiveWatcher-Web.exe"
    if (Test-Path $exeCand) {
      $target = $exeCand
      $workDir = $env:ARCHIVE_WATCHER_EXE_DIR
    }
  }
  if (-not $target) {
    $batCand = Join-Path $PSScriptRoot "Start-Windows-Web-App.bat"
    if (Test-Path $batCand) {
      $target = $batCand
      $winStyle = 7
    } else {
      $target = Join-Path $PSScriptRoot "Windows-Web-App.ps1"
    }
  }
  foreach ($lnkPath in @((Join-Path $desktopDir "Windows APK Manager (Web).lnk"), (Join-Path $startMenuDir "Windows APK Manager (Web).lnk"))) {
    $lnk = $shell.CreateShortcut($lnkPath)
    if ($target.EndsWith(".ps1")) {
      $lnk.TargetPath = "powershell.exe"
      $lnk.Arguments = "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$target`" -NoPause"
    } else {
      $lnk.TargetPath = $target
      $lnk.Arguments = ""
    }
    $lnk.WorkingDirectory = $workDir
    $lnk.Description = "Launch Windows APK Manager Web App"
    $lnk.WindowStyle = $winStyle
    $lnk.IconLocation = "shell32.dll,21"
    $lnk.Save()
  }
  return "Created Desktop and Start Menu shortcuts."
}

# Reuse an already-running instance instead of starting a duplicate background server.
$ExistingCandidates = New-Object System.Collections.Generic.List[string]
$ReadyFileCache = Join-Path $CacheDir "web-ready.txt"
if (Test-Path $ReadyFileCache) {
  try {
    $cachedUrl = (Get-Content -Raw -Path $ReadyFileCache).Trim()
    if ($cachedUrl) { $ExistingCandidates.Add($cachedUrl) }
  } catch {}
}
$ExistingCandidates.Add("http://127.0.0.1:${Port}/")
foreach ($candUrl in ($ExistingCandidates | Select-Object -Unique)) {
  if (Test-WebAppRunning $candUrl) {
    if ($env:ARCHIVE_WATCHER_READY_FILE) {
      try { Set-Content -Path $env:ARCHIVE_WATCHER_READY_FILE -Value $candUrl -Encoding ASCII -NoNewline } catch {}
    }
    if (-not $NoBrowser) {
      Open-WebAppWindow $candUrl
    }
    exit 0
  }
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
  try {
    $tcp = New-Object System.Net.Sockets.TcpListener([System.Net.IPAddress]::Loopback, 0)
    $tcp.Start()
    $freePort = ([System.Net.IPEndPoint]$tcp.LocalEndpoint).Port
    $tcp.Stop()
    $candidate = New-Object System.Net.HttpListener
    $tryPrefix = "http://127.0.0.1:${freePort}/"
    $candidate.Prefixes.Add($tryPrefix)
    $candidate.Start()
    $Listener = $candidate
    $Port = $freePort
    $Prefix = $tryPrefix
  } catch {
    try { if ($candidate) { $candidate.Close() } } catch {}
  }
}
if ($null -eq $Listener) {
  throw "Could not start local server on ports ${Port}-$($Port + 10) or a dynamic port. Close any existing copy and try again."
}

if ($env:ARCHIVE_WATCHER_READY_FILE) {
  try { Set-Content -Path $env:ARCHIVE_WATCHER_READY_FILE -Value $Prefix -Encoding ASCII -NoNewline } catch {}
}

Write-Host "Windows APK Manager Web App running at $Prefix" -ForegroundColor Cyan
Write-Host "Keep this window open while using the app. Press Ctrl+C to stop." -ForegroundColor DarkGray

if (-not $NoBrowser) {
  Open-WebAppWindow $Prefix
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
      elseif ($req.HttpMethod -eq "GET" -and $path -eq "/api/ping") {
        Send-Json $resp 200 @{ app = "archive-watcher-web"; ok = $true; port = $Port }
      }
      elseif ($req.HttpMethod -eq "POST" -and $path -eq "/api/create-shortcuts") {
        $msg = New-DesktopShortcuts
        $script:State.status = $msg
        Send-Json $resp 200 @{ ok = $true; message = $msg }
      }
      elseif ($req.HttpMethod -eq "GET" -and $path -eq "/api/state") {
        Send-Json $resp 200 (Get-PublicState)
      }
      elseif ($req.HttpMethod -eq "POST" -and $path -eq "/api/devices") {
        $script:State.adbPath = Find-Adb
        $script:State.devices = @(Get-AllTargetDevices -Adb $script:State.adbPath)
        $script:State.status = "Found $($script:State.devices.Count) target device(s)."
        Send-Json $resp 200 (Get-PublicState)
      }
      elseif ($req.HttpMethod -eq "GET" -and $path -eq "/api/windows-repos") {
        $script:WinConfig = Load-WinReposConfig
        $tok = Read-SavedToken
        $avail = New-Object System.Collections.Generic.List[string]
        $seen = @{}
        $sources = @($script:WinConfig.repos) + @($script:State.repos)
        if ($tok) {
          try { $sources = @($script:WinConfig.repos) + @(Resolve-Repos $tok) + @($script:State.repos) } catch {}
        }
        foreach ($r in $sources) {
          $slug = Extract-RepoSlug ([string]$r)
          if ($slug -and -not $seen.ContainsKey($slug.ToLowerInvariant())) {
            $seen[$slug.ToLowerInvariant()] = $true
            $avail.Add($slug)
          }
        }
        Send-Json $resp 200 @{
          autoDetect     = [bool]$script:WinConfig.autoDetect
          repos          = @($script:WinConfig.repos)
          availableRepos = $avail.ToArray()
          appsDir        = $WinAppsDir
        }
      }
      elseif ($req.HttpMethod -eq "POST" -and $path -eq "/api/windows-repos") {
        $body = Read-JsonBody $req
        $auto = if ($null -ne $body.autoDetect) { [bool]$body.autoDetect } else { $true }
        $repoList = @()
        if ($null -ne $body.repos) { $repoList = @($body.repos | ForEach-Object { [string]$_ }) }
        Save-WinReposConfig -AutoDetect $auto -Repos $repoList
        $script:WinConfig = Load-WinReposConfig
        $script:State.status = "Saved Windows EXE settings ($($script:WinConfig.repos.Count) pinned repo(s))."
        Send-Json $resp 200 (Get-PublicState)
      }
      elseif ($req.HttpMethod -eq "POST" -and $path -eq "/api/open-folder") {
        $body = Read-JsonBody $req
        $repo = if ($body.repo) { Extract-RepoSlug ([string]$body.repo) } else { "" }
        $targetDir = if ($repo) { Get-WinRepoInstallDir $repo } else { $WinAppsDir }
        New-Item -ItemType Directory -Force -Path $targetDir | Out-Null
        $resolvedTarget = [IO.Path]::GetFullPath($targetDir)
        $resolvedRoot = [IO.Path]::GetFullPath($WinAppsDir)
        if (-not $resolvedTarget.StartsWith($resolvedRoot, [System.StringComparison]::OrdinalIgnoreCase)) {
          throw "Folder outside Apps directory."
        }
        Start-Process "explorer.exe" $resolvedTarget
        Send-Json $resp 200 @{ ok = $true; path = $resolvedTarget }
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
        $script:State.devices = @(Get-AllTargetDevices -Adb $script:State.adbPath)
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
        $script:State.devices = @(Get-AllTargetDevices -Adb $script:State.adbPath)
        Send-Json $resp 200 @{ ok = $true; output = $out; state = (Get-PublicState) }
      }
      elseif ($req.HttpMethod -eq "POST" -and $path -eq "/api/sync/start") {
        $tok = Read-SavedToken
        if (-not $tok) { throw "Save a GitHub token in Settings first." }
        $script:State.adbPath = Find-Adb
        $script:State.devices = @(Get-AllTargetDevices -Adb $script:State.adbPath)
        $script:WinConfig = Load-WinReposConfig
        $trackedRepos = @(Resolve-Repos $tok)
        $trackedSet = @{}
        foreach ($r in $trackedRepos) { $trackedSet[$r.ToLowerInvariant()] = $true }
        $winSet = @{}
        foreach ($r in @($script:WinConfig.repos)) { $winSet[$r.ToLowerInvariant()] = $true }
        $allRepos = New-Object System.Collections.Generic.List[string]
        $seen = @{}
        foreach ($r in @($trackedRepos + @($script:WinConfig.repos))) {
          $slug = Extract-RepoSlug ([string]$r)
          if ($slug -and -not $seen.ContainsKey($slug.ToLowerInvariant())) {
            $seen[$slug.ToLowerInvariant()] = $true
            $allRepos.Add($slug)
          }
        }
        $script:State.repos = $trackedRepos
        $script:State.progress = 0
        $script:State.progressMax = [Math]::Max($allRepos.Count, 1)
        $existingByKey = @{}
        foreach ($b in $script:State.builds) {
          $bk = "$($b.repo.ToLowerInvariant())|$(if ($b.kind) { $b.kind } else { 'apk' })"
          $existingByKey[$bk] = $b
        }
        $initBuilds = New-Object System.Collections.Generic.List[hashtable]
        foreach ($r in $allRepos) {
          $rk = $r.ToLowerInvariant()
          if ($trackedSet.ContainsKey($rk)) {
            $ak = "${rk}|apk"
            if ($existingByKey.ContainsKey($ak)) { $initBuilds.Add($existingByKey[$ak]) }
            else { $initBuilds.Add(@{ repo = $r; kind = "apk"; run = ""; installedRun = ""; status = "IDLE"; detail = "Queued..."; pkg = ""; sha = ""; artId = ""; apkPath = ""; stageDir = ""; installDir = ""; exeCount = 0 }) }
          }
          if (($winSet.ContainsKey($rk) -or $script:WinConfig.autoDetect) -and $existingByKey.ContainsKey("${rk}|exe")) {
            $initBuilds.Add($existingByKey["${rk}|exe"])
          }
        }
        $script:State.builds = $initBuilds.ToArray()
        $script:State.status = "Checking $($allRepos.Count) repo(s)..."
        Send-Json $resp 200 @{ repos = $allRepos.ToArray(); trackedRepos = $trackedRepos; state = (Get-PublicState) }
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
        $script:WinConfig = Load-WinReposConfig
        $rk = $repo.ToLowerInvariant()
        $wantApk = @($script:State.repos | Where-Object { $_.ToLowerInvariant() -eq $rk }).Count -gt 0
        $winListed = @($script:WinConfig.repos | Where-Object { $_.ToLowerInvariant() -eq $rk }).Count -gt 0

        $newItems = @(Sync-SingleRepo -Repo $repo -Tok $tok -Targets $targets -WantApk $wantApk -WinListed $winListed -WinCfg $script:WinConfig)
        $updatedList = New-Object System.Collections.Generic.List[hashtable]
        $inserted = $false
        foreach ($b in $script:State.builds) {
          if ($b.repo.Equals($repo, [System.StringComparison]::OrdinalIgnoreCase)) {
            if (-not $inserted) {
              foreach ($ni in $newItems) { $updatedList.Add($ni) }
              $inserted = $true
            }
          } else { $updatedList.Add($b) }
        }
        if (-not $inserted) {
          foreach ($ni in $newItems) { $updatedList.Add($ni) }
        }
        $script:State.builds = $updatedList.ToArray()
        Save-BuildsState $script:State.builds
        $script:State.progressMax = $total
        $script:State.progress = [Math]::Min($idx + 1, $total)
        if ($script:State.progress -ge $total) {
          $outN = @($script:State.builds | Where-Object { $_.status -eq "NEW" -or $_.status -eq "DIFF" }).Count
          $sameN = @($script:State.builds | Where-Object { $_.status -eq "SAME" }).Count
          $script:State.status = "Synced $($script:State.builds.Count) build item(s) | $sameN up to date | $outN ready to install"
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
        $script:State.devices = @(Get-AllTargetDevices -Adb $script:State.adbPath)
        $targets = @($script:State.devices | Where-Object { $selSet.ContainsKey($_.serial) })
        $script:WinConfig = Load-WinReposConfig
        $trackedRepos = @(Resolve-Repos $tok)
        $trackedSet = @{}
        foreach ($r in $trackedRepos) { $trackedSet[$r.ToLowerInvariant()] = $true }
        $winSet = @{}
        foreach ($r in @($script:WinConfig.repos)) { $winSet[$r.ToLowerInvariant()] = $true }
        $allRepos = New-Object System.Collections.Generic.List[string]
        $seen = @{}
        foreach ($r in @($trackedRepos + @($script:WinConfig.repos))) {
          $slug = Extract-RepoSlug ([string]$r)
          if ($slug -and -not $seen.ContainsKey($slug.ToLowerInvariant())) {
            $seen[$slug.ToLowerInvariant()] = $true
            $allRepos.Add($slug)
          }
        }
        $script:State.repos = $trackedRepos
        $builds = New-Object System.Collections.Generic.List[hashtable]
        foreach ($repo in $allRepos) {
          $rk = $repo.ToLowerInvariant()
          foreach ($ni in @(Sync-SingleRepo -Repo $repo -Tok $tok -Targets $targets -WantApk ($trackedSet.ContainsKey($rk)) -WinListed ($winSet.ContainsKey($rk)) -WinCfg $script:WinConfig)) {
            $builds.Add($ni)
          }
        }
        $script:State.builds = $builds.ToArray()
        Save-BuildsState $script:State.builds
        $outN = @($script:State.builds | Where-Object { $_.status -eq "NEW" -or $_.status -eq "DIFF" }).Count
        $sameN = @($script:State.builds | Where-Object { $_.status -eq "SAME" }).Count
        $script:State.progressMax = [Math]::Max($allRepos.Count, 1)
        $script:State.progress = $script:State.progressMax
        $script:State.status = "Synced $($script:State.builds.Count) build item(s) | $sameN up to date | $outN ready to install"
        Send-Json $resp 200 (Get-PublicState)
      }
      elseif ($req.HttpMethod -eq "POST" -and $path -eq "/api/devices/disconnect") {
        $body = Read-JsonBody $req
        $ser = ([string]$body.serial).Trim()
        if (-not $ser) { throw "Missing device serial." }
        if ($ser -ne $WinDeviceSerial -and $script:State.adbPath -and ($ser -match ':\d+$' -or $ser -match '_adb-tls-connect\._tcp')) {
          [void](Invoke-Native $script:State.adbPath @("disconnect", $ser))
        }
        $script:HiddenDevices[$ser] = $true
        Save-JsonMap $HiddenDevicesFile $script:HiddenDevices
        $script:State.devices = @(Get-AllTargetDevices -Adb $script:State.adbPath)
        $script:State.status = "Removed $ser (click Show Hidden to restore)."
        Send-Json $resp 200 (Get-PublicState)
      }
      elseif ($req.HttpMethod -eq "POST" -and $path -eq "/api/devices/unhide") {
        $script:HiddenDevices = @{}
        Save-JsonMap $HiddenDevicesFile $script:HiddenDevices
        $script:State.devices = @(Get-AllTargetDevices -Adb $script:State.adbPath)
        $script:State.status = "Restored hidden devices. Found $($script:State.devices.Count) device(s)."
        Send-Json $resp 200 (Get-PublicState)
      }
      elseif ($req.HttpMethod -eq "POST" -and $path -eq "/api/install-all") {
        $body = Read-JsonBody $req
        $selSet = @{}
        if ($body.selectedSerials) { foreach ($s in $body.selectedSerials) { $selSet[[string]$s] = $true } }
        $script:State.adbPath = Find-Adb
        $script:State.devices = @(Get-AllTargetDevices -Adb $script:State.adbPath)
        $targets = @($script:State.devices | Where-Object { $selSet.ContainsKey($_.serial) })
        if ($targets.Count -eq 0) { throw "Check at least one target device first." }
        $adbTargets = @($targets | Where-Object { -not $_.isWindows })
        $winSelected = @($targets | Where-Object { $_.isWindows }).Count -gt 0
        if ($adbTargets.Count -gt 0 -and -not $script:State.adbPath -and -not $winSelected) {
          throw "adb.exe not found. Check This PC to deploy .exe builds or install Android SDK Platform Tools."
        }

        $ok = 0; $fail = 0; $firstErr = ""
        if ($winSelected) {
          $pendingExe = @($script:State.builds | Where-Object { $_.kind -eq "exe" -and ($_.status -eq "NEW" -or $_.status -eq "DIFF" -or $_.status -eq "FAILED") -and $_.stageDir -and (Test-Path $_.stageDir) })
          foreach ($item in $pendingExe) {
            $installDir = if ($item.installDir) { $item.installDir } else { Get-WinRepoInstallDir $item.repo }
            New-Item -ItemType Directory -Force -Path $installDir | Out-Null
            $srcExes = @(Get-ChildItem -Path $item.stageDir -File -Filter "*.exe" -ErrorAction SilentlyContinue)
            $itemErr = ""; $deferred = @()
            foreach ($ef in $srcExes) {
              $dest = Join-Path $installDir $ef.Name
              try { Copy-Item -Path $ef.FullName -Destination $dest -Force -ErrorAction Stop }
              catch {
                try {
                  Copy-Item -Path $ef.FullName -Destination "${dest}.new" -Force -ErrorAction Stop
                  $deferred += "$($ef.Name).new"
                } catch { $itemErr = "Could not copy $($ef.Name): $($_.Exception.Message)" }
              }
            }
            if ($itemErr) {
              $fail++; $item.status = "FAILED"; $item.detail = $itemErr
              if (-not $firstErr) { $firstErr = "$($item.repo) [EXE]: $itemErr" }
            } elseif ($deferred.Count -gt 0) {
              $ok++; $item.status = "DIFF"; $item.detail = "Saved $($deferred -join ', ') (close running app to finish)"
            } else {
              $ok++
              $script:InstalledDb["${WinDeviceSerial}|$($item.repo)"] = @{ kind = "exe"; run = $item.run; artId = $item.artId; sha = $item.sha; installDir = $installDir; exeCount = $srcExes.Count }
              Save-JsonMap $InstalledDbFile $script:InstalledDb
              $wcmp = Compare-WinBuild $item.repo $item.sha $srcExes.Count $true $item.run $script:InstalledDb
              $item.status = $wcmp.status; $item.detail = $wcmp.detail; $item.installedRun = $wcmp.installedRun
            }
          }
        }

        if ($adbTargets.Count -gt 0 -and $script:State.adbPath) {
          $pendingApk = @($script:State.builds | Where-Object { $_.kind -ne "exe" -and ($_.status -eq "NEW" -or $_.status -eq "DIFF" -or $_.status -eq "FAILED") -and $_.apkPath -and (Test-Path $_.apkPath) })
          foreach ($item in $pendingApk) {
            $itemErr = ""
            foreach ($d in $adbTargets) {
              # 1. Standard in-place overwrite (preserves all app data & token cache for both release and debug APKs).
              #    Do NOT pass -d initially because Android 10+ rejects -d on non-debuggable release APKs.
              $ir = Invoke-Native $script:State.adbPath @("-s", $d.serial, "install", "-r", "-t", $item.apkPath)
              $outText = ($ir.text | Out-String).Trim()
              $succeeded = ($ir.exitCode -eq 0 -and $outText -match '\bSuccess\b' -and $outText -notmatch 'Failure\s*\[')
              $reinstalledClean = $false
              # 2. Only retry in-place with -d if Android reported a version downgrade (preserves data for debuggable APKs).
              if (-not $succeeded -and $outText -match 'INSTALL_FAILED_VERSION_DOWNGRADE') {
                $ir = Invoke-Native $script:State.adbPath @("-s", $d.serial, "install", "-r", "-d", "-t", $item.apkPath)
                $outText = ($ir.text | Out-String).Trim()
                $succeeded = ($ir.exitCode -eq 0 -and $outText -match '\bSuccess\b' -and $outText -notmatch 'Failure\s*\[')
              }
              # 3. Last resort only when Android blocks in-place replacement due to signature/provider/non-debuggable downgrade conflict.
              if (-not $succeeded -and $outText -match 'INSTALL_FAILED_(UPDATE_INCOMPATIBLE|VERSION_DOWNGRADE|SHARED_USER_INCOMPATIBLE|CONFLICTING_PROVIDER|DUPLICATE_PERMISSION)') {
                $pkgToReplace = if ($item.pkg) { $item.pkg } else { Read-ApkPackageName $item.apkPath }
                if ($pkgToReplace) {
                  [void](Invoke-Native $script:State.adbPath @("-s", $d.serial, "uninstall", $pkgToReplace))
                  $ir = Invoke-Native $script:State.adbPath @("-s", $d.serial, "install", "-r", "-t", $item.apkPath)
                  $outText = ($ir.text | Out-String).Trim()
                  $succeeded = ($ir.exitCode -eq 0 -and $outText -match '\bSuccess\b' -and $outText -notmatch 'Failure\s*\[')
                  if ($succeeded) { $reinstalledClean = $true }
                }
              }
              if ($succeeded) {
                $ok++
                $rec = @{ pkg = $(if ($item.pkg) { $item.pkg } else { Read-ApkPackageName $item.apkPath }); run = $item.run; artId = $item.artId; sha = $item.sha; apkPath = $item.apkPath }
                $script:InstalledDb["$($d.serial)|$($item.repo)"] = $rec
                $script:InstalledDb[$item.repo] = $rec
                Save-JsonMap $InstalledDbFile $script:InstalledDb
                if ($reinstalledClean -and -not $firstErr) {
                  $firstErr = "$($item.repo): reinstalled after signing-key/version conflict"
                }
              } else {
                $fail++
                $reason = if ($outText -match 'Failure\s*\[([^\]]+)\]') { $matches[1] } elseif ($outText) { ($outText -split "`r?`n" | Where-Object { $_.Trim() } | Select-Object -Last 1).Trim() } else { "exit $($ir.exitCode)" }
                $itemErr = "Install failed on $($d.model): $reason"
                if (-not $firstErr) { $firstErr = "$($item.repo): $itemErr" }
              }
            }
            if ($itemErr) { $item.status = "FAILED"; $item.detail = $itemErr }
            else {
              $cmp = Compare-Build $item.repo $item.pkg $item.sha $item.run $script:State.adbPath $adbTargets $script:InstalledDb
              $item.status = $cmp.status; $item.detail = $cmp.detail; $item.installedRun = $cmp.installedRun
            }
          }
        }
        Save-BuildsState $script:State.builds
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
