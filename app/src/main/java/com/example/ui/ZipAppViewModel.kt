package com.example.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.engine.ApkPackageInstaller
import com.example.engine.ExtractedApkEntry
import com.example.engine.ExtractionResult
import com.example.engine.FormatUtils
import com.example.engine.InstallLaunchResult
import com.example.engine.UsedZipEntry
import com.example.engine.ZipExtractionEngine
import com.example.widget.AssistantEvent
import com.example.widget.RepoWidgetItem
import com.example.widget.WidgetConfig
import com.example.widget.WidgetNotificationHelper
import com.example.widget.WidgetPeriodicSyncJobService
import com.example.widget.WidgetRepoStage
import com.example.widget.WidgetSnapshot
import com.example.widget.WidgetSyncEngine
import com.example.widget.WidgetSyncService
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface ExtractionStatus {
  data object Idle : ExtractionStatus
  data class Extracting(val fileName: String) : ExtractionStatus
  data class Ready(val fileName: String, val result: ExtractionResult, val primaryApkPath: String?) :
    ExtractionStatus
  data class Error(val message: String) : ExtractionStatus
}

data class ZipUiState(
  val status: ExtractionStatus = ExtractionStatus.Idle,
  val safOutputTreeUri: String? = null,
  val safOutputLabel: String? = null,
  val extractedApks: List<ExtractedApkEntry> = emptyList(),
  val usedZips: List<UsedZipEntry> = emptyList(),
  val apksDirPath: String = "",
  val usedZipsDirPath: String = "",
  val isLoadingFiles: Boolean = false,
  val widgetConfig: WidgetConfig = WidgetConfig(),
  val widgetSnapshot: WidgetSnapshot = WidgetSnapshot(),
  val isMonitorRunning: Boolean = false,
  val canInstallPackages: Boolean = false,
  val isVerifyingToken: Boolean = false,
  val tokenStatusMessage: String? = null,
  val tokenStatusValid: Boolean? = null,
)

class ZipAppViewModel(application: Application) : AndroidViewModel(application) {
  private val appContext = application.applicationContext
  private val engine = ZipExtractionEngine(appContext)
  private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

  private val _uiState = MutableStateFlow(loadInitialState())
  val uiState: StateFlow<ZipUiState> = _uiState.asStateFlow()

  private val _snackbarEvents = MutableSharedFlow<String>(extraBufferCapacity = 16)
  val snackbarEvents: SharedFlow<String> = _snackbarEvents.asSharedFlow()

  private var pendingInstallAfterPermission: File? = null

  init {
    refreshLocalStorage()
    WidgetPeriodicSyncJobService.ensureScheduled(appContext)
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
            if (_uiState.value.widgetConfig.autoInstallEnabled) {
              installApkFile(File(event.apkPath), fromAutoTrigger = true)
            }
          }

