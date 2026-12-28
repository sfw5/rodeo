package com.example.web

import java.util.Locale

data class PcShortcutSpec(
  val fileName: String,
  val contentType: String,
  val content: String,
)

object WebShortcutScripts {
  fun forOs(
    os: String,
    port: Int = LocalWebMirrorServer.DEFAULT_PORT,
  ): PcShortcutSpec {
    val safePort = port.takeIf { it > 0 } ?: LocalWebMirrorServer.DEFAULT_PORT
    return when (os.trim().lowercase(Locale.US)) {
      "mac", "macos", "darwin", "command" ->
        PcShortcutSpec(
          fileName = "ArchiveWatcher.command",
          contentType = "text/plain; charset=utf-8",
          content = buildPosixScript(safePort, includeOpenFallback = true),
        )
      "linux", "sh", "bash" ->
        PcShortcutSpec(
          fileName = "ArchiveWatcher.sh",
          contentType = "text/x-shellscript; charset=utf-8",
          content = buildPosixScript(safePort, includeOpenFallback = false),
        )
      else ->
        PcShortcutSpec(
          fileName = "ArchiveWatcher.bat",
          contentType = "text/plain; charset=utf-8",
          content = buildWindowsBat(safePort),
        )
    }
  }

  private fun buildWindowsBat(port: Int): String =
    listOf(
      "@echo off",
      "setlocal EnableExtensions",
      "set \"PORT=$port\"",
      "set \"PATH=%PATH%;%LOCALAPPDATA%\\Android\\Sdk\\platform-tools;%USERPROFILE%\\AppData\\Local\\Android\\Sdk\\platform-tools;%LOCALAPPDATA%\\Microsoft\\WinGet\\Links;%ProgramFiles%\\platform-tools\"",
      "where adb >nul 2>nul",
      "if not errorlevel 1 goto :adb_ready",
      "echo [Archive Watcher] 'adb' was not found in PATH.",
      "where winget >nul 2>nul",
      "if errorlevel 1 goto :missing_adb",
      "set \"INSTALL_ADB=\"",
      "set /p \"INSTALL_ADB=Install Android Platform Tools now via winget? [Y/N]: \"",
      "if /I not \"%INSTALL_ADB%\"==\"Y\" goto :missing_adb",
      "winget install -e --id Google.PlatformTools --accept-package-agreements --accept-source-agreements",
      "where adb >nul 2>nul",
      "if not errorlevel 1 goto :adb_ready",
      ":missing_adb",
      "echo Install Android Platform Tools: winget install Google.PlatformTools",
      "pause",
      "exit /b 1",
      ":adb_ready",
      "set \"SERIAL=\"",
      "for /f \"skip=1 tokens=1,2\" %%A in ('adb devices') do (",
      "  if \"%%B\"==\"device\" if not defined SERIAL set \"SERIAL=%%A\"",
      ")",
      "if not defined SERIAL (",
      "  echo [Archive Watcher] No authorized Android device detected.",
      "  echo Plug in via USB or connect Wireless ADB, and approve USB debugging on your phone.",
      "  pause",
      "  exit /b 1",
      ")",
      "adb -s \"%SERIAL%\" forward tcp:%PORT% tcp:%PORT% >nul",
      "if errorlevel 1 (",
      "  echo [Archive Watcher] Failed to forward port %PORT%.",
      "  echo Make sure Archive Watcher is installed and 'PC Web Dashboard (ADB)' is enabled in Settings.",
      "  pause",
      "  exit /b 1",
      ")",
      "start \"\" \"http://localhost:%PORT%\"",
      "exit /b 0",
    ).joinToString("\r\n") + "\r\n"

  private fun buildPosixScript(port: Int, includeOpenFallback: Boolean): String =
    buildString {
      append("#!/usr/bin/env bash\n")
      append("set -e\n")
      append("PORT=\"").append(port).append("\"\n")
      append("if ! command -v adb >/dev/null 2>&1; then\n")
      append("  echo \"[Archive Watcher] 'adb' was not found in PATH.\"\n")
      append("  echo \"Install Android Platform Tools and try again.\"\n")
      append("  read -r -p \"Press Enter to close...\"\n")
      append("  exit 1\n")
      append("fi\n")
      append("SERIAL=\$(adb devices | awk 'NR>1 && \$2==\"device\" {print \$1; exit}')\n")
      append("if [ -z \"\$SERIAL\" ]; then\n")
      append("  echo \"[Archive Watcher] No authorized Android device detected.\"\n")
      append("  echo \"Connect USB or Wireless ADB and approve USB debugging on your phone.\"\n")
      append("  read -r -p \"Press Enter to close...\"\n")
      append("  exit 1\n")
      append("fi\n")
      append("adb -s \"\$SERIAL\" forward \"tcp:\$PORT\" \"tcp:\$PORT\" >/dev/null\n")
      if (includeOpenFallback) {
        append("if command -v open >/dev/null 2>&1; then\n")
        append("  open \"http://localhost:\$PORT\"\n")
        append("elif command -v xdg-open >/dev/null 2>&1; then\n")
        append("  xdg-open \"http://localhost:\$PORT\" >/dev/null 2>&1 &\n")
        append("else\n")
        append("  echo \"Open http://localhost:\$PORT in your browser.\"\n")
        append("fi\n")
      } else {
        append("if command -v xdg-open >/dev/null 2>&1; then\n")
        append("  xdg-open \"http://localhost:\$PORT\" >/dev/null 2>&1 &\n")
        append("elif command -v open >/dev/null 2>&1; then\n")
        append("  open \"http://localhost:\$PORT\"\n")
        append("else\n")
        append("  echo \"Open http://localhost:\$PORT in your browser.\"\n")
        append("fi\n")
      }
    }
}
