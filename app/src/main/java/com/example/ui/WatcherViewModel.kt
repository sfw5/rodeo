package com.example.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.ArchiveRecord
import com.example.data.ArchiveRepository
import com.example.data.ArchiveStatus
import com.example.data.ScriptEntry
import com.example.data.WatcherConfig
import com.example.data.WatcherLog
import com.example.engine.FormatUtils
import com.example.engine.GitHubArtifact
import com.example.engine.GitHubArtifactFetcher
import com.example.service.ServiceRuntimeState
import com.example.service.WatcherServiceController
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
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
  val artifactName: String,
  val progress: Float, // 0f to 1f
  val downloadedBytes: Long,
  val totalBytes: Long,
  val isComplete: Boolean,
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

  private val _githubArtifacts = MutableStateFlow<List<GitHubArtifact>>(emptyList())
  val githubArtifacts: StateFlow<List<GitHubArtifact>> = _githubArtifacts.asStateFlow()

  private val _isSyncingArtifacts = MutableStateFlow(false)
  val isSyncingArtifacts: StateFlow<Boolean> = _isSyncingArtifacts.asStateFlow()

  private val _activeDownload = MutableStateFlow<DownloadProgressState?>(null)
  val activeDownload: StateFlow<DownloadProgressState?> = _activeDownload.asStateFlow()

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
    emitMessage("Scanning folders for .zip archives…")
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
      it.copy(watchFolderUri = null, watchFolderLabel = "App Watch Inbox")
    }
    emitMessage("Reverted to App Watch Inbox")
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
    emitMessage("Centralized mirror set to: $label")
  }

  fun setUseAppCentralFolder(useApp: Boolean) {
    repository.preferences.update {
      it.copy(
        useAppCentralFolder = useApp,
        outputFolderLabel =
          if (useApp) "Centralized App Storage"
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

  fun syncGitHubArtifacts() {
    val url = config.value.repoUrl
    if (url.isBlank()) {
      emitMessage("Enter a GitHub repository URL first")
      return
    }
    viewModelScope.launch {
      _isSyncingArtifacts.value = true
      emitMessage("Checking GitHub Actions builds & artifacts…")
      val arts = artifactFetcher.fetchLatestArtifacts(url)
      _githubArtifacts.value = arts
      _isSyncingArtifacts.value = false
      emitMessage(if (arts.isNotEmpty()) "Found ${arts.size} online build(s)" else "No active builds found")
    }
  }

  fun downloadAndImportArtifact(artifact: GitHubArtifact) {
    val url = config.value.repoUrl
    viewModelScope.launch {
      _activeDownload.value = DownloadProgressState(
        artifactName = artifact.name,
        progress = 0f,
        downloadedBytes = 0L,
        totalBytes = artifact.sizeInBytes.coerceAtLeast(1L),
        isComplete = false,
      )

      val file =
        artifactFetcher.downloadAndImportArtifactWithProgress(artifact, url, repository.extractionEngine) { progress, downloaded, total ->
          _activeDownload.value = DownloadProgressState(
            artifactName = artifact.name,
            progress = progress,
            downloadedBytes = downloaded,
            totalBytes = total,
            isComplete = progress >= 1f,
          )
        }

      if (file != null) {
        emitMessage("Download finished — extracting & staging…")
        repository.importZipFromUri(Uri.fromFile(file))
      } else {
        _activeDownload.value = null
        emitMessage("Failed to download artifact")
      }
    }
  }

  fun importZip(uri: Uri) {
    viewModelScope.launch {
      _isBusyImporting.value = true
      val ok = repository.importZipFromUri(uri)
      _isBusyImporting.value = false
      emitMessage(
        if (ok) "ZIP archive extracted and staged" else "Could not extract archive — check logs"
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
