package com.example.engine

import com.example.ui.DownloadProgressState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class BuildReadyPromptState(
  val approvalId: Long? = null,
  val archiveRecordId: Long? = null,
  val repoTitle: String,
  val assetName: String,
  val version: String,
  val savedFilePath: String,
  val extractedDirPath: String = "",
  val apkNamesSummary: String = "",
  val htmlUrl: String = "",
  val sizeBytes: Long = 0L,
  val autoDownloaded: Boolean = true,
  val isFailureFallback: Boolean = false,
  val failureReason: String? = null,
) {
  fun buildTermuxCommand(): String {
    val target =
      if (extractedDirPath.isNotBlank()) "$extractedDirPath/*.apk"
      else if (savedFilePath.isNotBlank()) savedFilePath
      else "/storage/emulated/0/Download/*.apk"
    return "termux-open \"$target\""
  }
}

/**
 * Shared in-process state bus connecting ArchiveWatcherService (background polling)
 * and WatcherViewModel (UI) for live download progress and Build Ready prompts.
 */
object BuildPipelineBus {
  private val _activeDownload = MutableStateFlow<DownloadProgressState?>(null)
  val activeDownload: StateFlow<DownloadProgressState?> = _activeDownload.asStateFlow()

  private val _downloadHistory = MutableStateFlow<List<DownloadProgressState>>(emptyList())
  val downloadHistory: StateFlow<List<DownloadProgressState>> = _downloadHistory.asStateFlow()

  private val _buildReadyPrompt = MutableStateFlow<BuildReadyPromptState?>(null)
  val buildReadyPrompt: StateFlow<BuildReadyPromptState?> = _buildReadyPrompt.asStateFlow()

  private val _githubArtifacts = MutableStateFlow<List<GitHubArtifact>>(emptyList())
  val githubArtifacts: StateFlow<List<GitHubArtifact>> = _githubArtifacts.asStateFlow()

  private val _workflowRuns = MutableStateFlow<List<GitHubWorkflowRun>>(emptyList())
  val workflowRuns: StateFlow<List<GitHubWorkflowRun>> = _workflowRuns.asStateFlow()

  private val _lastBuildsUpdatedAt = MutableStateFlow<Long?>(null)
  val lastBuildsUpdatedAt: StateFlow<Long?> = _lastBuildsUpdatedAt.asStateFlow()

  private val _lastSyncError = MutableStateFlow<String?>(null)
  val lastSyncError: StateFlow<String?> = _lastSyncError.asStateFlow()

  fun reportDownload(state: DownloadProgressState) {
    _activeDownload.value = state
    val rest = _downloadHistory.value.filterNot { it.id == state.id }
    _downloadHistory.value = (listOf(state) + rest).take(12)
  }

  fun dismissActiveDownload() {
    _activeDownload.value = null
  }

  fun clearDownloadHistory() {
    _downloadHistory.value = emptyList()
  }

  fun showBuildReadyPrompt(prompt: BuildReadyPromptState) {
    _buildReadyPrompt.value = prompt
  }

  fun dismissBuildReadyPrompt() {
    _buildReadyPrompt.value = null
  }

  fun updateGitHubSync(
    items: List<GitHubArtifact>,
    runs: List<GitHubWorkflowRun>,
    error: String?,
  ) {
    if (items.isNotEmpty() || error == null) {
      _githubArtifacts.value = items
    }
    if (runs.isNotEmpty() || error == null) {
      _workflowRuns.value = runs
    }
    _lastBuildsUpdatedAt.value = System.currentTimeMillis()
    _lastSyncError.value = error
  }
}
