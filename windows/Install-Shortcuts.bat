@echo off
setlocal
set "SCRIPT=%~dp0Install-Shortcuts.ps1"
if not exist "%SCRIPT%" (
  echo [ERROR] Could not find Install-Shortcuts.ps1 next to this .bat file.
  pause
  exit /b 1
)
set "PSEXE=%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe"
if not exist "%PSEXE%" set "PSEXE=powershell.exe"
set "AW_SCRIPT=%SCRIPT%"
"%PSEXE%" -NoProfile -ExecutionPolicy Bypass -Command "try { Unblock-File -Path $env:AW_SCRIPT -ErrorAction SilentlyContinue } catch {}"
"%PSEXE%" -NoProfile -ExecutionPolicy Bypass -File "%SCRIPT%" %*
if errorlevel 1 (
  echo.
  echo [ERROR] Shortcut installation failed.
  pause
  exit /b 1
)
