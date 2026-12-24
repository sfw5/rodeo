package com.example

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.example.ui.MainScreen
import com.example.ui.ZipAppViewModel
import com.example.ui.theme.ArchiveWatcherTheme
import com.example.widget.WidgetNotificationHelper

class MainActivity : ComponentActivity() {
  private val viewModel: ZipAppViewModel by viewModels()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    handleIncomingIntent(intent)

    setContent {
      ArchiveWatcherTheme {
        MainScreen(viewModel = viewModel)
      }
    }
  }

  override fun onStart() {
    super.onStart()
    WidgetNotificationHelper.onActivityStarted(this)
    viewModel.onAppForegrounded()
  }

  override fun onResume() {
    super.onResume()
    com.example.engine.ApkPackageInstaller.setActiveHost(this)
    viewModel.onAppResumed()
  }

  override fun onPause() {
    com.example.engine.ApkPackageInstaller.clearActiveHost(this)
    super.onPause()
  }

  override fun onStop() {
    WidgetNotificationHelper.onActivityStopped()
    viewModel.onAppBackgrounded()
    super.onStop()
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    handleIncomingIntent(intent)
  }

  private fun handleIncomingIntent(intent: Intent?) {
    if (intent == null) return
    val installApkPath = intent.getStringExtra(WidgetNotificationHelper.EXTRA_INSTALL_APK_PATH)
    val stagedFolder = intent.getStringExtra(WidgetNotificationHelper.EXTRA_STAGED_FOLDER_PATH)
    val triggerExportScan = intent.getBooleanExtra("trigger_export_scan", false)
    if (!stagedFolder.isNullOrBlank()) {
      viewModel.refreshLocalStorage()
    }
    if (triggerExportScan) {
      viewModel.onTriggeredExportScanFromTermux()
    }
    if (!installApkPath.isNullOrBlank()) {
      viewModel.installApkByPath(installApkPath)
    }
  }
}
