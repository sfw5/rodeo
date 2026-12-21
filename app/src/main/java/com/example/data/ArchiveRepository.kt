package com.example.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.example.engine.BuildPipelineBus
import com.example.engine.BuildReadyPromptState
import com.example.engine.DiscoveredZip
import com.example.engine.FolderScanner
import com.example.engine.FormatUtils
import com.example.engine.GitHubArtifactFetcher
import com.example.engine.NotificationHelper
import com.example.engine.ZipExtractionEngine
import com.example.ui.DownloadProgressState
import com.example.widget.WidgetStateStore
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ScanSummary(
  val discoveredCount: Int,
  val extractedCount: Int,
  val skippedCount: Int,
  val errorCount: Int,
)

data class GitHubSyncSummary(
  val totalFound: Int,
  val newlyDetected: Int,
  val autoDownloadedCount: Int,
  val errorMessage: String? = null,
)

class ArchiveRepository(private val context: Context) {
  private val db = AppDatabase.getInstance(context)
  private val dao = db.watcherDao()
  val preferences = WatcherPreferences(context)
  val extractionEngine = ZipExtractionEngine(context)
  val scanner = FolderScanner(context, extractionEngine)
  val notifications = NotificationHelper(context)
  val artifactFetcher = GitHubArtifactFetcher(context)

  val archives: Flow<List<ArchiveRecord>> = dao.observeArchives()
  val logs: Flow<List<WatcherLog>> = dao.observeLogs()
  val scripts: Flow<List<ScriptEntry>> = dao.observeScripts()
  val approvals: Flow<List<PendingApproval>> = dao.observeApprovals()
  val config: StateFlow<WatcherConfig> = preferences.config

  fun observeArchiveById(id: Long): Flow<ArchiveRecord?> = dao.observeArchiveById(id)

  suspend fun findApprovalById(id: Long): PendingApproval? = dao.findApprovalById(id)

  suspend fun verifyToken(tokenOverride: String? = null): com.example.engine.TokenVerificationResult {
    val cfg = preferences.config.value
    val targetToken = tokenOverride ?: cfg.githubToken
    val repos =
      (cfg.trackedRepos + listOf(cfg.repoUrl))
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .distinct()
    return artifactFetcher.verifyTokenAndRepos(targetToken, repos)
  }

  suspend fun log(level: String, tag: String, message: String) {
    dao.insertLog(WatcherLog(level = level, tag = tag, message = message))
  }

  suspend fun scanAndProcess(onProgress: (String) -> Unit = {}): ScanSummary {
    val cfg = preferences.config.value
    val treeUri = cfg.watchFolderUri?.let { Uri.parse(it) }
    val safOutUri =
      if (!cfg.useAppCentralFolder) cfg.outputFolderUri?.let { Uri.parse(it) } else null

    onProgress("Scanning folders…")
    val discovered = scanner.scanForZipFiles(treeUri, cfg.watchFolderLabel)
    preferences.update { it.copy(lastScanAt = System.currentTimeMillis()) }

    if (discovered.isEmpty()) {
      log("INFO", "SCAN", "No .zip archives found across active watch folders")
      return ScanSummary(0, 0, 0, 0)
    }

    var extracted = 0
    var skipped = 0
    var errors = 0

    for (zip in discovered) {
      val existingStaged =
        dao.findArchive(zip.fileName, zip.sizeBytes, ArchiveStatus.STAGED.name)
      if (existingStaged != null) {
        skipped++
        continue
      }

      if (!cfg.autoExtract) {
        val existingDetected =
          dao.findArchive(zip.fileName, zip.sizeBytes, ArchiveStatus.DETECTED.name)
        if (existingDetected == null) {
          dao.insertArchive(
            ArchiveRecord(
              zipFileName = zip.fileName,
              zipUri = zip.uri.toString(),
              zipSizeBytes = zip.sizeBytes,
              sha256 = "",
              extractedPath = "",
              apkCount = 0,
              apkNamesCsv = "",
              apkDetailsJson = "",
              extractedFileCount = 0,
              totalExtractedBytes = 0L,
              status = ArchiveStatus.DETECTED.name,
              sourceLabel = zip.sourceLabel,
              detectedAt = System.currentTimeMillis(),
            )
          )
          enqueuePendingApprovalIfNew(
            PendingApproval(
              dedupKey = "local_zip:${zip.fileName}:${zip.sizeBytes}",
              title = zip.sourceLabel,
              assetName = zip.fileName,
              version = "local archive",
              sourceType = "local_zip",
              localUri = zip.uri.toString(),
              sizeBytes = zip.sizeBytes,
            )
          )
          log("INFO", "DETECT", "Queued ${zip.fileName} for approval (auto-extract disabled)")
        }
        skipped++
        continue
      }

      val staged = processSingleZip(zip, safOutUri, cfg, onProgress)
      if (staged != null) extracted++ else errors++
    }

    return ScanSummary(discovered.size, extracted, skipped, errors)
  }

