# Windows APK Manager (Archive Watcher Companion)

Runs in the same shared repository as **Archive Watcher** (Android) and the Termux helper (`app/src/main/assets/check-and-install-builds.sh`).

## Shared Repository Setup
All three platforms read and write the exact same plain-text `repos.conf` format (`owner/repo`, one per line):
- **Android (Archive Watcher):** Settings → **Shared Repo Sync & Windows** → enter your shared GitHub repo (e.g. `owner/my-config`) and file path (`repos.conf`), then tap **Push** or **Pull**. You can also **Import** / **Export** `repos.conf` or tap **Share Windows Script** to send `Windows-APK-Manager.ps1` to your PC.
- **Windows:** Double-click `Start-Windows-APK-Manager.bat` (or run `.\Windows-APK-Manager.ps1 -SyncRepo owner/my-config`).
- **Termux:** Uses `~/.config/gh-android-watcher/repos.conf`.

## What Windows APK Manager Does
- Uses your GitHub token (`GITHUB_TOKEN`, `%USERPROFILE%\.config\gh-android-watcher\token`, or `gh auth token`).
- Discovers up to 100 recently pushed repositories if no `repos.conf` is found.
- Downloads the best ABI-matched `.apk` from the latest passing GitHub Actions run and prints direct GitHub repo & artifact links for every build.
- Compares the **exact SHA-256 fingerprint** of each build against the APK installed on your phone over ADB (USB or Wi-Fi), ignoring static `versionCode`/`versionName`.
- Pushes one or all outdated APKs straight to your phone with `adb install -r -d`.

## Requirements on Windows
- Windows 10/11 (PowerShell is built in).
- Android SDK Platform Tools (`adb.exe`) on `PATH` or installed in `%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe`.
- USB Debugging or Wireless Debugging enabled on your Android phone.
