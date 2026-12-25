<#
  Installs Windows APK Manager to %LOCALAPPDATA%\ArchiveWatcher\app\
  and creates Desktop & Start Menu shortcuts so it can be launched with one click
  even after the original extracted ZIP folder is moved or deleted.
#>
param(
  [switch]$Quiet,
  [switch]$IncludeWeb = $true
)

$ErrorActionPreference = "Stop"

$SourceDir = $PSScriptRoot
$InstallRoot = Join-Path $env:LOCALAPPDATA "ArchiveWatcher\app"
$WebTargetDir = Join-Path $InstallRoot "web"
$ConfigDir = Join-Path $env:USERPROFILE ".config\gh-android-watcher"
$DesktopDir = [Environment]::GetFolderPath("Desktop")
$StartMenuDir = Join-Path ([Environment]::GetFolderPath("StartMenu")) "Programs\Archive Watcher"

function Safe-Copy([string]$Src, [string]$Dst) {
  if (Test-Path $Src) {
    $parent = Split-Path -Parent $Dst
    if ($parent -and -not (Test-Path $parent)) {
      New-Item -ItemType Directory -Force -Path $parent | Out-Null
    }
    if ((Resolve-Path $Src).Path -ne $Dst) {
      Copy-Item -Path $Src -Destination $Dst -Force
    }
    try { Unblock-File -Path $Dst -ErrorAction SilentlyContinue } catch {}
    return $true
  }
  return $false
}

New-Item -ItemType Directory -Force -Path $InstallRoot, $WebTargetDir, $ConfigDir, $StartMenuDir | Out-Null

# Unblock source scripts first if extracted from a downloaded ZIP.
try {
  Get-ChildItem -Path $SourceDir -File -ErrorAction SilentlyContinue | Unblock-File -ErrorAction SilentlyContinue
  $srcWeb = Join-Path $SourceDir "web"
  if (Test-Path $srcWeb) {
    Get-ChildItem -Path $srcWeb -File -ErrorAction SilentlyContinue | Unblock-File -ErrorAction SilentlyContinue
  }
} catch {}

$exeDesktopSrc = Join-Path $SourceDir "launcher\dist\ArchiveWatcher-Desktop.exe"
$exeWebSrc = Join-Path $SourceDir "launcher\dist\ArchiveWatcher-Web.exe"

$psDesktopDst = Join-Path $InstallRoot "Windows-APK-Manager.ps1"
$batDesktopDst = Join-Path $InstallRoot "Start-Windows-APK-Manager.bat"
$psWebDst = Join-Path $InstallRoot "Windows-Web-App.ps1"
$batWebDst = Join-Path $InstallRoot "Start-Windows-Web-App.bat"
$htmlWebDst = Join-Path $WebTargetDir "index.html"
$exeDesktopDst = Join-Path $InstallRoot "ArchiveWatcher-Desktop.exe"
$exeWebDst = Join-Path $InstallRoot "ArchiveWatcher-Web.exe"

[void](Safe-Copy (Join-Path $SourceDir "Windows-APK-Manager.ps1") $psDesktopDst)
[void](Safe-Copy (Join-Path $SourceDir "Start-Windows-APK-Manager.bat") $batDesktopDst)
[void](Safe-Copy (Join-Path $SourceDir "Windows-Web-App.ps1") $psWebDst)
[void](Safe-Copy (Join-Path $SourceDir "Start-Windows-Web-App.bat") $batWebDst)
[void](Safe-Copy (Join-Path $SourceDir "web\index.html") $htmlWebDst)
[void](Safe-Copy (Join-Path $SourceDir "Install-Shortcuts.ps1") (Join-Path $InstallRoot "Install-Shortcuts.ps1"))
[void](Safe-Copy (Join-Path $SourceDir "Install-Shortcuts.bat") (Join-Path $InstallRoot "Install-Shortcuts.bat"))

$hasDesktopExe = Safe-Copy $exeDesktopSrc $exeDesktopDst
$hasWebExe = Safe-Copy $exeWebSrc $exeWebDst