  suspend fun syncGitHubBuilds(onStatus: (String) -> Unit = {}): GitHubSyncSummary {
    cleanupDuplicateApprovals()
    val cfg = preferences.config.value
    val repos =
      (cfg.trackedRepos + listOf(cfg.repoUrl))
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .distinctBy { GitHubArtifactFetcher.extractRepoSlug(it)?.lowercase() ?: it.lowercase() }

    if (repos.isEmpty()) {
      return GitHubSyncSummary(0, 0, 0, "Add at least one GitHub repository first")
    }

    onStatus("Checking ${repos.size} GitHub repo(s)…")
    val allArtifacts = mutableListOf<com.example.engine.GitHubArtifact>()
    val allRuns = mutableListOf<com.example.engine.GitHubWorkflowRun>()
    val errors = mutableListOf<String>()

    for (repoUrl in repos) {
      val result = artifactFetcher.fetchLatestBuilds(repoUrl, cfg.githubToken)
      allArtifacts.addAll(result.items)
      allRuns.addAll(result.runs)
      result.errorMessage?.let { errors.add(it) }
    }

    val sortedArtifacts = allArtifacts.sortedByDescending { it.createdAt }
    val sortedRuns = allRuns.sortedByDescending { it.updatedAt }
    val errorSummary =
      if (errors.isNotEmpty()) errors.distinct().joinToString(" • ") else null

    BuildPipelineBus.updateGitHubSync(sortedArtifacts, sortedRuns, errorSummary)
    WidgetStateStore.rebuildAndBroadcast(context)

    if (sortedArtifacts.isEmpty() && sortedRuns.isEmpty()) {
      errorSummary?.let { log("ERROR", "SYNC", it) }
      return GitHubSyncSummary(0, 0, 0, errorSummary)
    } else if (errorSummary != null) {
      log("WARN", "SYNC", errorSummary)
    }

    val newlyAdded = mutableListOf<PendingApproval>()

    // Keep only the newest successful build per (repo, sourceType, artifactName)
    // so historical CI runs don't flood the Waiting on Approval queue with duplicate artifacts.
    val latestSuccessfulArtifacts =
      sortedArtifacts
        .filter { art ->
          art.sourceType == "release" ||
            art.workflowConclusion.equals("success", ignoreCase = true) ||
            art.workflowConclusion.isBlank()
        }
        .distinctBy { art ->
          val repoKey =
            (art.repoSlug.ifBlank { GitHubArtifactFetcher.extractRepoSlug(cfg.repoUrl) ?: cfg.repoUrl })
              .trim()
              .lowercase()
          "$repoKey|${art.sourceType.trim().lowercase()}|${art.name.trim().lowercase()}"
        }

    for (art in latestSuccessfulArtifacts) {
      val repoLabel = art.repoSlug.ifBlank { GitHubArtifactFetcher.extractRepoSlug(cfg.repoUrl) ?: cfg.repoUrl }
      val candidate =
        PendingApproval(
          dedupKey = art.dedupKey,
          title = repoLabel,
          assetName = art.name,
          version = art.version,
          sourceType = art.sourceType,
          downloadUrl = art.downloadUrl,
          sizeBytes = art.sizeInBytes,
          branch = art.branch,
          commitSha = art.commitSha,
          htmlUrl = art.htmlUrl,
        )
      val insertedId = enqueuePendingApprovalReturningId(candidate)
      if (insertedId != null) {
        val savedItem = candidate.copy(id = insertedId)
        newlyAdded.add(savedItem)
        log("SUCCESS", "BUILD", "Build successful [$repoLabel]: ${art.name} (${art.version})")
        if (cfg.notificationsEnabled) {
          notifications.showBuildSuccessfulNotification(
            approvalId = insertedId,
            archiveRecordId = null,
            repoTitle = repoLabel,
            assetName = art.name,
            version = art.version,
            sizeBytes = art.sizeInBytes,
            statusSummary =
              if (cfg.autoDownloadBuilds) "Auto-downloading into downloaded_zips…"
              else "Waiting on approval in Watcher",
          )
        }
      }
    }

    var autoDownloaded = 0
    if (cfg.autoDownloadBuilds && newlyAdded.isNotEmpty()) {
      for (newest in newlyAdded) {
        onStatus("Auto-downloading ${newest.assetName}…")
        val ok =
          downloadAndStageBuild(
            dlId = "auto_${newest.id}",
            repoTitle = newest.title,
            name = newest.assetName,
            version = newest.version,
            sourceType = newest.sourceType,
            downloadUrl = newest.downloadUrl,
            htmlUrl = newest.htmlUrl,
            itemId = newest.id.toString(),
            expectedSizeBytes = newest.sizeBytes,
            extractAfterDownload = cfg.autoExtract,
            approvalItem = newest,
            autoTriggered = true,
          )
        if (ok) autoDownloaded++
      }
    }

    if (newlyAdded.isNotEmpty()) {
      log(
        "INFO",
        "SYNC",
        "Detected ${newlyAdded.size} successful build(s) across ${repos.size} repo(s), auto-downloaded $autoDownloaded",
      )
    }

    WidgetStateStore.rebuildAndBroadcast(context)

    return GitHubSyncSummary(
      totalFound = sortedArtifacts.size + sortedRuns.size,
      newlyDetected = newlyAdded.size,
      autoDownloadedCount = autoDownloaded,
      errorMessage = errorSummary,
    )
  }

