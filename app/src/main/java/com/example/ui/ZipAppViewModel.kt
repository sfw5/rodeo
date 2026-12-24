package com.example.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.engine.ApkPackageInstaller
import com.example.engine.ExportFolderConfig
import com.example.engine.ExportFolderWatcher
import com.example.engine.InstallConfirmationInfo
import com.example.engine.InstallLaunchResult
import com.example.engine.TermuxApkBuilder
import com.example.engine.TermuxBuildJob
import com.example.engine.TermuxConfig
import com.example.engine.TermuxLaunchResult
import com.example.engine.TermuxStatusEvent
import com.example.engine.UsedZipEntry
import com.example.engine.ZipExtractionEngine
import com.example.widget.AssistantEvent
import com.example.widget.AutoPipelineStatus
import com.example.widget.AutoPipelineWidgetEngine
import com.example.widget.InstallConfirmation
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
import java.util.Locale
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SignatureMismatchPrompt(
  val repoSlug: String,
  val packageName: String,
  val apkFile: File,
  val installedCertPrefix: String,
  val apkCertPrefix: String,
  val message: String,
  val variantSwitchTarget: String? = null,
  val previousAttemptFailed: Boolean = false,
  val previousSeenApkCertPrefix: String = "",
)

data class TermuxFallbackPrompt(
  val title: String,
  val message: String,
  val command: String,
  val needsPermissionRequest: Boolean = false,
)

data class PendingInstallConfirmation(
  val info: InstallConfirmationInfo,
  val queuedRemainingCount: Int = 0,
)

data class ZipUiState(
  val usedZips: List<UsedZipEntry> = emptyList(),
  val isLoadingFiles: Boolean = false,
  val widgetConfig: WidgetConfig = WidgetConfig(),
  val widgetSnapshot: WidgetSnapshot = WidgetSnapshot(),
  val isMonitorRunning: Boolean = false,
  val canInstallPackages: Boolean = false,
  val isVerifyingToken: Boolean = false,
  val tokenStatusMessage: String? = null,
  val tokenStatusValid: Boolean? = null,
  val isInstallingAll: Boolean = false,
  val lastInstallConfirmation: InstallConfirmation? = null,
  val pendingInstallConfirmation: PendingInstallConfirmation? = null,
  val pendingSignatureMismatch: SignatureMismatchPrompt? = null,
  val exportFolderConfig: ExportFolderConfig = ExportFolderConfig(),
  val isScanningExportFolder: Boolean = false,
  val lastExportScanStatus: String? = null,
  val termuxConfig: TermuxConfig = TermuxConfig(),
  val termuxRecentJobs: List<TermuxBuildJob> = emptyList(),
  val isExtractingPickedZip: Boolean = false,
  val pendingTermuxPrompt: TermuxFallbackPrompt? = null,
)

class ZipAppViewModel(application: Application) : AndroidViewModel(application) {
  private val appContext = application.applicationContext
  private val engine = ZipExtractionEngine(appContext)

  private val _uiState = MutableStateFlow(loadInitialState())
  val uiState: StateFlow<ZipUiState> = _uiState.asStateFlow()

  private val _snackbarEvents = MutableSharedFlow<String>(extraBufferCapacity = 16)
  val snackbarEvents: SharedFlow<String> = _snackbarEvents.asSharedFlow()

  private val _requestTermuxPermissionEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
  val requestTermuxPermissionEvents: SharedFlow<Unit> = _requestTermuxPermissionEvents.asSharedFlow()

  private val _openSettingsTabEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
  val openSettingsTabEvents: SharedFlow<Unit> = _openSettingsTabEvents.asSharedFlow()

  private var pendingInstallAfterPermission: File? = null
  private var pendingReinstallAfterUninstall: SignatureMismatchPrompt? = null
  private val pendingInstallQueue = ArrayDeque<Pair<File, String>>()
  private val suppressedAutoMismatchKeys = mutableSetOf<String>()
  private val attemptedReinstallKeys = mutableSetOf<String>()
  private var activeInstallApkPath: String = ""
  private var inspectingConfirmApkPath: String = ""
  private var isInstallerSessionOpen = false
  private var pendingSyncOnOpen = true
  private var lastAutoSyncStartedAtMs = 0L
  private var lastDownloadsPipelineStartedAtMs = 0L
  private var hasShownAutoTermuxPrompt = false
  private var isAutoRefreshInFlight = false
  private var isAppInForeground = false
  private var foregroundLiveSyncJob: Job? = null

  private fun mismatchKey(packageName: String, apkFile: File): String {
    val sha = ApkPackageInstaller.computeFileSha256(apkFile).orEmpty().ifBlank { apkFile.absolutePath }
    return "${packageName.trim().lowercase(Locale.US)}:$sha"
  }

  private fun resolveVariantSwitchTarget(repoSlug: String, apkFile: File): String? {
    val tracked = _uiState.value.widgetConfig.trackedRepos
    if (tracked.none { it.equals(repoSlug, ignoreCase = true) }) return null
    val repoItem =
      _uiState.value.widgetSnapshot.repos.firstOrNull { it.repoSlug.equals(repoSlug, ignoreCase = true) }
    val apkVariant =
      WidgetSyncEngine.extractArtifactVariant(apkFile.name)
        .ifBlank { WidgetSyncEngine.extractArtifactVariant(repoItem?.assetName.orEmpty()) }
    return when (apkVariant) {
      "debug" -> "release"
      "release" -> "debug"
      else -> null
    }
  }

  private fun savePendingReinstall(prompt: SignatureMismatchPrompt?) {
    val prefs = appContext.getSharedPreferences(PENDING_REINSTALL_PREFS, android.content.Context.MODE_PRIVATE)
    if (prompt == null || prompt.packageName == appContext.packageName) {
      prefs.edit().remove(KEY_PENDING_REINSTALL).commit()
      return
    }
    val json =
      org.json.JSONObject().apply {
        put("repoSlug", prompt.repoSlug)
        put("packageName", prompt.packageName)
        put("apkPath", prompt.apkFile.absolutePath)
        put("installedCertPrefix", prompt.installedCertPrefix)
        put("apkCertPrefix", prompt.apkCertPrefix)
        put("message", prompt.message)
      }
    prefs.edit().putString(KEY_PENDING_REINSTALL, json.toString()).commit()
  }

  private fun consumePendingReinstall(): SignatureMismatchPrompt? {
    val mem = pendingReinstallAfterUninstall
    pendingReinstallAfterUninstall = null
    val prefs = appContext.getSharedPreferences(PENDING_REINSTALL_PREFS, android.content.Context.MODE_PRIVATE)
    val raw = prefs.getString(KEY_PENDING_REINSTALL, null)
    prefs.edit().remove(KEY_PENDING_REINSTALL).commit()
    if (mem != null) return mem
    if (raw.isNullOrBlank()) return null
    return runCatching {
      val o = org.json.JSONObject(raw)
      val pkg = o.optString("packageName").takeIf { it.isNotBlank() } ?: return@runCatching null
      val apkPath = o.optString("apkPath").takeIf { it.isNotBlank() } ?: return@runCatching null
      SignatureMismatchPrompt(
        repoSlug = o.optString("repoSlug"),
        packageName = pkg,
        apkFile = File(apkPath),
        installedCertPrefix = o.optString("installedCertPrefix"),
        apkCertPrefix = o.optString("apkCertPrefix"),
        message = o.optString("message"),
      )
    }.getOrNull()
  }

  companion object {
    private const val PENDING_REINSTALL_PREFS = "build_progress_widget_prefs"
    private const val KEY_PENDING_REINSTALL = "pending_reinstall_json"
  }

