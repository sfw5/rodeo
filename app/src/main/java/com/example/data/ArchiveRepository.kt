package com.example.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.example.engine.DiscoveredZip
import com.example.engine.FolderScanner
import com.example.engine.FormatUtils
import com.example.engine.NotificationHelper
import com.example.engine.ZipExtractionEngine
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

data class ScanSummary(
  val discoveredCount: Int,
  val extractedCount: Int,
  val skippedCount: Int,
  val errorCount: Int,
)

class ArchiveRepository(private val context: Context) {
  private val db = AppDatabase.getInstance(context)
  private val dao = db.watcherDao()
  val preferences = WatcherPreferences(context)
  val extractionEngine = ZipExtractionEngine(context)
  val scanner = FolderScanner(context, extractionEngine)
  val notifications = NotificationHelper(context)

  val archives: Flow<List<ArchiveRecord>> = dao.observeArchives()
  val logs: Flow<List<WatcherLog>> = dao.observeLogs()
  val scripts: Flow<List<ScriptEntry>> = dao.observeScripts()
  val approvals: Flow<List<PendingApproval>> = dao.observeApprovals()
  val config: StateFlow<WatcherConfig> = preferences.config

  fun observeArchiveById(id: Long): Flow<ArchiveRecord?> = dao.observeArchiveById(id)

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

      val ok = processSingleZip(zip, safOutUri, cfg, onProgress)
      if (ok) extracted++ else errors++
    }

    return ScanSummary(discovered.size, extracted, skipped, errors)
  }

  private suspend fun processSingleZip(
    zip: DiscoveredZip,
    safOutUri: Uri?,
    cfg: WatcherConfig,
    onProgress: (String) -> Unit,
  ): Boolean {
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

      dao.updateArchive(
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
      )
      log(
        "SUCCESS",
        "STAGE",
        "Extracted ${zip.fileName} (${result.extractedFileCount} files, ${result.apkArtifacts.size} APK(s))",
      )
      true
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
      false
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
    )
  }

  suspend fun importZipFromUri(uri: Uri): Boolean {
    return try {
      val displayName = queryDisplayName(uri) ?: "imported_${System.currentTimeMillis()}.zip"
      val copied = extractionEngine.copyImportedZipToInbox(uri, displayName)
      log("INFO", "IMPORT", "Added ${copied.name} to Watch Inbox")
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
      )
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
  }

  suspend fun clearAllArchives() {
    runCatching { extractionEngine.getCentralOutputDir().deleteRecursively() }
    dao.clearArchives()
    log("INFO", "CLEAN", "Cleared all archive history and staged outputs")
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

  suspend fun enqueuePendingApprovalIfNew(item: PendingApproval): Boolean {
    val existing = dao.findApprovalByDedupKey(item.dedupKey)
    if (existing != null) return false
    dao.insertApproval(item)
    return true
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
}
