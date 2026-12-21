package com.example.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.ApprovalStatus
import com.example.data.ArchiveRecord
import com.example.data.ArchiveRepository
import com.example.data.ArchiveStatus
import com.example.data.PendingApproval
import com.example.data.ScriptEntry
import com.example.data.WatcherConfig
import com.example.data.WatcherLog
import com.example.engine.FormatUtils
import com.example.engine.GitHubArtifact
import com.example.engine.GitHubArtifactFetcher
import com.example.service.ServiceRuntimeState
import com.example.service.WatcherServiceController
import java.io.File
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class ArchiveFilter(val label: String) {
  ALL("All"),
  STAGED("Staged"),
  ERRORS("Errors"),
}

data class DashboardStats(
  val stagedCount: Int = 0,
  val totalApksDetected: Int = 0,
  val errorCount: Int = 0,
  val totalExtractedBytes: Long = 0L,
)

data class DownloadProgressState(
  val id: String = System.currentTimeMillis().toString(),
  val artifactName: String,
  val version: String = "unversioned",
  val sourceType: String = "artifact",
  val progress: Float, // 0f to 1f
  val downloadedBytes: Long,
  val totalBytes: Long,
  val isComplete: Boolean,
  val isFailed: Boolean = false,
  val statusLabel: String = if (isComplete) "Finished" else "Downloading",
  val errorMessage: String? = null,
  val updatedAt: Long = System.currentTimeMillis(),
)

class WatcherViewModel(application: Application) : AndroidViewModel(application) {
  private val repository = ArchiveRepository(application.applicationContext)
  private val artifactFetcher = GitHubArtifactFetcher(application.applicationContext)

  val config: StateFlow<WatcherConfig> = repository.config
  val serviceState: StateFlow<ServiceRuntimeState> = WatcherServiceController.state

