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
    val confirmApkPath = intent.getStringExtra(WidgetNotificationHelper.EXTRA_CONFIRM_INSTALL_APK_PATH)
    val confirmDisplayLabel = intent.getStringExtra(WidgetNotificationHelper.EXTRA_CONFIRM_DISPLAY_LABEL).orEmpty()
    val cancelNotifId = intent.getIntExtra(WidgetNotificationHelper.EXTRA_CANCEL_NOTIF_ID, -1)
    if (cancelNotifId > 0) {
      val mgr = getSystemService(NOTIFICATION_SERVICE) as? android.app.NotificationManager
      mgr?.cancel(cancelNotifId)
    }
    val stagedFolder = intent.getStringExtra(WidgetNotificationHelper.EXTRA_STAGED_FOLDER_PATH)
    val triggerExportScan = intent.getBooleanExtra("trigger_export_scan", false)
    val termuxBuildError = intent.getStringExtra(EXTRA_TERMUX_BUILD_ERROR).orEmpty()
    val requestTermuxPermission = intent.getBooleanExtra(EXTRA_REQUEST_TERMUX_PERMISSION, false)
    val openExportSettings = intent.getBooleanExtra(EXTRA_OPEN_EXPORT_SETTINGS, false)
    val setupReason = intent.getStringExtra(EXTRA_TERMUX_SETUP_REASON).orEmpty()
    val setupCommand = intent.getStringExtra(EXTRA_TERMUX_SETUP_COMMAND).orEmpty()
    if (!stagedFolder.isNullOrBlank()) {
      viewModel.refreshLocalStorage()
    }
    if (termuxBuildError.isNotBlank()) {
      viewModel.onTermuxBuildErrorFromTermux(termuxBuildError)
    }
    if (triggerExportScan) {
      viewModel.onTriggeredExportScanFromTermux()
    }
    if (requestTermuxPermission) {
      viewModel.triggerTermuxPermissionPromptFromIntent()
    }
    if (openExportSettings) {
      viewModel.openSettingsFromWidgetIntent()
    }
    if (setupReason.isNotBlank() && setupCommand.isNotBlank()) {
      viewModel.showTermuxSetupPromptFromWidget(setupReason, setupCommand)
    }
    val repoSlug = intent.getStringExtra(WidgetNotificationHelper.EXTRA_REPO_SLUG).orEmpty()
    val skipConfirmOnce = intent.getBooleanExtra(WidgetNotificationHelper.EXTRA_SKIP_CONFIRM_ONCE, false)
    if (!confirmApkPath.isNullOrBlank()) {
      viewModel.requestInstallConfirmationByPath(confirmApkPath, confirmDisplayLabel)
    } else if (!installApkPath.isNullOrBlank()) {
      viewModel.installApkByPath(
        apkPath = installApkPath,
        displayLabel = repoSlug,
        bypassConfirmation = skipConfirmOnce,
      )
    }
  }

  companion object {
    const val EXTRA_REQUEST_TERMUX_PERMISSION = "extra_request_termux_permission"
    const val EXTRA_OPEN_EXPORT_SETTINGS = "extra_open_export_settings"
    const val EXTRA_TERMUX_SETUP_REASON = "extra_termux_setup_reason"
    const val EXTRA_TERMUX_SETUP_COMMAND = "extra_termux_setup_command"
    const val EXTRA_TERMUX_BUILD_ERROR = "termux_build_error"
  }
}
