package com.example.widget

import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import java.io.File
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
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val action = intent?.action ?: ACTION_REFRESH
    when (action) {
      ACTION_STOP_MONITOR -> {
        WidgetSyncEngine.saveAutoWatchEnabled(applicationContext, false)
        WidgetPeriodicSyncJobService.ensureScheduled(applicationContext)
        stopMonitorLoop()
        if (activeOneShotTasks == 0) stopSelf()
        return START_NOT_STICKY
      }

      ACTION_START_MONITOR -> {
        WidgetSyncEngine.saveAutoWatchEnabled(applicationContext, true)
        WidgetPeriodicSyncJobService.ensureScheduled(applicationContext)
        startForegroundCompat("Monitoring GitHub builds…", isMonitorMode = true)
        startMonitorLoop()
        return START_STICKY
      }

      ACTION_WATCH_TERMUX_BUILD -> {
        val jobId = intent?.getStringExtra(EXTRA_TERMUX_JOB_ID).orEmpty()
        val projectName = intent?.getStringExtra(EXTRA_TERMUX_PROJECT_NAME).orEmpty().ifBlank { "Export" }
        val outputDir = intent?.getStringExtra(EXTRA_TERMUX_OUTPUT_DIR).orEmpty()
        val startedAtMs = intent?.getLongExtra(EXTRA_TERMUX_STARTED_AT_MS, System.currentTimeMillis()) ?: System.currentTimeMillis()
        val watchKey = outputDir.ifBlank { jobId.ifBlank { projectName } }
        startForegroundCompat("Building $projectName in Termux…", isMonitorMode = _isMonitorRunning.value)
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
            ACTION_RUN_AUTO_PIPELINE -> "Running Download auto-pipeline…"
            else -> "Syncing GitHub builds…"
          }
        val runningMonitor = _isMonitorRunning.value
        startForegroundCompat(initialText, isMonitorMode = runningMonitor)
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
                val exportCfg = com.example.engine.ExportFolderWatcher.loadConfig(applicationContext)
                if (exportCfg.isPipelineReady) {
                  val scanResult =
                    com.example.engine.ExportFolderWatcher.scanExportFolder(
                      applicationContext,
                      ignoreProcessed = false,
                    )
                  val validSources =
                    scanResult.sourceProjectsToBuild.filter { it.sharedZipPath.isNotBlank() }
                  if (validSources.isNotEmpty()) {
                    val variant = com.example.engine.TermuxApkBuilder.loadConfig(applicationContext).buildVariant
                    var startedAny = false
                    var lastFailureMsg: String? = null
                    for (src in validSources) {
                      val launchRes =
                        com.example.engine.TermuxApkBuilder.launchBuild(
                          context = applicationContext,
                          projectName = src.projectName,
                          zipName = src.zipName,
                          extractedSourceDir = src.extractedProjectDir,
                          sharedInputPath = src.sharedZipPath,
                          sharedOutputDir = src.sharedOutputDir,
                          variant = variant,
                          background = true,
                          minVersionCode = if (src.installedVersionCode > 0L) src.installedVersionCode + 1L else 0L,
                        )
                      when (launchRes) {
                        is com.example.engine.TermuxLaunchResult.Started -> startedAny = true
                        is com.example.engine.TermuxLaunchResult.TermuxNotInstalled ->
                          lastFailureMsg = "Termux is not installed — install Termux to build ${src.projectName}."
                        is com.example.engine.TermuxLaunchResult.PermissionRequired ->
                          lastFailureMsg = "Allow Termux RUN_COMMAND permission in Archive Watcher to build ${src.projectName}."
                        is com.example.engine.TermuxLaunchResult.LaunchFailed ->
                          lastFailureMsg = launchRes.reason
                      }
                    }
                    if (startedAny) {
                      AutoPipelineWidgetEngine.saveAndUpdateWidget(
                        applicationContext,
                        AutoPipelineStatus.RUNNING,
                        if (validSources.size == 1) validSources.first().projectName else "${validSources.size} apps",
                      )
                    } else {
                      val errMsg = lastFailureMsg ?: "Could not start Termux build."
                      AutoPipelineWidgetEngine.saveAndUpdateWidget(
                        applicationContext,
                        AutoPipelineStatus.SETUP,
                        "Termux setup",
                      )
                      WidgetNotificationHelper.showInstallErrorNotification(
                        context = applicationContext,
                        title = "Termux Build Needed",
                        message = errMsg,
                        uniqueKey = "termux_launch_error",
                      )
                    }
                  } else if (scanResult.readyToInstall.isNotEmpty()) {
                    val widgetCfg = WidgetSyncEngine.loadConfig(applicationContext)
                    val inForeground = WidgetNotificationHelper.isAppInForeground()
                    AutoPipelineWidgetEngine.saveAndUpdateWidget(
                      applicationContext,
                      AutoPipelineStatus.DONE,
                      "${scanResult.readyToInstall.size} APK",
                    )
                    if (!inForeground && widgetCfg.notificationsEnabled && WidgetNotificationHelper.hasPermission(applicationContext)) {
                      for (candidate in scanResult.readyToInstall) {
                        val confirmInfo =
                          com.example.engine.ApkPackageInstaller.inspectInstallConfirmation(
                            context = applicationContext,
                            apkFile = candidate.apkFile,
                            displayLabel = candidate.zipName,
                          )
                        val compat =
                          com.example.engine.ApkPackageInstaller.checkInstallCompatibility(
                            context = applicationContext,
                            apkFile = candidate.apkFile,
                          )
                        WidgetNotificationHelper.showInstallConfirmationNotification(
                          context = applicationContext,
                          apkFile = candidate.apkFile,
                          displayLabel = confirmInfo.displayLabel,
                          isUpdate = confirmInfo.isUpdate,
                          packageName = confirmInfo.packageName,
                          versionName = confirmInfo.newVersionName,
                          fileSizeBytes = confirmInfo.fileSizeBytes,
                          hasSignatureMismatch = compat is com.example.engine.InstallCompatibility.SignatureMismatch,
                          hasVersionDowngrade = compat is com.example.engine.InstallCompatibility.VersionDowngrade,
                        )
                      }
                    } else {
                      val firstApk = scanResult.readyToInstall.first()
                      val confirmInfo =
                        com.example.engine.ApkPackageInstaller.inspectInstallConfirmation(
                          context = applicationContext,
                          apkFile = firstApk.apkFile,
                          displayLabel = firstApk.zipName,
                        )
                      val compat =
                        com.example.engine.ApkPackageInstaller.checkInstallCompatibility(
                          context = applicationContext,
                          apkFile = firstApk.apkFile,
                        )
                      val isMismatch = compat is com.example.engine.InstallCompatibility.SignatureMismatch
                      if (widgetCfg.confirmBeforeInstall || isMismatch) {
                        runCatching {
                          startActivity(
                            Intent(applicationContext, com.example.MainActivity::class.java).apply {
                              addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK or
                                  Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                  Intent.FLAG_ACTIVITY_CLEAR_TOP,
                              )
                              if (isMismatch) {
                                putExtra(
                                  WidgetNotificationHelper.EXTRA_INSTALL_APK_PATH,
                                  firstApk.apkFile.absolutePath,
                                )
                                putExtra(
                                  WidgetNotificationHelper.EXTRA_REPO_SLUG,
                                  confirmInfo.displayLabel,
                                )
                                putExtra(WidgetNotificationHelper.EXTRA_SKIP_CONFIRM_ONCE, true)
                              } else {
                                putExtra(
                                  WidgetNotificationHelper.EXTRA_CONFIRM_INSTALL_APK_PATH,
                                  firstApk.apkFile.absolutePath,
                                )
                                putExtra(
                                  WidgetNotificationHelper.EXTRA_CONFIRM_DISPLAY_LABEL,
                                  confirmInfo.displayLabel,
                                )
                              }
                            },
                          )
                        }
                      } else {
                        runCatching {
                          startActivity(
                            Intent(applicationContext, com.example.InstallTrampolineActivity::class.java).apply {
                              addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                              putExtra(WidgetNotificationHelper.EXTRA_INSTALL_APK_PATH, firstApk.apkFile.absolutePath)
                              putExtra(WidgetNotificationHelper.EXTRA_REPO_SLUG, confirmInfo.displayLabel)
                            },
                          )
                        }
                      }
                    }
                  } else if (!scanResult.errorMessage.isNullOrBlank()) {
                    AutoPipelineWidgetEngine.saveAndUpdateWidget(
                      applicationContext,
                      AutoPipelineStatus.READY,
                    )
                    WidgetNotificationHelper.showInstallErrorNotification(
                      context = applicationContext,
                      title = "Export Scan Issue",
                      message = scanResult.errorMessage,
                      uniqueKey = "export_scan_error",
                    )
                  } else {
                    delay(1200L)
                    AutoPipelineWidgetEngine.saveAndUpdateWidget(
                      applicationContext,
                      AutoPipelineStatus.READY,
                    )
                  }
                } else {
                  delay(1200L)
                  AutoPipelineWidgetEngine.saveAndUpdateWidget(
                    applicationContext,
                    AutoPipelineStatus.READY,
                  )
                }
              }
            }
          } finally {
            finishOneShotTask()
          }
        }
        return if (_isMonitorRunning.value) START_STICKY else START_NOT_STICKY
      }
    }
  }

  private fun startMonitorLoop() {
    if (monitorJob?.isActive == true) return
    _isMonitorRunning.value = true
    monitorJob =
      scope.launch {
        while (isActive) {
          val cfg = WidgetSyncEngine.loadConfig(applicationContext)
          if (cfg.trackedRepos.isNotEmpty()) {
            val snap = WidgetSyncEngine.syncAllRepos(applicationContext, allowAutoDownload = true)
            updateForegroundNotification(snap.summaryText)
          } else {
            updateForegroundNotification("Add a GitHub repo to monitor builds")
          }
          val waitSec = WidgetSyncEngine.loadConfig(applicationContext).pollIntervalSeconds.coerceIn(15, 300)
          delay(waitSec * 1000L)
        }
      }
  }

  private suspend fun watchTermuxBuild(
    jobId: String,
    projectName: String,
    outputDir: String,
    startedAtMs: Long,
  ) {
    if (outputDir.isBlank()) return
    val maxWaitMs = 15L * 60L * 1000L
    val silentDropTimeoutMs = 15_000L
    val deadlineMs = startedAtMs + maxWaitMs
    var lastReportedStatus = ""
    var sawAnyStatus = false

    while (scope.isActive && System.currentTimeMillis() < deadlineMs) {
      if (com.example.engine.TermuxApkBuilder.isWatchFinishedSince(outputDir, startedAtMs)) {
        return
      }

      val liveStatus =
        com.example.engine.TermuxApkBuilder.readLiveBuildStatus(outputDir)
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
                com.example.engine.TermuxApkBuilder.readLastBuildErrorLine(outputDir)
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
            com.example.engine.TermuxApkBuilder.markWatchFinished(outputDir)
            com.example.engine.TermuxApkBuilder.updateJobStatus(applicationContext, jobId, projectName, "Failed: $reason")
            com.example.engine.TermuxApkBuilder.emitStatusEvent(
              com.example.engine.TermuxStatusEvent.Failed(
                jobId = jobId,
                projectName = projectName,
                outputDir = outputDir,
                message = reason,
                needsSetup = needsSetup,
              ),
            )
            AutoPipelineWidgetEngine.saveAndUpdateWidget(
              applicationContext,
              if (needsSetup) AutoPipelineStatus.SETUP else AutoPipelineStatus.READY,
              if (needsSetup) "Termux setup" else "Build failed",
            )
            WidgetNotificationHelper.showInstallErrorNotification(
              context = applicationContext,
              title = "Build Failed · $projectName",
              message = reason,
              uniqueKey = "termux_build_$projectName",
            )
            return
          }

          "DONE" -> {
            handleWatchedBuildReady(jobId, projectName, outputDir, liveStatus.detail)
            return
          }

          else -> {
            val statusText = liveStatus.detail.ifBlank { "Building $projectName in Termux…" }
            if (statusText != lastReportedStatus) {
              lastReportedStatus = statusText
              updateForegroundNotification("$projectName · $statusText")
              com.example.engine.TermuxApkBuilder.updateJobStatus(applicationContext, jobId, projectName, statusText)
              com.example.engine.TermuxApkBuilder.emitStatusEvent(
                com.example.engine.TermuxStatusEvent.Progress(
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
        if (com.example.engine.TermuxApkBuilder.isWatchFinishedSince(outputDir, startedAtMs)) return
        handleWatchedBuildReady(jobId, projectName, outputDir, freshApk.absolutePath)
        return
      } else if (!sawAnyStatus && System.currentTimeMillis() - startedAtMs >= silentDropTimeoutMs) {
        val reason =
          "Termux did not start the build — enable 'allow-external-apps = true' in ~/.termux/termux.properties and disable battery optimization for Termux, or tap Cmd to run manually."
        com.example.engine.TermuxApkBuilder.markWatchFinished(outputDir)
        com.example.engine.TermuxApkBuilder.updateJobStatus(applicationContext, jobId, projectName, "Failed: $reason")
        com.example.engine.TermuxApkBuilder.emitStatusEvent(
          com.example.engine.TermuxStatusEvent.Failed(
            jobId = jobId,
            projectName = projectName,
            outputDir = outputDir,
            message = reason,
            needsSetup = true,
          ),
        )
        AutoPipelineWidgetEngine.saveAndUpdateWidget(
          applicationContext,
          AutoPipelineStatus.SETUP,
          "Termux setup",
        )
        WidgetNotificationHelper.showInstallErrorNotification(
          context = applicationContext,
          title = "Termux Didn't Start · $projectName",
          message = reason,
          uniqueKey = "termux_silent_drop_$projectName",
        )
        return
      }

      val elapsedMs = System.currentTimeMillis() - startedAtMs
      delay(if (elapsedMs < 30_000L) 3_000L else 5_000L)
    }

    if (!com.example.engine.TermuxApkBuilder.isWatchFinishedSince(outputDir, startedAtMs)) {
      val reason = "Timed out waiting for Termux build — check Termux or tap Cmd to view the command."
      com.example.engine.TermuxApkBuilder.updateJobStatus(applicationContext, jobId, projectName, "Failed: $reason")
      com.example.engine.TermuxApkBuilder.emitStatusEvent(
        com.example.engine.TermuxStatusEvent.Failed(
          jobId = jobId,
          projectName = projectName,
          outputDir = outputDir,
          message = reason,
          needsSetup = false,
        ),
      )
      AutoPipelineWidgetEngine.saveAndUpdateWidget(applicationContext, AutoPipelineStatus.READY)
      WidgetNotificationHelper.showInstallErrorNotification(
        context = applicationContext,
        title = "Build Timed Out · $projectName",
        message = reason,
        uniqueKey = "termux_timeout_$projectName",
      )
    }
  }

  private suspend fun handleWatchedBuildReady(
    jobId: String,
    projectName: String,
    outputDir: String,
    doneDetailPath: String,
  ) {
    com.example.engine.TermuxApkBuilder.markWatchFinished(outputDir)
    val scanResult =
      com.example.engine.ExportFolderWatcher.scanExportFolder(
        applicationContext,
        ignoreProcessed = false,
      )
    if (scanResult.readyToInstall.isNotEmpty()) {
      val first = scanResult.readyToInstall.first()
      com.example.engine.TermuxApkBuilder.updateJobStatus(
        applicationContext,
        jobId,
        projectName,
        "APK ready — confirm to install (${first.zipName})",
      )
      AutoPipelineWidgetEngine.saveAndUpdateWidget(
        applicationContext,
        AutoPipelineStatus.DONE,
        "${scanResult.readyToInstall.size} APK",
      )
      if (!WidgetNotificationHelper.isAppInForeground()) {
        scanResult.readyToInstall.forEach { candidate ->
          val info =
            com.example.engine.ApkPackageInstaller.inspectInstallConfirmation(
              context = applicationContext,
              apkFile = candidate.apkFile,
              displayLabel = candidate.zipName,
            )
          val compat =
            com.example.engine.ApkPackageInstaller.checkInstallCompatibility(
              context = applicationContext,
              apkFile = candidate.apkFile,
            )
          WidgetNotificationHelper.showInstallConfirmationNotification(
            context = applicationContext,
            apkFile = candidate.apkFile,
            displayLabel = info.displayLabel,
            isUpdate = info.isUpdate,
            packageName = info.packageName,
            versionName = info.newVersionName,
            fileSizeBytes = info.fileSizeBytes,
            hasSignatureMismatch = compat is com.example.engine.InstallCompatibility.SignatureMismatch,
            hasVersionDowngrade = compat is com.example.engine.InstallCompatibility.VersionDowngrade,
          )
        }
      }
      scanResult.readyToInstall.forEach { candidate ->
        com.example.engine.TermuxApkBuilder.emitStatusEvent(
          com.example.engine.TermuxStatusEvent.ApkReady(
            jobId = jobId,
            projectName = candidate.zipName,
            apkPath = candidate.apkFile.absolutePath,
            displayLabel = candidate.zipName,
          ),
        )
      }
    } else {
      val fallbackApk =
        doneDetailPath.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.exists() && it.isFile }
      if (fallbackApk != null) {
        com.example.engine.TermuxApkBuilder.updateJobStatus(
          applicationContext,
          jobId,
          projectName,
          "APK ready — ${fallbackApk.name}",
        )
        AutoPipelineWidgetEngine.saveAndUpdateWidget(applicationContext, AutoPipelineStatus.DONE, "1 APK")
        if (!WidgetNotificationHelper.isAppInForeground()) {
          val info =
            com.example.engine.ApkPackageInstaller.inspectInstallConfirmation(
              context = applicationContext,
              apkFile = fallbackApk,
              displayLabel = fallbackApk.name,
            )
          val compat =
            com.example.engine.ApkPackageInstaller.checkInstallCompatibility(
              context = applicationContext,
              apkFile = fallbackApk,
            )
          WidgetNotificationHelper.showInstallConfirmationNotification(
            context = applicationContext,
            apkFile = fallbackApk,
            displayLabel = info.displayLabel,
            isUpdate = info.isUpdate,
            packageName = info.packageName,
            versionName = info.newVersionName,
            fileSizeBytes = info.fileSizeBytes,
            hasSignatureMismatch = compat is com.example.engine.InstallCompatibility.SignatureMismatch,
            hasVersionDowngrade = compat is com.example.engine.InstallCompatibility.VersionDowngrade,
          )
        }
        com.example.engine.TermuxApkBuilder.emitStatusEvent(
          com.example.engine.TermuxStatusEvent.ApkReady(
            jobId = jobId,
            projectName = projectName,
            apkPath = fallbackApk.absolutePath,
            displayLabel = fallbackApk.name,
          ),
        )
      }
    }
  }

  private fun stopMonitorLoop() {
    monitorJob?.cancel()
    monitorJob = null
    _isMonitorRunning.value = false
  }

  private fun finishOneShotTask() {
    val shouldStop =
      synchronized(this) {
        activeOneShotTasks = (activeOneShotTasks - 1).coerceAtLeast(0)
        activeOneShotTasks == 0 && !_isMonitorRunning.value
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

  private fun startForegroundCompat(text: String, isMonitorMode: Boolean) {
    val notif = WidgetNotificationHelper.buildSyncNotification(this, text, isMonitorMode = isMonitorMode)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      startForeground(
        WidgetNotificationHelper.SYNC_NOTIF_ID,
        notif,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
      )
    } else {
      startForeground(WidgetNotificationHelper.SYNC_NOTIF_ID, notif)
    }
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
    stopMonitorLoop()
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

    fun start(
      context: Context,
      action: String,
      repoSlug: String? = null,
      forceInstall: Boolean = false,
    ) {
      val intent =
        Intent(context, WidgetSyncService::class.java).apply {
          this.action = action
          if (!repoSlug.isNullOrBlank()) putExtra(EXTRA_REPO_SLUG, repoSlug)
          if (forceInstall) putExtra(EXTRA_FORCE_INSTALL, true)
        }
      ContextCompat.startForegroundService(context, intent)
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
