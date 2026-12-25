@echo off
setlocal
set "ROOT=%~dp0"
if exist "%ROOT%windows\launcher\dist\ArchiveWatcher-Desktop.exe" (
  start "" "%ROOT%windows\launcher\dist\ArchiveWatcher-Desktop.exe"
  exit /b 0
)
if exist "%ROOT%windows\Start-Windows-APK-Manager.bat" (
  call "%ROOT%windows\Start-Windows-APK-Manager.bat" %*
  exit /b %ERRORLEVEL%
)
echo [ERROR] Could not find windows\Start-Windows-APK-Manager.bat.
echo Make sure you extracted the entire ZIP folder before running.
pause
exit /b 1