  init {
    refreshLocalStorage()
    WidgetPeriodicSyncJobService.ensureScheduled(appContext)
    viewModelScope.launch {
      WidgetSyncEngine.liveSnapshot.collect { snap ->
        _uiState.update { it.copy(widgetSnapshot = snap) }
      }
    }
    viewModelScope.launch {
      WidgetSyncEngine.verifyPendingInstall(appContext)?.let { confirmation ->
        _uiState.update { it.copy(lastInstallConfirmation = confirmation) }
      }
      WidgetSyncEngine.reconcileWithDevicePackages(appContext)
    }
    viewModelScope.launch {
      WidgetSyncService.isMonitorRunning.collect { running ->
        _uiState.update { it.copy(isMonitorRunning = running) }
      }
    }
    viewModelScope.launch {
      TermuxApkBuilder.statusEvents.collect { event ->
        when (event) {
          is TermuxStatusEvent.Progress -> {
            _uiState.update {
              it.copy(
                termuxRecentJobs = TermuxApkBuilder.loadRecentJobs(appContext),
                lastExportScanStatus = "${event.projectName}: ${event.statusText}",
              )
            }
          }

          is TermuxStatusEvent.ApkReady -> {
            _uiState.update {
              it.copy(
                termuxRecentJobs = TermuxApkBuilder.loadRecentJobs(appContext),
                lastExportScanStatus = "APK ready: ${event.displayLabel}",
              )
            }
            refreshLocalStorage()
            if (isAppInForeground) {
              enqueueOrLaunchInstall(
                apkFile = File(event.apkPath),
                fromAutoTrigger = false,
                displayLabel = event.displayLabel,
              )
            }
          }

          is TermuxStatusEvent.Failed -> {
            val jobs = TermuxApkBuilder.loadRecentJobs(appContext)
            val matchingCmd =
              jobs.firstOrNull { event.jobId.isNotBlank() && it.id == event.jobId }?.command
                ?.takeIf { it.isNotBlank() }
                ?: jobs.firstOrNull { it.projectName.equals(event.projectName, ignoreCase = true) }?.command
                  ?.takeIf { it.isNotBlank() }
                ?: jobs.firstOrNull()?.command.orEmpty()
            _uiState.update {
              it.copy(
                termuxRecentJobs = jobs,
                lastExportScanStatus = "Build failed (${event.projectName}): ${event.message}",
                pendingTermuxPrompt =
                  TermuxFallbackPrompt(
                    title = if (event.needsSetup) "Termux Setup Needed" else "Termux Build Failed",
                    message = event.message,
                    command = matchingCmd,
                  ),
              )
            }
          }
        }
      }
    }
    viewModelScope.launch {
      WidgetSyncEngine.events.collect { event ->
        when (event) {
          is AssistantEvent.ReadyForAutoInstall -> {
            refreshLocalStorage()
            if (event.forceInstall || _uiState.value.widgetConfig.autoInstallEnabled) {
              enqueueOrLaunchInstall(
                apkFile = File(event.apkPath),
                fromAutoTrigger = !event.forceInstall,
                displayLabel = event.repoSlug,
              )
            }
          }

          is AssistantEvent.PackageInstalled -> {
            isInstallerSessionOpen = false
            activeInstallApkPath = ""
            val confirmation =
              InstallConfirmation(
                repoSlug = event.repoSlug,
                packageName = event.packageName,
                runNumber = event.runNumber,
                versionName = event.versionName,
                installedAtMs = System.currentTimeMillis(),
                isUpdate = event.isUpdate,
              )
            _uiState.update { it.copy(lastInstallConfirmation = confirmation) }
            viewModelScope.launch {
              AutoPipelineWidgetEngine.saveAndUpdateWidget(appContext, AutoPipelineStatus.READY)
            }
            val verb = if (event.isUpdate) "Updated" else "Installed"
            val runPart = if (event.runNumber > 0) " #${event.runNumber}" else ""
            emitMessage("$verb ${event.repoSlug}$runPart successfully")
            launchNextQueuedInstall(_uiState.value.widgetSnapshot)
          }

          is AssistantEvent.DownloadFailed -> {
            emitMessage("${event.repoSlug}: ${event.message}")
          }

          is AssistantEvent.InstallNotCompleted -> {
            isInstallerSessionOpen = false
            activeInstallApkPath = ""
            emitMessage(event.message)
            launchNextQueuedInstall(_uiState.value.widgetSnapshot)
          }

          is AssistantEvent.InstallSignatureMismatch -> {
            isInstallerSessionOpen = false
            activeInstallApkPath = ""
            val file = File(event.apkPath)
            if (file.exists()) {
              val key = mismatchKey(event.packageName, file)
              if (key in suppressedAutoMismatchKeys || _uiState.value.pendingSignatureMismatch != null) {
                emitMessage(event.message)
              } else {
                suppressedAutoMismatchKeys.add(key)
                val prevFailed = key in attemptedReinstallKeys
                val switchTarget = resolveVariantSwitchTarget(event.repoSlug, file)
                val prevApkCert =
                  ApkPackageInstaller.recordAndDetectChangingApkCert(
                    appContext,
                    event.packageName,
                    event.apkCertPrefix,
                  )
                _uiState.update {
                  it.copy(
                    pendingSignatureMismatch =
                      SignatureMismatchPrompt(
                        repoSlug = event.repoSlug,
                        packageName = event.packageName,
                        apkFile = file,
                        installedCertPrefix = event.installedCertPrefix,
                        apkCertPrefix = event.apkCertPrefix,
                        message = event.message,
                        variantSwitchTarget = switchTarget,
                        previousAttemptFailed = prevFailed,
                        previousSeenApkCertPrefix = prevApkCert,
                      ),
                  )
                }
              }
            } else {
              emitMessage(event.message)
            }
          }
        }
      }
    }
  }

  private fun loadInitialState(): ZipUiState {
    return ZipUiState(
      widgetConfig = WidgetSyncEngine.loadConfig(appContext),
      widgetSnapshot = WidgetSyncEngine.loadSnapshot(appContext),
      isMonitorRunning = WidgetSyncService.isMonitorRunning.value,
      canInstallPackages = ApkPackageInstaller.canInstallPackages(appContext),
      exportFolderConfig = ExportFolderWatcher.loadConfig(appContext),
      termuxConfig = TermuxApkBuilder.loadConfig(appContext),
      termuxRecentJobs = TermuxApkBuilder.loadRecentJobs(appContext),
    )
  }

  fun dismissInstallConfirmation() {
    _uiState.update { it.copy(lastInstallConfirmation = null) }
  }

  fun onAppForegrounded() {
    isAppInForeground = true
    if (!isInstallerSessionOpen) {
      pendingSyncOnOpen = true
    }
    startForegroundLiveSyncLoop()
  }

  fun onAppBackgrounded() {
    isAppInForeground = false
    foregroundLiveSyncJob?.cancel()
    foregroundLiveSyncJob = null
  }

  private fun startForegroundLiveSyncLoop() {
    if (foregroundLiveSyncJob?.isActive == true) return
    foregroundLiveSyncJob =
      viewModelScope.launch {
        while (isAppInForeground) {
          val cfg = _uiState.value.widgetConfig
          val snap = _uiState.value.widgetSnapshot
          val waitMs =
            if (snap.activeCount > 0) 6_000L
            else cfg.pollIntervalSeconds.coerceIn(10, 300) * 1000L
          delay(waitMs)
          if (!isAppInForeground) break
          val liveCfg = _uiState.value.widgetConfig
          if (liveCfg.trackedRepos.isNotEmpty() && !isAutoRefreshInFlight && !isInstallerSessionOpen) {
            isAutoRefreshInFlight = true
            try {
              val synced = WidgetSyncEngine.syncAllRepos(appContext, allowAutoDownload = true)
              _uiState.update { it.copy(widgetSnapshot = synced) }
              refreshLocalStorage()
            } finally {
              isAutoRefreshInFlight = false
            }
          }
          val expCfg = _uiState.value.exportFolderConfig
          if (!isInstallerSessionOpen && _uiState.value.pendingSignatureMismatch == null) {
            if (!expCfg.hasDownloadsAccess) {
              triggerDownloadsAutoPipelineIfReady(force = false)
            }
            if (expCfg.isPipelineReady) {
              scanExportFolderInternal(fromAutoTrigger = true, forceRescan = false)
            }
          }
        }
      }
  }

