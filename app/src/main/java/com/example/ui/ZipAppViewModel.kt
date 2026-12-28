package com.example.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.engine.*
import com.example.web.LocalWebMirrorServer
import com.example.web.WebShortcutScripts
import com.example.widget.AssistantEvent
import com.example.widget.AutoPipelineStatus
import com.example.widget.AutoPipelineWidgetEngine
import com.example.widget.BuildActivityEntry
import com.example.widget.BuildActivityStore
import com.example.widget.BuildActivityType
import com.example.widget.InstallConfirmation
import com.example.widget.InstallSource
import com.example.widget.RepoWidgetItem
import com.example.widget.SharedRepoSync
import com.example.widget.WidgetConfig
import com.example.widget.WidgetNotificationHelper
import com.example.widget.WidgetPeriodicSyncJobService
import com.example.widget.WidgetRepoStage
import com.example.widget.WidgetSnapshot
import com.example.widget.WidgetSyncEngine
import com.example.widget.WidgetSyncService
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class PendingInstallConfirmationState(
  val info: InstallConfirmationInfo,
  val queuedRemainingCount: Int = 0,
  val installSource: InstallSource = InstallSource.UNKNOWN,
)

data class InstalledViaDialogState(
  val repoSlug: String,
  val displayName: String,
  val packageName: String,
  val source: InstallSource,
  val versionName: String,
  val versionCode: Long,
  val installedAtMs: Long,
  val runNumber: Int,
  val downloadUrl: String,
  val apkFileName: String = "",
  val apkSha256: String = "",
)

data class PendingSignatureMismatchState(
  val repoSlug: String,
  val packageName: String,
  val variantSwitchTarget: String?,
  val installedCertPrefix: String,
  val apkCertPrefix: String,
  val previousSeenApkCertPrefix: String,
  val previousAttemptFailed: Boolean,
  val apkFile: File,
  val displayLabel: String,
)

data class ZipUiState(
  val widgetConfig: WidgetConfig = WidgetConfig(),
  val widgetSnapshot: WidgetSnapshot = WidgetSnapshot(),
  val exportFolderConfig: ExportFolderConfig = ExportFolderConfig(),
  val termuxConfig: TermuxConfig = TermuxConfig(),
  val termuxRecentJobs: List<TermuxBuildJob> = emptyList(),
  val queuedTermuxBuildCount: Int = 0,
  val usedZips: List<UsedZipEntry> = emptyList(),
  val canInstallPackages: Boolean = false,
  val isMonitorRunning: Boolean = false,
  val isWebDashboardRunning: Boolean = false,
  val webDashboardPort: Int = LocalWebMirrorServer.DEFAULT_PORT,
  val isVerifyingToken: Boolean = false,
  val tokenStatusMessage: String? = null,
  val tokenStatusValid: Boolean? = null,
  val lastExportScanStatus: String? = null,
  val isExtractingPickedZip: Boolean = false,
  val isInstallingAll: Boolean = false,
  val installAllRemainingCount: Int = 0,
  val lastInstallConfirmation: InstallConfirmation? = null,
  val activeBuildStartedBanner: BuildActivityEntry? = null,
  val buildActivities: List<BuildActivityEntry> = emptyList(),
  val pendingInstallConfirmation: PendingInstallConfirmationState? = null,
  val installedViaDialog: InstalledViaDialogState? = null,
  val pendingSignatureMismatch: PendingSignatureMismatchState? = null,
)

internal data class QueuedInstallItem(
  val repoSlug: String,
  val stagedApkPath: String = "",
  val downloadUrl: String = "",
  val packageName: String = "",
  val isSelfUpdate: Boolean = false,
) {
  val needsDownload: Boolean get() = stagedApkPath.isBlank() && downloadUrl.isNotBlank()
}

internal fun buildInstallAllQueue(
  snapshot: WidgetSnapshot,
  trackedRepos: List<String>,
  selfPackageName: String,
  fileExists: (String) -> Boolean = { path ->
    val f = File(path)
    f.exists() && f.isFile
  },
): List<QueuedInstallItem> {
  val trackedSet = trackedRepos.map { it.trim().lowercase() }.filter { it.isNotBlank() }.toSet()
  val candidateRepos =
    if (trackedSet.isNotEmpty()) {
      val bySlug = snapshot.repos.associateBy { it.repoSlug.lowercase() }
      trackedRepos.mapNotNull { slug -> bySlug[slug.trim().lowercase()] }
    } else {
      snapshot.repos
    }

  val seenSlugs = mutableSetOf<String>()
  val seenApkPaths = mutableSetOf<String>()
  val stagedNormal = mutableListOf<QueuedInstallItem>()
  val readyNormal = mutableListOf<QueuedInstallItem>()
  val selfItems = mutableListOf<QueuedInstallItem>()

  candidateRepos.forEach { repo ->
    if (repo.isEffectivelyInstalled) return@forEach
    val slugKey = repo.repoSlug.trim().lowercase()
    if (slugKey.isNotBlank() && slugKey in seenSlugs) return@forEach

    val hasValidStaged =
      repo.stage == WidgetRepoStage.STAGED &&
        repo.stagedApkPath.isNotBlank() &&
        fileExists(repo.stagedApkPath)
    val hasDownloadableReady =
      repo.stage == WidgetRepoStage.READY && repo.downloadUrl.isNotBlank()
    if (!hasValidStaged && !hasDownloadableReady) return@forEach

    val canonicalApk =
      if (hasValidStaged) {
        runCatching { File(repo.stagedApkPath).canonicalPath }.getOrDefault(repo.stagedApkPath)
      } else {
        ""
      }
    if (canonicalApk.isNotBlank() && !seenApkPaths.add(canonicalApk)) return@forEach
    if (slugKey.isNotBlank()) seenSlugs.add(slugKey)

    val isSelf =
      selfPackageName.isNotBlank() &&
        repo.apkPackageName.equals(selfPackageName, ignoreCase = true)
    val entry =
      QueuedInstallItem(
        repoSlug = repo.repoSlug,
        stagedApkPath = if (hasValidStaged) repo.stagedApkPath else "",
        downloadUrl = if (!hasValidStaged) repo.downloadUrl else "",
        packageName = repo.apkPackageName,
        isSelfUpdate = isSelf,
      )
    when {
      isSelf -> selfItems.add(entry)
      hasValidStaged -> stagedNormal.add(entry)
      else -> readyNormal.add(entry)
    }
  }

  return stagedNormal + readyNormal + selfItems
}

internal data class InstallAllSummary(
  val total: Int,
  val succeeded: Int,
  val failedOrSkipped: Int,
)

internal class InstallAllQueueCoordinator {
  private val lock = Any()
  private val queue = ArrayDeque<QueuedInstallItem>()
  private var activeItem: QueuedInstallItem? = null
  private var awaitingResult: Boolean = false
  private var expectedPackageName: String = ""
  private var totalCount: Int = 0
  private var succeededCount: Int = 0
  private var failedCount: Int = 0

  fun start(items: List<QueuedInstallItem>): Int =
    synchronized(lock) {
      queue.clear()
      queue.addAll(items)
      activeItem = null
      awaitingResult = false
      expectedPackageName = ""
      totalCount = items.size
      succeededCount = 0
      failedCount = 0
      items.size
    }

  fun next(): Pair<QueuedInstallItem?, InstallAllSummary?> =
    synchronized(lock) {
      if (queue.isEmpty()) {
        val summary =
          if (totalCount > 0) {
            InstallAllSummary(totalCount, succeededCount, failedCount)
          } else {
            null
          }
        resetLocked()
        return null to summary
      }
      val item = queue.removeFirst()
      activeItem = item
      awaitingResult = false
      expectedPackageName = item.packageName
      item to null
    }

  fun markAwaitingResult(packageName: String = "") =
    synchronized(lock) {
      if (activeItem != null) {
        awaitingResult = true
        if (packageName.isNotBlank()) expectedPackageName = packageName
      }
    }

  fun currentItem(): QueuedInstallItem? = synchronized(lock) { activeItem }

  fun isActive(): Boolean = synchronized(lock) { activeItem != null || queue.isNotEmpty() }

  fun remainingAfterActive(): Int = synchronized(lock) { queue.size }

  fun remainingIncludingActive(): Int =
    synchronized(lock) { queue.size + if (activeItem != null) 1 else 0 }

  fun completedIndex(): Int = synchronized(lock) { succeededCount + failedCount + if (activeItem != null) 1 else 0 }

  fun total(): Int = synchronized(lock) { totalCount }

  fun matchesActive(repoSlug: String, packageName: String = "", requireAwaiting: Boolean = true): Boolean =
    synchronized(lock) {
      val current = activeItem ?: return false
      if (requireAwaiting && !awaitingResult) return false
      val slugMatch =
        repoSlug.isNotBlank() &&
          (current.repoSlug.equals(repoSlug, ignoreCase = true) ||
            (current.stagedApkPath.isNotBlank() &&
              File(current.stagedApkPath).name.equals(repoSlug, ignoreCase = true)))
      val pkgMatch =
        packageName.isNotBlank() &&
          (expectedPackageName.equals(packageName, ignoreCase = true) ||
            current.packageName.equals(packageName, ignoreCase = true))
      slugMatch || pkgMatch || (requireAwaiting && awaitingResult)
    }

