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
import android.provider.Settings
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
  val autoPipelineEnabled: Boolean = true,
  val autoInstallEnabled: Boolean = true,
  val moveZipsBeforeInstall: Boolean = true,
  val moveDestTreeUri: String = "",
  val moveDestFolderLabel: String = "",
  val hasDownloadsAccess: Boolean = false,
) {
  val isPipelineReady: Boolean
    get() = treeUri.isNotBlank() || hasDownloadsAccess

  val isPipelineActive: Boolean
    get() = autoPipelineEnabled && isPipelineReady
}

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
  val installedVersionCode: Long = 0L,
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
  private const val KEY_AUTO_PIPELINE_ENABLED = "export_auto_pipeline_enabled"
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

  fun hasDownloadsFileAccess(): Boolean {
    return runCatching {
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()
    }.getOrDefault(false)
  }

  fun buildAllFilesAccessIntent(context: Context): Intent {
    val pkgUri = Uri.parse("package:${context.packageName}")
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      val appSpecific = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkgUri)
      if (context.packageManager.resolveActivity(appSpecific, 0) != null) {
        appSpecific
      } else {
        Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
      }
    } else {
      Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
    }
  }

  fun filterRootDownloadZipFiles(files: Array<File>?): List<File> {
    if (files == null || files.isEmpty()) return emptyList()
    val namesLower = files.map { it.name.lowercase(Locale.US) }.toSet()
    return files
      .asSequence()
      .filter { file ->
        file.isFile &&
          file.length() > 0L &&
          file.name.lowercase(Locale.US).endsWith(".zip") &&
          "${file.name.lowercase(Locale.US)}.crdownload" !in namesLower &&
          "${file.name.lowercase(Locale.US)}.part" !in namesLower &&
          "${file.name.lowercase(Locale.US)}.tmp" !in namesLower
      }
      .sortedByDescending { it.lastModified() }
      .toList()
  }

  private suspend fun isFileSizeStable(file: File): Boolean {
    val firstSize = file.length()
    if (firstSize <= 0L) return false
    val ageMs = System.currentTimeMillis() - file.lastModified()
    if (ageMs >= 2_000L) return true
    kotlinx.coroutines.delay(350L)
    return file.exists() && file.length() == firstSize
  }

  fun hasNewZips(context: Context): Boolean {
    val appCtx = context.applicationContext
    val cfg = loadConfig(appCtx)
    if (cfg.hasDownloadsAccess) {
      val downloadRoot =
        @Suppress("DEPRECATION")
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
      val rootZips = filterRootDownloadZipFiles(downloadRoot?.listFiles())
      val hasPending =
        rootZips.any { zipFile ->
          val fp = buildZipEntryFingerprint("dl_root:${zipFile.absolutePath}", zipFile.lastModified(), zipFile.length())
          !isZipProcessed(appCtx, fp)
        }
      if (hasPending) return true
    }
    if (cfg.treeUri.isNotBlank()) {
      val treeUri = runCatching { Uri.parse(cfg.treeUri) }.getOrNull()
      val rootDocId = treeUri?.let { runCatching { DocumentsContract.getTreeDocumentId(it) }.getOrNull() }
      if (treeUri != null && !rootDocId.isNullOrBlank()) {
        val zips = runCatching { collectZipDocuments(appCtx, treeUri, rootDocId) }.getOrDefault(emptyList())
        val hasPending =
          zips.any { entry ->
            val fp = buildZipEntryFingerprint(entry.docId, entry.lastModified, entry.sizeBytes)
            !isZipProcessed(appCtx, fp)
          }
        if (hasPending) return true
      }
    }
    return false
  }

  private fun hasFreshUninstalledDoneBuild(
    context: Context,
    builtDirectories: List<File> = emptyList(),
  ): Boolean {
    val nowMs = System.currentTimeMillis()
    val hasFreshJob =
      runCatching {
        TermuxApkBuilder.loadRecentJobs(context).any { job ->
          val path = job.builtApkPath
          if (path.isBlank()) return@any false
          val terminal =
            job.statusText.startsWith("Failed", ignoreCase = true) ||
              job.statusText.startsWith("Cancelled", ignoreCase = true) ||
              job.statusText.startsWith("Cleaned", ignoreCase = true) ||
              job.statusText.startsWith("Installed", ignoreCase = true)
          if (terminal) return@any false
          if (job.triggeredAtMs > 0L && (nowMs - job.triggeredAtMs) > 10L * 60L * 1000L) return@any false
          val f = File(path)
          if (!f.exists() || !f.isFile) return@any false
          val pkgInfo = ApkPackageInstaller.inspectApkPackage(context, f) ?: return@any true
          val sha = ApkPackageInstaller.computeFileSha256(f).orEmpty()
          !ApkPackageInstaller.isStagedApkCurrentlyInstalled(
            context = context,
            packageName = pkgInfo.packageName,
            requiredVersionCode = pkgInfo.versionCode,
            requiredVersionName = pkgInfo.versionName,
            stagedApkSha256 = sha,
            stagedApkFile = f,
          )
        }
      }.getOrDefault(false)
    if (hasFreshJob) return true

    return builtDirectories.any { dir ->
      val live = TermuxApkBuilder.readLiveBuildStatus(dir.absolutePath) ?: return@any false
      if (live.state != "DONE" || live.detail.isBlank()) return@any false
      if (live.updatedAtMs <= 0L || (nowMs - live.updatedAtMs) > 5L * 60L * 1000L) return@any false
      val f = File(live.detail)
      if (!f.exists() || !f.isFile) return@any false
      val pkgInfo = ApkPackageInstaller.inspectApkPackage(context, f) ?: return@any true
      val sha = ApkPackageInstaller.computeFileSha256(f).orEmpty()
      !ApkPackageInstaller.isStagedApkCurrentlyInstalled(
        context = context,
        packageName = pkgInfo.packageName,
        requiredVersionCode = pkgInfo.versionCode,
        requiredVersionName = pkgInfo.versionName,
        stagedApkSha256 = sha,
        stagedApkFile = f,
      )
    }
  }

  fun loadConfig(context: Context): ExportFolderConfig {
    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val rawUri = prefs.getString(KEY_TREE_URI, "").orEmpty()
    val savedLabel = prefs.getString(KEY_FOLDER_LABEL, "").orEmpty()
    val downloadsAccess = hasDownloadsFileAccess()
    val label =
      savedLabel.ifBlank { formatTreeUriLabel(rawUri) }.ifBlank {
        if (downloadsAccess) "Download/" else ""
      }
    val destLabel =
      if (label.isNotBlank()) "${label.trimEnd('/')}/$DEFAULT_PROCESSED_SUBFOLDER"
      else DEFAULT_PROCESSED_SUBFOLDER
    return ExportFolderConfig(
      treeUri = rawUri,
      folderLabel = label,
      autoPipelineEnabled = prefs.getBoolean(KEY_AUTO_PIPELINE_ENABLED, true),
      autoInstallEnabled = true,
      moveZipsBeforeInstall = true,
      moveDestTreeUri = "",
      moveDestFolderLabel = destLabel,
      hasDownloadsAccess = downloadsAccess,
    )
  }

  fun saveAutoPipelineEnabled(context: Context, enabled: Boolean): ExportFolderConfig {
    val appCtx = context.applicationContext
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putBoolean(KEY_AUTO_PIPELINE_ENABLED, enabled)
      .commit()
    return loadConfig(appCtx)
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
    if (dirName.equals(TermuxApkBuilder.KEYSTORE_VISIBLE_SUBFOLDER, ignoreCase = true)) return true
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

  data class ZipArchiveClassification(
    val hasGradleProject: Boolean = false,
    val apkEntries: List<String> = emptyList(),
    val hasDirectInstallableAppApk: Boolean = false,
  ) {
    val shouldBuildSourceProject: Boolean
      get() = hasGradleProject && !hasDirectInstallableAppApk

    val shouldExtractApk: Boolean
      get() = apkEntries.isNotEmpty() && !shouldBuildSourceProject
  }

  private val AUXILIARY_ZIP_APK_REGEX =
    Regex("""(^|[^a-z0-9])(bridge|companion|helper|plugin|stub|proxy|wear|androidtest)([^a-z0-9]|$)""")

  internal fun isPrimaryBuiltApkZipEntry(entryPath: String): Boolean {
    val normalized = entryPath.replace('\\', '/').trimStart('/').lowercase(Locale.US)
    if (!normalized.endsWith(".apk")) return false
    // Ignore stale pre-baked AI Studio publish/preview outputs & Gradle intermediates inside source zips
    if (
      normalized.startsWith(".build-outputs/") ||
      normalized.contains("/.build-outputs/") ||
      normalized.startsWith(".gradle/") ||
      normalized.contains("/.gradle/") ||
      normalized.contains("/build/intermediates/") ||
      normalized.startsWith("build/intermediates/")
    ) {
      return false
    }
    val base = normalized.substringAfterLast('/')
    if (base.contains("androidtest") || base.contains("-unsigned") || base.contains("_unsigned")) {
      return false
    }
    if (AUXILIARY_ZIP_APK_REGEX.containsMatchIn(base)) {
      return false
    }
    if (normalized.contains("/outputs/apk/")) return true
    if (Regex("""(^|[_-])app([-_](debug|release|universal|arm|x86)|\.apk$)""").containsMatchIn(base)) {
      return true
    }
    return base.endsWith("-debug.apk") || base.endsWith("-release.apk")
  }

  fun inspectZipArchiveContents(input: InputStream): ZipArchiveClassification {
    return runCatching {
      ZipInputStream(BufferedInputStream(input, 16 * 1024)).use { zis ->
        var checked = 0
        var hasGradle = false
        val apkEntries = mutableListOf<String>()
        while (checked < 4_000) {
          val entry = zis.nextEntry ?: break
          checked++
          if (!entry.isDirectory) {
            val name = entry.name.replace('\\', '/')
            if (name.lowercase(Locale.US).endsWith(".apk")) {
              apkEntries.add(name)
            }
            if (!hasGradle && ZipExtractionEngine.isGradleProjectEntryName(name)) {
              hasGradle = true
            }
          }
          zis.closeEntry()
        }
        val hasPrimaryBuiltApk =
          if (hasGradle) {
            apkEntries.any { isPrimaryBuiltApkZipEntry(it) }
          } else {
            apkEntries.isNotEmpty()
          }
        ZipArchiveClassification(
          hasGradleProject = hasGradle,
          apkEntries = apkEntries,
          hasDirectInstallableAppApk = hasPrimaryBuiltApk,
        )
      }
    }.getOrDefault(ZipArchiveClassification())
  }

  fun zipStreamContainsApk(input: InputStream): Boolean {
    return inspectZipArchiveContents(input).apkEntries.isNotEmpty()
  }

  suspend fun scanExportFolder(
    context: Context,
    ignoreProcessed: Boolean = false,
  ): ExportFolderScanResult = withContext(Dispatchers.IO) {
    scanMutex.withLock {
      val appCtx = context.applicationContext
      val cfg = loadConfig(appCtx)
      val extractionEngine = ZipExtractionEngine(appCtx)
      val directResult =
        if (cfg.hasDownloadsAccess) {
          scanDirectDownloadRoot(
            context = appCtx,
            cfg = cfg,
            extractionEngine = extractionEngine,
            ignoreProcessed = ignoreProcessed,
          )
        } else {
          null
        }

      if (cfg.treeUri.isBlank()) {
        return@withLock directResult ?: ExportFolderScanResult()
      }
      val treeUri = runCatching { Uri.parse(cfg.treeUri) }.getOrNull()
        ?: return@withLock directResult ?: ExportFolderScanResult(errorMessage = "Invalid export folder URI")

      val rootDocId =
        runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
          ?: return@withLock directResult ?: ExportFolderScanResult(errorMessage = "Cannot access export folder — please re-select it")

      val directBuiltCanonical =
        if (directResult != null) {
          runCatching {
            File(TermuxApkBuilder.resolveExportTargetDir(cfg.treeUri), TermuxApkBuilder.BUILT_APK_SUBFOLDER).canonicalPath
          }.getOrNull()
        } else {
          null
        }
      val safBuiltCanonical =
        runCatching {
          TermuxApkBuilder.resolveSharedStoragePathFromTreeUri(cfg.treeUri)?.let {
            File(it, TermuxApkBuilder.BUILT_APK_SUBFOLDER).canonicalPath
          }
        }.getOrNull()

      // Check ArchiveWatcher_Built subfolder (skip if direct Download scan already covered this exact directory)
      val builtApks =
        if (directBuiltCanonical != null && directBuiltCanonical == safBuiltCanonical) {
          emptyList()
        } else {
          collectBuiltApksFromSubfolder(appCtx, treeUri, rootDocId, ignoreProcessed = ignoreProcessed)
        }

      val zipEntries =
        runCatching { collectZipDocuments(appCtx, treeUri, rootDocId) }
          .getOrElse { err ->
            if (builtApks.isEmpty()) {
              return@withLock ExportFolderScanResult(
                errorMessage = "Could not read export folder (${err.message ?: "permission expired"}). Re-select folder in Settings.",
              )
            }
            emptyList()
          }

      val candidatesToProcess =
        zipEntries
          .sortedByDescending { it.lastModified }
          .filter { entry ->
            ignoreProcessed || !isZipProcessed(appCtx, buildZipEntryFingerprint(entry.docId, entry.lastModified, entry.sizeBytes))
          }
          .take(MAX_NEW_ZIPS_PER_SCAN)

      val readyList = directResult?.readyToInstall?.toMutableList() ?: mutableListOf()
      val sourceProjectsList = directResult?.sourceProjectsToBuild?.toMutableList() ?: mutableListOf()
      var alreadyInstalledCount = directResult?.alreadyInstalledCount ?: 0
      var skippedNoApkCount = directResult?.skippedNoApkCount ?: 0
      var movedZipCount = directResult?.movedZipCount ?: 0
      val directScannedZipCount = directResult?.scannedZipCount ?: 0
      var moveWarning: String? = null

      val hasActiveBuild = ExportBuildPipeline.loadActiveBuild(appCtx) != null
      val safBuiltDir =
        safBuiltCanonical?.let(::File)?.let { listOf(it) } ?: emptyList()
      if (candidatesToProcess.isEmpty() && !hasActiveBuild && !ignoreProcessed && !hasFreshUninstalledDoneBuild(appCtx, safBuiltDir)) {
        // No new zips to process and no active/fresh Termux build: delete artificial / leftover APKs in ArchiveWatcher_Built
        for (builtEntry in builtApks) {
          runCatching { DocumentsContract.deleteDocument(appCtx.contentResolver, builtEntry.docUri) }
        }
        extractionEngine.cleanArtificialZipInstalls(force = false)
        return@withLock directResult ?: ExportFolderScanResult(
          scannedZipCount = zipEntries.size,
          moveDestLabel = cfg.moveDestFolderLabel,
        )
      }

      if (candidatesToProcess.isEmpty() && builtApks.isEmpty()) {
        return@withLock directResult ?: ExportFolderScanResult(
          scannedZipCount = zipEntries.size,
          moveDestLabel = cfg.moveDestFolderLabel,
        )
      }

      val destFolderUri: Uri? =
        if (candidatesToProcess.isNotEmpty()) {
          resolveOrCreateMoveDestDir(
            context = appCtx,
            exportTreeUri = treeUri,
            exportRootDocId = rootDocId,
          )
        } else {
          null
        }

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
        if (!copied) continue
        val pkgInfo = ApkPackageInstaller.inspectApkPackage(appCtx, stagedApk) ?: continue
        markZipProcessed(appCtx, builtFp)
        val apkSha = ApkPackageInstaller.computeFileSha256(stagedApk).orEmpty()
        val installedInfo = ApkPackageInstaller.getInstalledAppInfo(appCtx, pkgInfo.packageName)
        val predatesInstall =
          ApkPackageInstaller.doesExportPredateInstall(
            installed = installedInfo,
            apkVersionCode = pkgInfo.versionCode,
            exportTimestampMs = builtEntry.lastModified.takeIf { it > 0L } ?: stagedApk.lastModified(),
          )
        val alreadyInstalled =
          ApkPackageInstaller.isStagedApkCurrentlyInstalled(
            context = appCtx,
            packageName = pkgInfo.packageName,
            requiredVersionCode = pkgInfo.versionCode,
            requiredVersionName = pkgInfo.versionName,
            stagedApkSha256 = apkSha,
            stagedApkFile = stagedApk,
          )
        if (predatesInstall) {
          stagedApk.delete()
          runCatching { DocumentsContract.deleteDocument(appCtx.contentResolver, builtEntry.docUri) }
          alreadyInstalledCount++
        } else if (alreadyInstalled) {
          stagedApk.delete()
          alreadyInstalledCount++
        } else {
          readyList.add(
            ExportedApkCandidate(
              zipName = builtEntry.displayName,
              apkFile = stagedApk,
              packageName = pkgInfo.packageName,
              versionName = pkgInfo.versionName,
              versionCode = pkgInfo.versionCode,
              isUpdate = installedInfo != null,
              movedToDest = false,
            ),
          )
        }
      }

      for (entry in candidatesToProcess) {
        val fingerprint = buildZipEntryFingerprint(entry.docId, entry.lastModified, entry.sizeBytes)
        val classification =
          runCatching {
            appCtx.contentResolver.openInputStream(entry.docUri)?.use { stream ->
              inspectZipArchiveContents(stream)
            } ?: ZipArchiveClassification()
          }.getOrDefault(ZipArchiveClassification())

        if (!classification.shouldExtractApk) {
          if (!classification.shouldBuildSourceProject) {
            markZipProcessed(appCtx, fingerprint)
            skippedNoApkCount++
            continue
          }

          var movedZipUri: Uri? = null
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
            TermuxApkBuilder.resolveSharedStoragePathFromDocUri(appCtx, sourceUri)
              ?.takeIf { it.isNotBlank() }
              ?: copyZipToSharedSourcesForTermux(appCtx, sourceUri, entry.displayName).orEmpty()
          val sharedOutDir = TermuxApkBuilder.resolveOutputBuiltApkDir(cfg.treeUri)
          val installedVc =
            srcExtracted.applicationId.takeIf { it.isNotBlank() }?.let {
              ApkPackageInstaller.getInstalledAppInfo(appCtx, it)?.versionCode ?: 0L
            } ?: 0L
          sourceProjectsList.add(
            ExportedSourceProjectCandidate(
              zipName = entry.displayName,
              projectName = srcExtracted.projectName,
              extractedProjectDir = srcExtracted.extractedProjectDir,
              sharedZipPath = sharedZipPath,
              sharedOutputDir = sharedOutDir,
              movedToDest = movedZipUri != null,
              installedVersionCode = installedVc,
            ),
          )
          continue
        }

        // Move .zip to ArchiveWatcher_Processed BEFORE extracting & launching installation
        var movedZipUri: Uri? = null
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
        val installedInfo = ApkPackageInstaller.getInstalledAppInfo(appCtx, pkgInfo.packageName)
        val predatesInstall =
          ApkPackageInstaller.doesExportPredateInstall(
            installed = installedInfo,
            apkVersionCode = pkgInfo.versionCode,
            exportTimestampMs = entry.lastModified,
          )
        val alreadyInstalled =
          ApkPackageInstaller.isStagedApkCurrentlyInstalled(
            context = appCtx,
            packageName = pkgInfo.packageName,
            requiredVersionCode = pkgInfo.versionCode,
            requiredVersionName = pkgInfo.versionName,
            stagedApkSha256 = apkSha,
            stagedApkFile = bestApk,
          )
        if (predatesInstall) {
          extracted.extractedApkPaths.forEach { File(it).delete() }
          extracted.usedZipPath?.let { File(it).delete() }
          alreadyInstalledCount++
        } else if (alreadyInstalled) {
          extracted.extractedApkPaths.forEach { File(it).delete() }
          alreadyInstalledCount++
        } else {
          readyList.add(
            ExportedApkCandidate(
              zipName = entry.displayName,
              apkFile = bestApk,
              packageName = pkgInfo.packageName,
              versionName = pkgInfo.versionName,
              versionCode = pkgInfo.versionCode,
              isUpdate = installedInfo != null,
              movedToDest = movedZipUri != null,
            ),
          )
        }
      }

      val seenReadyPaths = readyList.map { it.apkFile.absolutePath }.toMutableSet()
      val seenProjectDirs = sourceProjectsList.map { it.extractedProjectDir }.toMutableSet()
      val totalScannedZips = zipEntries.size + directScannedZipCount

      ExportFolderScanResult(
        scannedZipCount = totalScannedZips,
        readyToInstall = readyList.distinctBy { it.apkFile.absolutePath },
        sourceProjectsToBuild = sourceProjectsList.distinctBy { it.extractedProjectDir },
        movedZipCount = movedZipCount,
        moveDestLabel = cfg.moveDestFolderLabel,
        alreadyInstalledCount = alreadyInstalledCount,
        skippedNoApkCount = skippedNoApkCount,
        errorMessage = if (readyList.isEmpty() && sourceProjectsList.isEmpty() && movedZipCount == 0 && seenReadyPaths.isEmpty() && seenProjectDirs.isEmpty()) moveWarning else null,
      )
    }
  }

  private suspend fun scanDirectDownloadRoot(
    context: Context,
    cfg: ExportFolderConfig,
    extractionEngine: ZipExtractionEngine,
    ignoreProcessed: Boolean,
  ): ExportFolderScanResult {
    val downloadRoot =
      @Suppress("DEPRECATION")
      Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
    val rootZips = filterRootDownloadZipFiles(downloadRoot?.listFiles())
    val targetBaseDir = File(TermuxApkBuilder.resolveExportTargetDir(cfg.treeUri))
    val processedDir = File(targetBaseDir, DEFAULT_PROCESSED_SUBFOLDER).apply { mkdirs() }
    val builtDir = File(targetBaseDir, TermuxApkBuilder.BUILT_APK_SUBFOLDER).apply { mkdirs() }

    val readyList = mutableListOf<ExportedApkCandidate>()
    val sourceProjectsList = mutableListOf<ExportedSourceProjectCandidate>()
    var alreadyInstalledCount = 0
    var skippedNoApkCount = 0
    var movedZipCount = 0

    // 1. Collect any built APKs deposited in ArchiveWatcher_Built (and legacy Download/ArchiveWatcher_Built)
    val builtDirsToScan =
      buildList {
        add(builtDir)
        if (downloadRoot != null) {
          val legacyBuilt = File(downloadRoot, TermuxApkBuilder.BUILT_APK_SUBFOLDER)
          val primaryCanon = runCatching { builtDir.canonicalPath }.getOrDefault(builtDir.absolutePath)
          val legacyCanon = runCatching { legacyBuilt.canonicalPath }.getOrDefault(legacyBuilt.absolutePath)
          if (legacyBuilt.exists() && legacyBuilt.isDirectory && legacyCanon != primaryCanon) {
            add(legacyBuilt)
          }
        }
      }
    val builtApks =
      builtDirsToScan
        .flatMap { dir ->
          dir.listFiles()
            ?.filter { it.isFile && it.name.lowercase(Locale.US).endsWith(".apk") }
            .orEmpty()
        }
        .sortedByDescending { it.lastModified() }
    // 2. Sweep .zip files directly in /storage/emulated/0/Download
    val pendingZips =
      rootZips.filter { zipFile ->
        val fp = buildZipEntryFingerprint("dl_root:${zipFile.absolutePath}", zipFile.lastModified(), zipFile.length())
        ignoreProcessed || !isZipProcessed(context, fp)
      }.take(MAX_NEW_ZIPS_PER_SCAN)

    val hasActiveBuild = ExportBuildPipeline.loadActiveBuild(context) != null
    if (pendingZips.isEmpty() && !hasActiveBuild && !ignoreProcessed && !hasFreshUninstalledDoneBuild(context, builtDirsToScan)) {
      // There are no new .zips in Download and no active/fresh Termux build. Delete artificial built APKs.
      for (apkFile in builtApks) {
        runCatching { apkFile.delete() }
      }
      extractionEngine.cleanArtificialZipInstalls(force = false)
      return ExportFolderScanResult(
        scannedZipCount = rootZips.size,
        readyToInstall = emptyList(),
        sourceProjectsToBuild = emptyList(),
        movedZipCount = 0,
        moveDestLabel = cfg.moveDestFolderLabel,
        alreadyInstalledCount = 0,
        skippedNoApkCount = 0,
      )
    }

    for (apkFile in builtApks) {
      val fp = buildZipEntryFingerprint("dl_built:${apkFile.absolutePath}", apkFile.lastModified(), apkFile.length())
      if (!ignoreProcessed && isZipProcessed(context, fp)) continue
      val safeName = apkFile.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
      val stagedApk = File(extractionEngine.getCentralOutputDir(), "termux_$safeName")
      val copied =
        runCatching {
          apkFile.copyTo(stagedApk, overwrite = true)
          stagedApk.exists() && stagedApk.length() > 0L
        }.getOrDefault(false)
      if (!copied) continue
      val pkgInfo = ApkPackageInstaller.inspectApkPackage(context, stagedApk) ?: continue
      markZipProcessed(context, fp)
      val apkSha = ApkPackageInstaller.computeFileSha256(stagedApk).orEmpty()
      val installedInfo = ApkPackageInstaller.getInstalledAppInfo(context, pkgInfo.packageName)
      val predatesInstall =
        ApkPackageInstaller.doesExportPredateInstall(
          installed = installedInfo,
          apkVersionCode = pkgInfo.versionCode,
          exportTimestampMs = apkFile.lastModified(),
        )
      val alreadyInstalled =
        ApkPackageInstaller.isStagedApkCurrentlyInstalled(
          context = context,
          packageName = pkgInfo.packageName,
          requiredVersionCode = pkgInfo.versionCode,
          requiredVersionName = pkgInfo.versionName,
          stagedApkSha256 = apkSha,
          stagedApkFile = stagedApk,
        )
      if (predatesInstall) {
        stagedApk.delete()
        apkFile.delete()
        alreadyInstalledCount++
      } else if (alreadyInstalled) {
        stagedApk.delete()
        alreadyInstalledCount++
      } else {
        readyList.add(
          ExportedApkCandidate(
            zipName = apkFile.name,
            apkFile = stagedApk,
            packageName = pkgInfo.packageName,
            versionName = pkgInfo.versionName,
            versionCode = pkgInfo.versionCode,
            isUpdate = installedInfo != null,
            movedToDest = false,
          ),
        )
      }
    }

    for (zipFile in pendingZips) {
      if (!isFileSizeStable(zipFile)) continue
      val fp = buildZipEntryFingerprint("dl_root:${zipFile.absolutePath}", zipFile.lastModified(), zipFile.length())
      val classification =
        runCatching { zipFile.inputStream().use { inspectZipArchiveContents(it) } }
          .getOrDefault(ZipArchiveClassification())
      if (!classification.shouldExtractApk && !classification.shouldBuildSourceProject) {
        markZipProcessed(context, fp)
        skippedNoApkCount++
        continue
      }

      val destCandidate =
        File(processedDir, zipFile.name).let { base ->
          if (!base.exists()) base else File(processedDir, "${System.currentTimeMillis()}_${zipFile.name}")
        }
      val movedFile =
        runCatching {
          if (zipFile.renameTo(destCandidate)) {
            destCandidate
          } else {
            zipFile.copyTo(destCandidate, overwrite = true)
            if (destCandidate.exists() && destCandidate.length() == zipFile.length()) {
              zipFile.delete()
              destCandidate
            } else {
              destCandidate.delete()
              null
            }
          }
        }.getOrNull()
      val activeZipFile = movedFile ?: zipFile
      if (movedFile != null) {
        movedZipCount++
      }
      val activeUri = Uri.fromFile(activeZipFile)

      if (classification.shouldBuildSourceProject) {
        val stem = TermuxApkBuilder.sanitizeProjectSlug(activeZipFile.name)
        val srcExtracted =
          runCatching {
            extractionEngine.extractSourceProject(
              sourceUri = activeUri,
              zipFileName = activeZipFile.name,
              projectStem = stem,
              maxExtractSizeMb = MAX_EXTRACT_MB,
              keepZipInTempFolder = false,
            )
          }.getOrNull()
        markZipProcessed(context, fp)
        if (srcExtracted == null || !srcExtracted.hasGradleBuild) {
          skippedNoApkCount++
          continue
        }
        val installedVc =
          srcExtracted.applicationId.takeIf { it.isNotBlank() }?.let {
            ApkPackageInstaller.getInstalledAppInfo(context, it)?.versionCode ?: 0L
          } ?: 0L
        sourceProjectsList.add(
          ExportedSourceProjectCandidate(
            zipName = activeZipFile.name,
            projectName = srcExtracted.projectName,
            extractedProjectDir = srcExtracted.extractedProjectDir,
            sharedZipPath = activeZipFile.absolutePath,
            sharedOutputDir = builtDir.absolutePath,
            movedToDest = movedFile != null,
            installedVersionCode = installedVc,
          ),
        )
        continue
      }

      val stem = TermuxApkBuilder.sanitizeProjectSlug(activeZipFile.name).take(32).ifBlank { "export" }
      val extracted =
        runCatching {
          extractionEngine.extractArchive(
            sourceUri = activeUri,
            zipFileName = activeZipFile.name,
            maxExtractSizeMb = MAX_EXTRACT_MB,
            safOutputTreeUri = null,
            namePrefix = "export_$stem",
            keepZipInTempFolder = movedFile == null,
          )
        }.getOrNull()
      if (extracted == null || extracted.extractedApkPaths.isEmpty()) {
        markZipProcessed(context, fp)
        skippedNoApkCount++
        continue
      }
      val bestApk = ApkPackageInstaller.pickBestApkFromFiles(extracted.extractedApkPaths.map(::File))
      val pkgInfo = bestApk?.let { ApkPackageInstaller.inspectApkPackage(context, it) }
      markZipProcessed(context, fp)
      if (bestApk == null || pkgInfo == null) {
        skippedNoApkCount++
        continue
      }
      val apkSha = ApkPackageInstaller.computeFileSha256(bestApk).orEmpty()
      val installedInfo = ApkPackageInstaller.getInstalledAppInfo(context, pkgInfo.packageName)
      val predatesInstall =
        ApkPackageInstaller.doesExportPredateInstall(
          installed = installedInfo,
          apkVersionCode = pkgInfo.versionCode,
          exportTimestampMs = activeZipFile.lastModified(),
        )
      val alreadyInstalled =
        ApkPackageInstaller.isStagedApkCurrentlyInstalled(
          context = context,
          packageName = pkgInfo.packageName,
          requiredVersionCode = pkgInfo.versionCode,
          requiredVersionName = pkgInfo.versionName,
          stagedApkSha256 = apkSha,
          stagedApkFile = bestApk,
        )
      if (predatesInstall) {
        extracted.extractedApkPaths.forEach { File(it).delete() }
        extracted.usedZipPath?.let { File(it).delete() }
        alreadyInstalledCount++
      } else if (alreadyInstalled) {
        extracted.extractedApkPaths.forEach { File(it).delete() }
        alreadyInstalledCount++
      } else {
        readyList.add(
          ExportedApkCandidate(
            zipName = activeZipFile.name,
            apkFile = bestApk,
            packageName = pkgInfo.packageName,
            versionName = pkgInfo.versionName,
            versionCode = pkgInfo.versionCode,
            isUpdate = installedInfo != null,
            movedToDest = movedFile != null,
          ),
        )
      }
    }

    return ExportFolderScanResult(
      scannedZipCount = rootZips.size,
      readyToInstall = readyList,
      sourceProjectsToBuild = sourceProjectsList,
      movedZipCount = movedZipCount,
      moveDestLabel = cfg.moveDestFolderLabel,
      alreadyInstalledCount = alreadyInstalledCount,
      skippedNoApkCount = skippedNoApkCount,
    )
  }

  /**
   * Copies a user-picked `.zip` into `Download/ArchiveWatcher_Sources` (via direct file access, SAF
   * export folder when configured, or zero-permission [MediaStore.Downloads] on Android 10+) so
   * Termux always has a readable `/storage/emulated/0/...` path.
   */
  suspend fun copyZipToSharedSourcesForTermux(
    context: Context,
    sourceUri: Uri,
    zipName: String,
    cachedLocalZip: File? = null,
  ): String? = withContext(Dispatchers.IO) {
    val appCtx = context.applicationContext
    // Only reuse an existing path directly when we do NOT have freshly read cachedLocalZip bytes;
    // when cachedLocalZip is present, always stage a unique copy of those exact bytes so Termux
    // never accidentally builds a different stale .zip that happened to share the same filename.
    val hasCachedBytes = cachedLocalZip != null && cachedLocalZip.exists() && cachedLocalZip.length() > 0L
    if (!hasCachedBytes) {
      val directPath = TermuxApkBuilder.resolveSharedStoragePathFromDocUri(appCtx, sourceUri)
      if (!directPath.isNullOrBlank() && directPath.startsWith("/storage/")) {
        return@withContext directPath
      }
    }

    val safeName =
      zipName
        .replace(Regex("[^A-Za-z0-9._-]"), "_")
        .trim('_')
        .let { base -> if (base.lowercase(Locale.US).endsWith(".zip")) base else "$base.zip" }
        .ifBlank { "archive_${System.currentTimeMillis()}.zip" }

    val openSourceStream: () -> InputStream? = {
      if (cachedLocalZip != null && cachedLocalZip.exists() && cachedLocalZip.length() > 0L) {
        cachedLocalZip.inputStream()
      } else {
        appCtx.contentResolver.openInputStream(sourceUri)
      }
    }

    // 0. If All-Files access is granted, copy directly into /storage/emulated/0/Download/ArchiveWatcher_Sources
    if (hasDownloadsFileAccess()) {
      @Suppress("DEPRECATION")
      val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
      val sharedDir = File(dlDir, TermuxApkBuilder.SHARED_SOURCES_SUBFOLDER).apply { mkdirs() }
      val destFile = File(sharedDir, "${System.currentTimeMillis()}_$safeName")
      val copiedDirect =
        runCatching {
          openSourceStream()?.use { input ->
            destFile.outputStream().use { out -> input.copyTo(out, bufferSize = 32 * 1024) > 0L }
          } ?: false
        }.getOrDefault(false)
      if (copiedDirect && destFile.exists() && destFile.length() > 0L) {
        return@withContext destFile.absolutePath
      }
      destFile.delete()
    }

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
              openSourceStream()?.use { input ->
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
            openSourceStream()?.use { input ->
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