  suspend fun downloadAndStageBuild(
    dlId: String,
    repoTitle: String,
    name: String,
    version: String,
    sourceType: String,
    downloadUrl: String,
    htmlUrl: String,
    itemId: String,
    expectedSizeBytes: Long,
    extractAfterDownload: Boolean,
    approvalItem: PendingApproval?,
    autoTriggered: Boolean,
  ): Boolean {
    val cfg = preferences.config.value
    val resolvedSlug = GitHubArtifactFetcher.extractRepoSlug(repoTitle) ?: repoTitle
    val initial =
      DownloadProgressState(
        id = dlId,
        repoSlug = resolvedSlug,
        artifactName = name,
        version = version,
        sourceType = sourceType,
        progress = 0f,
        downloadedBytes = 0L,
        totalBytes = expectedSizeBytes.coerceAtLeast(1L),
        isComplete = false,
        statusLabel =
          if (autoTriggered) "Auto-downloading build…"
          else if (extractAfterDownload) "Downloading to stage…"
          else "Downloading zip…",
      )
    BuildPipelineBus.reportDownload(initial)
    WidgetStateStore.rebuildAndBroadcast(context)

    val dlResult =
      artifactFetcher.downloadArtifactWithProgress(
        downloadUrl = downloadUrl,
        assetName = name,
        sourceType = sourceType,
        itemId = itemId,
        fallbackSizeBytes = expectedSizeBytes,
        token = cfg.githubToken,
        extractionEngine = extractionEngine,
      ) { progress, downloaded, total ->
        BuildPipelineBus.reportDownload(
          initial.copy(
            progress = progress,
            downloadedBytes = downloaded,
            totalBytes = total,
            isComplete = false,
            statusLabel = if (progress >= 1f) "Saved to downloaded_zips" else "Downloading…",
            updatedAt = System.currentTimeMillis(),
          )
        )
        WidgetStateStore.requestThrottledDownloadBroadcast(context)
      }

    val file = dlResult.file
    if (file == null) {
      val err = dlResult.errorMessage ?: "Download failed"
      BuildPipelineBus.reportDownload(
        initial.copy(
          isComplete = false,
          isFailed = true,
          statusLabel = "Failed",
          errorMessage = err,
          updatedAt = System.currentTimeMillis(),
        )
      )
      WidgetStateStore.rebuildAndBroadcast(context)
      if (approvalItem != null) {
        updateApprovalStatus(approvalItem, ApprovalStatus.FAILED, err)
      }
      log("ERROR", "DOWNLOAD", "$name ($version): $err")
      if (cfg.manualInstallOnFailure) {
        val prompt =
          BuildReadyPromptState(
            approvalId = approvalItem?.id,
            archiveRecordId = null,
            repoTitle = repoTitle,
            assetName = name,
            version = version,
            savedFilePath = "",
            extractedDirPath = "",
            apkNamesSummary = "",
            htmlUrl = htmlUrl,
            sizeBytes = expectedSizeBytes,
            autoDownloaded = autoTriggered,
            isFailureFallback = true,
            failureReason = "Automatic download failed: $err",
          )
        BuildPipelineBus.showBuildReadyPrompt(prompt)
        if (cfg.notificationsEnabled) {
          notifications.showAutoInstallFailedNotification(
            approvalId = approvalItem?.id,
            archiveRecordId = null,
            repoTitle = repoTitle,
            assetName = name,
            version = version,
            failureReason = err,
          )
        }
      }
      return false
    }

    val savedPath = file.absolutePath
    val isZip = file.name.lowercase().endsWith(".zip")
    if (extractAfterDownload && isZip) {
      BuildPipelineBus.reportDownload(
        initial.copy(
          progress = 1f,
          downloadedBytes = file.length(),
          totalBytes = maxOf(file.length(), 1L),
          isComplete = false,
          statusLabel = "Extracting to extracted_apks…",
          updatedAt = System.currentTimeMillis(),
        )
      )

      val safOutUri =
        if (!cfg.useAppCentralFolder) cfg.outputFolderUri?.let { Uri.parse(it) } else null
      val stagedRecord =
        processSingleZip(
          zip =
            DiscoveredZip(
              uri = Uri.fromFile(file),
              fileName = file.name,
              sizeBytes = file.length(),
              lastModified = file.lastModified(),
              sourceLabel = "$repoTitle ($version)",
            ),
          safOutUri = safOutUri,
          cfg = cfg,
          onProgress = {},
        )

      if (stagedRecord != null) {
        BuildPipelineBus.reportDownload(
          initial.copy(
            progress = 1f,
            downloadedBytes = file.length(),
            totalBytes = maxOf(file.length(), 1L),
            isComplete = true,
            statusLabel = "Ready · Extracted & Staged",
            updatedAt = System.currentTimeMillis(),
          )
        )
        if (approvalItem != null) {
          updateApprovalStatus(approvalItem.copy(localUri = savedPath), ApprovalStatus.APPROVED)
        }
        val prompt =
          BuildReadyPromptState(
            approvalId = approvalItem?.id,
            archiveRecordId = stagedRecord.id,
            repoTitle = repoTitle,
            assetName = name,
            version = version,
            savedFilePath = savedPath,
            extractedDirPath = stagedRecord.extractedPath,
            apkNamesSummary = stagedRecord.apkNamesCsv,
            htmlUrl = htmlUrl,
            sizeBytes = file.length(),
            autoDownloaded = autoTriggered,
          )
        BuildPipelineBus.showBuildReadyPrompt(prompt)

        if (cfg.notificationsEnabled) {
          notifications.showBuildSuccessfulNotification(
            approvalId = approvalItem?.id ?: stagedRecord.id,
            archiveRecordId = stagedRecord.id,
            repoTitle = repoTitle,
            assetName = name,
            version = version,
            sizeBytes = file.length(),
            statusSummary = "Downloaded & staged (${stagedRecord.apkCount} APK) — tap to review",
          )
        }
        WidgetStateStore.rebuildAndBroadcast(context)
        return true
      } else {
        val err = "Downloaded, but extraction failed — check logs"
        BuildPipelineBus.reportDownload(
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
          updateApprovalStatus(approvalItem.copy(localUri = savedPath), ApprovalStatus.FAILED, err)
        }
        if (cfg.manualInstallOnFailure) {
          val prompt =
            BuildReadyPromptState(
              approvalId = approvalItem?.id,
              archiveRecordId = null,
              repoTitle = repoTitle,
              assetName = name,
              version = version,
              savedFilePath = savedPath,
              extractedDirPath = "",
              apkNamesSummary = "",
              htmlUrl = htmlUrl,
              sizeBytes = file.length(),
              autoDownloaded = autoTriggered,
              isFailureFallback = true,
              failureReason = "Automatic extraction failed. Zip archive is saved for manual inspection/install.",
            )
          BuildPipelineBus.showBuildReadyPrompt(prompt)
          if (cfg.notificationsEnabled) {
            notifications.showAutoInstallFailedNotification(
              approvalId = approvalItem?.id,
              archiveRecordId = null,
              repoTitle = repoTitle,
              assetName = name,
              version = version,
              failureReason = "Extraction failed; archive preserved",
            )
          }
        }
        return false
      }
    } else {
      BuildPipelineBus.reportDownload(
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
        updateApprovalStatus(
          approvalItem.copy(localUri = savedPath),
          if (extractAfterDownload) ApprovalStatus.APPROVED else ApprovalStatus.DOWNLOAD_ONLY,
        )
      }
      log("SUCCESS", "DOWNLOAD", "Saved ${file.name} ($version) to downloaded_zips")

      val prompt =
        BuildReadyPromptState(
          approvalId = approvalItem?.id,
          archiveRecordId = null,
          repoTitle = repoTitle,
          assetName = name,
          version = version,
          savedFilePath = savedPath,
          extractedDirPath = "",
          apkNamesSummary = if (file.name.lowercase().endsWith(".apk")) file.name else "",
          htmlUrl = htmlUrl,
          sizeBytes = file.length(),
          autoDownloaded = autoTriggered,
        )
      BuildPipelineBus.showBuildReadyPrompt(prompt)

      if (cfg.notificationsEnabled) {
        notifications.showBuildSuccessfulNotification(
          approvalId = approvalItem?.id ?: System.currentTimeMillis(),
          archiveRecordId = null,
          repoTitle = repoTitle,
          assetName = name,
          version = version,
          sizeBytes = file.length(),
          statusSummary = "Downloaded to downloaded_zips — tap to review",
        )
      }
      WidgetStateStore.rebuildAndBroadcast(context)
      return true
    }
  }