  fun onAppResumed() {
    val canInstallNow = ApkPackageInstaller.canInstallPackages(appContext)
    val returningFromInstaller = isInstallerSessionOpen
    val pendingUninstallReinstall = consumePendingReinstall()
    val pending = pendingInstallAfterPermission
    val hasResumeInstallWork = pendingUninstallReinstall != null || (canInstallNow && pending != null)
    // Keep session flag active while verifying uninstall or launching pending permission install
    isInstallerSessionOpen = hasResumeInstallWork
    if (!hasResumeInstallWork) {
      activeInstallApkPath = ""
    }

    val loadedExportCfg = ExportFolderWatcher.loadConfig(appContext)
    _uiState.update {
      it.copy(
        widgetConfig = WidgetSyncEngine.loadConfig(appContext),
        widgetSnapshot = WidgetSyncEngine.loadSnapshot(appContext),
        isMonitorRunning = WidgetSyncService.isMonitorRunning.value,
        canInstallPackages = canInstallNow,
        exportFolderConfig = loadedExportCfg,
        termuxConfig = TermuxApkBuilder.loadConfig(appContext),
        termuxRecentJobs = TermuxApkBuilder.loadRecentJobs(appContext),
      )
    }
    refreshLocalStorage()
    WidgetPeriodicSyncJobService.ensureScheduled(appContext)

    var launchedFreshInstall = false
    if (pendingUninstallReinstall != null) {
      launchedFreshInstall = true
      val key = mismatchKey(pendingUninstallReinstall.packageName, pendingUninstallReinstall.apkFile)
      suppressedAutoMismatchKeys.add(key)
      attemptedReinstallKeys.add(key)
      viewModelScope.launch {
        val compatReady =
          withContext(Dispatchers.IO) {
            var stillInstalled =
              ApkPackageInstaller.getInstalledAppInfo(appContext, pendingUninstallReinstall.packageName) != null
            var attempts = 0
            while (stillInstalled && attempts < 20) {
              delay(250L)
              stillInstalled =
                ApkPackageInstaller.getInstalledAppInfo(appContext, pendingUninstallReinstall.packageName) != null
              attempts++
            }
            if (stillInstalled) return@withContext false
            // Allow PackageManagerService brief settle window after package removal before ACTION_VIEW
            delay(350L)
            ApkPackageInstaller.checkInstallCompatibility(appContext, pendingUninstallReinstall.apkFile) is
              com.example.engine.InstallCompatibility.Compatible
          }
        if (compatReady) {
          if (pendingUninstallReinstall.apkFile.exists()) {
            emitMessage("Old app removed — reinstalling ${pendingUninstallReinstall.repoSlug}…")
            installApkFile(
              apkFile = pendingUninstallReinstall.apkFile,
              fromAutoTrigger = false,
              forceViewIntent = true,
              isReinstall = true,
            )
          } else {
            isInstallerSessionOpen = false
            activeInstallApkPath = ""
            emitMessage("APK file missing — tap Sync to download again")
          }
        } else {
          isInstallerSessionOpen = false
          activeInstallApkPath = ""
          emitMessage("Uninstall wasn't completed for ${pendingUninstallReinstall.repoSlug} — uninstall old copy first, then tap Install")
        }
      }
    }

    if (canInstallNow && pending != null) {
      pendingInstallAfterPermission = null
      launchedFreshInstall = true
      enqueueOrLaunchInstall(pending, fromAutoTrigger = false)
    }

    val now = System.currentTimeMillis()
    val shouldForceSyncOnOpen =
      pendingSyncOnOpen &&
        !returningFromInstaller &&
        !launchedFreshInstall &&
        (now - lastAutoSyncStartedAtMs) >= 3_000L
    pendingSyncOnOpen = false

    val hasRepos = _uiState.value.widgetConfig.trackedRepos.isNotEmpty()
    val shouldStartSync = hasRepos && !isAutoRefreshInFlight
    if (shouldStartSync) {
      isAutoRefreshInFlight = true
      if (shouldForceSyncOnOpen) {
        lastAutoSyncStartedAtMs = now
        _uiState.update { it.copy(widgetSnapshot = it.widgetSnapshot.copy(isSyncing = true)) }
      }
    }

    viewModelScope.launch {
      try {
        if (!launchedFreshInstall) {
          WidgetSyncEngine.verifyPendingInstall(appContext)?.let { confirmation ->
            _uiState.update { it.copy(lastInstallConfirmation = confirmation) }
          }
        }
        val reconciled = WidgetSyncEngine.reconcileWithDevicePackages(appContext)
        if (!launchedFreshInstall && !isInstallerSessionOpen) {
          launchNextQueuedInstall(reconciled)
        }
        if (shouldStartSync) {
          val synced =
            if (shouldForceSyncOnOpen) {
              WidgetSyncEngine.syncAllRepos(appContext, allowAutoDownload = true)
            } else {
              WidgetSyncEngine.syncIfStale(appContext, minIntervalMs = 30_000L)
            }
          _uiState.update { it.copy(widgetSnapshot = synced) }
          if (shouldForceSyncOnOpen) {
            synced.lastError?.let { emitMessage(it) }
          }
        }
        if (
          !launchedFreshInstall &&
          !returningFromInstaller &&
          !isInstallerSessionOpen &&
          _uiState.value.pendingSignatureMismatch == null
        ) {
          if (!loadedExportCfg.hasDownloadsAccess) {
            triggerDownloadsAutoPipelineIfReady(force = false)
          }
          if (loadedExportCfg.isPipelineReady) {
            scanExportFolderInternal(fromAutoTrigger = true, forceRescan = false)
          }
        }
        refreshLocalStorage()
      } finally {
        if (shouldStartSync) {
          isAutoRefreshInFlight = false
        }
      }
    }
  }

  fun emitMessage(message: String) {
    _snackbarEvents.tryEmit(message)
  }

  fun openInstallPermissionSettings() {
    val opened = ApkPackageInstaller.openUnknownSourcesSettings(appContext)
    if (!opened) {
      emitMessage("Open Android Settings → Apps → Archive Watcher → Install unknown apps")
    }
  }

  private fun resolveDisplayLabel(apkFile: File, explicitLabel: String = ""): String {
    if (explicitLabel.isNotBlank()) return explicitLabel
    val matchedRepo =
      _uiState.value.widgetSnapshot.repos.firstOrNull {
        it.stagedApkPath.isNotBlank() && File(it.stagedApkPath).absolutePath == apkFile.absolutePath
      }?.repoSlug.orEmpty()
    return matchedRepo.ifBlank { apkFile.nameWithoutExtension.ifBlank { apkFile.name } }
  }

  private fun showOrQueueInstallConfirmation(apkFile: File, displayLabel: String = "") {
    if (!apkFile.exists()) return
    val current = _uiState.value.pendingInstallConfirmation
    if (current != null || inspectingConfirmApkPath.isNotBlank()) {
      if (
        current?.info?.apkFile?.absolutePath == apkFile.absolutePath ||
        inspectingConfirmApkPath == apkFile.absolutePath
      ) {
        return
      }
      if (pendingInstallQueue.none { it.first.absolutePath == apkFile.absolutePath }) {
        pendingInstallQueue.addLast(apkFile to resolveDisplayLabel(apkFile, displayLabel))
        _uiState.update { state ->
          state.copy(
            pendingInstallConfirmation =
              state.pendingInstallConfirmation?.copy(queuedRemainingCount = pendingInstallQueue.size),
          )
        }
      }
      return
    }

    val resolvedLabel = resolveDisplayLabel(apkFile, displayLabel)
    inspectingConfirmApkPath = apkFile.absolutePath
    viewModelScope.launch {
      try {
        val info =
          withContext(Dispatchers.IO) {
            ApkPackageInstaller.inspectInstallConfirmation(appContext, apkFile, resolvedLabel)
          }
        _uiState.update {
          it.copy(
            pendingInstallConfirmation =
              PendingInstallConfirmation(
                info = info,
                queuedRemainingCount = pendingInstallQueue.size,
              ),
          )
        }
      } finally {
        if (inspectingConfirmApkPath == apkFile.absolutePath) {
          inspectingConfirmApkPath = ""
        }
      }
    }
  }

  fun requestInstallConfirmationByPath(apkPath: String, displayLabel: String = "") {
    val file = File(apkPath)
    if (!file.exists()) {
      emitMessage("APK file no longer exists — sync to build or download again")
      return
    }
    showOrQueueInstallConfirmation(file, displayLabel)
  }

  fun confirmPendingInstall() {
    val pending = _uiState.value.pendingInstallConfirmation ?: return
    _uiState.update { it.copy(pendingInstallConfirmation = null) }
    WidgetNotificationHelper.cancelInstallConfirmNotification(appContext, pending.info.apkFile)
    if (pending.info.packageName.isNotBlank()) {
      suppressedAutoMismatchKeys.remove(mismatchKey(pending.info.packageName, pending.info.apkFile))
    }
    installApkFile(
      apkFile = pending.info.apkFile,
      fromAutoTrigger = false,
      displayLabel = pending.info.displayLabel,
      bypassConfirmation = true,
    )
  }

  fun dismissPendingInstallConfirmation() {
    val pending = _uiState.value.pendingInstallConfirmation ?: return
    _uiState.update { it.copy(pendingInstallConfirmation = null) }
    WidgetNotificationHelper.cancelInstallConfirmNotification(appContext, pending.info.apkFile)
    launchNextQueuedInstall(_uiState.value.widgetSnapshot)
  }

