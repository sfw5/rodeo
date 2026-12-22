package com.example.service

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
import com.example.data.ArchiveRepository
import com.example.data.ArchiveStatus
import com.example.engine.BuildPipelineBus
import com.example.engine.GitHubArtifactFetcher
import com.example.engine.NotificationHelper
import com.example.widget.WidgetStateStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class ServiceRuntimeState(
  val isRunning: Boolean = false,
  val isScanning: Boolean = false,
  val statusText: String = "Stopped",
  val lastScanSummary: String? = null,
)

object WatcherServiceController {
  private val _state = MutableStateFlow(ServiceRuntimeState())
  val state: StateFlow<ServiceRuntimeState> = _state.asStateFlow()

  internal fun update(transform: (ServiceRuntimeState) -> ServiceRuntimeState) {
    _state.value = transform(_state.value)
  }

  fun start(context: Context) {
    val intent =
      Intent(context, ArchiveWatcherService::class.java).apply {
        action = ArchiveWatcherService.ACTION_START
      }
    ContextCompat.startForegroundService(context, intent)
  }

  fun scanNow(context: Context) {
    val intent =
      Intent(context, ArchiveWatcherService::class.java).apply {
        action = ArchiveWatcherService.ACTION_SCAN_NOW
      }
    if (_state.value.isRunning) {
      context.startService(intent)
    } else {
      ContextCompat.startForegroundService(context, intent)
    }
  }

  fun stop(context: Context) {
    val intent =
      Intent(context, ArchiveWatcherService::class.java).apply {
        action = ArchiveWatcherService.ACTION_STOP
      }
    context.startService(intent)
  }
}

class ArchiveWatcherService : Service() {
  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private lateinit var repository: ArchiveRepository
  private lateinit var notificationHelper: NotificationHelper
  private var pollingJob: Job? = null
  private var activeScanJob: Job? = null
  private var packageReceiverRegistered = false

