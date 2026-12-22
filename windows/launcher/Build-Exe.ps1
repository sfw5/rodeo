$ErrorActionPreference = "Stop"

$LauncherDir = $PSScriptRoot
$WindowsDir = Split-Path -Parent $LauncherDir
$DistDir = Join-Path $LauncherDir "dist"
$SourceFile = Join-Path $LauncherDir "Launcher.cs"
$WebScript = Join-Path $WindowsDir "Windows-Web-App.ps1"
$WebHtml = Join-Path $WindowsDir "web\index.html"
$DesktopScript = Join-Path $WindowsDir "Windows-APK-Manager.ps1"

foreach ($req in @($SourceFile, $WebScript, $WebHtml, $DesktopScript)) {
  if (-not (Test-Path $req)) {
    throw "Required file missing: $req"
  }
}

$cscCandidates = @(
  (Join-Path $env:WINDIR "Microsoft.NET\Framework64\v4.0.30319\csc.exe"),
  (Join-Path $env:WINDIR "Microsoft.NET\Framework\v4.0.30319\csc.exe")
)
$CscExe = $cscCandidates | Where-Object { Test-Path $_ } | Select-Object -First 1
if (-not $CscExe) {
  throw "Could not find .NET Framework csc.exe compiler."
}

New-Item -ItemType Directory -Force -Path $DistDir | Out-Null

$WebExe = Join-Path $DistDir "ArchiveWatcher-Web.exe"
$WebArgs = @(
  "/nologo",
  "/optimize+",
  "/target:winexe",
  "/define:MODE_WEB",
  "/reference:System.Windows.Forms.dll",
  "/out:$WebExe",
  "/resource:$WebScript,ArchiveWatcher.App.ps1",
  "/resource:$WebHtml,ArchiveWatcher.index.html",
  $SourceFile
)
Write-Host "Building $WebExe ..." -ForegroundColor Cyan
& $CscExe @WebArgs
if ($LASTEXITCODE -ne 0) {
  throw "Failed to build ArchiveWatcher-Web.exe (exit $LASTEXITCODE)."
}

$DesktopExe = Join-Path $DistDir "ArchiveWatcher-Desktop.exe"
$DesktopArgs = @(
  "/nologo",
  "/optimize+",
  "/target:winexe",
  "/define:MODE_DESKTOP",
  "/reference:System.Windows.Forms.dll",
  "/out:$DesktopExe",
  "/resource:$DesktopScript,ArchiveWatcher.App.ps1",
  $SourceFile
)
Write-Host "Building $DesktopExe ..." -ForegroundColor Cyan
& $CscExe @DesktopArgs
if ($LASTEXITCODE -ne 0) {
  throw "Failed to build ArchiveWatcher-Desktop.exe (exit $LASTEXITCODE)."
}

Write-Host "Done. Executables created in: $DistDir" -ForegroundColor Green
