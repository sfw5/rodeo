package com.example

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import com.example.engine.ApkPackageInstaller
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

    runCatching {
      WidgetSyncEngine.recordPendingInstall(applicationContext, apkFile)
      @Suppress("DEPRECATION")
      startActivityForResult(
        ApkPackageInstaller.buildInstallerViewIntent(this, apkFile, addNewTaskFlag = false),
        REQ_INSTALL,
      )
    }.onFailure { err ->
      WidgetSyncEngine.clearPendingInstall(applicationContext)
      Toast.makeText(this, err.message ?: "Failed to launch Android Package Installer", Toast.LENGTH_SHORT).show()
      finishAndRemoveTaskCompat()
    }
  }

  @Deprecated("Deprecated in Java")
  override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
    super.onActivityResult(requestCode, resultCode, data)
    if (requestCode == REQ_INSTALL) {
      val appCtx = applicationContext
      CoroutineScope(Dispatchers.IO).launch {
        val confirmed = WidgetSyncEngine.verifyPendingInstall(appCtx)
        WidgetSyncEngine.reconcileWithDevicePackages(appCtx)
        if (confirmed != null) {
          val runPart = if (confirmed.runNumber > 0) " #${confirmed.runNumber}" else ""
          val verb = if (confirmed.isUpdate) "Updated" else "Installed"
          android.os.Handler(android.os.Looper.getMainLooper()).post {
            Toast.makeText(appCtx, "$verb ${confirmed.repoSlug}$runPart successfully", Toast.LENGTH_LONG).show()
          }
        }
      }
      finishAndRemoveTaskCompat()
    }
  }

  private fun finishAndRemoveTaskCompat() {
    runCatching { finishAndRemoveTask() }.onFailure { finish() }
  }

  companion object {
    private const val REQ_INSTALL = 4101
  }
}
