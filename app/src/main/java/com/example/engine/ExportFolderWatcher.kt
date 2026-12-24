package com.example.engine

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class ExportFolderConfig(
  val treeUri: String = "",
  val folderLabel: String = "",
  val autoInstallEnabled: Boolean = true,
)

data class ExportedApkCandidate(
  val zipName: String,
  val apkFile: File,
  val packageName: String,
  val versionName: String,
  val versionCode: Long,
  val isUpdate: Boolean,
)

data class ExportFolderScanResult(
  val scannedZipCount: Int = 0,
  val readyToInstall: List<ExportedApkCandidate> = emptyList(),
  val alreadyInstalledCount: Int = 0,
  val skippedNoApkCount: Int = 0,
  val errorMessage: String? = null,
)

/**
 * Watches a user-selected SAF folder (such as AI Studio's export folder) for new `.zip`
 * archives containing `.apk` builds, extracts them with [ZipExtractionEngine], skips APKs
 * already installed on the device, and returns new APKs ready to install.
 *
 * Uses Android Storage Access Framework (`OpenDocumentTree`) with persisted URI permissions
 * so no broad storage permissions are ever requested.
 */
object ExportFolderWatcher {
  private const val PREFS_NAME = "export_folder_watcher_prefs"
  private const val KEY_TREE_URI = "export_tree_uri"
  private const val KEY_FOLDER_LABEL = "export_folder_label"
  private const val KEY_AUTO_INSTALL = "export_auto_install_enabled"
  private const val KEY_PROCESSED_ZIPS = "export_processed_zips"
  private const val MAX_EXTRACT_MB = 512
  private const val MAX_NEW_ZIPS_PER_SCAN = 10
  private const val MAX_PROCESSED_HISTORY = 200

  private val scanMutex = Mutex()

  private data class ZipDocEntry(
    val docId: String,
    val displayName: String,
    val lastModified: Long,
    val sizeBytes: Long,
    val docUri: Uri,
  )

  fun loadConfig(context: Context): ExportFolderConfig {
    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val rawUri = prefs.getString(KEY_TREE_URI, "").orEmpty()
    val savedLabel = prefs.getString(KEY_FOLDER_LABEL, "").orEmpty()
    val label = savedLabel.ifBlank { formatTreeUriLabel(rawUri) }
    return ExportFolderConfig(
      treeUri = rawUri,
      folderLabel = label,
      autoInstallEnabled = prefs.getBoolean(KEY_AUTO_INSTALL, true),
    )
  }

  fun saveExportFolder(context: Context, treeUri: Uri): ExportFolderConfig {
    val appCtx = context.applicationContext
    val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION
    runCatching {
      appCtx.contentResolver.takePersistableUriPermission(treeUri, takeFlags)
    }
    val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
    val label = formatTreeUriLabel(treeUri.toString(), docId)
    val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val prevUri = prefs.getString(KEY_TREE_URI, "").orEmpty()
    val editor =
      prefs.edit()
        .putString(KEY_TREE_URI, treeUri.toString())
        .putString(KEY_FOLDER_LABEL, label)
    if (!prefs.contains(KEY_AUTO_INSTALL)) {
      editor.putBoolean(KEY_AUTO_INSTALL, true)
    }
    if (prevUri != treeUri.toString()) {
      editor.remove(KEY_PROCESSED_ZIPS)
    }
    editor.commit()
    return loadConfig(appCtx)
  }

  fun clearExportFolder(context: Context): ExportFolderConfig {
    val appCtx = context.applicationContext
    val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val prev = prefs.getString(KEY_TREE_URI, "").orEmpty()
    if (prev.isNotBlank()) {
      runCatching {
        appCtx.contentResolver.releasePersistableUriPermission(
          Uri.parse(prev),
          Intent.FLAG_GRANT_READ_URI_PERMISSION,
        )
      }
    }
    prefs.edit()
      .remove(KEY_TREE_URI)
      .remove(KEY_FOLDER_LABEL)
      .remove(KEY_PROCESSED_ZIPS)
      .commit()
    return loadConfig(appCtx)
  }

  fun setAutoInstallEnabled(context: Context, enabled: Boolean): ExportFolderConfig {
    val appCtx = context.applicationContext
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putBoolean(KEY_AUTO_INSTALL, enabled)
      .commit()
    return loadConfig(appCtx)
  }

