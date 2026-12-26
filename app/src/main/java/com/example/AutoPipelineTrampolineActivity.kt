package com.example

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import com.example.engine.ExportFolderWatcher
import com.example.engine.TermuxApkBuilder
import com.example.widget.AutoPipelineStatus
import com.example.widget.AutoPipelineWidgetEngine
import com.example.widget.WidgetNotificationHelper
import com.example.widget.WidgetSyncService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Translucent, zero-history trampoline launched by tapping the 1x1 Home Screen Auto Pipeline
 * widget. Because it runs as an active foreground Activity during widget click, Android grants
 * immediate exemption to start Termux's background pipeline service and Archive Watcher's scan
 * service cleanly without leaving a window open.
 */
class AutoPipelineTrampolineActivity : Activity() {

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    disableTransition()
    if (savedInstanceState != null) {
      finishSilently()
      return
    }

    val appCtx = applicationContext
    val exportCfg = ExportFolderWatcher.loadConfig(appCtx)
    val termuxCfg = TermuxApkBuilder.loadConfig(appCtx)

    if (termuxCfg.isTermuxInstalled && !termuxCfg.hasRunCommandPermission) {
      CoroutineScope(Dispatchers.IO).launch {
        AutoPipelineWidgetEngine.saveAndUpdateWidget(appCtx, AutoPipelineStatus.SETUP, "Permission needed")
      }
      startActivity(
        Intent(appCtx, MainActivity::class.java).apply {
          flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
          putExtra(MainActivity.EXTRA_REQUEST_TERMUX_PERMISSION, true)
        },
      )
      finishSilently()
      return
    }

    if (!exportCfg.autoPipelineEnabled) {
      CoroutineScope(Dispatchers.IO).launch {
        AutoPipelineWidgetEngine.saveAndUpdateWidget(appCtx, AutoPipelineStatus.SETUP, "Paused")
      }
      WidgetNotificationHelper.showDeduplicatedToast(
        context = appCtx,
        dedupeKey = "auto_pipe_disabled",
        message = "Auto Pipeline is turned off in Settings",
        cooldownMs = 15_000L,
        suppressInForeground = false,
        duration = Toast.LENGTH_SHORT,
      )
      startActivity(
        Intent(appCtx, MainActivity::class.java).apply {
          flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
          putExtra(MainActivity.EXTRA_OPEN_EXPORT_SETTINGS, true)
        },
      )
      finishSilently()
      return
    }

    if (!termuxCfg.isTermuxInstalled && !exportCfg.isPipelineReady) {
      CoroutineScope(Dispatchers.IO).launch {
        AutoPipelineWidgetEngine.saveAndUpdateWidget(appCtx, AutoPipelineStatus.SETUP, "Allow Download")
      }
      WidgetNotificationHelper.showDeduplicatedToast(
        context = appCtx,
        dedupeKey = "auto_pipe_allow_dl",
        message = "Allow /Download access or choose an Export Subfolder in Settings",
        cooldownMs = 15_000L,
        suppressInForeground = false,
        duration = Toast.LENGTH_LONG,
      )
      startActivity(
        Intent(appCtx, MainActivity::class.java).apply {
          flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
          putExtra(MainActivity.EXTRA_OPEN_EXPORT_SETTINGS, true)
        },
      )
      finishSilently()
      return
    }

    CoroutineScope(Dispatchers.IO).launch {
      AutoPipelineWidgetEngine.saveAndUpdateWidget(appCtx, AutoPipelineStatus.RUNNING, "Running…")
    }

    WidgetNotificationHelper.showDeduplicatedToast(
      context = appCtx,
      dedupeKey = "auto_pipe_running",
      message = "Running Auto Pipeline…",
      cooldownMs = 8_000L,
      suppressInForeground = false,
      duration = Toast.LENGTH_SHORT,
    )
    WidgetSyncService.start(appCtx, WidgetSyncService.ACTION_RUN_AUTO_PIPELINE)
    finishSilently()
  }

  private fun disableTransition() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
      overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
    } else {
      @Suppress("DEPRECATION")
      overridePendingTransition(0, 0)
    }
  }

  private fun finishSilently() {
    if (!isFinishing && !isDestroyed) {
      runCatching { finishAndRemoveTask() }.onFailure { finish() }
      disableTransition()
    }
  }
}
