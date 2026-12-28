@echo off
setlocal EnableExtensions
set "PORT=8765"
set "PATH=%PATH%;%LOCALAPPDATA%\Android\Sdk\platform-tools;%USERPROFILE%\AppData\Local\Android\Sdk\platform-tools;%LOCALAPPDATA%\Microsoft\WinGet\Links;%ProgramFiles%\platform-tools"
where adb >nul 2>nul
if not errorlevel 1 goto :adb_ready
echo [Archive Watcher] 'adb' was not found in PATH.
where winget >nul 2>nul
if errorlevel 1 goto :missing_adb
set "INSTALL_ADB="
set /p "INSTALL_ADB=Install Android Platform Tools now via winget? [Y/N]: "
if /I not "%INSTALL_ADB%"=="Y" goto :missing_adb
winget install -e --id Google.PlatformTools --accept-package-agreements --accept-source-agreements
where adb >nul 2>nul
if not errorlevel 1 goto :adb_ready
:missing_adb
echo Install Android Platform Tools: winget install Google.PlatformTools
pause
exit /b 1
:adb_ready
set "SERIAL="
for /f "skip=1 tokens=1,2" %%A in ('adb devices') do (
  if "%%B"=="device" if not defined SERIAL set "SERIAL=%%A"
)
if not defined SERIAL (
  echo [Archive Watcher] No authorized Android device detected.
  echo Plug in via USB or connect Wireless ADB, and approve USB debugging on your phone.
  pause
  exit /b 1
)
adb -s "%SERIAL%" forward tcp:%PORT% tcp:%PORT% >nul
if errorlevel 1 (
  echo [Archive Watcher] Failed to forward port %PORT%.
  echo Make sure Archive Watcher is installed and 'PC Web Dashboard (ADB)' is enabled in Settings.
  pause
  exit /b 1
)
start "" "http://localhost:%PORT%"
exit /b 0