  val archives: StateFlow<List<ArchiveRecord>> =
    repository.archives.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5000),
      initialValue = emptyList(),
    )

  val logs: StateFlow<List<WatcherLog>> =
    repository.logs.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5000),
      initialValue = emptyList(),
    )

  val scripts: StateFlow<List<ScriptEntry>> =
    repository.scripts.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5000),
      initialValue = emptyList(),
    )

  val approvals: StateFlow<List<PendingApproval>> =
    repository.approvals.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5000),
      initialValue = emptyList(),
    )

  val pendingApprovalCount: StateFlow<Int> =
    approvals
      .map { list -> list.count { it.status == ApprovalStatus.PENDING.name } }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = 0,
      )

  private val _githubArtifacts = MutableStateFlow<List<GitHubArtifact>>(emptyList())
  val githubArtifacts: StateFlow<List<GitHubArtifact>> = _githubArtifacts.asStateFlow()

  private val _isSyncingArtifacts = MutableStateFlow(false)
  val isSyncingArtifacts: StateFlow<Boolean> = _isSyncingArtifacts.asStateFlow()

  private val _lastSyncError = MutableStateFlow<String?>(null)
  val lastSyncError: StateFlow<String?> = _lastSyncError.asStateFlow()

  private val _activeDownload = MutableStateFlow<DownloadProgressState?>(null)
  val activeDownload: StateFlow<DownloadProgressState?> = _activeDownload.asStateFlow()

  private val _downloadHistory = MutableStateFlow<List<DownloadProgressState>>(emptyList())
  val downloadHistory: StateFlow<List<DownloadProgressState>> = _downloadHistory.asStateFlow()

  private val _archiveFilter = MutableStateFlow(ArchiveFilter.ALL)
  val archiveFilter: StateFlow<ArchiveFilter> = _archiveFilter.asStateFlow()

  private val _searchQuery = MutableStateFlow("")
  val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

  private val _selectedArchiveId = MutableStateFlow<Long?>(null)
  val selectedArchiveId: StateFlow<Long?> = _selectedArchiveId.asStateFlow()

  private val _isBusyImporting = MutableStateFlow(false)
  val isBusyImporting: StateFlow<Boolean> = _isBusyImporting.asStateFlow()

  private val _snackbarEvents = MutableSharedFlow<String>(extraBufferCapacity = 4)
  val snackbarEvents: SharedFlow<String> = _snackbarEvents.asSharedFlow()

  val filteredArchives: StateFlow<List<ArchiveRecord>> =
    combine(archives, _archiveFilter, _searchQuery) { list, filter, query ->
      val trimmed = query.trim().lowercase()
      list.filter { record ->
        val matchesFilter =
          when (filter) {
            ArchiveFilter.ALL -> true
            ArchiveFilter.STAGED -> record.status == ArchiveStatus.STAGED.name
            ArchiveFilter.ERRORS -> record.status == ArchiveStatus.ERROR.name
          }
        val matchesQuery =
          trimmed.isEmpty() ||
            record.zipFileName.lowercase().contains(trimmed) ||
            record.apkNamesCsv.lowercase().contains(trimmed) ||
            record.sourceLabel.lowercase().contains(trimmed) ||
            record.sha256.lowercase().contains(trimmed)
        matchesFilter && matchesQuery
      }
    }.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5000),
      initialValue = emptyList(),
    )

  val stats: StateFlow<DashboardStats> =
    combine(archives, config) { list, _ ->
      val staged = list.filter { it.status == ArchiveStatus.STAGED.name }
      DashboardStats(
        stagedCount = staged.size,
        totalApksDetected = staged.sumOf { it.apkCount },
        errorCount = list.count { it.status == ArchiveStatus.ERROR.name },
        totalExtractedBytes = staged.sumOf { it.totalExtractedBytes },
      )
    }.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5000),
      initialValue = DashboardStats(),
    )

  val centralFolderPath: String
    get() = repository.extractionEngine.getCentralOutputDir().absolutePath

  val watchInboxPath: String
    get() = repository.extractionEngine.getWatchInboxDir().absolutePath

  fun hasNotificationPermission(): Boolean = repository.notifications.hasNotificationPermission()

  fun setFilter(filter: ArchiveFilter) {
    _archiveFilter.value = filter
  }

  fun setSearchQuery(query: String) {
    _searchQuery.value = query
  }

  fun selectArchive(id: Long?) {
    _selectedArchiveId.value = id
  }

  fun dismissDownloadPopup() {
    _activeDownload.value = null
  }

  fun clearDownloadHistory() {
    _downloadHistory.value = emptyList()
  }

  fun toggleWatcher() {
    val ctx = getApplication<Application>()
    if (serviceState.value.isRunning) {
      WatcherServiceController.stop(ctx)
      emitMessage("Background watcher stopped")
    } else {
      WatcherServiceController.start(ctx)
      emitMessage("Background watcher started")
    }
  }

  fun scanNow() {
    val ctx = getApplication<Application>()
    WatcherServiceController.scanNow(ctx)
    emitMessage("Scanning downloaded_zips for archives…")
  }

  fun onWatchFolderPicked(uri: Uri) {
    val ctx = getApplication<Application>()
    runCatching {
      ctx.contentResolver.takePersistableUriPermission(
        uri,
        Intent.FLAG_GRANT_READ_URI_PERMISSION,
      )
    }
    val label = FormatUtils.friendlyTreeLabel(uri)
    repository.preferences.update {
      it.copy(watchFolderUri = uri.toString(), watchFolderLabel = label)
    }
    viewModelScope.launch { repository.log("INFO", "CONFIG", "Watch folder set to $label") }
    emitMessage("Watching folder: $label")
  }

  fun clearWatchFolder() {
    repository.preferences.update {
      it.copy(watchFolderUri = null, watchFolderLabel = "Downloaded Zips (downloaded_zips)")
    }
    emitMessage("Reverted to downloaded_zips folder")
  }

  fun onOutputFolderPicked(uri: Uri) {
    val ctx = getApplication<Application>()
    runCatching {
      ctx.contentResolver.takePersistableUriPermission(
        uri,
        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
      )
    }
    val label = FormatUtils.friendlyTreeLabel(uri)
    repository.preferences.update {
      it.copy(
        outputFolderUri = uri.toString(),
        outputFolderLabel = label,
        useAppCentralFolder = false,
      )
    }
    viewModelScope.launch { repository.log("INFO", "CONFIG", "Output folder set to $label") }
    emitMessage("Extracted mirror set to: $label")
  }

  fun setUseAppCentralFolder(useApp: Boolean) {
    repository.preferences.update {
      it.copy(
        useAppCentralFolder = useApp,
        outputFolderLabel =
          if (useApp) "Extracted APKs (extracted_apks)"
          else it.outputFolderUri?.let { uriStr -> FormatUtils.friendlyTreeLabel(Uri.parse(uriStr)) }
            ?: "Select SAF Folder",
      )
    }
  }

  fun setPollInterval(seconds: Int) {
    repository.preferences.update { it.copy(pollIntervalSeconds = seconds) }
    emitMessage("Scan interval set to ${seconds}s")
  }

  fun setAutoExtract(enabled: Boolean) {
    repository.preferences.update { it.copy(autoExtract = enabled) }
  }

  fun setNotificationsEnabled(enabled: Boolean) {
    repository.preferences.update { it.copy(notificationsEnabled = enabled) }
  }

  fun setMaxExtractSizeMb(mb: Int) {
    repository.preferences.update { it.copy(maxExtractSizeMb = mb) }
  }

  fun setRepoUrl(url: String) {
    repository.preferences.update { it.copy(repoUrl = url.trim()) }
    emitMessage("Repository URL updated")
  }

  fun setGithubToken(token: String) {
    repository.preferences.update { it.copy(githubToken = token.trim()) }
    emitMessage(if (token.isBlank()) "GitHub token cleared" else "GitHub token saved locally")
  }

  fun syncGitHubArtifacts() {
    val cfg = config.value
    if (cfg.repoUrl.isBlank()) {
      emitMessage("Enter a GitHub repository URL first")
      return
    }
    viewModelScope.launch {
      _isSyncingArtifacts.value = true
      _lastSyncError.value = null
      val result = artifactFetcher.fetchLatestBuilds(cfg.repoUrl, cfg.githubToken)
      _githubArtifacts.value = result.items
      _lastSyncError.value = result.errorMessage
      _isSyncingArtifacts.value = false

      var newlyQueued = 0
      val repoSlug = GitHubArtifactFetcher.extractRepoSlug(cfg.repoUrl) ?: cfg.repoUrl
      result.items.forEach { art ->
        val added =
          repository.enqueuePendingApprovalIfNew(
            PendingApproval(
              dedupKey = art.dedupKey,
              title = repoSlug,
              assetName = art.name,
              version = art.version,
              sourceType = art.sourceType,
              downloadUrl = art.downloadUrl,
              sizeBytes = art.sizeInBytes,
              branch = art.branch,
              commitSha = art.commitSha,
              htmlUrl = art.htmlUrl,
            )
          )
        if (added) newlyQueued++
      }

      if (result.items.isNotEmpty()) {
        repository.log(
          "INFO",
          "SYNC",
          "Synced ${result.items.size} GitHub build(s), queued $newlyQueued awaiting approval",
        )
        emitMessage(
          if (newlyQueued > 0) "$newlyQueued new build(s) waiting for approval in Watcher"
          else "Found ${result.items.size} build(s) — all already tracked"
        )
      } else if (result.errorMessage != null) {
        repository.log("ERROR", "SYNC", result.errorMessage)
        emitMessage(result.errorMessage)
      } else {
        repository.log("INFO", "SYNC", "No active Actions artifacts or releases found")
        emitMessage("No active builds or releases found")
      }
    }
  }

  fun downloadAndImportArtifact(artifact: GitHubArtifact) {
    executeDownload(
      dlId = "gh_${artifact.id}_${artifact.version}",
      name = artifact.name,
      version = artifact.version,
      sourceType = artifact.sourceType,
      downloadUrl = artifact.downloadUrl,
      itemId = artifact.id.toString(),
      expectedSizeBytes = artifact.sizeInBytes,
      extractAfterDownload = true,
      approvalItem = null,
    )
  }

  fun approveAndStage(item: PendingApproval) {
    if (item.sourceType == "local_zip" && item.localUri.isNotBlank()) {
      viewModelScope.launch {
        _isBusyImporting.value = true
        val ok = repository.importZipFromUri(Uri.parse(item.localUri))
        _isBusyImporting.value = false
        if (ok) {
          repository.updateApprovalStatus(item, ApprovalStatus.APPROVED)
          emitMessage("Approved and extracted ${item.assetName}")
        } else {
          repository.updateApprovalStatus(item, ApprovalStatus.FAILED, "Extraction failed — check logs")
          emitMessage("Could not extract ${item.assetName}")
        }
      }
      return
    }
    executeDownload(
      dlId = "approval_${item.id}",
      name = item.assetName,
      version = item.version,
      sourceType = item.sourceType,
      downloadUrl = item.downloadUrl,
      itemId = item.id.toString(),
      expectedSizeBytes = item.sizeBytes,
      extractAfterDownload = true,
      approvalItem = item,
    )
  }

  fun downloadOnlyApproval(item: PendingApproval) {
    if (item.sourceType == "local_zip") {
      viewModelScope.launch {
        repository.updateApprovalStatus(item, ApprovalStatus.DOWNLOAD_ONLY)
        repository.log("INFO", "APPROVAL", "Kept ${item.assetName} in downloaded_zips only")
        emitMessage("Kept ${item.assetName} in downloaded_zips")
      }
      return
    }
    executeDownload(
      dlId = "approval_${item.id}",
      name = item.assetName,
      version = item.version,
      sourceType = item.sourceType,
      downloadUrl = item.downloadUrl,
      itemId = item.id.toString(),
      expectedSizeBytes = item.sizeBytes,
      extractAfterDownload = false,
      approvalItem = item,
    )
  }

  fun dismissApproval(item: PendingApproval) {
    viewModelScope.launch {
      repository.updateApprovalStatus(item, ApprovalStatus.DISMISSED)
      repository.log("INFO", "APPROVAL", "Dismissed ${item.assetName} (${item.version})")
      emitMessage("Dismissed ${item.assetName}")
    }
  }

  fun clearResolvedApprovals() {
    viewModelScope.launch {
      repository.clearResolvedApprovals()
      emitMessage("Cleared resolved approvals")
    }
  }

  private fun executeDownload(
    dlId: String,
    name: String,
    version: String,
    sourceType: String,
    downloadUrl: String,
    itemId: String,
    expectedSizeBytes: Long,
    extractAfterDownload: Boolean,
    approvalItem: PendingApproval?,
  ) {
    val token = config.value.githubToken
    viewModelScope.launch {
      val initial =
        DownloadProgressState(
          id = dlId,
          artifactName = name,
          version = version,
          sourceType = sourceType,
          progress = 0f,
          downloadedBytes = 0L,
          totalBytes = expectedSizeBytes.coerceAtLeast(1L),
          isComplete = false,
          statusLabel = if (extractAfterDownload) "Downloading to stage…" else "Downloading zip…",
        )
      updateDownloadState(initial)

      val dlResult =
        artifactFetcher.downloadArtifactWithProgress(
          downloadUrl = downloadUrl,
          assetName = name,
          sourceType = sourceType,
          itemId = itemId,
          fallbackSizeBytes = expectedSizeBytes,
          token = token,
          extractionEngine = repository.extractionEngine,
        ) { progress, downloaded, total ->
          updateDownloadState(
            initial.copy(
              progress = progress,
              downloadedBytes = downloaded,
              totalBytes = total,
              isComplete = false,
              statusLabel = if (progress >= 1f) "Saved to downloaded_zips" else "Downloading…",
              updatedAt = System.currentTimeMillis(),
            )
          )
        }

      val file: File? = dlResult.file
      if (file == null) {
        val err = dlResult.errorMessage ?: "Download failed"
        val failedState =
          initial.copy(
            isComplete = false,
            isFailed = true,
            statusLabel = "Failed",
            errorMessage = err,
            updatedAt = System.currentTimeMillis(),
          )
        updateDownloadState(failedState)
        if (approvalItem != null) {
          repository.updateApprovalStatus(approvalItem, ApprovalStatus.FAILED, err)
        }
        repository.log("ERROR", "DOWNLOAD", "$name ($version): $err")
        emitMessage(err)
        return@launch
      }

      if (extractAfterDownload && file.name.lowercase().endsWith(".zip")) {
        updateDownloadState(
          initial.copy(
            progress = 1f,
            downloadedBytes = file.length(),
            totalBytes = maxOf(file.length(), 1L),
            isComplete = false,
            statusLabel = "Extracting to extracted_apks…",
            updatedAt = System.currentTimeMillis(),
          )
        )
        val ok = repository.importZipFromUri(Uri.fromFile(file))
        if (ok) {
          updateDownloadState(
            initial.copy(
              progress = 1f,
              downloadedBytes = file.length(),
              totalBytes = maxOf(file.length(), 1L),
              isComplete = true,
              statusLabel = "Extracted & Staged",
              updatedAt = System.currentTimeMillis(),
            )
          )
          if (approvalItem != null) {
            repository.updateApprovalStatus(approvalItem, ApprovalStatus.APPROVED)
          }
          emitMessage("Staged $name ($version)")
        } else {
          val err = "Downloaded, but extraction failed — check logs"
          updateDownloadState(
            initial.copy(
              progress = 1f,
              downloadedBytes = file.length(),
              totalBytes = maxOf(file.length(), 1L),
              isFailed = true,
              statusLabel = "Extract Failed",
              errorMessage = err,
              updatedAt = System.currentTimeMillis(),
            )
          )
          if (approvalItem != null) {
            repository.updateApprovalStatus(approvalItem, ApprovalStatus.FAILED, err)
          }
          emitMessage(err)
        }
      } else {
        updateDownloadState(
          initial.copy(
            progress = 1f,
            downloadedBytes = file.length(),
            totalBytes = maxOf(file.length(), 1L),
            isComplete = true,
            statusLabel = "Saved in downloaded_zips",
            updatedAt = System.currentTimeMillis(),
          )
        )
        if (approvalItem != null) {
          repository.updateApprovalStatus(
            approvalItem,
            if (extractAfterDownload) ApprovalStatus.APPROVED else ApprovalStatus.DOWNLOAD_ONLY,
          )
        }
        repository.log("SUCCESS", "DOWNLOAD", "Saved ${file.name} ($version) to downloaded_zips")
        emitMessage("Saved ${file.name} to downloaded_zips")
      }
    }
  }

  private fun updateDownloadState(state: DownloadProgressState) {
    _activeDownload.value = state
    val rest = _downloadHistory.value.filterNot { it.id == state.id }
    _downloadHistory.value = (listOf(state) + rest).take(12)
  }

  fun importZip(uri: Uri) {
    viewModelScope.launch {
      _isBusyImporting.value = true
      val ok = repository.importZipFromUri(uri)
      _isBusyImporting.value = false
      emitMessage(
        if (ok) "ZIP archive extracted to extracted_apks" else "Could not extract archive — check logs"
      )
    }
  }

  fun retryArchive(record: ArchiveRecord) {
    viewModelScope.launch {
      val ok = repository.retryExtraction(record)
      emitMessage(if (ok) "Archive extracted successfully" else "Retry failed — see error details")
      if (ok) _selectedArchiveId.value = null
    }
  }

  fun deleteArchive(record: ArchiveRecord) {
    viewModelScope.launch {
      repository.deleteArchive(record)
      if (_selectedArchiveId.value == record.id) _selectedArchiveId.value = null
      emitMessage("Deleted ${record.zipFileName}")
    }
  }

  fun clearAllArchives() {
    viewModelScope.launch {
      repository.clearAllArchives()
      _selectedArchiveId.value = null
      emitMessage("Cleared all staged archives")
    }
  }

  fun clearLogs() {
    viewModelScope.launch {
      repository.clearAllLogs()
      emitMessage("Logs cleared")
    }
  }

  fun sendTestNotification() {
    val sent = repository.notifications.showTestNotification()
    emitMessage(
      if (sent) "Test notification sent" else "Grant notification permission to receive alerts"
    )
  }

  fun saveScript(entry: ScriptEntry) {
    viewModelScope.launch {
      repository.saveScript(entry)
      emitMessage("Saved ${entry.name}")
    }
  }

  fun toggleScriptEnabled(entry: ScriptEntry) {
    viewModelScope.launch { repository.saveScript(entry.copy(isEnabled = !entry.isEnabled)) }
  }

  fun deleteScript(id: Long) {
    viewModelScope.launch {
      repository.deleteScript(id)
      emitMessage("Script removed")
    }
  }

  fun loadStarterScriptTemplate() {
    viewModelScope.launch {
      repository.loadStarterTemplate()
      emitMessage("Loaded starter reference template")
    }
  }

  fun emitMessage(msg: String) {
    _snackbarEvents.tryEmit(msg)
  }
}
