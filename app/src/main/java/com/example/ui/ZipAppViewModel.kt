package com.example.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.engine.ExtractedFolderSummary
import com.example.engine.ExtractionResult
import com.example.engine.FormatUtils
import com.example.engine.ZipExtractionEngine
import com.example.widget.RepoWidgetItem
import com.example.widget.WidgetConfig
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
  data class Ready(val fileName: String, val result: ExtractionResult) : ExtractionStatus
  data class Error(val message: String) : ExtractionStatus
}

data class ZipUiState(
  val status: ExtractionStatus = ExtractionStatus.Idle,
  val safOutputTreeUri: String? = null,
  val safOutputLabel: String? = null,
  val extractedFolders: List<ExtractedFolderSummary> = emptyList(),
  val selectedFolderPath: String? = null,
  val isLoadingFolders: Boolean = false,
  val widgetConfig: WidgetConfig = WidgetConfig(),
  val widgetSnapshot: WidgetSnapshot = WidgetSnapshot(),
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

  private val _snackbarEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
  val snackbarEvents: SharedFlow<String> = _snackbarEvents.asSharedFlow()

  init {
    refreshFolders()
  }

  private fun loadInitialState(): ZipUiState {
    val savedTree = prefs.getString(KEY_SAF_TREE_URI, null)?.takeIf { it.isNotBlank() }
    val label = savedTree?.let { runCatching { FormatUtils.friendlyTreeLabel(Uri.parse(it)) }.getOrNull() }
    return ZipUiState(
      safOutputTreeUri = savedTree,
      safOutputLabel = label,
      widgetConfig = WidgetSyncEngine.loadConfig(appContext),
      widgetSnapshot = WidgetSyncEngine.loadSnapshot(appContext),
    )
  }

  fun refreshWidgetStateFromDisk() {
    _uiState.update {
      it.copy(
        widgetConfig = WidgetSyncEngine.loadConfig(appContext),
        widgetSnapshot = WidgetSyncEngine.loadSnapshot(appContext),
      )
    }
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
      refreshWidgetStateFromDisk()
      refreshWidgetBuilds()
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
      refreshWidgetStateFromDisk()
    }
    emitMessage("Removed $repoSlug")
  }

  fun saveAndVerifyToken(rawToken: String) {
    WidgetSyncEngine.saveToken(appContext, rawToken)
    refreshWidgetStateFromDisk()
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

  fun setWidgetNotificationsEnabled(enabled: Boolean) {
    WidgetSyncEngine.saveNotificationsEnabled(appContext, enabled)
    refreshWidgetStateFromDisk()
  }

  fun refreshWidgetBuilds() {
    if (_uiState.value.widgetConfig.trackedRepos.isEmpty()) {
      emitMessage("Add a GitHub repo first")
      return
    }
    viewModelScope.launch {
      _uiState.update { it.copy(widgetSnapshot = it.widgetSnapshot.copy(isSyncing = true)) }
      val snap = WidgetSyncEngine.syncAllRepos(appContext)
      _uiState.update { it.copy(widgetSnapshot = snap) }
      snap.lastError?.let { emitMessage(it) }
        ?: emitMessage("Widget updated · ${snap.summaryText}")
    }
  }

  fun downloadWidgetRepo(repoSlug: String) {
    viewModelScope.launch {
      emitMessage("Downloading $repoSlug…")
      val ok = WidgetSyncEngine.downloadAndExtractRepo(appContext, repoSlug)
      refreshWidgetStateFromDisk()
      refreshFolders()
      emitMessage(if (ok) "$repoSlug extracted and ready" else "Download failed for $repoSlug")
    }
  }

  fun downloadAllReadyRepos() {
    val ready =
      _uiState.value.widgetSnapshot.repos.filter {
        it.stage == WidgetRepoStage.READY && it.downloadUrl.isNotBlank()
      }
    if (ready.isEmpty()) {
      emitMessage("No ready builds to download")
      return
    }
    WidgetSyncService.start(appContext, WidgetSyncService.ACTION_DOWNLOAD_ALL)
    emitMessage("Downloading ${ready.size} ready build(s) in background…")
  }

  fun focusExtractedFolder(folderPath: String) {
    viewModelScope.launch {
      refreshFolders()
      _uiState.update { it.copy(selectedFolderPath = folderPath) }
    }
  }

  fun emitMessage(message: String) {
    _snackbarEvents.tryEmit(message)
  }

  fun refreshFolders() {
    viewModelScope.launch {
      _uiState.update { it.copy(isLoadingFolders = true) }
      val folders = runCatching { engine.listExtractedFolders() }.getOrDefault(emptyList())
      _uiState.update { state ->
        val stillSelected = state.selectedFolderPath?.takeIf { path -> folders.any { it.folderPath == path } }
        state.copy(
          extractedFolders = folders,
          selectedFolderPath = stillSelected ?: folders.firstOrNull()?.folderPath,
          isLoadingFolders = false,
        )
      }
    }
  }

  fun setOutputTree(uri: Uri?) {
    if (uri == null) {
      prefs.edit().remove(KEY_SAF_TREE_URI).apply()
      _uiState.update { it.copy(safOutputTreeUri = null, safOutputLabel = null) }
      emitMessage("Output folder cleared — extracting to app storage")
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
    emitMessage("APKs will also copy to $label")
  }

  fun extractZip(uri: Uri) {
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
        )
      }.onSuccess { result ->
        _uiState.update {
          it.copy(
            status = ExtractionStatus.Ready(fileName, result),
            selectedFolderPath = result.extractedDirPath,
          )
        }
        val apkMsg =
          if (result.apkArtifacts.isNotEmpty()) "${result.apkArtifacts.size} APK(s) ready"
          else "${result.extractedFileCount} file(s) extracted"
        val mirrorMsg = if (result.mirroredToSaf) " · copied to folder" else ""
        emitMessage("$apkMsg$mirrorMsg")
        refreshFolders()
      }.onFailure { err ->
        val msg = err.message?.takeIf { it.isNotBlank() } ?: "Could not extract ZIP archive"
        _uiState.update { it.copy(status = ExtractionStatus.Error(msg)) }
        emitMessage(msg)
      }
    }
  }

  fun selectFolder(folderPath: String) {
    _uiState.update { it.copy(selectedFolderPath = folderPath) }
  }

  fun deleteFolder(folder: ExtractedFolderSummary) {
    viewModelScope.launch {
      val deleted = engine.deleteExtractedFolder(folder.folderPath)
      if (deleted) {
        _uiState.update { state ->
          val nextStatus =
            if (state.status is ExtractionStatus.Ready &&
              state.status.result.extractedDirPath == folder.folderPath
            ) {
              ExtractionStatus.Idle
            } else {
              state.status
            }
          state.copy(
            status = nextStatus,
            selectedFolderPath = state.selectedFolderPath?.takeIf { it != folder.folderPath },
          )
        }
        emitMessage("Deleted ${folder.folderName}")
        refreshFolders()
      } else {
        emitMessage("Could not delete ${folder.folderName}")
      }
    }
  }

  fun saveFileToOutputFolder(file: File) {
    val treeUriStr = _uiState.value.safOutputTreeUri
    if (treeUriStr.isNullOrBlank()) {
      emitMessage("Pick an Output Folder first")
      return
    }
    viewModelScope.launch {
      val ok =
        runCatching { engine.mirrorSingleFileToSafFolder(Uri.parse(treeUriStr), file) }
          .getOrDefault(false)
      emitMessage(
        if (ok) "Saved ${file.name} to ${_uiState.value.safOutputLabel ?: "Output Folder"}"
        else "Could not save ${file.name} to selected folder",
      )
    }
  }

  fun buildTermuxCommand(filePath: String): String {
    val escaped = filePath.replace("\"", "\\\"")
    return "termux-open \"$escaped\""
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
