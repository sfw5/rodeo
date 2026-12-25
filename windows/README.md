# Windows APK Manager (Archive Watcher Companion)

Runs inside the same shared repository as **Archive Watcher** (Android) and the Termux helper (`app/src/main/assets/check-and-install-builds.sh`).

## Quick Start (One-Click)
1. **Launch immediately:** Double-click `Start-Windows-APK-Manager.bat` at the repo root (or in `windows\`). It automatically unblocks scripts downloaded from a ZIP and opens the GUI with **no lingering console window**.
2. **Pin to Desktop & Start Menu (optional, one-time):** Double-click `windows\Install-Shortcuts.bat` (or click **Create Shortcuts** inside **Settings**). It copies the app to `%LOCALAPPDATA%\ArchiveWatcher\app\` so shortcuts keep working even if you delete the extracted ZIP folder.
3. **Web App view:** Double-click `windows\Start-Windows-Web-App.bat` (loopback `http://127.0.0.1:47831/`). Re-launching it while already running reopens the app window instead of starting a second server.

Tip: Pass `--console` to either `.bat` file if you ever want live console output for troubleshooting.

## Standalone `.exe` Packages (No PowerShell Command Needed)
Push changes to GitHub (or run **Actions -> Build Windows Executables -> Run workflow**) to download the `windows-executables` artifact containing:
- `ArchiveWatcher-Web.exe` — double-clickable Web App launcher (no console window, reuses any running instance).
- `ArchiveWatcher-Desktop.exe` — double-clickable native Windows Forms launcher (no console window, single-instance guard).

You can also build them locally on Windows 10/11 by running `windows\launcher\Build-Exe.ps1` (uses Windows' built-in .NET Framework compiler; no extra installs required). Place `repos.conf` next to the `.exe` or at `%USERPROFILE%\.config\gh-android-watcher\repos.conf`.

## Features in Both Views
- **Saved Builds Status:** Restores the last synced build list and statuses from `%LOCALAPPDATA%\ArchiveWatcher\cache\builds_state.json` on every restart before auto-syncing.
- **Target Devices checklist:** Lists **This PC [Windows]** (for `.exe` artifacts) plus deduplicated USB and Wi-Fi ADB devices with persistent **Delete** / **Show Hidden** controls.
- **Windows `.exe` Repos:** Click **EXE Repos** to pick specific repos (or auto-detect `.exe` artifacts across tracked repos) deployed to `%LOCALAPPDATA%\ArchiveWatcher\Apps\<owner_repo>\`.
- **Device Pairing dialog:** Built-in Wireless ADB pairing (`adb pair <ip>:<pairing_port> <code>`) and wireless connect (`adb connect <ip>:<connect_port>`).
- **Exact SHA-256 comparison & Install All:** Downloads the best ABI-matched `.apk` (and `.exe` archives for This PC), updates outdated targets across every checked device, and automatically uninstalls/overwrites conflicting Android installations on signature, downgrade, or provider mismatches.
- **Automatic Repo List:** Reads local `repos.conf` (or falls back to your GitHub account repositories).

## Requirements on Windows
- Windows 10/11.
- Android SDK Platform Tools (`adb.exe`) on `PATH` or installed in `%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe`.
- USB Debugging or Wireless Debugging enabled on each target Android device.
