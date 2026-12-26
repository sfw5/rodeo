package com.example.widget

import android.Manifest
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.example.engine.ExportBuildPipeline
import com.example.engine.ExportFolderWatcher
import com.example.engine.TermuxApkBuilder
import com.example.engine.ZipExtractionEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Lightweight background JobService that periodically checks tracked GitHub repos,
 * downloads/installs ready APKs, and sweeps export `.zip` folders even when the app is closed.
 */
class WidgetPeriodicSyncJobService : JobService() {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var activeJob: Job? = null

  override fun onStartJob(params: JobParameters?): Boolean {
    val cfg = WidgetSyncEngine.loadConfig(applicationContext)
    val exportCfg = ExportFolderWatcher.loadConfig(applicationContext)
    val termuxReady =
      TermuxApkBuilder.loadConfig(applicationContext).let { it.isTermuxInstalled && it.hasRunCommandPermission }
    val canRunExportSweep = exportCfg.autoPipelineEnabled && (exportCfg.isPipelineReady || termuxReady)
    if (!cfg.autoWatchEnabled && !canRunExportSweep) {
      jobFinished(params, false)
      return false
    }
    val isFollowUp = params?.jobId == JOB_ID_FOLLOWUP
    activeJob?.cancel()
    activeJob =
      scope.launch {
        try {
          var snap: WidgetSnapshot? = null
          if (cfg.autoWatchEnabled && cfg.trackedRepos.isNotEmpty()) {
            snap =
              if (isFollowUp) {
                WidgetSyncEngine.syncAllRepos(applicationContext, allowAutoDownload = true)
              } else {
                WidgetSyncEngine.syncIfStale(applicationContext, minIntervalMs = 60_000L)
              }
          }
          if (canRunExportSweep) {
            ZipExtractionEngine(applicationContext).cleanExportsPredatingInstalls()
            ExportBuildPipeline.runFullExportSweep(
              context = applicationContext,
              ignoreProcessed = false,
              dispatchReadyToUiOrNotify = true,
            )
          }
          val latestCfg = WidgetSyncEngine.loadConfig(applicationContext)
          if (latestCfg.autoWatchEnabled && !WidgetSyncService.isMonitorRunning.value) {
            val hasActiveBuild =
              (snap?.activeCount ?: 0) > 0 ||
                ExportBuildPipeline.loadActiveBuild(applicationContext) != null ||
                ExportBuildPipeline.getQueuedCount(applicationContext) > 0
            val delaySec =
              if (hasActiveBuild) {
                latestCfg.pollIntervalSeconds.coerceIn(15, 60)
              } else {
                latestCfg.pollIntervalSeconds.coerceIn(60, 300)
              }
            scheduleFollowUpCheck(applicationContext, delayMs = delaySec * 1000L)
          }
        } finally {
          jobFinished(params, false)
        }
      }
    return true
  }

  override fun onStopJob(params: JobParameters?): Boolean {
    activeJob?.cancel()
    return true
  }

  override fun onDestroy() {
    scope.cancel()
    super.onDestroy()
  }

  companion object {
    const val JOB_ID = 7010
    const val JOB_ID_FOLLOWUP = 7011
    private const val INTERVAL_MS = 15 * 60 * 1000L

    private fun hasBootPermission(context: Context): Boolean =
      ContextCompat.checkSelfPermission(context, Manifest.permission.RECEIVE_BOOT_COMPLETED) ==
        PackageManager.PERMISSION_GRANTED

    fun ensureScheduled(context: Context) {
      val appCtx = context.applicationContext
      val cfg = WidgetSyncEngine.loadConfig(appCtx)
      val exportCfg = ExportFolderWatcher.loadConfig(appCtx)
      val termuxReady =
        TermuxApkBuilder.loadConfig(appCtx).let { it.isTermuxInstalled && it.hasRunCommandPermission }
      val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
      val shouldWatchGitHub = cfg.autoWatchEnabled && cfg.trackedRepos.isNotEmpty()
      val shouldWatchExports = exportCfg.autoPipelineEnabled && (exportCfg.isPipelineReady || termuxReady)
      if (!shouldWatchGitHub && !shouldWatchExports) {
        scheduler.cancel(JOB_ID)
        scheduler.cancel(JOB_ID_FOLLOWUP)
        return
      }
      val requiredNetwork =
        if (shouldWatchGitHub) JobInfo.NETWORK_TYPE_ANY else JobInfo.NETWORK_TYPE_NONE
      val persist = hasBootPermission(appCtx)
      val existing = scheduler.allPendingJobs.firstOrNull { it.id == JOB_ID }
      if (existing != null && existing.networkType == requiredNetwork && existing.isPersisted == persist) return
      if (existing != null) {
        scheduler.cancel(JOB_ID)
      }
      val component = ComponentName(appCtx, WidgetPeriodicSyncJobService::class.java)
      val builder =
        JobInfo.Builder(JOB_ID, component)
          .setRequiredNetworkType(requiredNetwork)
          .setPeriodic(INTERVAL_MS)
      if (persist) {
        builder.setPersisted(true)
      }
      runCatching { scheduler.schedule(builder.build()) }
    }

    fun scheduleFollowUpCheck(context: Context, delayMs: Long = 30_000L) {
      val appCtx = context.applicationContext
      val cfg = WidgetSyncEngine.loadConfig(appCtx)
      val exportCfg = ExportFolderWatcher.loadConfig(appCtx)
      val termuxReady =
        TermuxApkBuilder.loadConfig(appCtx).let { it.isTermuxInstalled && it.hasRunCommandPermission }
      val shouldWatchGitHub = cfg.autoWatchEnabled && cfg.trackedRepos.isNotEmpty()
      val shouldWatchExports = exportCfg.autoPipelineEnabled && (exportCfg.isPipelineReady || termuxReady)
      if (!shouldWatchGitHub && !shouldWatchExports) return
      val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
      val safeDelay = delayMs.coerceIn(10_000L, 10L * 60L * 1000L)
      val requiredNetwork =
        if (shouldWatchGitHub) JobInfo.NETWORK_TYPE_ANY else JobInfo.NETWORK_TYPE_NONE
      val component = ComponentName(appCtx, WidgetPeriodicSyncJobService::class.java)
      val info =
        JobInfo.Builder(JOB_ID_FOLLOWUP, component)
          .setRequiredNetworkType(requiredNetwork)
          .setMinimumLatency(safeDelay)
          .setOverrideDeadline(safeDelay + 60_000L)
          .build()
      runCatching { scheduler.schedule(info) }
    }

    fun cancelFollowUpCheck(context: Context) {
      val scheduler = context.applicationContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
      runCatching { scheduler.cancel(JOB_ID_FOLLOWUP) }
    }
  }
}
