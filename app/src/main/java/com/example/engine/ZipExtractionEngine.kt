package com.example.engine

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class ExtractionResult(
  val sha256: String,
  val extractedDirPath: String,
  val extractedFileCount: Int,
  val totalExtractedBytes: Long,
  val apkArtifacts: List<ApkArtifactInfo>,
  val extractedApkPaths: List<String>,
  val usedZipPath: String?,
  val mirroredToSaf: Boolean,
)

data class ExtractedApkEntry(
  val fileName: String,
  val filePath: String,
  val sizeBytes: Long,
  val lastModified: Long,
  val sha256: String,
  val packageName: String,
  val versionName: String,
  val hasManifest: Boolean,
  val hasDex: Boolean,
  val abis: List<String>,
)

data class UsedZipEntry(
  val fileName: String,
  val filePath: String,
  val sizeBytes: Long,
  val lastModified: Long,
)

data class SourceExtractionResult(
  val sha256: String,
  val extractedProjectDir: String,
  val extractedFileCount: Int,
  val totalExtractedBytes: Long,
  val hasGradleBuild: Boolean,
  val projectName: String,
  val usedZipPath: String?,
  val applicationId: String = "",
)

class ZipExtractionEngine(private val context: Context) {

  /** Accessible temporary folder storing processed .zip archives until the user clears them. */
  fun getUsedZipsDir(): File {
    val base = context.getExternalFilesDir("used_zips") ?: File(context.filesDir, "used_zips")
    if (!base.exists()) base.mkdirs()
    return base
  }

  /** Flat directory holding extracted .apk files directly (no extra per-zip subfolders). */
  fun getCentralOutputDir(): File {
    val base = context.getExternalFilesDir("apks") ?: File(context.filesDir, "apks")
    if (!base.exists()) base.mkdirs()
    return base
  }

  /** Workspace directory holding safely extracted Android Gradle source projects. */
  fun getTermuxProjectsDir(): File {
    val base = context.getExternalFilesDir("termux_projects") ?: File(context.filesDir, "termux_projects")
    if (!base.exists()) base.mkdirs()
    return base
  }

