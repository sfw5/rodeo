package com.example.engine

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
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
  val moveZipsBeforeInstall: Boolean = true,
  val moveDestTreeUri: String = "",
  val moveDestFolderLabel: String = "",
)

data class ExportedApkCandidate(
  val zipName: String,
  val apkFile: File,
  val packageName: String,
  val versionName: String,
  val versionCode: Long,
  val isUpdate: Boolean,
  val movedToDest: Boolean = false,
)

data class ExportedSourceProjectCandidate(
  val zipName: String,
  val projectName: String,
  val extractedProjectDir: String,
  val sharedZipPath: String,
  val sharedOutputDir: String,
  val movedToDest: Boolean = false,
)

data class ExportFolderScanResult(
  val scannedZipCount: Int = 0,
  val readyToInstall: List<ExportedApkCandidate> = emptyList(),
  val sourceProjectsToBuild: List<ExportedSourceProjectCandidate> = emptyList(),
  val movedZipCount: Int = 0,
  val moveDestLabel: String = "",
  val alreadyInstalledCount: Int = 0,
  val skippedNoApkCount: Int = 0,
  val errorMessage: String? = null,
)

/**
 * Watches a user-selected SAF folder (such as AI Studio's export folder) for:
 * 1) new `.zip` archives containing `.apk` builds -> moves, extracts, installs;
 * 2) new `.zip` archives containing Android Gradle source projects -> moves, safely extracts,
 *    and triggers Termux APK compilation into `ArchiveWatcher_Built`;
 * 3) new `.apk` files output inside `ArchiveWatcher_Built` -> stages and installs automatically.
 */
object ExportFolderWatcher {
  private const val PREFS_NAME = "export_folder_watcher_prefs"
  private const val KEY_TREE_URI = "export_tree_uri"
  private const val KEY_FOLDER_LABEL = "export_folder_label"
  private const val KEY_AUTO_INSTALL = "export_auto_install_enabled"
  private const val KEY_MOVE_BEFORE_INSTALL = "export_move_before_install"
  private const val KEY_MOVE_DEST_TREE_URI = "export_move_dest_tree_uri"
  private const val KEY_MOVE_DEST_LABEL = "export_move_dest_label"
  private const val KEY_PROCESSED_ZIPS = "export_processed_zips"
  const val DEFAULT_PROCESSED_SUBFOLDER = "ArchiveWatcher_Processed"
  private const val MAX_EXTRACT_MB = 512
  private const val MAX_NEW_ZIPS_PER_SCAN = 10
  private const val MAX_PROCESSED_HISTORY = 200

  private val scanMutex = Mutex()

  private data class ZipDocEntry(
    val docId: String,
    val parentDocId: String,
    val displayName: String,
    val lastModified: Long,
    val sizeBytes: Long,
    val docUri: Uri,
    val parentDocUri: Uri,
  )

  fun loadConfig(context: Context): ExportFolderConfig {
    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val rawUri = prefs.getString(KEY_TREE_URI, "").orEmpty()
    val savedLabel = prefs.getString(KEY_FOLDER_LABEL, "").orEmpty()
    val label = savedLabel.ifBlank { formatTreeUriLabel(rawUri) }
    val destUri = prefs.getString(KEY_MOVE_DEST_TREE_URI, "").orEmpty()
    val savedDestLabel = prefs.getString(KEY_MOVE_DEST_LABEL, "").orEmpty()
    val destLabel =
      when {
        destUri.isNotBlank() -> savedDestLabel.ifBlank { formatTreeUriLabel(destUri) }
        label.isNotBlank() -> "$label/$DEFAULT_PROCESSED_SUBFOLDER"
        else -> DEFAULT_PROCESSED_SUBFOLDER
      }
    return ExportFolderConfig(
      treeUri = rawUri,
      folderLabel = label,
      autoInstallEnabled = prefs.getBoolean(KEY_AUTO_INSTALL, true),
      moveZipsBeforeInstall = prefs.getBoolean(KEY_MOVE_BEFORE_INSTALL, true),
      moveDestTreeUri = destUri,
      moveDestFolderLabel = destLabel,
    )
  }

