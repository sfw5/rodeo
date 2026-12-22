@echo off
setlocal
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0Windows-APK-Manager.ps1" %*
echo.
pause
