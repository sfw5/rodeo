# Windows APK Manager (Archive Watcher Companion)

Native Windows desktop GUI (built-in Windows Forms — zero extra installs) inside the same shared repository as **Archive Watcher** (Android) and the Termux helper (`app/src/main/assets/check-and-install-builds.sh`).

## What It Includes
- **Target Devices checklist:** Lists every connected USB and Wi-Fi ADB device with model, connection type, and CPU ABI so you can choose which devices receive updates.
- **Device Pairing dialog:** Built-in Wireless ADB pairing (`adb pair <ip>:<pairing_port> <code>`) and wireless connect (`adb connect <ip>:<connect_port>`), then auto-refreshes the device checklist.
- **Exact SHA-256 comparison:** Downloads the best ABI-matched `.apk` from each repo's latest passing GitHub Actions run and compares exact APK SHA-256 bytes against every checked device (ignoring static `versionCode`/`versionName`).
- **Install All:** One button installs all outdated (`NEW` / `DIFF`) builds sequentially to every checked device and updates their status to `SAME`.
- **Shared Repo Sync:** Pull/Push the exact same `repos.conf` file used by Android and Termux.

## Usage
- **GUI:** Double-click `Start-Windows-APK-Manager.bat` (or run `powershell -STA -ExecutionPolicy Bypass -File .\Windows-APK-Manager.ps1`).
- **CLI / Automation:** Add `-Headless` or `-AutoInstall` (optional `-SyncRepo owner/repo -Device <serial>`).

## Requirements on Windows
- Windows 10/11 (PowerShell is built in).
- Android SDK Platform Tools (`adb.exe`) on `PATH` or installed in `%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe`.
- USB Debugging or Wireless Debugging enabled on each target Android device.
