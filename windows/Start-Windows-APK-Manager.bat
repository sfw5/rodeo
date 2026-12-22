@echo off
setlocal
powershell -STA -NoProfile -ExecutionPolicy Bypass -File "%~dp0Windows-APK-Manager.ps1" %*