  /**
   * Extracts ONLY .apk files from [sourceUri] directly into [getCentralOutputDir] (no extra zip
   * subfolders), and retains/stores the processed .zip in [getUsedZipsDir] so it can be cleared
   * from inside the app.
   */
  suspend fun extractArchive(
    sourceUri: Uri,
    zipFileName: String,
    maxExtractSizeMb: Int,
    safOutputTreeUri: Uri?,
    namePrefix: String = "",
    keepZipInTempFolder: Boolean = true,
  ): ExtractionResult = withContext(Dispatchers.IO) {
    val maxBytes = maxExtractSizeMb.toLong() * 1024L * 1024L
    val apksRoot = getCentralOutputDir().canonicalFile
    val safeZipName = sanitizeZipFileName(zipFileName)

    // Ensure the processed .zip sits in the accessible used_zips folder
    val usedZipFile: File? =
      if (keepZipInTempFolder) {
        val existingSource = if (sourceUri.scheme == "file") File(requireNotNull(sourceUri.path)) else null
        val targetZip = File(getUsedZipsDir(), safeZipName)
        if (existingSource != null && existingSource.canonicalFile == targetZip.canonicalFile) {
          targetZip
        } else {
          openInputStream(sourceUri).use { input ->
            FileOutputStream(targetZip).use { output -> input.copyTo(output) }
          }
          targetZip
        }
      } else {
        null
      }

    val readUri = usedZipFile?.let { Uri.fromFile(it) } ?: sourceUri
    val shaDigest = MessageDigest.getInstance("SHA-256")
    var entryCount = 0
    var totalApkBytes = 0L
    val extractedApks = mutableListOf<File>()
    val cleanPrefix =
      namePrefix
        .trim()
        .replace(Regex("[^a-zA-Z0-9._-]"), "_")
        .trim('_')
        .take(48)

    openInputStream(readUri).use { rawStream ->
      val hashingStream = HashingInputStream(BufferedInputStream(rawStream, DEFAULT_BUFFER), shaDigest)
      val nonClosingStream =
        object : InputStream() {
          override fun read(): Int = hashingStream.read()
          override fun read(b: ByteArray, off: Int, len: Int): Int = hashingStream.read(b, off, len)
          override fun close() = Unit
        }
      ZipInputStream(nonClosingStream).use { zis ->
        val buffer = ByteArray(DEFAULT_BUFFER)
        while (true) {
          val entry = zis.nextEntry ?: break
          val rawName = entry.name.replace('\\', '/')

          // Guard against Zip Slip / path traversal on all entry paths
          val validationFile = File(apksRoot, rawName).canonicalFile
          if (
            validationFile.path != apksRoot.path &&
              !validationFile.path.startsWith(apksRoot.path + File.separator)
          ) {
            throw SecurityException("Blocked unsafe archive entry path: $rawName")
          }

          if (entry.isDirectory) {
            zis.closeEntry()
            continue
          }

          entryCount++
          if (entryCount > MAX_ENTRY_COUNT) {
            throw IllegalStateException("Archive exceeds safety limit of $MAX_ENTRY_COUNT entries")
          }

          val baseName = rawName.substringAfterLast('/')
          if (!baseName.lowercase(Locale.US).endsWith(".apk")) {
            // Skip non-APK files — never create extra folders or unpack unrelated files
            zis.closeEntry()
            continue
          }

          val safeBase = baseName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
          val targetFileName =
            if (cleanPrefix.isNotBlank() && !safeBase.startsWith(cleanPrefix, ignoreCase = true)) {
              "${cleanPrefix}_$safeBase"
            } else {
              safeBase
            }
          val outApk = File(apksRoot, targetFileName).canonicalFile
          if (!outApk.path.startsWith(apksRoot.path + File.separator)) {
            throw SecurityException("Blocked unsafe APK output name: $targetFileName")
          }

          FileOutputStream(outApk).use { fos ->
            while (true) {
              val read = zis.read(buffer)
              if (read <= 0) break
              totalApkBytes += read
              if (totalApkBytes > maxBytes) {
                outApk.delete()
                throw IllegalStateException(
                  "Extracted APK size exceeds configured limit (${maxExtractSizeMb} MB)",
                )
              }
              fos.write(buffer, 0, read)
            }
          }
          outApk.setLastModified(System.currentTimeMillis())
          extractedApks.add(outApk)
          zis.closeEntry()
        }
      }
      val drain = ByteArray(DEFAULT_BUFFER)
      while (hashingStream.read(drain) > 0) {
        // drain remainder into SHA-256 digest
      }
    }

    val archiveSha256 = shaDigest.digest().toHexString()
    val apkInfos = extractedApks.map { apkFile -> inspectApkStructure(apkFile.name, apkFile) }

    val mirroredToSaf =
      if (safOutputTreeUri != null && extractedApks.isNotEmpty()) {
        mirrorApksDirectlyToSaf(safOutputTreeUri, extractedApks)
      } else {
        false
      }

    ExtractionResult(
      sha256 = archiveSha256,
      extractedDirPath = apksRoot.absolutePath,
      extractedFileCount = extractedApks.size,
      totalExtractedBytes = totalApkBytes,
      apkArtifacts = apkInfos,
      extractedApkPaths = extractedApks.map { it.absolutePath },
      usedZipPath = usedZipFile?.absolutePath,
      mirroredToSaf = mirroredToSaf,
    )
  }