  fun saveExportFolder(context: Context, treeUri: Uri): ExportFolderConfig {
    val appCtx = context.applicationContext
    val takeFlags =
      Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    runCatching {
      appCtx.contentResolver.takePersistableUriPermission(treeUri, takeFlags)
    }.onFailure {
      runCatching {
        appCtx.contentResolver.takePersistableUriPermission(
          treeUri,
          Intent.FLAG_GRANT_READ_URI_PERMISSION,
        )
      }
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
    if (!prefs.contains(KEY_MOVE_BEFORE_INSTALL)) {
      editor.putBoolean(KEY_MOVE_BEFORE_INSTALL, true)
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
          Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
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

  fun saveMoveDestFolder(context: Context, treeUri: Uri): ExportFolderConfig {
    val appCtx = context.applicationContext
    val takeFlags =
      Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    runCatching {
      appCtx.contentResolver.takePersistableUriPermission(treeUri, takeFlags)
    }
    val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
    val label = formatTreeUriLabel(treeUri.toString(), docId)
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_MOVE_DEST_TREE_URI, treeUri.toString())
      .putString(KEY_MOVE_DEST_LABEL, label)
      .commit()
    return loadConfig(appCtx)
  }

  fun clearMoveDestFolder(context: Context): ExportFolderConfig {
    val appCtx = context.applicationContext
    val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val prev = prefs.getString(KEY_MOVE_DEST_TREE_URI, "").orEmpty()
    if (prev.isNotBlank()) {
      runCatching {
        appCtx.contentResolver.releasePersistableUriPermission(
          Uri.parse(prev),
          Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
      }
    }
    prefs.edit()
      .remove(KEY_MOVE_DEST_TREE_URI)
      .remove(KEY_MOVE_DEST_LABEL)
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

  fun setMoveZipsBeforeInstall(context: Context, enabled: Boolean): ExportFolderConfig {
    val appCtx = context.applicationContext
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putBoolean(KEY_MOVE_BEFORE_INSTALL, enabled)
      .commit()
    return loadConfig(appCtx)
  }

  fun isZipDocument(displayName: String, mimeType: String?): Boolean {
    val lowerName = displayName.trim().lowercase(Locale.US)
    if (lowerName.endsWith(".zip")) return true
    val lowerMime = mimeType?.trim()?.lowercase(Locale.US).orEmpty()
    return lowerMime == "application/zip" || lowerMime == "application/x-zip-compressed"
  }

  fun shouldSkipSubdirForScan(
    dirName: String,
    dirDocId: String,
    excludedDestDocId: String? = null,
  ): Boolean {
    if (dirName.equals(DEFAULT_PROCESSED_SUBFOLDER, ignoreCase = true)) return true
    if (dirName.equals(TermuxApkBuilder.BUILT_APK_SUBFOLDER, ignoreCase = true)) return true
    if (dirName.equals(TermuxApkBuilder.SHARED_SOURCES_SUBFOLDER, ignoreCase = true)) return true
    if (!excludedDestDocId.isNullOrBlank() && dirDocId == excludedDestDocId) return true
    return false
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

      val customDestTreeUri =
        cfg.moveDestTreeUri.takeIf { it.isNotBlank() }?.let { runCatching { Uri.parse(it) }.getOrNull() }
      val excludedDestDocId =
        customDestTreeUri?.let { runCatching { DocumentsContract.getTreeDocumentId(it) }.getOrNull() }

      val zipEntries =
        runCatching { collectZipDocuments(appCtx, treeUri, rootDocId, excludedDestDocId = excludedDestDocId) }
          .getOrElse { err ->
            return@withLock ExportFolderScanResult(
              errorMessage = "Could not read export folder (${err.message ?: "permission expired"}). Re-select folder in Settings.",
            )
          }

      if (zipEntries.isEmpty()) {
        return@withLock ExportFolderScanResult(
          scannedZipCount = 0,
          moveDestLabel = cfg.moveDestFolderLabel,
        )
      }

      val candidatesToProcess =
        zipEntries
          .sortedByDescending { it.lastModified }
          .filter { entry ->
            ignoreProcessed || !isZipProcessed(appCtx, buildZipEntryFingerprint(entry.docId, entry.lastModified, entry.sizeBytes))
          }
          .take(MAX_NEW_ZIPS_PER_SCAN)

      if (candidatesToProcess.isEmpty()) {
        return@withLock ExportFolderScanResult(
          scannedZipCount = zipEntries.size,
          moveDestLabel = cfg.moveDestFolderLabel,
        )
      }

      val destFolderUri: Uri? =
        if (cfg.moveZipsBeforeInstall) {
          resolveOrCreateMoveDestDir(
            context = appCtx,
            exportTreeUri = treeUri,
            exportRootDocId = rootDocId,
            customDestTreeUri = customDestTreeUri,
          )
        } else {
          null
        }

      val extractionEngine = ZipExtractionEngine(appCtx)
      val readyList = mutableListOf<ExportedApkCandidate>()
      val sourceProjectsList = mutableListOf<ExportedSourceProjectCandidate>()
      var alreadyInstalledCount = 0
      var skippedNoApkCount = 0
      var movedZipCount = 0
      var moveWarning: String? = null
      val autoBuildTermux = TermuxApkBuilder.loadConfig(appCtx).autoBuildSourceZipsEnabled

      // First scan ArchiveWatcher_Built subfolder (where Termux deposits newly built APKs)
      val builtApks = collectBuiltApksFromSubfolder(appCtx, treeUri, rootDocId, ignoreProcessed = ignoreProcessed)
      for (builtEntry in builtApks) {
        val builtFp = buildZipEntryFingerprint(builtEntry.docId, builtEntry.lastModified, builtEntry.sizeBytes)
        val safeName = builtEntry.displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val stagedApk = File(extractionEngine.getCentralOutputDir(), "termux_$safeName")
        val copied =
          runCatching {
            appCtx.contentResolver.openInputStream(builtEntry.docUri)?.use { input ->
              stagedApk.outputStream().use { out -> input.copyTo(out) }
            }
            stagedApk.exists() && stagedApk.length() > 0L
          }.getOrDefault(false)
        markZipProcessed(appCtx, builtFp)
        if (!copied) continue
        val pkgInfo = ApkPackageInstaller.inspectApkPackage(appCtx, stagedApk) ?: continue
        val apkSha = ApkPackageInstaller.computeFileSha256(stagedApk).orEmpty()
        val alreadyInstalled =
          ApkPackageInstaller.isStagedApkCurrentlyInstalled(
            context = appCtx,
            packageName = pkgInfo.packageName,
            requiredVersionCode = pkgInfo.versionCode,
            requiredVersionName = pkgInfo.versionName,
            stagedApkSha256 = apkSha,
            stagedApkFile = stagedApk,
          )
        if (alreadyInstalled) {
          alreadyInstalledCount++
        } else {
          val installedOnDevice = ApkPackageInstaller.getInstalledAppInfo(appCtx, pkgInfo.packageName) != null
          readyList.add(
            ExportedApkCandidate(
              zipName = builtEntry.displayName,
              apkFile = stagedApk,
              packageName = pkgInfo.packageName,
              versionName = pkgInfo.versionName,
              versionCode = pkgInfo.versionCode,
              isUpdate = installedOnDevice,
              movedToDest = false,
            ),
          )
        }
      }

      for (entry in candidatesToProcess) {
        val fingerprint = buildZipEntryFingerprint(entry.docId, entry.lastModified, entry.sizeBytes)
        val hasApk =
          runCatching {
            appCtx.contentResolver.openInputStream(entry.docUri)?.use { stream ->
              zipStreamContainsApk(stream)
            } ?: false
          }.getOrDefault(false)

        if (!hasApk) {
          val isGradleProject =
            autoBuildTermux &&
              runCatching {
                appCtx.contentResolver.openInputStream(entry.docUri)?.use { stream ->
                  ZipExtractionEngine.zipStreamContainsGradleProject(stream)
                } ?: false
              }.getOrDefault(false)

          if (!isGradleProject) {
            markZipProcessed(appCtx, fingerprint)
            skippedNoApkCount++
            continue
          }

          var movedZipUri: Uri? = null
          if (cfg.moveZipsBeforeInstall) {
            if (destFolderUri != null) {
              movedZipUri = moveSafZipToFolder(appCtx, entry, destFolderUri)
              if (movedZipUri != null) {
                movedZipCount++
              } else if (moveWarning == null) {
                moveWarning = "Could not move ${entry.displayName} (re-pick export folder to grant write permission)"
              }
            } else if (moveWarning == null) {
              moveWarning = "Could not create $DEFAULT_PROCESSED_SUBFOLDER (re-pick export folder to grant write permission)"
            }
          }

          val sourceUri = movedZipUri ?: entry.docUri
          val stem = TermuxApkBuilder.sanitizeProjectSlug(entry.displayName)
          val srcExtracted =
            runCatching {
              extractionEngine.extractSourceProject(
                sourceUri = sourceUri,
                zipFileName = entry.displayName,
                projectStem = stem,
                maxExtractSizeMb = MAX_EXTRACT_MB,
                keepZipInTempFolder = false,
              )
            }.getOrNull()
          markZipProcessed(appCtx, fingerprint)

          if (srcExtracted == null || !srcExtracted.hasGradleBuild) {
            skippedNoApkCount++
            continue
          }

          // Ensure ArchiveWatcher_Built subfolder exists in export folder so Termux can write output APK
          resolveOrCreateSubdir(appCtx, treeUri, rootDocId, TermuxApkBuilder.BUILT_APK_SUBFOLDER)
          val sharedZipPath =
            TermuxApkBuilder.resolveSharedStoragePathFromDocUri(sourceUri).orEmpty()
          val sharedOutDir = TermuxApkBuilder.resolveOutputBuiltApkDir(cfg.treeUri)
          sourceProjectsList.add(
            ExportedSourceProjectCandidate(
              zipName = entry.displayName,
              projectName = srcExtracted.projectName,
              extractedProjectDir = srcExtracted.extractedProjectDir,
              sharedZipPath = sharedZipPath,
              sharedOutputDir = sharedOutDir,
              movedToDest = movedZipUri != null,
            ),
          )
          continue
        }

        // Move .zip to the destination folder BEFORE extracting & launching installation
        var movedZipUri: Uri? = null
        if (cfg.moveZipsBeforeInstall) {
          if (destFolderUri != null) {
            movedZipUri = moveSafZipToFolder(appCtx, entry, destFolderUri)
            if (movedZipUri != null) {
              movedZipCount++
            } else if (moveWarning == null) {
              moveWarning = "Could not move ${entry.displayName} (re-pick export folder to grant write permission)"
            }
          } else if (moveWarning == null) {
            moveWarning = "Could not create $DEFAULT_PROCESSED_SUBFOLDER (re-pick export folder to grant write permission)"
          }
        }

        val sourceForExtract = movedZipUri ?: entry.docUri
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
              sourceUri = sourceForExtract,
              zipFileName = entry.displayName,
              maxExtractSizeMb = MAX_EXTRACT_MB,
              safOutputTreeUri = null,
              namePrefix = "export_$stem",
              keepZipInTempFolder = movedZipUri == null,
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
              movedToDest = movedZipUri != null,
            ),
          )
        }
      }

      ExportFolderScanResult(
        scannedZipCount = zipEntries.size,
        readyToInstall = readyList,
        sourceProjectsToBuild = sourceProjectsList,
        movedZipCount = movedZipCount,
        moveDestLabel = cfg.moveDestFolderLabel,
        alreadyInstalledCount = alreadyInstalledCount,
        skippedNoApkCount = skippedNoApkCount,
        errorMessage = if (readyList.isEmpty() && sourceProjectsList.isEmpty() && movedZipCount == 0) moveWarning else null,
      )
    }
  }