  private suspend fun processSingleZip(
    zip: DiscoveredZip,
    safOutUri: Uri?,
    cfg: WatcherConfig,
    onProgress: (String) -> Unit,
  ): ArchiveRecord? {
    onProgress("Extracting ${zip.fileName}…")
    val now = System.currentTimeMillis()
    val recordId =
      dao.insertArchive(
        ArchiveRecord(
          zipFileName = zip.fileName,
          zipUri = zip.uri.toString(),
          zipSizeBytes = zip.sizeBytes,
          sha256 = "",
          extractedPath = "",
          apkCount = 0,
          apkNamesCsv = "",
          apkDetailsJson = "",
          extractedFileCount = 0,
          totalExtractedBytes = 0L,
          status = ArchiveStatus.EXTRACTING.name,
          sourceLabel = zip.sourceLabel,
          detectedAt = now,
        )
      )

    return try {
      val result =
        extractionEngine.extractArchive(
          sourceUri = zip.uri,
          zipFileName = zip.fileName,
          maxExtractSizeMb = cfg.maxExtractSizeMb,
          safOutputTreeUri = safOutUri,
        )

      val apkNames = result.apkArtifacts.joinToString(", ") { it.fileName }
      val notifSent =
        if (cfg.notificationsEnabled) {
          notifications.showArchiveStagedNotification(
            recordId = recordId,
            zipName = zip.fileName,
            apkCount = result.apkArtifacts.size,
            apkNamesSummary = apkNames,
            sha256 = result.sha256,
            centralFolderLabel =
              if (result.mirroredToSaf) cfg.outputFolderLabel else "Extracted APKs (extracted_apks)",
          )
        } else {
          false
        }

      val completed =
        ArchiveRecord(
          id = recordId,
          zipFileName = zip.fileName,
          zipUri = zip.uri.toString(),
          zipSizeBytes = zip.sizeBytes,
          sha256 = result.sha256,
          extractedPath = result.extractedDirPath,
          apkCount = result.apkArtifacts.size,
          apkNamesCsv = apkNames,
          apkDetailsJson = FormatUtils.encodeApkInfos(result.apkArtifacts),
          extractedFileCount = result.extractedFileCount,
          totalExtractedBytes = result.totalExtractedBytes,
          status = ArchiveStatus.STAGED.name,
          sourceLabel = zip.sourceLabel,
          detectedAt = now,
          completedAt = System.currentTimeMillis(),
          notificationSent = notifSent,
        )
      dao.updateArchive(completed)
      log(
        "SUCCESS",
        "STAGE",
        "Extracted ${zip.fileName} (${result.extractedFileCount} files, ${result.apkArtifacts.size} APK(s))",
      )
      completed
    } catch (e: Exception) {
      val message = e.message ?: "Extraction failed"
      dao.updateArchive(
        ArchiveRecord(
          id = recordId,
          zipFileName = zip.fileName,
          zipUri = zip.uri.toString(),
          zipSizeBytes = zip.sizeBytes,
          sha256 = "",
          extractedPath = "",
          apkCount = 0,
          apkNamesCsv = "",
          apkDetailsJson = "",
          extractedFileCount = 0,
          totalExtractedBytes = 0L,
          status = ArchiveStatus.ERROR.name,
          errorMessage = message,
          sourceLabel = zip.sourceLabel,
          detectedAt = now,
          completedAt = System.currentTimeMillis(),
        )
      )
      log("ERROR", "EXTRACT", "${zip.fileName}: $message")
      null
    }
  }

