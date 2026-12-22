@echo off
setlocal
set "SCRIPT=%~dp0Windows-APK-Manager.ps1"
if not exist "%SCRIPT%" (
  echo [ERROR] Could not find Windows-APK-Manager.ps1 next to this .bat file.
  echo Make sure you extracted the whole folder from the ZIP before running.
  pause
  exit /b 1
)
powershell.exe -STA -NoProfile -ExecutionPolicy Bypass -File "%SCRIPT%" %*
if errorlevel 1 (
  echo.
  echo [ERROR] Windows APK Manager exited with an error.
  pause
  exit /b 1
)
