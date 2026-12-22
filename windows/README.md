# Windows APK Manager (Archive Watcher Companion)

Runs inside the same shared repository as **Archive Watcher** (Android) and the Termux helper (`app/src/main/assets/check-and-install-builds.sh`).

## Two Windows Views (Same Shared Config & Cache)
1. **Windows Web App View (Recommended):** Double-click `Start-Windows-Web-App.bat`. Starts a loopback-only local server (`http://127.0.0.1:47831/`) using built-in Windows PowerShell (no Node.js or Python needed) and opens as an app window in Edge/Chrome.
2. **Native Desktop GUI:** Double-click `Start-Windows-APK-Manager.bat` (Windows Forms).

## Features in Both Views
- **Target Devices checklist:** Lists every connected USB and Wi-Fi ADB device with model, connection type, and CPU ABI.
- **Device Pairing dialog:** Built-in Wireless ADB pairing (`adb pair <ip>:<pairing_port> <code>`) and wireless connect (`adb connect <ip>:<connect_port>`).
- **Exact SHA-256 comparison:** Downloads the best ABI-matched `.apk` from each repo's latest passing GitHub Actions run and compares exact APK SHA-256 bytes against every checked device (ignoring static `versionCode`/`versionName`).
- **Install All:** One button installs all outdated (`NEW` / `DIFF`) builds sequentially to every checked device and updates their status to `SAME`.
- **Shared Repo Sync:** Pull/Push the exact same `repos.conf` file used by Android and Termux.

## Requirements on Windows
- Windows 10/11 (PowerShell is built in).
- Android SDK Platform Tools (`adb.exe`) on `PATH` or installed in `%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe`.
- USB Debugging or Wireless Debugging enabled on each target Android device.