  fun recordActiveSucceeded() =
    synchronized(lock) {
      if (activeItem != null) {
        succeededCount++
        activeItem = null
        awaitingResult = false
        expectedPackageName = ""
      }
    }

  fun recordActiveFailedOrSkipped() =
    synchronized(lock) {
      if (activeItem != null) {
        failedCount++
        activeItem = null
        awaitingResult = false
        expectedPackageName = ""
      }
    }

  fun clear() = synchronized(lock) { resetLocked() }

  private fun resetLocked() {
    queue.clear()
    activeItem = null
    awaitingResult = false
    expectedPackageName = ""
    totalCount = 0
    succeededCount = 0
    failedCount = 0
  }
}

class ZipAppViewModel(application: Application) : AndroidViewModel(application) {
  private val appCtx = application.applicationContext

  private val _uiState = MutableStateFlow(ZipUiState())
  val uiState: StateFlow<ZipUiState> = _uiState.asStateFlow()

  private val _snackbarEvents = MutableSharedFlow<String>()
  val snackbarEvents: SharedFlow<String> = _snackbarEvents.asSharedFlow()

  private val _requestTermuxPermissionEvents = MutableSharedFlow<Unit>()
  val requestTermuxPermissionEvents: SharedFlow<Unit> = _requestTermuxPermissionEvents.asSharedFlow()

  private val _openSettingsTabEvents = MutableSharedFlow<Unit>()
  val openSettingsTabEvents: SharedFlow<Unit> = _openSettingsTabEvents.asSharedFlow()

  private val _openBuildsTabEvents = MutableSharedFlow<Unit>()
  val openBuildsTabEvents: SharedFlow<Unit> = _openBuildsTabEvents.asSharedFlow()

  private var monitorJob: Job? = null
  private var activeSyncJob: Job? = null
  private var termuxEventJob: Job? = null
  private var widgetSnapshotJob: Job? = null
  private var widgetEventJob: Job? = null
  private var buildActivityJob: Job? = null
  private val activeSyncCount = AtomicInteger(0)
  private val installAllCoordinator = InstallAllQueueCoordinator()
  private val recentSnackbarAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
  @Volatile private var lastAutoSyncAtMs: Long = 0L

  init {
    startWidgetSnapshotListener()
    startWidgetEventListener()
    startBuildActivityListener()
    startTermuxEventListener()
    startWebDashboardListener()
    startSyncJob(
      emitReadyToast = false,
      loadLocalStateFirst = true,
      ensureMonitorStarted = true,
    )
  }

  private fun preserveSyncingFlag(snapshot: WidgetSnapshot): WidgetSnapshot {
    return if (activeSyncCount.get() > 0 && !snapshot.isSyncing) {
      snapshot.copy(isSyncing = true)
    } else {
      snapshot
    }
  }

  fun emitMessage(msg: String) {
    val clean = msg.trim()
    if (clean.isBlank()) return
    val now = System.currentTimeMillis()
    val prev = recentSnackbarAtMs[clean]
    if (prev != null && (now - prev) in 0L until 5_000L) return
    if (recentSnackbarAtMs.size > 48) {
      recentSnackbarAtMs.entries.removeIf { (_, ts) -> now - ts > 30_000L }
    }
    recentSnackbarAtMs[clean] = now
    viewModelScope.launch {
      _snackbarEvents.emit(clean)
    }
  }

  private suspend fun loadLocalStateIntoUi() {
    ZipExtractionEngine(appCtx).cleanExpiredCaches()
    if (!ExportFolderWatcher.hasNewZips(appCtx) && ExportBuildPipeline.loadActiveBuild(appCtx) == null) {
      runCatching { ZipExtractionEngine(appCtx).cleanArtificialZipInstalls(force = false) }
    }
    val config = WidgetSyncEngine.loadConfig(appCtx)
    val lastConfirm = WidgetSyncEngine.verifyPendingInstall(appCtx, clearOnUnverified = false)
    val snapshot = preserveSyncingFlag(WidgetSyncEngine.reconcileWithDevicePackages(appCtx))
    val exportCfg = ExportFolderWatcher.loadConfig(appCtx)
    val termuxCfg = TermuxApkBuilder.loadConfig(appCtx)
    val recentJobs = TermuxApkBuilder.loadRecentJobs(appCtx)
    val queuedCount = ExportBuildPipeline.getQueuedCount(appCtx)
    val zips = ZipExtractionEngine(appCtx).listUsedZips()
    val canInstall = ApkPackageInstaller.canInstallPackages(appCtx)
    val activities = BuildActivityStore.load(appCtx)
    if (config.webDashboardEnabled && !LocalWebMirrorServer.isRunning.value) {
      LocalWebMirrorServer.start(appCtx)
    }

    _uiState.update {
      it.copy(
        widgetConfig = config,
        widgetSnapshot = snapshot,
        exportFolderConfig = exportCfg,
        termuxConfig = termuxCfg,
        termuxRecentJobs = recentJobs,
        queuedTermuxBuildCount = queuedCount,
        usedZips = zips,
        canInstallPackages = canInstall,
        isWebDashboardRunning = LocalWebMirrorServer.isRunning.value,
        webDashboardPort =
          LocalWebMirrorServer.activePort.value.takeIf { p -> p > 0 } ?: LocalWebMirrorServer.DEFAULT_PORT,
        lastInstallConfirmation = lastConfirm ?: it.lastInstallConfirmation,
        buildActivities = activities,
      )
    }
  }

  fun reloadState() {
    viewModelScope.launch(Dispatchers.IO) {
      loadLocalStateIntoUi()
    }
  }

  private suspend fun runSyncAndSweepLocked(emitReadyToast: Boolean) {
    try {
      val config = WidgetSyncEngine.loadConfig(appCtx)
      val snapshot = WidgetSyncEngine.syncAllRepos(appCtx, config.autoDownloadEnabled)
      runCatching { ZipExtractionEngine(appCtx).cleanExportsPredatingInstalls() }
      val exportSweep = runCatching { ExportBuildPipeline.runFullExportSweep(appCtx) }.getOrNull()
      val recentJobs = TermuxApkBuilder.loadRecentJobs(appCtx)
      val queuedCount = ExportBuildPipeline.getQueuedCount(appCtx)
      val zips = ZipExtractionEngine(appCtx).listUsedZips()

      _uiState.update {
        it.copy(
          widgetConfig = config,
          widgetSnapshot = snapshot.copy(isSyncing = false),
          termuxRecentJobs = recentJobs,
          queuedTermuxBuildCount = queuedCount,
          usedZips = zips,
          lastExportScanStatus =
            when {
              exportSweep?.startedJob != null -> "Started Termux build: ${exportSweep.startedJob.projectName}"
              exportSweep != null && exportSweep.readyApks.isNotEmpty() -> "Ready: ${exportSweep.readyApks.size} APK(s)"
              else -> it.lastExportScanStatus
            },
        )
      }
      if (emitReadyToast && exportSweep != null && exportSweep.readyApks.isNotEmpty()) {
        emitMessage("Discovered ${exportSweep.readyApks.size} built APK(s) ready to install")
      }
    } catch (ce: CancellationException) {
      throw ce
    } catch (err: Throwable) {
      val fallback = WidgetSyncEngine.loadSnapshot(appCtx).copy(
        isSyncing = false,
        lastError = err.message ?: "Sync failed",
      )
      _uiState.update { it.copy(widgetSnapshot = fallback) }
    }
  }

  private fun startSyncJob(
    emitReadyToast: Boolean,
    loadLocalStateFirst: Boolean = false,
    ensureMonitorStarted: Boolean = false,
  ): Boolean {
    if (!activeSyncCount.compareAndSet(0, 1)) return false
    lastAutoSyncAtMs = System.currentTimeMillis()
    _uiState.update {
      it.copy(widgetSnapshot = it.widgetSnapshot.copy(isSyncing = true))
    }
    activeSyncJob =
      viewModelScope.launch(Dispatchers.IO) {
        try {
          if (loadLocalStateFirst) {
            runCatching { loadLocalStateIntoUi() }
          }
          if (ensureMonitorStarted) {
            val config = WidgetSyncEngine.loadConfig(appCtx)
            WidgetPeriodicSyncJobService.ensureScheduled(appCtx)
            if (config.autoWatchEnabled && monitorJob?.isActive != true) {
              startMonitor()
            }
          }
          runSyncAndSweepLocked(emitReadyToast = emitReadyToast)
        } finally {
          lastAutoSyncAtMs = System.currentTimeMillis()
          activeSyncCount.set(0)
          _uiState.update {
            if (it.widgetSnapshot.isSyncing) {
              it.copy(widgetSnapshot = it.widgetSnapshot.copy(isSyncing = false))
            } else {
              it
            }
          }
        }
      }
    return true
  }

  fun refreshBuilds() {
    if (!startSyncJob(emitReadyToast = true)) {
      viewModelScope.launch(Dispatchers.IO) {
        activeSyncJob?.join()
        startSyncJob(emitReadyToast = true)
      }
    }
  }

