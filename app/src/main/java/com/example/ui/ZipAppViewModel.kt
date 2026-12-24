package com.example.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.engine.ApkPackageInstaller
import com.example.engine.ExportFolderConfig
import com.example.engine.ExportFolderWatcher
import com.example.engine.InstallLaunchResult
import com.example.engine.UsedZipEntry
import com.example.engine.ZipExtractionEngine
import com.example.widget.AssistantEvent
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

data class SignatureMismatchPrompt(
  val repoSlug: String,
  val packageName: String,
  val apkFile: File,
  val installedCertPrefix: String,
  val apkCertPrefix: String,
  val message: String,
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
  val pendingSignatureMismatch: SignatureMismatchPrompt? = null,
  val exportFolderConfig: ExportFolderConfig = ExportFolderConfig(),
  val isScanningExportFolder: Boolean = false,
  val lastExportScanStatus: String? = null,
)

class ZipAppViewModel(application: Application) : AndroidViewModel(application) {
  private val appContext = application.applicationContext
  private val engine = ZipExtractionEngine(appContext)

  private val _uiState = MutableStateFlow(loadInitialState())
  val uiState: StateFlow<ZipUiState> = _uiState.asStateFlow()

  private val _snackbarEvents = MutableSharedFlow<String>(extraBufferCapacity = 16)
  val snackbarEvents: SharedFlow<String> = _snackbarEvents.asSharedFlow()

