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
  val mirroredToSaf: Boolean,
)

data class ExtractedFolderSummary(
  val folderName: String,
  val folderPath: String,
  val fileCount: Int,
  val apkCount: Int,
  val totalBytes: Long,
  val lastModified: Long,
  val apkArtifacts: List<ApkArtifactInfo>,
  val previewFiles: List<String>,
)

class ZipExtractionEngine(private val context: Context) {

  fun getWatchInboxDir(): File {
    val base = context.getExternalFilesDir("downloaded_zips") ?: File(context.filesDir, "downloaded_zips")
    if (!base.exists()) base.mkdirs()
    return base
  }

  fun getCentralOutputDir(): File {
    val base =
      context.getExternalFilesDir("extracted_apks")
        ?: File(context.filesDir, "extracted_apks")
    if (!base.exists()) base.mkdirs()
    return base
  }

  suspend fun computeSha256(sourceUri: Uri): String = withContext(Dispatchers.IO) {
    openInputStream(sourceUri).use { input ->
      val digest = MessageDigest.getInstance("SHA-256")
      val buffer = ByteArray(DEFAULT_BUFFER)
      while (true) {
        val read = input.read(buffer)
        if (read <= 0) break
        digest.update(buffer, 0, read)
      }
      digest.digest().toHexString()
    }
  }

  suspend fun extractArchive(
    sourceUri: Uri,
    zipFileName: String,
    maxExtractSizeMb: Int,
    safOutputTreeUri: Uri?,
  ): ExtractionResult = withContext(Dispatchers.IO) {
    val maxBytes = maxExtractSizeMb.toLong() * 1024L * 1024L
    val folderName = FormatUtils.sanitizeFolderName(zipFileName)
    val centralRoot = getCentralOutputDir()
    val targetDir = File(centralRoot, folderName).apply {
      if (exists()) deleteRecursively()
      mkdirs()
    }
    val canonicalTarget = targetDir.canonicalFile

    val shaDigest = MessageDigest.getInstance("SHA-256")
    var extractedFiles = 0
    var totalBytes = 0L
    val extractedApks = mutableListOf<Pair<String, File>>()

    openInputStream(sourceUri).use { rawStream ->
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

          // Guard against Zip Slip / path traversal
          val outFile = File(targetDir, rawName)
          val canonicalOut = outFile.canonicalFile
          if (
            canonicalOut.path != canonicalTarget.path &&
              !canonicalOut.path.startsWith(canonicalTarget.path + File.separator)
          ) {
            throw SecurityException("Blocked unsafe archive entry path: $rawName")
          }

          if (entry.isDirectory) {
            canonicalOut.mkdirs()
            zis.closeEntry()
            continue
          }

          extractedFiles++
          if (extractedFiles > MAX_ENTRY_COUNT) {
            throw IllegalStateException("Archive exceeds safety limit of $MAX_ENTRY_COUNT files")
          }

          canonicalOut.parentFile?.mkdirs()
          FileOutputStream(canonicalOut).use { fos ->
            while (true) {
              val read = zis.read(buffer)
              if (read <= 0) break
              totalBytes += read
              if (totalBytes > maxBytes) {
                throw IllegalStateException(
                  "Extracted size exceeds configured limit (${maxExtractSizeMb} MB)"
                )
              }
              fos.write(buffer, 0, read)
            }
          }
          zis.closeEntry()

          if (canonicalOut.name.lowercase(Locale.US).endsWith(".apk")) {
            val relativePath = canonicalOut.relativeTo(canonicalTarget).path
            extractedApks.add(relativePath to canonicalOut)
          }
        }
      }
      // Drain any remaining trailing bytes to stabilize archive SHA-256
      val drain = ByteArray(DEFAULT_BUFFER)
      while (hashingStream.read(drain) > 0) {
        // intentionally draining stream into digest
      }
    }

    val archiveSha256 = shaDigest.digest().toHexString()

    // Read-only structural inspection of extracted APK archives (never executes or installs code)
    val apkInfos =
      extractedApks.map { (relativePath, apkFile) -> inspectApkStructure(relativePath, apkFile) }

    val mirroredToSaf =
      if (safOutputTreeUri != null && extractedApks.isNotEmpty()) {
        mirrorApksToSafFolder(safOutputTreeUri, folderName, extractedApks)
      } else {
        false
      }

    ExtractionResult(
      sha256 = archiveSha256,
      extractedDirPath = targetDir.absolutePath,
      extractedFileCount = extractedFiles,
      totalExtractedBytes = totalBytes,
      apkArtifacts = apkInfos,
      mirroredToSaf = mirroredToSaf,
    )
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

  private fun mirrorApksToSafFolder(
    treeUri: Uri,
    subFolderName: String,
    apks: List<Pair<String, File>>,
  ): Boolean {
    return runCatching {
      val resolver = context.contentResolver
      val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
      val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
      val subDirUri =
        DocumentsContract.createDocument(
          resolver,
          rootDocUri,
          DocumentsContract.Document.MIME_TYPE_DIR,
          subFolderName,
        ) ?: return false

      var anyCopied = false
      apks.forEach { (_, apkFile) ->
        val created =
          DocumentsContract.createDocument(
            resolver,
            subDirUri,
            "application/octet-stream",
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

  suspend fun copyImportedZipToInbox(sourceUri: Uri, displayName: String): File =
    withContext(Dispatchers.IO) {
      val safeName =
        displayName.replace(Regex("[^a-zA-Z0-9._-]"), "_").let {
          if (it.lowercase(Locale.US).endsWith(".zip")) it else "$it.zip"
        }
      val destination = File(getWatchInboxDir(), safeName)
      openInputStream(sourceUri).use { input ->
        FileOutputStream(destination).use { output -> input.copyTo(output) }
      }
      destination
    }

  suspend fun listExtractedFolders(): List<ExtractedFolderSummary> = withContext(Dispatchers.IO) {
    val root = getCentralOutputDir()
    val dirs = root.listFiles()?.filter { it.isDirectory }.orEmpty()
    dirs
      .sortedByDescending { it.lastModified() }
      .map { dir ->
        val files = dir.walkTopDown().filter { it.isFile }.toList()
        val totalBytes = files.sumOf { it.length() }
        val apkFiles = files.filter { it.name.lowercase(Locale.US).endsWith(".apk") }
        val apkInfos = apkFiles.map { file -> inspectApkStructure(file.relativeTo(dir).path, file) }
        val previewFiles = files.take(8).map { it.relativeTo(dir).path }
        ExtractedFolderSummary(
          folderName = dir.name,
          folderPath = dir.absolutePath,
          fileCount = files.size,
          apkCount = apkFiles.size,
          totalBytes = totalBytes,
          lastModified = dir.lastModified(),
          apkArtifacts = apkInfos,
          previewFiles = previewFiles,
        )
      }
  }

  suspend fun deleteExtractedFolder(folderPath: String): Boolean = withContext(Dispatchers.IO) {
    val root = getCentralOutputDir().canonicalFile
    val target = File(folderPath).canonicalFile
    if (target.path == root.path || !target.path.startsWith(root.path + File.separator)) {
      return@withContext false
    }
    target.deleteRecursively()
  }

  suspend fun mirrorSingleFileToSafFolder(treeUri: Uri, file: File): Boolean =
    withContext(Dispatchers.IO) {
      if (!file.exists()) return@withContext false
      val folderName = file.parentFile?.name?.ifBlank { "extracted" } ?: "extracted"
      mirrorApksToSafFolder(treeUri, folderName, listOf(file.name to file))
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
  }
}