  /**
   * Safely extracts a complete Android Gradle source `.zip` into [getTermuxProjectsDir]
   * so source trees are verified and inspected before triggering Termux APK compilation.
   */
  suspend fun extractSourceProject(
    sourceUri: Uri,
    zipFileName: String,
    projectStem: String = "",
    maxExtractSizeMb: Int = 512,
    keepZipInTempFolder: Boolean = false,
  ): SourceExtractionResult = withContext(Dispatchers.IO) {
    val maxBytes = maxExtractSizeMb.toLong() * 1024L * 1024L
    val safeZipName = sanitizeZipFileName(zipFileName)
    val cleanStem =
      projectStem
        .ifBlank { safeZipName.substringBeforeLast('.') }
        .replace(Regex("[^A-Za-z0-9._-]"), "_")
        .trim('_')
        .take(48)
        .ifBlank { "project_${System.currentTimeMillis()}" }

    val projectRoot = File(getTermuxProjectsDir(), cleanStem).canonicalFile
    if (projectRoot.exists()) {
      projectRoot.deleteRecursively()
    }
    projectRoot.mkdirs()

    val usedZipFile: File? =
      if (keepZipInTempFolder) {
        val targetZip = File(getUsedZipsDir(), safeZipName)
        openInputStream(sourceUri).use { input ->
          FileOutputStream(targetZip).use { output -> input.copyTo(output) }
        }
        targetZip
      } else {
        null
      }

    val readUri = usedZipFile?.let { Uri.fromFile(it) } ?: sourceUri
    val shaDigest = MessageDigest.getInstance("SHA-256")
    var entryCount = 0
    var totalBytes = 0L

    openInputStream(readUri).use { rawStream ->
      val hashingStream = HashingInputStream(BufferedInputStream(rawStream, DEFAULT_BUFFER), shaDigest)
      val nonClosingStream =
        object : InputStream() {
          override fun read(): Int = hashingStream.read()
          override fun read(b: ByteArray, off: Int, len: Int): Int = hashingStream.read(b, off, len)
          override fun close() = Unit
        }
      ZipInputStream(nonClosingStream).use { zis ->
        val buffer = ByteArray(DEFAULT_BUFFER)
        while (true) {
          val entry = zis.nextEntry ?: break
          val rawName = entry.name.replace('\\', '/').trimStart('/')
          if (rawName.isBlank() || rawName.startsWith("__MACOSX/")) {
            zis.closeEntry()
            continue
          }

          val outFile = File(projectRoot, rawName).canonicalFile
          if (
            outFile.path != projectRoot.path &&
            !outFile.path.startsWith(projectRoot.path + File.separator)
          ) {
            throw SecurityException("Blocked unsafe archive entry path: $rawName")
          }

          if (entry.isDirectory) {
            outFile.mkdirs()
            zis.closeEntry()
            continue
          }

          entryCount++
          if (entryCount > MAX_SOURCE_ENTRY_COUNT) {
            throw IllegalStateException("Source archive exceeds safety limit of $MAX_SOURCE_ENTRY_COUNT files")
          }

          outFile.parentFile?.mkdirs()
          FileOutputStream(outFile).use { fos ->
            while (true) {
              val read = zis.read(buffer)
              if (read <= 0) break
              totalBytes += read
              if (totalBytes > maxBytes) {
                projectRoot.deleteRecursively()
                throw IllegalStateException("Extracted source exceeds limit (${maxExtractSizeMb} MB)")
              }
              fos.write(buffer, 0, read)
            }
          }
          zis.closeEntry()
        }
      }
      val drain = ByteArray(DEFAULT_BUFFER)
      while (hashingStream.read(drain) > 0) {
        // drain remainder
      }
    }

    val topEntries =
      projectRoot.listFiles()
        ?.filter { it.name != "__MACOSX" }
        .orEmpty()
    val unwrappedRoot =
      if (topEntries.size == 1 && topEntries.first().isDirectory) {
        topEntries.first()
      } else {
        projectRoot
      }

    val hasGradle =
      File(unwrappedRoot, "gradlew").exists() ||
        File(unwrappedRoot, "build.gradle").exists() ||
        File(unwrappedRoot, "build.gradle.kts").exists() ||
        File(unwrappedRoot, "settings.gradle").exists() ||
        File(unwrappedRoot, "settings.gradle.kts").exists() ||
        File(unwrappedRoot, "app/build.gradle").exists() ||
        File(unwrappedRoot, "app/build.gradle.kts").exists()

    val detectedName = detectProjectDisplayName(unwrappedRoot, cleanStem)
    val detectedAppId = detectProjectApplicationId(unwrappedRoot)

    SourceExtractionResult(
      sha256 = shaDigest.digest().toHexString(),
      extractedProjectDir = unwrappedRoot.absolutePath,
      extractedFileCount = entryCount,
      totalExtractedBytes = totalBytes,
      hasGradleBuild = hasGradle,
      projectName = detectedName,
      usedZipPath = usedZipFile?.absolutePath,
      applicationId = detectedAppId,
    )
  }

  private fun detectProjectApplicationId(root: File): String {
    val gradleCandidates =
      listOf(
        File(root, "app/build.gradle.kts"),
        File(root, "app/build.gradle"),
        File(root, "build.gradle.kts"),
        File(root, "build.gradle"),
      )
    val appIdRegex = Regex("""applicationId\s*=?\s*["']([^"']+)["']""")
    for (file in gradleCandidates) {
      if (!file.exists() || !file.isFile) continue
      val text = runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
      val match = appIdRegex.find(text)?.groupValues?.getOrNull(1)?.trim().orEmpty()
      if (match.isNotBlank()) return match
    }
    return ""
  }

