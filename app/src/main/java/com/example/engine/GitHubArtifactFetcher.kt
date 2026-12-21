package com.example.engine

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

data class GitHubArtifact(
  val id: Long,
  val name: String,
  val sizeInBytes: Long,
  val downloadUrl: String,
  val createdAt: String,
  val expired: Boolean,
)

class GitHubArtifactFetcher(private val context: Context) {
  private val client = OkHttpClient()

  suspend fun fetchLatestArtifacts(repoUrl: String): List<GitHubArtifact> = withContext(Dispatchers.IO) {
    val cleanRepo = repoUrl.trim().removeSuffix("/").substringAfter("github.com/")
    if (cleanRepo.isBlank() || !cleanRepo.contains("/")) return@withContext emptyList()

    val apiEndpoint = "https://api.github.com/repos/$cleanRepo/actions/artifacts"
    val request =
      Request.Builder()
        .url(apiEndpoint)
        .header("Accept", "application/vnd.github+json")
        .header("User-Agent", "ArchiveWatcher-Android")
        .build()

    runCatching {
      client.newCall(request).execute().use { response ->
        if (!response.isSuccessful) return@withContext emptyList()
        val bodyStr = response.body?.string() ?: return@withContext emptyList()
        val root = JSONObject(bodyStr)
        val artifactsArr = root.optJSONArray("artifacts") ?: return@withContext emptyList()
        
        buildList {
          for (i in 0 until artifactsArr.length()) {
            val obj = artifactsArr.optJSONObject(i) ?: continue
            val id = obj.optLong("id")
            val name = obj.optString("name", "artifact")
            val size = obj.optLong("size_in_bytes", 0L)
            val downloadUrl = obj.optString("archive_download_url")
            val createdAt = obj.optString("created_at")
            val expired = obj.optBoolean("expired", false)
            if (id > 0L && downloadUrl.isNotBlank() && !expired) {
              add(GitHubArtifact(id, name, size, downloadUrl, createdAt, expired))
            }
          }
        }
      }
    }.getOrDefault(emptyList())
  }

  suspend fun downloadAndImportArtifact(artifact: GitHubArtifact, repoUrl: String, extractionEngine: ZipExtractionEngine): File? =
    withContext(Dispatchers.IO) {
      val cleanRepo = repoUrl.trim().removeSuffix("/").substringAfter("github.com/")
      val request =
        Request.Builder()
          .url(artifact.downloadUrl)
          .header("Accept", "application/vnd.github+json")
          .header("User-Agent", "ArchiveWatcher-Android")
          // Note: Public workflows or unauthenticated endpoints may require a GitHub token if private.
          .build()

      runCatching {
        client.newCall(request).execute().use { response ->
          if (!response.isSuccessful) return@withContext null
          val bytes = response.body?.bytes() ?: return@withContext null
          val safeName = "${artifact.name}_${artifact.id}.zip"
          val targetFile = File(extractionEngine.getWatchInboxDir(), safeName)
          FileOutputStream(targetFile).use { fos -> fos.write(bytes) }
          targetFile
        }
      }.getOrNull()
    }
}