  suspend fun retryExtraction(record: ArchiveRecord): Boolean {
    val cfg = preferences.config.value
    val safOutUri =
      if (!cfg.useAppCentralFolder) cfg.outputFolderUri?.let { Uri.parse(it) } else null
    dao.deleteArchiveById(record.id)
    return processSingleZip(
      zip =
        DiscoveredZip(
          uri = Uri.parse(record.zipUri),
          fileName = record.zipFileName,
          sizeBytes = record.zipSizeBytes,
          lastModified = System.currentTimeMillis(),
          sourceLabel = record.sourceLabel,
        ),
      safOutUri = safOutUri,
      cfg = cfg,
      onProgress = {},
    ) != null
  }

  suspend fun importZipFromUri(uri: Uri): Boolean {
    return try {
      val displayName = queryDisplayName(uri) ?: "imported_${System.currentTimeMillis()}.zip"
      val copied = extractionEngine.copyImportedZipToInbox(uri, displayName)
      log("INFO", "IMPORT", "Added ${copied.name} to downloaded_zips")
      val cfg = preferences.config.value
      val safOutUri =
        if (!cfg.useAppCentralFolder) cfg.outputFolderUri?.let { Uri.parse(it) } else null
      processSingleZip(
        zip =
          DiscoveredZip(
            uri = Uri.fromFile(copied),
            fileName = copied.name,
            sizeBytes = copied.length(),
            lastModified = copied.lastModified(),
            sourceLabel = "Imported ZIP",
          ),
        safOutUri = safOutUri,
        cfg = cfg,
        onProgress = {},
      ) != null
    } catch (e: Exception) {
      log("ERROR", "IMPORT", e.message ?: "Failed to import archive")
      false
    }
  }

