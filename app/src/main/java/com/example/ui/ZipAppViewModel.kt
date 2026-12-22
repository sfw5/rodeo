package com.example.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.engine.ApkPackageInstaller
import com.example.engine.InstallLaunchResult
import com.example.engine.UsedZipEntry
import com.example.engine.ZipExtractionEngine
import com.example.widget.AssistantEvent
import com.example.widget.DiscoveredRepo
import com.example.widget.RepoWidgetItem
import com.example.widget.SharedRepoSync
import com.example.widget.SharedSyncConfig
import com.example.widget.WidgetConfig
import com.example.widget.WidgetNotificationHelper
import com.example.widget.WidgetPeriodicSyncJobService
import com.example.widget.WidgetRepoStage
import com.example.widget.WidgetSnapshot
import com.example.widget.WidgetSyncEngine
import com.example.widget.WidgetSyncService
import java.io.File
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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
  val latestGitHubRepos: List<DiscoveredRepo> = emptyList(),
  val isLoadingGitHubRepos: Boolean = false,
  val gitHubReposError: String? = null,
  val sharedSyncConfig: SharedSyncConfig = SharedSyncConfig(),
  val isSyncingSharedRepos: Boolean = false,
  val sharedSyncMessage: String? = null,
  val sharedSyncSuccess: Boolean? = null,
)

class ZipAppViewModel(application: Application) : AndroidViewModel(application) {
  private val appContext = application.applicationContext
  private val engine = ZipExtractionEngine(appContext)

  private val _uiState = MutableStateFlow(loadInitialState())
  val uiState: StateFlow<ZipUiState> = _uiState.asStateFlow()

  private val _snackbarEvents = MutableSharedFlow<String>(extraBufferCapacity = 16)
  val snackbarEvents: SharedFlow<String> = _snackbarEvents.asSharedFlow()

  private var pendingInstallAfterPermission: File? = null
  private val pendingInstallQueue = ArrayDeque<File>()
  private var isInstallerSessionOpen = false

  init {
    refreshLocalStorage()
    WidgetPeriodicSyncJobService.ensureScheduled(appContext)
    if (_uiState.value.widgetConfig.githubToken.isNotBlank()) {
      loadLatestGitHubRepos()
    }
    viewModelScope.launch {
      WidgetSyncEngine.reconcileWithDevicePackages(appContext)
      WidgetSyncEngine.liveSnapshot.collect { snap ->
        _uiState.update { it.copy(widgetSnapshot = snap) }
      }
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
            emitMessage("Installed ${event.repoSlug}")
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
      sharedSyncConfig = SharedRepoSync.loadConfig(appContext),
    )
  }