  fun downloadRepo(repoSlug: String) {
    viewModelScope.launch(Dispatchers.IO) {
      emitMessage("Downloading APK artifact for $repoSlug…")
      val updatedItem = WidgetSyncEngine.downloadAndExtractRepo(appCtx, repoSlug, triggerAutoInstall = false)
      reloadState()
      if (updatedItem != null && updatedItem.stagedApkPath.isNotBlank()) {
        emitMessage("Downloaded ${updatedItem.assetName}")
        installApkByPath(updatedItem.stagedApkPath, repoSlug, bypassConfirmation = false)
      } else {
        emitMessage("Download failed or no artifact found for $repoSlug")
      }
    }
  }

  fun cancelBuildOrDownload(repoSlug: String) {
    viewModelScope.launch(Dispatchers.IO) {
      WidgetSyncEngine.cancelDownload(appCtx, repoSlug)
      emitMessage("Cancelled download/build for $repoSlug")
      loadLocalStateIntoUi()
    }
  }

  fun cancelTermuxJob(jobId: String) {
    viewModelScope.launch(Dispatchers.IO) {
      ExportBuildPipeline.cancelActiveBuild(appCtx, clearQueue = false)
      TermuxApkBuilder.updateJobStatus(appCtx, jobId, "Job", "Cancelled")
      reloadState()
      emitMessage("Cancelled Termux job")
    }
  }

  fun cancelActiveTermuxBuild(clearQueue: Boolean = false) {
    viewModelScope.launch(Dispatchers.IO) {
      ExportBuildPipeline.cancelActiveBuild(appCtx, clearQueue = clearQueue)
      reloadState()
      emitMessage("Cancelled in-progress Termux build")
    }
  }

  fun deleteTermuxJob(jobId: String) {
    viewModelScope.launch(Dispatchers.IO) {
      TermuxApkBuilder.clearJob(appCtx, jobId)
      reloadState()
      emitMessage("Deleted job")
    }
  }

  fun cancelInstallAll() {
    installAllCoordinator.clear()
    _uiState.update { it.copy(isInstallingAll = false, installAllRemainingCount = 0) }
    emitMessage("Cancelled Install All queue")
  }

  fun deleteArtificialZipInstalls() {
    viewModelScope.launch(Dispatchers.IO) {
      val removed = ZipExtractionEngine(appCtx).cleanArtificialZipInstalls(force = true)
      reloadState()
      emitMessage(if (removed > 0) "Cleaned $removed stale / artificial install(s)" else "No artificial installs found")
    }
  }

  fun installAllReadyBuilds() {
    if (installAllCoordinator.isActive()) return
    viewModelScope.launch(Dispatchers.IO) {
      val uiSnap = _uiState.value.widgetSnapshot
      val persistedSnap = WidgetSyncEngine.loadSnapshot(appCtx)
      val snapshot =
        when {
          uiSnap.repos.isNotEmpty() && persistedSnap.repos.isNotEmpty() ->
            if (persistedSnap.updatedAt > uiSnap.updatedAt) persistedSnap else uiSnap
          uiSnap.repos.isNotEmpty() -> uiSnap
          else -> persistedSnap
        }
      val trackedRepos = _uiState.value.widgetConfig.trackedRepos.ifEmpty {
        WidgetSyncEngine.loadConfig(appCtx).trackedRepos
      }
      val queueItems =
        buildInstallAllQueue(
          snapshot = snapshot,
          trackedRepos = trackedRepos,
          selfPackageName = appCtx.packageName,
        )
      if (queueItems.isEmpty()) {
        _uiState.update { it.copy(isInstallingAll = false, installAllRemainingCount = 0) }
        emitMessage("No builds ready to install")
        return@launch
      }
      val total = installAllCoordinator.start(queueItems)
      _uiState.update { it.copy(isInstallingAll = true, installAllRemainingCount = total) }
      emitMessage("Installing $total build(s)…")
      advanceInstallAllQueue()
    }
  }