  private val packageInstalledReceiver =
    object : BroadcastReceiver() {
      override fun onReceive(context: Context?, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_PACKAGE_ADDED && action != Intent.ACTION_PACKAGE_REPLACED) return
        val pkgName = intent.data?.schemeSpecificPart ?: return
        if (pkgName == applicationContext.packageName) return
        val cfg = repository.config.value
        val trackedSlugs =
          (cfg.trackedRepos + listOf(cfg.repoUrl))
            .mapNotNull { GitHubArtifactFetcher.extractRepoSlug(it) }
            .distinctBy { it.lowercase() }
        val normalizedPkg = pkgName.lowercase().replace(Regex("[^a-z0-9]"), "")
        val matchedSlug =
          trackedSlugs.firstOrNull { slug ->
            val repoToken = slug.substringAfter("/").lowercase().replace(Regex("[^a-z0-9]"), "")
            repoToken.length >= 3 && normalizedPkg.contains(repoToken)
          } ?: return
        serviceScope.launch {
          val latestRun =
            BuildPipelineBus.workflowRuns.value.firstOrNull {
              it.repoSlug.equals(matchedSlug, ignoreCase = true)
            }
          val versionLabel = latestRun?.runNumber?.takeIf { it > 0 }?.let { "run #$it" }.orEmpty()
          if (cfg.notificationsEnabled) {
            notificationHelper.showAppInstalledNotification(
              packageName = pkgName,
              repoTitle = matchedSlug,
              versionLabel = versionLabel,
            )
          }
          repository.log("SUCCESS", "INSTALL", "Detected installed package $pkgName ($matchedSlug)")
          WidgetStateStore.rebuildAndBroadcast(applicationContext)
        }
      }
    }

  override fun onCreate() {
    super.onCreate()
    repository = ArchiveRepository(applicationContext)
    notificationHelper = NotificationHelper(applicationContext)
    val filter =
      IntentFilter().apply {
        addAction(Intent.ACTION_PACKAGE_ADDED)
        addAction(Intent.ACTION_PACKAGE_REPLACED)
        addDataScheme("package")
      }
    runCatching {
      ContextCompat.registerReceiver(
        this,
        packageInstalledReceiver,
        filter,
        ContextCompat.RECEIVER_EXPORTED,
      )
      packageReceiverRegistered = true
    }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_STOP -> {
        stopWatching()
        return START_NOT_STICKY
      }
      ACTION_WIDGET_REFRESH -> {
        val wasPolling = pollingJob?.isActive == true
        promoteToForeground("Syncing widget build progress…")
        handleWidgetRefresh(stopAfter = !wasPolling)
      }
      ACTION_WIDGET_DOWNLOAD_REPO -> {
        val wasPolling = pollingJob?.isActive == true
        val repoSlug = intent.getStringExtra(EXTRA_WIDGET_REPO_SLUG).orEmpty()
        promoteToForeground(
          if (repoSlug.isNotBlank()) "Fetching $repoSlug build…" else "Fetching build…",
        )
        handleWidgetDownload(repoSlug = repoSlug, stopAfter = !wasPolling)
      }
      ACTION_SCAN_NOW -> {
        promoteToForeground("Scanning watch folders…")
        triggerScan(source = "manual")
        ensurePollingLoop()
      }
      else -> {
        promoteToForeground("Monitoring .zip archives")
        WatcherServiceController.update {
          it.copy(isRunning = true, statusText = "Watching for .zip files")
        }
        serviceScope.launch { repository.log("INFO", "SERVICE", "Background watcher started") }
        ensurePollingLoop()
      }
    }
    return START_STICKY
  }

  private fun handleWidgetRefresh(stopAfter: Boolean) {
    serviceScope.launch {
      WidgetStateStore.setSyncingAndUpdateWidgets(applicationContext, true)
      repository.syncGitHubBuilds { status ->
        updateNotification(status)
      }
      WidgetStateStore.setSyncingAndUpdateWidgets(applicationContext, false)
      WidgetStateStore.rebuildAndBroadcast(applicationContext)
      if (stopAfter && pollingJob?.isActive != true) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
      }
    }
  }

  private fun handleWidgetDownload(repoSlug: String, stopAfter: Boolean) {
    serviceScope.launch {
      WidgetStateStore.setSyncingAndUpdateWidgets(applicationContext, true)
      val cleanSlug = GitHubArtifactFetcher.extractRepoSlug(repoSlug) ?: repoSlug
      var item = WidgetStateStore.findRepoItem(applicationContext, cleanSlug)
      if (item == null || item.downloadUrl.isBlank()) {
        repository.syncGitHubBuilds { status ->
          updateNotification(status)
        }
        item = WidgetStateStore.findRepoItem(applicationContext, cleanSlug)
      }

      if (item != null && item.downloadUrl.isNotBlank()) {
        val approval = item.approvalId?.let { repository.findApprovalById(it) }
        repository.downloadAndStageBuild(
          dlId = "widget_${item.repoSlug}_${item.assetId}",
          repoTitle = item.repoSlug,
          name = item.assetName.ifBlank { "build.zip" },
          version = item.versionLabel.ifBlank { "run #${item.runNumber}" },
          sourceType = item.sourceType,
          downloadUrl = item.downloadUrl,
          htmlUrl = item.htmlUrl,
          itemId = item.assetId.toString(),
          expectedSizeBytes = item.sizeBytes,
          extractAfterDownload = repository.config.value.autoExtract,
          approvalItem = approval,
          autoTriggered = false,
        )
      } else {
        repository.log("WARN", "WIDGET", "No downloadable artifact found for $cleanSlug yet")
      }

      WidgetStateStore.setSyncingAndUpdateWidgets(applicationContext, false)
      WidgetStateStore.rebuildAndBroadcast(applicationContext)
      if (stopAfter && pollingJob?.isActive != true) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
      }
    }
  }

  private fun promoteToForeground(statusLine: String) {
    val notification = notificationHelper.buildServiceNotification(statusLine, 0)
    runCatching {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        startForeground(
          NotificationHelper.SERVICE_NOTIFICATION_ID,
          notification,
          ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
      } else {
        startForeground(NotificationHelper.SERVICE_NOTIFICATION_ID, notification)
      }
    }
  }

  private fun ensurePollingLoop() {
    if (pollingJob?.isActive == true) return
    pollingJob =
      serviceScope.launch {
        while (isActive) {
          triggerScan(source = "scheduled")
          val intervalSec = repository.config.value.pollIntervalSeconds.coerceAtLeast(5)
          delay(intervalSec * 1000L)
        }
      }
  }

  private fun triggerScan(source: String) {
    if (activeScanJob?.isActive == true) return
    activeScanJob =
      serviceScope.launch {
        WatcherServiceController.update {
          it.copy(isRunning = true, isScanning = true, statusText = "Scanning watch folders…")
        }
        updateNotification("Scanning watch folders…")

        val summary =
          repository.scanAndProcess { progress ->
            WatcherServiceController.update { it.copy(statusText = progress) }
            updateNotification(progress)
          }

        val cfg = repository.config.value
        val ghSummary =
          if (cfg.trackedRepos.isNotEmpty() || cfg.repoUrl.isNotBlank()) {
            repository.syncGitHubBuilds { status ->
              WatcherServiceController.update { it.copy(statusText = status) }
              updateNotification(status)
            }
          } else {
            null
          }

        val summaryLine =
          when {
            ghSummary != null && ghSummary.autoDownloadedCount > 0 ->
              "Build succeeded · auto-downloaded ${ghSummary.autoDownloadedCount}"
            ghSummary != null && ghSummary.newlyDetected > 0 ->
              "${ghSummary.newlyDetected} new build(s) ready"
            summary.extractedCount > 0 ->
              "Staged ${summary.extractedCount} archive${if (summary.extractedCount > 1) "s" else ""}"
            summary.errorCount > 0 -> "${summary.errorCount} extraction error(s)"
            summary.discoveredCount == 0 -> "No new builds or .zip files"
            else -> "All ${summary.discoveredCount} archive(s) up to date"
          }

        val finalStatus =
          if (source == "manual") "Scan complete · $summaryLine" else "Watching · $summaryLine"
        WatcherServiceController.update {
          it.copy(
            isRunning = true,
            isScanning = false,
            statusText = finalStatus,
            lastScanSummary = summaryLine,
          )
        }
        updateNotification(summaryLine)
      }
  }

  private fun updateNotification(statusLine: String) {
    serviceScope.launch {
      val stagedCount =
        runCatching {
          repository.archives.first().count { it.status == ArchiveStatus.STAGED.name }
        }.getOrDefault(0)
      val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      runCatching {
        mgr.notify(
          NotificationHelper.SERVICE_NOTIFICATION_ID,
          notificationHelper.buildServiceNotification(statusLine, stagedCount),
        )
      }
    }
  }

  private fun stopWatching() {
    pollingJob?.cancel()
    activeScanJob?.cancel()
    WatcherServiceController.update {
      it.copy(isRunning = false, isScanning = false, statusText = "Stopped")
    }
    serviceScope.launch { repository.log("INFO", "SERVICE", "Background watcher stopped") }
    stopForeground(STOP_FOREGROUND_REMOVE)
    stopSelf()
  }

  override fun onDestroy() {
    if (packageReceiverRegistered) {
      runCatching { unregisterReceiver(packageInstalledReceiver) }
      packageReceiverRegistered = false
    }
    pollingJob?.cancel()
    activeScanJob?.cancel()
    serviceScope.cancel()
    WatcherServiceController.update {
      it.copy(isRunning = false, isScanning = false, statusText = "Stopped")
    }
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  companion object {
    const val ACTION_START = "com.example.action.START_WATCHER"
    const val ACTION_SCAN_NOW = "com.example.action.SCAN_NOW"
    const val ACTION_STOP = "com.example.action.STOP_WATCHER"
    const val ACTION_WIDGET_REFRESH = "com.example.action.WIDGET_REFRESH"
    const val ACTION_WIDGET_DOWNLOAD_REPO = "com.example.action.WIDGET_DOWNLOAD_REPO"
    const val EXTRA_WIDGET_REPO_SLUG = "extra_widget_repo_slug"
  }
}
