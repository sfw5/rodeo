@echo off
setlocal
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0Windows-Web-App.ps1" %*