  private fun enqueueOrLaunchInstall(
    apkFile: File,
    fromAutoTrigger: Boolean = false,
    displayLabel: String = "",
  ) {
    if (!apkFile.exists()) return
    val pkgInfo = ApkPackageInstaller.inspectApkPackage(appContext, apkFile)
    if (pkgInfo != null) {
      val apkSha = ApkPackageInstaller.computeFileSha256(apkFile).orEmpty()
      val alreadyInstalled =
        ApkPackageInstaller.isStagedApkCurrentlyInstalled(
          context = appContext,
          packageName = pkgInfo.packageName,
          requiredVersionCode = pkgInfo.versionCode,
          requiredVersionName = pkgInfo.versionName,
          stagedApkSha256 = apkSha,
          stagedApkFile = apkFile,
        )
      if (alreadyInstalled) {
        viewModelScope.launch { WidgetSyncEngine.reconcileWithDevicePackages(appContext) }
        if (!fromAutoTrigger) {
          emitMessage("${resolveDisplayLabel(apkFile, displayLabel)} (${pkgInfo.packageName} v${pkgInfo.versionName.ifBlank { pkgInfo.versionCode.toString() }}) is already installed")
        }
        return
      }
      val mKey = mismatchKey(pkgInfo.packageName, apkFile)
      if (fromAutoTrigger) {
        if (_uiState.value.pendingSignatureMismatch != null || mKey in suppressedAutoMismatchKeys) {
          return
        }
      } else {
        suppressedAutoMismatchKeys.remove(mKey)
      }
    }

    val resolvedLabel = resolveDisplayLabel(apkFile, displayLabel)
    val confirmBeforeInstall = _uiState.value.widgetConfig.confirmBeforeInstall

    if (
      !isAppInForeground &&
      fromAutoTrigger &&
      confirmBeforeInstall &&
      _uiState.value.widgetConfig.notificationsEnabled &&
      WidgetNotificationHelper.hasPermission(appContext)
    ) {
      viewModelScope.launch {
        val info =
          withContext(Dispatchers.IO) {
            ApkPackageInstaller.inspectInstallConfirmation(appContext, apkFile, resolvedLabel)
          }
        val compat =
          withContext(Dispatchers.IO) {
            ApkPackageInstaller.checkInstallCompatibility(appContext, apkFile)
          }
        WidgetNotificationHelper.showInstallConfirmationNotification(
          context = appContext,
          apkFile = apkFile,
          displayLabel = info.displayLabel,
          isUpdate = info.isUpdate,
          packageName = info.packageName,
          versionName = info.newVersionName,
          fileSizeBytes = info.fileSizeBytes,
          hasSignatureMismatch = compat is com.example.engine.InstallCompatibility.SignatureMismatch,
          hasVersionDowngrade = compat is com.example.engine.InstallCompatibility.VersionDowngrade,
        )
      }
      return
    }

    if (isInstallerSessionOpen || _uiState.value.pendingInstallConfirmation != null) {
      if (
        apkFile.absolutePath == activeInstallApkPath ||
        apkFile.absolutePath == _uiState.value.pendingInstallConfirmation?.info?.apkFile?.absolutePath
      ) {
        return
      }
      if (pendingInstallQueue.none { it.first.absolutePath == apkFile.absolutePath }) {
        pendingInstallQueue.addLast(apkFile to resolvedLabel)
        _uiState.update { state ->
          state.copy(
            pendingInstallConfirmation =
              state.pendingInstallConfirmation?.copy(queuedRemainingCount = pendingInstallQueue.size),
          )
        }
      }
      return
    }

    if (confirmBeforeInstall) {
      showOrQueueInstallConfirmation(apkFile, resolvedLabel)
    } else {
      installApkFile(apkFile, fromAutoTrigger = fromAutoTrigger, displayLabel = resolvedLabel)
    }
  }

  private fun launchNextQueuedInstall(snapshot: WidgetSnapshot) {
    if (
      isInstallerSessionOpen ||
      _uiState.value.pendingSignatureMismatch != null ||
      _uiState.value.pendingInstallConfirmation != null
    ) {
      return
    }
    val installedStagedPaths =
      snapshot.repos
        .filter { it.isEffectivelyInstalled && it.stagedApkPath.isNotBlank() }
        .map { File(it.stagedApkPath).absolutePath }
        .toSet()

    while (pendingInstallQueue.isNotEmpty()) {
      val (next, nextLabel) = pendingInstallQueue.removeFirst()
      if (!next.exists() || next.absolutePath in installedStagedPaths) continue
      val pkgInfo = ApkPackageInstaller.inspectApkPackage(appContext, next)
      if (pkgInfo != null && mismatchKey(pkgInfo.packageName, next) in suppressedAutoMismatchKeys) {
        continue
      }
      if (_uiState.value.widgetConfig.confirmBeforeInstall) {
        showOrQueueInstallConfirmation(next, nextLabel)
      } else {
        installApkFile(next, fromAutoTrigger = true, displayLabel = nextLabel)
      }
      return
    }
  }

  fun installApkFile(
    apkFile: File,
    fromAutoTrigger: Boolean = false,
    forceViewIntent: Boolean = false,
    isReinstall: Boolean = false,
    displayLabel: String = "",
    bypassConfirmation: Boolean = false,
  ) {
    if (isInstallerSessionOpen && activeInstallApkPath == apkFile.absolutePath && !forceViewIntent) {
      return
    }
    val matchedRepo = resolveDisplayLabel(apkFile, displayLabel)
    if (
      !bypassConfirmation &&
      !forceViewIntent &&
      !isReinstall &&
      _uiState.value.widgetConfig.confirmBeforeInstall &&
      _uiState.value.pendingSignatureMismatch == null
    ) {
      showOrQueueInstallConfirmation(apkFile, matchedRepo)
      return
    }

    WidgetNotificationHelper.cancelInstallConfirmNotification(appContext, apkFile)
    val useViewFallback = forceViewIntent || (!fromAutoTrigger && isInstallerSessionOpen)
    isInstallerSessionOpen = true
    activeInstallApkPath = apkFile.absolutePath
    viewModelScope.launch {
      val result =
        withContext(Dispatchers.IO) {
          WidgetSyncEngine.recordPendingInstall(appContext, apkFile, isReinstall = isReinstall)
          ApkPackageInstaller.launchPackageInstaller(
            context = appContext,
            apkFile = apkFile,
            repoLabel = matchedRepo,
            forceViewIntent = useViewFallback,
          )
        }
      when (result) {
        InstallLaunchResult.Launched -> {
          emitMessage(
            if (fromAutoTrigger) "Installing ${matchedRepo.ifBlank { apkFile.name }}…"
            else "Preparing install for ${matchedRepo.ifBlank { apkFile.name }}…",
          )
        }

        InstallLaunchResult.PermissionRequired -> {
          WidgetSyncEngine.clearPendingInstall(appContext)
          isInstallerSessionOpen = false
          activeInstallApkPath = ""
          pendingInstallAfterPermission = apkFile
          emitMessage("Allow 'Install unknown apps' to install ${apkFile.name}")
          ApkPackageInstaller.openUnknownSourcesSettings(appContext)
        }

        is InstallLaunchResult.SignatureMismatch -> {
          WidgetSyncEngine.clearPendingInstall(appContext)
          isInstallerSessionOpen = false
          activeInstallApkPath = ""
          val key = mismatchKey(result.packageName, result.apkFile)
          val alreadySuppressed = fromAutoTrigger && key in suppressedAutoMismatchKeys
          if (!alreadySuppressed) {
            val prevFailed = key in attemptedReinstallKeys
            suppressedAutoMismatchKeys.add(key)
            val switchTarget = resolveVariantSwitchTarget(result.repoLabel, result.apkFile)
            val prevApkCert =
              ApkPackageInstaller.recordAndDetectChangingApkCert(
                appContext,
                result.packageName,
                result.apkCertPrefix,
              )
            _uiState.update {
              it.copy(
                pendingSignatureMismatch =
                  SignatureMismatchPrompt(
                    repoSlug = result.repoLabel,
                    packageName = result.packageName,
                    apkFile = result.apkFile,
                    installedCertPrefix = result.installedCertPrefix,
                    apkCertPrefix = result.apkCertPrefix,
                    message = result.message,
                    variantSwitchTarget = switchTarget,
                    previousAttemptFailed = prevFailed,
                    previousSeenApkCertPrefix = prevApkCert,
                  ),
              )
            }
          }
        }

        is InstallLaunchResult.Error -> {
          WidgetSyncEngine.clearPendingInstall(appContext)
          isInstallerSessionOpen = false
          activeInstallApkPath = ""
          emitMessage(result.message)
        }
      }
    }
  }

  fun dismissSignatureMismatch() {
    val prompt = _uiState.value.pendingSignatureMismatch
    if (prompt != null) {
      suppressedAutoMismatchKeys.add(mismatchKey(prompt.packageName, prompt.apkFile))
    }
    _uiState.update { it.copy(pendingSignatureMismatch = null) }
  }

  fun switchVariantFromMismatch() {
    val prompt = _uiState.value.pendingSignatureMismatch ?: return
    val target = prompt.variantSwitchTarget ?: return
    suppressedAutoMismatchKeys.add(mismatchKey(prompt.packageName, prompt.apkFile))
    _uiState.update { it.copy(pendingSignatureMismatch = null) }
    setRepoVariantPreference(prompt.repoSlug, target)
  }

