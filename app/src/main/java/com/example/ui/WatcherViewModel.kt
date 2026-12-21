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
import com.example.engine.BuildPipelineBus
import com.example.engine.BuildReadyPromptState
import com.example.engine.FormatUtils
import com.example.engine.GitHubArtifact
import com.example.engine.GitHubArtifactFetcher
import com.example.engine.GitHubWorkflowRun
import com.example.engine.TokenVerificationResult
import com.example.service.ServiceRuntimeState
import com.example.service.WatcherServiceController
import com.example.widget.WidgetStateStore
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

enum class BuildRunFilter(val label: String) {
  ALL("All"),
  COMPLETED("Completed"),
  FAILED("Failed"),
  RUNNING("Building"),
}

data class DashboardStats(
  val stagedCount: Int = 0,
  val totalApksDetected: Int = 0,
  val errorCount: Int = 0,
  val totalExtractedBytes: Long = 0L,
)

data class DownloadProgressState(
  val id: String = System.currentTimeMillis().toString(),
  val repoSlug: String = "",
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

  init {
    viewModelScope.launch {
      repository.cleanupDuplicateApprovals()
      WidgetStateStore.rebuildAndBroadcast(getApplication())
    }
  }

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

  val githubArtifacts: StateFlow<List<GitHubArtifact>> = BuildPipelineBus.githubArtifacts
  val workflowRuns: StateFlow<List<GitHubWorkflowRun>> = BuildPipelineBus.workflowRuns
  val lastBuildsUpdatedAt: StateFlow<Long?> = BuildPipelineBus.lastBuildsUpdatedAt
  val lastSyncError: StateFlow<String?> = BuildPipelineBus.lastSyncError
  val activeDownload: StateFlow<DownloadProgressState?> = BuildPipelineBus.activeDownload
  val downloadHistory: StateFlow<List<DownloadProgressState>> = BuildPipelineBus.downloadHistory
  val buildReadyPrompt: StateFlow<BuildReadyPromptState?> = BuildPipelineBus.buildReadyPrompt

  private val _isSyncingArtifacts = MutableStateFlow(false)
  val isSyncingArtifacts: StateFlow<Boolean> = _isSyncingArtifacts.asStateFlow()

  private val _isVerifyingToken = MutableStateFlow(false)
  val isVerifyingToken: StateFlow<Boolean> = _isVerifyingToken.asStateFlow()

  private val _tokenCheckResult = MutableStateFlow<TokenVerificationResult?>(null)
  val tokenCheckResult: StateFlow<TokenVerificationResult?> = _tokenCheckResult.asStateFlow()

  private val _buildFilter = MutableStateFlow(BuildRunFilter.ALL)
  val buildFilter: StateFlow<BuildRunFilter> = _buildFilter.asStateFlow()

  val filteredWorkflowRuns: StateFlow<List<GitHubWorkflowRun>> =
    combine(workflowRuns, _buildFilter) { runs, filter ->
      when (filter) {
        BuildRunFilter.ALL -> runs
        BuildRunFilter.COMPLETED -> runs.filter { it.isSucceeded }
        BuildRunFilter.FAILED -> runs.filter { it.isFailed }
        BuildRunFilter.RUNNING -> runs.filter { it.isRunning }
      }
    }.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5000),
      initialValue = emptyList(),
    )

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

  fun setBuildFilter(filter: BuildRunFilter) {
    _buildFilter.value = filter
  }

  fun setSearchQuery(query: String) {
    _searchQuery.value = query
  }

  fun selectArchive(id: Long?) {
    _selectedArchiveId.value = id
  }

  fun dismissDownloadPopup() {
    BuildPipelineBus.dismissActiveDownload()
  }

  fun clearDownloadHistory() {
    BuildPipelineBus.clearDownloadHistory()
  }

  fun dismissBuildReadyPrompt() {
    BuildPipelineBus.dismissBuildReadyPrompt()
  }

  fun openPromptForApproval(approvalId: Long) {
    viewModelScope.launch {
      val item = repository.findApprovalById(approvalId) ?: return@launch
      val matchingArchive =
        archives.value.firstOrNull {
          it.zipFileName.contains(item.assetName.substringBeforeLast("."), ignoreCase = true) &&
            it.status == ArchiveStatus.STAGED.name
        }
      val isFailed = item.status == ApprovalStatus.FAILED.name
      BuildPipelineBus.showBuildReadyPrompt(
        BuildReadyPromptState(
          approvalId = item.id,
          archiveRecordId = matchingArchive?.id,
          repoTitle = item.title,
          assetName = item.assetName,
          version = item.version,
          savedFilePath = item.localUri.ifBlank { "$watchInboxPath/${item.assetName}" },
          extractedDirPath = matchingArchive?.extractedPath ?: "",
          apkNamesSummary = matchingArchive?.apkNamesCsv ?: "",
          htmlUrl = item.htmlUrl,
          sizeBytes = item.sizeBytes,
          autoDownloaded = item.status == ApprovalStatus.APPROVED.name,
          isFailureFallback = isFailed,
          failureReason = item.errorMessage,
        )
      )
    }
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
    emitMessage("Scanning folders & GitHub builds…")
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

  fun setAutoDownloadBuilds(enabled: Boolean) {
    repository.preferences.update { it.copy(autoDownloadBuilds = enabled) }
    emitMessage(
      if (enabled) "Auto-download enabled for successful builds"
      else "Auto-download paused — builds will wait for approval"
    )
  }

  fun setManualInstallOnFailure(enabled: Boolean) {
    repository.preferences.update { it.copy(manualInstallOnFailure = enabled) }
    emitMessage(
      if (enabled) "Manual install fallback enabled on auto-install failures"
      else "Manual install fallback disabled on failures"
    )
  }

  fun triggerManualInstallForDownload(state: DownloadProgressState) {
    val approval =
      approvals.value.firstOrNull { it.assetName == state.artifactName && it.version == state.version }
    val prompt =
      BuildReadyPromptState(
        approvalId = approval?.id,
        archiveRecordId = null,
        repoTitle = approval?.title ?: "GitHub Build",
        assetName = state.artifactName,
        version = state.version,
        savedFilePath = approval?.localUri ?: "",
        extractedDirPath = "",
        apkNamesSummary = "",
        htmlUrl = approval?.htmlUrl ?: "",
        sizeBytes = state.totalBytes,
        autoDownloaded = false,
        isFailureFallback = true,
        failureReason = state.errorMessage ?: "Automatic installation encountered an error.",
      )
    BuildPipelineBus.showBuildReadyPrompt(prompt)
  }

  fun triggerManualInstallForApproval(item: PendingApproval) {
    val prompt =
      BuildReadyPromptState(
        approvalId = item.id,
        archiveRecordId = null,
        repoTitle = item.title,
        assetName = item.assetName,
        version = item.version,
        savedFilePath = item.localUri ?: "",
        extractedDirPath = "",
        apkNamesSummary = "",
        htmlUrl = item.htmlUrl,
        sizeBytes = item.sizeBytes,
        autoDownloaded = false,
        isFailureFallback = true,
        failureReason = item.errorMessage ?: "Automatic installation encountered an error.",
      )
    BuildPipelineBus.showBuildReadyPrompt(prompt)
  }

  fun setNotificationsEnabled(enabled: Boolean) {
    repository.preferences.update { it.copy(notificationsEnabled = enabled) }
  }

  fun setMaxExtractSizeMb(mb: Int) {
    repository.preferences.update { it.copy(maxExtractSizeMb = mb) }
  }

  fun setRepoUrl(url: String) {
    val trimmed = url.trim()
    repository.preferences.update { cfg ->
      val updatedRepos =
        if (trimmed.isBlank()) cfg.trackedRepos
        else (listOf(trimmed) + cfg.trackedRepos).distinctBy {
          GitHubArtifactFetcher.extractRepoSlug(it)?.lowercase() ?: it.lowercase()
        }
      cfg.copy(repoUrl = trimmed, trackedRepos = updatedRepos)
    }
    emitMessage("Repository URL updated")
    viewModelScope.launch { WidgetStateStore.rebuildAndBroadcast(getApplication()) }
  }

  fun addTrackedRepo(input: String) {
    val slug = GitHubArtifactFetcher.extractRepoSlug(input)
    if (slug == null) {
      emitMessage("Enter owner/repo or a https://github.com/owner/repo URL")
      return
    }
    val normalizedUrl = "https://github.com/$slug"
    repository.preferences.update { cfg ->
      val next =
        (cfg.trackedRepos + normalizedUrl).distinctBy {
          GitHubArtifactFetcher.extractRepoSlug(it)?.lowercase() ?: it.lowercase()
        }
      cfg.copy(
        repoUrl = cfg.repoUrl.ifBlank { normalizedUrl },
        trackedRepos = next,
      )
    }
    emitMessage("Added $slug to tracked repos")
    viewModelScope.launch { WidgetStateStore.rebuildAndBroadcast(getApplication()) }
    refreshBuildsSilently()
  }

  fun removeTrackedRepo(repo: String) {
    val targetKey = GitHubArtifactFetcher.extractRepoSlug(repo)?.lowercase() ?: repo.lowercase()
    repository.preferences.update { cfg ->
      val next =
        cfg.trackedRepos.filterNot {
          (GitHubArtifactFetcher.extractRepoSlug(it)?.lowercase() ?: it.lowercase()) == targetKey
        }
      cfg.copy(
        repoUrl = next.firstOrNull() ?: "",
        trackedRepos = next,
      )
    }
    emitMessage("Removed repository")
    viewModelScope.launch { WidgetStateStore.rebuildAndBroadcast(getApplication()) }
  }

  fun setGithubToken(token: String) {
    val clean = GitHubArtifactFetcher.normalizeToken(token)
    repository.preferences.update { it.copy(githubToken = clean) }
    if (clean.isBlank()) {
      _tokenCheckResult.value = null
      emitMessage("GitHub token cleared")
    } else {
      emitMessage("GitHub token saved — verifying & syncing builds")
      verifyGithubToken(clean)
      refreshBuildsSilently()
    }
  }

  fun verifyGithubToken(tokenOverride: String? = null) {
    if (_isVerifyingToken.value) return
    val target = tokenOverride?.let { GitHubArtifactFetcher.normalizeToken(it) }
    viewModelScope.launch {
      _isVerifyingToken.value = true
      val res = repository.verifyToken(target)
      _tokenCheckResult.value = res
      _isVerifyingToken.value = false
      emitMessage(res.summary)
    }
  }

  fun refreshBuildsSilently() {
    if (_isSyncingArtifacts.value) return
    val cfg = config.value
    if (cfg.trackedRepos.isEmpty() && cfg.repoUrl.isBlank()) return
    viewModelScope.launch {
      _isSyncingArtifacts.value = true
      repository.syncGitHubBuilds()
      _isSyncingArtifacts.value = false
    }
  }

  fun syncGitHubArtifacts() {
    viewModelScope.launch {
      _isSyncingArtifacts.value = true
      val summary = repository.syncGitHubBuilds()
      _isSyncingArtifacts.value = false

      when {
        summary.autoDownloadedCount > 0 ->
          emitMessage("Build successful — auto-downloaded and ready to review")
        summary.newlyDetected > 0 ->
          emitMessage("${summary.newlyDetected} successful build(s) waiting for approval")
        summary.totalFound > 0 ->
          emitMessage("Synced live builds across tracked repos")
        summary.errorMessage != null -> emitMessage(summary.errorMessage)
        else -> emitMessage("No workflow runs or releases found")
      }
    }
  }

  fun downloadAndImportArtifact(artifact: GitHubArtifact) {
    val repoSlug = GitHubArtifactFetcher.extractRepoSlug(config.value.repoUrl) ?: config.value.repoUrl
    viewModelScope.launch {
      val ok =
        repository.downloadAndStageBuild(
          dlId = "gh_${artifact.id}_${artifact.version}",
          repoTitle = repoSlug,
          name = artifact.name,
          version = artifact.version,
          sourceType = artifact.sourceType,
          downloadUrl = artifact.downloadUrl,
          htmlUrl = artifact.htmlUrl,
          itemId = artifact.id.toString(),
          expectedSizeBytes = artifact.sizeInBytes,
          extractAfterDownload = true,
          approvalItem = null,
          autoTriggered = false,
        )
      if (!ok) {
        emitMessage(BuildPipelineBus.activeDownload.value?.errorMessage ?: "Download failed")
      }
    }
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
    viewModelScope.launch {
      val ok =
        repository.downloadAndStageBuild(
          dlId = "approval_${item.id}",
          repoTitle = item.title,
          name = item.assetName,
          version = item.version,
          sourceType = item.sourceType,
          downloadUrl = item.downloadUrl,
          htmlUrl = item.htmlUrl,
          itemId = item.id.toString(),
          expectedSizeBytes = item.sizeBytes,
          extractAfterDownload = true,
          approvalItem = item,
          autoTriggered = false,
        )
      if (!ok) {
        emitMessage(BuildPipelineBus.activeDownload.value?.errorMessage ?: "Download failed")
      }
    }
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
    viewModelScope.launch {
      val ok =
        repository.downloadAndStageBuild(
          dlId = "approval_${item.id}",
          repoTitle = item.title,
          name = item.assetName,
          version = item.version,
          sourceType = item.sourceType,
          downloadUrl = item.downloadUrl,
          htmlUrl = item.htmlUrl,
          itemId = item.id.toString(),
          expectedSizeBytes = item.sizeBytes,
          extractAfterDownload = false,
          approvalItem = item,
          autoTriggered = false,
        )
      if (!ok) {
        emitMessage(BuildPipelineBus.activeDownload.value?.errorMessage ?: "Download failed")
      }
    }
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