  private fun detectProjectDisplayName(root: File, fallback: String): String {
    val metaFile = File(root, "metadata.json")
    if (metaFile.exists() && metaFile.isFile) {
      val name =
        runCatching { org.json.JSONObject(metaFile.readText(Charsets.UTF_8)).optString("name") }
          .getOrDefault("")
          .trim()
      if (name.isNotBlank()) return name
    }
    listOf("settings.gradle.kts", "settings.gradle").forEach { fileName ->
      val sf = File(root, fileName)
      if (sf.exists() && sf.isFile) {
        val text = runCatching { sf.readText(Charsets.UTF_8) }.getOrDefault("")
        val match = Regex("""rootProject\.name\s*=\s*["']([^"']+)["']""").find(text)
        val parsed = match?.groupValues?.getOrNull(1)?.trim().orEmpty()
        if (parsed.isNotBlank()) return parsed
      }
    }
    return fallback
  }

  suspend fun listExtractedApks(): List<ExtractedApkEntry> = withContext(Dispatchers.IO) {
    val root = getCentralOutputDir()
    val files =
      root.listFiles()
        ?.filter { it.isFile && it.name.lowercase(Locale.US).endsWith(".apk") }
        .orEmpty()
    files
      .sortedByDescending { it.lastModified() }
      .map { apkFile ->
        val info = inspectApkStructure(apkFile.name, apkFile)
        val parsed = ApkPackageInstaller.inspectApkPackage(context, apkFile)
        ExtractedApkEntry(
          fileName = apkFile.name,
          filePath = apkFile.absolutePath,
          sizeBytes = apkFile.length(),
          lastModified = apkFile.lastModified(),
          sha256 = info.sha256,
          packageName = parsed?.packageName.orEmpty(),
          versionName = parsed?.versionName.orEmpty(),
          hasManifest = info.hasManifest,
          hasDex = info.hasDex,
          abis = info.abis,
        )
      }
  }

  suspend fun deleteExtractedApk(filePath: String): Boolean = withContext(Dispatchers.IO) {
    val root = getCentralOutputDir().canonicalFile
    val target = File(filePath).canonicalFile
    if (!target.path.startsWith(root.path + File.separator)) return@withContext false
    target.delete()
  }

  suspend fun listUsedZips(): List<UsedZipEntry> = withContext(Dispatchers.IO) {
    val root = getUsedZipsDir()
    val files = root.listFiles()?.filter { it.isFile }.orEmpty()
    files
      .sortedByDescending { it.lastModified() }
      .map { file ->
        UsedZipEntry(
          fileName = file.name,
          filePath = file.absolutePath,
          sizeBytes = file.length(),
          lastModified = file.lastModified(),
        )
      }
  }

  suspend fun deleteUsedZip(filePath: String): Boolean = withContext(Dispatchers.IO) {
    val root = getUsedZipsDir().canonicalFile
    val target = File(filePath).canonicalFile
    if (!target.path.startsWith(root.path + File.separator)) return@withContext false
    target.delete()
  }

  suspend fun clearUsedZips(): Int = withContext(Dispatchers.IO) {
    val root = getUsedZipsDir()
    val files = root.listFiles().orEmpty()
    var removed = 0
    files.forEach { file ->
      if (file.deleteRecursively()) removed++
    }
    removed
  }

