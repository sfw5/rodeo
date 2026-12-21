package com.example.engine

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

data class GitHubArtifact(
  val id: Long,
  val name: String,
  val sizeInBytes: Long,
  val downloadUrl: String,
  val createdAt: String,
  val expired: Boolean,
  val repoSlug: String = "",
  val sourceType: String = "artifact", // "artifact" or "release"
  val version: String = "unversioned",
  val branch: String = "",
  val commitSha: String = "",
  val runNumber: Int = 0,
  val htmlUrl: String = "",
  val workflowRunStatus: String = "completed",
  val workflowConclusion: String = "success",
) {
  val dedupKey: String
    get() = "${repoSlug}:${sourceType}:${id}:${version}"
}

data class GitHubWorkflowRun(
  val id: Long,
  val repoSlug: String,
  val workflowName: String,
  val displayTitle: String,
  val runNumber: Int,
  val headBranch: String,
  val headSha: String,
  val status: String, // "completed", "in_progress", "queued"
  val conclusion: String, // "success", "failure", "cancelled", "timed_out", ""
  val updatedAt: String,
  val htmlUrl: String,
  val progressPercent: Int =
    when {
      status == "completed" && conclusion.equals("success", ignoreCase = true) -> 100
      status != "completed" && status != "queued" -> 15
      else -> 0
    },
  val progressDetail: String = "",
) {
  val versionLabel: String
    get() =
      buildString {
        if (runNumber > 0) append("run #$runNumber") else append("run $id")
        if (headBranch.isNotBlank() || headSha.isNotBlank()) {
          append(" (")
          append(listOf(headBranch, headSha).filter { it.isNotBlank() }.joinToString("@"))
          append(")")
        }
      }

  val isSucceeded: Boolean
    get() = status == "completed" && conclusion.equals("success", ignoreCase = true)

  val isFailed: Boolean
    get() =
      status == "completed" &&
        (conclusion.equals("failure", ignoreCase = true) ||
          conclusion.equals("cancelled", ignoreCase = true) ||
          conclusion.equals("timed_out", ignoreCase = true) ||
          conclusion.equals("action_required", ignoreCase = true))

  val isRunning: Boolean
    get() = status != "completed"
}

data class GitHubFetchResult(
  val items: List<GitHubArtifact>,
  val runs: List<GitHubWorkflowRun> = emptyList(),
  val errorMessage: String? = null,
)

data class DownloadFileResult(
  val file: File? = null,
  val errorMessage: String? = null,
)

data class RepoAccessCheck(
  val repoSlug: String,
  val ok: Boolean,
  val detail: String,
)

data class TokenVerificationResult(
  val isValid: Boolean,
  val username: String? = null,
  val scopes: String? = null,
  val summary: String,
  val repoChecks: List<RepoAccessCheck> = emptyList(),
)

class GitHubArtifactFetcher(private val context: Context) {
  private val client = OkHttpClient()