          is AssistantEvent.PackageInstalled -> {
            emitMessage("Installed ${event.repoSlug} (${event.packageName})")
          }
        }
      }
    }
  }

  private fun loadInitialState(): ZipUiState {
    val savedTree = prefs.getString(KEY_SAF_TREE_URI, null)?.takeIf { it.isNotBlank() }
    val label = savedTree?.let { runCatching { FormatUtils.friendlyTreeLabel(Uri.parse(it)) }.getOrNull() }
    return ZipUiState(
      safOutputTreeUri = savedTree,
      safOutputLabel = label,
      apksDirPath = engine.getCentralOutputDir().absolutePath,
      usedZipsDirPath = engine.getUsedZipsDir().absolutePath,
      widgetConfig = WidgetSyncEngine.loadConfig(appContext),
      widgetSnapshot = WidgetSyncEngine.loadSnapshot(appContext),
      isMonitorRunning = WidgetSyncService.isMonitorRunning.value,
      canInstallPackages = ApkPackageInstaller.canInstallPackages(appContext),
    )
  }

  fun onAppResumed() {
    val canInstallNow = ApkPackageInstaller.canInstallPackages(appContext)
    _uiState.update {
      it.copy(
        widgetConfig = WidgetSyncEngine.loadConfig(appContext),
        widgetSnapshot = WidgetSyncEngine.loadSnapshot(appContext),
        isMonitorRunning = WidgetSyncService.isMonitorRunning.value,
        canInstallPackages = canInstallNow,
      )
    }
    refreshLocalStorage()
    WidgetPeriodicSyncJobService.ensureScheduled(appContext)
    viewModelScope.launch {
      WidgetSyncEngine.syncIfStale(appContext, minIntervalMs = 30_000L)
      refreshLocalStorage()
    }
    val pending = pendingInstallAfterPermission
    if (canInstallNow && pending != null) {
      pendingInstallAfterPermission = null
      installApkFile(pending)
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

  fun installApkFile(apkFile: File, fromAutoTrigger: Boolean = false) {
    when (val result = ApkPackageInstaller.launchPackageInstaller(appContext, apkFile)) {
      InstallLaunchResult.Launched -> {
        emitMessage(
          if (fromAutoTrigger) "Auto-launching installer for ${apkFile.name}"
          else "Opening installer for ${apkFile.name}",
        )
      }

      InstallLaunchResult.PermissionRequired -> {
        pendingInstallAfterPermission = apkFile
        emitMessage("Allow 'Install unknown apps' to install ${apkFile.name}")
        ApkPackageInstaller.openUnknownSourcesSettings(appContext)
      }

      is InstallLaunchResult.Error -> {
        emitMessage(result.message)
      }
    }
  }

  fun installApkByPath(apkPath: String) {
    val file = File(apkPath)
    if (!file.exists()) {
      emitMessage("Extracted APK no longer exists — download or extract again")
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
      emitMessage("$slug is already tracked")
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
      _uiState.update { it.copy(tokenStatusMessage = "Token cleared (public repos only)", tokenStatusValid = true) }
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

  fun refreshBuilds() {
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
      emitMessage("Downloading APK artifact for $repoSlug…")
      val staged =
        WidgetSyncEngine.downloadAndExtractRepo(
          context = appContext,
          repoSlug = repoSlug,
          triggerAutoInstall = _uiState.value.widgetConfig.autoInstallEnabled,
        )
      refreshLocalStorage()
      if (staged == null) {
        emitMessage("Download failed for $repoSlug")
      } else if (staged.stagedApkPath.isBlank()) {
        emitMessage("No .apk found in $repoSlug artifact")
      }
    }
  }

  fun downloadAllReadyRepos() {
    val ready =
      _uiState.value.widgetSnapshot.repos.filter {
        it.stage == WidgetRepoStage.READY && it.downloadUrl.isNotBlank()
      }
    if (ready.isEmpty()) {
      emitMessage("No APK builds waiting to download")
      return
    }
    WidgetSyncService.start(appContext, WidgetSyncService.ACTION_DOWNLOAD_ALL)
    emitMessage("Downloading ${ready.size} APK build(s) in background…")
  }

  fun refreshLocalStorage() {
    viewModelScope.launch {
      _uiState.update { it.copy(isLoadingFiles = true) }
      val apks = runCatching { engine.listExtractedApks() }.getOrDefault(emptyList())
      val zips = runCatching { engine.listUsedZips() }.getOrDefault(emptyList())
      _uiState.update { state ->
        state.copy(
          extractedApks = apks,
          usedZips = zips,
          apksDirPath = engine.getCentralOutputDir().absolutePath,
          usedZipsDirPath = engine.getUsedZipsDir().absolutePath,
          isLoadingFiles = false,
        )
      }
    }
  }

  fun setOutputTree(uri: Uri?) {
    if (uri == null) {
      prefs.edit().remove(KEY_SAF_TREE_URI).apply()
      _uiState.update { it.copy(safOutputTreeUri = null, safOutputLabel = null) }
      emitMessage("Mirror folder cleared")
      return
    }
    runCatching {
      val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
      appContext.contentResolver.takePersistableUriPermission(uri, flags)
    }
    val uriStr = uri.toString()
    prefs.edit().putString(KEY_SAF_TREE_URI, uriStr).apply()
    val label = FormatUtils.friendlyTreeLabel(uri)
    _uiState.update { it.copy(safOutputTreeUri = uriStr, safOutputLabel = label) }
    emitMessage("Extracted APKs will also mirror directly to $label")
  }

  fun extractZip(uri: Uri, autoLaunchInstall: Boolean = true) {
    viewModelScope.launch {
      val fileName = resolveDisplayName(uri)
      _uiState.update { it.copy(status = ExtractionStatus.Extracting(fileName)) }
      val treeUri = _uiState.value.safOutputTreeUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
      runCatching {
        engine.extractArchive(
          sourceUri = uri,
          zipFileName = fileName,
          maxExtractSizeMb = MAX_EXTRACT_SIZE_MB,
          safOutputTreeUri = treeUri,
          keepZipInTempFolder = true,
        )
      }.onSuccess { result ->
        val bestApk = ApkPackageInstaller.pickBestApkFromFiles(result.extractedApkPaths.map(::File))
        _uiState.update {
          it.copy(
            status = ExtractionStatus.Ready(fileName, result, bestApk?.absolutePath),
          )
        }
        refreshLocalStorage()
        if (bestApk != null && autoLaunchInstall && _uiState.value.widgetConfig.autoInstallEnabled) {
          installApkFile(bestApk, fromAutoTrigger = true)
        } else if (bestApk != null) {
          emitMessage("${bestApk.name} extracted · source .zip kept in used_zips")
        } else {
          emitMessage("No .apk found inside $fileName (source .zip kept in used_zips)")
        }
      }.onFailure { err ->
        val msg = err.message?.takeIf { it.isNotBlank() } ?: "Could not extract ZIP archive"
        _uiState.update { it.copy(status = ExtractionStatus.Error(msg)) }
        emitMessage(msg)
      }
    }
  }

  fun deleteExtractedApk(apk: ExtractedApkEntry) {
    viewModelScope.launch {
      val deleted = engine.deleteExtractedApk(apk.filePath)
      if (deleted) {
        emitMessage("Deleted ${apk.fileName}")
        refreshLocalStorage()
      } else {
        emitMessage("Could not delete ${apk.fileName}")
      }
    }
  }

  fun deleteUsedZip(zip: UsedZipEntry) {
    viewModelScope.launch {
      val deleted = engine.deleteUsedZip(zip.filePath)
      if (deleted) {
        emitMessage("Removed ${zip.fileName}")
        refreshLocalStorage()
      } else {
        emitMessage("Could not remove ${zip.fileName}")
      }
    }
  }

  fun clearUsedZips() {
    viewModelScope.launch {
      val removed = engine.clearUsedZips()
      refreshLocalStorage()
      if (removed > 0) {
        emitMessage("Cleared $removed used .zip file(s)")
      } else {
        emitMessage("Used .zips folder is already empty")
      }
    }
  }

  private suspend fun resolveDisplayName(uri: Uri): String = withContext(Dispatchers.IO) {
    if (uri.scheme == "content") {
      runCatching {
        appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
          ?.use { cursor ->
            if (cursor.moveToFirst()) {
              val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
              if (idx >= 0) cursor.getString(idx) else null
            } else null
          }
      }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return@withContext it }
    }
    uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "archive.zip"
  }

  companion object {
    private const val PREFS_NAME = "zip_extractor_prefs"
    private const val KEY_SAF_TREE_URI = "saf_output_tree_uri"
    private const val MAX_EXTRACT_SIZE_MB = 512
  }
}
