package com.example.widget

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.example.engine.ExportBuildPipeline
import com.example.engine.ExportFolderWatcher
import com.example.engine.ZipExtractionEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Lightweight background JobService that periodically checks tracked GitHub repos
 * and sweeps export `.zip` folders so new exports build automatically via Termux.
 */
class WidgetPeriodicSyncJobService : JobService() {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var activeJob: Job? = null

  override fun onStartJob(params: JobParameters?): Boolean {
    val cfg = WidgetSyncEngine.loadConfig(applicationContext)
    val exportReady = ExportFolderWatcher.loadConfig(applicationContext).isPipelineReady
    if (!cfg.autoWatchEnabled && !exportReady) {
      jobFinished(params, false)
      return false
    }
    activeJob?.cancel()
    activeJob =
      scope.launch {
        try {
          if (cfg.autoWatchEnabled && cfg.trackedRepos.isNotEmpty()) {
            WidgetSyncEngine.syncIfStale(applicationContext, minIntervalMs = 60_000L)
          }
          if (exportReady) {
            ZipExtractionEngine(applicationContext).cleanExportsPredatingInstalls()
            ExportBuildPipeline.runFullExportSweep(
              context = applicationContext,
              ignoreProcessed = false,
              dispatchReadyToUiOrNotify = true,
            )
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
    private const val JOB_ID = 7010
    private const val INTERVAL_MS = 15 * 60 * 1000L

    fun ensureScheduled(context: Context) {
      val appCtx = context.applicationContext
      val cfg = WidgetSyncEngine.loadConfig(appCtx)
      val exportReady = ExportFolderWatcher.loadConfig(appCtx).isPipelineReady
      val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
      val shouldWatchGitHub = cfg.autoWatchEnabled && cfg.trackedRepos.isNotEmpty()
      if (!shouldWatchGitHub && !exportReady) {
        scheduler.cancel(JOB_ID)
        return
      }
      val requiredNetwork =
        if (shouldWatchGitHub) JobInfo.NETWORK_TYPE_ANY else JobInfo.NETWORK_TYPE_NONE
      val existing = scheduler.allPendingJobs.firstOrNull { it.id == JOB_ID }
      if (existing != null && existing.networkType == requiredNetwork) return
      if (existing != null) {
        scheduler.cancel(JOB_ID)
      }
      val component = ComponentName(appCtx, WidgetPeriodicSyncJobService::class.java)
      val info =
        JobInfo.Builder(JOB_ID, component)
          .setRequiredNetworkType(requiredNetwork)
          .setPeriodic(INTERVAL_MS)
          .build()
      runCatching { scheduler.schedule(info) }
    }
  }
}
