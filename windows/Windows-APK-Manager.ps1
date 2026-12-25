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
  [string]$Device = "",
  [switch]$AutoInstall,
  [switch]$Headless,
  [switch]$NoPause
)

$ErrorActionPreference = "Stop"
$ProgressPreference = "SilentlyContinue"
trap {
  $errLine = if ($_.InvocationInfo -and $_.InvocationInfo.ScriptLineNumber) { "Line $($_.InvocationInfo.ScriptLineNumber): $($_.InvocationInfo.Line.Trim())" } else { "" }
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
    Set-Content -Path (Join-Path $logDir "last-error-desktop.log") -Value $logText -Encoding UTF8
  } catch {}
  if (-not $NoPause -and $Host.Name -eq "ConsoleHost" -and $env:ARCHIVE_WATCHER_NO_PAUSE -ne "1") {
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

#region Shared helpers (GitHub, repos.conf, APK, ADB)

function Format-WinArg([string]$Arg) {
  if ($null -eq $Arg -or $Arg.Length -eq 0) { return '""' }
  if ($Arg -notmatch '[\s"]') { return $Arg }
  $sb = New-Object System.Text.StringBuilder
  [void]$sb.Append('"')
  $bs = 0
  for ($i = 0; $i -lt $Arg.Length; $i++) {
    $c = $Arg[$i]
    if ($c -eq '\') {
      $bs++
    } elseif ($c -eq '"') {
      [void]$sb.Append('\', ($bs * 2 + 1))
      [void]$sb.Append('"')
      $bs = 0
    } else {
      if ($bs -gt 0) { [void]$sb.Append('\', $bs); $bs = 0 }
      [void]$sb.Append($c)
    }
  }
  if ($bs -gt 0) { [void]$sb.Append('\', ($bs * 2)) }
  [void]$sb.Append('"')
  return $sb.ToString()
}

function Invoke-Native([string]$Exe, [string[]]$CmdArgs, [int]$TimeoutMs = 15000) {
  $proc = $null
  try {
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $Exe
    $psi.Arguments = (@($CmdArgs | ForEach-Object { Format-WinArg ([string]$_) }) -join ' ')
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true
    $psi.RedirectStandardInput = $true
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true

    $proc = New-Object System.Diagnostics.Process
    $proc.StartInfo = $psi
    if (-not $proc.Start()) {
      return @{ lines = @("Failed to start $Exe"); text = "Failed to start $Exe"; exitCode = 1 }
    }
    try { $proc.StandardInput.Close() } catch {}
    $outTask = $proc.StandardOutput.ReadToEndAsync()
    $errTask = $proc.StandardError.ReadToEndAsync()

    $exited = $proc.WaitForExit($TimeoutMs)
    if (-not $exited) {
      try { $proc.Kill() } catch {}
      $sec = [Math]::Max([Math]::Round($TimeoutMs / 1000.0, 1), 1)
      $msg = "Timed out after ${sec}s running $Exe"
      return @{ lines = @($msg); text = $msg; exitCode = 124 }
    }
    # Bound pipe-drain wait so background child daemons (e.g. adb server) can never hang the caller.
    [void]$outTask.Wait(1500)
    [void]$errTask.Wait(1500)
    $stdout = if ($outTask.IsCompleted -and -not $outTask.IsFaulted -and $outTask.Result) { [string]$outTask.Result } else { "" }
    $stderr = if ($errTask.IsCompleted -and -not $errTask.IsFaulted -and $errTask.Result) { [string]$errTask.Result } else { "" }
    $combined = if ($stdout -and $stderr) { "$stdout`n$stderr" } elseif ($stdout) { $stdout } else { $stderr }
    $lines = if ($combined) { @($combined -split "`r?`n") } else { @() }
    return @{ lines = $lines; text = $combined; exitCode = $proc.ExitCode }
  } catch {
    return @{ lines = @("$($_.Exception.Message)"); text = "$($_.Exception.Message)"; exitCode = 1 }
  } finally {
    if ($null -ne $proc) {
      try { $proc.Dispose() } catch {}
    }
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
              targets      = @()
            })
          }
        }
      }
    } catch {}
  }
  return @{ builds = $items; savedAt = $savedAt }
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

function Get-TokenInfo([switch]$SkipGhCli) {
  if (Test-Path $TokenFile) {
    $fTok = Normalize-Token (Get-Content -Raw -Path $TokenFile)
    if (-not [string]::IsNullOrWhiteSpace($fTok)) { return @{ token = $fTok; source = "saved token" } }
  }
  $t = Normalize-Token $env:GITHUB_TOKEN
  if (-not [string]::IsNullOrWhiteSpace($t)) { return @{ token = $t; source = "GITHUB_TOKEN env" } }
  if (-not $SkipGhCli -and (Get-Command gh -ErrorAction SilentlyContinue)) {
    try {
      $r = Invoke-Native "gh" @("auth", "token") 4000; $ghTok = if ($r.exitCode -eq 0) { Normalize-Token $r.text } else { "" }
      if (-not [string]::IsNullOrWhiteSpace($ghTok)) { return @{ token = $ghTok; source = "gh CLI" } }
    } catch {}
  }
  return @{ token = ""; source = "" }
}

function Read-SavedToken([switch]$SkipGhCli) {
  return (Get-TokenInfo -SkipGhCli:$SkipGhCli).token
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
    "Accept"               = "application/vnd.github+json"
    "Authorization"        = "Bearer $Token"
    "Cache-Control"        = "no-cache"
    "X-GitHub-Api-Version" = "2022-11-28"
    "User-Agent"           = "ArchiveWatcher-Windows/1.2"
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
  $lines = (Invoke-Native $Adb @("devices", "-l") 8000).lines
  foreach ($l in $lines) {
    if ($l -match '^(\S+)\s+device\b(.*)$') {
      $serial = $matches[1]
      $meta = $matches[2]
      $model = ""
      if ($meta -match 'model:(\S+)') { $model = ($matches[1] -replace '_', ' ') }
      $hwSerial = ""; $bootSerial = ""; $abi = ""
      $propLines = (Invoke-Native $Adb @("-s", $serial, "shell", 'echo HW=$(getprop ro.serialno); echo BHW=$(getprop ro.boot.serialno); echo ABI=$(getprop ro.product.cpu.abi); echo MOD=$(getprop ro.product.model)') 6000).lines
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
  $payload = @{
    autoDetect = $AutoDetect
    repos      = $clean.ToArray()
  }
  Save-JsonMap $WinReposFile $payload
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
    label     = "This PC ($pcName) [Windows] | $WinDeviceSerial ($arch)"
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

function Get-FileSha256Lower([string]$Path) {
  return (Get-FileHash -Algorithm SHA256 -Path $Path).Hash.ToLowerInvariant()
}

function Get-WinRepoInstallDir([string]$Repo) {
  $safe = $Repo -replace '[/\\:]', '_'
  return Join-Path $WinAppsDir $safe
}

function Get-FolderExeDigest([string]$Folder, [switch]$Recurse) {
  if (-not $Folder -or -not (Test-Path $Folder)) {
    return @{ files = @(); sha = "" }
  }
  $exes = if ($Recurse) {
    @(Get-ChildItem -Path $Folder -Recurse -File -Filter "*.exe" -ErrorAction SilentlyContinue | Sort-Object Name)
  } else {
    @(Get-ChildItem -Path $Folder -File -Filter "*.exe" -ErrorAction SilentlyContinue | Sort-Object Name)
  }
  if ($exes.Count -eq 0) {
    return @{ files = @(); sha = "" }
  }
  if ($exes.Count -eq 1) {
    return @{ files = $exes; sha = (Get-FileSha256Lower $exes[0].FullName) }
  }
  $lines = @($exes | ForEach-Object { "$($_.Name.ToLowerInvariant()):$(Get-FileSha256Lower $_.FullName)" })
  $joined = $lines -join "`n"
  $bytes = [Text.Encoding]::UTF8.GetBytes($joined)
  $shaObj = [System.Security.Cryptography.SHA256]::Create()
  try {
    $hashBytes = $shaObj.ComputeHash($bytes)
    $hex = -join ($hashBytes | ForEach-Object { $_.ToString("x2") })
    return @{ files = $exes; sha = $hex }
  } finally {
    $shaObj.Dispose()
  }
}

function Score-Artifact([string]$Name, [string]$RepoSlug) {
  $n = $Name.ToLowerInvariant()
  if ($n -match 'log|report|result|coverage|metadata|surefire|lint|checkstyle|jacoco|cache|gradle|trace|bundle-tool|mapping|symbol|proguard|javadoc|doc|source|src|pdb') {
    return 0
  }
  if ($n -match '\.(txt|json|xml|md)$') { return 0 }
  if (-not $n.EndsWith(".apk") -and ($n -match '\.(exe|msi|msix|bat|cmd|ps1|dmg|pkg|ipa|deb|rpm|appimage|nupkg)$|(?:^|[^a-z0-9])(exe|exes|executable|executables|windows|win32|win64|winx64|winx86|winarm|desktop|macos|darwin|osx|linux|ubuntu|ios)(?:$|[^a-z0-9])|win[-_ ]?(x64|x86|arm|64|32)')) {
    return 0
  }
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

function Score-WinArtifact([string]$Name, [string]$RepoSlug) {
  $n = $Name.ToLowerInvariant()
  if ($n -match 'log|report|result|coverage|metadata|surefire|lint|checkstyle|jacoco|cache|gradle|trace|bundle-tool|mapping|symbol|proguard|javadoc|doc|source|src|pdb') {
    return 0
  }
  if ($n -match '\.(txt|json|xml|md|apk|aab|msi|msix|dmg|pkg|ipa|deb|rpm|appimage|nupkg)$') { return 0 }
  if ($n -match '(?:^|[^a-z0-9])(apk|aab|android|macos|darwin|osx|linux|ubuntu|ios|msi|msix|nupkg|dmg|ipa|deb|rpm|appimage)(?:$|[^a-z0-9])') {
    return 0
  }
  $score = 0
  if ($n.EndsWith(".exe")) { $score += 120 }
  elseif ($n -match '(?:^|[^a-z0-9])(exe|exes|executable|executables)(?:$|[^a-z0-9])') { $score += 75 }
  if ($n.Contains("windows")) { $score += 85 }
  if ($n.Contains("executables")) { $score += 75 }
  if ($n -match 'win64|win32|win[-_ ]?x64|win[-_ ]?arm') { $score += 60 }
  if ($n -match '\bwin\b') { $score += 45 }
  if ($n.Contains("desktop")) { $score += 40 }
  if ($n -match 'installer|setup|portable') { $score += 35 }
  if ($score -gt 0) {
    $repoShort = (($RepoSlug -split '/')[-1].ToLowerInvariant()) -replace '[^a-z0-9]', ''
    $normName = $n -replace '[^a-z0-9]', ''
    if ($repoShort -and $normName.Contains($repoShort)) { $score += 25 }
  }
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

function Get-DevicePackageInfo([string]$Adb, [string]$Serial, [string]$Pkg) {
  $res = @{ installed = $false; sha = ""; versionCode = 0 }
  if (-not $Adb -or -not $Serial -or -not $Pkg) { return $res }
  if ($Pkg -notmatch '^[A-Za-z0-9_.]+$') { return $res }
  $cmd = 'p=$(pm path ' + $Pkg + ' 2>/dev/null | sed -n ''s/^package://p'' | head -n 1); if [ -n "$p" ]; then echo INSTALLED=1; sha256sum "$p" 2>/dev/null; dumpsys package ' + $Pkg + ' 2>/dev/null | grep -m 1 ''versionCode=''; fi'
  $out = (Invoke-Native $Adb @("-s", $Serial, "shell", $cmd) 8000).text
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

function Get-KnownApkPackageForRepo([string]$Repo, [hashtable]$InstalledDb, [hashtable]$ArtifactCache) {
  if ($InstalledDb) {
    if ($InstalledDb.ContainsKey($Repo) -and $InstalledDb[$Repo].pkg) { return [string]$InstalledDb[$Repo].pkg }
    $suffix = "|$Repo"
    foreach ($k in $InstalledDb.Keys) {
      if ($k.EndsWith($suffix, [System.StringComparison]::OrdinalIgnoreCase) -and $InstalledDb[$k].pkg) {
        return [string]$InstalledDb[$k].pkg
      }
    }
  }
  if ($ArtifactCache) {
    $prefix = "$Repo|"
    foreach ($k in $ArtifactCache.Keys) {
      if ($k.StartsWith($prefix, [System.StringComparison]::OrdinalIgnoreCase) -and -not $k.StartsWith("$Repo|win|", [System.StringComparison]::OrdinalIgnoreCase) -and $ArtifactCache[$k].pkg) {
        return [string]$ArtifactCache[$k].pkg
      }
    }
  }
  return ""
}

function Resolve-InstalledApkRun([string]$Repo, [string]$Pkg, [string]$LatestSha, [string]$LatestRun, [string]$Adb, $TargetDevices, [hashtable]$InstalledDb) {
  if ($null -eq $TargetDevices -or $TargetDevices.Count -eq 0) {
    $rec = if ($InstalledDb -and $InstalledDb.ContainsKey($Repo)) { $InstalledDb[$Repo] } else { $null }
    if ($rec -and $rec.run) { return [string]$rec.run }
    return "None"
  }
  $labels = New-Object System.Collections.Generic.List[string]
  foreach ($dev in $TargetDevices) {
    $serial = $dev.serial
    $devKey = "${serial}|${Repo}"
    $rec = if ($InstalledDb -and $InstalledDb.ContainsKey($devKey)) { $InstalledDb[$devKey] } elseif ($InstalledDb -and $InstalledDb.ContainsKey($Repo)) { $InstalledDb[$Repo] } else { $null }
    $info = Get-DevicePackageInfo -Adb $Adb -Serial $serial -Pkg $Pkg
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

function Resolve-InstalledWinRun([string]$Repo, [string]$LatestExeSha, [string]$LatestRun, [hashtable]$InstalledDb) {
  $installDir = Get-WinRepoInstallDir $Repo
  $installed = Get-FolderExeDigest -Folder $installDir
  if ($installed.files.Count -eq 0) { return "None" }
  if ($LatestExeSha -and $installed.sha -eq $LatestExeSha -and $LatestRun) { return $LatestRun }
  $wk = "${WinDeviceSerial}|${Repo}"
  $rec = if ($InstalledDb -and $InstalledDb.ContainsKey($wk)) { $InstalledDb[$wk] } else { $null }
  if ($rec -and $rec.sha -and $rec.sha -eq $installed.sha -and $rec.run) { return [string]$rec.run }
  return "Installed"
}

function Format-RunCompare([string]$InstalledRun, [string]$LatestRun, [string]$Status) {
  $inst = if ($InstalledRun) { $InstalledRun.Trim() } else { "" }
  $lat = if ($LatestRun) { $LatestRun.Trim() } else { "" }
  if (-not $inst -and -not $lat) { return "-" }
  if (-not $lat) { return $inst }
  if ($Status -eq "SAME") { return "$lat = $lat" }
  if (-not $inst -or $inst -eq "None") { return "None -> $lat" }
  $inNum = 0; $laNum = 0
  $hasIn = ($inst -match '^#?(\d+)$')
  if ($hasIn) { $inNum = [int]$matches[1] }
  $hasLa = ($lat -match '^#?(\d+)$')
  if ($hasLa) { $laNum = [int]$matches[1] }
  if ($hasIn -and $hasLa) {
    $diff = $laNum - $inNum
    if ($diff -gt 0) { return "#$inNum -> #$laNum (+$diff)" }
    if ($diff -eq 0) { return "#$inNum -> #$laNum" }
    return "#$inNum -> #$laNum ($diff)"
  }
  return "$inst -> $lat"
}

function Load-RepoList([string]$Token) {
  $baseScriptRoot = if ($PSScriptRoot) { $PSScriptRoot } elseif ($script:ScriptRootDir) { $script:ScriptRootDir } else { "" }
  $localCandidates = @($ReposFile)
  if ($baseScriptRoot) {
    $localCandidates += (Join-Path $baseScriptRoot "repos.conf")
    $localCandidates += (Join-Path $baseScriptRoot "..\repos.conf")
  }
  if ($env:ARCHIVE_WATCHER_EXE_DIR) {
    $localCandidates += (Join-Path $env:ARCHIVE_WATCHER_EXE_DIR "repos.conf")
    $localCandidates += (Join-Path $env:ARCHIVE_WATCHER_EXE_DIR "..\repos.conf")
  }
  foreach ($p in $localCandidates) {
    if ($p -and (Test-Path $p)) {
      $parsed = Parse-ReposConf (Get-Content -Raw -Path $p)
      if ($parsed.Count -gt 0) {
        return @{ repos = $parsed; source = $p }
      }
    }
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
    [string]$LatestRun = "",
    [string]$Adb,
    $TargetDevices,
    [hashtable]$InstalledDb
  )
  if ($null -eq $TargetDevices -or $TargetDevices.Count -eq 0) {
    $rec = if ($InstalledDb.ContainsKey($Repo)) { $InstalledDb[$Repo] } else { $null }
    $lastSha = if ($rec -and $rec.sha) { $rec.sha } else { "" }
    $instRun = if ($rec -and $rec.run) { [string]$rec.run } else { "None" }
    if ($lastSha -and $lastSha -eq $ApkSha) {
      $matchedRun = if ($LatestRun) { $LatestRun } else { $instRun }
      return @{ status = "SAME"; detail = "Matches cached SHA ($($ApkSha.Substring(0,8)))"; targets = @(); installedRun = $matchedRun }
    }
    return @{ status = "NEW"; detail = "Ready ($($ApkSha.Substring(0,8))) | select device"; targets = @(); installedRun = $instRun }
  }

  $needed = New-Object System.Collections.Generic.List[hashtable]
  $labels = New-Object System.Collections.Generic.List[string]
  $sameCount = 0
  foreach ($dev in $TargetDevices) {
    $serial = $dev.serial
    $info = Get-DevicePackageInfo -Adb $Adb -Serial $serial -Pkg $Pkg
    $devSha = $info.sha
    $devKey = "${serial}|${Repo}"
    $rec = if ($InstalledDb.ContainsKey($devKey)) { $InstalledDb[$devKey] } elseif ($InstalledDb.ContainsKey($Repo)) { $InstalledDb[$Repo] } else { $null }
    $lastSha = if ($rec -and $rec.sha) { $rec.sha } else { "" }
    $devLbl = "None"
    if ($devSha) {
      if ($devSha -eq $ApkSha) {
        $sameCount++
        $devLbl = if ($LatestRun) { $LatestRun } elseif ($rec -and $rec.run) { [string]$rec.run } else { "Installed" }
      } else {
        $needed.Add($dev)
        if ($rec -and $rec.sha -and $rec.sha -eq $devSha -and $rec.run) { $devLbl = [string]$rec.run }
        elseif ($info.versionCode -gt 1) { $devLbl = "#$($info.versionCode)" }
        else { $devLbl = "Installed" }
      }
    } elseif ($info.installed) {
      $needed.Add($dev)
      if ($info.versionCode -gt 1) { $devLbl = "#$($info.versionCode)" }
      elseif ($rec -and $rec.run) { $devLbl = [string]$rec.run }
      else { $devLbl = "Installed" }
    } elseif ($lastSha -and $lastSha -eq $ApkSha -and -not $Pkg) {
      $sameCount++
      $devLbl = if ($LatestRun) { $LatestRun } elseif ($rec -and $rec.run) { [string]$rec.run } else { "Installed" }
    } else {
      $needed.Add($dev)
      $devLbl = "None"
    }
    if (-not $labels.Contains($devLbl)) { $labels.Add($devLbl) }
  }

  $instSummary = if ($labels.Count -eq 0) { "None" } elseif ($labels.Count -eq 1) { $labels[0] } else { (($labels | Select-Object -First 2) -join ", ") }
  if ($needed.Count -eq 0) {
    return @{ status = "SAME"; detail = "Matches all $sameCount selected device(s)"; targets = @(); installedRun = $(if ($LatestRun) { $LatestRun } else { $instSummary }) }
  }
  $anyInstalled = ($sameCount -gt 0) -or (@($labels | Where-Object { $_ -ne "None" }).Count -gt 0)
  $tag = if ($anyInstalled) { "DIFF" } else { "NEW" }
  $detail = "$($needed.Count)/$($TargetDevices.Count) device(s) need update ($($ApkSha.Substring(0,8)))"
  return @{ status = $tag; detail = $detail; targets = $needed.ToArray(); installedRun = $instSummary }
}

function Compare-WinBuildWithDevice {
  param(
    [string]$Repo,
    [string]$ExeSha,
    [int]$ExeCount,
    [bool]$WinSelected,
    [string]$LatestRun = "",
    [hashtable]$InstalledDb = $null
  )
  $installDir = Get-WinRepoInstallDir $Repo
  $installed = Get-FolderExeDigest -Folder $installDir
  $shortSha = if ($ExeSha.Length -ge 8) { $ExeSha.Substring(0, 8) } else { $ExeSha }
  $countNote = if ($ExeCount -gt 1) { "$ExeCount exes" } else { "1 exe" }
  $instRun = Resolve-InstalledWinRun -Repo $Repo -LatestExeSha $ExeSha -LatestRun $LatestRun -InstalledDb $InstalledDb
  if ($installed.files.Count -gt 0 -and $installed.sha -eq $ExeSha) {
    return @{ status = "SAME"; detail = "Installed on This PC ($countNote, $shortSha)"; installDir = $installDir; installedRun = $(if ($LatestRun) { $LatestRun } else { $instRun }) }
  }
  if ($installed.files.Count -gt 0) {
    $note = if ($WinSelected) { "Update ready for This PC" } else { "Update ready | check This PC" }
    return @{ status = "DIFF"; detail = "$note ($countNote, $shortSha)"; installDir = $installDir; installedRun = $instRun }
  }
  $note = if ($WinSelected) { "Ready for This PC" } else { "Ready | check This PC" }
  return @{ status = "NEW"; detail = "$note ($countNote, $shortSha)"; installDir = $installDir; installedRun = "None" }
}

function Sync-BuildsData {
  param(
    [string]$Token,
    [string[]]$Repos,
    [string]$Adb,
    $TargetDevices,
    [hashtable]$InstalledDb,
    [hashtable]$ArtifactCache,
    $WinConfig = $null,
    [scriptblock]$OnProgress
  )
  $results = New-Object System.Collections.Generic.List[hashtable]
  if ($null -eq $WinConfig) { $WinConfig = Load-WinReposConfig }
  $winRepoSet = @{}
  foreach ($wr in @($WinConfig.repos)) {
    if ($wr) { $winRepoSet[$wr.ToLowerInvariant()] = $true }
  }
  $trackedSet = @{}
  foreach ($tr in @($Repos)) {
    if ($tr) { $trackedSet[$tr.ToLowerInvariant()] = $true }
  }
  $allRepos = New-Object System.Collections.Generic.List[string]
  $seenAll = @{}
  foreach ($r in @(@($Repos) + @($WinConfig.repos))) {
    $slug = Extract-RepoSlug ([string]$r)
    if ($slug -and -not $seenAll.ContainsKey($slug.ToLowerInvariant())) {
      $seenAll[$slug.ToLowerInvariant()] = $true
      $allRepos.Add($slug)
    }
  }

  $targetArr = @($TargetDevices | Where-Object { $null -ne $_ -and $_ -is [System.Collections.IDictionary] })
  $adbTargets = @($targetArr | Where-Object { -not $_.isWindows })
  $winSelected = @($targetArr | Where-Object { $_.isWindows }).Count -gt 0

  $preferredAbi = ""
  if ($adbTargets.Count -gt 0 -and $adbTargets[0].abi) {
    $preferredAbi = $adbTargets[0].abi
  }

  for ($i = 0; $i -lt $allRepos.Count; $i++) {
    $repo = $allRepos[$i]
    $repoKey = $repo.ToLowerInvariant()
    $wantApk = ($adbTargets.Count -gt 0) -and $trackedSet.ContainsKey($repoKey)
    $winListed = $winRepoSet.ContainsKey($repoKey)
    $wantWin = $winSelected -and ($winListed -or $WinConfig.autoDetect)
    if ($OnProgress) { & $OnProgress "Checking ($($i + 1)/$($allRepos.Count)): $repo" ($i) ($allRepos.Count) }
    if (-not $wantApk -and -not $wantWin) { continue }

    $knownPkg = Get-KnownApkPackageForRepo -Repo $repo -InstalledDb $InstalledDb -ArtifactCache $ArtifactCache
    $entry = @{
      repo         = $repo
      kind         = "apk"
      run          = ""
      installedRun = ""
      status       = "IDLE"
      detail       = ""
      pkg          = $knownPkg
      sha          = ""
      artId        = ""
      apkPath      = ""
      stageDir     = ""
      installDir   = ""
      exeCount     = 0
      targets      = @()
    }
    $runs = $null
    try {
      $runs = Invoke-GitHubApi -PathOrUrl "/repos/$repo/actions/runs?per_page=30" -Token $Token
    } catch {
      if ($wantApk) {
        $entry.installedRun = Resolve-InstalledApkRun -Repo $repo -Pkg $knownPkg -LatestSha "" -LatestRun "" -Adb $Adb -TargetDevices $adbTargets -InstalledDb $InstalledDb
        $entry.status = "FAILED"
        $entry.detail = "Could not fetch workflow runs"
        $results.Add($entry)
      } elseif ($wantWin -and $winListed) {
        $winInstRun = Resolve-InstalledWinRun -Repo $repo -LatestExeSha "" -LatestRun "" -InstalledDb $InstalledDb
        $results.Add(@{
          repo = $repo; kind = "exe"; run = ""; installedRun = $winInstRun; status = "FAILED"; detail = "Could not fetch workflow runs";
          pkg = ""; sha = ""; artId = ""; apkPath = ""; stageDir = ""; installDir = (Get-WinRepoInstallDir $repo); exeCount = 0; targets = @()
        })
      }
      continue
    }
    $allRuns = @($runs.workflow_runs | Where-Object { $null -ne $_ })
    if ($allRuns.Count -eq 0) {
      if ($wantApk) {
        $entry.installedRun = Resolve-InstalledApkRun -Repo $repo -Pkg $knownPkg -LatestSha "" -LatestRun "" -Adb $Adb -TargetDevices $adbTargets -InstalledDb $InstalledDb
        $entry.status = "IDLE"
        $entry.detail = "No workflow runs"
        $results.Add($entry)
      } elseif ($wantWin -and $winListed) {
        $winInstRun = Resolve-InstalledWinRun -Repo $repo -LatestExeSha "" -LatestRun "" -InstalledDb $InstalledDb
        $results.Add(@{
          repo = $repo; kind = "exe"; run = ""; installedRun = $winInstRun; status = "IDLE"; detail = "No workflow runs";
          pkg = ""; sha = ""; artId = ""; apkPath = ""; stageDir = ""; installDir = (Get-WinRepoInstallDir $repo); exeCount = 0; targets = @()
        })
      }
      continue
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

    # --- Android APK entry ---
    if ($wantApk) {
      $orderedApk = New-Object System.Collections.Generic.List[object]
      $apkFallback = New-Object System.Collections.Generic.List[object]
      foreach ($k in $wfOrder) {
        $runsArr = @($wfGroups[$k].ToArray())
        if ($runsArr.Count -eq 0) { continue }
        $desc = "$($runsArr[0].name) $($runsArr[0].path)".ToLowerInvariant()
        $isAndWf = ($desc -match '(?:^|[^a-z0-9])(android|apk)(?:$|[^a-z0-9])')
        $isNonAndWf = (-not $isAndWf) -and ($desc -match '(?:^|[^a-z0-9])(windows|win32|win64|winx64|winx86|winarm|exe|exes|executable|executables|desktop|macos|darwin|osx|linux|ubuntu|ios|pages[-_ ]?build[-_ ]?deployment|codeql|dependabot)(?:$|[^a-z0-9])')
        if (-not $isNonAndWf) {
          $wrap = @{ runs = $runsArr; isAndroid = $isAndWf }
          if ($isAndWf) { $orderedApk.Add($wrap) } else { $apkFallback.Add($wrap) }
        }
      }
      foreach ($fb in $apkFallback) { $orderedApk.Add($fb) }
      if ($orderedApk.Count -eq 0) {
        $entry.detail = "No Android APK workflow"
        $results.Add($entry)
      } else {
        $chosenGroup = $null
        foreach ($grp in $orderedApk) {
          $passRuns = @($grp.runs | Where-Object { $_.status -eq "completed" -and $_.conclusion -eq "success" } | Select-Object -First 2)
          foreach ($pr in $passRuns) {
            $rid = "$($pr.id)"
            if (-not $artsByRunId.ContainsKey($rid)) {
              try { $artsByRunId[$rid] = Invoke-GitHubApi -PathOrUrl "/repos/$repo/actions/runs/$rid/artifacts?per_page=30" -Token $Token }
              catch { $artsByRunId[$rid] = $null }
            }
            $ar = $artsByRunId[$rid]
            if ($null -ne $ar -and $null -ne $ar.artifacts) {
              $sc = @($ar.artifacts | Where-Object { -not $_.expired } | ForEach-Object { [pscustomobject]@{ art = $_; score = (Score-Artifact $_.name $repo) } } | Where-Object { $_.score -gt 0 })
              if ($sc.Count -gt 0) { $chosenGroup = $grp; break }
            }
          }
          if ($null -ne $chosenGroup) { break }
        }
        if ($null -eq $chosenGroup) { $chosenGroup = $orderedApk[0] }
        $activeAndroid = $null
        foreach ($grp in $orderedApk) {
          if ($grp.isAndroid -and $grp.runs[0].status -ne "completed") {
            $activeAndroid = $grp.runs[0]; break
          }
        }
        $apkLatest = if ($null -ne $activeAndroid) { $activeAndroid } else { $chosenGroup.runs[0] }
        $entry.run = "#$($apkLatest.run_number)"
        if ($apkLatest.status -ne "completed") {
          $entry.installedRun = Resolve-InstalledApkRun -Repo $repo -Pkg $knownPkg -LatestSha "" -LatestRun $entry.run -Adb $Adb -TargetDevices $adbTargets -InstalledDb $InstalledDb
          $entry.status = "BUILDING"
          $entry.detail = "$($apkLatest.head_branch) | $($apkLatest.status) (downloads paused)"
          $results.Add($entry)
        } elseif ($apkLatest.conclusion -ne "success") {
          $entry.installedRun = Resolve-InstalledApkRun -Repo $repo -Pkg $knownPkg -LatestSha "" -LatestRun $entry.run -Adb $Adb -TargetDevices $adbTargets -InstalledDb $InstalledDb
          $entry.status = "FAILED"
          $entry.detail = "$($apkLatest.head_branch) | $($apkLatest.conclusion)"
          $results.Add($entry)
        } else {
          $chosenApkRun = $null; $chosenApkArt = $null
          foreach ($cand in @($chosenGroup.runs | Where-Object { $_.status -eq "completed" -and $_.conclusion -eq "success" })) {
            $rid = "$($cand.id)"
            if (-not $artsByRunId.ContainsKey($rid)) {
              try { $artsByRunId[$rid] = Invoke-GitHubApi -PathOrUrl "/repos/$repo/actions/runs/$rid/artifacts?per_page=30" -Token $Token }
              catch { $artsByRunId[$rid] = $null }
            }
            $ar = $artsByRunId[$rid]
            if ($null -eq $ar -or $null -eq $ar.artifacts) { continue }
            $scoredApk = @(
              $ar.artifacts | Where-Object { -not $_.expired } |
                ForEach-Object { [pscustomobject]@{ art = $_; score = (Score-Artifact $_.name $repo) } } |
                Where-Object { $_.score -gt 0 } |
                Sort-Object -Property score -Descending
            )
            if ($scoredApk.Count -gt 0) { $chosenApkRun = $cand; $chosenApkArt = $scoredApk[0].art; break }
          }
          if ($null -eq $chosenApkArt) {
            $entry.installedRun = Resolve-InstalledApkRun -Repo $repo -Pkg $knownPkg -LatestSha "" -LatestRun $entry.run -Adb $Adb -TargetDevices $adbTargets -InstalledDb $InstalledDb
            $entry.detail = "No active APK artifact"
            $results.Add($entry)
          } else {
            $entry.run = "#$($chosenApkRun.run_number)"
            $entry.artId = "$($chosenApkArt.id)"
            $cacheKey = "$repo|$($chosenApkArt.id)"
            $apkPath = ""; $apkSha = ""; $pkgName = ""
            if ($ArtifactCache.ContainsKey($cacheKey)) {
              $c = $ArtifactCache[$cacheKey]
              if ($c.apkPath -and (Test-Path $c.apkPath)) {
                $apkPath = $c.apkPath; $apkSha = $c.sha; $pkgName = $c.pkg
              }
            }
            $apkFailed = $false
            if (-not $apkPath) {
              if ($OnProgress) { & $OnProgress "Downloading $($chosenApkArt.name) ($repo)..." ($i) ($allRepos.Count) }
              $tmpDir = Join-Path $CacheDir ("tmp_" + [Guid]::NewGuid().ToString("N"))
              $zipPath = Join-Path $tmpDir "artifact.zip"
              New-Item -ItemType Directory -Force -Path $tmpDir | Out-Null
              try {
                Invoke-WebRequest -Uri $chosenApkArt.archive_download_url -TimeoutSec 90 -Headers @{
                  "Accept"        = "application/vnd.github+json"
                  "Authorization" = "Bearer $Token"
                  "User-Agent"    = "ArchiveWatcher-Windows/1.2"
                } -OutFile $zipPath -UseBasicParsing
                $extractDir = Join-Path $tmpDir "out"
                [System.IO.Compression.ZipFile]::ExtractToDirectory($zipPath, $extractDir)
                $bestApk = Pick-BestApk -Folder $extractDir -Abi $preferredAbi
                if ($bestApk) {
                  $safeRepo = $repo -replace '[/\\:]', '_'
                  $apkName = "${safeRepo}_r$($chosenApkRun.run_number)_a$($chosenApkArt.id)_$([IO.Path]::GetFileName($bestApk))"
                  $apkPath = Join-Path $OutDir $apkName
                  Copy-Item -Path $bestApk -Destination $apkPath -Force
                  $apkSha = Get-FileSha256Lower $apkPath
                  $pkgName = Read-ApkPackageName $apkPath
                  $ArtifactCache[$cacheKey] = @{ apkPath = $apkPath; sha = $apkSha; pkg = $pkgName }
                  Save-JsonMap $ArtifactCacheFile $ArtifactCache
                }
              } catch {
                $entry.status = "FAILED"
                $entry.detail = "APK download failed"
                $apkFailed = $true
              } finally {
                Remove-Item -Path $tmpDir -Recurse -Force -ErrorAction SilentlyContinue
              }
            }
            if (-not $apkFailed) {
              if (-not $apkPath -or -not (Test-Path $apkPath)) {
                $entry.installedRun = Resolve-InstalledApkRun -Repo $repo -Pkg $knownPkg -LatestSha "" -LatestRun $entry.run -Adb $Adb -TargetDevices $adbTargets -InstalledDb $InstalledDb
                $entry.detail = "No .apk inside artifact"
              } else {
                if (-not $pkgName) { $pkgName = Read-ApkPackageName $apkPath }
                $entry.apkPath = $apkPath
                $entry.sha = $apkSha
                $entry.pkg = $pkgName
                $cmp = Compare-BuildWithDevices -Repo $repo -Pkg $pkgName -ApkSha $apkSha -LatestRun $entry.run -Adb $Adb -TargetDevices $adbTargets -InstalledDb $InstalledDb
                $entry.status = $cmp.status
                $entry.detail = $cmp.detail
                $entry.targets = $cmp.targets
                $entry.installedRun = $cmp.installedRun
              }
            } else {
              $entry.installedRun = Resolve-InstalledApkRun -Repo $repo -Pkg $knownPkg -LatestSha "" -LatestRun $entry.run -Adb $Adb -TargetDevices $adbTargets -InstalledDb $InstalledDb
            }
            $results.Add($entry)
          }
        }
      }
    }

    # --- Windows EXE entry ---
    if ($wantWin) {
      $installDir = Get-WinRepoInstallDir $repo
      $orderedWin = New-Object System.Collections.Generic.List[object]
      $winFallback = New-Object System.Collections.Generic.List[object]
      foreach ($k in $wfOrder) {
        $runsArr = @($wfGroups[$k].ToArray())
        if ($runsArr.Count -eq 0) { continue }
        $desc = "$($runsArr[0].name) $($runsArr[0].path)".ToLowerInvariant()
        $isWinWf = ($desc -notmatch '(?:^|[^a-z0-9])(android|apk|aab|macos|darwin|osx|linux|ubuntu|ios)(?:$|[^a-z0-9])') -and ($desc -match '(?:^|[^a-z0-9])(windows|win32|win64|winx64|winx86|winarm|exe|exes|executable|executables|desktop)(?:$|[^a-z0-9])')
        $isNonWinWf = (-not $isWinWf) -and ($desc -match '(?:^|[^a-z0-9])(android|apk|aab|macos|darwin|osx|linux|ubuntu|ios|pages[-_ ]?build[-_ ]?deployment|codeql|dependabot)(?:$|[^a-z0-9])')
        if (-not $isNonWinWf) {
          $wrap = @{ runs = $runsArr; isWindows = $isWinWf }
          if ($isWinWf) { $orderedWin.Add($wrap) } else { $winFallback.Add($wrap) }
        }
      }
      foreach ($fb in $winFallback) { $orderedWin.Add($fb) }
      $chosenWinGroup = $null
      foreach ($grp in $orderedWin) {
        $passRuns = @($grp.runs | Where-Object { $_.status -eq "completed" -and $_.conclusion -eq "success" } | Select-Object -First 2)
        foreach ($pr in $passRuns) {
          $rid = "$($pr.id)"
          if (-not $artsByRunId.ContainsKey($rid)) {
            try { $artsByRunId[$rid] = Invoke-GitHubApi -PathOrUrl "/repos/$repo/actions/runs/$rid/artifacts?per_page=30" -Token $Token }
            catch { $artsByRunId[$rid] = $null }
          }
          $ar = $artsByRunId[$rid]
          if ($null -ne $ar -and $null -ne $ar.artifacts) {
            $sc = @($ar.artifacts | Where-Object { -not $_.expired } | ForEach-Object { [pscustomobject]@{ art = $_; score = (Score-WinArtifact $_.name $repo) } } | Where-Object { $_.score -gt 0 })
            if ($sc.Count -gt 0) { $chosenWinGroup = $grp; break }
          }
        }
        if ($null -ne $chosenWinGroup) { break }
      }
      if ($null -eq $chosenWinGroup) {
        foreach ($grp in $orderedWin) {
          if ($grp.isWindows) { $chosenWinGroup = $grp; break }
        }
      }
      $activeWin = $null
      foreach ($grp in $orderedWin) {
        if ($grp.isWindows -and $grp.runs[0].status -ne "completed") { $activeWin = $grp.runs[0]; break }
      }
      if ($null -eq $chosenWinGroup -and $null -eq $activeWin) {
        if ($winListed) {
          $winInstRun = Resolve-InstalledWinRun -Repo $repo -LatestExeSha "" -LatestRun "" -InstalledDb $InstalledDb
          $results.Add(@{
            repo = $repo; kind = "exe"; run = ""; installedRun = $winInstRun; status = "IDLE"; detail = "No active .exe workflow";
            pkg = ""; sha = ""; artId = ""; apkPath = ""; stageDir = ""; installDir = $installDir; exeCount = 0; targets = @()
          })
        }
      } else {
        $winLatest = if ($null -ne $activeWin) { $activeWin } else { $chosenWinGroup.runs[0] }
        $winLatestRun = "#$($winLatest.run_number)"
        if ($winLatest.status -ne "completed") {
          $winInstRun = Resolve-InstalledWinRun -Repo $repo -LatestExeSha "" -LatestRun $winLatestRun -InstalledDb $InstalledDb
          $results.Add(@{
            repo = $repo; kind = "exe"; run = $winLatestRun; installedRun = $winInstRun; status = "BUILDING"; detail = "$($winLatest.head_branch) | $($winLatest.status) (downloads paused)";
            pkg = ""; sha = ""; artId = ""; apkPath = ""; stageDir = ""; installDir = $installDir; exeCount = 0; targets = @()
          })
        } elseif ($winLatest.conclusion -ne "success") {
          $winInstRun = Resolve-InstalledWinRun -Repo $repo -LatestExeSha "" -LatestRun $winLatestRun -InstalledDb $InstalledDb
          $results.Add(@{
            repo = $repo; kind = "exe"; run = $winLatestRun; installedRun = $winInstRun; status = "FAILED"; detail = "$($winLatest.head_branch) | $($winLatest.conclusion)";
            pkg = ""; sha = ""; artId = ""; apkPath = ""; stageDir = ""; installDir = $installDir; exeCount = 0; targets = @()
          })
        } else {
          $chosenWinRun = $null; $chosenWinArt = $null
          foreach ($cand in @($chosenWinGroup.runs | Where-Object { $_.status -eq "completed" -and $_.conclusion -eq "success" })) {
            $rid = "$($cand.id)"
            if (-not $artsByRunId.ContainsKey($rid)) {
              try { $artsByRunId[$rid] = Invoke-GitHubApi -PathOrUrl "/repos/$repo/actions/runs/$rid/artifacts?per_page=30" -Token $Token }
              catch { $artsByRunId[$rid] = $null }
            }
            $ar = $artsByRunId[$rid]
            if ($null -eq $ar -or $null -eq $ar.artifacts) { continue }
            $scoredWin = @(
              $ar.artifacts | Where-Object { -not $_.expired } |
                ForEach-Object { [pscustomobject]@{ art = $_; score = (Score-WinArtifact $_.name $repo) } } |
                Where-Object { $_.score -gt 0 } |
                Sort-Object -Property score -Descending
            )
            if ($scoredWin.Count -gt 0) { $chosenWinRun = $cand; $chosenWinArt = $scoredWin[0].art; break }
          }
          if ($null -eq $chosenWinArt) {
            if ($winListed) {
              $winInstRun = Resolve-InstalledWinRun -Repo $repo -LatestExeSha "" -LatestRun $winLatestRun -InstalledDb $InstalledDb
              $results.Add(@{
                repo = $repo; kind = "exe"; run = $winLatestRun; installedRun = $winInstRun; status = "IDLE"; detail = "No active .exe artifact";
                pkg = ""; sha = ""; artId = ""; apkPath = ""; stageDir = ""; installDir = $installDir; exeCount = 0; targets = @()
              })
            }
          } else {
            $winEntry = @{
              repo         = $repo
              kind         = "exe"
              run          = "#$($chosenWinRun.run_number)"
              installedRun = ""
              status       = "IDLE"
              detail       = ""
              pkg          = ""
              sha          = ""
              artId        = "$($chosenWinArt.id)"
              apkPath      = ""
              stageDir     = ""
              installDir   = $installDir
              exeCount     = 0
              targets      = @()
            }
            $winCacheKey = "$repo|win|$($chosenWinArt.id)"
            $stageDir = ""; $exeSha = ""; $exeCount = 0
            if ($ArtifactCache.ContainsKey($winCacheKey)) {
              $wc = $ArtifactCache[$winCacheKey]
              if ($wc.stageDir -and (Test-Path $wc.stageDir)) {
                $checkDigest = Get-FolderExeDigest -Folder $wc.stageDir
                if ($checkDigest.files.Count -gt 0) {
                  $stageDir = $wc.stageDir; $exeSha = $checkDigest.sha; $exeCount = $checkDigest.files.Count
                }
              }
            }
            $winFailed = $false
            if (-not $stageDir) {
              if ($OnProgress) { & $OnProgress "Downloading EXE $($chosenWinArt.name) ($repo)..." ($i) ($allRepos.Count) }
              $tmpDir = Join-Path $CacheDir ("tmpw_" + [Guid]::NewGuid().ToString("N"))
              $zipPath = Join-Path $tmpDir "win_artifact.zip"
              New-Item -ItemType Directory -Force -Path $tmpDir | Out-Null
              try {
                Invoke-WebRequest -Uri $chosenWinArt.archive_download_url -TimeoutSec 90 -Headers @{
                  "Accept"        = "application/vnd.github+json"
                  "Authorization" = "Bearer $Token"
                  "User-Agent"    = "ArchiveWatcher-Windows/1.2"
                } -OutFile $zipPath -UseBasicParsing
                $extractDir = Join-Path $tmpDir "out"
                [System.IO.Compression.ZipFile]::ExtractToDirectory($zipPath, $extractDir)
                $foundExes = @(Get-ChildItem -Path $extractDir -Recurse -File -Filter "*.exe" -ErrorAction SilentlyContinue)
                if ($foundExes.Count -gt 0) {
                  $safeRepo = $repo -replace '[/\\:]', '_'
                  $stageDir = Join-Path $OutDir "win_${safeRepo}_r$($chosenWinRun.run_number)_a$($chosenWinArt.id)"
                  if (Test-Path $stageDir) { Remove-Item -Path $stageDir -Recurse -Force -ErrorAction SilentlyContinue }
                  New-Item -ItemType Directory -Force -Path $stageDir | Out-Null
                  foreach ($ef in $foundExes) {
                    Copy-Item -Path $ef.FullName -Destination (Join-Path $stageDir $ef.Name) -Force
                  }
                  $digest = Get-FolderExeDigest -Folder $stageDir
                  $exeSha = $digest.sha; $exeCount = $digest.files.Count
                  $ArtifactCache[$winCacheKey] = @{ stageDir = $stageDir; sha = $exeSha; exeCount = $exeCount }
                  Save-JsonMap $ArtifactCacheFile $ArtifactCache
                }
              } catch {
                $winEntry.status = "FAILED"
                $winEntry.detail = "EXE download failed"
                $winFailed = $true
              } finally {
                Remove-Item -Path $tmpDir -Recurse -Force -ErrorAction SilentlyContinue
              }
            }
            if (-not $winFailed) {
              if (-not $stageDir -or $exeCount -eq 0) {
                if ($winListed) {
                  $winEntry.installedRun = Resolve-InstalledWinRun -Repo $repo -LatestExeSha "" -LatestRun $winEntry.run -InstalledDb $InstalledDb
                  $winEntry.detail = "No .exe inside artifact"
                  $results.Add($winEntry)
                }
              } else {
                $winEntry.stageDir = $stageDir
                $winEntry.sha = $exeSha
                $winEntry.exeCount = $exeCount
                $wcmp = Compare-WinBuildWithDevice -Repo $repo -ExeSha $exeSha -ExeCount $exeCount -WinSelected $winSelected -LatestRun $winEntry.run -InstalledDb $InstalledDb
                $winEntry.status = $wcmp.status
                $winEntry.detail = $wcmp.detail
                $winEntry.installedRun = $wcmp.installedRun
                $results.Add($winEntry)
              }
            } else {
              $winEntry.installedRun = Resolve-InstalledWinRun -Repo $repo -LatestExeSha "" -LatestRun $winEntry.run -InstalledDb $InstalledDb
              $results.Add($winEntry)
            }
          }
        }
      }
    }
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
  $devArr = @($SelectedDevices | Where-Object { $null -ne $_ -and $_ -is [System.Collections.IDictionary] })
  $adbTargets = @($devArr | Where-Object { -not $_.isWindows })
  $winSelected = @($devArr | Where-Object { $_.isWindows }).Count -gt 0

  $pendingApk = @($BuildItems | Where-Object { ($_.kind -ne "exe") -and ($_.status -eq "NEW" -or $_.status -eq "DIFF" -or $_.status -eq "FAILED") -and $_.apkPath -and (Test-Path $_.apkPath) })
  $pendingExe = @()
  if ($winSelected) {
    $pendingExe = @($BuildItems | Where-Object { ($_.kind -eq "exe") -and ($_.status -eq "NEW" -or $_.status -eq "DIFF" -or $_.status -eq "FAILED") -and $_.stageDir -and (Test-Path $_.stageDir) })
  }

  $totalSteps = ($pendingApk.Count * $adbTargets.Count) + $pendingExe.Count
  if ($totalSteps -le 0) { return @{ ok = 0; failed = 0; firstError = "" } }
  $step = 0

  foreach ($item in $pendingExe) {
    $step++
    if ($OnProgress) { & $OnProgress "Updating EXE $($item.repo) ($($item.run)) -> This PC ($step/$totalSteps)..." $step $totalSteps }
    $installDir = if ($item.installDir) { $item.installDir } else { Get-WinRepoInstallDir $item.repo }
    New-Item -ItemType Directory -Force -Path $installDir | Out-Null
    $srcExes = @(Get-ChildItem -Path $item.stageDir -File -Filter "*.exe" -ErrorAction SilentlyContinue)
    $itemErr = ""
    $deferred = @()
    foreach ($ef in $srcExes) {
      $dest = Join-Path $installDir $ef.Name
      try {
        Copy-Item -Path $ef.FullName -Destination $dest -Force -ErrorAction Stop
      } catch {
        try {
          Copy-Item -Path $ef.FullName -Destination "${dest}.new" -Force -ErrorAction Stop
          $deferred += "$($ef.Name).new"
        } catch {
          $itemErr = "Could not copy $($ef.Name): $($_.Exception.Message)"
        }
      }
    }
    if ($itemErr) {
      $failCount++
      $item.status = "FAILED"
      $item.detail = $itemErr
      if (-not $firstErr) { $firstErr = "$($item.repo) [EXE]: $itemErr" }
    } elseif ($deferred.Count -gt 0) {
      $okCount++
      $item.status = "DIFF"
      $item.detail = "Saved $($deferred -join ', ') (close running app to finish)"
    } else {
      $okCount++
      $rec = @{
        kind       = "exe"
        run        = $item.run
        artId      = $item.artId
        sha        = $item.sha
        installDir = $installDir
        exeCount   = $srcExes.Count
      }
      $InstalledDb["${WinDeviceSerial}|$($item.repo)"] = $rec
      Save-JsonMap $InstalledDbFile $InstalledDb
      $wcmp = Compare-WinBuildWithDevice -Repo $item.repo -ExeSha $item.sha -ExeCount $srcExes.Count -WinSelected $true -LatestRun $item.run -InstalledDb $InstalledDb
      $item.status = $wcmp.status
      $item.detail = $wcmp.detail
      $item.installedRun = $wcmp.installedRun
    }
  }

  foreach ($item in $pendingApk) {
    if ($adbTargets.Count -eq 0) { continue }
    $itemErr = ""
    foreach ($dev in $adbTargets) {
      $step++
      $serial = $dev.serial
      if ($OnProgress) { & $OnProgress "Installing $($item.repo) ($($item.run)) -> $($dev.model) ($step/$totalSteps)..." $step $totalSteps }
      # 1. Standard in-place overwrite (preserves all app data & token cache for both release and debug APKs).
      #    Do NOT pass -d initially because Android 10+ rejects -d on non-debuggable release APKs.
      $ir = Invoke-Native $Adb @("-s", $serial, "install", "-r", "-t", $item.apkPath) 120000
      $out = ($ir.text | Out-String).Trim()
      $succeeded = ($ir.exitCode -eq 0 -and $out -match '\bSuccess\b' -and $out -notmatch 'Failure\s*\[')
      $overwrote = $false
      # 2. Only retry in-place with -d if Android reported a version downgrade (preserves data for debuggable APKs).
      if (-not $succeeded -and $out -match 'INSTALL_FAILED_VERSION_DOWNGRADE') {
        $ir = Invoke-Native $Adb @("-s", $serial, "install", "-r", "-d", "-t", $item.apkPath) 120000
        $out = ($ir.text | Out-String).Trim()
        $succeeded = ($ir.exitCode -eq 0 -and $out -match '\bSuccess\b' -and $out -notmatch 'Failure\s*\[')
      }
      # 3. Last resort only when Android blocks in-place replacement due to signature/provider/non-debuggable downgrade conflict.
      if (-not $succeeded -and $out -match 'INSTALL_FAILED_(UPDATE_INCOMPATIBLE|VERSION_DOWNGRADE|SHARED_USER_INCOMPATIBLE|CONFLICTING_PROVIDER|DUPLICATE_PERMISSION)') {
        $pkgToReplace = if ($item.pkg) { $item.pkg } else { Read-ApkPackageName $item.apkPath }
        if ($pkgToReplace) {
          if ($OnProgress) { & $OnProgress "Reinstalling $($pkgToReplace) after conflict on $($dev.model)..." $step $totalSteps }
          [void](Invoke-Native $Adb @("-s", $serial, "uninstall", $pkgToReplace) 20000)
          $ir = Invoke-Native $Adb @("-s", $serial, "install", "-r", "-t", $item.apkPath) 120000
          $out = ($ir.text | Out-String).Trim()
          $succeeded = ($ir.exitCode -eq 0 -and $out -match '\bSuccess\b' -and $out -notmatch 'Failure\s*\[')
          if ($succeeded) { $overwrote = $true }
        }
      }
      if ($succeeded) {
        $okCount++
        $rec = @{
          pkg     = if ($item.pkg) { $item.pkg } else { Read-ApkPackageName $item.apkPath }
          run     = $item.run
          artId   = $item.artId
          sha     = $item.sha
          apkPath = $item.apkPath
        }
        $InstalledDb["${serial}|$($item.repo)"] = $rec
        $InstalledDb[$item.repo] = $rec
        Save-JsonMap $InstalledDbFile $InstalledDb
        if ($overwrote -and $OnProgress) {
          & $OnProgress "Reinstalled $($item.repo) after signing-key/version conflict on $($dev.model)" $step $totalSteps
        }
      } else {
        $failCount++
        $reason = if ($out -match 'Failure\s*\[([^\]]+)\]') { $matches[1] } elseif ($out) { ($out -split "`r?`n" | Where-Object { $_.Trim() } | Select-Object -Last 1).Trim() } else { "exit $($ir.exitCode)" }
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

if ($Headless -or $AutoInstall) {
  $tok = Read-SavedToken
  if ([string]::IsNullOrWhiteSpace($tok)) {
    Write-Host "[!] Set GITHUB_TOKEN or save token in $TokenFile" -ForegroundColor Red
    exit 1
  }
  $adbExe = Find-Adb
  $script:HiddenDevices = Load-JsonMap $HiddenDevicesFile
  $devs = @(Get-AllTargetDevices -Adb $adbExe)
  if ($Device) {
    $devs = @($devs | Where-Object { $_.serial -eq $Device })
  }
  $loaded = Load-RepoList -Token $tok
  $winCfg = Load-WinReposConfig
  $instDb = Load-JsonMap $InstalledDbFile
  $artCache = Load-JsonMap $ArtifactCacheFile
  $builds = @(Sync-BuildsData -Token $tok -Repos $loaded.repos -Adb $adbExe -TargetDevices $devs -InstalledDb $instDb -ArtifactCache $artCache -WinConfig $winCfg -OnProgress {
    param($msg, $cur, $tot)
    Write-Host $msg -ForegroundColor DarkGray
  })
  Save-BuildsState $builds
  foreach ($b in $builds) {
    $tag = if ($b.kind -eq "exe") { " [EXE]" } else { "" }
    $runCmp = Format-RunCompare -InstalledRun $b.installedRun -LatestRun $b.run -Status $b.status
    Write-Host ("[{0,-8}] {1}{2} ({3}) - {4}" -f $b.status, $b.repo, $tag, $runCmp, $b.detail)
  }
  if ($AutoInstall -and $devs.Count -gt 0) {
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

$script:SingleInstanceMutex = $null
$script:OwnsMutex = $false
try {
  $created = $false
  $script:SingleInstanceMutex = New-Object System.Threading.Mutex($true, "Local\ArchiveWatcherDesktopGui", [ref]$created)
  $script:OwnsMutex = $created
  if (-not $created) {
    [System.Windows.Forms.MessageBox]::Show("Windows APK Manager is already running.", "Windows APK Manager", [System.Windows.Forms.MessageBoxButtons]::OK, [System.Windows.Forms.MessageBoxIcon]::Information) | Out-Null
    exit 0
  }
} catch {}

$script:AdbPath = Find-Adb
$script:Token = Read-SavedToken -SkipGhCli
$script:ScriptRootDir = $PSScriptRoot
$script:SuppressItemCheck = $false
$script:ActiveBg = $null
$script:Devices = New-Object System.Collections.Generic.List[hashtable]
$script:InstalledDb = Load-JsonMap $InstalledDbFile
$script:ArtifactCache = Load-JsonMap $ArtifactCacheFile
$script:HiddenDevices = Load-JsonMap $HiddenDevicesFile
$script:WinConfig = Load-WinReposConfig
$savedBuildsData = Load-BuildsState
$script:Builds = $savedBuildsData.builds
$script:SavedBuildsAt = $savedBuildsData.savedAt
$script:Repos = @($script:Builds | ForEach-Object { $_.repo } | Where-Object { $_ })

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
$BtnSync = New-DarkButton "Sync Builds" 115 ([System.Drawing.Color]::FromArgb(36, 98, 178))

$HeaderButtons = New-Object System.Windows.Forms.FlowLayoutPanel
$HeaderButtons.Dock = "Right"
$HeaderButtons.FlowDirection = "RightToLeft"
$HeaderButtons.WrapContents = $false
$HeaderButtons.AutoSize = $true
$HeaderButtons.Padding = New-Object System.Windows.Forms.Padding(0, 8, 0, 0)
$HeaderButtons.Controls.AddRange(@($BtnSettings, $BtnSync))

$HeaderPanel.Controls.Add($TitleLabel)
$HeaderPanel.Controls.Add($SubtitleLabel)
$HeaderPanel.Controls.Add($HeaderButtons)

# Target Devices Checklist + Pairing Panel
$DevGroup = New-Object System.Windows.Forms.Panel
$DevGroup.Dock = "Top"
$DevGroup.Height = 194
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
$DevList.Size = New-Object System.Drawing.Size(700, 152)
$DevList.Anchor = "Top,Left,Right"
$DevList.CheckOnClick = $true
$DevList.BackColor = $CardDark
$DevList.ForeColor = $TextMain
$DevList.BorderStyle = "FixedSingle"

$DevEmptyLabel = New-Object System.Windows.Forms.Label
$DevEmptyLabel.Text = "No devices available."
$DevEmptyLabel.ForeColor = $TextSub
$DevEmptyLabel.AutoSize = $true
$DevEmptyLabel.Location = New-Object System.Drawing.Point(26, 68)
$DevEmptyLabel.BackColor = $CardDark

$BtnPairDevice = New-DarkButton "Pair Device..." 148 ([System.Drawing.Color]::FromArgb(36, 98, 178))
$BtnPairDevice.Location = New-Object System.Drawing.Point(736, 28)
$BtnPairDevice.Height = 28
$BtnPairDevice.Anchor = "Top,Right"

$BtnWinRepos = New-DarkButton "EXE Repos..." 148 ([System.Drawing.Color]::FromArgb(62, 76, 118))
$BtnWinRepos.Location = New-Object System.Drawing.Point(736, 59)
$BtnWinRepos.Height = 28
$BtnWinRepos.Anchor = "Top,Right"

$BtnRefreshDevs = New-DarkButton "Refresh Devices" 148
$BtnRefreshDevs.Location = New-Object System.Drawing.Point(736, 90)
$BtnRefreshDevs.Height = 28
$BtnRefreshDevs.Anchor = "Top,Right"

$BtnCheckAllDevs = New-DarkButton "Select All / None" 148
$BtnCheckAllDevs.Location = New-Object System.Drawing.Point(736, 121)
$BtnCheckAllDevs.Height = 28
$BtnCheckAllDevs.Anchor = "Top,Right"

$BtnRemoveDev = New-DarkButton "Delete Device" 148 ([System.Drawing.Color]::FromArgb(132, 46, 52))
$BtnRemoveDev.Location = New-Object System.Drawing.Point(736, 152)
$BtnRemoveDev.Height = 28
$BtnRemoveDev.Anchor = "Top,Right"

$DevGroup.Controls.AddRange(@($DevTitle, $DevList, $DevEmptyLabel, $BtnPairDevice, $BtnWinRepos, $BtnRefreshDevs, $BtnCheckAllDevs, $BtnRemoveDev))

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
[void]$BuildView.Columns.Add("Repository", 245)
[void]$BuildView.Columns.Add("Installed -> Latest", 150)
[void]$BuildView.Columns.Add("Status", 95)
[void]$BuildView.Columns.Add("Device Check (SHA-256)", 370)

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
}

$script:SharedHelperNames = @(
  "Format-WinArg", "Invoke-Native", "Load-JsonMap", "Save-JsonMap",
  "Load-BuildsState", "Save-BuildsState", "Normalize-Token", "Extract-RepoSlug",
  "Get-TokenInfo", "Read-SavedToken", "Save-TokenValue", "Invoke-GitHubApi",
  "Parse-ReposConf", "Format-ReposConf", "Find-Adb", "Get-ConnectedAdbDevices",
  "Load-WinReposConfig", "Save-WinReposConfig", "Get-LocalWindowsDevice",
  "Get-AllTargetDevices", "Get-FileSha256Lower", "Get-WinRepoInstallDir",
  "Get-FolderExeDigest", "Score-Artifact", "Score-WinArtifact", "Pick-BestApk",
  "Read-ApkPackageName", "Get-DevicePackageInfo", "Get-DeviceApkSha256",
  "Get-KnownApkPackageForRepo", "Resolve-InstalledApkRun", "Resolve-InstalledWinRun",
  "Format-RunCompare", "Load-RepoList", "Compare-BuildWithDevices",
  "Compare-WinBuildWithDevice", "Sync-BuildsData", "Install-BuildsToDevices"
)

$script:BgTimer = New-Object System.Windows.Forms.Timer
$script:BgTimer.Interval = 100

function Stop-BgTask {
  try { $script:BgTimer.Stop() } catch {}
  $bg = $script:ActiveBg
  $script:ActiveBg = $null
  if ($null -ne $bg) {
    try { if ($bg.ps) { $bg.ps.Stop() } } catch {}
    try { if ($bg.ps) { $bg.ps.Dispose() } } catch {}
    try { if ($bg.runspace) { $bg.runspace.Close() } } catch {}
    try { if ($bg.runspace) { $bg.runspace.Dispose() } } catch {}
  }
}

function Set-BusyUi([bool]$Busy) {
  $BtnSync.Enabled = -not $Busy
  $BtnRefreshDevs.Enabled = -not $Busy
  $BtnRemoveDev.Enabled = -not $Busy
  $BtnWinRepos.Enabled = -not $Busy
  if ($Busy) {
    $BtnInstallAll.Enabled = $false
  } else {
    Update-InstallAllButton
  }
}

function Start-BgTask([string]$ScriptBody, [hashtable]$Params, [scriptblock]$OnComplete, $Context = $null) {
  if ($null -ne $script:ActiveBg) {
    Set-Status "Another task is already running - please wait."
    return $false
  }
  $sync = [hashtable]::Synchronized(@{
    msg = ""
    val = -1
    max = -1
  })
  $iss = [System.Management.Automation.Runspaces.InitialSessionState]::CreateDefault()
  foreach ($fnName in $script:SharedHelperNames) {
    $fn = Get-Item "Function:\$fnName" -ErrorAction SilentlyContinue
    if ($null -ne $fn) {
      $entry = New-Object System.Management.Automation.Runspaces.SessionStateFunctionEntry($fn.Name, $fn.Definition)
      $iss.Commands.Add($entry)
    }
  }
  $rs = [System.Management.Automation.Runspaces.RunspaceFactory]::CreateRunspace($iss)
  $rs.ApartmentState = [System.Threading.ApartmentState]::MTA
  $rs.ThreadOptions = [System.Management.Automation.Runspaces.PSThreadOptions]::ReuseThread
  $rs.Open()

  $rs.SessionStateProxy.SetVariable("ConfigDir", $ConfigDir)
  $rs.SessionStateProxy.SetVariable("CacheDir", $CacheDir)
  $rs.SessionStateProxy.SetVariable("WinAppsDir", $WinAppsDir)
  $rs.SessionStateProxy.SetVariable("OutDir", $OutDir)
  $rs.SessionStateProxy.SetVariable("TokenFile", $TokenFile)
  $rs.SessionStateProxy.SetVariable("ReposFile", $ReposFile)
  $rs.SessionStateProxy.SetVariable("WinReposFile", $WinReposFile)
  $rs.SessionStateProxy.SetVariable("HiddenDevicesFile", $HiddenDevicesFile)
  $rs.SessionStateProxy.SetVariable("InstalledDbFile", $InstalledDbFile)
  $rs.SessionStateProxy.SetVariable("ArtifactCacheFile", $ArtifactCacheFile)
  $rs.SessionStateProxy.SetVariable("BuildsStateFile", $BuildsStateFile)
  $rs.SessionStateProxy.SetVariable("WinDeviceSerial", $WinDeviceSerial)
  $rs.SessionStateProxy.SetVariable("ScriptRootDir", $script:ScriptRootDir)
  $hiddenClone = @{}
  if ($script:HiddenDevices) { foreach ($k in $script:HiddenDevices.Keys) { $hiddenClone[$k] = $script:HiddenDevices[$k] } }
  $rs.SessionStateProxy.SetVariable("HiddenDevices", $hiddenClone)
  $rs.SessionStateProxy.SetVariable("BgProgress", $sync)
  if ($Params) {
    foreach ($k in $Params.Keys) {
      $rs.SessionStateProxy.SetVariable($k, $Params[$k])
    }
  }

  $ps = [System.Management.Automation.PowerShell]::Create()
  $ps.Runspace = $rs
  [void]$ps.AddScript($ScriptBody)
  $handle = $ps.BeginInvoke()

  $script:ActiveBg = @{
    ps         = $ps
    runspace   = $rs
    handle     = $handle
    sync       = $sync
    onComplete = $OnComplete
    context    = $Context
    lastMsg    = ""
  }
  Set-BusyUi $true
  $script:BgTimer.Start()
  return $true
}

$script:BgTimer.Add_Tick({
  $bg = $script:ActiveBg
  if ($null -eq $bg) {
    $script:BgTimer.Stop()
    return
  }
  $msg = [string]$bg.sync.msg
  $val = [int]$bg.sync.val
  $max = [int]$bg.sync.max
  if ($msg -and $msg -ne $bg.lastMsg) {
    $bg.lastMsg = $msg
    Set-Status $msg $val $max
  } elseif ($max -gt 0 -and $val -ge 0) {
    $Progress.Maximum = $max
    $Progress.Value = [Math]::Min($val, $max)
  }
  if ($bg.handle.IsCompleted) {
    $script:BgTimer.Stop()
    $script:ActiveBg = $null
    $result = $null
    $errText = ""
    try {
      $output = $bg.ps.EndInvoke($bg.handle)
      if ($output -and $output.Count -gt 0) {
        $result = $output[$output.Count - 1]
      }
      if ($bg.ps.HadErrors -and $bg.ps.Streams.Error.Count -gt 0) {
        $errText = [string]$bg.ps.Streams.Error[0].Exception.Message
      }
    } catch {
      $errText = $_.Exception.Message
    } finally {
      try { $bg.ps.Dispose() } catch {}
      try { $bg.runspace.Close() } catch {}
      try { $bg.runspace.Dispose() } catch {}
    }
    Set-BusyUi $false
    if ($bg.onComplete) {
      & $bg.onComplete $result $errText $bg.context
    }
  }
})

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
  $checked = @(Get-CheckedDevices)
  $checkedCount = $checked.Count
  $hasWin = @($checked | Where-Object { $_.isWindows }).Count -gt 0
  $hasAdb = @($checked | Where-Object { -not $_.isWindows }).Count -gt 0
  $outdatedApk = @($script:Builds | Where-Object { $_.kind -ne "exe" -and ($_.status -eq "NEW" -or $_.status -eq "DIFF") }).Count
  $outdatedExe = @($script:Builds | Where-Object { $_.kind -eq "exe" -and ($_.status -eq "NEW" -or $_.status -eq "DIFF") }).Count
  $apkAct = if ($hasAdb) { $outdatedApk } else { 0 }
  $exeAct = if ($hasWin) { $outdatedExe } else { 0 }
  $actionable = $apkAct + $exeAct
  $totalOutdated = $outdatedApk + $outdatedExe
  if ($actionable -gt 0 -and $checkedCount -gt 0) {
    $BtnInstallAll.Enabled = $true
    $BtnInstallAll.Text = "Install All ($actionable) -> $checkedCount device(s)"
  } elseif ($totalOutdated -gt 0) {
    $BtnInstallAll.Enabled = $false
    $BtnInstallAll.Text = "Select matching device ($totalOutdated)"
  } else {
    $BtnInstallAll.Enabled = $false
    $BtnInstallAll.Text = "Install All (0)"
  }
}

function Render-Builds {
  $checked = @(Get-CheckedDevices)
  $hasWin = @($checked | Where-Object { $_.isWindows }).Count -gt 0
  $hasAdb = @($checked | Where-Object { -not $_.isWindows }).Count -gt 0
  $BuildView.BeginUpdate()
  $BuildView.Items.Clear()
  foreach ($b in $script:Builds) {
    if ($hasWin -or $hasAdb) {
      if ($b.kind -eq "exe" -and -not $hasWin) { continue }
      if ($b.kind -ne "exe" -and -not $hasAdb) { continue }
    }
    $displayRepo = if ($b.kind -eq "exe") { "$($b.repo) [EXE]" } else { $b.repo }
    $lvi = New-Object System.Windows.Forms.ListViewItem($displayRepo)
    [void]$lvi.SubItems.Add((Format-RunCompare -InstalledRun $b.installedRun -LatestRun $b.run -Status $b.status))
    [void]$lvi.SubItems.Add($b.status)
    [void]$lvi.SubItems.Add($b.detail)
    $lvi.Tag = $b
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

function Apply-DeviceList([string]$AdbPath, $NewDevices) {
  if ($null -eq $script:KnownDeviceSerials) { $script:KnownDeviceSerials = @{} }
  $prevChecked = @{}
  foreach ($d in @(Get-CheckedDevices)) {
    if ($null -ne $d -and $d.serial) { $prevChecked[$d.serial] = $true }
  }
  $firstLoad = ($DevList.Items.Count -eq 0)

  $script:AdbPath = $AdbPath
  $script:Devices = New-Object System.Collections.Generic.List[hashtable]
  if ($NewDevices) {
    foreach ($d in @($NewDevices)) { $script:Devices.Add($d) }
  }
  $script:SuppressItemCheck = $true
  try {
    $DevList.BeginUpdate()
    $DevList.Items.Clear()
    if ($script:Devices.Count -eq 0) {
      $DevEmptyLabel.Text = "No devices available - click Delete Device with none selected to restore hidden devices."
      $DevEmptyLabel.Visible = $true
    } else {
      $DevEmptyLabel.Visible = $false
      for ($i = 0; $i -lt $script:Devices.Count; $i++) {
        $d = $script:Devices[$i]
        $isNewDevice = -not $script:KnownDeviceSerials.ContainsKey($d.serial)
        $script:KnownDeviceSerials[$d.serial] = $true
        $isChecked = if ($firstLoad -or $isNewDevice) { $true } else { $prevChecked.ContainsKey($d.serial) }
        if ($Device -and $d.serial -eq $Device) { $isChecked = $true }
        $itemLabel = if (-not [string]::IsNullOrWhiteSpace([string]$d.label)) { [string]$d.label } else { [string]$d.serial }
        [void]$DevList.Items.Add($itemLabel, $isChecked)
      }
    }
  } finally {
    $DevList.EndUpdate()
    $script:SuppressItemCheck = $false
  }
  Render-Builds
}

function Refresh-DeviceList {
  $adb = Find-Adb
  $devs = @(Get-AllTargetDevices -Adb $adb)
  Apply-DeviceList -AdbPath $adb -NewDevices $devs
}

function Refresh-DeviceListAsync([switch]$ThenSyncIfToken, [switch]$ProbeGhCli) {
  Set-Status "Scanning devices..."
  $body = @'
$ErrorActionPreference = "Stop"
try { [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12 } catch {}
$adb = Find-Adb
$devs = @(Get-AllTargetDevices -Adb $adb)
$tok = $CurrentToken
if (-not $tok -and $DoProbeGh) {
  $tok = Read-SavedToken
}
return @{ adb = $adb; devices = $devs; token = $tok }
'@
  [void](Start-BgTask -ScriptBody $body -Params @{
    CurrentToken = $script:Token
    DoProbeGh    = [bool]$ProbeGhCli
  } -Context @{
    thenSync = [bool]$ThenSyncIfToken
  } -OnComplete {
    param($res, $err, $ctx)
    if ($err) {
      Set-Status "Device scan failed: $err"
      return
    }
    if ($res) {
      if (-not $script:Token -and $res.token) { $script:Token = [string]$res.token }
      Apply-DeviceList -AdbPath ([string]$res.adb) -NewDevices $res.devices
      Set-Status "Found $($script:Devices.Count) target device(s)."
      $shouldSync = ($null -ne $ctx -and [bool]$ctx.thenSync)
      if ($shouldSync -and $script:Token) {
        Run-Sync
      } elseif ($shouldSync -and $script:Builds.Count -eq 0) {
        Set-Status "Click Settings to save your GitHub token, then Sync Builds."
      }
    }
  })
}

function Show-WinReposDialog {
  $script:WinConfig = Load-WinReposConfig
  $loadedRepos = @()
  try {
    if ($script:Token) { $loadedRepos = @((Load-RepoList -Token $script:Token).repos) }
  } catch {}
  $merged = New-Object System.Collections.Generic.List[string]
  $seen = @{}
  foreach ($r in @(@($script:WinConfig.repos) + @($loadedRepos) + @($script:Repos))) {
    $slug = Extract-RepoSlug ([string]$r)
    if ($slug -and -not $seen.ContainsKey($slug.ToLowerInvariant())) {
      $seen[$slug.ToLowerInvariant()] = $true
      $merged.Add($slug)
    }
  }
  $selectedSet = @{}
  foreach ($r in @($script:WinConfig.repos)) {
    if ($r) { $selectedSet[$r.ToLowerInvariant()] = $true }
  }

  $dlg = New-Object System.Windows.Forms.Form
  $dlg.Text = "Windows EXE Target Repos"
  $dlg.Size = New-Object System.Drawing.Size(480, 440)
  $dlg.StartPosition = "CenterParent"
  $dlg.FormBorderStyle = "FixedDialog"
  $dlg.MaximizeBox = $false
  $dlg.MinimizeBox = $false
  $dlg.BackColor = $BgDark
  $dlg.ForeColor = $TextMain

  $lblInfo = New-Object System.Windows.Forms.Label
  $lblInfo.Text = "Select specific repos whose .exe GitHub Actions artifacts should be delivered to This PC:"
  $lblInfo.ForeColor = $TextSub
  $lblInfo.Location = New-Object System.Drawing.Point(16, 12)
  $lblInfo.Size = New-Object System.Drawing.Size(432, 34)

  $chkAuto = New-Object System.Windows.Forms.CheckBox
  $chkAuto.Text = "Also auto-detect .exe artifacts in any tracked repo"
  $chkAuto.Checked = [bool]$script:WinConfig.autoDetect
  $chkAuto.Location = New-Object System.Drawing.Point(16, 48)
  $chkAuto.Size = New-Object System.Drawing.Size(432, 24)
  $chkAuto.ForeColor = $TextMain

  $repoChecks = New-Object System.Windows.Forms.CheckedListBox
  $repoChecks.Location = New-Object System.Drawing.Point(16, 78)
  $repoChecks.Size = New-Object System.Drawing.Size(432, 196)
  $repoChecks.CheckOnClick = $true
  $repoChecks.BackColor = $CardDark
  $repoChecks.ForeColor = $TextMain
  $repoChecks.BorderStyle = "FixedSingle"
  foreach ($r in $merged) {
    [void]$repoChecks.Items.Add($r, $selectedSet.ContainsKey($r.ToLowerInvariant()))
  }

  $txtAdd = New-Object System.Windows.Forms.TextBox
  $txtAdd.Location = New-Object System.Drawing.Point(16, 286)
  $txtAdd.Size = New-Object System.Drawing.Size(336, 24)
  $txtAdd.BackColor = $CardDark
  $txtAdd.ForeColor = $TextMain

  $btnAdd = New-DarkButton "Add Repo" 88
  $btnAdd.Location = New-Object System.Drawing.Point(360, 284)
  $btnAdd.Height = 28

  $lblDir = New-Object System.Windows.Forms.Label
  $lblDir.Text = "Install folder: $WinAppsDir"
  $lblDir.ForeColor = $TextSub
  $lblDir.Location = New-Object System.Drawing.Point(16, 322)
  $lblDir.Size = New-Object System.Drawing.Size(432, 20)

  $btnOpenDir = New-DarkButton "Open Apps Folder" 142
  $btnOpenDir.Location = New-Object System.Drawing.Point(16, 352)
  $btnOpenDir.Height = 32

  $btnSave = New-DarkButton "Save" 90 ([System.Drawing.Color]::FromArgb(38, 138, 86))
  $btnSave.Location = New-Object System.Drawing.Point(262, 352)
  $btnSave.Height = 32

  $btnCancel = New-DarkButton "Cancel" 90
  $btnCancel.Location = New-Object System.Drawing.Point(358, 352)
  $btnCancel.Height = 32

  $btnAdd.Add_Click({
    $slug = Extract-RepoSlug $txtAdd.Text
    if (-not $slug) { return }
    $existsIdx = -1
    for ($i = 0; $i -lt $repoChecks.Items.Count; $i++) {
      if (([string]$repoChecks.Items[$i]).Equals($slug, [System.StringComparison]::OrdinalIgnoreCase)) {
        $existsIdx = $i
        break
      }
    }
    if ($existsIdx -ge 0) {
      $repoChecks.SetItemChecked($existsIdx, $true)
    } else {
      [void]$repoChecks.Items.Add($slug, $true)
    }
    $txtAdd.Text = ""
  })

  $btnOpenDir.Add_Click({
    New-Item -ItemType Directory -Force -Path $WinAppsDir | Out-Null
    Start-Process "explorer.exe" $WinAppsDir
  })

  $btnSave.Add_Click({
    $picked = New-Object System.Collections.Generic.List[string]
    for ($i = 0; $i -lt $repoChecks.Items.Count; $i++) {
      if ($repoChecks.GetItemChecked($i)) {
        $picked.Add([string]$repoChecks.Items[$i])
      }
    }
    Save-WinReposConfig -AutoDetect $chkAuto.Checked -Repos $picked.ToArray()
    $script:WinConfig = Load-WinReposConfig
    Set-Status "Saved Windows EXE settings ($($script:WinConfig.repos.Count) pinned repo(s), auto-detect: $($script:WinConfig.autoDetect))."
    $dlg.Close()
  })

  $btnCancel.Add_Click({ $dlg.Close() })

  $dlg.Controls.AddRange(@($lblInfo, $chkAuto, $repoChecks, $txtAdd, $btnAdd, $lblDir, $btnOpenDir, $btnSave, $btnCancel))
  [void]$dlg.ShowDialog($Form)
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
  $dlg.Text = "Settings - GitHub Token"
  $dlg.Size = New-Object System.Drawing.Size(440, 208)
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

  $lblHint = New-Object System.Windows.Forms.Label
  $lblHint.Text = "Repos load automatically from local repos.conf or your GitHub account."
  $lblHint.ForeColor = $TextSub
  $lblHint.Location = New-Object System.Drawing.Point(16, 68)
  $lblHint.Size = New-Object System.Drawing.Size(392, 20)

  $lblErr = New-Object System.Windows.Forms.Label
  $lblErr.Text = ""
  $lblErr.ForeColor = [System.Drawing.Color]::FromArgb(245, 108, 108)
  $lblErr.Location = New-Object System.Drawing.Point(16, 94)
  $lblErr.Size = New-Object System.Drawing.Size(392, 22)

  $btnShortcut = New-DarkButton "Create Shortcuts" 135
  $btnShortcut.Location = New-Object System.Drawing.Point(16, 124)
  $btnShortcut.Add_Click({
    try {
      $installScript = Join-Path $PSScriptRoot "Install-Shortcuts.ps1"
      if (Test-Path $installScript) {
        & $installScript -Quiet
      } else {
        $shell = New-Object -ComObject WScript.Shell
        $desktopDir = [Environment]::GetFolderPath("Desktop")
        $startMenuDir = Join-Path ([Environment]::GetFolderPath("StartMenu")) "Programs\Archive Watcher"
        New-Item -ItemType Directory -Force -Path $startMenuDir | Out-Null
        $target = ""
        $workDir = $PSScriptRoot
        $winStyle = 1
        if ($env:ARCHIVE_WATCHER_EXE_DIR) {
          $exeCand = Join-Path $env:ARCHIVE_WATCHER_EXE_DIR "ArchiveWatcher-Desktop.exe"
          if (Test-Path $exeCand) { $target = $exeCand; $workDir = $env:ARCHIVE_WATCHER_EXE_DIR }
        }
        if (-not $target) {
          $batCand = Join-Path $PSScriptRoot "Start-Windows-APK-Manager.bat"
          if (Test-Path $batCand) { $target = $batCand; $winStyle = 7 }
          else { $target = Join-Path $PSScriptRoot "Windows-APK-Manager.ps1" }
        }
        foreach ($lp in @((Join-Path $desktopDir "Windows APK Manager.lnk"), (Join-Path $startMenuDir "Windows APK Manager.lnk"))) {
          $lnk = $shell.CreateShortcut($lp)
          if ($target.EndsWith(".ps1")) {
            $lnk.TargetPath = "powershell.exe"
            $lnk.Arguments = "-STA -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$target`" -NoPause"
          } else {
            $lnk.TargetPath = $target
            $lnk.Arguments = ""
          }
          $lnk.WorkingDirectory = $workDir
          $lnk.Description = "Launch Windows APK Manager (Archive Watcher)"
          $lnk.WindowStyle = $winStyle
          $lnk.IconLocation = "shell32.dll,21"
          $lnk.Save()
        }
      }
      $lblErr.ForeColor = $SuccessCol
      $lblErr.Text = "Created Desktop & Start Menu shortcuts."
      Set-Status "Created Desktop and Start Menu shortcuts."
    } catch {
      $lblErr.ForeColor = [System.Drawing.Color]::FromArgb(245, 108, 108)
      $lblErr.Text = "Shortcut failed: $($_.Exception.Message)"
    }
  })

  $btnSave = New-DarkButton "Save" 100 ([System.Drawing.Color]::FromArgb(36, 98, 178))
  $btnSave.Location = New-Object System.Drawing.Point(200, 124)
  $btnSave.Add_Click({
    $lblErr.Text = ""
    try {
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
      Set-Status "Settings saved.$loginNote"
      $dlg.DialogResult = [System.Windows.Forms.DialogResult]::OK
      $dlg.Close()
    } catch {
      $lblErr.ForeColor = [System.Drawing.Color]::FromArgb(245, 108, 108)
      $lblErr.Text = "Save failed: $($_.Exception.Message)"
    }
  })

  $btnCancel = New-DarkButton "Cancel" 100
  $btnCancel.Location = New-Object System.Drawing.Point(308, 124)
  $btnCancel.Add_Click({ $dlg.Close() })

  $dlg.AcceptButton = $btnSave
  $dlg.CancelButton = $btnCancel
  $dlg.Controls.AddRange(@($lblTok, $txtTok, $lblHint, $lblErr, $btnShortcut, $btnSave, $btnCancel))
  $res = $dlg.ShowDialog($Form)
  if ($res -eq [System.Windows.Forms.DialogResult]::OK -and -not [string]::IsNullOrWhiteSpace($script:Token)) {
    $Form.BeginInvoke([Action]{
      try { Run-Sync } catch { Set-Status "Sync failed: $($_.Exception.Message)" }
    }) | Out-Null
  }
}

function Run-Sync {
  if ([string]::IsNullOrWhiteSpace($script:Token)) {
    Show-SettingsDialog
    if ([string]::IsNullOrWhiteSpace($script:Token)) { return }
  }
  $checkedSerials = @(Get-CheckedDevices | ForEach-Object { [string]$_.serial })
  $firstLoad = ($DevList.Items.Count -eq 0)
  $instClone = @{}
  if ($script:InstalledDb) { foreach ($k in $script:InstalledDb.Keys) { $instClone[$k] = $script:InstalledDb[$k] } }
  $artClone = @{}
  if ($script:ArtifactCache) { foreach ($k in $script:ArtifactCache.Keys) { $artClone[$k] = $script:ArtifactCache[$k] } }
  $BgProgressInit = "Refreshing devices & syncing GitHub Actions builds..."
  Set-Status $BgProgressInit 0 1

  $body = @'
$ErrorActionPreference = "Stop"
try { [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12 } catch {}
Add-Type -AssemblyName System.IO.Compression.FileSystem
$BgProgress.msg = "Refreshing target devices..."
$adb = Find-Adb
$devs = @(Get-AllTargetDevices -Adb $adb)
$targetDevs = @()
if ($FirstLoad -or $CheckedSerials.Count -eq 0) {
  $targetDevs = $devs
} else {
  $sel = @{}
  foreach ($s in $CheckedSerials) { $sel[$s] = $true }
  $targetDevs = @($devs | Where-Object { $sel.ContainsKey([string]$_.serial) })
}
$BgProgress.msg = "Loading repository list..."
$loaded = Load-RepoList -Token $Tok
$winCfg = Load-WinReposConfig
$BgProgress.msg = "Loaded $($loaded.repos.Count) repos from $($loaded.source)..."
$builds = @(Sync-BuildsData -Token $Tok -Repos $loaded.repos -Adb $adb -TargetDevices $targetDevs -InstalledDb $InstDb -ArtifactCache $ArtCache -WinConfig $winCfg -OnProgress {
  param($msg, $cur, $tot)
  $BgProgress.msg = [string]$msg
  $BgProgress.val = [int]$cur
  $BgProgress.max = [Math]::Max([int]$tot, 1)
})
Save-BuildsState $builds
return @{
  adb      = $adb
  devices  = $devs
  repos    = $loaded.repos
  winCfg   = $winCfg
  builds   = $builds
  instDb   = $InstDb
  artCache = $ArtCache
}
'@
  [void](Start-BgTask -ScriptBody $body -Params @{
    Tok            = $script:Token
    CheckedSerials = $checkedSerials
    FirstLoad      = $firstLoad
    InstDb         = $instClone
    ArtCache       = $artClone
  } -OnComplete {
    param($res, $err)
    if ($err) {
      Set-Status "Sync failed: $err"
      return
    }
    if ($res) {
      $script:Repos = @($res.repos)
      $script:WinConfig = $res.winCfg
      $script:Builds = New-Object System.Collections.Generic.List[hashtable]
      if ($res.builds) { foreach ($b in @($res.builds)) { $script:Builds.Add($b) } }
      $script:InstalledDb = $res.instDb
      $script:ArtifactCache = $res.artCache
      Apply-DeviceList -AdbPath ([string]$res.adb) -NewDevices $res.devices
      $outN = @($script:Builds | Where-Object { $_.status -eq "NEW" -or $_.status -eq "DIFF" }).Count
      $sameN = @($script:Builds | Where-Object { $_.status -eq "SAME" }).Count
      Set-Status "Synced $($script:Builds.Count) build item(s) | $sameN up to date | $outN ready to install" $Progress.Maximum $Progress.Maximum
    }
  })
}

$DevList.Add_ItemCheck({
  if ($script:SuppressItemCheck) { return }
  $Form.BeginInvoke([Action]{
    if (-not $script:SuppressItemCheck) { Render-Builds }
  }) | Out-Null
})

$BuildView.Add_DoubleClick({
  if ($BuildView.SelectedItems.Count -eq 0) { return }
  $item = $BuildView.SelectedItems[0].Tag
  if ($null -ne $item -and $item.kind -eq "exe") {
    $dir = if ($item.installDir) { $item.installDir } else { Get-WinRepoInstallDir $item.repo }
    if (-not (Test-Path $dir)) { $dir = $WinAppsDir }
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    Start-Process "explorer.exe" $dir
  }
})

$BtnRefreshDevs.Add_Click({
  Refresh-DeviceListAsync
})

$BtnWinRepos.Add_Click({ Show-WinReposDialog })

$BtnCheckAllDevs.Add_Click({
  if ($DevList.Items.Count -eq 0) { return }
  $anyUnchecked = $false
  for ($i = 0; $i -lt $DevList.Items.Count; $i++) {
    if (-not $DevList.GetItemChecked($i)) { $anyUnchecked = $true; break }
  }
  $script:SuppressItemCheck = $true
  try {
    for ($i = 0; $i -lt $DevList.Items.Count; $i++) {
      $DevList.SetItemChecked($i, $anyUnchecked)
    }
  } finally {
    $script:SuppressItemCheck = $false
  }
  Render-Builds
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
      Refresh-DeviceListAsync
    } else {
      Set-Status "Select or check a device to delete/hide."
    }
    return
  }
  foreach ($d in $targets) {
    if (-not $d.isWindows -and $script:AdbPath -and ($d.serial -match ':\d+$' -or $d.serial -match '_adb-tls-connect\._tcp')) {
      [void](Invoke-Native $script:AdbPath @("disconnect", $d.serial) 5000)
    }
    $script:HiddenDevices[$d.serial] = $true
  }
  Save-JsonMap $HiddenDevicesFile $script:HiddenDevices
  Refresh-DeviceListAsync
})

$BtnPairDevice.Add_Click({ Show-PairDeviceDialog })
$BtnSettings.Add_Click({ Show-SettingsDialog })
$BtnSync.Add_Click({ Run-Sync })

$BtnInstallAll.Add_Click({
  $checked = @(Get-CheckedDevices)
  if ($checked.Count -eq 0) {
    Set-Status "Check at least one target device first."
    return
  }
  $adbChecked = @($checked | Where-Object { -not $_.isWindows })
  $winChecked = @($checked | Where-Object { $_.isWindows }).Count -gt 0
  if ($adbChecked.Count -gt 0 -and -not $script:AdbPath -and -not $winChecked) {
    Set-Status "adb.exe not found - install Android SDK Platform Tools or check This PC for .exe updates."
    return
  }
  $buildsSnapshot = @($script:Builds | ForEach-Object { $_.Clone() })
  $instClone = @{}
  if ($script:InstalledDb) { foreach ($k in $script:InstalledDb.Keys) { $instClone[$k] = $script:InstalledDb[$k] } }
  Set-Status "Starting install across $($checked.Count) device(s)..." 0 1

  $body = @'
$ErrorActionPreference = "Stop"
$res = Install-BuildsToDevices -Adb $AdbPath -BuildItems $Builds -SelectedDevices $CheckedDevs -InstalledDb $InstDb -OnProgress {
  param($msg, $cur, $tot)
  $BgProgress.msg = [string]$msg
  $BgProgress.val = [int]$cur
  $BgProgress.max = [Math]::Max([int]$tot, 1)
}
$adbChecked = @($CheckedDevs | Where-Object { -not $_.isWindows })
foreach ($b in $Builds) {
  if ($b.kind -ne "exe" -and $adbChecked.Count -gt 0 -and $b.status -ne "FAILED" -and ($b.status -eq "NEW" -or $b.status -eq "DIFF") -and $b.apkPath) {
    $cmp = Compare-BuildWithDevices -Repo $b.repo -Pkg $b.pkg -ApkSha $b.sha -LatestRun $b.run -Adb $AdbPath -TargetDevices $adbChecked -InstalledDb $InstDb
    $b.status = $cmp.status
    $b.detail = $cmp.detail
    $b.installedRun = $cmp.installedRun
  }
}
Save-BuildsState $Builds
return @{
  res    = $res
  builds = $Builds
  instDb = $InstDb
  count  = $CheckedDevs.Count
}
'@
  [void](Start-BgTask -ScriptBody $body -Params @{
    AdbPath     = $script:AdbPath
    Builds      = $buildsSnapshot
    CheckedDevs = $checked
    InstDb      = $instClone
  } -OnComplete {
    param($data, $err)
    if ($err) {
      Set-Status "Install failed: $err"
      return
    }
    if ($data) {
      $script:Builds = New-Object System.Collections.Generic.List[hashtable]
      if ($data.builds) { foreach ($b in @($data.builds)) { $script:Builds.Add($b) } }
      $script:InstalledDb = $data.instDb
      Render-Builds
      $summary = "Install All complete | $($data.res.ok) succeeded, $($data.res.failed) failed across $($data.count) device(s)."
      if ($data.res.firstError) { $summary = "$summary $($data.res.firstError)" }
      Set-Status $summary $Progress.Maximum $Progress.Maximum
    }
  })
})

$Form.Add_Shown({
  $Form.BeginInvoke([Action]{
    if ($script:Builds.Count -gt 0) {
      Render-Builds
      $savedNote = if ($script:SavedBuildsAt) { " from $($script:SavedBuildsAt)" } else { "" }
      Set-Status "Restored $($script:Builds.Count) saved build(s)$savedNote. Scanning devices..."
    } else {
      Set-Status "Scanning devices..."
    }
    Refresh-DeviceListAsync -ThenSyncIfToken -ProbeGhCli
  }) | Out-Null
})

$Form.Add_FormClosing({
  Stop-BgTask
})

try {
  [void]$Form.ShowDialog()
} finally {
  Stop-BgTask
  if ($script:SingleInstanceMutex -and $script:OwnsMutex) {
    try { $script:SingleInstanceMutex.ReleaseMutex() } catch {}
    try { $script:SingleInstanceMutex.Dispose() } catch {}
  }
}

#endregion
