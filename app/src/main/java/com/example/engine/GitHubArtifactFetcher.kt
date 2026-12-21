package com.example.engine

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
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
  val workflowRunStatus: String = "completed",
  val workflowConclusion: String = "success",
)

class GitHubArtifactFetcher(private val context: Context) {
  private val client = OkHttpClient()

  suspend fun fetchLatestArtifacts(repoUrl: String): List<GitHubArtifact> =
    withContext(Dispatchers.IO) {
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
              
              val runObj = obj.optJSONObject("workflow_run")
              val runStatus = runObj?.optString("status", "completed") ?: "completed"
              val runConclusion = runObj?.optString("conclusion", "success") ?: "success"

              if (id > 0L && downloadUrl.isNotBlank() && !expired) {
                add(
                  GitHubArtifact(
                    id = id,
                    name = name,
                    sizeInBytes = size,
                    downloadUrl = downloadUrl,
                    createdAt = createdAt,
                    expired = expired,
                    workflowRunStatus = runStatus,
                    workflowConclusion = runConclusion,
                  )
                )
              }
            }
          }
        }
      }.getOrDefault(emptyList())
    }

  suspend fun downloadAndImportArtifactWithProgress(
    artifact: GitHubArtifact,
    repoUrl: String,
    extractionEngine: ZipExtractionEngine,
    onProgress: (Float, Long, Long) -> Unit,
  ): File? =
    withContext(Dispatchers.IO) {
      val request =
        Request.Builder()
          .url(artifact.downloadUrl)
          .header("Accept", "application/vnd.github+json")
          .header("User-Agent", "ArchiveWatcher-Android")
          .build()

      runCatching {
        client.newCall(request).execute().use { response ->
          if (!response.isSuccessful) return@withContext null
          val body = response.body ?: return@withContext null
          val totalBytes = body.contentLength().coerceAtLeast(1L)
          val safeName = "${artifact.name}_${artifact.id}.zip"
          val targetFile = File(extractionEngine.getWatchInboxDir(), safeName)

          body.byteStream().use { input ->
            FileOutputStream(targetFile).use { output ->
              val buffer = ByteArray(8192)
              var downloaded = 0L
              while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                output.write(buffer, 0, read)
                downloaded += read
                val progress = (downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                onProgress(progress, downloaded, totalBytes)
              }
            }
          }
          targetFile
        }
      }.getOrNull()
    }
}