  /**
   * Immediately removes staged/cached Export APKs, matching Termux recent job entries, and direct
   * ArchiveWatcher_Built APKs that predate the currently installed version of the same package.
   * Never removes active GitHub-staged APKs or exports for apps that aren't installed yet.
   */
  suspend fun cleanExportsPredatingInstalls(): Int = withContext(Dispatchers.IO) {
    var removed = 0
    val githubStagedPaths =
      runCatching {
        com.example.widget.WidgetSyncEngine.loadSnapshot(context).repos
          .mapNotNull { it.stagedApkPath.takeIf { p -> p.isNotBlank() } }
          .map { runCatching { File(it).canonicalPath }.getOrDefault(it) }
          .toSet()
      }.getOrDefault(emptySet())

    val deletedPaths = mutableSetOf<String>()

    // 1. Clean internal staged export APKs in apks/
    val apksDir = getCentralOutputDir()
    apksDir.listFiles()?.forEach { file ->
      if (!file.isFile || !file.name.lowercase(Locale.US).endsWith(".apk")) return@forEach
      val canon = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
      val lower = file.name.lowercase(Locale.US)
      val isExportFile =
        lower.startsWith("export_") ||
          lower.startsWith("termux_") ||
          lower.startsWith("picked_") ||
          canon !in githubStagedPaths
      if (isExportFile && ApkPackageInstaller.doesExportApkPredateInstall(context, file)) {
        if (file.delete()) {
          deletedPaths.add(canon)
          removed++
        }
      }
    }

    // 2. Clean stale Termux build job entries whose built APK predates the current install
    runCatching {
      TermuxApkBuilder.loadRecentJobs(context).forEach { job ->
        val apkPath = job.builtApkPath
        if (apkPath.isBlank()) return@forEach
        val apkFile = File(apkPath)
        val canon = runCatching { apkFile.canonicalPath }.getOrDefault(apkFile.absolutePath)
        val wasDeleted = canon in deletedPaths
        val staleOrInstalled =
          if (apkFile.exists() && apkFile.isFile) {
            val refTime = apkFile.lastModified().takeIf { it > 0L } ?: job.triggeredAtMs
            val predates = ApkPackageInstaller.doesExportApkPredateInstall(context, apkFile, refTime)
            val pkgInfo = ApkPackageInstaller.inspectApkPackage(context, apkFile)
            val exactInstalled =
              pkgInfo != null &&
                ApkPackageInstaller.isStagedApkCurrentlyInstalled(
                  context = context,
                  packageName = pkgInfo.packageName,
                  requiredVersionCode = pkgInfo.versionCode,
                  requiredVersionName = pkgInfo.versionName,
                  stagedApkFile = apkFile,
                )
            predates || exactInstalled
          } else {
            false
          }
        if (wasDeleted || staleOrInstalled) {
          if (apkFile.exists() && apkFile.isFile) {
            if (apkFile.delete()) removed++
          }
          TermuxApkBuilder.clearJob(context, job.id)
        }
      }
    }

    // 3. Clean direct ArchiveWatcher_Built APKs if All-Files access is granted
    if (ExportFolderWatcher.hasDownloadsFileAccess()) {
      runCatching {
        val exportCfg = ExportFolderWatcher.loadConfig(context)
        val targetBaseDir = File(TermuxApkBuilder.resolveExportTargetDir(exportCfg.treeUri))
        val builtDir = File(targetBaseDir, TermuxApkBuilder.BUILT_APK_SUBFOLDER)
        @Suppress("DEPRECATION")
        val downloadRoot = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
        val legacyBuilt = downloadRoot?.let { File(it, TermuxApkBuilder.BUILT_APK_SUBFOLDER) }
        val dirs =
          listOfNotNull(builtDir, legacyBuilt)
            .distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
        dirs.forEach { dir ->
          if (!dir.exists() || !dir.isDirectory) return@forEach
          dir.listFiles()?.forEach { file ->
            if (!file.isFile || !file.name.lowercase(Locale.US).endsWith(".apk")) return@forEach
            if (ApkPackageInstaller.doesExportApkPredateInstall(context, file)) {
              if (file.delete()) removed++
            }
          }
        }
      }
    }
    removed
  }

  private fun isStagedOrBuiltApkInstalled(apkFile: File): Boolean {
    if (!apkFile.exists() || !apkFile.isFile) return false
    val pkgInfo = ApkPackageInstaller.inspectApkPackage(context, apkFile) ?: return false
    val sha = ApkPackageInstaller.computeFileSha256(apkFile).orEmpty()
    val refTime = apkFile.lastModified()
    return ApkPackageInstaller.doesExportApkPredateInstall(context, apkFile, refTime) ||
      ApkPackageInstaller.isStagedApkCurrentlyInstalled(
        context = context,
        packageName = pkgInfo.packageName,
        requiredVersionCode = pkgInfo.versionCode,
        requiredVersionName = pkgInfo.versionName,
        stagedApkSha256 = sha,
        stagedApkFile = apkFile,
      )
  }

