# Windows APK Manager (Archive Watcher Companion)

Runs inside the same shared repository as **Archive Watcher** (Android) and the Termux helper (`app/src/main/assets/check-and-install-builds.sh`).

## Standalone `.exe` Packages (No PowerShell Command Needed)
Push changes to GitHub (or run **Actions -> Build Windows Executables -> Run workflow**) to download the `windows-executables` artifact containing:
- `ArchiveWatcher-Web.exe` — double-clickable Web App launcher (no console window).
- `ArchiveWatcher-Desktop.exe` — double-clickable native Windows Forms launcher (no console window).

You can also build them locally on Windows 10/11 by running `windows\launcher\Build-Exe.ps1` (uses Windows' built-in .NET Framework compiler; no extra installs required). Place `repos.conf` next to the `.exe` or at `%USERPROFILE%\.config\gh-android-watcher\repos.conf`.

## Script Launchers (Alternative)
1. **Windows Web App View:** Double-click `Start-Windows-Web-App.bat` (loopback `http://127.0.0.1:47831/`).
2. **Native Desktop GUI:** Double-click `Start-Windows-APK-Manager.bat` (Windows Forms).

## Features in Both Views
- **Saved Builds Status:** Restores the last synced build list and statuses from `%LOCALAPPDATA%\ArchiveWatcher\cache\builds_state.json` on every restart before auto-syncing.
- **Target Devices checklist:** Lists deduplicated USB and Wi-Fi ADB devices with persistent **Delete** / **Show Hidden** controls.
- **Device Pairing dialog:** Built-in Wireless ADB pairing (`adb pair <ip>:<pairing_port> <code>`) and wireless connect (`adb connect <ip>:<connect_port>`).
- **Exact SHA-256 comparison & Install All:** Downloads the best ABI-matched `.apk` from each repo's latest passing GitHub Actions run and installs outdated builds across every checked device.
- **Automatic Repo List:** Reads local `repos.conf` (or falls back to your GitHub account repositories).

## Requirements on Windows
- Windows 10/11.
- Android SDK Platform Tools (`adb.exe`) on `PATH` or installed in `%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe`.
- USB Debugging or Wireless Debugging enabled on each target Android device.