  /**
   * Copies a user-picked `.zip` into `Download/ArchiveWatcher_Sources` (via SAF export folder when
   * configured, or zero-permission [MediaStore.Downloads] on Android 10+) so Termux always has a
   * readable `/storage/emulated/0/...` path even when Android blocks picking the root Downloads folder.
   */
  suspend fun copyZipToSharedSourcesForTermux(
    context: Context,
    sourceUri: Uri,
    zipName: String,
  ): String? = withContext(Dispatchers.IO) {
    val appCtx = context.applicationContext
    val directPath = TermuxApkBuilder.resolveSharedStoragePathFromDocUri(appCtx, sourceUri)
    if (!directPath.isNullOrBlank()) return@withContext directPath

    val safeName =
      zipName
        .replace(Regex("[^A-Za-z0-9._-]"), "_")
        .trim('_')
        .let { base -> if (base.lowercase(Locale.US).endsWith(".zip")) base else "$base.zip" }
        .ifBlank { "archive_${System.currentTimeMillis()}.zip" }

    val cfg = loadConfig(appCtx)
    val treeUri = cfg.treeUri.takeIf { it.isNotBlank() }?.let { runCatching { Uri.parse(it) }.getOrNull() }
    if (treeUri != null) {
      val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
      val sourcesDirUri =
        if (!rootDocId.isNullOrBlank()) {
          resolveOrCreateSubdir(appCtx, treeUri, rootDocId, TermuxApkBuilder.SHARED_SOURCES_SUBFOLDER)
        } else {
          null
        }
      if (sourcesDirUri != null) {
        val created =
          runCatching {
            DocumentsContract.createDocument(appCtx.contentResolver, sourcesDirUri, "application/zip", safeName)
          }.getOrNull()
        if (created != null) {
          val copiedOk =
            runCatching {
              appCtx.contentResolver.openInputStream(sourceUri)?.use { input ->
                appCtx.contentResolver.openOutputStream(created, "w")?.use { output ->
                  input.copyTo(output, bufferSize = 32 * 1024) > 0L
                }
              } ?: false
            }.getOrDefault(false)
          if (copiedOk) {
            TermuxApkBuilder.resolveSharedStoragePathFromDocUri(appCtx, created)?.let { return@withContext it }
          } else {
            runCatching { DocumentsContract.deleteDocument(appCtx.contentResolver, created) }
          }
        }
      }
    }

    // Zero-permission MediaStore.Downloads staging on Android 10+ (works without any SAF folder selected)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      val uniqueName = "${System.currentTimeMillis()}_$safeName"
      val values =
        ContentValues().apply {
          put(MediaStore.Downloads.DISPLAY_NAME, uniqueName)
          put(MediaStore.Downloads.MIME_TYPE, "application/zip")
          put(
            MediaStore.Downloads.RELATIVE_PATH,
            "${Environment.DIRECTORY_DOWNLOADS}/${TermuxApkBuilder.SHARED_SOURCES_SUBFOLDER}",
          )
          put(MediaStore.Downloads.IS_PENDING, 1)
        }
      val resolver = appCtx.contentResolver
      val itemUri =
        runCatching { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) }.getOrNull()
      if (itemUri != null) {
        val copied =
          runCatching {
            resolver.openInputStream(sourceUri)?.use { input ->
              resolver.openOutputStream(itemUri, "w")?.use { output ->
                input.copyTo(output, bufferSize = 32 * 1024) > 0L
              }
            } ?: false
          }.getOrDefault(false)
        if (copied) {
          val clearPending = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
          runCatching { resolver.update(itemUri, clearPending, null, null) }
          TermuxApkBuilder.resolveSharedStoragePathFromDocUri(appCtx, itemUri)?.let { return@withContext it }
          return@withContext "/storage/emulated/0/${Environment.DIRECTORY_DOWNLOADS}/${TermuxApkBuilder.SHARED_SOURCES_SUBFOLDER}/$uniqueName"
        } else {
          runCatching { resolver.delete(itemUri, null, null) }
        }
      }
    }
    null
  }

  /**
   * Copies a user-picked `.apk` (for example from `Download/ArchiveWatcher_Built`) into app staging
   * storage so it can be verified and passed cleanly to [ApkPackageInstaller].
   */
  suspend fun copyApkUriToStagedFile(context: Context, apkUri: Uri): File? = withContext(Dispatchers.IO) {
    val appCtx = context.applicationContext
    val rawName =
      runCatching {
        appCtx.contentResolver.query(apkUri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
          if (c.moveToFirst()) {
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0) c.getString(idx).orEmpty() else ""
          } else {
            ""
          }
        }.orEmpty()
      }.getOrDefault("")
    val safeName =
      rawName
        .replace(Regex("[^A-Za-z0-9._-]"), "_")
        .trim('_')
        .let { if (it.lowercase(Locale.US).endsWith(".apk")) it else "picked_${System.currentTimeMillis()}.apk" }
    val outFile = File(ZipExtractionEngine(appCtx).getCentralOutputDir(), "picked_$safeName")
    val copied =
      runCatching {
        appCtx.contentResolver.openInputStream(apkUri)?.use { input ->
          outFile.outputStream().use { out -> input.copyTo(out, bufferSize = 32 * 1024) > 0L }
        } ?: false
      }.getOrDefault(false)
    if (copied && outFile.exists() && outFile.length() > 0L) outFile else null
  }

  private fun resolveOrCreateSubdir(
    context: Context,
    exportTreeUri: Uri,
    exportRootDocId: String,
    dirName: String,
  ): Uri? {
    val resolver = context.contentResolver
    val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(exportTreeUri, exportRootDocId)
    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(exportTreeUri, exportRootDocId)
    val projection =
      arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
      )
    val existingSubdirId =
      runCatching {
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
          val idxId = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
          val idxName = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
          val idxMime = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
          while (cursor.moveToNext()) {
            val id = if (idxId >= 0) cursor.getString(idxId).orEmpty() else ""
            val name = if (idxName >= 0) cursor.getString(idxName).orEmpty() else ""
            val mime = if (idxMime >= 0) cursor.getString(idxMime).orEmpty() else ""
            if (mime == DocumentsContract.Document.MIME_TYPE_DIR &&
              name.equals(dirName, ignoreCase = true) &&
              id.isNotBlank()
            ) {
              return@use id
            }
          }
          null
        }
      }.getOrNull()

    if (!existingSubdirId.isNullOrBlank()) {
      return DocumentsContract.buildDocumentUriUsingTree(exportTreeUri, existingSubdirId)
    }

    return runCatching {
      DocumentsContract.createDocument(
        resolver,
        parentDocUri,
        DocumentsContract.Document.MIME_TYPE_DIR,
        dirName,
      )
    }.getOrNull()
  }

  private fun collectBuiltApksFromSubfolder(
    context: Context,
    treeUri: Uri,
    rootDocId: String,
    ignoreProcessed: Boolean,
  ): List<ZipDocEntry> {
    val resolver = context.contentResolver
    val rootChildrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootDocId)
    val projection =
      arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        DocumentsContract.Document.COLUMN_SIZE,
      )
    val builtDirId =
      runCatching {
        resolver.query(rootChildrenUri, projection, null, null, null)?.use { cursor ->
          val idxId = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
          val idxName = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
          val idxMime = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
          while (cursor.moveToNext()) {
            val id = if (idxId >= 0) cursor.getString(idxId).orEmpty() else ""
            val name = if (idxName >= 0) cursor.getString(idxName).orEmpty() else ""
            val mime = if (idxMime >= 0) cursor.getString(idxMime).orEmpty() else ""
            if (mime == DocumentsContract.Document.MIME_TYPE_DIR &&
              name.equals(TermuxApkBuilder.BUILT_APK_SUBFOLDER, ignoreCase = true) &&
              id.isNotBlank()
            ) {
              return@use id
            }
          }
          null
        }
      }.getOrNull() ?: return emptyList()

    val builtChildrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, builtDirId)
    val builtParentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, builtDirId)
    val apks = mutableListOf<ZipDocEntry>()
    runCatching {
      resolver.query(builtChildrenUri, projection, null, null, null)?.use { cursor ->
        val idxId = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
        val idxName = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        val idxMod = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        val idxSize = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
        while (cursor.moveToNext()) {
          val docId = if (idxId >= 0) cursor.getString(idxId).orEmpty() else ""
          val name = if (idxName >= 0) cursor.getString(idxName).orEmpty() else ""
          val modified = if (idxMod >= 0 && !cursor.isNull(idxMod)) cursor.getLong(idxMod) else 0L
          val size = if (idxSize >= 0 && !cursor.isNull(idxSize)) cursor.getLong(idxSize) else 0L
          if (docId.isBlank() || !name.lowercase(Locale.US).endsWith(".apk")) continue
          val fp = buildZipEntryFingerprint(docId, modified, size)
          if (!ignoreProcessed && isZipProcessed(context, fp)) continue
          apks.add(
            ZipDocEntry(
              docId = docId,
              parentDocId = builtDirId,
              displayName = name,
              lastModified = modified,
              sizeBytes = size,
              docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId),
              parentDocUri = builtParentUri,
            ),
          )
        }
      }
    }
    return apks.sortedByDescending { it.lastModified }
  }

  private fun resolveOrCreateMoveDestDir(
    context: Context,
    exportTreeUri: Uri,
    exportRootDocId: String,
    customDestTreeUri: Uri?,
  ): Uri? {
    if (customDestTreeUri != null) {
      val destRootId = runCatching { DocumentsContract.getTreeDocumentId(customDestTreeUri) }.getOrNull()
      if (!destRootId.isNullOrBlank()) {
        return DocumentsContract.buildDocumentUriUsingTree(customDestTreeUri, destRootId)
      }
    }

    val resolver = context.contentResolver
    val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(exportTreeUri, exportRootDocId)
    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(exportTreeUri, exportRootDocId)
    val projection =
      arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
      )
    val existingSubdirId =
      runCatching {
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
          val idxId = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
          val idxName = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
          val idxMime = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
          while (cursor.moveToNext()) {
            val id = if (idxId >= 0) cursor.getString(idxId).orEmpty() else ""
            val name = if (idxName >= 0) cursor.getString(idxName).orEmpty() else ""
            val mime = if (idxMime >= 0) cursor.getString(idxMime).orEmpty() else ""
            if (mime == DocumentsContract.Document.MIME_TYPE_DIR &&
              name.equals(DEFAULT_PROCESSED_SUBFOLDER, ignoreCase = true) &&
              id.isNotBlank()
            ) {
              return@use id
            }
          }
          null
        }
      }.getOrNull()

    if (!existingSubdirId.isNullOrBlank()) {
      return DocumentsContract.buildDocumentUriUsingTree(exportTreeUri, existingSubdirId)
    }

    return runCatching {
      DocumentsContract.createDocument(
        resolver,
        parentDocUri,
        DocumentsContract.Document.MIME_TYPE_DIR,
        DEFAULT_PROCESSED_SUBFOLDER,
      )
    }.getOrNull()
  }

  private fun moveSafZipToFolder(
    context: Context,
    entry: ZipDocEntry,
    destFolderUri: Uri,
  ): Uri? {
    val resolver = context.contentResolver

    // 1. Try native SAF moveDocument when both URIs share the same DocumentsProvider authority
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
      entry.docUri.authority == destFolderUri.authority
    ) {
      val movedNative =
        runCatching {
          DocumentsContract.moveDocument(resolver, entry.docUri, entry.parentDocUri, destFolderUri)
        }.getOrNull()
      if (movedNative != null) {
        return movedNative
      }
    }

    // 2. Fallback across SAF roots/providers: copy to destination folder, verify bytes > 0, then delete source
    val createdDestUri =
      runCatching {
        DocumentsContract.createDocument(resolver, destFolderUri, "application/zip", entry.displayName)
      }.getOrNull() ?: return null

    var bytesCopied = 0L
    val copySucceeded =
      runCatching {
        resolver.openInputStream(entry.docUri)?.use { input ->
          resolver.openOutputStream(createdDestUri, "w")?.use { output ->
            bytesCopied = input.copyTo(output, bufferSize = 32 * 1024)
            output.flush()
          }
        }
        bytesCopied > 0L
      }.getOrDefault(false)

    if (!copySucceeded) {
      runCatching { DocumentsContract.deleteDocument(resolver, createdDestUri) }
      return null
    }

    val deletedSource =
      runCatching { DocumentsContract.deleteDocument(resolver, entry.docUri) }.getOrDefault(false)
    if (!deletedSource) {
      // Remove orphaned copy if original could not be deleted so we don't duplicate
      runCatching { DocumentsContract.deleteDocument(resolver, createdDestUri) }
      return null
    }

    return createdDestUri
  }

  private fun collectZipDocuments(
    context: Context,
    treeUri: Uri,
    parentDocId: String,
    depth: Int = 0,
    excludedDestDocId: String? = null,
  ): List<ZipDocEntry> {
    val results = mutableListOf<ZipDocEntry>()
    val subDirs = mutableListOf<String>()
    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
    val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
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
          if (depth == 0 && !shouldSkipSubdirForScan(name, docId, excludedDestDocId)) {
            subDirs.add(docId)
          }
        } else if (isZipDocument(name, mime)) {
          val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
          results.add(
            ZipDocEntry(
              docId = docId,
              parentDocId = parentDocId,
              displayName = name,
              lastModified = modified,
              sizeBytes = size,
              docUri = docUri,
              parentDocUri = parentDocUri,
            ),
          )
        }
      }
    }

    if (depth == 0) {
      for (subDirId in subDirs.take(15)) {
        runCatching {
          results.addAll(
            collectZipDocuments(
              context = context,
              treeUri = treeUri,
              parentDocId = subDirId,
              depth = 1,
              excludedDestDocId = excludedDestDocId,
            ),
          )
        }
      }
    }
    return results
  }
}