  fun openMismatchAppInfo() {
    val prompt = _uiState.value.pendingSignatureMismatch ?: return
    suppressedAutoMismatchKeys.add(mismatchKey(prompt.packageName, prompt.apkFile))
    _uiState.update { it.copy(pendingSignatureMismatch = null) }
    runCatching {
      appContext.startActivity(ApkPackageInstaller.buildAppDetailsIntent(prompt.packageName, addNewTaskFlag = true))
    }.onFailure { emitMessage("Open Android Settings → Apps to uninstall ${prompt.packageName}") }
  }

  fun confirmUninstallAndReinstall() {
    val prompt = _uiState.value.pendingSignatureMismatch ?: return
    val key = mismatchKey(prompt.packageName, prompt.apkFile)
    suppressedAutoMismatchKeys.add(key)
    attemptedReinstallKeys.add(key)
    _uiState.update { it.copy(pendingSignatureMismatch = null) }
    val isSelf = prompt.packageName == appContext.packageName
    isInstallerSessionOpen = true
    activeInstallApkPath = prompt.apkFile.absolutePath
    if (!isSelf) {
      pendingReinstallAfterUninstall = prompt
      savePendingReinstall(prompt)
    } else {
      pendingReinstallAfterUninstall = null
      savePendingReinstall(null)
    }
    ApkPackageInstaller.launchUninstall(appContext, prompt.packageName)
      .onSuccess { openedDeleteDialog ->
        if (!openedDeleteDialog) {
          emitMessage("Tap Uninstall in App Info, then return here to install ${prompt.repoSlug}")
        }
      }
      .onFailure { err ->
        isInstallerSessionOpen = false
        activeInstallApkPath = ""
        pendingReinstallAfterUninstall = null
        savePendingReinstall(null)
        emitMessage(err.message ?: "Could not open Android uninstall prompt")
      }
  }

  fun installApkByPath(
    apkPath: String,
    displayLabel: String = "",
    bypassConfirmation: Boolean = false,
  ) {
    val file = File(apkPath)
    if (!file.exists()) {
      emitMessage("APK file no longer exists — sync to download again")
      return
    }
    installApkFile(
      apkFile = file,
      displayLabel = displayLabel,
      bypassConfirmation = bypassConfirmation,
    )
  }

  fun toggleMonitor() {
    val isActive = _uiState.value.isMonitorRunning || _uiState.value.widgetConfig.autoWatchEnabled
    if (isActive) {
      WidgetSyncEngine.saveAutoWatchEnabled(appContext, false)
      WidgetPeriodicSyncJobService.ensureScheduled(appContext)
      if (_uiState.value.isMonitorRunning) {
        WidgetSyncService.start(appContext, WidgetSyncService.ACTION_STOP_MONITOR)
      }
      _uiState.update { it.copy(widgetConfig = WidgetSyncEngine.loadConfig(appContext)) }
      emitMessage("Auto-watch turned off")
    } else {
      if (_uiState.value.widgetConfig.trackedRepos.isEmpty()) {
        emitMessage("Add a repo in Settings or import repos.conf first")
        return
      }
      WidgetSyncEngine.saveAutoWatchEnabled(appContext, true)
      WidgetPeriodicSyncJobService.ensureScheduled(appContext)
      WidgetSyncService.start(appContext, WidgetSyncService.ACTION_START_MONITOR)
      _uiState.update { it.copy(widgetConfig = WidgetSyncEngine.loadConfig(appContext)) }
      emitMessage("Auto-watch started (every ${_uiState.value.widgetConfig.pollIntervalSeconds}s)")
    }
  }

  fun setAutoDownload(enabled: Boolean) {
    WidgetSyncEngine.saveAutoDownloadEnabled(appContext, enabled)
    _uiState.update { it.copy(widgetConfig = WidgetSyncEngine.loadConfig(appContext)) }
  }

  fun setAutoInstall(enabled: Boolean) {
    WidgetSyncEngine.saveAutoInstallEnabled(appContext, enabled)
    _uiState.update { it.copy(widgetConfig = WidgetSyncEngine.loadConfig(appContext)) }
    if (enabled && !ApkPackageInstaller.canInstallPackages(appContext)) {
      emitMessage("Tip: allow 'Install unknown apps' so downloads launch the installer automatically")
    }
  }

  fun setConfirmBeforeInstall(enabled: Boolean) {
    WidgetSyncEngine.saveConfirmBeforeInstall(appContext, enabled)
    _uiState.update { it.copy(widgetConfig = WidgetSyncEngine.loadConfig(appContext)) }
    emitMessage(
      if (enabled) "Install confirmation alerts & popups enabled"
      else "Pre-install confirmation turned off",
    )
  }

  fun setPollInterval(seconds: Int) {
    WidgetSyncEngine.savePollIntervalSeconds(appContext, seconds)
    _uiState.update { it.copy(widgetConfig = WidgetSyncEngine.loadConfig(appContext)) }
  }

  fun addTrackedRepo(rawInput: String) {
    val slug = WidgetSyncEngine.extractRepoSlug(rawInput)
    if (slug == null) {
      emitMessage("Enter a valid owner/repo or GitHub URL")
      return
    }
    val current = _uiState.value.widgetConfig.trackedRepos
    if (current.any { it.equals(slug, ignoreCase = true) }) {
      emitMessage("$slug is already in repos.conf")
      return
    }
    val updated = current + slug
    WidgetSyncEngine.saveTrackedRepos(appContext, updated)
    val snap = _uiState.value.widgetSnapshot
    val newSnap =
      snap.copy(
        repos = WidgetSyncEngine.sortReposForProductivity(snap.repos + RepoWidgetItem(repoSlug = slug)),
      )
    viewModelScope.launch {
      WidgetSyncEngine.saveAndBroadcast(appContext, newSnap)
      _uiState.update { it.copy(widgetConfig = WidgetSyncEngine.loadConfig(appContext)) }
      WidgetPeriodicSyncJobService.ensureScheduled(appContext)
      refreshBuilds()
    }
    emitMessage("Added $slug")
  }

  fun removeTrackedRepo(repoSlug: String) {
    val updated = _uiState.value.widgetConfig.trackedRepos.filterNot { it.equals(repoSlug, ignoreCase = true) }
    WidgetSyncEngine.saveTrackedRepos(appContext, updated)
    val snap = _uiState.value.widgetSnapshot
    val newSnap =
      snap.copy(
        repos = snap.repos.filterNot { it.repoSlug.equals(repoSlug, ignoreCase = true) },
      )
    viewModelScope.launch {
      WidgetSyncEngine.saveAndBroadcast(appContext, newSnap)
      _uiState.update { it.copy(widgetConfig = WidgetSyncEngine.loadConfig(appContext)) }
      WidgetPeriodicSyncJobService.ensureScheduled(appContext)
    }
    emitMessage("Removed $repoSlug")
  }

  fun saveAndVerifyToken(rawToken: String) {
    WidgetSyncEngine.saveToken(appContext, rawToken)
    _uiState.update { it.copy(widgetConfig = WidgetSyncEngine.loadConfig(appContext)) }
    if (rawToken.isBlank()) {
      _uiState.update {
        it.copy(
          tokenStatusMessage = "Token cleared (public repos only)",
          tokenStatusValid = true,
        )
      }
      return
    }
    viewModelScope.launch {
      _uiState.update { it.copy(isVerifyingToken = true, tokenStatusMessage = null) }
      val (ok, msg) = WidgetSyncEngine.verifyToken(rawToken)
      _uiState.update { it.copy(isVerifyingToken = false, tokenStatusMessage = msg, tokenStatusValid = ok) }
      emitMessage(msg)
    }
  }

  fun setNotificationsEnabled(enabled: Boolean) {
    WidgetSyncEngine.saveNotificationsEnabled(appContext, enabled)
    _uiState.update { it.copy(widgetConfig = WidgetSyncEngine.loadConfig(appContext)) }
  }

  fun sendTestNotification() {
    if (!WidgetNotificationHelper.hasPermission(appContext)) {
      emitMessage("Allow notifications first")
      return
    }
    WidgetNotificationHelper.showTestNotification(appContext)
    emitMessage("Test alert sent")
  }

  fun setRepoVariantPreference(repoSlug: String, variant: String) {
    WidgetSyncEngine.saveRepoVariantPref(appContext, repoSlug, variant)
    _uiState.update { it.copy(widgetConfig = WidgetSyncEngine.loadConfig(appContext)) }
    val label =
      when (variant.lowercase()) {
        "debug" -> "Debug"
        "release" -> "Release"
        else -> "Auto"
      }
    emitMessage("$repoSlug build preference: $label")
    if (_uiState.value.widgetConfig.trackedRepos.isNotEmpty()) {
      refreshBuilds()
    }
  }

