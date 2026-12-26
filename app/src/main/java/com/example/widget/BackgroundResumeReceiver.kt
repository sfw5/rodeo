package com.example.widget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.engine.ExportFolderWatcher
import com.example.engine.TermuxApkBuilder

/**
 * Resumes scheduled background build checks, auto-downloads, and auto-installs after a device
 * reboot or after Archive Watcher updates itself — without starting restricted foreground services
 * from BOOT_COMPLETED on Android 15+.
 */
class BackgroundResumeReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent?) {
    val action = intent?.action ?: return
    if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
      return
    }
    val appCtx = context.applicationContext
    WidgetPeriodicSyncJobService.ensureScheduled(appCtx)
    val cfg = WidgetSyncEngine.loadConfig(appCtx)
    val exportCfg = ExportFolderWatcher.loadConfig(appCtx)
    val termuxReady =
      TermuxApkBuilder.loadConfig(appCtx).let { it.isTermuxInstalled && it.hasRunCommandPermission }
    if (cfg.autoWatchEnabled || (exportCfg.autoPipelineEnabled && (exportCfg.isPipelineReady || termuxReady))) {
      WidgetPeriodicSyncJobService.scheduleFollowUpCheck(appCtx, delayMs = 15_000L)
    }
  }
}