  suspend fun fetchLatestBuilds(
    repoUrl: String,
    token: String = "",
  ): GitHubFetchResult =
    withContext(Dispatchers.IO) {
      val cleanRepo = extractRepoSlug(repoUrl)
      if (cleanRepo == null) {
        return@withContext GitHubFetchResult(
          items = emptyList(),
          runs = emptyList(),
          errorMessage = "Enter a valid GitHub URL (e.g., https://github.com/owner/repo)",
        )
      }

      val combined = mutableListOf<GitHubArtifact>()
      val runs = mutableListOf<GitHubWorkflowRun>()
      val errors = mutableListOf<String>()

      val runsRes = fetchRawEndpoint(
        url = "https://api.github.com/repos/$cleanRepo/actions/runs?per_page=12",
        token = token,
        accept = "application/vnd.github+json",
      )
      if (runsRes.first != null) {
        runs.addAll(parseWorkflowRunsJson(runsRes.first!!, cleanRepo))
        val newestRun = runs.firstOrNull()
        if (newestRun != null && newestRun.isRunning) {
          val jobsRes = fetchRawEndpoint(
            url = "https://api.github.com/repos/$cleanRepo/actions/runs/${newestRun.id}/jobs?per_page=20",
            token = token,
            accept = "application/vnd.github+json",
          )
          if (jobsRes.first != null) {
            val (pct, detail) = computeRunProgressFromJobsJson(jobsRes.first!!, newestRun.status)
            runs[0] = newestRun.copy(progressPercent = pct, progressDetail = detail)
          }
        }
      } else if (runsRes.second != null) {
        errors.add("$cleanRepo runs: ${runsRes.second}")
      }

      val artifactsRes = fetchEndpoint(
        url = "https://api.github.com/repos/$cleanRepo/actions/artifacts?per_page=15",
        token = token,
        accept = "application/vnd.github+json",
      ) { bodyStr ->
        parseArtifactsJson(bodyStr, cleanRepo)
      }
      combined.addAll(artifactsRes.items)
      artifactsRes.errorMessage?.let { errors.add("$cleanRepo artifacts: $it") }

      val releasesRes = fetchEndpoint(
        url = "https://api.github.com/repos/$cleanRepo/releases?per_page=10",
        token = token,
        accept = "application/vnd.github+json",
      ) { bodyStr ->
        parseReleasesJson(bodyStr, cleanRepo)
      }
      combined.addAll(releasesRes.items)
      releasesRes.errorMessage?.let { errors.add("$cleanRepo releases: $it") }

      val cleanToken = normalizeToken(token)
      val errorSummary =
        when {
          errors.isEmpty() -> null
          cleanToken.isBlank() && (runs.isNotEmpty() || combined.isNotEmpty()) -> null
          else -> errors.distinct().joinToString(" • ")
        }

      GitHubFetchResult(
        items = combined.sortedByDescending { it.createdAt },
        runs = runs.sortedByDescending { it.updatedAt },
        errorMessage = errorSummary,
      )
    }

  suspend fun verifyTokenAndRepos(
    token: String,
    repos: List<String>,
  ): TokenVerificationResult =
    withContext(Dispatchers.IO) {
      val cleanToken = normalizeToken(token)
      if (cleanToken.isBlank()) {
        return@withContext TokenVerificationResult(
          isValid = false,
          summary = "No GitHub token saved. Paste a token and tap Save / Verify.",
        )
      }

      val userReq =
        Request.Builder()
          .url("https://api.github.com/user")
          .header("Accept", "application/vnd.github+json")
          .header("User-Agent", "ArchiveWatcher-Android")
          .header("Authorization", "Bearer $cleanToken")
          .build()

      var username: String? = null
      var scopes: String? = null
      var authOk = false
      var authError: String? = null

      try {
        client.newCall(userReq).execute().use { resp ->
          scopes = resp.header("X-OAuth-Scopes")?.takeIf { it.isNotBlank() }
          if (resp.isSuccessful) {
            val body = resp.body?.string().orEmpty()
            username = runCatching { JSONObject(body).optString("login") }.getOrNull()?.takeIf { it.isNotBlank() }
            authOk = true
          } else {
            authError = formatHttpError(resp.code, hasToken = true)
          }
        }
      } catch (e: Exception) {
        authError = e.message ?: "Network error verifying token"
      }

      val slugs = repos.mapNotNull { extractRepoSlug(it) }.distinct()
      val checks =
        if (!authOk) {
          emptyList()
        } else {
          slugs.map { slug ->
            val repoReq =
              Request.Builder()
                .url("https://api.github.com/repos/$slug/actions/runs?per_page=1")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "ArchiveWatcher-Android")
                .header("Authorization", "Bearer $cleanToken")
                .build()
            try {
              client.newCall(repoReq).execute().use { resp ->
                if (resp.isSuccessful) {
                  RepoAccessCheck(slug, true, "OK")
                } else {
                  RepoAccessCheck(slug, false, formatHttpError(resp.code, hasToken = true))
                }
              }
            } catch (e: Exception) {
              RepoAccessCheck(slug, false, e.message ?: "Network error")
            }
          }
        }

