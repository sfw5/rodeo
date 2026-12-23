package com.example

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import com.example.engine.ApkPackageInstaller
import com.example.engine.InstallLaunchResult
import com.example.widget.WidgetNotificationHelper
import com.example.widget.WidgetSyncEngine
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Trampoline activity in an isolated translucent task that launches the Android
 * system package installer directly over the home screen without opening
 * Archive Watcher's main UI, and reconciles widget state when the installer closes.
 */
class InstallTrampolineActivity : Activity() {

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    if (savedInstanceState != null) {
      finishAndRemoveTaskCompat()
      return
    }

    val apkPath = intent.getStringExtra(WidgetNotificationHelper.EXTRA_INSTALL_APK_PATH).orEmpty()
    if (apkPath.isBlank()) {
      finishAndRemoveTaskCompat()
      return
    }

    val apkFile = File(apkPath)
    if (!apkFile.exists() || !apkFile.isFile) {
      Toast.makeText(this, "APK file not found: ${apkFile.name}", Toast.LENGTH_SHORT).show()
      finishAndRemoveTaskCompat()
      return
    }

    if (!ApkPackageInstaller.canInstallPackages(this)) {
      Toast.makeText(this, "Enable 'Install unknown apps' permission to install", Toast.LENGTH_LONG).show()
      ApkPackageInstaller.openUnknownSourcesSettings(this)
      finishAndRemoveTaskCompat()
      return
    }

    val appCtx = applicationContext
    CoroutineScope(Dispatchers.IO).launch {
      WidgetSyncEngine.recordPendingInstall(appCtx, apkFile)
      val result = ApkPackageInstaller.launchPackageInstaller(appCtx, apkFile)
      android.os.Handler(android.os.Looper.getMainLooper()).post {
        when (result) {
          InstallLaunchResult.Launched -> Unit
          InstallLaunchResult.PermissionRequired -> {
            WidgetSyncEngine.clearPendingInstall(appCtx)
            Toast.makeText(appCtx, "Enable 'Install unknown apps' permission to install", Toast.LENGTH_LONG).show()
            ApkPackageInstaller.openUnknownSourcesSettings(appCtx)
          }
          is InstallLaunchResult.Error -> {
            WidgetSyncEngine.clearPendingInstall(appCtx)
            Toast.makeText(appCtx, result.message, Toast.LENGTH_LONG).show()
          }
        }
        finishAndRemoveTaskCompat()
      }
    }
  }

  private fun finishAndRemoveTaskCompat() {
    runCatching { finishAndRemoveTask() }.onFailure { finish() }
  }
}
