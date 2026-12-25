@echo off
setlocal
set "SCRIPT=%~dp0Windows-APK-Manager.ps1"
if not exist "%SCRIPT%" (
  echo [ERROR] Could not find Windows-APK-Manager.ps1 next to this .bat file.
  echo Make sure you extracted the whole folder from the ZIP before running.
  pause
  exit /b 1
)

set "PSEXE=%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe"
if not exist "%PSEXE%" set "PSEXE=powershell.exe"

if /I "%~1"=="--console" goto :run_console
if /I "%~1"=="-Console" goto :run_console

REM Unblock scripts downloaded via ZIP and launch cleanly with no lingering console window.
set "AW_SCRIPT=%SCRIPT%"
set "AW_PSEXE=%PSEXE%"
set "AW_LOG=%LOCALAPPDATA%\ArchiveWatcher\cache\last-error-desktop.log"
set "AW_TITLE=Windows APK Manager"
set "AW_EAP=Stop"
"%PSEXE%" -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -Command "try { Unblock-File -Path $env:AW_SCRIPT -ErrorAction SilentlyContinue } catch {}; $code = 'try { $ErrorActionPreference = $env:AW_EAP; & $env:AW_SCRIPT -NoPause } catch { $m = ($_ | Out-String).Trim(); if (-not $m) { $m = $_.Exception.Message }; New-Item -ItemType Directory -Force -Path (Split-Path -Parent $env:AW_LOG) | Out-Null; Set-Content -Path $env:AW_LOG -Value $m -Encoding UTF8; Add-Type -AssemblyName System.Windows.Forms; [System.Windows.Forms.MessageBox]::Show($m, $env:AW_TITLE, 0, 16) | Out-Null; exit 1 }'; $enc = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($code)); Start-Process -FilePath $env:AW_PSEXE -ArgumentList @('-STA','-NoProfile','-ExecutionPolicy','Bypass','-WindowStyle','Hidden','-EncodedCommand',$enc) -WorkingDirectory (Split-Path -Parent $env:AW_SCRIPT) -WindowStyle Hidden"
exit /b 0

:run_console
shift
set "AW_SCRIPT=%SCRIPT%"
"%PSEXE%" -NoProfile -ExecutionPolicy Bypass -Command "try { Unblock-File -Path $env:AW_SCRIPT -ErrorAction SilentlyContinue } catch {}"
"%PSEXE%" -STA -NoProfile -ExecutionPolicy Bypass -File "%SCRIPT%" %1 %2 %3 %4 %5 %6 %7 %8 %9
if errorlevel 1 (
  echo.
  echo [ERROR] Windows APK Manager exited with an error.
  pause
  exit /b 1
)