  fun selectExportFolder(uri: Uri) {
    val updated = ExportFolderWatcher.saveExportFolder(appContext, uri)
    _uiState.update {
      it.copy(
        exportFolderConfig = updated,
        lastExportScanStatus = "Watching ${updated.folderLabel}",
      )
    }
    viewModelScope.launch {
      AutoPipelineWidgetEngine.saveAndUpdateWidget(appContext, AutoPipelineStatus.READY)
    }
    emitMessage("Export subfolder set: ${updated.folderLabel}")
    if (!updated.hasDownloadsAccess) {
      triggerDownloadsAutoPipelineIfReady(force = true)
    }
    scanExportFolderNow(forceRescan = false)
  }

  fun clearExportFolder() {
    val updated = ExportFolderWatcher.clearExportFolder(appContext)
    _uiState.update {
      it.copy(
        exportFolderConfig = updated,
        lastExportScanStatus = null,
      )
    }
    viewModelScope.launch {
      val termuxReady =
        _uiState.value.termuxConfig.isTermuxInstalled && _uiState.value.termuxConfig.hasRunCommandPermission
      AutoPipelineWidgetEngine.saveAndUpdateWidget(
        appContext,
        if (termuxReady) AutoPipelineStatus.READY else AutoPipelineStatus.SETUP,
      )
    }
    emitMessage("Export subfolder cleared")
  }

  fun scanExportFolderNow(forceRescan: Boolean = true) {
    val cfg = _uiState.value.exportFolderConfig
    if (!cfg.isPipelineReady) {
      emitMessage("Allow /Download access or choose an export subfolder in Settings first")
      return
    }
    if (!cfg.hasDownloadsAccess) {
      triggerDownloadsAutoPipelineIfReady(force = true)
    }
    viewModelScope.launch {
      scanExportFolderInternal(fromAutoTrigger = false, forceRescan = forceRescan)
    }
  }

  fun openDownloadsAllFilesAccess() {
    runCatching {
      val intent =
        ExportFolderWatcher.buildAllFilesAccessIntent(appContext).apply {
          addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        }
      appContext.startActivity(intent)
    }.onFailure {
      emitMessage("Open Android Settings → Apps → Archive Watcher → Permissions → Files")
    }
  }

  fun triggerTermuxPermissionPromptFromIntent() {
    _requestTermuxPermissionEvents.tryEmit(Unit)
  }

  fun openSettingsFromWidgetIntent() {
    _openSettingsTabEvents.tryEmit(Unit)
  }

  fun showTermuxSetupPromptFromWidget(reason: String, command: String) {
    _uiState.update {
      it.copy(
        pendingTermuxPrompt =
          TermuxFallbackPrompt(
            title = "Enable Termux Auto-Pipeline",
            message = reason,
            command = command,
          ),
      )
    }
  }

  fun dismissTermuxPrompt() {
    _uiState.update { it.copy(pendingTermuxPrompt = null) }
  }

  fun onTermuxPermissionResult(granted: Boolean) {
    _uiState.update { it.copy(termuxConfig = TermuxApkBuilder.loadConfig(appContext)) }
    if (granted) {
      dismissTermuxPrompt()
      viewModelScope.launch {
        AutoPipelineWidgetEngine.saveAndUpdateWidget(appContext, AutoPipelineStatus.READY)
      }
      emitMessage("Termux automation enabled")
      triggerDownloadsAutoPipelineIfReady(force = true)
    } else {
      viewModelScope.launch {
        AutoPipelineWidgetEngine.saveAndUpdateWidget(appContext, AutoPipelineStatus.SETUP, "Permission needed")
      }
      emitMessage("Termux permission denied — copy the command below into Termux instead")
    }
  }

  fun openTermuxApp() {
    if (!TermuxApkBuilder.openTermuxApp(appContext)) {
      emitMessage("Termux (com.termux) is not installed on this device")
    }
  }

  fun showTermuxJobCommand(job: TermuxBuildJob) {
    val cmd =
      job.command.ifBlank {
        TermuxApkBuilder.buildTermuxBuildCommand(
          inputPath = job.sharedInputPath,
          outputDir = job.sharedOutputDir,
          variant = job.variant,
          returnPackageName = appContext.packageName,
          projectSlug = job.projectName,
        )
      }
    _uiState.update {
      it.copy(
        pendingTermuxPrompt =
          TermuxFallbackPrompt(
            title = "Termux Build Command · ${job.projectName}",
            message = "Archive Watcher ran this command in Termux. Tap Copy Setup if Termux tools aren't installed yet, or Copy Cmd to run manually in Termux.",
            command = cmd,
            needsPermissionRequest =
              !TermuxApkBuilder.hasRunCommandPermission(appContext) &&
                TermuxApkBuilder.isRunCommandPermissionRuntimeDeclared(appContext),
          ),
      )
    }
  }

  fun onTermuxBuildErrorFromTermux(errorMessage: String) {
    viewModelScope.launch {
      AutoPipelineWidgetEngine.saveAndUpdateWidget(appContext, AutoPipelineStatus.READY)
    }
    val latestCmd =
      TermuxApkBuilder.loadRecentJobs(appContext).firstOrNull()?.command?.takeIf { it.isNotBlank() }
        ?: TermuxApkBuilder.buildSetupCommand()
    _uiState.update {
      it.copy(
        lastExportScanStatus = errorMessage,
        pendingTermuxPrompt =
          TermuxFallbackPrompt(
            title = "Termux Build Error",
            message = "$errorMessage\n\nMake sure one-time Termux setup (openjdk-17, unzip, aapt2, and an Android SDK) is completed.",
            command = latestCmd,
          ),
      )
    }
  }

  fun onTriggeredExportScanFromTermux() {
    refreshLocalStorage()
    if (_uiState.value.exportFolderConfig.isPipelineReady) {
      viewModelScope.launch {
        scanExportFolderInternal(fromAutoTrigger = false, forceRescan = false)
      }
    } else {
      viewModelScope.launch {
        AutoPipelineWidgetEngine.saveAndUpdateWidget(appContext, AutoPipelineStatus.SETUP, "Allow Download")
      }
      emitMessage("APK ready in Download/ai-studio — allow /Download access or pick that subfolder in Settings to auto-install")
    }
  }

  private fun triggerDownloadsAutoPipelineIfReady(force: Boolean) {
    if (isInstallerSessionOpen || _uiState.value.pendingSignatureMismatch != null) return
    val termuxCfg = TermuxApkBuilder.loadConfig(appContext)
    _uiState.update { it.copy(termuxConfig = termuxCfg) }
    if (!termuxCfg.isTermuxInstalled || !termuxCfg.hasRunCommandPermission) return

    val now = System.currentTimeMillis()
    if (!force && (now - lastDownloadsPipelineStartedAtMs) < 20_000L) return
    lastDownloadsPipelineStartedAtMs = now

    val exportUri = _uiState.value.exportFolderConfig.treeUri
    val result =
      TermuxApkBuilder.launchDownloadsAutoPipeline(
        context = appContext,
        exportTreeUri = exportUri,
        background = true,
        continuousWatch = false,
      )
    if (result is TermuxLaunchResult.Started) {
      viewModelScope.launch {
        AutoPipelineWidgetEngine.saveAndUpdateWidget(appContext, AutoPipelineStatus.RUNNING)
      }
    } else if (result is TermuxLaunchResult.LaunchFailed) {
      viewModelScope.launch {
        AutoPipelineWidgetEngine.saveAndUpdateWidget(appContext, AutoPipelineStatus.SETUP, "Termux setup needed")
      }
      if (!hasShownAutoTermuxPrompt || force) {
        hasShownAutoTermuxPrompt = true
        _uiState.update {
          it.copy(
            pendingTermuxPrompt =
              TermuxFallbackPrompt(
                title = "Enable Termux Auto-Pipeline",
                message = result.reason,
                command = result.fallbackCommand,
              ),
          )
        }
      }
    }
  }

  fun installPickedApkUri(uri: Uri) {
    viewModelScope.launch {
      val stagedApk = ExportFolderWatcher.copyApkUriToStagedFile(appContext, uri)
      if (stagedApk == null) {
        emitMessage("Could not read selected APK file")
        return@launch
      }
      refreshLocalStorage()
      enqueueOrLaunchInstall(stagedApk, fromAutoTrigger = false)
    }
  }

