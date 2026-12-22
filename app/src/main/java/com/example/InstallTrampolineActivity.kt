package com.example

import android.app.Activity
import android.os.Bundle
import android.widget.Toast
import com.example.engine.ApkPackageInstaller
import com.example.engine.InstallLaunchResult
import com.example.widget.WidgetNotificationHelper
import java.io.File

/**
 * Trampoline activity with a translucent theme that launches the Android system
 * package installer directly without opening Archive Watcher's main user interface.
 */
class InstallTrampolineActivity : Activity() {

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val apkPath = intent.getStringExtra(WidgetNotificationHelper.EXTRA_INSTALL_APK_PATH).orEmpty()
    if (apkPath.isBlank()) {
      finish()
      return
    }

    val apkFile = File(apkPath)
    if (!apkFile.exists() || !apkFile.isFile) {
      Toast.makeText(this, "APK file not found: ${apkFile.name}", Toast.LENGTH_SHORT).show()
      finish()
      return
    }

    when (val res = ApkPackageInstaller.launchPackageInstaller(this, apkFile)) {
      is InstallLaunchResult.Launched -> {
        // System package installer was launched directly over the home screen
      }
      is InstallLaunchResult.PermissionRequired -> {
        Toast.makeText(this, "Enable 'Install unknown apps' permission to install", Toast.LENGTH_LONG).show()
        ApkPackageInstaller.openUnknownSourcesSettings(this)
      }
      is InstallLaunchResult.Error -> {
        Toast.makeText(this, res.message, Toast.LENGTH_SHORT).show()
      }
    }
    finish()
  }
}