  fun isZipDocument(displayName: String, mimeType: String?): Boolean {
    val lowerName = displayName.trim().lowercase(Locale.US)
    if (lowerName.endsWith(".zip")) return true
    val lowerMime = mimeType?.trim()?.lowercase(Locale.US).orEmpty()
    return lowerMime == "application/zip" || lowerMime == "application/x-zip-compressed"
  }

  fun buildZipEntryFingerprint(docId: String, lastModified: Long, sizeBytes: Long): String {
    return "${docId.trim()}|$lastModified|$sizeBytes"
  }

  fun formatTreeUriLabel(rawUriString: String, docId: String? = null): String {
    if (rawUriString.isBlank() && docId.isNullOrBlank()) return ""
    val decodedDocId =
      docId?.takeIf { it.isNotBlank() }
        ?: runCatching { Uri.decode(rawUriString).substringAfter("/tree/", "") }.getOrDefault("")
    if (decodedDocId.isBlank()) return "Export Folder"
    val cleanPath =
      when {
        decodedDocId.startsWith("primary:", ignoreCase = true) ->
          decodedDocId.substringAfter(":").trim('/')
        decodedDocId.contains(":") -> {
          val vol = decodedDocId.substringBefore(":")
          val rel = decodedDocId.substringAfter(":").trim('/')
          if (rel.isBlank()) vol else "$vol/$rel"
        }
        else -> decodedDocId.trim('/')
      }
    return cleanPath.ifBlank { "Internal Storage" }
  }

  fun isZipProcessed(context: Context, fingerprint: String): Boolean {
    if (fingerprint.isBlank()) return false
    val set =
      context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .getStringSet(KEY_PROCESSED_ZIPS, emptySet())
        ?: return false
    return fingerprint in set
  }

  fun markZipProcessed(context: Context, fingerprint: String) {
    if (fingerprint.isBlank()) return
    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val existing = prefs.getStringSet(KEY_PROCESSED_ZIPS, emptySet())?.toMutableSet() ?: mutableSetOf()
    existing.add(fingerprint)
    val trimmed =
      if (existing.size > MAX_PROCESSED_HISTORY) {
        existing.drop(existing.size - MAX_PROCESSED_HISTORY).toSet()
      } else {
        existing
      }
    prefs.edit().putStringSet(KEY_PROCESSED_ZIPS, trimmed).commit()
  }

  fun zipStreamContainsApk(input: InputStream): Boolean {
    return runCatching {
      ZipInputStream(BufferedInputStream(input, 16 * 1024)).use { zis ->
        var checked = 0
        while (checked < 4_000) {
          val entry = zis.nextEntry ?: break
          checked++
          val name = entry.name.replace('\\', '/')
          if (!entry.isDirectory && name.lowercase(Locale.US).endsWith(".apk")) {
            return@use true
          }
          zis.closeEntry()
        }
        false
      }
    }.getOrDefault(false)
  }