  suspend fun deleteArchive(record: ArchiveRecord) {
    if (record.extractedPath.isNotBlank()) {
      runCatching { File(record.extractedPath).deleteRecursively() }
    }
    dao.deleteArchiveById(record.id)
    log("INFO", "CLEAN", "Removed record for ${record.zipFileName}")
    WidgetStateStore.rebuildAndBroadcast(context)
  }

  suspend fun clearAllArchives() {
    runCatching { extractionEngine.getCentralOutputDir().deleteRecursively() }
    dao.clearArchives()
    log("INFO", "CLEAN", "Cleared all archive history and staged outputs")
    WidgetStateStore.rebuildAndBroadcast(context)
  }

  suspend fun clearAllLogs() {
    dao.clearLogs()
  }

  suspend fun saveScript(entry: ScriptEntry) {
    if (entry.id == 0L) {
      dao.insertScript(entry.copy(updatedAt = System.currentTimeMillis()))
      log("INFO", "SCRIPT", "Saved script '${entry.name}'")
    } else {
      dao.updateScript(entry.copy(updatedAt = System.currentTimeMillis()))
      log("INFO", "SCRIPT", "Updated script '${entry.name}'")
    }
  }

  suspend fun deleteScript(id: Long) {
    dao.deleteScriptById(id)
    log("INFO", "SCRIPT", "Deleted script configuration")
  }