  private fun advanceInstallAllQueue() {
    viewModelScope.launch(Dispatchers.IO) {
      while (true) {
        val (item, summary) = installAllCoordinator.next()
        if (item == null) {
          _uiState.update { it.copy(isInstallingAll = false, installAllRemainingCount = 0) }
          reloadState()
          if (summary != null) {
            val msg =
              if (summary.failedOrSkipped > 0) {
                "Install All done: ${summary.succeeded} installed, ${summary.failedOrSkipped} skipped/failed"
              } else {
                "Install All finished: ${summary.succeeded} installed"
              }
            emitMessage(msg)
          }
          return@launch
        }

        val remainingIncluding = installAllCoordinator.remainingIncludingActive()
        val remainingAfter = installAllCoordinator.remainingAfterActive()
        val position = installAllCoordinator.completedIndex()
        val total = installAllCoordinator.total()
        _uiState.update {
          it.copy(isInstallingAll = true, installAllRemainingCount = remainingIncluding)
        }

        var apkFile: File? =
          item.stagedApkPath.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.exists() && it.isFile }
        var installSource = InstallSource.UNKNOWN

        if (apkFile == null && item.needsDownload) {
          emitMessage("Downloading ${item.repoSlug} ($position/$total)…")
          val downloaded =
            WidgetSyncEngine.downloadAndExtractRepo(
              appCtx,
              item.repoSlug,
              triggerAutoInstall = false,
            )
          val path = downloaded?.stagedApkPath.orEmpty()
          apkFile = path.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.exists() && it.isFile }
          installSource = InstallSource.GITHUB
          reloadState()
          if (apkFile == null) {
            emitMessage("Skipped ${item.repoSlug}: download failed")
            installAllCoordinator.recordActiveFailedOrSkipped()
            continue
          }
        }

        if (apkFile == null) {
          emitMessage("Skipped ${item.repoSlug}: APK file missing")
          installAllCoordinator.recordActiveFailedOrSkipped()
          continue
        }

        val (resolvedLabel, resolvedSource) =
          resolveRepoLabelAndSource(apkFile, item.repoSlug, installSource)
        val compat = ApkPackageInstaller.checkInstallCompatibility(appCtx, apkFile)
        if (compat is InstallCompatibility.SignatureMismatch) {
          installAllCoordinator.markAwaitingResult(compat.packageName)
          _uiState.update {
            it.copy(
              pendingSignatureMismatch = PendingSignatureMismatchState(
                repoSlug = resolvedLabel,
                packageName = compat.packageName,
                variantSwitchTarget = null,
                installedCertPrefix = compat.installedCertPrefix,
                apkCertPrefix = compat.apkCertPrefix,
                previousSeenApkCertPrefix = "",
                previousAttemptFailed = false,
                apkFile = apkFile,
                displayLabel = resolvedLabel,
              ),
            )
          }
          return@launch
        }
        if (compat is InstallCompatibility.VersionDowngrade) {
          emitMessage("Skipped $resolvedLabel: ${compat.message}")
          installAllCoordinator.recordActiveFailedOrSkipped()
          continue
        }

        val info = ApkPackageInstaller.inspectInstallConfirmation(appCtx, apkFile, resolvedLabel)
        if (info.packageName.isNotBlank()) {
          installAllCoordinator.markAwaitingResult(info.packageName)
        }
        if (_uiState.value.widgetConfig.confirmBeforeInstall) {
          installAllCoordinator.markAwaitingResult(info.packageName)
          _uiState.update {
            it.copy(
              pendingInstallConfirmation = PendingInstallConfirmationState(
                info = info,
                queuedRemainingCount = remainingAfter,
                installSource = resolvedSource,
              ),
            )
          }
          return@launch
        }

        emitMessage("Installing $resolvedLabel ($position/$total)…")
        val launchedOk =
          executeInstallInternal(
            file = apkFile,
            displayLabel = info.displayLabel,
            installSource = resolvedSource,
            isReinstall = info.isUpdate,
            fromInstallAllQueue = true,
            expectedPackageName = info.packageName,
          )
        if (launchedOk) {
          return@launch
        }
        // If PermissionRequired cancelled the queue, exit cleanly instead of continuing.
        if (!installAllCoordinator.isActive()) {
          return@launch
        }
      }
    }
  }

  private fun resolveRepoLabelAndSource(
    file: File,
    explicitLabel: String = "",
    explicitSource: InstallSource = InstallSource.UNKNOWN,
  ): Pair<String, InstallSource> {
    val fileAbs = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
    val matchedRepo =
      _uiState.value.widgetSnapshot.repos.firstOrNull { repo ->
        repo.stagedApkPath.isNotBlank() &&
          runCatching { File(repo.stagedApkPath).canonicalPath }.getOrDefault(repo.stagedApkPath) == fileAbs
      }
    val label =
      explicitLabel.trim().ifBlank { matchedRepo?.repoSlug.orEmpty() }.ifBlank { file.name }
    val source = WidgetSyncEngine.detectInstallSourceForApk(appCtx, file, explicitSource)
    return label to source
  }

  fun installApkFile(
    file: File,
    explicitSource: InstallSource = InstallSource.UNKNOWN,
    explicitLabel: String = "",
  ) {
    viewModelScope.launch(Dispatchers.IO) {
      if (!file.exists() || !file.isFile) {
        emitMessage("APK file not found")
        return@launch
      }
      val (resolvedLabel, resolvedSource) = resolveRepoLabelAndSource(file, explicitLabel, explicitSource)
      val compat = ApkPackageInstaller.checkInstallCompatibility(appCtx, file)
      if (compat is InstallCompatibility.SignatureMismatch) {
        _uiState.update {
          it.copy(
            pendingSignatureMismatch = PendingSignatureMismatchState(
              repoSlug = resolvedLabel,
              packageName = compat.packageName,
              variantSwitchTarget = null,
              installedCertPrefix = compat.installedCertPrefix,
              apkCertPrefix = compat.apkCertPrefix,
              previousSeenApkCertPrefix = "",
              previousAttemptFailed = false,
              apkFile = file,
              displayLabel = resolvedLabel,
            ),
          )
        }
        return@launch
      }

      val info = ApkPackageInstaller.inspectInstallConfirmation(appCtx, file, resolvedLabel)
      if (_uiState.value.widgetConfig.confirmBeforeInstall) {
        _uiState.update {
          it.copy(
            pendingInstallConfirmation = PendingInstallConfirmationState(
              info = info,
              queuedRemainingCount = 0,
              installSource = resolvedSource,
            ),
          )
        }
      } else {
        executeInstall(
          file = file,
          displayLabel = info.displayLabel,
          installSource = resolvedSource,
          isReinstall = info.isUpdate,
        )
      }
    }
  }

  private fun executeInstall(
    file: File,
    displayLabel: String,
    installSource: InstallSource = InstallSource.UNKNOWN,
    isReinstall: Boolean = false,
    fromInstallAllQueue: Boolean = false,
    expectedPackageName: String = "",
  ) {
    viewModelScope.launch(Dispatchers.IO) {
      val launched =
        executeInstallInternal(
          file = file,
          displayLabel = displayLabel,
          installSource = installSource,
          isReinstall = isReinstall,
          fromInstallAllQueue = fromInstallAllQueue,
          expectedPackageName = expectedPackageName,
        )
      if (!launched && fromInstallAllQueue && installAllCoordinator.isActive()) {
        advanceInstallAllQueue()
      }
    }
  }

  private suspend fun executeInstallInternal(
    file: File,
    displayLabel: String,
    installSource: InstallSource = InstallSource.UNKNOWN,
    isReinstall: Boolean = false,
    fromInstallAllQueue: Boolean = false,
    expectedPackageName: String = "",
  ): Boolean {
    val (resolvedLabel, resolvedSource) = resolveRepoLabelAndSource(file, displayLabel, installSource)
    if (fromInstallAllQueue) {
      installAllCoordinator.markAwaitingResult(expectedPackageName)
    }
    WidgetSyncEngine.recordPendingInstall(
      context = appCtx,
      apkFile = file,
      isReinstall = isReinstall,
      installSource = resolvedSource,
    )
    val res = ApkPackageInstaller.launchPackageInstaller(appCtx, file, resolvedLabel)
    return when (res) {
      is InstallLaunchResult.Launched -> {
        if (!fromInstallAllQueue) {
          emitMessage("Launching installer for $resolvedLabel")
        }
        true
      }
      is InstallLaunchResult.PermissionRequired -> {
        WidgetSyncEngine.clearPendingInstall(appCtx)
        if (fromInstallAllQueue || installAllCoordinator.isActive()) {
          installAllCoordinator.clear()
          _uiState.update { it.copy(isInstallingAll = false, installAllRemainingCount = 0) }
        }
        emitMessage("Permission required — please enable 'Install unknown apps'")
        withContext(Dispatchers.Main) {
          openInstallPermissionSettings()
        }
        false
      }
      is InstallLaunchResult.SignatureMismatch -> {
        WidgetSyncEngine.clearPendingInstall(appCtx)
        if (fromInstallAllQueue) {
          installAllCoordinator.markAwaitingResult(res.packageName)
        }
        _uiState.update {
          it.copy(
            pendingSignatureMismatch = PendingSignatureMismatchState(
              repoSlug = resolvedLabel,
              packageName = res.packageName,
              variantSwitchTarget = null,
              installedCertPrefix = res.installedCertPrefix,
              apkCertPrefix = res.apkCertPrefix,
              previousSeenApkCertPrefix = "",
              previousAttemptFailed = false,
              apkFile = file,
              displayLabel = resolvedLabel,
            ),
          )
        }
        true
      }
      is InstallLaunchResult.Error -> {
        WidgetSyncEngine.clearPendingInstall(appCtx)
        if (fromInstallAllQueue) {
          installAllCoordinator.recordActiveFailedOrSkipped()
        }
        emitMessage("Install error: ${res.message}")
        false
      }
    }
  }

  fun requestInstallConfirmationByPath(
    apkPath: String,
    label: String,
    explicitSource: InstallSource = InstallSource.UNKNOWN,
  ) {
    viewModelScope.launch(Dispatchers.IO) {
      val file = File(apkPath)
      if (!file.exists() || !file.isFile) return@launch
      val (resolvedLabel, resolvedSource) = resolveRepoLabelAndSource(file, label, explicitSource)
      val compat = ApkPackageInstaller.checkInstallCompatibility(appCtx, file)
      if (compat is InstallCompatibility.SignatureMismatch) {
        _uiState.update {
          it.copy(
            pendingSignatureMismatch = PendingSignatureMismatchState(
              repoSlug = resolvedLabel,
              packageName = compat.packageName,
              variantSwitchTarget = null,
              installedCertPrefix = compat.installedCertPrefix,
              apkCertPrefix = compat.apkCertPrefix,
              previousSeenApkCertPrefix = "",
              previousAttemptFailed = false,
              apkFile = file,
              displayLabel = resolvedLabel,
            ),
          )
        }
        return@launch
      }

      val info = ApkPackageInstaller.inspectInstallConfirmation(appCtx, file, resolvedLabel)
      _uiState.update {
        it.copy(
          pendingInstallConfirmation = PendingInstallConfirmationState(
            info = info,
            queuedRemainingCount = 0,
            installSource = resolvedSource,
          ),
        )
      }
    }
  }

  fun installApkByPath(apkPath: String, displayLabel: String, bypassConfirmation: Boolean) {
    viewModelScope.launch(Dispatchers.IO) {
      val file = File(apkPath)
      if (!file.exists() || !file.isFile) {
        emitMessage("APK not found at $apkPath")
        return@launch
      }
      val (resolvedLabel, resolvedSource) = resolveRepoLabelAndSource(file, displayLabel)
      if (bypassConfirmation || !_uiState.value.widgetConfig.confirmBeforeInstall) {
        executeInstall(file = file, displayLabel = resolvedLabel, installSource = resolvedSource)
      } else {
        requestInstallConfirmationByPath(apkPath, resolvedLabel, resolvedSource)
      }
    }
  }

  fun dismissPendingInstallConfirmation() {
    val pending = _uiState.value.pendingInstallConfirmation
    _uiState.update { it.copy(pendingInstallConfirmation = null) }
    if (pending != null && installAllCoordinator.matchesActive(pending.info.displayLabel, pending.info.packageName, requireAwaiting = false)) {
      installAllCoordinator.recordActiveFailedOrSkipped()
      advanceInstallAllQueue()
    }
  }

  fun confirmPendingInstall() {
    val pending = _uiState.value.pendingInstallConfirmation ?: return
    _uiState.update { it.copy(pendingInstallConfirmation = null) }
    val fromQueue =
      installAllCoordinator.matchesActive(pending.info.displayLabel, pending.info.packageName, requireAwaiting = false)
    executeInstall(
      file = pending.info.apkFile,
      displayLabel = pending.info.displayLabel,
      installSource = pending.installSource,
      isReinstall = pending.info.isUpdate,
      fromInstallAllQueue = fromQueue,
      expectedPackageName = pending.info.packageName,
    )
  }

  fun openInstallPermissionSettings() {
    ApkPackageInstaller.openUnknownSourcesSettings(appCtx)
  }

  fun dismissInstallConfirmation() {
    _uiState.update { it.copy(lastInstallConfirmation = null) }
  }

  fun openInstalledViaDialog(item: RepoWidgetItem) {
    val initialDialog =
      InstalledViaDialogState(
        repoSlug = item.repoSlug,
        displayName = item.repoSlug,
        packageName = item.apkPackageName,
        source = item.installedVia,
        versionName = item.installedVersionName.ifBlank { item.apkVersionName },
        versionCode = item.installedVersionCode.takeIf { c -> c > 0L } ?: item.apkVersionCode,
        installedAtMs = item.installedAtMs,
        runNumber = item.runNumber,
        downloadUrl = item.downloadUrl,
        apkFileName = item.assetName,
        apkSha256 = item.installedApkSha256.ifBlank { item.apkSha256 },
      )
    _uiState.update { it.copy(installedViaDialog = initialDialog) }
    viewModelScope.launch(Dispatchers.IO) {
      val live = WidgetSyncEngine.resolveInstalledViaDetails(appCtx, item)
      _uiState.update { state ->
        if (state.installedViaDialog?.repoSlug != item.repoSlug) return@update state
        state.copy(
          installedViaDialog =
            state.installedViaDialog.copy(
              displayName = live.displayName.ifBlank { item.repoSlug },
              packageName = live.packageName.ifBlank { item.apkPackageName },
              source = live.source,
              versionName = live.versionName.ifBlank { state.installedViaDialog.versionName },
              versionCode = live.versionCode.takeIf { c -> c > 0L } ?: state.installedViaDialog.versionCode,
              installedAtMs = live.installedAtMs.takeIf { ts -> ts > 0L } ?: state.installedViaDialog.installedAtMs,
              runNumber = live.runNumber,
              apkFileName = live.apkFileName.ifBlank { state.installedViaDialog.apkFileName },
              apkSha256 = live.apkSha256.ifBlank { state.installedViaDialog.apkSha256 },
            ),
        )
      }
    }
  }

  fun openInstalledViaConfirmationDialog(confirmation: InstallConfirmation) {
    val initialDialog =
      InstalledViaDialogState(
        repoSlug = confirmation.repoSlug,
        displayName = confirmation.repoSlug,
        packageName = confirmation.packageName,
        source = confirmation.installedVia,
        versionName = confirmation.versionName,
        versionCode = confirmation.versionCode,
        installedAtMs = confirmation.installedAtMs,
        runNumber = confirmation.runNumber,
        downloadUrl = "",
        apkFileName = confirmation.apkFileName,
        apkSha256 = confirmation.apkSha256,
      )
    _uiState.update { it.copy(installedViaDialog = initialDialog) }
    viewModelScope.launch(Dispatchers.IO) {
      val live = WidgetSyncEngine.resolveInstalledViaDetails(appCtx, confirmation)
      _uiState.update { state ->
        if (state.installedViaDialog?.packageName != confirmation.packageName) return@update state
        state.copy(
          installedViaDialog =
            state.installedViaDialog.copy(
              displayName = live.displayName.ifBlank { state.installedViaDialog.displayName },
              source = live.source,
              versionName = live.versionName.ifBlank { state.installedViaDialog.versionName },
              versionCode = live.versionCode.takeIf { c -> c > 0L } ?: state.installedViaDialog.versionCode,
              installedAtMs = live.installedAtMs.takeIf { ts -> ts > 0L } ?: state.installedViaDialog.installedAtMs,
              runNumber = live.runNumber,
              apkFileName = live.apkFileName.ifBlank { state.installedViaDialog.apkFileName },
              apkSha256 = live.apkSha256.ifBlank { state.installedViaDialog.apkSha256 },
            ),
        )
      }
    }
  }

  fun dismissInstalledViaDialog() {
    _uiState.update { it.copy(installedViaDialog = null) }
  }

  fun dismissSignatureMismatch() {
    val mismatch = _uiState.value.pendingSignatureMismatch
    _uiState.update { it.copy(pendingSignatureMismatch = null) }
    if (mismatch != null && installAllCoordinator.matchesActive(mismatch.repoSlug, mismatch.packageName, requireAwaiting = false)) {
      installAllCoordinator.recordActiveFailedOrSkipped()
      advanceInstallAllQueue()
    }
  }

  fun switchVariantFromMismatch() {
    dismissSignatureMismatch()
    emitMessage("Variant switched")
  }

  fun openMismatchAppInfo() {
    val mismatch = _uiState.value.pendingSignatureMismatch ?: return
    val intent = ApkPackageInstaller.buildAppDetailsIntent(mismatch.packageName)
    runCatching {
      intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      appCtx.startActivity(intent)
    }.onFailure {
      emitMessage("Could not open App Info")
    }
  }

  fun confirmUninstallAndReinstall() {
    val mismatch = _uiState.value.pendingSignatureMismatch ?: return
    val fromQueue =
      installAllCoordinator.matchesActive(mismatch.repoSlug, mismatch.packageName, requireAwaiting = false)
    _uiState.update { it.copy(pendingSignatureMismatch = null) }
    val res = ApkPackageInstaller.launchUninstall(appCtx, mismatch.packageName)
    if (res.isSuccess) {
      emitMessage("Uninstalling ${mismatch.packageName} — reinstalling shortly")
      viewModelScope.launch(Dispatchers.IO) {
        delay(2000L)
        executeInstall(
          mismatch.apkFile,
          mismatch.displayLabel,
          isReinstall = true,
          fromInstallAllQueue = fromQueue,
          expectedPackageName = mismatch.packageName,
        )
      }
    } else {
      emitMessage("Could not uninstall ${mismatch.packageName}")
      if (fromQueue) {
        installAllCoordinator.recordActiveFailedOrSkipped()
        advanceInstallAllQueue()
      }
    }
  }

  fun extractAndBuildPickedZip(uri: Uri) {
    viewModelScope.launch(Dispatchers.IO) {
      _uiState.update { it.copy(isExtractingPickedZip = true) }
      emitMessage("Inspecting picked .zip…")
      val engine = ZipExtractionEngine(appCtx)
      val displayName =
        runCatching {
          var resolved = ""
          appCtx.contentResolver.query(
            uri,
            arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
          )?.use { c ->
            if (c.moveToFirst()) resolved = c.getString(0).orEmpty().trim()
          }
          resolved
        }.getOrDefault("").ifBlank { "picked.zip" }

      val classification =
        runCatching {
          appCtx.contentResolver.openInputStream(uri)?.use { stream ->
            ExportFolderWatcher.inspectZipArchiveContents(stream)
          } ?: ExportFolderWatcher.ZipArchiveClassification()
        }.getOrDefault(ExportFolderWatcher.ZipArchiveClassification())

      if (classification.shouldBuildSourceProject) {
        val stem = TermuxApkBuilder.sanitizeProjectSlug(displayName)
        val srcExtracted =
          runCatching {
            engine.extractSourceProject(
              sourceUri = uri,
              zipFileName = displayName,
              projectStem = stem,
              maxExtractSizeMb = 512,
              keepZipInTempFolder = true,
            )
          }.getOrNull()
        _uiState.update { it.copy(isExtractingPickedZip = false) }
        if (srcExtracted != null && srcExtracted.hasGradleBuild) {
          val exportCfg = ExportFolderWatcher.loadConfig(appCtx)
          val termuxCfg = TermuxApkBuilder.loadConfig(appCtx)
          val cachedZip = srcExtracted.usedZipPath?.let(::File)
          val sharedZipPath =
            ExportFolderWatcher.copyZipToSharedSourcesForTermux(
              context = appCtx,
              sourceUri = uri,
              zipName = displayName,
              cachedLocalZip = cachedZip,
            ).orEmpty()
          val sharedOutDir = TermuxApkBuilder.resolveOutputBuiltApkDir(exportCfg.treeUri)
          val installedVc =
            srcExtracted.applicationId.takeIf { it.isNotBlank() }?.let {
              ApkPackageInstaller.getInstalledAppInfo(appCtx, it)?.versionCode ?: 0L
            } ?: 0L
          if (sharedZipPath.isNotBlank()) {
            val summary =
              ExportBuildPipeline.enqueueSourceBuilds(
                context = appCtx,
                builds =
                  listOf(
                    com.example.engine.QueuedTermuxBuild(
                      projectName = srcExtracted.projectName,
                      zipName = displayName,
                      extractedSourceDir = srcExtracted.extractedProjectDir,
                      sharedInputPath = sharedZipPath,
                      sharedOutputDir = sharedOutDir,
                      variant = termuxCfg.buildVariant,
                      minVersionCode = if (installedVc > 0L) installedVc + 1L else 0L,
                    ),
                  ),
              )
            reloadState()
            when {
              summary.startedJob != null ->
                emitMessage("Termux build started for ${summary.startedJob.projectName}")
              summary.launchError != null ->
                emitMessage(summary.launchError)
              summary.enqueuedCount > 0 ->
                emitMessage("Queued Termux build for ${srcExtracted.projectName}")
            }
          } else {
            reloadState()
            emitMessage("Could not stage $displayName for Termux build")
          }
          return@launch
        }
      }

      val res = engine.extractArchive(uri, displayName, 512, null)
      _uiState.update { it.copy(isExtractingPickedZip = false) }
      reloadState()
      val bestApk = ApkPackageInstaller.pickBestApkFromFiles(res.extractedApkPaths.map(::File))
      if (bestApk != null && bestApk.exists() && bestApk.isFile) {
        withContext(Dispatchers.Main) {
          installApkFile(bestApk, explicitSource = InstallSource.EXPORTS, explicitLabel = displayName)
        }
      } else {
        val sweep = ExportBuildPipeline.runFullExportSweep(appCtx, ignoreProcessed = true)
        if (sweep.startedJob != null) {
          emitMessage("Termux build started for ${sweep.startedJob.projectName}")
        } else if (sweep.launchError != null) {
          emitMessage(sweep.launchError)
        }
      }
    }
  }

  fun installPickedApkUri(uri: Uri) {
    viewModelScope.launch(Dispatchers.IO) {
      val staged = ExportFolderWatcher.copyApkUriToStagedFile(appCtx, uri)
      if (staged != null && staged.exists() && staged.length() > 0L) {
        withContext(Dispatchers.Main) {
          installApkFile(staged)
        }
      } else {
        emitMessage("Could not read picked APK file")
      }
    }
  }

  fun onTermuxPermissionResult(granted: Boolean) {
    viewModelScope.launch(Dispatchers.IO) {
      reloadState()
      if (granted) {
        emitMessage("Termux permission granted!")
        ExportBuildPipeline.drainQueue(appCtx)
      } else {
        emitMessage("Termux RUN_COMMAND permission denied")
      }
    }
  }

  fun openTermuxApp(context: Context) {
    val recent = _uiState.value.termuxRecentJobs.firstOrNull()
    TermuxApkBuilder.openTermuxApp(appCtx, recent?.sharedOutputDir.orEmpty())
  }

  fun openDownloadsAllFilesAccess() {
    val intent = ExportFolderWatcher.buildAllFilesAccessIntent(appCtx)
    runCatching {
      intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      appCtx.startActivity(intent)
    }.onFailure {
      emitMessage("Could not open All Files Access settings")
    }
  }

  fun saveAndVerifyToken(token: String) {
    viewModelScope.launch(Dispatchers.IO) {
      _uiState.update { it.copy(isVerifyingToken = true, tokenStatusMessage = null) }
      val trimmed = token.trim()
      WidgetSyncEngine.saveToken(appCtx, trimmed)
      val config = WidgetSyncEngine.loadConfig(appCtx)

      if (trimmed.isEmpty()) {
        _uiState.update {
          it.copy(
            isVerifyingToken = false,
            widgetConfig = config,
            tokenStatusValid = false,
            tokenStatusMessage = "Token removed",
          )
        }
        return@launch
      }

      val verified = WidgetSyncEngine.verifyToken(trimmed)
      _uiState.update {
        it.copy(
          isVerifyingToken = false,
          widgetConfig = config,
          tokenStatusValid = verified.first,
          tokenStatusMessage = verified.second,
        )
      }
      if (verified.first) {
        emitMessage("GitHub token verified successfully!")
        refreshBuilds()
      } else {
        emitMessage("Token verification failed: ${verified.second}")
      }
    }
  }

  fun toggleMonitor() {
    val running = _uiState.value.isMonitorRunning || _uiState.value.widgetConfig.autoWatchEnabled
    val next = !running
    setAutoWatchEnabled(next)
  }

  private fun setAutoWatchEnabled(enabled: Boolean) {
    viewModelScope.launch(Dispatchers.IO) {
      WidgetSyncEngine.saveAutoWatchEnabled(appCtx, enabled)
      val config = WidgetSyncEngine.loadConfig(appCtx)
      WidgetPeriodicSyncJobService.ensureScheduled(appCtx)
      _uiState.update { it.copy(widgetConfig = config, isMonitorRunning = enabled) }
      if (enabled) {
        startMonitor()
        emitMessage("Auto-watch started")
      } else {
        stopMonitor()
        emitMessage("Auto-watch stopped")
      }
    }
  }

  private fun startMonitor() {
    WidgetSyncService.start(appCtx, WidgetSyncService.ACTION_START_MONITOR)
    monitorJob?.cancel()
    _uiState.update { it.copy(isMonitorRunning = true) }
    monitorJob =
      viewModelScope.launch(Dispatchers.IO) {
        while (isActive) {
          val intervalSec = WidgetSyncEngine.loadConfig(appCtx).pollIntervalSeconds.coerceIn(15, 300)
          delay(intervalSec * 1000L)
          val config = WidgetSyncEngine.loadConfig(appCtx)
          if (!config.autoWatchEnabled) {
            _uiState.update { it.copy(isMonitorRunning = WidgetSyncService.isMonitorRunning.value) }
            break
          }
          if (!WidgetSyncService.isMonitorRunning.value) {
            startSyncJob(emitReadyToast = false)
            activeSyncJob?.join()
          }
        }
      }
  }

  private fun stopMonitor() {
    monitorJob?.cancel()
    monitorJob = null
    if (WidgetSyncService.isMonitorRunning.value) {
      WidgetSyncService.start(appCtx, WidgetSyncService.ACTION_STOP_MONITOR)
    }
    _uiState.update { it.copy(isMonitorRunning = false) }
  }

  fun setAutoDownload(enabled: Boolean) {
    viewModelScope.launch(Dispatchers.IO) {
      WidgetSyncEngine.saveAutoDownloadEnabled(appCtx, enabled)
      val config = WidgetSyncEngine.loadConfig(appCtx)
      _uiState.update { it.copy(widgetConfig = config) }
      emitMessage(if (enabled) "Auto-download enabled" else "Auto-download disabled")
    }
  }

  fun setAutoInstall(enabled: Boolean) {
    viewModelScope.launch(Dispatchers.IO) {
      WidgetSyncEngine.saveAutoInstallEnabled(appCtx, enabled)
      val config = WidgetSyncEngine.loadConfig(appCtx)
      _uiState.update { it.copy(widgetConfig = config) }
      emitMessage(if (enabled) "Auto-install enabled" else "Auto-install disabled")
    }
  }

  fun setPollInterval(seconds: Int) {
    viewModelScope.launch(Dispatchers.IO) {
      WidgetSyncEngine.savePollIntervalSeconds(appCtx, seconds)
      val config = WidgetSyncEngine.loadConfig(appCtx)
      _uiState.update { it.copy(widgetConfig = config) }
      if (config.autoWatchEnabled) {
        startMonitor()
      }
      emitMessage("Poll interval set to ${seconds}s")
    }
  }

  fun addTrackedRepo(slug: String) {
    viewModelScope.launch(Dispatchers.IO) {
      val trimmed = slug.trim()
      if (trimmed.isEmpty()) return@launch
      val config = _uiState.value.widgetConfig
      if (trimmed !in config.trackedRepos) {
        val updatedRepos = config.trackedRepos + trimmed
        WidgetSyncEngine.saveTrackedRepos(appCtx, updatedRepos)
        WidgetPeriodicSyncJobService.ensureScheduled(appCtx)
        val newConfig = WidgetSyncEngine.loadConfig(appCtx)
        _uiState.update { it.copy(widgetConfig = newConfig) }
        refreshBuilds()
        emitMessage("Added $trimmed")
      }
    }
  }

  fun removeTrackedRepo(slug: String) {
    viewModelScope.launch(Dispatchers.IO) {
      val config = _uiState.value.widgetConfig
      val updatedRepos = config.trackedRepos.filterNot { it.equals(slug, ignoreCase = true) }
      WidgetSyncEngine.saveTrackedRepos(appCtx, updatedRepos)
      WidgetPeriodicSyncJobService.ensureScheduled(appCtx)
      val newConfig = WidgetSyncEngine.loadConfig(appCtx)
      _uiState.update { it.copy(widgetConfig = newConfig) }
      refreshBuilds()
      emitMessage("Removed $slug")
    }
  }

  fun setRepoVariantPreference(slug: String, variant: String) {
    viewModelScope.launch(Dispatchers.IO) {
      WidgetSyncEngine.saveRepoVariantPref(appCtx, slug, variant)
      val newConfig = WidgetSyncEngine.loadConfig(appCtx)
      _uiState.update { it.copy(widgetConfig = newConfig) }
      refreshBuilds()
      emitMessage("Variant for $slug set to ${variant.ifBlank { "Auto" }}")
    }
  }

  fun selectExportFolder(uri: Uri) {
    viewModelScope.launch(Dispatchers.IO) {
      ExportFolderWatcher.saveExportFolder(appCtx, uri)
      WidgetPeriodicSyncJobService.ensureScheduled(appCtx)
      val exportCfg = ExportFolderWatcher.loadConfig(appCtx)
      _uiState.update { it.copy(exportFolderConfig = exportCfg) }
      emitMessage("Export folder set: ${exportCfg.folderLabel}")
      refreshBuilds()
    }
  }

  fun clearExportFolder() {
    viewModelScope.launch(Dispatchers.IO) {
      ExportFolderWatcher.clearExportFolder(appCtx)
      WidgetPeriodicSyncJobService.ensureScheduled(appCtx)
      val exportCfg = ExportFolderWatcher.loadConfig(appCtx)
      _uiState.update { it.copy(exportFolderConfig = exportCfg) }
      emitMessage("Cleared export folder")
    }
  }

  fun setAutoPipelineEnabled(enabled: Boolean) {
    viewModelScope.launch(Dispatchers.IO) {
      val exportCfg = ExportFolderWatcher.saveAutoPipelineEnabled(appCtx, enabled)
      WidgetPeriodicSyncJobService.ensureScheduled(appCtx)
      _uiState.update {
        it.copy(
          exportFolderConfig = exportCfg,
          lastExportScanStatus =
            if (enabled) {
              it.lastExportScanStatus?.takeUnless { s -> s == "Auto Pipeline paused" }
            } else {
              "Auto Pipeline paused"
            },
        )
      }
      if (!enabled) {
        AutoPipelineWidgetEngine.saveAndUpdateWidget(appCtx, AutoPipelineStatus.SETUP, "Paused")
        emitMessage("Auto Pipeline paused")
      } else {
        AutoPipelineWidgetEngine.saveAndUpdateWidget(appCtx, AutoPipelineStatus.READY)
        emitMessage("Auto Pipeline enabled")
        if (exportCfg.isPipelineReady) {
          val sweep = runCatching { ExportBuildPipeline.runFullExportSweep(appCtx) }.getOrNull()
          val recentJobs = TermuxApkBuilder.loadRecentJobs(appCtx)
          val queuedCount = ExportBuildPipeline.getQueuedCount(appCtx)
          val zips = ZipExtractionEngine(appCtx).listUsedZips()
          _uiState.update {
            it.copy(
              termuxRecentJobs = recentJobs,
              queuedTermuxBuildCount = queuedCount,
              usedZips = zips,
              lastExportScanStatus =
                when {
                  sweep?.startedJob != null -> "Started Termux build: ${sweep.startedJob.projectName}"
                  sweep != null && sweep.readyApks.isNotEmpty() -> "Ready: ${sweep.readyApks.size} APK(s)"
                  else -> it.lastExportScanStatus
                },
            )
          }
        }
      }
    }
  }

  fun setNotificationsEnabled(enabled: Boolean) {
    viewModelScope.launch(Dispatchers.IO) {
      WidgetSyncEngine.saveNotificationsEnabled(appCtx, enabled)
      val config = WidgetSyncEngine.loadConfig(appCtx)
      _uiState.update { it.copy(widgetConfig = config) }
      emitMessage(if (enabled) "Notifications enabled" else "Notifications disabled")
    }
  }

  fun sendTestNotification() {
    viewModelScope.launch(Dispatchers.Main) {
      WidgetNotificationHelper.showTestNotification(appCtx)
      emitMessage("Sent test notification")
    }
  }

  fun setConfirmBeforeInstall(enabled: Boolean) {
    viewModelScope.launch(Dispatchers.IO) {
      WidgetSyncEngine.saveConfirmBeforeInstall(appCtx, enabled)
      val config = WidgetSyncEngine.loadConfig(appCtx)
      _uiState.update { it.copy(widgetConfig = config) }
      emitMessage(if (enabled) "Confirm before install enabled" else "Confirm before install disabled")
    }
  }

  fun setWebDashboardEnabled(enabled: Boolean) {
    viewModelScope.launch(Dispatchers.IO) {
      WidgetSyncEngine.saveWebDashboardEnabled(appCtx, enabled)
      if (enabled) {
        val started = LocalWebMirrorServer.start(appCtx)
        WidgetSyncService.start(appCtx, WidgetSyncService.ACTION_START_WEB_DASHBOARD)
        val config = WidgetSyncEngine.loadConfig(appCtx)
        val port = LocalWebMirrorServer.activePort.value.takeIf { it > 0 } ?: LocalWebMirrorServer.DEFAULT_PORT
        _uiState.update {
          it.copy(
            widgetConfig = config,
            isWebDashboardRunning = started,
            webDashboardPort = port,
          )
        }
        emitMessage(
          if (started) "ADB Web Dashboard listening on 127.0.0.1:$port"
          else LocalWebMirrorServer.lastError.value ?: "Could not start ADB Web Dashboard",
        )
      } else {
        LocalWebMirrorServer.stop()
        if (WidgetSyncService.isWebDashboardRunning.value) {
          WidgetSyncService.start(appCtx, WidgetSyncService.ACTION_STOP_WEB_DASHBOARD)
        }
        val config = WidgetSyncEngine.loadConfig(appCtx)
        _uiState.update {
          it.copy(
            widgetConfig = config,
            isWebDashboardRunning = false,
          )
        }
        emitMessage("ADB Web Dashboard stopped")
      }
    }
  }

  fun clearUsedZips() {
    viewModelScope.launch(Dispatchers.IO) {
      ZipExtractionEngine(appCtx).clearUsedZips()
      reloadState()
      emitMessage("Cleared cached archives")
    }
  }

  fun importReposConf(uri: Uri) {
    viewModelScope.launch(Dispatchers.IO) {
      val imported =
        runCatching {
          appCtx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        }.getOrNull()
      if (!imported.isNullOrBlank()) {
        val slugs =
          imported.lineSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .toList()
        if (slugs.isNotEmpty()) {
          val config = _uiState.value.widgetConfig
          val merged = (config.trackedRepos + slugs).distinct()
          WidgetSyncEngine.saveTrackedRepos(appCtx, merged)
          WidgetPeriodicSyncJobService.ensureScheduled(appCtx)
          val newConfig = WidgetSyncEngine.loadConfig(appCtx)
          _uiState.update { it.copy(widgetConfig = newConfig) }
          refreshBuilds()
          emitMessage("Imported ${slugs.size} repos from repos.conf")
        } else {
          emitMessage("repos.conf contained no valid repos")
        }
      } else {
        emitMessage("Could not read repos.conf")
      }
    }
  }

  fun exportReposConf() {
    viewModelScope.launch(Dispatchers.IO) {
      val slugs = _uiState.value.widgetConfig.trackedRepos
      val content = "# Archive Watcher repos.conf\n" + slugs.joinToString("\n")
      val file = File(appCtx.cacheDir, "repos.conf")
      runCatching { file.writeText(content) }
      if (file.exists()) {
        val uri = FileProvider.getUriForFile(appCtx, "${appCtx.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
          type = "text/plain"
          putExtra(Intent.EXTRA_STREAM, uri)
          addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, "Export repos.conf").apply {
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { appCtx.startActivity(chooser) }
      }
    }
  }

  fun shareWebShortcut(os: String) {
    viewModelScope.launch(Dispatchers.IO) {
      val port = _uiState.value.webDashboardPort.takeIf { it > 0 } ?: LocalWebMirrorServer.DEFAULT_PORT
      val spec = WebShortcutScripts.forOs(os = os, port = port)
      val file = File(appCtx.cacheDir, spec.fileName)
      runCatching { file.writeText(spec.content) }
      if (file.exists()) {
        val uri = FileProvider.getUriForFile(appCtx, "${appCtx.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
          type = "text/plain"
          putExtra(Intent.EXTRA_STREAM, uri)
          putExtra(Intent.EXTRA_SUBJECT, spec.fileName)
          addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, "Share ${spec.fileName}").apply {
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { appCtx.startActivity(chooser) }
      } else {
        emitMessage("Could not create ${spec.fileName}")
      }
    }
  }

  fun onAppForegrounded() {
    val elapsedSinceSyncMs = System.currentTimeMillis() - lastAutoSyncAtMs
    val shouldSyncNow =
      activeSyncCount.get() == 0 && (lastAutoSyncAtMs == 0L || elapsedSinceSyncMs >= 3_000L)
    if (shouldSyncNow) {
      startSyncJob(
        emitReadyToast = false,
        loadLocalStateFirst = true,
        ensureMonitorStarted = true,
      )
    } else {
      reloadState()
      viewModelScope.launch(Dispatchers.IO) {
        val config = WidgetSyncEngine.loadConfig(appCtx)
        WidgetPeriodicSyncJobService.ensureScheduled(appCtx)
        if (config.autoWatchEnabled && monitorJob?.isActive != true) {
          startMonitor()
        }
      }
    }
  }

  fun onAppResumed() {
    reloadState()
    viewModelScope.launch(Dispatchers.IO) {
      val config = WidgetSyncEngine.loadConfig(appCtx)
      if (config.autoWatchEnabled && (monitorJob?.isActive != true || !WidgetSyncService.isMonitorRunning.value)) {
        startMonitor()
      }
    }
  }

  fun onAppBackgrounded() {
    WidgetNotificationHelper.syncAppBadgeDot(appCtx)
    viewModelScope.launch(Dispatchers.IO) {
      val config = WidgetSyncEngine.loadConfig(appCtx)
      WidgetPeriodicSyncJobService.ensureScheduled(appCtx)
      if (config.autoWatchEnabled) {
        if (!WidgetSyncService.isMonitorRunning.value) {
          val started = WidgetSyncService.start(appCtx, WidgetSyncService.ACTION_START_MONITOR)
          if (!started) {
            WidgetPeriodicSyncJobService.scheduleFollowUpCheck(appCtx, delayMs = 30_000L)
          }
        }
      } else if (config.webDashboardEnabled && !WidgetSyncService.isWebDashboardRunning.value) {
        WidgetSyncService.start(appCtx, WidgetSyncService.ACTION_START_WEB_DASHBOARD)
      }
    }
  }

  fun refreshLocalStorage() {
    reloadState()
  }

  fun onTermuxBuildErrorFromTermux(error: String) {
    emitMessage("Termux build error: $error")
    reloadState()
  }

  fun onTriggeredExportScanFromTermux() {
    refreshBuilds()
  }

  fun triggerTermuxPermissionPromptFromIntent() {
    viewModelScope.launch {
      _requestTermuxPermissionEvents.emit(Unit)
    }
  }

  fun openSettingsFromWidgetIntent() {
    viewModelScope.launch {
      _openSettingsTabEvents.emit(Unit)
    }
  }

  fun dismissBuildStartedBanner() {
    _uiState.update { it.copy(activeBuildStartedBanner = null) }
  }

  fun clearBuildActivities() {
    viewModelScope.launch(Dispatchers.IO) {
      BuildActivityStore.clear(appCtx)
      _uiState.update { it.copy(buildActivities = emptyList(), activeBuildStartedBanner = null) }
    }
  }

  fun openBuildActivityFromNotification(repoLabel: String = "") {
    viewModelScope.launch(Dispatchers.IO) {
      val activities = BuildActivityStore.load(appCtx)
      val cleanLabel = repoLabel.trim()
      val matchedStarted =
        activities.firstOrNull { entry ->
          entry.type == BuildActivityType.BUILD_STARTED &&
            (cleanLabel.isBlank() || entry.title.equals(cleanLabel, ignoreCase = true))
        } ?: activities.firstOrNull { it.type == BuildActivityType.BUILD_STARTED }
      _uiState.update {
        it.copy(
          buildActivities = activities,
          activeBuildStartedBanner = matchedStarted ?: it.activeBuildStartedBanner,
        )
      }
      _openBuildsTabEvents.emit(Unit)
    }
  }

  private fun startWebDashboardListener() {
    viewModelScope.launch(Dispatchers.IO) {
      LocalWebMirrorServer.isRunning.collect { running ->
        val port = LocalWebMirrorServer.activePort.value.takeIf { it > 0 } ?: LocalWebMirrorServer.DEFAULT_PORT
        _uiState.update { it.copy(isWebDashboardRunning = running, webDashboardPort = port) }
      }
    }
    viewModelScope.launch(Dispatchers.IO) {
      LocalWebMirrorServer.stateChangedEvents.collect {
        loadLocalStateIntoUi()
      }
    }
  }

  private fun startBuildActivityListener() {
    buildActivityJob?.cancel()
    buildActivityJob =
      viewModelScope.launch(Dispatchers.IO) {
        BuildActivityStore.liveActivity.collect { entries ->
          _uiState.update { it.copy(buildActivities = entries) }
        }
      }
  }

  private fun startTermuxEventListener() {
    termuxEventJob?.cancel()
    termuxEventJob =
      viewModelScope.launch(Dispatchers.IO) {
        TermuxApkBuilder.statusEvents.collect { event ->
          when (event) {
            is TermuxStatusEvent.Progress -> {
              reloadState()
            }
            is TermuxStatusEvent.ApkReady -> {
              reloadState()
              val cfg = _uiState.value.widgetConfig
              if (cfg.confirmBeforeInstall) {
                emitMessage("Termux APK ready: ${event.displayLabel}")
                requestInstallConfirmationByPath(event.apkPath, event.displayLabel, InstallSource.EXPORTS)
              } else if (!cfg.autoInstallEnabled || !ApkPackageInstaller.canInstallPackages(appCtx)) {
                emitMessage("APK ready: ${event.displayLabel}")
                installApkByPath(event.apkPath, event.displayLabel, bypassConfirmation = true)
              } else {
                emitMessage("Built ${event.displayLabel} — installing automatically")
              }
            }
            is TermuxStatusEvent.Failed -> {
              reloadState()
              emitMessage("Termux build failed: ${event.message}")
            }
          }
        }
      }
  }

  private fun startWidgetSnapshotListener() {
    widgetSnapshotJob?.cancel()
    widgetSnapshotJob =
      viewModelScope.launch(Dispatchers.IO) {
        WidgetSyncEngine.liveSnapshot.collect { snap ->
          if (snap.updatedAt == 0L && snap.repos.isEmpty()) return@collect
          _uiState.update { it.copy(widgetSnapshot = preserveSyncingFlag(snap)) }
        }
      }
  }

  private fun startWidgetEventListener() {
    widgetEventJob?.cancel()
    widgetEventJob =
      viewModelScope.launch(Dispatchers.IO) {
        WidgetSyncEngine.events.collect { event ->
          when (event) {
            is AssistantEvent.BuildStarted -> {
              val startedEntry =
                BuildActivityEntry(
                  id = event.activityId.ifBlank { "build_started:${event.repoSlug.lowercase()}:${event.startedAtMs}" },
                  type = BuildActivityType.BUILD_STARTED,
                  title = event.repoSlug,
                  detail = listOfNotNull(
                    if (event.runNumber > 0) "Run #${event.runNumber}" else null,
                    event.branch.ifBlank { null },
                    event.workflowTitle.ifBlank { null },
                  ).joinToString(" · "),
                  source = event.source,
                  runNumber = event.runNumber,
                  timestampMs = event.startedAtMs,
                  htmlUrl = event.htmlUrl,
                )
              _uiState.update { it.copy(activeBuildStartedBanner = startedEntry) }
              val runPart = if (event.runNumber > 0) " #${event.runNumber}" else ""
              emitMessage("Build started · ${event.repoSlug}$runPart")
            }

            is AssistantEvent.PackageInstalled -> {
              val confirmation =
                InstallConfirmation(
                  repoSlug = event.repoSlug,
                  packageName = event.packageName,
                  runNumber = event.runNumber,
                  versionName = event.versionName,
                  installedAtMs = System.currentTimeMillis(),
                  isUpdate = event.isUpdate,
                  installedVia = event.installedVia,
                  apkFileName = event.apkFileName,
                  apkSha256 = event.apkSha256,
                  versionCode = event.versionCode,
                )
              _uiState.update { current ->
                val existing = current.lastInstallConfirmation
                val keepExisting =
                  existing != null &&
                    existing.packageName.equals(event.packageName, ignoreCase = true) &&
                    existing.installedVia != InstallSource.UNKNOWN &&
                    event.installedVia == InstallSource.UNKNOWN
                val clearBanner =
                  current.activeBuildStartedBanner?.title?.equals(event.repoSlug, ignoreCase = true) == true
                current.copy(
                  lastInstallConfirmation = if (keepExisting) existing else confirmation,
                  activeBuildStartedBanner = if (clearBanner) null else current.activeBuildStartedBanner,
                )
              }
              ZipExtractionEngine(appCtx).cleanExportsPredatingInstalls()
              reloadState()
              val verb = if (event.isUpdate) "Updated" else "Installed"
              val runPart = if (event.runNumber > 0) " #${event.runNumber}" else ""
              emitMessage("$verb ${event.repoSlug}$runPart")
              if (installAllCoordinator.matchesActive(event.repoSlug, event.packageName)) {
                installAllCoordinator.recordActiveSucceeded()
                advanceInstallAllQueue()
              }
            }

            is AssistantEvent.InstallNotCompleted -> {
              emitMessage(event.message)
              reloadState()
              if (installAllCoordinator.matchesActive(event.repoSlug)) {
                installAllCoordinator.recordActiveFailedOrSkipped()
                advanceInstallAllQueue()
              }
            }

            is AssistantEvent.InstallSignatureMismatch -> {
              val apkFile = File(event.apkPath)
              if (apkFile.exists() && apkFile.isFile) {
                if (installAllCoordinator.matchesActive(event.repoSlug, event.packageName)) {
                  installAllCoordinator.markAwaitingResult(event.packageName)
                }
                _uiState.update {
                  it.copy(
                    pendingSignatureMismatch = PendingSignatureMismatchState(
                      repoSlug = event.repoSlug,
                      packageName = event.packageName,
                      variantSwitchTarget = null,
                      installedCertPrefix = event.installedCertPrefix,
                      apkCertPrefix = event.apkCertPrefix,
                      previousSeenApkCertPrefix = "",
                      previousAttemptFailed = true,
                      apkFile = apkFile,
                      displayLabel = event.repoSlug,
                    ),
                  )
                }
              } else {
                emitMessage(event.message)
                if (installAllCoordinator.matchesActive(event.repoSlug, event.packageName)) {
                  installAllCoordinator.recordActiveFailedOrSkipped()
                  advanceInstallAllQueue()
                }
              }
            }

            is AssistantEvent.DownloadFailed -> {
              emitMessage("Download failed for ${event.repoSlug}: ${event.message}")
            }

            is AssistantEvent.ReadyForAutoInstall -> {
              if (installAllCoordinator.isActive() &&
                installAllCoordinator.matchesActive(event.repoSlug, requireAwaiting = false)
              ) {
                // Already handled sequentially by the active Install All queue.
                return@collect
              }
              if (event.forceInstall || !_uiState.value.widgetConfig.confirmBeforeInstall) {
                installApkByPath(event.apkPath, event.repoSlug, bypassConfirmation = true)
              } else {
                requestInstallConfirmationByPath(event.apkPath, event.repoSlug, InstallSource.GITHUB)
              }
            }
          }
        }
      }
  }

  override fun onCleared() {
    super.onCleared()
    stopMonitor()
    installAllCoordinator.clear()
    termuxEventJob?.cancel()
    widgetSnapshotJob?.cancel()
    widgetEventJob?.cancel()
    buildActivityJob?.cancel()
  }
}