  fun onAppResumed() {
    val canInstallNow = ApkPackageInstaller.canInstallPackages(appContext)
    isInstallerSessionOpen = false
    _uiState.update {
      it.copy(
        widgetConfig = WidgetSyncEngine.loadConfig(appContext),
        widgetSnapshot = WidgetSyncEngine.loadSnapshot(appContext),
        isMonitorRunning = WidgetSyncService.isMonitorRunning.value,
        canInstallPackages = canInstallNow,
        sharedSyncConfig = SharedRepoSync.loadConfig(appContext),
      )
    }
    refreshLocalStorage()
    WidgetPeriodicSyncJobService.ensureScheduled(appContext)

    val pending = pendingInstallAfterPermission
    if (canInstallNow && pending != null) {
      pendingInstallAfterPermission = null
      enqueueOrLaunchInstall(pending)
    }

    viewModelScope.launch {
      val reconciled = WidgetSyncEngine.reconcileWithDevicePackages(appContext)
      launchNextQueuedInstall(reconciled)
      WidgetSyncEngine.syncIfStale(appContext, minIntervalMs = 30_000L)
      refreshLocalStorage()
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
    val stagedPaths =
      snapshot.repos
        .filter { it.stage == WidgetRepoStage.STAGED && it.stagedApkPath.isNotBlank() }
        .map { it.stagedApkPath }
        .toSet()

    while (pendingInstallQueue.isNotEmpty()) {
      val next = pendingInstallQueue.removeFirst()
      if (next.exists() && next.absolutePath in stagedPaths) {
        installApkFile(next)
        return
      }
    }
  }

  fun installApkFile(apkFile: File, fromAutoTrigger: Boolean = false) {
    when (val result = ApkPackageInstaller.launchPackageInstaller(appContext, apkFile)) {
      InstallLaunchResult.Launched -> {
        isInstallerSessionOpen = true
        emitMessage(
          if (fromAutoTrigger) "Installing ${apkFile.name}"
          else "Opening installer for ${apkFile.name}",
        )
      }

      InstallLaunchResult.PermissionRequired -> {
        isInstallerSessionOpen = false
        pendingInstallAfterPermission = apkFile
        emitMessage("Allow 'Install unknown apps' to install ${apkFile.name}")
        ApkPackageInstaller.openUnknownSourcesSettings(appContext)
      }

      is InstallLaunchResult.Error -> {
        isInstallerSessionOpen = false
        emitMessage(result.message)
      }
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
    if (_uiState.value.isMonitorRunning) {
      WidgetSyncService.start(appContext, WidgetSyncService.ACTION_STOP_MONITOR)
      emitMessage("Background monitor stopped")
    } else {
      if (_uiState.value.widgetConfig.trackedRepos.isEmpty()) {
        emitMessage("Add a GitHub repo first to start monitoring")
        return
      }
      WidgetSyncService.start(appContext, WidgetSyncService.ACTION_START_MONITOR)
      emitMessage("Monitoring builds every ${_uiState.value.widgetConfig.pollIntervalSeconds}s")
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
      emitMessage("$slug is already in Live Repos")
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
          latestGitHubRepos = emptyList(),
          gitHubReposError = null,
        )
      }
      return
    }
    viewModelScope.launch {
      _uiState.update { it.copy(isVerifyingToken = true, tokenStatusMessage = null) }
      val (ok, msg) = WidgetSyncEngine.verifyToken(rawToken)
      _uiState.update { it.copy(isVerifyingToken = false, tokenStatusMessage = msg, tokenStatusValid = ok) }
      emitMessage(msg)
      if (ok) {
        loadLatestGitHubRepos()
      }
    }
  }