  suspend fun enqueuePendingApprovalIfNew(item: PendingApproval): Boolean =
    enqueuePendingApprovalReturningId(item) != null

  suspend fun enqueuePendingApprovalReturningId(item: PendingApproval): Long? =
    approvalMutex.withLock {
      val existingAll = dao.getAllApprovals()
      val alreadyExists =
        existingAll.any { existing -> isSameApprovalBuild(existing, item) }
      if (alreadyExists) return@withLock null

      // When a newer GitHub artifact or release arrives for the same (repo, assetName, sourceType),
      // supersede older PENDING entries so only the newest build waits on approval.
      if (item.sourceType == "artifact" || item.sourceType == "release") {
        val supersededPendingIds =
          existingAll
            .filter { existing ->
              existing.status == ApprovalStatus.PENDING.name &&
                isSameArtifactTrack(existing, item)
            }
            .map { it.id }
        if (supersededPendingIds.isNotEmpty()) {
          supersededPendingIds.chunked(500).forEach { dao.deleteApprovalsByIds(it) }
        }
      }

      dao.insertApproval(item)
    }

  suspend fun cleanupDuplicateApprovals(): Int =
    approvalMutex.withLock {
      val all = dao.getAllApprovals()
      val duplicateIds = findDuplicateApprovalIds(all)
      if (duplicateIds.isNotEmpty()) {
        duplicateIds.chunked(500).forEach { dao.deleteApprovalsByIds(it) }
      }
      duplicateIds.size
    }

  suspend fun updateApprovalStatus(
    item: PendingApproval,
    status: ApprovalStatus,
    errorMessage: String? = null,
  ) {
    dao.updateApproval(
      item.copy(
        status = status.name,
        errorMessage = errorMessage,
        resolvedAt = if (status == ApprovalStatus.PENDING) null else System.currentTimeMillis(),
      )
    )
  }

  suspend fun deleteApproval(id: Long) {
    dao.deleteApprovalById(id)
  }

  suspend fun clearResolvedApprovals() {
    dao.clearResolvedApprovals()
    log("INFO", "CLEAN", "Cleared resolved approval notifications")
  }