      if (!authOk) {
        TokenVerificationResult(
          isValid = false,
          summary = authError ?: "Token rejected by GitHub",
        )
      } else {
        val userTag = username?.let { "@$it" } ?: "authenticated user"
        val scopeTag = scopes?.let { " · scopes: $it" } ?: " · fine-grained token"
        val failedRepos = checks.filter { !it.ok }
        val repoTag =
          if (checks.isEmpty()) ""
          else if (failedRepos.isEmpty()) " · ${checks.size} repo(s) accessible"
          else " · ${failedRepos.size} repo error(s)"
        TokenVerificationResult(
          isValid = failedRepos.isEmpty(),
          username = username,
          scopes = scopes,
          summary = "Valid ($userTag$scopeTag$repoTag)",
          repoChecks = checks,
        )
      }
    }

  suspend fun fetchLatestArtifacts(
    repoUrl: String,
    token: String = "",
  ): List<GitHubArtifact> = fetchLatestBuilds(repoUrl, token).items

  private fun fetchRawEndpoint(
    url: String,
    token: String,
    accept: String,
  ): Pair<String?, String?> {
    val cleanToken = normalizeToken(token)
    val request =
      Request.Builder()
        .url(url)
        .header("Accept", accept)
        .header("User-Agent", "ArchiveWatcher-Android")
        .apply {
          if (cleanToken.isNotBlank()) header("Authorization", "Bearer $cleanToken")
        }
        .build()

    return try {
      client.newCall(request).execute().use { response ->
        if (!response.isSuccessful) {
          return null to formatHttpError(response.code, cleanToken.isNotBlank())
        }
        val bodyStr = response.body?.string() ?: return null to "Empty response"
        bodyStr to null
      }
    } catch (e: Exception) {
      null to (e.message ?: "Network error")
    }
  }

  private fun fetchEndpoint(
    url: String,
    token: String,
    accept: String,
    parser: (String) -> List<GitHubArtifact>,
  ): GitHubFetchResult {
    val (bodyStr, err) = fetchRawEndpoint(url, token, accept)
    if (bodyStr == null) return GitHubFetchResult(emptyList(), emptyList(), err)
    return GitHubFetchResult(items = runCatching { parser(bodyStr) }.getOrDefault(emptyList()))
  }

  suspend fun downloadArtifactWithProgress(
    downloadUrl: String,
    assetName: String,
    sourceType: String,
    itemId: String,
    fallbackSizeBytes: Long,
    token: String,
    extractionEngine: ZipExtractionEngine,
    onProgress: (Float, Long, Long) -> Unit,
  ): DownloadFileResult =
    withContext(Dispatchers.IO) {
      if (downloadUrl.isBlank()) {
        return@withContext DownloadFileResult(errorMessage = "Missing download URL")
      }
      val cleanToken = normalizeToken(token)
      if (sourceType == "artifact" && cleanToken.isBlank()) {
        return@withContext DownloadFileResult(
          errorMessage = "HTTP 403 — GitHub token required to download Actions artifacts. Add a token in Settings.",
        )
      }
      val acceptHeader =
        if (sourceType == "release") "application/octet-stream"
        else "application/vnd.github+json"

      val request =
        Request.Builder()
          .url(downloadUrl)
          .header("Accept", acceptHeader)
          .header("User-Agent", "ArchiveWatcher-Android")
          .apply {
            if (cleanToken.isNotBlank()) header("Authorization", "Bearer $cleanToken")
          }
          .build()

      try {
        client.newCall(request).execute().use { response ->
          if (!response.isSuccessful) {
            return@withContext DownloadFileResult(
              errorMessage = formatHttpError(response.code, cleanToken.isNotBlank()),
            )
          }
          val body = response.body ?: return@withContext DownloadFileResult(errorMessage = "Empty file body")
          val totalBytes =
            body.contentLength().takeIf { it > 0L }
              ?: fallbackSizeBytes.coerceAtLeast(1L)

          val sanitizedBase = assetName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
          val safeName =
            when {
              sanitizedBase.lowercase(Locale.US).endsWith(".zip") ||
                sanitizedBase.lowercase(Locale.US).endsWith(".apk") -> sanitizedBase
              else -> "${sanitizedBase}_${itemId}.zip"
            }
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
                val progress = (downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 0.99f)
                onProgress(progress, downloaded, maxOf(totalBytes, downloaded))
              }
              onProgress(1f, downloaded, maxOf(downloaded, 1L))
            }
          }
          DownloadFileResult(file = targetFile)
        }
      } catch (e: Exception) {
        DownloadFileResult(errorMessage = e.message ?: "Download failed")
      }
    }

  suspend fun downloadAndImportArtifactWithProgress(
    artifact: GitHubArtifact,
    repoUrl: String,
    extractionEngine: ZipExtractionEngine,
    token: String = "",
    onProgress: (Float, Long, Long) -> Unit,
  ): File? =
    downloadArtifactWithProgress(
      downloadUrl = artifact.downloadUrl,
      assetName = artifact.name,
      sourceType = artifact.sourceType,
      itemId = artifact.id.toString(),
      fallbackSizeBytes = artifact.sizeInBytes,
      token = token,
      extractionEngine = extractionEngine,
      onProgress = onProgress,
    ).file

  companion object {
    const val GITHUB_CREATE_TOKEN_URL =
      "https://github.com/settings/tokens/new?description=Archive+Watcher&scopes=repo"

    fun normalizeToken(raw: String): String =
      raw
        .trim()
        .removePrefix("Bearer ")
        .removePrefix("bearer ")
        .removePrefix("token ")
        .removePrefix("Token ")
        .trim()
        .trim('"', '\'')
        .replace(Regex("\\s+"), "")

    fun extractRepoSlug(repoUrl: String): String? {
      val trimmed = repoUrl.trim().removeSuffix("/").removeSuffix(".git")
      val slug =
        when {
          trimmed.contains("github.com/") -> trimmed.substringAfter("github.com/")
          trimmed.matches(Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")) -> trimmed
          else -> return null
        }
      val parts = slug.split("/").filter { it.isNotBlank() }
      return if (parts.size >= 2) "${parts[0]}/${parts[1]}" else null
    }

    fun formatHttpError(code: Int, hasToken: Boolean): String =
      when (code) {
        401 -> "HTTP 401 — invalid or expired GitHub token"
        403 ->
          if (hasToken) "HTTP 403 — token lacks Actions/repo permission or rate limited"
          else "HTTP 403 — rate limited or token required for artifact download"
        404 ->
          if (hasToken) "HTTP 404 — repository or endpoint not found"
          else "HTTP 404 — repo not found or private (add a GitHub token)"
        else -> "HTTP $code"
      }

    fun parseArtifactsJson(bodyStr: String, repoSlug: String): List<GitHubArtifact> {
      val root = JSONObject(bodyStr)
      val artifactsArr = root.optJSONArray("artifacts") ?: return emptyList()

      return buildList {
        for (i in 0 until artifactsArr.length()) {
          val obj = artifactsArr.optJSONObject(i) ?: continue
          val id = obj.optLong("id")
          val name = obj.optString("name", "artifact")
          val size = obj.optLong("size_in_bytes", 0L)
          val downloadUrl = obj.optString("archive_download_url")
          val createdAt = obj.optString("created_at")
          val expired = obj.optBoolean("expired", false)

          val runObj = obj.optJSONObject("workflow_run")
          val runId = runObj?.optLong("id", 0L) ?: 0L
          val runNumber = runObj?.optInt("run_number", 0) ?: 0
          val headBranch = runObj?.optString("head_branch", "") ?: ""
          val headSha = runObj?.optString("head_sha", "")?.take(7) ?: ""
          val runStatus = runObj?.optString("status", "completed") ?: "completed"
          val runConclusion = runObj?.optString("conclusion", "success") ?: "success"

          val versionLabel =
            buildString {
              if (runNumber > 0) append("run #$runNumber")
              else if (runId > 0L) append("run $runId")
              else append("build")
              if (headBranch.isNotBlank() || headSha.isNotBlank()) {
                append(" (")
                append(listOf(headBranch, headSha).filter { it.isNotBlank() }.joinToString("@"))
                append(")")
              }
            }

          val htmlUrl =
            if (runId > 0L) "https://github.com/$repoSlug/actions/runs/$runId"
            else "https://github.com/$repoSlug/actions"

          if (id > 0L && downloadUrl.isNotBlank() && !expired) {
            add(
              GitHubArtifact(
                id = id,
                name = name,
                sizeInBytes = size,
                downloadUrl = downloadUrl,
                createdAt = createdAt,
                expired = expired,
                repoSlug = repoSlug,
                sourceType = "artifact",
                version = versionLabel,
                branch = headBranch,
                commitSha = headSha,
                runNumber = runNumber,
                htmlUrl = htmlUrl,
                workflowRunStatus = runStatus,
                workflowConclusion = runConclusion,
              )
            )
          }
        }
      }
    }

    fun parseReleasesJson(bodyStr: String, repoSlug: String = ""): List<GitHubArtifact> {
      val releasesArr = JSONArray(bodyStr)
      return buildList {
        for (i in 0 until releasesArr.length()) {
          val rel = releasesArr.optJSONObject(i) ?: continue
          if (rel.optBoolean("draft", false)) continue
          val tagName = rel.optString("tag_name", "").ifBlank { rel.optString("name", "release") }
          val createdAt = rel.optString("published_at", rel.optString("created_at", ""))
          val htmlUrl = rel.optString("html_url", "")
          val assets = rel.optJSONArray("assets") ?: continue
          for (j in 0 until assets.length()) {
            val asset = assets.optJSONObject(j) ?: continue
            val id = asset.optLong("id")
            val name = asset.optString("name", "")
            val lower = name.lowercase(Locale.US)
            if (!lower.endsWith(".apk") && !lower.endsWith(".zip")) continue
            val size = asset.optLong("size", 0L)
            val dlUrl = asset.optString("browser_download_url", "")
            if (id > 0L && dlUrl.isNotBlank()) {
              add(
                GitHubArtifact(
                  id = id,
                  name = name,
                  sizeInBytes = size,
                  downloadUrl = dlUrl,
                  createdAt = createdAt,
                  expired = false,
                  repoSlug = repoSlug,
                  sourceType = "release",
                  version = tagName,
                  htmlUrl = htmlUrl,
                  workflowRunStatus = "completed",
                  workflowConclusion = "success",
                )
              )
            }
          }
        }
      }
    }

    fun parseWorkflowRunsJson(bodyStr: String, repoSlug: String): List<GitHubWorkflowRun> {
      val root = JSONObject(bodyStr)
      val runsArr = root.optJSONArray("workflow_runs") ?: return emptyList()
      return buildList {
        for (i in 0 until runsArr.length()) {
          val obj = runsArr.optJSONObject(i) ?: continue
          val id = obj.optLong("id")
          if (id <= 0L) continue
          val workflowName = obj.optString("name", "Workflow").ifBlank { "Workflow" }
          val displayTitle = obj.optString("display_title", workflowName).ifBlank { workflowName }
          val runNumber = obj.optInt("run_number", 0)
          val headBranch = obj.optString("head_branch", "")
          val headSha = obj.optString("head_sha", "").take(7)
          val status = obj.optString("status", "completed")
          val conclusion =
            if (obj.isNull("conclusion")) "" else obj.optString("conclusion", "")
          val updatedAt = obj.optString("updated_at", obj.optString("created_at", ""))
          val htmlUrl =
            obj.optString("html_url", "https://github.com/$repoSlug/actions/runs/$id")
          val initialPct =
            when {
              status == "completed" && conclusion.equals("success", ignoreCase = true) -> 100
              status == "queued" -> 0
              status != "completed" -> 15
              else -> 0
            }
          val initialDetail =
            when {
              status == "completed" && conclusion.equals("success", ignoreCase = true) -> "Build succeeded"
              status == "completed" -> "Build ${conclusion.ifBlank { "failed" }}"
              status == "queued" -> "Queued"
              else -> "Running"
            }

          add(
            GitHubWorkflowRun(
              id = id,
              repoSlug = repoSlug,
              workflowName = workflowName,
              displayTitle = displayTitle,
              runNumber = runNumber,
              headBranch = headBranch,
              headSha = headSha,
              status = status,
              conclusion = conclusion,
              updatedAt = updatedAt,
              htmlUrl = htmlUrl,
              progressPercent = initialPct,
              progressDetail = initialDetail,
            )
          )
        }
      }
    }

    fun computeRunProgressFromJobsJson(bodyStr: String, runStatus: String): Pair<Int, String> {
      return runCatching {
        val root = JSONObject(bodyStr)
        val jobsArr = root.optJSONArray("jobs") ?: return@runCatching (if (runStatus == "queued") 0 else 15) to runStatus
        var totalSteps = 0
        var completedSteps = 0
        var activeStepName = ""
        var completedJobs = 0
        var activeJobName = ""

        for (i in 0 until jobsArr.length()) {
          val job = jobsArr.optJSONObject(i) ?: continue
          val jStatus = job.optString("status", "")
          if (jStatus == "completed") completedJobs++
          else if (jStatus == "in_progress" && activeJobName.isBlank()) {
            activeJobName = job.optString("name", "")
          }
          val stepsArr = job.optJSONArray("steps") ?: continue
          for (j in 0 until stepsArr.length()) {
            val step = stepsArr.optJSONObject(j) ?: continue
            totalSteps++
            val sStatus = step.optString("status", "")
            if (sStatus == "completed") completedSteps++
            else if (sStatus == "in_progress" && activeStepName.isBlank()) {
              activeStepName = step.optString("name", "")
            }
          }
        }

        when {
          totalSteps > 0 -> {
            val floor = if (runStatus.equals("in_progress", ignoreCase = true)) 5 else 0
            val pct = ((completedSteps * 100) / totalSteps).coerceIn(floor, 95)
            val stepNote = activeStepName.ifBlank { activeJobName }
            val detail =
              if (stepNote.isNotBlank()) "$completedSteps/$totalSteps · $stepNote"
              else "$completedSteps/$totalSteps steps"
            pct to detail
          }
          jobsArr.length() > 0 -> {
            val pct =
              if (runStatus.equals("queued", ignoreCase = true)) 0
              else ((completedJobs * 100) / jobsArr.length()).coerceIn(5, 95)
            val detail =
              if (activeJobName.isNotBlank()) "$completedJobs/${jobsArr.length()} jobs · $activeJobName"
              else "$completedJobs/${jobsArr.length()} jobs"
            pct to detail
          }
          else -> {
            if (runStatus.equals("queued", ignoreCase = true)) 0 to "Queued"
            else 15 to "Starting runner…"
          }
        }
      }.getOrElse {
        if (runStatus.equals("queued", ignoreCase = true)) 0 to "Queued" else 15 to "Building"
      }
    }
  }
}