  private var pendingInstallAfterPermission: File? = null
  private var pendingReinstallAfterUninstall: SignatureMismatchPrompt? = null
  private val pendingInstallQueue = ArrayDeque<File>()
  private var isInstallerSessionOpen = false
  private var pendingSyncOnOpen = true
  private var lastAutoSyncStartedAtMs = 0L
  private var isAutoRefreshInFlight = false
  private var isAppInForeground = false
  private var foregroundLiveSyncJob: Job? = null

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
      WidgetSyncEngine.events.collect { event ->
        when (event) {
          is AssistantEvent.ReadyForAutoInstall -> {
            refreshLocalStorage()
            if (event.forceInstall || _uiState.value.widgetConfig.autoInstallEnabled) {
              enqueueOrLaunchInstall(File(event.apkPath), fromAutoTrigger = true)
            }
          }

          is AssistantEvent.PackageInstalled -> {
            isInstallerSessionOpen = false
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
            emitMessage(event.message)
            launchNextQueuedInstall(_uiState.value.widgetSnapshot)
          }

          is AssistantEvent.InstallSignatureMismatch -> {
            isInstallerSessionOpen = false
            val file = File(event.apkPath)
            if (file.exists()) {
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
                    ),
                )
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
          if (expCfg.treeUri.isNotBlank() && expCfg.autoInstallEnabled && !isInstallerSessionOpen) {
            scanExportFolderInternal(fromAutoTrigger = true, forceRescan = false)
          }
        }
      }
  }

  fun onAppResumed() {
    val canInstallNow = ApkPackageInstaller.canInstallPackages(appContext)
    val returningFromInstaller = isInstallerSessionOpen
    isInstallerSessionOpen = false
    val loadedExportCfg = ExportFolderWatcher.loadConfig(appContext)
    _uiState.update {
      it.copy(
        widgetConfig = WidgetSyncEngine.loadConfig(appContext),
        widgetSnapshot = WidgetSyncEngine.loadSnapshot(appContext),
        isMonitorRunning = WidgetSyncService.isMonitorRunning.value,
        canInstallPackages = canInstallNow,
        exportFolderConfig = loadedExportCfg,
      )
    }
    refreshLocalStorage()
    WidgetPeriodicSyncJobService.ensureScheduled(appContext)

    var launchedFreshInstall = false
    val pendingUninstallReinstall = consumePendingReinstall()
    if (pendingUninstallReinstall != null) {
      launchedFreshInstall = true
      viewModelScope.launch {
        val removed =
          kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            var stillInstalled =
              ApkPackageInstaller.getInstalledAppInfo(appContext, pendingUninstallReinstall.packageName) != null
            var attempts = 0
            while (stillInstalled && attempts < 10) {
              delay(250L)
              stillInstalled =
                ApkPackageInstaller.getInstalledAppInfo(appContext, pendingUninstallReinstall.packageName) != null
              attempts++
            }
            !stillInstalled
          }
        if (removed) {
          if (pendingUninstallReinstall.apkFile.exists()) {
            emitMessage("Old app removed — reinstalling ${pendingUninstallReinstall.repoSlug}…")
            installApkFile(
              apkFile = pendingUninstallReinstall.apkFile,
              forceViewIntent = true,
              isReinstall = true,
            )
          } else {
            emitMessage("APK file missing — tap Sync to download again")
          }
        } else {
          emitMessage("Uninstall wasn't completed for ${pendingUninstallReinstall.repoSlug} — uninstall it first, then tap Install")
        }
      }
    }

    val pending = pendingInstallAfterPermission
    if (canInstallNow && pending != null) {
      pendingInstallAfterPermission = null
      launchedFreshInstall = true
      enqueueOrLaunchInstall(pending)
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
        if (!launchedFreshInstall) {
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
          loadedExportCfg.treeUri.isNotBlank() &&
          loadedExportCfg.autoInstallEnabled &&
          !isInstallerSessionOpen
        ) {
          scanExportFolderInternal(fromAutoTrigger = true, forceRescan = false)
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

  private fun enqueueOrLaunchInstall(apkFile: File, fromAutoTrigger: Boolean = false) {
    if (!apkFile.exists()) return
    if (isInstallerSessionOpen) {
      if (pendingInstallQueue.none { it.absolutePath == apkFile.absolutePath }) {
        pendingInstallQueue.addLast(apkFile)
      }
      return
    }
    installApkFile(apkFile, fromAutoTrigger = fromAutoTrigger)
  }

  private fun launchNextQueuedInstall(snapshot: WidgetSnapshot) {
    if (isInstallerSessionOpen) return
    val installedStagedPaths =
      snapshot.repos
        .filter { it.isEffectivelyInstalled && it.stagedApkPath.isNotBlank() }
        .map { File(it.stagedApkPath).absolutePath }
        .toSet()

    while (pendingInstallQueue.isNotEmpty()) {
      val next = pendingInstallQueue.removeFirst()
      if (next.exists() && next.absolutePath !in installedStagedPaths) {
        installApkFile(next)
        return
      }
    }
  }

  fun installApkFile(
    apkFile: File,
    fromAutoTrigger: Boolean = false,
    forceViewIntent: Boolean = false,
    isReinstall: Boolean = false,
  ) {
    val matchedRepo =
      _uiState.value.widgetSnapshot.repos.firstOrNull {
        it.stagedApkPath.isNotBlank() && File(it.stagedApkPath).absolutePath == apkFile.absolutePath
      }?.repoSlug.orEmpty()
    val useViewFallback = forceViewIntent || (!fromAutoTrigger && isInstallerSessionOpen)
    isInstallerSessionOpen = true
    viewModelScope.launch {
      val result =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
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
          pendingInstallAfterPermission = apkFile
          emitMessage("Allow 'Install unknown apps' to install ${apkFile.name}")
          ApkPackageInstaller.openUnknownSourcesSettings(appContext)
        }

        is InstallLaunchResult.SignatureMismatch -> {
          WidgetSyncEngine.clearPendingInstall(appContext)
          isInstallerSessionOpen = false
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
                ),
            )
          }
        }

        is InstallLaunchResult.Error -> {
          WidgetSyncEngine.clearPendingInstall(appContext)
          isInstallerSessionOpen = false
          emitMessage(result.message)
        }
      }
    }
  }

  fun dismissSignatureMismatch() {
    _uiState.update { it.copy(pendingSignatureMismatch = null) }
  }

  fun confirmUninstallAndReinstall() {
    val prompt = _uiState.value.pendingSignatureMismatch ?: return
    _uiState.update { it.copy(pendingSignatureMismatch = null) }
    val isSelf = prompt.packageName == appContext.packageName
    isInstallerSessionOpen = true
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
        pendingReinstallAfterUninstall = null
        savePendingReinstall(null)
        emitMessage(err.message ?: "Could not open Android uninstall prompt")
      }
  }

  fun installApkByPath(apkPath: String) {
    val file = File(apkPath)
    if (!file.exists()) {
      emitMessage("APK file no longer exists — sync to download again")
      return
    }
    installApkFile(file)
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
    emitMessage("AI Studio export folder set: ${updated.folderLabel}")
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
    emitMessage("AI Studio export folder cleared")
  }

  fun setAutoInstallExportZips(enabled: Boolean) {
    val updated = ExportFolderWatcher.setAutoInstallEnabled(appContext, enabled)
    _uiState.update { it.copy(exportFolderConfig = updated) }
    if (enabled && updated.treeUri.isNotBlank()) {
      scanExportFolderNow(forceRescan = false)
    }
  }

  fun setMoveZipsBeforeInstall(enabled: Boolean) {
    val updated = ExportFolderWatcher.setMoveZipsBeforeInstall(appContext, enabled)
    _uiState.update { it.copy(exportFolderConfig = updated) }
    emitMessage(
      if (enabled) "Will move .zips to ${updated.moveDestFolderLabel} before installing"
      else "Move .zips before install turned off",
    )
  }

  fun selectMoveDestFolder(uri: Uri) {
    val updated = ExportFolderWatcher.saveMoveDestFolder(appContext, uri)
    _uiState.update { it.copy(exportFolderConfig = updated) }
    emitMessage("Moved .zips destination set: ${updated.moveDestFolderLabel}")
  }

  fun clearMoveDestFolder() {
    val updated = ExportFolderWatcher.clearMoveDestFolder(appContext)
    _uiState.update { it.copy(exportFolderConfig = updated) }
    emitMessage("Using default subfolder (${updated.moveDestFolderLabel})")
  }

  fun scanExportFolderNow(forceRescan: Boolean = true) {
    if (_uiState.value.exportFolderConfig.treeUri.isBlank()) {
      emitMessage("Choose your AI Studio export folder in Settings first")
      return
    }
    viewModelScope.launch {
      scanExportFolderInternal(fromAutoTrigger = false, forceRescan = forceRescan)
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
            enqueueOrLaunchInstall(candidate.apkFile, fromAutoTrigger = fromAutoTrigger)
          }
        } else {
          emitMessage(statusMsg)
        }
      } else {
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
    } finally {
      _uiState.update { it.copy(isScanningExportFolder = false) }
    }
  }

  fun refreshBuilds() {
    val hasRepos = _uiState.value.widgetConfig.trackedRepos.isNotEmpty()
    val hasExportFolder = _uiState.value.exportFolderConfig.treeUri.isNotBlank()
    if (!hasRepos && !hasExportFolder) {
      emitMessage("Import repos.conf, add a repo, or pick an export folder in Settings")
      return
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
      if (hasExportFolder && _uiState.value.exportFolderConfig.autoInstallEnabled && !isInstallerSessionOpen) {
        scanExportFolderInternal(fromAutoTrigger = true, forceRescan = false)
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
    val stagedFiles =
      repos
        .filter { !it.isEffectivelyInstalled && it.stage == WidgetRepoStage.STAGED && it.stagedApkPath.isNotBlank() }
        .map { File(it.stagedApkPath) }
        .filter { it.exists() }
    val toDownload =
      repos.filter { !it.isEffectivelyInstalled && it.stage == WidgetRepoStage.READY && it.downloadUrl.isNotBlank() }

    if (stagedFiles.isEmpty() && toDownload.isEmpty()) {
      emitMessage("No builds ready to install")
      return
    }

    pendingInstallQueue.clear()
    stagedFiles.forEach { file ->
      if (pendingInstallQueue.none { it.absolutePath == file.absolutePath }) {
        pendingInstallQueue.addLast(file)
      }
    }

    if (pendingInstallQueue.isNotEmpty() && !isInstallerSessionOpen) {
      val first = pendingInstallQueue.removeFirst()
      installApkFile(first)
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