  fun extractAndBuildPickedZip(uri: Uri) {
    if (_uiState.value.isExtractingPickedZip) return
    viewModelScope.launch {
      _uiState.update { it.copy(isExtractingPickedZip = true) }
      val tempZip = File(appContext.cacheDir, "picked_import_${System.currentTimeMillis()}.zip")
      try {
        val displayName = resolveDocumentDisplayName(uri).ifBlank { "archive_${System.currentTimeMillis()}.zip" }
        val cachedOk =
          withContext(Dispatchers.IO) {
            runCatching {
              appContext.contentResolver.openInputStream(uri)?.use { input ->
                tempZip.outputStream().use { output -> input.copyTo(output, bufferSize = 32 * 1024) > 0L }
              } ?: false
            }.getOrDefault(false) && tempZip.exists() && tempZip.length() > 0L
          }
        if (!cachedOk) {
          emitMessage("Could not read $displayName — make sure it finished downloading and try again")
          return@launch
        }

        val tempUri = Uri.fromFile(tempZip)
        val containsApk =
          withContext(Dispatchers.IO) {
            tempZip.inputStream().use { stream -> ExportFolderWatcher.zipStreamContainsApk(stream) }
          }

        if (containsApk) {
          val stem = TermuxApkBuilder.sanitizeProjectSlug(displayName)
          val extracted =
            engine.extractArchive(
              sourceUri = tempUri,
              zipFileName = displayName,
              maxExtractSizeMb = 512,
              safOutputTreeUri = null,
              namePrefix = "picked_$stem",
              keepZipInTempFolder = true,
            )
          val bestApk = ApkPackageInstaller.pickBestApkFromFiles(extracted.extractedApkPaths.map(::File))
          refreshLocalStorage()
          if (bestApk != null) {
            enqueueOrLaunchInstall(bestApk, fromAutoTrigger = false)
          } else {
            emitMessage("No installable APK found inside $displayName")
          }
          return@launch
        }

        val containsGradle =
          withContext(Dispatchers.IO) {
            tempZip.inputStream().use { stream -> ZipExtractionEngine.zipStreamContainsGradleProject(stream) }
          }
        if (!containsGradle) {
          emitMessage("$displayName contains neither an APK nor an Android Gradle project")
          return@launch
        }

        val stem = TermuxApkBuilder.sanitizeProjectSlug(displayName)
        val extractedSrc =
          engine.extractSourceProject(
            sourceUri = tempUri,
            zipFileName = displayName,
            projectStem = stem,
            maxExtractSizeMb = 512,
            keepZipInTempFolder = false,
          )
        val sharedZipPath =
          ExportFolderWatcher.copyZipToSharedSourcesForTermux(
            context = appContext,
            sourceUri = uri,
            zipName = displayName,
            cachedLocalZip = tempZip,
          ).orEmpty()
        val exportUri = _uiState.value.exportFolderConfig.treeUri
        val outputDir = TermuxApkBuilder.resolveOutputBuiltApkDir(exportUri)
        if (sharedZipPath.isBlank()) {
          val cmd =
            TermuxApkBuilder.buildTermuxBuildCommand(
              inputPath = "/storage/emulated/0/Download/$displayName",
              outputDir = outputDir,
              variant = _uiState.value.termuxConfig.buildVariant,
              returnPackageName = appContext.packageName,
              projectSlug = extractedSrc.projectName,
            )
          _uiState.update {
            it.copy(
              pendingTermuxPrompt =
                TermuxFallbackPrompt(
                  title = "Extracted ${extractedSrc.projectName}",
                  message = "Extracted ${extractedSrc.extractedFileCount} source files. Allow /Download access in Settings or copy this build command into Termux:",
                  command = cmd,
                ),
            )
          }
          return@launch
        }

        val installedVc =
          extractedSrc.applicationId.takeIf { it.isNotBlank() }?.let {
            ApkPackageInstaller.getInstalledAppInfo(appContext, it)?.versionCode ?: 0L
          } ?: 0L
        triggerTermuxBuildInternal(
          projectName = extractedSrc.projectName,
          zipName = displayName,
          extractedSourceDir = extractedSrc.extractedProjectDir,
          sharedInputPath = sharedZipPath,
          sharedOutputDir = outputDir,
          fromAutoTrigger = false,
          minVersionCode = if (installedVc > 0L) installedVc + 1L else 0L,
        )
      } catch (err: Throwable) {
        emitMessage("Failed to extract .zip: ${err.message ?: "unknown error"}")
      } finally {
        runCatching { tempZip.delete() }
        _uiState.update { it.copy(isExtractingPickedZip = false) }
      }
    }
  }