  /**
   * Deletes artificial / leftover staged export APKs and clears stale Termux install prompts
   * when there are no new .zip files waiting to be built.
   * When [force] is false (automatic sweep), freshly finished (< 10 min) uninstalled Termux
   * build APKs are preserved so regular installation isn't interrupted.
   */
  suspend fun cleanArtificialZipInstalls(force: Boolean = false): Int = withContext(Dispatchers.IO) {
    var removed = 0
    val nowMs = System.currentTimeMillis()
    val githubStagedPaths =
      runCatching {
        com.example.widget.WidgetSyncEngine.loadSnapshot(context).repos
          .mapNotNull { it.stagedApkPath.takeIf { p -> p.isNotBlank() } }
          .map { runCatching { File(it).canonicalPath }.getOrDefault(it) }
          .toSet()
      }.getOrDefault(emptySet())

    val protectedCanonPaths = mutableSetOf<String>()
    val protectedNames = mutableSetOf<String>()
    if (!force) {
      runCatching {
        TermuxApkBuilder.loadRecentJobs(context).forEach { job ->
          val apkPath = job.builtApkPath
          if (apkPath.isBlank()) return@forEach
          val isTerminalDoneOrBad =
            job.statusText.startsWith("Failed", ignoreCase = true) ||
              job.statusText.startsWith("Cancelled", ignoreCase = true) ||
              job.statusText.startsWith("Cleaned", ignoreCase = true) ||
              job.statusText.startsWith("Installed", ignoreCase = true)
          if (isTerminalDoneOrBad) return@forEach
          if (job.triggeredAtMs > 0L && (nowMs - job.triggeredAtMs) > 10L * 60L * 1000L) return@forEach
          val f = File(apkPath)
          if (f.exists() && f.isFile && !isStagedOrBuiltApkInstalled(f)) {
            protectedCanonPaths.add(runCatching { f.canonicalPath }.getOrDefault(f.absolutePath))
            protectedNames.add(f.name)
            protectedNames.add(f.name.removePrefix("termux_"))
          }
        }
      }
      runCatching {
        val exportCfg = ExportFolderWatcher.loadConfig(context)
        val builtDir = File(TermuxApkBuilder.resolveExportTargetDir(exportCfg.treeUri), TermuxApkBuilder.BUILT_APK_SUBFOLDER)
        val live = TermuxApkBuilder.readLiveBuildStatus(builtDir.absolutePath)
        if (live != null && live.state == "DONE" && live.detail.isNotBlank() &&
          live.updatedAtMs > 0L && (nowMs - live.updatedAtMs) <= 5L * 60L * 1000L
        ) {
          val f = File(live.detail)
          if (f.exists() && f.isFile && !isStagedOrBuiltApkInstalled(f)) {
            protectedCanonPaths.add(runCatching { f.canonicalPath }.getOrDefault(f.absolutePath))
            protectedNames.add(f.name)
            protectedNames.add("termux_${f.name}")
          }
        }
      }
    }

    val deletedPaths = mutableSetOf<String>()

    // 1. Delete staged export/termux APKs from internal apks/ folder
    val apksDir = getCentralOutputDir()
    apksDir.listFiles()?.forEach { file ->
      if (!file.isFile || !file.name.lowercase(Locale.US).endsWith(".apk")) return@forEach
      val canon = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
      if (!force && (canon in protectedCanonPaths || file.name in protectedNames)) return@forEach
      val lower = file.name.lowercase(Locale.US)
      val isExportFile =
        lower.startsWith("export_") ||
          lower.startsWith("termux_") ||
          lower.startsWith("picked_") ||
          canon !in githubStagedPaths
      if (isExportFile) {
        if (file.delete()) {
          deletedPaths.add(canon)
          removed++
        }
      }
    }

    // 2. Delete ArchiveWatcher_Built APKs
    runCatching {
      val exportCfg = ExportFolderWatcher.loadConfig(context)
      val targetBaseDir = File(TermuxApkBuilder.resolveExportTargetDir(exportCfg.treeUri))
      val builtDir = File(targetBaseDir, TermuxApkBuilder.BUILT_APK_SUBFOLDER)
      @Suppress("DEPRECATION")
      val downloadRoot = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
      val legacyBuilt = downloadRoot?.let { File(it, TermuxApkBuilder.BUILT_APK_SUBFOLDER) }
      listOfNotNull(builtDir, legacyBuilt)
        .distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
        .forEach { dir ->
          if (dir.exists() && dir.isDirectory) {
            dir.listFiles()?.forEach { file ->
              if (file.isFile && file.name.lowercase(Locale.US).endsWith(".apk")) {
                val canon = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
                if (!force && (canon in protectedCanonPaths || file.name in protectedNames || "termux_${file.name}" in protectedNames)) {
                  return@forEach
                }
                if (file.delete()) {
                  deletedPaths.add(canon)
                  removed++
                }
              }
            }
          }
        }
    }

    // 3. Clear Termux jobs that reference deleted/artificial built APKs or had ready install status
    runCatching {
      TermuxApkBuilder.loadRecentJobs(context).forEach { job ->
        val apkPath = job.builtApkPath
        val hasApkPath = apkPath.isNotBlank()
        val apkFile = if (hasApkPath) File(apkPath) else null
        val canon = apkFile?.let { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }.orEmpty()
        if (!force && canon.isNotBlank() && canon in protectedCanonPaths) return@forEach
        val wasDeleted = canon.isNotBlank() && canon in deletedPaths
        if (wasDeleted || (apkFile != null && apkFile.exists() && apkFile.delete())) {
          removed++
        }
        if (hasApkPath || job.statusText.contains("Install", ignoreCase = true) || job.statusText.contains("APK ready", ignoreCase = true)) {
          TermuxApkBuilder.updateJobStatus(
            context = context,
            jobId = job.id,
            projectName = job.projectName,
            statusText = if (job.statusText.contains("Install", ignoreCase = true) || job.statusText.contains("APK ready", ignoreCase = true)) "Cleaned" else job.statusText,
            builtApkPath = "",
          )
        }
      }
    }

    if (force || protectedCanonPaths.isEmpty()) {
      // 4. Cancel any pending system install or confirmation notifications for deleted APKs
      com.example.widget.WidgetNotificationHelper.cancelBuildAlertNotifications(context)

      // 5. Clear pending install in sync engine if pointing to an export APK
      val pending = com.example.widget.WidgetSyncEngine.loadPendingInstall(context)
      if (pending != null && (pending.repoSlug.isBlank() || pending.repoSlug.startsWith("export", ignoreCase = true) || pending.repoSlug.startsWith("termux", ignoreCase = true))) {
        com.example.widget.WidgetSyncEngine.clearPendingInstall(context)
      }

      // 6. Update 1x1 widget if it was showing DONE
      com.example.widget.AutoPipelineWidgetEngine.saveAndUpdateWidget(context, com.example.widget.AutoPipelineStatus.READY)
    }

    // 7. Refresh unified notification and badge dot
    com.example.widget.WidgetNotificationHelper.syncAppBadgeDot(context)

    removed
  }