  suspend fun scanExportFolder(
    context: Context,
    ignoreProcessed: Boolean = false,
  ): ExportFolderScanResult = withContext(Dispatchers.IO) {
    scanMutex.withLock {
      val appCtx = context.applicationContext
      val cfg = loadConfig(appCtx)
      if (cfg.treeUri.isBlank()) {
        return@withLock ExportFolderScanResult()
      }
      val treeUri = runCatching { Uri.parse(cfg.treeUri) }.getOrNull()
        ?: return@withLock ExportFolderScanResult(errorMessage = "Invalid export folder URI")

      val rootDocId =
        runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
          ?: return@withLock ExportFolderScanResult(errorMessage = "Cannot access export folder — please re-select it")

      val zipEntries =
        runCatching { collectZipDocuments(appCtx, treeUri, rootDocId) }
          .getOrElse { err ->
            return@withLock ExportFolderScanResult(
              errorMessage = "Could not read export folder (${err.message ?: "permission expired"}). Re-select folder in Settings.",
            )
          }

      if (zipEntries.isEmpty()) {
        return@withLock ExportFolderScanResult(scannedZipCount = 0)
      }

      val candidatesToProcess =
        zipEntries
          .sortedByDescending { it.lastModified }
          .filter { entry ->
            ignoreProcessed || !isZipProcessed(appCtx, buildZipEntryFingerprint(entry.docId, entry.lastModified, entry.sizeBytes))
          }
          .take(MAX_NEW_ZIPS_PER_SCAN)

      if (candidatesToProcess.isEmpty()) {
        return@withLock ExportFolderScanResult(scannedZipCount = zipEntries.size)
      }

      val extractionEngine = ZipExtractionEngine(appCtx)
      val readyList = mutableListOf<ExportedApkCandidate>()
      var alreadyInstalledCount = 0
      var skippedNoApkCount = 0

      for (entry in candidatesToProcess) {
        val fingerprint = buildZipEntryFingerprint(entry.docId, entry.lastModified, entry.sizeBytes)
        val hasApk =
          runCatching {
            appCtx.contentResolver.openInputStream(entry.docUri)?.use { stream ->
              zipStreamContainsApk(stream)
            } ?: false
          }.getOrDefault(false)

        if (!hasApk) {
          markZipProcessed(appCtx, fingerprint)
          skippedNoApkCount++
          continue
        }

        val stem =
          entry.displayName
            .substringBeforeLast('.')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('_')
            .take(32)
            .ifBlank { "export" }
        val extracted =
          runCatching {
            extractionEngine.extractArchive(
              sourceUri = entry.docUri,
              zipFileName = entry.displayName,
              maxExtractSizeMb = MAX_EXTRACT_MB,
              safOutputTreeUri = null,
              namePrefix = "export_$stem",
              keepZipInTempFolder = true,
            )
          }.getOrNull()

        if (extracted == null || extracted.extractedApkPaths.isEmpty()) {
          markZipProcessed(appCtx, fingerprint)
          skippedNoApkCount++
          continue
        }

        val bestApk = ApkPackageInstaller.pickBestApkFromFiles(extracted.extractedApkPaths.map(::File))
        val pkgInfo = bestApk?.let { ApkPackageInstaller.inspectApkPackage(appCtx, it) }
        markZipProcessed(appCtx, fingerprint)

        if (bestApk == null || pkgInfo == null) {
          skippedNoApkCount++
          continue
        }

        val apkSha = ApkPackageInstaller.computeFileSha256(bestApk).orEmpty()
        val alreadyInstalled =
          ApkPackageInstaller.isStagedApkCurrentlyInstalled(
            context = appCtx,
            packageName = pkgInfo.packageName,
            requiredVersionCode = pkgInfo.versionCode,
            requiredVersionName = pkgInfo.versionName,
            stagedApkSha256 = apkSha,
            stagedApkFile = bestApk,
          )
        if (alreadyInstalled) {
          alreadyInstalledCount++
        } else {
          val installedOnDevice = ApkPackageInstaller.getInstalledAppInfo(appCtx, pkgInfo.packageName) != null
          readyList.add(
            ExportedApkCandidate(
              zipName = entry.displayName,
              apkFile = bestApk,
              packageName = pkgInfo.packageName,
              versionName = pkgInfo.versionName,
              versionCode = pkgInfo.versionCode,
              isUpdate = installedOnDevice,
            ),
          )
        }
      }

      ExportFolderScanResult(
        scannedZipCount = zipEntries.size,
        readyToInstall = readyList,
        alreadyInstalledCount = alreadyInstalledCount,
        skippedNoApkCount = skippedNoApkCount,
      )
    }
  }

  private fun collectZipDocuments(
    context: Context,
    treeUri: Uri,
    parentDocId: String,
    depth: Int = 0,
  ): List<ZipDocEntry> {
    val results = mutableListOf<ZipDocEntry>()
    val subDirs = mutableListOf<String>()
    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
    val projection =
      arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        DocumentsContract.Document.COLUMN_SIZE,
      )

    context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
      val idxId = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
      val idxName = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
      val idxMime = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
      val idxMod = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
      val idxSize = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)

      while (cursor.moveToNext()) {
        val docId = if (idxId >= 0) cursor.getString(idxId).orEmpty() else ""
        val name = if (idxName >= 0) cursor.getString(idxName).orEmpty() else ""
        val mime = if (idxMime >= 0) cursor.getString(idxMime) else null
        val modified = if (idxMod >= 0 && !cursor.isNull(idxMod)) cursor.getLong(idxMod) else 0L
        val size = if (idxSize >= 0 && !cursor.isNull(idxSize)) cursor.getLong(idxSize) else 0L
        if (docId.isBlank() || name.isBlank()) continue

        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
          if (depth == 0) subDirs.add(docId)
        } else if (isZipDocument(name, mime)) {
          val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
          results.add(
            ZipDocEntry(
              docId = docId,
              displayName = name,
              lastModified = modified,
              sizeBytes = size,
              docUri = docUri,
            ),
          )
        }
      }
    }

    if (depth == 0) {
      for (subDirId in subDirs.take(15)) {
        runCatching {
          results.addAll(collectZipDocuments(context, treeUri, subDirId, depth = 1))
        }
      }
    }
    return results
  }
}