  suspend fun loadStarterTemplate() {
    val existingRef =
      ScriptEntry(
        name = "watch_and_stage.sh",
        repoReference = "gh-android-watcher/scripts/watch_and_stage.sh",
        triggerEvent = "on_zip_detected",
        content =
          """
          # Reference pipeline template (documentation / dry-run only)
          # Paste your actual gh-android-watcher script contents here.
          #
          # Expected stages:
          # 1. Watch target directory for incoming *.zip archives
          # 2. Extract safely to centralized staging directory
          # 3. Verify SHA-256 checksum and inspect APK metadata
          # 4. Dispatch local staged-ready notification
          WATCH_DIR="${'$'}{1:-./downloaded_zips}"
          STAGE_DIR="${'$'}{2:-./extracted_apks}"
          echo "[stage] watching ${'$'}WATCH_DIR -> ${'$'}STAGE_DIR"
          """.trimIndent(),
        isEnabled = true,
      )
    dao.insertScript(existingRef)
    log("INFO", "SCRIPT", "Loaded starter reference template")
  }

  private fun queryDisplayName(uri: Uri): String? {
    return runCatching {
      context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { cursor ->
          if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()
  }

  companion object {
    private val approvalMutex = Mutex()

    private fun normalizeRepoKey(title: String): String =
      (GitHubArtifactFetcher.extractRepoSlug(title) ?: title).trim().lowercase()

    internal fun isSameApprovalBuild(a: PendingApproval, b: PendingApproval): Boolean {
      if (a.dedupKey.equals(b.dedupKey, ignoreCase = true)) return true
      if (a.downloadUrl.isNotBlank() && b.downloadUrl.isNotBlank() &&
        a.downloadUrl.trim().equals(b.downloadUrl.trim(), ignoreCase = true)
      ) {
        return true
      }
      return normalizeRepoKey(a.title) == normalizeRepoKey(b.title) &&
        a.assetName.trim().equals(b.assetName.trim(), ignoreCase = true) &&
        a.version.trim().equals(b.version.trim(), ignoreCase = true) &&
        a.sourceType.trim().equals(b.sourceType.trim(), ignoreCase = true)
    }

    internal fun isSameArtifactTrack(a: PendingApproval, b: PendingApproval): Boolean {
      return normalizeRepoKey(a.title) == normalizeRepoKey(b.title) &&
        a.assetName.trim().equals(b.assetName.trim(), ignoreCase = true) &&
        a.sourceType.trim().equals(b.sourceType.trim(), ignoreCase = true)
    }

    /**
     * Identifies duplicate approval row IDs to remove:
     * 1. Exact duplicates sharing the same dedupKey, downloadUrl, or (title, assetName, version, sourceType),
     *    keeping a resolved entry over PENDING or the newest entry otherwise.
     * 2. Older superseded PENDING entries for the same GitHub (repo, assetName, sourceType),
     *    keeping only the single newest PENDING entry per artifact track.
     */
    internal fun findDuplicateApprovalIds(all: List<PendingApproval>): List<Long> {
      if (all.size <= 1) return emptyList()

      // Prioritize resolved rows first, then newest detectedAt, then highest id.
      val prioritized =
        all.sortedWith(
          compareByDescending<PendingApproval> { it.status != ApprovalStatus.PENDING.name }
            .thenByDescending { it.detectedAt }
            .thenByDescending { it.id }
        )

      val keptExact = mutableListOf<PendingApproval>()
      val toDelete = linkedSetOf<Long>()

      for (item in prioritized) {
        val dupOfKept = keptExact.any { kept -> isSameApprovalBuild(kept, item) }
        if (dupOfKept) {
          toDelete.add(item.id)
        } else {
          keptExact.add(item)
        }
      }

      // Among surviving PENDING GitHub artifacts/releases, keep only the newest per (repo, assetName, sourceType).
      val pendingNewestFirst =
        keptExact
          .filter {
            it.status == ApprovalStatus.PENDING.name &&
              (it.sourceType == "artifact" || it.sourceType == "release")
          }
          .sortedWith(
            compareByDescending<PendingApproval> { it.detectedAt }
              .thenByDescending { it.id }
          )

      val seenTracks = mutableSetOf<String>()
      for (item in pendingNewestFirst) {
        val trackKey =
          "${normalizeRepoKey(item.title)}|${item.assetName.trim().lowercase()}|${item.sourceType.trim().lowercase()}"
        if (!seenTracks.add(trackKey)) {
          toDelete.add(item.id)
        }
      }

      return toDelete.toList()
    }
  }
}