  suspend fun cleanExpiredCaches(maxAgeMs: Long = 7L * 24L * 60L * 60L * 1000L): Int = withContext(Dispatchers.IO) {
    val now = System.currentTimeMillis()
    var removed = cleanExportsPredatingInstalls()
    val usedDir = getUsedZipsDir()
    usedDir.listFiles()?.forEach { file ->
      if (file.isFile && (now - file.lastModified() > maxAgeMs)) {
        if (file.deleteRecursively()) removed++
      }
    }
    val projectsDir = getTermuxProjectsDir()
    projectsDir.listFiles()?.forEach { dir ->
      if (dir.isDirectory && (now - dir.lastModified() > maxAgeMs)) {
        if (dir.deleteRecursively()) removed++
      }
    }
    val apksDir = getCentralOutputDir()
    apksDir.listFiles()?.forEach { file ->
      if (file.isFile && (now - file.lastModified() > maxAgeMs)) {
        val pkgInfo = ApkPackageInstaller.inspectApkPackage(context, file)
        val isInstalled = pkgInfo?.packageName?.let { ApkPackageInstaller.getInstalledAppInfo(context, it) } != null
        if (!isInstalled) {
          if (file.delete()) removed++
        }
      }
    }
    removed
  }

  suspend fun mirrorSingleFileToSafFolder(treeUri: Uri, file: File): Boolean =
    withContext(Dispatchers.IO) {
      if (!file.exists()) return@withContext false
      mirrorApksDirectlyToSaf(treeUri, listOf(file))
    }

