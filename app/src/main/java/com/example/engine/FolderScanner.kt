package com.example.engine

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class DiscoveredZip(
  val uri: Uri,
  val fileName: String,
  val sizeBytes: Long,
  val lastModified: Long,
  val sourceLabel: String,
)

class FolderScanner(
  private val context: Context,
  private val extractionEngine: ZipExtractionEngine,
) {
  suspend fun scanForZipFiles(safTreeUri: Uri?, safLabel: String): List<DiscoveredZip> =
    withContext(Dispatchers.IO) {
      val results = mutableListOf<DiscoveredZip>()
      results.addAll(scanLocalInbox())
      if (safTreeUri != null) {
        results.addAll(scanSafTree(safTreeUri, safLabel))
      }
      results.sortedByDescending { it.lastModified }
    }

  private fun scanLocalInbox(): List<DiscoveredZip> {
    val inbox = extractionEngine.getWatchInboxDir()
    val files = inbox.listFiles() ?: return emptyList()
    return files
      .filter { it.isFile && it.name.lowercase(Locale.US).endsWith(".zip") }
      .map { file: File ->
        DiscoveredZip(
          uri = Uri.fromFile(file),
          fileName = file.name,
          sizeBytes = file.length(),
          lastModified = file.lastModified(),
          sourceLabel = "App Watch Inbox",
        )
      }
  }

  private fun scanSafTree(treeUri: Uri, label: String): List<DiscoveredZip> {
    val discovered = mutableListOf<DiscoveredZip>()
    return runCatching {
      val resolver = context.contentResolver
      val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
      val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootDocId)
      val projection =
        arrayOf(
          DocumentsContract.Document.COLUMN_DOCUMENT_ID,
          DocumentsContract.Document.COLUMN_DISPLAY_NAME,
          DocumentsContract.Document.COLUMN_MIME_TYPE,
          DocumentsContract.Document.COLUMN_SIZE,
          DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
      resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
        val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
        val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
        val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
        val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

        while (cursor.moveToNext()) {
          val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else null
          if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
          val name = if (nameIdx >= 0) cursor.getString(nameIdx) else continue
          val isZip =
            name.lowercase(Locale.US).endsWith(".zip") ||
              mime == "application/zip" ||
              mime == "application/x-zip-compressed"
          if (!isZip) continue

          val docId = if (idIdx >= 0) cursor.getString(idIdx) else continue
          val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
          val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
          val modified = if (modIdx >= 0) cursor.getLong(modIdx) else System.currentTimeMillis()
          discovered.add(
            DiscoveredZip(
              uri = docUri,
              fileName = name,
              sizeBytes = size,
              lastModified = modified,
              sourceLabel = label,
            )
          )
        }
      }
      discovered
    }.getOrDefault(emptyList())
  }
}