  private fun resolveDocumentDisplayName(uri: Uri): String {
    if (uri.scheme == "file") return File(uri.path.orEmpty()).name
    return runCatching {
      appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
          val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
          if (idx >= 0) return@use cursor.getString(idx).orEmpty()
        }
        ""
      }.orEmpty()
    }.getOrDefault("")
  }

  private fun triggerTermuxBuildInternal(
    projectName: String,
    zipName: String,
    extractedSourceDir: String,
    sharedInputPath: String,
    sharedOutputDir: String,
    fromAutoTrigger: Boolean,
    minVersionCode: Long = 0L,
  ) {
    val variant = TermuxApkBuilder.loadConfig(appContext).buildVariant
    val result =
      TermuxApkBuilder.launchBuild(
        context = appContext,
        projectName = projectName,
        zipName = zipName,
        extractedSourceDir = extractedSourceDir,
        sharedInputPath = sharedInputPath,
        sharedOutputDir = sharedOutputDir,
        variant = variant,
        background = true,
        minVersionCode = minVersionCode,
      )
    _uiState.update {
      it.copy(
        termuxConfig = TermuxApkBuilder.loadConfig(appContext),
        termuxRecentJobs = TermuxApkBuilder.loadRecentJobs(appContext),
      )
    }
    when (result) {
      is TermuxLaunchResult.Started -> {
        emitMessage("Building $zipName in Termux (background) — will notify when ready to install")
      }
      is TermuxLaunchResult.TermuxNotInstalled -> {
        val msg = "Extracted $zipName, but Termux is not installed. Install Termux or build on GitHub/PC."
        if (!fromAutoTrigger) {
          _uiState.update {
            it.copy(
              pendingTermuxPrompt =
                TermuxFallbackPrompt(
                  title = "Termux Not Installed",
                  message = msg,
                  command = result.command,
                ),
            )
          }
        } else {
          emitMessage(msg)
        }
      }
      is TermuxLaunchResult.PermissionRequired -> {
        _uiState.update {
          it.copy(
            pendingTermuxPrompt =
              TermuxFallbackPrompt(
                title = "Allow Termux Command Permission",
                message = "Extracted $zipName! Allow Archive Watcher to run build commands in Termux, or copy and paste the command below.",
                command = result.command,
                needsPermissionRequest = TermuxApkBuilder.isRunCommandPermissionRuntimeDeclared(appContext),
              ),
          )
        }
      }
      is TermuxLaunchResult.LaunchFailed -> {
        _uiState.update {
          it.copy(
            pendingTermuxPrompt =
              TermuxFallbackPrompt(
                title = "Termux Build Command Ready",
                message = "Extracted $zipName. ${result.reason}",
                command = result.fallbackCommand,
              ),
          )
        }
      }
    }
  }

  private suspend fun scanExportFolderInternal(
    fromAutoTrigger: Boolean,
    forceRescan: Boolean,
  ) {
    if (_uiState.value.isScanningExportFolder) return
    _uiState.update { it.copy(isScanningExportFolder = true) }
    try {
      val result = ExportFolderWatcher.scanExportFolder(appContext, ignoreProcessed = forceRescan)
      val err = result.errorMessage
      if (!err.isNullOrBlank()) {
        _uiState.update { it.copy(lastExportScanStatus = err) }
        if (!fromAutoTrigger) emitMessage(err)
        return
      }

      if (result.sourceProjectsToBuild.isNotEmpty()) {
        val movedNote =
          if (result.movedZipCount > 0 && result.moveDestLabel.isNotBlank()) {
            " · moved to ${result.moveDestLabel}"
          } else {
            ""
          }
        val srcNames = result.sourceProjectsToBuild.joinToString(", ") { it.projectName }
        _uiState.update {
          it.copy(lastExportScanStatus = "Building in Termux (background)$movedNote: $srcNames — will prompt when APK is ready")
        }
        val missingPathNames = mutableListOf<String>()
        result.sourceProjectsToBuild.forEach { project ->
          if (project.sharedZipPath.isNotBlank()) {
            triggerTermuxBuildInternal(
              projectName = project.projectName,
              zipName = project.zipName,
              extractedSourceDir = project.extractedProjectDir,
              sharedInputPath = project.sharedZipPath,
              sharedOutputDir = project.sharedOutputDir,
              fromAutoTrigger = fromAutoTrigger,
              minVersionCode = if (project.installedVersionCode > 0L) project.installedVersionCode + 1L else 0L,
            )
          } else {
            missingPathNames.add(project.zipName)
          }
        }
        if (missingPathNames.isNotEmpty()) {
          emitMessage("Extracted ${missingPathNames.joinToString(", ")} (use a Downloads/Internal Storage folder for Termux builds)")
        }
      }

      if (result.readyToInstall.isNotEmpty()) {
        val names = result.readyToInstall.joinToString(", ") { it.zipName }
        val movedNote =
          if (result.movedZipCount > 0 && result.moveDestLabel.isNotBlank()) {
            " · moved ${result.movedZipCount} to ${result.moveDestLabel}"
          } else {
            ""
          }
        val statusMsg =
          "Found ${result.readyToInstall.size} APK archive(s)$movedNote: $names"
        _uiState.update { it.copy(lastExportScanStatus = statusMsg) }
        refreshLocalStorage()
        if (!fromAutoTrigger || _uiState.value.exportFolderConfig.autoInstallEnabled) {
          result.readyToInstall.forEach { candidate ->
            enqueueOrLaunchInstall(
              apkFile = candidate.apkFile,
              fromAutoTrigger = fromAutoTrigger,
              displayLabel = candidate.zipName,
            )
          }
        } else {
          emitMessage(statusMsg)
        }
      } else if (result.sourceProjectsToBuild.isEmpty()) {
        val movedNote =
          if (result.movedZipCount > 0 && result.moveDestLabel.isNotBlank()) {
            " · moved ${result.movedZipCount} to ${result.moveDestLabel}"
          } else {
            ""
          }
        val statusMsg =
          when {
            result.alreadyInstalledCount > 0 ->
              "Scanned ${result.scannedZipCount} .zip(s)$movedNote · ${result.alreadyInstalledCount} already installed"
            result.scannedZipCount == 0 ->
              "No .zip files in export folder yet"
            else ->
              "Checked ${result.scannedZipCount} .zip(s)$movedNote · no new APK builds"
          }
        _uiState.update { it.copy(lastExportScanStatus = statusMsg) }
        if (!fromAutoTrigger) {
          emitMessage(statusMsg)
        }
      }
      val nextWidgetStatus =
        when {
          result.sourceProjectsToBuild.isNotEmpty() -> AutoPipelineStatus.RUNNING
          result.readyToInstall.isNotEmpty() -> AutoPipelineStatus.DONE
          else -> AutoPipelineStatus.READY
        }
      AutoPipelineWidgetEngine.saveAndUpdateWidget(appContext, nextWidgetStatus)
    } finally {
      _uiState.update { it.copy(isScanningExportFolder = false) }
    }
  }

  fun refreshBuilds() {
    val hasRepos = _uiState.value.widgetConfig.trackedRepos.isNotEmpty()
    val hasExportFolder = _uiState.value.exportFolderConfig.isPipelineReady
    val hasTermuxReady =
      _uiState.value.termuxConfig.isTermuxInstalled && _uiState.value.termuxConfig.hasRunCommandPermission
    if (!hasRepos && !hasExportFolder && !hasTermuxReady) {
      emitMessage("Allow /Download access, import repos.conf, or add a repo in Settings")
      return
    }
    if (!_uiState.value.exportFolderConfig.hasDownloadsAccess) {
      triggerDownloadsAutoPipelineIfReady(force = true)
    }
    viewModelScope.launch {
      if (hasRepos) {
        _uiState.update { it.copy(widgetSnapshot = it.widgetSnapshot.copy(isSyncing = true)) }
        val snap = WidgetSyncEngine.syncAllRepos(appContext, allowAutoDownload = true)
        _uiState.update { it.copy(widgetSnapshot = snap) }
        refreshLocalStorage()
        snap.lastError?.let { emitMessage(it) }
          ?: emitMessage("Synced · ${snap.summaryText}")
      }
      if (hasExportFolder && !isInstallerSessionOpen) {
        scanExportFolderInternal(fromAutoTrigger = !hasRepos, forceRescan = false)
      }
    }
  }

  fun downloadRepo(repoSlug: String) {
    viewModelScope.launch {
      emitMessage("Checking & downloading $repoSlug…")
      val staged =
        WidgetSyncEngine.downloadAndExtractRepo(
          context = appContext,
          repoSlug = repoSlug,
          triggerAutoInstall = true,
          forceInstall = true,
        )
      refreshLocalStorage()
      if (staged != null && staged.stage == WidgetRepoStage.INSTALLED) {
        emitMessage("Latest $repoSlug build is already installed (SHA-256 verified) — download skipped")
      } else if (staged != null && staged.stagedApkPath.isBlank()) {
        emitMessage("No .apk found in $repoSlug artifact")
      }
    }
  }

  fun installAllReadyBuilds() {
    val repos = _uiState.value.widgetSnapshot.repos
    val stagedPairs =
      repos
        .filter { !it.isEffectivelyInstalled && it.stage == WidgetRepoStage.STAGED && it.stagedApkPath.isNotBlank() }
        .map { File(it.stagedApkPath) to it.repoSlug }
        .filter { it.first.exists() }
    val toDownload =
      repos.filter { !it.isEffectivelyInstalled && it.stage == WidgetRepoStage.READY && it.downloadUrl.isNotBlank() }

    if (stagedPairs.isEmpty() && toDownload.isEmpty()) {
      emitMessage("No builds ready to install")
      return
    }

    pendingInstallQueue.clear()
    stagedPairs.forEach { pair ->
      if (pendingInstallQueue.none { it.first.absolutePath == pair.first.absolutePath }) {
        pendingInstallQueue.addLast(pair)
      }
    }

    if (
      pendingInstallQueue.isNotEmpty() &&
      !isInstallerSessionOpen &&
      _uiState.value.pendingInstallConfirmation == null
    ) {
      val (first, firstLabel) = pendingInstallQueue.removeFirst()
      installApkFile(first, displayLabel = firstLabel)
    }

    if (toDownload.isNotEmpty()) {
      viewModelScope.launch {
        _uiState.update { it.copy(isInstallingAll = true) }
        emitMessage("Downloading & queuing ${toDownload.size} build(s) to install…")
        for (item in toDownload) {
          val staged =
            WidgetSyncEngine.downloadAndExtractRepo(
              context = appContext,
              repoSlug = item.repoSlug,
              triggerAutoInstall = false,
              forceInstall = true,
            )
          if (staged != null && staged.stage == WidgetRepoStage.STAGED && staged.stagedApkPath.isNotBlank()) {
            enqueueOrLaunchInstall(File(staged.stagedApkPath), fromAutoTrigger = true)
          }
        }
        refreshLocalStorage()
        _uiState.update { it.copy(isInstallingAll = false) }
      }
    }
  }

  fun refreshLocalStorage() {
    viewModelScope.launch {
      _uiState.update { it.copy(isLoadingFiles = true) }
      val zips = runCatching { engine.listUsedZips() }.getOrDefault(emptyList())
      _uiState.update { state ->
        state.copy(
          usedZips = zips,
          isLoadingFiles = false,
        )
      }
    }
  }

  fun clearUsedZips() {
    viewModelScope.launch {
      val removed = engine.clearUsedZips()
      refreshLocalStorage()
      if (removed > 0) {
        emitMessage("Cleared $removed cached archive(s)")
      } else {
        emitMessage("Cache is already empty")
      }
    }
  }

  fun importReposConf(uri: Uri) {
    viewModelScope.launch {
      val parsed =
        runCatching {
          val text =
            appContext.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use {
              it.readText()
            }.orEmpty()
          SharedRepoSync.parseReposConf(text)
        }.getOrElse { err ->
          emitMessage("Could not read file: ${err.message ?: "unknown error"}")
          return@launch
        }
      if (parsed.isEmpty()) {
        emitMessage("No valid owner/repo entries found in file")
        return@launch
      }
      applyImportedRepoList(parsed, "Imported ${parsed.size} repo(s)")
    }
  }

  private suspend fun applyImportedRepoList(repos: List<String>, successMsg: String) {
    WidgetSyncEngine.saveTrackedRepos(appContext, repos)
    val existingBySlug = _uiState.value.widgetSnapshot.repos.associateBy { it.repoSlug.lowercase() }
    val merged =
      repos.map { slug ->
        existingBySlug[slug.lowercase()] ?: RepoWidgetItem(repoSlug = slug)
      }
    val newSnap = _uiState.value.widgetSnapshot.copy(
      repos = WidgetSyncEngine.sortReposForProductivity(merged),
    )
    WidgetSyncEngine.saveAndBroadcast(appContext, newSnap)
    _uiState.update {
      it.copy(
        widgetConfig = WidgetSyncEngine.loadConfig(appContext),
      )
    }
    WidgetPeriodicSyncJobService.ensureScheduled(appContext)
    emitMessage(successMsg)
    if (repos.isNotEmpty()) refreshBuilds()
  }

  fun exportReposConf() {
    runCatching {
      SharedRepoSync.shareReposConf(appContext, _uiState.value.widgetConfig.trackedRepos)
    }.onFailure { emitMessage("No app available to share repos.conf") }
  }

  fun shareWindowsScript() {
    SharedRepoSync.shareWindowsCompanionScript(appContext)
      .onFailure { emitMessage("Could not share Windows script: ${it.message}") }
  }
}