# Seed repos.conf once if the user does not already have one configured.
$targetReposConf = Join-Path $ConfigDir "repos.conf"
if (-not (Test-Path $targetReposConf)) {
  $repoCandidates = @(
    (Join-Path $SourceDir "repos.conf"),
    (Join-Path $SourceDir "..\repos.conf")
  )
  foreach ($cand in $repoCandidates) {
    if (Test-Path $cand) {
      Copy-Item -Path $cand -Destination $targetReposConf -Force
      break
    }
  }
}

$shell = New-Object -ComObject WScript.Shell

function New-AppShortcut([string]$LinkPath, [string]$Target, [string]$Arguments, [string]$WorkDir, [string]$Description, [int]$WindowStyle = 1) {
  $lnk = $shell.CreateShortcut($LinkPath)
  $lnk.TargetPath = $Target
  if ($Arguments) { $lnk.Arguments = $Arguments } else { $lnk.Arguments = "" }
  $lnk.WorkingDirectory = $WorkDir
  $lnk.Description = $Description
  $lnk.WindowStyle = $WindowStyle
  $lnk.IconLocation = "shell32.dll,21"
  $lnk.Save()
}

$desktopExeReady = ($hasDesktopExe -or (Test-Path $exeDesktopDst))
$webExeReady = ($hasWebExe -or (Test-Path $exeWebDst))

if ($desktopExeReady) {
  New-AppShortcut (Join-Path $DesktopDir "Windows APK Manager.lnk") $exeDesktopDst "" $InstallRoot "Launch Windows APK Manager (Archive Watcher)" 1
  New-AppShortcut (Join-Path $StartMenuDir "Windows APK Manager.lnk") $exeDesktopDst "" $InstallRoot "Launch Windows APK Manager (Archive Watcher)" 1
} elseif (Test-Path $batDesktopDst) {
  New-AppShortcut (Join-Path $DesktopDir "Windows APK Manager.lnk") $batDesktopDst "" $InstallRoot "Launch Windows APK Manager (Archive Watcher)" 7
  New-AppShortcut (Join-Path $StartMenuDir "Windows APK Manager.lnk") $batDesktopDst "" $InstallRoot "Launch Windows APK Manager (Archive Watcher)" 7
}

if ($IncludeWeb) {
  if ($webExeReady) {
    New-AppShortcut (Join-Path $DesktopDir "Windows APK Manager (Web).lnk") $exeWebDst "" $InstallRoot "Launch Windows APK Manager Web App" 1
    New-AppShortcut (Join-Path $StartMenuDir "Windows APK Manager (Web).lnk") $exeWebDst "" $InstallRoot "Launch Windows APK Manager Web App" 1
  } elseif (Test-Path $batWebDst) {
    New-AppShortcut (Join-Path $DesktopDir "Windows APK Manager (Web).lnk") $batWebDst "" $InstallRoot "Launch Windows APK Manager Web App" 7
    New-AppShortcut (Join-Path $StartMenuDir "Windows APK Manager (Web).lnk") $batWebDst "" $InstallRoot "Launch Windows APK Manager Web App" 7
  }
}

if (-not $Quiet) {
  Write-Host ""
  Write-Host "Windows APK Manager installed to: $InstallRoot" -ForegroundColor Green
  Write-Host "Created Desktop and Start Menu shortcuts:" -ForegroundColor Cyan
  if (Test-Path (Join-Path $DesktopDir "Windows APK Manager.lnk")) {
    Write-Host "  - Windows APK Manager"
  }
  if (Test-Path (Join-Path $DesktopDir "Windows APK Manager (Web).lnk")) {
    Write-Host "  - Windows APK Manager (Web)"
  }
  Write-Host ""
  Write-Host "You can now launch it from your Desktop or Start Menu anytime." -ForegroundColor Gray
  if ($Host.Name -eq "ConsoleHost" -and $env:ARCHIVE_WATCHER_NO_PAUSE -ne "1") {
    Read-Host "Press Enter to close" | Out-Null
  }
}