  private fun inspectApkStructure(relativePath: String, apkFile: File): ApkArtifactInfo {
    val digest = MessageDigest.getInstance("SHA-256")
    var hasManifest = false
    var hasDex = false
    val abis = mutableSetOf<String>()
    var entryCount = 0

    FileInputStream(apkFile).use { fis ->
      val buf = ByteArray(DEFAULT_BUFFER)
      while (true) {
        val read = fis.read(buf)
        if (read <= 0) break
        digest.update(buf, 0, read)
      }
    }

    runCatching {
      ZipInputStream(BufferedInputStream(FileInputStream(apkFile), DEFAULT_BUFFER)).use { zis ->
        while (true) {
          val entry = zis.nextEntry ?: break
          entryCount++
          val name = entry.name
          when {
            name == "AndroidManifest.xml" -> hasManifest = true
            name.endsWith(".dex") -> hasDex = true
            name.startsWith("lib/") -> {
              val abi = name.removePrefix("lib/").substringBefore("/")
              if (abi.isNotBlank()) abis.add(abi)
            }
          }
          zis.closeEntry()
          if (entryCount > 20_000) break
        }
      }
    }

    return ApkArtifactInfo(
      fileName = apkFile.name,
      relativePath = relativePath,
      sizeBytes = apkFile.length(),
      sha256 = digest.digest().toHexString(),
      hasManifest = hasManifest,
      hasDex = hasDex,
      abis = abis.sorted(),
      entryCount = entryCount,
    )
  }

  private fun mirrorApksDirectlyToSaf(treeUri: Uri, apks: List<File>): Boolean {
    return runCatching {
      val resolver = context.contentResolver
      val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
      val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
      var anyCopied = false
      apks.forEach { apkFile ->
        val created =
          DocumentsContract.createDocument(
            resolver,
            rootDocUri,
            "application/vnd.android.package-archive",
            apkFile.name,
          )
        if (created != null) {
          resolver.openOutputStream(created)?.use { out ->
            FileInputStream(apkFile).use { input -> input.copyTo(out) }
          }
          anyCopied = true
        }
      }
      anyCopied
    }.getOrDefault(false)
  }

  private fun sanitizeZipFileName(raw: String): String {
    val clean = raw.replace(Regex("[^a-zA-Z0-9._-]"), "_").trim('_')
    val base = clean.ifBlank { "archive_${System.currentTimeMillis()}" }
    return if (base.lowercase(Locale.US).endsWith(".zip")) base else "$base.zip"
  }

  private fun openInputStream(uri: Uri): InputStream {
    return if (uri.scheme == "file") {
      FileInputStream(File(requireNotNull(uri.path)))
    } else {
      context.contentResolver.openInputStream(uri)
        ?: throw IllegalStateException("Cannot open stream for $uri")
    }
  }

  private class HashingInputStream(
    private val delegate: InputStream,
    private val digest: MessageDigest,
  ) : InputStream() {
    override fun read(): Int {
      val b = delegate.read()
      if (b >= 0) digest.update(b.toByte())
      return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
      val read = delegate.read(b, off, len)
      if (read > 0) digest.update(b, off, read)
      return read
    }

    override fun close() = delegate.close()
  }

  private fun ByteArray.toHexString(): String = joinToString("") { "%02x".format(it) }

  companion object {
    private const val DEFAULT_BUFFER = 16 * 1024
    private const val MAX_ENTRY_COUNT = 2_000
    private const val MAX_SOURCE_ENTRY_COUNT = 20_000

    fun isGradleProjectEntryName(entryName: String): Boolean {
      val clean = entryName.replace('\\', '/').trim('/').lowercase(Locale.US)
      if (clean.isEmpty()) return false
      val base = clean.substringAfterLast('/')
      return base == "build.gradle" ||
        base == "build.gradle.kts" ||
        base == "settings.gradle" ||
        base == "settings.gradle.kts" ||
        base == "gradlew"
    }

    fun zipStreamContainsGradleProject(input: InputStream): Boolean {
      return runCatching {
        ZipInputStream(BufferedInputStream(input, 16 * 1024)).use { zis ->
          var checked = 0
          while (checked < 4_000) {
            val entry = zis.nextEntry ?: break
            checked++
            if (!entry.isDirectory && isGradleProjectEntryName(entry.name)) {
              return@use true
            }
            zis.closeEntry()
          }
          false
        }
      }.getOrDefault(false)
    }
  }
}
