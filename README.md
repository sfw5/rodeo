# Archive Watcher

Android companion app for monitoring GitHub APK builds, running the local Termux AI Studio export build pipeline, and mirroring controls to a PC browser over ADB.

## Windows PC Launcher (`ArchiveWatcher.bat`)

[`ArchiveWatcher.bat`](./ArchiveWatcher.bat) is packaged in the repository root and attached to every GitHub Release.

1. Install **Archive Watcher** on your Android phone and enable **PC Web Dashboard (ADB)** in **Settings**.
2. Connect your phone to your Windows PC over USB or Wireless ADB (with USB Debugging enabled).
3. Download [`ArchiveWatcher.bat`](./ArchiveWatcher.bat) (from the repo or the GitHub Release assets) and double-click it:
   - Automatically detects `adb` (including Android Studio SDK and WinGet installs) and offers to install `Google.PlatformTools` via `winget` if missing.
   - Finds your authorized device, forwards `tcp:8765`, and opens `http://localhost:8765` in your default browser.
4. You can also export or download `ArchiveWatcher.bat` anytime from **Settings -> Windows .bat** inside the Android app or **Win Shortcut** in the web dashboard.
