@echo off
setlocal
set "SCRIPT=%~dp0Windows-Web-App.ps1"
if not exist "%SCRIPT%" (
  echo [ERROR] Could not find Windows-Web-App.ps1 next to this .bat file.
  echo Make sure you extracted the whole folder from the ZIP before running.
  pause
  exit /b 1
)
if not exist "%~dp0web\index.html" (
  echo [ERROR] Missing web\index.html folder next to this .bat file.
  echo Make sure you extracted the whole windows folder from the ZIP before running.
  pause
  exit /b 1
)
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%SCRIPT%" %*
if errorlevel 1 (
  echo.
  echo [ERROR] Windows Web App exited with an error.
  pause
  exit /b 1
)