  fun loadLatestGitHubRepos() {
    val token = _uiState.value.widgetConfig.githubToken
    if (token.isBlank()) {
      _uiState.update {
        it.copy(
          latestGitHubRepos = emptyList(),
          isLoadingGitHubRepos = false,
          gitHubReposError = null,
        )
      }
      return
    }
    viewModelScope.launch {
      _uiState.update { it.copy(isLoadingGitHubRepos = true, gitHubReposError = null) }
      val result = WidgetSyncEngine.discoverGitHubRepos(token = token, limit = 50)
      result
        .onSuccess { repos ->
          _uiState.update {
            it.copy(
              latestGitHubRepos = repos,
              isLoadingGitHubRepos = false,
              gitHubReposError = null,
            )
          }
        }
        .onFailure { err ->
          _uiState.update {
            it.copy(
              isLoadingGitHubRepos = false,
              gitHubReposError = err.message ?: "Could not load GitHub repositories",
            )
          }
        }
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

  fun refreshBuilds() {
    if (_uiState.value.widgetConfig.githubToken.isNotBlank()) {
      loadLatestGitHubRepos()
    }
    if (_uiState.value.widgetConfig.trackedRepos.isEmpty()) {
      emitMessage("Add a GitHub repo first")
      return
    }
    viewModelScope.launch {
      _uiState.update { it.copy(widgetSnapshot = it.widgetSnapshot.copy(isSyncing = true)) }
      val snap = WidgetSyncEngine.syncAllRepos(appContext, allowAutoDownload = true)
      _uiState.update { it.copy(widgetSnapshot = snap) }
      refreshLocalStorage()
      snap.lastError?.let { emitMessage(it) }
        ?: emitMessage("Synced · ${snap.summaryText}")
    }
  }

  fun downloadRepo(repoSlug: String) {
    viewModelScope.launch {
      emitMessage("Downloading & installing APK for $repoSlug…")
      val staged =
        WidgetSyncEngine.downloadAndExtractRepo(
          context = appContext,
          repoSlug = repoSlug,
          triggerAutoInstall = true,
          forceInstall = true,
        )
      refreshLocalStorage()
      if (staged == null) {
        emitMessage("Download failed for $repoSlug")
      } else if (staged.stagedApkPath.isBlank()) {
        emitMessage("No .apk found in $repoSlug artifact")
      } else if (staged.stage == WidgetRepoStage.INSTALLED) {
        emitMessage("Latest $repoSlug build is already installed on device")
      }
    }
  }

  fun installAllReadyBuilds() {
    val repos = _uiState.value.widgetSnapshot.repos
    val stagedFiles =
      repos
        .filter { it.stage == WidgetRepoStage.STAGED && it.stagedApkPath.isNotBlank() }
        .map { File(it.stagedApkPath) }
        .filter { it.exists() }
    val toDownload =
      repos.filter { it.stage == WidgetRepoStage.READY && it.downloadUrl.isNotBlank() }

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
              forceInstall = false,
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

  fun pullSharedRepos(rawRepo: String, rawPath: String) {
    val token = _uiState.value.widgetConfig.githubToken
    SharedRepoSync.saveConfig(appContext, rawRepo, rawPath)
    _uiState.update {
      it.copy(
        sharedSyncConfig = SharedRepoSync.loadConfig(appContext),
        isSyncingSharedRepos = true,
        sharedSyncMessage = null,
      )
    }
    viewModelScope.launch {
      SharedRepoSync.pullReposFromGitHub(appContext, token, rawRepo, rawPath)
        .onSuccess { repos ->
          applyImportedRepoList(repos, "Pulled ${repos.size} shared repo(s)")
        }
        .onFailure { err ->
          val msg = err.message ?: "Failed to pull shared repos"
          _uiState.update {
            it.copy(
              isSyncingSharedRepos = false,
              sharedSyncMessage = msg,
              sharedSyncSuccess = false,
            )
          }
          emitMessage(msg)
        }
    }
  }

  fun pushSharedRepos(rawRepo: String, rawPath: String) {
    val token = _uiState.value.widgetConfig.githubToken
    val repos = _uiState.value.widgetConfig.trackedRepos
    SharedRepoSync.saveConfig(appContext, rawRepo, rawPath)
    _uiState.update {
      it.copy(
        sharedSyncConfig = SharedRepoSync.loadConfig(appContext),
        isSyncingSharedRepos = true,
        sharedSyncMessage = null,
      )
    }
    viewModelScope.launch {
      SharedRepoSync.pushReposToGitHub(appContext, token, rawRepo, rawPath, repos)
        .onSuccess { count ->
          val msg = "Pushed $count repo(s) to shared config"
          _uiState.update {
            it.copy(
              sharedSyncConfig = SharedRepoSync.loadConfig(appContext),
              isSyncingSharedRepos = false,
              sharedSyncMessage = msg,
              sharedSyncSuccess = true,
            )
          }
          emitMessage(msg)
        }
        .onFailure { err ->
          val msg = err.message ?: "Failed to push shared repos"
          _uiState.update {
            it.copy(
              isSyncingSharedRepos = false,
              sharedSyncMessage = msg,
              sharedSyncSuccess = false,
            )
          }
          emitMessage(msg)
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
        sharedSyncConfig = SharedRepoSync.loadConfig(appContext),
        isSyncingSharedRepos = false,
        sharedSyncMessage = successMsg,
        sharedSyncSuccess = true,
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
