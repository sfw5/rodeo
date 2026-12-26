package com.example.widget

import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import android.os.FileObserver
import android.os.IBinder
import androidx.core.content.ContextCompat
import androidx.glance.appwidget.updateAll
import com.example.engine.ExportBuildPipeline
import com.example.engine.ExportFolderWatcher
import com.example.engine.TermuxApkBuilder
import com.example.engine.TermuxStatusEvent
import com.example.web.LocalWebMirrorServer
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class WidgetSyncService : Service() {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var monitorJob: Job? = null
  private var fileObserverDebounceJob: Job? = null
  private val exportFileObservers = mutableListOf<FileObserver>()
  private val activeWatchJobs = ConcurrentHashMap<String, Job>()
  private var activeOneShotTasks = 0
  private var packageReceiverRegistered = false

  private val packageInstallReceiver =
    object : BroadcastReceiver() {
      override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val pkgName = intent.data?.schemeSpecificPart ?: return
        when (action) {
          Intent.ACTION_PACKAGE_ADDED, Intent.ACTION_PACKAGE_REPLACED -> {
            scope.launch {
              WidgetSyncEngine.markPackageInstalled(applicationContext, pkgName)
            }
          }
          Intent.ACTION_PACKAGE_REMOVED, Intent.ACTION_PACKAGE_FULLY_REMOVED -> {
            if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
            scope.launch {
              WidgetSyncEngine.reconcileWithDevicePackages(applicationContext)
            }
          }
        }
      }
    }

  override fun onCreate() {
    super.onCreate()
    WidgetNotificationHelper.ensureChannels(this)
    registerInstallReceiver()
    if (WidgetSyncEngine.loadConfig(applicationContext).webDashboardEnabled) {
      LocalWebMirrorServer.start(applicationContext)
      _isWebDashboardRunning.value = LocalWebMirrorServer.isRunning.value
    }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val cfg = WidgetSyncEngine.loadConfig(applicationContext)
    if (cfg.webDashboardEnabled) {
      LocalWebMirrorServer.start(applicationContext)
      _isWebDashboardRunning.value = LocalWebMirrorServer.isRunning.value
    }
    val action =
      intent?.action
        ?: when {
          cfg.autoWatchEnabled -> ACTION_START_MONITOR
          cfg.webDashboardEnabled -> ACTION_START_WEB_DASHBOARD
          else -> ACTION_REFRESH
        }
    when (action) {
      ACTION_STOP_MONITOR -> {
        WidgetSyncEngine.saveAutoWatchEnabled(applicationContext, false)
        WidgetPeriodicSyncJobService.ensureScheduled(applicationContext)
        WidgetPeriodicSyncJobService.cancelFollowUpCheck(applicationContext)
        stopMonitorLoop()
        if (activeOneShotTasks == 0 && !_isWebDashboardRunning.value) stopSelf()
        return if (_isWebDashboardRunning.value) START_STICKY else START_NOT_STICKY
      }

      ACTION_START_MONITOR -> {
        WidgetSyncEngine.saveAutoWatchEnabled(applicationContext, true)
        WidgetPeriodicSyncJobService.ensureScheduled(applicationContext)
        if (!startForegroundCompat("Watching GitHub builds & export .zips…", isMonitorMode = true)) {
          WidgetPeriodicSyncJobService.scheduleFollowUpCheck(applicationContext, delayMs = 15_000L)
          if (activeOneShotTasks == 0 && !_isWebDashboardRunning.value) stopSelf()
          return if (_isWebDashboardRunning.value) START_STICKY else START_NOT_STICKY
        }
        startMonitorLoop()
        return START_STICKY
      }

      ACTION_START_WEB_DASHBOARD -> {
        WidgetSyncEngine.saveWebDashboardEnabled(applicationContext, true)
        val started = LocalWebMirrorServer.start(applicationContext)
        _isWebDashboardRunning.value = started
        val port = LocalWebMirrorServer.activePort.value.takeIf { it > 0 } ?: LocalWebMirrorServer.DEFAULT_PORT
        if (!startForegroundCompat("ADB Web Dashboard active on 127.0.0.1:$port", isMonitorMode = _isMonitorRunning.value)) {
          if (!_isMonitorRunning.value && activeOneShotTasks == 0 && !started) stopSelf()
          return if (started || _isMonitorRunning.value) START_STICKY else START_NOT_STICKY
        }
        return START_STICKY
      }

      ACTION_STOP_WEB_DASHBOARD -> {
        WidgetSyncEngine.saveWebDashboardEnabled(applicationContext, false)
        LocalWebMirrorServer.stop()
        _isWebDashboardRunning.value = false
        if (activeOneShotTasks == 0 && !_isMonitorRunning.value) {
          stopSelf()
          return START_NOT_STICKY
        }
        return if (_isMonitorRunning.value) START_STICKY else START_NOT_STICKY
      }

      ACTION_WATCH_TERMUX_BUILD -> {
        val jobId = intent?.getStringExtra(EXTRA_TERMUX_JOB_ID).orEmpty()
        val projectName = intent?.getStringExtra(EXTRA_TERMUX_PROJECT_NAME).orEmpty().ifBlank { "Export" }
        val outputDir = intent?.getStringExtra(EXTRA_TERMUX_OUTPUT_DIR).orEmpty()
        val startedAtMs = intent?.getLongExtra(EXTRA_TERMUX_STARTED_AT_MS, System.currentTimeMillis()) ?: System.currentTimeMillis()
        val watchKey = jobId.ifBlank { outputDir.ifBlank { projectName } }
        if (!startForegroundCompat("Building $projectName in Termux…", isMonitorMode = _isMonitorRunning.value)) {
          WidgetPeriodicSyncJobService.scheduleFollowUpCheck(applicationContext, delayMs = 20_000L)
          if (!_isMonitorRunning.value && activeOneShotTasks == 0) stopSelf()
          return if (_isMonitorRunning.value) START_STICKY else START_NOT_STICKY
        }
        synchronized(this) { activeOneShotTasks++ }
        val previous = activeWatchJobs[watchKey]
        val watchJob =
          scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
              watchTermuxBuild(
                jobId = jobId,
                projectName = projectName,
                outputDir = outputDir,
                startedAtMs = startedAtMs,
              )
            } finally {
              val self = coroutineContext[Job]
              if (self != null) activeWatchJobs.remove(watchKey, self)
              finishOneShotTask()
            }
          }
        activeWatchJobs[watchKey] = watchJob
        previous?.cancel()
        watchJob.start()
        return if (_isMonitorRunning.value) START_STICKY else START_NOT_STICKY
      }

      else -> {
        val initialText =
          when (action) {
            ACTION_DOWNLOAD_ALL -> "Downloading ready builds…"
            ACTION_DOWNLOAD_REPO -> "Downloading build artifact…"
            ACTION_RUN_AUTO_PIPELINE -> "Running export auto-pipeline…"
            else -> "Syncing GitHub builds…"
          }
        val runningMonitor = _isMonitorRunning.value
        if (!startForegroundCompat(initialText, isMonitorMode = runningMonitor)) {
          WidgetPeriodicSyncJobService.scheduleFollowUpCheck(applicationContext, delayMs = 15_000L)
          if (!_isMonitorRunning.value && !_isWebDashboardRunning.value && activeOneShotTasks == 0) stopSelf()
          return if (_isMonitorRunning.value || _isWebDashboardRunning.value) START_STICKY else START_NOT_STICKY
        }
        synchronized(this) { activeOneShotTasks++ }
        scope.launch {
          try {
            when (action) {
              ACTION_REFRESH -> {
                val snap = WidgetSyncEngine.syncAllRepos(applicationContext)
                if (_isMonitorRunning.value) {
                  updateForegroundNotification(snap.summaryText)
                }
              }

              ACTION_DOWNLOAD_REPO -> {
                val slug = intent?.getStringExtra(EXTRA_REPO_SLUG).orEmpty()
                val forceInstall = intent?.getBooleanExtra(EXTRA_FORCE_INSTALL, false) == true
                val fromNotification = intent?.getBooleanExtra(EXTRA_FROM_NOTIFICATION, false) == true
                if (slug.isNotBlank()) {
                  WidgetSyncEngine.downloadAndExtractRepo(
                    context = applicationContext,
                    repoSlug = slug,
                    forceInstall = forceInstall,
                    forceNotify = fromNotification,
                  )
                }
              }

              ACTION_DOWNLOAD_ALL -> {
                val forceInstall = intent?.getBooleanExtra(EXTRA_FORCE_INSTALL, false) == true
                val readyRepos =
                  WidgetSyncEngine.loadSnapshot(applicationContext)
                    .repos
                    .filter { !it.isEffectivelyInstalled && it.stage == WidgetRepoStage.READY && it.downloadUrl.isNotBlank() }
                    .map { it.repoSlug }
                for (slug in readyRepos) {
                  WidgetSyncEngine.downloadAndExtractRepo(
                    context = applicationContext,
                    repoSlug = slug,
                    forceInstall = forceInstall,
                  )
                }
              }

              ACTION_RUN_AUTO_PIPELINE -> {
                val summary =
                  ExportBuildPipeline.runFullExportSweep(
                    context = applicationContext,
                    ignoreProcessed = false,
                    dispatchReadyToUiOrNotify = true,
                    ignoreDisabled = true,
                  )
                if (!summary.scanResult.errorMessage.isNullOrBlank()) {
                  WidgetNotificationHelper.showInstallErrorNotification(
                    context = applicationContext,
                    title = "Export Scan Issue",
                    message = summary.scanResult.errorMessage,
                    uniqueKey = "export_scan_error",
                  )
                }
              }
            }
          } finally {
            finishOneShotTask()
          }
        }
        return if (_isMonitorRunning.value || _isWebDashboardRunning.value) START_STICKY else START_NOT_STICKY
      }
    }
  }

  private fun startMonitorLoop() {
    if (monitorJob?.isActive == true) return
    _isMonitorRunning.value = true
    startExportFileObservers()
    monitorJob =
      scope.launch {
        while (isActive) {
          val cfg = WidgetSyncEngine.loadConfig(applicationContext)
          val exportCfg = ExportFolderWatcher.loadConfig(applicationContext)
          if (exportCfg.hasDownloadsAccess && exportFileObservers.isEmpty()) {
            startExportFileObservers()
          }
          var statusSummary = ""
          if (cfg.trackedRepos.isNotEmpty()) {
            val snap = WidgetSyncEngine.syncAllRepos(applicationContext, allowAutoDownload = true)
            statusSummary = snap.summaryText
          }
          if (exportCfg.autoPipelineEnabled &&
            (exportCfg.isPipelineReady || TermuxApkBuilder.loadConfig(applicationContext).let { it.isTermuxInstalled && it.hasRunCommandPermission })
          ) {
            val sweep =
              ExportBuildPipeline.runFullExportSweep(
                context = applicationContext,
                ignoreProcessed = false,
                dispatchReadyToUiOrNotify = true,
              )
            if (statusSummary.isBlank()) {
              statusSummary =
                when {
                  sweep.startedJob != null -> "Building ${sweep.startedJob.projectName} in Termux…"
                  sweep.readyApks.isNotEmpty() -> "${sweep.readyApks.size} export APK ready to install"
                  ExportBuildPipeline.loadActiveBuild(applicationContext) != null ->
                    "Building ${ExportBuildPipeline.loadActiveBuild(applicationContext)?.projectName.orEmpty()} in Termux…"
                  else -> "Watching ${exportCfg.folderLabel.ifBlank { "Download/" }} for new .zips"
                }
            }
          }
          if (statusSummary.isBlank()) {
            statusSummary = "Watching for GitHub builds & export .zips"
          }
          updateForegroundNotification(statusSummary)
          val waitMs = WidgetSyncEngine.loadConfig(applicationContext).pollIntervalSeconds.coerceIn(15, 300) * 1000L
          var remainingMs = waitMs
          while (isActive && remainingMs > 0L) {
            val hasActiveBuilds = WidgetSyncEngine.loadSnapshot(applicationContext).activeCount > 0
            if (!hasActiveBuilds) {
              delay(remainingMs)
              break
            }
            val stepMs = minOf(remainingMs, 4_000L)
            delay(stepMs)
            remainingMs -= stepMs
            if (isActive && remainingMs > 0L) {
              runCatching { BuildProgressGlanceWidget().updateAll(applicationContext) }
            }
          }
        }
      }
  }

  private fun startExportFileObservers() {
    stopExportFileObservers()
    val exportCfg = ExportFolderWatcher.loadConfig(applicationContext)
    if (!exportCfg.hasDownloadsAccess) return

    val dirsToWatch = linkedSetOf<File>()
    @Suppress("DEPRECATION")
    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
      ?.takeIf { it.exists() && it.isDirectory }
      ?.let { dirsToWatch.add(it) }

    val targetDir = File(TermuxApkBuilder.resolveExportTargetDir(exportCfg.treeUri))
    if (targetDir.exists() && targetDir.isDirectory) {
      dirsToWatch.add(targetDir)
    }
    val builtDir = File(targetDir, TermuxApkBuilder.BUILT_APK_SUBFOLDER)
    if (builtDir.exists() && builtDir.isDirectory) {
      dirsToWatch.add(builtDir)
    }

    val mask = FileObserver.CREATE or FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE
    for (dir in dirsToWatch) {
      val observer =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          object : FileObserver(dir, mask) {
            override fun onEvent(event: Int, path: String?) {
              onWatchedFileEvent(path)
            }
          }
        } else {
          @Suppress("DEPRECATION")
          object : FileObserver(dir.absolutePath, mask) {
            override fun onEvent(event: Int, path: String?) {
              onWatchedFileEvent(path)
            }
          }
        }
      runCatching {
        observer.startWatching()
        exportFileObservers.add(observer)
      }
    }
  }

  private fun onWatchedFileEvent(path: String?) {
    val name = path?.lowercase(Locale.US) ?: return
    if (!name.endsWith(".zip") && !name.endsWith(".apk")) return
    if (name.endsWith(".tmp") || name.endsWith(".crdownload") || name.endsWith(".part")) return
    fileObserverDebounceJob?.cancel()
    fileObserverDebounceJob =
      scope.launch {
        delay(2_000L)
        if (!ExportFolderWatcher.loadConfig(applicationContext).autoPipelineEnabled) return@launch
        ExportBuildPipeline.runFullExportSweep(
          context = applicationContext,
          ignoreProcessed = false,
          dispatchReadyToUiOrNotify = true,
        )
      }
  }

  private fun stopExportFileObservers() {
    fileObserverDebounceJob?.cancel()
    fileObserverDebounceJob = null
    exportFileObservers.forEach { observer ->
      runCatching { observer.stopWatching() }
    }
    exportFileObservers.clear()
  }

  private suspend fun watchTermuxBuild(
    jobId: String,
    projectName: String,
    outputDir: String,
    startedAtMs: Long,
  ) {
    if (outputDir.isBlank()) return
    val maxWaitMs = 15L * 60L * 1000L
    val silentDropTimeoutMs = 30_000L
    val deadlineMs = startedAtMs + maxWaitMs
    var lastReportedStatus = ""
    var sawAnyStatus = false

    while (scope.isActive && System.currentTimeMillis() < deadlineMs) {
      if (TermuxApkBuilder.isWatchFinishedSince(outputDir, startedAtMs, jobId)) {
        return
      }

      val liveStatus =
        TermuxApkBuilder.readLiveBuildStatus(outputDir, jobId)
          ?.takeIf { it.updatedAtMs >= startedAtMs - 2_000L }

      val freshApk =
        runCatching {
          File(outputDir).listFiles()
            ?.filter {
              it.isFile &&
                it.name.endsWith(".apk", ignoreCase = true) &&
                !it.name.endsWith(".tmp", ignoreCase = true) &&
                it.length() > 0L &&
                it.lastModified() >= startedAtMs - 1_500L
            }
            ?.maxByOrNull { it.lastModified() }
        }.getOrNull()

      if (liveStatus != null) {
        sawAnyStatus = true
        when (liveStatus.state) {
          "ERROR" -> {
            val reason =
              liveStatus.detail.ifBlank {
                TermuxApkBuilder.readLastBuildErrorLine(outputDir)
                  .ifBlank { "Termux build failed — check ArchiveWatcher_Built/last_build.log" }
              }
            val needsSetup =
              reason.contains("allow-external-apps", ignoreCase = true) ||
                reason.contains("not installed", ignoreCase = true) ||
                reason.contains("SDK", ignoreCase = true) ||
                reason.contains("storage", ignoreCase = true) ||
                reason.contains("permission", ignoreCase = true) ||
                reason.contains("Java", ignoreCase = true) ||
                reason.contains("unzip", ignoreCase = true)
            ExportBuildPipeline.onTermuxBuildCompleted(
              context = applicationContext,
              jobId = jobId,
              projectName = projectName,
              outputDir = outputDir,
              success = false,
              errorMessage = reason,
              needsSetup = needsSetup,
            )
            return
          }

          "DONE" -> {
            ExportBuildPipeline.onTermuxBuildCompleted(
              context = applicationContext,
              jobId = jobId,
              projectName = projectName,
              outputDir = outputDir,
              success = true,
              doneApkPath = liveStatus.detail,
            )
            return
          }

          else -> {
            val statusText = liveStatus.detail.ifBlank { "Building $projectName in Termux…" }
            if (statusText != lastReportedStatus) {
              lastReportedStatus = statusText
              TermuxApkBuilder.updateJobStatus(applicationContext, jobId, projectName, statusText)
              updateForegroundNotification("$projectName · $statusText")
              TermuxApkBuilder.emitStatusEvent(
                TermuxStatusEvent.Progress(
                  jobId = jobId,
                  projectName = projectName,
                  statusText = statusText,
                ),
              )
            }
          }
        }
      } else if (freshApk != null) {
        delay(1_000L)
        if (TermuxApkBuilder.isWatchFinishedSince(outputDir, startedAtMs, jobId)) return
        ExportBuildPipeline.onTermuxBuildCompleted(
          context = applicationContext,
          jobId = jobId,
          projectName = projectName,
          outputDir = outputDir,
          success = true,
          doneApkPath = freshApk.absolutePath,
        )
        return
      } else if (!sawAnyStatus && System.currentTimeMillis() - startedAtMs >= silentDropTimeoutMs) {
        val reason =
          "Termux did not start the build — enable 'allow-external-apps = true' in ~/.termux/termux.properties and disable battery optimization for Termux."
        ExportBuildPipeline.onTermuxBuildCompleted(
          context = applicationContext,
          jobId = jobId,
          projectName = projectName,
          outputDir = outputDir,
          success = false,
          errorMessage = reason,
          needsSetup = true,
        )
        return
      }

      val elapsedMs = System.currentTimeMillis() - startedAtMs
      delay(if (elapsedMs < 30_000L) 3_000L else 5_000L)
    }

    if (!TermuxApkBuilder.isWatchFinishedSince(outputDir, startedAtMs, jobId)) {
      val reason = "Timed out waiting for Termux build — check ArchiveWatcher_Built/last_build.log in Termux."
      ExportBuildPipeline.onTermuxBuildCompleted(
        context = applicationContext,
        jobId = jobId,
        projectName = projectName,
        outputDir = outputDir,
        success = false,
        errorMessage = reason,
        needsSetup = false,
      )
    }
  }

  private fun stopMonitorLoop() {
    stopExportFileObservers()
    monitorJob?.cancel()
    monitorJob = null
    _isMonitorRunning.value = false
  }

  private fun finishOneShotTask() {
    val shouldStop =
      synchronized(this) {
        activeOneShotTasks = (activeOneShotTasks - 1).coerceAtLeast(0)
        activeOneShotTasks == 0 && !_isMonitorRunning.value && !_isWebDashboardRunning.value
      }
    if (shouldStop) {
      stopSelf()
    }
  }

  private fun updateForegroundNotification(text: String) {
    val notif = WidgetNotificationHelper.buildSyncNotification(this, text, isMonitorMode = _isMonitorRunning.value)
    val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.notify(WidgetNotificationHelper.SYNC_NOTIF_ID, notif)
  }

  private fun startForegroundCompat(text: String, isMonitorMode: Boolean): Boolean {
    val notif = WidgetNotificationHelper.buildSyncNotification(this, text, isMonitorMode = isMonitorMode)
    return runCatching {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        startForeground(
          WidgetNotificationHelper.SYNC_NOTIF_ID,
          notif,
          ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
      } else {
        startForeground(WidgetNotificationHelper.SYNC_NOTIF_ID, notif)
      }
      true
    }.getOrDefault(false)
  }

  override fun onTaskRemoved(rootIntent: Intent?) {
    if (WidgetSyncEngine.loadConfig(applicationContext).autoWatchEnabled) {
      WidgetPeriodicSyncJobService.ensureScheduled(applicationContext)
      WidgetPeriodicSyncJobService.scheduleFollowUpCheck(applicationContext, delayMs = 15_000L)
    }
    super.onTaskRemoved(rootIntent)
  }

  override fun onTimeout(startId: Int, fgsType: Int) {
    // Android 15+ enforces a 6-hour daily cap on dataSync foreground services.
    // Stop cleanly and hand off to JobScheduler so closed-app downloads & installs continue uninterrupted.
    stopMonitorLoop()
    if (WidgetSyncEngine.loadConfig(applicationContext).autoWatchEnabled) {
      WidgetPeriodicSyncJobService.ensureScheduled(applicationContext)
      WidgetPeriodicSyncJobService.scheduleFollowUpCheck(applicationContext, delayMs = 60_000L)
    }
    stopSelf(startId)
  }

  private fun registerInstallReceiver() {
    if (packageReceiverRegistered) return
    val filter =
      IntentFilter().apply {
        addAction(Intent.ACTION_PACKAGE_ADDED)
        addAction(Intent.ACTION_PACKAGE_REPLACED)
        addAction(Intent.ACTION_PACKAGE_REMOVED)
        addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED)
        addDataScheme("package")
      }
    runCatching {
      ContextCompat.registerReceiver(
        this,
        packageInstallReceiver,
        filter,
        ContextCompat.RECEIVER_EXPORTED,
      )
      packageReceiverRegistered = true
    }
  }

  override fun onDestroy() {
    val shouldKeepBackgroundSync = WidgetSyncEngine.loadConfig(applicationContext).autoWatchEnabled
    stopMonitorLoop()
    LocalWebMirrorServer.stop()
    _isWebDashboardRunning.value = false
    if (shouldKeepBackgroundSync) {
      WidgetPeriodicSyncJobService.ensureScheduled(applicationContext)
      WidgetPeriodicSyncJobService.scheduleFollowUpCheck(applicationContext, delayMs = 30_000L)
    }
    if (packageReceiverRegistered) {
      runCatching { unregisterReceiver(packageInstallReceiver) }
      packageReceiverRegistered = false
    }
    scope.cancel()
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  companion object {
    const val ACTION_START_MONITOR = "com.example.widget.ACTION_START_MONITOR"
    const val ACTION_STOP_MONITOR = "com.example.widget.ACTION_STOP_MONITOR"
    const val ACTION_START_WEB_DASHBOARD = "com.example.widget.ACTION_START_WEB_DASHBOARD"
    const val ACTION_STOP_WEB_DASHBOARD = "com.example.widget.ACTION_STOP_WEB_DASHBOARD"
    const val ACTION_REFRESH = "com.example.widget.ACTION_REFRESH"
    const val ACTION_DOWNLOAD_REPO = "com.example.widget.ACTION_DOWNLOAD_REPO"
    const val ACTION_DOWNLOAD_ALL = "com.example.widget.ACTION_DOWNLOAD_ALL"
    const val ACTION_RUN_AUTO_PIPELINE = "com.example.widget.ACTION_RUN_AUTO_PIPELINE"
    const val ACTION_WATCH_TERMUX_BUILD = "com.example.widget.ACTION_WATCH_TERMUX_BUILD"
    const val EXTRA_REPO_SLUG = "extra_repo_slug"
    const val EXTRA_FORCE_INSTALL = "extra_force_install"
    const val EXTRA_FROM_NOTIFICATION = "extra_from_notification"
    const val EXTRA_TERMUX_JOB_ID = "extra_termux_job_id"
    const val EXTRA_TERMUX_PROJECT_NAME = "extra_termux_project_name"
    const val EXTRA_TERMUX_OUTPUT_DIR = "extra_termux_output_dir"
    const val EXTRA_TERMUX_STARTED_AT_MS = "extra_termux_started_at_ms"

    private val _isMonitorRunning = MutableStateFlow(false)
    val isMonitorRunning: StateFlow<Boolean> = _isMonitorRunning.asStateFlow()

    private val _isWebDashboardRunning = MutableStateFlow(false)
    val isWebDashboardRunning: StateFlow<Boolean> = _isWebDashboardRunning.asStateFlow()

    fun start(
      context: Context,
      action: String,
      repoSlug: String? = null,
      forceInstall: Boolean = false,
    ): Boolean {
      val intent =
        Intent(context, WidgetSyncService::class.java).apply {
          this.action = action
          if (!repoSlug.isNullOrBlank()) putExtra(EXTRA_REPO_SLUG, repoSlug)
          if (forceInstall) putExtra(EXTRA_FORCE_INSTALL, true)
        }
      return runCatching {
        ContextCompat.startForegroundService(context, intent)
        true
      }.getOrDefault(false)
    }

    fun startWatchTermuxBuild(
      context: Context,
      jobId: String,
      projectName: String,
      outputDir: String,
      startedAtMs: Long,
    ) {
      if (outputDir.isBlank()) return
      val intent =
        Intent(context, WidgetSyncService::class.java).apply {
          action = ACTION_WATCH_TERMUX_BUILD
          putExtra(EXTRA_TERMUX_JOB_ID, jobId)
          putExtra(EXTRA_TERMUX_PROJECT_NAME, projectName)
          putExtra(EXTRA_TERMUX_OUTPUT_DIR, outputDir)
          putExtra(EXTRA_TERMUX_STARTED_AT_MS, startedAtMs)
        }
      runCatching {
        ContextCompat.startForegroundService(context, intent)
      }
    }
  }
}
